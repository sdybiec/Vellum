package com.humanfactor.emf.repository.launch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.server.VersioningEngine;
import com.humanfactor.emf.repository.server.persistence.JdbcPersistenceProvider;
import com.humanfactor.emf.repository.server.persistence.SchemaMigrator;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionHeader;
import com.humanfactor.emf.repository.version.VersionId;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * The {@code versions} table's one-field reads, and the fill of a row an older build wrote, on a <b>real
 * PostgreSQL</b> (Sonoteca D-1035).
 *
 * <p>Every test of the header columns, {@code has_snapshot} and {@code state_digest} ran on H2 only, and D-1034's
 * fill is an {@code UPDATE} whose condition reads two of them: {@code has_snapshot = TRUE} and {@code IS NULL}
 * on a {@code BOOLEAN}. A dialect that compared the boolean differently, or a driver that answered SQL NULL as
 * {@code false}, would leave every old row unfilled with no failure anywhere, because a fill is best effort and
 * swallows its error. So this asserts the fill <em>landed</em>, by reading the columns back.
 *
 * <p>Opt-in and self-skipping, as {@link PostgresStoreIntegrationTest} is: disabled unless {@code POSTGRES_URL}
 * is set, with the driver from the {@code postgres-it} profile. The database outlives a run, so every case works
 * on a project of its own and touches no other rows.
 */
@EnabledIfEnvironmentVariable(named = "POSTGRES_URL", matches = ".+")
class PostgresVersionsStoreTest {

    private static final ModelElementId BOOK = ModelElementId.fromString("book");
    private static final LogMessage LOG = new LogMessage("tester", Instant.EPOCH, "test");

    /** Every column a build before D-207 did not write, for one project. */
    private static final String BEFORE_ANY_COLUMN = "UPDATE versions SET seq = NULL, branch = NULL, prev = NULL, "
            + "merged_from = NULL, history_chain = NULL, has_snapshot = NULL, state_digest = NULL WHERE project = ?";

    private static PooledDataSource pool;

    @BeforeAll
    static void connect() {
        pool = new PooledDataSource(new DriverManagerDataSource(System.getenv("POSTGRES_URL"),
                System.getenv("POSTGRES_USER"), System.getenv("POSTGRES_PASSWORD")), 4, 5_000);
        new SchemaMigrator(pool).migrate();
    }

    @AfterAll
    static void disconnect() {
        if (pool != null) {
            pool.close();
        }
    }

    @Test
    void theColumnsAgreeWithTheBlobAsTheInsertWritesThem() {
        String project = project();
        JdbcPersistenceProvider provider = new JdbcPersistenceProvider(pool);
        Map<VersionId, Version> all = aHistoryWithSnapshotsEveryOtherVersion(provider, project);

        for (Version version : all.values()) {
            assertEquals(VersionHeader.of(version), provider.headerOf(project, version.id()), "header");
            assertEquals(version.hasSnapshot(), provider.carriesSnapshot(project, version.id()), "has_snapshot");
            assertEquals(version.stateDigest(), provider.stateDigestOf(project, version.id()), "digest");
        }
        assertEquals(0L, fallbacks(provider), "a row this build wrote answers from its columns");
    }

    @Test
    void anOldRowIsFilledByItsFirstQuestionAndAnswersWithItsBlobGone() throws SQLException {
        String project = project();
        JdbcPersistenceProvider provider = new JdbcPersistenceProvider(pool);
        Map<VersionId, Version> all = aHistoryWithSnapshotsEveryOtherVersion(provider, project);
        List<List<Object>> asInserted = columns(project);
        execute(BEFORE_ANY_COLUMN, project);

        for (Version version : all.values()) {
            assertEquals(version.stateDigest(), provider.stateDigestOf(project, version.id()), "first ask");
        }
        assertEquals(all.size(), fallbacks(provider), "each old row fell back once");
        assertEquals(asInserted, columns(project), "and was filled with what the INSERT had written");

        execute("UPDATE versions SET data = decode('00', 'hex') WHERE project = ?", project);
        assertThrows(RuntimeException.class, () -> provider.version(project, all.keySet().iterator().next()),
                "the premise: no blob of this project can be read");
        for (Version version : all.values()) {
            assertEquals(VersionHeader.of(version), provider.headerOf(project, version.id()), "header");
            assertEquals(version.hasSnapshot(), provider.carriesSnapshot(project, version.id()), "has_snapshot");
            assertEquals(version.stateDigest(), provider.stateDigestOf(project, version.id()), "digest");
        }
        assertEquals(all.size(), fallbacks(provider), "and nothing after the fill fell back");
    }

    @Test
    void aRowFromBetweenV11AndV16IsFilledTooAndANullBooleanIsNotReadAsFalse() throws SQLException {
        String project = project();
        JdbcPersistenceProvider provider = new JdbcPersistenceProvider(pool);
        Map<VersionId, Version> all = aHistoryWithSnapshotsEveryOtherVersion(provider, project);
        execute("UPDATE versions SET state_digest = NULL, has_snapshot = NULL WHERE project = ?", project);

        int withSnapshot = 0;
        for (Version version : all.values()) {
            assertEquals(version.hasSnapshot(), provider.carriesSnapshot(project, version.id()),
                    "a NULL has_snapshot asks the blob, and is not false: " + version.id());
            if (version.hasSnapshot()) {
                withSnapshot++;
            }
        }
        assertTrue(withSnapshot >= 2 && withSnapshot < all.size(), "the premise: some do and some do not");

        execute("UPDATE versions SET data = decode('00', 'hex') WHERE project = ?", project);
        for (Version version : all.values()) {
            assertEquals(version.stateDigest(), provider.stateDigestOf(project, version.id()),
                    "the digest the has_snapshot question filled: " + version.id());
            if (!version.hasSnapshot()) {
                assertNull(provider.stateDigestOf(project, version.id()));
            }
        }
    }

    @Test
    void aRowWithASnapshotAndNoDigestIsFilledByTheDigestQuestion() throws SQLException {
        // A row written between V11 and V16: has_snapshot set, state_digest not. Only the third clause of the
        // fill's condition selects it, so this is the case that says that clause is the one PostgreSQL runs.
        String project = project();
        JdbcPersistenceProvider provider = new JdbcPersistenceProvider(pool);
        Map<VersionId, Version> all = aHistoryWithSnapshotsEveryOtherVersion(provider, project);
        execute("UPDATE versions SET state_digest = NULL WHERE project = ?", project);

        for (Version version : all.values()) {
            provider.stateDigestOf(project, version.id());
        }
        execute("UPDATE versions SET data = decode('00', 'hex') WHERE project = ?", project);

        for (Version version : all.values()) {
            assertEquals(version.stateDigest(), provider.stateDigestOf(project, version.id()),
                    "the digest of " + version.id() + " from the column the first question filled");
        }
    }

    /**
     * {@code versions.metamodel} (V17) on PostgreSQL: a version's metamodel reads back, a migration's fill records
     * only the rows that had none, and the column is per row, so another project's rows are untouched. The same
     * script runs on H2 in {@code EachVersionKeepsTheMetamodelItWasStoredUnderTest}; this is the dialect check.
     */
    @Test
    void eachVersionsMetamodelIsKeptInItsRowAndOnlyUnrecordedRowsAreFilled() {
        String project = project();
        String other = project();
        JdbcPersistenceProvider provider = new JdbcPersistenceProvider(pool);
        List<VersionId> ids = new ArrayList<>(aHistoryWithSnapshotsEveryOtherVersion(provider, project).keySet());
        aHistoryWithSnapshotsEveryOtherVersion(provider, other);
        assertEquals(Map.of(), provider.versionMetamodels(project), "the engine records none without a metamodel");

        provider.setVersionMetamodel(project, ids.get(1), "urn:b");
        assertEquals(ids.size() - 1, provider.recordUnrecordedVersionMetamodels(project, "urn:a"));

        Map<String, String> expected = new LinkedHashMap<>();
        for (VersionId id : ids) {
            expected.put(id.value(), id.equals(ids.get(1)) ? "urn:b" : "urn:a");
        }
        assertEquals(expected, provider.versionMetamodels(project));
        assertEquals(Map.of(), provider.versionMetamodels(other), "another project's rows are not touched");

        provider.setVersionMetamodel(project, ids.get(1), null);
        assertNull(provider.versionMetamodels(project).get(ids.get(1).value()), "null clears it");
        assertThrows(IllegalArgumentException.class,
                () -> provider.setVersionMetamodel(project, VersionId.of("v999"), "urn:a"), "no such version");
    }

    /**
     * {@code versions.committed_by} (V18) on PostgreSQL: the first record of who committed a version wins — the
     * conditional {@code UPDATE … AND committed_by IS NULL} must not overwrite — and the column is per row, so
     * another project's rows are untouched. The same calls run on H2 in {@code EachVersionRecordsWhoCommittedItTest};
     * this is the dialect check.
     */
    @Test
    void eachVersionsCommitterIsKeptInItsRowAndTheFirstRecordWins() {
        String project = project();
        String other = project();
        JdbcPersistenceProvider provider = new JdbcPersistenceProvider(pool);
        List<VersionId> ids = new ArrayList<>(aHistoryWithSnapshotsEveryOtherVersion(provider, project).keySet());
        aHistoryWithSnapshotsEveryOtherVersion(provider, other);
        assertEquals(Map.of(), provider.versionCommitters(project), "nothing recorded without a session");

        provider.recordVersionCommitter(project, ids.get(0), "alice");
        provider.recordVersionCommitter(project, ids.get(1), "bob");
        provider.recordVersionCommitter(project, ids.get(1), "mallory");
        provider.recordVersionCommitter(project, ids.get(2), null);

        assertEquals(Map.of(ids.get(0).value(), "alice", ids.get(1).value(), "bob"),
                provider.versionCommitters(project));
        assertEquals(Map.of(), provider.versionCommitters(other), "another project's rows are not touched");
        assertThrows(IllegalArgumentException.class,
                () -> provider.recordVersionCommitter(project, VersionId.of("v999"), "alice"), "no such version");
    }

    // ---- fixtures ------------------------------------------------------------------------------------------

    private static String project() {
        return "pg-versions-" + Long.toString(System.nanoTime(), 36);
    }

    private static Map<VersionId, Version> aHistoryWithSnapshotsEveryOtherVersion(
            JdbcPersistenceProvider provider, String project) {
        VersioningEngine engine = new VersioningEngine(provider, 2);
        InMemoryProject seed = new InMemoryProject();
        seed.addElement(ModelElement.create(BOOK, "Book"));
        engine.share(project, seed, LOG);
        for (int i = 0; i < 5; i++) {
            engine.commit(project, Branch.DEFAULT, new ChangePackage(
                    List.of(new AttributeOperation(BOOK, "title", null, "t" + i)), LOG), LOG);
        }
        Map<VersionId, Version> all = new LinkedHashMap<>();
        for (Version v : provider.versions(project)) {
            all.put(v.id(), v);
        }
        return all;
    }

    private static long fallbacks(JdbcPersistenceProvider provider) {
        return provider.blobFallbacks().values().stream().mapToLong(Long::longValue).sum();
    }

    private static List<List<Object>> columns(String project) throws SQLException {
        List<List<Object>> rows = new ArrayList<>();
        try (Connection c = pool.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT id, seq, branch, prev, merged_from, history_chain, "
                     + "has_snapshot, state_digest FROM versions WHERE project = ? ORDER BY id")) {
            ps.setString(1, project);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    List<Object> row = new ArrayList<>();
                    for (int i = 1; i <= 8; i++) {
                        row.add(rs.getObject(i));
                    }
                    rows.add(row);
                }
            }
        }
        return rows;
    }

    private static void execute(String sql, String project) throws SQLException {
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, project);
            ps.executeUpdate();
        }
    }
}
