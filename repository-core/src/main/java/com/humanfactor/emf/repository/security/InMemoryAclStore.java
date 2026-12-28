package com.humanfactor.emf.repository.security;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.TreeMap;

/**
 * The default, node-local {@link AclStore}: per-project role grants held in process memory. Correct for a
 * single node; a horizontally-scaled fleet that must share authorization uses {@link com.humanfactor.emf.repository.security.server.JdbcAclStore JdbcAclStore} instead.
 */
public final class InMemoryAclStore implements AclStore {

    private final Map<String, Map<String, Role>> acl = new ConcurrentHashMap<>();

    @Override
    public Role roleOf(String projectId, String username) {
        Map<String, Role> project = acl.get(projectId);
        return project == null ? null : project.get(username);
    }

    @Override
    public void put(String projectId, String username, Role role) {
        acl.computeIfAbsent(projectId, k -> new ConcurrentHashMap<>()).put(username, role);
    }

    @Override
    public void remove(String projectId, String username) {
        Map<String, Role> project = acl.get(projectId);
        if (project != null) {
            project.remove(username);
        }
    }

    @Override
    public Map<String, Role> grantsFor(String projectId) {
        Map<String, Role> project = acl.get(projectId);
        return project == null ? Map.of() : new TreeMap<>(project); // a sorted snapshot
    }

    @Override
    public void removeAll(String projectId) {
        acl.remove(projectId);
    }
}
