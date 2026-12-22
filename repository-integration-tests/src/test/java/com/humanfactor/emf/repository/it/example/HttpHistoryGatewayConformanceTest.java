package com.humanfactor.emf.repository.it.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.humanfactor.emf.repository.admin.health.MaintenanceMode;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.clientkit.history.HistoryEntry;
import com.humanfactor.emf.repository.clientkit.history.HistoryGateway;
import com.humanfactor.emf.repository.clientkit.history.HttpHistoryGateway;
import com.humanfactor.emf.repository.clientkit.testkit.HistoryGatewayContract;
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
import com.humanfactor.emf.repository.transport.http.client.RepositoryHttpClient;
import com.humanfactor.emf.repository.transport.http.server.RepositoryHttpServer;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The production {@link HttpHistoryGateway} satisfies the same {@link HistoryGatewayContract} as the fake, verified
 * against a real {@code RepositoryHttpServer} seeded with a share (root) and one commit — so the M7 topology the
 * binding maps from {@code VersionSummary} ({@code previous}, {@code headOf}) provably matches the fake's.
 */
class HttpHistoryGatewayConformanceTest extends HistoryGatewayContract {

    private static final ModelElementId X = ModelElementId.fromString("x");
    private static final LogMessage LOG = new LogMessage("alice", Instant.ofEpochSecond(1_700), "edit");

    private static final String A = "http://example.org/library/1.0.0";
    private static final String B = "http://example.org/library/2.0.0";

    private RepositoryHttpServer server;
    private RepositoryHttpClient client;
    private VersioningEngine engine;
    private HttpHistoryGateway gateway;

    @BeforeEach
    void start() {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy().addUser("alice", "pw");
        SessionManager sessions = new SessionManager(users);
        engine = new VersioningEngine(new InMemoryPersistenceProvider());
        SecuredRepositoryService secured = new SecuredRepositoryService(
                new RepositoryService(engine), sessions, new AclAuthorizationStrategy());
        server = new RepositoryHttpServer(secured, sessions, 0).start();

        client = new RepositoryHttpClient(
                URI.create("http://localhost:" + server.port()), HttpClient.newHttpClient());
        client.login("alice", "pw");
        InMemoryProject project = new InMemoryProject();
        project.addElement(ModelElement.create(X, "Thing"));
        VersionId root = client.share("P", project, LOG);
        VersionId head = client.commit("P", Branch.DEFAULT, root,
                new ChangePackage(List.of(new AttributeOperation(X, "name", null, "n1")), LOG), LOG, "alice").id();
        client.tag("P", head, "v1.0");
        gateway = new HttpHistoryGateway(client);
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop();
        }
    }

    @Override
    protected HistoryGateway gateway() {
        return gateway;
    }

    @Override
    protected String projectId() {
        return "P";
    }

    @Override
    protected String headTag() {
        return "v1.0";
    }

    /**
     * Each row carries when its version was committed, from the version's log message, so a client can show a
     * history with times without fetching every change package (the field is the summary's last component).
     */
    @Test
    void eachVersionCarriesTheTimeItsLogMessageRecords() {
        List<HistoryEntry> history = gateway.history("P", Branch.DEFAULT);
        assertEquals(2, history.size(), "the share and the commit");
        for (HistoryEntry entry : history) {
            assertEquals(LOG.timestamp(), entry.time(), entry.id().value());
        }
    }

    /**
     * Each row carries the metamodel its version was stored under, so a client can open a version from before a
     * migration under the metamodel it needs: shared and committed under A, migrated to B on the server, committed
     * under B — every step but the migration over the wire — reads back as A, A, B, B. A project that records no
     * metamodel reads back as unknown on every row.
     */
    @Test
    void eachVersionCarriesTheMetamodelItWasStoredUnderAcrossAMigration() {
        InMemoryProject project = new InMemoryProject();
        project.addElement(ModelElement.create(X, "Thing"));
        VersionId root = client.share("M", project, LOG, A);
        client.commitDeclaring("M", Branch.DEFAULT, root,
                new ChangePackage(List.of(new AttributeOperation(X, "title", null, "t1")), LOG), LOG, "alice",
                null, A);
        MaintenanceMode maintenance = new MaintenanceMode();
        maintenance.enter("M");
        Version rebaseline = new MigrationService(engine, maintenance)
                .migrate("M", Branch.DEFAULT, renameTo(B), LOG);
        client.commitDeclaring("M", Branch.DEFAULT, rebaseline.id(),
                new ChangePackage(List.of(new AttributeOperation(X, "name", "t1", "t2")), LOG), LOG, "alice",
                null, B);

        assertEquals(List.of(A, A, B, B),
                gateway.history("M", Branch.DEFAULT).stream().map(HistoryEntry::metamodel).toList());
        assertEquals(Arrays.asList(null, null),
                gateway.history("P", Branch.DEFAULT).stream().map(HistoryEntry::metamodel).toList());
    }

    /** {@code title} renamed to {@code name}, migrating to {@code target}. */
    private static MigrationStrategy renameTo(String target) {
        AttributeRenameMigration rename = new AttributeRenameMigration("title", "name");
        return new MigrationStrategy() {
            @Override
            public Project migrate(Project state) {
                return rename.migrate(state);
            }

            @Override
            public Optional<String> targetMetamodelId() {
                return Optional.of(target);
            }
        };
    }
}
