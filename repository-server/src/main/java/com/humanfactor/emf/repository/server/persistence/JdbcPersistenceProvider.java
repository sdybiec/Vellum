package com.humanfactor.emf.repository.server.persistence;

import com.humanfactor.emf.repository.api.AlreadyExistsException;
import com.humanfactor.emf.repository.server.VersioningEngine;
import java.io.IOException;
import com.humanfactor.emf.repository.server.codec.BinaryVersionCodec;
import com.humanfactor.emf.repository.model.ContainmentPolicy;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.partition.ContainmentFragmentingStrategy;
import com.humanfactor.emf.repository.partition.Partition;
import com.humanfactor.emf.repository.api.PartitionRead;
import com.humanfactor.emf.repository.partition.PartitionReads;
import com.humanfactor.emf.repository.partition.PartitionScopedReads;
import com.humanfactor.emf.repository.server.codec.BlobBuffer;
import com.humanfactor.emf.repository.server.codec.CurrentPartitioning;
import com.humanfactor.emf.repository.server.codec.EncryptingVersionCodec;
import com.humanfactor.emf.repository.server.codec.VersionCodec;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionHeader;
import com.humanfactor.emf.repository.version.VersionId;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Database-backed {@link PersistenceProvider} (spec §12 extension point). Uses only
 * {@code java.sql} — no vendor lock-in; any JDBC {@link DataSource} works. Each version
 * is stored as a serialized blob keyed by {@code (project, id)}; branch heads live in a
 * separate table. (Version {@code next}-links are derivable from {@code previous} and are
 * not persisted.)
 *
 * <p>Validates that persistence is a genuine extension point: the same
 * {@link VersioningEngine} runs unchanged over this provider or the in-memory one.
 */
public final class JdbcPersistenceProvider
        implements PersistenceProvider, LazySnapshotReads, PartitionScopedReads {

    private final DataSource dataSource;
    private VersionCodec codec = new BinaryVersionCodec();

    /**
     * The largest blob a {@code BINARY VARYING} column will take here, which is what an array can address.
     *
     * <p>A version above this cannot be stored at all, and saying so is better than an
     * {@code OutOfMemoryError} or a truncated row. It is not a tuning knob: a project whose single snapshot
     * exceeds two gigabytes needs a different storage shape, not a bigger buffer.
     */
    private static final long MAX_BLOB = Integer.MAX_VALUE - 8L;

    /** Memoized answer to {@link #outOfRow}; null until the first insert asks the connection. */
    private volatile Boolean outOfRow;
    private boolean reencodeOnRead = false;

    /**
     * Whether a resolve may read its base state out of the stored bytes instead of materialising it
     * (ADR 0017 phase 6). On by default, and {@link #withEagerSnapshotReads()} turns it off.
     */
    private boolean lazySnapshotReads = true;

    /**
     * The questions about one field that a row could not answer from its columns, by question.
     *
     * <p>Each is a row an older build wrote, asked about by this one: the answer came out of the blob, and
     * for every question but {@code branch} that meant decoding the whole version. Seeded with every question
     * at zero, so a scrape shows the series from boot and "none yet" reads differently from "not measured".
     * See {@link #fillColumns} for why the count falls back to zero in practice.
     */
    private final Map<String, java.util.concurrent.atomic.LongAdder> blobFallbacks = Map.of(
            FALLBACK_HEADER, new java.util.concurrent.atomic.LongAdder(),
            FALLBACK_STATE_DIGEST, new java.util.concurrent.atomic.LongAdder(),
            FALLBACK_HAS_SNAPSHOT, new java.util.concurrent.atomic.LongAdder(),
            FALLBACK_BRANCH, new java.util.concurrent.atomic.LongAdder());

    /** The {@link #blobFallbacks()} question {@link #headerOf} asks. */
    public static final String FALLBACK_HEADER = "header";
    /** The {@link #blobFallbacks()} question {@link #stateDigestOf} asks. */
    public static final String FALLBACK_STATE_DIGEST = "state-digest";
    /** The {@link #blobFallbacks()} question {@link #carriesSnapshot} asks. */
    public static final String FALLBACK_HAS_SNAPSHOT = "has-snapshot";
    /** The {@link #blobFallbacks()} question {@link #branchOf} asks. */
    public static final String FALLBACK_BRANCH = "branch";

    public JdbcPersistenceProvider(DataSource dataSource) {
        this.dataSource = dataSource;
        init();
    }

    /**
     * Stores each version through {@code codec} instead of plain Java serialization (spec §14.5) — pass
     * an {@link EncryptingVersionCodec} to encrypt at rest, so the {@code data} column holds ciphertext.
     */
    public JdbcPersistenceProvider withCodec(VersionCodec codec) {
        this.codec = codec;
        return this;
    }

    /**
     * Makes a resolve materialise its base snapshot the way every build before ADR 0017 did.
     *
     * <h2>Why there is a switch at all, and why it is not a feature flag</h2>
     *
     * <p>Reading a project out of bytes is the deepest change this store has had: {@code resolve} hands back a
     * different implementation of {@code Project} to every caller — merge, conformance, checkout, the digest, the
     * torture harness. The contract says they cannot tell, and {@code ProjectContract} is what holds that; but a
     * claim that broad wants a way to be checked rather than only asserted. <b>This switch exists because the
     * measurement needs two arms</b>: "the lazy path holds the overlay and the eager path holds the project" is
     * not a statement you can make by running one of them, and ADR 0017 §8's phase 7 is finished only when the
     * two are compared. It is also the way back if something downstream turns out to depend on the old
     * implementation, which is exactly what the torture oracle's {@code equals} did.
     *
     * <p>It is <b>not</b> a long-lived configuration knob, and should not become one: two live paths through a
     * storage layer is two things to keep right, and the one nobody selects is the one that rots. Both arms are
     * exercised by {@code TheLazyAndEagerArmsAreComparedTest} so that neither can quietly stop working, and the
     * switch should be removed once the lazy path has run against a real import.
     */
    public JdbcPersistenceProvider withEagerSnapshotReads() {
        this.lazySnapshotReads = false;
        return this;
    }

    /** Whether this provider will answer {@link #lazySnapshotAt}. */
    public boolean readsSnapshotsLazily() {
        return lazySnapshotReads;
    }

    /**
     * Enables lazy, in-place format migration on read: when a version blob is read in a superseded on-disk form
     * (see {@link VersionCodec#shouldReencode}), it is re-encoded through the current codec and rewritten to its
     * row as a best-effort side effect — the read never fails if the rewrite does. This spreads the cost of a
     * format upgrade across ordinary reads, complementing the eager {@link #reencode} pass. Off by default so
     * reads stay read-only unless a store opts in (e.g. it should stay off against a read replica).
     */
    public JdbcPersistenceProvider withReencodeOnRead() {
        this.reencodeOnRead = true;
        return this;
    }

    private void init() {
        VellumSchema.ensure(dataSource, "projects", "versions", "branches",
                "catalog_blobs", "catalog_ns_uris", "version_numbers");
    }

    @Override
    public boolean hasProject(String projectId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT 1 FROM projects WHERE id = ?")) {
            ps.setString(1, projectId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw fail("hasProject", e);
        }
    }

    @Override
    public List<String> projectIds() {
        List<String> ids = new ArrayList<>();
        query("SELECT id FROM projects", ps -> {
        }, rs -> ids.add(rs.getString(1)));
        return ids;
    }

    /** Empty for a project shared by a node older than the column. */
    @Override
    public String incarnationOf(String projectId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT incarnation FROM projects WHERE id = ?")) {
            ps.setString(1, projectId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                String incarnation = rs.getString(1);
                return incarnation == null ? "" : incarnation;
            }
        } catch (SQLException e) {
            throw fail("incarnationOf", e);
        }
    }

    @Override
    public void createProject(String projectId, Version root) {
        if (hasProject(projectId)) {
            throw AlreadyExistsException.project(projectId);
        }
        try (Connection c = dataSource.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO projects (id, incarnation) VALUES (?, ?)")) {
                ps.setString(1, projectId);
                ps.setString(2, java.util.UUID.randomUUID().toString());
                ps.executeUpdate();
            }
            insertVersion(c, projectId, root);
            insertBranch(c, projectId, root.branch(), root.id().value());
        } catch (SQLException e) {
            throw fail("createProject", e);
        }
    }

    @Override
    public void setMetamodel(String projectId, String metamodelId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("UPDATE projects SET metamodel = ? WHERE id = ?")) {
            ps.setString(1, metamodelId);
            ps.setString(2, projectId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw fail("setMetamodel", e);
        }
    }

    @Override
    public java.util.Optional<String> metamodel(String projectId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT metamodel FROM projects WHERE id = ?")) {
            ps.setString(1, projectId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? java.util.Optional.ofNullable(rs.getString(1)) : java.util.Optional.empty();
            }
        } catch (SQLException e) {
            throw fail("metamodel", e);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>In {@code versions.metamodel} (V17), beside the row's blob and not in it. An UPDATE after the INSERT,
     * not part of it: the engine records the id inside the same write lock as the append, but a node that dies
     * between the two leaves the column null, which reads as unknown — the same thing an older node's row reads
     * as, and never a wrong metamodel.
     */
    @Override
    public void setVersionMetamodel(String projectId, VersionId id, String metamodelId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE versions SET metamodel = ? WHERE project = ? AND id = ?")) {
            ps.setString(1, metamodelId);
            ps.setString(2, projectId);
            ps.setString(3, id.value());
            if (ps.executeUpdate() == 0) {
                throw new IllegalArgumentException("no such version: " + id + " in " + projectId);
            }
        } catch (SQLException e) {
            throw fail("setVersionMetamodel", e);
        }
    }

    @Override
    public java.util.Optional<String> versionMetamodel(String projectId, VersionId id) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT metamodel FROM versions WHERE project = ? AND id = ?")) {
            ps.setString(1, projectId);
            ps.setString(2, id.value());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? java.util.Optional.ofNullable(rs.getString(1)) : java.util.Optional.empty();
            }
        } catch (SQLException e) {
            throw fail("versionMetamodel", e);
        }
    }

    @Override
    public java.util.Map<String, String> versionMetamodels(String projectId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT id, metamodel FROM versions WHERE project = ? AND metamodel IS NOT NULL")) {
            ps.setString(1, projectId);
            java.util.Map<String, String> recorded = new java.util.LinkedHashMap<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    recorded.put(rs.getString(1), rs.getString(2));
                }
            }
            return recorded;
        } catch (SQLException e) {
            throw fail("versionMetamodels", e);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>In {@code versions.committed_by} (V18), beside the blob. One conditional UPDATE ({@code committed_by IS
     * NULL}), so "first record wins" holds across nodes without a read-then-write: a retry on another node that
     * reaches the same version changes nothing.
     */
    @Override
    public void recordVersionCommitter(String projectId, VersionId id, String username) {
        if (username == null) {
            return;
        }
        try (Connection c = dataSource.getConnection();
             PreparedStatement exists = c.prepareStatement(
                     "SELECT 1 FROM versions WHERE project = ? AND id = ?");
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE versions SET committed_by = ? WHERE project = ? AND id = ? AND committed_by IS NULL")) {
            ps.setString(1, username);
            ps.setString(2, projectId);
            ps.setString(3, id.value());
            if (ps.executeUpdate() == 0) {
                exists.setString(1, projectId);
                exists.setString(2, id.value());
                try (ResultSet rs = exists.executeQuery()) {
                    if (!rs.next()) {
                        throw new IllegalArgumentException("no such version: " + id + " in " + projectId);
                    }
                }
            }
        } catch (SQLException e) {
            throw fail("recordVersionCommitter", e);
        }
    }

    @Override
    public java.util.Map<String, String> versionCommitters(String projectId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT id, committed_by FROM versions WHERE project = ? AND committed_by IS NOT NULL")) {
            ps.setString(1, projectId);
            java.util.Map<String, String> recorded = new java.util.LinkedHashMap<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    recorded.put(rs.getString(1), rs.getString(2));
                }
            }
            return recorded;
        } catch (SQLException e) {
            throw fail("versionCommitters", e);
        }
    }

    @Override
    public String versionCommitter(String projectId, VersionId id) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT committed_by FROM versions WHERE project = ? AND id = ?")) {
            ps.setString(1, projectId);
            ps.setString(2, id.value());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            throw fail("versionCommitter", e);
        }
    }

    /** {@inheritDoc} <p>One statement, so a version committed meanwhile is either recorded by it or not seen. */
    @Override
    public int recordUnrecordedVersionMetamodels(String projectId, String metamodelId) {
        if (metamodelId == null) {
            return 0;
        }
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE versions SET metamodel = ? WHERE project = ? AND metamodel IS NULL")) {
            ps.setString(1, metamodelId);
            ps.setString(2, projectId);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw fail("recordUnrecordedVersionMetamodels", e);
        }
    }

    @Override
    public void setContentType(String projectId, String contentType) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("UPDATE projects SET content_type = ? WHERE id = ?")) {
            ps.setString(1, contentType);
            ps.setString(2, projectId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw fail("setContentType", e);
        }
    }

    @Override
    public java.util.Optional<String> contentType(String projectId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT content_type FROM projects WHERE id = ?")) {
            ps.setString(1, projectId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? java.util.Optional.ofNullable(rs.getString(1)) : java.util.Optional.empty();
            }
        } catch (SQLException e) {
            throw fail("contentType", e);
        }
    }

    @Override
    public void setContainment(String projectId, String containmentFeatures) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("UPDATE projects SET containment = ? WHERE id = ?")) {
            ps.setString(1, containmentFeatures);
            ps.setString(2, projectId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw fail("setContainment", e);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>One statement, which is the whole point: the two columns change together or not at all, so no reader
     * and no commit can observe a half-published declaration. The interface's default does it in two calls and
     * says why that is not good enough.
     */
    @Override
    public void setDeclaration(String projectId, String containmentFeatures, String fragmentingFeatures) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE projects SET containment = ?, fragmenting = ? WHERE id = ?")) {
            ps.setString(1, containmentFeatures);
            ps.setString(2, fragmentingFeatures);
            ps.setString(3, projectId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw fail("setDeclaration", e);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>One statement, for the other half of {@link #setDeclaration}'s reason: an atomic write does not make a
     * reader safe, because two separate {@code SELECT}s straddle the commit between them.
     */
    @Override
    public java.util.Optional<Declaration> declaration(String projectId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT containment, fragmenting FROM projects WHERE id = ?")) {
            ps.setString(1, projectId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return java.util.Optional.empty();
                }
                String containmentFeatures = blankToNull(rs.getString(1));
                String fragmentingFeatures = blankToNull(rs.getString(2));
                return containmentFeatures == null || fragmentingFeatures == null
                        ? java.util.Optional.empty()
                        : java.util.Optional.of(new Declaration(containmentFeatures, fragmentingFeatures));
            }
        } catch (SQLException e) {
            throw fail("declaration", e);
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    @Override
    public void setFragmenting(String projectId, String fragmentingFeatures) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("UPDATE projects SET fragmenting = ? WHERE id = ?")) {
            ps.setString(1, fragmentingFeatures);
            ps.setString(2, projectId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw fail("setFragmenting", e);
        }
    }

    @Override
    public java.util.Optional<String> fragmenting(String projectId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT fragmenting FROM projects WHERE id = ?")) {
            ps.setString(1, projectId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? java.util.Optional.ofNullable(rs.getString(1)) : java.util.Optional.empty();
            }
        } catch (SQLException e) {
            throw fail("fragmenting", e);
        }
    }

    @Override
    public java.util.Optional<String> containment(String projectId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT containment FROM projects WHERE id = ?")) {
            ps.setString(1, projectId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? java.util.Optional.ofNullable(rs.getString(1)) : java.util.Optional.empty();
            }
        } catch (SQLException e) {
            throw fail("contentType", e);
        }
    }

    @Override
    public void setConformanceWatermark(String projectId, String versionId, String proof) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE projects SET conformant_version = ?, conformant_proof = ? WHERE id = ?")) {
            ps.setString(1, versionId);
            ps.setString(2, proof);
            ps.setString(3, projectId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw fail("setConformanceWatermark", e);
        }
    }

    @Override
    public java.util.Optional<String[]> conformanceWatermark(String projectId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT conformant_version, conformant_proof FROM projects WHERE id = ?")) {
            ps.setString(1, projectId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return java.util.Optional.empty();
                }
                String version = rs.getString(1);
                String proof = rs.getString(2);
                // Both halves or neither: a row with one of them is a watermark that cannot be checked, and an
                // unverifiable proof must read as absent rather than as true.
                return version == null || proof == null
                        ? java.util.Optional.empty() : java.util.Optional.of(new String[] {version, proof});
            }
        } catch (SQLException e) {
            throw fail("conformanceWatermark", e);
        }
    }

    @Override
    public void clearConformanceWatermark(String projectId) {
        setConformanceWatermark(projectId, null, null);
    }

    @Override
    public void append(String projectId, Version version) {
        try (Connection c = dataSource.getConnection()) {
            insertVersion(c, projectId, version);
        } catch (SQLException e) {
            throw fail("append", e);
        }
    }

    @Override
    public void remove(String projectId, VersionId id) {
        inTransaction("remove", c -> {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM versions WHERE project = ? AND id = ?")) {
                ps.setString(1, projectId);
                ps.setString(2, id.value());
                numbersAhead(c, projectId, ps.executeUpdate()); // absent row → 0 rows affected → no-op
            }
        });
    }

    @Override
    public void deleteProject(String projectId) {
        inTransaction("deleteProject", c -> {
            numbersAhead(c, projectId, deleteFrom(c, "DELETE FROM versions WHERE project = ?", projectId));
            deleteFrom(c, "DELETE FROM branches WHERE project = ?", projectId);
            deleteFrom(c, "DELETE FROM projects WHERE id = ?", projectId);
        });
    }

    /** How many rows went; absent rows are 0, a no-op. */
    private static int deleteFrom(Connection c, String sql, String key) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, key);
            return ps.executeUpdate();
        }
    }

    private interface Statements {
        void run(Connection c) throws SQLException;
    }

    private void inTransaction(String what, Statements statements) {
        try (Connection c = dataSource.getConnection()) {
            boolean autoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                statements.run(c);
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw fail(what, e);
        }
    }

    /** Puts a project's version numbers {@code more} further ahead of the count of its versions. */
    private static void numbersAhead(Connection c, String projectId, int more) throws SQLException {
        if (more == 0) {
            return;
        }
        try (PreparedStatement ps = c.prepareStatement("UPDATE version_numbers SET ahead = ahead + ? WHERE project = ?")) {
            ps.setInt(1, more);
            ps.setString(2, projectId);
            if (ps.executeUpdate() > 0) {
                return;
            }
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO version_numbers (project, ahead) VALUES (?, ?)")) {
            ps.setString(1, projectId);
            ps.setInt(2, more);
            ps.executeUpdate();
        }
    }

    /** One version's stored bytes, or {@code IllegalArgumentException} if the project has no such version. */
    /** A nullable id column as a {@link VersionId}: {@code previous} is null for the root, {@code mergedFrom} unless merged. */
    private static VersionId versionId(String value) {
        return value == null ? null : VersionId.of(value);
    }

    private byte[] blobOf(String projectId, VersionId id) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT data FROM versions WHERE project = ? AND id = ?")) {
            ps.setString(1, projectId);
            ps.setString(2, id.value());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("no such version: " + id + " in " + projectId);
                }
                return rs.getBytes(1);
            }
        } catch (SQLException e) {
            throw fail("version", e);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p><b>The snapshot comes back over the stored bytes</b> where the codec can do that (ADR 0017 §5.2), so a
     * caller holding this version holds its blob rather than the graph decoded from it. The snapshot cache is
     * the caller that matters: it weighs an entry at the blob's length either way, and only one of the two
     * things it could retain is that size.
     *
     * <p><b>Two cases materialise instead</b>, and they are the same two the lazy snapshot read already
     * refuses for:
     *
     * <ul>
     *   <li><b>A pending re-encode.</b> The upgrade below rewrites this row from the version just read, and a
     *       blob-backed project's unchanged elements are copied forward out of the <em>old</em> bytes — so a
     *       lazy read here would write the superseded framing into the new blob. Laziness yields to a pending
     *       migration, which is the rule {@link #lazySnapshotAt} states in the same words.</li>
     *   <li><b>The eager opt-out.</b> {@link #withEagerSnapshotReads()} is documented as the way back if
     *       something downstream depends on the materialised implementation. A switch that left this path lazy
     *       would not be one.</li>
     * </ul>
     */
    @Override
    public Version version(String projectId, VersionId id) {
        byte[] raw = blobOf(projectId, id);
        boolean migrating = reencodeOnRead && codec.shouldReencode(projectId, raw);
        Version v = migrating || !lazySnapshotReads
                ? codec.decodeMaterialised(projectId, raw)
                : codec.decode(projectId, raw);
        if (migrating) {
            rewriteOnRead(projectId, List.of(id.value()), List.of(codec.encode(projectId, v)));
        }
        return v;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Through the codec, which answers on the interface rather than being asked what class it is: an
     * {@code instanceof BinaryVersionCodec} here would have made an encrypted repository fall back to the full
     * decode silently, because the encrypting codec is a wrapper and not that class.
     *
     * <p><b>No re-encode on read here</b>, unlike {@link #version}. Rewriting a blob needs the whole version to
     * write back, which is precisely what this method declines to build — so a metadata read that also upgraded
     * the format would defeat its own purpose, one version at a time, on the path that reads the most of them.
     * The upgrade still happens on every real read; a history listing is not one.
     */
    @Override
    public Version versionMetadata(String projectId, VersionId id) {
        Version prefix = metadataFromPrefix(projectId, id);
        if (prefix != null) {
            return prefix;
        }
        byte[] raw = blobOf(projectId, id);
        return codec.metadataOf(projectId, raw);
    }

    /**
     * The same answer without fetching the snapshot, or {@code null} when these bytes cannot give it.
     *
     * <p><b>D-290 removed one of two costs, and this is the other one.</b> It stopped a history listing
     * <em>returning</em> every version's project; {@link #versionMetadata} above still <em>fetched</em> every
     * version's project to do it, because {@code rs.getBytes} materialises the whole column. That is the same
     * cost, and the same sentence, as D-207's — "a 650 MB project crossed the JDBC boundary to answer a question
     * about a string" — arriving by a second route, three changes later, on the path that reads the most blobs
     * there are.
     *
     * <p>So the row is read the way {@code headerOf} reads it. Five scalars give the id, branch, sequence, links
     * and chain; {@code data} is bound as a <em>stream</em> and handed to {@link VersionCodec#changePackageOf},
     * which stops at the {@code hasSnapshot} boolean. On H2, where V13 moved this column out of the row, the
     * snapshot's bytes are never read from the store at all. On PostgreSQL a {@code BYTEA} is already assembled
     * by the server before the driver sees it, so there the win is the decode and not the fetch — which is
     * still the 855,734 elements per version that {@code metadataOf} has to walk to reach the chain behind them.
     *
     * <p>One statement, not two: the scalars and the stream come out of the same {@code ResultSet}, and the
     * stream is consumed before it is closed. Both halves of a row are therefore from the same read, so there is
     * no window in which the header and the change package could come from different versions.
     *
     * <p><b>Null is the fallback signal, and there are three ways to get it.</b> A row written before D-207 has
     * a null {@code branch} — the sentinel that method documents — and its chain and sequence are not in columns
     * at all. A codec that cannot read a prefix (the encrypting one, or a legacy Java-serialized blob under the
     * binary codec) returns empty. And a {@code SQLException} on the stream is not special-cased, because a
     * failed read here is a failed read. In every case the caller is left on the whole-array path it used
     * before, which is correct and only costs what it always cost.
     *
     * <p>Deliberately not read-repairing, for the reason {@link #versionMetadata}, {@code headerOf} and
     * {@code branchOf} all give: rewriting a row needs the whole version, and this read declines to build one.
     */
    private Version metadataFromPrefix(String projectId, VersionId id) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT branch, seq, prev, merged_from, history_chain, data FROM versions "
                             + "WHERE project = ? AND id = ?")) {
            ps.setString(1, projectId);
            ps.setString(2, id.value());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("no such version: " + id + " in " + projectId);
                }
                String branch = rs.getString(1);
                if (branch == null) {
                    return null; // a row written before the header columns; its sequence and chain are only in the blob
                }
                long seq = rs.getLong(2);
                VersionId previous = versionId(rs.getString(3));
                VersionId mergedFrom = versionId(rs.getString(4));
                String historyChain = rs.getString(5);
                try (java.io.InputStream data = rs.getBinaryStream(6)) {
                    if (data == null) {
                        return null;
                    }
                    java.util.Optional<com.humanfactor.emf.repository.change.ChangePackage> changes =
                            codec.changePackageOf(projectId, data);
                    if (changes.isEmpty()) {
                        return null; // this codec cannot read a prefix of its own bytes
                    }
                    return new Version(id, branch, (int) seq, previous, mergedFrom, changes.get(), null,
                            historyChain);
                }
            }
        } catch (SQLException e) {
            throw fail("versionMetadata", e);
        } catch (IOException e) {
            throw new PersistenceException("read version metadata from a prefix of " + id
                    + " in " + projectId, e);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>Answers only for the binary codec, by asking the field rather than a flag: an encrypting codec wraps
     * this one, and its bytes are not the format the index understands, so the {@code instanceof} is the check
     * that cannot go stale when the wiring changes.
     *
     * <p>Answers empty when {@link #withEagerSnapshotReads()} has turned it off, which is how the eager arm of the
     * comparison is obtained: the engine's probe then misses and it resolves as every build before ADR 0017 did.
     *
     * <p><b>Deliberately not read-repairing, and therefore declining a row that needs repair.</b>
     * {@code reencodeOnRead} upgrades a row's format when a read decodes it, and this read does not decode the
     * snapshot — so where that key is set and the blob is in a superseded format, this answers empty and lets
     * the eager path do both. It has to: once the snapshot cache began serving lazy reads, "the next full read
     * still upgrades" stopped being true of a project whose reads are all resolves, and a format rollout
     * converged on nothing. {@code TunableSettingsWiringTest} is what caught that.
     *
     * <p><b>Not cached here, and deliberately so</b>: this read is a fresh {@code SELECT data} whose
     * {@code rs.getBytes} materialises the whole BYTEA, so serving it per resolve is a blob fetch each time —
     * on a remote store, the whole snapshot over the wire. {@code WhatAResolveCostsByProviderTest} measured
     * that at 2 to 18 times the cached path's time with H2 in process, so with the I/O free.
     *
     * <p><b>It is cached one level up instead.</b> {@code CachingPersistenceProvider} holds the blob and builds
     * the lazy snapshot over the cached bytes, so a resolve pays neither this fetch nor the materialisation the
     * eager path costs. That is new as of 2026-10-15: until then the decorator did not implement
     * {@link LazySnapshotReads} at all, and because the engine probes the outermost provider, a cache in front
     * of this store made the lazy read <em>unreachable</em> — every resolve materialised the project, in the
     * default configuration. {@code WhichPathAResolveTakesTest} pins which path each provider takes.
     */
    @Override
    public java.util.Optional<com.humanfactor.emf.repository.version.Snapshot> lazySnapshotAt(
            String projectId, VersionId id) {
        if (!lazySnapshotReads) {
            return java.util.Optional.empty();
        }
        byte[] blob = blobOf(projectId, id);
        if (reencodeOnRead && codec.shouldReencode(projectId, blob)) {
            // LAZINESS YIELDS TO A PENDING MIGRATION, and this is not a nicety.
            //
            // A lazy read does not decode, and `reencodeOnRead` upgrades a superseded blob only on a read that
            // does. While the cache did not forward this capability that cost nothing: a resolve took the eager
            // path, decoded, and repaired the row on its way through. Once the cache began serving lazy reads,
            // `checkout` stopped decoding — and a format rollout on a resolve-heavy project converged on
            // nothing, silently, with every test green but one.
            //
            // So an old-format blob declines the lazy path and lets the eager one upgrade it. That costs a
            // materialisation on the first read of each stale row and nothing afterwards, which is the whole
            // bargain `reencodeOnRead` already makes: spread a migration across ordinary reads. The key is off
            // by default, so a deployment that has not opted into the rollout never pays it.
            return java.util.Optional.empty();
        }
        // Asked of the codec, not inferred from its class. Naming BinaryVersionCodec here is what made
        // partition-scoped reads unavailable on every `vellum.encryption-at-rest` node: the encrypting codec
        // decrypts and delegates, so it can answer, and the type check said otherwise for every project at
        // every interval. See VersionCodec#lazySnapshot.
        return codec.lazySnapshot(projectId, blob);
    }

    /**
     * The header, from the row's own columns, with no blob fetched at all (D-207).
     *
     * <p>Six scalars out of a {@code SELECT}. The predecessor of this method read the branch out of the blob's
     * leading bytes, which skipped the <em>decode</em> and still paid the <em>fetch</em> — {@code rs.getBytes}
     * materialises the whole BYTEA, so a 650 MB project crossed the JDBC boundary to answer a question about a
     * string. D-230 removed one of those two costs; this removes both.
     *
     * <p><b>A null {@code branch} means the row predates the columns, not that it has no branch.</b> Every
     * version has one, and the column is written in the same INSERT as the blob, so null can only mean a row
     * written by an older build. Those fall back to the blob, so there is no window during which an upgraded
     * database answers wrong. {@code history_chain} is genuinely nullable (a version written before chains
     * existed has none), so it cannot serve as the sentinel and {@code branch} does.
     *
     * <p>A row read from its columns is not touched. A row that falls back is decoded, and {@link #fromTheBlob}
     * writes its columns from that decode, so it falls back once (Sonoteca D-1034).
     */
    @Override
    public VersionHeader headerOf(String projectId, VersionId id) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT branch, seq, prev, merged_from, history_chain FROM versions "
                             + "WHERE project = ? AND id = ?")) {
            ps.setString(1, projectId);
            ps.setString(2, id.value());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("no such version: " + id + " in " + projectId);
                }
                String branch = rs.getString(1);
                if (branch != null) {
                    long seq = rs.getLong(2);
                    return new VersionHeader(id, branch, (int) seq, versionId(rs.getString(3)),
                            versionId(rs.getString(4)), rs.getString(5));
                }
            }
        } catch (SQLException e) {
            throw fail("headerOf", e);
        }
        return VersionHeader.of(fromTheBlob(FALLBACK_HEADER, projectId, id));
    }

    /**
     * The version of a row whose columns could not answer {@code question}, decoded, with the row's null columns
     * filled from it.
     *
     * <p>Decodes, because a row written before the columns existed has nowhere else to answer from: the sequence
     * and the history chain are not reachable from the blob's leading bytes, and the digest is written after the
     * whole snapshot. That is what every build before the columns paid on every such question.
     *
     * <p><b>It used to stop there, and the cost never stopped.</b> Every column's note said an old row pays "once,
     * and stops as soon as it is rewritten", but no write ever touched these columns again: the INSERT is the only
     * statement that sets them, and {@code reencodeOnRead} rewrites {@code data} alone. So a store upgraded across
     * V16 answered its root's digest out of the snapshot on every question for good, and the root is the version
     * every kept copy's lineage asks about: 1.4 s a question at 628,146 elements, four a resume (Sonoteca D-1034).
     * Now the decode this method has to do anyway is written back, and the next question reads a column.
     */
    private Version fromTheBlob(String question, String projectId, VersionId id) {
        blobFallbacks.get(question).increment();
        Version version = version(projectId, id);
        fillColumns(projectId, version);
        return version;
    }

    /**
     * Writes the header columns of a row an older build wrote, from {@code version}, which is that row decoded.
     *
     * <p>The same seven values the INSERT writes, from the same accessors of the same version, so a filled row is
     * the row this build would have written. Only a row with a column still unwritten is touched: {@code branch}
     * null is D-207's sentinel, {@code has_snapshot} null is V11's, and a null {@code state_digest} on a row that
     * carries a snapshot is V16's.
     *
     * <p><b>Best effort, as {@link #rewriteOnRead} is.</b> The caller already has its answer from the blob, so a
     * failed write is swallowed and the next question decodes again. It cannot write a wrong value: every one is
     * a copy of what the blob says, the blob of a stored version does not change, and two nodes filling one row
     * write the same bytes. An older node ignores the columns, so a rolling upgrade is unaffected.
     *
     * <p>Not a schema migration, though it is one in effect. Filling these columns means decoding the blob, and
     * on an encrypting store only this provider's codec can: a {@code Migration} is handed a connection and
     * nothing else. Filling on the first question also costs a node's boot nothing, where a pass over every old
     * row would decode the whole history before the first request.
     */
    private void fillColumns(String projectId, Version version) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE versions SET seq = ?, branch = ?, prev = ?, merged_from = ?, history_chain = ?, "
                             + "has_snapshot = ?, state_digest = ? WHERE project = ? AND id = ? "
                             + "AND (branch IS NULL OR has_snapshot IS NULL "
                             + "OR (state_digest IS NULL AND has_snapshot = TRUE))")) {
            ps.setLong(1, version.sequence());
            ps.setString(2, version.branch());
            ps.setString(3, version.previous() == null ? null : version.previous().value());
            ps.setString(4, version.mergedFrom() == null ? null : version.mergedFrom().value());
            ps.setString(5, version.historyChain());
            ps.setBoolean(6, version.hasSnapshot());
            ps.setString(7, version.stateDigest());
            ps.setString(8, projectId);
            ps.setString(9, version.id().value());
            ps.executeUpdate();
        } catch (SQLException e) {
            // best effort -- the answer came from the blob, and an unfilled row only asks the blob again
        }
    }

    /**
     * How many questions about one field each fell back to the blob since this provider was built, by question:
     * {@link #FALLBACK_HEADER}, {@link #FALLBACK_STATE_DIGEST}, {@link #FALLBACK_HAS_SNAPSHOT} and
     * {@link #FALLBACK_BRANCH}. A rising count is old rows being asked about; since the first question fills a
     * row, it should rise once per old row and stop, and one that keeps rising is a fill that is not landing.
     */
    public Map<String, Long> blobFallbacks() {
        Map<String, Long> out = new java.util.TreeMap<>();
        blobFallbacks.forEach((question, count) -> out.put(question, count.sum()));
        return out;
    }

    /**
     * The branch, from the row's column, or from the blob's leading bytes when the column is not there yet.
     *
     * <p>Not simply {@code headerOf(...).branch()}: on a row without the columns that would decode the whole
     * blob, and this question can be answered from its first two fields. So the fallback here is the narrower
     * one the codec already has — the header sniff D-230 added — rather than the full decode {@link #headerOf}
     * has to fall back to for the sequence and the chain.
     */
    @Override
    public String branchOf(String projectId, VersionId id) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT branch FROM versions WHERE project = ? AND id = ?")) {
            ps.setString(1, projectId);
            ps.setString(2, id.value());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("no such version: " + id + " in " + projectId);
                }
                String branch = rs.getString(1);
                if (branch != null) {
                    return branch;
                }
                // The header sniff, not a decode, so there is nothing whole to fill the row from: counted, and
                // the row is filled by the first question that does decode it.
                blobFallbacks.get(FALLBACK_BRANCH).increment();
                return codec.branchOf(projectId, blobOf(projectId, id));
            }
        } catch (SQLException e) {
            throw fail("branchOf", e);
        }
    }

    /**
     * Whether a version carries a snapshot, from its column, or by decoding when the column is not there yet
     * (ADR 0017 phase 8).
     *
     * <p>This is the read that makes the resolve's walk lazy. Without it the walk asks {@code version(...)} of
     * every candidate, and the candidate it stops on is by definition the one carrying the snapshot — so the
     * walk materialised the whole project to discover that it did not have to.
     *
     * <p><b>{@code null} is the sentinel and {@code false} is an answer</b>, which is the one way this column
     * differs from the five D-207 added. {@code rs.getBoolean} cannot tell them apart — it returns false for
     * SQL NULL — so this reads the object and asks {@code wasNull}. Getting that wrong would be invisible on a
     * fresh database and wrong on every upgraded one, in the quiet direction: a row whose snapshot the walk
     * then skipped, resolving from an ancestor and replaying further than it needed to. Still correct, still
     * slower, and only the no-longer-lazy path would show it.
     *
     * <p>A row with the column null is decoded once, and {@link #fromTheBlob} fills its columns from that decode
     * (Sonoteca D-1034). Before that, it paid the decode on every question, for good.
     */
    @Override
    public boolean carriesSnapshot(String projectId, VersionId id) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT has_snapshot FROM versions WHERE project = ? AND id = ?")) {
            ps.setString(1, projectId);
            ps.setString(2, id.value());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("no such version: " + id + " in " + projectId);
                }
                boolean stored = rs.getBoolean(1);
                if (!rs.wasNull()) {
                    return stored;
                }
            }
        } catch (SQLException e) {
            throw fail("carriesSnapshot", e);
        }
        return fromTheBlob(FALLBACK_HAS_SNAPSHOT, projectId, id).hasSnapshot(); // written before the column
    }

    /**
     * The digest from its column, or out of the blob for a row the column cannot speak for (Sonoteca D-1027).
     *
     * <p>Three answers from two columns, for the reason {@link #carriesSnapshot} has its sentinel:
     * <ul>
     *   <li>{@code has_snapshot} false: no snapshot, so no digest, and this build wrote that down;
     *   <li>{@code state_digest} present: the digest, copied from the version in the INSERT that wrote the blob;
     *   <li>anything else is a row written before one of the columns existed, or a snapshot that genuinely has
     *       no digest (one restored from a blob older than digests), and the blob answers. That costs a decode,
     *       and never gives a different answer.
     * </ul>
     * A row that falls back has its columns filled from that decode by {@link #fromTheBlob}, so the next question
     * reads the column (Sonoteca D-1034). A snapshot with no digest still falls back each time: its column stays
     * null because the blob's answer is null.
     */
    @Override
    public String stateDigestOf(String projectId, VersionId id) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT has_snapshot, state_digest FROM versions WHERE project = ? AND id = ?")) {
            ps.setString(1, projectId);
            ps.setString(2, id.value());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("no such version: " + id + " in " + projectId);
                }
                boolean hasSnapshot = rs.getBoolean(1);
                boolean known = !rs.wasNull();
                String digest = rs.getString(2);
                if (known && !hasSnapshot) {
                    return null;
                }
                if (digest != null) {
                    return digest;
                }
            }
        } catch (SQLException e) {
            throw fail("stateDigestOf", e);
        }
        return fromTheBlob(FALLBACK_STATE_DIGEST, projectId, id).stateDigest();
    }

    @Override
    public List<Version> versions(String projectId) {
        List<Version> out = new ArrayList<>();
        List<String> staleIds = new ArrayList<>();
        List<byte[]> staleData = new ArrayList<>();
        query("SELECT data FROM versions WHERE project = ?",
                ps -> ps.setString(1, projectId),
                rs -> {
                    byte[] raw = rs.getBytes(1);
                    Version v = codec.decode(projectId, raw);
                    out.add(v);
                    if (reencodeOnRead && codec.shouldReencode(projectId, raw)) {
                        staleIds.add(v.id().value());
                        staleData.add(codec.encode(projectId, v));
                    }
                });
        rewriteOnRead(projectId, staleIds, staleData);
        return out;
    }

    /**
     * Best-effort in-place upgrade of blobs read in a superseded format. The read has already returned correct
     * data, so a failed rewrite is swallowed — the blob stays in its old (still-decodable) form to be retried on
     * the next read. Rewrites are deterministic and idempotent, so concurrent readers converge on the same bytes.
     */
    private void rewriteOnRead(String projectId, List<String> ids, List<byte[]> data) {
        if (ids.isEmpty()) {
            return;
        }
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE versions SET data = ? WHERE project = ? AND id = ?")) {
            for (int i = 0; i < ids.size(); i++) {
                ps.setBytes(1, data.get(i));
                ps.setString(2, projectId);
                ps.setString(3, ids.get(i));
                ps.addBatch();
            }
            ps.executeBatch();
        } catch (SQLException e) {
            // best-effort read-repair — never fail the read that triggered it
        }
    }

    @Override
    public int versionCount(String projectId) {
        int[] count = {0};
        query("SELECT COUNT(*) FROM versions WHERE project = ?",
                ps -> ps.setString(1, projectId),
                rs -> count[0] = rs.getInt(1));
        return count[0];
    }

    @Override
    public int nextVersionNumber(String projectId) {
        int[] next = {0};
        query("SELECT (SELECT COUNT(*) FROM versions WHERE project = ?)"
                        + " + COALESCE((SELECT ahead FROM version_numbers WHERE project = ?), 0)",
                ps -> {
                    ps.setString(1, projectId);
                    ps.setString(2, projectId);
                },
                rs -> next[0] = rs.getInt(1));
        return next[0];
    }

    @Override
    public VersionId firstVersion(String projectId) {
        // A row from before the header columns has no branch, and its null predecessor says nothing. Its project's first
        // version is v0, which nobody needs to look for.
        VersionId[] first = {null};
        query("SELECT id FROM versions WHERE project = ? AND prev IS NULL AND branch IS NOT NULL",
                ps -> ps.setString(1, projectId),
                rs -> first[0] = VersionId.of(rs.getString(1)));
        return first[0];
    }

    @Override
    public void numberFrom(String projectId, int next) {
        int more = next - nextVersionNumber(projectId);
        inTransaction("numberFrom", c -> numbersAhead(c, projectId, more));
    }

    @Override
    public List<Branch> branches(String projectId) {
        List<Branch> out = new ArrayList<>();
        query("SELECT name, head FROM branches WHERE project = ?",
                ps -> ps.setString(1, projectId),
                rs -> out.add(new Branch(rs.getString(1), VersionId.of(rs.getString(2)))));
        return out;
    }

    @Override
    public Branch branch(String projectId, String name) {
        List<Branch> out = new ArrayList<>();
        query("SELECT name, head FROM branches WHERE project = ? AND name = ?",
                ps -> {
                    ps.setString(1, projectId);
                    ps.setString(2, name);
                },
                rs -> out.add(new Branch(rs.getString(1), VersionId.of(rs.getString(2)))));
        return out.isEmpty() ? null : out.get(0);
    }

    @Override
    public void addBranch(String projectId, Branch branch) {
        try (Connection c = dataSource.getConnection()) {
            insertBranch(c, projectId, branch.name(), branch.head().value());
        } catch (SQLException e) {
            throw fail("addBranch", e);
        }
    }

    @Override
    public void setBranchHead(String projectId, String branchName, VersionId head) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE branches SET head = ? WHERE project = ? AND name = ?")) {
            ps.setString(1, head.value());
            ps.setString(2, projectId);
            ps.setString(3, branchName);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw fail("setBranchHead", e);
        }
    }

    /**
     * Re-encodes every stored version of {@code projectId} through the current {@link VersionCodec} and
     * rewrites it in place (spec §14.5, re-encryption after key rotation). With an
     * {@link EncryptingVersionCodec} this reads each blob under whatever key sealed it and re-seals it under
     * the codec's current key, so once the pass completes the superseded key generation can be retired.
     * Returns the number of versions rewritten.
     */
    public int reencode(String projectId) {
        List<String> ids = new ArrayList<>();
        List<byte[]> fresh = new ArrayList<>();
        query("SELECT id, data FROM versions WHERE project = ?",
                ps -> ps.setString(1, projectId),
                rs -> {
                    ids.add(rs.getString(1));
                    fresh.add(codec.encode(projectId, codec.decode(projectId, rs.getBytes(2))));
                });
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE versions SET data = ? WHERE project = ? AND id = ?")) {
            for (int i = 0; i < ids.size(); i++) {
                ps.setBytes(1, fresh.get(i));
                ps.setString(2, projectId);
                ps.setString(3, ids.get(i));
                ps.addBatch();
            }
            ps.executeBatch();
        } catch (SQLException e) {
            throw fail("reencode", e);
        }
        return ids.size();
    }

    // ---- helpers ---------------------------------------------------------------

    /**
     * The assignment to write with {@code version}'s snapshot, or {@code null} when there is none to write.
     *
     * <h2>This is the commit-path caller, and the only one</h2>
     *
     * Phase 2 of {@code docs/design/addressable-partition-membership.md} established that an assignment must be
     * computed only where a <b>new</b> snapshot is stored: {@code encode}'s other call sites in this class
     * re-encode a <em>decoded historical version</em> during a format migration, where a freshly computed
     * assignment would apply today's declaration to a snapshot written under another one. The measurement then
     * found those same call sites are also the expensive ones — the partitioning walk costs 2.13× the encode
     * over a blob-backed project against 0.41× over a resident one.
     *
     * <p>So this is called from {@link #insertVersion} and nowhere else, and the other paths write no
     * partitioning because they never open a scope rather than because they test a flag.
     *
     * <p>Returns {@code null} unless all three hold: the version carries a snapshot (there is nothing else to
     * partition), the project published a containment declaration, and it published a fragmenting one. A project
     * shared before those existed therefore stores a FORMAT_5 blob with no partitioning, which is exactly the
     * state it should be in — not a wrong assignment, and not a refused write.
     */
    private CurrentPartitioning.Assignment assignmentFor(String projectId, Version version) {
        if (version.snapshot() == null) {
            return null;
        }
        String containmentFeatures = containment(projectId).filter(v -> !v.isBlank()).orElse(null);
        String fragmentingFeatures = fragmenting(projectId).filter(v -> !v.isBlank()).orElse(null);
        if (containmentFeatures == null || fragmentingFeatures == null) {
            return null;
        }
        Set<String> fragmentingSet = CurrentPartitioning.featuresOf(fragmentingFeatures);
        List<Partition> partitions = new ContainmentFragmentingStrategy(
                ContainmentPolicy.of(CurrentPartitioning.featuresOf(containmentFeatures)), fragmentingSet)
                .partition(version.snapshot().stateOwned());

        Map<ModelElementId, ModelElementId> roots = new HashMap<>();
        for (Partition partition : partitions) {
            for (ModelElementId member : partition.members()) {
                roots.put(member, partition.root());
            }
        }
        // The fingerprint is of the declaration and nothing else: it is what a reader compares against the
        // project's current declaration to decide whether this assignment still means anything.
        return new CurrentPartitioning.Assignment(
                CurrentPartitioning.fingerprintOf(containmentFeatures, fragmentingFeatures), roots);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Two lines, because the algorithm is {@link PartitionReads} and shared — this store's only contribution
     * is the two things only it has: the project's current declaration, and a lazy snapshot over the stored
     * bytes. {@code declarationFingerprint} is inherited from the interface, where it sits beside the accessors
     * for the two columns it derives from.
     *
     * <p>Note the ordering. The declaration is fetched <b>before</b> the snapshot, so a project that declared no
     * cut costs one small query rather than a blob load and an index build. Every other refusal needs the blob
     * to discover, and this is the only one that does not.
     */
    @Override
    public java.util.Optional<PartitionRead> readPartition(
            String projectId, com.humanfactor.emf.repository.version.VersionId version, ModelElementId member) {
        String fingerprint = declarationFingerprint(projectId).orElse(null);
        if (fingerprint == null) {
            return java.util.Optional.empty();
        }
        return lazySnapshotAt(projectId, version)
                .flatMap(snapshot -> PartitionReads.of(snapshot, fingerprint, member));
    }

    private void insertVersion(Connection c, String projectId, Version version) throws SQLException {
        // The header columns are written beside the blob, not instead of it (D-207). `data` stays
        // authoritative and these are a denormalised copy, so that the commit path can read a branch name and a
        // history chain without fetching and decoding a project that is hundreds of megabytes. They are set in
        // the same INSERT as the blob they copy, so a row cannot exist with one and not the other.
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO versions (project, id, data, seq, branch, prev, merged_from, history_chain, "
                        + "has_snapshot, state_digest) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, projectId);
            ps.setString(2, version.id().value());
            // The blob, encoded once into a buffer sized exactly and handed over without a copy (D-219,
            // correcting D-216). Two measurements decide the shape of these four lines.
            //
            // `setBytes` and not `setBinaryStream`, because `data` is a BYTEA -- a BINARY VARYING -- and H2
            // given a stream for that column spools it into its own LOB storage and then reads the entire LOB
            // back to build the VARBINARY value. Measured on this statement: 4.14x the blob in allocation at
            // 4 MB and 4.73x at 12 MB, against 1.00x for an array, plus a .mv.db three times the blob because
            // the spool stays in the file. D-216 claimed the opposite from the reasoning that "H2 still
            // materialises one array per row, and that array is H2's business"; it does not, and the cost of
            // that sentence was a client's 2 GB heap, where MAT found 266 MB in H2's background writer and
            // 134 MB in the read-back on top of this buffer's own 195 MB.
            //
            // Sized from `sizeOf` and not from the last blob, because the hint is wrong in exactly the
            // workload that matters. A first import grows the project every commit, so each snapshot is bigger
            // than the one the hint came from and every one paid a growth that holds the old array and the new
            // one at once. `sizeOf` encodes to a counting sink that keeps nothing: 0.4-1.0x the cost of the
            // real encode, about a second on a 490,000-element project, for a buffer that never grows.
            // One scope around sizeOf AND encodeTo. The buffer below is sized from the first and refuses to
            // yield an array that is not exactly full after the second, so an assignment visible to only one of
            // them would store a blob the size computation never saw -- which array() would catch, loudly, but
            // only after the partitioning walk had been paid for twice.
            try (CurrentPartitioning.Scope partitioning =
                         CurrentPartitioning.enter(assignmentFor(projectId, version))) {
            long exact;
            try {
                exact = codec.sizeOf(projectId, version);
            } catch (IOException e) {
                throw new PersistenceException("size version for insert", e);
            }
            if (exact > MAX_BLOB) {
                throw new PersistenceException("version " + version.id().value() + " of project " + projectId
                        + " encodes to " + exact + " bytes, which no single column can hold (the limit is "
                        + MAX_BLOB + "). The project needs more snapshots or fewer elements per version.", null);
            }
            BlobBuffer blob = new BlobBuffer((int) exact);
            try {
                codec.encodeTo(blob, projectId, version);
            } catch (IOException e) {
                throw new PersistenceException("encode version for insert", e);
            }
            // array() refuses a buffer that is not exactly full, so a sizeOf that disagreed with encodeTo
            // fails here loudly rather than storing a blob with zeros on the end -- which would still decode.
            //
            // HOW IT IS BOUND DEPENDS ON THE COLUMN, and getting that backwards is D-216/D-219 exactly.
            // A stream into a VARBINARY column makes H2 spool to LOB storage and read the whole LOB back
            // (9.24x the blob in allocation, a .mv.db 3.97x the data, both re-measured before this was
            // written), which is why D-219 reverted it and why PostgreSQL -- whose BYTEA is already stored
            // out of line -- keeps the array. On H2 the column is now a BLOB (V13), and a stream into a BLOB
            // is simply stored: 1.05x allocated, ~54 MB retained across eight 48 MB inserts against ~418 MB
            // for the array, which is the difference between finishing a 44,400-file import and not.
            if (outOfRow(c)) {
                byte[] array = blob.array();
                ps.setBinaryStream(3, new java.io.ByteArrayInputStream(array), array.length);
            } else {
                ps.setBytes(3, blob.array());
            }
            // seq had no writer at all before this (D-207). The column has been in the schema and in the
            // migration list for some time, holding null on every row of every database this build has ever
            // written — a migrated column nobody filled in, which is the "mechanism with no caller" shape this
            // project keeps finding, one tier down. It is written here because headerOf reads it.
            ps.setLong(4, version.sequence());
            ps.setString(5, version.branch());
            ps.setString(6, version.previous() == null ? null : version.previous().value());
            ps.setString(7, version.mergedFrom() == null ? null : version.mergedFrom().value());
            ps.setString(8, version.historyChain());
            // ADR 0017 phase 8. The one header column whose false is meaningful, which is why it is written
            // here and not derived: a row with has_snapshot = false says "no snapshot, and this build wrote
            // that down", while null says "ask the blob".
            ps.setBoolean(9, version.hasSnapshot());
            // Sonoteca D-1027. The digest is inside the snapshot's part of the blob, after every element, so
            // this copy is what lets a lineage or an update ask for it without decoding the project.
            ps.setString(10, version.stateDigest());
            ps.executeUpdate();
            } // the partitioning scope: closed after the write, so nothing outside this insert inherits it
        }
    }

    /**
     * Does this database hold {@code versions.data} outside the row?
     *
     * <p>True on H2, where V13 made the column a {@code BLOB}; false on PostgreSQL, where {@code BYTEA} is
     * already out of line and there is no {@code BLOB} to move to. Asked of the live connection rather than
     * configured, for the reason {@code VellumSchema.snapshotBytes} gives, and memoized because the answer
     * cannot change under a running provider and a metadata round trip per insert is not free.
     */
    private boolean outOfRow(Connection c) throws SQLException {
        Boolean known = outOfRow;
        if (known == null) {
            known = "BLOB".equals(VellumSchema.snapshotBytes(c));
            outOfRow = known;
        }
        return known;
    }

    private void insertBranch(Connection c, String projectId, String name, String head) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO branches (project, name, head) VALUES (?, ?, ?)")) {
            ps.setString(1, projectId);
            ps.setString(2, name);
            ps.setString(3, head);
            ps.executeUpdate();
        }
    }

    private interface Binder {
        void bind(PreparedStatement ps) throws SQLException;
    }

    private interface RowReader {
        void read(ResultSet rs) throws SQLException;
    }

    private void query(String sql, Binder binder, RowReader reader) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            binder.bind(ps);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    reader.read(rs);
                }
            }
        } catch (SQLException e) {
            throw fail("query", e);
        }
    }

    // ---- the server-wide metamodel catalog (Option B(ii)) ---------------------------------------------------

    /**
     * Publishes {@code ecore} under {@code nsUri}, returning its content hash.
     *
     * <p>These four methods had no implementation here at all. {@code PersistenceProvider} declares them as
     * {@code default}s returning empty, so a durable node accepted a publish, answered {@code ""} instead of a
     * hash, and served nothing back afterwards — with no error at any layer. Every catalog test ran against
     * {@code InMemoryPersistenceProvider}, the one substrate where the feature worked, so nothing was red.
     *
     * <p>Two tables for the reason the in-memory provider uses two maps: bytes are content-addressed and
     * immutable, the namespace pointer is not. Identical bytes republished under a second namespace store once.
     */
    @Override
    public String putCatalogMetamodel(String nsUri, byte[] ecore) {
        String hash = CatalogAddress.of(ecore);
        try (Connection c = dataSource.getConnection()) {
            upsert(c, "catalog_blobs", "hash", "ecore",
                    update -> { update.setBytes(1, ecore); update.setString(2, hash); },
                    insert -> { insert.setString(1, hash); insert.setBytes(2, ecore); });
            upsert(c, "catalog_ns_uris", "ns_uri", "hash",
                    update -> { update.setString(1, hash); update.setString(2, nsUri); },
                    insert -> { insert.setString(1, nsUri); insert.setString(2, hash); });
            return hash;
        } catch (SQLException e) {
            throw fail("putCatalogMetamodel", e);
        }
    }

    /**
     * Upsert into a two-column {@code (key, value)} table, in SQL every engine accepts.
     *
     * <h2>Why not an upsert statement</h2>
     * This was {@code MERGE INTO … KEY (…)}, which is <b>H2-only</b>: PostgreSQL's {@code MERGE} requires
     * {@code USING … ON …} and has no {@code KEY} clause, and SQLite has no {@code MERGE} at all. So the
     * server-wide metamodel catalog — publish a metamodel, resolve it by namespace — could not work on a
     * PostgreSQL deployment, which this repository ships a driver and a build profile for.
     *
     * <p>The obvious replacement, {@code INSERT … ON CONFLICT … DO UPDATE}, is portable across PostgreSQL and
     * SQLite and <em>not</em> across H2 2.x, which accepts {@code ON CONFLICT DO NOTHING} but not the
     * {@code DO UPDATE} form. Standard {@code MERGE … USING} is the reverse: H2 and PostgreSQL 15+, not SQLite.
     * <b>There is no upsert syntax all three accept</b>, which is the whole reason this is written as two
     * statements instead: {@code UPDATE}, and {@code INSERT} only if it matched nothing. That is ANSI SQL with
     * no dialect surface at all, and these tables are a low-traffic catalog rather than the commit path, so the
     * extra round trip costs nothing that matters.
     *
     * <h2>Why it is safe against a concurrent publisher</h2>
     * Two nodes publishing the same key can both see the {@code UPDATE} match nothing and both attempt the
     * {@code INSERT}; one loses on the primary key. The loser re-runs the {@code UPDATE}, which now matches,
     * so the write still lands. Both orderings converge: {@code catalog_blobs} is content-addressed so the
     * racing writers carry identical bytes, and {@code catalog_ns_uris} is a last-writer-wins pointer, which
     * it already was.
     *
     * <h2>Why it is not in {@link VellumSchema}</h2>
     * That file owns DDL and {@code SchemaDialectPortabilityTest} scans it for unportable <em>types</em>. This
     * defect was in DML, in a different file, and was invisible to that scan — see
     * {@code docs/design/adding-a-backend-database.md}.
     */
    private static void upsert(Connection c, String table, String keyColumn, String valueColumn,
                               Binder update, Binder insert) throws SQLException {
        String updateSql = "UPDATE " + table + " SET " + valueColumn + " = ? WHERE " + keyColumn + " = ?";
        String insertSql = "INSERT INTO " + table + " (" + keyColumn + ", " + valueColumn + ") VALUES (?, ?)";
        try (PreparedStatement ps = c.prepareStatement(updateSql)) {
            update.bind(ps);
            if (ps.executeUpdate() > 0) {
                return;
            }
        }
        try (PreparedStatement ps = c.prepareStatement(insertSql)) {
            insert.bind(ps);
            ps.executeUpdate();
        } catch (SQLException e) {
            // Lost the insert race to another publisher of the same key: the row exists now, so update it.
            try (PreparedStatement ps = c.prepareStatement(updateSql)) {
                update.bind(ps);
                if (ps.executeUpdate() == 0) {
                    throw e; // not a race — the insert failed for its own reason
                }
            }
        }
    }

    @Override
    public java.util.Optional<byte[]> catalogMetamodel(String nsUri) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT b.ecore FROM catalog_ns_uris n JOIN catalog_blobs b ON b.hash = n.hash "
                             + "WHERE n.ns_uri = ?")) {
            ps.setString(1, nsUri);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? java.util.Optional.ofNullable(rs.getBytes(1)) : java.util.Optional.empty();
            }
        } catch (SQLException e) {
            throw fail("catalogMetamodel", e);
        }
    }

    @Override
    public java.util.Optional<String> catalogMetamodelHash(String nsUri) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT hash FROM catalog_ns_uris WHERE ns_uri = ?")) {
            ps.setString(1, nsUri);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? java.util.Optional.ofNullable(rs.getString(1)) : java.util.Optional.empty();
            }
        } catch (SQLException e) {
            throw fail("catalogMetamodelHash", e);
        }
    }

    @Override
    public java.util.Set<String> catalogNsUris() {
        java.util.Set<String> uris = new java.util.LinkedHashSet<>();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT ns_uri FROM catalog_ns_uris");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                uris.add(rs.getString(1));
            }
            return uris;
        } catch (SQLException e) {
            throw fail("catalogNsUris", e);
        }
    }

    /**
     * Drops catalog entries for namespaces no project references, then the blobs nothing points at any more.
     *
     * <p>The fifth catalog method, and it had the same hole as the other four: a durable node's retention sweep
     * called it, got the interface default's {@code 0}, and reported having reclaimed nothing — truthfully, since
     * there was nothing stored to reclaim.
     */
    @Override
    public int retainCatalogMetamodels(java.util.Set<String> referencedNsUris) {
        try (Connection c = dataSource.getConnection()) {
            java.util.Set<String> live = new java.util.LinkedHashSet<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT ns_uri, hash FROM catalog_ns_uris");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (referencedNsUris.contains(rs.getString(1))) {
                        live.add(rs.getString(2));
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM catalog_ns_uris WHERE ns_uri = ?")) {
                for (String orphan : catalogNsUris()) {
                    if (!referencedNsUris.contains(orphan)) {
                        ps.setString(1, orphan);
                        ps.addBatch();
                    }
                }
                ps.executeBatch();
            }
            int reclaimed = 0;
            java.util.List<String> hashes = new java.util.ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT hash FROM catalog_blobs");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    hashes.add(rs.getString(1));
                }
            }
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM catalog_blobs WHERE hash = ?")) {
                for (String hash : hashes) {
                    if (!live.contains(hash)) {
                        ps.setString(1, hash);
                        ps.addBatch();
                        reclaimed++;
                    }
                }
                ps.executeBatch();
            }
            return reclaimed;
        } catch (SQLException e) {
            throw fail("retainCatalogMetamodels", e);
        }
    }

    private static PersistenceException fail(String op, SQLException e) {
        return new PersistenceException("jdbc " + op + " failed", e);
    }
}
