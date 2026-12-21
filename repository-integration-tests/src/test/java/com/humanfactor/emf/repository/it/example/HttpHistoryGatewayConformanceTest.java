package com.humanfactor.emf.repository.it.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.clientkit.history.HistoryEntry;
import com.humanfactor.emf.repository.clientkit.history.HistoryGateway;
import com.humanfactor.emf.repository.clientkit.history.HttpHistoryGateway;
import com.humanfactor.emf.repository.clientkit.testkit.HistoryGatewayContract;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.security.AclAuthorizationStrategy;
import com.humanfactor.emf.repository.security.InMemoryAuthenticationStrategy;
import com.humanfactor.emf.repository.security.SessionManager;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.SecuredRepositoryService;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.transport.http.client.RepositoryHttpClient;
import com.humanfactor.emf.repository.transport.http.server.RepositoryHttpServer;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Instant;
import java.util.List;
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

    private RepositoryHttpServer server;
    private HttpHistoryGateway gateway;

    @BeforeEach
    void start() {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy().addUser("alice", "pw");
        SessionManager sessions = new SessionManager(users);
        SecuredRepositoryService secured = new SecuredRepositoryService(
                new RepositoryService(new InMemoryPersistenceProvider()), sessions, new AclAuthorizationStrategy());
        server = new RepositoryHttpServer(secured, sessions, 0).start();

        RepositoryHttpClient client = new RepositoryHttpClient(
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
}
