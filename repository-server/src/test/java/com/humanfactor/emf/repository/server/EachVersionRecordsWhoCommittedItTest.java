package com.humanfactor.emf.repository.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.humanfactor.emf.repository.admin.health.MaintenanceMode;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.chaos.FaultInjectingPersistenceProvider;
import com.humanfactor.emf.repository.migration.AttributeRenameMigration;
import com.humanfactor.emf.repository.migration.MigrationService;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.protocol.CommitToken;
import com.humanfactor.emf.repository.security.AclAuthorizationStrategy;
import com.humanfactor.emf.repository.security.Credentials;
import com.humanfactor.emf.repository.security.InMemoryAuthenticationStrategy;
import com.humanfactor.emf.repository.security.Role;
import com.humanfactor.emf.repository.security.SessionId;
import com.humanfactor.emf.repository.security.SessionManager;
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
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

/**
 * Every version records the principal the server authenticated for it — {@code committedBy} on a history row — beside
 * the version and apart from the {@code author} the client writes into the log message, which a client library may
 * fill with its own name. Run on every shipped provider, because the in-memory store and the JDBC store keep the
 * record in different places and only one of them is what a durable node uses.
 */
class EachVersionRecordsWhoCommittedItTest {

    private static final String P = "P";
    private static final ModelElementId BOOK = ModelElementId.fromString("book");
    /** The author a client library writes on every commit, whoever is logged in. */
    private static final LogMessage ENGINE = new LogMessage("vellum-emf", Instant.ofEpochSecond(1_700), "edit");
    private static final AtomicInteger DB = new AtomicInteger();

    private static JdbcPersistenceProvider h2() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:version-committers-" + DB.incrementAndGet() + ";DB_CLOSE_DELAY=-1");
        return new JdbcPersistenceProvider(ds);
    }

    private static List<Supplier<PersistenceProvider>> shippedProviders() {
        return List.of(InMemoryPersistenceProvider::new,
                EachVersionRecordsWhoCommittedItTest::h2,
                () -> new FaultInjectingPersistenceProvider(new InMemoryPersistenceProvider()),
                () -> new CachingPersistenceProvider(h2(), new BoundedSnapshotCache(1 << 20)));
    }

    /** A secured node with alice (who shares P) and bob (a writer on it). */
    private static final class Node {
        final PersistenceProvider provider;
        final VersioningEngine engine;
        final RepositoryService service;
        final SessionManager sessions;
        final SecuredRepositoryService secured;
        final SessionId alice;
        final SessionId bob;
        final Version root;

        Node(PersistenceProvider provider) {
            this.provider = provider;
            this.engine = new VersioningEngine(provider);
            this.service = new RepositoryService(engine);
            this.sessions = new SessionManager(new InMemoryAuthenticationStrategy()
                    .addUser("alice", "pw").addUser("bob", "pw"));
            AclAuthorizationStrategy acl = new AclAuthorizationStrategy();
            this.secured = new SecuredRepositoryService(service, sessions, acl);
            this.alice = sessions.login(new Credentials("alice", "pw")).id();
            this.bob = sessions.login(new Credentials("bob", "pw")).id();
            InMemoryProject initial = new InMemoryProject();
            initial.addElement(ModelElement.create(BOOK, "Book"));
            this.root = secured.share(alice, P, initial, ENGINE);
            acl.grant(P, "bob", Role.WRITER);
        }

        Version commit(SessionId who, VersionId base, String value, CommitToken token) {
            return secured.commit(who, P, Branch.DEFAULT, base,
                    new ChangePackage(List.of(new AttributeOperation(BOOK, "title", null, value)), ENGINE), ENGINE,
                    token);
        }

        List<String> committedBy() {
            return EachVersionRecordsWhoCommittedItTest.committedBy(service);
        }
    }

    private static List<String> committedBy(RepositoryService service) {
        List<String> who = new ArrayList<>();
        for (VersionSummary row : VersionSummaries.from(service.getHistory(P, Branch.DEFAULT), service.tags(P),
                service.versionMetamodels(P), service.versionCommitters(P))) {
            who.add(row.committedBy());
        }
        return who;
    }

    @Test
    void theAuthenticatedUserIsRecordedWhateverAuthorTheClientWrote() {
        for (Supplier<PersistenceProvider> provider : shippedProviders()) {
            Node n = new Node(provider.get());
            Version a = n.commit(n.alice, n.root.id(), "A", null);
            n.commit(n.bob, a.id(), "B", null);

            assertEquals(List.of("alice", "alice", "bob"), n.committedBy(), n.provider.getClass().getSimpleName());
            for (Version v : n.service.getHistory(P, Branch.DEFAULT)) {
                assertEquals("vellum-emf", v.changePackage().logMessage().author(),
                        "the client's log author is stored as it was sent");
            }
        }
    }

    @Test
    void firstRecordWinsSoARetryOrAReplayCannotReattribute() {
        for (Supplier<PersistenceProvider> provider : shippedProviders()) {
            Node n = new Node(provider.get());
            CommitToken token = CommitToken.create();
            Version first = n.commit(n.alice, n.root.id(), "A", token);
            Version again = n.commit(n.bob, n.root.id(), "A", token); // the token hit: the same version back
            assertEquals(first.id(), again.id());
            n.provider.recordVersionCommitter(P, first.id(), "mallory"); // and the store itself refuses to overwrite

            assertEquals(List.of("alice", "alice"), n.committedBy(), n.provider.getClass().getSimpleName());
            assertThrows(IllegalArgumentException.class,
                    () -> n.provider.recordVersionCommitter(P, VersionId.of("no-such-version"), "alice"),
                    "a record for a version the project does not have is refused");
        }
    }

    @Test
    void aVersionStoredWithNoRecordReadsBackAsUnknown() {
        for (Supplier<PersistenceProvider> provider : shippedProviders()) {
            Node n = new Node(provider.get());
            // What every version written before the record existed looks like, and what an unauthenticated
            // in-process embedding writes: no committer beside it.
            Version unrecorded = n.service.commit(P, Branch.DEFAULT, n.root.id(),
                    new ChangePackage(List.of(new AttributeOperation(BOOK, "title", null, "old")), ENGINE), ENGINE,
                    "someone");
            n.commit(n.bob, unrecorded.id(), "new", null);

            assertEquals(Arrays.asList("alice", null, "bob"), n.committedBy(), n.provider.getClass().getSimpleName());
        }
    }

    @Test
    void theOperatorWhoRunsAMigrationIsItsCommitter() {
        Node n = new Node(new InMemoryPersistenceProvider());
        MaintenanceMode maintenance = new MaintenanceMode();
        maintenance.enter(P);
        new MigrationService(n.engine, maintenance).migrate(P, Branch.DEFAULT,
                new AttributeRenameMigration("title", "name"), ENGINE, "operator");
        assertEquals(List.of("alice", "operator"), n.committedBy());
    }

    @Test
    void theRecordSurvivesBackupRestoreAndHistoryExportImport() {
        for (Supplier<PersistenceProvider> provider : shippedProviders()) {
            Node n = new Node(provider.get());
            Version a = n.commit(n.alice, n.root.id(), "A", null);
            n.commit(n.bob, a.id(), "B", null);

            ByteArrayOutputStream archive = new ByteArrayOutputStream();
            StoreBackup backup = new StoreBackup(new BinaryVersionCodec());
            backup.backup(n.provider, archive);
            assertEquals(true, backup.verify(new ByteArrayInputStream(archive.toByteArray())).ok());
            InMemoryPersistenceProvider restored = new InMemoryPersistenceProvider();
            backup.restore(new ByteArrayInputStream(archive.toByteArray()), restored);
            assertEquals(List.of("alice", "alice", "bob"), committedBy(new RepositoryService(restored)),
                    "backup/restore, " + n.provider.getClass().getSimpleName());

            RepositoryService imported = new RepositoryService(new InMemoryPersistenceProvider());
            imported.importHistory(P, n.service.exportHistory(P));
            assertEquals(List.of("alice", "alice", "bob"), committedBy(imported),
                    "export/import keeps who committed, and does not make the importer the committer");
        }
    }

    @Test
    void aBundleOrArchiveWithoutTheRecordReadsBackAsUnknown() {
        // Written by an embedding that recorded no committers -- byte for byte what a 1.2.x server wrote.
        RepositoryService plain = new RepositoryService(new InMemoryPersistenceProvider());
        InMemoryProject initial = new InMemoryProject();
        initial.addElement(ModelElement.create(BOOK, "Book"));
        plain.share(P, initial, ENGINE);
        assertEquals(Map.of(), plain.versionCommitters(P));

        RepositoryService imported = new RepositoryService(new InMemoryPersistenceProvider());
        imported.importHistory(P, plain.exportHistory(P));
        assertEquals(Arrays.asList((String) null), committedBy(imported));
    }
}
