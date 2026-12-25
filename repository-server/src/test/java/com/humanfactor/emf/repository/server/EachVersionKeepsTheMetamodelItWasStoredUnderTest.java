package com.humanfactor.emf.repository.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.api.ModelUpgradedException;
import com.humanfactor.emf.repository.admin.health.MaintenanceMode;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.chaos.FaultInjectingPersistenceProvider;
import com.humanfactor.emf.repository.migration.AttributeRenameMigration;
import com.humanfactor.emf.repository.migration.MigrationService;
import com.humanfactor.emf.repository.migration.MigrationStrategy;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.server.codec.BinaryVersionCodec;
import com.humanfactor.emf.repository.server.persistence.BoundedSnapshotCache;
import com.humanfactor.emf.repository.server.persistence.CachingPersistenceProvider;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.server.persistence.JdbcPersistenceProvider;
import com.humanfactor.emf.repository.server.persistence.PersistenceProvider;
import com.humanfactor.emf.repository.server.persistence.StoreBackup;
import com.humanfactor.emf.repository.transport.VersionSummaries;
import com.humanfactor.emf.repository.transport.VersionSummary;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

/**
 * Each version keeps the metamodel it was stored under across a migration, so a history row can tell a client which
 * metamodel a version from before the migration needs (the {@code metamodel} of {@link VersionSummary}).
 *
 * <p>Before this, the server kept one metamodel per project and a migration overwrote it: a version written under
 * metamodel A and one written under B after the re-baseline were indistinguishable in the history, and a client
 * opening the older one read A-shaped state as if it were B.
 *
 * <p>Run on every shipped provider, as {@code CatalogStorageParityTest} runs the catalog, because the in-memory store
 * and the JDBC store keep the record in different places and only one of them is what a durable node uses.
 */
class EachVersionKeepsTheMetamodelItWasStoredUnderTest {

    private static final String A = "http://example.org/library/1.0.0";
    private static final String B = "http://example.org/library/2.0.0";
    private static final String P = "P";
    private static final ModelElementId BOOK = ModelElementId.fromString("book");
    private static final LogMessage LOG = new LogMessage("alice", Instant.ofEpochSecond(1_700), "edit");
    private static final AtomicInteger DB = new AtomicInteger();

    private static JdbcPersistenceProvider h2() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:version-metamodels-" + DB.incrementAndGet() + ";DB_CLOSE_DELAY=-1");
        return new JdbcPersistenceProvider(ds);
    }

    /** Every provider a node can run on; the caching one over JDBC, which is the production path. */
    private static List<Supplier<PersistenceProvider>> shippedProviders() {
        return List.of(InMemoryPersistenceProvider::new,
                EachVersionKeepsTheMetamodelItWasStoredUnderTest::h2,
                () -> new FaultInjectingPersistenceProvider(new InMemoryPersistenceProvider()),
                () -> new CachingPersistenceProvider(h2(), new BoundedSnapshotCache(1 << 20)));
    }

    /** A project with a recorded metamodel, a share and two commits under A — one declared, one not. */
    private static final class Fixture {
        final PersistenceProvider provider;
        final VersioningEngine engine;
        final RepositoryService service;
        final MaintenanceMode maintenance = new MaintenanceMode();

        Fixture(PersistenceProvider provider) {
            this.provider = provider;
            this.engine = new VersioningEngine(provider);
            this.service = new RepositoryService(engine);
            InMemoryProject initial = new InMemoryProject();
            initial.addElement(ModelElement.create(BOOK, "Book"));
            Version root = service.share(P, initial, LOG, A);
            Version declared = commit(root.id(), "title", "EMF", A);
            commit(declared.id(), "title", "EMF 2", null);
        }

        Version commit(VersionId base, String feature, String value, String declaring) {
            return service.commitDeclaring(P, Branch.DEFAULT, base,
                    new ChangePackage(List.of(new AttributeOperation(BOOK, feature, null, value)), LOG), LOG,
                    "alice", null, declaring);
        }

        Version migrate(MigrationStrategy strategy) {
            maintenance.enter(P);
            Version rebaseline = new MigrationService(engine, maintenance).migrate(P, Branch.DEFAULT, strategy, LOG);
            maintenance.exit(P);
            return rebaseline;
        }

        List<String> rows() {
            return EachVersionKeepsTheMetamodelItWasStoredUnderTest.rows(service);
        }
    }

    /** The history as a client receives it: the metamodel of each row, oldest first. */
    private static List<String> rows(RepositoryService service) {
        List<String> metamodels = new ArrayList<>();
        for (VersionSummary row : VersionSummaries.from(service.getHistory(P, Branch.DEFAULT), service.tags(P),
                service.versionMetamodels(P))) {
            metamodels.add(row.metamodel());
        }
        return metamodels;
    }

    /** The rename AttributeRenameMigration does, naming the metamodel it migrates to. */
    private static MigrationStrategy toB() {
        AttributeRenameMigration rename = new AttributeRenameMigration("title", "name");
        return new MigrationStrategy() {
            @Override
            public Project migrate(Project state) {
                return rename.migrate(state);
            }

            @Override
            public Optional<String> targetMetamodelId() {
                return Optional.of(B);
            }
        };
    }

    @Test
    void versionsBeforeAMigrationReportTheOldMetamodelAndTheReBaselineAndLaterOnesTheNew() {
        for (Supplier<PersistenceProvider> supplier : shippedProviders()) {
            Fixture f = new Fixture(supplier.get());
            String where = f.provider.getClass().getSimpleName();
            assertEquals(List.of(A, A, A), f.rows(), where + ": the share, a declared and an undeclared commit");

            Version rebaseline = f.migrate(toB());
            f.commit(rebaseline.id(), "name", "EMF 3", B);

            assertEquals(List.of(A, A, A, B, B), f.rows(),
                    where + ": the three versions written under A still say A; the re-baseline and the commit after "
                            + "it say B");
        }
    }

    /**
     * A version written before the record existed has none, and the migration is the last moment the server can
     * say which metamodel it was written under — so it records the one it migrates from, and leaves alone what is
     * recorded already.
     */
    @Test
    void aMigrationRecordsTheMetamodelItMigratesFromOnVersionsThatHadNone() {
        for (Supplier<PersistenceProvider> supplier : shippedProviders()) {
            Fixture f = new Fixture(supplier.get());
            String where = f.provider.getClass().getSimpleName();
            List<Version> before = f.engine.history(P, Branch.DEFAULT);
            // As a server older than the record leaves them: the root and the first commit unrecorded.
            f.provider.setVersionMetamodel(P, before.get(0).id(), null);
            f.provider.setVersionMetamodel(P, before.get(1).id(), null);
            assertEquals(Arrays.asList(null, null, A), f.rows(), where + ": the premise, two versions unknown");

            f.migrate(toB());

            assertEquals(List.of(A, A, A, B), f.rows(), where);
        }
    }

    @Test
    void aMigrationThatNamesNoMetamodelRecordsTheReBaselineUnderTheOneTheProjectKeeps() {
        for (Supplier<PersistenceProvider> supplier : shippedProviders()) {
            Fixture f = new Fixture(supplier.get());
            f.migrate(new AttributeRenameMigration("title", "name"));
            assertEquals(List.of(A, A, A, A), f.rows(), f.provider.getClass().getSimpleName());
        }
    }

    /** A project that records no metamodel has nothing to record per version, and its rows say unknown. */
    @Test
    void aProjectWithNoMetamodelHasRowsThatSayUnknown() {
        for (Supplier<PersistenceProvider> supplier : shippedProviders()) {
            PersistenceProvider provider = supplier.get();
            RepositoryService service = new RepositoryService(provider);
            InMemoryProject initial = new InMemoryProject();
            initial.addElement(ModelElement.create(BOOK, "Book"));
            Version root = service.share(P, initial, LOG);
            service.commitDeclaring(P, Branch.DEFAULT, root.id(),
                    new ChangePackage(List.of(new AttributeOperation(BOOK, "title", null, "EMF")), LOG), LOG,
                    "alice", null, null);
            assertEquals(Arrays.asList(null, null), rows(service), provider.getClass().getSimpleName());
        }
    }

    /** A history exported from one server and imported into another keeps what each version was stored under. */
    @Test
    void anExportedHistoryImportsWithEachVersionsMetamodel() {
        for (Supplier<PersistenceProvider> supplier : shippedProviders()) {
            Fixture f = new Fixture(supplier.get());
            f.commit(f.migrate(toB()).id(), "name", "EMF 3", B);
            byte[] bundle = f.service.exportHistory(P);

            RepositoryService into = new RepositoryService(supplier.get());
            into.importHistory(P, bundle);

            assertEquals(List.of(A, A, A, B, B), rows(into), f.provider.getClass().getSimpleName());
        }
    }

    /** A store restored from a backup keeps what each version was stored under. */
    @Test
    void aRestoredStoreKeepsEachVersionsMetamodel() {
        for (Supplier<PersistenceProvider> supplier : shippedProviders()) {
            Fixture f = new Fixture(supplier.get());
            f.commit(f.migrate(toB()).id(), "name", "EMF 3", B);
            ByteArrayOutputStream archive = new ByteArrayOutputStream();
            StoreBackup backup = new StoreBackup(new BinaryVersionCodec());
            backup.backup(f.provider, archive);

            PersistenceProvider restored = supplier.get();
            backup.restore(new ByteArrayInputStream(archive.toByteArray()), restored);

            assertEquals(List.of(A, A, A, B, B), rows(new RepositoryService(restored)),
                    f.provider.getClass().getSimpleName());
            assertTrue(backup.verify(new ByteArrayInputStream(archive.toByteArray())).problems().isEmpty(),
                    "verify reads the archive's trailer as well as restore does");
        }
    }

    /**
     * Changes do not join up across an upgrade, so an update from before it is refused, and one that stays on either side
     * of it is answered as always.
     */
    @Test
    void anUpdateAcrossAMigrationIsRefusedAndOneOnEitherSideIsNot() {
        // RETRY-POLICY: not a retry loop -- it runs the same scenario once per storage provider.
        for (Supplier<PersistenceProvider> supplier : shippedProviders()) {
            Fixture f = new Fixture(supplier.get());
            String where = f.provider.getClass().getSimpleName();
            List<Version> before = f.engine.history(P, Branch.DEFAULT);
            VersionId root = before.get(0).id();
            assertEquals(2, f.service.update(P, Branch.DEFAULT, root).operations().size(), where + ": before it");

            Version rebaseline = f.migrate(toB());
            Version after = f.commit(rebaseline.id(), "name", "EMF 3", B);

            for (Version old : before) {
                ModelUpgradedException refused = assertThrows(ModelUpgradedException.class,
                        () -> f.service.update(P, Branch.DEFAULT, old.id()), where + ": from " + old.id());
                assertTrue(refused.getMessage().contains(A) && refused.getMessage().contains(B),
                        "the message names both metamodels: " + refused.getMessage());
            }
            assertEquals(1, f.service.update(P, Branch.DEFAULT, rebaseline.id()).operations().size(), where + ": after it");
            assertTrue(f.service.update(P, Branch.DEFAULT, after.id()).operations().isEmpty(), where + ": at the head");
            // A history view asks for one version's changes, the upgrade's included, and gets its empty list.
            assertTrue(f.service.getChanges(P, before.get(2).id(), rebaseline.id()).isEmpty(), where);
        }
    }

    /** A version with no metamodel recorded proves no upgrade, so an update from it is answered as before. */
    @Test
    void anUpdateFromAVersionWithNoRecordedMetamodelIsNotRefused() {
        for (Supplier<PersistenceProvider> supplier : shippedProviders()) {
            Fixture f = new Fixture(supplier.get());
            VersionId root = f.engine.history(P, Branch.DEFAULT).get(0).id();
            f.provider.setVersionMetamodel(P, root, null);
            assertEquals(2, f.service.update(P, Branch.DEFAULT, root).operations().size(),
                    f.provider.getClass().getSimpleName());
        }
    }
}
