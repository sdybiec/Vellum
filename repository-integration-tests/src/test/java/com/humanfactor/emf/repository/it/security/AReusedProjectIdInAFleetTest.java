package com.humanfactor.emf.repository.it.security;

import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.InMemoryModelElement;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.security.AclAuthorizationStrategy;
import com.humanfactor.emf.repository.security.InMemoryAuthenticationStrategy;
import com.humanfactor.emf.repository.security.SessionManager;
import com.humanfactor.emf.repository.security.server.JdbcAclStore;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.SecuredRepositoryService;
import com.humanfactor.emf.repository.server.VersioningEngine;
import com.humanfactor.emf.repository.server.commit.CommitCoordinator;
import com.humanfactor.emf.repository.server.commit.JdbcCommitCoordinator;
import com.humanfactor.emf.repository.server.persistence.BoundedSnapshotCache;
import com.humanfactor.emf.repository.server.persistence.CachingPersistenceProvider;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.server.persistence.JdbcPersistenceProvider;
import com.humanfactor.emf.repository.server.snapshot.JdbcSnapshotPolicy;
import com.humanfactor.emf.repository.transport.http.client.RepositoryHttpClient;
import com.humanfactor.emf.repository.transport.http.server.RepositoryHttpServer;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.net.http.HttpClient;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two nodes over one database, each with its own version cache. One deletes a project and shares another under its id, whose
 * versions have the same ids. The other node, which nobody tells, must neither show the old one nor build on it.
 */
@Timeout(60)
class AReusedProjectIdInAFleetTest {

    private static final String P = "plans";
    private static final LogMessage LOG = new LogMessage("somebody", Instant.ofEpochSecond(1), "a change");
    private static int databases;

    private final JdbcDataSource database = new JdbcDataSource();
    private final List<RepositoryHttpServer> nodes = new ArrayList<>();

    @AfterEach
    void stop() {
        nodes.forEach(RepositoryHttpServer::stop);
    }

    @Test
    void theOtherNodeShowsTheNewProject() {
        RepositoryHttpServer a = node(50);
        RepositoryHttpServer b = node(50);
        as(a, "alice").share(P, project("p", "alice's"), LOG);
        assertEquals("alice's", title(as(b, "alice"), "p"));

        replace(a, "p");

        assertEquals("bob's", title(as(b, "bob"), "p"));
    }

    @Test
    void aCommitThroughTheOtherNodeKeepsTheNewProjectsContent() {
        RepositoryHttpServer a = node(1); // every commit stores the whole state
        RepositoryHttpServer b = node(1);
        as(a, "alice").share(P, project("p", "alice's"), LOG);
        assertEquals("alice's", title(as(b, "alice"), "p"));
        replace(a, "p");

        commit(as(b, "bob"), "v0", "p");

        assertEquals("bob's", title(as(node(1), "bob"), "p")); // a node that remembers nothing reads what was stored
    }

    @Test
    void theOtherNodeKnowsTheNewProjectsElements() {
        RepositoryHttpServer a = node(50);
        RepositoryHttpServer b = node(50);
        as(a, "alice").share(P, project("p", "alice's"), LOG);
        commit(as(b, "alice"), "v0", "p"); // so that b has the ids of the elements at v1
        replace(a, "q");
        commit(as(a, "bob"), "v0", "q");

        assertEquals(VersionId.of("v2"), commit(as(b, "bob"), "v1", "q"));
    }

    @Test
    void norDoesAProjectFromBeforeTheColumnStayBehind() throws Exception {
        RepositoryHttpServer a = node(50);
        RepositoryHttpServer b = node(50);
        as(a, "alice").share(P, project("p", "alice's"), LOG);
        try (Connection c = database.getConnection(); Statement s = c.createStatement()) {
            assertEquals(1, s.executeUpdate("UPDATE projects SET incarnation = NULL"));
        }
        assertEquals("alice's", title(as(b, "alice"), "p"));

        replace(a, "p");

        assertEquals("bob's", title(as(b, "bob"), "p"));
    }

    @Test
    void aProjectIsDeletedInTheSectionThatCommitsUse() {
        InMemoryPersistenceProvider store = new InMemoryPersistenceProvider();
        List<Boolean> thereOnEntry = new ArrayList<>();
        RepositoryService service = new RepositoryService(store).withCommitCoordinator(new CommitCoordinator() {
            @Override
            public <T> T inCriticalSection(String projectId, Supplier<T> action) {
                thereOnEntry.add(store.hasProject(projectId));
                return action.get();
            }
        });
        service.share(P, project("p", "x"), LOG);
        thereOnEntry.clear();

        service.deleteProject(P);

        assertEquals(List.of(true), thereOnEntry);
        assertTrue(store.projectIds().isEmpty());
    }

    /** On node {@code on}, Alice deletes her project and Bob shares his under its id. */
    /** As when a node from before schema V21 deleted the old one: the new one's version ids are the same. */
    private void replace(RepositoryHttpServer on, String element) {
        as(on, "alice").deleteProject(P, P);
        try (Connection c = database.getConnection(); Statement s = c.createStatement()) {
            assertEquals(1, s.executeUpdate("DELETE FROM version_numbers"));
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
        as(on, "bob").share(P, project(element, "bob's"), LOG);
    }

    private static VersionId commit(RepositoryHttpClient client, String base, String element) {
        return client.commit(P, Branch.DEFAULT, VersionId.of(base), new ChangePackage(
                List.of(new AttributeOperation(ModelElementId.fromString(element), "note", null, "n")), LOG), LOG);
    }

    private static Object title(RepositoryHttpClient client, String element) {
        return client.checkout(P, Branch.DEFAULT).project().element(ModelElementId.fromString(element)).getAttribute("title");
    }

    private RepositoryHttpServer node(int snapshotInterval) {
        if (database.getURL() == null || database.getURL().isEmpty()) {
            database.setURL("jdbc:h2:mem:reusedInAFleet" + databases++ + ";DB_CLOSE_DELAY=-1");
        }
        VersioningEngine engine = new VersioningEngine(new CachingPersistenceProvider(
                new JdbcPersistenceProvider(database), new BoundedSnapshotCache(10_000_000)),
                new JdbcSnapshotPolicy(database, snapshotInterval));
        SessionManager sessions = new SessionManager(
                new InMemoryAuthenticationStrategy().addUser("alice", "alice").addUser("bob", "bob"));
        RepositoryService service = new RepositoryService(engine)
                .withCommitCoordinator(new JdbcCommitCoordinator(database));
        RepositoryHttpServer node = new RepositoryHttpServer(new SecuredRepositoryService(service, sessions,
                new AclAuthorizationStrategy(new JdbcAclStore(database))), sessions, 0).start();
        nodes.add(node);
        return node;
    }

    private static RepositoryHttpClient as(RepositoryHttpServer node, String user) {
        RepositoryHttpClient client = new RepositoryHttpClient(URI.create("http://localhost:" + node.port()),
                HttpClient.newHttpClient());
        client.login(user, user);
        return client;
    }

    private static InMemoryProject project(String element, String title) {
        InMemoryProject project = new InMemoryProject();
        InMemoryModelElement plan = new InMemoryModelElement(ModelElementId.fromString(element), "Plan");
        plan.setAttribute("title", title);
        project.addElement(plan);
        return project;
    }
}
