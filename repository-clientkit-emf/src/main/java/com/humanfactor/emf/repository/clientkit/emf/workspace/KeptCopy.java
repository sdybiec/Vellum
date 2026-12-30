package com.humanfactor.emf.repository.clientkit.emf.workspace;

import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;

import java.nio.file.Path;
import java.util.Objects;

/**
 * A copy of a project's model a client kept on disk, and the version it holds: what
 * {@link EmfWorkspaceProject#keep} returns and {@link EmfWorkspace#resume} takes.
 *
 * <p>A client persists the four parts however it likes between sessions — {@link VersionId#value()} is a
 * string, and {@link VersionId#of} reads one back. The file alone is not enough: the version is what tells the
 * server where to continue from, and a file whose version is lost can only be checked out again.
 *
 * @param projectId the project the copy is of
 * @param version   the version the copy holds, with nothing uncommitted on top of it; null for a copy of a local
 *                  project, never shared ({@link EmfWorkspace#createLocal}), which the copy is the whole of
 * @param file      where the copy is
 * @param lineage   what named the history {@code version} belonged to when the copy was kept — the digest
 *                  stored with the project's first version and the history chain at {@code version} — or null
 *                  when the server could not say; version ids are a counter, so this is what tells the copy's
 *                  version from another history's version of the same number, and a copy without one is not
 *                  resumed from
 * @param branch    the branch the copy is on, which only a workspace on that branch resumes it on
 */
public record KeptCopy(String projectId, VersionId version, Path file, String lineage, String branch) {

    public KeptCopy {
        Objects.requireNonNull(projectId, "projectId");
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(branch, "branch");
    }

    /** A copy on the default branch. */
    public KeptCopy(String projectId, VersionId version, Path file, String lineage) {
        this(projectId, version, file, lineage, Branch.DEFAULT);
    }
}
