# The merge parity gates

*For anyone changing the merge engine, the wire codec, or the browser runtime around them.*

Vellum ships one merge engine and runs it in two languages. The Java `Merger` is the one the server validates;
the browser runs a J2CL transpile of that same code. Everything below exists to answer one question:

> Is the engine users actually run in a browser the engine the reactor proved correct?

Nothing else in the tree can answer it. A transpile-level divergence is invisible to every Java test — which
never sees the transpiled output — and to every browser unit suite, which runs against a hand-written fake.

---

## 1. Two sides, and why either alone proves nothing

The gate is a loop with a corpus in the middle, and both halves are load-bearing.

**The generator side is Java.** `MergeParityFixturesTest` runs the real, server-validated `Merger` over curated
scenarios and serialises each — base project, local ops, incoming ops, merged result — through the same
`WireCodec` the wire uses. A second generator, `HarvestParityFixturesTest`, contributes harder scenarios reusing
the topology the harvested EMFStore merge tests exercise. The corpus is **directory-as-truth**: several
generators contribute independently into `vellum-client-web/parity/merge/`, and a fixture is a file rather than a
row in a registry.

Crucially, that Java test does not only *write* the fixtures. It **fails when the merger's output drifts from the
committed bytes**, and regenerates only when asked:

```sh
mvn test -Dtest=MergeParityFixturesTest -Dvellum.parity.write=true
```

**The JS side replays them** against the real transpiled bundle and requires exact agreement.

Take either half away and the whole thing stops meaning anything. Without the generator-side assertion, a change
to the Java merger would silently rewrite the expectations the browser is measured against — the corpus would
track the code instead of pinning it. Without the JS side, the goldens would prove only that Java agrees with
itself.

> The corpus is not a set of expected outputs. It is a **contract between two compilers**, and each side has to be
> held to it separately.

## 2. Five runners, because "the engine works" is not the claim

The claim is that the engine works *where it actually runs*, and in the browser it runs behind several layers of
machinery that could each break it. So the same 20 fixtures are replayed five times, each through more of the
stack:

| Runner | Drives the engine | Adds |
|---|---|---|
| `run-parity.mjs` | As a direct call — `mergeJson` | The transpile itself |
| `run-parity-worker.mjs` | Through the Worker RPC boundary, under the per-workspace write lock | Serialisation across the boundary; asserts every merge held the lock |
| `run-parity-session.mjs` | Through the stateful session — `record` → `applyIncoming`, not one-shot merge | That the sync-loop verbs reach the same result, and that the base advances on merge and stays put on abort |
| `run-parity-store.mjs` | Through the offline client loop over async stores, then **reopens a fresh host over the same durable stores** | Store-flush ordering, and the crash-reload recovery contract |
| `run-parity-conflicts.mjs` | Through `conflicts` / `resolve` on a genuine hard conflict, then through a session with a schema on `parity/versions/` | The inbox verbs the browser facade exposes, and the merge of versions, which the fixtures without a schema do not reach |

They are separate CI steps rather than one, each with `if: !cancelled()`, because *which* layer diverged is the
question a red run has to answer. All five still fail the job.

The chain is the interesting part. A defect that shows up in the first runner is a transpile defect. One that
shows up only in the third is in the sync loop. One that shows up only after the store runner's reopen is in
recovery. The corpus never changes; the amount of machinery between it and the answer does.

## 3. Two guards on the corpus itself

Every runner prints `N/N fixtures agree`. That is exactly the output shape that makes a shrunken corpus
invisible: nineteen of nineteen and zero of zero both read as a tick.

So the shared loader refuses to hand over a corpus that has stopped being one. `loadFixtures()` throws unless the
corpus has **at least 19 fixtures** *and* still spans the required operation families — which is now **all eleven
`WireCodec` encodes**.

> A parity gate over a shrunken corpus reports a green that means nothing.

### A third floor, on value kinds — and it was the largest hole in the tree

The family list pins *operations*. It says nothing about the **values** those operations carry, and the corpus
turns out to be extremely concentrated there: **ten of the thirteen value kinds live in exactly one fixture
each.**

| kind | its only fixture |
| --- | --- |
| `d`, `l` | `attribute-double-formatting` |
| `t` | `attribute-instant-precision` |
| `bd`, `bi` | `attribute-arbitrary-precision` |
| `f` | `attribute-float-narrowing` |
| `b`, `sh`, `by` | `attribute-scalar-kinds` |
| `c` | `attribute-text-escaping` |

So deleting one ordinary-looking `attribute` fixture removes a kind. Measured, not imagined: deleting
`attribute-double-formatting` left the gate reporting **`31/31 fixtures agree ✓` and exiting 0**, with `d` and `l`
gone from the corpus entirely. The count floor passes at 31, and the family floor never noticed, because the
fixture's family is `attribute` and twenty-odd others supply that.

What that quietly costs is the whole of [the browser digest](the-browser-digest.md) §3. Eleven kinds crossed the
transpile boundary for the first time in that work and **three of them were broken** — `d` and `l` wrote text the
two runtimes disagreed on, and `t` could not be decoded in the browser at all. Each of those defects is caught
today only because a fixture still carries the kind.

`REQUIRED_KINDS` pins all thirteen, and it names kinds rather than fixtures on purpose: the corpus is free to move
`d` to a different fixture, rename one, or rewrite one. What it may not do is stop carrying the kind.

Both checks live in `load-bundle.mjs`, the one choke point all four fixture-driven runners share. That placement
is the design: a sixth runner gets the guard by loading fixtures, which is the only way to forget it that also
stops working.

### `map` was the seventh, and the corpus had never contained one

For most of this gate's life the corpus held **no `MapOperation` at all** — not a string-keyed map and not an
element-keyed one — so the family list was six because the corpus was six. Two fixtures now carry it, and they
were chosen for the harder of the two key shapes:

| fixture | what it holds |
| --- | --- |
| `map-element-keyed-disjoint-keys` | two puts at different **element** keys — soft merge, both survive |
| `map-element-keyed-same-key-conflict` | two puts at the **same** element key — 1 decision, `PreferLocal` |

The second is the one that pays. Key equality is over `ModelElementId` rather than over a string, so it is the
only fixture that takes an element-keyed map through the *conflict detector*; the merge reports one decision,
which a string-keyed fixture reaches by a different path.

The base is seeded with an entry rather than starting empty, for two reasons that both come from how this gate
works. The corpus compares the `base` encoding byte for byte as well as the merged one, so a pre-existing entry
puts the element-key wire form on **both** sides of the comparison; and it gives the same-key scenario a non-null
`oldValue`, which is the half of `MapOperation` a fresh insert never exercises.

**Why an element key and not a string key.** A map *value* that is a reference is a `MapValue` — `{ref:"<id>"}`.
A map *key* that is an element is a tagged **value** — `{k:"ref", v:"<id>"}` — because `WireCodec` encodes a key
with `encodeValue`, where an element id is simply the `ref` kind. Two edge kinds, two shapes; confusing them is
what left the engine-soak tier integrity oracle unable to detect a dangling map key for its whole life. This corpus now
holds the shape that tells them apart, through all five runners: **27/27 values, 27/27 bytes, 27/27 digests.**

Falsified three ways. Corrupting the merged element key to a different (valid) id fails the value stage and the
text stage. Corrupting only `mergedDigest` fails the digest stage at 26/27 while the other stages stay green —
which is the stages doing different jobs, not one of them missing something: the digest stage compares the
browser's hash against the JVM's recorded hash, so moving the project text does not move it. Deleting both
fixtures leaves 25, comfortably over the count floor of 19, and the family clause names what went:

```
merge-parity corpus no longer spans every operation family — missing: map
  (present: attribute, createDelete, featureMap, multiAttr, multiRef, singleRef)
```

### Then the last four, and one of them changed what the corpus says about the merger

`moveAttr`, `moveRef`, `moveFeatureMap` and `composite` followed in the next change — the four that had only ever
been driven in the browser torture tiers. Five fixtures over one seeded base, `orderedLists`:

| fixture | what it pins |
| --- | --- |
| `moveattr-reorder-vs-add` | a reorder and an append on one list — `[a,b]` + move + add ⇒ **`[b,a,c]`** |
| `moveref-concurrent-opposite-moves` | two sides reorder the same list differently |
| `movefeaturemap-reorder-vs-add` | the same shape over feature-map entries ⇒ `[n2,n1,n3]` |
| `composite-independent-merge` | a composite rebased whole against an unrelated edit |
| `composite-vs-conflicting-edit` | a conflict detected **through** the wrapper — 1 decision |

The base seeds **three** reference entries rather than two, and the reason generalises. A move over fewer than
two entries cannot express a reordering at all, so it is a no-op that still reports as driven; and over exactly
two, every move yields the same permutation, so two sides moving *different* values reach the same result and the
concurrent case passes by coincidence. **Three is the smallest list on which two moves can genuinely disagree.**

`composite-vs-conflicting-edit` is the one worth reading twice. A composite can survive a rebase while losing
half of what it wrapped, so the fixture checks the effect of *both* sub-operations: the conflicted `title` lands
on the local value under `PreferLocal`, **and** the untouched `tags` add still appears. A fixture reading either
one alone would pass on a half-applied composite.

> **`moveref-concurrent-opposite-moves` was written expecting a conflict and does not produce one.** Local moves
> `item` 0→2 and incoming moves `author` 2→0; the merger **composes** them, rebasing the second onto the first,
> and the head is `[author, b1, item]` — neither side's intended order, and **zero decisions**. That is a real
> semantic choice about concurrent reordering, it is not obviously the right one, and nothing else in the tree
> stated it. The fixture now pins it across the transpile boundary, and its description says what happens rather
> than what was expected.

Each of the four families was falsified by deleting its fixture and confirming the loader names that family and
only that family. Reversing the merged order inside `moveattr-reorder-vs-add` — the same three values, a
different permutation, still valid JSON — fails the value stage and the text stage, which is `ProjectDigest`
rule 3 in the corpus rather than in a negative control: **value-array order is semantic.**

The constant stayed `REQUIRED_` rather than becoming `ALL_`, even now that it is exhaustive. It states what the
corpus must not lose; being complete today is a fact about the corpus, not a claim the name makes. And the order
mattered: every entry was added **after** the fixture that satisfies it, because a name added in advance turns a
guard that fails into a guard that cannot pass, and the usual repair for that is to delete the name.

## 4. Freshness — the gate that stops a green describing code that is not in the tree

These harnesses consume a **prebuilt** artifact. A stale bundle means the parity corpus is agreeing with an
engine nobody is shipping, which is the most expensive way for this gate to be wrong: it fails at exactly the
job it exists for, and reports success.

So the loader refuses to continue when the bundle is older than its sources, and the sources it watches are the
three roots the transpile pom names **plus the pom itself** — because that pom's rewrite rules change what the
transpiler sees without any source file changing.

The placement has a history worth keeping:

> The check started next to the browser e2e harness. That left the Node torture tier and all five parity
> harnesses with no check at all — and it was not hypothetical: **the engine-soak tier ran green against a bundle two rebuilds
> out of date** while the browser tiers refused to start, because engine-soak loads the engine directly and never went
> near that harness.

Moving the rule beside the loader every consumer calls is what fixed it. An escape hatch exists for deliberately
running against an old build, and it downgrades the refusal to a warning rather than removing it; it is not
something to reach for to make a red go away.

## 5. Byte equality here, semantic equality there — and the correction

*This section said the parity gate compares bytes. It did not. The argument below is kept because it is the right
argument; what changed is which half of it was true.*

A golden fixture is a claim about a serialisation produced by a specific codec from a specific merge, so byte
equality is the strongest available statement and the transpile is exactly the thing that might change it. A
converged replica, by contrast, legitimately differs byte-wise from another replica that applied the same
operations in a different order, because unordered feature-map key insertion order is apply-order-dependent —
so comparing bytes there reports correct merges as divergences.

**What was actually running was the value comparison on both sides.** Every runner — `run-parity.mjs`, the
worker, session and store runners, and `runner.ts` — parses the engine's output with `JSON.parse` and walks the
two structures; the store runner's `jsonEqual` is `JSON.stringify(a) === JSON.stringify(b)`, which re-renders
both sides with JavaScript's formatter and agrees for the same reason. Parsing normalises number formatting, so
`1.0E21` and `1e+21` compare equal. The gate was asserting *the two engines reach the same model*, which is real
and useful, and is not what "byte-for-byte" says.

It was found by [the browser digest note](the-browser-digest.md) §6, from the other direction: a fixture added to
expose a `Double.toString` divergence produced visibly different text and the gate printed `20/20 ✓`. The
divergence was real — `1.0` against `1`, `4.9E-324` against `5e-324` — and had been invisible for the whole life
of the gate.

`run-parity.mjs` now runs a **second stage** that compares the engine's raw output text against the golden's
`expected` text, sliced from the file without parsing it, with any known divergence declared and checked in both
directions. The other four runners still compare values only; that is a deliberate split, since they exist to
exercise runtime layers rather than serialisation, and one text comparison is enough to hold the property.

**The divergence itself is fixed at the source.** `WireCodec` carries a double as the decimal string of
`Double.doubleToLongBits` and a long as its own decimal string, so the wire form no longer passes through either
runtime's floating-point formatter, and the text stage reports 20/20 with an empty divergence list. So this
section's title is true again for the first runner — and it is worth being precise about what that cost to find
out, which was one fixture and a willingness to disbelieve a green.

The latent brittleness the old text predicted is therefore live for the first time, and it was a good prediction:

> The text stage holds **only because the fixtures do not exercise cross-order feature insertion.** A fixture
> that did would make the text comparison fail on a correct engine. As the corpus grows, that is the failure to
> expect first — and it now has a check that can actually produce it.

## 6. The mirror, and the diagonal nobody covers

Each runner *mirrors* the browser runtime rather than importing it — the loopback, host, client, lock and store
code is reimplemented in the harness, deliberately, so the gates run from a fresh checkout with no TypeScript
build. The comparison logic in the first runner makes the same trade.

That buys a real property. It also creates one nobody has closed. Lay out what runs against what:

| | Real transpiled engine | Faithful fake engine |
|---|---|---|
| **Real TypeScript runtime** | Tiers browser-storage / multi-process — real Chromium, but a handful of scenarios | The client-web unit suite — fine-grained, no real engine |
| **Mirrored TypeScript runtime** | **The parity gates** — 20 fixtures, value-exact on all five, text-exact on the first | — |

Each cell is a real proof. The diagonal is what is missing: **no gate runs the 19-fixture corpus through the real
TypeScript runtime and the real engine at once.** The parity harnesses buy exactness at the cost of a
mirror; the browser tiers buy the real runtime at the cost of fixture granularity; the unit suite buys detail at
the cost of the engine.

This is a gap and not a defect — every claim any of them makes is true — but it is the shape a future divergence
would hide in. If the mirrored runtime drifts from the shipped one, the parity gates keep passing against a
runtime nobody runs, and the tier that would notice is the one that only exercises a few scenarios.

## 7. Running them

```sh
# The one artifact all five consume. Freshness fails, not skips, if this is behind its sources.
mvn -B -Pweb-engine-mergecore -pl vellum-engine-mergecore package

node vellum-engine-mergecore/parity/run-parity.mjs
node vellum-engine-mergecore/parity/run-parity-worker.mjs
node vellum-engine-mergecore/parity/run-parity-session.mjs
node vellum-engine-mergecore/parity/run-parity-store.mjs
node vellum-engine-mergecore/parity/run-parity-conflicts.mjs
node vellum-engine-mergecore/parity/run-parity-conformance.mjs   # a different corpus -- see §8
```

All five run in the `transpiled-engine` workflow on every pull request, alongside the engine-soak harness
they share a substrate with. The whole set is about two seconds; the workflow is separate from the browser e2e
one because the prerequisites barely overlap, so it runs in parallel and costs no wall clock.

**Adding a fixture** means adding a scenario to one of the Java generators and regenerating with
`-Dvellum.parity.write=true` — not hand-writing JSON. A hand-written golden is an expectation someone believed,
where every other one is an output the validated merger produced.

## 8. A sixth runner, over a different corpus: metamodel conformance

`run-parity-conformance.mjs` is not one of the five above and does not share their corpus. It belongs here
because it exists for the same reason and answers to the same risk.

ADR 0019 slice 6 gave the browser a conformance validator without writing one: the rules live in one
transpilable Java class over a *data* projection of the metamodel, the EMF side produces that projection, and
both runtimes run that class over that data. So there is no second implementation to diverge **in the source** —
which is exactly the position the merge engine is in, and exactly why that is not enough. What is left is the
compiler, and the compiler has already been caught once: J2CL's `Double.toString` defers to JavaScript's
algorithm, so `1.0` came out as `1`.

The conformance validator is the same shape as that failure. Its type checks are `instanceof` over a closed set
of boxed types, and its messages embed the expected kind and the value's — so a divergence would show up as a
message that reads almost right. `ConformanceParityFixturesTest` generates eight goldens chosen for that: every
scalar kind holding a correct value, every scalar kind holding a wrong one, numeric boundaries
(`Long.MAX_VALUE`, `1.0e21`, `BigDecimal`), enum membership, bounds, references including a legal **subtype**
reference, undeclared features and abstract types, and the two deliberate under-reports a validator that had
quietly lost a check would get wrong.

The runner enforces the same corpus polarity rule §3 states, for the same reason: a corpus of only violating
cases is satisfied by a validator that reports everything, and one of only clean cases by a validator that
reports nothing.

Regenerate it with `mvn test -pl repository-core -Dtest=ConformanceParityFixturesTest -Dvellum.parity.write=true`.
