package com.humanfactor.emf.repository.server.commit;

import com.humanfactor.emf.repository.protocol.CommitToken;
import com.humanfactor.emf.repository.version.VersionId;

import java.time.Duration;

/**
 * Remembers which {@link CommitToken}s have already committed, so a retried commit returns the
 * original version instead of appending a duplicate (spec §14.3, exactly-once under network loss).
 *
 * <p>Extracting it as an SPI lets a fleet of nodes share the record: with a shared
 * {@link JdbcCommitTokenStore}, a retry that lands on a <em>different</em> node still finds the
 * token and returns the first result — exactly-once fleet-wide, not just per node. The default is
 * {@link InMemoryCommitTokenStore} (single node). Token operations run inside the commit critical
 * section (see {@link CommitCoordinator}), so they are already serialized per project.
 */
public interface CommitTokenStore {

    /** The version a prior commit with this token produced, or {@code null} if none. */
    /**
     * The version a previous commit with {@code token} produced, or {@code null} if there was none.
     *
     * <p><b>An id, not the {@link com.humanfactor.emf.repository.version.Version}, and that is the
     * whole of this type's memory behaviour.</b> A {@code Version} carries its {@code Snapshot},
     * which carries the entire project state, so a store that kept one per token kept a complete
     * copy of the project per commit, for the life of the process. Measured on a reported client
     * failure: one {@code InMemoryCommitTokenStore} retaining 495 MB of a 2 GB heap, 378 MB of it a
     * single {@code InMemoryProject}'s element map, reached as
     * {@code commitTokens -> byProject -> ... -> Version -> snapshot -> state -> elements}.
     *
     * <p>Idempotency needs to know <em>that</em> a token committed and <em>which</em> version it
     * produced. The caller fetches the version if it needs one, which is a datastore read on a
     * retry path -- rare by construction, since the common case is a token nobody retries.
     */
    VersionId find(String projectId, CommitToken token);

    /** Records that {@code token} committed {@code versionId} (first record wins). */
    void record(String projectId, CommitToken token, VersionId versionId);

    /**
     * Forgets the tokens of a project that is gone. Otherwise a retry of a commit to it would be answered with a version
     * of the next project of that name, as if it had been committed there. A store that keeps them must implement this.
     */
    default void forgetProject(String projectId) {
        // a store that is not asked again has nothing to forget
    }

    /**
     * Forgets the tokens recorded {@code age} ago or earlier, of every project. A commit that is retried after that is
     * no longer known, and is judged like a new one: its base is usually stale by then.
     */
    default void forgetOlderThan(Duration age) {
        // a store that does not know when a token was recorded keeps it
    }
}
