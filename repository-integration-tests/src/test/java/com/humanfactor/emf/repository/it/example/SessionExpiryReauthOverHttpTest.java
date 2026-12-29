package com.humanfactor.emf.repository.it.example;

import com.humanfactor.emf.repository.api.BlobRef;
import com.humanfactor.emf.repository.api.CheckoutResult;
import com.humanfactor.emf.repository.blob.InMemoryBlobStore;
import com.humanfactor.emf.repository.change.ChangePackage;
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
    void aLargeRequestAfterTheSessionExpiresIsSentAgain() {
        RepositoryHttpClient client = new RepositoryHttpClient(baseUri, HttpClient.newHttpClient())
                .withAutoReauthentication("alice", "pw");
        java.util.Map<String, String> failed = new java.util.TreeMap<>();
        for (int size : new int[] {21, 300_000, 5_000_000}) {
            client.login("alice", "pw");
            String text = incompressible(size);
            InMemoryProject small = new InMemoryProject();
            small.addElement(ModelElement.create(X, "Thing"));
            InMemoryProject large = new InMemoryProject();
            large.addElement(ModelElement.create(X, "Thing"));
            large.element(X).setAttribute("name", text);
            ChangePackage change = new ChangePackage(
                    java.util.List.of(new AttributeOperation(X, "name", null, text)), LOG);
            VersionId plain = client.share("plain" + size, small, LOG);
            VersionId streamed = client.share("streamed" + size, small, LOG);
            client.share("source" + size, large, LOG);
            byte[] history = client.exportHistory("source" + size);

            java.util.Map<String, Runnable> requests = new java.util.LinkedHashMap<>();
            requests.put("plain", () -> client.commit("plain" + size, Branch.DEFAULT, plain, change, LOG));
            requests.put("streamed",
                    () -> client.commitStream("streamed" + size, Branch.DEFAULT, streamed, change, LOG, null));
            requests.put("shared", () -> client.share("shared" + size, large, LOG));
            requests.put("imported", () -> client.importHistory("imported" + size, history));
            byte[] ecore = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            requests.put("described", () -> {
                client.uploadMetamodel("source" + size, ecore);
                assertArrayEquals(ecore, client.downloadMetamodel("source" + size));
            });
            requests.put("catalogued", () -> {
                client.putCatalogMetamodel("urn:" + size, ecore);
                assertArrayEquals(ecore, client.catalogMetamodel("urn:" + size));
            });
            requests.forEach((name, request) -> {
                clockMillis.addAndGet(TTL_MILLIS + 1); // session expires before the request
                try {
                    request.run();
                    if (!name.equals("described") && !name.equals("catalogued")) {
                        assertEquals(text, client.checkout(name + size, Branch.DEFAULT).project().element(X)
                                .getAttribute("name"), name + " " + size);
                    }
                } catch (RuntimeException e) {
                    failed.put(name + " " + size, e + " / " + e.getCause());
                }
            });
        }
        assertEquals(java.util.Map.of(), failed);
    }

    /**
     * Below 1 MiB the content goes out at once, and again after signing in. From there on the client asks first, so the
     * content goes out once.
     */
    @Test
    void largeContentIsNotSentUntilTheSessionIsKnownToBeGood() {
        java.util.List<String> seen = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        com.humanfactor.emf.repository.transport.jetty.JettyHttpServer recording =
                new com.humanfactor.emf.repository.transport.jetty.JettyHttpServer(exchange -> {
                    seen.add(exchange.path());
                    server.handle(exchange);
                }, 0).start();
        try {
            RepositoryHttpClient client = new RepositoryHttpClient(
                    URI.create("http://localhost:" + recording.port()), HttpClient.newHttpClient())
                    .withAutoReauthentication("alice", "pw");
            client.login("alice", "pw");
            for (boolean large : new boolean[] {false, true}) {
                String n = large ? "L" : "S";
                String text = incompressible(large ? 3_000_000 : 3_000);
                byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                InMemoryProject small = new InMemoryProject();
                small.addElement(ModelElement.create(X, "Thing"));
                InMemoryProject big = new InMemoryProject();
                big.addElement(ModelElement.create(X, "Thing"));
                big.element(X).setAttribute("name", text);
                ChangePackage change = new ChangePackage(
                        java.util.List.of(new AttributeOperation(X, "name", null, text)), LOG);
                VersionId plain = client.share("plain" + n, small, LOG);
                VersionId streamed = client.share("streamed" + n, small, LOG);
                client.share("source" + n, big, LOG);
                byte[] history = client.exportHistory("source" + n);

                java.util.Map<String, Runnable> requests = new java.util.LinkedHashMap<>();
                requests.put("/blobs", () -> client.putBlob(bytes));
                requests.put("/blobs ", () -> assertArrayEquals(bytes,
                        client.getBlob(client.putBlob(new java.io.ByteArrayInputStream(bytes)))));
                requests.put("/projects/plain" + n + "/commit",
                        () -> client.commit("plain" + n, Branch.DEFAULT, plain, change, LOG));
                requests.put("/projects/streamed" + n + "/commit-stream",
                        () -> client.commitStream("streamed" + n, Branch.DEFAULT, streamed, change, LOG, null));
                requests.put("/projects/shared" + n + "/share", () -> client.share("shared" + n, big, LOG));
                requests.put("/projects/source" + n + "/metamodelContent",
                        () -> client.uploadMetamodel("source" + n, bytes));
                if (large) {
                    requests.put("/projects/imported/importHistoryBinary",
                            () -> client.importHistory("imported", history));
                }
                requests.forEach((key, request) -> {
                    String path = key.trim();
                    for (boolean expired : new boolean[] {true, false}) {
                        if (!expired && !path.equals("/blobs")) {
                            continue; // a second commit or share would be refused
                        }
                        if (expired) {
                            clockMillis.addAndGet(TTL_MILLIS + 1);
                        }
                        seen.clear();
                        request.run();
                        seen.removeIf(other -> other.startsWith("/blobs/"));
                        java.util.List<String> expected = new java.util.ArrayList<>();
                        expected.add(large ? "/metamodels" : path);
                        if (expired) {
                            expected.add("/login");
                        }
                        if (large || expired) {
                            expected.add(path);
                        }
                        assertEquals(expected, seen, path + (expired ? " on an expired session" : ""));
                    }
                });
            }
        } finally {
            recording.stop();
        }
    }

    @Test
    void largeContentIsNotSentWhenSigningInAgainFails() {
        RepositoryHttpClient client = new RepositoryHttpClient(baseUri, HttpClient.newHttpClient())
                .withAutoReauthentication("alice", "changed since");
        client.login("alice", "pw");
        clockMillis.addAndGet(TTL_MILLIS + 1);

        assertThrows(AuthenticationException.class, () -> client.putBlob(new byte[5_000_000]));
        assertThrows(AuthenticationException.class,
                () -> client.putBlob(new java.io.ByteArrayInputStream(new byte[5_000_000])));
    }

    @Test
    void aRequestIsNotMadeAgainWhenTheConnectionBreaksWithAGoodSession() throws Exception {
        java.util.concurrent.atomic.AtomicInteger logins = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger imports = new java.util.concurrent.atomic.AtomicInteger();
        com.sun.net.httpserver.HttpServer breaking = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("localhost", 0), 0);
        breaking.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            String path = exchange.getRequestURI().getPath();
            if (path.endsWith("/importHistoryBinary")) {
                imports.incrementAndGet();
                exchange.sendResponseHeaders(200, 100);
                exchange.getResponseBody().write('{'); // the answer breaks off
                exchange.getResponseBody().flush();
                exchange.close();
                return;
            }
            byte[] answer = (path.equals("/login") ? "{\"sessionId\":\"s" + logins.incrementAndGet() + "\"}"
                    : "{\"projects\":[]}").getBytes();
            exchange.sendResponseHeaders(200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        breaking.start();
        try {
            RepositoryHttpClient client = new RepositoryHttpClient(
                    URI.create("http://localhost:" + breaking.getAddress().getPort()), HttpClient.newHttpClient())
                    .withAutoReauthentication("alice", "pw");
            client.login("alice", "pw");

            assertThrows(com.humanfactor.emf.repository.transport.TransportException.class,
                    () -> client.importHistory("P", new byte[21]));
            assertEquals(1, imports.get(), "the session was good, so it was not the reason to import again");
            assertEquals(1, logins.get());
        } finally {
            breaking.stop(0);
        }
    }

    /* Random, because the client compresses what it sends. */
    private static String incompressible(int size) {
        byte[] random = new byte[size * 3 / 4];
        new java.util.Random(size).nextBytes(random);
        return java.util.Base64.getEncoder().encodeToString(random);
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
