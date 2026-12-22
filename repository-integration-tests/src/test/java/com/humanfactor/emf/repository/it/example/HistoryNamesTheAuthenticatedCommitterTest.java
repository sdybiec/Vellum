package com.humanfactor.emf.repository.it.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.clientkit.history.HistoryEntry;
import com.humanfactor.emf.repository.clientkit.history.HttpHistoryGateway;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.protocol.CommitToken;
import com.humanfactor.emf.repository.security.AclAuthorizationStrategy;
import com.humanfactor.emf.repository.security.InMemoryAuthenticationStrategy;
import com.humanfactor.emf.repository.security.Role;
import com.humanfactor.emf.repository.security.SessionManager;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.SecuredRepositoryService;
import com.humanfactor.emf.repository.server.VersioningEngine;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.transport.VersionSummary;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A history row says who the server authenticated for each commit ({@code committedBy}), whatever author the client
 * wrote into the log message — the gap Regatta Workbench hit on Vellum 1.2.0, where Bindery's EMF engine writes its
 * own client name ({@code "vellum-emf"}) as every commit's author, so the history could not say who committed.
 *
 * <p>Over the real JSON port, through both Java readers of it ({@link RepositoryHttpClient#history} and the client
 * kit's {@link HttpHistoryGateway}).
 */
class HistoryNamesTheAuthenticatedCommitterTest {

    private static final ModelElementId X = ModelElementId.fromString("x");
    /** What Bindery's EMF engine writes on every commit, whoever is logged in. */
    private static final LogMessage ENGINE = new LogMessage("vellum-emf", Instant.ofEpochSecond(1_700), "edit");

    private RepositoryHttpServer server;
    private VersioningEngine engine;
    private RepositoryHttpClient alice;
    private RepositoryHttpClient bob;

    @BeforeEach
    void start() {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy()
                .addUser("alice", "pw").addUser("bob", "pw");
        SessionManager sessions = new SessionManager(users);
        engine = new VersioningEngine(new InMemoryPersistenceProvider());
        AclAuthorizationStrategy acl = new AclAuthorizationStrategy();
        SecuredRepositoryService secured = new SecuredRepositoryService(new RepositoryService(engine), sessions, acl);
        server = new RepositoryHttpServer(secured, sessions, 0).start();
        alice = login("alice");
        bob = login("bob");
        alice.share("P", thing(), ENGINE);
        acl.grant("P", "bob", Role.WRITER);
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop();
        }
    }

    private RepositoryHttpClient login(String user) {
        RepositoryHttpClient client = new RepositoryHttpClient(
                URI.create("http://localhost:" + server.port()), HttpClient.newHttpClient());
        client.login(user, "pw");
        return client;
    }

    private static InMemoryProject thing() {
        InMemoryProject project = new InMemoryProject();
        project.addElement(ModelElement.create(X, "Thing"));
        return project;
    }

    private static ChangePackage name(Object from, Object to) {
        return new ChangePackage(List.of(new AttributeOperation(X, "name", from, to)), ENGINE);
    }

    private VersionId head() {
        return alice.headOf("P", Branch.DEFAULT);
    }

    @Test
    void eachRowNamesTheUserTheServerAuthenticatedEvenWhenTheClientSentAnotherAuthor() {
        alice.commit("P", Branch.DEFAULT, head(), name(null, "n1"), ENGINE, "alice");
        bob.commit("P", Branch.DEFAULT, head(), name("n1", "n2"), ENGINE, "bob");

        List<HistoryEntry> history = new HttpHistoryGateway(alice).history("P", Branch.DEFAULT);
        assertEquals(List.of("alice", "alice", "bob"), history.stream().map(HistoryEntry::committedBy).toList(),
                "share, alice's commit, bob's commit");
        assertEquals(List.of("vellum-emf", "vellum-emf", "vellum-emf"),
                history.stream().map(HistoryEntry::author).toList(),
                "the author the client wrote is still sent back verbatim, for an old client that reads only it");
        assertEquals("bob", history.get(2).committer());

        List<VersionSummary> rows = bob.history("P", Branch.DEFAULT);
        assertEquals(List.of("alice", "alice", "bob"), rows.stream().map(VersionSummary::committedBy).toList(),
                "the same over the plain endpoint client");
    }

    @Test
    void anIdempotentRetryByAnotherSessionDoesNotReattributeTheCommit() {
        CommitToken token = CommitToken.create();
        VersionId committed = alice.commit("P", Branch.DEFAULT, head(), name(null, "n1"), ENGINE, token);
        // The same token presented again returns the version already committed (exactly-once) -- here by bob,
        // which is the worst case for attribution: the record must still say alice.
        VersionId replayed = bob.commit("P", Branch.DEFAULT,
                alice.history("P", Branch.DEFAULT).get(0).id(), name(null, "n1"), ENGINE, token);
        assertEquals(committed, replayed);

        List<HistoryEntry> history = new HttpHistoryGateway(bob).history("P", Branch.DEFAULT);
        assertEquals("alice", history.get(history.size() - 1).committedBy());
    }

    @Test
    void aVersionStoredWithNoRecordedCommitterReadsBackAsUnknown() {
        // A version written the way every version before this field was: straight to the store, with no
        // authenticated session recorded beside it. It must read back, as unknown -- not fail, and not as the
        // log's author.
        Version legacy = engine.commit("P", Branch.DEFAULT, name(null, "old"), ENGINE);
        alice.commit("P", Branch.DEFAULT, legacy.id(), name("old", "new"), ENGINE, "alice");

        List<HistoryEntry> history = new HttpHistoryGateway(alice).history("P", Branch.DEFAULT);
        assertEquals(Arrays.asList("alice", null, "alice"),
                history.stream().map(HistoryEntry::committedBy).toList());
        HistoryEntry unknown = history.get(1);
        assertNull(unknown.committedBy());
        assertEquals("vellum-emf", unknown.author(), "the old row's log author still reads back");
        assertEquals("vellum-emf", unknown.committer(), "and is what a view falls back to, as the client's claim");
    }
}
