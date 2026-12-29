package com.humanfactor.emf.repository.server.persistence;

import com.humanfactor.emf.repository.observability.ReuseDistanceProfiler;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.server.codec.BinaryVersionCodec;
import com.humanfactor.emf.repository.server.codec.ByteBackedProject;
import com.humanfactor.emf.repository.server.codec.VersionCodec;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.api.PartitionRead;
import com.humanfactor.emf.repository.partition.PartitionReads;
import com.humanfactor.emf.repository.partition.PartitionScopedReads;
import com.humanfactor.emf.repository.version.Snapshot;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionHeader;
import com.humanfactor.emf.repository.version.VersionId;

import java.util.List;
import java.util.function.Predicate;

/**
 * A {@link PersistenceProvider} decorator that serves {@link #version} reads through a {@link SnapshotCache}
 * (spec §12, §14) — the missing middle between the versioning engine and a byte-backed store. Wrap a
 * {@link JdbcPersistenceProvider} with it so a repeated {@code resolve}/{@code getChanges}/{@code history}
 * hits decoded versions in memory instead of re-reading and re-decoding them from the datastore, recovering
 * the in-memory provider's speed for the working set while keeping the store's flat baseline heap.
 *
 * <p>Only {@code version} (cache lookup, populate on miss), {@code incarnationOf} and {@code deleteProject} (invalidate a
 * project) and {@code remove} (invalidate a pruned version)
 * touch the cache; every other <em>operation</em> passes straight through.
 *
 * <p><b>It caches versions in two entries, and that is the one thing to know before wrapping a store in
 * this.</b> A decoded {@link Version} and the snapshot read straight out of its blob are separate entries
 * under one budget: {@code version} serves the first, {@link #lazySnapshotAt} the second. The second is what
 * lets a resolve read through the stored bytes (ADR 0017 phase 6) with the cache in front of the store.
 *
 * <p><b>Both now retain the blob rather than a graph</b>, as of 2026-10-15: a decode reads its snapshot through
 * the stored bytes too (ADR 0017 §5.2), so the two entries differ in what else they carry — the first keeps
 * the version's change package — and not in how the project is held. Each is weighed at the blob's length and
 * retains about a tenth more than that, the offset index, so {@code residentBytes} means roughly what it says
 * for every entry. It did not: while a decode materialised, a {@code version} entry was weighed at its blob's
 * length while retaining 7.9 to 10.7 times it ({@code HowMuchBiggerAGraphIsThanItsBlobTest}). The store still
 * materialises under its eager opt-out and for a read that is about to rewrite its row, and entries from those
 * reads are back in that regime.
 *
 * <p><b>Until 2026-10-15 it did neither, and the consequence was the default deployment's.</b> This class did
 * not implement {@link LazySnapshotReads} at all, and {@code VersioningEngine.baseStateOf} probes for that
 * interface with {@code instanceof} against the <b>outermost</b> provider — so wrapping a lazy-capable store
 * <em>removed</em> the capability for everything underneath, and every resolve paid a full decode and a deep
 * copy of the project. The cache is on by default, so that was the documented default.
 *
 * <p>Merely forwarding the capability would have replaced that with a fresh {@code SELECT data} per resolve,
 * which {@code WhatAResolveCostsByProviderTest} measured at 2 to 18 times the time with H2 in process and the
 * I/O therefore free. Caching the bytes costs neither. {@code WhichPathAResolveTakesTest} pins which path each
 * provider takes, {@code TheCacheHoldsTheBlobTest} holds the invariants this rests on, and
 * {@code docs/snapshot-cache.md} says what it means for an operator sizing this. Invalidation on {@code append} is
 * unnecessary — history is append-only, so a new version has a new id and never changes a cached one. On a
 * miss the fetched version is weighed with {@code weightCodec} (its serialized size) so the cache's byte
 * budget is honored; weighing runs on the miss path, which already pays a datastore read, so its cost is
 * amortized against the I/O it will save on the next hit.
 */
public final class CachingPersistenceProvider
        implements PersistenceProvider, LazySnapshotReads, PartitionScopedReads {

    private final PersistenceProvider delegate;
    private final SnapshotCache cache;
    private final VersionCodec weightCodec;
    private final ProjectIncarnations incarnations = new ProjectIncarnations();
    private ReuseDistanceProfiler reuseProfiler; // optional diagnostic (spec §13.3.1)
    private Predicate<String> cacheableProject = projectId -> true; // per-tenant toggle (default: cache all)

    public CachingPersistenceProvider(PersistenceProvider delegate, SnapshotCache cache) {
        this(delegate, cache, new BinaryVersionCodec());
    }

    /** Uses {@code weightCodec} to size cached versions (defaults to {@link BinaryVersionCodec}). */
    public CachingPersistenceProvider(PersistenceProvider delegate, SnapshotCache cache, VersionCodec weightCodec) {
        this.delegate = delegate;
        this.cache = cache;
        this.weightCodec = weightCodec;
    }

    /** The backing cache, for reading {@link SnapshotCache#stats()}. */
    public SnapshotCache cache() {
        return cache;
    }

    /**
     * Attaches a reuse-distance profiler (spec §13.3.1) that observes the access stream so an operator can
     * tell an undersized cache (reuse just beyond the budget) from a no-reuse workload (the cache can't help).
     */
    public CachingPersistenceProvider withReuseProfiler(ReuseDistanceProfiler profiler) {
        this.reuseProfiler = profiler;
        return this;
    }

    /**
     * Restricts caching to the projects the predicate accepts (default: all). Its versions decode to
     * <em>plaintext</em> in the cache, so an <b>encryption-sensitive tenant</b> can opt out — a bypassed
     * project reads straight through to the store on every access, keeping decoded state only for the
     * transient life of a resolve. Compose it with the tenant mapping, e.g.
     * {@code withCachePolicy(p -> !sensitiveTenants.contains(tenantOf.apply(p)))}.
     */
    public CachingPersistenceProvider withCachePolicy(Predicate<String> cacheableProject) {
        this.cacheableProject = cacheableProject;
        return this;
    }

    /**
     * {@inheritDoc}
     *
     * <p><b>Straight to the delegate, deliberately not cached.</b> The cache holds whole {@code Version}s, and
     * a metadata read's whole point is not to have one: putting these in would store entries that look like
     * versions and have no state, so a later {@link #version} could hit one and get a version whose snapshot had
     * silently vanished. Reading from the cache would be sound but would not help — a hit means the full version
     * is already in memory, which is the case this method is not for.
     *
     * <p>Written at all because the interface's default calls {@link #version}: inheriting it would have sent
     * every cached-provider deployment back through the full decode, which is the OutOfMemoryError this method
     * exists to remove, and nothing would have failed. {@code CachingProviderDelegationTest} is what said so —
     * it went red on this omission the first time the reactor ran, with the reason already written in it.
     */
    @Override
    public Version versionMetadata(String projectId, VersionId id) {
        return delegate.versionMetadata(projectId, id);
    }

    @Override
    public Version version(String projectId, VersionId id) {
        if (!cacheableProject.test(projectId)) {
            return delegate.version(projectId, id); // opted-out tenant: no cache get/put, no plaintext residency
        }
        Version cached = cache.get(projectId, id);
        if (cached != null) {
            if (reuseProfiler != null) {
                reuseProfiler.access(key(projectId, id), -1); // hit: reuse the remembered weight
            }
            return cached;
        }
        String incarnation = incarnations.known(projectId);
        Version fetched = delegate.version(projectId, id);
        if (fetched != null) {
            // The blob's size, not the blob: weighing an entry used to encode a whole version and read its
            // length, which on a large snapshot is gigabytes of transient heap for a number (D-216). `sizeOf`
            // counts the same writer's bytes into a sink that keeps none, so the weight is identical.
            long weight = weigh(projectId, fetched);
            if (reuseProfiler != null) {
                reuseProfiler.access(key(projectId, id), weight);
            }
            incarnations.unlessChanged(projectId, incarnation, () -> cache.put(projectId, id, fetched, weight));
        }
        return fetched;
    }

    /**
     * The branch of a version, from the cache when it is already resident and from the delegate's header read
     * otherwise.
     *
     * <p>An override and not the inherited default, because the default would call {@link #version} — which on
     * a miss fetches the whole version, <em>re-encodes it</em> to measure its cache weight, and admits it. For
     * a version carrying a snapshot of a large project that is two full passes over the repository to answer a
     * question about one string. A miss here reads the header and admits nothing: a caller asking only for the
     * branch is not evidence that the whole version will be wanted.
     */
    @Override
    public String branchOf(String projectId, VersionId id) {
        if (cacheableProject.test(projectId)) {
            Version cached = cache.peek(projectId, id);
            if (cached != null) {
                if (reuseProfiler != null) {
                    reuseProfiler.access(key(projectId, id), -1);
                }
                return cached.branch();
            }
        }
        return delegate.branchOf(projectId, id);
    }

    /**
     * The header, from the cache when the version is already there and from the store otherwise (D-207).
     *
     * <p>{@link #branchOf}'s arrangement for six fields instead of one, and for the same reason: a hit is free
     * because the version is already in hand, and a miss admits nothing — a caller asking for a branch and a
     * history chain is not evidence that the whole version will be wanted, and admitting it would mean fetching
     * and re-encoding a snapshot of the entire project to measure its cache weight.
     *
     * <p>This override exists because {@code CachingProviderDelegationTest} refused the build without it, which
     * is the test working: {@code headerOf} is a {@code default} method, so the omission compiled, and the
     * decorator would have answered the interface's default — {@code VersionHeader.of(version(...))} — which on
     * a miss is the whole-project decode this change exists to remove.
     */
    @Override
    public VersionHeader headerOf(String projectId, VersionId id) {
        if (cacheableProject.test(projectId)) {
            Version cached = cache.peek(projectId, id);
            if (cached != null) {
                if (reuseProfiler != null) {
                    reuseProfiler.access(key(projectId, id), -1);
                }
                return VersionHeader.of(cached);
            }
        }
        return delegate.headerOf(projectId, id);
    }

    /** The digest, from the cache when the version is resident and from the store otherwise (D-1027). */
    @Override
    public String stateDigestOf(String projectId, VersionId id) {
        if (cacheableProject.test(projectId)) {
            Version cached = cache.peek(projectId, id);
            if (cached != null) {
                if (reuseProfiler != null) {
                    reuseProfiler.access(key(projectId, id), -1);
                }
                return cached.stateDigest();
            }
        }
        return delegate.stateDigestOf(projectId, id);
    }

    /**
     * Whether a version carries a snapshot, from the cache when it is resident and from the store otherwise
     * (ADR 0017 phase 8).
     *
     * <p>{@link #headerOf}'s arrangement for one boolean, and the third time the same reasoning applies: the
     * inherited default would call {@link #version}, and on a miss that fetches, decodes and re-encodes the
     * very project the walk is trying not to materialise. Here it is worse than for the other two, because the
     * version this is asked about on the walk's last step is <em>always</em> the one carrying the snapshot.
     *
     * <p>A miss admits nothing, for {@code branchOf}'s reason — and with one extra: the walk asks this of every
     * version between its target and the snapshot, so admitting on this question would fill the cache with the
     * replay chain on the way to a project that the resolve then reads out of bytes.
     *
     * <p><b>Which is why the probe is {@link SnapshotCache#peek} and not {@code get}.</b> A question that will
     * not admit on a miss cannot be served better next time, so counting its misses describes a cache that was
     * never asked. It is not a cosmetic distinction here: once the cache served resolves from the blob, nothing
     * admitted the snapshot-bearing version as a decoded entry, this probe of it missed on <em>every</em>
     * resolve, and a hot-head resolve answered entirely from memory reported a hit ratio of 0.49
     * ({@code SnapshotCacheBenchmarkTest} is what noticed). The store read on a miss is unchanged — one
     * boolean column, phase 8's whole point — and is a datastore round trip this class could avoid for a
     * version whose blob it already holds. That is a named follow-on rather than part of this correction.
     */
    @Override
    public boolean carriesSnapshot(String projectId, VersionId id) {
        if (cacheableProject.test(projectId)) {
            Version cached = cache.peek(projectId, id);
            if (cached != null) {
                if (reuseProfiler != null) {
                    reuseProfiler.access(key(projectId, id), -1);
                }
                return cached.hasSnapshot();
            }
        }
        return delegate.carriesSnapshot(projectId, id);
    }

    private static String key(String projectId, VersionId id) {
        return projectId + ':' + id.value();
    }

    @Override
    public void remove(String projectId, VersionId id) {
        delegate.remove(projectId, id);
        // Both representations: see SnapshotCache.invalidate for why the blob is a separate entry.
        cache.invalidate(projectId, id);
    }

    /**
     * {@inheritDoc}
     *
     * <p><b>Served from the cached blob, which is the whole point of implementing this at all.</b> The engine
     * probes the outermost provider for {@link LazySnapshotReads}, so until this class implemented it a cache in
     * front of a lazy-capable store made every resolve materialise the project. Forwarding straight to the store
     * would have fixed that and replaced a memory hit with a fresh {@code SELECT data} per resolve — measured at
     * 2 to 18 times the time, with H2 in process and the I/O therefore free
     * ({@code WhatAResolveCostsByProviderTest}). So the blob is cached instead, and a resolve pays neither.
     *
     * <p><b>Every caller gets its own project over the shared bytes.</b> What is cached is the snapshot; what is
     * returned is {@code Snapshot.restored(held.state(), ...)}, and {@code state()} copies. That copy is cheap
     * because a lazy project's copy shares the base bytes and the index and duplicates only the overlay
     * (ADR 0017 §5.3) — and it is <em>not optional</em>: {@code VersioningEngine.baseStateOf} takes the state
     * with {@code stateOwned()}, the no-copy read, which is safe only because what it is handed was built for
     * it. Returning the cached snapshot itself would alias one mutable project into every concurrent resolve of
     * that version.
     *
     * <p>An opted-out project reads through, like every other access: its bytes must not become resident here
     * any more than its graph may.
     */
    @Override
    public java.util.Optional<Snapshot> lazySnapshotAt(String projectId, VersionId id) {
        if (!(delegate instanceof LazySnapshotReads store)) {
            return java.util.Optional.empty(); // the store cannot serve it; neither can a cache of it
        }
        if (!cacheableProject.test(projectId)) {
            return store.lazySnapshotAt(projectId, id);
        }
        Snapshot held = cache.lazySnapshot(projectId, id);
        if (held == null) {
            String incarnation = incarnations.known(projectId);
            java.util.Optional<Snapshot> fetched = store.lazySnapshotAt(projectId, id);
            if (fetched.isEmpty()) {
                return fetched;
            }
            Snapshot read = fetched.get();
            incarnations.unlessChanged(projectId, incarnation,
                    () -> cache.putLazySnapshot(projectId, id, read, blobBytesOf(read)));
            held = read;
        }
        return java.util.Optional.of(Snapshot.restored(held.state(), held.stateDigest()));
    }

    /**
     * What a lazy snapshot retains, which is its blob — so the budget counts the bytes actually held rather
     * than a figure derived from them.
     *
     * <p>Zero for a state that is not byte-backed, which {@code putLazySnapshot} declines to admit. That is the
     * conservative direction: an entry nobody can weigh is an entry that would make {@code residentBytes} a
     * guess, and the gauge an operator sizes the heap against has to mean something.
     */
    private static long blobBytesOf(Snapshot snapshot) {
        Project state = snapshot.stateOwned(); // read-only: weighing must not pay for a copy
        return state instanceof ByteBackedProject backed ? backed.bytes().length : 0L;
    }

    @Override
    public void deleteProject(String projectId) {
        for (Version v : delegate.versions(projectId)) {
            cache.invalidate(projectId, v.id()); // no deleted version may linger in the cache
        }
        delegate.deleteProject(projectId);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Asks the store every time, and drops the cached versions when another project has the id: one that another node
     * deleted and shared again. {@code VersioningEngine} asks at the start of each operation, which is what makes the lookups
     * in this class safe. A caller that reads versions here without the engine has to ask first.
     */
    @Override
    public String incarnationOf(String projectId) {
        incarnations.check(projectId, () -> delegate.incarnationOf(projectId), () -> cache.invalidateProject(projectId));
        return incarnations.known(projectId);
    }

    // ---- pass-through (no cached state to touch) ------------------------------

    @Override
    public boolean hasProject(String projectId) {
        return delegate.hasProject(projectId);
    }

    @Override
    public List<String> projectIds() {
        return delegate.projectIds();
    }

    @Override
    public void createProject(String projectId, Version root) {
        delegate.createProject(projectId, root);
    }

    @Override
    public void setMetamodel(String projectId, String metamodelId) {
        delegate.setMetamodel(projectId, metamodelId);
    }

    @Override
    public java.util.Optional<String> metamodel(String projectId) {
        return delegate.metamodel(projectId);
    }

    @Override
    public void setVersionMetamodel(String projectId, VersionId id, String metamodelId) {
        delegate.setVersionMetamodel(projectId, id, metamodelId);
    }

    @Override
    public java.util.Optional<String> versionMetamodel(String projectId, VersionId id) {
        return delegate.versionMetamodel(projectId, id);
    }

    @Override
    public java.util.Map<String, String> versionMetamodels(String projectId) {
        return delegate.versionMetamodels(projectId);
    }

    @Override
    public int recordUnrecordedVersionMetamodels(String projectId, String metamodelId) {
        return delegate.recordUnrecordedVersionMetamodels(projectId, metamodelId);
    }

    @Override
    public void recordVersionCommitter(String projectId, VersionId id, String username) {
        delegate.recordVersionCommitter(projectId, id, username);
    }

    @Override
    public java.util.Map<String, String> versionCommitters(String projectId) {
        return delegate.versionCommitters(projectId);
    }

    @Override
    public String versionCommitter(String projectId, VersionId id) {
        return delegate.versionCommitter(projectId, id);
    }

    @Override
    public void setContentType(String projectId, String contentType) {
        delegate.setContentType(projectId, contentType);
    }

    @Override
    public java.util.Optional<String> contentType(String projectId) {
        return delegate.contentType(projectId);
    }

    /**
     * {@inheritDoc}
     *
     * <p><b>Implemented here and not only on the store, because this is the production path.</b> A node runs the
     * cache in front of the JDBC provider, so a scoped read that existed only on the store would return empty in
     * every real deployment and be exercised only by tests — a feature that works everywhere except where it is
     * used.
     *
     * <p>It also gets the cache for free: {@link #lazySnapshotAt} may answer from a held blob, and the partition
     * is then read out of bytes already resident. The two lines are the same two the store has, because the
     * algorithm is {@link PartitionReads} and neither class restates it.
     */
    @Override
    public java.util.Optional<PartitionRead> readPartition(
            String projectId, VersionId version, ModelElementId member) {
        String fingerprint = declarationFingerprint(projectId).orElse(null);
        if (fingerprint == null) {
            return java.util.Optional.empty();
        }
        return lazySnapshotAt(projectId, version)
                .flatMap(snapshot -> PartitionReads.of(snapshot, fingerprint, member));
    }

    @Override
    public void setContainment(String projectId, String containmentFeatures) {
        delegate.setContainment(projectId, containmentFeatures);
    }

    /**
     * {@inheritDoc}
     *
     * <p><b>Delegated although it is derived.</b> The interface's default computes this from {@link #containment}
     * and {@link #fragmenting}, both of which this class already delegates, so inheriting it would in fact be
     * correct today — and {@code CachingProviderDelegationTest} refuses it anyway, which is the right call. Its
     * rule is categorical because the failure it guards is silent: a {@code default} that this class does not
     * override compiles, and answers the interface's neutral value instead of the store's. That is how this
     * class once lost the metamodel catalog. A derived method that happens to reach delegating accessors today
     * is one refactor away from not doing so, and nothing would say.
     */
    @Override
    public java.util.Optional<String> declarationFingerprint(String projectId) {
        return delegate.declarationFingerprint(projectId);
    }

    @Override
    public java.util.Optional<String> containment(String projectId) {
        return delegate.containment(projectId);
    }

    @Override
    public void setFragmenting(String projectId, String fragmentingFeatures) {
        delegate.setFragmenting(projectId, fragmentingFeatures);
    }

    /**
     * Delegated, not inherited — and here the difference is the feature. The interface's default publishes in
     * two calls, so inheriting it would route an atomic publish through the torn shape and reintroduce exactly
     * the tear the store below removes, while the decorator looked correct.
     */
    @Override
    public void setDeclaration(String projectId, String containmentFeatures, String fragmentingFeatures) {
        delegate.setDeclaration(projectId, containmentFeatures, fragmentingFeatures);
    }

    /** Delegated for {@link #setDeclaration}'s reason, read side: the default would be two reads. */
    @Override
    public java.util.Optional<Declaration> declaration(String projectId) {
        return delegate.declaration(projectId);
    }

    @Override
    public java.util.Optional<String> fragmenting(String projectId) {
        return delegate.fragmenting(projectId);
    }

    @Override
    public void append(String projectId, Version version) {
        delegate.append(projectId, version);
    }

    @Override
    public List<Version> versions(String projectId) {
        return delegate.versions(projectId);
    }

    @Override
    public int versionCount(String projectId) {
        return delegate.versionCount(projectId);
    }

    @Override
    public int nextVersionNumber(String projectId) {
        return delegate.nextVersionNumber(projectId);
    }

    @Override
    public void numberFrom(String projectId, int next) {
        delegate.numberFrom(projectId, next);
    }

    @Override
    public VersionId firstVersion(String projectId) {
        return delegate.firstVersion(projectId);
    }

    @Override
    public List<Branch> branches(String projectId) {
        return delegate.branches(projectId);
    }

    @Override
    public Branch branch(String projectId, String name) {
        return delegate.branch(projectId, name);
    }

    @Override
    public void addBranch(String projectId, Branch branch) {
        delegate.addBranch(projectId, branch);
    }

    @Override
    public void setBranchHead(String projectId, String branchName, VersionId head) {
        delegate.setBranchHead(projectId, branchName, head);
    }

    // ---- the interface's default methods -------------------------------------------------------------------
    // Delegated explicitly, every one of them. These are `default` on PersistenceProvider, so a decorator that
    // omits one still COMPILES and silently answers the interface's empty default instead of the store's real
    // value. That is what this class did: wrapping the provider dropped per-project metamodel content (ADR
    // 0008/0014) and the whole metamodel catalog -- seven capabilities, no compiler error, no warning, and no
    // failure until something actually asked. The gateway contract caught it the first time the cache was
    // wired into a running server. `default` is what made the omission invisible; explicitness is the fix, and
    // CachingProviderDelegationTest fails the build if a future default method is added and not delegated here.

    @Override
    public void setMetamodelContent(String projectId, byte[] ecore) {
        delegate.setMetamodelContent(projectId, ecore);
    }

    @Override
    public java.util.Optional<byte[]> metamodelContent(String projectId) {
        return delegate.metamodelContent(projectId);
    }

    @Override
    public void setConformanceWatermark(String projectId, String versionId, String proof) {
        delegate.setConformanceWatermark(projectId, versionId, proof);
    }

    @Override
    public java.util.Optional<String[]> conformanceWatermark(String projectId) {
        return delegate.conformanceWatermark(projectId);
    }

    @Override
    public void clearConformanceWatermark(String projectId) {
        delegate.clearConformanceWatermark(projectId);
    }

    @Override
    public String putCatalogMetamodel(String nsUri, byte[] ecore) {
        return delegate.putCatalogMetamodel(nsUri, ecore);
    }

    @Override
    public java.util.Optional<byte[]> catalogMetamodel(String nsUri) {
        return delegate.catalogMetamodel(nsUri);
    }

    @Override
    public java.util.Optional<String> catalogMetamodelHash(String nsUri) {
        return delegate.catalogMetamodelHash(nsUri);
    }

    @Override
    public java.util.Set<String> catalogNsUris() {
        return delegate.catalogNsUris();
    }

    @Override
    public int retainCatalogMetamodels(java.util.Set<String> referencedNsUris) {
        return delegate.retainCatalogMetamodels(referencedNsUris);
    }

    /**
     * The weight {@code cache} stores for a version: the size of its blob.
     *
     * <p>{@code IOException} from a sink that cannot fail is not a condition this method can be asked to have
     * an opinion about, so it becomes the unchecked wrapper the rest of this class already throws.
     */
    private long weigh(String projectId, Version version) {
        try {
            return weightCodec.sizeOf(projectId, version);
        } catch (java.io.IOException e) {
            throw new PersistenceException("weigh version for the cache", e);
        }
    }
}
