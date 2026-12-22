package com.humanfactor.emf.repository.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.admin.audit.InMemoryAuditLog;
import com.humanfactor.emf.repository.api.admin.AclGrant;
import com.humanfactor.emf.repository.api.admin.AdminNotConfiguredException;
import com.humanfactor.emf.repository.api.admin.ProjectListing;
import com.humanfactor.emf.repository.api.admin.ProjectListingPage;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.chaos.FaultInjectingPersistenceProvider;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.security.AccessDeniedException;
import com.humanfactor.emf.repository.security.AclAuthorizationStrategy;
import com.humanfactor.emf.repository.security.Credentials;
import com.humanfactor.emf.repository.security.InMemoryAclStore;
import com.humanfactor.emf.repository.security.InMemoryAuthenticationStrategy;
import com.humanfactor.emf.repository.security.Role;
import com.humanfactor.emf.repository.security.SessionId;
import com.humanfactor.emf.repository.security.SessionManager;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.SecuredRepositoryService;
import com.humanfactor.emf.repository.server.VersioningEngine;
import com.humanfactor.emf.repository.server.persistence.BoundedSnapshotCache;
import com.humanfactor.emf.repository.server.persistence.CachingPersistenceProvider;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.server.persistence.JdbcPersistenceProvider;
import com.humanfactor.emf.repository.server.persistence.PersistenceProvider;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

/**
 * The operator's project listing ({@code GET /admin/projects}) on every shipped provider: it reads the store through
 * calls each provider answers, and the in-memory and JDBC stores answer them from different places.
 */
class AdminProjectListingTest {

    private static final ModelElementId BOOK = ModelElementId.fromString("book");
    private static final AtomicInteger DB = new AtomicInteger();

    private static LogMessage engineLog(long second) {
        return new LogMessage("vellum-emf", Instant.ofEpochSecond(second), "edit");
    }

    private static JdbcPersistenceProvider h2() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:admin-project-listing-" + DB.incrementAndGet() + ";DB_CLOSE_DELAY=-1");
        return new JdbcPersistenceProvider(ds);
    }

    private static List<Supplier<PersistenceProvider>> shippedProviders() {
        return List.of(InMemoryPersistenceProvider::new,
                AdminProjectListingTest::h2,
                () -> new FaultInjectingPersistenceProvider(new InMemoryPersistenceProvider()),
                () -> new CachingPersistenceProvider(h2(), new BoundedSnapshotCache(1 << 20)));
    }

    /** A secured node with an operator, two users and the admin API over the same store and ACL. */
    private static final class Node {
        final PersistenceProvider provider;
        final VersioningEngine engine;
        final SecuredRepositoryService secured;
        final InMemoryAclStore acl = new InMemoryAclStore();
        final AdminControlApi admin;
        final SessionId op;
        final SessionId alice;
        final SessionId bob;

        Node(PersistenceProvider provider) {
            this.provider = provider;
            this.engine = new VersioningEngine(provider);
            SessionManager sessions = new SessionManager(new InMemoryAuthenticationStrategy()
                    .addUser("op", "pw").addUser("alice", "pw").addUser("bob", "pw"));
            this.secured = new SecuredRepositoryService(new RepositoryService(engine), sessions,
                    new AclAuthorizationStrategy(acl));
            this.admin = new AdminControlApi(sessions, Set.of("op"), new InMemoryAuditLog())
                    .withStore(provider).withAcl(acl);
            this.op = sessions.login(new Credentials("op", "pw")).id();
            this.alice = sessions.login(new Credentials("alice", "pw")).id();
            this.bob = sessions.login(new Credentials("bob", "pw")).id();
        }

        Version share(SessionId who, String project, String metamodel) {
            InMemoryProject initial = new InMemoryProject();
            initial.addElement(ModelElement.create(BOOK, "Book"));
            return secured.share(who, project, initial, engineLog(1_000), metamodel);
        }

        Version commit(SessionId who, String project, String branch, VersionId base, String value, long second) {
            return secured.commit(who, project, branch, base,
                    new ChangePackage(List.of(new AttributeOperation(BOOK, "title", null, value)), engineLog(second)),
                    engineLog(second), null);
        }
    }

    @Test
    void anEmptyServerListsNoProjectsAndNoNextPage() {
        for (Supplier<PersistenceProvider> provider : shippedProviders()) {
            Node n = new Node(provider.get());
            ProjectListingPage page = n.admin.listProjects(n.op, null, 100);
            assertEquals(List.of(), page.projects(), n.provider.getClass().getSimpleName());
            assertNull(page.next());
        }
    }

    @Test
    void eachProjectReportsItsVersionsItsLatestCommitterAndItsOwners() {
        for (Supplier<PersistenceProvider> provider : shippedProviders()) {
            Node n = new Node(provider.get());
            String name = n.provider.getClass().getSimpleName();
            Version p0 = n.share(n.alice, "P", "urn:library");
            n.acl.put("P", "bob", Role.WRITER);
            Version p1 = n.commit(n.alice, "P", Branch.DEFAULT, p0.id(), "A", 2_000);
            Version p2 = n.commit(n.bob, "P", Branch.DEFAULT, p1.id(), "B", 3_000);
            // A branch whose head is older than trunk's: trunk's head is still the latest.
            n.secured.createBranch(n.alice, "P", p1.id(), "wip");
            n.commit(n.alice, "P", "wip", p1.id(), "W", 2_500);
            Version q0 = n.share(n.bob, "Q", null);
            Version q1 = n.commit(n.bob, "Q", Branch.DEFAULT, q0.id(), "Q1", 4_000);
            // A project written with no authenticated session, as a version from before the record would be.
            InMemoryProject legacy = new InMemoryProject();
            legacy.addElement(ModelElement.create(BOOK, "Book"));
            Version r0 = n.engine.share("R", legacy, engineLog(500));

            List<ProjectListing> rows = n.admin.listProjects(n.op, null, 100).projects();
            assertEquals(List.of("P", "Q", "R"), rows.stream().map(ProjectListing::projectId).toList(), name);

            ProjectListing p = rows.get(0);
            assertEquals(4, p.versionCount(), name); // the share, A, B and W: a branch adds no version
            assertEquals(2, p.branchCount(), name);
            assertEquals("urn:library", p.metamodelId(), name);
            assertEquals(p2.id().value(), p.latestVersion(), name);
            assertEquals(Branch.DEFAULT, p.latestBranch(), name);
            assertEquals(Instant.ofEpochSecond(3_000), p.latestTime(), name);
            assertEquals("bob", p.latestCommittedBy(), name + ": the user the server authenticated");
            assertEquals("vellum-emf", p.latestAuthor(), name + ": the client's own claim, kept apart");
            assertEquals(List.of("alice"), p.owners(), name);
            assertEquals(List.of(new AclGrant("alice", Role.ADMIN), new AclGrant("bob", Role.WRITER)), p.grants(),
                    name);

            ProjectListing q = rows.get(1);
            assertEquals(2, q.versionCount(), name);
            assertEquals(q1.id().value(), q.latestVersion(), name);
            assertEquals("bob", q.latestCommittedBy(), name);
            assertNull(q.metamodelId(), name);
            assertEquals(List.of("bob"), q.owners(), name);

            ProjectListing r = rows.get(2);
            assertEquals(1, r.versionCount(), name);
            assertEquals(r0.id().value(), r.latestVersion(), name);
            assertNull(r.latestCommittedBy(), name + ": no record reads as unknown, never as the log author");
            assertEquals("vellum-emf", r.latestAuthor(), name);
            assertEquals(List.of(), r.grants(), name);
        }
    }

    @Test
    void pagesFollowEachOtherInIdOrderUntilNextIsNull() {
        for (Supplier<PersistenceProvider> provider : shippedProviders()) {
            Node n = new Node(provider.get());
            String name = n.provider.getClass().getSimpleName();
            for (String id : List.of("e", "b", "d", "a", "c")) {
                n.share(n.alice, id, null);
            }

            List<List<String>> pages = new ArrayList<>();
            List<String> nexts = new ArrayList<>();
            String after = null;
            do {
                ProjectListingPage page = n.admin.listProjects(n.op, after, 2);
                pages.add(page.projects().stream().map(ProjectListing::projectId).toList());
                nexts.add(page.next());
                after = page.next();
            } while (after != null);

            assertEquals(List.of(List.of("a", "b"), List.of("c", "d"), List.of("e")), pages, name);
            assertEquals(java.util.Arrays.asList("b", "d", null), nexts, name);
            assertEquals(List.of("c", "d", "e"), n.admin.listProjects(n.op, "bb", 10).projects().stream()
                    .map(ProjectListing::projectId).toList(), name + ": the cursor need not be a project that exists");
            assertNull(n.admin.listProjects(n.op, null, 5).next(), name + ": a page that holds the rest is the last");
            assertEquals(1, n.admin.listProjects(n.op, null, 0).projects().size(), name + ": a limit is at least 1");
        }
    }

    @Test
    void aNonOperatorIsRefusedEvenOnAProjectTheyOwn() {
        Node n = new Node(new InMemoryPersistenceProvider());
        n.share(n.alice, "P", null);
        assertThrows(AccessDeniedException.class, () -> n.admin.listProjects(n.alice, null, 100));
    }

    @Test
    void aNodeWithNoStoreWiredRefusesTheListingByName() {
        SessionManager sessions = new SessionManager(new InMemoryAuthenticationStrategy().addUser("op", "pw"));
        AdminControlApi unwired = new AdminControlApi(sessions, Set.of("op"), new InMemoryAuditLog());
        SessionId op = sessions.login(new Credentials("op", "pw")).id();
        AdminNotConfiguredException refused =
                assertThrows(AdminNotConfiguredException.class, () -> unwired.listProjects(op, null, 10));
        assertTrue(refused.getMessage().contains("store"), refused.getMessage());
    }
}
