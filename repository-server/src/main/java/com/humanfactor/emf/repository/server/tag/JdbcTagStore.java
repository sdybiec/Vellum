package com.humanfactor.emf.repository.server.tag;

import com.humanfactor.emf.repository.server.persistence.VellumSchema;
import com.humanfactor.emf.repository.version.VersionId;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The durable, fleet-shared {@link TagStore}: one row per tag in {@code tags}, keyed by {@code (project, name)}.
 *
 * <p>Makes a tag mean what an author takes it to mean — it survives a restart, and every node in the fleet sees
 * it. With the previous in-heap map, {@code vellum tag v1.0} bound a release label on whichever node served the
 * call, lapsed the next time that node bounced, and was invisible to every other node throughout. Nothing said
 * so: two javadocs offered to "swap in a durable implementation" and there was none to swap in, the schema had
 * no table for one to write to, and {@code StoreBackup} could not carry tags because they are not part of
 * {@code PersistenceProvider}. The tour in {@code ExtendedLibraryTour} tags {@code "v1.0"} as a demonstrated
 * step, so the first thing a reader was shown was the thing that would not be there afterwards.
 *
 * <p>Re-tagging a name moves it, so the write is an update-then-insert against the {@code (project, name)}
 * primary key rather than a blind insert — the same shape {@code JdbcTenantStatusStore} uses, and for the same
 * reason: two nodes racing to bind one name converge on one row instead of both appearing to win.
 */
public final class JdbcTagStore implements TagStore {

    private final DataSource dataSource;

    public JdbcTagStore(DataSource dataSource) {
        this.dataSource = dataSource;
        VellumSchema.ensure(dataSource, "tags");
    }

    @Override
    public void tag(String projectId, String name, VersionId version) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE tags SET version = ? WHERE project = ? AND name = ?")) {
            ps.setString(1, version.value());
            ps.setString(2, projectId);
            ps.setString(3, name);
            if (ps.executeUpdate() == 0) {
                insert(c, projectId, name, version);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("tagging " + name + " in " + projectId + " failed", e);
        }
    }

    private static void insert(Connection c, String projectId, String name, VersionId version) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO tags (project, name, version) VALUES (?, ?, ?)")) {
            ps.setString(1, projectId);
            ps.setString(2, name);
            ps.setString(3, version.value());
            ps.executeUpdate();
        }
    }

    @Override
    public boolean removeTag(String projectId, String name) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("DELETE FROM tags WHERE project = ? AND name = ?")) {
            ps.setString(1, projectId);
            ps.setString(2, name);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IllegalStateException("removing tag " + name + " from " + projectId + " failed", e);
        }
    }

    /**
     * The project's tags, ordered by name.
     *
     * <p>The in-memory store returns insertion order; a table has none to return, and inventing one from a
     * rowid would be a different order on a different node — which is worse than an order the caller can
     * predict. {@code TagStoreContract} asserts the contents, not the sequence, for exactly this reason.
     */
    @Override
    public Map<String, VersionId> tags(String projectId) {
        Map<String, VersionId> tags = new LinkedHashMap<>();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT name, version FROM tags WHERE project = ? ORDER BY name")) {
            ps.setString(1, projectId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    tags.put(rs.getString(1), VersionId.of(rs.getString(2)));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("reading tags of " + projectId + " failed", e);
        }
        return Map.copyOf(tags);
    }

    @Override
    public void removeAll(String projectId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("DELETE FROM tags WHERE project = ?")) {
            ps.setString(1, projectId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("removing the tags of " + projectId + " failed", e);
        }
    }
}
