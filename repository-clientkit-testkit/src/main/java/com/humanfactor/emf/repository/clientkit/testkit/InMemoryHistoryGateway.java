package com.humanfactor.emf.repository.clientkit.testkit;

import com.humanfactor.emf.repository.clientkit.history.HistoryEntry;
import com.humanfactor.emf.repository.clientkit.history.HistoryGateway;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A reusable in-memory {@link HistoryGateway} for tests and offline development: a linear version log seeded via
 * {@link #version}, on the default branch. {@code changesBetween} walks the {@code previous} chain from {@code to}
 * back to {@code from}. Verified against {@link HistoryGatewayContract}, so it behaves like the real
 * {@code HttpHistoryGateway} for the topology the History Browser reads.
 */
public final class InMemoryHistoryGateway implements HistoryGateway {

    private final Map<String, HistoryEntry> byId = new LinkedHashMap<>();     // insertion order = oldest-first
    private final Map<String, List<AbstractOperation>> opsById = new LinkedHashMap<>();
    private String head;

    /** Append a version ({@code previousId} {@code null} = the root), carrying the ops that produced it. Fluent. */
    public InMemoryHistoryGateway version(String id, String previousId, String author, String message,
                                          AbstractOperation... ops) {
        VersionId previous = previousId == null ? null : VersionId.of(previousId);
        byId.put(id, new HistoryEntry(VersionId.of(id), Branch.DEFAULT, author, message, ops.length, false,
                previous, null, List.of()));
        opsById.put(id, List.of(ops));
        head = id;
        return this;
    }

    /** Attach a named tag to an already-seeded version (like the server's tag store). Fluent. */
    public InMemoryHistoryGateway tag(String id, String name) {
        HistoryEntry e = byId.get(id);
        if (e == null) {
            throw new IllegalArgumentException("no such version " + id);
        }
        List<String> tags = new ArrayList<>(e.tags());
        tags.add(name);
        byId.put(id, new HistoryEntry(e.id(), e.branch(), e.author(), e.message(), e.operations(),
                e.hasSnapshot(), e.previous(), e.mergedFrom(), tags, e.time(), e.metamodel(), e.committedBy()));
        return this;
    }

    @Override
    public List<HistoryEntry> history(String projectId, String branch) {
        return new ArrayList<>(byId.values());
    }

    @Override
    public List<String> branches(String projectId) {
        return List.of(Branch.DEFAULT);
    }

    @Override
    public VersionId headOf(String projectId, String branch) {
        return head == null ? null : VersionId.of(head);
    }

    @Override
    public void tag(String projectId, VersionId version, String name) {
        tag(version.value(), name); // reuse the seeding helper — attaches the tag to the version's entry
    }

    @Override
    public boolean removeTag(String projectId, String name) {
        for (Map.Entry<String, HistoryEntry> e : byId.entrySet()) {
            HistoryEntry entry = e.getValue();
            if (entry.tags().contains(name)) {
                List<String> remaining = new ArrayList<>(entry.tags());
                remaining.remove(name);
                byId.put(e.getKey(), new HistoryEntry(entry.id(), entry.branch(), entry.author(), entry.message(),
                        entry.operations(), entry.hasSnapshot(), entry.previous(), entry.mergedFrom(), remaining,
                        entry.time(), entry.metamodel(), entry.committedBy()));
                return true;
            }
        }
        return false;
    }

    @Override
    public Map<String, VersionId> tags(String projectId) {
        Map<String, VersionId> out = new LinkedHashMap<>();
        for (HistoryEntry entry : byId.values()) {
            for (String name : entry.tags()) {
                out.put(name, entry.id());
            }
        }
        return out;
    }

    @Override
    public List<AbstractOperation> changesBetween(String projectId, VersionId from, VersionId to) {
        List<AbstractOperation> out = new ArrayList<>();
        String cursor = to == null ? null : to.value();
        while (cursor != null && !cursor.equals(from == null ? null : from.value())) {
            out.addAll(opsById.getOrDefault(cursor, List.of()));
            HistoryEntry entry = byId.get(cursor);
            cursor = entry == null || entry.previous() == null ? null : entry.previous().value();
        }
        return out;
    }
}
