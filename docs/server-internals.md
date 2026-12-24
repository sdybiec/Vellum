# Server internals — the performance & cost model

A firm mental model of how a request flows through the server, what each operation *costs* in terms of the
tunables, and which pluggable **seam** owns that cost — so a developer or operator can reason from a symptom
to a subsystem to a signal. Every cost claim below points to the metric that shows it (§13.3.1) and the
benchmark that measures it (§14.9); this doc is the connective tissue over the [specification](Vellum-Specification.md)
and the [rendered diagrams](diagrams/README.md), not a replacement for them.

## The layers

A request passes through a fixed stack; each layer is a **seam** (an interface with a default and a
production binding), so "what does this cost here?" is usually "which binding is in play?"

```
client ──▶ transport ──▶ RepositoryService ──▶ CommitCoordinator ──▶ VersioningEngine ──▶ PersistenceProvider ──▶ store
          (RepositoryEndpoint)  (auth, quota,       (serialize the        (version tree:      (+ SnapshotCache,        (in-memory
                                 idempotency,        commit critical       resolve = snapshot   + VersionCodec,          | JDBC)
                                 lock, notify)       section)              + replay)            + cipher)
```

See [`architecture-overview.svg`](diagrams/architecture-overview.svg) (§3) and
[`persistence-providers.svg`](diagrams/persistence-providers.svg) (§12).

## Request lifecycles

**Commit** (§7.1) — the write path, and where the tracing spans attach:

0. **Vintage check, before anything is spent** (§14.1) — only when the client *declared* a metamodel id
   (`commitDeclaring`, or the `X-Declared-Metamodel` header over HTTP). If the project recorded one when it was
   shared and the two differ, the commit is refused with `CommitRejectedException.Reason.METAMODEL_SKEW` +
   `vellum_commit_metamodel_skew_rejections_total`. It is a string comparison against the project row: no lock,
   no base version, no resolve. It runs **before** the stale-base and lock checks on purpose — those two mean
   "retry differently", this one means "do not retry", and a client told to update would loop forever. A null
   declaration, or a project with no recorded id, skips it entirely.
1. `RepositoryService.commit` opens the `commit` span, then enters `CommitCoordinator.inCriticalSection(projectId, …)`
   — **serialized per project** (single-writer), so the check-and-append cannot interleave into a lost update.
2. Inside (`commit.criticalSection` span): idempotency check (`CommitTokenStore`) → `sync`-lock check
   (`LockStore.heldByOther`) → **head check** (base == branch head, else `CommitRejectedException` +
   `vellum_commit_stale_base_rejections_total`) → **validate** (`commit.validate` span, resolves the base) →
   **append** (`commit.append` span; writes a snapshot here every *N* versions) → **audit** (`commit.audit`
   span, only under the `FLAG` posture) → record `vellum_commits_total`, record token, publish a `VersionEvent`.
3. **Which of those two conformance steps runs is a per-writer choice** (§14.1,
   [ADR 0019](adr/0019-optional-per-writer-metamodel-conformance.md)). A `ConformancePolicy` is asked once per
   commit — *before* `commit.validate` resolves anything, so declining to govern a writer costs a map lookup —
   and returns `OFF` (no conformance validation at all), `FLAG` (**the default**: validate in `commit.audit`,
   *after* the append, and record a `ConformanceFinding` + `vellum_commit_conformance_findings_total`; the
   commit stands) or `REJECT` (validate inside `commit.validate` and refuse with `ValidationException`, no
   state change). Both paying postures resolve the base and validate — fully on a base nothing has proven
   conformant yet, incrementally otherwise — so `FLAG` removes the refusal and not the cost, and it sits
   **inside the critical section**, where it serializes other writers on the project. A validator that *throws*
   under `FLAG` is counted as `vellum_commit_conformance_validator_failures_total` and never propagated: the
   version already exists, and that failure otherwise reads exactly like a conformant fleet.
   One rule is refused more narrowly: under `REJECT`, a duplicate `eKeys` key is refused only when the commit
   introduces it. One that was there before is recorded as `FLAG` records it, and the version is not marked proven
   ([ekeys-support.md](design/ekeys-support.md)).
4. **Which of those two validations a paying posture runs — full or incremental — is the conformance
   watermark's answer** ([ADR 0019](adr/0019-optional-per-writer-metamodel-conformance.md) slice 4). A clean
   validation records `projects.conformant_version` plus a `conformant_proof` naming what proved it — the
   metamodel id, a SHA-256 of the stored `.ecore`, and the validator's `provenance()` — and a later commit
   validates only its change's closure when the proof it would compute *now* matches the recorded one against
   the base it is building on. So a restart, or a second node, no longer re-validates a whole model to get
   back to where the fleet already was; the marker used to be a map in heap, which made every process's first
   governed commit on a project a full validation. A mismatch, an absent record, an unreadable one or an
   unwritable one all fall to full validation: nothing about an optimisation may fail a commit, and the
   fallback is slower rather than wrong. The one staleness the proof cannot see is a validator whose *rules*
   changed without its class name or the artifact changing — `RepositoryService.forgetConformanceWatermark`
   discards one project's proof, which is the lever after upgrading a validator in place.
5. **Where `FLAG`'s validation runs is the embedder's choice**
   ([ADR 0019](adr/0019-optional-per-writer-metamodel-conformance.md) slice 5). By default it is step 2's
   `commit.audit`, on the committing thread and inside the critical section, so the posture removes the refusal
   and not the cost. `RepositoryService.withAsyncConformanceAudit(Executor)` moves it: the commit appends,
   queues the version's id with its branch and writer, and returns, and an examiner re-resolves that version on
   the supplied pool under its own `conformance.audit` root span. A flagged commit then costs the committing
   thread what an ungoverned one costs — no resolve, no apply, no artifact hash — which a test asserts by
   counting the provider's version decodes per thread. The queue holds ids and never projects, and the examiner
   re-resolves, because a finding is derived; the work moves off the commit and grows by one decode.
   `REJECT` cannot use this and does not: a refusal arriving after the version exists is not a refusal.
6. **An asynchronous audit makes a conformance report a lower bound**, and that is the price rather than a
   detail. "No finding for version V" meant "V was examined and was clean"; with a backlog it means that *or*
   "V has not been examined yet". So the audit publishes `backlog()` and `examined(projectId)`, and the scrape
   gains `vellum_commit_conformance_audit_backlog`, exported as `-1` when no audit is attached so that
   "flagging runs inline" and "the audit has caught up" are different readings. A full queue
   (`MAX_PENDING_PER_PROJECT`, 64), a refusing executor and a closed audit each send the examination back to the
   committing thread and count a back-pressure event: the degradation is a slower commit, never an unexamined
   version. One project's examinations are drained in commit order by a single examiner, so each proves the
   next one's base and the incremental path above survives a burst — back-pressure, which examines the newest
   version while older ones wait, is what loses it.
7. **A client can ask what the server checks, and whether a change would pass, without committing**
   ([ADR 0019](adr/0019-optional-per-writer-metamodel-conformance.md) slice 6). `conformanceSchemaOf(projectId)`
   returns the project's metamodel as **data** — the projection the server's own validator holds — through the
   `ConformanceSchemaSource` capability, so a validator with no data form reports as *undescribable* (empty)
   rather than as unconstrained. `dryRunConformance(projectId, branch, base, change, owner)` resolves the base,
   applies the change to that copy and validates it under the caller's posture **outside** the per-project
   critical section, writing nothing: no version, no finding, no watermark, no counter. It is WRITE-authorized,
   because the verdict is about a state the caller composed and it costs a resolve with none of a commit's
   accounting. Both are questions rather than steps of the commit, and neither can refuse one.

**Checkout / resolve** (§6.2) — the read path. `VersioningEngine.resolve` walks a version back to its nearest
ancestor **snapshot** (each hop a `PersistenceProvider.version` call — a `SnapshotCache` hit or a store
decode), records `vellum_resolve_replay_depth`, then **replays** the intervening change packages forward onto
a deep copy of the snapshot state.

**Sync** (§7.3) — locked update+commit: `acquireLock` → `update` (one call: head + span) → `commit` →
`releaseLock`. Five client round-trips (the WAN cost — [`HighLatencyTransportBenchmarkTest`](Vellum-Specification.md#149-performance--concurrency-benchmarks)); server-side the lease shows as `vellum_lock_hold_seconds`.

## The cost model

Each operation's dominant cost as a formula in the tunables, with the signal that reveals it and the
benchmark that measures it:

| Operation | Dominant cost | Set by | Signal | Benchmark |
|---|---|---|---|---|
| **resolve / checkout** | snapshot decode + **replay-depth × per-op-apply** (or a `SnapshotCache` hit) | snapshot interval; cache budget | `vellum_resolve_replay_depth`; `vellum_snapshot_cache_hit_ratio` | `SnapshotPolicyCurve`, `SnapshotCache`, `EndToEnd` |
| **commit** | the **per-project serialized critical section** + validate(resolve base) + append (+ periodic snapshot) | coordinator binding; snapshot interval | `vellum_commits_total`, `staleBaseRejectionRatio`; `commit.*` spans | `CommitCeiling`, `FleetThroughput`, `SyncScenario` |
| **update / merge** | `getChanges` span × conflict detection **O(local × incoming ops)** | how far the client diverged | `getChanges` span duration | `LongDivergenceMerge`, `SyncScenario` |
| **sync lock** | lease hold time; contention = **rejections** (non-blocking lease → clients retry) | client lock scope | `vellum_lock_hold_seconds`, `_acquires_rejected_total` | `ConcurrencyInvariant` (correctness) |
| **notification fan-out** | **O(subscribers)** dispatched inline on the commit thread | subscriber count | (fan-out is on the commit critical path) | `NotificationFanout` |
| **encode / store** | codec (serialize) + optional cipher, **per version** | codec & cipher binding | cipher-latency histogram (via `MetricsTracer`) | `CodecCipher` |

The two levers everything turns on: **snapshot interval** (replay cost vs snapshot storage — the
[`SnapshotPolicyCurve`](snapshot-cache.md) knee) and **coordinator scope** (the per-project commit ceiling —
[`FleetThroughput`](capacity.md), which scales by *spreading across projects*, not by piling nodes onto one
hot branch).

## The memory model

Server memory has three distinct pools; conflating them is the usual capacity mistake:

| Pool | Scales with | Bounded by | Signal / benchmark |
|---|---|---|---|
| **Retained** (history in heap) | provider choice × history | the provider: in-memory grows ~linearly with history; **JDBC keeps ~nothing** (decode per read) | `RetainedHeapByProvider` |
| **Transient** (per checkout) | **concurrent in-flight checkouts × model size** | request admission / a checkout semaphore; partitioned checkout (§14.4) relaxes it | `TransientHeapConcurrency` |
| **Cache** (hot set) | working set, capped at the budget — which caps the *recorded weight*; an entry retains ~1.1× it, or ~10× under the eager opt-out or a pending re-encode ([snapshot-cache.md](snapshot-cache.md)) | `SnapshotCache` byte budget (hot-reloadable) | `vellum_snapshot_cache_resident_bytes` |

The cache budget must **leave headroom for the transient pool** — over-budgeting the cache steals from the
per-checkout peak and *causes* OOM under load. See [capacity.md](capacity.md) and [snapshot-cache.md](snapshot-cache.md).

## The seams (SPI catalog)

Each row: the interface, its role, the **default** binding, the **production** binding, and the cost or
failure mode it owns — the first thing to check is which binding is wired.

| Seam | Role | Default | Production | Cost / failure mode |
|---|---|---|---|---|
| `PersistenceProvider` | version storage | `InMemoryPersistenceProvider` | `JdbcPersistenceProvider` (+ `CachingPersistenceProvider` decorator) | in-memory heap grows with history; JDBC pays a decode per read (the cache is the middle tier) |
| `SnapshotCache` | decoded-version cache | `BoundedSnapshotCache` (size-weighted LRU) | (Caffeine bindable) | thrash if under-budget; plaintext residency (per-tenant opt-out) |
| `CommitCoordinator` | serialize the commit critical section | `LocalCommitCoordinator` (one JVM) | `JdbcCommitCoordinator` (fleet, row lock) | the **per-project serialization ceiling** — the hard limit on one hot branch |
| `LockStore` | `sync` lease | `InMemoryLockStore` | `JdbcLockStore` | without a shared store, locks aren't honored across nodes |
| `CommitTokenStore` | idempotent-commit dedup | `InMemoryCommitTokenStore` | `JdbcCommitTokenStore` | a retry landing on another node double-appends without a shared store |
| `VersionCodec` | encode a version to bytes | `JavaSerializationVersionCodec` / `BinaryVersionCodec` | `EncryptingVersionCodec` (at rest) | serialization size/speed + cipher overhead (~+6–19% encode) |
| `SnapshotPolicy` | snapshot interval per project | `InMemorySnapshotPolicy` (fixed / runtime override) | `JdbcSnapshotPolicy` | wrong interval → deep replays or wasted snapshot storage |
| `RepositoryEndpoint` | client-facing server ops | `RepositoryService` (in-process) | `RepositoryHttpClient` / `HessianRpcClient` | round-trip tax on a WAN (commit 1, update 2, sync 5) |
| `NotificationTransport` | server→client events | `InMemoryNotificationTransport` | WebSocket/SSE gateway | inline fan-out is O(subscribers) on the commit thread — offload at scale |
| `PartitioningStrategy` | split an over-heap model | `NoPartitioningStrategy` | `TesseraPartitioningStrategy` / `ContainmentFragmentingStrategy` | bounds resolve/checkout heap for models larger than a snapshot (§14.4) |
| `Tracer` | span emission | `Tracer.NOOP` | `MetricsTracer` → OTel | the operation-latency histograms and error counters ([SLOs](slos-and-alerting.md)) |
| `TenantKeyring` / `PayloadCipher` | encryption at rest | `InMemoryTenantKeyring` / `AesGcmPayloadCipher` | `HsmTenantKeyring` / `HybridPayloadCipher` | cipher latency on encode/decode; key availability gates reads |

Quota seams (`CommitQuota`, `IdentityQuota`, …) sit in the secured commit path and reject over-limit
requests; their overhead is measured by `SyncScenarioBenchmarkTest`'s secured-commit arm.

## Using this to diagnose

Start from the symptom, land on the seam, confirm with the signal:

- **Slow checkout** → resolve cost → `vellum_resolve_replay_depth` high ⇒ widen-vs-tighten the snapshot
  interval, or check `snapshot_cache_hit_ratio`. ([snapshot-cache.md](snapshot-cache.md), `SnapshotPolicyCurve`)
- **Commit throughput plateaus** → the `CommitCoordinator` per-project ceiling ⇒ spread load across projects,
  not nodes. ([capacity.md](capacity.md), `FleetThroughput`)
- **OOM under load** → the transient pool (concurrent checkouts × model size), often squeezed by an
  over-sized cache budget. (`TransientHeapConcurrency`, [capacity.md](capacity.md))
- **Rising commit rejections** → optimistic contention on a hot branch head ⇒ locked `sync` or finer
  branching. (`staleBaseRejectionRatio`)
- **Slow sync on a remote client** → round-trip tax; minimize round-trips, not bandwidth. (`HighLatencyTransport`)

The full symptom → signal → fix router — with the discriminating signal for each multi-cause symptom — is in
[diagnosing-performance.md](diagnosing-performance.md); the per-subsystem runbooks resolve each:
[snapshot-cache.md](snapshot-cache.md), [capacity.md](capacity.md), [slos-and-alerting.md](slos-and-alerting.md),
[config-reference.md](config-reference.md).
