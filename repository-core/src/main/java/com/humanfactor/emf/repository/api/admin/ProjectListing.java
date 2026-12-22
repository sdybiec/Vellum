package com.humanfactor.emf.repository.api.admin;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * One project as the operator's project listing reports it ({@code GET /admin/projects}).
 *
 * <p>Read from the node's durable store, not from any one session's view, so it lists every project whatever the
 * operator's own grants are. Every field but {@code projectId} and {@code versionCount} may be null:
 * {@code metamodelId} and {@code contentType} when none was recorded at share (a legacy project);
 * {@code latestVersion}, {@code latestBranch}, {@code latestTime} and {@code latestAuthor} when the project has no
 * readable branch head; and {@code latestCommittedBy} — the user the server authenticated for that version — when the
 * server holds no record of who committed it (a version written before that record existed, or through an
 * unauthenticated in-process embedding). {@code latestAuthor} is the author the client wrote in the log message,
 * which is the client's claim, not the server's.
 *
 * <p>"Latest" is the most recent branch head by its log time, ties broken by branch name — the version a project
 * last moved to on any branch. {@code grants} is the project's ACL, sorted by username; empty when the node has no
 * ACL store wired as well as when nobody holds a grant. There is no size: no provider can say what a project
 * occupies without reading every version.
 */
public record ProjectListing(
        String projectId,
        String metamodelId,
        String contentType,
        int versionCount,
        int branchCount,
        String latestVersion,
        String latestBranch,
        Instant latestTime,
        String latestCommittedBy,
        String latestAuthor,
        List<AclGrant> grants) {

    public ProjectListing {
        Objects.requireNonNull(projectId, "projectId");
        grants = grants == null ? List.of() : List.copyOf(grants);
    }

    /** The users holding {@code ADMIN} on the project — its owners — in username order. */
    public List<String> owners() {
        return grants.stream()
                .filter(g -> g.role() == com.humanfactor.emf.repository.security.Role.ADMIN)
                .map(AclGrant::username)
                .toList();
    }
}
