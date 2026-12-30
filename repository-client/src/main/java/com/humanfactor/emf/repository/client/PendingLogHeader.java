package com.humanfactor.emf.repository.client;

import com.humanfactor.emf.repository.version.VersionId;

/**
 * The persisted header of a {@link PendingLog}: a recovering {@link ProjectSpace}'s identity, its base version, and the
 * durable idempotency token for the current pending batch (spec §14.2/§14.3). A portable value on the {@link PendingLog}
 * seam, so a browser store returns the same shape the filesystem {@link FilePendingLog} does.
 *
 * @param projectId    the space's project id (never null)
 * @param baseVersion  the committed base version, or {@code null} if never shared/checked out
 * @param commitToken  the in-flight commit token's value, or {@code null} when none is pending
 * @param mergedFrom   the version of another branch whose changes are in the batch, which the next commit records as its
 *                     second parent, or {@code null} when no merge waits to be committed
 */
public record PendingLogHeader(String projectId, VersionId baseVersion, String commitToken, VersionId mergedFrom) {

    /** A header with no merge waiting. */
    public PendingLogHeader(String projectId, VersionId baseVersion, String commitToken) {
        this(projectId, baseVersion, commitToken, null);
    }
}
