package com.humanfactor.emf.repository.it.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.admin.health.MaintenanceMode;
import com.humanfactor.emf.repository.api.ModelUpgradedException;
import com.humanfactor.emf.repository.api.RepositoryEndpoint;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.client.SynchronizationController;
import com.humanfactor.emf.repository.client.workspace.SyncRefusal;
import com.humanfactor.emf.repository.migration.AttributeRenameMigration;
import com.humanfactor.emf.repository.migration.MigrationService;
import com.humanfactor.emf.repository.migration.MigrationStrategy;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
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
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A client whose replica is from before a model upgrade is told so by its update, over every transport, and keeps its
 * replica and its pending edits exactly as they were (design note {@code clients-across-a-model-upgrade.md}, step 1).
 *
 * <p>Before, the update succeeded: the operations from after the upgrade landed on a model without their features, and the
 * replica stood at the head's version number showing the old state. So each arm drives the real client controller, and the
 * assertion that matters is that the base did not move.
 */
class AnUpgradedModelRefusesOldReplicasOverEveryTransportTest {

    private static final String PROJECT = "library";
    private static final String OLD = "http://example.org/library/1.0.0";
    /** Any string can be an id, so this one has what a header or a URL would mangle. */
    private static final String NEW = "http://example.org/library/2.0.0?a=b+c%20d é 図";
    private static final ModelElementId BOOK = ModelElementId.fromString("book");
    private static final LogMessage LOG = new LogMessage("alice", Instant.EPOCH, "edit");

    private VersioningEngine engine;
    private RepositoryService service;

    @BeforeEach
    void setUp() {
        engine = new VersioningEngine(new InMemoryPersistenceProvider());
        service = new RepositoryService(engine);
    }

    private static InMemoryProject seed() {
        InMemoryProject p = new InMemoryProject();
        ModelElement book = ModelElement.create(BOOK, "Book");
        book.setAttribute("title", "EMF");
        p.addElement(book);
        return p;
    }

    /** Upgrades the project ({@code title} becomes {@code name}); then another user commits in the new model. */
    private void upgradeAndCommit() {
        AttributeRenameMigration rename = new AttributeRenameMigration("title", "name");
        MaintenanceMode maintenance = new MaintenanceMode();
        maintenance.enter(PROJECT);
        Version upgraded = new MigrationService(engine, maintenance).migrate(PROJECT, Branch.DEFAULT,
                new MigrationStrategy() {
                    @Override
                    public Project migrate(Project state) {
                        return rename.migrate(state);
                    }

                    @Override
                    public Optional<String> targetMetamodelId() {
                        return Optional.of(NEW);
                    }
                }, LOG);
        service.commit(PROJECT, Branch.DEFAULT, upgraded.id(),
                new ChangePackage(List.of(new AttributeOperation(BOOK, "name", "EMF", "theirs")), LOG), LOG, "bob");
    }

    /** The one scenario, against whichever endpoint {@code server} is. The project is shared already, at {@code root}. */
    private void anOldReplicaIsToldAndLeftAlone(RepositoryEndpoint server, VersionId root, String wire) {
        ProjectSpace space = new ProjectSpace(PROJECT, seed(), root);
        SynchronizationController controller = new SynchronizationController(server, space);
        AttributeOperation mine = new AttributeOperation(BOOK, "title", "EMF", "mine");
        mine.apply(space.project());
        space.record(mine);
        upgradeAndCommit();

        refusedAndUntouched(controller, space, root, wire);
        refusedAndUntouched(controller, space, root, wire + ", asked again"); // refusing did not half-do anything
    }

    private static void refusedAndUntouched(SynchronizationController controller, ProjectSpace space, VersionId root,
                                            String wire) {
        ModelUpgradedException refused = assertThrows(ModelUpgradedException.class, controller::update, wire);
        assertTrue(refused.getMessage().contains(OLD) && refused.getMessage().contains(NEW), refused.getMessage());
        assertEquals(NEW, refused.metamodelId(), wire);
        assertEquals(SyncRefusal.Kind.MODEL_UPGRADED, SyncRefusal.of(refused).orElseThrow().kind());
        assertEquals(root, space.baseVersion(), wire + ": the replica claims a version it does not hold");
        assertEquals("mine", space.project().element(BOOK).getAttribute("title"), wire);
        assertEquals(1, space.pendingOperations().size(), wire + ": the user's edit was lost");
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
