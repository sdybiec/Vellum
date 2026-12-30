package com.humanfactor.emf.repository.client;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import com.humanfactor.emf.repository.client.progress.ProgressSink;
import java.util.Objects;
import java.time.Duration;
import java.util.ArrayList;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.StructureFacts;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.OverlayDiff;
import com.humanfactor.emf.repository.model.OverlayProject;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.model.settings.ProjectSettings;
import com.humanfactor.emf.repository.drift.ProjectDigest;
import com.humanfactor.emf.repository.drift.DriftReport;
import com.humanfactor.emf.repository.drift.HistoryChain;
import com.humanfactor.emf.repository.drift.HistoryChainMismatch;
import com.humanfactor.emf.repository.client.health.ClientHealth;
import com.humanfactor.emf.repository.drift.HistoryDivergence;
import com.humanfactor.emf.repository.drift.DriftPolicy;
import com.humanfactor.emf.repository.drift.DriftDetectedException;
import com.humanfactor.emf.repository.drift.DriftAction;
import com.humanfactor.emf.repository.conflict.ConflictDetector;
import com.humanfactor.emf.repository.conflict.FeatureConflictPolicy;
import com.humanfactor.emf.repository.client.SyncResults.CommitResult;
import com.humanfactor.emf.repository.client.SyncResults.SyncResult;
import com.humanfactor.emf.repository.client.SyncResults.UpdateResult;
import com.humanfactor.emf.repository.validate.DuplicateKeys;
import com.humanfactor.emf.repository.validate.ModelValidator;
import com.humanfactor.emf.repository.validate.Violation;
import com.humanfactor.emf.repository.merge.AbortOnHardConflictPolicy;
import com.humanfactor.emf.repository.merge.BranchMerge;
import com.humanfactor.emf.repository.merge.DanglingEdges;
import com.humanfactor.emf.repository.merge.HeadlessMergePolicy;
import com.humanfactor.emf.repository.merge.InteractiveMergePolicy;
import com.humanfactor.emf.repository.merge.MergeResult;
import com.humanfactor.emf.repository.merge.Merger;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.Canonization;
import com.humanfactor.emf.repository.protocol.CommitToken;
import com.humanfactor.emf.repository.api.CommitRejectedException;
import com.humanfactor.emf.repository.api.UpdateSpan;
import com.humanfactor.emf.repository.api.LockToken;
import com.humanfactor.emf.repository.api.RepositoryEndpoint;
import com.humanfactor.emf.repository.conflict.FineGrainedConflictStrategy;
import com.humanfactor.emf.repository.conflict.ReservationContributor;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Drives the synchronization protocols for one {@link ProjectSpace} against a server
 * (spec §7): optimistic {@code commit} and {@code update}, and a locked {@code sync}.
 * Also the reconnection half of the offline flow (spec §7.4): after recording offline,
 * {@code update} then {@code commit}.
 *
 * @apiNote Power / SPI layer. The {@code client.workspace} façade drives this for you —
 *          {@link com.humanfactor.emf.repository.client.workspace.WorkspaceProject#push},
 *          {@code update}, and {@code sync} route through a controller. Use it directly only for custom sync
 *          orchestration (the kit's gateways and the RCP workbench do).
 */
public final class SynchronizationController {

    private final RepositoryEndpoint server;
    private final ProjectSpace projectSpace;
    private final String branch;
    private final ConflictDetection conflictDetection;
    private final String clientId;
    private Merger merger;
    private StructureFacts structure = StructureFacts.NONE;
    /** What {@link #merger} grades with. */
    private ConflictDetector detector;
    private ReservationContributor[] reservations = {};
    private ModelValidator preCommitValidator; // null = no gate (ADR 0013 step 3)
    private String declaredMetamodelId;        // null = this client declares nothing (see withDeclaredMetamodel)
    private DriftPolicy driftPolicy;           // null = not looking (see withDriftDetection)
    private boolean driftChecksOnlyWhenFree;   // see withOpportunisticDriftDetection
    private Consumer<HistoryChainMismatch> historySink; // null = not verifying history (option D)
    private ClientHealth health; // optional (client-diagnostics-and-metrics.md §3); null ⇒ nothing counted

    /**
     * The shared timer that renews leases while a {@code sync} is inside its critical section.
     *
     * <p>One daemon thread for the whole process. A renewal touches only the endpoint and a token reference — never
     * the {@link ProjectSpace}, which is single-writer — so it is safe off the calling thread, and a shared timer
     * costs a queue entry per sync rather than a thread per sync.
     */
    private static final ScheduledExecutorService LEASE_KEEPER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "vellum-lease-keeper");
        thread.setDaemon(true); // never hold a JVM open for a lease nobody is waiting on
        return thread;
    });

    /**
     * How often {@code sync} renews its lock lease while it works. {@code ZERO} disables renewal.
     *
     * <h2>Why this is a heartbeat and not a renewal before the commit</h2>
     * The first version of this renewed once, between the update and the commit, on the theory that the update is
     * the slow part and the commit is what needs protecting. That is structurally unable to help, and the test
     * that was supposed to prove it works said so: <b>by the time a slow update returns, the lease it consumed is
     * already gone</b>, and {@code LockStore.renew} refuses to revive a lapsed lease — deliberately, since another
     * client may have owned and released the project in the gap. A renewal that only runs when the caller regains
     * control cannot cover the interval in which control was lost.
     *
     * <p>So it runs on a timer, from {@link #LEASE_KEEPER}, for as long as the section lasts. The lease is
     * extended <em>before</em> it lapses rather than after, which is the only order that works.
     *
     * <p>The default is well under the 30&nbsp;s default lease and far above any measured hold (a p95 of
     * 1&nbsp;ms), so an ordinary sync finishes long before the first renewal is due and pays only for scheduling
     * and cancelling one task. An operator who shortens {@code vellum.sync.lock-lease} below this interval must
     * shorten this too, or the heartbeat is slower than the thing it is keeping alive.
     */
    private Duration renewLeaseEvery = Duration.ofSeconds(10);
    /**
     * Told the operations about to be applied to the local model, immediately before each apply.
     *
     * <p>An <em>announcement</em>, deliberately not a bracket. A bracket around the applying phase would move when
     * a recorder is suspended, and that boundary turned out to be entangled with {@code sync}'s commit; this only
     * reports what is about to happen, so it adds an observable without shifting an existing boundary.
     *
     * <p>What it is for: a change recorder suspended across an apply discards everything it would have recorded,
     * the applied span included. Knowing the span is what lets a listener tell "this drop is the apply" from "this
     * drop is something else mutating the model while the recorder was deaf" — the {@code ItemProvider} writing
     * from {@code notifyChanged} that EMFStore is known for.
     */
    private volatile Consumer<List<AbstractOperation>> applyListener = ops -> { };

    public SynchronizationController(RepositoryEndpoint server, ProjectSpace projectSpace) {
        this(server, projectSpace, Branch.DEFAULT, new AlwaysConflictDetection(),
                "client-" + UUID.randomUUID());
    }

    public SynchronizationController(RepositoryEndpoint server, ProjectSpace projectSpace,
                                     String branch, ConflictDetection conflictDetection, String clientId) {
        this.server = server;
        this.projectSpace = projectSpace;
        this.branch = branch;
        this.conflictDetection = conflictDetection;
        this.clientId = clientId;
        this.detector = new ConflictDetector(new FineGrainedConflictStrategy());
        this.merger = new Merger(detector);
    }

    /**
     * Unified-wiring constructor (spec §8.3): both the update-time conflict gate and the {@link Merger} are
     * driven by <b>one</b> {@link ConflictDetector}, so a custom {@code ConflictDetectionStrategy} (e.g. one
     * carrying a {@code FeatureConflictPolicy}) configures the whole sync path at once. Passing separate
     * detectors is the standing gotcha — the update decision and the merge decisions could disagree, one gate
     * blocking on a conflict the other would auto-merge. This constructor makes them share the strategy by
     * construction: the gate is a {@link FineGrainedConflictDetection} over the detector, and the merger uses
     * the same detector.
     */
    public SynchronizationController(RepositoryEndpoint server, ProjectSpace projectSpace,
                                     String branch, ConflictDetector detector, String clientId) {
        this.server = server;
        this.projectSpace = projectSpace;
        this.branch = branch;
        this.conflictDetection = new FineGrainedConflictDetection(detector);
        this.clientId = clientId;
        this.detector = detector;
        this.merger = new Merger(detector);
    }

    /**
     * Installs the bidirectional opposite-endpoint overlay (spec §8.5) on <b>the merger only</b>, leaving the
     * update gate exactly as it was. Returns {@code this} for chaining; an empty or {@code null} set is a no-op.
     *
     * <h2>Why this does not violate the unified-wiring rule above</h2>
     * That rule exists because a gate and a merger grading by different strategies can disagree in the direction
     * that loses work: the gate waves an update through that the merge then treats as a conflict. Here they
     * cannot, and the reason is structural rather than careful. The gate this method requires,
     * {@link AlwaysConflictDetection}, blocks on <em>any</em> incoming change against <em>any</em> local pending
     * change — a strict superset of every conflict any strategy can grade. Nothing the merger newly considers a
     * conflict can slip past a gate that was already stopping everything contended.
     *
     * <p>So the combination is sound in one direction only, and the precondition is <b>enforced rather than
     * documented</b>: once the gate is fine-grained the two must share one detector again, and a caller that
     * tries this against such a gate is refused here instead of discovering the disagreement in a merge. That is
     * the difference between a comment and a guard, and this class's own history is the argument for the guard.
     *
     * <p>What it buys: two actors forcing one single-valued opposite endpoint to different owners is a
     * contradiction <b>neither operation names</b>, so no pairwise grading of their own subjects finds it. With
     * the overlay the merge grades it instead of silently keeping whichever arrived last.
     *
     * @param singleValuedOpposites reference feature names that are single-valued across the metamodel; through
     *                              the kit, {@code MetamodelBinding.singleValuedOpposites()}
     * @throws IllegalStateException when this controller's gate is not {@link AlwaysConflictDetection}
     */
    public SynchronizationController withMergeOpposites(java.util.Set<String> singleValuedOpposites) {
        if (singleValuedOpposites == null || singleValuedOpposites.isEmpty()) {
            return this;
        }
        if (!(conflictDetection instanceof AlwaysConflictDetection)) {
            throw new IllegalStateException(
                    "the opposite overlay can only be installed on the merger alone while the update gate is "
                            + "AlwaysConflictDetection, which blocks on any contention and so can never let "
                            + "through what the merger would grade. This controller's gate is "
                            + conflictDetection.getClass().getSimpleName() + ", so the gate and the merger must "
                            + "share one detector: build it with the ConflictDetector constructor instead.");
        }
        this.detector = ConflictDetector.reservationBacked(
                FeatureConflictPolicy.defaults(), java.util.Set.copyOf(singleValuedOpposites))
                .withReservations(reservations);
        this.merger = new Merger(detector).withStructure(structure);
        return this;
    }

    /**
     * Adds an application's own conflict rules to every sync through this controller: what an update stops for, what
     * a merge asks about, and what {@link #previewConflicts()} lists. Returns {@code this} for chaining; rules already
     * added are kept. A rule can raise a conflict and never hide one, and the project's own settings still apply
     * ({@link ConflictDetector#withReservations}).
     *
     * <p>Rules are code, so they hold only for the clients that install them. Another client of the same project, a
     * browser included, merges without them, and the server does not check them. A rule the project's settings can
     * express, such as a unique key, is better kept there, where every client reads it.
     *
     * <p>The rules go on the merge, and the update gate need not know them. A gate that lets an update through with
     * edits pending does not apply it: the merge integrates it, and where a rule finds a conflict the update is
     * {@code CONFLICT} with nothing applied, exactly as if the gate had stopped it.
     *
     * <p>Install them before the first sync.
     */
    public SynchronizationController withReservations(ReservationContributor... rules) {
        if (rules.length == 0) {
            return this;
        }
        List<ReservationContributor> all = new ArrayList<>(List.of(reservations));
        all.addAll(List.of(rules));
        this.reservations = all.toArray(new ReservationContributor[0]);
        this.detector = detector.withReservations(rules);
        this.merger = new Merger(detector).withStructure(structure);
        return this;
    }

    /**
     * Says what the references of this project are, for a neutral workspace, so that its merges compare versions and not
     * operations ({@link Merger#withStructure}); a compiled schema of the metamodel can say it. A live EMF model needs no
     * telling. Clients of one project need not all be told: what each commits is right on its own.
     */
    public SynchronizationController withStructure(StructureFacts facts) {
        this.structure = facts;
        this.merger = merger.withStructure(facts);
        return this;
    }

    /**
     * Sets how often {@code sync} renews its lease while inside the critical section; see
     * {@link #renewLeaseEvery}. {@code ZERO} or a negative duration disables renewal, leaving the lease to run
     * exactly as granted.
     */
    /**
     * Attaches the counters and the app-facing state (options A and B of the client-diagnostics note).
     *
     * <p>Optional, and null until attached — mirroring {@code VersioningEngine.withMetrics} on the server rather
     * than inventing a second convention. A controller with none counts nothing, which an application can see
     * (there is no health object to ask) rather than having to infer from counters that are all zero.
     */
    public SynchronizationController withHealth(ClientHealth health) {
        this.health = health;
        return this;
    }

    /**
     * Records that a retry budget <b>above</b> this controller ran out — the SDK's locked-sync loop, or a
     * handle's push loop.
     *
     * <p>Reported through the controller because that is where the health is attached: the retry loops sit a layer
     * up and giving each its own {@link ClientHealth} would mean two counters per project and no way to tell which
     * of them an operator was reading. The event belongs to the layer that observed it; the counter belongs to the
     * client.
     */
    public void recordRetriesExhausted() {
        recordRetriesExhausted("(unspecified)", 0);
    }

    /**
     * The same, naming the operation and how many attempts it took to give up.
     *
     * <p>The attempt count is in the record because <b>failed immediately and failed after seven retries are
     * different defects with different causes</b> — the first is a refusal, the second is a contention problem —
     * and a capture that flattened them would leave a support engineer unable to tell which they were looking at.
     *
     * <p>This is the canonical <em>escape</em>: the retry envelope is spent, so the incident is persisted as well
     * as counted.
     */
    public void recordRetriesExhausted(String operation, int attempts) {
        report(ClientHealth::retriesExhausted);
        report(h -> h.incidents().escaped("SyncNotConverged", "retry-budget",
                "a retry budget was spent without converging",
                java.util.Map.of("operation", String.valueOf(operation),
                        "attempts", String.valueOf(attempts),
                        "project", String.valueOf(projectSpace.projectId()))));
    }

    public SynchronizationController withLeaseRenewalEvery(Duration interval) {
        this.renewLeaseEvery = Objects.requireNonNull(interval, "interval");
        return this;
    }

    /**
     * Installs an opt-in <b>pre-commit conformance gate</b> (ADR 0013 step 3): before a commit is sent, the workspace
     * {@code Project} is validated and, if it has any {@link Violation}, the commit is <b>rejected locally</b>
     * ({@link CommitResult.Status#INVALID}) with the violations attached — nothing reaches the server and the pending
     * operations are kept so the author can fix and retry. Rejecting here is safe (and the correct posture) because
     * the failure is seen by one actor <em>before</em> the change is shared; enforcement that could reject after the
     * merge would risk divergence, which is why ingress uses repair instead. {@code null} (the default) leaves
     * commits ungated. Returns {@code this} for chaining.
     *
     * <p><b>Where the validator comes from.</b> A metamodel binding contributes one, and the way to ask for it in the
     * kit tier is {@code WorkspaceActions.bindingFor(client, projectId)} — which rebuilds the binding from the
     * metamodel the server holds — followed by {@code MetamodelBinding.validator()}.
     *
     * <p>This sentence has now been wrong twice, in opposite ways, and both times a replay of the falsification
     * manifest is what said so. First it named {@code MetamodelBinding.validator()} and stopped, describing a wiring
     * that did not exist: no line in any module went from a binding to this method. Then it named a
     * {@code validatorFor(artifact)} helper written to be that wiring — which the inbound binding path superseded a
     * commit later, leaving the helper with no callers while this text still sent readers to it. <b>A javadoc that
     * names a collaborator is a claim about the code, and it decays exactly like a test does: silently, and while
     * everything still compiles.</b>
     */
    public SynchronizationController withPreCommitValidator(ModelValidator validator) {
        this.preCommitValidator = validator;
        return this;
    }

    /**
     * Declares the <b>metamodel id this client was generated from</b>, so the server can refuse a commit from a
     * build of the wrong vintage (spec §14.1). {@code null}, the default, declares nothing and is exactly today's
     * behaviour.
     *
     * <h2>What the server does with it, and what it deliberately does not</h2>
     * It compares the declaration with the id the project recorded when it was shared, with {@code equals}, and
     * refuses a mismatch with {@link CommitRejectedException.Reason#METAMODEL_SKEW} before it takes a lock or
     * reads the head — the one refusal that means <em>do not retry</em> rather than <em>retry differently</em>.
     * It is not conformance: nothing validates the model's content against a metamodel, which
     * {@code docs/design/scoping-an-ecore-conformance-validator.md} measured and decided against.
     *
     * <h2>Why the id is the caller's to choose, and not read off the metamodel</h2>
     * This takes a string rather than deriving one from a {@code MetamodelBinding} or an {@code EPackage}, because
     * the embedder decides what identity a mismatch is worth refusing over (ADR 0008 Option B). An nsURI carries
     * a full version, and whether a client at {@code 2.1.0} may write to a library recorded at {@code 2.0.0} is
     * the embedder's compatibility rule, not this SDK's — Sonoteca, for instance, opens an older <em>minor</em>
     * deliberately and offers a migration, so it declares its major line and leaves the minor-version question to
     * the check it already performs at open. Deriving an id here would quietly impose exact-version equality on
     * every embedder, which for that one would refuse commits the product considers legitimate.
     *
     * <p>The declaration must reach a server that can check it: a declared commit over an endpoint which cannot
     * carry one throws rather than committing undeclared, so a dropped declaration cannot happen silently.
     */
    public SynchronizationController withDeclaredMetamodel(String metamodelId) {
        this.declaredMetamodelId = metamodelId;
        return this;
    }

    /**
     * Installs an opt-in <b>state-drift detector</b> ({@code docs/design/detecting-model-drift.md}, option C):
     * after an update applies a span, the local model is digested and compared with the server's digest for the
     * version both sides now claim to be at. {@code null} (the default) leaves updates unverified.
     *
     * <h2>Why this is off by default, which is an argument rather than an excuse</h2>
     * A state digest is a <b>detector, not a preventer</b>, and its value is highest exactly where confidence is
     * lowest — a new binding, a new client tier, a new metamodel family. Verification costs a round trip and a
     * canonicalise-and-hash, paid by whoever asks, which is what lets the expensive confidence be bought only
     * where it is worth buying.
     *
     * <h2>What a mismatch does</h2>
     * Whatever the policy says: report it and carry on, refuse and raise {@link DriftDetectedException}, or
     * repair — re-checkout the base and replay the pending log. The repair is the one Vellum can offer and
     * EMFStore cannot do as cleanly, because base state and pending edits are separate here, so it discards
     * exactly the corruption and loses no uncommitted work.
     *
     * <p>Repair needs an endpoint that can check a version out. One that cannot raises rather than silently
     * downgrading to a log line: <b>a repair that did not happen must not look like one that did.</b>
     */
    public SynchronizationController withDriftDetection(DriftPolicy policy) {
        this.driftPolicy = policy;
        this.driftChecksOnlyWhenFree = false;
        return this;
    }

    /**
     * Drift detection that runs <b>only when the answer is free</b> — when the server's update carried the head's
     * stored digest — and skips otherwise instead of asking.
     *
     * <p>The distinction is cost, and it is larger than it looks. {@link #withDriftDetection} verifies after every
     * update whatever it takes, which means calling {@code stateDigest}; that route returns a stored digest where
     * option B put one and otherwise <b>resolves the entire model server-side and digests it</b> — measured at
     * ~240 ms for 30,000 elements. Most heads are not snapshots, so the thorough mode's automatic check buys that
     * on most updates, per client. This mode verifies whenever option B has already paid and never pays again.
     *
     * <p><b>It is opt-in, and that is the whole point of it being a second method.</b> Making the cheap behaviour
     * the default would have silently converted every existing deployment's "checked after every update" into
     * "checked occasionally", and a check that quietly stopped running is indistinguishable from one that keeps
     * passing. So the weaker guarantee is something a deployment chooses, knowing which it chose.
     */
    public SynchronizationController withOpportunisticDriftDetection(DriftPolicy policy) {
        this.driftPolicy = policy;
        this.driftChecksOnlyWhenFree = true;
        return this;
    }

    /**
     * Verifies the <b>operation history</b> as well as the state — option D.
     *
     * <p>Off by default, like drift detection, and for a different reason: this one is cheap. The chain is folded
     * from the operations the client already has in hand, and the server's value arrives on the update response,
     * so a verifying client makes <em>no</em> extra call per update and does no work proportional to the model.
     * The one call it does make is a seed: the chain for the version it starts at.
     *
     * <p><b>It answers a different question from drift detection, and cannot substitute for it.</b> A matching
     * chain says the two sides applied the same operations in the same order; it says nothing about whether they
     * hold the same model. Install both, or understand which of the two you are not checking.
     *
     * <p>The sink may throw to refuse — there is no separate LOG/REFUSE enum here, because a {@code Consumer}
     * that throws already expresses both and a second policy vocabulary for a second mechanism would be one to
     * keep in step with the first.
     */
    public SynchronizationController withHistoryChainVerification(Consumer<HistoryChainMismatch> sink) {
        this.historySink = sink;
        return this;
    }

    /**
     * Folds an applied span's operations onto this space's chain and compares against the server's head chain.
     *
     * <p>Called only where the span was <em>actually applied</em>. An aborted merge leaves the workspace on its
     * old base having applied nothing, and folding there would advance the client's chain past operations it
     * never replayed — manufacturing a mismatch out of a correctly-refused merge.
     *
     * <p>Three ways this declines, each of which is "cannot verify" rather than "verified":
     * no sink installed; the server reports no chain for the head (a version predating chains); or this space
     * has never been seeded and the server cannot seed it.
     */
    private void verifyHistory(UpdateSpan span, VersionId before, boolean applied) {
        if (historySink == null || span.headChain() == null) {
            return;
        }
        String from = projectSpace.historyChain();
        if (from == null) {
            // Seed once, for the version this space was at BEFORE the span. Asking for the head's chain instead
            // would adopt the server's answer as the client's own starting point, which verifies nothing — the
            // two values would agree by construction on this update and every later one.
            from = seedChainFor(before);
            if (from == null) {
                return;
            }
            // The seeded value belongs to the version it describes. Recording it is what gives a later search a
            // lower bound: without it the oldest entry would be the first version this client *advanced* to, and
            // a divergence present at checkout would look like one that predates the window.
            projectSpace.recordHistoryChain(before, from);
        }
        String folded = applied ? HistoryChain.fold(from, span.operations()) : from;
        projectSpace.recordHistoryChain(span.head(), folded);
        if (!folded.equals(span.headChain())) {
            report(ClientHealth::historyMismatch);
            HistoryChainMismatch mismatch = new HistoryChainMismatch(
                    projectSpace.projectId(), span.head(), span.headChain(), folded);
            report(h -> h.incidents().recordHistoryMismatch(mismatch));
            historySink.accept(mismatch);
        }
    }

    /**
     * The chain for the version this space sat on before {@code span} was applied, from the server.
     *
     * <p>Returns null — declining to verify — when the server has no chain for that version, rather than falling
     * back to the head's. A client that seeded from the head would compare the server's own value against itself.
     */
    private String seedChainFor(VersionId before) {
        if (before == null) {
            return null;
        }
        try {
            return server.historyChain(projectSpace.projectId(), before);
        } catch (RuntimeException cannotSeed) {
            return null; // an endpoint with no notion of chains; nothing to verify against
        }
    }

    /**
     * Narrows a history divergence to the span that introduced it, by binary search over this space's own record.
     *
     * <p>Returns null when every recorded version agrees with the server — which is the answer for a healthy
     * client and also, importantly, for one whose record is empty because it has never verified.
     *
     * <h2>What licenses a binary search here</h2>
     * The chain is a fold, so <b>agreement at a version implies agreement at every recorded version before
     * it</b>: a divergence entering earlier would have changed the value at that version too. That monotonicity
     * is what makes the predicate searchable rather than merely testable, and it is an assumption worth naming —
     * it is exactly what a hash collision would break, which is the one way this search can mislead.
     *
     * <h2>What it costs, and what it cannot do</h2>
     * O(log n) server calls over the record, counted into the result so the claim is observable rather than
     * asserted. It localises to a <em>span</em> between two versions this client landed on, never to a single
     * commit — see {@link HistoryDivergence} for why that is a property of the wire format and not of the
     * search.
     */
    public HistoryDivergence bisectHistory() {
        List<VersionId> recorded = projectSpace.recordedChainVersions();
        if (recorded.isEmpty()) {
            return null;
        }
        String projectId = projectSpace.projectId();
        int calls = 0;

        // Invariant: everything at or below `low` agrees; `high` is the first index not yet known to agree.
        int low = -1;
        int high = recorded.size();
        String disagreeingServerChain = null;
        while (low + 1 < high) {
            int mid = low + (high - low) / 2;
            VersionId at = recorded.get(mid);
            String theirs;
            try {
                theirs = server.historyChain(projectId, at);
                calls++;
            } catch (RuntimeException cannotAsk) {
                return null; // an endpoint with no notion of chains; nothing to narrow against
            }
            // A version the server has no chain for cannot decide the predicate, so it is treated as agreeing
            // and the search moves on. Treating it as a disagreement would report a divergence whose only
            // evidence is that one side predates chains.
            if (theirs == null || theirs.equals(projectSpace.chainAt(at))) {
                low = mid;
            } else {
                high = mid;
                disagreeingServerChain = theirs;
            }
        }
        if (high >= recorded.size()) {
            return null; // every recorded version agrees
        }
        VersionId firstDisagreed = recorded.get(high);
        HistoryDivergence divergence = new HistoryDivergence(projectId,
                low < 0 ? null : recorded.get(low),
                firstDisagreed,
                disagreeingServerChain,
                projectSpace.chainAt(firstDisagreed),
                calls);
        // The bisection's result is an incident in its own right, not just a return value: somebody went looking,
        // the search cost real round trips, and the span it narrowed to is the most actionable thing this client
        // can say about a divergence. Dropping it at the call site is what "returned to a policy and then dropped"
        // meant before any of this existed.
        report(h -> h.incidents().recordHistoryDivergence(divergence));
        return divergence;
    }

    /**
     * Digests the local model and compares it with the server's digest for the version this space is at, applying
     * the installed policy on a mismatch. A no-op when no policy is installed.
     *
     * <p>Public because the design calls for verification <b>after checkout as well as after update</b>, and a
     * checkout does not happen here — it happens in whatever built this space. Calling this once afterwards is
     * that check. Update performs it automatically because update is the path this class owns end to end.
     *
     * @return true when the two sides agreed (or nothing was checked), false when drift was found and the policy
     *         chose to continue anyway
     */
    public boolean verifyNoDrift() {
        if (driftPolicy == null) {
            return true;
        }
        VersionId at = projectSpace.baseVersion();
        if (at == null) {
            // Nothing has been checked out or shared yet, so there is no version to compare against. Returning
            // "agreed" here would be the vacuous pass this whole feature is arranged against, so it says so.
            throw new IllegalStateException("drift cannot be verified before a base version is established");
        }
        return compareAgainst(at, server.stateDigest(projectSpace.projectId(), at));
    }

    /**
     * The post-update check, using the digest the span carried when it carried one.
     *
     * <p>When {@code pushed} is non-null this costs nothing beyond a local digest — the server already answered
     * the question as part of an exchange the client was waiting on anyway. When it is null the behaviour is the
     * installed mode's: thorough falls back to {@link #verifyNoDrift()}, preserving exactly what this class did
     * before the field existed, and opportunistic skips.
     *
     * <p>So the free case is a pure saving for everyone — a round trip removed, and on a non-snapshot head a
     * server-side resolve removed with it — and the only behaviour anyone can lose is behaviour they asked to
     * lose.
     */
    private boolean verifyAfterUpdate(VersionId describes, String pushed) {
        if (driftPolicy == null) {
            return true;
        }
        if (pushed == null) {
            if (driftChecksOnlyWhenFree) {
                // Counted, because this is the coverage gap the note warns about: a fleet mostly reporting
                // unverified is one where the check is barely running, and that is a snapshot-interval decision
                // rather than a drift incident. The thorough branch below is not counted here — it goes on to
                // compare, and records agreed or drifted like any other check.
                report(ClientHealth::driftUnverified);
                return true;
            }
            return verifyNoDrift();
        }
        return verifyIfFree(describes, pushed);
    }


    /**
     * Verifies against a digest the server has <b>already handed over</b>, and does nothing at all without one.
     *
     * <p>Never falls back to asking, in either mode, and that restraint is the point on the up-to-date path: a
     * client polling an unchanged project used to do no work, and turning every idle poll into a server-side
     * resolve would be a cost nobody asked for in exchange for a check nobody requested. Free means free.
     */
    private boolean verifyIfFree(VersionId describes, String pushed) {
        if (driftPolicy == null) {
            return true; // nobody is looking — deliberately NOT counted as unverified; see withHealth
        }
        if (pushed == null) {
            report(ClientHealth::driftUnverified);
            return true;
        }
        VersionId at = projectSpace.baseVersion();
        if (at == null) {
            throw new IllegalStateException("drift cannot be verified before a base version is established");
        }
        // The pushed digest describes the head the span named. Comparing it against a workspace sitting on some
        // other version reports drift on two consistent replicas that are merely at different points in history.
        //
        // Load-bearing, and only since the base-state fix. While the check declined whenever edits were
        // pending, this line prevented nothing — `resolve` aborting leaves the workspace on its old base, but an
        // abort implies pending edits, so the earlier guard already declined first and disabling this failed no
        // test. Removing that workaround took the cover away and left this holding the case on its own:
        // `anAbortedResolveIsNotReportedAsDrift` now fails without it.
        //
        // Worth keeping as a record of how it read at each stage. The same line was, in order: a defensive
        // invariant written for a hazard the author had correctly identified; documentation, once injection
        // showed another guard was doing the work; and a real check, once that other guard was deleted for being
        // the wrong fix. <b>Whether a guard is load-bearing is a property of the code around it, not of the
        // guard</b> — so it is worth re-asking after every change that removes one of its neighbours.
        if (!at.equals(describes)) {
            // Not counted as unverified: the digest describes a version this workspace is not at, so there was
            // nothing here to verify rather than a check that could not run. Counting it would inflate the
            // coverage gap with declines that resolve themselves at the next update.
            return true;
        }
        return compareAgainst(at, pushed);
    }

    /**
     * The state this workspace is <b>based on</b> — the working copy with its uncommitted edits undone.
     *
     * <p>This is the thing a state digest is a statement about, and comparing anything else was the defect. The
     * working copy is the base <em>plus</em> whatever the user has recorded and not yet committed, so digesting it
     * against the server's digest for the base version reported drift for every client with unsaved work, naming
     * the element they were editing. Uncommitted work is not divergence; it is the entire point of a workspace.
     *
     * <p>Reconstructed rather than stored, using the {@code reverse()} cancellation contract every operation
     * already owes ({@code apply(o)} then {@code apply(o.reverse())} restores the prior state) — the same walk
     * {@link ProjectSpace#revert()} performs, on a copy, so nothing is destroyed by asking.
     *
     * <p><b>Costs a full model copy, and only when there is something to undo.</b> With no pending operations the
     * working copy already <em>is</em> the base state and is returned directly, which is the common case and the
     * one the automatic checks hit. That matters: this method is on the path of a check that runs after every
     * update, and a deep copy per update would be the client-side twin of the server-side resolve this whole
     * line of work removed.
     */
    /**
     * Reports an event to the attached health, if any.
     *
     * <p>One null check rather than nineteen. The alternative — a no-op {@code ClientHealth} installed by default
     * — would have made "nothing attached" indistinguishable from "attached and idle", which is the distinction
     * {@link #withHealth} exists to preserve.
     */
    private void report(java.util.function.Consumer<ClientHealth> event) {
        ClientHealth attached = health;
        if (attached != null) {
            event.accept(attached);
        }
    }

    private Project baseState() {
        List<AbstractOperation> pending = projectSpace.pendingOperations();
        if (pending.isEmpty()) {
            return projectSpace.project();
        }
        Project base = projectSpace.project().copy();
        for (int i = pending.size() - 1; i >= 0; i--) {
            pending.get(i).reverse().apply(base);
        }
        return base;
    }

    private boolean compareAgainst(VersionId at, String expected) {
        String actual = projectSpace.onModelThread(() -> ProjectDigest.of(baseState())); // model work: see ProjectSpace#useModelThread
        if (expected.equals(actual)) {
            report(ClientHealth::driftAgreed);
            return true;
        }
        report(ClientHealth::driftDetected);
        DriftReport report = new DriftReport(projectSpace.projectId(), at, expected, actual,
                differencesAgainstServer(at));
        // Recorded before the policy runs, deliberately. Under LOG the report was previously dropped on the floor;
        // under REFUSE it escapes as an exception and the context goes with it. Either way the incident happened,
        // and an incident that is only kept when a policy happens to want it is not a capture.
        report(h -> h.incidents().recordDrift(report));
        DriftAction action = driftPolicy.onDrift(report);
        switch (action) {
            case LOG:
                return false;
            case REFUSE:
                throw new DriftDetectedException(report);
            case REPAIR:
                repair(at, report);
                return false;
            default:
                throw new IllegalStateException("unknown drift action: " + action);
        }
    }

    /**
     * The server's view of the state, for the element-level report — fetched only once drift is already known.
     *
     * <p>A second round trip, and it buys the difference between a report an operator can act on and one that
     * only says "wrong". It is deliberately not fetched up front: the overwhelmingly common answer is "no drift",
     * and paying for a full state materialisation on every verified update would turn a cheap check into the
     * expensive one option A was rejected for.
     *
     * <p>An endpoint that cannot check out returns no differences rather than failing the check — the digests
     * already disagree, and losing the mismatch because the explanation was unavailable would be the wrong trade.
     */
    private List<String> differencesAgainstServer(VersionId at) {
        try {
            Project theirs = server.checkoutVersion(projectSpace.projectId(), at).project(); // the wait, where it was
            return projectSpace.onModelThread(() -> ProjectDigest.differences(theirs, baseState(), 20));
        } catch (RuntimeException cannotExplain) {
            return List.of("the server's state could not be fetched to explain the difference: "
                    + cannotExplain.getMessage());
        }
    }

    /**
     * Rebuilds the base from the server and replays the pending log over it.
     *
     * <p>In place rather than by swapping the {@code Project} reference, because views, recorders and the edit
     * session hold that reference; handing them a new object would repair the model and leave everything looking
     * at the corrupt one. The pending operations are re-applied afterwards and are <b>not</b> cleared — they are
     * still uncommitted work, and the whole point of this repair over EMFStore's is that it does not cost them.
     */
    private void repair(VersionId at, DriftReport report) {
        Project fresh;
        try {
            fresh = server.checkoutVersion(projectSpace.projectId(), at).project();
        } catch (UnsupportedOperationException cannotRepair) {
            throw new DriftDetectedException(
                    "drift was found and the policy asked for a repair, which this endpoint cannot perform: "
                            + cannotRepair.getMessage(), report);
        }
        report(ClientHealth::driftRepaired); // the only thing that clears DRIFTED — see ClientHealth.driftRepaired
        Project rebuilt = fresh;
        projectSpace.runOnModelThread(() -> { // the checkout above was the wait; only the rewrite hops
            Project live = projectSpace.project();
            for (ModelElementId id : live.elementIds()) {
                live.removeElement(id);
            }
            for (ModelElementId id : rebuilt.elementIds()) {
                live.addElement(rebuilt.element(id));
            }
            for (AbstractOperation pending : projectSpace.pendingOperations()) {
                pending.apply(live);
            }
        });
    }

    /** Pushes local pending operations as a new version (spec §7.1). */
    public CommitResult commit(LogMessage log) {
        return doCommit(log, null);
    }

    /** The state {@code pending} was made on: the local state with it undone, on a copy. */
    private Project before(List<AbstractOperation> pending) {
        Project base = projectSpace.project().copy();
        for (int i = pending.size() - 1; i >= 0; i--) {
            pending.get(i).reverse().apply(base);
        }
        return base;
    }

    private CommitResult doCommit(LogMessage log, String owner) {
        requireBase();
        VersionId mergedFrom = projectSpace.mergedFrom();
        if (!projectSpace.hasSomethingToCommit()) {
            return nothingToCommit();
        }
        if (preCommitValidator != null) {
            // Reject a non-conformant workspace before it is shared (ADR 0013): validate the state that would be
            // committed; keep pending on failure so the edits are not lost.
            // A duplicate key that was there before these edits is not a reason to keep them back: the server does not
            // refuse one either (DuplicateKeys).
            List<Violation> violations = projectSpace.onModelThread(() -> {
                List<AbstractOperation> pending = projectSpace.pendingOperations();
                return DuplicateKeys.refusing(preCommitValidator.validate(projectSpace.project()), preCommitValidator,
                        projectSpace.project(), pending, () -> before(pending));
            });
            if (!violations.isEmpty()) {
                return invalid(violations);
            }
        }
        // A batch that deletes something may leave other references naming what it deleted: a live EMF model's plain
        // remove (EMF's Cut) keeps them, so the item can be pasted back whole. A commit is where they must resolve, as
        // an EMF save is, so any edge left naming an absent element is removed here — from the model, inside model
        // work so a recorder does not echo it, and from the batch, recorded like any edit so the durable log carries
        // it. Without this head held the dangling edge, and two live replicas of that head disagreed about it
        // (design ledger, 2026-12-09). An item pasted back is the other half: what one of its references names may have
        // been deleted while it was cut. Only the edges to what this batch deleted or created, and only where they are: the project
        // says which elements refer to those, from an index on a live model, so the whole model is not walked.
        List<AbstractOperation> batch = projectSpace.pendingOperations();
        if (DanglingEdges.createsOrDeletes(batch)) {
            projectSpace.runOnModelThread(() -> {
                for (AbstractOperation scrub : DanglingEdges.scrubForCommit(projectSpace.project(), batch)) {
                    projectSpace.record(scrub);
                }
            });
        }
        // Canonize a COPY for the wire (spec §5.3): collapse inverse-adjacent pairs (an edit then its undo)
        // and merge sequential sets, so the committed version carries clean history. The stored pending and
        // its durable log are left exactly as recorded until the commit confirms — clearPending() below clears
        // both together, only on success. Rewriting the durable log here (an in-place canonizePending) would
        // truncate-then-refill it, opening a window where a crash loses uncommitted offline work; keeping it
        // faithful is what preserves offline-reconcile durability.
        // One snapshot, and its size remembered: everything below clears exactly what this commit carried, so an
        // operation recorded while the commit is in flight survives it. The recorder is deliberately left live
        // across a commit to capture such an edit; clearing the whole log afterwards discarded it again.
        List<AbstractOperation> snapshot = projectSpace.pendingOperations();
        int committed = snapshot.size();
        List<AbstractOperation> operations = Canonization.canonize(snapshot);
        if (operations.isEmpty() && mergedFrom == null) { // a merge that brought nothing is recorded all the same
            // The local edits net to nothing — drop them (nothing to lose), but only them.
            projectSpace.clearCommitted(committed);
            return nothingToCommit();
        }
        ChangePackage cp = new ChangePackage(operations, log);
        // A durable idempotency token for this pending batch (spec §14.3), reused across retries — even after a
        // restart — so a commit whose acknowledgement was lost is de-duplicated by the server, not appended
        // twice. Created (write-ahead) before the RPC; cleared only once the commit confirms.
        CommitToken token = projectSpace.currentCommitToken();
        report(ClientHealth::commitAttempted);
        try {
            // commitMergeDeclaring unconditionally: its contract makes a null merge an ordinary commit and a null
            // declaration the plain tokened one, so one call serves every case and there is no branch here to get backwards.
            Version created = server.commitMergeDeclaring(projectSpace.projectId(), branch,
                    projectSpace.baseVersion(), mergedFrom, cp, log, owner, token, declaredMetamodelId);
            // Order matters for crash safety, and it is decided in ProjectSpace.confirmCommitted rather than by
            // these two statements: the two writes go to two files with no atomicity between them, so which
            // half-done state a power loss leaves is a durability question, not a protocol one. See that method
            // for what each order costs -- one comes back behind, the other comes back wrong.
            projectSpace.confirmCommitted(created.id(), committed, operations); // the server applied exactly these
            report(ClientHealth::commitLanded);
            return committed(created.id());
        } catch (CommitRejectedException rejected) {
            // A rejection never recorded the token server-side, so keep pending and the token: after an
            // update/merge the retry reuses the token safely (it commits fresh, or dedups if that ack is lost).
            // The reason travels with the result: a stale base and a held lock are both REJECTED and want
            // opposite responses, and this is the layer where that distinction used to be thrown away.
            report(h -> {
                if (rejected.reason() == CommitRejectedException.Reason.LOCKED) {
                    h.commitRefusedLocked();
                } else if (rejected.reason() != CommitRejectedException.Reason.METAMODEL_SKEW) {
                    // Deliberately not counted as either contention signal. A wrong-vintage build is not a
                    // collision on the head and not a held lock, and folding it into the stale-base counter
                    // would move the one ratio an operator tunes optimistic concurrency against. The server
                    // counts this refusal itself (vellum_commit_metamodel_skew_rejections_total), which is where
                    // it belongs: it is a fact about the fleet's builds, not about this client's luck.
                    h.commitRejectedStaleBase();
                }
            });
            if (rejected.reason() == CommitRejectedException.Reason.METAMODEL_SKEW) {
                // THROWN, not returned, and that is the one place this method does not hand back a result.
                //
                // Every other rejection is something a caller can answer: update and retry, or wait and retry.
                // This one cannot be answered from here at all — the build is wrong for the library — and a
                // *returned* rejection is retried by construction: both push loops treat REJECTED as "update,
                // pause, try again", so a skew spent the whole retry budget and surfaced as
                // SyncNotConvergedException, which names neither the reason nor the remedy. The server orders
                // this check before the lock and head checks precisely so a client is told "do not retry", and
                // returning it here threw that away at the last layer.
                //
                // Rethrowing also keeps the server's message, which carries both metamodel ids and is the whole
                // of what a human diagnosing this has to go on; a CommitResult has nowhere to put it. And it is
                // structural: no loop anywhere, including one an embedder writes, can spin on it.
                throw rejected;
            }
            return rejected(rejected.reason());
        }
    }

    /**
     * Keeps the lease alive for as long as the critical section runs, and returns the way to stop.
     *
     * <p>The renewed token keeps the <b>same token id</b> — both stores extend the expiry in place rather than
     * minting a new tenure — so the caller's original token stays valid for the release at the end, and nothing
     * has to be threaded back out of the timer.
     *
     * <p>A failed renewal is deliberately swallowed here. There is nothing useful to do about it from a timer: the
     * merge in flight cannot be safely interrupted, and the loss will be reported precisely where it can be proved,
     * when the commit is refused and {@link #settle} names it. Reacting here would only race that.
     */
    private Runnable keepLease(LockToken token) {
        if (renewLeaseEvery.isZero() || renewLeaseEvery.isNegative()) {
            return () -> { };
        }
        long everyMillis = renewLeaseEvery.toMillis();
        ScheduledFuture<?> beat = LEASE_KEEPER.scheduleAtFixedRate(() -> {
            try {
                server.renewLock(projectSpace.projectId(), token);
            } catch (RuntimeException lostOrUnreachable) {
                // See above: the refused commit is where this becomes actionable, and provable.
            }
        }, everyMillis, everyMillis, TimeUnit.MILLISECONDS);
        return () -> beat.cancel(false);
    }

    /**
     * Turns the locked commit's own result into the sync's, and names a refusal that could only be a lost lease.
     *
     * <h2>The bug this replaced</h2>
     * {@code sync} used to call {@code doCommit} and <b>discard what it returned</b>, then report
     * {@code SYNCED} unconditionally. That reads as safe — holding the lock and having just updated, the commit
     * "cannot" be refused — and it is exactly the reasoning the lease breaks. When a slow sync outlived its lease
     * the server refused the commit, {@code doCommit} caught the refusal and returned {@code REJECTED}, and this
     * method threw the answer away and told the caller {@code SYNCED} with the head unmoved and the work still
     * pending. A caller checking {@code isCommitted()} was told its work had landed when nothing had.
     *
     * <h2>Why a LOCKED refusal here is provably a lost lease</h2>
     * A {@code LOCKED} refusal generally cannot say whether a caller collided with a peer or lost its own lease.
     * Inside this block it can: the caller holds the lock, and the server's {@code heldByOther} check is false for
     * the owner, so being told the project is locked proves this client's lease expired and someone reclaimed it.
     * No clocks are compared — the lease is an absolute server-side stamp and the client's clock need not agree
     * with it, so the elapsed time reported is measured monotonically here and is only ever evidence, never the
     * test.
     *
     * <p>Every other refusal is passed to {@link CommitResult#orThrow()}, which names its own reason. A stale base
     * is the notable one: under a held lock it means someone committed while nobody held it — legal, since a lock
     * is honoured while held but never required — and that is the caller's to resolve with an update.
     */
    private SyncResult settle(CommitResult result, long heldFrom, SyncResult onCommitted) {
        if (result.isCommitted() || result.status() == CommitResult.Status.NOTHING_TO_COMMIT) {
            return onCommitted;
        }
        if (result.rejectionReason() == CommitRejectedException.Reason.LOCKED) {
            throw new SyncLeaseExpiredException(projectSpace.projectId(),
                    java.time.Duration.ofNanos(System.nanoTime() - heldFrom),
                    CommitRejectedException.locked(projectSpace.projectId()));
        }
        result.orThrow(); // stale base, an unreported reason, or a failed conformance gate — each names itself
        throw new IllegalStateException("unreachable: orThrow must throw for a non-committed result");
    }

    /** Pulls remote change packages and integrates them (spec §7.2). */
    public UpdateResult update() {
        return applyUpdate(fetchUpdate(), ProgressSink.NONE);
    }


    /**
     * The network half of {@link #update()}: ask what has happened since our base. <b>Mutates nothing.</b>
     *
     * <h2>Why the two halves are separable at all</h2>
     * {@code update()} is one call that does a round trip and then rewrites the model, and a caller that wants
     * the wait off its UI thread cannot have that — the rewrite has to be serialized with editing, and in a
     * GUI host that means the writer loop. Split, the wait goes to a worker and only the rewrite hops back,
     * which is the difference between a workbench that paints while it waits and one that does not.
     *
     * <p>It is also the only way {@code update} can report a denominator: the number of incoming operations is
     * not knowable until this returns, so a single call can offer a bar over a total it does not yet have or no
     * bar at all. See {@code docs/design/client-progress-and-cancellation.md}.
     */
    public PendingUpdate fetchUpdate() {
        requireBase();
        VersionId base = projectSpace.baseVersion();
        return new PendingUpdate(server.update(projectSpace.projectId(), branch, base), base);
    }

    /**
     * The local half: integrate a span {@link #fetchUpdate} returned. <b>Mutates the model</b>, so a GUI host
     * runs this on its writer loop.
     *
     * @throws StaleUpdateException if the workspace's base has moved since the span was fetched, which makes
     *         the span an answer to a question about a state this workspace is no longer in
     */
    public UpdateResult applyUpdate(PendingUpdate fetched, ProgressSink progress) {
        Objects.requireNonNull(fetched, "fetched");
        requireBase();
        VersionId base = projectSpace.baseVersion();
        if (!base.equals(fetched.base())) {
            // Refused rather than integrated: the operations were diffed against fetched.base() and would land on
            // a state nothing compared them to. Cheap to detect, silent and divergent to ignore.
            throw new StaleUpdateException("the workspace moved from " + fetched.base().value() + " to "
                    + base.value() + " between fetching this update and applying it; fetch again");
        }
        ProgressSink sink = ProgressSink.guarded(progress);
        UpdateSpan span = fetched.span();
        VersionId head = span.head();
        if (head.equals(base)) {
            // Nothing to apply, and still worth checking — when the server handed a digest over for free. The
            // idle client was the blind spot: it applied no span, so it ran no check, and it is the replica whose
            // local state has had the longest to diverge with nothing overwriting it. Costs one comparison
            // against a value that arrived in an answer already being waited for.
            verifyIfFree(head, span.headDigest());
            verifyHistory(span, base, false); // nothing applied; the chain is compared, not advanced
            report(ClientHealth::updateUpToDate);
            return upToDate(base);
        }
        List<AbstractOperation> raw = span.operations();
        List<AbstractOperation> pending = canonizedPending();
        if (!pending.isEmpty() && conflictDetection.hasConflict(Canonization.canonize(raw), pending)) {
            return unapplied(base, raw, head); // hard conflicts → interactive merge (Phase 5)
        }
        if (!pending.isEmpty()) {
            return integrateUnderPending(raw, pending, base, span);
        }
        applyRaw(raw, sink);
        report(h -> h.updateApplied(raw.size()));
        projectSpace.setBaseVersion(head, raw); // the span that just took the base to head
        // Option C, opportunistically: the span carries the head's digest when option B stored one, so the common
        // case verifies with no extra call. This used to be an unconditional `verifyNoDrift()`, which asked the
        // server for a digest it mostly had to COMPUTE — resolving the whole model on any head that is not a
        // snapshot, on every update, of every client with detection switched on. The check nobody sees firing is
        // the one that must not be the expensive one; `verifyNoDrift()` remains public for callers who want it.
        verifyAfterUpdate(head, span.headDigest());
        verifyHistory(span, base, true);
        return updated(head);
    }

    /**
     * Integrates an update the gate let through while edits are pending: by merging it, never by applying it raw.
     *
     * <h2>Why not raw, when the gate says nothing conflicts</h2>
     * Raw, the replica becomes base + pending + incoming, while the server, once the pending edits commit, holds base
     * + incoming + pending, with the pending edits replayed by the indices they recorded against the old base. The two
     * are the same state only if every pending operation commutes with every incoming one, and "does not conflict" is
     * a weaker claim than "commutes". Two inserts into one ordered collection at different entries do not conflict,
     * which is right, and do not commute, because each moves the other's index. The shared-model work's F1 found it on
     * its first seed: a fine-grained gate, an update applied under pending edits, and a replica whose feature-map
     * entries and map keys stood in a different order from the server's. With {@code AlwaysConflictDetection}, the
     * default gate, this method was never reached with edits pending, which is why nothing saw it before.
     *
     * <p>The merge is the operation that handles exactly this: it applies the incoming span and re-records the pending
     * edits against it, so what will be committed is what the replica holds. The gate and the merger share one
     * detector when the gate is fine-grained (the unified-wiring constructor), so a merge of an update the gate let
     * through finds no conflict to ask about. Should it find one, it aborts, the workspace is left as it was, and the
     * caller is told {@code CONFLICT}, exactly as if the gate had said so. Otherwise the result is {@code UPDATED}, as
     * for any update the gate let through: what was resolved is nothing, and the status says what happened, not how.
     */
    private UpdateResult integrateUnderPending(List<AbstractOperation> raw, List<AbstractOperation> pending,
                                               VersionId base, UpdateSpan span) {
        VersionId head = span.head();
        MergeResult result = projectSpace.onModelThread(() -> {
            applyListener.accept(raw); // the merger applies this span itself, so applyRaw does not see it
            return mergeInto(pending, Canonization.canonize(raw), raw, new AbortOnHardConflictPolicy());
        });
        if (result.isAborted()) {
            return unapplied(base, raw, head); // the merger graded a conflict the gate did not: nothing was touched
        }
        report(h -> h.updateApplied(raw.size()));
        rebaseOnto(head, result, raw);
        verifyAfterUpdate(head, span.headDigest()); // declines while edits are pending, as after any rebase
        verifyHistory(span, base, true);
        // UPDATED, not MERGED: no conflict was decided, the merge is only how a non-conflicting update is integrated
        // under pending edits correctly. MERGED says a policy resolved something, and callers read it that way.
        return updated(head);
    }

    /**
     * Applies the server's change packages <b>as recorded</b>, not a canonized rewrite of them. The span is the
     * exact operation sequence the server applied to advance {@code base → head}; replayed on a replica that is at
     * {@code base} (the same state), it reproduces {@code head} by construction. Canonizing it first is <b>not</b>
     * safe: a rebased commit can carry an index-bearing op (an ordered-reference remove) whose recorded index no
     * longer matches the state it lands on, so it applies via the value fallback — and then {@code canonize}'s
     * reverse-cancellation, which assumes each op applied exactly as recorded, can annihilate a
     * {@code remove@i}/{@code add@i} pair that was <em>not</em> a no-op, silently dropping a change and diverging
     * the replica (the ordered-list convergence defect the torture harness surfaced). The canonized span is still
     * fine for the conservative conflict <em>detection</em> above, which may only shed false conflicts.
     */
    /**
     * Applies a span with nobody watching — the merge overload's path, which has no sink to report to because no
     * caller of {@code update(policy)} has one yet. Named rather than defaulted so that the day one does, the
     * place to thread it through is this line and not a search.
     */
    private void applyRaw(List<AbstractOperation> raw) {
        applyRaw(raw, ProgressSink.NONE);
    }

    private void applyRaw(List<AbstractOperation> raw, ProgressSink sink) {
        // Model work, all of it, on the model's thread (ProjectSpace#useModelThread). The listener too: it brackets
        // a recorder, which belongs to the same thread as the model it records.
        projectSpace.runOnModelThread(() -> applyRawHere(raw, sink));
    }

    private void applyRawHere(List<AbstractOperation> raw, ProgressSink sink) {
        applyListener.accept(raw);
        // The one place in this client where a denominator is both real and reached a step at a time: the span's
        // size is known before the loop and each operation is an observable unit. A commit knows its count too and
        // is not like this — it is one round trip, so a bar over it would sit at zero and then jump.
        sink.begin("Applying incoming changes", raw.size());
        try {
            for (AbstractOperation op : raw) {
                op.apply(projectSpace.project());
                sink.worked(1);
            }
        } finally {
            sink.done();
        }
    }

    /**
     * Registers the listener told each span before it is applied ({@link #applyListener}); null restores the no-op.
     * One listener, replaced on each call — the caller that owns the recorder's bracket is the one that wants it.
     */
    public SynchronizationController onApplying(Consumer<List<AbstractOperation>> listener) {
        this.applyListener = listener == null ? ops -> { } : listener;
        return this;
    }

    /**
     * A read-only preview of {@link #update()} (spec §7.2): the incoming operations it would apply, without
     * touching the workspace. Computed the same way as the apply — {@code canonize(getChanges(base, head))} —
     * so preview and apply share one source of truth; if head advanced by the time {@code update()} runs, the
     * apply integrates the current span instead (or reports a conflict). Returns an up-to-date preview when the
     * local base already matches head.
     */
    public UpdatePreview previewUpdate() {
        requireBase();
        String projectId = projectSpace.projectId();
        VersionId base = projectSpace.baseVersion();
        UpdateSpan span = server.update(projectId, branch, base);
        if (span.head().equals(base)) {
            return new UpdatePreview(base, base, List.of());
        }
        // Canonized for the same reason detection and merge canonize (spec §5.3): it collapses redundancy that
        // straddles the pulled versions and can only shed spurious differences, never mask a real one. It is a
        // view, not the apply — update() replays the raw span, because canonizing across a rebased index-bearing
        // operation is not semantics-preserving. Canonized from the span in hand rather than re-fetched: a preview
        // that fetched again would put the round trip back and could preview a different span than it named.
        return new UpdatePreview(base, span.head(), Canonization.canonize(span.operations()));
    }

    /**
     * The conflicts {@link #update(HeadlessMergePolicy)} or {@link #resolve(HeadlessMergePolicy)} would put to a merge
     * policy against the current server head, and the project as that head holds it, without touching the workspace,
     * the pending log or the base.
     *
     * <p>The decisions come from the same merge an update runs, under a policy that aborts at the first one, so they
     * are grouped exactly as that merge would group them; the merge itself runs on an overlay that is then dropped, so
     * not even a conflict-free merge reaches the working copy. The other side's state is a second overlay: the pending
     * operations reversed out, last first, then the raw span applied, which reproduces head by construction (the same
     * rewind-and-replay a merge's second phase does). Nothing is remembered: unlike an aborted update, the span is not
     * kept for {@link #committedSettings()}, because nothing was refused.
     *
     * <p>Runs the reading part on the model thread, as a merge does. A host that wants to show a person what Update
     * would conflict over, and let them choose before anything changes, calls this first and then
     * {@link #resolve(HeadlessMergePolicy)} with a policy built from their choices.
     */
    public ConflictPreview previewConflicts() {
        requireBase();
        String projectId = projectSpace.projectId();
        VersionId base = projectSpace.baseVersion();
        UpdateSpan span = server.update(projectId, branch, base);
        List<AbstractOperation> pending = canonizedPending();
        List<AbstractOperation> raw = span.operations();
        List<AbstractOperation> incoming = Canonization.canonize(raw);
        List<AbstractOperation> rawPending = List.copyOf(projectSpace.pendingOperations());
        return projectSpace.onModelThread(() -> {
            Project project = projectSpace.project();
            MergeResult trial = merger.merge(new OverlayProject(project), pending, incoming, raw,
                    new AbortOnHardConflictPolicy(), null, null);
            OverlayProject theirs = new OverlayProject(project);
            for (int i = rawPending.size() - 1; i >= 0; i--) {
                rawPending.get(i).reverse().apply(theirs);
            }
            for (AbstractOperation op : raw) {
                op.apply(theirs);
            }
            return new ConflictPreview(base, span.head(), trial.isAborted() ? trial.decisions() : List.of(), theirs);
        });
    }

    /**
     * The local pending operations, canonized (spec §5.3) — the local counterpart of the incoming span.
     * Comparing canonized local changes against canonized incoming removes spurious conflicts from <b>both</b>
     * sides: a purely local edit-then-undo (net-nothing pending) no longer appears to touch a feature the
     * incoming span also touched. This is a non-mutating view — the stored pending stays exactly as recorded
     * and is canonized for real at commit — so the durable log is not rewritten here, and an empty result
     * simply means the local changes net to nothing.
     */
    /**
     * The pending batch, canonized — and, when it canonizes to nothing, the batch itself dropped, as a commit drops it.
     *
     * <p>A batch that nets to nothing on the state it was recorded against need not net to nothing on another: two
     * moves of one entry, 1→0 then 0→1, cancel where they were made and move it once an update has put another entry
     * before it. The update paths below decide from this canonized view, so they saw nothing pending and fast-forwarded,
     * leaving the raw pair behind; replayed on a reopen it moved the entry, and at commit canonization dropped it, so
     * the replica and head disagreed either way (design ledger, 2026-12-09). Dropped here, before the update, it is
     * what it was where it was recorded: nothing.
     */
    private List<AbstractOperation> canonizedPending() {
        List<AbstractOperation> raw = projectSpace.pendingOperations();
        List<AbstractOperation> canonized = Canonization.canonize(raw);
        if (canonized.isEmpty() && !raw.isEmpty()) {
            projectSpace.clearCommitted(raw.size());
        }
        return canonized;
    }

    /**
     * Update that resolves hard conflicts through an operation-based merge (spec §9)
     * using the given {@link HeadlessMergePolicy}, instead of merely reporting the
     * conflict. Returns {@code MERGED} on success, {@code CONFLICT} if the policy aborts
     * (workspace untouched), or the plain update outcome when there is nothing to merge.
     */
    public UpdateResult update(HeadlessMergePolicy policy) {
        requireBase();
        String projectId = projectSpace.projectId();
        VersionId base = projectSpace.baseVersion();
        UpdateSpan span = server.update(projectId, branch, base);
        VersionId head = span.head();
        if (head.equals(base)) {
            verifyIfFree(head, span.headDigest()); // free only, exactly as the plain update's idle path
            verifyHistory(span, base, false);
            return upToDate(base);
        }
        List<AbstractOperation> raw = span.operations();
        List<AbstractOperation> pending = canonizedPending();
        if (pending.isEmpty()) { // no real local change (possibly an edit-then-undo that nets to nothing)
            applyRaw(raw);
            report(h -> h.updateApplied(raw.size()));
            projectSpace.setBaseVersion(head, raw); // the span that just took the base to head
            // The clean case: nothing local to merge, so this is the plain update, and it is checked like one.
            // It was not before — a client that happened to route through the merge overload got no drift check
            // at all, on the same code path it would have been checked on had it called update(). Which overload
            // a caller picks is a statement about conflict handling, not about whether its replica is verified.
            verifyAfterUpdate(head, span.headDigest());
            verifyHistory(span, base, true);
            return updated(head);
        }
        // The merge is the model work of this call, and the round trip above was its wait: only the merge hops to
        // the model's thread (ProjectSpace#useModelThread). An interactive policy's prompt is answered there too.
        MergeResult result = projectSpace.onModelThread(() -> {
            applyListener.accept(raw); // the merger applies this span itself, so applyRaw does not see it
            return mergeInto(pending, Canonization.canonize(raw), raw, policy);
        });
        if (result.isAborted()) {
            return unapplied(base, raw, head); // workspace left untouched
        }
        // replacePending() here, not clearCommitted(): this is a rebase, replacing the pending log with its merged
        // re-expression rather than confirming a batch. The window that makes the difference on the commit path —
        // an operation recorded between the snapshot and the clear — is not reachable here, because every caller
        // that has a live recorder runs this whole call with it suspended (RecorderManagedController brackets
        // update and resolve), so such an operation is dropped before it can reach the pending list at all.
        //
        // That is a property of the bracketing, not of this code. Narrowing the bracket to the applying phase —
        // which is a reasonable thing to want, and was tried — makes the recorder live across the merge and this
        // swap starts losing edits. Whoever does that must scope these two the way doCommit is scoped.
        rebaseOnto(head, result, raw);
        // After a rebase the working copy is head plus the merged re-expression of the local edits, so it is
        // *supposed* to differ from head — comparing it against the server's digest would report drift on a
        // successful merge, every time. Nothing special is needed to avoid that: the rebase leaves those merged
        // operations pending, and the check declines while edits are pending for exactly this reason. Calling it
        // here is therefore safe and not pointless — a merge whose result nets to nothing leaves no pending
        // operations, and that case is an ordinary clean update that deserves the same check as any other.
        verifyAfterUpdate(head, span.headDigest());
        verifyHistory(span, base, true); // the merger applied the raw span, so the chain advances by it
        return merged(head);
    }

    /**
     * Resolves the current divergence against the server head through an operation-based merge
     * (offline-client spec §8.6), returning the raw {@link MergeResult} for callers that need the decision record
     * (not just the update outcome {@link #update(HeadlessMergePolicy)} exposes). On {@code MERGED},
     * the workspace is rebased onto head: pending is replaced with the merged operations and the base
     * is advanced. On {@code ABORTED}, nothing is touched. When the local base already matches head
     * there is nothing to merge — the pending list is returned unchanged as a trivially-merged result.
     */
    public MergeResult resolve(HeadlessMergePolicy policy) {
        requireBase();
        String projectId = projectSpace.projectId();
        VersionId base = projectSpace.baseVersion();
        UpdateSpan span = server.update(projectId, branch, base);
        VersionId head = span.head();
        boolean upToDate = head.equals(base);
        List<AbstractOperation> pending = canonizedPending();
        // Merge against the incoming span (empty when already at head, so the merge is trivially clean). Detection
        // sees the canonized view; Phase 2 applies the raw span verbatim so the rerecord reproduces head.
        List<AbstractOperation> raw = span.operations();
        List<AbstractOperation> incoming = Canonization.canonize(raw);
        MergeResult result = projectSpace.onModelThread(() -> { // as in update(policy): only the merge hops
            applyListener.accept(raw); // as above: applied inside the merger, not through applyRaw
            return mergeInto(pending, incoming, raw, policy);
        });
        if (result.isAborted() && !upToDate) {
            unapplied(base, raw, head); // the span was fetched and not applied: see committedSettings()
        }
        // Rebase only when there was something to reconcile; ABORTED leaves the workspace untouched.
        if (result.isMerged() && !upToDate) {
            // A rebase, not a confirmed batch — see the note on the same pattern in update(policy) above.
            rebaseOnto(head, result, raw);
        }
        // Checked like the update overloads, and for the same reason: whether a replica is verified should not
        // depend on which method reconciled it. Three of this method's outcomes decline on their own and only one
        // compares, which is correct rather than disappointing:
        //   aborted        — the workspace stays on its old base, so the head digest describes a version it is not
        //                    at, and `verifyIfFree` declines on that mismatch. Comparing would report drift on a
        //                    replica whose only sin is being behind.
        //   merged, rebased — the merged edits are left pending, and the check declines while edits are pending,
        //                    because a rebased workspace is head PLUS those edits and is meant to differ.
        //   merged, trivial — nothing to reconcile and nothing pending: an ordinary clean state, and the one that
        //                    gets compared.
        verifyAfterUpdate(head, span.headDigest());
        // Applied only when the merge landed; an abort replayed nothing, so the chain must not advance.
        verifyHistory(span, base, result.isMerged() && !upToDate);
        return result;
    }

    /**
     * Lands a merge on the workspace: install the merged batch and advance the base to {@code head}, as one step.
     *
     * <h2>Why one step</h2>
     * A rebase re-expresses the pending batch against head, so the batch and the base version stop being independent.
     * Two windows used to open here, and both were measured before they were closed:
     * <ul>
     *   <li><b>The batch swap.</b> It was {@code clearPending()} followed by a {@code record} per merged operation,
     *       and a power loss in that gap recovered a client with <b>none</b> of its offline work —
     *       {@code PowerLossDuringRebaseTest}, and unrecoverable, because a pending batch is uncommitted by definition
     *       and no server has a copy.</li>
     *   <li><b>The pairing of batch and base.</b> With the swap made atomic, the batch and the header were still two
     *       durable writes, and the torture harness's power-cut axis landed between them: the log held the batch
     *       re-recorded against head while the header named the base from before the merge, the client merged a
     *       second time, and the accepted history no longer inverted to base (harness finding&nbsp;#5 in
     *       {@code docs/design/offline-torture-test-harness.md}). Reversing the two writes was measured to be worse.</li>
     * </ul>
     *
     * <p>Both are closed by {@link ProjectSpace#rebaseTo}, which hands the batch and the base to
     * {@link PendingLog#rebase} together, and by {@link FilePendingLog}, the desktop store, which implements that as
     * one atomic move of a file carrying the base version inside it. The adversarial power-cut soak went from seven
     * failures in thirty seeds to none, and {@code RebasePairsBatchWithBaseTest} pins the store's half.
     *
     * <h2>Where it is still open: a log that inherits the default</h2>
     * This method is only as atomic as the space's log. {@link PendingLog#rebase}'s default is the two writes in the
     * less bad order, kept honest rather than made to look safe, and a store with no indivisible replace inherits it.
     * Every store this project ships now overrides it. The browser's was the last: its OPFS store gained an atomic
     * {@code replace} on 2026-12-08, and both its Java bridge and the TypeScript {@code WorkspaceHost} — which is what
     * the browser actually runs, since it rebases through its own session rather than this method — now make that one
     * call. An adopter's own {@link PendingLog} still inherits the window unless it overrides this.
     *
     * <p>This javadoc said "a known open defect" for some time after the desktop fix landed, which an adopter reading
     * the source would have taken at its word. The defect is closed where the store can make it one write, and open
     * where it cannot.
     */
    /**
     * The merge, on the model's thread. The {@link Merger} runs it on a neutral overlay of the working copy and writes
     * only a finished merge into it, so an aborted or failed merge leaves the user's model exactly as it was (design
     * note {@code metamodel-aware-merging.md}, step 2). Every merge here, and any other caller's, takes that path:
     * the in-place merge, and the switch that selected it, were removed once the overlay had been the default.
     */
    private MergeResult mergeInto(List<AbstractOperation> pending, List<AbstractOperation> incoming,
                                  List<AbstractOperation> raw, HeadlessMergePolicy policy) {
        MergeResult result = merger.merge(projectSpace.project(), pending, incoming, raw, policy, null, null);
        if (!result.isAborted()) {
            // Said outright, not left to be inferred from the model being written: a merge that keeps one's own side
            // of a conflict can leave a live model exactly as it was, and an undo history must still be dropped.
            projectSpace.announceBaseMoved();
        }
        return result;
    }

    /** The branch this controller commits to and updates from. */
    public String branch() {
        return branch;
    }

    /**
     * Merges another branch into the working copy and commits nothing: what the merge brings in joins the pending
     * operations, to be looked at, edited, reverted or committed like any other, and the commit that sends them records
     * the merge (design note {@code branching-and-tagging.md}, §3). The base stays where it is, so this needs no update
     * first: a commit refused because the branch moved on is updated and sent again as usual.
     *
     * <p>A conflict is between what each branch did since they last met, uncommitted edits included. Local is this branch
     * and incoming the other, for {@code policy} as in the result. An aborted merge changes nothing.
     *
     * @throws IllegalStateException when a merge of a third branch waits to be committed (a version records only one),
     *                               when a commit was sent and not confirmed, or when the working copy was edited after
     *                               {@code other} was fetched
     */
    public MergeResult mergeBranch(BranchChanges other, HeadlessMergePolicy policy) {
        requireBase();
        return projectSpace.onModelThread(() -> {
            MergeResult result = trial(other, policy);
            if (result.isMerged()) {
                List<AbstractOperation> brought = result.mergedPending();
                // Written to the live model as what differs, as every merge is, so it sees no intermediate state.
                OverlayProject merged = new OverlayProject(projectSpace.project());
                for (AbstractOperation op : brought) {
                    op.apply(merged);
                }
                projectSpace.addMerge(brought, other.head()); // first: it refuses what it cannot keep
                applyListener.accept(brought);
                OverlayDiff.apply(merged);
                projectSpace.announceBaseMoved(); // an undo recorded before the merge no longer fits the model
            }
            return result;
        });
    }

    /** What {@link #mergeBranch} would ask about, and the other branch as it is, without changing anything. */
    public ConflictPreview previewBranchMerge(BranchChanges other) {
        requireBase();
        return projectSpace.onModelThread(() -> {
            MergeResult trial = trial(other, new AbortOnHardConflictPolicy());
            return new ConflictPreview(projectSpace.baseVersion(), other.head(),
                    trial.isAborted() ? trial.decisions() : List.of(), other.state());
        });
    }

    private MergeResult trial(BranchChanges other, HeadlessMergePolicy policy) {
        if (!other.isFor(projectSpace)) {
            throw new IllegalStateException(projectSpace.projectId() + " was changed while the other branch was fetched");
        }
        Project live = projectSpace.project();
        return BranchMerge.merge(merger.withContainment(live::containsThrough).withKeys(live.keyFacts())
                        .withStructure(structure == StructureFacts.NONE ? live.structureFacts() : structure), other.state(),
                other.theirs(), other.ours(), policy);
    }

    private void rebaseOnto(VersionId head, MergeResult result, List<AbstractOperation> incoming) {
        // The merge applied the raw span to the rewound base, so that span is what took the base to head.
        projectSpace.rebaseTo(head, result.mergedPending(), incoming);
    }

    /**
     * The project's conflict settings as committed at the newest head this controller has seen — never including
     * the local pending edits (design note {@code docs/design/reserved-settings-model.md}, "The merge rule for the
     * settings themselves").
     *
     * <p>"The newest head seen" is the point of this method. After an update comes back {@code CONFLICT}, the
     * workspace is still on its old base, but the head it failed to reach is the one a policy will be asked to merge
     * in — so a host choosing which policy to apply ({@code ConflictPolicyManager}) must read that head's settings,
     * not the base's. The span fetched and not applied is kept for exactly this, and forgotten once the base moves.
     * Otherwise this is the base's settings: the working copy with its pending edits reversed out.
     *
     * <p>Runs on the model thread, because it reads the working copy. Cheap unless either side touches the
     * settings; see {@link ProjectSettings#atIncomingHead}.
     */
    public Optional<ProjectSettings> committedSettings() {
        return projectSpace.onModelThread(() -> {
            UnappliedSpan seen = unapplied;
            List<AbstractOperation> incoming = seen != null && seen.base().equals(projectSpace.baseVersion())
                    ? seen.operations() : List.of();
            return ProjectSettings.atIncomingHead(projectSpace.project(), projectSpace.pendingOperations(), incoming);
        });
    }

    /** An incoming span this controller fetched against {@code base} and did not apply. */
    private record UnappliedSpan(VersionId base, List<AbstractOperation> operations) {
    }

    /** The span fetched and not applied, kept for {@link #committedSettings()}; null when there is none. */
    private volatile UnappliedSpan unapplied;

    /** Remembers a span that was fetched and not applied, and reports the conflict that stopped it. */
    private UpdateResult unapplied(VersionId base, List<AbstractOperation> raw, VersionId head) {
        unapplied = new UnappliedSpan(base, raw);
        return conflict(head);
    }

    /** Locked update + commit in one step (spec §7.3), aborting on any hard conflict (no merge policy). */
    public SyncResult sync(LogMessage log) {
        LockToken token = server.acquireLock(projectSpace.projectId(), clientId);
        long heldFrom = System.nanoTime();
        Runnable stopKeeping = keepLease(token);
        try {
            UpdateResult update = update();
            if (update.isConflict()) {
                return syncConflict(update.version());
            }
            return settle(doCommit(log, clientId), heldFrom, synced(projectSpace.baseVersion()));
        } finally {
            stopKeeping.run();
            server.releaseLock(projectSpace.projectId(), token);
        }
    }

    /**
     * Locked update-then-commit under a merge {@code policy} (spec §7.3). The lock is held across the whole
     * read-latest, merge, and commit, so — unlike optimistic {@code push}, which retries against a moving head — no
     * other writer can interleave, and the server rejects any competing commit while the lock is held. A
     * non-aborting policy (e.g. {@link com.humanfactor.emf.repository.merge.PreferLocalPolicy}) integrates a stale
     * writer's divergence and commits it in one call, returning {@link SyncResult.Status#MERGED}; a clean
     * fast-forward returns {@link SyncResult.Status#SYNCED}; a policy that aborts leaves the workspace untouched and
     * returns {@link SyncResult.Status#CONFLICT} (the lock released).
     *
     * <p>An {@link InteractiveMergePolicy} is rejected: prompting the user would hold the fleet-wide lock across
     * human-paced decisions (risking lock-lease expiry and blocking every other writer). Resolve interactively with
     * {@code update}/{@code resolve} first, then {@code sync} to commit atomically.
     */
    public SyncResult sync(LogMessage log, HeadlessMergePolicy policy) {
        if (policy instanceof InteractiveMergePolicy) {
            throw new IllegalArgumentException(
                    "sync cannot use an InteractiveMergePolicy — it would hold the sync lock across user prompts; "
                            + "resolve interactively via update/resolve, then sync to commit");
        }
        LockToken token = server.acquireLock(projectSpace.projectId(), clientId);
        long heldFrom = System.nanoTime();
        Runnable stopKeeping = keepLease(token);
        try {
            UpdateResult update = update(policy);
            if (update.isConflict()) {
                return syncConflict(update.version());
            }
            return settle(doCommit(log, clientId), heldFrom,
                    update.status() == UpdateResult.Status.MERGED
                            ? SyncResult.merged(projectSpace.baseVersion())
                            : synced(projectSpace.baseVersion()));
        } finally {
            stopKeeping.run();
            server.releaseLock(projectSpace.projectId(), token);
        }
    }

    public ProjectSpace projectSpace() {
        return projectSpace;
    }

    public String clientId() {
        return clientId;
    }

    private void requireBase() {
        if (projectSpace.baseVersion() == null) {
            throw new IllegalStateException("project space has no base version (share/checkout first)");
        }
    }

    // Small typed constructors kept local to avoid leaking the factory methods.
    private CommitResult committed(VersionId v) {
        return new CommitResult(CommitResult.Status.COMMITTED, v);
    }

    private CommitResult rejected(CommitRejectedException.Reason reason) {
        return new CommitResult(CommitResult.Status.REJECTED, null, java.util.List.of(), reason);
    }

    private CommitResult nothingToCommit() {
        return new CommitResult(CommitResult.Status.NOTHING_TO_COMMIT, projectSpace.baseVersion());
    }

    private CommitResult invalid(List<Violation> violations) {
        return new CommitResult(CommitResult.Status.INVALID, null, violations);
    }

    private UpdateResult upToDate(VersionId at) {
        return new UpdateResult(UpdateResult.Status.UP_TO_DATE, at);
    }

    private UpdateResult updated(VersionId to) {
        return new UpdateResult(UpdateResult.Status.UPDATED, to);
    }

    private UpdateResult merged(VersionId to) {
        return new UpdateResult(UpdateResult.Status.MERGED, to);
    }

    private UpdateResult conflict(VersionId head) {
        return new UpdateResult(UpdateResult.Status.CONFLICT, head);
    }

    private SyncResult synced(VersionId at) {
        return new SyncResult(SyncResult.Status.SYNCED, at);
    }

    private SyncResult syncConflict(VersionId head) {
        return new SyncResult(SyncResult.Status.CONFLICT, head);
    }
}
