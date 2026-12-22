package com.humanfactor.emf.repository.clientkit.history;

import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.transport.VersionSummary;
import com.humanfactor.emf.repository.transport.http.client.RepositoryHttpClient;
import com.humanfactor.emf.repository.version.VersionId;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Production {@link HistoryGateway} over a logged-in {@link RepositoryHttpClient} (drill-down
 * {@code vellum-rcp-history-browser.md}). Maps each wire {@link VersionSummary} — carrying the M7 topology
 * ({@code previous}, {@code mergedFrom}) and named {@code tags} — into a {@link HistoryEntry}, and delegates
 * {@link #tag}/{@link #removeTag}/{@link #tags} to the client's tag store.
 */
public final class HttpHistoryGateway implements HistoryGateway {

    private final RepositoryHttpClient client;

    public HttpHistoryGateway(RepositoryHttpClient client) {
        this.client = Objects.requireNonNull(client, "client");
    }

    @Override
    public List<HistoryEntry> history(String projectId, String branch) {
        return client.history(projectId, branch).stream().map(HttpHistoryGateway::toEntry).toList();
    }

    @Override
    public List<String> branches(String projectId) {
        return client.branches(projectId);
    }

    @Override
    public VersionId headOf(String projectId, String branch) {
        return client.headOf(projectId, branch);
    }

    @Override
    public List<AbstractOperation> changesBetween(String projectId, VersionId from, VersionId to) {
        return client.getChanges(projectId, from, to);
    }

    @Override
    public void tag(String projectId, VersionId version, String name) {
        client.tag(projectId, version, name);
    }

    @Override
    public boolean removeTag(String projectId, String name) {
        return client.removeTag(projectId, name);
    }

    @Override
    public Map<String, VersionId> tags(String projectId) {
        return client.tags(projectId);
    }

    private static HistoryEntry toEntry(VersionSummary v) {
        return new HistoryEntry(v.id(), v.branch(), v.author(), v.message(),
                v.operations(), v.hasSnapshot(), v.previous(), v.mergedFrom(), v.tags(), v.time(),
                v.metamodel(), v.committedBy());
    }
}
