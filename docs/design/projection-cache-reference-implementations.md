# Design note — Reference implementations for cached projections

**Status:** phases 1–6 built; **six of the seven options are classes** and the seventh is A, the guarded replica itself (the published page's framing — keep the two agreeing); three audits run — cards vs code, options vs each other, and this note vs the code ·
**Scope:** how to ship the follower's caching options as code an adopter can depend on rather than as prose they
must reimplement — where each piece lives, what it must guarantee, and which options are worth implementing at all ·
**Related:** [read-only-model-followers.md](read-only-model-followers.md) (the pattern and its measured costs),
[**Where the Cache Goes**](../published/where-the-cache-goes.html) (the seven options),
[../adr/0004-offline-client-kit.md](../adr/0004-offline-client-kit.md) (the neutral kit and its conformance TCK),
[../adr/0008-framework-neutral-model-mapper-seam.md](../adr/0008-framework-neutral-model-mapper-seam.md),
[../adr/0009-non-emf-mapper-targets-and-the-live-edit-crdt-boundary.md](../adr/0009-non-emf-mapper-targets-and-the-live-edit-crdt-boundary.md).
**Grounded in** `clientkit/testkit/{AclGatewayContract,RepositoryGatewayContract}.java` (the TCK precedent),
`clientkit/files/LocalBlobCache.java` (the only cache in the kit today),
`client/SynchronizationController.java` (`applyRaw`, and why a span is applied as recorded),
`vellum-sdk-emf-sample/…/{ModelFollower,BufferedProjectionCeilingBenchmark}.java`.

## The question

> A developer wants to adopt one of the cached projection patterns. What should we give them, beyond a page that
> describes seven of them?

## The short answer

**Build two implementations, one seam, and one oracle — not seven implementations.**

The seven options exist because keeping an EMF projection in step with a feature map is expensive. That cost is
real and it is also unusual: measured against an ordinary metamodel it is 40× smaller and flat in model size
(read-only-model-followers.md §"Caching a follower"). Shipping seven reference implementations would hand adopters
a decision tree that our own measurements mostly retire, and would commit us to maintaining six things most of them
should not use.

What an adopter cannot easily write themselves is not the cache. It is **the proof that the cache did not
silently diverge from the replica**, and the lock discipline that keeps readers from stalling. Those are the
deliverables.

## What exists today

Worth stating plainly, because the gap is larger than it looks from the published page:

| Artefact | What it is | Reusable? |
|---|---|---|
| `ModelFollower` | The follower — checkout once, tail deltas, fetch off-lock, replay under the write lock | **Sample code.** Not in the kit, no API stability. For EMF objects the kit has `EmfFollower` since |
| `ReadOnlyFollowerTour` | Three followers against a live server, with assertions | Teaching artefact |
| `FollowerDelayProbe` | Staleness-versus-stall diagnostic | Diagnostic |
| `BufferedProjectionCeilingBenchmark` | A lockstep D+F pair, driven to saturation | **Explicitly not a component.** Its own javadoc says a real D+F follower needs version stamping, failure handling and a reader path, none of which it has |
| The other three benchmarks | Cost, memory and shape measurements | Measurement |

So **none of A–F is implemented as reusable code**. Every adopter starts from the page.

> *As of phase 6, this section describes the starting position, not the current one.* B, C, D, F and D+F are
> shipped classes and E is a base class plus twenty lines of your own — nothing is left in the state described
> above. The phase list below, and §"What phase 6 settled", are the current inventory; the published page's
> "What ships, and what you write yourself" table is the reader-facing version of the same thing.

## Option 1 — Ship them as sample code

Beside `ModelFollower` in `vellum-sdk-emf-sample`, following the `ReadOnlyFollowerTour` convention: a runnable
narrative that asserts its own claims and prints a transcript.

- **For:** no API commitment; free to be opinionated and metamodel-specific; the tour convention is already how this
  repository teaches a pattern, and it is executable documentation rather than prose.
- **Against:** it is copy-paste. A defect found later reaches nobody who copied it — and the defect this pattern
  invites is a reader stall or a silent divergence, neither of which an adopter will attribute to us.

## Option 2 — Ship them as kit API

Neutral options in `repository-clientkit`, EMF-specific ones in `repository-clientkit-emf`. `LocalBlobCache` is the
precedent: a cache that lives in the kit because every client needs the same one.

- **For:** adopters get fixes; the types can be conformance-tested; it is where ADR 0004 says shared client
  machinery belongs.
- **Against:** API surface is a promise. Committing to `LazyProjection`, `DoubleBufferedProjection` and
  `BufferedIncrementalProjection` means maintaining three types whose measured value is confined to metamodels with
  feature maps.

## Option 3 — Ship a seam and a conformance contract, and no implementation

This repository already has the machinery. `AclGatewayContract` in `repository-clientkit-testkit` is an abstract
JUnit class stating the behaviour every `AclGateway` must satisfy; `HttpAclGatewayConformanceTest` extends it, and
the same cases pin the in-memory fake and the production gateway to identical behaviour. The projection equivalent
writes itself:

> For any projection cache, a read at version *N* returns exactly what a rebuild from the neutral replica at
> version *N* returns.

- **For:** it is the highest-value, lowest-commitment piece, because it catches the one failure that matters and
  cannot be caught by inspection.
- **Against:** on its own it hands an adopter a test and no code.

## The considerations that actually decide

### The oracle matters more than the cache

Options C and F rebuild the projection from the replica, so they **cannot** drift. Options D, D+F and E are
*stateful*: they mutate a projection in place and nothing checks it still corresponds to the replica.

This is not hypothetical. `SynchronizationController.applyRaw` documents why a span must be applied exactly as
recorded and never canonized first — canonizing can annihilate an index-bearing pair that was not a no-op, and
silently diverge the replica. A stateful projection has the same exposure one layer up, with no equivalent warning
attached.

So any stateful reference implementation ships with **rebuild-and-compare verification**: always-on under test,
sampled in production, cheap to enable when a bug is suspected. That harness is shared by every stateful option and
is worth more than any one of them. It is also exactly what the published page already tells readers to do for
option E — "with the rebuild-and-compare check alongside it" — without giving them anything to do it with.

### The measurements collapse most of the tree

E, F and D+F exist to avoid a throughput ceiling. On an ordinary metamodel that ceiling is 168,000–190,000
operations per second against a feature map's 3,600–4,500, and a realistic change package costs 0.4–0.7 µs per
operation to apply to a live projection. There is nothing to design around. Building all seven would be building
six answers to a question most adopters do not have.

### The neutral/EMF split is forced, not stylistic

- **A, B, E** are metamodel-neutral — they cache query results or derived structures over the neutral replica.
  They belong in `repository-clientkit`.
- **C, D, F, D+F** call `EmfModelMapper.toResource`; D, F and D+F additionally mutate `EObject`s. They belong in
  `repository-clientkit-emf`.
- **Neither can go in `repository-core`**, which is framework-free and transpiled to JavaScript for the browser
  tier. Putting an EMF projection in the neutral kit would breach ADR 0008/0009 as well.

### Thread-safety is the part adopters get wrong, and it is shared

`Project` implementations are not thread-safe, so the applier and the readers must be separated, and the write lock
must cover the replay and *not* the fetch. That discipline is metamodel-independent and already correct in
`ModelFollower`.

It is also the part that is easy to get wrong while looking right. The first version of `ModelFollower` in this
repository held the write lock across two network round-trips; the probe measured a **~90 ms reader stall** where
the correct scoping gives 3.7 ms. An adopter writing a projection from the page would reproduce exactly that, and
would have no probe to notice it with. A reference implementation should inherit the discipline rather than restate
it.

### Not everything generalises

- **B (version-keyed memo)** is genuinely generic: versions are immutable and the follower's stamp is monotone, so
  invalidation is free. About thirty lines, no metamodel knowledge, trivially contract-testable.
- **E (incremental index)** is *not* generic. The index is over the application's own queries; what a kit can offer
  is the invalidation scaffolding and the verification harness, not the index.
- **D (live projection)** is mostly mechanism and generalises per binding.

Shipping B as API and E as a documented pattern is not an inconsistency — it is the difference between them.

*Phase 5 sharpened this.* The scaffolding-not-the-index line held, but the scaffolding turned out to be larger and
more general than expected: `IncrementalProjection` is the shared mechanism behind D, E **and** D+F, not a
concession made for E. What is left of an option-E implementation once it is subtracted is `derive` and `fold` —
which is exactly "the index", and exactly what a kit cannot know.

### Testing: reuse what is already here

The repository has a torture-harness tier (random operation streams, convergence oracles, shrinking) and the
merge-parity fixture corpus. A projection implementation wants the same treatment: generate random spans, apply
them to replica and projection, assert equality against a rebuild at every version. The four existing benchmarks
then serve as regression guards on cost, not just as one-off measurements.

## Recommendation

Phased, each phase independently useful:

1. ~~**A `ProjectionCache` seam plus `ProjectionCacheContract`**~~ — **built.**
   `clientkit/projection/ProjectionCache.java` is the seam; `clientkit/testkit/ProjectionCacheContract.java` is
   the contract and `clientkit/projection/RebuildingProjectionCache.java` is the oracle it compares against —
   which phase 1 built in the testkit and phase 5 moved into the kit, because it is also option C. See §"What
   phase 1 settled" below, and §"The third audit" for what that move should have dragged with it.
2. ~~**`VersionKeyedMemo`** in `repository-clientkit`~~ — **built.** Option B, contract-conformant, and it earns
   its place by doing the two things a hand-rolled memo gets wrong. See §"What phase 2 settled".
3. ~~**`LiveEmfProjection`** in `repository-clientkit-emf`~~ — **built.** Option D, on `GuardedReplica`, with
   `verify()` and `samplingVerifier`. See §"What phase 3 settled".
4. ~~**A `ProjectionTour`** in the sample covering both end to end, with the existing benchmarks wired as regression
   guards.~~ — **built.** `vellum-sdk-emf-sample`'s `ProjectionTour` runs both against one real loopback server, and
   the regression guards turned out to be counters rather than thresholds. See §"What phase 4 settled".
5. ~~**Leave C, F, E and D+F as documented patterns**, with `BufferedProjectionCeilingBenchmark -Dshape=` as the
   tool for deciding whether you are in the minority that needs them.~~ — **built, and then the list emptied.** C's
   mechanism turned out to be already written (and C itself was finished afterwards as `LazyEmfProjection`), E
   turned out to be mostly shippable after all, F was built once its justification for being a pattern was found
   to be false, and D+F went the same way one phase later. See §"What phase 5 settled" and §"What phase 6
   settled".
6. ~~**Build D+F**~~ — **built.** The last one, and the one whose "leave it as a pattern" reasoning had survived
   two audits before turning out to rest on a step the option does not perform.
   `BufferedIncrementalProjection` (`repository-clientkit`) and `BufferedIncrementalEmfProjection`
   (`repository-clientkit-emf`). See §"What phase 6 settled".

## The structural snag — resolved

`ModelFollower` was sample code, so a kit-level projection would have had nothing versioned to attach to. The
discipline is now `clientkit/projection/GuardedReplica`, and the sample's follower is one of its callers rather
than the only copy of it.

**What made this more than a file move** is that the mistake it guards against is an *ordering* mistake, and
ordering is exactly what an API can own. The transport varies — HTTP, Hessian, in-process, a test double — so
`advance` takes the fetch as a callback:

```java
replica.advance(base -> {
    VersionId head = client.headOf(projectId, branch);          // round-trip 1
    if (head.equals(base)) { return Span.upToDate(); }
    return new Span(head, client.getChanges(projectId, base, head));  // round-trip 2
});
```

Whatever that callback does happens with **no reader lock held**, under the applier lock so the base cannot move
underneath it, and only the replay that follows takes the write lock. The bad version — the one that shipped here
first and cost a ~90 ms reader stall instead of 3.7 ms — is not expressible through this API, because no method
hands out the reader lock across a fetch.

**Three decisions the promotion forced**, none of which was obvious from the sample:

- **Projections advance inside the write lock; version listeners fire outside it.** A reader must never see a
  projection at a different version from the replica it was derived from, so the fan-out is part of the atomic
  step. The consequence is that `onAdvanced` sits on the reader-stall path — which is precisely what pushes an
  implementation from "apply the span to the live projection" (D) to "do the work on a background thread and swap
  under the lock" (F, D+F). The difference between those options is latency, not total CPU, and now the API says
  so.
- **`readProjection` exists** because calling `ProjectionCache.projection()` directly races the applier: a
  projection that recomputes on read touches the replica while doing it. The safe path had to be the easy one.
  *Phase 6 found its one exception.* `BufferedIncrementalProjection` holds two buffers behind locks of their own,
  and the replica's read lock says nothing about them — so that option supplies its own `read` and its javadoc says
  `readProjection` is not sufficient. It is the only one of the seven for which that is true, which is worth
  knowing before a reader assumes the guard covers everything hanging off it.
- **`Span.upToDate()` is a value, not a null.** The overwhelmingly common outcome of a pull is "already at head",
  and that path must not advance, must not notify and must not be a special case the caller can forget.

Every ordering claim is pinned by a positive assertion — a reader that must *complete* while a fetch is in
flight, a projection that must already see the advanced replica. Negative timing assertions ("the reader did not
finish within 100 ms") are the flaky kind and get deleted by whoever is on call when they misfire.

## What phase 1 settled

Building the seam answered the first two open questions, and writing the contract is what answered them — both
looked like matters of taste until there was a test to satisfy.

**One seam covers both groups.** A version-keyed memo and a live typed projection are both *a value derived from
(replica, version)*, and both fail the same way: by not corresponding to the replica. `ProjectionCache<T>` is
generic in the derived value, so a memo over a neutral query and an EMF resource implement the same four methods
from different modules. A memo over several queries is several caches, one per query — not a reason to widen the
interface.

**`verify()` belongs on the seam.** The argument that settled it is that a stateful implementation which cannot
answer "am I still correct?" is one whose failure mode is a wrong answer served indefinitely. Answering is part of
being an implementation, not part of being tested, and production sampling needs it on the interface. Rebuilding
implementations return empty and say why in one line.

The safeguard against that becoming a rubber stamp is that the contract **does not consult `verify()`** when
checking correctness — it compares against an independent derivation. `DriftDetectionTest` pins both halves: a
cache that silently drops deletes fails the contract, and so does one that drops deletes *and* claims in
`verify()` to be fine.

**The contract is fault-injection tested**, which is the part that makes it worth extending. A conformance contract
every implementation passes proves nothing until it has been watched failing on one that deserves to, so
`DriftDetectionTest` defines a deliberately-wrong cache — correct for attributes, creates and references, quietly
wrong for deletes — and asserts the oracle catches it. Same discipline the engine-soak tier torture harness applies to its
shrinker. (It lives in the testkit's *own test sources*, not on its published surface: it is a proof that the
contract bites, not a fixture adopters can reach for.)

**One hook the neutral contract cannot supply itself:** `assertProjectionsEqual`. A neutral query result compares
with `equals`; an EMF `Resource` does not, so the EMF binding in phase 3 must override it with a structural
comparison. That is the one place this contract admits it does not know what equality means for a typed projection.

## What phase 2 settled

**Options B and C share a mechanism.** Writing the memo surfaced something the seven-option page obscures: a
version-keyed memo and a lazy projection both invalidate on "the version moved" and recompute on the next read.
They differ in what they hold and where they live, not in how they work. A naive `VersionKeyedMemo` would have
been `RebuildingProjectionCache` — then still the testkit's oracle — with a different name, so the question phase 2
actually had to answer was *what does a production memo do that the oracle deliberately does not?*

> **That question contained a trap, and this note walked into it three phases later.** Phase 5 promoted that very
> oracle into the kit as option C — a production cache — without revisiting either half of the answer below.
> See §"The third audit".

Two things, and both are failure modes an adopter meets only under load:

- **Single-flight recompute.** A follower serves many readers under a shared read lock, so the instant a version
  lands, every reader in flight sees a stale memo at once — and the obvious implementation recomputes once per
  reader. `VersionKeyedMemo` recomputes once per *version*: the hit path is lock-free (two volatile reads), and
  the miss path is single-flighted through a monitor with a double-check, so the losers take the winner's value.
  Pinned by a test that releases twenty readers from a barrier onto a freshly-invalidated memo and asserts one
  evaluation.
- **Telemetry.** The advice attached to this option is "start here and measure", and a memo with no hit rate is
  not measurable. `stats()` reports hits, recomputes and single-flight waits, and every read lands in exactly one
  of the three — asserted, because a counter that double-counts is worse than no counter.

**Invalidation stays off the applier thread.** `onAdvanced` records the new version and returns; nothing is
evaluated until a reader asks. That is what makes option B free on the write path, and it is asserted directly
(a hundred advances with no read evaluate the query zero times).

**A memo's `verify()` has real content**, unlike the oracle's. The oracle retains nothing between reads, so it
cannot drift and its self-check is vacuous. A memo holds a value *across* reads, so its one failure mode is
serving an answer the replica no longer supports — which `verify()` catches by re-evaluating and comparing. The
test simulates the realistic cause: a replica mutated without `onAdvanced` being called.

## What phase 3 settled

**The incremental apply needed no new code.** `EmfProject` is a `Project` implemented over a live `XMIResource`,
so a neutral operation applied to it mutates EMF directly — the same seam the editing client already uses. Option D
replays a span through exactly the machinery the rest of the system replays it through, rather than a second
implementation that could disagree with the first. That is worth more than the ~60 lines it saved.

**The `assertProjectionsEqual` hook was needed exactly where phase 1 predicted.** An `XMIResource` has no value
equality, so the neutral default would have compared object identity and passed trivially. The EMF binding
overrides it to map both sides back through `EmfModelMapper.toProject` and compare there — a structural comparison
of what the models mean, which tolerates the EMF object identity differences that are expected (one side was just
built, the other has been mutated forty times) while catching a difference in an attribute, a reference or the
element set.

**And the contract found a bug in itself.** On first run, four of the seven cases failed — and the cause was in
the contract's own span generator, not in the projection. It deleted an element without first removing the
references pointing at it, leaving a dangling reference that the three layers then resolved three different ways:

| layer | what it did with a reference to a deleted element |
|---|---|
| neutral replica | kept the dangling id — `removeElement` does not scrub inbound references |
| `toResource` rebuild | silently skipped it (`if (target == null) continue`) |
| live EMF projection | `EcoreUtil.remove` detached the target but left the inbound cross-reference, and the mapper then minted a fresh UUID for the now-id-less object |

None of those is wrong on its own, and none of them is a projection bug. The span was ill-formed: Vellum's merge
reconciliation exists precisely to keep delete-vs-reference out of real change packages, so a contract generating
one was testing a case the system never produces and cannot answer consistently. The generator now emits the
reference removes before the delete, and orders index-sensitive operations so their indices are valid against the
pre-span state.

That is the contract working in an unexpected direction — the first implementation whose semantics differ from the
oracle's found an unstated assumption in the oracle's fixture. Worth noting for phases 4–5: a new implementation
failing this contract is not yet evidence that the implementation is wrong.

## What phase 4 settled

**The regression guards had to be counts, not times.** The phase list asked for "the existing benchmarks wired as
regression guards", and the straightforward reading — assert a throughput floor — is the one thing the measurements
in this repository say not to do. The numbers behind `where-the-cache-goes.html` needed per-mode forks and
median-of-windows because throughput on a shared machine moves 80–106% between runs, and an earlier version of that
harness produced a confident 15–25% figure that was an ordering artifact. A tour asserting "the memo must be 20×
faster" fails on a loaded CI box and proves nothing on a quiet one.

Every claim those benchmarks measure in nanoseconds has an exact integer shadow, and that is what the tour asserts:

| the benchmark's claim | the tour's guard |
|---|---|
| a memo amortizes an O(model) query across reads | evaluations == versions read, whatever the read count |
| invalidation costs nothing on the applier thread | a commit raises the version without raising the evaluation count |
| option D applies rather than rebuilds | `operationsApplied() == span.size()` |
| ...and keeps applying, rather than degrading to a rebuild | the `XMIResource` is the same object it was at cold start |

The timings are still printed — 20,000 reads of a 205-element aggregate came out at 7 ms memoized against 365 ms
unmemoized on this machine — but nothing asserts them.

**Registration has a window, and the kit does not close it.** Building a projection from the replica and then
registering it are two calls, and a span landing between them is applied to neither copy: the projection is born
stale and stays that way. The tour closes it by doing both inside one `follower.read(...)`, since the applier takes
the write lock to replay and therefore cannot be running:

```java
VersionKeyedMemo<Shelf> memo = follower.read(replica -> {
    VersionKeyedMemo<Shelf> m = new VersionKeyedMemo<>(replica, ProjectionTour::shelfOf);
    follower.register(m);
    return m;
});
```

That works, but it is a discipline an adopter has to know about — exactly the category of mistake `GuardedReplica`
exists to make unexpressible. A `registerNew(Function<Project, ProjectionCache<?>>)` on `GuardedReplica` would do
it in one call and leave no window to miss. Not built in phase 4, because it changes committed kit API on the
strength of one sample; **built in phase 5**, and the tour now uses it.

**`samplingVerifier` reports off both locks, which means its answer is not a snapshot.** That is the right default
— a verification under the write lock stalls every reader for a full rebuild — but it has a consequence phase 3 did
not state: a span landing mid-verification leaves it comparing a live model at version N+1 against a rebuild
straddling both, so a false report is possible. The fix is not to move the sampler; it is to treat its complaint as
a reason to investigate, and to re-check definitively under the read guard:

```java
Optional<String> definitive = follower.read(ignored -> projection.verify());
```

which costs the *applier* a little staleness and costs readers nothing. The tour uses that form for every assertion
it makes about drift and the sampler's form only for the production-posture scene, and says so in its transcript.

**The tours now share a server and a model.** `SampleServer` and `SampleCatalog` were lifted out of
`ReadOnlyFollowerTour` so both tours bootstrap identically — "a commit costs one operation against 205 elements"
and "the projection applied one operation instead of rebuilding 205" are the same measurement from two sides, and
two copies of the builder would have quietly stopped being comparable.

## What phase 5 settled

Phase 5 was written as "leave the rest as documented patterns". Building it moved two of the four out of that
list, and left the other two there for a better reason than the one originally given.

**The mechanism behind option C was already written, in the wrong module.** `RebuildingProjectionCache` was built
in phase 1 as the contract's oracle and lived in `repository-clientkit-testkit`, which is where fakes and contracts
belong — but it is not a fake. Derive on read, throw away on advance, with no EMF anywhere in it. Any adopter whose
replica advances rarely relative to reads, or whose projection is read rarely relative to advances, wants exactly
that mechanism and would have had to depend on a test kit to get it. It is now
`repository-clientkit/projection/RebuildingProjectionCache`, and the testkit imports it for the oracle role. Being
the oracle and being a real cache are the same property seen twice: it cannot drift because it holds nothing across
an advance that could drift.

**Option E is not shippable, but nine-tenths of it is.** The note argued that a kit can offer "the invalidation
scaffolding and the verification harness, not the index". `IncrementalProjection` is that, and it turned out to be
the shared mechanism behind *every* stateful option rather than a concession made for E:

```java
protected abstract T derive(Project replica);                              // the cold start — and the oracle
protected abstract void fold(T projection, VersionId head, List<AbstractOperation> span);
protected Optional<String> difference(T expected, T actual);               // defaults to value equality
```

Everything else — the version stamp, `projection()`, `onAdvanced`, the counters, `samplingVerifier`, and the
definition of `verify()` — is inherited. The consequence worth stating is not the line count. It is that
**`verify()` is now `derive` compared against the folded value, and a subclass cannot have one without the other**.
You may only fold forward if you can also say what the answer should have been. That was previously a discipline
the page recommended; it is now a shape the type system enforces.

The proof that it generalises is that `LiveEmfProjection` was refactored onto it and all fourteen of its tests
stayed green without modification. Option D and option E — one EMF-specific and one metamodel-neutral, in different
modules — differ only in `derive`, `fold` and `difference`. `NameIndexConformanceTest` is an entire option-E index
in about twenty lines, and it passes the same seven contract cases as the memo, the oracle and the live EMF
projection.

**That was not the same thing as shipping option C, and this note said so on both sides at once.** The published
page defines C in group two — *"build the EMF resource on demand, cache it, stamp it with the version it came
from"* — and the module rule above places it in `repository-clientkit-emf` because it calls `toResource`. Phase 5
nonetheless declared C shipped and pointed at a neutral class with no EMF in it. Both statements sat in this
document, three sections apart, contradicting each other.

What had actually shipped was the *mechanism* C is built from. An adopter following the page to option C got a
class that made them supply this themselves:

```java
new RebuildingProjectionCache<>(replica,
    p -> mapper.toResource(p, metamodel, mapper.newResourceSet(metamodel), URI.createURI("projection.xmi")))
```

— against option D's `new LiveEmfProjection(replica, metamodel, at)`. The asymmetry was the tell. `LazyEmfProjection`
in `repository-clientkit-emf` now closes it, composing the neutral mechanism rather than reimplementing it, and
both options materialize through one shared `EmfProjections.materialize` so they cannot drift apart in how they
build a model.

It also closed a coverage hole nobody had noticed. The mechanism was contract-tested with a *neutral* deriver, and
the EMF materialization was contract-tested by *option D* — but a rebuilding cache over an EMF resource, which is
exactly what the page tells option C readers to build, was exercised by nothing.

**And writing its tests corrected a claim about option C.** The first version asserted that a missed span "cannot
make this projection wrong" because the next read rebuilds. It fails: invalidation is driven by the version stamp,
not by watching the replica, so a projection that is never told does not notice. The true statement is narrower and
more useful:

| a span reaches the replica but not the projection | option C | option D |
|---|---|---|
| what it serves | a faithful materialization of the version it last heard about | a hybrid — some elements advanced, some not, a state the model was never in |
| what `version()` says | that older version, correctly | the new version, wrongly |
| what notices | the stamp, immediately | only a rebuild-and-compare |

Stale and visibly so, against wrong and silent — the same distinction the follower draws when the repository goes
away. C is not immune to being forgotten; it is immune to being *incoherent*.

**What was left as a pattern here was F and D+F — and the reason given was false for both**, in the same way and
for the same underlying mistake: this note assumed each of them made a copy, and neither does.

**F copies nothing.** It *re-derives*, which is what the generic deriver already does. That correction is what made
F small enough to build, and it has since been built: `BufferedProjection` in `repository-clientkit` and
`BufferedEmfProjection` in `repository-clientkit-emf`. See §"What building F settled".

**D+F copies nothing either**, which took one audit longer to notice because "double-buffered" sounds like a copy.
Both buffers are materialized independently at cold start and each is then fed every span — "the accumulated result
of every span ever applied to it", as the page has always said. There is no duplication step to make neutral or
generic. It has since been built: `BufferedIncrementalProjection` in `repository-clientkit` and
`BufferedIncrementalEmfProjection` in `repository-clientkit-emf`. See §"What phase 6 settled" for the thing that
*is* hard about it, which none of the three drafts of this paragraph had named.

`BufferedProjectionCeilingBenchmark -Dshape=` remains the tool for deciding whether you need either.

**`registerNew` closes the window phase 4 found.** Building a projection and registering it were two calls, and a
span landing between them left the projection born stale — the stateful options' silent-drift failure, arriving
before the first read. `GuardedReplica.registerNew(factory)` runs the factory under the read lock, which excludes
the applier's replay without excluding other readers, and subscribes before releasing. Materializing a large
projection therefore costs the applier a little staleness and costs readers nothing, which is the right way round.

The test for it is worth describing, because a concurrency test that passes proves very little on its own: it
starts an applier, waits until that thread is confirmed *parked* while the factory is still running, and only then
returns. Injecting the naive build-then-register implementation makes it fail with `applier never parked; it is
TERMINATED` — the applier sailed through the window. Without that thread-state wait the test would have passed
against the broken version too.

## What the option-card audit found

Prompted by the option C mismatch, every other card on the published page was checked the same way: what the card
says the option *is*, what this note claims ships for it, and whether the shipped thing does that. Four more
discrepancies at the time, of three kinds — and a fifth, in this note's own reasoning, found only when the
option it excused was finally built — none of them a bug in shipped code, all of them documentation that had drifted
away from what got built.

| card | what was wrong | kind |
|---|---|---|
| **B** | The card sketched a `Map<Key(query, version), Object>` with a bounded LRU. `VersionKeyedMemo` is deliberately one memo per query with no map and no eviction — and the page still told readers to build the map and choose a size bound they do not need. | page describes a design that was considered and rejected |
| **D** | The card lists the recorder-echo hazard under "Also carries". `LiveEmfProjection` materializes into a resource set of its own, so nothing is listening and the hazard does not apply — but the class says so nowhere, and a reader of the card cannot tell whether it inherits the problem. | shipped code is *better* than the card, silently |
| **E** | The card advises adding "a debug mode that rebuilds the index from scratch and compares". `IncrementalProjection` makes that mandatory rather than optional. The card understates what shipped. | page predates the scaffolding |
| **F** | This note justified leaving F as a pattern because "making a spare copy is neither neutral nor generic". F does not copy — the page's own text says C and F *rebuild*. The justification was true of D+F and of the measured-out deep-copy variant, and false of F. | this note's reasoning, not the page's |
| **D+F** | *Found one phase later, and by then this note had asserted it three times, including in the row above.* The same justification was kept for D+F on the grounds that it was "true of D+F" — and it is not. The page says each buffer holds "the accumulated result of every span ever applied to it": both are materialized independently and each is fed every span, so there is no duplication step at all. See §"What phase 6 settled". | this note's reasoning, not the page's |

Two counting errors came out of the same pass: the page said "the six options" and listed "C, D and F" as three
competing answers, while the section immediately below said "these four" — D+F was added as an option after that
framing text was written and nothing went back to reconcile it. (The standfirst's "six places to put a cache" is
right as written: A is the no-cache baseline, so there are seven options and six caches.)

**The pattern worth naming.** Three of the four are the same failure as option C's: the page was written first, the
code was written second, and where the code made a *better* decision than the page's sketch nobody went back to
change the page. That failure is invisible from either side alone — the code is right, the page is coherent, and
only reading them against each other finds it. It is also the failure a conformance contract cannot catch, because
the contract tests implementations against each other, not against prose.

## What building F settled

**F is the first implementation that does not satisfy the contract, and that is the point.**
`ProjectionCacheContract` asserts that the projection equals a fresh derivation *the instant the advance returns*.
F deliberately does not: an advance leaves readers on the finished value and schedules the next one. It would fail
`projectionMatchesAFreshDerivationAtEveryVersion` and `projectionTracksTheVersionItWasAdvancedTo`, not through a
defect but through doing exactly what it is for.

That is a better account of why F is different from C, D and E than either justification this note previously
offered. The contract encodes *synchronous* correspondence; F trades it for never making a reader wait. So the
contract grew one hook:

```java
protected void settle(ProjectionCache<T> cache) { }   // synchronous by default
```

`BufferedProjectionConformanceTest` overrides it with a **bounded wait on a condition** — not a sleep, and not a
derive-on-the-test-thread shortcut — so the real asynchronous path is exercised and then measured after it lands.
Every other implementation still gets the no-op default and is still held to the stronger reading. What the
contract therefore covers for F is the derivation; what it does not cover is the scheduling, and that half is
`BufferedProjectionTest`: the coalescing count, the re-arm, and the value served before the refresh lands.

**Two things the build turned up.**

*`ReadGuard` cannot be a lambda.* Deriving on a background thread means reading the replica off the applier's
path, so the guard had to become a parameter rather than something a caller might forget — but a
`<T> T read(Function<Project, T>)` is a generic method, and Java has no lambda for that. Every call site would
have written the same anonymous class. `ReadGuard.unguarded(Project)` is the named, deliberately awkward factory
for the cases where that is genuinely correct (single-threaded tools, tests), so the unsafe thing at least has to
be spelled out.

*A failing derivation was invisible.* The first version of the failure test asserted the projection would stay at
its last good version. It does not: the re-arm sees the published version is behind the replica and tries again, so
a transient failure heals itself — better than the assertion was. But the same logic means a *permanently* failing
deriver retries forever at the staleness cadence, serving a value that never moves, with nothing anywhere saying
why. `Stats.failed()` is the counter to alarm on, and it exists because a test asserted the wrong thing and the
right thing turned out to be a gap.

**One claim here is reasoned, not measured**, and is marked as such in the javadoc. `GuardedReplica`'s lock is
fair, so while a long derivation holds the read lock, an applier waiting for the write lock queues ahead of readers
arriving afterwards — which means "reads never block" is exact only when the derivation is short relative to the
read rate. That follows from `ReentrantReadWriteLock`'s documented fairness policy rather than from a measurement
on this code, and it is stated that way. The escape hatch is a guard that copies under the lock and derives outside
it, which `BufferedProjection`'s javadoc shows; whether the copy is cheaper than the derivation is a question for
your model, which is why the guard is supplied rather than chosen.

## What phase 6 settled

**The reason for not building D+F was wrong three times, in the same way each time.** This note said D+F needed "a
duplication step that is neither neutral nor generic" — in the original phase list, in the F write-up, and again in
the audit's own conclusion, where it was recorded as *the* justification that had survived scrutiny. It had not
survived scrutiny; it had never been checked against the page it claimed to be summarizing. The page's protocol
text says each buffer holds "the accumulated result of every span ever applied to it". Nothing is copied from one
buffer to the other, at cold start or ever. `BufferedIncrementalProjection` materializes both buffers from the
replica through the same factory and feeds each one every span, and there is no copier anywhere in it.

Worth naming, because it is the audit's own failure mode recurring one level up: the audit checked *cards against
code* and found four discrepancies, and this note's reasoning was not on either side of that comparison. A claim
that no artefact is responsible for is a claim nothing checks.

**What is actually hard about D+F is a hazard none of the three justifications mentioned.** "Write the spare, never
the server" is the invariant everyone states, and it is necessary and **not sufficient**. The instant the swap
happens, the old server *becomes* the spare — and a reader that picked it up a microsecond earlier is still reading
it when the second fold begins. No other option in the family has this: C and F publish immutable finished values,
D mutates one model under the follower's own write lock, and E is a single structure.

So each buffer carries its own `ReentrantReadWriteLock`. The applier takes the write lock before folding, which on
the retired buffer means **waiting for its in-flight readers to drain**; readers `tryLock` the serving buffer and
re-read the pointer if it fails. At most one buffer is write-locked at a time, so a reader always finds a free one
immediately — which is what makes "readers never block" true here rather than merely intended. The waiting is done
by the applier, bounded by the longest read in flight, and that is the right way round.

That has a consequence for the API. **`GuardedReplica.readProjection` is not sufficient for this option**, and it
is the only one of the seven for which that is true: it holds the *replica's* read lock, which has nothing to do
with these buffers. `BufferedIncrementalProjection.read` is the supported path; `projection()` exists to satisfy
the seam and is safe only inside it. Both javadocs say so in those words.

**Both new tests were watched failing before being believed.**

- Removing the buffer write lock leaves `aReaderOnTheRetiringBufferIsWaitedForRatherThanRacedWith` failing on
  exactly its stated claim — a reader observed its own value change under it — and leaves the other six passing,
  so the test measures the hazard and nothing else.
- Removing the second fold — the lockstep half — leaves `BufferedIncrementalProjectionConformanceTest` failing at
  **v2 of 40**, which is the signature of the failure: the pair is correct at v1, wrong the moment the buffers
  alternate, and permanently wrong afterwards, because a buffer stranded at v1 can never be repaired by the v2→v3
  span alone.

**The conformance test reuses option E's `NameIndex` verbatim**, so the only difference between the E run and the
D+F run is the pairing, and a failure in the D+F run is the pairing's. The EMF run does the same with
`LiveEmfProjection`: forty mixed spans folded into two live EMF models, the serving one mapped back to the neutral
model and compared at every version. It is the heaviest run of the contract in the repository.

**`IncrementalProjection` needed no changes at all.** D+F is two of it plus a pointer, a lock apiece and a queue —
which is the strongest evidence phase 5 put the seam in the right place, and is also why "most of the work was
already shipped" was true even while the stated reason for not finishing it was false.

`BufferedProjectionCeilingBenchmark -Dshape=` remains the tool for deciding whether you need this option, and the
answer is usually no: the doubled work is only worth moving off the lock when a single incremental apply is slow
enough to be a visible stall, which on these measurements means a feature map.

## The second audit — all seven built

The first audit compared each card against whatever was implemented at the time, and found four discrepancies plus
a fifth in this note's own reasoning. With all seven options built, a comparison becomes available that was not
possible before: **the options can be read against each other.** Six findings, and the first one is not
documentation at all.

| card | what was wrong | kind |
|---|---|---|
| **C** | **A real gap in shipped code.** The card has said "needs single-flight, or every reader thread that misses will rebuild simultaneously" since before any of this was implemented. Option B was built with single-flight; option C was built without it. Measured: eight concurrent readers caused **eight** derivations on C and **one** on B. Worse on C than the wasted work suggests — C's derivation is a whole projection, so that is eight simultaneous EMF materializations and eight resident models against the 1.7× the page's memory budget accounts for — and the fields it mutated on the read path were unsynchronized besides. | **shipped code is worse than the page, and the page said so** |
| **F** | "It is the one option that does not satisfy the shared conformance contract." True when written; false since D+F shipped and used the same `settle` hook. The table caption was corrected in the D+F commit and this paragraph was not, which is the shortest-lived discrepancy on record here. | stale after a later option shipped |
| **F** | The card names `Stats.coalesced()` and not `Stats.failed()` — the counter you actually alarm on, and the one phase 5 added precisely because a permanently failing deriver retries forever while nothing else about the projection looks wrong. | page understates what shipped |
| **F** | The card says "never blocks" flatly, in the diagram and in the beats. `BufferedProjection`'s javadoc and this note both carry the caveat that a *fair* lock queues a waiting applier ahead of later readers, so the claim is exact only when the derivation is short relative to the read rate. | **code more honest than the page** — the reverse of the usual direction |
| **B** | The card explains the per-query hit rate and says nothing about single-flighting, which the class javadoc names as the *first* of the two things a hand-rolled memo gets wrong. Finding 1 is what makes that the more important half. | page understates what shipped |
| **A** | "This is what `ModelFollower` does today" — sample code, when A's shipped form is `GuardedReplica.read(...)` and `ModelFollower` is now one of its callers. | page predates the kit |

**What the C finding says about the method.** It survived three audits and two implementations, and none of the
machinery in this repository was positioned to catch it:

- The **conformance contract** is single-threaded, so it cannot express "concurrent readers cost one derivation".
  It never could; that is not a defect in it.
- **Each option's own tests** are single-threaded for the same reason, and each option in isolation looks correct —
  C's javadoc said "deliberately not thread-safe", which was honest about the class and silent about the
  composition it is used in.
- **The card** stated the requirement, in the imperative, addressed to a reader building it themselves. Once the kit
  shipped the option, that sentence stopped being advice and became a claim about shipped code, and nothing
  re-read it in that light.
- The one thing that did catch it was **reading two options against each other** — which is only possible once both
  exist, and is not a comparison any single artefact is responsible for.

That is the same shape as the D+F finding one phase earlier: a claim that no artefact owns is a claim nothing
checks. The difference is that this time the unchecked claim was about code rather than about reasoning, and the
consequence was a projection that cost eight times what its own page budgeted for.

**The fix and its guard.** `RebuildingProjectionCache` now single-flights exactly as `VersionKeyedMemo` does — a
volatile `(version, value)` pair replaced as one unit for the lock-free hit path, a monitor for the miss path — and
reports `Stats(hits, derivations, singleFlightWaits)`. `ConcurrentReaderSingleFlightTest` holds eight readers
inside the deriver until all eight have entered, so a regression shows as a count rather than as a flake, and it
covers **both** options in one class, because the property is the family's rather than either one's.

Two javadocs were overclaiming and now are not. `GuardedReplica.readProjection` said it was "the safe way" to call
`projection()`; it is safe against the *applier*, and its read lock is shared by design, so it says nothing about
other readers. `LazyEmfProjection` said "under the read guard that is safe" with the same ambiguity. Both now name
what the guard excludes and what it does not.

## The third audit — this note against the code

The first audit read the published cards against the implementations. The second read the seven options against
each other, once all of them existed. This one reads **this note** against the code, which is the direction nobody
had run, and it is the direction that mattered most — because the note is where the reasoning lives, and reasoning
is what the previous two audits kept finding at fault.

### The finding: this note diagnosed the option-C bug three phases before it shipped, and filed it as a feature

§"What phase 2 settled" frames its central question as *"what does a production memo do that the oracle
deliberately does not?"* and gives two answers, the first of which is **single-flight recompute**, complete with
the exact reasoning: *"a follower serves many readers under a shared read lock, so the instant a version lands,
every reader in flight sees a stale memo at once — and the obvious implementation recomputes once per reader."*

Then §"What phase 5 settled" took that same oracle — `RebuildingProjectionCache` — moved it out of the testkit
into the kit, and shipped it as **option C, a production cache**, on the argument that "being the oracle and being
a real cache are the same property seen twice". That argument is correct about *drift*, which is what it was
reasoning about. It is false about *concurrency*, which it was not. And the sentence three sections above, which
said in as many words that single-flighting is the thing separating a production cache from this oracle, was never
re-read in the light of the promotion.

So the sequence is: phase 2 identified the gap and named it precisely; phase 5 walked the class across the exact
boundary phase 2 had drawn; nothing connected the two; and the bug shipped, survived two more audits, and was
found only by the second audit reading options B and C side by side. **The diagnosis was in this document the
whole time, three sections above the promotion that made it a defect.**

Worth being blunt about the pattern, because it is now the third instance and the second in this same document:

| when | the claim | what it was checked against |
|---|---|---|
| option C's module | the note said C shipped, and the module rule said C belongs in the EMF kit | nothing — "both statements sat in this document, three sections apart" |
| D+F's justification | the note said D+F needs a duplication step | nothing — the page said the opposite and no one compared |
| **option C's concurrency** | **the note said single-flighting is what a production cache adds to this oracle** | **nothing — then the oracle became a production cache** |

Every one of them is an internal inconsistency in a single document that no test, contract or page could catch,
because none of those artefacts reads prose. The only thing that catches this class of error is reading the
document against itself and against the code — which is what this section is, and which is now worth doing at the
end of a phase rather than after a bug.

### Five smaller discrepancies

| where | what was wrong |
|---|---|
| phase list, item 1 | Placed `RebuildingProjectionCache` in `clientkit/testkit`. Phase 5 moved it to `clientkit/projection` and §"What phase 5 settled" says so — the two statements disagreed, in the same document, about a file path. |
| phase 2 | Same stale location, in the sentence that set up the whole phase. |
| phase 1 | "The **testkit ships** a deliberately-wrong cache." It does not ship it: `DropsDeletes` lives in the testkit's own `src/test`, so it is not on the published surface and no adopter can reach it. The fault-injection discipline is real; the word was wrong. |
| `BufferedProjectionCeilingBenchmark` | Its javadoc still said "a real follower implementing D+F needs all three [version stamping, failure handling, a reader path]", as though none existed. One has existed since phase 6, in the kit, with all three — and the benchmark, which is the tool this note recommends for deciding whether you need the option, pointed at nothing for building it. Now it does. |
| "Still open" | "The neutral options are transpilable in principle" was true when the neutral options were A, B and E. `BufferedProjection` owns a `ScheduledExecutorService` and `BufferedIncrementalProjection` starts a `Thread`; J2CL has no threads. The seam is still clean — checked, it names only core types — so the question narrowed rather than closed. |

### One place the note's own discipline had not been applied to the note's own evidence

§"What phase 4 settled" established that a regression guard must be a count and never a duration. The test phase 2
cites as the proof of single-flighting — `concurrentReadersAfterAnAdvanceEvaluateTheQueryOnce` — bought the
collision it depends on with `Thread.sleep(30)` inside the deriver.

The evaluation count would have passed with no collision at all, because a reader arriving after the winner has
finished is an ordinary hit; the assertion that actually needs the twenty readers to *collide* is
`singleFlightWaits() > 0`, and that one rested on twenty threads all arriving inside a 30 ms window on a machine
under whatever load CI has that day. The winner now holds the deriver open until it can observe the other nineteen
`BLOCKED` on the monitor — the same thread-state technique §"What phase 5 settled" praises in the `registerNew`
test — and fails with a count if they never arrive. It is also forty times faster.

## The fourth audit — the option page's Guava sketch does not build F

Prompted by a question rather than by a sweep: *if a developer built F on Guava instead, what guidance would
they need?* Answering it required checking whether the page's Guava sketch works, and it does not.

**What the sketch says.** The F card carries a `LoadingCache<VersionId, XMIResource>` with `maximumSize(2)` and
`refreshAfterWrite(staleness)`, an async `reload`, and the comment *"This IS the double buffering, with
single-flight included."*

**What it does.** `refreshAfterWrite` only refreshes a key that **already exists and is accessed again**. A
version advance produces a *new key*, and a new key is a cache miss — so `get(follower.version())` calls `load`
and blocks for the whole derivation. Guava 33.4.0, a 300 ms derivation, measured:

```
first read at v7      -> projection@v7   blocked 354 ms   (a cold miss must block; expected)
read after advance→v8 -> projection@v8   blocked 300 ms   ← F's guarantee, absent
single-key, stale read -> projection@v7   blocked  11 ms   (serves old, refreshes behind it)
```

The version-keyed shape is **option C with extra machinery**. `refreshAfterWrite` earns its keep only in a
single-key cache, with the version travelling in the *value*.

**Why nothing caught it.** The derivation contract cannot: a cache that blocks the reader on every advance
satisfies `ProjectionCacheContract` completely, because what it eventually publishes is correct. The assertions
that *would* have caught it — serve the finished value across an advance, coalesce a burst, re-arm behind, count
a background failure — existed, and were sitting in `BufferedProjectionTest`, a package-private unit test of one
class. **The gap was not missing knowledge; it was knowledge scoped to the wrong artefact.** An adopter had the
seam, the derivation contract, and no way to ask the only question that matters: *did I build F, or did I build
C without noticing?*

**The fix, in two parts.**

`BufferedProjectionContract` is now published in `repository-clientkit-testkit` beside the derivation contract:
six cases, expressed through four hooks (construction, a bounded wait, three counters, close), so a Guava,
Caffeine or hand-rolled F can run them. `BufferedProjectionTest` keeps only what is genuinely specific to the
shipped class — `refreshNow()` and `GuardedReplica` registration — and the six moved rather than being
duplicated. The counters are in the contract deliberately: `coalesced()` is the only number that says whether
the staleness bound does anything, and `failed()` is the only signal a permanently failing deriver gives.

The card now carries the corrected single-key sketch, a seven-row table of what Guava provides versus what an
implementer must add, and a pointer at the contract.

**The contract was validated against the defect, not just against the fix.** The published sketch, transcribed
literally as a `ProjectionCache` and run against the new contract, **fails five of its six cases** — the first
with `expected <v1-value> but was <v2-value>`, and the re-arm case with *"the refresh must have started on a
background thread — if it did not, the deriver ran on the advancing thread and this implementation is not
buffering at all."* Guava was added as a test dependency for that run and removed afterwards; the repository
keeps its zero third-party runtime dependencies, and the contract asserts through the seam, not through Guava.

**The lesson, which is not about Guava.** This note has said since phase 1 that F's value is what it does
*before* it settles. It shipped a contract that measures after. The two halves were both written, both correct,
and only one of them published — so the page could carry a sketch that contradicts the design for as long as
nobody transcribed it. *A property worth designing for is worth publishing a contract for; a property pinned
only in a unit test is advice, and advice does not survive being reimplemented elsewhere.*

## Still open

- **Does the browser tier want any of this?** *Narrower than it was.* The seam is clean — `ProjectionCache` names
  only `Project`, `AbstractOperation`, `VersionId`, `List` and `Optional` — and A, B, C and E transpile in
  principle. **F and D+F do not**, and that is structural rather than incidental: `BufferedProjection` owns a
  `ScheduledExecutorService` and `BufferedIncrementalProjection` starts a `Thread` and holds a
  `BlockingQueue`, and J2CL has no threads. Both would need their refresh driven by something the host supplies —
  which is a real design question, not a port. Nothing in the browser tier asks for any of this yet, and
  speculative J2CL surface is a cost, so the option stays open without being taken.
- **Should the kit ship a follower, not just a guarded replica?** `GuardedReplica` owns the discipline; the
  sample still owns the checkout, the push subscription and the reconcile timer. Whether those belong in the kit
  too is a separate question from this one, and nothing in phases 3–6 depends on the answer.
