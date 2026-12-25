package com.humanfactor.emf.repository.it.example;

import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.security.AccessDeniedException;
import com.humanfactor.emf.repository.security.AclAuthorizationStrategy;
import com.humanfactor.emf.repository.security.InMemoryAuthenticationStrategy;
import com.humanfactor.emf.repository.security.LastAdminException;
import com.humanfactor.emf.repository.security.Role;
import com.humanfactor.emf.repository.security.SessionManager;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.SecuredRepositoryService;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.transport.http.client.RepositoryHttpClient;
import com.humanfactor.emf.repository.transport.http.server.RepositoryHttpServer;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The M8 project-scoped ACL API end-to-end over HTTP: listGrants/grantRole/revokeRole are ADMINISTER-gated, and
 * the server enforces the last-admin invariant (the sole ADMIN cannot be revoked or demoted).
 */
class ProjectAclOverHttpTest {

    private static final LogMessage LOG = new LogMessage("alice", Instant.ofEpochSecond(1_700), "share");

    private RepositoryHttpServer server;
    private URI baseUri;

    @BeforeEach
    void start() {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy()
                .addUser("alice", "pw").addUser("bob", "pw").addUser("carol", "pw");
        SessionManager sessions = new SessionManager(users);
        SecuredRepositoryService secured = new SecuredRepositoryService(
                new RepositoryService(new InMemoryPersistenceProvider()), sessions, new AclAuthorizationStrategy());
        server = new RepositoryHttpServer(secured, sessions, 0).start();
        baseUri = URI.create("http://localhost:" + server.port());
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop();
        }
    }

    private RepositoryHttpClient clientFor(String user) {
        RepositoryHttpClient client = new RepositoryHttpClient(baseUri, HttpClient.newHttpClient());
        client.login(user, "pw");
        return client;
    }

    @Test
    void ownerListsGrantsAndManagesRoles() {
        RepositoryHttpClient alice = clientFor("alice");
        alice.share("P", new InMemoryProject(), LOG); // alice → ADMIN

        assertEquals(Map.of("alice", Role.ADMIN), alice.listGrants("P"));

        alice.grantRole("P", "bob", Role.WRITER);
        assertEquals(Role.WRITER, alice.listGrants("P").get("bob"));

        // bob (WRITER) may now READ, but not administer.
        RepositoryHttpClient bob = clientFor("bob");
        assertThrows(AccessDeniedException.class, () -> bob.listGrants("P"));

        alice.revokeRole("P", "bob");
        assertEquals(Map.of("alice", Role.ADMIN), alice.listGrants("P"));
    }

    @Test
    void lastAdminCannotBeRevokedOrDemoted() {
        RepositoryHttpClient alice = clientFor("alice");
        alice.share("P", new InMemoryProject(), LOG);

        // 409 Conflict tagged X-Vellum-Conflict: last-admin → LastAdminException on the client. This asserted
        // CommitRejectedException until the transport learned to tell its 409s apart: every 409 became a rejected
        // commit, so an ACL refusal claimed to be one. The type a caller catches is the contract, and "your commit
        // was rejected" tells them to update and retry, which does nothing about a permission rule.
        assertThrows(LastAdminException.class, () -> alice.revokeRole("P", "alice"));
        assertThrows(LastAdminException.class, () -> alice.grantRole("P", "alice", Role.READER));

        // With a second ADMIN the invariant is satisfied and alice may be demoted.
        alice.grantRole("P", "carol", Role.ADMIN);
        alice.grantRole("P", "alice", Role.READER);

        // alice is now a READER and can no longer administer; carol (ADMIN) confirms the state.
        RepositoryHttpClient carol = clientFor("carol");
        assertEquals(Role.READER, carol.listGrants("P").get("alice"));
        assertThrows(AccessDeniedException.class, () -> alice.listGrants("P"));
    }

    /**
     * The name goes into the request's path, where "+" is a plus and not a space. The client encoded a space as "+",
     * so a grant to "Zoe Example" gave the role to "Zoe+Example" and reported success.
     */
    @Test
    void aGrantReachesTheUserItNames() {
        RepositoryHttpClient alice = clientFor("alice");
        String project = "Spring 100% + more";
        alice.share(project, new InMemoryProject(), LOG);

        for (String name : List.of("Zo\u00eb Example", "a+b", "100%", "%20", "x?y#z", "zoe@example.org")) {
            alice.grantRole(project, name, Role.WRITER);
            assertEquals(Map.of("alice", Role.ADMIN, name, Role.WRITER), alice.listGrants(project));
            alice.revokeRole(project, name);
            assertEquals(Map.of("alice", Role.ADMIN), alice.listGrants(project));
        }
        assertEquals(Set.of(project), Set.copyOf(alice.listProjects()));
    }
}
