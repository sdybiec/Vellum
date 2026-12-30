package com.humanfactor.emf.repository.clientkit;

import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.client.workspace.ProjectSpaceHandle;
import com.humanfactor.emf.repository.client.workspace.WorkspaceLocator;
import com.humanfactor.emf.repository.client.workspace.directory.DirNode;
import com.humanfactor.emf.repository.client.workspace.directory.DirectoryFacade;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * The workbench's view of one workspace project (drill-down {@code vellum-rcp-scaffolding-and-shell.md} §6).
 * Wraps a durable SDK {@link ProjectSpaceHandle} and adds only UI-facing state — the lifecycle
 * {@link ProjectState} and the lazily-materialized {@link ProjectSpace}/{@link DirectoryFacade}. It is not a
 * second source of truth: the handle and, once opened, the project space remain authoritative.
 *
 * <p>Materialization is deferred: {@link #open()} asks the {@link WorkspaceLocator} to open the handle on first
 * use and caches the result, so restoring a workspace does not read every project's snapshot up front.
 */
public final class ProjectSpaceView {

    private final ProjectSpaceHandle handle;
    private final WorkspaceLocator locator;
    private ProjectState state;

    // volatile: the Model Explorer opens a project on a background thread (so a large snapshot does not stall the UI)
    // and then reads it back on the UI thread once notified — the write must be visible across that hand-off.
    private volatile ProjectSpace projectSpace; // null until opened
    private volatile DirectoryFacade directory; // null until opened

    ProjectSpaceView(ProjectSpaceHandle handle, ProjectState state, WorkspaceLocator locator) {
        this.handle = Objects.requireNonNull(handle, "handle");
        this.state = Objects.requireNonNull(state, "state");
        this.locator = Objects.requireNonNull(locator, "locator");
    }

    public ProjectSpaceHandle handle() {
        return handle;
    }

    public String localName() {
        return handle.localName();
    }

    public String projectId() {
        return handle.projectId();
    }

    public ProjectState state() {
        return state;
    }

    /** Package-private: the model drives lifecycle transitions and fires the event. */
    void setState(ProjectState state) {
        this.state = Objects.requireNonNull(state, "state");
    }

    /**
     * A sibling node over {@code newHandle} in {@code newState} that <b>adopts this node's already-open project
     * space</b> (and directory) instead of reopening the handle. Used by in-place lifecycle transitions — Share
     * (LOCAL&nbsp;→&nbsp;SHARED) and {@link WorkspaceView#makeLocal} (demotion) — where the project's identity
     * changes (a new handle: origin gained or cleared, base version reset) but its <em>content</em> does not. An
     * editor or handler holding this project's live {@link ProjectSpace} keeps recording into the very same space
     * across the transition, so edits are never stranded on a discarded space (which would make Commit report
     * "nothing to commit"). If this node was never opened the space carries over as {@code null} and the sibling
     * opens the (shared {@code stateDir}) handle lazily on first use, exactly as a fresh node would.
     */
    ProjectSpaceView rehandle(ProjectSpaceHandle newHandle, ProjectState newState) {
        ProjectSpaceView sibling = new ProjectSpaceView(newHandle, newState, locator);
        sibling.projectSpace = this.projectSpace; // adopt the live space (may be null if never opened)
        sibling.directory = this.directory;
        return sibling;
    }

    /**
     * The folder for this project's attachment bytes ({@code LocalBlobFolder}): {@code attachments} in the project's
     * slot of a filesystem workspace, so it lives and is deleted with the project, and survives a restart. Empty for a
     * store whose slots are not folders (a browser's), where attachment bytes stay in memory.
     */
    public java.util.Optional<Path> attachmentFolder() {
        String slot = handle.stateKey();
        if (slot == null) {
            return java.util.Optional.empty();
        }
        try {
            Path dir = Path.of(slot);
            return dir.isAbsolute() && Files.isDirectory(dir) ? java.util.Optional.of(dir.resolve("attachments"))
                    : java.util.Optional.empty();
        } catch (InvalidPathException e) {
            return java.util.Optional.empty();
        }
    }

    /** True once the project space has been materialized. */
    public boolean isOpen() {
        return projectSpace != null;
    }

    /**
     * The materialized project space if this node is already {@linkplain #isOpen() open}, else empty — a
     * <b>non-opening</b> peek. Unlike {@link #open()} it never triggers the costly snapshot read, so a caller (e.g. the
     * Model Explorer subscribing a dirty-badge refresh to open projects) can reach the live space without defeating the
     * lazy-open design.
     */
    public java.util.Optional<ProjectSpace> openedSpace() {
        return java.util.Optional.ofNullable(projectSpace);
    }

    /**
     * Materialize the project space lazily and cache it (drill-down §6, §8). Idempotent: repeated calls
     * return the same instance and open the store only once.
     */
    public synchronized ProjectSpace open() {
        if (projectSpace == null) {
            ProjectSpace opened = locator.open(handle); // the costly step (snapshot read + pending-log replay)
            directory = new DirectoryFacade(opened);
            projectSpace = opened; // publish last: isOpen() must not observe a project space before its directory
        }
        return projectSpace;
    }

    /** The directory overlay for this project (opens the project space if needed). */
    public DirectoryFacade directory() {
        open();
        return directory;
    }

    /**
     * Release the materialized project space, if any: closes its durable pending-log handle and forgets it (and the
     * directory overlay), so a later {@link #open()} re-materializes a fresh space. Used by {@link WorkspaceView#remove}
     * to drop the open file handle before deleting the project's state directory — otherwise the handle keeps
     * {@code pending.log} locked (notably on Windows), the best-effort delete cannot remove it, and re-creating a
     * project in the same directory later fails to enable durability. Idempotent; a never-opened node is a no-op.
     */
    public synchronized void close() {
        ProjectSpace open = this.projectSpace;
        this.projectSpace = null;
        this.directory = null;
        if (open != null) {
            open.close();
        }
    }

    /** Children of {@code path} in the reserved structure; {@code ""} is the project root. */
    public List<DirNode> list(String path) {
        return directory().list(path);
    }

    /**
     * True when the open project space has something to commit: recorded operations, or a merge that waits. Reported only for an open
     * project; a project not yet materialized reports {@code false} (the Model Explorer opens on demand to
     * decorate the dirty badge — drill-down §7).
     */
    public boolean hasUncommittedChanges() {
        return projectSpace != null && projectSpace.hasSomethingToCommit();
    }

    @Override
    public String toString() {
        return "ProjectSpaceView[" + localName() + " (" + projectId() + "), " + state + "]";
    }
}
