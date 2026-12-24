package com.humanfactor.emf.repository.clientkit.sync;

import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.client.SyncResults.CommitResult;
import com.humanfactor.emf.repository.client.SyncResults.SyncResult;
import com.humanfactor.emf.repository.client.SyncResults.UpdateResult;
import com.humanfactor.emf.repository.client.PendingUpdate;
import com.humanfactor.emf.repository.client.SynchronizationController;
import com.humanfactor.emf.repository.client.progress.ProgressSink;
import com.humanfactor.emf.repository.client.workspace.ConflictInbox;
import com.humanfactor.emf.repository.client.workspace.ConflictSurface;
import com.humanfactor.emf.repository.conflict.ConflictDetector;
import com.humanfactor.emf.repository.conflict.FeatureConflictPolicy;
import com.humanfactor.emf.repository.model.ContainmentPolicy;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.merge.HeadlessMergePolicy;
import com.humanfactor.emf.repository.merge.InteractiveMergePolicy;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.Canonization;
import com.humanfactor.emf.repository.api.RepositoryEndpoint;
import com.humanfactor.emf.repository.conflict.ReservationContributor;
import com.humanfactor.emf.repository.transport.VersionSummary;
import com.humanfactor.emf.repository.transport.http.client.RepositoryHttpClient;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Production {@link SyncGateway} over a {@link ProjectSpace} and a {@link SynchronizationController} (drill-down
 * {@code vellum-rcp-commit-update-dialogs.md} §3, §4). Commit/update run through the controller; the preview uses
 * the controller's {@code previewUpdate()} (the M5 client convenience) and fills the workbench-facing
 * {@link UpdatePreview}'s version count from history topology. Default branch.
 */
public final class ControllerSyncGateway implements SyncGateway {

    /**
     * Where the gateway reads a project's history topology — the one thing it needs beyond the sync contract.
     *
     * <p>It exists because the class was otherwise transport-agnostic and did not look it. Commit, update and
     * preview all run through a {@link SynchronizationController}, which takes any
     * {@code RepositoryEndpoint}; a single {@code client.history(...)} call was the only reason the constructor
     * named the JSON client, and naming it meant the whole 20-case {@code SyncGatewayContract} could be run
     * against exactly one transport. This narrows the dependency to what is actually used.
     */
    @FunctionalInterface
    public interface HistorySource {
        List<VersionSummary> history(String projectId, String branch);
    }

    private final HistorySource history;
    private final ProjectSpace projectSpace;
    private final SynchronizationController controller;
    private final String projectId;
    private ConflictSurface surface = new ConflictSurface();
    private ReservationContributor[] reservations = {};

    /** Over the JSON client, whose {@code history} supplies the topology. */
    public ControllerSyncGateway(RepositoryHttpClient client, ProjectSpace projectSpace) {
        this(Objects.requireNonNull(client, "client"), projectSpace, client::history);
    }

    /**
     * Over any {@link RepositoryEndpoint} — the binary transports included — with history supplied separately,
     * since {@code RepositoryEndpoint} is the sync contract and carries no listing call.
     */
    public ControllerSyncGateway(RepositoryEndpoint endpoint, ProjectSpace projectSpace, HistorySource history) {
        this.history = Objects.requireNonNull(history, "history");
        this.projectSpace = Objects.requireNonNull(projectSpace, "projectSpace");
        this.controller = controllerFor(Objects.requireNonNull(endpoint, "endpoint"), projectSpace);
        this.projectId = projectSpace.projectId();
    }

    /**
     * The controller this gateway syncs through, and the update gate it uses.
     *
     * <p>{@code AlwaysConflictDetection} by default: any incoming change against any pending one is a conflict, so an
     * update never lands under a user's edits but always through a merge the user sees. For a space whose editors
     * show its project itself ({@link ProjectSpace#showsLive}), the fine-grained gate instead, with the merger on one
     * reservation-backed detector through the unified-wiring constructor so the two agree: an update that touches
     * nothing pending is integrated under the pending edits, by a merge that re-records them
     * ({@code SynchronizationController#integrateUnderPending}), and the editors show it as it lands. That is the
     * shared-model work's F2; its proof is {@code FineGrainedGateConvergenceTest}.
     */
    private static SynchronizationController controllerFor(RepositoryEndpoint endpoint, ProjectSpace projectSpace) {
        if (!projectSpace.showsLive()) {
            return new SynchronizationController(endpoint, projectSpace);
        }
        return new SynchronizationController(endpoint, projectSpace, Branch.DEFAULT,
                ConflictDetector.reservationBacked(FeatureConflictPolicy.defaults()),
                "client-" + java.util.UUID.randomUUID());
    }

    /**
     * Installs the ADR 0013 <b>pre-commit conformance gate</b>: a workspace with any {@code Violation} is rejected
     * here, before anything is sent, and the pending operations are kept so the author can fix and retry
     * ({@code CommitResult.Status.INVALID}). Returns {@code this} for chaining; passing {@code null} leaves commits
     * ungated, which is the default.
     *
     * <p>The validator to pass is the one a metamodel binding contributes, and the way to get from a checked-out
     * project to it is {@code WorkspaceActions.bindingFor(client, projectId)} followed by
     * {@code MetamodelBinding.validator()}. Until this method existed there was no route to the gate through the kit
     * at all — the gateway builds its own {@link SynchronizationController} and never exposed it, so a consumer
     * holding a {@link SyncGateway} could not reach the one method ADR 0013's client half is made of. The seam had
     * both ends and no middle.
     */
    public ControllerSyncGateway withPreCommitValidator(
            com.humanfactor.emf.repository.validate.ModelValidator validator) {
        controller.withPreCommitValidator(validator);
        return this;
    }

    @Override
    public List<AbstractOperation> pendingCanonized() {
        return Canonization.canonize(projectSpace.pendingOperations());
    }

    @Override
    public NameResolver names() {
        // The base resolver over the local working copy; the view-model overlays its change set's captured elements.
        return NameResolver.forProject(projectSpace.project());
    }

    @Override
    public CommitResult commit(LogMessage log) {
        return controller.commit(log);
    }

    @Override
    public UpdatePreview previewUpdate() {
        com.humanfactor.emf.repository.client.UpdatePreview preview = controller.previewUpdate();
        int versionCount = preview.isUpToDate() ? 0 : countVersionsBetween(preview.base(), preview.head());
        return new UpdatePreview(preview.base(), preview.head(), preview.incoming(), versionCount);
    }

    @Override
    public UpdateResult update() {
        return controller.update();
    }

    @Override
    public PendingUpdate fetchUpdate() {
        return controller.fetchUpdate();
    }

    @Override
    public void recordRetriesExhausted(String operation, int attempts) {
        controller.recordRetriesExhausted(operation, attempts);
    }

    @Override
    public UpdateResult applyUpdate(PendingUpdate fetched, ProgressSink progress) {
        return controller.applyUpdate(fetched, progress);
    }

    @Override
    public SyncResult sync(LogMessage log) {
        return controller.sync(log);
    }

    @Override
    public SyncResult sync(LogMessage log, HeadlessMergePolicy policy) {
        return controller.sync(log, policy);
    }

    /**
     * Installs the containment invariants on this gateway's conflict surface, so {@link #conflicts()} also reports
     * {@code single-container} and {@code containment-acyclic} over the merged state. Returns {@code this} for
     * chaining; passing {@code null} leaves them off, which is the default.
     *
     * <p>Here for the same reason {@link #withPreCommitValidator} is: the gateway builds its own
     * {@link ConflictSurface} and never exposed it, so {@code ConflictSurface.withContainment} would have been a
     * seam with both ends and no middle — reachable from the SDK and not from the kit. The policy to pass is the
     * metamodel's, the same way the validator above is the binding's: for EMF,
     * {@code EcoreContainmentPolicy.of(ePackages)}.
     *
     * <p>Off by default because a {@link ContainmentPolicy} has to come from a metamodel, and under
     * {@code defaults()} both constraints walk no edges — see {@code ConflictSurface} for why that is a split
     * rather than a flag.
     */
    public ControllerSyncGateway withContainment(ContainmentPolicy containment) {
        surface = containment == null ? new ConflictSurface().withReservations(reservations)
                : surface.withContainment(containment);
        return this;
    }

    /**
     * Adds an application's own conflict rules to this gateway: to its syncs and to {@link #conflicts()}, which must
     * agree. Returns {@code this} for chaining; see {@link SynchronizationController#withReservations} for what a rule
     * can do and which clients it holds for.
     */
    public ControllerSyncGateway withReservations(ReservationContributor... rules) {
        controller.withReservations(rules);
        surface = surface.withReservations(rules);
        java.util.List<ReservationContributor> all = new java.util.ArrayList<>(java.util.List.of(reservations));
        all.addAll(java.util.List.of(rules));
        reservations = all.toArray(new ReservationContributor[0]);
        return this;
    }

    /**
     * Installs the bidirectional opposite-endpoint overlay on this gateway's conflict surface, so
     * {@link #conflicts()} also reports the contradiction two actors create by forcing one single-valued opposite
     * to different owners (spec §8.5). Returns {@code this} for chaining; {@code null} or an empty set leaves it
     * off, which is the default.
     *
     * <p>Here for the same reason {@link #withContainment} is: the gateway builds its own {@link ConflictSurface}
     * and never exposed it. The set to pass is the metamodel's — through the kit,
     * {@code MetamodelBinding.singleValuedOpposites()}; for EMF directly,
     * {@code EmfModelMapper.singleValuedReferenceFeatures(ePackages)}.
     *
     * <p><b>This reaches the inbox, not the merge.</b> The merge's detector belongs to the
     * {@code SynchronizationController} this gateway was handed, and that class ties its merger and its update
     * gate to one detector on purpose — separate detectors are its documented gotcha. Turning the overlay on
     * there therefore also moves the gate off {@code AlwaysConflictDetection}, which is a much larger change than
     * this one and a separate decision.
     */
    public ControllerSyncGateway withOpposites(Set<String> singleValuedOpposites) {
        surface = singleValuedOpposites == null || singleValuedOpposites.isEmpty()
                ? surface.withOpposites(Set.of())
                : surface.withOpposites(singleValuedOpposites);
        return this;
    }

    @Override
    public ConflictInbox conflicts() {
        // (current project, local pending, incoming span) → the unified inbox — same inputs the SDK uses.
        // The preview is the round trip and stays where the caller put it; the inbox is model work and goes to the
        // model's thread (ProjectSpace#useModelThread).
        List<AbstractOperation> incoming = controller.previewUpdate().incoming();
        return projectSpace.onModelThread(
                () -> surface.inbox(projectSpace.project(), projectSpace.pendingOperations(), incoming));
    }

    @Override
    public UpdateResult resolveWith(InteractiveMergePolicy.MergeChoicePrompt prompt) {
        return controller.update(new InteractiveMergePolicy(prompt));
    }

    @Override
    public java.util.Optional<com.humanfactor.emf.repository.model.settings.ProjectSettings> projectSettings() {
        return controller.committedSettings();
    }

    /** Versions crossed on the default branch between {@code base} and {@code head} (linear, oldest-first). */
    private int countVersionsBetween(VersionId base, VersionId head) {
        List<VersionSummary> history = this.history.history(projectId, Branch.DEFAULT);
        int baseIndex = -1;
        int headIndex = -1;
        for (int i = 0; i < history.size(); i++) {
            VersionId id = history.get(i).id();
            if (id.equals(base)) {
                baseIndex = i;
            }
            if (id.equals(head)) {
                headIndex = i;
            }
        }
        return baseIndex >= 0 && headIndex >= 0 ? Math.max(0, headIndex - baseIndex) : 0;
    }
}
