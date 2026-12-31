package com.humanfactor.emf.repository.server;

import com.humanfactor.emf.repository.api.UpdateSpan;
import com.humanfactor.emf.repository.api.CheckoutResult;
import com.humanfactor.emf.repository.api.PartitionCheckout;
import com.humanfactor.emf.repository.api.CommitRejectedException;
import com.humanfactor.emf.repository.api.RepositoryEndpoint;
import com.humanfactor.emf.repository.server.codec.ProjectHistoryBundle;
import com.humanfactor.emf.repository.server.commit.CommitCoordinator;
import com.humanfactor.emf.repository.server.commit.CommitTokenStore;
import com.humanfactor.emf.repository.server.commit.InMemoryCommitTokenStore;
import com.humanfactor.emf.repository.server.tag.InMemoryTagStore;
import com.humanfactor.emf.repository.server.tag.TagStore;
import com.humanfactor.emf.repository.server.commit.LocalCommitCoordinator;
import com.humanfactor.emf.repository.server.persistence.PersistenceProvider;
import com.humanfactor.emf.repository.server.snapshot.SnapshotSource;
import com.humanfactor.emf.repository.server.lock.JdbcLockStore;
import com.humanfactor.emf.repository.server.lock.LockManager;
import com.humanfactor.emf.repository.server.lock.LockStore;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.drift.ProjectDigest;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.MetamodelsInUse;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.model.settings.Settings;
import com.humanfactor.emf.repository.model.settings.SettingsInvariants;
import com.humanfactor.emf.repository.event.NotificationTransport;
import com.humanfactor.emf.repository.event.VersionEvent;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.protocol.CommitToken;
import com.humanfactor.emf.repository.api.LockToken;
import com.humanfactor.emf.repository.api.ModelUpgradedException;
import com.humanfactor.emf.repository.api.ProjectInMaintenanceException;
import com.humanfactor.emf.repository.api.admin.ProjectMaintenance;
import com.humanfactor.emf.repository.admin.health.MaintenanceMode;
import com.humanfactor.emf.repository.api.ValidationException;
import com.humanfactor.emf.repository.validate.ConformanceDryRun;
import com.humanfactor.emf.repository.validate.ConformanceSchema;
import com.humanfactor.emf.repository.validate.ConformanceSchemaSource;
import com.humanfactor.emf.repository.validate.ModelValidator;
import com.humanfactor.emf.repository.validate.ContainmentLoops;
import com.humanfactor.emf.repository.validate.DuplicateKeys;
import com.humanfactor.emf.repository.validate.UnstoredFeatureWrites;
import com.humanfactor.emf.repository.validate.Violation;
import com.humanfactor.emf.repository.validation.CommitValidator;
import com.humanfactor.emf.repository.validation.ConformanceRegistry;
import com.humanfactor.emf.repository.validation.ConformancePolicy;
import com.humanfactor.emf.repository.validation.ConformancePosture;
import com.humanfactor.emf.repository.validation.ConformanceReport;
import com.humanfactor.emf.repository.validation.ConformanceValidatorFactory;
import com.humanfactor.emf.repository.validation.ConformanceAudit;
import com.humanfactor.emf.repository.validation.ConformanceWatermark;
import com.humanfactor.emf.repository.validation.WriterIdentity;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.version.VersionId;
import com.humanfactor.emf.repository.tracing.Span;
import com.humanfactor.emf.repository.tracing.Tracer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Service-interface skeleton (spec §3.1, §6.3): the remote-facing operations a client
 * calls — share, checkout, history, resolve, getChanges — delegating to the
 * {@link VersioningEngine}.
 *
 * <p>Authentication/authorization (spec §10), the optimistic commit/update/sync
 * protocols (spec §7), and trust-boundary validation (spec §14.1) wrap these calls in
 * later phases.
 */
public final class RepositoryService implements RepositoryEndpoint, SnapshotSource {

    private static final Logger LOG = LoggerFactory.getLogger(RepositoryService.class);

    private final VersioningEngine engine;
    private LockManager locks = new LockManager();
    private CommitCoordinator commitCoordinator = new LocalCommitCoordinator();
    private MaintenanceMode maintenance; // null: no project can be closed
    private CommitTokenStore commitTokens = new InMemoryCommitTokenStore();
    private TagStore tags = new InMemoryTagStore();
    private CommitValidator validator = new CommitValidator();
    private ConformanceRegistry conformance = ConformanceRegistry.EMPTY; // opt-in per project (ADR 0013 step 4)
    private ConformanceValidatorFactory conformanceFactory = ConformanceValidatorFactory.NONE; // from stored artifacts
    // Which posture applies to which writer (§14.1). FLAG by default -- validate and record, never refuse -- for the
    // reason ConformancePosture.FLAG gives: the commit seam sits at the merge boundary, and ADR 0013's own rule is
    // that a refusal there is safe only while every replica would refuse identically. REJECT is one call away and is
    // what a server behind writers it does not control should choose.
    private ConformancePolicy conformancePolicy = ConformancePolicy.FLAG_EVERY_WRITER;
    private final ConformanceReport conformanceReport = new ConformanceReport();
    private final Map<String, Optional<ModelValidator>> artifactValidators = new ConcurrentHashMap<>(); // by metamodel id
    // A cache of the conformance watermark (ADR 0019 slice 4) in front of the durable one the
    // PersistenceProvider holds, so the hot path is a map lookup rather than a query. The durable record is the
    // authority: this is populated from it on a miss and written through on every update, and a value here is
    // only ever one this node itself established or read. Writes are serialized by the per-project commit
    // critical section. A base that does not match -- a branch nobody validated, a changed artifact, a
    // different validator -- simply falls back to full validation, which is always correct.
    private final Map<String, Remembered> lastConformant = new ConcurrentHashMap<>();

    /** A watermark and the project it is of, since another project can come to have the id. */
    private record Remembered(String incarnation, ConformanceWatermark watermark) {
    }

    // Where FLAG's validation runs. Null is the default and means "on the committing thread", which is what
    // slices 1-4 did. Attached (ADR 0019 slice 5), the commit path resolves nothing, validates nothing and
    // hashes nothing under FLAG: it queues the version's id and returns. See ConformanceAudit for what that
    // costs -- a re-resolve per examination, and a report that becomes a lower bound until the backlog drains.
    private ConformanceAudit asyncAudit;
    private NotificationTransport notifications;
    private Tracer tracer = Tracer.NOOP;
    private com.humanfactor.emf.repository.observability.PerformanceMetrics metrics; // optional (spec §13.3)

    /**
     * How many commits fell back to computing their own snapshot instead of using the prepared one (D-212).
     *
     * <p>Delegates to {@link VersioningEngine#preparedSnapshotFallbacks()}, which had no production reader at
     * all: the counter exists so that a silent fallback cannot stop the fast path working while every test
     * passes, and nothing outside the test suite ever asked it. That is the mechanism-with-no-caller shape this
     * project keeps finding, one tier up — the instrument was built and then not wired to anything that reads
     * instruments.
     *
     * <p>A non-zero value means some commit resolved and digested a whole project inside the write lock, which
     * on a large project is both the lock held across ~239 ms and a second whole copy of the library live at
     * once. Worth surfacing wherever a deployment reports its own health.
     */
    public long preparedSnapshotFallbacks() {
        return engine.preparedSnapshotFallbacks();
    }

    /**
     * How many times §14.1's validation had to resolve a whole project to learn which ids exist.
     *
     * <p>Exposed for the same reason {@link #preparedSnapshotFallbacks()} is: the index that answers it is an
     * optimisation, and an optimisation that stops working leaves no trace but a latency. Expect one per project
     * per process. See {@code VersioningEngine.elementIdsAt}.
     */
    public long elementIdIndexMisses() {
        return engine.elementIdIndexMisses();
    }

    public RepositoryService(VersioningEngine engine) {
        this.engine = engine;
    }

    /** Sets the trust-boundary validator run on every optimistic commit (spec §14.1). */
    public RepositoryService withValidator(CommitValidator validator) {
        this.validator = validator;
        return this;
    }

    /**
     * Installs the opt-in, per-project metamodel-conformance registry run at the trust boundary (ADR 0013 step 4). A
     * commit to a governed project is additionally checked against the project's schema — its resulting state must
     * conform — and rejected ({@link ValidationException}) with no state change if it does not, so even a buggy or
     * malicious client cannot append a non-conformant version. The server stays metamodel-agnostic: it holds this
     * registry, not any metamodel. The default ({@link ConformanceRegistry#EMPTY}) governs no project, so unless a
     * validator is registered a commit is subject only to the structural {@link CommitValidator}, exactly as before.
     */
    public RepositoryService withConformance(ConformanceRegistry conformance) {
        this.conformance = conformance;
        return this;
    }

    /**
     * Installs the factory that reconstructs a project's conformance validator from its <b>stored metamodel artifact</b>
     * — the bytes a client uploaded at share ({@link #uploadMetamodel}) — so a governed project is enforced from the
     * schema that travelled with it, without registering a validator per project (ADR 0013 step 4, self-provisioning).
     * A project is governed when it has a recorded metamodel id and stored content the factory can build a validator
     * from; the reconstructed validator is cached per metamodel id (parsed once). The explicit {@link #withConformance}
     * registry takes precedence when both are set. The default builds nothing, so the server stays agnostic.
     */
    public RepositoryService withConformanceFactory(ConformanceValidatorFactory factory) {
        this.conformanceFactory = factory;
        this.artifactValidators.clear(); // a new factory may build different validators
        return this;
    }

    /**
     * Chooses the {@link ConformancePosture} per writer (§14.1) — the switch that makes server-side metamodel
     * enforcement optional at the granularity the mixed-fleet case has.
     *
     * <p>Only consulted for a project that has a validator at all, so this never turns governance <em>on</em>:
     * it decides what to do about it. The default is {@link ConformancePolicy#FLAG_EVERY_WRITER}.
     */
    public RepositoryService withConformancePolicy(ConformancePolicy policy) {
        this.conformancePolicy = Objects.requireNonNull(policy, "policy");
        return this;
    }

    /**
     * The non-conformant commits this node accepted under {@link ConformancePosture#FLAG}, bounded per project.
     *
     * <p>In memory and per node — see {@link ConformanceReport}. Install a
     * {@link ConformanceReport.Listener} on it to persist or forward findings.
     */
    public ConformanceReport conformanceReport() {
        return conformanceReport;
    }

    /**
     * Runs {@link ConformancePosture#FLAG}'s validation on {@code executor} instead of the committing thread
     * (ADR 0019 slice 5) — what makes flagging cheap rather than merely non-refusing.
     *
     * <p>Without this, a flagged commit resolves the base, applies the change, hashes the artifact and validates
     * the whole model <em>inside the per-project critical section</em>, so every other writer on that project
     * waits behind it. With it, the commit path under {@code FLAG} does none of those: it appends, queues the
     * version's id and returns. {@code REJECT} is unaffected and cannot use this — a refusal that arrives after
     * the version exists is not a refusal.
     *
     * <p><b>Two things an embedder is buying into.</b> The examination re-resolves the committed version, so the
     * work is one decode more than the synchronous path, moved off the commit. And a conformance report becomes
     * a <em>lower bound</em> while the backlog is non-empty: absence of a finding no longer distinguishes
     * "examined and clean" from "not examined yet". {@link #conformanceAudit()} is how a reader tells those
     * apart, and {@code PerformanceMetrics.trackConformanceAudit} is how a dashboard does.
     *
     * <p>The executor is the caller's to size and shut down. A single thread is a reasonable default: the
     * per-project lanes are already serialized, so extra threads only help a node serving many projects at once.
     * When the queue for a project fills, or the executor refuses the work, the examination runs on the
     * committing thread after all — slower, never skipped.
     */
    public RepositoryService withAsyncConformanceAudit(java.util.concurrent.Executor executor) {
        this.asyncAudit = new ConformanceAudit(executor, this::examineConformance);
        return this;
    }

    /**
     * The off-thread conformance audit, if one is attached — its backlog, its throughput, and how far each
     * project has been examined.
     *
     * <p>Empty means {@code FLAG} validates on the committing thread, in which case a report needs no
     * qualification: every accepted version has already been examined by the time its commit returned.
     */
    public Optional<ConformanceAudit> conformanceAudit() {
        return Optional.ofNullable(asyncAudit);
    }

    /**
     * Attaches the performance-metrics collector so commits and {@code sync} locks record outcomes
     * (spec §13.3). The same collector is propagated to the {@link LockManager}, so lock hold time,
     * grants, rejections, and stale-lock breaks are captured through this service's lock calls.
     */
    public RepositoryService withMetrics(com.humanfactor.emf.repository.observability.PerformanceMetrics metrics) {
        this.metrics = metrics;
        locks.withMetrics(metrics); // sync-lock hold/grant/reject/stale-break (spec §7.3, §14.8)
        return this;
    }

    /** Attaches a notification transport; new versions are published best-effort (spec §14.5). */
    public RepositoryService withNotifications(NotificationTransport notifications) {
        this.notifications = notifications;
        return this;
    }

    /**
     * Attaches a {@link Tracer} (production-readiness PROD-07). Commit, checkout, and getChanges then emit
     * spans — with child spans for the commit critical section's validate/append phases — nested under the
     * incoming trace context and correlated with the PROD-03 log ids. The default is {@link Tracer#NOOP}.
     */
    public RepositoryService withTracer(Tracer tracer) {
        this.tracer = tracer;
        return this;
    }

    /**
     * Uses the given {@link LockManager} for {@code sync} locks (spec §7.3). Supply one backed by
     * a shared {@link LockStore} ({@link JdbcLockStore}) so locks are honored across a node fleet.
     */
    public RepositoryService withLockManager(LockManager lockManager) {
        this.locks = lockManager;
        if (metrics != null) locks.withMetrics(metrics); // keep lock metrics wired if already set
        return this;
    }

    /**
     * Serializes the commit-under-lock critical section with the given {@link CommitCoordinator}
     * (spec §7.1). Supply a {@link JdbcCommitCoordinator} so concurrent commits are serialized
     * across a node fleet, not just within one JVM.
     */
    public RepositoryService withCommitCoordinator(CommitCoordinator coordinator) {
        this.commitCoordinator = coordinator;
        return this;
    }

    /**
     * Uses the given {@link CommitTokenStore} for idempotent-commit dedup (spec §14.3). Supply a
     * shared {@link JdbcCommitTokenStore} so a retry landing on any node is exactly-once fleet-wide.
     */
    public RepositoryService withCommitTokenStore(CommitTokenStore store) {
        this.commitTokens = store;
        return this;
    }

    /**
     * Swaps in a durable {@link TagStore} so tags survive a restart and are fleet-wide —
     * {@code com.humanfactor.emf.repository.server.tag.JdbcTagStore} over the deployment's datasource, which is
     * what {@code ServerLauncher} installs whenever one is configured. The default stays in-memory for an
     * embedded node with no database.
     */
    public RepositoryService withTagStore(TagStore store) {
        this.tags = store;
        return this;
    }

    public RepositoryService(PersistenceProvider provider) {
        this(new VersioningEngine(provider));
    }

    /** Shares a project, returning the created root version (v0). */
    public Version share(String projectId, Project initial, LogMessage log) {
        return share(projectId, initial, log, null);
    }

    /** Shares a project and records its metamodel id (ADR 0008); {@code null} leaves it unrecorded. */
    public Version share(String projectId, Project initial, LogMessage log, String metamodelId) {
        return share(projectId, initial, log, metamodelId, null);
    }

    /**
     * Shares a project, recording both its metamodel id (ADR 0008) and its metamodel-neutral content-type (ADR 0014);
     * either {@code null} is left unrecorded. Both are stored opaquely — the server never parses them.
     */
    public Version share(String projectId, Project initial, LogMessage log, String metamodelId, String contentType) {
        return share(projectId, initial, log, metamodelId, contentType, null);
    }

    /**
     * Shares a project, additionally publishing the <b>containment policy</b> the server's soft-conflict checks
     * need (spec §8.5): the feature names that hold parent→child edges, comma-separated.
     *
     * <h2>Why this arrives from the client</h2>
     * {@code EReference.isContainment()} is the authoritative answer and the server cannot ask it — metamodels
     * are opaque {@code .ecore} bytes here so that only {@code repository-clientkit-emf} depends on EMF. The
     * client derives the set anyway to build its own {@code ContainmentPolicy}; publishing the same set at share
     * time is what lets {@code single-container} and {@code containment-acyclic} walk real edges on the server
     * instead of being installed and inert.
     *
     * <p>{@code null} leaves it unpublished, and the node then falls back to
     * {@code vellum.soft-conflicts.containment-features} — which is what a project shared before this existed
     * still relies on. Stored opaquely, exactly like the metamodel id and the content-type.
     */
    public Version share(String projectId, Project initial, LogMessage log, String metamodelId, String contentType,
                         String containmentFeatures) {
        Version root = engine.share(projectId, initial, log);
        forgetFormerProject(projectId);
        if (metamodelId != null) {
            engine.provider().setMetamodel(projectId, metamodelId);
            engine.provider().setVersionMetamodel(projectId, root.id(), metamodelId); // the root's, as every commit's
        }
        if (contentType != null) {
            engine.provider().setContentType(projectId, contentType);
        }
        if (containmentFeatures != null) {
            engine.provider().setContainment(projectId, containmentFeatures);
        }
        return root;
    }

    /**
     * Publishes both halves of this project's partitioning declaration — the containment features and which of
     * them cut — as one change.
     *
     * <h2>The write that made the read reachable</h2>
     *
     * All four steps of {@code docs/design/partition-scoped-reads.md} were built, tested and <b>dormant</b>:
     * {@code declarationFingerprint} requires both halves, nothing outside a test ever published the
     * fragmenting one, so on a running server it was always empty — every store declined every scoped read
     * before loading anything, and every snapshot was stamped "no declaration". The feature worked and could
     * not be reached. This is the call that reaches it.
     *
     * <p>It is one call rather than two deliberately; {@code PersistenceProvider.setDeclaration} gives the
     * reason at length. Both halves or neither, and {@code null} in either position retracts the declaration —
     * after which new snapshots carry no partitioning again and scoped reads decline, which is the documented
     * behaviour for a project that never declared one.
     *
     * <p><b>It does not re-partition history.</b> An assignment is computed where a snapshot is stored, so a
     * declaration published now applies to snapshots written after it. Versions already stored keep whatever
     * they were stamped with — "no declaration" for anything written before this call — and a scoped read of
     * one of those still declines. That is the same property the fingerprint gate has always had, seen from
     * the publishing side.
     */
    public void setDeclaration(String projectId, String containmentFeatures, String fragmentingFeatures) {
        refuseInMaintenance(projectId);
        engine.provider().setDeclaration(projectId, containmentFeatures, fragmentingFeatures);
    }

    /** Both halves of the project's declaration, or empty unless both were published. */
    public java.util.Optional<com.humanfactor.emf.repository.server.persistence.PersistenceProvider.Declaration>
            declaration(String projectId) {
        return engine.provider().declaration(projectId);
    }

    /** The project's published containment features (spec §8.5), or empty when none were published. */
    public java.util.Optional<String> containment(String projectId) {
        return engine.provider().containment(projectId);
    }

    /** The project's recorded metamodel id (ADR 0008), or empty for a legacy project shared without one. */
    public java.util.Optional<String> metamodel(String projectId) {
        return engine.provider().metamodel(projectId);
    }

    /** The project's recorded content-type (ADR 0014), or empty for a project shared without one. */
    public java.util.Optional<String> contentType(String projectId) {
        return engine.provider().contentType(projectId);
    }

    /**
     * Records the project's metamodel content (Option B(i)) — opaque {@code .ecore} bytes stored but never interpreted
     * server-side, so a client that lacks the metamodel can fetch and dynamically register it. {@code null} clears it.
     */
    public void uploadMetamodel(String projectId, byte[] ecore) {
        refuseInMaintenance(projectId);
        engine.provider().setMetamodelContent(projectId, ecore);
        // And drop the validator built from the PREVIOUS bytes. It is cached by metamodel ID, and a corrected
        // schema is normally the same metamodel -- so without this, re-uploading an artifact left the old
        // validator enforcing for the life of the process, with nothing to say so. The conformance watermark
        // needs no explicit invalidation for the same event: its proof carries a hash of the artifact, so the
        // next commit recomputes a proof that no longer matches and validates fully.
        artifactValidators.clear();
    }

    /** The project's metamodel content (Option B(i)) as opaque {@code .ecore} bytes, or empty when none was uploaded. */
    public java.util.Optional<byte[]> downloadMetamodel(String projectId) {
        return engine.provider().metamodelContent(projectId);
    }

    /**
     * Puts a metamodel into the server-wide catalog (Option B(ii)) — keyed by nsURI, content-addressed by hash, stored
     * opaquely so identical {@code .ecore} bytes are kept once across projects. Returns the content hash.
     */
    public String putCatalogMetamodel(String nsUri, byte[] ecore) {
        return engine.provider().putCatalogMetamodel(nsUri, ecore);
    }

    /** The catalog metamodel for {@code nsUri} (Option B(ii)) as opaque {@code .ecore} bytes, or empty when absent. */
    public java.util.Optional<byte[]> catalogMetamodel(String nsUri) {
        return engine.provider().catalogMetamodel(nsUri);
    }

    /** The content hash recorded for {@code nsUri} in the catalog (Option B(ii)), or empty when absent. */
    public java.util.Optional<String> catalogMetamodelHash(String nsUri) {
        return engine.provider().catalogMetamodelHash(nsUri);
    }

    /** The namespace URIs present in the server-wide catalog (Option B(ii)). */
    public java.util.Set<String> catalogNsUris() {
        return engine.provider().catalogNsUris();
    }

    /**
     * Reclaims server-wide catalog blobs (Option B(ii) GC) that no project references — a metamodel is <b>referenced</b>
     * when some project records its nsURI as its metamodel id (ADR 0008). Returns the number of content-addressed blobs
     * reclaimed. A maintenance operation for the operator; safe to run at any time (idempotent).
     */
    public int collectCatalogGarbage() {
        java.util.Set<String> referenced = new java.util.LinkedHashSet<>();
        for (String projectId : engine.provider().projectIds()) {
            engine.provider().metamodel(projectId).ifPresent(referenced::add);
        }
        return engine.provider().retainCatalogMetamodels(referenced);
    }

    /** Checks out the head of the default branch. */
    public CheckoutResult checkout(String projectId) {
        return checkout(projectId, Branch.DEFAULT);
    }

    /** Checks out the head of the named branch. */
    public CheckoutResult checkout(String projectId, String branchName) {
        try (Span span = tracer.start("checkout")) {
            span.attribute("project", projectId).attribute("branch", branchName);
            Branch branch = engine.requireBranch(projectId, branchName);
            return new CheckoutResult(engine.resolve(projectId, branch.head()), branch.head(), branchName);
        }
    }

    /**
     * Checks out <b>one partition</b> of the named branch's head, or empty when a scoped checkout cannot be
     * served — step 3 of {@code docs/design/partition-scoped-reads.md}.
     *
     * <h2>Empty means "check out the whole project", and this does not do it for you</h2>
     *
     * The five reasons are {@code PartitionScopedReads}': no declaration, no snapshot, a pre-FORMAT_5 blob, a
     * partitioning computed under a declaration that has since moved, or an element the snapshot does not hold.
     * They are one answer because the caller's response to all five is the same.
     *
     * <p>It does not fall back, for the reason step 2 recorded and this layer inherits: a read that quietly
     * returned the whole project would make the feature <em>unobservable</em>. Every call would succeed, and
     * nothing — no counter, no log, no test — could say whether any call had been scoped. The fallback is the
     * caller's, and the HTTP client counts it.
     *
     * <h2>The existing verbs are untouched</h2>
     *
     * {@link #checkout(String, String)} and {@link #checkoutVersion} are unchanged, which is the note's
     * requirement that "small projects must not pay for this": a project that declared no cut takes exactly the
     * path it always did, and this method is the only thing that knows partitions exist.
     *
     * @param member any element of the wanted partition; the result names the partition's real root
     */
    public java.util.Optional<PartitionCheckout> checkoutPartition(
            String projectId, String branchName, ModelElementId member) {
        try (Span span = tracer.start("checkoutPartition")) {
            span.attribute("project", projectId).attribute("branch", branchName);
            Branch branch = engine.requireBranch(projectId, branchName);
            return engine.readPartition(projectId, branch.head(), member)
                    .map(read -> new PartitionCheckout(read, branch.head(), branchName));
        }
    }

    /**
     * Checks out one partition at a <b>specific version</b> — the form a proxy resolve needs, and the one the
     * branch-addressed method above cannot stand in for.
     *
     * <h2>Why this exists, found by wiring a client through all four steps</h2>
     *
     * A partition proxy carries the version it was created at, so that following a reference cannot mix a
     * fragment from version N with a neighbour from the present. The fetch behind that resolve therefore has to
     * be addressed by version. Only {@link #checkoutPartition} existed, which resolves a branch head — so the
     * one caller the proxy layer was built for could not honour the pinning the proxy URI promises.
     *
     * <p>Mirrors {@link #checkoutVersion} against {@link #checkout(String, String)}, including the convention
     * that the result's branch is {@code null} when the checkout was addressed by version.
     */
    public java.util.Optional<PartitionCheckout> checkoutPartitionAt(
            String projectId, VersionId version, ModelElementId member) {
        try (Span span = tracer.start("checkoutPartition")) {
            span.attribute("project", projectId).attribute("version", version.value());
            return engine.readPartition(projectId, version, member)
                    .map(read -> new PartitionCheckout(read, version, null));
        }
    }

    /** Checks out a specific version. */
    public CheckoutResult checkoutVersion(String projectId, VersionId version) {
        try (Span span = tracer.start("checkout")) {
            span.attribute("project", projectId).attribute("version", version.value());
            return new CheckoutResult(engine.resolve(projectId, version), version, null);
        }
    }

    /**
     * The digest of a version's state — <b>option C</b>: computed when asked, and not before.
     *
     * <p>Returns the digest <em>stored</em> with the version when there is one, because option B already paid for
     * it at snapshot time and recomputing would charge a second time for the same answer. Otherwise it resolves
     * the state and digests it, which is the cost the caller asked to pay by asking.
     *
     * <p>Resolving is not free — it replays from the nearest ancestor snapshot — and that is the honest shape of
     * C: <b>cost is paid only by callers who ask</b>, which is what lets it default off and be switched on for a
     * suspect deployment or a new client tier.
     */
    public String stateDigest(String projectId, VersionId version) {
        try (Span span = tracer.start("state-digest")) {
            span.attribute("project", projectId).attribute("version", version.value());
            String stored = engine.stateDigestOf(projectId, version);
            if (stored != null) {
                span.attribute("source", "stored");
                return stored;
            }
            span.attribute("source", "computed");
            return ProjectDigest.of(engine.resolve(projectId, version));
        }
    }

    /**
     * The digest <b>already stored</b> on a version, or null where none is — never computed.
     *
     * <p>This exists because {@link #stateDigest} cannot say "no". It returns the stored digest when option B put
     * one there and otherwise <em>resolves the whole model and digests it</em>, so a caller asking a cheap-looking
     * question about a non-snapshot version silently buys a full materialisation — measured at ~240 ms for 30,000
     * elements. The client's automatic post-update check asked exactly that question on every update, and most
     * heads are not snapshots.
     *
     * <p>Null here means <b>"no digest was stored for this version"</b>, which is an ordinary and expected answer
     * under option B — not "this server cannot answer", which is what {@link #stateDigest}'s
     * {@code UnsupportedOperationException} on the interface default means. The two are kept apart deliberately:
     * folding them together is how "could not check" starts arriving as "checked, and fine".
     */
    public String storedDigest(String projectId, VersionId version) {
        VersionId asked = engine.orFirst(projectId, version);
        // Not engine.version: that decodes the whole snapshot to reach a field the blob writes after it, and the
        // root, which every kept copy's lineage asks about, always holds one (Sonoteca D-1027).
        return engine.stateDigestOf(projectId, asked);
    }

    /**
     * A version's history chain (option D) — the starting point a client folds forward from.
     *
     * <p>A stored field read, never recomputed: recomputing would need the whole ancestry replayed, and would
     * produce this build's answer presented as the one recorded at commit. Null where the version predates
     * chains, which a caller must read as "cannot verify from here", not as a mismatch.
     */
    public String historyChain(String projectId, VersionId version) {
        // The header's column (D-207), not engine.version, which decoded a snapshot for one field (D-1027).
        return engine.headerOf(projectId, version).historyChain();
    }

    /**
     * The canonical text behind a version's digest — the server's half of the comparison a drift report asks for.
     *
     * <p>Always computed, never read from the stored digest, because a digest is not invertible: option B stores
     * the 71-byte answer, and this method exists precisely for the case where that answer is disputed. Resolving
     * and re-canonicalising is the cost of asking a question the stored value cannot answer.
     *
     * <p>It goes through {@link ProjectDigest#canonicalForm} rather than serialising here, so an operator
     * comparing two sides is comparing the <em>same definition</em> the digest was computed from. A second
     * canonicaliser on the diagnostic path would be a second answer to "what is this model?", which is the defect
     * this whole feature detects, reproduced in the tool for diagnosing it.
     */
    public String canonicalForm(String projectId, VersionId version) {
        try (Span span = tracer.start("canonical-form")) {
            span.attribute("project", projectId).attribute("version", version.value());
            String form = ProjectDigest.canonicalForm(engine.resolve(projectId, version));
            span.attribute("chars", String.valueOf(form.length()));
            return form;
        }
    }

    /**
     * Where two versions of a project differ, element by element — the query a support engineer actually has.
     *
     * <p>"The digests disagree" is where an investigation starts, not where it ends, and the two states are
     * usually gone by the time anyone looks. This resolves both and reports through
     * {@link ProjectDigest#differences}, the same comparison a client-side drift report uses, so the two produce
     * the same answer about the same pair rather than two opinions.
     */
    public List<String> differences(String projectId, VersionId expected, VersionId actual, int limit) {
        try (Span span = tracer.start("state-differences")) {
            span.attribute("project", projectId)
                    .attribute("expected", expected.value())
                    .attribute("actual", actual.value());
            return ProjectDigest.differences(
                    engine.resolve(projectId, expected), engine.resolve(projectId, actual), limit);
        }
    }

    /** Commits a change package to a branch head (low-level, unconditional). */
    public Version commit(String projectId, String branchName, ChangePackage cp, LogMessage log) {
        refuseInMaintenance(projectId);
        return engine.commit(projectId, branchName, cp, log);
    }

    /**
     * Records a merge commit onto {@code branchName} whose second parent is {@code mergedFromVersion} — the version
     * graph's cross-branch merge edge (low-level, unconditional).
     */
    public Version commitMerge(String projectId, String branchName, VersionId mergedFromVersion,
                               ChangePackage cp, LogMessage log) {
        refuseInMaintenance(projectId);
        return engine.commitMerge(projectId, branchName, mergedFromVersion, cp, log);
    }

    /**
     * Optimistic commit (spec §7.1, §14.8): atomically checks the branch head still
     * equals {@code expectedBase} and that no other client holds a {@code sync} lock,
     * then appends. Rejects otherwise — the client must {@code update} and retry.
     */
    public Version commit(String projectId, String branchName, VersionId expectedBase,
                          ChangePackage cp, LogMessage log) {
        return commit(projectId, branchName, expectedBase, cp, log, null);
    }

    /**
     * Optimistic commit carrying the caller's identity. If a {@code sync} lock is held
     * by a <i>different</i> owner the commit is rejected; the lock holder itself may
     * commit (that is how {@code sync} completes).
     */
    public Version commit(String projectId, String branchName, VersionId expectedBase,
                          ChangePackage cp, LogMessage log, String owner) {
        return commit(projectId, branchName, expectedBase, cp, log, owner, null);
    }

    /**
     * Optimistic commit with an idempotency token (spec §14.3): a repeated token returns
     * the already-committed version (exactly-once), and the change package is validated
     * at the trust boundary (spec §14.1) before it is appended.
     */
    public Version commit(String projectId, String branchName, VersionId expectedBase,
                          ChangePackage cp, LogMessage log, String owner, CommitToken token) {
        return commit(projectId, branchName, expectedBase, cp, log, owner, token, null);
    }

    /**
     * {@inheritDoc}
     *
     * <p>This is the declaring entry point, but not where the check lives: it hands the declaration to the one
     * commit body, so a tokened commit and a merge commit are checked by the same line. The check sits outside
     * the critical section on purpose — it needs no state, no lock and no base version, so it costs a map lookup
     * against the project row and refuses before the commit path spends anything. It also runs <b>before</b> the
     * stale-base and lock checks that the critical section performs,
     * which is the order a client needs: those two say "retry differently", and this one says "do not retry".
     * Reporting a retryable refusal to a client whose build is simply wrong for this library would send it round
     * a loop it cannot leave.
     *
     * <p>Skipped in two cases, both of which mean "nothing to disagree with": the client declared nothing, and
     * the project has no recorded metamodel id. The second is every Sonoteca library today — all five of that
     * product's {@code share} calls use the three-argument overload, so no project it creates records one — so
     * this check is inert there until the embedder shares with an id, and saying so is better than implying a
     * guard that is not running.
     */
    @Override
    public Version commitDeclaring(String projectId, String branchName, VersionId expectedBase,
                                   ChangePackage cp, LogMessage log, String owner, CommitToken token,
                                   String declaredMetamodelId) {
        return commit(projectId, branchName, expectedBase, cp, log, owner, token, null, declaredMetamodelId);
    }

    @Override
    public Version commitMergeDeclaring(String projectId, String branchName, VersionId expectedBase,
                                        VersionId mergedFrom, ChangePackage cp, LogMessage log, String owner,
                                        CommitToken token, String declaredMetamodelId) {
        return commit(projectId, branchName, expectedBase, cp, log, owner, token, mergedFrom, declaredMetamodelId);
    }

    /**
     * Refuses a commit from a client whose declared metamodel is not the project's.
     *
     * <p>Compared with {@code equals} and not normalised. A metamodel id is an opaque token the embedder chose
     * (ADR 0008 Option B) — for an EMF model it is conventionally the package's {@code nsURI}, which is
     * case-sensitive and whose trailing-slash variants are genuinely different URIs — so trimming or
     * lower-casing here would be this class inventing an equivalence the embedder never declared.
     */
    private void refuseMetamodelSkew(String projectId, String declaredMetamodelId) {
        if (declaredMetamodelId == null) {
            return; // an undeclared client is every client written before this method existed
        }
        Optional<String> recorded = engine.provider().metamodel(projectId);
        if (recorded.isEmpty()) {
            return; // an ungoverned project has no vintage to disagree with
        }
        if (!recorded.get().equals(declaredMetamodelId)) {
            LOG.warn("commit rejected project={} reason=metamodel-skew declared={} recorded={}",
                    projectId, declaredMetamodelId, recorded.get());
            if (metrics != null) {
                metrics.recordMetamodelSkewRejection();
            }
            throw CommitRejectedException.metamodelSkew(projectId, declaredMetamodelId, recorded.get());
        }
    }

    /**
     * Optimistic commit that may be a <b>merge commit</b>: when {@code mergedFrom} is non-null the appended version
     * carries it as a second parent, which is what puts a cross-branch merge edge into the version graph (spec §6).
     *
     * <p>Merging goes through this method rather than a parallel one on purpose. A merge commit is an ordinary commit
     * in every respect that matters for safety — it must be idempotent under retry, refused on a stale base, refused
     * while another client holds the sync lock, and validated at the trust boundary — and a second implementation
     * would be a second place for those five guarantees to drift. The only thing merging changes is which engine verb
     * appends, so that is the only thing that branches below.
     */
    public Version commit(String projectId, String branchName, VersionId expectedBase,
                          ChangePackage cp, LogMessage log, String owner, CommitToken token, VersionId mergedFrom) {
        return commit(projectId, branchName, expectedBase, cp, log, owner, token, mergedFrom, null);
    }

    /**
     * The one commit body, with the client's <b>declared metamodel id</b> as its last argument — null for a
     * client that declares nothing, which is every client written before {@code commitDeclaring} existed.
     *
     * <p>Every other commit overload on this class funnels here, which is the point: the skew check below runs
     * for an ordinary commit, a tokened commit and a <em>merge</em> commit alike, and there is no second place
     * for it to be forgotten. It runs before the critical section for the reason the check itself needs no
     * state: a declaration that does not match cannot be made to match by taking the lock, reading the head, or
     * spending a resolve.
     */
    public Version commit(String projectId, String branchName, VersionId expectedBase,
                          ChangePackage cp, LogMessage log, String owner, CommitToken token, VersionId mergedFrom,
                          String declaredMetamodelId) {
        refuseMetamodelSkew(projectId, declaredMetamodelId);
        // Who is writing, for the conformance policy below (§14.1). Built from what the seam already has rather
        // than from a new parameter: `owner` is the authenticated session's username when the commit came through
        // SecuredRepositoryService, which passes session.username() and cannot be given another, and is
        // self-asserted on this bare service. WriterIdentity's javadoc is where that distinction is written down,
        // because a policy that keys on the wrong field is a boundary that only looks like one.
        WriterIdentity writer = new WriterIdentity(owner, declaredMetamodelId);
        Span span = tracer.start("commit");
        span.attribute("project", projectId).attribute("branch", branchName).attribute("ops", cp.size());
        if (mergedFrom != null) span.attribute("mergedFrom", mergedFrom.value());
        try {
            // The critical section is serialized per project — within one JVM by the default
            // coordinator, or fleet-wide by a JdbcCommitCoordinator over a shared datastore — so the
            // lock check, head check, and append cannot interleave across nodes into a lost update.
            return commitCoordinator.inCriticalSection(projectId, () -> {
                try (Span critical = tracer.start("commit.criticalSection")) {
                    if (token != null) {
                        VersionId already = commitTokens.find(projectId, token);
                        if (already != null) {
                            critical.attribute("idempotent", "hit");
                            // Fetched rather than remembered. The store keeps the id, because a
                            // Version carries its whole-project Snapshot and keeping one per token
                            // kept a copy of the project per commit for the life of the process --
                            // 495 MB of a reported 2 GB heap. This read happens only on a retry.
                            return engine.version(projectId, already); // exactly-once: already committed
                        }
                    }
                    // After the token, so a retry of a commit that landed before the project closed is still told
                    // so; and in here, so that entering maintenance, which takes this section, waits for us.
                    refuseInMaintenance(projectId);
                    if (locks.heldByOther(projectId, owner, System.currentTimeMillis())) {
                        LOG.warn("commit rejected project={} branch={} reason=locked", projectId, branchName);
                        // Counted, not just logged. The stale-base refusal below has had a counter since §13.3
                        // and this one had none, so of the three ways a locked-path commit is refused, the two
                        // that matter most in production were invisible to an operator's dashboard.
                        if (metrics != null) metrics.recordLockedCommitRejection();
                        throw CommitRejectedException.locked(projectId);
                    }
                    Branch branch = engine.requireBranch(projectId, branchName);
                    if (!branch.head().equals(expectedBase)) {
                        LOG.warn("commit rejected project={} branch={} reason=stale-base expected={} head={}",
                                projectId, branchName, expectedBase.value(), branch.head().value());
                        if (metrics != null) metrics.recordStaleBaseRejection(); // optimistic contention (§13.3)
                        throw CommitRejectedException.staleBase(projectId, branchName, expectedBase, branch.head());
                    }
                    Optional<ModelValidator> schema;
                    // The state this commit will store, when something above has already had to compute it.
                    // Null when nothing has: see the prepare below.
                    Project resulting = null;
                    // What this writer's commits are governed by, and whether the base was already proven. Both are
                    // decided in the validate block below and read again after the append, because under FLAG the
                    // validation happens there: a flagged commit is recorded, not refused, so it must already exist.
                    ConformancePosture posture = ConformancePosture.OFF;
                    boolean baseConformant = false;
                    // What would prove this project's state conformant right now: see conformanceProof. Computed
                    // in the validate block and reused by the write sites, so the proof a commit is judged
                    // against is exactly the one it records.
                    String proof = null;
                    // Under REJECT, what is wrong with the state and not this commit's doing: duplicate keys it found
                    // there (DuplicateKeys). Recorded once the version exists, and the version proves nothing.
                    List<Violation> tolerated = List.of();
                    try (Span ignored = tracer.start("commit.validate")) {
                        // §14.1's structural trust boundary, on the UNADVANCED base, from the engine's id index
                        // rather than from a materialised project. The validator reads exactly one thing from a
                        // base state -- which ids are in it -- and resolving one to supply that cost a blob
                        // decode and a deep copy: 2,303 bytes per element against the 54 the set needs, which on
                        // a half-million-element library was about 1.2 GB of transient heap per commit. See
                        // VersioningEngine.elementIdsAt for why an index can answer this exactly.
                        validator.validate(engine.elementIdsAt(projectId, expectedBase), cp);
                        Set<String> mentioned = governedByArtifact(projectId)
                                ? metamodelsAfter(projectId, expectedBase, cp) : Set.of();
                        schema = conformanceValidator(projectId, mentioned);
                        // Refused on every governed project, whatever its policy: unlike other violations, a write
                        // to a feature the class does not store makes replicas disagree, not just head wrong.
                        refuseUnstoredFeatureWrites(schema, cp, projectId, branchName, expectedBase);
                        // Asked before anything is resolved, so OFF costs a map lookup rather than a materialised
                        // project. A policy that returns null is a programming error and is treated as OFF rather
                        // than as a NullPointerException inside somebody's commit.
                        if (schema.isPresent()) {
                            ConformancePosture chosen = conformancePolicy.postureFor(writer, projectId);
                            posture = chosen == null ? ConformancePosture.OFF : chosen;
                        }
                        // Whether the state has to be computed HERE. REJECT always: it has to decide before the
                        // append. FLAG only when its validation runs on this thread -- with an audit attached
                        // (ADR 0019 slice 5) the examiner resolves the committed version itself, so a flagged
                        // commit no longer resolves, applies, hashes or validates inside the critical section.
                        boolean stateNeededHere = posture == ConformancePosture.REJECT
                                || (posture == ConformancePosture.FLAG && asyncAudit == null);
                        if (schema.isPresent() && stateNeededHere) {
                            // Resolved only here, and only for the metamodel: enforcing conformance means
                            // validating the state the change would produce, so a governed commit genuinely
                            // needs the whole project. An ungoverned one never materialises it at all now.
                            Project base = engine.resolve(projectId, expectedBase);
                            // Advanced in place and kept. Enforcing the metamodel means validating the state the
                            // change would produce, so this copy-and-apply has to happen -- and the prepare below
                            // then computed the same state, from the same base, with the same change package, all
                            // over again. Two whole copies of a growing library per governed commit for one state,
                            // which is the third of the three a 44,400-file import was holding when it ran out of
                            // heap. In place rather than copied because `base` is not read again below.
                            cp.apply(base);
                            resulting = base;
                            // Incremental only when the base is proven conformant BY THE SAME THING that would
                            // validate it now; otherwise (no watermark, a different artifact, a different
                            // validator, a branch nobody validated) validate fully — which also catches a
                            // non-conformant shared base and thereby establishes the invariant.
                            proof = conformanceProof(projectId, schema.get(), mentioned);
                            baseConformant = provenConformant(projectId, expectedBase, proof);
                            if (posture == ConformancePosture.REJECT) {
                                tolerated = enforceConformance(schema.get(), resulting, cp, projectId, branchName,
                                        expectedBase, baseConformant);
                            }
                        }
                        // A move that leaves an element inside itself, refused on every governed project whatever its
                        // policy, as above and for the same reason: a containment loop makes replicas disagree. Only a
                        // commit that moves something can close one, so no other commit pays for the state it is
                        // judged on; one that does reuses a state computed above, or computes it here for the prepare.
                        if (loopsCheckable(schema) && ContainmentLoops.movesAnything(cp.operations())) {
                            if (resulting == null) {
                                Project base = engine.resolve(projectId, expectedBase);
                                cp.apply(base);
                                resulting = base;
                            }
                            refuseContainmentLoops(schema, resulting, cp, projectId, branchName);
                        }
                        // The reserved settings model's invariants (docs/design/reserved-settings-model.md): refused
                        // at commit, because a contradictory rule would change how merges resolve before anyone read
                        // it, so a warning after the fact is too late. Asked from the operations alone, so a commit
                        // that does not touch the settings -- every commit, until a project adopts them -- resolves
                        // nothing for it. One that does needs the state it would produce; a governed commit already
                        // computed it above, and otherwise it is computed here and handed to the prepare below, so
                        // the state is never computed twice.
                        if (Settings.touchesAny(cp.operations())) {
                            if (resulting == null) {
                                Project base = engine.resolve(projectId, expectedBase);
                                cp.apply(base);
                                resulting = base;
                            }
                            List<String> broken = SettingsInvariants.check(resulting);
                            if (!broken.isEmpty()) {
                                LOG.warn("commit rejected project={} branch={} reason=settings-invariants {}",
                                        projectId, branchName, broken);
                                throw new ValidationException(
                                        "the commit would break the project's settings: " + broken);
                            }
                        }
                    }
                    // Capture and digest the snapshot this commit will store — if one is due — before the engine
                    // takes the project's write lock. A governed commit already has the state in hand from the
                    // conformance resolve above; an ungoverned one has none, and the engine resolves one only if
                    // a snapshot is actually due. Either way a digest is a pure function of the state, so
                    // nothing here needs the exclusive section
                    // that `append` would otherwise hold across ~239 ms of canonicalise-and-hash on a large
                    // project, blocking every checkout, update and history walk of it. Placed after validation
                    // deliberately: a commit that is about to be refused should not pay for a snapshot.
                    VersioningEngine.PreparedSnapshot prepared;
                    try (Span ignored = tracer.start("commit.prepareSnapshot")) {
                        // Whichever of the two the state is in. A governed commit computed it above to
                        // validate it and hands that very object over; an ungoverned one has nothing at all, so
                        // the engine resolves one -- and only when a snapshot is due. That laziness used to be
                        // claimed by the engine and defeated here, because this method resolved the base
                        // unconditionally for a validator that wanted a set of ids.
                        prepared = resulting == null
                                ? engine.prepareSnapshotResolving(
                                        projectId, branchName, expectedBase, cp)
                                : engine.prepareSnapshotOf(
                                        projectId, branchName, expectedBase, resulting);
                    }
                    Version created;
                    try (Span ignored = tracer.start("commit.append")) {
                        created = mergedFrom == null
                                ? engine.commit(projectId, branchName, cp, log, prepared)
                                : engine.commitMerge(projectId, branchName, mergedFrom, cp, log, prepared);
                    }
                    if (posture == ConformancePosture.REJECT) {
                        if (tolerated.isEmpty()) {
                            // Validation passed above, so this new state is proven conformant: a later commit whose
                            // base is this version may validate incrementally against it.
                            recordConformant(projectId, created.id(), proof);
                        } else {
                            recordFinding(projectId, branchName, created.id(), writer, tolerated);
                        }
                    } else if (posture == ConformancePosture.FLAG) {
                        // Here rather than above, which is the whole of the FLAG posture: the version exists, so no
                        // verdict this reaches can refuse it, and a validator that throws cannot take a commit with it.
                        if (asyncAudit == null) {
                            // On this thread, with the state already in hand -- no second resolve.
                            auditConformance(schema.get(), resulting, cp, projectId, branchName, created, writer,
                                    baseConformant, proof);
                        } else if (!asyncAudit.submit(projectId, branchName, created.id(), writer)) {
                            // The queue for this project is full, or the audit is closed. Examined here instead,
                            // which is the synchronous behaviour exactly: a commit pays rather than a version
                            // going unexamined. ConformanceAudit counts every one of these.
                            examineConformance(projectId, branchName, created.id(), writer);
                        }
                    }
                    if (metrics != null) metrics.recordCommit(); // successful optimistic commit (§13.3)
                    if (token != null) {
                        commitTokens.record(projectId, token, created.id());
                    }
                    if (notifications != null) {
                        notifications.publish(new VersionEvent(projectId, branchName, created.id()));
                    }
                    LOG.info("commit accepted project={} branch={} version={} ops={}",
                            projectId, branchName, created.id().value(), cp.size());
                    return created;
                }
            });
        } catch (RuntimeException e) {
            span.recordError(e);
            throw e;
        } finally {
            span.end();
        }
    }

    /**
     * The conformance validator governing {@code projectId}: the explicit {@link ConformanceRegistry} entry if any,
     * else one reconstructed from the project's stored metamodel artifact via the {@link ConformanceValidatorFactory}
     * (cached per metamodel id). Empty when the project is not schema-governed.
     *
     * @param mentioned the metamodels the state to judge mentions; those in the server's catalogue are judged as well
     */
    private Optional<ModelValidator> conformanceValidator(String projectId, Set<String> mentioned) {
        Optional<ModelValidator> explicit = conformance.validatorFor(projectId);
        if (explicit.isPresent()) {
            return explicit;
        }
        if (conformanceFactory == ConformanceValidatorFactory.NONE) {
            return Optional.empty();
        }
        Map<String, String> further = catalogued(projectId, mentioned);
        return engine.provider().metamodel(projectId).flatMap(metamodelId ->
                artifactValidators.computeIfAbsent(metamodelId + inKey(further), key ->
                        engine.provider().metamodelContent(projectId).flatMap(bytes -> {
                            if (further.isEmpty()) {
                                return conformanceFactory.create(metamodelId, bytes);
                            }
                            Map<String, byte[]> definitions = new TreeMap<>();
                            further.keySet().forEach(id -> engine.provider().catalogMetamodel(id)
                                    .ifPresent(ecore -> definitions.put(id, ecore)));
                            return conformanceFactory.create(metamodelId, bytes, definitions);
                        })));
    }

    /** Whether the project's schema comes from its stored metamodel, so that further metamodels have a part in it. */
    private boolean governedByArtifact(String projectId) {
        return conformanceFactory != ConformanceValidatorFactory.NONE && conformance.validatorFor(projectId).isEmpty()
                && engine.provider().metamodel(projectId).isPresent();
    }

    private Set<String> metamodelsAfter(String projectId, VersionId base, ChangePackage cp) {
        Set<String> mentioned = new TreeSet<>(engine.metamodelsMentionedAt(projectId, base));
        mentioned.addAll(MetamodelsInUse.mentionedIn(cp.operations()));
        return mentioned;
    }

    /** Those of {@code mentioned} the catalogue has, but for the project's own, each with its definition's hash. */
    private Map<String, String> catalogued(String projectId, Set<String> mentioned) {
        if (mentioned.isEmpty()) {
            return Map.of();
        }
        String recorded = engine.provider().metamodel(projectId).orElse(null);
        Map<String, String> known = new TreeMap<>();
        for (String id : mentioned) {
            if (!id.equals(recorded)) {
                engine.provider().catalogMetamodelHash(id).ifPresent(hash -> known.put(id, hash));
            }
        }
        return known;
    }

    private static String inKey(Map<String, String> further) {
        StringBuilder key = new StringBuilder();
        further.forEach((id, hash) -> key.append('|').append(id).append('@').append(hash));
        return key.toString();
    }

    /**
     * What would prove this project's state conformant <b>right now</b> — the metamodel id, a hash of the stored
     * artifact, and the validator's own provenance, joined into an opaque token (ADR 0019 slice 4).
     *
     * <p>Each part answers a way a stored "this version is conformant" can be stale. The <b>artifact hash</b> is
     * the one that is easy to miss: {@code uploadMetamodel} replaces a project's {@code .ecore} <em>without
     * changing its id</em>, because a corrected schema is normally the same metamodel — so the id alone cannot
     * see the change and nothing but the content can. The <b>provenance</b> separates two validators that could
     * both govern the same project: a {@code ConformanceRegistry} entry on one node and a factory-built
     * validator on another are different code, and only one of them proved anything.
     *
     * <p>Hashing the artifact costs a SHA-256 over the stored bytes per governed commit, which is the cheapest
     * thing on this path by orders of magnitude — the commit it belongs to resolves a project and validates it.
     * It is <em>not</em> cached against the bytes, deliberately: a cache keyed on the thing whose change it
     * exists to detect is how this kind of check stops working.
     *
     * <p>Never null, so a project with no recorded id or no stored artifact still gets a stable token (the empty
     * parts simply stay empty) — which lets a registry-governed project with no artifact at all carry a
     * watermark proven by its validator's provenance alone.
     */
    private String conformanceProof(String projectId, ModelValidator validator, Set<String> mentioned) {
        String metamodelId = engine.provider().metamodel(projectId).orElse("");
        String artifact = engine.provider().metamodelContent(projectId)
                .map(RepositoryService::sha256).orElse("");
        return metamodelId + "|" + artifact + "|" + validator.provenance()
                + (governedByArtifact(projectId) ? inKey(catalogued(projectId, mentioned)) : "");
    }

    private static String sha256(byte[] bytes) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required of every JVM", impossible);
        }
    }

    /**
     * Whether {@code base} is proven conformant under {@code proof} — the read side of the watermark.
     *
     * <p>The cache is consulted first and the durable record only on a miss, so a steady-state commit costs a
     * map lookup. A durable record that does not match is <b>not</b> cached as a negative: the next commit on
     * this project would be the one that writes a matching one, so there is nothing to remember.
     *
     * <p>A read that throws is swallowed to {@code false}. The watermark is an optimisation whose absence is
     * always correct, and a storage hiccup must not be able to fail a commit through it.
     */
    private boolean provenConformant(String projectId, VersionId base, String proof) {
        String incarnation = engine.incarnation(projectId);
        Remembered cached = lastConformant.get(projectId);
        if (cached != null && java.util.Objects.equals(incarnation, cached.incarnation())) {
            return cached.watermark().proves(base, proof);
        }
        try {
            Optional<String[]> stored = engine.provider().conformanceWatermark(projectId);
            if (stored.isEmpty()) {
                return false;
            }
            ConformanceWatermark durable =
                    new ConformanceWatermark(VersionId.of(stored.get()[0]), stored.get()[1]);
            lastConformant.put(projectId, new Remembered(incarnation, durable));
            return durable.proves(base, proof);
        } catch (RuntimeException unreadable) {
            LOG.warn("could not read the conformance watermark for project={}; validating fully", projectId,
                    unreadable);
            return false;
        }
    }

    /**
     * Records that {@code version} is proven conformant under {@code proof}, in the cache and durably.
     *
     * <p>A durable write that fails is logged and swallowed, for the reason the read is: this runs after the
     * version has been appended, and losing an optimisation is not worth failing a commit that already
     * succeeded. The cache is still updated, so the saving holds for this node's lifetime even then.
     */
    private void recordConformant(String projectId, VersionId version, String proof) {
        if (proof == null) {
            return; // nothing validated this commit, so there is nothing to claim
        }
        lastConformant.put(projectId,
                new Remembered(engine.incarnation(projectId), new ConformanceWatermark(version, proof)));
        try {
            engine.provider().setConformanceWatermark(projectId, version.value(), proof);
        } catch (RuntimeException unwritable) {
            LOG.warn("could not persist the conformance watermark for project={} version={}; it holds for this "
                    + "node only", projectId, version.value(), unwritable);
        }
    }

    /**
     * Discards a project's conformance watermark, so the next governed commit validates the whole model and
     * re-establishes it (ADR 0019 slice 4).
     *
     * <p>The operator lever for the one staleness a stored proof cannot detect by itself: a validator upgraded
     * <em>in place</em> whose {@link ModelValidator#provenance()} did not change, where the new release's
     * stricter check would have found something in a base an older release called clean. Also the way to force
     * a full re-validation for any other reason.
     */
    public void forgetConformanceWatermark(String projectId) {
        lastConformant.remove(projectId);
        engine.provider().clearConformanceWatermark(projectId);
    }

    /**
     * Metamodel conformance at the trust boundary (ADR 0013 step 4): validate the state this commit would produce
     * and reject with no state change if it violates the project's schema. When {@code baseConformant} — the
     * watermark proves the base conformant under the proof that would be computed now (ADR 0019 slice 4) — the
     * validator is asked only for the violations the change <em>introduces</em> (incremental, cost proportional
     * to the change); otherwise the whole resulting state is validated (full), which is always correct and also
     * proves an as-yet-unvalidated base.
     *
     * <p>The state is passed in rather than computed here, and the javadoc used to say "on a throwaway copy of the
     * base" because that is what this method made. It was not throwaway: the prepare below needed the same state
     * and computed it all over again, so a governed commit held two whole copies of the project for one answer.
     * {@code commit} now computes it once above and gives it to both.
     *
     * <p>Rejecting leaves it mutated, which is safe because it is the resolve's own fresh project and the
     * exception takes the commit with it. Nothing outside this call ever sees it.
     *
     * @param resulting the state at the base with this commit's change package already applied
     */
    /**
     * Refuses a commit that writes a feature its element's class does not store — a derived or transient view, or a
     * feature-map member outside its group ({@link UnstoredFeatureWrites}) — on every project with a schema, whatever
     * its conformance policy (decided 2026-12-11). Judged from the operations and the engine's id-to-type index, so
     * it never materialises the project, and so asking it on every commit costs a walk of the change package.
     */
    private void refuseUnstoredFeatureWrites(Optional<ModelValidator> schema, ChangePackage cp, String projectId,
                                             String branchName, VersionId expectedBase) {
        List<Violation> unstored = unstoredFeatureWrites(schema, cp, projectId, expectedBase);
        if (!unstored.isEmpty()) {
            LOG.warn("commit rejected project={} branch={} reason=unstored-feature violations={}",
                    projectId, branchName, unstored.size());
            throw new ValidationException("commit rejected: the change writes a feature the metamodel does not store ("
                    + unstored.size() + " violation(s)): " + summarize(unstored));
        }
    }

    /** Whether {@code schema} carries the containment a loop is judged by: a governed project's own schema. */
    private static boolean loopsCheckable(Optional<ModelValidator> schema) {
        return schema.isPresent() && schema.get() instanceof ConformanceSchemaSource;
    }

    /**
     * Refuses a commit whose moves leave an element inside itself ({@link ContainmentLoops}), on every project with a
     * schema, whatever its conformance policy (decided 2026-12-16).
     */
    private void refuseContainmentLoops(Optional<ModelValidator> schema, Project resulting, ChangePackage cp,
                                        String projectId, String branchName) {
        List<Violation> loops = ContainmentLoops.closedBy(resulting, cp.operations(),
                ((ConformanceSchemaSource) schema.get()).conformanceSchema());
        if (!loops.isEmpty()) {
            LOG.warn("commit rejected project={} branch={} reason={} violations={}",
                    projectId, branchName, ContainmentLoops.CODE, loops.size());
            throw new ValidationException("commit rejected: the change would leave an element inside itself, a "
                    + "containment loop (" + loops.size() + " violation(s)): " + summarize(loops));
        }
    }

    private List<Violation> unstoredFeatureWrites(Optional<ModelValidator> schema, ChangePackage cp,
                                                  String projectId, VersionId expectedBase) {
        if (schema.isEmpty() || !(schema.get() instanceof ConformanceSchemaSource source)) {
            return List.of();
        }
        Map<ModelElementId, String> types = engine.elementTypesAt(projectId, expectedBase);
        return UnstoredFeatureWrites.in(source.conformanceSchema(), cp.operations(), types::get);
    }

    /**
     * {@link ConformancePosture#REJECT}: refuses a change whose resulting state violates the metamodel, and returns what
     * is wrong with the state that it does <em>not</em> refuse for. That is empty, or duplicate keys that were there
     * before this change ({@link DuplicateKeys#refusing}).
     */
    private List<Violation> enforceConformance(ModelValidator schema, Project resulting, ChangePackage cp,
                                               String projectId, String branchName, VersionId expectedBase,
                                               boolean baseConformant) {
        List<Violation> found = baseConformant ? schema.validate(resulting, cp) : schema.validate(resulting);
        // The base was advanced in place to make `resulting`, so the state before the change is resolved again, and
        // only when a duplicate key involves something the change names.
        List<Violation> violations = DuplicateKeys.refusing(found, schema, resulting, cp.operations(),
                () -> engine.resolve(projectId, expectedBase));
        if (!violations.isEmpty()) {
            LOG.warn("commit rejected project={} branch={} reason=non-conformant violations={}",
                    projectId, branchName, violations.size());
            throw new ValidationException("commit rejected: the change would violate the project metamodel ("
                    + violations.size() + " violation(s)): " + summarize(violations));
        }
        return found;
    }

    /** Records that a version was accepted with {@code violations} in it: in the log, the metric and the report. */
    private void recordFinding(String projectId, String branchName, VersionId version, WriterIdentity writer,
                               List<Violation> violations) {
        LOG.warn("commit accepted non-conformant project={} branch={} version={} writer={} violations={} {}",
                projectId, branchName, version.value(), writer.owner(), violations.size(), summarize(violations));
        if (metrics != null) metrics.recordConformanceFinding();
        conformanceReport.record(projectId, branchName, version, writer, violations);
    }

    /**
     * {@link ConformancePosture#FLAG}: validate the state this commit <em>did</em> produce and record what is wrong
     * with it, without refusing anything (§14.1).
     *
     * <p>Three things this gets right that a reject-only design does not have to think about.
     *
     * <p><b>It runs after the append</b>, so there is no verdict it can reach that would undo the commit — which is
     * what makes the posture safe at the merge boundary, where ADR 0013 says a refusal is not. It runs on the
     * committing thread, so this path removes the refusal and not the cost. That is now a choice rather than the
     * only option: {@link #withAsyncConformanceAudit} moves the examination onto an executor, where it re-resolves
     * the committed version instead of being handed state — see {@link #examineConformance}, and
     * {@link ConformanceAudit} for what asynchrony costs a report.
     *
     * <p><b>A validator that throws is counted, not propagated.</b> The commit has already happened; letting an
     * exception out would turn a detection feature into a write failure. It is also the one failure mode that would
     * otherwise be invisible — zero violations and a healthy-looking project — which is why it has a counter of its
     * own rather than a log line.
     *
     * <p><b>A flagged commit does not prove its base.</b> The conformance watermark is the marker the incremental
     * contract rests on ("the same violations a full validation would return, <em>given a conformant base</em>"), so
     * only a clean result may set it. Marking a non-conformant version conformant would make every later incremental
     * validation on that line unsound, and silently.
     */
    private void auditConformance(ModelValidator schema, Project resulting, ChangePackage cp,
                                  String projectId, String branchName, Version created, WriterIdentity writer,
                                  boolean baseConformant, String proof) {
        List<Violation> violations;
        try (Span ignored = tracer.start("commit.audit")) {
            violations = baseConformant ? schema.validate(resulting, cp) : schema.validate(resulting);
        } catch (RuntimeException e) {
            LOG.warn("conformance validation failed project={} branch={} version={} writer={}",
                    projectId, branchName, created.id().value(), writer.owner(), e);
            if (metrics != null) metrics.recordConformanceValidatorFailure();
            return; // and the base stays unproven, so the next commit validates fully
        }
        if (violations.isEmpty()) {
            recordConformant(projectId, created.id(), proof);
            return;
        }
        recordFinding(projectId, branchName, created.id(), writer, violations);
    }

    /**
     * The project's metamodel as <b>data</b> — the projection its own validator enforces, for a client that wants
     * to check an edit without a round trip (§14.1, ADR 0019 slice 6). Empty when nothing governs the project, or
     * when its validator is not one that can describe itself.
     *
     * <h2>Why serve this and not the {@code .ecore}</h2>
     * The artifact has been fetchable since ADR 0008 and the browser could not use it: reading Ecore needs EMF,
     * which does not transpile. Serving the projection moves the one step that needs EMF to the side that has it,
     * and — the part that matters — means the client validates against <em>the same object the server does</em>.
     * A client that parsed the artifact itself would be a second implementation of the schema reader, and a
     * client-side validator that disagrees with the server is worse than none: it either blocks a legal write or
     * passes one the server refuses.
     *
     * <p><b>Not every validator can be projected</b>, and that is reported rather than papered over. A
     * {@code ConformanceRegistry} entry is an arbitrary {@code ModelValidator} — a lambda, a Rubric validator,
     * anything — and there is no general way to turn one into data. Empty therefore means "this server cannot
     * tell you what it checks", which a client must read as "validate on the server" rather than as "nothing is
     * checked". {@link #dryRunConformance} is that fallback, and it is why both halves of this slice exist.
     */
    public Optional<ConformanceSchema> conformanceSchemaOf(String projectId) {
        Set<String> mentioned = governedByArtifact(projectId)
                ? engine.metamodelsMentionedAt(projectId, headOf(projectId, Branch.DEFAULT)) : Set.of();
        return conformanceValidator(projectId, mentioned).flatMap(RepositoryService::describe);
    }

    /**
     * A validator's schema, when it has one to give.
     *
     * <p>Asked through {@link ConformanceSchemaSource} rather than by type, because the Ecore validator lives in
     * {@code repository-emf} and {@code repository-server} must not depend on it (ADR 0008 Option B). The seam is
     * also what keeps "cannot describe itself" distinguishable from "describes nothing".
     */
    private static Optional<ConformanceSchema> describe(ModelValidator validator) {
        return validator instanceof ConformanceSchemaSource source
                ? Optional.ofNullable(source.conformanceSchema())
                : Optional.empty();
    }

    /**
     * <b>Would this commit be accepted?</b> — the pre-flight of §14.1, answered without writing anything
     * (ADR 0019 slice 6). See {@link RepositoryEndpoint#dryRunConformance} for why a client needs to ask and
     * {@link ConformanceDryRun} for what the three readings mean.
     *
     * <h2>What it does, and the three things it deliberately does not</h2>
     *
     * <p>It resolves {@code expectedBase}, applies {@code changePackage} to that fresh copy, and asks the
     * project's validator about the result — the same validation {@code commit} runs, so the answer is the
     * authoritative one rather than a second opinion.
     *
     * <p><b>It takes no critical section.</b> Nothing is written, and the version it resolves is immutable, so
     * serializing it against commits would make a question block the writes it exists to help. The cost is that
     * the head may move underneath it, which is the staleness {@link ConformanceDryRun} names: a dry run is an
     * answer about the base the caller asked about, not about whatever the head is when the commit lands.
     *
     * <p><b>It always validates fully, never incrementally.</b> The incremental contract is "the violations the
     * change introduces, <em>given a conformant base</em>" — and the whole point of asking is that the caller
     * does not know that yet. Taking the shortcut would answer a different question than the one asked, and the
     * saving would land on the one call where correctness matters most.
     *
     * <p><b>It proves nothing and records nothing.</b> No watermark (the state was never appended, so there is
     * no version to vouch for), no finding (nothing was accepted, so there is nothing to report), and no
     * counter. A dry run that moved the watermark would let a client make the server trust a state it never
     * committed, which is the one way this could be worse than not existing.
     *
     * <p>A validator that throws is <b>propagated</b> here, unlike on the commit path. There the version already
     * exists and an exception would turn detection into a write failure; here there is no commit to protect and
     * the caller asked a direct question, so answering "clean" when the validator could not answer at all would
     * be a lie it would act on.
     */
    public ConformanceDryRun dryRunConformance(String projectId, String branch, VersionId expectedBase,
                                               ChangePackage changePackage, String owner) {
        Objects.requireNonNull(expectedBase, "expectedBase");
        Objects.requireNonNull(changePackage, "changePackage");
        Optional<ModelValidator> schema = conformanceValidator(projectId, governedByArtifact(projectId)
                ? metamodelsAfter(projectId, expectedBase, changePackage) : Set.of());
        if (schema.isEmpty()) {
            return ConformanceDryRun.UNGOVERNED;
        }
        // The posture is asked for the same writer the commit would be attributed to, because the question is
        // "would MY commit be accepted" and the posture is per writer. The declared metamodel id is not part of
        // the question: the skew check is a separate refusal with its own counter, and a dry run that folded it
        // in would answer "no" for a reason this method is not about.
        // Refused at commit whatever the posture, so reported as enforced whatever the posture.
        List<Violation> unstored = unstoredFeatureWrites(schema, changePackage, projectId, expectedBase);
        if (!unstored.isEmpty()) {
            return new ConformanceDryRun(true, true, unstored);
        }
        // Likewise a containment loop, judged as the commit judges it.
        if (loopsCheckable(schema) && ContainmentLoops.movesAnything(changePackage.operations())) {
            Project moved = engine.resolve(projectId, expectedBase);
            changePackage.apply(moved);
            List<Violation> loops = ContainmentLoops.closedBy(moved, changePackage.operations(),
                    ((ConformanceSchemaSource) schema.get()).conformanceSchema());
            if (!loops.isEmpty()) {
                return new ConformanceDryRun(true, true, loops);
            }
        }
        ConformancePosture chosen = conformancePolicy.postureFor(new WriterIdentity(owner, null), projectId);
        ConformancePosture posture = chosen == null ? ConformancePosture.OFF : chosen;
        if (posture == ConformancePosture.OFF) {
            // Governed, but not for this writer: nothing would be checked at commit time either, so reporting
            // violations here would describe a server that does not exist.
            return ConformanceDryRun.UNGOVERNED;
        }
        Project resulting;
        try (Span ignored = tracer.start("conformance.dryRun")) {
            resulting = engine.resolve(projectId, expectedBase);
            changePackage.apply(resulting);
        }
        List<Violation> violations;
        try (Span ignored = tracer.start("conformance.dryRunValidate")) {
            violations = schema.get().validate(resulting);
            if (posture == ConformancePosture.REJECT) {
                // Under a posture that refuses, "violations" are the reasons for a refusal, so what the commit would
                // tolerate is left out as it is there: a duplicate key that was there before the change.
                violations = DuplicateKeys.refusing(violations, schema.get(), resulting, changePackage.operations(),
                        () -> engine.resolve(projectId, expectedBase));
            }
        }
        LOG.debug("conformance dry run project={} branch={} base={} owner={} violations={}",
                projectId, branch, expectedBase.value(), owner, violations.size());
        return new ConformanceDryRun(true, posture == ConformancePosture.REJECT, violations);
    }

    /**
     * {@link ConformancePosture#FLAG}'s validation, run against a version that <b>already exists</b> rather than
     * against state the commit path had in hand (ADR 0019 slice 5).
     *
     * <p>This is what {@link ConformanceAudit} calls on its executor, and what the commit path calls itself when
     * the audit declines the work. It takes four small values and finds everything else again, which is the
     * whole reason the queue can be bounded without holding a project: a finding is derived, so the version id
     * is enough.
     *
     * <h2>Why this is a second path and not a replacement for {@link #auditConformance}</h2>
     * The synchronous posture already holds the resulting state — it resolved the base and applied the change to
     * validate it, and the snapshot prepare uses the same object. Routing it through here would throw that away
     * and resolve the committed version a second time, which would make the default slower to make the opt-in
     * tidier. So the two coexist: one validates state it was handed, this one validates state it fetches.
     *
     * <h2>Everything here can have moved on, and none of it is an error</h2>
     * Between the commit and the examination a project can be deleted, its governance withdrawn, or its
     * metamodel artifact replaced. Each of those ends the examination quietly, because none of them is a
     * statement about the version: there is nothing to report and nothing to prove. What is <em>not</em> quiet is
     * a validator that throws — that is counted, for the reason {@link #auditConformance} gives.
     *
     * <h2>The incremental decision is made here, not at commit time</h2>
     * The examiner asks the watermark about this version's own predecessor when it runs. Under a backlog that
     * usually answers "not proven", because the thing that would have proven it is the examination still queued
     * in front of this one — so a burst of flagged commits validates fully and an audit that keeps up validates
     * incrementally. Correct either way, and the honest cost of asynchrony: the incremental path needs a
     * <em>finished</em> validation, and asynchrony is the decision to not wait for one.
     */
    private void examineConformance(String projectId, String branchName, VersionId versionId,
                                    WriterIdentity writer) {
        if (conformanceValidator(projectId, Set.of()).isEmpty()) {
            return; // governance was withdrawn between the commit and the examination
        }
        Version version;
        Project state;
        try {
            // versionMetadata rather than version: the latter decodes whatever snapshot the version stored, and
            // this wants the change package and the predecessor id, not a second copy of the project.
            version = engine.versionMetadata(projectId, versionId);
            if (version == null) {
                return; // the project or the version is gone
            }
            state = engine.resolve(projectId, versionId);
        } catch (RuntimeException gone) {
            LOG.warn("conformance examination could not read project={} version={}; nothing examined",
                    projectId, versionId.value(), gone);
            return;
        }
        // From the state rather than the engine's index, which follows the head and not the version examined here.
        Set<String> mentioned = MetamodelsInUse.mentionedIn(state);
        Optional<ModelValidator> schema = conformanceValidator(projectId, mentioned);
        if (schema.isEmpty()) {
            return;
        }
        String proof = conformanceProof(projectId, schema.get(), mentioned);
        boolean baseConformant = version.previous() != null
                && version.changePackage() != null
                && provenConformant(projectId, version.previous(), proof);
        List<Violation> violations;
        try (Span ignored = tracer.start("conformance.audit")) {
            violations = baseConformant
                    ? schema.get().validate(state, version.changePackage())
                    : schema.get().validate(state);
        } catch (RuntimeException e) {
            LOG.warn("conformance validation failed project={} branch={} version={} writer={}",
                    projectId, branchName, versionId.value(), writer.owner(), e);
            if (metrics != null) metrics.recordConformanceValidatorFailure();
            return; // and the version stays unproven, so a later commit on it validates fully
        }
        if (violations.isEmpty()) {
            recordConformant(projectId, versionId, proof);
            return;
        }
        recordFinding(projectId, branchName, versionId, writer, violations);
    }

    /** A short, bounded rendering of conformance violations for a rejection message (first few, then an ellipsis). */
    private static String summarize(List<Violation> violations) {
        StringBuilder sb = new StringBuilder();
        int shown = Math.min(violations.size(), 5);
        for (int i = 0; i < shown; i++) {
            sb.append(i > 0 ? "; " : "").append(violations.get(i));
        }
        if (violations.size() > shown) {
            sb.append("; …");
        }
        return sb.toString();
    }

    /** The current head version of a branch (spec §7.2 update). */
    public VersionId headOf(String projectId, String branchName) {
        return engine.requireBranch(projectId, branchName).head();
    }

    // ---- sync locking (spec §7.3) ---------------------------------------------

    public LockToken acquireLock(String projectId, String owner) {
        return locks.acquire(projectId, owner);
    }

    /** Extends a lease this caller still holds (spec §7.3) — see {@code LockManager.renew}. */
    @Override
    public LockToken renewLock(String projectId, LockToken held) {
        return locks.renew(projectId, held);
    }

    public void releaseLock(String projectId, LockToken token) {
        locks.release(projectId, token);
    }

    public Project resolve(String projectId, VersionId version) {
        return engine.resolve(projectId, version);
    }

    public List<AbstractOperation> getChanges(String projectId, VersionId from, VersionId to) {
        try (Span span = tracer.start("getChanges")) {
            // from may be null — "from the beginning of history"; see VersioningEngine.getChanges.
            span.attribute("project", projectId)
                    .attribute("from", from == null ? "(beginning)" : from.value())
                    .attribute("to", to.value());
            return engine.getChanges(projectId, from, to);
        }
    }

    /**
     * The head and the span to it, resolved server-side (spec §7.2) — the single-call form of an update.
     *
     * <p>Head is read <b>once</b> here, so the interval this returns is the one the client applies: the two-call
     * form could read head, have it advance, and then fetch a span ending at the older version. That was safe
     * (the interval was explicit and the client simply stayed a version behind) but it meant an update could
     * arrive already stale. Reading it once removes that without pretending to freeze the server — head may
     * advance the moment after, which is what the {@code sync} lock is for.
     *
     * <p>Traced as one operation rather than two, because that is now what it is: a diagnostic that showed
     * {@code headOf} and {@code getChanges} as separate spans would describe the old protocol.
     *
     * @throws ModelUpgradedException when the project's metamodel was upgraded between {@code base} and the head, so no
     *                                changes lead from one to the other
     */
    public UpdateSpan update(String projectId, String branchName, VersionId base) {
        try (Span span = tracer.start("update")) {
            span.attribute("project", projectId).attribute("branch", branchName)
                    .attribute("base", base.value());
            VersionId head = engine.requireBranch(projectId, branchName).head();
            span.attribute("head", head.value());
            refuseAcrossAnUpgrade(projectId, base, head);

            // The head's stored digest rides along when there is one. A field read on a version the server has
            // just looked up — free exactly when option B already paid for it, null otherwise — and it turns the
            // client's drift check from an unconditional pull into an opportunistic one. Carried on the
            // up-to-date branch as well, which is the whole point: a client sitting on an unchanged project used
            // to verify nothing at all, and that is the client most likely to have quietly diverged, since
            // nothing has overwritten its state in the meantime.
            String headDigest = storedDigest(projectId, head);
            span.attribute("headDigest", headDigest == null ? "none" : "present");

            // Option D rides along on the same answer, for the same reason and at even less cost: the chain is a
            // field on the version the server has just looked up, and unlike the digest it is there on every
            // version rather than only at a snapshot.
            String headChain = historyChain(projectId, head);
            return head.equals(base)
                    ? new UpdateSpan(head, List.of(), headDigest, headChain)
                    : new UpdateSpan(head, engine.getChanges(projectId, base, head), headDigest, headChain);
        }
    }

    /**
     * Refuses to describe the way from {@code base} to {@code head} as changes when an upgrade of the metamodel lies
     * between them (design note {@code clients-across-a-model-upgrade.md}). Only sharing, importing and migrating a
     * project set a version's metamodel, so two recorded ones that differ mean exactly that. A version with none
     * recorded proves nothing and is let through, as before.
     */
    private void refuseAcrossAnUpgrade(String projectId, VersionId base, VersionId head) {
        if (head.equals(base)) {
            return;
        }
        Optional<String> to = engine.provider().versionMetamodel(projectId, head);
        if (to.isEmpty()) {
            return;
        }
        Optional<String> from = engine.provider().versionMetamodel(projectId, base);
        if (from.isPresent() && !from.get().equals(to.get())) {
            throw ModelUpgradedException.of(projectId, base.value(), from.get(), to.get());
        }
    }

    public List<Version> getHistory(String projectId, String branchName) {
        return engine.history(projectId, branchName);
    }

    /**
     * The newest {@code limit} versions of a branch's ancestry, oldest first — a page of a history rather than
     * all of it. {@link VersioningEngine#NO_LIMIT} is the whole chain.
     */
    public List<Version> getHistory(String projectId, String branchName, int limit) {
        return engine.history(projectId, branchName, limit);
    }

    /**
     * The versions whose operations involve one of {@code elements}, newest first up to {@code limit} matches,
     * returned oldest first — element-scoped history, filtered here rather than in the client.
     *
     * <p>{@link VersioningEngine#historyTouching} documents what this can and cannot see; the short version is
     * that it finds the commits that edited an element and not the commit that created it.
     */
    public List<Version> getHistoryTouching(
            String projectId, String branchName, Set<ModelElementId> elements, int limit) {
        return engine.historyTouching(projectId, branchName, elements, limit);
    }

    /**
     * One version's log message, links and operations, without the project it stored.
     *
     * <p>For a caller that has an id and wants that change — to show it, or to invert it. The alternative was
     * {@code getHistory} and a scan of its result, which read the whole chain to find one row in it.
     */
    public Version getVersionMetadata(String projectId, VersionId versionId) {
        return engine.versionMetadata(projectId, versionId);
    }

    public List<Branch> getBranches(String projectId) {
        return engine.branches(projectId);
    }

    /** All project ids on this server (authorization filtering is applied by the secured wrapper). */
    public List<String> projects() {
        return engine.projects();
    }

    /** Removes an entire project — its versions, branches, tags, commit tokens and registration. */
    public void deleteProject(String projectId) {
        // Coordinated like a commit, or one on another node could land in the middle and leave a version behind.
        commitCoordinator.inCriticalSection(projectId, () -> {
            engine.deleteProject(projectId);
            forgetFormerProject(projectId);
            if (maintenance != null) {
                maintenance.exit(projectId); // or a new project under this id would be born closed
            }
            return null;
        });
    }

    /**
     * Exports a project's full history (spec §13.4) as a self-describing bundle — every version across all branches
     * (change packages and snapshots included), the branch heads, and the metamodel id — suitable for backup/migration
     * or seeding another server. See {@link #importHistory}.
     */
    public byte[] exportHistory(String projectId) {
        if (!engine.provider().hasProject(projectId)) {
            throw new IllegalArgumentException("no such project: " + projectId);
        }
        return new ProjectHistoryBundle().encode(projectId,
                engine.provider().metamodel(projectId).orElse(null),
                engine.provider().versions(projectId),
                engine.branches(projectId),
                engine.versionMetamodels(projectId),
                engine.versionCommitters(projectId));
    }

    /**
     * Imports a history bundle (from {@link #exportHistory}) as a <b>new</b> project, re-materializing every version
     * verbatim (ids, links, snapshots preserved). Fails if {@code projectId} already exists.
     */
    public void importHistory(String projectId, byte[] bundle) {
        ProjectHistoryBundle.Decoded decoded = new ProjectHistoryBundle().decode(projectId, bundle);
        engine.importHistory(projectId, decoded.versions(), decoded.branches(), decoded.metamodelId(),
                decoded.versionMetamodels(), decoded.versionCommitters());
        forgetFormerProject(projectId);
    }

    /**
     * Drops what is kept beside the version log under a project's id. Done when a project is deleted, and again when one
     * is created: it may have been deleted by a server that left all this behind.
     */
    private void forgetFormerProject(String projectId) {
        tags.removeAll(projectId);
        commitTokens.forgetProject(projectId);
        lastConformant.remove(projectId);
    }

    /**
     * Forgets the commit tokens (spec §14.3) recorded {@code age} ago or earlier. For the operator's schedule: until it is
     * called, a token stays as long as its project. The answer to an older commit can then no longer be asked for again.
     */
    public void forgetCommitTokensOlderThan(Duration age) {
        commitTokens.forgetOlderThan(age);
    }

    /**
     * Runs {@code create}, which creates {@code projectId}, and {@code ifNew} before it unless the project exists. No other
     * project of that id can be created in between, on any node sharing this one's commit coordinator.
     */
    <T> T creating(String projectId, Runnable ifNew, java.util.function.Supplier<T> create) {
        return commitCoordinator.inCriticalSection(projectId, () -> {
            if (!engine.provider().hasProject(projectId)) {
                ifNew.run();
            }
            return create.get();
        });
    }

    public Branch createBranch(String projectId, VersionId from, String name) {
        // Coordinated like a commit: a branch made while a project is being upgraded would be left out of it.
        return commitCoordinator.inCriticalSection(projectId, () -> {
            refuseInMaintenance(projectId);
            return engine.createBranch(projectId, from, name);
        });
    }

    /** A validator for the metamodel {@code ecore} describes, when this node was given something that can build one. */
    public Optional<ModelValidator> validatorFor(String metamodelId, byte[] ecore) {
        return conformanceFactory.create(metamodelId, ecore);
    }

    /**
     * Refuses changes to the projects {@code maintenance} holds: commits, new branches, and replacing the metamodel file
     * or the containment declaration. Reading them goes on working, and so do tags and deleting the project. Without
     * this, no project can be closed.
     */
    public RepositoryService withMaintenance(MaintenanceMode maintenance) {
        this.maintenance = maintenance;
        return this;
    }

    /**
     * Closes the project to changes. When this returns, no commit is still being written and none can start, on any node
     * sharing this one's commit coordinator and maintenance store.
     *
     * @param by     who is closing it
     * @param reason what its users are told; may be empty
     * @return whether this call closed it, and false when it was closed already
     */
    public boolean enterMaintenance(String projectId, String by, String reason) {
        if (!engine.provider().hasProject(projectId)) {
            throw new IllegalArgumentException("no such project: " + projectId);
        }
        return commitCoordinator.inCriticalSection(projectId, () -> requireMaintenance().enter(projectId, by, reason));
    }

    /** Opens the project again; returns whether it was closed. */
    public boolean exitMaintenance(String projectId) {
        return requireMaintenance().exit(projectId);
    }

    /** The projects closed to changes. */
    public List<ProjectMaintenance> inMaintenance() {
        return maintenance == null ? List.of() : maintenance.list();
    }

    private MaintenanceMode requireMaintenance() {
        if (maintenance == null) {
            throw new IllegalStateException("this repository service was given no maintenance mode");
        }
        return maintenance;
    }

    private void refuseInMaintenance(String projectId) {
        if (maintenance != null) {
            maintenance.find(projectId).ifPresent(closed -> {
                LOG.warn("change refused project={} reason=maintenance", projectId);
                throw ProjectInMaintenanceException.of(projectId, closed.reason());
            });
        }
    }

    /**
     * Binds a named tag to a version (spec §6.3), moving the tag if the name already exists. The version must be a
     * real version of the project — a tag pointing at nothing would render as a dangling lane in the history view.
     */
    public void tag(String projectId, VersionId version, String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("tag name must not be blank");
        }
        if (!versionExists(projectId, version)) {
            throw new IllegalArgumentException(
                    "no such version " + version.value() + " in project " + projectId);
        }
        tags.tag(projectId, name, version);
    }

    /** Removes a named tag; returns {@code true} if the tag existed. */
    public boolean removeTag(String projectId, String name) {
        return tags.removeTag(projectId, name);
    }

    /** The project's tags as a {@code name → version} map. */
    public Map<String, VersionId> tags(String projectId) {
        return tags.tags(projectId);
    }

    /**
     * The metamodel each version of the project was stored under, {@code version id → metamodel id}; a version
     * with none recorded is absent. What a history row's {@code metamodel} is read from.
     */
    public Map<String, String> versionMetamodels(String projectId) {
        return engine.versionMetamodels(projectId);
    }

    /**
     * Records the authenticated principal that committed {@code version}, first record wins. Called by
     * {@link SecuredRepositoryService} with the username of the session it resolved — this unsecured service never
     * calls it itself, because the only identity it is given ({@code owner}, the log's {@code author}) is whatever
     * its caller asserts.
     */
    public void recordCommitter(String projectId, VersionId version, String username) {
        engine.recordCommitter(projectId, version, username);
    }

    /**
     * Who committed each version, {@code version id → authenticated username}; a version with none recorded is
     * absent. What a history row's {@code committedBy} is read from.
     */
    public Map<String, String> versionCommitters(String projectId) {
        return engine.versionCommitters(projectId);
    }

    private boolean versionExists(String projectId, VersionId version) {
        for (Branch branch : engine.branches(projectId)) {
            for (Version candidate : engine.history(projectId, branch.name())) {
                if (candidate.id().equals(version)) {
                    return true;
                }
            }
        }
        return false;
    }
}
