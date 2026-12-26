# The verification map — what runs, what is gated, and what runs only by hand

Vellum's checks are spread across two build systems, one CI gate workflow with seven jobs (and five on-demand workflows), three system-property gates, an
environment-variable gate and a Maven profile. Each of those is documented where it lives. Nowhere did the
complete picture exist, which meant the only way to answer "is this change verified?" was to already know the
answer.

That opening sentence used to end "…and a directory of Node runners that nothing invokes automatically". Every
one of those runners is now gated.

This is that picture. It is deliberately blunt about the difference between **a check that runs** and **a check
that exists**, because this repository has twice shipped the second while believing it had the first (see
[the audit ledger](design-note-audit-ledger.md) — the untypechecked browser tests, and the parity-golden guard
Surefire never ran).

## What runs automatically

> **Since 2026-12-18 the gate is one workflow, `ci.yml`, with seven jobs**, and it runs on every pull request,
> on every push to `main` (so a merge is tested), on release tags and by hand. Until then it was six workflows,
> and from 2026-09-16 none of them ran on a push; older notes and the ledger use those names. They map onto the
> jobs like this: `supply-chain` → `java`, `postgres` and `checks`; `rcp-resolve` → `workbench`; `windows-build`
> → `windows`; `web-ci` → `web`; `transpiled-engine`, `browser-e2e` and `starter-template` → `browser`.
> **`node vellum-client-web/run-ci-tiers.mjs --all` reproduces these tiers locally** — it derives its roster from
> the jobs of `ci.yml` (60 checks at that commit), with `windows` the one job it cannot substitute for.


| Tier | Trigger | Covers |
|---|---|---|
| **Maven reactor** — `mvn verify` | the `ci` workflow (`.github/workflows/ci.yml`), **on every PR, every push to `main`, release tags and manual dispatch**: its `java` job. The image is signed and pushed on tags only | The engine, server, transport, clientkit, integration scenarios — every `src/test/java` tree in the reactor. Roughly 2,500 tests; derive the exact figure rather than quoting one (see below). |
| **Browser unit tier** — typecheck + vitest | the `ci` workflow (`.github/workflows/ci.yml`), **on every PR, every push to `main`, release tags and manual dispatch**: its `web` job | 10 npm packages: `@emf-vellum/client`, the React/Svelte/Vue adapters, `@emf-vellum/desktop`, `@emf-vellum/testkit`, three example SPAs, `create-vellum-app`. |
| **Live browser tiers** — 488 checks | the `ci` workflow (`.github/workflows/ci.yml`), **on every PR, every push to `main`, release tags and manual dispatch**: its `browser` job | Twenty tiers against a real server in real Chromium, and one that needs neither — the testkit on the real engine, here because this workflow alone has both the engine bundle and the testkit; 410 + 78 torture = 488, counted as CI runs them — `--soak` for both torture tiers. **Per-tier counts are published once, in [the cost table below](#what-the-gated-tiers-actually-cost), and each runner checks its own row at the end of its run.** This row used to restate all sixteen, and this total is the last number in it. (The restatement is why the previous version of this sentence had to confess that its browser-storage figure of 43 was the soak total from when the base was 34. It read: *a count in prose has no guard; the runner's floor does.* Half right — the floor guards against checks vanishing, never against the document overstating them, and the two failures look nothing alike.) Torture: browser-storage across isolated contexts — OPFS, IndexedDB, Web Locks, two branches side by side — and multi-process across separate browser *processes*: attachments, presence over real WebSockets, contention on a non-default branch. Conformance: the **live half** of each TCK — endpoint, gateway, blob, realtime — held to the same lists the in-memory doubles are held to under vitest. Live-server: the transpiled-engine loop, a model upgrade (a copy without edits reloads, one with an edit keeps it), the operator console closing a project and running an upgrade, the tag write path, the Svelte/Vue/React bindings offline (edit loop, `revert`, the display right after `forget`, a past-version checkout and its refusal), and the Svelte/Vue bindings online. SPA: five exercises, each run against all three example apps (React, Svelte, Vue), driving their actual UI — offline editor, server-serves-UI, two-client SSE auto-update, same-attribute conflict, two-user presence; and a sixth, against its own app: the Sapwood example, two clients editing one project as a Sapwood model built from the project's `.ecore`. **Cross-origin: one tier, and the only one here that is not same-origin** — every other exercise reaches the API through the harness proxy, which makes the browser same-origin and CORS inapplicable, so none of them can see whether `Access-Control-Expose-Headers` is honoured. That blind spot is how the list came to advertise `X-Correlation-Id` for months while no server set one. |
| **Starter templates** — 12 checks | the `ci` workflow (`.github/workflows/ci.yml`), **on every PR, every push to `main`, release tags and manual dispatch**: its `browser` job, last | That `create-vellum-app` scaffolds all three templates (React, Svelte, Vue), each builds with the engine bundles emitted, typechecks, and passes its own starter tests. `web-ci` runs this package's drift guards; this runs what those guards describe. |
| **Transpiled-engine tiers** — 5 parity gates + engine-soak | the `ci` workflow (`.github/workflows/ci.yml`), **on every PR, every push to `main`, release tags and manual dispatch**: its `browser` job, first, right after the engine bundle is built | Node-only, over the J2CL engine. **Parity**: 33 merge-parity fixtures through the one-shot merge, the Worker RPC boundary, the session loop and the offline store loop, plus 18 conflict/resolve checks — the only thing between "the Java engine is correct" and "the engine users run in a browser is correct". (This row and the timing table below both read 19 until 2026-09-13, which is `MINIMUM_FIXTURES` in `load-bundle.mjs` — the corpus's *floor*, quoted where its *size* belongs. Both numbers are true and they answer different questions, which is exactly why one can sit in the other's place unnoticed. `ParityCorpusCountTest` now compares this figure against the committed corpus.) **Engine-soak**: 79 seeded torture scenarios carrying the deep oracles (serial replay, reverse-cancellation, INV-1, the algebra axiom, detector self-agreement) plus adversarial delete-vs-reference, crash recovery, exactly-once, and containment — actors building and tearing down containment forests under concurrency, with `single-container` and `containment-acyclic` asserted on every converged head. The tier went from 36 s to 100 s when containment landed, and the cost is what the scenarios are: every other layer edits a fixed seed model, while a containment scenario *creates*, so it ends three to four times larger and every per-op oracle pays for it. |
| **RCP workbench** — resolve + 93 tests / 48 classes | the `ci` workflow (`.github/workflows/ci.yml`), **on every PR, every push to `main`, release tags and manual dispatch**: its `workbench` job, after the manifest lint | That every workbench bundle resolves and compiles under a real Tycho target-platform resolve, **and** that the 93 tests pass (84 of them SWTBot, in `com.vellum.workbench.tests`), driving the real workbench in a forked product launch under `xvfb`. Resolve and tests are separate steps so the two kinds of break are separate red. The one tier still not run on push — see below. |
| **EMF code generator** — `repository-rcp/emf-codegen` | the `ci` workflow (`.github/workflows/ci.yml`), **on every PR, every push to `main`, release tags and manual dispatch**: its `workbench` job, between the manifest lint and the Tycho build; it needs no install, Tycho or display | The Vellum editor templates, their committed precompiled classes and the generator adapter factory: that the classes are what the templates compile to (`TheCompiledTemplatesAreFreshTest`), that regenerating the sample bundles through the plugin changes no Java file (`RegeneratingTheSampleChangesNothingTest`), and that a switched-on genmodel with no content type is refused on every route (`AGenmodelWithoutAContentTypeIsRefusedTest`). The module is standalone, in no reactor, and until 2026-11-27 in no workflow either, so these ran only by hand. `mvn -f repository-rcp/emf-codegen/pom.xml test`; a fresh machine needs Maven Central for its EMF jars. |
| **Maven reactor on Windows** — `mvn verify` | the `ci` workflow (`.github/workflows/ci.yml`), **on every PR, every push to `main`, release tags and manual dispatch**: its `windows` job, on `windows-latest` | The same reactor as the row above, on `windows-latest`. Added after a Windows build reported thirteen failures against a green Linux tree, six of which were real and four of which could only ever be found here: filters written as `contains("/src/main/")`, which match nothing when the separator is `\` — so the walk finds nothing and the check *passes*; a path compared against a `/`-spelled literal; `Path.of` called on a literal classpath, legal as `/a:/b` and an exception as `C:\a;C:\b`; and a stop that did not wait, harmless where deleting an open file is an ordinary unlink. Three of the six were in production code. Not a claim that Windows is a deployment target — a claim that it is a development one, and that a platform nothing builds on quietly stops working. |
| **SBOM + vulnerability scan** | the `ci` workflow (`.github/workflows/ci.yml`), **on every PR, every push to `main`, release tags and manual dispatch**: its `java` job | Dependency CVEs, gating on high/critical; keyless signing on release. |
| **Docs site** — `python3 docs-site/build.py` | the `ci` workflow (`.github/workflows/ci.yml`), **on every PR, every push to `main`, release tags and manual dispatch**: its `checks` job | The site in `docs-site/` builds with `mkdocs build --strict`: no broken link or anchor, no missing image, and every code block a page quotes still equal to the section of tested source it names, with at least five such blocks checked, and nothing served from the repository's `docs/` tree that no page links. Then one build of a temporary copy per injected fault (a drifted block, a missing section, a missing page, a missing image, a hook that publishes every allowed file), each of which must fail it. Provisions its own pinned MkDocs under `~/.cache/vellum`, so the first run needs PyPI. |
| **PostgreSQL dialect** — 5 tests | the `ci` workflow (`.github/workflows/ci.yml`), **on every PR, every push to `main`, release tags and manual dispatch**: its `postgres` job, against a `postgres:16` container | The fleet-shared JDBC stores on the database a production fleet actually uses, rather than on H2: the audit log's identity sequence and ordering, the job store's and quota's `SELECT … FOR UPDATE` lease, the ACL and session upserts, all through the launcher's own pool. 4.9s. Not redundant with the H2 suite, and that was settled by falsification: swapping the vendor-neutral ACL upsert for H2's `MERGE INTO … KEY(…)` leaves the H2 tests passing 6/6 and fails here with a `PSQLException`. |

## What is gated, and how to enable it

Everything below is skipped by default and reports as a skip, not a failure. A skipped check and an absent check
look identical in a build log, so each entry names the exact invocation.

| Gate | Tests | How to run it |
|---|---|---|
| `-Dvellum.torture=true` | 18 | `mvn -pl repository-integration-tests -am test -Dvellum.torture=true` — the long convergence soaks in `TierATortureTest`, `HttpTortureTest`, `JdbcTortureTest`, `HessianTortureTest`, `TortureContentionTest`, `PowerCutTortureTest`, `LostAnswerTortureTest`. Budget ~5 minutes, almost all of it one class: `HttpTortureTest` is 258s and the whole rest of the tier is under 40s. |
| `-Dvellum.bench=true` | 44 | `mvn test -Dvellum.bench=true` — throughput, retained-heap, payload-size and frame-compression-granularity benchmarks across server, transport, and client, plus the 100-client contention sweep (`HundredClientContentionBenchmarkTest`) that measures the sync lock's hold time, contention ratio and fairness at deployment width, and the fleet connection-pool sweep (`FleetConnectionPoolBenchmarkTest`) that finds the cliff below which a sized pool collapses under nested borrows, and shows the fleet-wide sync lock bounding connection demand flat where the optimistic path's scales one-for-one with writers (so optimistic needs pool >= writers with no margin, while locked carries 100 writers on a pool of 32), and that connection demand is independent of fleet width (1-16 nodes) and of model size (1-5,000 elements), so the pool is sized against the writer count alone; and that change-package size is the dominant throughput lever (~30-39x from 1 to 100 ops per commit) while the sync path is worth at most ~1.5x. Also the forced-write cost benchmark (`ForcedWriteCostBenchmarkTest`), which prices `vellum.db.force-writes` on real hardware — the wall-clock half of a number the durability suite had only ever counted — and finds the cost is a throughput one rather than a latency one: forced commits are flat at ~900-1,200/s at every client count while the unforced arm runs 2,000-2,600 and scales, because an fsync serializes on the store file. Budget ~6m45s. They measure, and they also assert: each of the 20 carries real invariants (round-trip counts, monotonicity, "every commit lands", compression ratios that improve with payload size, a gzip member inflating back into the frames that went into it), and a falsification confirmed the assertions bite. The two forced-write cost tests assert rather than only measure as well, and deliberately assert nothing about time: their invariants are that the forced arm forced, that the control arm forced **nothing** — a control that had quietly acquired the forcing scheme would report a cost of zero and read as good news — and that both arms stored the same rows. Read the caveat below before trusting a timing one. **Two added 2026-10-03** by `WhereACommitsAllocationGoesTest`, which apportions a commit's *allocation* across its phases and then splits the digest itself into serialise, canonicalise and hash — the one place in this suite where bytes and milliseconds are reported side by side, because on that workload they rank the terms differently and either instrument alone would aim a fix at the wrong one. **A third and a fourth were added the same day** — `whichRepresentationIsTheBigOne`, which asks how much of the digest's cost is in representations a streaming writer could remove and how much is in the one it cannot, because that is what decided whether the remedy was worth building, and `whatValidationsIdSetCostsBothWays`, which prices §14.1's id set from the engine's index against the resolve it replaced; and a fifth, `whatTheBlobEncodesTwoCopiesCost`, which prices the blob encode's growing buffer and its final copy separately — and which found, by measuring an arm with no buffer at all, that most of that encode is neither. **A sixth was added 2026-10-15**, `ResolvesPerCommitBenchmarkTest`, which counts how many times a run of commits materialises the whole project — governed against ungoverned, at three snapshot intervals — because that count is the before-figure for a proposed handoff of the just-committed state, and it decides whether the handoff is a large win or a rounding error before anything is built. It is also the one test in this tier that reports bytes and milliseconds while asserting on neither: every one of its assertions is an exact count, and it subtracts the one resolve that is `elementIdsAt` filling its id index rather than carrying slop in the bound. **A seventh was added 2026-10-15**, `WhatAResolveCostsByProviderTest`, which prices one `resolve` across four provider arrangements — bare lazy store, the snapshot cache in front of it (today's default), the cache with the lazy capability forwarded past it, and the store's own eager opt-out — reporting allocation, blob bytes counted at the JDBC boundary, and time. It exists to decide a change rather than to describe one, so its decision rule is written in the javadoc **above** the numbers; its verdict is that forwarding the capability allocates least and costs 2-18x the time even with H2 in process, so the cheaper-looking fix is the wrong one. Its assertions are the categorical facts only (which path each arm took, which arms fetch blobs): two of the comparisons turned out to be contaminated by a second difference and one has a margin too thin to be a shape, both recorded in the test rather than asserted. **An eighth was added 2026-10-15**, `HowMuchBiggerAGraphIsThanItsBlobTest`, which measures the ratio ADR 0017 §5.2 asserts and this repository had never checked: how much bigger a decoded snapshot is than the blob it came from, which is the error in the snapshot cache's `residentBytes` gauge for every decoded entry. It holds eight independently decoded `Version`s and eight blob-backed snapshots of the same version and reads the retained heap of each against the blob's exact length. The answer is **7.9-10.7x, not the 4x the ADR states** -- and the useful half of the finding is why: the ADR's figure came from the embedder's heap dump, whose *resident* bytes per element this measurement reproduces (1,301-1,636 against 1,476) and whose *encoded* bytes per element it does not (152-164 against 372), because a blob is what a model's elements contain. So the ratio is a property of one model's data rather than of this codec, which is how the ADR had stated it. Its assertions are the exact facts and the directions only: that `sizeOf` equals the encoded length, that each arm produced the implementation it is named after, that a graph retains more than its blob and a lazy entry less than a graph. No ratio is asserted, and the test records the run where the lazy column read 0.80x of an exact 1.00x floor as the bound on its own precision. |
| `-Dvellum.knownGaps=true` | 3 | `mvn -pl repository-integration-tests -am test -Dvellum.knownGaps=true -Dtest=PlainModelClientsNeedTheSchemaTest` — tests written **before** their fixes, each showing an outcome that is wrong today: the three items of step 4 of `metamodel-aware-merging.md`. (The derived-feature tests that opened this gate left it when the server began refusing those writes, 2026-12-11.) **They are expected to fail** while their gate is open; one that passes means its gap closed, and its gate comes off. Seconds. |
| `-Dvellum.pg.url=<jdbc url>` | 2 | `mvn -Ppostgres-it test -Dtest=PostgresLatencyBenchmarkTest -Dvellum.pg.url=jdbc:postgresql://host:5432/db` — the fleet against a **real** PostgreSQL over TCP, sweeping injected one-way latency (0 / 0.5 / 2 / 10 ms) and, in a second test, the writer count against a fixed pool, on both write paths. Skipped when no server is named, and that skip is declared here rather than silent: every other test in the tree builds its schema on H2, which is how 7 of 29 tables came to be uncreatable on PostgreSQL unnoticed. It is also the run that **withdrew** the H2-only conclusion that the sync lock bounds connection demand independently of the writer count. |
| `POSTGRES_URL` **and** `-Ppostgres-it` | 28 | **Now also run in CI** — `ci.yml`'s `postgres` job (until 2026-12-18 `supply-chain`'s `postgres-dialect`), against a `postgres:16` container. By hand: `POSTGRES_URL=jdbc:postgresql://localhost:5432/db POSTGRES_USER=… POSTGRES_PASSWORD=… mvn -Ppostgres-it -pl repository-server test -Dtest=PostgresStoreIntegrationTest,PostgresPartitionedReadIntegrationTest,PostgresCachedPartitionedReadIntegrationTest,PostgresVersionsStoreTest`. **Six** for the `versions` table: four for its one-field reads and the fill of a row an older build wrote (Sonoteca D-1035), because that fill is a best-effort `UPDATE` whose condition reads a `BOOLEAN`, and a dialect that read it differently would leave every old row unfilled with nothing failing: they read the columns back, then answer with the project's blobs destroyed; and one for `versions.metamodel` (V17), the metamodel each version was stored under, whose migration fill is an `UPDATE … WHERE metamodel IS NULL` that must leave recorded rows and other projects alone; and one for `versions.committed_by` (V18), who committed each version, whose first-record-wins `UPDATE … AND committed_by IS NULL` must not overwrite. Five for the fleet-shared stores, **ten** for partition-scoped reads against BYTEA — the one column whose storage class differs by dialect, now including the two paths the ledger had carried as H2-only: the snapshot-interval interaction (at an interval of 5 four heads in five are deltas and must decline, since only a snapshot carries an index) and the commit-path assignment walk asked by several members at different depths, with a different release as the control that a walk ignoring its argument would fail; and three more for **encryption at rest on this dialect**, where ciphertext goes into BYTEA and comes back through the same fetch the plaintext path uses, with the column read by SQL and checked to still be sealed, because otherwise those tests pass against a node that quietly stopped encrypting — and **seven for the same reads through the snapshot cache**, which is the chain a shipped node actually serves them from, since `ServerLauncher` wraps every store it builds and `vellum.cache.enabled` defaults to true. That last four exists because a cache hit returns `held.state()`, a *copy*: were `BlobBackedProject.copy()` to materialise the graph, every member would still come back correct with the saving gone, on every node that runs the cache. Three of those seven are the cache's own branches rather than the partition walk: a snapshot **evicted** between two scoped reads (budget sized to hold one entry and not two, with `evictions()` asserted so the test cannot quietly become a second hit-path test), a budget **too small to admit** the snapshot at all (a different branch — `putLazySnapshot` refuses anything heavier than the whole budget, so nothing is ever evicted), and eight **concurrent** readers each of whom must get their own partition rather than a mixed answer. 11.5s. |

> **A benchmark's clock is not its assertion.** `SnapshotCacheBenchmarkTest` asserted "the cache must make a
> repeat resolve faster than raw JDBC". Patched so `BoundedSnapshotCache` admits nothing, the run printed
> *1.3× faster* and that assertion **passed** — two sequential runs differ by JIT and JDBC warm-up as much as by
> caching. Its hit-ratio assertion is what caught the dead cache, and the timing line is now asserted after the
> ratios for that reason. Where a benchmark has a mechanism-specific counter, the counter is the assertion.

> **Both halves of the Postgres gate are required, and only one of them is a `@EnabledIf` condition.** Setting
> `POSTGRES_URL` alone enables the class and then fails all five with `No suitable driver found` — the driver is
> supplied by the `postgres-it` profile, not by a default dependency. The failure reads like a defect in the JDBC
> store and is not one. This trap has caught at least one reader; it is written here so it catches no more.

## What runs only when a person remembers

**Nothing** — but this section said that once before it was true, and the correction is worth keeping.

It used to read "they are real, substantive checks that no CI job invokes — they are expensive, and the cost was
judged not worth paying per-PR". That was a legitimate-sounding trade, and not one of the eight had ever been
timed. Measured, they ran between 2 s and 2 m 49 s; nineteen tiers moved into CI across five workflows, and in
every case the reason they had been left out was a number someone assumed and repeated rather than a cost anyone
weighed.

> **Then this section was written as empty, and it was wrong.** Four e2e runners — `run-live-loop` (the plain
> `npm test`), `run-tags`, and the two framework-adapter exercises — were in no workflow at all, and stayed
> uncounted through the whole ungating exercise because the sweep was organised by *tier* and these have no tier
> name. They surfaced only when the tier-3 probe went to run them and looked for their CI step. They are gated
> now (4 s, 21 s, 5 s, 4 s). The lesson is the one this document keeps relearning: **a list of what is covered is
> only as good as the enumeration behind it, and "nothing is left" is a claim about a set.** Nothing yet derives
> this document's inventory from `package.json`'s scripts and the workflows' steps; until something does, an
> entry can go missing here the same way it went missing there.

The RCP workbench tests were the last and the only genuinely expensive one, at 2 m 49 s from clean. They are now
gated too — on pull requests and manual dispatch, not on push, which is the trigger policy that workflow already
had for its resolve step and the one place in this document where "expensive" is still doing real work.

> **The gap that is left is a trigger, not a tier.** A direct push to the default branch does not run the RCP
> workflow. Every other tier runs on both PR and push. Whether to close that is a live decision; it is at least
> now the only one.

### What the browser tiers actually cover

Worth stating explicitly, because it was silently untrue until recently: all three torture tiers — engine-soak, browser-storage and multi-process —
now exercise **all six operation families**: `attribute`, `singleRef`, `multiRef`, `multiAttr`, `featureMap`,
`createDelete`.

browser-storage and multi-process drive those families through the real browser substrate — the OPFS pending log, the IndexedDB snapshot
slot, the worker boundary, a live server. They used to push `attribute` operations only, in every scenario, while
reporting convergence in general terms. The engine itself was never in doubt (the merge-parity corpus covers all
six — by value on every runner, and by text on the first; see
[the browser digest](the-browser-digest.md) §6 for why that distinction had to be discovered), but the *browser*
path had carried one family in six and nothing said so. Each family's
assertion was falsified by removing its operation and confirming the corresponding check, and only that check,
goes red. See
[the audit ledger](design-note-audit-ledger.md#the-oracle-that-compared-the-rendering-not-the-model).

the engine-soak tier is a different substrate — Node, in-memory stores, no browser and no wire — but it had the same gap with
worse consequences, because it is where the deep oracles live: its generator emitted four families of six, so
serial replay, reverse-cancellation, INV-1, the algebra axiom and detector self-agreement were all being proved
over two thirds of the operation set while claiming no such qualifier.

engine-soak now asserts that about itself. Each of those oracles is a statement about the operations a seeded run actually
committed, so the suite additionally checks **which families those were** and prints the distribution. Coverage
is asserted across the suite rather than per scenario — several of the nineteen fixed seeds do not reach every
family, and tuning the generator until they did would fit the workload to the seed list. Each scenario line names
any family it missed, so a silently narrowing generator cannot pass as a full-coverage run.

That assertion was itself narrower than it read for a while: its set held **six** families and `WireCodec` encodes
**eleven**, so the deep oracles were proved over 6 of 11 under a constant named `OP_FAMILIES`. The set is now
`GENERATED_FAMILIES` and holds all eleven — the generator emits `map`, three move families and `composite` as
well — so the five oracles above run over the whole operation set. **19/19 base and 59/59 under `--soak`**, every
family reaching the oracles at both scales. Getting there needed a change to the seed *model* rather than to the
generator's probabilities (an indexed feature holding fewer than two entries cannot express a reordering, so a
move over it is a no-op that still reports as driven), and the soak then reversed a conclusion the base run had
reached — see [the browser torture tiers](the-browser-torture-tiers.md) §6.

the browser-storage tier's gated soak is mixed-family for a reason the one-shot checks cannot cover: it is the only path that rebases
the same user's package repeatedly, and the additive families accumulate, so a rebase that dropped or replayed a
round shows up as an off-by-one in a count. An attribute-only soak could not have seen that at any scale —
last-write-wins on a scalar is idempotent under repetition.

The soak now carries all eleven families too, and the two that add nothing needed oracles of their own. `map` is
additive with a fresh key per round, so it takes the same exactly-R form. The three **move** families add nothing
at all, so each round reorders its own per-round seeded pair and the oracle is that all R reorderings survived.
That second design is a correction: the first version gave each user one pair and swapped it every round, reading
the final order as a parity check on how many swaps survived — and the falsification refuted it. A move whose
value no longer sits at its `oldIndex` is a no-op, so dropping round 2's move also invalidates round 3's, two
swaps are lost, the parity is restored and the injected defect passes. **A count-parity oracle over operations
that invalidate one another is satisfied by exactly the cascade it exists to detect.** Per-round pairs make each
move independent, and a single dropped move now leaves one pair in seed order and names it.

One qualifier on all of it: every convergence check named above runs on **`trunk`**. multi-process also runs its whole
contention exercise a second time on a non-default branch — each process opens a second workspace on `feature`,
diverges across all eleven families, contends, and drains — so a rebase path that assumed the default branch has
somewhere to fail. Trunk's head must be untouched by any of it, and each process's still-open trunk workspace must
be unchanged. This is not a port of the browser-storage tier's `branch-isolation` check: that one is about a project's OPFS slot, IndexedDB slot and Web
Lock all being named from the branch as well as the project, and it needs two branches inside *one* browser to
mean anything. multi-process adds the other half — branch isolation on the server, across genuinely concurrent clients.

### The state the convergence oracle cannot see

Convergence is checked over the model, so anything living *beside* the model is invisible to it: every
convergence check passes whether or not attachments and presence work at all. the multi-process tier covers both, because it is
the tier with the substrate to do it — one real account per Chromium process, each with its own storage and its
own sockets.

**Attachments.** Each process derives the same bytes from the same seed independently and uploads them; identical
bytes must land on one address, that address must round-trip byte-identically into every other process, distinct
content must land elsewhere, and an address nobody filed must read as `null`. The expected bytes are re-derived
in the runner rather than taken from what came back — the first version compared each process's download against
process 0's, which stayed green under a deliberate uniform corruption.

**Presence.** Each process opens its own WebSocket and announces its own node. Every process must see all N peers,
each attributed to the process that announced it at the node that process announced; a withdrawing process must
disappear from the others' views and no one else with it; and — the case only this tier can stage — a browser
process **killed outright** must disappear too, since its socket dies with no withdraw frame and the peer is
dropped only if the server reacts to the close rather than to a message. A rejoin clause sits in front of the kill
so it cannot pass against a peer that was already gone.

> **Running presence through a proxy needs `VELLUM_ALLOWED_ORIGINS`.** The shared harness serves the page from its
> own origin and forwards the API upstream, so from the server's side every proxied browser is cross-origin. XHR
> does not care (the browser sees one origin); the presence upgrade does — `PresenceWebSocketServlet` refuses an
> `Origin` that is neither same-origin nor allow-listed. `runHarness` therefore claims the proxy port *before*
> starting the server and passes that origin in. A Node WebSocket client sends no `Origin` and never trips this,
> which is what made it look for a long time like a proxy defect. The proxy deliberately does not rewrite `Origin`
> to fake same-origin: that would open the socket and make the harness blind to the check.

## These gates were checked, not assumed

Every gated tier above was enabled and run when this document was written, because a gated check that has rotted
behind its gate is indistinguishable from one that is merely waiting — both print "skipped". Two gates were
holding working checks. **The third was not.**

> **Re-checked since**, which is the point of saying a gate needs a schedule rather than an invocation. Both
> runnable gates are healthy, and each one's documented size is confirmed by arithmetic rather than trust.
> Re-measured **three times on 2026-10-15**, six `mvn -o -B -ntp -pl <module> test` runs each — three gate
> settings over each of `repository-server` and `repository-integration-tests`, the only two modules these
> counts involve. Three times because three gated tests landed that day — `ResolvesPerCommitBenchmarkTest`,
> `WhatAResolveCostsByProviderTest`, then `HowMuchBiggerAGraphIsThanItsBlobTest` — and each moved two of the
> three rows by one. **That is this check doing its job, three times**: each commit failed the build until the
> table was re-measured, which is the only reason these figures are a measurement rather than a subtraction.
> The rows below are the **third** of those runs.
> They supersede the **2026-10-03** figures, which superseded the **2026-09-11** ones, which the two tests
> added that day had moved. The figures before *those* dates had drifted as gated tests accumulated, which is
> recorded below because how it went unnoticed matters more than the numbers did:
>
> | Reactor | `repository-integration-tests` | `repository-server` | Total skipped |
> |---|---|---|---|
> | ungated | 66 | 6 | **72** |
> | `-Dvellum.torture=true` | 48 | 6 | **54** |
> | `-Dvellum.bench=true` | 23 | 5 | **28** |
>
> Read down the columns rather than across: the torture gate carries 69 − 51 = **18** tests, all of them in the
> integration module, and the bench gate carries 69 − 25 = **44**, of which 43 are in integration and **one is
> not** — `repository-server` falls 6 → 5 only with the bench gate open. That single test outside the
> integration module is the one place the arithmetic would be wrong if taken on trust rather than measured, and
> it is why these are three runs instead of one run and a subtraction.
>
> **On 2026-11-27 one bench-gated test was added**, `LargeModelOpenBenchmarkTest` (Sonoteca's large-model
> measurement, harvested). The ungated row was **measured** on that commit: 60 in the integration module. The
> other two rows are that one test's arithmetic and not a run: it is behind `vellum.bench` only, so the torture run
> skips it (41 → 42) and the bench run executes it (20 unchanged).
>
> **On 2026-12-09 one more bench-gated test was added**, `BaseSnapshotStagingBenchmarkTest`, which prices staging
> the desktop base snapshot on a large live model. The ungated row was **measured** on that commit: 61 in the
> integration module. The other two rows are, as on 2026-11-27, that one test's arithmetic: the torture run skips it
> (42 → 43) and the bench run executes it (20 unchanged).
>
> **And a third the same day**, `JournalReopenBenchmarkTest`, which prices reopening that workspace after a long
> snapshot journal against reopening the same content from a fresh checkpoint. The ungated row was **measured** on
> that commit: 62 in the integration module. The other two rows are that test's arithmetic: the torture run skips it
> (43 → 44) and the bench run executes it (20 unchanged).
>
> **On 2026-12-10 a fourth was added**, `OverlayMergeBenchmarkTest`, which prices a merging update on the merge
> overlay against merging in place, on one live model, both arms in one run. The ungated row was **measured** on
> that commit: 63 in the integration module. The other two rows are that test's arithmetic: the torture run skips
> it (44 → 45) and the bench run executes it (20 unchanged).
>
> **On 2026-12-11 a third gate was added**, `vellum.knownGaps`, carrying six tests that are meant to fail until their
> fixes exist. The ungated row was **measured** on that commit: 69 in the integration module. The other two rows are
> their arithmetic: neither the torture run nor the bench run opens the new gate, so both skip all six (45 → 51,
> 20 → 26).
>
> **The same day three of the six left it**: the derived-feature tests pass, ungated, once the server refuses writes
> to features a class does not store. The integration module's ungated skips go 69 → 66, and the other two rows
> with them (51 → 48, 26 → 23).
>
> **Both methods now agree, which they did not have to.** Counting `@Test` methods under each
> `@EnabledIf…` in the sources gives torture 18 and bench 42 — the same two numbers the skip counts produce, by
> a route that shares no failure with them. (This sentence said "bench 37" until 2026-10-15, while the guarded
> column beside it said 39 and the sources gated 39 — so the prose in the very paragraph about two independent
> routes agreeing was itself out of date. Restated from the measured run.) The static count is what
> [`InvocationInventoryTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/docs/InvocationInventoryTest.java)
> reconciles against the `| Tests |` column of the gated table above, and that check is why the table stayed
> right while this paragraph went wrong: **the column was guarded and the prose beside it was not.** It is now
> guarded too, by `everyStatedGateSkipCountMatchesTheSources` in the same class, which recomputes this table's
> three rows from the gate counts.
>
> One further skip is not a gate and does not enter that arithmetic:
> `ContainerBuildTest.everyEntryInEveryPackagedJarCarriesThatTimestamp` aborts when the build in hand has not
> packaged anything, so a `mvn clean test` run reports one more skip than a run after `package`. It is a skip
> rather than a pass on purpose — it needs a jar, and reporting green having examined none is the thing it was
> changed to stop doing. It does **not** fire in the runs measured above, and that is checkable rather than
> assumed: 59 is exactly 18 + 39 + 2, the three gates with tests in that module, leaving nothing for it — a
> number that had itself drifted twice, and is worth saying so here of all places: this sentence read "48 is
> exactly 18 + 28 + 2" while the table two paragraphs above said 50 and 30, and then "56 is exactly 18 + 36 + 2"
> while it said 58 and 38. The bench gate had grown four times and only the
> guarded column followed. **The paragraph about guarded columns and unguarded prose was itself the unguarded
> prose.** Restated from the measured run rather than re-derived from the old one. **The 2026-10-03 runs
> were `mvn -o test`, which packages nothing** — the jars this test needs were left in `target/` by the
> `install` that preceded them, which is why it still did not fire. That is luck rather than design, and
> the arithmetic above is what detects it either way: a run where it *did* fire would report one more than
> the gates account for and fail to decompose. Torture: `TierATortureTest`
> 10/10, `HttpTortureTest` 4/4, `JdbcTortureTest` 5/5, `HessianTortureTest` 5/5, `TortureContentionTest` 5/5,
> `TortureShrinkerTest` 4/4, no skips. Bench: the whole reactor green with the gate open, 0 failures, including
> the three it was once hiding and the two that measured the frame-compression granularity.
>
> **Re-run again on 2026-09-09, and the bench gate is not reliably green.** Three full-reactor runs with
> `-Dvellum.bench=true`: two clean, and one failing `DeploymentBenchmarkTest.benchmarkBothDeployments` with
> "benchmark worker failed". Four runs of that class in isolation — three idle, one under six busy loops on a
> four-core box — all passed, and the failing run took 16.8s against a normal 28s, so it threw rather than timed
> out. The cause was not captured: the assertion attached it but the message did not name it, and by the time the
> report was wanted the next run had overwritten it. The message now summarises every worker's exception chain and
> the first frame that is ours, because a failure this rare is observed rather than reproduced and one line is what
> a person reads first. The row below therefore says *intermittent* rather than *healthy* — an unexplained failure
> recorded as passing is the thing this table exists to stop.
>
> The **Postgres gate** was initially not runnable on that occasion — the environment had the `psql` client but
> no server — and was recorded as *unverified rather than passing*, which is the whole reason this table exists.
> Installing PostgreSQL 16 and pointing the gate at it closed that honestly: **5/5**.
>
> While a server was available, the trap documented above was tested rather than trusted. Supplying
> `POSTGRES_URL` **without** `-Ppostgres-it` produces exactly what this document claims: `BUILD FAILURE`, five
> errors, every one `No suitable driver found for jdbc:postgresql://…`. The warning is accurate to the letter —
> which is worth confirming, because a documented failure mode nobody re-runs is a claim like any other.

| Gate | Result |
|---|---|
| `-Dvellum.torture=true` | Healthy. 18/18 previously-skipped tests execute and pass; `TierATortureTest` 10/10, `HttpTortureTest` 4/4, `JdbcTortureTest` 9/9, `HessianTortureTest` 5/5, `TortureContentionTest` 5/5, `PowerCutTortureTest` 5/5, `LostAnswerTortureTest` 5/5 |
| `POSTGRES_URL` + `-Ppostgres-it` | Healthy. 5/5 against a real PostgreSQL 16.13 |
| `-Dvellum.bench=true` | **Three failures.** Fixed; see below. **Intermittent since:** 1 of 3 full-reactor runs on 2026-09-09 failed `DeploymentBenchmarkTest`; unreproducible in isolation. Cause captured 2026-09-12: 1 of 16 concurrent workers, `IOException: HTTP/1.1 header parser received no bytes` / `connection closed locally` in `HessianRpcClient.headOf` — a dropped connection under concurrent load, not a correctness failure. **Rotted again, found 2026-10-03:** `EndToEndScenarioBenchmarkTest` and `OfflineWorkflowBenchmarkTest` both errored with `PendingLogHeldElsewhereException`, reproducibly and in isolation. Each left its pre-reopen `ProjectSpace` open on the directory it then recovered from, so two spaces held one `pending.log` — exactly what that guard was added to refuse, and it was added on **2026-09-26**, a fortnight after this gate was last opened. Both now close before the reopen, outside their timers, and both pass. **The 2026-09-09 intermittent recurred on 2026-10-15**, in one of the six skip-count runs behind the table above: `DeploymentBenchmarkTest.benchmarkBothDeployments`, 1 of 16 workers, `IOException: HTTP/1.1 header parser received no bytes` / `connection closed locally` in `HessianRpcClient.headOf` — the signature captured on 2026-09-12, so the same dropped connection under concurrent load rather than a new failure. Recorded rather than re-diagnosed, and recorded at all because a tier whose known flake goes unmentioned for a month reads as a tier that stopped flaking. **This is the schedule argument above, happening:** a correct new guard broke two benchmarks the day it landed and nothing said so for a week, because the gate is off by default and nothing runs it. It was found only because an unrelated change added a test behind the same gate **And it recurred again on 2026-10-16**, on the gate run behind the metamodel-skew check: the same `DeploymentBenchmarkTest.benchmarkBothDeployments`, 1 of 16 workers, the same `IOException: HTTP/1.1 header parser received no bytes` / `connection closed locally` in `HessianRpcClient.headOf` -- passed on its one allowed re-run in isolation. Recorded, not re-diagnosed: that is three sightings of one signature (2026-09-12, 2026-10-15, 2026-10-16), which is a dropped connection under concurrent load and not a correctness failure, and it is now the most-seen flake in this tier rather than a one-off. **And on 2026-10-16 it stopped being intermittent, which retires the "unreproducible in isolation" claim above.** After this session's container was restarted (kernel `6.18.44-fc-v139`, where the earlier runs were `-v114`) the test failed on the bench gate and then **twice more running alone**, same signature every time. That was attributed rather than assumed: a worktree at `e81d293d` -- the commit before any of the metamodel-skew work -- was built into its own local repository and **fails identically**, with the stack differing only in the line number `HessianRpcClient.headOf` sits on. So the cause is the machine this suite is running on, not the change under test, and the honest reading is that this benchmark's 16-worker Hessian RPC fan-out is sensitive to the host in a way nobody has characterised. What it costs: **the bench gate cannot be reported green on this container**, and a run that ends with this one failure says nothing either way about the code that was changed. Fixing it means either making the benchmark tolerate a dropped connection (and then it is measuring something slightly different) or finding why this host drops one, and neither is this change's work |

### What the bench gate was hiding

Opening it found one production defect and two benchmarks that a deliberate change had left behind:

- **A data race in `HessianRpcClient`.** Hessian 4.0.66's `HessianProxyFactory.getConnectionFactory()` is an
  unsynchronized lazy init over a non-volatile field that publishes the connection factory *before* wiring it
  (`_connFactory` stored at bytecode offset 12, `setHessianProxyFactory` at 20). The client builds one proxy and
  shares it, so two threads making their first calls can race that window and the second NPEs. This is not a test
  problem — it is reachable by any concurrent user of the RPC client. It appeared once under full-reactor load and
  does not reproduce in isolation, so the fix rests on the confirmed mechanism, not on a green re-run.
- **`NotificationFanoutBenchmarkTest`, stale for three days and counting.** Commit `4754b3b` moved `publish` off
  the committing thread on 2026-08-27; the benchmark last changed on 2026-08-09 for an unrelated reason. Its
  assertion became a race — but the quieter damage was that it began timing a bounded-queue offer while labelling
  the column "fan-out", so its per-subscriber cost would have read flat at every subscriber count, contradicting
  the very scaling claim the benchmark exists to support. **A benchmark's numbers can rot without its assertions
  noticing.**
- **`TransientHeapConcurrencyBenchmarkTest` comparing incommensurable quantities.** Its "peak heap is at least the
  retained heap" check summed `MemoryPoolMXBean` deltas on one side and read
  `Runtime.totalMemory() - freeMemory()` on the other, so it could fail on two correct numbers — a 1.8 KB "peak"
  printed beside 1.5 MB "retained".

The lesson is not that these three were broken. It is that **nothing would ever have said so.** The gate is the
only thing between a rotted check and a check that is merely waiting, and the gate does not know the difference.
A gated tier needs a schedule, not just an invocation — even a manual one, even quarterly, so that "skipped" stays
a statement about cost rather than a place where breakage accumulates unobserved.

The browser suites carry no skips at all — no `it.skip`, `.todo` or `.only` anywhere. The last of those is worth a
note, because it is the vitest analogue of a test class a runner cannot see: a stray `.only` silently disables every
other test **in its file** while the run still reports a green tick. Measured on a 16-test package: with a single
`.only`, 14 tests are skipped and the summary still says `Test Files 2 passed`. Vitest rejects it when `CI` is set
(`Unexpected .only modifier`), which GitHub Actions sets, so `web-ci` is a real guard against one reaching the
default branch — verified by planting a `.only` and watching both behaviours, rather than inferred from the
default.

A clean result here is worth recording precisely because it is unremarkable: it establishes that the gates are
holding working checks rather than hiding broken ones, which is the only thing that makes "skipped" an acceptable
thing to see in a build log.

## What the gated tiers actually cost

Every tier above is gated on a person choosing to run it, and the reason given has always been cost. That premise
had never been measured. It is wrong by one to two orders of magnitude:

This table is also **the one place any of these counts is published**, and every `.mjs` row is checked by the run
itself: each runner ends by comparing what it actually ran against its row here, through `declared-count.mjs`, and
fails if they differ. The counts used to appear here, again in the live-browser row above, and a third time as each
runner's `MINIMUM` — three statements that could disagree, and did. *A floor is a bound and a published count is a
measurement; the substitution between them fails silently,* which is how the browser-storage soak row read 43 while the tier ran
55. The floors are still there and still floors; what changed is that this table is now downstream of a run rather
than of somebody's memory of one.

| tier | invocation | scenarios / checks | wall clock |
|---|---|---|---|
| engine-soak (base) | `torture/engine-soak.mjs` | 29 scenarios | **23 s** |
| engine-soak (--soak) | `torture/engine-soak.mjs --soak` | 79 scenarios | **100 s** |
| browser-storage (base) | `e2e/run-browser-storage.mjs` | 42 checks | — |
| browser-storage (--soak) | `e2e/run-browser-storage.mjs --soak` | 56 checks | **8 s** |
| multi-process (base) | `e2e/run-multi-process.mjs` | 22 checks, 2 Chromium processes | — |
| multi-process (--soak) | `e2e/run-multi-process.mjs --soak` | 22 checks, 3 Chromium processes | **6 s** |
| Endpoint contract | `e2e/run-endpoint-contract.mjs` | 33 checks | **15 s** |
| Gateway contract | `e2e/run-gateway-contract.mjs` | 27 checks | **6 s** |
| Blob contract | `e2e/run-blob-contract.mjs` | 9 checks | **5 s** |
| Realtime contract | `e2e/run-realtime-contract.mjs` | 11 checks | **5 s** |
| Live-server engine loop | `e2e/run-live-loop.mjs` | 23 checks | — |
| Tag write path | `e2e/run-tags.mjs` | 7 checks | — |
| Project settings in a real browser | `e2e/run-project-settings.mjs` | 18 checks | — |
| Model upgrade in a real browser | `e2e/run-model-upgrade.mjs` | 14 checks | — |
| Operator console in a real browser | `e2e/run-operator-console.mjs` | 31 checks | — |
| CORS exposure in a real browser | `e2e/run-cors-exposure.mjs` | 15 checks | — |
| Testkit on the real engine | `e2e/run-testkit-engine.mjs` | 46 checks | — |
| Svelte/Vue/React bindings offline | `e2e/run-adapters-live.mjs` | 27 checks | — |
| Svelte/Vue bindings online | `e2e/run-adapters-online.mjs` | 6 checks | — |
| Declaration publish path | `e2e/run-declaration.mjs` | 10 checks | — |
| SPA offline editor (React, Svelte, Vue apps) | `e2e/run-spa-live.mjs` | 6 checks | — |
| SPA server-serves-UI (React, Svelte, Vue apps) | `e2e/run-spa-server-ui.mjs` | 36 checks | — |
| SPA two-client SSE (React, Svelte, Vue apps) | `e2e/run-spa-two-client.mjs` | 21 checks | — |
| SPA same-attribute conflict (React, Svelte, Vue apps; stale and pull-first paths) | `e2e/run-spa-conflict.mjs` | 42 checks | — |
| SPA two-user presence (React, Svelte, Vue apps) | `e2e/run-spa-presence.mjs` | 12 checks | — |
| Sapwood example: two browsers, one project as a Sapwood model | `e2e/run-spa-sapwood.mjs` | 16 checks | — |
| Merge parity (all 5) | `parity/run-parity*.mjs` | 33 merge-parity fixtures ×4 + 18 checks | **~2 s** |
| SPA exercises (all 5) | `run-spa-*.mjs` | — | **57 s** |
| Starter templates | `vellum-create-app run verify` | 12 checks | **32 s** |
| RCP workbench | `xvfb-run mvn -Ptycho …` | 93 tests / 48 classes | **2 m 49 s** |

> **Four of these tiers had stopped running, and nothing said so.** Wiring the checks meant invoking all fifteen,
> and the four TCK contract tiers — endpoint, gateway, blob, realtime — died before their first check: they build
> `vellum-testkit-web`, which stopped typechecking on 2026-09-11 when `digestJson`, `canonicalFormJson` and
> `stateDigest` entered the client's interfaces and the in-memory doubles were not given them. Their 80 checks sat
> inside the 219 for two days as a claim about what CI runs. Two workflows would have caught it — `web-ci`
> typechecks the testkit directly, `browser-e2e` builds it — and **both run on PR and on push to default, neither
> of which had happened**: the guards were present, correct and unexecuted. *This is the distinction this document
> opens by promising to be blunt about*, one level up from where it usually applies, and it was found by the one
> thing that finds it: running them. The doubles now answer those members, all fifteen tiers run, and each agrees
> with its row.

**To run them locally: `npm --prefix vellum-client-web run tiers`** — the **48 checks** the six workflows above run,
in their order. It takes no list of its own: `ci-tiers.mjs` reads the workflow files and resolves each step, so a
check added to CI is run here without anyone editing anything, and one removed stops being run. `run tiers --
--workflow=browser` narrows it and `run tiers:list` resolves without running.

Four kinds of check are resolved — a Node runner, a package script, `mvn … verify`/`test`, a Python tool — and
**setup falls out rather than being excluded**: `npm ci` names no script, `npm run build` names one that is not a
verifying verb, `mvn … package`/`install` name goals that produce artifacts rather than verdicts. An exclusion
list would be the hand-maintained list this replaces, wearing the clothes of a filter.

**One of the 48 is skipped**, and only after being probed for: the `-Ppostgres-it` check wants a PostgreSQL
service, and the runner opens a socket to `127.0.0.1:5432` before every gate to find out. A skip prints a `SKIP`
line saying what was probed for and not found, because this document's opening rule is that a skipped check and an
absent check must not look alike. `--all` runs it anyway. The other 47 take **11 m 58 s** measured end to end, of which the reactor is 388 s, the SWTBot tier 103 s and the Tycho resolve 35 s.

> This paragraph said **three** until 2026-09-13, on the reasoning that a developer machine has neither a
> PostgreSQL service nor a P2 target platform. Two of those three were wrong — the Tycho resolve runs here in
> 63 s, and the SWTBot tier passes 76 tests under `xvfb-run` — and they were skipped on nothing but that
> reasoning. **The flag says what a check wants; only a probe says whether this machine has it.** Detecting the
> requirement from the invocation was right; deciding availability by thinking about it was the same
> did-not-run-and-nobody-noticed failure the rest of this section exists to end.

It does **not** build or install: those steps are setup by the same rule above. A stale bundle surfaces as a
parity runner refusing with `STALE`, and a missing `node_modules` as a failed check — the honest direction, since
a gate that installs is a gate that can pass against dependencies CI would never have resolved.

> This replaces a hand-copied list that had been running six of fifteen browser tiers across four recorded gate
> runs, and was wrong in both directions — it ran a engine-soak invocation CI does not and skipped the `--selftest-shrink`
> one CI does. Adding the four remaining workflows to it immediately found six more red checks, described in
> [the audit ledger](design-note-audit-ledger.md).

A `—` in the wall-clock column means *not measured*, not *free*. The timings below were taken for the tiers this
section was written to argue about; the rows added when the counts moved here have their counts checked and their
cost unmeasured, and saying so is cheaper than implying a stopwatch nobody held. The last three rows are counted by
other means — parity by `ParityCorpusCountTest` against its committed corpus, the other two outside this mechanism
entirely — and `declared-count.mjs` reads only `.mjs` rows so it cannot appear to guard them.

All four browser-tier numbers were taken twice, on a warm machine with the prebuilt artifacts already present, and
they are stable; the engine-soak tier's two soak runs produced an identical family distribution, which is the expected behaviour of a
fixed seed list and a useful cross-check that both runs did the same work. The build prerequisites (`mvn package`
for the server dist, the J2CL engine bundle) are the genuinely slow part and are *not* counted here — they are
inputs to these tiers, shared with everything else, and already built in any working tree.

All six of those tiers now run per-PR in `browser-e2e` — 45 seconds of checks behind ~34 s of artifact builds.
The reason previously recorded for keeping them out is retired: **a whole torture tier costs less than a typical
unit-test module.** The row that said "minutes to tens of minutes" was an estimate nobody had ever checked,
sitting in the one document whose job is to say what has actually been run.

The RCP tier is the one entry where the old reasoning survives contact with a stopwatch: at 2 m 49 s it is a
genuine trade-off, and whether to pay it per-PR is a real decision rather than an unexamined assumption.

## The RCP tier, measured

For a long time this was the largest block of tests nobody here had run: "needs a display" reads like a hard
environment limit, and it was never tested. It is not one. `xvfb-run` has been on the PATH the whole time, and the
tier came up green on the first attempt:

```
xvfb-run -a mvn -Ptycho -pl repository-rcp -amd clean verify   →  BUILD SUCCESS, 02:49
```

Tallied both ways, and the two agree: the three test modules report **6 + 67 + 3 = 76**, and the per-class
`-- in` lines sum to **76 across 39 distinct classes** — matching the count this document already claimed. Zero
skipped, so no JUnit assumption quietly stood the suite down, which is the failure mode that would make a green
here worthless. Real timings back that up (`WorkbenchMenusTest` 25s, `ContextMenuScopingLiveTest` 14s): these are
genuine forked product launches, not a no-op.

**And it can fail.** One menu label was renamed in `com.vellum.workbench.ui/plugin.xml` (`Update…` → `Refresh…`)
and the tier went red — two independent tests, in two classes, with a real widget lookup against the running
workbench:

```
WorkbenchMenusTest.vellumMenuHasTheSyncActions:46 ? WidgetNotFound  menu item with mnemonic 'Update?'
DisconnectedActionsTest.updateIsDisabledWithoutAConnection:25 ? WidgetNotFound  … 'Update?'
```

The first attempt at that falsification patched nothing — its guard assert caught a wrong occurrence count, and
the run that followed was a clean tree reporting `BUILD SUCCESS`. Worth recording because that output is
indistinguishable from a defect the suite failed to catch.

## The asymmetry that used to be worth naming

This section existed to say something that is no longer true: that the Java tier and the browser unit tier were
gated on every PR while everything else — the RCP tests, every live browser tier, the parity corpus — was gated
on a person choosing to run it, so "CI is green" and "the system is verified" were easy to confuse.

They are now the same claim, with the single exception noted above (the RCP workflow does not run on push). It is
worth keeping the original observation on the record rather than deleting it, because the correction did not come
from anyone deciding to pay a cost. It came from measuring costs that had never been measured, and finding that
eighteen of the nineteen were not costs at all. The lesson generalises past this repository: **an unexamined
"too expensive" is indistinguishable from an unexamined "we forgot", and both read as a deliberate trade in a
document.**

## Deriving a tally, rather than trusting one

Two habits this repository has been burned into, both recorded in the ledger:

- **A build verdict is not a measurement.** `BUILD SUCCESS` on a module set that ran zero tests looks exactly like
  success. Derive the count two ways — per-module `Tests run:` summaries against the per-class ` -- in ` lines —
  and require them to agree. `mvn -q` suppresses both, so a quiet build can only tell you nothing failed, never
  what ran.
- **Match on both log levels.** Surefire prints a module's summary as `[WARNING]` rather than `[INFO]` when that
  module has skipped tests. A derivation filtering on `^\[INFO\]` silently drops those modules and disagrees with
  itself — which is the whole value of deriving twice, and how this was caught:

  ```bash
  mvn -B verify > run.log 2>&1
  ALL='(^|\[INFO\] |\[WARNING\] )Tests run:'
  grep -E "$ALL" run.log | grep -v -- " -- in "   # one line per module
  grep -E "$ALL" run.log | grep -- " -- in "      # one line per class
  grep -c '^\[INFO\] Results:' run.log            # modules running surefire, derived a third way
  ```

  **The unanchored alternative in that pattern is load-bearing, not sloppiness.** Plain Surefire prefixes its
  output with Maven's `[INFO]`/`[WARNING]`; **tycho-surefire forks an OSGi runner whose output has no prefix at
  all**. A pattern anchored to `^\[INFO\]` finds zero lines in an RCP run and reports "BUILD SUCCESS, 0 tests" —
  which is the exact false green the two-way derivation exists to prevent, arriving through the derivation itself.
  Measured on a real run: anchored, 0 tests; unanchored, 76 across 39 classes.

  Summing `Tests run:` / `Failures:` / `Errors:` / `Skipped:` over each list must give the same four numbers, and
  the module-line count must equal the `Results:` count.

  That last count is checkable against the build rather than remembered: it is the number of reactor modules that
  have a `src/test/java` tree — every other declared module contributes no surefire run at all.

  ```bash
  grep -c '<module>' pom.xml                                             # modules declared
  for m in $(grep -oP '(?<=<module>)[^<]+' pom.xml); do
    [ -d "$m/src/test/java" ] || echo "$m"                               # …and those with no tests
  done
  ```

  Declared minus that list must equal the `Results:` count. Saying "N modules" without that reconciliation is the
  looser claim it sounds like: most of the reactor's modules are packaging, SDK aggregation or the RCP tree, and
  they never appear in a surefire tally.

> **This table deliberately no longer quotes an exact test total.** It did, and the figure was wrong within a day
> of being written — the count moves whenever anyone adds a test, so a number here is a claim that decays with no
> one watching. The ledger's own rule is to state a quantity once or point at what enumerates it; this points.
> The skip count is quoted, because it is *not* a free-running number: it is the sum of the three gates above
> (14 + 11 + 5 = 30), and a change to it means a gate moved, which is worth noticing.
### Finding branches no fixture reaches

Counting tests says nothing about which *branches* they take, and a fixture written for clarity — distinct names,
uniform kinds, well-formed inputs — silently makes the collision, mixture and malformation guards unreachable.
JaCoCo is deliberately **not** wired into the build (a coverage number in CI becomes a target, and this repository
already has enough numbers that decay); it is run on demand as an audit:

```bash
J=org.jacoco:jacoco-maven-plugin:0.8.12
mvn -o clean $J:prepare-agent install -Djacoco.destFile=$PWD/jacoco.exec -Djacoco.append=true
mvn -o -pl <module> $J:report -Djacoco.dataFile=$PWD/jacoco.exec
```

Two things about that invocation are load-bearing. **`prepare-agent` must come before `install`** — goals run in
the order given, so listing it last prepares the agent after the tests have already run and writes no exec file at
all. And **the exec file must be shared across the reactor with `append=true`**, because most of the core's logic
is exercised from `repository-integration-tests`; a per-module run reports a module as far less covered than it is.

The useful reading is not the percentage. It is the list of lines that **executed but never took one of their
branches** — a guard that runs on every test and has never once been true. Extract those from the report XML
(`line` elements with `ci > 0` and `mb > 0`) and judge each by hand: many are error paths worth leaving, and the
interesting ones are the semantic guards whose other side no fixture happens to produce.

- **A guard is not in service until it has failed on purpose.** Before trusting any check added here, break the
  thing it watches and confirm it goes red. `EveryTestClassIsRunTest` exists because two checks in this repository
  had never once executed, and it needed three fixes of its own — each found only by pointing it at a known break.

  **Restore the file, not just its contents.** `git checkout <file>` puts the bytes back and stamps the mtime to
  *now*, which is a change the freshness guards can see and the diff cannot. Break a transpiled source that way and
  the merge-parity gates then refuse to run — correctly, since from their side the bundle really is older than the
  file. Back the file up with its timestamp instead, so a falsification leaves nothing at all behind:

  ```bash
  cp -p Subject.java Subject.java.bak   # -p carries the mtime into the backup
  #  …break it, run the check, watch it go red…
  mv Subject.java.bak Subject.java      # restores the bytes AND the mtime
  mvn -o -pl <module> clean test        # ← REQUIRED: see below
  ```

  **That last line is not optional, and leaving it out is worse than the problem the recipe solves.** Restoring the
  mtime puts it *backwards*: the `.class` compiled from the broken source is now newer than the restored `.java`,
  so incremental compilation skips the file and the next run silently tests the break you just removed. Measured
  here — source `19:30:03`, class `19:30:22`, and a restored file still failing — after this recipe was written and
  before it was used in anger. A mtime-preserving restore therefore requires a `clean` of that module.

  So the two workable restores are: `git checkout` (mtime forward, recompiles correctly, may trip a freshness
  guard), or `cp -p`/`mv` plus a module `clean`. Neither is free; pick by which cost is cheaper for the module you
  are breaking.

  When a falsification has already touched a transpiled source, the repair is the rebuild the guard names
  (`mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore clean package -DskipTests`), never `VELLUM_SKIP_FRESHNESS=1`.
  A reactor build does not rebuild that bundle, so nothing else will notice on your behalf.
