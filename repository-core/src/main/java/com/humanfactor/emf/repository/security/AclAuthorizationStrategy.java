package com.humanfactor.emf.repository.security;

/**
 * Default authorization (spec §10): per-project ACL mapping users to {@link Role}s.
 * Sharing a project grants its owner {@code ADMIN}; an action is permitted when the
 * user's role on the project satisfies the action's required role.
 *
 * <p>The grants live behind an {@link AclStore} — {@link InMemoryAclStore} by default (node-local), or a
 * {@link com.humanfactor.emf.repository.security.server.JdbcAclStore JdbcAclStore} to make the ACL <b>fleet-wide</b> (a grant on any node honored on every node). The
 * rank/satisfies rules here are identical either way; only where the grants are stored differs.
 */
public final class AclAuthorizationStrategy implements AuthorizationStrategy {

    private final AclStore store;

    public AclAuthorizationStrategy() {
        this(new InMemoryAclStore());
    }

    /** Backs the ACL with {@code store} — pass a {@link com.humanfactor.emf.repository.security.server.JdbcAclStore JdbcAclStore} for fleet-wide authorization. */
    public AclAuthorizationStrategy(AclStore store) {
        this.store = store;
    }

    @Override
    public void authorize(Session session, String projectId, Action action) {
        Role role = store.roleOf(projectId, session.username());
        if (role == null || !role.satisfies(action.requiredRole())) {
            throw new AccessDeniedException(session.username(), projectId, action);
        }
    }

    @Override
    public void grantOwner(String projectId, String username) {
        grant(projectId, username, Role.ADMIN);
    }

    @Override
    public void grant(String projectId, String username, Role role) {
        store.put(projectId, username, role);
    }

    /** Revokes a user's grant on a project (permission administration, spec §13.2); a no-op if none. */
    public void revoke(String projectId, String username) {
        store.remove(projectId, username);
    }

    /** The user's role on a project, or {@code null} if none. */
    public Role roleOf(String projectId, String username) {
        return store.roleOf(projectId, username);
    }

    /** Every grant on a project ({@code username → role}), for permission administration (spec §13.2). */
    @Override
    public java.util.Map<String, Role> grantsFor(String projectId) {
        return store.grantsFor(projectId);
    }

    @Override
    public java.util.Set<String> forgetProject(String projectId) {
        java.util.Set<String> users = java.util.Set.copyOf(store.grantsFor(projectId).keySet());
        if (!users.isEmpty()) {
            store.removeAll(projectId);
        }
        return users;
    }
}
