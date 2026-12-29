package com.humanfactor.emf.repository.it.security;

import com.humanfactor.emf.repository.api.CheckoutResult;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.clientkit.sync.ControllerSyncGateway;
import com.humanfactor.emf.repository.event.InMemoryNotificationTransport;
import com.humanfactor.emf.repository.event.VersionEvent;
import com.humanfactor.emf.repository.model.InMemoryModelElement;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.protocol.CommitToken;
import com.humanfactor.emf.repository.security.AccessDeniedException;
import com.humanfactor.emf.repository.security.AclAuthorizationStrategy;
import com.humanfactor.emf.repository.security.AclStore;
import com.humanfactor.emf.repository.security.InMemoryAclStore;
import com.humanfactor.emf.repository.security.InMemoryAuthenticationStrategy;
import com.humanfactor.emf.repository.security.Role;
import com.humanfactor.emf.repository.security.SessionManager;
import com.humanfactor.emf.repository.security.server.JdbcAclStore;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.SecuredRepositoryService;
import com.humanfactor.emf.repository.server.VersioningEngine;
import com.humanfactor.emf.repository.server.commit.CommitCoordinator;
import com.humanfactor.emf.repository.server.commit.CommitTokenStore;
import com.humanfactor.emf.repository.server.commit.InMemoryCommitTokenStore;
import com.humanfactor.emf.repository.server.commit.JdbcCommitCoordinator;
import com.humanfactor.emf.repository.server.commit.JdbcCommitTokenStore;
import com.humanfactor.emf.repository.server.commit.LocalCommitCoordinator;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.server.persistence.JdbcPersistenceProvider;
import com.humanfactor.emf.repository.server.snapshot.ConfigurableSnapshotPolicy;
import com.humanfactor.emf.repository.server.snapshot.InMemorySnapshotPolicy;
import com.humanfactor.emf.repository.server.snapshot.JdbcSnapshotPolicy;
import com.humanfactor.emf.repository.server.tag.InMemoryTagStore;
import com.humanfactor.emf.repository.server.tag.JdbcTagStore;
import com.humanfactor.emf.repository.server.tag.TagStore;
import com.humanfactor.emf.repository.transport.http.client.RepositoryHttpClient;
import com.humanfactor.emf.repository.transport.http.server.RepositoryHttpServer;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A project's id can be used again once it is deleted, by anyone. Whoever had rights on the old project must have none on
 * the new one, and nothing else of the old one may show in it. Over HTTP, on the in-memory stores and on the database's.
 */
@Timeout(60)
class ANewProjectOwesNothingToADeletedOneTest {

    private static final String P = "plans";
    private static final LogMessage LOG = new LogMessage("somebody", Instant.ofEpochSecond(1), "seed");
    private static final ModelElementId PLAN = ModelElementId.fromString("p");
    private static int databases;

    private final InMemoryNotificationTransport events = new InMemoryNotificationTransport();
    private AclStore acl;
    private TagStore tags;
    private CommitTokenStore tokens;
    private ConfigurableSnapshotPolicy snapshots;
    private RepositoryHttpServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void formerMembersHaveNoRightsOnIt(boolean database) {
        start(database);
        RepositoryHttpClient alice = as("alice");
        RepositoryHttpClient reader = as("reader");
        shareAndGrant(alice);
        alice.deleteProject(P, P);

        as("bob").share(P, project("bob's"), LOG);

        assertEquals(Map.of("bob", Role.ADMIN), acl.grantsFor(P));
        assertThrows(AccessDeniedException.class, () -> reader.checkout(P, Branch.DEFAULT));
        assertThrows(AccessDeniedException.class, () -> alice.checkout(P, Branch.DEFAULT));
        assertThrows(AccessDeniedException.class, () -> alice.deleteProject(P, P));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void norOnAnImportedOne(boolean database) {
        start(database);
        RepositoryHttpClient alice = as("alice");
        RepositoryHttpClient bob = as("bob");
        shareAndGrant(alice);
        alice.deleteProject(P, P);
        bob.share("other", project("bob's"), LOG);

        bob.importHistory(P, bob.exportHistory("other"));

        assertEquals(Map.of("bob", Role.ADMIN), acl.grantsFor(P));
        assertThrows(AccessDeniedException.class, () -> alice.checkout(P, Branch.DEFAULT));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theOwnerWhoSharesItAgainStartsWithoutTheOldMembers(boolean database) {
        start(database);
        RepositoryHttpClient alice = as("alice");
        shareAndGrant(alice);
        alice.deleteProject(P, P);

        alice.share(P, project("again"), LOG);

        assertEquals(Map.of("alice", Role.ADMIN), acl.grantsFor(P));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void membersAreToldThatItIsGoneUntilThen(boolean database) {
        start(database);
        RepositoryHttpClient alice = as("alice");
        RepositoryHttpClient reader = as("reader");
        shareAndGrant(alice);

        alice.deleteProject(P, P);

        assertThrows(IllegalArgumentException.class, () -> reader.checkout(P, Branch.DEFAULT));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sharingAnIdThatIsTakenChangesNobodysRights(boolean database) {
        start(database);
        shareAndGrant(as("alice"));

        assertThrows(RuntimeException.class, () -> as("bob").share(P, project("bob's"), LOG));

        assertEquals(Map.of("alice", Role.ADMIN, "reader", Role.READER), acl.grantsFor(P));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nothingKeptBesideItsVersionsSurvivesIt(boolean database) {
        start(database);
        RepositoryHttpClient alice = as("alice");
        shareAndGrant(alice);
        alice.tag(P, VersionId.of("v0"), "release");
        CommitToken token = CommitToken.create();
        tokens.record(P, token, VersionId.of("v0"));
        snapshots.setInterval(P, 7);

        alice.deleteProject(P, P);

        assertEquals(Map.of(), tags.tags(P));
        assertNull(tokens.find(P, token));
        assertEquals(snapshots.intervalFor("other"), snapshots.intervalFor(P));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void whatAnOlderServerLeftBehindIsNotTakenOver(boolean database) {
        start(database);
        acl.put(P, "alice", Role.ADMIN);
        tags.tag(P, "release", VersionId.of("v0"));

        RepositoryHttpClient bob = as("bob");
        bob.share(P, project("bob's"), LOG);

        assertEquals(Map.of("bob", Role.ADMIN), acl.grantsFor(P));
        assertEquals(Map.of(), bob.tags(P));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFormerMembersEventStreamDoesNotReportIt(boolean database) throws Exception {
        start(database);
        RepositoryHttpClient alice = as("alice");
        shareAndGrant(alice);
        BlockingQueue<VersionEvent> heard = new LinkedBlockingQueue<>();
        try (AutoCloseable stream = as("reader").subscribeVersionEvents(P, heard::add)) {
            events.publish(new VersionEvent(P, Branch.DEFAULT, VersionId.of("v0")));
            assertNotNull(heard.poll(10, TimeUnit.SECONDS), "the stream works");
            alice.deleteProject(P, P);
            as("bob").share(P, project("bob's"), LOG);
            heard.clear();

            events.publish(new VersionEvent(P, Branch.DEFAULT, VersionId.of("v1")));

            assertNull(heard.poll(3, TimeUnit.SECONDS));
        }
    }

    private void shareAndGrant(RepositoryHttpClient alice) {
        alice.share(P, project("alice's"), LOG);
        alice.grantRole(P, "reader", Role.READER);
        assertTrue(as("reader").listProjects().contains(P));
    }

    /** A client has the old project open while it is deleted and another shared: at the same number, behind it and past it. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anOpenCopyOfTheOldOneCannotTouchIt(boolean database) {
        start(database);
        RepositoryHttpClient alice = as("alice");
        VersionId v = alice.share(P, project("old"), LOG);
        for (int newer = 0; newer <= 3; newer++) {
            for (boolean edited : new boolean[] {false, true}) {
                if (edited) {
                    commit(alice, alice.checkout(P, Branch.DEFAULT).version(), new AttributeOperation(PLAN, "title", "old", "edited"));
                }
                CheckoutResult old = alice.checkout(P, Branch.DEFAULT);
                ProjectSpace open = new ProjectSpace(P, old.project(), old.version());
                alice.deleteProject(P, P);
                VersionId head = alice.share(P, project("new"), LOG);
                for (int i = 0; i < newer; i++) {
                    head = commit(alice, head, new AttributeOperation(PLAN, "title", i == 0 ? "new" : "new" + i, "new" + (i + 1)));
                }

                ControllerSyncGateway sync = new ControllerSyncGateway(alice, open);
                IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, sync::update);
                assertTrue(refused.getMessage().contains("check the project out again"), refused.getMessage());
                assertEquals(old.version(), open.baseVersion());

                open.record(new CreateDeleteOperation(ModelElement.create(ModelElementId.fromString("added"), "Plan"), false));
                assertFalse(sync.commit(LOG).isCommitted(), "an added element fits any project");
                CheckoutResult now = alice.checkout(P, Branch.DEFAULT);
                assertEquals(head, now.version());
                assertNull(now.project().element(ModelElementId.fromString("added")));

                alice.deleteProject(P, P);
                alice.share(P, project("old"), LOG);
            }
        }
    }

    private static VersionId commit(RepositoryHttpClient client, VersionId base, AttributeOperation edit) {
        return client.commit(P, Branch.DEFAULT, base, new ChangePackage(List.of(edit), LOG), LOG);
    }

    private void start(boolean database) {
        VersioningEngine engine;
        CommitCoordinator coordinator;
        if (database) {
            JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:reuse" + databases++ + ";DB_CLOSE_DELAY=-1");
            acl = new JdbcAclStore(ds);
            tags = new JdbcTagStore(ds);
            tokens = new JdbcCommitTokenStore(ds);
            coordinator = new JdbcCommitCoordinator(ds);
            snapshots = new JdbcSnapshotPolicy(ds, 50);
            engine = new VersioningEngine(new JdbcPersistenceProvider(ds), snapshots);
        } else {
            acl = new InMemoryAclStore();
            tags = new InMemoryTagStore();
            tokens = new InMemoryCommitTokenStore();
            coordinator = new LocalCommitCoordinator();
            snapshots = new InMemorySnapshotPolicy(50);
            engine = new VersioningEngine(new InMemoryPersistenceProvider(), snapshots);
        }
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy()
                .addUser("alice", "alice").addUser("bob", "bob").addUser("reader", "reader");
        SessionManager sessions = new SessionManager(users);
        RepositoryService service = new RepositoryService(engine).withNotifications(events).withTagStore(tags)
                .withCommitTokenStore(tokens).withCommitCoordinator(coordinator);
        server = new RepositoryHttpServer(new SecuredRepositoryService(service, sessions, new AclAuthorizationStrategy(acl)),
                sessions, 0).withNotifications(events).start();
    }

    private RepositoryHttpClient as(String user) {
        RepositoryHttpClient client = new RepositoryHttpClient(URI.create("http://localhost:" + server.port()),
                HttpClient.newHttpClient());
        client.login(user, user);
        return client;
    }

    private static InMemoryProject project(String title) {
        InMemoryProject project = new InMemoryProject();
        InMemoryModelElement plan = new InMemoryModelElement(ModelElementId.fromString("p"), "Plan");
        plan.setAttribute("title", title);
        project.addElement(plan);
        return project;
    }
}
