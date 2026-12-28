# Resolving a version

*How a stored version becomes a project state, what the two costs in that are, and why the cache in front of it
needs no invalidation protocol.*

[The snapshot cache operator guide](../snapshot-cache.md) covers configuration, sizing, metrics and the runbook.
This is the layer beneath it: why the design has the shape it has, and which of its properties are load-bearing.

---

## 1. Two costs, two levers, and they do not substitute

`resolve` walks back from the target version until it finds one carrying a snapshot, then replays the
intervening change packages forward onto a copy of that snapshot's state. That is two different costs:

| Cost | Grows with | Bounded by |
|---|---|---|
| **The walk** — a store read and a decode per hop | how far back the nearest snapshot is | the **cache** |
| **The replay** — applying operations to a state | the same distance, times package size | the **snapshot interval** |

They grow with the same number and they are relieved by different things. The cache removes the I/O and decode
on the walk; it does nothing about the replay, because replay is CPU over operations already in memory. The
snapshot interval shortens both, but only for commits made after you change it.

> An operator whose resolves are slow because the replay is deep gets nothing from a larger cache budget, and
> the hit ratio will look healthy the whole time.

The default interval is 5, and the engine records replay depth as a metric precisely so the two can be told
apart.

## 2. Six things here are called a snapshot

Worth a table, because the names collide in a way that misleads at exactly the moment someone is debugging one
of them.

| Name | What it actually is |
|---|---|
| `Snapshot` | The full project state stored on some versions |
| `SnapshotPolicy` | How often to *write* one |
| `SnapshotInterval` | The admin-facing value that policy carries |
| `SnapshotSource` | The **checkout** half of the repository — handing a client a baseline |
| `ViewSnapshot` | An edit-session concept, unrelated to versioning |
| `SnapshotCache` | **A cache of decoded `Version` objects.** Not of snapshots |

The last one is the trap. `SnapshotCache` is keyed by `VersionId` and holds whole decoded versions —
change package included — because what the walk re-reads is versions, not snapshots. A version carrying no
snapshot at all is cached on exactly the same terms as one that does.

## 3. The cache needs no invalidation protocol, and that is not the cache's doing

History is append-only. A version never changes after it is written, so a cached version is **never stale**, and
eviction exists purely to bound memory rather than to maintain coherence.

Follow that through and the interesting consequence appears: **a per-node cache is coherent across a whole fleet
with no messaging at all.** No invalidation broadcast, no generation counters, no cross-node bookkeeping. Node B
committing cannot make node A's cache wrong, because the commit produces a *new* id that node A has simply never
seen. Nor is invalidation needed on append locally, for the same reason.

That is worth naming as a property of the **data model**, not of the cache. The cache is a plain LRU; what makes
it safe to run one per node with no protocol is that the thing it caches is immutable. A design that versions by
mutating state in place would need the whole invalidation apparatus, and no amount of care in the cache would
substitute.

One more piece makes sharing safe: `resolve` reads the snapshot's state through a call that **deep-copies per
invocation**, so replay mutates a copy and a cached version is never written through.

## 4. Except three times — and the last one is a security property

Three places genuinely have to reach into the cache, and they are worth separating because only one of them is an
optimisation.

**Retention pruning.** When a version is pruned, its cache entry is invalidated so the cache does not pin bytes
the store has dropped. Housekeeping.

**A project id used again.** §3 holds within one project. Delete the project and share another under its id, and
`v0` is another version. This section used to leave that out, and so did the code: a node that had not done the
deletion served the old project's content to the new one's members, and a commit through it could store that
content as the new project's state. Each project now has a random token, and a node compares it at the start of an
operation (`PersistenceProvider.incarnationOf`). That is a question to the store, and still no message between nodes.

**Crypto-shred, which is not an optimisation either.** The cache holds **decoded** versions. With encryption at rest on, the database
holds ciphertext and the cache holds the plaintext behind it. Destroying a tenant's key therefore makes the
store unreadable and leaves that tenant's history being served from memory until eviction or restart — a
plaintext copy standing entirely outside the reach of the erasure, which is precisely the property the erasure
claims cannot exist. So a shred must evict the whole project.

The code's own note on this is the sentence to carry away: *wiring the cache is what created this — before,
there was no second copy to miss.*

> **A cache is a second copy, and every property that was true because there was one copy now has a second place
> to be false.** Erasure, residency, encryption-at-rest and retention are all claims about where data *is*, and
> a cache moves data without being asked.

There is a complement to eviction, and it is the better answer for a tenant whose data must not sit in plaintext
at all: a per-tenant predicate that makes those projects bypass the cache entirely — no read, no write, no
residency. *Never admitting it* is a stronger guarantee than *evicting it promptly*, and the two exist for the
same concern.

## 5. Bytes, not entries

The budget is a byte ceiling rather than an entry count, because encoded version sizes vary by roughly **45×**
between a small model and a thirty-thousand-element one. An entry cap sized for the large case wastes memory on
the small one and an entry cap sized for the small case does not bound the large one at all.

One detail follows from that and is easy to omit: a version **larger than the entire budget is not admitted**.
It would evict everything and then immediately evict itself, so the cache would spend its whole budget
thrashing on a single item that never produces a hit. Refusing it costs one miss and protects every other entry.

## 6. A low hit ratio has two causes with opposite remedies

This is the part of the design worth the most to whoever operates it.

- The working set is **just past the budget**: reuse exists, the cache keeps evicting entries shortly before
  they would have been hit. Remedy: **grow the budget.**
- There is **no reuse**: resolves are spread across cold history, and nothing would have been hit at any size.
  Remedy: **do not grow the budget** — it will not help, and the memory is better spent elsewhere.

The hit ratio is identical in both cases. It is a *symptom*, and two conditions with opposite treatments produce
it equally.

> **A metric that two opposite conditions produce identically is not a diagnosis.**

That is why a reuse-distance profiler exists beside the hit ratio rather than more hit-ratio detail. It records
how far apart repeat accesses are, so "reuse at 1.2× the budget" and "no reuse at any distance" become different
observations rather than the same one. It is sampled and off by default, because it is a diagnostic for a
question you only ask when the ratio is already disappointing.

## 7. You are allowed to get the cadence wrong

The snapshot interval is a **performance and storage setting, never a correctness one**. `resolve` works
regardless of where snapshots happen to fall, and changing the interval affects only future commits — existing
snapshots are untouched and nothing is rewritten.

That is a stronger guarantee than it sounds, and it is exactly what
[model evolution](model-evolution.md) does *not* have: a re-baseline writes a version whose state came from
outside the log, and getting it wrong is not recoverable by tuning. Snapshot spacing is recoverable by tuning,
always, which is why it is safe to expose as a per-project override an operator can change at runtime.

One placement rule is not a tuning choice: **a branch's first commit always snapshots**, whatever the interval
says. A branch head therefore never replays across its own branch point, which keeps a freshly-branched project
cheap to resolve rather than making it pay for its parent's distance to a snapshot.

## 8. The read lock spans the walk, not the hop

`resolve` holds the project's read lock for its **whole ancestor-chain walk**, not per store call. The reason is
the failure it prevents: a walk that took the lock per hop could interleave a concurrent commit between hops and
assemble a state from two different histories — a torn read that is not a half-written record anywhere, just a
chain followed across an append.

That is not hypothetical. It is the in-process cause of one of the torture harness's numbered findings, and it
is why the boundary sits where it does.

The lock is **per project**, so different projects resolve fully in parallel and only same-project read-against-
write is ordered. It is orthogonal to the commit coordinator above it, which serializes writers; this one orders
readers against writers.

## 9. If you are tuning this

1. **Read the replay-depth metric before the hit ratio.** They answer different questions, and a deep replay is
   invisible in a healthy-looking cache.
2. **Size in bytes against the working set**, and remember the cache budget coexists with transient per-checkout
   heap — they are not the same memory.
3. **Do not grow a cache that has no reuse.** Get the reuse distance before deciding the ratio means the budget
   is small.
4. **Treat a tenant's encryption posture as a caching decision.** Opting a tenant out is the strong form;
   eviction on shred is the recovery form, and you want both.
5. **Change the interval freely.** It is not a correctness knob, it applies going forward, and nothing has to be
   rewritten for it to take effect.
6. **Check what the cache is actually doing in your deployment before assuming it is off.** It is assembled from
   configuration at bootstrap, and its default is on.
