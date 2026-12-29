package com.humanfactor.emf.repository.server.commit;

import com.humanfactor.emf.repository.protocol.CommitToken;
import com.humanfactor.emf.repository.server.persistence.VellumSchema;
import com.humanfactor.emf.repository.version.VersionId;

import java.time.Duration;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * Shared, database-backed {@link CommitTokenStore} (spec §14.3) for horizontal scale: all nodes
 * point at one datasource, so a retried commit that lands on any node finds the token and returns
 * the original version — exactly-once fleet-wide. Uses only {@code java.sql}, no vendor lock-in.
 *
 * <p><b>It stores the version's id, not the version.</b> It used to serialize the whole
 * {@code Version} into {@code version_data}, and a {@code Version} carries its {@code Snapshot} —
 * so every commit token wrote a complete copy of the project to the database, and the in-memory
 * sibling kept one in the heap. That sibling was the largest retainer in a reported out-of-memory
 * failure; this one was the same design costing disk instead. See {@link CommitTokenStore#find} and
 * {@code VellumSchema}'s V10.
 */
public final class JdbcCommitTokenStore implements CommitTokenStore {

    private final DataSource dataSource;

    public JdbcCommitTokenStore(DataSource dataSource) {
        this.dataSource = dataSource;
        VellumSchema.ensure(dataSource, "commit_tokens");
    }

    @Override
    public VersionId find(String projectId, CommitToken token) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT version_id FROM commit_tokens WHERE project = ? AND token = ?")) {
            ps.setString(1, projectId);
            ps.setString(2, token.value());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                String id = rs.getString(1);
                // Null for a row written by a pre-V10 node, which stored the serialized version and
                // left this column empty. Reported as "no token" rather than guessed at: the cost is
                // that one retry of one commit made across that upgrade boundary commits twice,
                // which is the smaller wrong answer than deserializing a blob this version no longer
                // writes. V10's comment in VellumSchema says the same thing from the schema's side.
                return id == null ? null : VersionId.of(id);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("jdbc commit-token find failed", e);
        }
    }

    @Override
    public void record(String projectId, CommitToken token, VersionId versionId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO commit_tokens (project, token, version_id, created_at) VALUES (?, ?, ?, ?)")) {
            ps.setString(1, projectId);
            ps.setString(2, token.value());
            ps.setString(3, versionId.value());
            ps.setLong(4, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (SQLException duplicate) {
            // First record wins — a duplicate (project, token) means the version is already stored.
        }
    }

    @Override
    public void forgetProject(String projectId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("DELETE FROM commit_tokens WHERE project = ?")) {
            ps.setString(1, projectId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("forgetting the commit tokens of " + projectId + " failed", e);
        }
    }

    /** A token without a time, which a node from before schema V22 recorded, counts as recorded now. */
    @Override
    public void forgetOlderThan(Duration age) {
        long now = System.currentTimeMillis();
        try (Connection c = dataSource.getConnection();
             PreparedStatement date = c.prepareStatement(
                     "UPDATE commit_tokens SET created_at = ? WHERE created_at IS NULL");
             PreparedStatement forget = c.prepareStatement("DELETE FROM commit_tokens WHERE created_at <= ?")) {
            forget.setLong(1, now - age.toMillis());
            forget.executeUpdate();
            date.setLong(1, now);
            date.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("forgetting old commit tokens failed", e);
        }
    }
}
