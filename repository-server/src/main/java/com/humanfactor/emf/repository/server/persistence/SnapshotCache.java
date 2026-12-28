package com.humanfactor.emf.repository.server.persistence;

import com.humanfactor.emf.repository.version.Snapshot;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;

/**
 * The "missing middle" between the versioning engine and a byte-backed {@link PersistenceProvider}: a cache
 * of decoded {@link Version}s, so a repeated {@code resolve}/{@code getChanges}/{@code history} does not
 * re-read and re-decode the same versions from the datastore (spec §12, §14). It is an SPI — the default is
 * {@link BoundedSnapshotCache} (a JDK-only, size-weighted LRU); a production deployment can bind a richer
 * implementation (e.g. Caffeine) behind the same contract, injected into {@link CachingPersistenceProvider}.
 *
 * <p><b>What an entry holds.</b> A cached version's snapshot is read through the stored bytes (ADR 0017 §5.2),
 * so an entry retains its blob and an offset index rather than a decoded graph — about a tenth more than the
 * weight the caller supplies, where it used to be eight to eleven times it. Two store configurations still
 * hand over a materialised project: the eager opt-out, and a read taken to rewrite its row during a format
 * migration.
 *
 * <p><b>Why caching versions is safe.</b> History is append-only, so a cached version is <em>never stale</em> —
 * the {@link VersionId} key is valid for as long as its project exists and eviction is purely for memory, never for
 * coherence. A project's id can come to mean another project, whose version ids start again. {@link
 * PersistenceProvider#incarnationOf} is how a node finds that out, and {@link #invalidateProject} is what it does then,
 * so the nodes of a fleet still send each other nothing. And sharing a decoded
 * version is safe because {@code resolve} reads {@code snapshot().state()}, which deep-copies per call, so a
 * cached snapshot is never mutated by replay.
 *
 * <p>Entries are weighed in bytes (the caller supplies each version's size) so a byte budget can bound memory
 * despite snapshot sizes varying by ~45× between a small model and a 30k-element one.
 */
public interface SnapshotCache {

    /** The cached version for {@code (projectId, id)}, or {@code null} on a miss (recorded in {@link #stats()}). */
    Version get(String projectId, VersionId id);

    /** Inserts a decoded version weighing {@code weightBytes}; may evict older entries to honor the budget. */
    void put(String projectId, VersionId id, Version version, long weightBytes);

    /**
     * The cached version for {@code (projectId, id)} <b>without recording a hit or a miss</b>, or null when it
     * is not resident.
     *
     * <h2>Why a second read method exists at all</h2>
     *
     * <p>{@code CachingPersistenceProvider} answers three cheap questions — {@code branchOf},
     * {@code headerOf}, {@code carriesSnapshot} — from a version that happens to be resident, and
     * <b>deliberately admits nothing when it is not</b>, because admitting would mean fetching, decoding and
     * re-encoding a whole project to answer a question about one field. A probe with that policy can never
     * improve its own outcome, so counting its failures as cache misses measures a cache that was never
     * asked to serve them.
     *
     * <p>That is not hypothetical: once the cache began serving resolves from the blob (ADR 0017 §5.2) nothing
     * admitted the snapshot-bearing version as a decoded entry any more, and {@code carriesSnapshot}'s probe
     * of it — which the resolve walk makes <em>every time</em>, on the one version it is always asked about —
     * became a permanent miss. A hot-head resolve reported a hit ratio of <b>0.49</b> while serving every
     * resolve from memory. {@code SnapshotCacheBenchmarkTest} caught it; the gauge an operator sizes a budget
     * from had stopped meaning what it says.
     *
     * <p><b>The default delegates to {@link #get}</b>, so an implementation that has not thought about this
     * keeps its existing accounting rather than silently losing statistics it does record.
     */
    default Version peek(String projectId, VersionId id) {
        return get(projectId, id);
    }

    /** Evicts a single entry — used when a version is pruned by retention so the cache does not pin it. */
    void invalidate(String projectId, VersionId id);

    /**
     * Drops every cached version of {@code projectId}.
     *
     * <p>Exists for <b>crypto-shred</b> (PROD-10), and it is not an optimisation. This cache holds
     * <em>decoded</em> versions: with encryption at rest on, the store holds ciphertext but the cache holds the
     * plaintext behind it. Destroying a tenant's key therefore makes the database unreadable and leaves the
     * cache serving that tenant's history from memory until eviction or restart — a plaintext copy outside the
     * reach of the erasure, which is exactly the property PROD-10 claims cannot exist. A shred must evict.
     *
     * <p>Wiring the cache is what created this: before, there was no second copy to miss.
     */
    void invalidateProject(String projectId);

    /**
     * Retunes the byte budget at runtime, so an operator can grow or shrink the cache from the hit-ratio /
     * reuse-distance signals (spec §13.3.1) without a restart. Shrinking evicts LRU-first to fit; growing
     * simply admits more. Optional — the default rejects it, so an implementation that cannot resize is
     * explicit. (An attached {@link com.humanfactor.emf.repository.observability.ReuseDistanceProfiler}'s
     * buckets are relative to the budget it was built with; recreate it after a large resize to rescale them.)
     */
    default void resize(long newBudgetBytes) {
        throw new UnsupportedOperationException("this SnapshotCache does not support runtime resize");
    }

    /**
     * The lazily-read snapshot cached for {@code id}, or null on a miss.
     *
     * <h2>Why this is a second key space and not a second cache</h2>
     *
     * A lazy snapshot ({@code BlobBackedProject} over the stored bytes, ADR 0017 phase 6) and a decoded
     * {@link Version} are both cacheable and are <b>not the same entry</b>: one holds a blob, the other the graph
     * decoded from it. They share this cache's budget, LRU order and statistics deliberately — two budgets over
     * one heap is an accounting problem an operator cannot reason about, and the whole point of caching bytes
     * instead of graphs is that the budget then counts what is actually retained.
     *
     * <h2>Default: a miss, which is the safe direction</h2>
     *
     * An implementation that does not override this simply never serves a lazy read, and
     * {@code CachingPersistenceProvider} then fetches from the store exactly as it did before. The default is a
     * miss rather than an exception because this is an optimisation: a cache that cannot do it should degrade,
     * not refuse.
     */
    default Snapshot lazySnapshot(String projectId, VersionId id) {
        return null;
    }

    /** Admits a lazily-read snapshot under {@code weightBytes}, which should be the blob it retains. */
    default void putLazySnapshot(String projectId, VersionId id, Snapshot snapshot, long weightBytes) {
        // Not cached by default; see lazySnapshot.
    }

    /** A point-in-time snapshot of cache statistics, for sizing against the working set (spec §13.3.1). */
    Stats stats();

    /**
     * Cache statistics; {@link #hitRatio()} is the signal that drives budget sizing. Implements
     * {@link com.humanfactor.emf.repository.observability.CacheStatsSource} so it can be exported through
     * {@code PerformanceMetrics.trackSnapshotCache(() -> cache.stats())}.
     */
    record Stats(long hits, long misses, long evictions, long residentBytes, int entries)
            implements com.humanfactor.emf.repository.observability.CacheStatsSource {

        @Override
        public double hitRatio() {
            long total = hits + misses;
            return total == 0 ? 0.0 : (double) hits / total;
        }
    }
}
