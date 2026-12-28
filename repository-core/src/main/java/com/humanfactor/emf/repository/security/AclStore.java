package com.humanfactor.emf.repository.security;

import java.util.Map;

/**
 * Storage seam behind {@link AclAuthorizationStrategy} (spec §10, §14.7): the per-project role grants,
 * separated from the authorization <em>logic</em> so the same rank/satisfies rules run over either node-local
 * memory ({@link InMemoryAclStore}, the default) or a shared database ({@link com.humanfactor.emf.repository.security.server.JdbcAclStore JdbcAclStore}) that makes ACLs
 * fleet-wide — a grant on one node is then honored on every node, exactly as sessions and quotas already are.
 */
public interface AclStore {

    /** The user's role on a project, or {@code null} if none is granted. */
    Role roleOf(String projectId, String username);

    /** Grants the user a role on a project, replacing any existing grant. */
    void put(String projectId, String username, Role role);

    /** Removes the user's grant on a project; a no-op if there was none. */
    void remove(String projectId, String username);

    /** Every grant on a project — {@code username → role} — for operator ACL administration; empty if none. */
    Map<String, Role> grantsFor(String projectId);

    /** Removes every grant on a project; a no-op if there are none. */
    default void removeAll(String projectId) {
        for (String username : grantsFor(projectId).keySet()) {
            remove(projectId, username);
        }
    }
}
