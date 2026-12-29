package com.humanfactor.emf.repository.it.example;

import com.humanfactor.emf.repository.api.BlobRef;
import com.humanfactor.emf.repository.api.CheckoutResult;
import com.humanfactor.emf.repository.blob.InMemoryBlobStore;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.client.SyncResults.CommitResult;
import com.humanfactor.emf.repository.clientkit.sync.ControllerSyncGateway;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.security.AclAuthorizationStrategy;
import com.humanfactor.emf.repository.security.AuthenticationException;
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
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reproduces — and pins the fix for — the "no such session" commit failure over real HTTP. The scenario: a user
 * shares a project, then <em>time passes</em> before committing; the bounded server session expires in the meantime,
 * so the commit carries a stale token and the server rejects it (401 {@code no such session} / {@code session
 * expired}). The workbench's client now opts into transparent re-authentication
 * ({@link RepositoryHttpClient#withAutoReauthentication}), so it re-logs-in and retries the commit once — the expiry
 * is invisible to the user.
 *
 * <p>Session lifetime is driven by an injected clock so expiry is deterministic: the client logs in and shares at
 * {@code t0}, the clock jumps past the TTL, and the commit that follows must still succeed (with auto-reauth) — while
 * an otherwise identical client <em>without</em> auto-reauth fails with an {@link AuthenticationException}.
 */
class SessionExpiryReauthOverHttpTest {

    private static final ModelElementId X = ModelElementId.fromString("x");
    private static final long TTL_MILLIS = 60_000; // 1-minute session lifetime
    private static final LogMessage LOG = new LogMessage("alice", Instant.ofEpochSecond(1_700), "edit");

    private final AtomicLong clockMillis = new AtomicLong(0);
    private RepositoryHttpServer server;
    private URI baseUri;

    @BeforeEach
    void start() {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy().addUser("alice", "pw");
        SessionManager sessions = new SessionManager(users, TTL_MILLIS, clockMillis::get); // injected clock
        SecuredRepositoryService secured = new SecuredRepositoryService(
                new RepositoryService(new InMemoryPersistenceProvider()), sessions, new AclAuthorizationStrategy());
        server = new RepositoryHttpServer(secured, sessions, 0).withBlobStore(new InMemoryBlobStore()).start();
        baseUri = URI.create("http://localhost:" + server.port());
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void aCommitAfterTheSessionExpiresRecoversTransparentlyWithAutoReauth() {
        RepositoryHttpClient client = new RepositoryHttpClient(baseUri, HttpClient.newHttpClient())
                .withAutoReauthentication("alice", "pw"); // what RepositoryConnector wires for the workbench
        client.login("alice", "pw");

        // Share, then check out — all while the session is fresh (t0).
        InMemoryProject initial = new InMemoryProject();
        initial.addElement(ModelElement.create(X, "Thing"));
        VersionId v0 = client.share("P", initial, LOG);
        ProjectSpace space = space(client);

        // Time passes: the session's TTL elapses, so the token the client holds is now dead on the server.
        clockMillis.addAndGet(TTL_MILLIS + 1);

        // Commit anyway. Without recovery this throws "no such session" / "session expired"; with auto-reauth the
        // client re-logs-in and retries the commit once, so it succeeds and advances the version.
        space.record(new AttributeOperation(X, "name", null, "renamed"));
        CommitResult committed = new ControllerSyncGateway(client, space).commit(LOG);

        assertTrue(committed.isCommitted(), "the commit recovered from the expired session and landed");
        assertNotEquals(v0, committed.newVersion(), "it advanced the version past the shared root");
        space.close();
    }

    @Test
    void aStreamingCheckoutAfterTheSessionExpiresRecoversWithAutoReauth() {
        RepositoryHttpClient client = new RepositoryHttpClient(baseUri, HttpClient.newHttpClient())
                .withAutoReauthentication("alice", "pw");
        client.login("alice", "pw");

        InMemoryProject initial = new InMemoryProject();
        initial.addElement(ModelElement.create(X, "Thing"));
        VersionId v0 = client.share("P", initial, LOG);

        clockMillis.addAndGet(TTL_MILLIS + 1); // session expires before the read

        // The streamed (NDJSON) checkout goes through the streaming read path — it must recover too.
        CheckoutResult streamed = client.checkoutStream("P", Branch.DEFAULT);
        assertEquals(v0, streamed.version(), "the streaming checkout recovered from the expired session");
        assertEquals("Thing", streamed.project().element(X).type(), "and returned the project contents");
    }

    @Test
    void aBlobDownloadAfterTheSessionExpiresRecoversWithAutoReauth() {
        RepositoryHttpClient client = new RepositoryHttpClient(baseUri, HttpClient.newHttpClient())
                .withAutoReauthentication("alice", "pw");
        client.login("alice", "pw");

        byte[] payload = "an attachment's bytes".getBytes();
        BlobRef ref = client.putBlob(payload); // uploaded while the session is fresh

        clockMillis.addAndGet(TTL_MILLIS + 1); // session expires before the download

        // The streaming blob download goes through the same read path — it must recover too.
        assertArrayEquals(payload, client.getBlob(ref), "the blob download recovered from the expired session");
    }

    @Test
    void anUploadAfterTheSessionExpiresSendsAllOfTheContentAgain() throws Exception {
        java.util.Set<String> before = uploadFiles();
        // The server answers a small upload with a 401 and breaks the connection of a large one. What was sent of a
        // stream is kept in memory, or beyond 1 MiB in a temporary file.
        for (int size : new int[] {0, 21, 300_000, 5_000_000}) {
            for (boolean streamed : new boolean[] {true, false}) {
                RepositoryHttpClient client = new RepositoryHttpClient(baseUri, HttpClient.newHttpClient())
                        .withAutoReauthentication("alice", "pw");
                client.login("alice", "pw");
                byte[] payload = new byte[size];
                new java.util.Random(size + (streamed ? 1 : 0)).nextBytes(payload);
                String what = size + " bytes, " + (streamed ? "streamed" : "from an array");

                clockMillis.addAndGet(TTL_MILLIS + 1); // session expires before the upload

                BlobRef ref = streamed ? client.putBlob(new java.io.ByteArrayInputStream(payload))
                        : client.putBlob(payload);

                assertArrayEquals(payload, client.getBlob(ref), what + ": all of it arrived");
                assertEquals(client.putBlob(payload), ref, what + ": under the reference of the whole content");
            }
        }
        assertEquals(before, uploadFiles(), "no temporary file is left behind");
    }

    @Test
    void withoutAutoReauthAnUploadAfterTheSessionExpiresFails() {
        RepositoryHttpClient client = new RepositoryHttpClient(baseUri, HttpClient.newHttpClient());
        client.login("alice", "pw");
        clockMillis.addAndGet(TTL_MILLIS + 1);

        assertThrows(AuthenticationException.class,
                () -> client.putBlob(new java.io.ByteArrayInputStream(new byte[21])));
        assertThrows(RuntimeException.class,
                () -> client.putBlob(new java.io.ByteArrayInputStream(new byte[5_000_000])));
    }

    private static java.util.Set<String> uploadFiles() throws java.io.IOException {
        java.util.Set<String> names = new java.util.TreeSet<>();
        try (java.nio.file.DirectoryStream<java.nio.file.Path> files = java.nio.file.Files.newDirectoryStream(
                java.nio.file.Path.of(System.getProperty("java.io.tmpdir")), "vellum-upload*")) {
            files.forEach(file -> names.add(file.getFileName().toString()));
        }
        return names;
    }

    @Test
    void theReauthenticationListenerObservesTheRecoveryForTheClientSessionStateMachine() {
        // The ClientSession state machine (ADR 0006) reflects a "reconnecting" blip by observing the transport's
        // re-auth. Assert the listener fires onReauthenticating then onReauthenticated(true) across an expiry.
        java.util.List<String> events = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        RepositoryHttpClient client = new RepositoryHttpClient(baseUri, HttpClient.newHttpClient())
                .withAutoReauthentication("alice", "pw")
                .withReauthenticationListener(new RepositoryHttpClient.ReauthenticationListener() {
                    @Override
                    public void onReauthenticating() {
                        events.add("reauthenticating");
                    }

                    @Override
                    public void onReauthenticated(boolean succeeded) {
                        events.add("reauthenticated:" + succeeded);
                    }
                });
        client.login("alice", "pw");

        InMemoryProject initial = new InMemoryProject();
        initial.addElement(ModelElement.create(X, "Thing"));
        client.share("P", initial, LOG);
        ProjectSpace space = space(client);

        clockMillis.addAndGet(TTL_MILLIS + 1); // session expires

        space.record(new AttributeOperation(X, "name", null, "renamed"));
        new ControllerSyncGateway(client, space).commit(LOG); // recovers, firing the listener

        assertEquals(java.util.List.of("reauthenticating", "reauthenticated:true"), events,
                "the state machine saw the reconnect begin and succeed");
        space.close();
    }

    @Test
    void withoutAutoReauthTheExpiredSessionSurfacesAsAnAuthenticationError() {
        RepositoryHttpClient client = new RepositoryHttpClient(baseUri, HttpClient.newHttpClient());
        client.login("alice", "pw"); // no withAutoReauthentication

        InMemoryProject initial = new InMemoryProject();
        initial.addElement(ModelElement.create(X, "Thing"));
        client.share("P", initial, LOG);
        ProjectSpace space = space(client);

        clockMillis.addAndGet(TTL_MILLIS + 1); // session expires

        space.record(new AttributeOperation(X, "name", null, "renamed"));
        assertThrows(AuthenticationException.class,
                () -> new ControllerSyncGateway(client, space).commit(LOG),
                "with no recovery the stale session surfaces as an authentication failure");
        space.close();
    }

    private static ProjectSpace space(RepositoryHttpClient client) {
        CheckoutResult checkout = client.checkout("P", Branch.DEFAULT);
        return new ProjectSpace("P", checkout.project(), checkout.version());
    }
}
