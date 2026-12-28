package com.humanfactor.emf.repository.security.server;

import com.humanfactor.emf.repository.security.AclStore;
import com.humanfactor.emf.repository.security.Role;
import com.humanfactor.emf.repository.security.InMemoryAclStore;
import com.humanfactor.emf.repository.server.persistence.VellumSchema;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.TreeMap;

/**
 * Shared, database-backed {@link AclStore} (spec §10, §14.7) for horizontal scale: every node points at one
 * datasource, so a project's role grants are authoritative fleet-wide — a project shared or a role granted on
 * any node is honored on every node, closing the gap that leaves a node-local {@link InMemoryAclStore} with a
 * divergent ACL. Uses only {@code java.sql}; any JDBC {@link DataSource} works.
 *
 * <p>One row per {@code (project_id, username)} carries the {@link Role} by name. {@link #put} is a
 * vendor-neutral upsert (delete-then-insert in one transaction, last write wins), so granting is idempotent
 * across nodes; {@link #roleOf} is a single indexed lookup on the commit/checkout authorization path.
 */
public final class JdbcAclStore implements AclStore {

    private final DataSource dataSource;

    public JdbcAclStore(DataSource dataSource) {
        this.dataSource = dataSource;
        VellumSchema.ensure(dataSource, "acl");
    }

    @Override
    public Role roleOf(String projectId, String username) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT role FROM acl WHERE project_id = ? AND username = ?")) {
            ps.setString(1, projectId);
            ps.setString(2, username);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Role.valueOf(rs.getString(1)) : null;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("jdbc acl lookup failed", e);
        }
    }

    @Override
    public void put(String projectId, String username, Role role) {
        // Vendor-neutral upsert: delete-then-insert in one transaction (last write wins), so two nodes
        // granting the same (project, user) converge instead of colliding on the primary key.
        try (Connection c = dataSource.getConnection()) {
            boolean autoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                delete(c, projectId, username);
                try (PreparedStatement ins = c.prepareStatement(
                        "INSERT INTO acl (project_id, username, role) VALUES (?, ?, ?)")) {
                    ins.setString(1, projectId);
                    ins.setString(2, username);
                    ins.setString(3, role.name());
                    ins.executeUpdate();
                }
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("jdbc acl grant failed", e);
        }
    }

    @Override
    public void remove(String projectId, String username) {
        try (Connection c = dataSource.getConnection()) {
            delete(c, projectId, username);
        } catch (SQLException e) {
            throw new IllegalStateException("jdbc acl revoke failed", e);
        }
    }

    @Override
    public Map<String, Role> grantsFor(String projectId) {
        Map<String, Role> grants = new TreeMap<>(); // sorted by username
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT username, role FROM acl WHERE project_id = ?")) {
            ps.setString(1, projectId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    grants.put(rs.getString(1), Role.valueOf(rs.getString(2)));
                }
            }
            return grants;
        } catch (SQLException e) {
            throw new IllegalStateException("jdbc acl list failed", e);
        }
    }

    private static void delete(Connection c, String projectId, String username) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "DELETE FROM acl WHERE project_id = ? AND username = ?")) {
            ps.setString(1, projectId);
            ps.setString(2, username);
            ps.executeUpdate();
        }
    }

    @Override
    public void removeAll(String projectId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("DELETE FROM acl WHERE project_id = ?")) {
            ps.setString(1, projectId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("removing the grants of " + projectId + " failed", e);
        }
    }
}
