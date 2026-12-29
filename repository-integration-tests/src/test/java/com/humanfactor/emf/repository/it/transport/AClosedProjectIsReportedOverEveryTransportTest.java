package com.humanfactor.emf.repository.it.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.admin.health.MaintenanceMode;
import com.humanfactor.emf.repository.api.ProjectInMaintenanceException;
import com.humanfactor.emf.repository.api.RepositoryEndpoint;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.client.SynchronizationController;
import com.humanfactor.emf.repository.client.workspace.SyncRefusal;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.security.AclAuthorizationStrategy;
import com.humanfactor.emf.repository.security.InMemoryAuthenticationStrategy;
import com.humanfactor.emf.repository.security.SessionManager;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.SecuredRepositoryService;
import com.humanfactor.emf.repository.server.VersioningEngine;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.transport.hessian.client.HessianRpcClient;
import com.humanfactor.emf.repository.transport.hessian.client.HybridRepositoryClient;
import com.humanfactor.emf.repository.transport.hessian.client.RemoteRepositoryService;
import com.humanfactor.emf.repository.transport.hessian.server.HessianRepositoryServer;
import com.humanfactor.emf.repository.transport.hessian.server.HessianRpcServer;
import com.humanfactor.emf.repository.transport.hessian.server.HybridRepositoryServer;
import com.humanfactor.emf.repository.transport.http.client.RepositoryHttpClient;
import com.humanfactor.emf.repository.transport.http.server.RepositoryHttpServer;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A commit to a project closed for maintenance is refused by name over every transport, and the client keeps its copy and
 * its edits; once the project is open the same commit lands. A client has to be able to tell this from a node that is
 * draining or overloaded, which are 503s too, and from a stale base, which it would answer by retrying in a loop.
 */
class AClosedProjectIsReportedOverEveryTransportTest {

    private static final String PROJECT = "library";
    private static final String OLD = "http://example.org/library/1.0.0";
    private static final ModelElementId BOOK = ModelElementId.fromString("book");
    private static final LogMessage LOG = new LogMessage("alice", Instant.EPOCH, "edit");

    private RepositoryService service;

    @BeforeEach
    void setUp() {
        service = new RepositoryService(new VersioningEngine(new InMemoryPersistenceProvider()))
                .withMaintenance(new MaintenanceMode());
    }

    private static InMemoryProject seed() {
        InMemoryProject p = new InMemoryProject();
        ModelElement book = ModelElement.create(BOOK, "Book");
        book.setAttribute("title", "EMF");
        p.addElement(book);
        return p;
    }

    /** Free text: long, on two lines, and with what a header or a pattern over the message would stumble on. */
    private static final String REASON = "moving to the new model (2.0). Nothing was changed; \"é 図\"\n" + "back at noon ".repeat(1500);

    private void anOldReplicaIsToldAndLeftAlone(RepositoryEndpoint server, VersionId root, String wire) {
        ProjectSpace space = new ProjectSpace(PROJECT, seed(), root);
        SynchronizationController controller = new SynchronizationController(server, space);
        AttributeOperation mine = new AttributeOperation(BOOK, "title", "EMF", "mine");
        mine.apply(space.project());
        space.record(mine);
        service.enterMaintenance(PROJECT, "op", REASON);

        controller.update(); // reading goes on
        ProjectInMaintenanceException refused = assertThrows(ProjectInMaintenanceException.class,
                () -> controller.commit(LOG), wire);
        assertTrue(refused.getMessage().contains("moving to the new model"), refused.getMessage());
        assertEquals(REASON, refused.reason(), wire);
        SyncRefusal refusal = SyncRefusal.of(refused).orElseThrow();
        assertEquals(SyncRefusal.Kind.MAINTENANCE, refusal.kind());
        assertEquals(1, space.pendingOperations().size(), wire + ": the user's edit was lost");
        assertEquals(root, space.baseVersion(), wire);

        service.exitMaintenance(PROJECT);
        service.enterMaintenance(PROJECT, "op", " ");
        assertNull(assertThrows(ProjectInMaintenanceException.class, () -> controller.commit(LOG), wire).reason(), wire);
        service.exitMaintenance(PROJECT);
        controller.commit(LOG);
        assertEquals("mine", service.checkout(PROJECT).project().element(BOOK).getAttribute("title"), wire);
    }

    @Test
    void in_process() {
        VersionId root = service.share(PROJECT, seed(), LOG, OLD).id();
        anOldReplicaIsToldAndLeftAlone(service, root, "in process");
    }

    @Test
    void over_http() throws Exception {
        SessionManager sessions = new SessionManager(new InMemoryAuthenticationStrategy().addUser("alice", "pw"));
        RepositoryHttpServer http = new RepositoryHttpServer(
                new SecuredRepositoryService(service, sessions, new AclAuthorizationStrategy()), sessions, 0).start();
        try {
            RepositoryHttpClient client = new RepositoryHttpClient(
                    URI.create("http://localhost:" + http.port()), HttpClient.newHttpClient());
            client.login("alice", "pw");
            anOldReplicaIsToldAndLeftAlone(client, client.share(PROJECT, seed(), LOG, OLD), "HTTP");
        } finally {
            http.stop();
        }
    }

    @Test
    void over_the_hessian_map_wire() {
        VersionId root = service.share(PROJECT, seed(), LOG, OLD).id();
        HessianRepositoryServer server = new HessianRepositoryServer(service, 0).start();
        try {
            anOldReplicaIsToldAndLeftAlone(
                    RemoteRepositoryService.of(URI.create("http://localhost:" + server.port())), root, "Hessian map");
        } finally {
            server.stop();
        }
    }

    @Test
    void over_hessian_rpc() {
        VersionId root = service.share(PROJECT, seed(), LOG, OLD).id();
        HessianRpcServer server = new HessianRpcServer(service, 0).start();
        try {
            anOldReplicaIsToldAndLeftAlone(
                    new HessianRpcClient(URI.create("http://localhost:" + server.port())), root, "Hessian RPC");
        } finally {
            server.stop();
        }
    }

    @Test
    void over_the_hybrid() {
        VersionId root = service.share(PROJECT, seed(), LOG, OLD).id();
        HybridRepositoryServer server = new HybridRepositoryServer(service, 0).start();
        try {
            anOldReplicaIsToldAndLeftAlone(
                    new HybridRepositoryClient(URI.create("http://localhost:" + server.port())), root, "the hybrid");
        } finally {
            server.stop();
        }
    }
}
