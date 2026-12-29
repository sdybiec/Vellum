package com.humanfactor.emf.repository.server.commit;

import com.humanfactor.emf.repository.protocol.CommitToken;
import com.humanfactor.emf.repository.version.VersionId;

import java.time.Duration;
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
 * <p>A token stays until its project is deleted or {@link #forgetOlderThan} is called, as {@code ServerLauncher} does
 * every hour. Nothing else bounds their number; each is a few dozen bytes, less than the version it names.
 */
public final class InMemoryCommitTokenStore implements CommitTokenStore {

    private final Map<String, Map<CommitToken, Recorded>> byProject = new ConcurrentHashMap<>();

    @Override
    public VersionId find(String projectId, CommitToken token) {
        Map<CommitToken, Recorded> tokens = byProject.get(projectId);
        Recorded recorded = tokens == null ? null : tokens.get(token);
        return recorded == null ? null : recorded.version();
    }

    @Override
    public void record(String projectId, CommitToken token, VersionId versionId) {
        byProject.computeIfAbsent(projectId, k -> new ConcurrentHashMap<>())
                .putIfAbsent(token, new Recorded(versionId, System.currentTimeMillis()));
    }

    @Override
    public void forgetProject(String projectId) {
        byProject.remove(projectId);
    }

    @Override
    public void forgetOlderThan(Duration age) {
        long limit = System.currentTimeMillis() - age.toMillis();
        byProject.values().forEach(tokens -> tokens.values().removeIf(recorded -> recorded.at() <= limit));
    }

    private record Recorded(VersionId version, long at) {
    }
}
