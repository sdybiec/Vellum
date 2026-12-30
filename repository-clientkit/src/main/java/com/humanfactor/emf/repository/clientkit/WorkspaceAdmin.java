package com.humanfactor.emf.repository.clientkit;

import com.humanfactor.emf.repository.clientkit.files.BlobService;
import com.humanfactor.emf.repository.clientkit.merge.ConflictPolicyManager;
import com.humanfactor.emf.repository.clientkit.net.ConnectivityMonitor;
import com.humanfactor.emf.repository.clientkit.repo.ServerSession;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The unifying <b>{@code WorkspaceAdmin}</b> facade for the Java client kit (ADR&nbsp;0016 FO-0) — the desktop mirror of
 * the web kit's {@code WorkspaceAdmin}. It composes the local-state management the workbench already had, spread across
 * several components, behind one object: inspect / reset / bound / session / config, with the same mental model the web
 * kit exposes so a team moving between the two keeps one API.
 *
 * <p>It owns the cross-project {@link WorkspaceView} and, optionally, the collaborators it manages — a {@link BlobService}
 * (the attachment cache it clears + accounts for), a {@link ConflictPolicyManager} (the persisted merge policy), a
 * {@link ServerSession} (sign-out), and a {@link ConnectivityMonitor} (the reachability signal). The <b>safety
 * tiering</b> is explicit: {@link #clearCaches()} drops only re-derivable state, while {@link #revert}, {@link #forget},
 * {@link #forgetAll}, and {@link #reset} are destructive — pair them with {@link #hasUnsyncedWork} /
 * {@link #hasAnyUnsyncedWork}.
 */
public final class WorkspaceAdmin {

    private final WorkspaceView workspace;
    private final BlobService blobs;                    // nullable
    private final ConflictPolicyManager conflictPolicy; // nullable
    private final ServerSession session;                // nullable
    private final ConnectivityMonitor connectivity;     // nullable

    /** An admin over just the workspace registry — no attachment cache, policy, session, or connectivity wired. */
    public WorkspaceAdmin(WorkspaceView workspace) {
        this(workspace, null, null, null, null);
    }

    public WorkspaceAdmin(WorkspaceView workspace, BlobService blobs, ConflictPolicyManager conflictPolicy,
                          ServerSession session, ConnectivityMonitor connectivity) {
        this.workspace = Objects.requireNonNull(workspace, "workspace");
        this.blobs = blobs;
        this.conflictPolicy = conflictPolicy;
        this.session = session;
        this.connectivity = connectivity;
    }

    // ---- Inspect -------------------------------------------------------------------------------------------------------

    /** The locally checked-out projects. */
    public List<ProjectSpaceView> list() {
        return workspace.projects();
    }

    /** Whether a specific project has uncommitted local edits (materializes it for a live count). */
    public boolean hasUnsyncedWork(String localName) {
        return workspace.project(localName).map(v -> v.open().hasSomethingToCommit()).orElse(false);
    }

    /** Whether <b>any</b> locally-opened project has uncommitted edits (materializes each project). */
    public boolean hasAnyUnsyncedWork() {
        return workspace.projects().stream().anyMatch(v -> v.open().hasSomethingToCommit());
    }

    /** A whole-workspace storage report: per-project usage plus the attachment cache's byte footprint. */
    public WorkspaceStorageReport usage() {
        return new WorkspaceStorageReport(workspace.usage(), blobs == null ? 0L : blobs.cacheBytes());
    }

    // ---- Reset (safety-tiered) -----------------------------------------------------------------------------------------

    /** Drops <b>derived</b> caches only (the attachment cache) — safe; never touches uncommitted edits. */
    public void clearCaches() {
        if (blobs != null) {
            blobs.clearCache();
        }
    }

    /** Discards a project's uncommitted edits, keeping the checkout (destructive — guard with {@link #hasUnsyncedWork}). */
    public void revert(String localName) {
        workspace.project(localName).ifPresent(v -> v.open().revert());
    }

    /** Forgets one project: drops its handle and durable state. */
    public void forget(String localName) {
        workspace.project(localName).ifPresent(workspace::remove);
    }

    /** Forgets every locally checked-out project. */
    public void forgetAll() {
        workspace.forgetAll();
    }

    /** Factory-resets the local workspace: forget every project + drop registered servers, then clear derived caches. */
    public void reset() {
        workspace.reset();
        clearCaches();
    }

    /** Factory-reset, optionally signing out too (the shared-device case). */
    public void reset(boolean signOut) {
        reset();
        if (signOut) {
            signOut();
        }
    }

    // ---- Session -------------------------------------------------------------------------------------------------------

    /** Signs out the wired {@link ServerSession} (a no-op when none is set). */
    public void signOut() {
        if (session != null) {
            session.logout();
        }
    }

    // ---- Config / events -----------------------------------------------------------------------------------------------

    /** The persisted conflict-policy manager, if wired. */
    public Optional<ConflictPolicyManager> conflictPolicy() {
        return Optional.ofNullable(conflictPolicy);
    }

    /** The reachability signal, if wired. */
    public Optional<ConnectivityMonitor> connectivity() {
        return Optional.ofNullable(connectivity);
    }
}
