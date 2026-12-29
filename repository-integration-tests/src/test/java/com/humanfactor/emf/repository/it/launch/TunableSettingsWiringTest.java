package com.humanfactor.emf.repository.it.launch;

import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.security.Role;
import com.humanfactor.emf.repository.api.LockUnavailableException;
import com.humanfactor.emf.repository.api.admin.AuditEvent;
import com.humanfactor.emf.repository.api.admin.Job;
import com.humanfactor.emf.repository.api.admin.JobStatus;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.launch.ServerLauncher;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.security.Credentials;
import com.humanfactor.emf.repository.security.SessionId;
import com.humanfactor.emf.repository.transport.http.client.RepositoryHttpClient;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <b>The six settings that had a {@code withX} builder and no config key</b> (PROD-06's last residual).
 *
 * <p>Each was a real knob on a shipped component — the node drain timeout, the SSE follower budget, the
 * re-authorization interval for live streams and presence sockets, the campaign lease and retry budget, and
 * read-repair — reachable only by an embedder that constructed the component itself. For anyone deploying the
 * server they were constants wearing the shape of settings. They were declared, with reasons, as {@code UNTUNED}
 * in {@code CompositionSurfaceTest}; those declarations are gone, and each key is proven here.
 *
 * <p><b>Every test observes the setting's effect, never that the launcher called a builder.</b> That distinction
 * is not pedantic here — it is the whole reason two of these tests exist in the shape they do:
 *
 * <ul>
 *   <li>The drain lives on <em>two</em> classes. {@code RepositoryHttpServer.withGracefulStopSeconds} is what a
 *       reader of the launcher sees, and under the default Jetty provider it does nothing at all: the
 *       {@code RepositoryHttpServer} is handler-only and Jetty holds the socket. Wiring only that one would have
 *       been a knob that reads as configured and severs every request anyway — §2.10's failure mode exactly. So
 *       the drain is asserted <b>on both providers</b>, and {@code JettyHttpServer} grew its own
 *       {@code withGracefulStopSeconds} to have anything to assert.</li>
 *   <li>The campaign lease and retry budget were <em>unobservable</em> before this work: the lease is zeroed by
 *       {@code finish}, and the attempt count appeared nowhere. Rather than settle for asserting the launcher
 *       constructs a runner, {@code CampaignRunner} now reports both — the lease in its start record, the
 *       attempts in its failure — which an operator watching a stuck or failing campaign wants regardless.
 *       <b>A setting nothing can observe is a setting nothing can test</b>; the fix is to make it observable,
 *       not to lower the standard of proof.</li>
 * </ul>
 *
 * <p>Each test pairs the configured value with a control, because "the server did the thing" is a claim that
 * passes for boring reasons — a node that refuses every stream refuses the third one too.
 */
class TunableSettingsWiringTest {

    private static final LogMessage LOG = new LogMessage("admin", Instant.EPOCH, "seed");
    private static final ModelElementId BOOK = ModelElementId.fromString("b0");
    private static final AtomicInteger DB = new AtomicInteger();

    private static ServerLauncher.Config config(String url, Map<String, String> extra) {
        Map<String, String> env = new LinkedHashMap<>(Map.of(
                "VELLUM_REPOSITORY_PORT", "0",
                "VELLUM_ADMIN_PORT", "0",
                "VELLUM_USERS", "admin:secret",
                "VELLUM_OPERATORS", "admin",
                "VELLUM_DB_URL", url,
                "VELLUM_EVENTS_ENABLED", "true"));
        env.putAll(extra);
        return ServerLauncher.Config.fromEnvironment(env);
    }

    private static String freshUrl(String tag) {
        return "jdbc:h2:mem:tunable-" + tag + "-" + DB.incrementAndGet() + ";DB_CLOSE_DELAY=-1";
    }

    private static JdbcDataSource datasource(String url) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(url);
        return ds;
    }

    private static RepositoryHttpClient client(ServerLauncher.Node node) {
        RepositoryHttpClient c = new RepositoryHttpClient(
                URI.create("http://localhost:" + node.repositoryPort()), HttpClient.newHttpClient());
        c.login("admin", "secret");
        return c;
    }

    private static SessionId operator(ServerLauncher.Node node) {
        return node.sessions().login(new Credentials("admin", "secret")).id();
    }

    private static VersionId seed(ServerLauncher.Node node, String projectId) {
        InMemoryProject project = new InMemoryProject();
        project.addElement(ModelElement.create(BOOK, "Book"));
        return client(node).share(projectId, project, LOG);
    }

    private static String metrics(ServerLauncher.Node node) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + node.repositoryPort() + "/metrics"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString()).body();
    }

    // ---- vellum.request.max-bytes --------------------------------------------------------------------------

    /**
     * <b>The tunable this class did not cover, found by counting config keys rather than by reading it.</b>
     *
     * <p>Eighteen methods here pin tunables to their enforcers — the sync-lock lease, the stream budget, the
     * logout interval, the drain, the campaign lease and attempt budget, reencode-on-read. {@code
     * vellum.request.max-bytes} was not among them, and the only test in the tree that touches the limit is
     * {@code GzipOnTheJsonPortTest}, which calls {@code server.maxRequestBytes(...)} **directly on the
     * server**. So the limit is proven to be enforced and the key is proven to be read; nothing proved the
     * launcher carries one to the other.
     *
     * <p>Delete {@code repository.maxRequestBytes(ops.tunables().maxRequestBytes())} and the failure is not an
     * unbounded node — it is a node that silently enforces {@code EmbeddedServerPolicy}'s larger default. An
     * operator who <em>lowered</em> the ceiling deliberately keeps the one they were trying to move, which is
     * the quietest way for a limit to be wrong.
     *
     * <p>The rejection status is measured, not assumed: the server answers <b>413</b> once the body passes the
     * ceiling, so that is what is asserted, with the default-sized control below proving the same request is
     * otherwise fine.
     */
    @Test
    void theRequestCeilingIsWhatTheKeySays() throws Exception {
        String url = freshUrl("maxbytes");
        try (ServerLauncher.Node node = ServerLauncher.launch(
                config(url, Map.of("VELLUM_REQUEST_MAX_BYTES", "512")), datasource(url))) {
            int status = postBody(node, 4096);
            assertEquals(413, status,
                    "a 4 KiB body did not meet the ceiling's 413 on a node configured with "
                            + "vellum.request.max-bytes=512, so the key does not reach the server: it is "
                            + "enforcing EmbeddedServerPolicy's larger default instead, and an operator who "
                            + "lowered the limit still has the one they were trying to move. With the "
                            + "launcher's hand-off removed this reads 500 rather than a success -- the "
                            + "oversized body is not refused at the edge, it reaches the handler and fails "
                            + "deeper, which is why the assertion is the exact status and not merely "
                            + "\"not 2xx\". Saw status " + status);
        }
    }

    /** The control: unset, the same body is not refused, so the 413 above is the key and not the body. */
    @Test
    void theRequestCeilingDefaultsToSomethingThatAcceptsThisBody() throws Exception {
        String url = freshUrl("maxbytes-default");
        try (ServerLauncher.Node node = ServerLauncher.launch(config(url, Map.of()), datasource(url))) {
            assertNotEquals(413, postBody(node, 4096),
                    "the default ceiling refused a 4 KiB body, so the assertion above would pass whatever the "
                            + "key said -- it would be measuring the body, not the setting");
        }
    }

    // ---- vellum.import.max-bytes --------------------------------------------------------------------------

    /**
     * The history import's own ceiling is the configured one, for the request ceiling's reason above: delete
     * {@code repository.maxImportBytes(ops.tunables().maxImportBytes())} and an operator who lowered it keeps
     * the 1 GiB default without being told.
     */
    @Test
    void theImportCeilingIsWhatTheKeySays() throws Exception {
        String url = freshUrl("importbytes");
        try (ServerLauncher.Node node = ServerLauncher.launch(
                config(url, Map.of("VELLUM_IMPORT_MAX_BYTES", "512")), datasource(url))) {
            assertEquals(413, postBundle(node, 4096),
                    "a 4 KiB bundle was not refused with 413 on a node configured with "
                            + "vellum.import.max-bytes=512, so the key does not reach the import route");
        }
    }

    /** The control: unset, the same bundle is not refused for its size, so the 413 above is the key. */
    @Test
    void theImportCeilingDefaultsToSomethingThatAcceptsThisBundle() throws Exception {
        String url = freshUrl("importbytes-default");
        try (ServerLauncher.Node node = ServerLauncher.launch(config(url, Map.of()), datasource(url))) {
            assertNotEquals(413, postBundle(node, 4096),
                    "the default import ceiling refused 4 KiB, so the test above would pass whatever the key said");
        }
    }

    /** {@code bytes} bytes POSTed as a history bundle, signed in, returning the status uninterpreted. */
    private static int postBundle(ServerLauncher.Node node, int bytes) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(
                                "http://localhost:" + node.repositoryPort() + "/projects/sized/importHistoryBinary"))
                        .header("Content-Type", "application/octet-stream")
                        .header("X-Session-Id", operator(node).value())
                        .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[bytes]))
                        .build(),
                HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    /** A POST of {@code bytes} bytes to a real route, returning the status rather than interpreting it. */
    private static int postBody(ServerLauncher.Node node, int bytes) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + node.repositoryPort() + "/login"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"padding\":\"" + "x".repeat(bytes) + "\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    // ---- vellum.sync.lock-lease (spec 7.3) ----------------------------------------------------------------

    /**
     * The sync lock's lease is the one configured — observed as the remaining lease a refusal reports.
     *
     * <h2>Why the refusal is the observable</h2>
     * {@code CompositionSurfaceTest} cannot see this key wired: {@code withLeaseMillis} now exists on two classes
     * (the {@code LockManager} and the campaign runner), so its name-based match reads either call as covering
     * both. That is the blind spot it declares rather than hides, and the answer it prescribes is to prove the
     * setting by its effect, here.
     *
     * <p>The effect is doubly useful because it is the same value a waiting client needs: the lease a refusal
     * reports is what caps its backoff, so this covers the key reaching the manager AND the manager's number
     * reaching a contender across the wire. Asserted as a band, not an equality — the clock advances between the
     * grant and the refusal, so the remaining lease is always slightly under the configured one.
     */
    @Test
    void aRefusedLockReportsTheConfiguredLease() throws Exception {
        String url = freshUrl("lock-lease");
        try (ServerLauncher.Node node = ServerLauncher.launch(
                config(url, Map.of("VELLUM_USERS", "admin:secret,bob:pw", "VELLUM_SYNC_LOCK_LEASE", "5s")),
                datasource(url))) {
            seed(node, "locked");
            RepositoryHttpClient admin = client(node);
            admin.grantRole("locked", "bob", Role.WRITER);
            admin.acquireLock("locked", "admin");

            RepositoryHttpClient bob = new RepositoryHttpClient(
                    URI.create("http://localhost:" + node.repositoryPort()), HttpClient.newHttpClient());
            bob.login("bob", "pw");
            LockUnavailableException refused = assertThrows(LockUnavailableException.class,
                    () -> bob.acquireLock("locked", "bob"));

            assertTrue(refused.hasRemainingLease(),
                    "the refusal carried no remaining lease, so a waiting client is back to a blind backoff and "
                            + "cannot say why it gave up");
            assertTrue(refused.remainingLeaseMillis() > 0 && refused.remainingLeaseMillis() <= 5_000,
                    "expected a remaining lease within the configured 5s, saw " + refused.remainingLeaseMillis()
                            + " ms: vellum.sync.lock-lease does not reach the LockManager");
        }
    }

    /** The control: unset, a refusal reports the documented 30s default rather than the 5s above. */
    @Test
    void theSyncLockLeaseDefaultsTo30Seconds() throws Exception {
        String url = freshUrl("lock-lease-default");
        try (ServerLauncher.Node node = ServerLauncher.launch(
                config(url, Map.of("VELLUM_USERS", "admin:secret,bob:pw")), datasource(url))) {
            seed(node, "locked");
            RepositoryHttpClient admin = client(node);
            admin.grantRole("locked", "bob", Role.WRITER);
            admin.acquireLock("locked", "admin");

            RepositoryHttpClient bob = new RepositoryHttpClient(
                    URI.create("http://localhost:" + node.repositoryPort()), HttpClient.newHttpClient());
            bob.login("bob", "pw");
            LockUnavailableException refused = assertThrows(LockUnavailableException.class,
                    () -> bob.acquireLock("locked", "bob"));

            assertTrue(refused.remainingLeaseMillis() > 5_000,
                    "the unset default is not well above 5s, so the test above may be reading a value the key "
                            + "did not set. Saw " + refused.remainingLeaseMillis() + " ms");
        }
    }

    // ---- vellum.commit.token-retention (spec 14.3) --------------------------------------------------------

    /** Tokens go once they are as old as the setting says, without a commit asking for it, and stay by default. */
    @Test
    void commitTokensAreForgottenWhenTheSettingSays() throws Exception {
        for (String retention : new String[] {"1s", "0s", null}) {
            String url = freshUrl("commit-tokens");
            try (ServerLauncher.Node node = ServerLauncher.launch(config(url,
                    retention == null ? Map.of() : Map.of("VELLUM_COMMIT_TOKEN_RETENTION", retention)), datasource(url))) {
                seed(node, "p");
                client(node).commit("p", Branch.DEFAULT, VersionId.of("v0"), new ChangePackage(
                        List.of(new AttributeOperation(BOOK, "note", null, "n")), LOG), LOG);
                long deadline = System.nanoTime() + (retention != null && retention.equals("1s") ? 20_000_000_000L : 3_000_000_000L);
                while (tokens(url) > 0 && System.nanoTime() < deadline) {
                    Thread.sleep(100);
                }
                assertEquals("1s".equals(retention) ? 0 : 1, tokens(url), "with " + retention);
            }
        }
    }

    private static int tokens(String url) throws SQLException {
        try (Connection c = datasource(url).getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM commit_tokens")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    // ---- vellum.events.max-streams (PROD-14) --------------------------------------------------------------

    /**
     * The follower budget is exported, so an operator can watch usage against it — which makes it the honest
     * observable for the key as well: the number the node is enforcing, read from the node.
     */
    @Test
    void theEventStreamBudgetIsWhatTheKeySays() throws Exception {
        String url = freshUrl("streams");
        try (ServerLauncher.Node node = ServerLauncher.launch(
                config(url, Map.of("VELLUM_EVENTS_MAX_STREAMS", "7")), datasource(url))) {
            assertTrue(metrics(node).contains("vellum_event_streams_max 7"),
                    "the node is enforcing a follower budget other than the configured 7: "
                            + "vellum.events.max-streams does not reach the server");
        }
    }

    /** The control: unset, the node enforces the documented default rather than 7 by coincidence. */
    @Test
    void theEventStreamBudgetDefaultsTo256() throws Exception {
        String url = freshUrl("streams-default");
        try (ServerLauncher.Node node = ServerLauncher.launch(config(url, Map.of()), datasource(url))) {
            assertTrue(metrics(node).contains("vellum_event_streams_max 256"),
                    "the unset default is not 256, so the test above may be reading a value the key did not set");
        }
    }

    /** ...and the budget is enforced, not merely reported: past it, subscribing is refused with 503. */
    @Test
    void subscribingPastTheConfiguredBudgetIsRefused() throws Exception {
        String url = freshUrl("streams-enforced");
        try (ServerLauncher.Node node = ServerLauncher.launch(
                config(url, Map.of("VELLUM_EVENTS_MAX_STREAMS", "1")), datasource(url))) {
            seed(node, "watched");
            HttpClient http = HttpClient.newHttpClient();
            HttpResponse<InputStream> first = openStream(http, node, "watched");
            assertEquals(200, first.statusCode(), "the first stream is within a budget of 1");
            try {
                assertEquals(503, openStream(http, node, "watched").statusCode(),
                        "a second stream was admitted against a budget of 1, so the configured number is "
                                + "reported by /metrics but not enforced");
            } finally {
                first.body().close();
            }
        }
    }

    // ---- vellum.events.reauthorization-interval -----------------------------------------------------------

    /**
     * <b>An already-open stream must stop serving a session that has since been logged out.</b> The interval is
     * how long that takes; {@code 0s} re-checks on every event, so the first event after the logout severs it.
     *
     * <p>This is the security-relevant half of the pair. Revocation of a role is pushed and severs at once, so
     * the interval covers only what nothing can announce — a session that expired or was logged out — which is
     * precisely the case an operator tightening this key is thinking about.
     *
     * <p><b>Two commits, not one</b>, and the reason is a property of {@code ChannelReauthorization} worth
     * knowing before reading either test: the first tick <em>always</em> checks, whatever the interval, so that a
     * session which died between the handshake and the first event is caught on that event rather than an
     * interval later. A one-commit test therefore severs on any interval and measures nothing. The first commit
     * here spends that free check while the session is still good; only the second is inside the throttle.
     */
    @Test
    void aLoggedOutSessionsStreamIsSeveredAtTheConfiguredInterval() throws Exception {
        String url = freshUrl("reauth-zero");
        try (ServerLauncher.Node node = ServerLauncher.launch(
                config(url, Map.of("VELLUM_EVENTS_REAUTHORIZATION_INTERVAL", "0s")), datasource(url))) {
            VersionId head = seed(node, "watched");
            HttpClient http = HttpClient.newHttpClient();
            SessionId watcher = operator(node);
            HttpResponse<InputStream> stream = openStream(http, node, "watched", watcher);
            assertEquals(200, stream.statusCode());
            try (BufferedReader lines = reader(stream)) {
                assertEquals(": connected", lines.readLine(), "the stream is established");

                RepositoryHttpClient writer = client(node);
                VersionId next = writer.commit("watched", Branch.DEFAULT, head, retitle("v1"), LOG);
                assertTrue(nextEvent(lines).startsWith("data: "), "the stream delivers while the session is good");

                node.sessions().logout(watcher);
                writer.commit("watched", Branch.DEFAULT, next, retitle("v2"), LOG);

                assertEquals("event: expired", nextEvent(lines),
                        "the stream kept serving a logged-out session: the re-authorization interval of 0s did "
                                + "not reach the stream gate, so vellum.events.reauthorization-interval sets "
                                + "nothing and the stream re-checks on the built-in schedule instead");
            }
        }
    }

    /**
     * The control, and it is what makes the test above about the <em>interval</em> rather than about the gate
     * existing at all. On the 20s default the same logout leaves the same stream delivering, because the second
     * event falls inside the throttle window — so the 0s node severing there is the key taking effect.
     */
    @Test
    void onTheDefaultIntervalTheSameLogoutDoesNotSeverImmediately() throws Exception {
        String url = freshUrl("reauth-default");
        try (ServerLauncher.Node node = ServerLauncher.launch(config(url, Map.of()), datasource(url))) {
            VersionId head = seed(node, "watched");
            HttpClient http = HttpClient.newHttpClient();
            SessionId watcher = operator(node);
            HttpResponse<InputStream> stream = openStream(http, node, "watched", watcher);
            try (BufferedReader lines = reader(stream)) {
                assertEquals(": connected", lines.readLine());

                RepositoryHttpClient writer = client(node);
                VersionId next = writer.commit("watched", Branch.DEFAULT, head, retitle("v1"), LOG);
                assertTrue(nextEvent(lines).startsWith("data: "));

                node.sessions().logout(watcher);
                writer.commit("watched", Branch.DEFAULT, next, retitle("v2"), LOG);

                assertTrue(nextEvent(lines).startsWith("data: "),
                        "the default-interval node severed the stream on the second event too, so the 0s test "
                                + "above proves nothing about the interval");
            }
        }
    }

    // ---- vellum.drain.timeout (PROD-04) -------------------------------------------------------------------

    /**
     * <b>A launched node with a drain configured waits for a request in flight; one without severs it.</b>
     *
     * <p>Proven on the <b>JDK</b> provider, and the choice of fixture took three attempts that are worth
     * recording, because each wrong one <em>would have reported a correctly wired drain as broken</em>:
     *
     * <ol>
     *   <li>A follower parked on an event stream. It gives the drain nothing to do: a stream is handed to its own
     *       executor once established, precisely so it does not hold a request thread (see
     *       {@code EventStreamBudgetTest}), so no exchange is open at all.</li>
     *   <li>A very large commit, to occupy a handler with real work. The transport refuses a body that size
     *       before the handler ever sees it.</li>
     *   <li>A {@code POST} whose declared body never fully arrives — which is what this uses. The handler is
     *       entered and blocks reading, so the exchange is genuinely open, and it is a realistic shape for what
     *       the drain exists for: a client part-way through sending when the node is asked to stop.</li>
     * </ol>
     *
     * <p><b>The same fixture does not measure Jetty</b>, and that is a fact about Jetty rather than about the
     * wiring: its graceful shutdown waits for handlers doing work and abandons one blocked waiting on a client
     * that has stopped sending. That is a defensible line — a drain should protect accepted work, not hostage a
     * shutdown to a silent peer — but it means the Jetty half of this key needs the different proof below.
     */
    @Test
    void aConfiguredDrainMakesShutdownWaitOnTheJdkProvider() throws Exception {
        assertEquals(true, drainTakesAtLeast("jdk", "3s", 2_000L),
                "with vellum.drain.timeout=3s a shutdown severed a request that was still arriving: the key "
                        + "does not reach the server, so a rolling deploy fails every in-flight client");
    }

    /** The control: no drain, the same half-sent request, and shutdown is immediate. */
    @Test
    void withoutADrainShutdownIsImmediateOnTheJdkProvider() throws Exception {
        assertEquals(false, drainTakesAtLeast("jdk", null, 2_000L),
                "an unconfigured node also took seconds to stop, so the wait measured above is not the drain");
    }

    /**
     * <b>The Jetty half.</b> {@code JettyHttpServer} is the provider a default deployment runs and the thing
     * that holds the socket, so the drain has to be set there too — on the handler-only
     * {@code RepositoryHttpServer} alone it would read as configured and sever everything anyway. Asserted
     * against the component, with a handler that is genuinely busy, because that is what Jetty's graceful
     * shutdown waits for and no request a launched node serves stays busy for seconds.
     *
     * <p><b>The observable is whether the client gets its answer, not how long {@code stop()} takes</b>, and the
     * difference is the whole point. A first version of this test timed the shutdown; its control then failed,
     * because Jetty joins its thread pool on the way down and so waits for a running handler either way. That
     * test would have passed against a server with no drain at all — a vacuous green, caught only because the
     * control was written. What the drain actually buys is that the finished response is <em>delivered</em>: the
     * connector stays up until in-flight exchanges complete instead of closing under them.
     */
    @Test
    void aDrainedJettyServerStillDeliversAnInFlightResponse() throws Exception {
        assertEquals("delivered", jettyShutdownOutcome(5),
                "JettyHttpServer.withGracefulStopSeconds(5) let the connector close under a request that was "
                        + "still being served, so the client sees a severed connection instead of the answer it "
                        + "was owed — the default provider severs in-flight work however vellum.drain.timeout "
                        + "is set");
    }

    /** The control: no drain, the same busy handler, and the client's connection dies before the answer. */
    @Test
    void anUndrainedJettyServerSeversTheInFlightResponse() throws Exception {
        assertEquals("severed", jettyShutdownOutcome(0),
                "an undrained Jetty server also delivered the response, so the delivery above is not the drain "
                        + "and this key changes nothing on the default provider");
    }

    /**
     * <b>The one edge no effect test above reaches: that the launcher hands the configured value to the Jetty
     * servers.</b> Declared as the weak check it is, rather than left to
     * {@code CompositionSurfaceTest} — which cannot see it at all, because {@code withGracefulStopSeconds} is now
     * defined on two classes and that guard matches builders by name, so the {@code RepositoryHttpServer} call
     * alone satisfies it.
     *
     * <p>A source assertion is worth little on its own. It is worth something here because the two tests above
     * establish that both ends work, leaving exactly one link unproven, and because the failure it guards
     * against is specific and has happened: someone tidies the launcher, keeps the call a reader expects to see,
     * and drops the one that matters on the provider a default deployment runs.
     */
    @Test
    void theLauncherSetsTheDrainOnEveryServerItStops() throws Exception {
        String launcher = java.nio.file.Files.readString(repoRoot().resolve(
                "repository-server/src/main/java/com/humanfactor/emf/repository/launch/ServerLauncher.java"),
                StandardCharsets.UTF_8);
        int calls = launcher.split("withGracefulStopSeconds\\(", -1).length - 1;
        assertEquals(3, calls,
                "the launcher no longer sets the drain on all three servers it stops (the RepositoryHttpServer "
                        + "handler, the Jetty repository server, the Jetty admin server). Dropping either Jetty "
                        + "call leaves vellum.drain.timeout configured and inert on the default provider, and "
                        + "no test above can see it");
    }

    private static java.nio.file.Path repoRoot() {
        java.nio.file.Path dir = java.nio.file.Path.of("").toAbsolutePath();
        while (dir != null && !java.nio.file.Files.isDirectory(dir.resolve("repository-server"))) {
            dir = dir.getParent();
        }
        return java.util.Objects.requireNonNull(dir, "repository-server not found above the working directory");
    }

    /**
     * Starts a bare Jetty server whose handler works for three seconds, asks a client for that response, stops
     * the server mid-handler, and reports what the client got: {@code "delivered"} or {@code "severed"}.
     */
    private static String jettyShutdownOutcome(int drainSeconds) throws Exception {
        com.humanfactor.emf.repository.transport.jetty.JettyHttpServer server =
                new com.humanfactor.emf.repository.transport.jetty.JettyHttpServer(ex -> {
                    try {
                        Thread.sleep(3_000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    try (var os = ex.beginResponse(200, 2)) {
                        os.write("ok".getBytes(StandardCharsets.UTF_8));
                    }
                }, 0).withGracefulStopSeconds(drainSeconds).start();

        java.util.concurrent.CompletableFuture<String> outcome = new java.util.concurrent.CompletableFuture<>();
        Thread caller = new Thread(() -> {
            try (java.net.Socket sock = new java.net.Socket("localhost", server.port())) {
                sock.setSoTimeout(15_000);
                sock.getOutputStream().write(
                        "GET /busy HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                sock.getOutputStream().flush();
                String response = new String(sock.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                outcome.complete(response.contains("200") && response.endsWith("ok") ? "delivered" : "severed");
            } catch (Exception severed) {
                outcome.complete("severed");
            }
        });
        caller.setDaemon(true);
        caller.start();
        Thread.sleep(500); // let the handler be entered and start working

        server.stop();
        return outcome.get(20, java.util.concurrent.TimeUnit.SECONDS);
    }

    /**
     * Boots a node, leaves one request mid-exchange, and reports how long {@code close()} took.
     *
     * <p>The half-sent {@code POST} is written on a raw socket rather than through {@link HttpClient}, because
     * the point is to declare a {@code Content-Length} and then not honour it — which a well-behaved client
     * cannot be made to do.
     */
    private static boolean drainTakesAtLeast(String provider, String drain, long millis) throws Exception {
        String url = freshUrl("drain-" + provider + "-" + (drain == null ? "off" : drain));
        Map<String, String> env = new LinkedHashMap<>(Map.of("VELLUM_HTTP_PROVIDER", provider));
        if (drain != null) {
            env.put("VELLUM_DRAIN_TIMEOUT", drain);
        }
        ServerLauncher.Node node = ServerLauncher.launch(config(url, env), datasource(url));
        long elapsed;
        try (java.net.Socket halfSent = new java.net.Socket("localhost", node.repositoryPort())) {
            var out = halfSent.getOutputStream();
            out.write(("POST /sessions HTTP/1.1\r\nHost: localhost\r\n"
                    + "Content-Type: application/json\r\nContent-Length: 200\r\n\r\n"
                    + "{\"username\":\"adm").getBytes(StandardCharsets.UTF_8));
            out.flush();
            Thread.sleep(250); // let the server pick the exchange up and block reading the rest

            long started = System.nanoTime();
            node.close();
            elapsed = (System.nanoTime() - started) / 1_000_000L;
        } finally {
            node.close(); // idempotent; covers the throw-before-close paths
        }
        return elapsed >= millis;
    }

    // ---- vellum.campaign.lease + vellum.campaign.max-attempts (PROD-11) -----------------------------------

    /**
     * The lease a campaign claims with is the one configured — read from the run's own start record, which is
     * where {@code CampaignRunner} now reports it. Before this work the value was unobservable: {@code finish}
     * zeroes {@code jobs.lease_expiry}, so by the time a synchronous campaign returns, the row no longer says
     * what the lease was.
     */
    @Test
    void aCampaignClaimsWithTheConfiguredLease() throws Exception {
        String url = freshUrl("lease");
        try (ServerLauncher.Node node = ServerLauncher.launch(
                config(url, Map.of("VELLUM_CAMPAIGN_LEASE", "90s")), datasource(url))) {
            seed(node, "swept");
            SessionId sid = operator(node);
            node.admin().startCampaign(sid, "retention");

            assertTrue(startRecord(node, sid).detail().contains("lease=90000ms"),
                    "the campaign claimed with a lease other than the configured 90s: "
                            + "vellum.campaign.lease does not reach the runner. Saw "
                            + startRecord(node, sid).detail());
        }
    }

    /** The control: unset, the runner claims with its documented 30s default. */
    @Test
    void theCampaignLeaseDefaultsTo30Seconds() throws Exception {
        String url = freshUrl("lease-default");
        try (ServerLauncher.Node node = ServerLauncher.launch(config(url, Map.of()), datasource(url))) {
            seed(node, "swept");
            SessionId sid = operator(node);
            node.admin().startCampaign(sid, "retention");
            assertTrue(startRecord(node, sid).detail().contains("lease=30000ms"),
                    "the unset default is not 30s, so the test above may be reading a value the key did not set");
        }
    }

    /**
     * <b>A failing item is tried exactly as many times as the budget allows.</b> Provoked the way a real one
     * arrives: a campaign over a tenant whose keys have been crypto-shredded, so every read of that project's
     * history fails inside the cipher and no number of retries will help — which is the case the budget exists
     * to bound.
     */
    @Test
    void aFailingCampaignItemSpendsTheConfiguredAttemptBudget() throws Exception {
        Job failed = campaignOverAShreddedTenant("1");
        assertEquals(JobStatus.FAILED, failed.status(),
                "the campaign over a shredded tenant's project did not fail, so this test is not measuring a "
                        + "retry budget at all: " + failed.detail());
        assertTrue(failed.detail().contains("after 1 attempt"),
                "the item was not tried exactly once against a budget of 1: vellum.campaign.max-attempts does "
                        + "not reach the runner. Saw " + failed.detail());
    }

    /** The control: unset, the same failing item spends the documented default of 3. */
    @Test
    void theAttemptBudgetDefaultsToThree() throws Exception {
        Job failed = campaignOverAShreddedTenant(null);
        assertEquals(JobStatus.FAILED, failed.status(), failed.detail());
        assertTrue(failed.detail().contains("after 3 attempts"),
                "the unset default is not 3 attempts, so the test above may be reading a value the key did not "
                        + "set. Saw " + failed.detail());
    }

    /**
     * Seeds an encrypted tenant, shreds it, then runs the retention campaign over its now-unreadable project.
     *
     * @param maxAttempts the value for {@code vellum.campaign.max-attempts}, or {@code null} to leave it unset
     */
    private static Job campaignOverAShreddedTenant(String maxAttempts) throws Exception {
        String url = freshUrl("attempts-" + (maxAttempts == null ? "default" : maxAttempts));
        JdbcDataSource ds = datasource(url);
        Map<String, String> env = new LinkedHashMap<>(Map.of(
                "VELLUM_KEYRING_MASTER", "test-master-secret-do-not-reuse",
                "VELLUM_ENCRYPTION_AT_REST", "true",
                "VELLUM_TENANTS", "acme",
                "VELLUM_GOVERNANCE_PROJECT_TENANTS", "acmeDocs=acme",
                "VELLUM_RETENTION_KEEP_VERSIONS", "1"));
        if (maxAttempts != null) {
            env.put("VELLUM_CAMPAIGN_MAX_ATTEMPTS", maxAttempts);
        }
        try (ServerLauncher.Node node = ServerLauncher.launch(config(url, env), ds)) {
            VersionId head = seed(node, "acmeDocs");
            client(node).commit("acmeDocs", Branch.DEFAULT, head, retitle("v1"), LOG);
            SessionId sid = operator(node);
            node.admin().deleteTenant(sid, "acme", "acme");
            return node.admin().startCampaign(sid, "retention");
        }
    }

    private static AuditEvent startRecord(ServerLauncher.Node node, SessionId sid) {
        return node.admin().recentAudit(sid, 200).stream()
                .filter(e -> "campaign-start".equals(e.action()) && e.detail() != null
                        && e.detail().contains("lease="))
                .findFirst()
                .orElseThrow(() -> new AssertionError("the campaign recorded no start with a lease; saw "
                        + node.admin().recentAudit(sid, 200).stream().map(AuditEvent::action).toList()));
    }

    // ---- vellum.store.reencode-on-read (PROD-01) ----------------------------------------------------------

    /**
     * <b>A read of an older-format blob rewrites it in the current one.</b> Proven on the bytes in the
     * {@code versions} table, because that is the whole point — the read's own answer is identical either way,
     * so a test that only checked the returned version would pass with read-repair off.
     */
    @Test
    void aReadUpgradesAnOldFormatBlobWhenTheKeyIsSet() throws Exception {
        String url = freshUrl("reencode-on");
        JdbcDataSource ds = datasource(url);
        try (ServerLauncher.Node node = ServerLauncher.launch(config(url, Map.of()), ds)) {
            seed(node, "aged");
        }
        plantFormat1(ds, "aged");
        assertEquals(1, formatByte(ds, "aged"), "the fixture is not an older-format blob");

        try (ServerLauncher.Node node = ServerLauncher.launch(
                config(url, Map.of("VELLUM_STORE_REENCODE_ON_READ", "true")), ds)) {
            assertNotNull(client(node).checkout("aged", Branch.DEFAULT));
            assertEquals(5, formatByte(ds, "aged"),
                    "the blob is still in the old format after a read: vellum.store.reencode-on-read does not "
                            + "reach the store, so a format rollout converges on nothing");
        }
    }

    /** The control: unset, the same read leaves the same blob alone — the default is off, and it holds. */
    @Test
    void withoutTheKeyTheSameReadLeavesTheBlobAlone() throws Exception {
        String url = freshUrl("reencode-off");
        JdbcDataSource ds = datasource(url);
        try (ServerLauncher.Node node = ServerLauncher.launch(config(url, Map.of()), ds)) {
            seed(node, "aged");
        }
        plantFormat1(ds, "aged");

        try (ServerLauncher.Node node = ServerLauncher.launch(config(url, Map.of()), ds)) {
            assertNotNull(client(node).checkout("aged", Branch.DEFAULT));
            assertEquals(1, formatByte(ds, "aged"),
                    "an unconfigured node upgraded the blob anyway, so read-repair is always on and the test "
                            + "above is not observing the key");
        }
    }

    /** Rewrites the project's stored blobs as the equivalent FORMAT_1 — drop the CRC32 trailer, set the byte. */
    private static void plantFormat1(JdbcDataSource ds, String projectId) throws SQLException {
        try (Connection c = ds.getConnection();
             var read = c.prepareStatement("SELECT id, data FROM versions WHERE project = ?")) {
            read.setString(1, projectId);
            Map<String, byte[]> planted = new LinkedHashMap<>();
            try (var rs = read.executeQuery()) {
                while (rs.next()) {
                    byte[] f2 = rs.getBytes(2);
                    byte[] f1 = java.util.Arrays.copyOf(f2, f2.length - 4);
                    f1[2] = 1;
                    planted.put(rs.getString(1), f1);
                }
            }
            try (var write = c.prepareStatement(
                    "UPDATE versions SET data = ? WHERE project = ? AND id = ?")) {
                for (Map.Entry<String, byte[]> e : planted.entrySet()) {
                    write.setBytes(1, e.getValue());
                    write.setString(2, projectId);
                    write.setString(3, e.getKey());
                    write.executeUpdate();
                }
            }
        }
    }

    private static int formatByte(JdbcDataSource ds, String projectId) throws SQLException {
        try (Connection c = ds.getConnection();
             var ps = c.prepareStatement("SELECT data FROM versions WHERE project = ? ORDER BY id")) {
            ps.setString(1, projectId);
            try (var rs = ps.executeQuery()) {
                return rs.next() ? rs.getBytes(1)[2] : -1;
            }
        }
    }

    // ---- harness -----------------------------------------------------------------------------------------

    private static com.humanfactor.emf.repository.change.ChangePackage retitle(String title) {
        return new com.humanfactor.emf.repository.change.ChangePackage(
                List.of(new com.humanfactor.emf.repository.operation.AttributeOperation(
                        BOOK, "title", null, title)), LOG);
    }

    private static HttpResponse<InputStream> openStream(HttpClient http, ServerLauncher.Node node, String project)
            throws Exception {
        return openStream(http, node, project, operator(node));
    }

    private static HttpResponse<InputStream> openStream(HttpClient http, ServerLauncher.Node node, String project,
                                                        SessionId sid) throws Exception {
        return http.send(
                HttpRequest.newBuilder(URI.create(
                                "http://localhost:" + node.repositoryPort() + "/projects/" + project + "/events"))
                        .header("X-Session-Id", sid.value())
                        .timeout(Duration.ofSeconds(20))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofInputStream());
    }

    private static BufferedReader reader(HttpResponse<InputStream> stream) {
        return new BufferedReader(new InputStreamReader(stream.body(), StandardCharsets.UTF_8));
    }

    /** The next non-blank line, so a heartbeat or a frame separator is not mistaken for the event. */
    private static String nextEvent(BufferedReader lines) throws Exception {
        for (String line = lines.readLine(); line != null; line = lines.readLine()) {
            if (!line.isBlank() && !line.equals(": connected")) {
                return line;
            }
        }
        return "<stream closed with no further event>";
    }
}
