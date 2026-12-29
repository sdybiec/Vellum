# Snapshot cache — operator guide

The snapshot cache is the middle tier between the versioning engine and a byte-backed store (§12). A
database-backed `PersistenceProvider` re-reads and re-decodes every version on each `resolve` /
`getChanges` / `history`; the cache serves **decoded versions from memory** instead, so a hot-head resolve
is ~9× faster than raw JDBC (§14.9). A server launched from configuration has it **on by default**
(`vellum.cache.enabled=true`, a 256 MB budget) — budget for that memory, and set `vellum.cache.enabled=false`
to run the raw store. It is bounded, so it keeps the store's flat baseline heap plus a hot working set, never
the whole history.

This note is the operator's view: the configuration options, how to size and retune the budget, the metrics
that diagnose it, and the per-tenant opt-out.

## Configuration options

The cache is a **config change**, not a code edit. The `vellum.cache.*` keys ([config
reference](config-reference.md)) are read by `CachingProviderFactory`, which assembles the tier at bootstrap —
enabling it, sizing the budget, opting tenants out, and attaching the diagnostic:

```java
// Config-driven (the ops path): the vellum.cache.* keys decide everything.
var assembly = CachingProviderFactory.assemble(config, jdbcProvider, tenantOf);
if (assembly.cache() != null)    metrics.trackSnapshotCache(assembly.cache()::stats);   // hit ratio + residency
if (assembly.profiler() != null) metrics.trackReuseDistance(assembly.profiler());        // reuse-distance histogram
PersistenceProvider store = assembly.provider(); // the raw delegate when vellum.cache.enabled=false
```

The factory reads `vellum.cache.enabled` (off ⇒ the raw store), `vellum.cache.budget` (the byte budget),
`vellum.cache.disabled-tenants` (the per-tenant opt-out, resolved through the `tenantOf` mapping), and
`vellum.cache.reuse-profiler.sample-rate` (>0 ⇒ attach the diagnostic). Under the covers it is still the same
wiring, so a deployment that needs a different **engine** binds it directly (or passes a pre-built
`SnapshotCache` to the factory's override overload):

```java
BoundedSnapshotCache cache = new BoundedSnapshotCache(256L * 1024 * 1024); // 256 MB byte budget
CachingPersistenceProvider store = new CachingPersistenceProvider(jdbcProvider, cache)
        .withCachePolicy(p -> !sensitiveTenants.contains(tenantOf.apply(p)))  // per-tenant opt-out
        .withReuseProfiler(new ReuseDistanceProfiler(256L*1024*1024, 8L*256*1024*1024, 16)); // optional diagnostic
metrics.trackSnapshotCache(() -> cache.stats());   // export hit ratio + residency
metrics.trackReuseDistance(profiler);              // export the reuse-distance histogram
```

| Option | Default | How set | Effect |
|---|---|---|---|
| **Enabled** | **on** | `vellum.cache.enabled` (or wrap with `CachingPersistenceProvider` directly) | Set `false` to run the raw store |
| **Byte budget** | `256MB` | `new BoundedSnapshotCache(bytes)`; **`resize(bytes)`** at runtime | The memory ceiling — how much of the working set fits |
| **Eviction policy** | size-weighted LRU | the `SnapshotCache` SPI | Bind a frequency-aware impl (e.g. Caffeine W-TinyLFU) for skewed access |
| **Weight codec** | `BinaryVersionCodec` | `new CachingPersistenceProvider(delegate, cache, codec)` | How versions are sized for the byte budget |
| **Per-tenant toggle** | cache all | `withCachePolicy(Predicate<String>)` | Bypass the cache for opted-out (encryption-sensitive) projects |
| **Reuse-distance profiler** | off | `withReuseProfiler(...)` + `trackReuseDistance(...)` | The thrash-vs-no-reuse diagnostic (below) |

The byte budget is the primary knob. It is **hot-reloadable**: `cache.resize(newBytes)` retunes it live —
shrinking evicts LRU-first to fit, growing admits more — so an operator can react to the signals without a
restart. There is deliberately **no TTL** (versions are immutable, never stale while their project exists) and **no entry-count cap**
(the byte budget is the ceiling, correct given snapshot sizes vary ~45× across models).

## What the cache holds, and what that means for a `resolve`

The cache holds versions in **two representations under one budget**, and which one a read gets depends on what
it asked for:

- `version()` serves the whole version — its change package **and** its snapshot, which is what a history walk
  or a `getChanges` wants;
- `lazySnapshotAt()` serves the snapshot alone, with no change package, which is all a resolve reads.

**Both now hold the blob rather than a graph.** As of 2026-10-15 a decode reads its snapshot through the stored
bytes too (ADR 0017 §5.2), so the difference between the two entries is what else they carry, not how the
project is held. Each caller gets its own project over the shared bytes.

So a resolve with the cache in front pays **neither** a blob fetch nor a whole-project materialisation. That is
new as of **2026-10-15** and the history matters for anyone reading older notes or heap profiles:

> Until then `CachingPersistenceProvider` did not implement `LazySnapshotReads` at all. `VersioningEngine`
> probes the **outermost** provider for that interface, so a cache in front of a lazy-capable store *removed*
> the capability — and since the cache is on by default, **the documented default configuration materialised the
> whole project on every resolve**, which is the opposite of what phase 6 was built for. Forwarding the
> capability alone was measured and rejected: it replaces the memory hit with a fresh `SELECT data` per resolve,
> at 2–18× the time with H2 in process and the I/O therefore free (`WhatAResolveCostsByProviderTest`). Caching
> the bytes costs neither.

`WhichPathAResolveTakesTest` pins which path each provider takes; `TheCacheHoldsTheBlobTest` holds the
invariants. Two things an operator should still know about the budget:

- **`residentBytes` is a lower bound, by about a tenth, on both kinds of entry.** Each is weighed at the
  blob's length — for a `version()` entry that is `sizeOf`, which equals the encoded length to the byte — and
  **measured 2026-10-15** (`HowMuchBiggerAGraphIsThanItsBlobTest`, three runs over four models from 231 to
  30,292 elements) each retains **1.10–1.36×** that. The margin is the offset index built over the bytes, which
  ADR 0017 §6 estimated at 1.11× from an element count. So size a budget against `resident_bytes` plus roughly
  a tenth, not against a multiple of it.

  > **That is new as of the same day, and the figure it replaces is worth keeping in view.** Until a decode
  > read its snapshot through the blob (ADR 0017 §5.2), a `version()` entry was weighed at the blob's length
  > while retaining the graph decoded from it — measured at **7.9–10.7×**, so a 256 MB working set of decoded
  > snapshots was 2 GB of heap and this file could only call the gauge "a lower bound". Anyone reading an older
  > heap profile, or running a build before that change, is reading the 10× regime.
  >
  > ADR 0017 §5.2 put that ratio at "about 4×", from the embedder's heap dump — 1,476 bytes per element
  > resident against 372 encoded — and the measurement says the figure does not transfer. **The resident half
  > of it does**: a materialised element costs 1,300–1,632 bytes here, across two metamodels and a 130× range
  > of model size. What differs by 2.3× is the *encoded* half — 152–164 bytes per element on these fixtures
  > against 372 on the embedder's — because a blob is what the elements actually contain, and Gutenberg books
  > carry short titles where a Sonoteca element carries paths, hashes and timestamps. **A retention ratio is
  > not a constant of this cache and should not be quoted as one.**
  >
  > **Two things still retain a graph**, both deliberate: the store's `withEagerSnapshotReads()` opt-out, and a
  > read that is about to rewrite its row under `vellum.store.reencode-on-read`. A deployment running either is
  > back in the 10× regime for the entries it reads that way.
  >
  > **And none of these figures is for an entry whose bulk is a change package.** The import heap dump behind
  > `SnapshotCacheUnderABulkImportTest` puts that one at roughly **1.5×** a 256 MB budget. "Retained heap over
  > recorded weight" depends on what the entry is holding: a resolve working set is snapshots, a bulk import's
  > is operations.
- **`residentBytes` is a floor, not a bound, while readers are in flight.** A `SnapshotIndex` holds its `byte[]`
  with a strong field and a project holds the index, so evicting an entry drops only the *cache's* reference:
  ordinary reachability keeps the array alive for as long as anything reads through it. Under pressure the cache
  can therefore evict its whole working set, report the bytes freed, and free nothing. There is no failure mode
  here — a live reader goes on reading correctly — but an eviction rate climbing while `resident_bytes` stays
  flat means readers are holding it, not that the gauge is broken.

Neither is a reason to run without the cache: on a datastore-backed deployment it is still the difference between
re-reading every version and serving the working set from memory.

## Sizing the budget

1. **Estimate the working set** = (active projects × their nearest-snapshot size) + recent-resolve churn.
   Snapshot size ≈ `resident_bytes / entries` from a running server, or the codec/retained-heap benchmarks
   offline (≈ encoded size — ~8 MB for a 30k-element model, ~175 KB for a small one). **That is the weight, and
   retention is about a tenth more** (the ratio above) — unless the store runs with the eager opt-out or a
   format migration in flight, where a decoded entry still holds a graph at ~10× its weight.
2. **Leave heap headroom.** The cache budget must coexist with the **transient per-checkout heap** (peak ≈
   concurrent-checkouts × model-size, from `TransientHeapConcurrencyBenchmarkTest`) and GC headroom.
   Over-budgeting the cache steals from that transient pool and *causes* OOM under load — so budget =
   f(`-Xmx`, expected concurrency, model size), not "as large as possible."
3. **Find the knee offline.** `SnapshotCacheBenchmarkTest`'s budget sweep prints hit ratio vs budget for a
   representative model (thrash ~0.03 → ~0.86 once the working set is resident) — start the budget just above
   that knee.

## Metrics to watch

All on `/metrics` once `trackSnapshotCache` / `trackReuseDistance` are wired:

| Metric | Type | Use |
|---|---|---|
| `vellum_snapshot_cache_hit_ratio` | gauge | The headline — fraction of the reads it was asked to serve that came from memory. **Probes that admit nothing on a miss are not counted** (`branchOf`, `headerOf`, `carriesSnapshot`): a lookup the cache was never going to be able to serve is not a miss. Counting them made a hot-head resolve served entirely from memory read 0.49 |
| `vellum_snapshot_cache_hits_total` / `_misses_total` | counters | `rate()` for hit/miss throughput |
| `vellum_snapshot_cache_evictions_total` | counter | Eviction *rate* — the thrash indicator |
| `vellum_snapshot_cache_resident_bytes` | gauge | Memory held; compare against the budget |
| `vellum_snapshot_cache_entries` | gauge | Entry count; `resident/entries` = mean entry size |
| `vellum_snapshot_cache_reuse_distance_bytes` | histogram | Reuse-distance distribution (sizing signal) |
| `vellum_snapshot_cache_cold_accesses_total` | counter | Never-reused accesses (the no-reuse signal) |

## Diagnostic runbook

Read **hit ratio together with `resident_bytes` vs the budget** — that separates the two failure modes; the
reuse-distance histogram then confirms it in one signal:

| Symptom | Signals | Cause → action |
|---|---|---|
| Low hit ratio | `resident_bytes` pinned at budget **+** high `rate(evictions_total)` (≈ miss rate); reuse-distance mass in `(budget, 8×budget]` | **Undersized (thrash)** → grow the budget (`resize`) |
| Low hit ratio | `resident_bytes` well below budget, few evictions; **cold bucket dominates** the reuse-distance histogram | **No reuse** (scan/mining workload) → the cache can't help; don't grow it, consider bypass |
| Hit ratio rising after a deploy | short-lived | **Cold cache warming** → ignore; alert only on *sustained* low ratio |

The reuse-distance histogram is the single-signal shortcut: **mass above the budget** ⇒ a bigger cache would
help; a **dominant cold bucket** ⇒ no reuse to capture at any size. (It is a diagnostic with a
synchronization cost — enable it temporarily, or sampled under load via the profiler's sample rate.)

## Alerts & SLOs

- **Page** on *sustained* `hit_ratio < threshold` **AND** `resident_bytes ≈ budget` (a genuine capacity
  problem). A low ratio with `resident_bytes` *below* budget is a no-reuse workload, not a page.
- **Warn** on `rate(evictions_total)` spikes — early thrash warning.
- Cross-check checkout p99 (the `MetricsTracer` operation histograms, [SLOs](slos-and-alerting.md)) moving
  inversely with `hit_ratio` to confirm the cache is on the critical path.

## Per-tenant opt-out (encryption)

Cached versions decode to **plaintext in heap**, extending the plaintext residency window. An
encryption-sensitive tenant opts out with `withCachePolicy` — its projects bypass the cache entirely (no
get, no put), keeping decoded state only for a resolve's transient lifetime, at the cost of a decode per
read. Compose the predicate with the same tenant mapping the [encrypting codec](config-reference.md) uses:

```java
provider.withCachePolicy(p -> !sensitiveTenants.contains(tenantOf.apply(p)));
```

## Fleet notes

The cache is **per-node**, and the nodes send each other nothing about it. Versions are immutable, so a cached
entry is right for as long as its project exists. A project shared under a deleted one's id continues its version numbers
(schema V21), but one deleted by an older node leaves no record of them, and then the version ids start again. Every project therefore has a random token, `projects.incarnation` (schema V20), and a node
reads it at the start of each operation and drops the project's entries when it has changed. That is a
primary-key lookup, two for a checkout and four for a commit. One takes about 5 µs on an H2 database in the same
process and about 80 µs on PostgreSQL over a local connection. Across a network each is a round trip.

A node older than V20 neither writes the token nor reads it. Until every node is newer, don't share or import a
project under a deleted one's id.

Each node warms its own hot set, so **route a project's
clients with some stickiness** (session affinity by project) or every node caches everything: lower aggregate
hit ratio and wasted memory. Without stickiness, expect lower per-node hit ratios and budget accordingly.
