package com.humanfactor.emf.repository.server;

import com.humanfactor.emf.repository.admin.health.JdbcMaintenanceStore;
import com.humanfactor.emf.repository.admin.health.MaintenanceMode;
import com.humanfactor.emf.repository.api.ProjectInMaintenanceException;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.event.NotificationTransport;
import com.humanfactor.emf.repository.event.VersionEvent;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.protocol.CommitToken;
import com.humanfactor.emf.repository.server.commit.JdbcCommitCoordinator;
import com.humanfactor.emf.repository.server.commit.JdbcCommitTokenStore;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.server.persistence.JdbcPersistenceProvider;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Closing a project for maintenance closes it. Until 2026-12-25 it was a note one node kept for itself and nothing on the
 * commit path read, so commits went on landing in a project an operator believed was quiet.
 */
class AClosedProjectRefusesChangesTest {

    private static final String P = "library";
    private static final ModelElementId BOOK = ModelElementId.fromString("book");
    private static final LogMessage LOG = new LogMessage("alice", Instant.EPOCH, "edit");

    private static InMemoryProject seed() {
        InMemoryProject p = new InMemoryProject();
        ModelElement book = ModelElement.create(BOOK, "Book");
        book.setAttribute("title", "t0");
        p.addElement(book);
        return p;
    }

    private static ChangePackage retitle(String from, String to) {
        return new ChangePackage(List.of(new AttributeOperation(BOOK, "title", from, to)), LOG);
    }

    private static Version commit(RepositoryService node, VersionId base, String from, String to, CommitToken token) {
        return node.commit(P, Branch.DEFAULT, base, retitle(from, to), LOG, "alice", token);
    }

    @Test
    void changes_are_refused_and_reading_goes_on() {
        RepositoryService service = new RepositoryService(new VersioningEngine(new InMemoryPersistenceProvider()))
                .withMaintenance(new MaintenanceMode());
        VersionId root = service.share(P, seed(), LOG, "http://m/1").id();
        service.share("other", seed(), LOG);

        assertTrue(service.enterMaintenance(P, "op", "back at noon"));
        assertFalse(service.enterMaintenance(P, "someone", "again"), "the second closure is not a new one");
        assertEquals("op", service.inMaintenance().get(0).enteredBy());

        List<Consumer<RepositoryService>> changes = List.of(
                s -> commit(s, root, "t0", "t1", null),
                s -> s.commit(P, Branch.DEFAULT, retitle("t0", "t1"), LOG),
                s -> s.commitMerge(P, Branch.DEFAULT, root, retitle("t0", "t1"), LOG),
                s -> s.createBranch(P, root, "feature"),
                s -> s.uploadMetamodel(P, new byte[] {1}),
                s -> s.setDeclaration(P, "Shelf.books", null));
        for (Consumer<RepositoryService> change : changes) {
            var refused = assertThrows(ProjectInMaintenanceException.class, () -> change.accept(service));
            assertTrue(refused.getMessage().contains("back at noon"), refused.getMessage());
        }

        assertEquals("t0", service.checkout(P).project().element(BOOK).getAttribute("title"));
        assertEquals(root, service.update(P, Branch.DEFAULT, root).head());
        assertEquals(List.of(Branch.DEFAULT), service.getBranches(P).stream().map(Branch::name).toList());
        VersionId other = service.headOf("other", Branch.DEFAULT);
        service.commit("other", Branch.DEFAULT, other, retitle("t0", "t1"), LOG, "alice"); // only this one is closed

        assertTrue(service.exitMaintenance(P));
        assertFalse(service.exitMaintenance(P));
        assertEquals("v1", commit(service, root, "t0", "t1", null).id().value());
    }

    /** Its acknowledgement was lost and then the project closed: the client is told it landed, not to come back later. */
    @Test
    void a_retry_of_a_commit_that_landed_before_the_closure_is_answered() {
        RepositoryService service = new RepositoryService(new VersioningEngine(new InMemoryPersistenceProvider()))
                .withMaintenance(new MaintenanceMode());
        VersionId root = service.share(P, seed(), LOG).id();
        CommitToken token = new CommitToken("tok-1");
        Version landed = commit(service, root, "t0", "t1", token);
        service.enterMaintenance(P, "op", "");
        assertEquals(landed.id(), commit(service, root, "t0", "t1", token).id());
    }

    @Test
    void a_project_shared_again_under_a_deleted_ones_name_is_open() {
        RepositoryService service = new RepositoryService(new VersioningEngine(new InMemoryPersistenceProvider()))
                .withMaintenance(new MaintenanceMode());
        service.share(P, seed(), LOG);
        service.enterMaintenance(P, "op", "");
        service.deleteProject(P);
        VersionId root = service.share(P, seed(), LOG).id();
        commit(service, root, "t0", "t1", null);
    }

    private static RepositoryService node(JdbcDataSource ds) {
        return new RepositoryService(new VersioningEngine(new JdbcPersistenceProvider(ds)))
                .withCommitCoordinator(new JdbcCommitCoordinator(ds))
                .withCommitTokenStore(new JdbcCommitTokenStore(ds))
                .withMaintenance(new MaintenanceMode(new JdbcMaintenanceStore(ds)));
    }

    private static JdbcDataSource database() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:closed-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        return ds;
    }

    @Test
    void a_project_closed_on_one_node_is_closed_on_the_other_and_after_a_restart() {
        JdbcDataSource ds = database();
        RepositoryService one = node(ds);
        RepositoryService two = node(ds);
        VersionId root = one.share(P, seed(), LOG).id();

        assertTrue(one.enterMaintenance(P, "op", ""));
        assertThrows(ProjectInMaintenanceException.class, () -> commit(two, root, "t0", "t1", null));
        assertFalse(two.enterMaintenance(P, "op2", ""));
        assertThrows(ProjectInMaintenanceException.class, () -> commit(node(ds), root, "t0", "t1", null));

        assertTrue(two.exitMaintenance(P));
        commit(one, root, "t0", "t1", null);
    }

    /**
     * When closing returns, no commit is still being written: one already past the check finishes first. Without that the
     * operator starts an upgrade, and the commit lands in the middle of it.
     */
    @Test
    void closing_waits_for_a_commit_already_being_written() throws Exception {
        JdbcDataSource ds = database();
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch carryOn = new CountDownLatch(1);
        // Announcing a version is the last thing the commit's critical section does.
        RepositoryService one = node(ds).withNotifications(new NotificationTransport() {
            @Override
            public void publish(VersionEvent event) {
                writing.countDown();
                try {
                    assertTrue(carryOn.await(20, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }

            @Override
            public void subscribe(String projectId, Consumer<VersionEvent> listener) {
                throw new UnsupportedOperationException();
            }
        });
        RepositoryService two = node(ds);
        VersionId root = two.share(P, seed(), LOG).id();

        CompletableFuture<Version> commit = CompletableFuture.supplyAsync(() -> commit(one, root, "t0", "t1", null));
        assertTrue(writing.await(20, TimeUnit.SECONDS));
        CompletableFuture<VersionId> headWhenClosed = CompletableFuture.supplyAsync(() -> {
            two.enterMaintenance(P, "op", "");
            return two.headOf(P, Branch.DEFAULT);
        });
        Thread.sleep(300); // long enough for a closure that does not wait to have returned
        assertFalse(headWhenClosed.isDone(), "closing did not wait for the commit being written");
        carryOn.countDown();

        assertEquals(commit.get(20, TimeUnit.SECONDS).id(), headWhenClosed.get(20, TimeUnit.SECONDS));
    }
}
