package com.humanfactor.emf.repository.server.commit;

import com.humanfactor.emf.repository.protocol.CommitToken;
import com.humanfactor.emf.repository.version.VersionId;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Single-node, in-memory {@link CommitTokenStore} (spec §14.3) — the default. Idempotent retries
 * are exactly-once within one JVM; a fleet shares a {@link JdbcCommitTokenStore}.
 *
 * <p>It holds a {@link VersionId} per token and nothing else. It used to hold the {@code Version},
 * and because a {@code Version} carries the whole project state that made this the largest single
 * retainer in a reported out-of-memory failure: 495 MB of a 2 GB heap, one complete copy of the
 * library per commit, none of it ever released. See {@link CommitTokenStore#find}.
 *
 * <p>It is still unbounded in the number of tokens, which is now a few dozen bytes each rather than
 * a project each. Bounding it is a separate decision, because evicting a token trades exactly-once
 * for memory and the memory is no longer the problem.
 */
public final class InMemoryCommitTokenStore implements CommitTokenStore {

    private final Map<String, Map<CommitToken, VersionId>> byProject = new ConcurrentHashMap<>();

    @Override
    public VersionId find(String projectId, CommitToken token) {
        Map<CommitToken, VersionId> tokens = byProject.get(projectId);
        return tokens == null ? null : tokens.get(token);
    }

    @Override
    public void record(String projectId, CommitToken token, VersionId versionId) {
        byProject.computeIfAbsent(projectId, k -> new ConcurrentHashMap<>()).putIfAbsent(token, versionId);
    }

    @Override
    public void forgetProject(String projectId) {
        byProject.remove(projectId);
    }
}
