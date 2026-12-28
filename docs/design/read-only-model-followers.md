# Design note — Read-only model followers

**Status:** built (the pattern ships; this note names it); audited against the code, see §"Audited against the code" · **Scope:** how an application serves high-volume,
near-realtime reads of a model stored in Vellum — what it costs, where the ceilings are, and why the CQRS
projection is not the answer to this question · **Related:** [history-audit-projection.md](history-audit-projection.md)
(the projection this note argues you do *not* need here), [realtime-pubsub-notifications.md](realtime-pubsub-notifications.md),
[../chaos-and-replicas.md](../chaos-and-replicas.md), [../capacity.md](../capacity.md),
[../snapshot-cache.md](../snapshot-cache.md); spec §7.2 (update), §10 (realtime), §14.5 (notifications).
**Grounded in** `client/SynchronizationController.java`, `clientkit/realtime/{AutoUpdater,SseCommitNotifier,UpdateGuard}.java`,
`transport/http/server/RepositoryHttpServer.java`, `event/InMemoryNotificationTransport.java`.
**Runnable companion:** `vellum-sdk-emf-sample` — `ModelFollower`, `ReadOnlyFollowerTour` and `ProjectionTour`.
**Supported class:** `clientkit/emf/follow/EmfFollower`, for applications that read the model as EMF objects; see
§"The supported follower".

## The question

> An application needs high-volume access to a read-only, near-realtime copy of a model stored in Vellum. The
> CQRS projection would add moving parts. What are the considerations for doing this without it?

## The short answer

The projection was never going to serve this. It is a *metadata* read model — commits, authors, touched elements —
and it says so: *"Not a materialized head state. This projects metadata about commits, not current element state"*
([history-audit-projection.md](history-audit-projection.md) §"What this deliberately is not"). Skipping it costs a
high-volume model reader nothing, because it would have given a high-volume model reader nothing.

What does serve this is already the native pattern, and already shipped: **check out once, then tail the deltas.**
A *follower* is a process-local replica that holds the model in memory, applies each commit's operations as they
arrive, and answers its own read traffic without touching the network.

## Why the read side is cheap

`SynchronizationController.update()` (`:151`) with no local pending work is a pure fast-forward:

```
head := headOf(project, branch)
if head == base: done
raw  := getChanges(project, base, head)
apply raw; base := head
```

The replica guarantee is stated in the code, not inferred (`applyRaw`, `:169-176`):

> the span is the exact operation sequence the server applied to advance `base → head`; replayed on a replica that
> is at `base` (the same state), it reproduces `head` by construction

Three consequences fall straight out of that:

1. **Steady-state cost tracks the edit rate, not the model size and not the read rate.** A commit costs a replica the
   operations of that commit. In the sample, one attribute edit against a 205-element model is a 1-operation span.
2. **A follower can never conflict.** It installs no change recorder, so `pendingOperations()` is always empty, and
   `update()` only runs conflict detection when pending work exists. Every update is `UP_TO_DATE` or `UPDATED`.
   This invariant is worth protecting: record edits against a follower and it becomes an ordinary editing client,
   with all the merge machinery that implies.
3. **A missed notification is a latency event, not a correctness event.** Version events carry pointers
   `(project, branch, version)`, and the next update pulls `base → head` whatever the gap. Coalescing, reordering
   and dropping are all safe by construction — which is exactly what the notification design already promises
   ([realtime-pubsub-notifications.md](realtime-pubsub-notifications.md), "Coalesce to the latest head").

## The one thing not to do

**Do not serve reads by re-checking-out.** Polling `checkout` at volume is the architecture that falls over, and the
reason is documented: the transient per-checkout heap peaks at roughly *concurrent-checkouts × model size*
([../snapshot-cache.md](../snapshot-cache.md), sizing step 2), which is why over-budgeting the snapshot cache
*causes* OOM under load rather than preventing it. Checkout is the cold start. It happens once per follower.

## What you are buying into

### Followers per node are capped — by their own budget, not by the request pool

*This section used to describe a much worse situation, and it is worth keeping the description because it is what
you will find in any deployment that has not taken this change.* The SSE handler blocked on its poll loop for the
lifetime of the connection **inside `route(...)`**, holding a thread from the fixed worker pool *and* the load
shedder's permit — acquired around the whole dispatch — so every open stream permanently consumed one of
`maxConcurrent`. A `LoadShedder(256)` with 200 followers left 56 permits for real traffic, and the `503`s that
followed looked like an overload but were bookkeeping.

Streams are now **detached** once established: the request thread and its permit are released at subscribe time,
and the held-open loop continues on a dedicated stream executor. Detaching is a `ServerExchange` capability, so
both providers do it properly — the JDK exchange simply is not closed by the handler, and the servlet binding
starts an async context. A provider that cannot detach falls back to streaming inline, which is what every
provider did before.

The ceiling is now **explicit**: `withMaxEventStreams(n)` (default 256) admits streams against their own
semaphore, and subscribing past it is refused with `503` + `Retry-After` — a refusal that means what it says.
Watch `vellum_event_streams_open` against `vellum_event_streams_max`, and alarm on
`vellum_event_streams_rejected_total`.

**What has not changed** is that a parked stream still owns a thread: this is Java 17, the provider I/O is
blocking, and there is no way around that short of virtual threads or a non-blocking rewrite. The change is
*whose* thread and *how many* — followers can no longer starve request serving, and their number is a figure an
operator sets rather than one that emerges. Size the stream budget from your expected follower count; size the
worker pool and shed cap for request traffic alone.

### The per-connection event queues are bounded and coalescing — *since an audit*

They were not. `connectEvents` registered a plain unbounded `LinkedBlockingQueue`, against the realtime note's own
rule (*"per-connection bounded queues with drop-oldest-and-coalesce on overflow"*), so a wedged follower
accumulated one entry per commit for as long as it stayed wedged. The presence channel had honoured the identical
rule from the start; only reading the two design notes against each other showed the asymmetry.

It now coalesces to **the latest head per branch**, bounded at 64 branches. For this payload that is stronger than
the rule asks: a version event is a pointer, so a newer head supersedes an unwritten older one rather than queueing
behind it — ten commits between writes cost one frame and the reader loses nothing, because one `update` pulls all
ten deltas. Plain drop-oldest would have been worse, discarding another branch's head to make room.

**What is still worth doing before running many followers per node** is the other half of that rule: `publish` is
synchronous on the committing thread (below), so fan-out is charged to the per-project commit critical section.

### Fan-out no longer runs on the committing thread — *since an audit*

It did. `InMemoryNotificationTransport` dispatched *synchronously on the committing thread*, so at high follower
counts on one hot project you were taxing the one thing Vellum cannot scale: the per-project commit critical section
([../capacity.md](../capacity.md)). `NotificationFanoutBenchmarkTest` exists to measure exactly that commit tax.

It now hands each event to a single daemon dispatch thread through a bounded, discard-oldest queue and returns, so
what the committing thread pays is one queue offer and no subscriber runs there. `InMemoryNotificationTransport`
is still the only shipped `NotificationTransport`, and `dropped()` is the counter to watch: non-zero means
subscribers are slower than this node's commit rate, and those followers fall back to the reconcile timer.

This also inverts a stated assumption: *"Per-project fan-out is small (a few collaborators); the scale axis is many
projects."* Many followers on one project is the opposite shape. Nothing breaks; you are simply off the tuned path.

### Reads scale horizontally; events do not (yet)

The read path is lock-free over an append-only store, so `resolve`/checkout/history/`getChanges` fan out across read
replicas, and replication lag is safe because a replica shows an *older* head, never a wrong one
([../chaos-and-replicas.md](../chaos-and-replicas.md)). But the split is at the **service** level, and the
notification bus is in-process only: `InMemoryNotificationTransport` is still the only shipped
`NotificationTransport`, so a read-service instance over a replica serves `getChanges` fine and will never learn
that a commit happened. **The missing piece for scale-out is a fleet notification transport, not the CQRS
projection.**

*And it is a smaller piece than it was.* `DbTailNotificationTransport` is still only a sketch, but the shape it
would take now ships twice for other payloads: `JdbcAdminEventBus`, and `JdbcPresenceRelay` — whose javadoc says
outright that it *"is the exact shape of `JdbcAdminEventBus`"*. Both append to a shared table and run a per-node
tail poller that fans rows to local subscribers, with retention pruning and origin filtering. Version events are a
third payload for a pattern with two working implementations, and — being pointers whose loss is a latency event
rather than a correctness one (§"Why the read side is cheap", consequence 3) — they are the most forgiving payload
of the three.

### Two smaller ones

- In-process, `VersioningEngine` takes a per-project write lock on commit (`:82-105`), so resolves on that node
  briefly queue behind a commit. Invisible unless one node both writes and serves heavy reads.
- The snapshot cache is the main read-side lever; watch `vellum_snapshot_cache_hit_ratio` and the *eviction rate*,
  and remember its budget competes with the transient checkout heap above.

## What delays consumers see

Change packages are not all small, so this deserves a precise answer. **There are two delays, they have different
causes, and only one of them blocks anybody.**

| | **Staleness** | **Read stall** |
|---|---|---|
| What it is | consumers read the *previous* version for this long | a `read()` call actually blocks for this long |
| Consumer impact | answers are behind; nothing waits | the calling thread waits |
| Dominated by | fetching the span (two round-trips) | replaying the span under the write lock |
| Scales with | span size × (encode + transfer + decode) | span size × per-operation apply cost |
| Instrumented as | `Stats.maxFetchMicros()` | `Stats.maxApplyMicros()` |

The full chain behind a commit becoming visible to a consumer:

1. the writer's commit completes its per-project critical section;
2. the notification is published — inline on the committing thread — and offered to each connected SSE queue;
3. the follower wakes and pulls: `headOf`, then `getChanges(base, head)` — **the expensive step for a large change
   package**, and the one that sets staleness;
4. the follower replays the span under the write lock — **the only step consumers block on**;
5. version listeners fire, off both locks.

### Measured

`FollowerDelayProbe` in `vellum-sdk-emf-sample` lands a 4,000-operation change package on a 5,000-element model,
over loopback against an in-memory store, with a reader thread running flat out:

```
worst fetch (staleness) .. 45.1 ms      ← readers run at full speed through this
worst apply (READ STALL) . 3.7 ms       ← the only blocking part
biggest span ............. 4000 ops
```

For contrast, the ordinary single-operation commits in `ReadOnlyFollowerTour` report a replay stall of **0.075 ms**.
So: a change package three orders of magnitude larger than a typical edit costs consumers under 4 ms of blocking.

Loopback and an in-memory store *flatter the fetch*; a real network and a JDBC-backed store make step 3 larger,
which increases staleness and leaves the stall unchanged. That asymmetry is the useful part — **the delay that grows
with your infrastructure is the one nobody waits on.**

### This is a property of how the lock is scoped, not luck

`ModelFollower.pull()` deliberately re-implements the no-pending-work case of `SynchronizationController.update()`
rather than calling it. `update()` fetches and applies as one unit, so *any* lock wrapped around it is also wrapped
around two network round-trips. The first version of this sample did exactly that, and the same probe measured a
**~90 ms reader stall** — the whole update — instead of 3.7 ms. Scoping the write lock to the replay alone removed
~24× of it.

That discipline no longer lives in the sample. It is `clientkit/projection/GuardedReplica`, which owns the fair
read/write lock, the applier lock, the version stamp and the projection fan-out, and takes the fetch as a callback
so the bad version is not expressible through its API. `ModelFollower` is now one of its callers, holding only what
is genuinely transport-specific: the checkout, the push subscription and the reconcile timer. See
[projection-cache-reference-implementations.md](projection-cache-reference-implementations.md) §"The structural
snag — resolved".

The same trap is why a follower does not use `AutoUpdater`: it applies through an `UpdateGuard` wrapped around the
whole of `update()`, leaving no seam to put the fetch outside the lock. `AutoUpdater` is the editing client's
realtime path — admission gates, deferral, conflict hand-off — and a follower needs strictly less than it offers,
split differently.

### Reads are never torn

The replay is atomic with respect to readers: a consumer sees version *N* or version *N+1*, never a model with half
a change package applied. This matters most exactly when change packages are large, since that is when a partially
applied model would be most obviously broken.

### The catch-up cliff — and where re-checkout wins

The one case that produces a genuinely large span is a follower that has fallen far behind: after an outage, a long
GC pause, or a paused process, `getChanges(base, head)` spans *every* version since. Server-side that walks the
version chain decoding blobs, so it is expensive on both sides.

There is a crossover worth knowing: **replay costs O(span), a fresh checkout costs O(model).** Once a follower is
far enough behind that the span is larger than the model, discarding the replica and checking out again is the
cheaper recovery — and it bounds the worst-case stall by the model size instead of by how long the follower was
away. `ModelFollower` does not implement that cutover; a production follower with long outage windows should, and
should pick the threshold from its own numbers.

Bursts, by contrast, are already handled: version events coalesce, so ten commits arriving together produce one
span. The stall is paid once rather than ten times, at the cost of being proportionally bigger.

## Serving the reads

`Project` implementations are not thread-safe, so appliers and readers must be separated. Two designs, and with the
fetch already off the lock in both, the choice is narrower than it looks — it is only about who pays for the replay:

| | **Read/write lock** (what `ModelFollower` does) | **Snapshot publish** |
|---|---|---|
| Readers | take a read lock; stall for the replay | take nothing — read a `volatile Project` |
| Applier | replays in place under the write lock | replays into a `Project.copy()`, then publishes it |
| Cost per update | none beyond the replay | one model copy |
| Cost per read | one lock acquisition | none |
| Stall scales with | the **span** | nothing — there is no stall |
| Loses when | spans are large | models are large and commits are frequent |

Measured on the same probe, `Project.copy()` of the 5,000-element model took **3–4 ms** — about what replaying 4,000
operations cost. For that shape the two are a wash; copy wins as spans grow, replay-in-place wins as models grow and
spans stay small (the common case).

`ModelFollower` uses a **fair** `ReentrantReadWriteLock` deliberately. With an unfair lock, sustained read load can
starve the applier, and the replica then falls arbitrarily far behind while every read still "succeeds" — the exact
failure this design exists to prevent.

Either way, **stamp the answers**. A follower is eventually consistent by construction; `ModelFollower.version()`
lets a consumer say *how* current a reply is instead of implying it is live.

## Two channels, one of them authoritative

Push decides *latency*. The periodic reconcile decides *correctness*. Set the reconcile interval to the staleness
bound you are willing to accept if the push channel stops delivering entirely, and let push do the rest. A failed
reconcile must leave the replica at its last good version — a follower that cleared or failed its model on a
transport blip would convert a latency event into an outage.

This is not theoretical. In the sample's outage scene, the SSE subscription's reconnect backoff was slower than the
250 ms reconcile, so **the safety-net poll is what recovered the replicas**, not the push channel. Pull remaining
authoritative is what made that a non-event.

## The recommended architecture

**Fan out at the edge, not at Vellum.** One follower per application node: check out once, hold the model, tail via
SSE, serve that node's read traffic locally. Vellum then sees *N* long-lived connections and *N* small deltas per
commit, where *N* is your node count — not your request rate. Reads become memory-speed and stop crossing the
network at all.

This is what the RCP workbench already is, minus the editor — but **do not build the headless version out of
`AutoUpdater`**. An earlier draft of this section recommended exactly that (`AutoUpdater` + `SyncGateway` + a
`ModelMapper`), which contradicts §"This is a property of how the lock is scoped" seventy lines above and would
cost you the ~24× stall that section measures: `AutoUpdater` applies through an `UpdateGuard` wrapped around the
whole of `update()`, so the fetch ends up inside the lock. The pieces you want are `GuardedReplica` (the lock
discipline), a `SyncGateway` for the transport and a `ModelMapper` if consumers need EMF — which is what the
shipped `ModelFollower` is, and it is small precisely because the kit was factored for it.

If consumers are numerous and cannot each hold a model, put a **read tier** in front: read-replica-backed read
services for checkout/history/`getChanges`, writes on the primary, and a small number of followers feeding whatever
cache the consumers actually hit.

```mermaid
flowchart LR
  curator["editing client<br/>(records changes)"] -- commit --> V[("Vellum<br/>version log")]
  V -- "version event (pointer)" --> F1["follower<br/>app node 1"]
  V -- "version event" --> F2["follower<br/>app node 2"]
  V -- "getChanges(base→head)" --> F1
  V -- "getChanges(base→head)" --> F2
  F1 --> R1["local reads<br/>(no network)"]
  F2 --> R2["local reads<br/>(no network)"]
  classDef store fill:#cfe8d4,stroke:#2e7d32,color:#000;
  classDef proc fill:#eef1f5,stroke:#7a869a,color:#000;
  class V store
  class curator,F1,F2,R1,R2 proc
```

## The supported follower

`EmfFollower` in `repository-clientkit-emf` is this pattern as a class to depend on. `ModelFollower` stays the sample: it
is metamodel-neutral, counts everything the measurements above need, and assumes a server that never changes its past.
What `EmfFollower` adds is what happens when that assumption fails.

```java
try (EmfFollower library = EmfFollower.of(client, "library", LibraryPackage.eINSTANCE)
        .signingInAs("reader", password).keptIn(folder).telling(listener).open()) {
    int books = library.read(model -> ((Library) model.resource().getContents().get(0)).getBooks().size());
}
```

**One model, not two.** `ModelFollower` with a `LiveEmfProjection` holds the project twice, neutral and as EMF objects.
`EmfFollower` applies operations straight to the EMF model through `EmfProject`, as an editing workspace does. The lock
discipline is the one above: fetch outside the readers' lock, replay inside it. It does not use `GuardedReplica`, whose
replica cannot be exchanged for another one, and that is what loading the model again does.

**It checks before it applies.** `update(base)` is only right if the server's `base` is the version the follower holds, and
version ids are a counter: a restored backup reaches `v7` again with other content. So it compares the digest of `v0` and
folds the span onto its own history chain. If either differs from the server's, it checks the project out again.

| What happened | What it does |
|---|---|
| The server is unreachable | keeps the last version; tries again after 1 s, doubling to 1 min |
| The server was restored, or the project replaced by another of the same name | loads the model again |
| An operation cannot be applied | loads the model again before any reader sees it; if that fails, `read` throws until it succeeds |
| The state differs from the digest the server has stored for the version | loads the model again |
| The project was upgraded to another metamodel | keeps the last version |
| Signing in or reading is refused | keeps the last version; tries again after 15 min, or at `refresh()` |
| The project is gone | keeps the last version, tells the listener, and stops |

**A lost event stream.** `subscribeVersionEvents` reconnects by itself, and what was committed in between is not reported.
Its new `SubscriptionListener` says when that happened and when the subscription has given up, which it does after ten
failed attempts. The follower asks at once in the first case and subscribes again in the second.

**What it does not do.** It does not compare the cost of a long catch-up with that of a checkout (§"The catch-up cliff").
It keeps no second copy of the model, so an update waits for readers and new readers wait for it. A migration that keeps
the metamodel's id, followed by another commit before the follower asked, is noticed only at the next version with a stored
digest. And a user whose access ended together with the project is told that they may not read it, not that it is gone.

## Gaps to close before running this at volume

All three are smaller than building the projection:

1. ~~**Bound and coalesce the per-connection event queues**~~ — **done** (`RepositoryHttpServer.connectEvents`
   coalesces to the latest head per branch, bounded at 64). What remains from that same rule is moving `publish`
   off the committing thread — see gap 2 and §"Fan-out still runs on the committing thread".
2. ~~**Set the worker pool and shed cap from an explicit follower budget**, or move the SSE endpoint off the
   pooled-thread model.~~ — **done, and both.** Streams detach from the request thread at subscribe time (so
   neither a worker thread nor a shedder permit is held for the connection's life) and are admitted against their
   own `withMaxEventStreams` budget, exported as `vellum_event_streams_open` / `_max` / `_rejected_total`. A
   parked stream still owns a thread on this JVM baseline — see §"Followers per node are capped".
3. **Carry version events on a fleet transport** if followers must attach to read replicas. Still the only genuine
   blocker to scaling followers beyond one node's event fan-out — but no longer a from-scratch design: point a
   `NotificationTransport` at the DB-tail pattern `JdbcAdminEventBus` and `JdbcPresenceRelay` already implement.

## When you would actually want the projection

Only if the queries are about *history* rather than *current state*: "every commit that touched element E", "commits
by author A last week", blame, audit. Those are what
[history-audit-projection.md](history-audit-projection.md) answers, and a follower answers none of them. Confirm
which shape the access pattern really has before spending anything.

## The runnable proof

`vellum-sdk-emf-sample` carries the follower, a tour that exercises it against a real server, and the benchmarks
behind every number quoted here.

**The follower and its tour**

- **`ModelFollower`** — the follower itself: one checkout, a direct subscription to the version-event stream, a pull
  that fetches off-lock and replays under the write lock, a periodic reconcile that swallows transport failures, and
  a `read(Function<Project,T>)` accessor with counters (including the fetch/replay high-water marks above).
- **`ReadOnlyFollowerTour`** — three followers (search indexer, reporting, catalog API) against a real loopback
  server, asserting: replicas converge over push; a read burst causes round-trips bounded by the *reconcile
  cadence* rather than the read count; a commit costs a delta not a model; **reads keep answering after the server
  is stopped outright**, with the version stamp frozen; and the replicas catch back up unaided when it returns.

`ReadOnlyFollowerTourTest` runs it under `mvn test`. A representative transcript:

```
1. Curator shared a 205-element catalog at v0
2. Three followers attached — one checkout each, and that is the last checkout any of them makes
3. Curator committed v1 — all three followers converged over the push channel
4. Served 20203 reads across the three replicas in 59 ms (61000 elements visited); server
   round-trips during the burst: 0 — all of them the background reconcile timer, none of them a read
5. That commit cost each replica 1 operation(s) to apply, against a model of 205 elements
6. Repository stopped.
   Reads kept answering while it was down; every replica still stamps v1 — stale, never wrong
7. Repository back on the same port; curator committed v2 while the followers held a dead stream
8. All three recovered with no intervention and no re-checkout — first to deliver: reconcile
   totals — reads 25209 · server round-trips 7 (pushed 3, reconciles 4, failed while down 1)
```

**~25,000 reads against fewer than ten round-trips** is the asymmetry the pattern exists to produce. The read count
is fixed by the tour; the round-trip count drifts by a couple between runs, because it is set by elapsed time against
the reconcile cadence — which is the point, and is what the burst assertion checks. Timings are from one machine and
are not a performance claim; the *ratio* is the structural property, and the test asserts it.

Which channel wins the recovery race also varies: the reconcile interval is 250 ms and the SSE reconnect backoff is
usually slower, so the safety-net poll typically gets there first. Either outcome is correct — that is what having
two channels, only one of them authoritative, buys.

**Caching on top of the replica**

- **`ProjectionTour`** — the same catalog, one follower, and the two shipped caches registered on its
  `GuardedReplica` at once: a `VersionKeyedMemo` (option B) and a `LiveEmfProjection` (option D). It asserts that a
  20,000-read burst of an O(model) aggregate costs one evaluation, that a commit invalidates without recomputing on
  the applier thread, that both caches carry the replica's version stamp the moment it advances, that option D
  applies the span rather than rebuilding — and that a projection built and never registered then serves a wrong
  answer indefinitely, with `verify()` the only thing that notices. `ProjectionTourTest` runs it under `mvn test`.

Both tours share `SampleServer` and `SampleCatalog`, so their numbers are directly comparable: the same 205-element
model, the same single-operation commits. See
[projection-cache-reference-implementations.md](projection-cache-reference-implementations.md) for what each cache
guarantees and why the tour asserts counts rather than durations.

**All seven caching options are now shipped classes rather than prose.** In `repository-clientkit`:
`VersionKeyedMemo` (B), `RebuildingProjectionCache` (the neutral derive-on-read mechanism), `BufferedProjection`
(F), `BufferedIncrementalProjection` (D+F), and `IncrementalProjection` — the `derive`/`fold` base class that makes
an option-E index about twenty lines and makes its rebuild-and-compare check mandatory rather than advisory. In
`repository-clientkit-emf`: `LazyEmfProjection` (C), `LiveEmfProjection` (D), `BufferedEmfProjection` (F) and
`BufferedIncrementalEmfProjection` (D+F). Option A is the replica itself. Register any of them with
`GuardedReplica.registerNew`, which builds and subscribes in one step so no span can land in between — except D+F,
which carries per-buffer locks and must be read through its own `read(...)`.

*Note the labelling.* An earlier version of this paragraph called `RebuildingProjectionCache` "option C". It is the
metamodel-neutral mechanism option C is built from; C itself is `LazyEmfProjection`, which composes it and supplies
the EMF materialization. That distinction was raised and corrected in
[projection-cache-reference-implementations.md](projection-cache-reference-implementations.md) §"What phase 5
settled" — and this note, which had the same error in the same words, was not updated at the time.

**The benchmarks**

- **`FollowerDelayProbe`** — the diagnostic behind §"What delays consumers see". Run it with your own model size,
  span size, network and datastore; the committed numbers are loopback figures and will not be yours.
- **`FeatureMapCostBenchmark`** — the feature-map cost that motivates the caching question, on the Extended
  Library: the same appends through the neutral algebra and against a live EMF model, the cost of rebuilding the
  projection instead, and whether coalescing helps (it does not). **This is a deliberate worst case** — see
  §"Caching a follower" before generalising from it.
- **`TypicalModelCostBenchmark`** — the same comparisons against `models/typical.ecore`, an ordinary metamodel with
  no feature maps. This is the one to read first if your metamodel has no model groups or mixed content.
- **`BufferedProjectionCeilingBenchmark`** — drives a lockstep double-buffered projection to saturation and watches
  the queue diverge. `-Dshape=featuremap|typical` selects which feature carries the churn;
  `-Dmode=NONE|RESIDENT|MAINTAINED` selects whether the neutral replica is held and updated alongside it.
- **`RepresentationMemoryBenchmark`** — what each representation costs resident, which is what the multi-copy
  caching options have to be budgeted against.

## Audited against the code

Run after the same exercise on
[projection-cache-reference-implementations.md](projection-cache-reference-implementations.md), which turned up
three internal inconsistencies there. The result here is lopsided in an instructive way: **every mechanical
citation held, and the prose contradicted itself twice.**

**What held.** All eight file-and-line citations still land on exactly what this note says they do —
`SynchronizationController:151` (`update()`) and `:169-176` (the `applyRaw` replica guarantee),
`RepositoryHttpServer:900-912` (the 20-second SSE poll), `:349` (the fixed worker pool), `:516`/`:529` (the
load-shedder permit acquired and released around the whole dispatch, which is what makes the "every open stream
permanently consumes a permit" claim true), `:925-935` (the unbounded per-connection queue), and
`VersioningEngine:82-105` (the per-project read/write lock). So did `FollowerDelayProbe`'s 5,000 elements and
4,000 operations, its `Project.copy()` measurement, `GuardedReplica.Stats.maxFetchMicros()`/`maxApplyMicros()`,
the `-Dshape=` and `-Dmode=NONE|RESIDENT|MAINTAINED` benchmark flags, the absence of a re-checkout cutover in
`ModelFollower`, and `DbTailNotificationTransport` existing only as a sketch in two design notes. Line numbers are
the thing you would expect to rot; they did not.

**What did not.**

| where | what was wrong |
|---|---|
| §"The recommended architecture" vs §"This is a property of how the lock is scoped" | The lock section says a follower **must not** use `AutoUpdater`, because it applies through an `UpdateGuard` wrapped around the whole of `update()` and puts the fetch inside the lock — the mistake that section measures at ~90 ms against 3.7 ms. Seventy lines later the architecture section recommended "`AutoUpdater` + `SyncGateway` + a `ModelMapper`" as the headless follower. The shipped `ModelFollower` sides with the first, and its own code comment explains why. |
| §"The runnable proof" vs §"Caching a follower" | "Four of the seven caching options are now shipped classes rather than prose" and, thirty lines later, "None of the options below is implemented as reusable code today." Both were also stale: all seven now ship. |
| §"The runnable proof" | The same list labelled `RebuildingProjectionCache` as "option C". It is the neutral mechanism C is built from; C is `LazyEmfProjection`. **That exact error was found and corrected in the projection note's phase 5, in the same words — and this note, which carried a copy of it, was not touched.** |
| §"Reads scale horizontally" and gap 3 | *(Since fixed.)* Called the fleet notification transport a sketch and "the only genuine blocker", as though the pattern did not exist. `JdbcAdminEventBus` and `JdbcPresenceRelay` both ship it — append to a shared table, per-node tail poller, retention pruning, origin filtering — and the second says in its javadoc that it is the exact shape of the first. The gap is a payload, not a design. |
| `ModelFollower` | Imported `AutoUpdater` and referenced it only inside `//` comments. The note's claim that a follower does not use it was right; the import file said otherwise. |

**The pattern, now seen in two documents.** Every finding is an internal inconsistency — two statements in one
document, or in two documents describing one system, that cannot both be true. None is catchable by a test, a
contract or a compiler, because none of those reads prose. The one new wrinkle here is the option-C mislabel: it
was *already found and fixed*, in a sibling note, by an earlier audit — and fixing it in one place did not fix it
in the other, because nothing knew the two documents shared the claim. A correction is only as wide as the search
that follows it.

## Caching a follower

If reads outgrow a plain walk of the replica, the options and their measured costs are laid out in
[**Where the Cache Goes**](../published/where-the-cache-goes.html) — seven places a cache can attach to the follower
pipeline, with the data flow each one changes. Start with a version-keyed memo: versions are immutable and the
follower's stamp is monotone, so invalidation costs nothing.

Everything beyond that depends on a question worth asking before reading any of the numbers. Every option below
now ships as a class against one seam and one conformance contract —
[projection-cache-reference-implementations.md](projection-cache-reference-implementations.md) records what each
one guarantees, what an adopter needs beyond the implementation, and what three audits of that work turned up.

### First: does your metamodel contain a feature map?

A feature map is how EMF represents an XSD model group or mixed content — an `EFeatureMapEntry` attribute, usually
with a `kind=group` annotation, with member references delegating to it. `Library.people` in the Extended Library is
one, which is why it was chosen to stress this. **Most metamodels do not have one**, and the difference is not a
detail:

| | feature map (`Library.people`) | ordinary containment list (`Catalog.entries`) |
|---|---|---|
| Replay, EMF ÷ neutral | up to **450×**, and growing with model size | **1.0–2.5×**, flat in model size |
| Realistic mixed change package | ~93 µs per operation | **0.4–0.7 µs** per operation |
| Double-buffered projection ceiling | 3,600–4,500 ops/sec | **168,000–190,000 ops/sec** |
| Full rebuild (`toResource`) | ~43 µs per element (1,370 ms at 32k) | **~2 µs** per element (63 ms at 32k) |

EMF's `FeatureMap.add` maintains containment and inverse state *and* translates a group index into a per-member
index on every entry; an `EList` append is an array append and an indexed insert is an array copy. That single
difference is the whole 40× on the ceiling.

### If it does not — keep one live projection and stop

At sub-microsecond per operation, keeping a typed EMF view in step with each commit is not a cost worth engineering
around. Hold one live projection, update it in the same write-locked replay that advances the replica, and spend
your attention on the lock discipline instead.

Two corollaries, both of which invert advice that the feature-map numbers supported:

- **Rebuilding per version is the expensive option here, not the safe one.** `toResource` costs O(model) whatever
  the commit contained — 63 ms at 32,000 elements — against 0.3 ms to replay a 500-operation package. Incremental
  wins by more than two orders of magnitude, and the crossover is a change package of roughly 100,000 operations.
- **The derived member-view trap does not apply.** Member views (`Library.writers` over the `people` group) are
  O(n) for indexed access *and* for `size()`, so an indexed loop over one is quadratic. A metamodel without groups
  has no member views to index badly.

### If it does — the option set earns its keep

Then the ceiling is real, and the published page is the guide: pick by commit rate rather than by model size, keep
the neutral model authoritative, and treat the typed view as something you rebuild rather than something you
maintain. Options C, F and D+F all exist to dodge a cost that only exists here.

### What does not depend on the metamodel

The structural properties of the follower are unchanged either way, and they decide as much as throughput does: the
write lock scoped to the replay and not the fetch (§"This is a property of how the lock is scoped"), the
staleness-versus-stall split (§"What delays consumers see"), the catch-up cliff (§"The catch-up cliff"), and the
fact that a rebuild or a copy holds two projections at once, so the peak is what to budget rather than the steady
state. A live projection updated under the write lock still stalls readers for the length of the replay. On an
ordinary metamodel that replay is simply much shorter.

The one number here that is *not* shape-independent and is quoted as though it were: `RepresentationMemoryBenchmark`
puts an EMF projection at roughly 0.7× the neutral replica, measured on the feature-map shape, where the EMF side
carries a map entry per element. A model spreading its elements across ordinary containment references has a
different constant. Re-run it against your own metamodel before sizing a multi-copy option.
