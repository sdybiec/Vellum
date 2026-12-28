package com.humanfactor.emf.repository.server.tag;

import com.humanfactor.emf.repository.version.VersionId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory {@link TagStore} — the default. Tags are held per project in a name-keyed map; re-tagging a name
 * overwrites its target (tag move). Reads return an immutable snapshot in insertion order.
 */
public final class InMemoryTagStore implements TagStore {

    private final Map<String, Map<String, VersionId>> byProject = new ConcurrentHashMap<>();

    @Override
    public void tag(String projectId, String name, VersionId version) {
        byProject.computeIfAbsent(projectId, p -> new LinkedHashMap<>()).put(name, version);
    }

    @Override
    public boolean removeTag(String projectId, String name) {
        Map<String, VersionId> tags = byProject.get(projectId);
        return tags != null && tags.remove(name) != null;
    }

    @Override
    public Map<String, VersionId> tags(String projectId) {
        Map<String, VersionId> tags = byProject.get(projectId);
        return tags == null ? Map.of() : Map.copyOf(tags);
    }

    @Override
    public void removeAll(String projectId) {
        byProject.remove(projectId);
    }
}
