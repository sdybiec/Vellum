package com.humanfactor.emf.repository.transport.http.server;

import com.humanfactor.emf.repository.api.UpdateSpan;
import com.humanfactor.emf.repository.transport.Json;
import com.humanfactor.emf.repository.transport.TransportException;
import com.humanfactor.emf.repository.transport.WireCodec;
import com.humanfactor.emf.repository.validate.ConformanceDryRun;
import com.humanfactor.emf.repository.validate.ConformanceSchemaCodec;
import com.humanfactor.emf.repository.validate.Violation;
import com.humanfactor.emf.repository.api.BlobRef;
import com.humanfactor.emf.repository.blob.BlobStore;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.admin.audit.AuditLog;
import com.humanfactor.emf.repository.admin.health.NodeHealth;
import com.humanfactor.emf.repository.admin.health.ServerMetrics;
import com.humanfactor.emf.repository.api.admin.AuditEvent;
import com.humanfactor.emf.repository.admin.audit.SecurityEventShipper;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.observability.PrometheusExporter;
import com.humanfactor.emf.repository.protocol.RequestCounters;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.protocol.RateLimiter;
import com.humanfactor.emf.repository.protocol.CommitToken;
import com.humanfactor.emf.repository.security.AccessDeniedException;
import com.humanfactor.emf.repository.security.LastAdminException;
import com.humanfactor.emf.repository.security.Role;
import com.humanfactor.emf.repository.security.AuthenticationException;
import com.humanfactor.emf.repository.security.Credentials;
import com.humanfactor.emf.repository.security.Session;
import com.humanfactor.emf.repository.security.SessionId;
import com.humanfactor.emf.repository.security.SessionManager;
import com.humanfactor.emf.repository.api.quota.BranchQuotaExceededException;
import com.humanfactor.emf.repository.api.AlreadyExistsException;
import com.humanfactor.emf.repository.api.ModelUpgradedException;
import com.humanfactor.emf.repository.api.ProjectInMaintenanceException;
import com.humanfactor.emf.repository.api.LockToken;
import com.humanfactor.emf.repository.api.LockUnavailableException;
import com.humanfactor.emf.repository.api.CommitRejectedException;
import com.humanfactor.emf.repository.api.quota.IdentityQuotaExceededException;
import com.humanfactor.emf.repository.api.quota.MetamodelTypeQuotaExceededException;
import com.humanfactor.emf.repository.api.quota.OperationTypeQuotaExceededException;
import com.humanfactor.emf.repository.api.quota.ProjectQuotaExceededException;
import com.humanfactor.emf.repository.api.quota.RoleQuotaExceededException;
import com.humanfactor.emf.repository.api.quota.TenantQuotaExceededException;
import com.humanfactor.emf.repository.api.quota.WindowedQuotaExceededException;
import com.humanfactor.emf.repository.api.CheckoutResult;
import com.humanfactor.emf.repository.server.ChannelReauthorization;
import com.humanfactor.emf.repository.server.SecuredRepositoryService;
import com.humanfactor.emf.repository.api.ValidationException;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;
import com.humanfactor.emf.repository.transport.HttpCompression;
import com.humanfactor.emf.repository.transport.ServerExchange;
import com.humanfactor.emf.repository.transport.http.NodeDrainingException;
import com.humanfactor.emf.repository.transport.http.PayloadTooLargeException;
import com.humanfactor.emf.repository.api.admin.NodeReadiness;
import com.humanfactor.emf.repository.api.admin.ProbeResult;
import com.humanfactor.emf.repository.transport.TransportHeaders;
import com.humanfactor.emf.repository.transport.VersionSummaries;
import com.humanfactor.emf.repository.transport.VersionSummary;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import javax.net.ssl.SSLContext;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * The JSON/HTTP(S) transport endpoint (spec §3.2, §14.7): binds a {@link SecuredRepositoryService}
 * to a socket and exposes the client-facing repository operations as JSON over HTTP. Supplying
 * an {@link SSLContext} makes it HTTPS (the production requirement, §14.7); omitting it is for
 * loopback tests only.
 *
 * <p>This is one binding behind the transport <em>seam</em>: it encodes/decodes exclusively
 * through {@link WireCodec}, so a different wire format (e.g. a Hessian binding) can be dropped
 * in without touching the service. Domain failures are mapped to HTTP status codes and the
 * {@link com.humanfactor.emf.repository.transport.http.client.RepositoryHttpClient RepositoryHttpClient} maps them back to the original exception types, so a remote call
 * fails exactly as the equivalent in-process call would.
 *
 * <p>Idempotent commit is wired: a client may send an {@code X-Idempotency-Key} header, which
 * becomes the {@link CommitToken} so a retried commit after a lost response is de-duplicated
 * (spec §14.3). A client may also send an {@code X-Declared-Metamodel} header naming the metamodel it was
 * generated from, which the service refuses when it is not the project's — a {@code 409} whose
 * {@code X-Vellum-Conflict} is {@code metamodel-skew}.
 *
 * <p>Connection and timeout tuning (spec §14.7): the {@linkplain #RepositoryHttpServer(
 * SecuredRepositoryService, SessionManager, int, SSLContext, int) connection backlog} bounds the
 * kernel accept queue, {@link #withWorkerThreads}/{@link #withExecutor} serve connections on a
 * bounded pool (concurrently, instead of one-at-a-time on the dispatcher thread),
 * {@link #withGracefulStopSeconds} drains in-flight exchanges on shutdown, and
 * {@link #tuneRequestProcessingLimits} caps how long a single request/response may take (a
 * slow-client backstop).
 */
public final class RepositoryHttpServer {

    private static final String SESSION_HEADER = TransportHeaders.SESSION;
    private static final String IDEMPOTENCY_HEADER = "X-Idempotency-Key";
    /**
     * The metamodel id a committing client declares it was generated from (§14.1's vintage check). A header
     * rather than a body field so the streaming commit path carries it too, exactly like the idempotency key:
     * the NDJSON body's first line is the commit header, and a declaration that lived there would have to be
     * read before the stream could be refused. Absent means "this client does not say", which is unchecked.
     */
    private static final String DECLARED_METAMODEL_HEADER = "X-Declared-Metamodel";
    /** Disambiguates a 402: which budget (identity/tenant) was exhausted, so the client rebuilds the right type. */
    private static final String QUOTA_SCOPE_HEADER = "X-Quota-Scope";
    /** Which domain outcome a 409 carries, since more than one maps to that status. */
    private static final String CONFLICT_KIND_HEADER = "X-Vellum-Conflict";
    /**
     * Which kind of unavailability a 503 carries: {@code draining}, {@code overloaded} or
     * {@code event-stream-capacity}. The same device as {@link #CONFLICT_KIND_HEADER} and for the same reason —
     * a client cannot reconstruct three outcomes from one status, and these three call for different client
     * behaviour: leave this node, or wait and come back to it.
     */
    private static final String UNAVAILABLE_KIND_HEADER = "X-Vellum-Unavailable";
    /**
     * The three parts of a 451, so a client can route without parsing the message: the tenant refused, the
     * region its data is pinned to (where to retry), and this node's region. Same device as
     * {@link #CONFLICT_KIND_HEADER} and {@link #UNAVAILABLE_KIND_HEADER}, and the reason is sharper here —
     * the remedy for this refusal is to send the request somewhere else, and the address is one of the values.
     * The message carries all three too; a client that reads neither still gets a typed exception.
     */
    /** The metamodel a project was upgraded to, percent-encoded because an id may be any string. */
    private static final String METAMODEL_HEADER = "X-Vellum-Metamodel";
    private static final String RESIDENCY_TENANT_HEADER = "X-Vellum-Residency-Tenant";
    private static final String RESIDENCY_PINNED_HEADER = "X-Vellum-Residency-Pinned-Region";
    private static final String RESIDENCY_NODE_HEADER = "X-Vellum-Residency-Node-Region";
    /** DoS backstop: cap the operations accepted from one streamed commit (spec §14.1/§14.7). */
    private static final int DEFAULT_MAX_STREAMED_OPS = 5_000_000;
    /** Route sentinel: the handler already wrote a (streamed) response; dispatch must not respond again. */
    private static final Object HANDLED = new Object();

    /** Default follower budget: streams admitted concurrently before subscribing is refused. */
    public static final int DEFAULT_MAX_EVENT_STREAMS = 256;

    private static final AtomicInteger streamThreads = new AtomicInteger();

    /** Default per-blob upload cap (spec §14.7): a DoS backstop on streamed binary payloads. */
    private static final long DEFAULT_MAX_BLOB_BYTES = 256L * 1024 * 1024;

    private final SecuredRepositoryService server;
    private final SessionManager sessions;
    private final HttpServer http;
    private int maxStreamedOperations = DEFAULT_MAX_STREAMED_OPS;
    private BlobStore blobs; // null ⇒ blob endpoints disabled
    private long maxBlobBytes = DEFAULT_MAX_BLOB_BYTES;
    /**
     * The largest request body this port will parse, defaulting to the same 256 MiB the binary port uses.
     *
     * <p>This port had a cap on exactly one route — a blob upload, read through {@code CappedInputStream}. Every
     * other body went through {@code body()}, which is {@code readAllBytes()}: a {@code commit} or an
     * {@code importHistory} of any size at all was buffered whole before anything looked at it. That was
     * symmetric with the Hessian port and so easy to leave alone, right up until the Hessian port got a ceiling
     * and this one became the weaker of the two — an asymmetry created by fixing the other half.
     */
    private long maxRequestBytes = com.humanfactor.emf.repository.transport.EmbeddedServerPolicy
            .DEFAULT_MAX_REQUEST_BYTES;
    /**
     * The largest history bundle {@code importHistoryBinary} reads: 1 GiB by default, and never more than one
     * Java array holds.
     *
     * <p>A ceiling of its own and not {@link #maxRequestBytes}, because a history is the one body that is a
     * whole project by design. The JSON route's 256 MiB, which a base64 bundle also pays a third of, refused a
     * 198 MiB bundle of a hundred thousand tracks. Still a ceiling, for the reason the request one is: the bundle
     * is read whole before it is decoded. The session is resolved before a byte of it is read, so it is a cost
     * only an authenticated caller can make this port pay.
     */
    private long maxImportBytes = DEFAULT_MAX_IMPORT_BYTES;

    /** {@link #maxImportBytes}' default. */
    public static final long DEFAULT_MAX_IMPORT_BYTES = 1024L * 1024 * 1024;

    /** What one byte array holds, which bounds {@link #maxImportBytes} whatever is configured. */
    private static final long LARGEST_ARRAY = Integer.MAX_VALUE - 8L;
    private RateLimiter rateLimiter; // null ⇒ no edge rate limiting
    private com.humanfactor.emf.repository.protocol.LoadShedder loadShedder; // null ⇒ no concurrency shedding
    private RequestCounters counters = new RequestCounters();
    private Supplier<ServerMetrics> metricsSource; // null ⇒ /metrics exposes request counters only
    private com.humanfactor.emf.repository.observability.MetricsTracer metricsTracer; // null ⇒ no op-latency metrics
    private NodeHealth health; // null ⇒ /healthz and /readyz disabled, no drain gating
    private AuditLog auditLog; // null ⇒ authentication outcomes (login success/failure/lockout) are not audited
    private SecurityEventShipper securityEvents; // null ⇒ no SIEM security-event shipping
    private com.humanfactor.emf.repository.observability.PerformanceMetrics performanceMetrics; // null ⇒ §13.3 slice absent
    private Executor executor; // null ⇒ the JDK default (each exchange on the dispatcher thread)
    private ExecutorService ownedExecutor; // non-null ⇒ we created it and must shut it down on stop()
    private int gracefulStopSeconds; // seconds stop() waits for in-flight exchanges to finish
    // Cross-origin allowlist for browser SPAs (ADR 0015 phase 0). Empty ⇒ same-origin only (the secure default);
    // a request from a listed Origin gets CORS response headers, and OPTIONS preflight is answered with 204.
    private volatile java.util.Set<String> allowedOrigins = java.util.Set.of();
    // Short-lived, single-use tickets so a browser can authenticate the SSE / presence channels, which cannot send the
    // X-Session-Id header (ADR 0015 phase 0.2). Minted at POST /stream-tickets; redeemed from ?ticket= on the stream.
    private StreamTicketStore streamTickets = new StreamTicketStore();

    // An optional built SPA served at "/" off the same origin as the API (ADR 0015 phase 5). null ⇒ API only (default);
    // reached only as a GET fallback after every API route declines, so it can never shadow an endpoint.
    private StaticSite staticUi;

    // Version-event SSE (GET /projects/{id}/events). null transport ⇒ the stream opens but only heartbeats.
    private com.humanfactor.emf.repository.event.NotificationTransport notifications;
    private final java.util.Map<String, java.util.List<EventSubscriber>> eventClients =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<String> eventSubscribedProjects = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** How often an open stream re-runs its READ gate; see {@link #withStreamReauthorizationInterval}. */
    private java.time.Duration streamReauthorizeEvery = java.time.Duration.ofSeconds(20);

    /**
     * The follower budget. An open version-event stream is parked almost all of its life, but on a blocking
     * provider it still owns a thread — so the question is only ever <em>whose</em> thread, and how many. Before
     * this, the answer was "one of the request pool's, plus a load-shedder permit, for the connection's whole
     * life": 200 followers against a {@code LoadShedder(256)} left 56 permits for real traffic, and the 503s that
     * followed looked like overload but were bookkeeping.
     *
     * <p>Streams now run on their own executor, admitted by their own semaphore, so they cannot consume request
     * capacity at all and their ceiling is a number an operator sets rather than one that emerges. Past it,
     * subscribing is refused with a 503 that means what it says.
     */
    private int maxEventStreams = DEFAULT_MAX_EVENT_STREAMS;
    private java.util.concurrent.Semaphore streamPermits =
            new java.util.concurrent.Semaphore(DEFAULT_MAX_EVENT_STREAMS);
    private final java.util.concurrent.atomic.AtomicInteger openEventStreams =
            new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicLong rejectedEventStreams =
            new java.util.concurrent.atomic.AtomicLong();
    private final ExecutorService streamExecutor = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "vellum-events-" + streamThreads.incrementAndGet());
        thread.setDaemon(true);
        return thread;
    });

    /**
     * One open SSE stream: the heads it has not written yet, and <b>the user it belongs to</b>, which is what makes
     * a READ revocation able to find it. The username comes from the authenticated session, never from the client.
     *
     * <h2>Coalescing, which is stronger here than the drop-oldest rule asks for</h2>
     *
     * <p>The design note's rule is "per-connection bounded queues with drop-oldest-and-coalesce on overflow". For
     * <em>this</em> payload the coalescing half does all the work and the bound is only a backstop, because a
     * version event is a <b>pointer</b>: a newer head on a branch does not sit behind the older one, it
     * <em>supersedes</em> it. One {@code update} from the client pulls every intervening delta, so writing
     * "head → v7" and then "head → v8" tells a reader nothing that writing "head → v8" alone does not.
     *
     * <p>So the pending set is keyed by branch and holds the latest head per branch. Ten commits landing while a
     * slow client is between writes collapse to one frame, and nothing is lost — unlike a plain drop-oldest queue,
     * which would discard a <em>different</em> branch's update to make room. Depth is therefore bounded by the
     * number of branches with traffic, which is small; {@link #CAPACITY} bounds the pathological case and is the
     * only place an event is genuinely thrown away.
     *
     * <p>The previous implementation was an unbounded {@code LinkedBlockingQueue}, so a wedged client accumulated
     * one entry per commit for as long as it stayed wedged.
     *
     * <h2>Waking a parked stream</h2>
     *
     * <p>{@link #revoke()} runs on the revocation listener's thread while the stream thread is parked in
     * {@link #poll}. It sets the flag and signals the monitor rather than interrupting: the stream thread belongs
     * to the shared worker pool, and interrupting it would reach into machinery this class does not own. (The
     * queue-based version needed a sentinel event to do this; owning the structure removes that, and with it the
     * hazard of constructing a fake {@code VersionEvent} that has to survive validation.)
     */
    static final class EventSubscriber { // package-visible so its coalescing can be driven exactly by a test

        /** Backstop only: with per-branch coalescing, reaching this needs traffic on this many branches at once. */
        static final int CAPACITY = 64;

        final String username;
        volatile boolean revoked;

        /** Branch → the latest head on it that this stream has not written yet. Insertion-ordered, so the oldest
         *  branch is the one dropped if the backstop is ever reached. */
        private final java.util.LinkedHashMap<String, com.humanfactor.emf.repository.event.VersionEvent> pending =
                new java.util.LinkedHashMap<>();
        private long coalesced;
        private long dropped;

        EventSubscriber(String username) {
            this.username = username;
        }

        /** Records the newest head for its branch, superseding one this stream has not written yet. Never blocks. */
        synchronized void offer(com.humanfactor.emf.repository.event.VersionEvent event) {
            if (pending.put(event.branch(), event) != null) {
                coalesced++; // an unwritten head on this branch was superseded — the reader loses nothing
            } else if (pending.size() > CAPACITY) {
                java.util.Iterator<?> oldest = pending.entrySet().iterator();
                oldest.next();
                oldest.remove();
                dropped++; // the only lossy path, and a dropped pointer is staleness the reconcile poll repairs
            }
            notifyAll();
        }

        /** The next head to write, or {@code null} if none arrived in time or the stream has been revoked. */
        synchronized com.humanfactor.emf.repository.event.VersionEvent poll(long timeoutMillis)
                throws InterruptedException {
            long deadlineNanos = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            while (pending.isEmpty() && !revoked) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    return null; // heartbeat tick
                }
                wait(Math.max(1, remainingNanos / 1_000_000));
            }
            if (pending.isEmpty()) {
                return null; // revoked; the caller checks the flag
            }
            java.util.Iterator<com.humanfactor.emf.repository.event.VersionEvent> next = pending.values().iterator();
            com.humanfactor.emf.repository.event.VersionEvent head = next.next();
            next.remove();
            return head;
        }

        synchronized void revoke() {
            revoked = true;
            notifyAll(); // unblock the poll; the loop sees `revoked` and ends the stream
        }

        /** Superseded and discarded counts, for the stream stats. */
        synchronized long coalesced() {
            return coalesced;
        }

        synchronized long dropped() {
            return dropped;
        }

        synchronized int depth() {
            return pending.size();
        }
    }

    /** Starts a plaintext server (loopback/testing only). */
    public RepositoryHttpServer(SecuredRepositoryService server, SessionManager sessions, int port) {
        this(server, sessions, port, null);
    }

    /** Starts an HTTPS server when {@code tls} is non-null (the production configuration). */
    public RepositoryHttpServer(SecuredRepositoryService server, SessionManager sessions, int port, SSLContext tls) {
        this(server, sessions, port, tls, 0);
    }

    /**
     * Full constructor with an explicit connection {@code backlog} — the maximum number of pending
     * inbound connections the OS queues before refusing new ones (spec §14.7). {@code 0} selects
     * the system default. TLS is applied when {@code tls} is non-null (the production path).
     */
    public RepositoryHttpServer(SecuredRepositoryService server, SessionManager sessions, int port,
                                SSLContext tls, int backlog) {
        this.server = server;
        this.sessions = sessions;
        // Arm the version-event stream's READ-revocation drop here rather than at each launcher, so a deployment
        // cannot get the endpoint without it. Listeners accumulate, so this does not disturb presence's.
        server.withRevocationListener(this::dropEventStreams);
        try {
            if (tls != null) {
                HttpsServer https = HttpsServer.create(new InetSocketAddress(port), backlog);
                https.setHttpsConfigurator(new HttpsConfigurator(tls));
                this.http = https;
            } else {
                this.http = HttpServer.create(new InetSocketAddress(port), backlog);
            }
        } catch (IOException e) {
            throw new TransportException("cannot bind repository server on port " + port, e);
        }
        http.createContext("/", this::dispatch);
    }

    /**
     * HTTPS server whose certificate can be <b>rotated without downtime</b> (production-readiness PROD-12):
     * the {@link com.humanfactor.emf.repository.resilience.ReloadableSslContext} configures each new
     * connection from its live context, so a {@code reload} after a cert renewal takes effect on the next
     * handshake with no restart.
     */
    public RepositoryHttpServer(SecuredRepositoryService server, SessionManager sessions, int port,
                                com.humanfactor.emf.repository.resilience.ReloadableSslContext tls, int backlog) {
        this.server = server;
        this.sessions = sessions;
        try {
            HttpsServer https = HttpsServer.create(new InetSocketAddress(port), backlog);
            https.setHttpsConfigurator(tls.httpsConfigurator());
            this.http = https;
        } catch (IOException e) {
            throw new TransportException("cannot bind repository server on port " + port, e);
        }
        http.createContext("/", this::dispatch);
    }

    /**
     * A <b>handler-only</b> server: it configures and routes requests via {@link #handle(ServerExchange)} but
     * binds <em>no</em> JDK socket — for hosting on another HTTP provider (the embedded Jetty binding). Calling
     * {@link #start()} or {@link #port()} on it throws; {@link #stop()} only releases anything it created.
     */
    public static RepositoryHttpServer handler(SecuredRepositoryService server, SessionManager sessions) {
        return new RepositoryHttpServer(server, sessions);
    }

    private RepositoryHttpServer(SecuredRepositoryService server, SessionManager sessions) {
        this.server = server;
        this.sessions = sessions;
        this.http = null; // no JDK socket — handle(ServerExchange) is driven by an external provider
    }

    /** Caps how many operations one streamed commit may carry (DoS backstop). */
    public RepositoryHttpServer maxStreamedOperations(int max) {
        this.maxStreamedOperations = max;
        return this;
    }

    /** Enables the streaming blob endpoints ({@code /blobs}) backed by the given store (spec §14.6). */
    public RepositoryHttpServer withBlobStore(BlobStore blobStore) {
        this.blobs = blobStore;
        return this;
    }

    /**
     * Allowlists browser {@code Origin}s for cross-origin (SPA) access (ADR 0015 phase 0). With none set (the default),
     * the server is same-origin only — no CORS headers are emitted, exactly as before. A request whose {@code Origin}
     * exactly matches a listed value receives {@code Access-Control-*} response headers, and {@code OPTIONS} preflight
     * is answered {@code 204}. Origins are matched literally (scheme+host+port), never wildcarded, and no credentials
     * mode is enabled (browser realtime auth uses short-lived stream tickets, not cookies — phase 0.2+).
     */
    public RepositoryHttpServer withAllowedOrigins(String... origins) {
        this.allowedOrigins = java.util.Set.of(origins);
        return this;
    }

    /** As {@link #withAllowedOrigins(String...)}, from a collection (e.g. a parsed {@code VELLUM_ALLOWED_ORIGINS}). */
    public RepositoryHttpServer withAllowedOrigins(java.util.Collection<String> origins) {
        this.allowedOrigins = java.util.Set.copyOf(origins);
        return this;
    }

    /**
     * Overrides the {@link StreamTicketStore} backing {@code POST /stream-tickets} and the {@code ?ticket=} auth on the
     * SSE / presence streams (ADR 0015 phase 0.2) — e.g. to inject a fixed lifetime or a test clock. A default store
     * (60-second, single-use tickets) is used when this is not called.
     */
    public RepositoryHttpServer withStreamTickets(StreamTicketStore streamTickets) {
        this.streamTickets = streamTickets;
        return this;
    }

    /**
     * Serves a built single-page app at {@code /} from the same origin as the API (ADR 0015 phase 5): the web-tech
     * desktop host bundles the SPA and serves it this way so its absolute asset paths and its offline-engine Web
     * Worker's secure context (OPFS) work — neither of which does under a {@code file://} load. Off by default (the
     * standalone server is API-only); the SPA is a read-only, unauthenticated GET fallback tried only after every API
     * route declines, so it never shadows an endpoint. See {@link StaticSite}.
     */
    public RepositoryHttpServer withStaticUi(java.nio.file.Path uiRoot) {
        this.staticUi = new StaticSite(uiRoot);
        return this;
    }

    /** Caps the request body this port will parse; {@code vellum.request.max-bytes}, 256 MiB by default. */
    public RepositoryHttpServer maxRequestBytes(long max) {
        this.maxRequestBytes = max;
        return this;
    }

    /** The largest history bundle {@code importHistoryBinary} reads, capped at what one array holds. */
    public RepositoryHttpServer maxImportBytes(long max) {
        if (max <= 0) {
            throw new IllegalArgumentException("the import ceiling must be positive, not " + max);
        }
        this.maxImportBytes = Math.min(max, LARGEST_ARRAY);
        return this;
    }

    /** Caps the size of a single streamed blob upload (DoS backstop). */
    public RepositoryHttpServer maxBlobBytes(long max) {
        this.maxBlobBytes = max;
        return this;
    }

    /**
     * Records authentication outcomes at {@code POST /login} to the same audit trail as privileged admin actions
     * (spec §13.5) — {@code login-success}, {@code login-failure}, and {@code login-locked} (a throttle lockout),
     * each stamped with the attempted username and the request's trace id. Wire the server-wide {@link AuditLog}
     * here so an operator can see who authenticated, and spot failed-login or lockout bursts, in {@code GET
     * /admin/audit}. Null (the default) leaves login unaudited.
     */
    public RepositoryHttpServer withAuditLog(AuditLog auditLog) {
        this.auditLog = auditLog;
        return this;
    }

    /**
     * Attaches the SIEM security-event shipper (production-readiness PROD-08), so a rejected login is forwarded
     * as a {@code security.auth-failure} event on top of the ordinary audit record. Its javadoc has always said
     * "call {@code onAuthFailure} from the authentication path on a rejected login"; this is that call site.
     * Null (the default) leaves security-event shipping off.
     */
    /**
     * Shares one {@link RequestCounters} with the node's other transports, so {@code /metrics} reports the
     * node's request rate rather than this port's. Without it each transport counts alone and only the ports
     * that happen to own an exporter are visible — which is how every Hessian call came to be missing from
     * {@code vellum_http_requests_total} while spending the same rate limiter's budget.
     */
    public RepositoryHttpServer withRequestCounters(RequestCounters shared) {
        this.counters = shared;
        return this;
    }

    public RepositoryHttpServer withSecurityEvents(SecurityEventShipper securityEvents) {
        this.securityEvents = securityEvents;
        return this;
    }

    /**
     * Enables edge rate limiting (spec §14.7): every request is checked at the edge — before
     * routing or authentication — keyed by the caller's session (authenticated) or client IP
     * (unauthenticated, e.g. login), and an over-limit request is rejected with {@code 429}.
     */
    public RepositoryHttpServer withRateLimiter(RateLimiter limiter) {
        this.rateLimiter = limiter;
        return this;
    }

    /**
     * Enables concurrency load-shedding (production-readiness PROD-14): once {@code maxConcurrent} requests are
     * in flight, further requests are shed with {@code 503} at admission rather than queued, so a flood cannot
     * exhaust the worker pool. Its in-flight/shed counters are exported on {@code /metrics} as autoscaling
     * signals. Complements {@link #withRateLimiter} (per-caller rate) with a node-wide concurrency cap.
     */
    public RepositoryHttpServer withLoadShedder(com.humanfactor.emf.repository.protocol.LoadShedder shedder) {
        this.loadShedder = shedder;
        return this;
    }

    /**
     * Adds repository gauges (project and version counts) to the {@code /metrics} scrape endpoint
     * (spec §13.3). The supplier is invoked per scrape; request counters are always exported.
     */
    public RepositoryHttpServer withMetrics(Supplier<ServerMetrics> metricsSource) {
        this.metricsSource = metricsSource;
        return this;
    }

    /**
     * Exposes the operation-latency histograms and error counters accumulated by a {@link
     * com.humanfactor.emf.repository.observability.MetricsTracer} on the {@code /metrics} endpoint
     * (production-readiness PROD-08). Wire the <em>same</em> tracer into {@code RepositoryService.withTracer}
     * (and {@code EncryptingVersionCodec.withTracer}) so its spans feed these metrics — commit latency, latch
     * wait, cipher latency, error rates — the signals the dashboards and alerts key on.
     */
    public RepositoryHttpServer withMetricsTracer(
            com.humanfactor.emf.repository.observability.MetricsTracer metricsTracer) {
        this.metricsTracer = metricsTracer;
        return this;
    }

    /**
     * Exposes the spec §13.3 performance slice on {@code /metrics}: replay depth, optimistic-commit
     * contention, sync-lock grant/reject/hold/stale-break, and the snapshot-cache hit ratio.
     *
     * <p>Wire the <em>same</em> {@link com.humanfactor.emf.repository.observability.PerformanceMetrics} into
     * {@code RepositoryService.withMetrics} and {@code VersioningEngine.withMetrics} so the counters have a
     * source. Attaching it here without those is an endpoint that renders zeroes forever — which is worse than
     * absent, because a dashboard reading zero lock rejections cannot tell "no contention" from "not measured".
     */
    public RepositoryHttpServer withPerformanceMetrics(
            com.humanfactor.emf.repository.observability.PerformanceMetrics performanceMetrics) {
        this.performanceMetrics = performanceMetrics;
        return this;
    }

    /**
     * Enables the cheap, unauthenticated {@code /healthz} (liveness) and {@code /readyz} (readiness) probes
     * an orchestrator polls for rolling deploys (production-readiness PROD-04), and gates new commits on the
     * node's drain state: once {@link NodeHealth#beginDrain()} is called, {@code /readyz} reports not-ready
     * and mutating requests (share / commit) are rejected with {@code 503} while in-flight work finishes.
     */
    public RepositoryHttpServer withHealth(NodeHealth health) {
        this.health = health;
        return this;
    }

    /**
     * Serves requests on a fixed pool of {@code threads} daemon workers (spec §14.7) instead of the
     * JDK default, which runs every exchange on the single dispatcher thread — so slow or
     * concurrent clients no longer serialize behind one another, and the pool bounds how many run
     * at once. The pool is owned by this server and shut down by {@link #stop()}. Must be called
     * before {@link #start()}.
     */
    public RepositoryHttpServer withWorkerThreads(int threads) {
        if (threads < 1) {
            throw new IllegalArgumentException("worker threads must be >= 1: " + threads);
        }
        ExecutorService pool = Executors.newFixedThreadPool(threads, namedDaemonFactory());
        this.executor = pool;
        this.ownedExecutor = pool;
        return this;
    }

    /**
     * Serves requests on a caller-supplied {@link Executor} (spec §14.7) — e.g. a shared or
     * instrumented pool. The caller owns its lifecycle; {@link #stop()} will not shut it down.
     * Must be called before {@link #start()}.
     */
    public RepositoryHttpServer withExecutor(Executor executor) {
        this.executor = executor;
        this.ownedExecutor = null; // caller-owned — do not shut down on stop()
        return this;
    }

    /**
     * Attaches the version-event bus so {@code GET /projects/&#123;id&#125;/events} streams {@code VersionEvent}s
     * over SSE (spec §14.5). Pass the same {@link com.humanfactor.emf.repository.event.NotificationTransport} the
     * {@code RepositoryService} publishes to. Must be called before {@link #start()}; needs a worker pool
     * ({@link #withWorkerThreads}) so a held-open stream never starves other requests.
     */
    public RepositoryHttpServer withNotifications(
            com.humanfactor.emf.repository.event.NotificationTransport notifications) {
        this.notifications = notifications;
        return this;
    }

    /**
     * How often an open version-event stream re-runs the READ gate that admitted it — the window in which a
     * session that has expired, been logged out, or been revoked wholesale can still receive version pointers.
     * Defaults to 20 seconds, matching the stream's own heartbeat: a check between beats cannot happen anyway.
     *
     * <p>Role revocation does not wait for this — it is pushed, and severs the stream at once. This covers the
     * conditions nothing can announce, because {@code SessionManager} expires lazily. {@code ZERO} re-checks on
     * every tick, which is what tests want and production does not.
     */
    public RepositoryHttpServer withStreamReauthorizationInterval(java.time.Duration interval) {
        this.streamReauthorizeEvery = java.util.Objects.requireNonNull(interval, "interval");
        return this;
    }

    /**
     * How many version-event streams this node admits at once — the <b>explicit follower budget</b> that replaces
     * the emergent one. Streams have their own executor and their own permits, so this number does not come out of
     * the worker pool or the load shedder; size it from your expected follower count, and watch
     * {@code vellum_event_streams_open} against it. Subscribing past the budget is refused with 503 + Retry-After.
     */
    public RepositoryHttpServer withMaxEventStreams(int streams) {
        if (streams < 1) {
            throw new IllegalArgumentException("maxEventStreams must be at least 1");
        }
        this.maxEventStreams = streams;
        this.streamPermits = new java.util.concurrent.Semaphore(streams);
        return this;
    }

    /**
     * On {@link #stop()}, waits up to {@code seconds} for in-flight exchanges to complete before
     * forcing the socket closed (spec §14.7) — a graceful drain so a shutdown mid-request does not
     * sever a client. {@code 0} (the default) stops immediately.
     */
    public RepositoryHttpServer withGracefulStopSeconds(int seconds) {
        if (seconds < 0) {
            throw new IllegalArgumentException("graceful stop seconds must be >= 0: " + seconds);
        }
        this.gracefulStopSeconds = seconds;
        return this;
    }

    /**
     * Caps how long the JDK HTTP server allows a single request to be received and a single
     * response to be sent (spec §14.7) — the slow-client / slowloris backstop. Because the JDK
     * {@code jdk.httpserver} exposes these only as the process-global system properties
     * {@code sun.net.httpserver.maxReqTime} / {@code maxRspTime}, this is a <em>static</em> setting
     * that affects every server in the JVM and must be applied <em>before the first</em> server is
     * created (the properties are read once). {@code null} leaves a limit unset (no cap).
     */
    public static void tuneRequestProcessingLimits(Duration maxRequest, Duration maxResponse) {
        if (maxRequest != null) {
            System.setProperty("sun.net.httpserver.maxReqTime", String.valueOf(Math.max(1, maxRequest.toSeconds())));
        }
        if (maxResponse != null) {
            System.setProperty("sun.net.httpserver.maxRspTime", String.valueOf(Math.max(1, maxResponse.toSeconds())));
        }
    }

    public RepositoryHttpServer start() {
        if (http == null) {
            throw new IllegalStateException("handler-only server has no JDK socket; host handle() on another provider");
        }
        http.setExecutor(executor); // null ⇒ JDK default (dispatcher-thread) executor
        http.start();
        return this;
    }

    public void stop() {
        if (http != null) {
            http.stop(gracefulStopSeconds);
        }
        if (ownedExecutor != null) {
            ownedExecutor.shutdown(); // release the worker pool we created
        }
        streamExecutor.shutdownNow(); // held-open streams are parked; interrupt them rather than wait
    }

    private static ThreadFactory namedDaemonFactory() {
        AtomicInteger seq = new AtomicInteger();
        return runnable -> {
            Thread t = new Thread(runnable, "vellum-http-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }

    /** The bound port (useful when constructed with port 0 for an ephemeral port). */
    public int port() {
        if (http == null) {
            throw new IllegalStateException("handler-only server has no bound port");
        }
        return http.getAddress().getPort();
    }

    // ---- dispatch --------------------------------------------------------------

    /** The JDK-provider entry point registered with {@code createContext}; wraps the exchange and handles it. */
    private void dispatch(HttpExchange exchange) throws IOException {
        handle(new JdkServerExchange(exchange));
    }

    /**
     * The transport-neutral request entry point (production-readiness PROD-13): routes and serves one request
     * over the {@link ServerExchange} seam, so any HTTP provider — the JDK default or an embedded server such
     * as Jetty — drives the identical routing, streaming, and error handling by supplying its own
     * {@link ServerExchange} binding.
     */
    public void handle(ServerExchange exchange) throws IOException {
        // Open a per-request correlation scope from the inbound header (a new id is minted if absent), so
        // every log line for this request — through the service and fleet coordination — carries one id.
        try (com.humanfactor.emf.repository.logging.CorrelationContext.Scope scope =
                     com.humanfactor.emf.repository.logging.CorrelationContext.begin(
                             exchange.requestHeader(com.humanfactor.emf.repository.logging.CorrelationContext.HEADER));
             // Continue the distributed trace from the inbound W3C header (a new trace is minted if absent,
             // its id derived from the correlation id above), so server-side spans join the client's trace.
             com.humanfactor.emf.repository.tracing.TraceContext.Scope trace =
                     com.humanfactor.emf.repository.tracing.TraceContext.begin(
                             exchange.requestHeader(com.humanfactor.emf.repository.tracing.TraceContext.HEADER))) {
            // Echo the id this request is logged under, so a caller can quote it. Set here rather than in
            // dispatch0 because it must be on EVERY response — a refusal most of all, since the whole use of
            // this header is "the request that failed is in your logs as this".
            //
            // It was advertised before it was sent. `Access-Control-Expose-Headers` lists it so a browser may
            // read it, `VellumError.correlationId` is a documented field of every JS error, and
            // `transport.test.ts` asserts that field against a mockFetch that supplies the header — so the
            // client half was tested with a fixture that provided what no server did, and every real error
            // carried `correlationId: undefined`. The scope above has always minted an id when the caller sent
            // none, which is the valuable case: the client learns an id it never had.
            exchange.setResponseHeader(com.humanfactor.emf.repository.logging.CorrelationContext.HEADER,
                    com.humanfactor.emf.repository.logging.CorrelationContext.correlationId());
            dispatch0(exchange);
        }
    }

    /**
     * The routes a request is counted against, as {@code deploy/api/openapi.yaml} writes their paths (Sonoteca
     * D-1034). Every path the contract documents except the three this edge answers uncounted: {@code /metrics},
     * {@code /healthz} and {@code /readyz}. {@code CountedRoutesAreTheContractsTest} holds this to the contract.
     *
     * <p>Closed, because the route becomes a Prometheus label. Anything else a caller sends is {@link #OTHER_ROUTE}:
     * a label built from the path would give every caller a series per request it could invent.
     */
    static final java.util.Set<String> COUNTED_ROUTES = java.util.Set.of(
            "/login",
            "/logout",
            "/stream-tickets",
            "/projects",
            "/metamodels",
            "/projects/{projectId}/share",
            "/projects/{projectId}/checkout",
            "/projects/{projectId}/checkout-partition",
            "/projects/{projectId}/declaration",
            "/projects/{projectId}/checkoutVersion",
            "/projects/{projectId}/checkout-stream",
            "/projects/{projectId}/checkout-binary",
            "/projects/{projectId}/checkoutVersion-stream",
            "/projects/{projectId}/head",
            "/projects/{projectId}/metamodel",
            "/projects/{projectId}/commit",
            "/projects/{projectId}/commit-stream",
            "/projects/{projectId}/changes",
            "/projects/{projectId}/update",
            "/projects/{projectId}/history",
            "/projects/{projectId}/stateDigest",
            "/projects/{projectId}/historyChain",
            "/projects/{projectId}/canonicalForm",
            "/projects/{projectId}/branches",
            "/projects/{projectId}/events",
            "/projects/{projectId}/delete",
            "/projects/{projectId}/contentType",
            "/projects/{projectId}/metamodelContent",
            "/projects/{projectId}/conformanceSchema",
            "/projects/{projectId}/validate",
            "/projects/{projectId}/exportHistory",
            "/projects/{projectId}/importHistory",
            "/projects/{projectId}/exportHistoryBinary",
            "/projects/{projectId}/importHistoryBinary",
            "/projects/{projectId}/acl",
            "/projects/{projectId}/tags",
            "/projects/{projectId}/lock",
            "/projects/{projectId}/renewlock",
            "/projects/{projectId}/unlock",
            "/blobs",
            "/blobs/{hash}");

    /** The route of a request whose path is none of {@link #COUNTED_ROUTES}: a typo, a probe, an older client. */
    static final String OTHER_ROUTE = "other";

    /** The {@link #COUNTED_ROUTES} template {@code path} matches, or {@link #OTHER_ROUTE}. */
    static String routeOf(String[] path) {
        String template;
        if (path.length == 1) {
            template = "/" + path[0];
        } else if (path.length == 2 && path[0].equals("blobs")) {
            template = "/blobs/{hash}";
        } else if (path.length == 3 && path[0].equals("projects")) {
            template = "/projects/{projectId}/" + path[2];
        } else {
            return OTHER_ROUTE;
        }
        return COUNTED_ROUTES.contains(template) ? template : OTHER_ROUTE;
    }

    private void dispatch0(ServerExchange exchange) throws IOException {
        try {
            // Cross-origin (SPA) support — applied before anything else so preflight and CORS headers cover every
            // path (ADR 0015 phase 0). No-op unless an Origin allowlist is configured.
            applyCors(exchange);
            String method = exchange.method();
            if (method.equals("OPTIONS")) {
                // CORS preflight: headers already applied; answer 204 with no body, unauthenticated and unmetered
                // (a preflight carries no credentials and must not consume rate-limit / load-shed budget).
                exchange.beginResponse(204, 0).close();
                return;
            }
            String[] path = exchange.path().replaceAll("^/|/$", "").split("/");

            // Ops scrape endpoint (spec §13.3): unauthenticated, not rate-limited, not counted.
            if (method.equals("GET") && path.length == 1 && path[0].equals("metrics")) {
                respondText(exchange, 200, "text/plain; version=0.0.4; charset=utf-8", renderMetrics());
                return;
            }

            // Liveness/readiness probes (PROD-04): unauthenticated, not rate-limited, not counted — an
            // orchestrator hits these on every rolling-deploy tick, so they must be as cheap as /metrics.
            if (health != null && method.equals("GET") && path.length == 1) {
                if (path[0].equals("healthz")) {
                    respond(exchange, health.live() ? 200 : 503, Json.obj("status", health.live() ? "alive" : "dead"));
                    return;
                }
                if (path[0].equals("readyz")) {
                    NodeReadiness r = health.readiness();
                    respond(exchange, r.ready() ? 200 : 503, renderReadiness(r));
                    return;
                }
            }

            counters.recordRequest(routeOf(path));
            if (rateLimiter != null && !rateLimiter.tryAcquire(rateLimitKey(exchange))) {
                counters.recordRateLimited();
                exchange.setResponseHeader("Retry-After",
                        String.valueOf(Math.max(1, rateLimiter.windowMillis() / 1000)));
                respond(exchange, 429, Json.obj("error", "rate limit exceeded; retry later"));
                return; // reject at the edge, before routing or authentication
            }

            // Concurrency load-shedding (PROD-14): cap total in-flight work regardless of caller, so a flood
            // cannot exhaust the worker pool. Shed fast with 503 rather than queue unbounded.
            if (loadShedder != null && !loadShedder.tryAcquire()) {
                exchange.setResponseHeader("Retry-After", "1");
                exchange.setResponseHeader(UNAVAILABLE_KIND_HEADER, "overloaded");
                respond(exchange, 503, Json.obj("error", "server overloaded; retry"));
                return;
            }
            try {
                Map<String, String> query = parseQuery(exchange.rawQuery());
                Object result = route(exchange, method, path, query);
                if (result != HANDLED) { // streaming handlers write their own response
                    respond(exchange, 200, result);
                }
            } finally {
                if (loadShedder != null) {
                    loadShedder.release();
                }
            }
        } catch (RuntimeException e) {
            counters.recordError();
            String quotaScope = quotaScope(e);
            if (quotaScope != null) {
                exchange.setResponseHeader(QUOTA_SCOPE_HEADER, quotaScope);
            }
            String conflictKind = conflictKind(e);
            if (conflictKind != null) {
                exchange.setResponseHeader(CONFLICT_KIND_HEADER, conflictKind);
            }
            if (e instanceof ModelUpgradedException upgraded && upgraded.metamodelId() != null) {
                exchange.setResponseHeader(METAMODEL_HEADER,
                        java.net.URLEncoder.encode(upgraded.metamodelId(), StandardCharsets.UTF_8));
            }
            if (e instanceof com.humanfactor.emf.repository.security.ResidencyViolationException refused
                    && refused.tenant() != null) {
                exchange.setResponseHeader(RESIDENCY_TENANT_HEADER, refused.tenant());
                exchange.setResponseHeader(RESIDENCY_PINNED_HEADER, refused.pinnedRegion());
                exchange.setResponseHeader(RESIDENCY_NODE_HEADER, refused.nodeRegion());
            }
            if (e instanceof NodeDrainingException) {
                // Says WHICH 503 this is, so a client can tell "leave this node" from "wait and retry here".
                exchange.setResponseHeader(UNAVAILABLE_KIND_HEADER, "draining");
            }
            if (e instanceof ProjectInMaintenanceException) {
                exchange.setResponseHeader(UNAVAILABLE_KIND_HEADER, "maintenance"); // every node says the same
            }
            if (e instanceof LockUnavailableException refused && refused.hasRemainingLease()) {
                // Retry-After is seconds by RFC, and this value is seconds-scale (a lease), so the unit fits.
                // Rounded UP: rounding down guarantees the client wakes before the lease expires and spends one
                // certainly-wasted round trip discovering that. It is a ceiling on the wait either way — see
                // LockUnavailableException for why a client must not simply sleep it out.
                long seconds = (refused.remainingLeaseMillis() + 999) / 1000;
                exchange.setResponseHeader("Retry-After", Long.toString(Math.max(1, seconds)));
            }
            // The reason is free text of any length, so it goes in the body and not in a header. A client older than it ignores it.
            respond(exchange, statusFor(e), e instanceof ProjectInMaintenanceException closed && closed.reason() != null
                    ? Json.obj("error", String.valueOf(e.getMessage()), "reason", closed.reason())
                    : Json.obj("error", String.valueOf(e.getMessage())));
        } finally {
            exchange.close();
        }
    }

    /** Maps a domain exception to its HTTP status; the client maps the status back to the type. */
    private static int statusFor(RuntimeException e) {
        if (e instanceof AuthenticationException) {
            return 401;
        }
        if (e instanceof AccessDeniedException) {
            return 403;
        }
        if (e instanceof LockUnavailableException) {
            return 423; // Locked
        }
        if (e instanceof PayloadTooLargeException) {
            return 413; // Payload Too Large
        }
        if (e instanceof NodeDrainingException) {
            return 503; // Service Unavailable — node draining; retry elsewhere
        }
        if (e instanceof ProjectInMaintenanceException) {
            return 503; // the project is, not the node: X-Vellum-Unavailable says which
        }
        if (e instanceof com.humanfactor.emf.repository.security.ResidencyViolationException) {
            // 451 Unavailable For Legal Reasons is the one status that means exactly this: the node can serve the
            // request and declines to, on jurisdictional grounds. Deliberately not 403 — nothing is wrong with the
            // caller's credentials, and a client retrying elsewhere (the correct remedy) must be able to tell the
            // two apart. The message names the tenant, its pinned region and this node's.
            return 451;
        }
        if (e instanceof IdentityQuotaExceededException || e instanceof TenantQuotaExceededException
                || e instanceof ProjectQuotaExceededException || e instanceof BranchQuotaExceededException
                || e instanceof RoleQuotaExceededException || e instanceof WindowedQuotaExceededException
                || e instanceof OperationTypeQuotaExceededException
                || e instanceof MetamodelTypeQuotaExceededException) {
            return 402; // Payment Required — a commit quota (subject / window / op-type / metamodel-type) is exhausted
        }
        if (e instanceof CommitRejectedException || e instanceof LastAdminException
                || e instanceof AlreadyExistsException || e instanceof ModelUpgradedException) {
            // All are genuine 409 Conflict: the caller's request is well-formed and permitted, and the server's
            // current state refuses it. They are told apart by the X-Vellum-Conflict header, because the client
            // cannot reconstruct two types from one status — see conflictKind.
            return 409;
        }
        // IllegalStateException is deliberately NOT 409, and used to be. The client maps every 409 back to
        // CommitRejectedException, so lumping the JDK's most generic "wrong state" type in here meant a server-side
        // infrastructure failure reached the client wearing the name of a protocol outcome: JdbcLockStore throws
        // IllegalStateException("jdbc lock acquire failed") and JdbcCommitCoordinator throws
        // IllegalStateException("jdbc commit coordinator failed"), so a datastore outage arrived as "your base is
        // stale" and a client's rebase loop would answer it by updating and retrying against a broken database
        // until its budget ran out — reporting contention for an outage.
        //
        // Falling through to 500 is also what the Hessian transport already did (its errorType() leaves
        // IllegalStateException at "error", which the client maps to TransportException), so this makes the two
        // transports agree rather than inventing a third behaviour.
        //
        // LastAdminException is the one type that genuinely needed the old blanket rule: it extends
        // IllegalStateException *expressly* to reach 409 (its javadoc said so), so it is now named above instead of
        // riding a rule that also swept in every datastore failure.
        //
        // The "already shared" / "already exists" conflicts in VersioningEngine were the other type that genuinely
        // wanted 409 and briefly lost it here. They are AlreadyExistsException now, named above — a create that
        // collides is a caller error that will never succeed as written, which is neither a server fault (500) nor
        // something a retry can fix.
        if (e instanceof ValidationException) {
            return 422;
        }
        if (e instanceof IllegalArgumentException) {
            return 400;
        }
        return 500;
    }

    /**
     * Which kind of conflict a 409 is, so the client rebuilds the right exception type.
     *
     * <p>409 carries more than one domain outcome, and a status alone cannot say which — the same problem
     * {@code X-Quota-Scope} solves for 402. Without it the client has to pick one type for every 409 and be wrong
     * about the rest, which is exactly how a {@code LastAdminException} used to arrive as a rejected commit.
     *
     * <p>Absent on a response from an older server, and the client treats absence as {@code commit-rejected} —
     * its previous behaviour — so a new client keeps working against a server that predates the header.
     */
    private static String conflictKind(RuntimeException e) {
        if (e instanceof LastAdminException) {
            return "last-admin";
        }
        if (e instanceof AlreadyExistsException) {
            return "already-exists";
        }
        if (e instanceof ModelUpgradedException) {
            return "model-upgraded";
        }
        if (e instanceof CommitRejectedException rejected) {
            // The reason, not just the family: a stale base and a held lock are both "commit rejected" and need
            // opposite responses from the client (update vs wait), so collapsing them here would hand the client a
            // type it still could not act on.
            return switch (rejected.reason()) {
                case STALE_BASE -> "stale-base";
                case LOCKED -> "locked";
                case METAMODEL_SKEW -> "metamodel-skew";
                case UNKNOWN -> "commit-rejected";
            };
        }
        return null;
    }

    /** Which cumulative budget a 402 refers to, so the client rebuilds the right exception type. */
    private static String quotaScope(RuntimeException e) {
        if (e instanceof TenantQuotaExceededException) {
            return "tenant";
        }
        if (e instanceof ProjectQuotaExceededException) {
            return "project";
        }
        if (e instanceof BranchQuotaExceededException) {
            return "branch";
        }
        if (e instanceof RoleQuotaExceededException) {
            return "role";
        }
        if (e instanceof WindowedQuotaExceededException) {
            return "window";
        }
        if (e instanceof OperationTypeQuotaExceededException) {
            return "operation-type";
        }
        if (e instanceof MetamodelTypeQuotaExceededException) {
            return "metamodel-type";
        }
        if (e instanceof IdentityQuotaExceededException) {
            return "identity";
        }
        return null;
    }

    /** Renders the Prometheus exposition: request counters always, plus repository gauges if set. */
    private String renderMetrics() {
        PrometheusExporter exporter = new PrometheusExporter()
                .counter("vellum_http_requests_total", "HTTP requests handled", counters.requests())
                // Which routes, where the total says how many (Sonoteca D-1034): a client on the JSON checkout or
                // export route reads here as that route, which no span says, because a span names the service
                // operation and both routes call the same one. Adds up to the total above.
                .counter("vellum_http_route_requests_total",
                        "HTTP requests handled, by the route's path as the API contract writes it; rpc for the "
                                + "Hessian port and other for a path the contract does not have",
                        "route", counters.requestsByRoute())
                .counter("vellum_http_errors_total", "HTTP requests answered with an error status", counters.errors())
                .counter("vellum_http_rate_limited_total", "HTTP requests rejected by the rate limiter",
                        counters.rateLimited())
                // The follower budget, made visible: open against the cap is the number to alarm on before
                // subscribing starts being refused, and rejections are the proof that it already is.
                .gauge("vellum_event_streams_open", "Version-event streams currently held open",
                        openEventStreams.get())
                .gauge("vellum_event_streams_max", "Version-event streams this node admits at once",
                        maxEventStreams)
                .counter("vellum_event_streams_rejected_total",
                        "Version-event subscriptions refused because the stream budget was full",
                        rejectedEventStreams.get());
        if (metricsSource != null) {
            ServerMetrics m = metricsSource.get();
            exporter.gauge("vellum_projects", "Shared projects", m.projectCount())
                    .gauge("vellum_versions_total", "Total versions across all projects", m.totalVersions())
                    .gauge("vellum_versions", "Versions per project", "project", m.versionsByProject());
        }
        if (metricsTracer != null) {
            metricsTracer.export(exporter); // PROD-08: operation latency histograms + error counters
        }
        if (performanceMetrics != null) {
            performanceMetrics.export(exporter); // spec §13.3: replay depth, contention, locks, cache
        }
        if (loadShedder != null) {
            // PROD-14 autoscaling signals: in-flight, cap, saturation, and shed count.
            exporter.gauge("vellum_inflight_requests", "Requests in flight now", loadShedder.inFlight())
                    .gauge("vellum_inflight_capacity", "Max concurrent requests before shedding",
                            loadShedder.maxConcurrent())
                    .gauge("vellum_saturation_ratio", "In-flight / capacity", loadShedder.saturation())
                    .counter("vellum_load_shed_total", "Requests shed by the load shedder", loadShedder.shed());
        }
        return exporter.expose();
    }

    /** Renders the {@code /readyz} body: overall readiness, lifecycle state, and each probe's result. */
    private static Object renderReadiness(NodeReadiness r) {
        List<Object> checks = new ArrayList<>();
        for (ProbeResult c : r.checks()) {
            checks.add(Json.obj("name", c.name(), "healthy", c.healthy(), "detail", c.detail()));
        }
        return Json.obj("ready", r.ready(), "state", r.state().name(), "checks", checks);
    }

    private Object route(ServerExchange ex, String method, String[] p, Map<String, String> q) throws IOException {
        // Drain gate (PROD-04): once the node is draining, refuse NEW commits (share / commit) with 503 so
        // the client retries elsewhere; reads and in-flight work are unaffected.
        if (health != null && health.draining() && isNewCommitRoute(method, p)) {
            throw new NodeDrainingException();
        }
        if (method.equals("POST") && p.length == 1 && p[0].equals("login")) {
            return login(body(ex));
        }
        if (method.equals("POST") && p.length == 1 && p[0].equals("logout")) {
            return logout(ex);
        }
        // Mint a short-lived stream ticket so a browser can authenticate the SSE / presence channels, which cannot
        // send the X-Session-Id header (ADR 0015 phase 0.2). Requires a live session (header auth); the optional
        // {projectId} binds the ticket to one project. The durable session id never travels in the stream URL.
        if (method.equals("POST") && p.length == 1 && p[0].equals("stream-tickets")) {
            SessionId sid = requireSession(ex);
            sessions.resolve(sid); // reject a stale/unknown session before issuing a ticket
            String projectId = (String) body(ex).get("projectId"); // null ⇒ usable for any project the session can READ
            return Json.obj("ticket", streamTickets.mint(sid, projectId),
                    "expiresInSeconds", streamTickets.ttlSeconds());
        }
        if (blobs != null && p.length >= 1 && p[0].equals("blobs")) {
            sessions.resolve(requireSession(ex)); // blob access requires a live session (spec §14.6)
            if (method.equals("POST") && p.length == 1) {
                return putBlob(ex);
            }
            if (method.equals("GET") && p.length == 2) {
                return getBlob(ex, p[1]);
            }
        }
        if (p.length == 1 && p[0].equals("metamodels")) {
            // Option B(ii): the server-wide, content-addressed metamodel catalog. Not project-scoped — a metamodel is a
            // shared schema — so only an authenticated session is required. base64-in-JSON, as the B(i) endpoint uses.
            SessionId sid = requireSession(ex);
            if (method.equals("GET")) {
                if (q.containsKey("nsUri")) {
                    String nsUri = q.get("nsUri");
                    byte[] content = server.catalogMetamodel(sid, nsUri).orElse(null);
                    return Json.obj("content", content == null ? null : java.util.Base64.getEncoder().encodeToString(content),
                            "hash", server.catalogMetamodelHash(sid, nsUri).orElse(null));
                }
                return Json.obj("nsUris", new ArrayList<>(server.catalogNsUris(sid)));
            }
            if (method.equals("POST")) {
                // Authenticate BEFORE decoding. The decode is an argument to the call that would have resolved
                // the session, so Java evaluates it first: a request with no `content` threw NPE out of
                // Base64.decode(null) and the port answered 500 -- to a caller with no session at all. One line,
                // the same one /stream-tickets above uses for the same reason.
                sessions.resolve(sid);
                Map<String, Object> body = body(ex);
                String hash = server.putCatalogMetamodel(sid, (String) body.get("nsUri"),
                        requiredBase64(body, "content"));
                return Json.obj("hash", hash);
            }
        }
        if (p.length == 1 && p[0].equals("projects") && method.equals("GET")) {
            return Json.obj("projects", server.listProjects(requireSession(ex)));
        }
        // Version-event SSE (GET /projects/{id}/events) is resolved here, before the header-only requireSession below,
        // so a browser EventSource can authenticate with ?ticket= instead of the X-Session-Id header (ADR 0015 phase
        // 0.3). READ authorization is unchanged — streamVersionEvents still gates on server.headOf.
        if (method.equals("GET") && p.length == 3 && p[0].equals("projects") && p[2].equals("events")) {
            streamVersionEvents(ex, resolveStreamSession(ex, q, p[1]), p[1]);
            return HANDLED;
        }
        if (p.length == 3 && p[0].equals("projects")) {
            String projectId = p[1];
            SessionId sid = requireSession(ex);
            switch (p[2]) {
                case "delete":
                    if (method.equals("POST")) {
                        server.deleteProject(sid, projectId, (String) body(ex).get("confirm"));
                        return Json.obj("deleted", true);
                    }
                    break;
                case "share":
                    if (method.equals("POST")) {
                        return share(sid, projectId, body(ex));
                    }
                    break;
                case "declaration":
                    // GET reads it, POST publishes both halves. One route and one verb pair, rather than a
                    // route per half, because a half is not a declaration: `declarationFingerprint` needs both
                    // and the server must never observe one without the other. See
                    // PersistenceProvider.setDeclaration.
                    if (method.equals("GET")) {
                        return encodeDeclaration(server.declaration(sid, projectId));
                    }
                    if (method.equals("POST")) {
                        Map<String, Object> body = body(ex);
                        server.setDeclaration(sid, projectId,
                                (String) body.get("containment"), (String) body.get("fragmenting"));
                        return encodeDeclaration(server.declaration(sid, projectId));
                    }
                    break;
                case "checkout":
                    if (method.equals("GET")) {
                        return encodeCheckout(server.checkout(sid, projectId, q.getOrDefault("branch", Branch.DEFAULT)));
                    }
                    break;
                case "checkout-partition":
                    if (method.equals("GET")) {
                        // `version` and `branch` are alternatives on ONE route rather than two routes, which is
                        // where this differs from checkout/checkoutVersion. A proxy resolve is version-addressed
                        // (see PartitionProxies) and needed the version form; a second route would owe the
                        // OpenAPI contract, the client-parity table and the Hessian parity map a second time
                        // over for a verb that differs only in how its subject is named.
                        com.humanfactor.emf.repository.model.ModelElementId member =
                                com.humanfactor.emf.repository.model.ModelElementId.fromString(q.get("member"));
                        return encodePartitionCheckout(q.containsKey("version")
                                ? server.checkoutPartitionAt(sid, projectId,
                                        VersionId.of(q.get("version")), member)
                                : server.checkoutPartition(sid, projectId,
                                        q.getOrDefault("branch", Branch.DEFAULT), member));
                    }
                    break;
                case "checkoutVersion":
                    if (method.equals("GET")) {
                        return encodeCheckout(server.checkoutVersion(sid, projectId, VersionId.of(q.get("version"))));
                    }
                    break;
                case "checkout-stream":
                    if (method.equals("GET")) {
                        // Resolve fully (errors respond cleanly) before writing any streamed bytes.
                        streamCheckout(ex, server.checkout(sid, projectId, q.getOrDefault("branch", Branch.DEFAULT)));
                        return HANDLED;
                    }
                    break;
                case "checkout-binary":
                    if (method.equals("GET")) {
                        // Resolved before a byte is written, as checkout-stream is, so a refusal is a clean status.
                        binaryCheckout(ex, server.checkout(sid, projectId, q.getOrDefault("branch", Branch.DEFAULT)));
                        return HANDLED;
                    }
                    break;
                case "checkoutVersion-stream":
                    if (method.equals("GET")) {
                        streamCheckout(ex, server.checkoutVersion(sid, projectId, VersionId.of(q.get("version"))));
                        return HANDLED;
                    }
                    break;
                case "head":
                    if (method.equals("GET")) {
                        VersionId head = server.headOf(sid, projectId, q.getOrDefault("branch", Branch.DEFAULT));
                        return Json.obj("version", head.value());
                    }
                    break;
                case "metamodel":
                    if (method.equals("GET")) {
                        // The project's recorded metamodel id (ADR 0008), or null for a legacy project.
                        return Json.obj("metamodel", server.metamodel(sid, projectId).orElse(null));
                    }
                    break;
                case "contentType":
                    if (method.equals("GET")) {
                        // The project's recorded content-type (ADR 0014), or null when none was recorded.
                        return Json.obj("contentType", server.contentType(sid, projectId).orElse(null));
                    }
                    break;
                case "metamodelContent":
                    // Option B(i): the project's metamodel .ecore bytes, stored/served opaquely (the server never
                    // parses them). base64-in-JSON keeps it on the existing request/response path, as exportHistory does.
                    if (method.equals("GET")) {
                        byte[] content = server.downloadMetamodel(sid, projectId).orElse(null);
                        return Json.obj("content",
                                content == null ? null : java.util.Base64.getEncoder().encodeToString(content));
                    }
                    if (method.equals("POST")) {
                        sessions.resolve(sid); // before the decode: see POST /metamodels
                        server.uploadMetamodel(sid, projectId, requiredBase64(body(ex), "content"));
                        return Json.obj("uploaded", projectId);
                    }
                    break;
                case "conformanceSchema":
                    // The project's metamodel as DATA (§14.1, ADR 0019 slice 6) -- the same projection the
                    // server's own validator enforces, so a browser checks edits against the identical schema
                    // rather than against a second reading of the .ecore. `schema: null` means this server
                    // cannot describe what it checks, which a client reads as "ask /validate", NOT as
                    // "unconstrained".
                    if (method.equals("GET")) {
                        return Json.obj("schema", server.conformanceSchemaOf(sid, projectId)
                                .map(ConformanceSchemaCodec::encodeToMap).orElse(null));
                    }
                    break;
                case "validate":
                    // §14.1's pre-flight (ADR 0019 slice 6): would this change package be accepted? Nothing is
                    // written. POST rather than GET because the question carries a change package as its body,
                    // and a GET with a body is a request proxies and caches are entitled to mangle.
                    if (method.equals("POST")) {
                        Map<String, Object> dry = body(ex);
                        ConformanceDryRun verdict = server.dryRunConformance(sid, projectId,
                                q.getOrDefault("branch", Branch.DEFAULT),
                                VersionId.of((String) dry.get("expectedBase")),
                                WireCodec.decodeChangePackage(dry.get("changePackage")));
                        return Json.obj(
                                "governed", verdict.governed(),
                                "enforced", verdict.enforced(),
                                "violations", encodeViolations(verdict.violations()));
                    }
                    break;
                case "commit":
                    if (method.equals("POST")) {
                        return commit(sid, projectId, q.getOrDefault("branch", Branch.DEFAULT), mergedFrom(q), ex);
                    }
                    break;
                case "commit-stream":
                    if (method.equals("POST")) {
                        return commitStream(sid, projectId, q.getOrDefault("branch", Branch.DEFAULT), mergedFrom(q), ex);
                    }
                    break;
                case "update":
                    if (method.equals("GET")) {
                        // The head and the span to it in one exchange. Deliberately beside `head` and `changes`
                        // rather than replacing them: both remain the primitives — `head` for a cheap liveness
                        // poll, `changes` for the history queries whose intervals are arbitrary — and this is the
                        // composition an update actually wants.
                        UpdateSpan span = server.update(sid, projectId,
                                q.getOrDefault("branch", Branch.DEFAULT), VersionId.of(q.get("base")));
                        // headDigest rides along when one is stored (null otherwise), so a client with drift
                        // detection on verifies without a second call — and without the resolve that
                        // `stateDigest` would have bought it on a head that is not a snapshot.
                        return Json.obj(
                                "version", span.head().value(),
                                "operations", WireCodec.encodeOps(span.operations()),
                                "headDigest", span.headDigest(),
                                "headChain", span.headChain());
                    }
                    break;
                case "changes":
                    if (method.equals("GET")) {
                        // An absent from= is null — "from the beginning of history" — not a VersionId wrapping
                        // null, which would compare equal to nothing and walk off the end of the ancestry.
                        List<AbstractOperation> ops = server.getChanges(sid, projectId,
                                q.get("from") == null ? null : VersionId.of(q.get("from")),
                                VersionId.of(q.get("to")));
                        return Json.obj("operations", WireCodec.encodeOps(ops));
                    }
                    break;
                case "history":
                    if (method.equals("GET")) {
                        return history(sid, projectId, q.getOrDefault("branch", Branch.DEFAULT));
                    }
                    break;
                case "stateDigest":
                    if (method.equals("GET")) {
                        // Option C: computed when asked. The version is required rather than defaulting to head,
                        // because a client verifying drift knows exactly which version it believes it is at, and
                        // a digest for a *different* version than the caller meant is a mismatch report about
                        // nothing — the most confusing possible answer from a drift detector.
                        String at = q.get("version");
                        if (at == null || at.isEmpty()) {
                            throw new IllegalArgumentException("stateDigest requires a version query parameter");
                        }
                        // ?stored=true asks the cheap question — "is one already stored?" — and answers null
                        // where none is, instead of resolving the model to compute one. A query parameter rather
                        // than a second route, because it is the same question about the same thing at two
                        // prices, and the default is unchanged so no existing caller's verification silently
                        // weakens into "we did not check".
                        if (Boolean.parseBoolean(q.get("stored"))) {
                            return Json.obj("stateDigest",
                                    server.storedDigest(sid, projectId, VersionId.of(at)), "stored", true);
                        }
                        return Json.obj("stateDigest", server.stateDigest(sid, projectId, VersionId.of(at)));
                    }
                    break;
                case "historyChain":
                    if (method.equals("GET")) {
                        // Option D. A client asks once, for its base version, to get a starting point to fold
                        // forward from; the per-update comparison rides on the update response instead. The
                        // version is required for the same reason as on the other two digest routes.
                        String at = q.get("version");
                        if (at == null || at.isEmpty()) {
                            throw new IllegalArgumentException("historyChain requires a version query parameter");
                        }
                        return Json.obj("historyChain", server.historyChain(sid, projectId, VersionId.of(at)));
                    }
                    break;
                case "canonicalForm":
                    if (method.equals("GET")) {
                        // The text behind the digest, for when the digests disagree and the element-level report
                        // cannot say why. The version is required for the same reason it is on stateDigest: a
                        // canonical form for a version the caller did not mean explains a difference that is not
                        // the one being investigated.
                        //
                        // This ships the whole model as text — megabytes for a large project — so it is a
                        // diagnostic route, not one a client should sit on. `stateDigest` is the cheap answer for
                        // anything that is merely checking.
                        String at = q.get("version");
                        if (at == null || at.isEmpty()) {
                            throw new IllegalArgumentException("canonicalForm requires a version query parameter");
                        }
                        return Json.obj("canonicalForm", server.canonicalForm(sid, projectId, VersionId.of(at)));
                    }
                    break;
                case "exportHistoryBinary":
                    if (method.equals("GET")) {
                        // The bundle as the body (Sonoteca D-1031). The JSON route below wraps it in base64 and parses
                        // it back: at 628,146 elements that was 5.5-5.9 s over HTTP for an export the server makes in
                        // about one. Asked before a byte is written, so a refusal is a clean status.
                        binaryBundle(ex, server.exportHistory(sid, projectId));
                        return HANDLED;
                    }
                    break;
                case "exportHistory":
                    if (method.equals("GET")) {
                        // The full-history bundle, base64-wrapped in JSON. (A production path would stream binary for
                        // very large histories; base64 keeps the prototype on the existing JSON request/response path.)
                        byte[] bundle = server.exportHistory(sid, projectId);
                        return Json.obj("bundle", java.util.Base64.getEncoder().encodeToString(bundle));
                    }
                    break;
                case "importHistory":
                    if (method.equals("POST")) {
                        sessions.resolve(sid); // before the decode: see POST /metamodels
                        byte[] bundle = requiredBase64(body(ex), "bundle");
                        server.importHistory(sid, projectId, bundle);
                        return Json.obj("imported", projectId);
                    }
                    break;
                case "importHistoryBinary":
                    if (method.equals("POST")) {
                        // The session before the body, so reading up to the import ceiling is something only an
                        // authenticated caller can make this port do.
                        sessions.resolve(sid);
                        byte[] bundle;
                        try {
                            bundle = new CappedInputStream(
                                    HttpCompression.inflate(ex.requestBody(), ex.requestHeader("Content-Encoding")),
                                    maxImportBytes).readAllBytes();
                        } catch (PayloadTooLargeException tooBig) {
                            ex.requestBody().readAllBytes(); // as putBlob: let the client's send complete cleanly
                            throw tooBig;
                        }
                        if (bundle.length == 0) {
                            throw new IllegalArgumentException("importHistoryBinary needs the bundle as its body");
                        }
                        server.importHistory(sid, projectId, bundle);
                        return Json.obj("imported", projectId);
                    }
                    break;
                case "branches":
                    if (method.equals("GET")) {
                        List<Object> branches = new ArrayList<>();
                        List<String> names = new ArrayList<>();
                        for (Branch b : server.getBranches(sid, projectId)) {
                            names.add(b.name());
                            branches.add(Json.obj("name", b.name(), "head", b.head().value()));
                        }
                        // `branches` stays a name array for the clients that already read it; `heads` carries the
                        // head each name points at, which is what a branch picker needs and what a merge starts from.
                        return Json.obj("branches", names, "heads", branches);
                    }
                    if (method.equals("POST")) {
                        Map<String, Object> b = body(ex);
                        String name = (String) b.get("name");
                        Object from = b.get("from");
                        // Default the fork point to the current head of the *default* branch rather than of some
                        // implied current branch: a request that names no version is asking to branch from the
                        // project as it stands, and there is no per-connection "current branch" on this protocol.
                        VersionId at = from == null
                                ? server.headOf(sid, projectId, q.getOrDefault("branch", Branch.DEFAULT))
                                : VersionId.of((String) from);
                        Branch created = server.createBranch(sid, projectId, at, name);
                        return Json.obj("name", created.name(), "head", created.head().value());
                    }
                    break;
                case "acl":
                    if (method.equals("GET")) {
                        return listGrants(sid, projectId);
                    }
                    break;
                case "tags":
                    if (method.equals("GET")) {
                        return listTags(sid, projectId);
                    }
                    if (method.equals("POST")) {
                        Map<String, Object> t = body(ex);
                        server.tag(sid, projectId, VersionId.of((String) t.get("version")), (String) t.get("name"));
                        return Json.obj("tagged", true);
                    }
                    if (method.equals("DELETE")) {
                        return Json.obj("removed", server.removeTag(sid, projectId, q.get("name")));
                    }
                    break;
                // "events" (GET) is handled above this block so a browser can authenticate with ?ticket= (phase 0.3).
                case "lock":
                    if (method.equals("POST")) {
                        return Json.obj("token", WireCodec.encodeLock(server.acquireLock(sid, projectId)));
                    }
                    break;
                case "renewlock":
                    if (method.equals("POST")) {
                        LockToken renewed = server.renewLock(
                                sid, projectId, WireCodec.decodeLock(body(ex).get("token")));
                        // A node that cannot renew answers {"renewed": false} rather than an error: the caller's
                        // lease simply runs as granted, which is what it did before renewal existed.
                        return renewed == null
                                ? Json.obj("renewed", false)
                                : Json.obj("renewed", true, "token", WireCodec.encodeLock(renewed));
                    }
                    break;
                case "unlock":
                    if (method.equals("POST")) {
                        server.releaseLock(sid, projectId, WireCodec.decodeLock(body(ex).get("token")));
                        return Json.obj("released", true);
                    }
                    break;
                default:
                    break;
            }
        }
        if (p.length == 4 && p[0].equals("projects") && p[2].equals("acl")) {
            SessionId sid = requireSession(ex);
            String projectId = p[1];
            String user = p[3];
            if (method.equals("PUT")) {
                server.grantRole(sid, projectId, user, Role.valueOf((String) body(ex).get("role")));
                return Json.obj("granted", true);
            }
            if (method.equals("DELETE")) {
                server.revokeRole(sid, projectId, user);
                return Json.obj("revoked", true);
            }
        }
        // Static SPA fallback (ADR 0015 phase 5): only after every API route above has declined, and only for GET, so a
        // built UI served at "/" can never shadow an endpoint. Off unless withStaticUi(...) was called.
        if (staticUi != null && method.equals("GET") && staticUi.serve(ex, ex.path())) {
            return HANDLED;
        }
        throw new IllegalArgumentException("no route: " + method + " /" + String.join("/", p));
    }

    /** Renders a project's role grants as {@code username → role name}. */
    private Object listGrants(SessionId sid, String projectId) {
        Map<String, Object> grants = new LinkedHashMap<>();
        for (Map.Entry<String, Role> e : server.listGrants(sid, projectId).entrySet()) {
            grants.put(e.getKey(), e.getValue().name());
        }
        return Json.obj("grants", grants);
    }

    /**
     * Streams a project's {@code VersionEvent}s over SSE (spec §14.5). READ-gated. Holds the connection open,
     * pushing a {@code data:} frame per commit and a {@code : ping} heartbeat while idle; ends when the client
     * disconnects. Requires {@link #withNotifications}; without it the stream opens but only heartbeats.
     */
    private void streamVersionEvents(ServerExchange ex, SessionId sid, String projectId) throws IOException {
        server.headOf(sid, projectId, Branch.DEFAULT); // authorize READ (throws cleanly before we hold the stream)
        String username = sessions.resolve(sid).username(); // the session is valid — headOf above would have thrown

        // The follower budget, taken after authorization so an unauthorized caller cannot probe or consume it.
        if (!streamPermits.tryAcquire()) {
            rejectedEventStreams.incrementAndGet();
            ex.setResponseHeader("Retry-After", "5");
            ex.setResponseHeader(UNAVAILABLE_KIND_HEADER, "event-stream-capacity");
            respond(ex, 503, Json.obj("error", "event-stream capacity reached; retry"));
            return;
        }
        // Hand the connection to a stream thread so the request thread — and the load-shedder permit it holds —
        // are released now rather than when the follower disconnects. A provider that cannot detach streams
        // inline, which is what every provider did before this.
        Runnable completion = ex.detach();
        if (completion == null) {
            try {
                serveVersionEvents(ex, sid, projectId, username);
            } finally {
                streamPermits.release();
            }
            return;
        }
        try {
            streamExecutor.execute(() -> {
                try {
                    serveVersionEvents(ex, sid, projectId, username);
                } catch (IOException disconnected) {
                    // the client went away mid-stream — the normal way one of these ends
                } catch (RuntimeException unexpected) {
                    // never let a stream thread die silently with the permit still held
                } finally {
                    streamPermits.release();
                    completeQuietly(completion);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException stopping) {
            streamPermits.release();
            completeQuietly(completion); // the server is shutting down; complete the exchange rather than leak it
        }
    }

    /**
     * Completes a detached exchange, tolerating a connection the client has already abandoned.
     *
     * <p>The two catch clauses above guarded the stream and left the completion in the {@code finally}, where it
     * was the one call that could still throw — and it did, on the most ordinary ending an SSE stream has. Closing
     * a watch aborts the exchange, so the container rejects the subsequent complete
     * ({@code IllegalStateException: ... os=ABORTED} from Jetty), the exception escapes the {@code Runnable}, and
     * the pool's uncaught handler prints a stack trace. Once per closed stream, on every platform, in a build that
     * was otherwise green — the sort of output people learn to scroll past, which is what makes it worth removing.
     *
     * <p>Nothing is being suppressed that a caller could act on: at this point the response is over, the permit is
     * already released in the {@code finally} before this runs, and the only question left is whether the
     * container wants the formality of a completion. If it does not, it has already cleaned up.
     */
    private static void completeQuietly(Runnable completion) {
        try {
            completion.run();
        } catch (RuntimeException alreadyGone) {
            // the client disconnected first and the container has torn the exchange down itself
        }
    }

    /** The held-open loop. Runs on a stream thread once the request thread has handed the connection over. */
    private void serveVersionEvents(ServerExchange ex, SessionId sid, String projectId, String username)
            throws IOException {
        openEventStreams.incrementAndGet();
        try {
            streamVersionEventsLoop(ex, sid, projectId, username);
        } finally {
            openEventStreams.decrementAndGet();
        }
    }

    private void streamVersionEventsLoop(ServerExchange ex, SessionId sid, String projectId, String username)
            throws IOException {
        ex.setResponseHeader("Content-Type", "text/event-stream; charset=utf-8");
        ex.setResponseHeader("Cache-Control", "no-cache");
        ex.setResponseHeader("Connection", "keep-alive");

        EventSubscriber subscriber = connectEvents(projectId, username);
        // Session expiry has no event to hook — SessionManager expires lazily, so nothing can announce it — and a
        // stream that authorized once would go on serving a session that died an hour ago. Re-run the same gate
        // that admitted it, throttled to the heartbeat so a busy stream does not pay an ACL check per event.
        ChannelReauthorization live = new ChannelReauthorization(
                streamReauthorizeEvery, System::currentTimeMillis,
                () -> {
                    try {
                        server.headOf(sid, projectId, Branch.DEFAULT);
                        return true;
                    } catch (RuntimeException deadSessionOrLostGrant) {
                        return false;
                    }
                });
        try (OutputStream os = ex.beginResponse(200, ServerExchange.CHUNKED)) {
            os.write(": connected\n\n".getBytes(StandardCharsets.UTF_8));
            os.flush();
            while (!Thread.currentThread().isInterrupted()) {
                com.humanfactor.emf.repository.event.VersionEvent event =
                        subscriber.poll(java.util.concurrent.TimeUnit.SECONDS.toMillis(20));
                if (subscriber.revoked) {
                    // READ was revoked while this stream was open. Say so and end it: a definitive close, so the
                    // client stops rather than treating it as a transient drop — the SSE analogue of presence's
                    // 1008 policy-violation close. Reconnecting re-runs headOf above and is denied.
                    os.write("event: revoked\ndata: {\"reason\":\"read access revoked\"}\n\n"
                            .getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    return;
                }
                if (!live.stillAuthorized()) {
                    // The session expired, was logged out, or was revoked wholesale. Distinguished from the
                    // revocation frame above because the client's response differs: re-authenticate and resubscribe,
                    // rather than stop.
                    os.write("event: expired\ndata: {\"reason\":\"session no longer valid\"}\n\n"
                            .getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    return;
                }
                if (event == null) {
                    os.write(": ping\n\n".getBytes(StandardCharsets.UTF_8)); // heartbeat
                } else {
                    os.write(("data: " + Json.write(Json.obj(
                            "projectId", event.projectId(),
                            "branch", event.branch(),
                            "version", event.version().value())) + "\n\n").getBytes(StandardCharsets.UTF_8));
                }
                os.flush();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException disconnected) {
            // client closed the stream — normal
        } finally {
            disconnectEvents(projectId, subscriber);
        }
    }

    /** Registers a per-connection subscriber and (once per project) fans the bus into every connected one. */
    private EventSubscriber connectEvents(String projectId, String username) {
        EventSubscriber subscriber = new EventSubscriber(username);
        eventClients.computeIfAbsent(projectId, k -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(subscriber);
        if (notifications != null && eventSubscribedProjects.add(projectId)) {
            notifications.subscribe(projectId, event -> {
                var subscribers = eventClients.get(event.projectId());
                if (subscribers != null) {
                    for (EventSubscriber sub : subscribers) {
                        sub.offer(event); // non-blocking, and coalescing: a slow client never blocks the publisher
                    }
                }
            });
        }
        return subscriber;
    }

    private void disconnectEvents(String projectId, EventSubscriber subscriber) {
        var subscribers = eventClients.get(projectId);
        if (subscribers != null) {
            subscribers.remove(subscriber);
        }
    }

    /**
     * Drops every version-event stream {@code username} holds on {@code projectId} — the SSE counterpart of
     * {@code PresenceHub.disconnect}, and registered on the same {@code withRevocationListener} hook so one
     * revocation severs both channels.
     *
     * <p>Without this, a reader whose READ was revoked kept receiving "the project advanced to vM" pointers for as
     * long as it held the connection open, because the stream authorized once at connect and never re-checked.
     * What leaked was a pointer rather than content — the pull path stayed correctly gated — but a channel that
     * outlives the grant that opened it is the wrong shape, and presence had already established the right one.
     *
     * <p>Only {@code revoke} can remove READ: roles are totally ordered ({@code ADMIN ⊇ WRITER ⊇ READER}), so every
     * grant a user can hold implies READ and no {@code grant} can take it away. That is what makes this single hook
     * sufficient rather than a best-effort sample of a wider condition.
     */
    void dropEventStreams(String projectId, String username) {
        var subscribers = eventClients.get(projectId);
        if (subscribers == null) {
            return;
        }
        for (EventSubscriber sub : subscribers) {
            if (sub.username.equals(username)) {
                sub.revoke();
            }
        }
    }

    /** True for the routes that append a new version — the ones a draining node must refuse. */
    private static boolean isNewCommitRoute(String method, String[] p) {
        if (!method.equals("POST") || p.length != 3 || !p[0].equals("projects")) {
            return false;
        }
        return p[2].equals("share") || p[2].equals("commit") || p[2].equals("commit-stream");
    }

    // ---- handlers --------------------------------------------------------------

    private Object login(Map<String, Object> body) {
        String username = (String) body.get("username");
        // A missing field is a malformed request (400), not a server fault. Without this, POST /login {} reached
        // the authentication strategy with two nulls and threw out to the error mapper as a 500 -- on the one
        // route that has to be reachable with no credentials at all, so any stranger could fault either port.
        if (username == null || body.get("password") == null) {
            throw new IllegalArgumentException("username and password are required");
        }
        try {
            Session s = sessions.login(new Credentials(username, (String) body.get("password")));
            recordAuth("login-success", username, null);
            return Json.obj("sessionId", s.id().value(), "username", s.username());
        } catch (AuthenticationException failed) {
            // Audit the rejection — under the attempted username — before it becomes a 401. A throttle lockout is
            // called out distinctly (it carries "locked" in its message, the convention the throttle established) so
            // a lockout burst is greppable in the audit trail, not lost among ordinary bad-password failures.
            String message = failed.getMessage();
            boolean locked = message != null && message.contains("locked");
            recordAuth(locked ? "login-locked" : "login-failure", username, message);
            if (securityEvents != null) {
                // ...and ship it as a SIEM-shaped security event, under the stable action name SIEM rules match
                // on. The audit record above says what happened to an operator reading the trail; this one says
                // it to the security team's alerting, which is what PROD-08 claims and what nothing did.
                securityEvents.onAuthFailure(username, locked ? "account locked" : message);
            }
            throw failed;
        }
    }

    /**
     * Ends the caller's session ({@code POST /logout}): invalidates the presented session id server-side so the token
     * cannot be reused, rather than leaving it to lapse by TTL. Idempotent — an already-expired or unknown session is
     * a no-op — and audited under the session's owner when it still resolves.
     */
    private Object logout(ServerExchange ex) {
        SessionId sid = requireSession(ex);
        String username = null;
        try {
            username = sessions.resolve(sid).username(); // capture who for the audit trail before invalidating
        } catch (RuntimeException alreadyGone) {
            // the session already expired or never existed — logout is a no-op and there is no one to audit
        }
        sessions.logout(sid);
        if (username != null) {
            recordAuth("logout", username, null);
        }
        return Json.obj("ok", true);
    }

    /** Appends one authentication outcome to the audit trail, if an {@link AuditLog} is wired (see {@link #withAuditLog}). */
    private void recordAuth(String action, String username, String detail) {
        if (auditLog != null) {
            String actor = username == null ? "?" : username;
            auditLog.record(new AuditEvent(actor, System.currentTimeMillis(), action, username, detail, currentTraceId()));
        }
    }

    /** The W3C trace id of the current request (propagated by the client), or {@code null} outside a request. */
    private static String currentTraceId() {
        com.humanfactor.emf.repository.tracing.SpanContext span =
                com.humanfactor.emf.repository.tracing.TraceContext.current();
        return span == null ? null : span.traceId();
    }

    private Object share(SessionId sid, String projectId, Map<String, Object> body) {
        Version v = server.share(sid, projectId,
                WireCodec.decodeProject(body.get("initial")), WireCodec.decodeLog(body.get("log")),
                (String) body.get("metamodel"), // optional metamodel id (ADR 0008); null for a plain share
                (String) body.get("contentType"), // optional content-type (ADR 0014); null when not recorded
                (String) body.get("containment")); // optional containment policy (§8.5); null leaves it unpublished
        return Json.obj("version", v.id().value(), "branch", v.branch(), "sequence", (long) v.sequence());
    }

    private Object commit(SessionId sid, String projectId, String branch, VersionId mergedFrom, ServerExchange ex)
            throws IOException {
        Map<String, Object> body = body(ex);
        VersionId expectedBase = VersionId.of((String) body.get("expectedBase"));
        ChangePackage cp = WireCodec.decodeChangePackage(body.get("changePackage"));
        LogMessage log = WireCodec.decodeLog(body.get("log"));
        Version v = server.commit(sid, projectId, branch, expectedBase, cp, log, idempotencyToken(ex), mergedFrom,
                declaredMetamodel(ex));
        return Json.obj("version", v.id().value(), "branch", v.branch(), "sequence", (long) v.sequence());
    }

    /**
     * Violations as JSON — code, element, feature, message.
     *
     * <p>Four named fields rather than the {@code toString} a log line uses: a client that has to parse a
     * sentence to find out which feature is wrong cannot render it against the element the user is editing,
     * which is the whole point of answering before the commit rather than after.
     */
    private static List<Object> encodeViolations(List<Violation> violations) {
        List<Object> out = new ArrayList<>(violations.size());
        for (Violation v : violations) {
            out.add(Json.obj("code", v.code(), "element", v.elementId(), "feature", v.feature(),
                    "message", v.message()));
        }
        return out;
    }

    /**
     * The optional {@code mergedFrom} query parameter: the tip of the branch being merged in, which makes a commit a
     * <b>merge commit</b> and gives the new version a second parent (spec §6). Absent for an ordinary commit.
     *
     * <p>It is a query parameter rather than a change-package field because it describes the <em>version graph</em>,
     * not the model change — the same reason {@code branch} is one. That also keeps the streaming commit path
     * identical: the NDJSON body shape does not change to carry a merge.
     */
    private static VersionId mergedFrom(Map<String, String> q) {
        String value = q.get("mergedFrom");
        return value == null || value.isEmpty() ? null : VersionId.of(value);
    }

    /**
     * Streaming commit (spec §3.2): the request body is NDJSON — one header line
     * ({@code expectedBase}, {@code log}), then one operation per line — parsed incrementally so
     * the whole change package is never held as a single JSON string/tree. A per-commit cap
     * bounds memory against a hostile client; the body is fully drained before rejecting so the
     * client still receives a clean response.
     */
    private Object commitStream(SessionId sid, String projectId, String branch, VersionId mergedFrom,
                                ServerExchange ex) throws IOException {
        VersionId expectedBase;
        LogMessage log;
        List<AbstractOperation> operations = new ArrayList<>();
        boolean overflow = false;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new CappedInputStream(
                        HttpCompression.inflate(ex.requestBody(), ex.requestHeader("Content-Encoding")),
                        maxRequestBytes),
                StandardCharsets.UTF_8))) {
            String headerLine = nextNonBlank(reader);
            if (headerLine == null) {
                throw new IllegalArgumentException("empty commit stream");
            }
            Map<String, Object> header = Json.parseObject(headerLine);
            expectedBase = VersionId.of((String) header.get("expectedBase"));
            log = WireCodec.decodeLog(header.get("log"));
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                if (line.isBlank()) {
                    continue;
                }
                if (overflow || operations.size() >= maxStreamedOperations) {
                    overflow = true; // keep draining the body so the client's send completes cleanly
                    continue;
                }
                operations.add(WireCodec.decodeOp(Json.parse(line)));
            }
        }
        if (overflow) {
            throw new ValidationException("streamed change package exceeds the "
                    + maxStreamedOperations + "-operation limit");
        }
        Version v = server.commit(sid, projectId, branch, expectedBase,
                new ChangePackage(operations, log), log, idempotencyToken(ex), mergedFrom, declaredMetamodel(ex));
        return Json.obj("version", v.id().value(), "branch", v.branch(), "sequence", (long) v.sequence());
    }

    private static String nextNonBlank(BufferedReader reader) throws IOException {
        for (String line = reader.readLine(); line != null; line = reader.readLine()) {
            if (!line.isBlank()) {
                return line;
            }
        }
        return null;
    }

    /**
     * The optional declared metamodel id (§14.1): a client of the wrong vintage for this project is refused.
     *
     * <p>Blank is treated as absent, as the idempotency key is, and for a sharper reason: an empty header is a
     * client's bug, and comparing "" against the project's recorded id would refuse the commit with a message
     * about metamodel skew rather than letting the structural boundary say what is actually wrong.
     */
    private String declaredMetamodel(ServerExchange ex) {
        String declared = ex.requestHeader(DECLARED_METAMODEL_HEADER);
        return declared == null || declared.isBlank() ? null : declared;
    }

    /** The optional idempotency key (spec §14.3): a retry with the same key is de-duplicated. */
    private CommitToken idempotencyToken(ServerExchange ex) {
        String key = ex.requestHeader(IDEMPOTENCY_HEADER);
        return key == null || key.isEmpty() ? null : new CommitToken(key);
    }

    private Object history(SessionId sid, String projectId, String branch) {
        // Rows built by the shared VersionSummaries helper, so the JSON and RPC transports answer "what is this
        // project's history" from one definition rather than two renderings that can drift apart.
        List<Object> rows = new ArrayList<>();
        for (VersionSummary v : VersionSummaries.from(
                server.getHistory(sid, projectId, branch), server.tags(sid, projectId),
                server.versionMetamodels(sid, projectId), server.versionCommitters(sid, projectId))) {
            rows.add(Json.obj(
                    "id", v.id().value(),
                    "branch", v.branch(),
                    "author", v.author(),
                    "message", v.message(),
                    "operations", (long) v.operations(),
                    "hasSnapshot", v.hasSnapshot(),
                    "stateDigest", v.stateDigest(),
                    "previous", v.previous() == null ? null : v.previous().value(),
                    "mergedFrom", v.mergedFrom() == null ? null : v.mergedFrom().value(),
                    "tags", v.tags(),
                    "time", v.time() == null ? null : v.time().toString(),
                    "metamodel", v.metamodel(),
                    // Who the server authenticated for the commit; null = unknown. "author" above stays the
                    // client's own log-message author, unchanged, so a client reading only it sees no change.
                    "committedBy", v.committedBy()));
        }
        return Json.obj("versions", rows);
    }

    /** Renders a project's tags as {@code tagName → version id}. */
    private Object listTags(SessionId sid, String projectId) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, VersionId> tag : server.tags(sid, projectId).entrySet()) {
            out.put(tag.getKey(), tag.getValue().value());
        }
        return Json.obj("tags", out);
    }

    /**
     * A partition checkout, or the explicit negative — <b>200 either way</b>, with {@code scoped} saying which.
     *
     * <h2>Why a negative is not a 404</h2>
     *
     * "This project cannot serve a scoped read" is a normal answer, not an error, and the statuses that look
     * tempting all say something false. A <b>404</b> claims the resource is absent and is indistinguishable from
     * a mistyped project id or version — the client would have to guess which. A <b>409</b> or <b>412</b> claims
     * the request conflicted with state the caller could fix, when in fact the correct next action is simply a
     * different call. So the route answers 200 with {@code scoped: false} and the client switches on the flag,
     * which also makes the fallback countable rather than inferred from a status code it shares with real
     * failures.
     *
     * <p>{@code snapshotElementCount} is on the wire beside the members for the reason
     * {@code PartitionRead} carries it: it is what lets a caller see the size of what it did <em>not</em>
     * receive, so the saving is reported by the response rather than measured by a stopwatch.
     */
    private static Map<String, Object> encodePartitionCheckout(
            java.util.Optional<com.humanfactor.emf.repository.api.PartitionCheckout> maybe) {
        if (maybe.isEmpty()) {
            return Json.obj("scoped", false);
        }
        com.humanfactor.emf.repository.api.PartitionCheckout c = maybe.get();
        return Json.obj(
                "scoped", true,
                "root", c.partition().root().toString(),
                "declaration", c.partition().declarationFingerprint(),
                "snapshotElementCount", c.partition().snapshotElementCount(),
                "project", WireCodec.encodeProject(c.partition().members()),
                "version", c.version().value(),
                // null for a version-addressed checkout, exactly as encodeCheckout carries it for
                // checkoutVersion. A client reading it back must not assume a branch.
                "branch", c.branch());
    }

    /**
     * A project's declaration, or the explicit negative — <b>200 either way</b>, with {@code declared} saying
     * which, on {@link #encodePartitionCheckout}'s reasoning: "this project has not declared a cut" is a normal
     * answer about a project that exists, and a 404 would be indistinguishable from a mistyped id.
     *
     * <p>Both halves are returned, not a fingerprint. The fingerprint is a server-side comparison key with one
     * spelling ({@code CurrentPartitioning.fingerprintOf}) and no meaning to a client; the two feature lists are
     * what a client published and what it can diff against its own metamodel.
     */
    private static Map<String, Object> encodeDeclaration(
            java.util.Optional<com.humanfactor.emf.repository.server.persistence
                    .PersistenceProvider.Declaration> maybe) {
        if (maybe.isEmpty()) {
            return Json.obj("declared", false);
        }
        com.humanfactor.emf.repository.server.persistence.PersistenceProvider.Declaration d = maybe.get();
        return Json.obj(
                "declared", true,
                "containment", d.containmentFeatures(),
                "fragmenting", d.fragmentingFeatures());
    }

    private static Map<String, Object> encodeCheckout(CheckoutResult r) {
        return Json.obj(
                "project", WireCodec.encodeProject(r.project()),
                "version", r.version().value(),
                "branch", r.branch());
    }

    /**
     * Streaming checkout (spec §3.2): the response body is NDJSON — one header line
     * ({@code version}, {@code branch}), then one model element per line — written to a chunked
     * response so a large snapshot is never held as a single JSON string/tree. The checkout is
     * resolved before any bytes are sent, so authorization/lookup failures still respond cleanly.
     */
    private void streamCheckout(ServerExchange ex, CheckoutResult r) throws IOException {
        ex.setResponseHeader("Content-Type", "application/x-ndjson; charset=utf-8");
        Project project = r.project();
        boolean gzip = HttpCompression.accepts(ex.requestHeader("Accept-Encoding"));
        if (gzip) {
            ex.setResponseHeader("Content-Encoding", HttpCompression.GZIP);
        }
        // A checkout is the largest thing this port sends — a 500-element project measured 80,294 bytes of
        // NDJSON and 2,893 gzipped — and it stays STREAMED while compressed, because gzip is a stream format:
        // the snapshot is still never held as one string, it is deflated a line at a time on the way out.
        //
        // This is where the event stream differs, and the difference is flushing rather than chunking. A
        // deflater holds bytes back until it has a block worth emitting, which is exactly right for a snapshot
        // the client waits for and exactly wrong for a notification the client is waiting ON. So SSE stays
        // uncompressed and this does not, and neither is an exception to the other.
        try (OutputStream raw = ex.beginResponse(200, ServerExchange.CHUNKED);
             OutputStream os = gzip ? new java.util.zip.GZIPOutputStream(raw) : raw) {
            writeLine(os, Json.obj("version", r.version().value(), "branch", r.branch()));
            // elementForReading, for the reason the Hessian port's servlet gives: a streamed body that leaves the
            // whole project resident in a lazy checkout's overlay is only half streamed.
            for (ModelElementId id : project.elementIds()) {
                writeLine(os, WireCodec.encodeElement(project.elementForReading(id)));
            }
        }
    }

    /**
     * A checkout as {@link WireCodec#writeCheckoutBinary}'s tagged binary: the JSON wire's structure without its
     * text (Sonoteca D-1025).
     *
     * <p>Gzipped when the client accepts it, at the fastest level. On a 628,146-element checkout (348 MB) the
     * default level took 3.2 s to reach 32.2 MB and the fastest 1.3 s to reach 39.3 MB: 2 s saved for 7 MB more on
     * the wire, which is the trade for a server on the same network as its clients, and the wrong one below about
     * 30 Mbit/s.
     */
    private void binaryCheckout(ServerExchange ex, CheckoutResult r) throws IOException {
        ex.setResponseHeader("Content-Type", "application/octet-stream");
        boolean compressed = HttpCompression.accepts(ex.requestHeader("Accept-Encoding"));
        if (compressed) {
            ex.setResponseHeader("Content-Encoding", HttpCompression.GZIP);
        }
        try (OutputStream raw = ex.beginResponse(200, ServerExchange.CHUNKED);
             OutputStream os = compressed ? new FastGzip(raw) : raw) {
            WireCodec.writeCheckoutBinary(r.version().value(), r.branch(), r.project(), os);
        }
    }

    /** A history bundle as raw bytes, gzipped at the fastest level when the client accepts it, as a checkout is. */
    private void binaryBundle(ServerExchange ex, byte[] bundle) throws IOException {
        ex.setResponseHeader("Content-Type", "application/octet-stream");
        boolean compressed = HttpCompression.accepts(ex.requestHeader("Accept-Encoding"));
        if (compressed) {
            ex.setResponseHeader("Content-Encoding", HttpCompression.GZIP);
        }
        try (OutputStream raw = ex.beginResponse(200, ServerExchange.CHUNKED);
             OutputStream os = compressed ? new FastGzip(raw) : raw) {
            os.write(bundle);
        }
    }

    /** A gzip stream at {@link java.util.zip.Deflater#BEST_SPEED}. */
    private static final class FastGzip extends java.util.zip.GZIPOutputStream {
        FastGzip(OutputStream out) throws IOException {
            super(out, 1 << 16);
            def.setLevel(java.util.zip.Deflater.BEST_SPEED);
        }
    }

    private static void writeLine(OutputStream os, Object json) throws IOException {
        os.write((Json.write(json) + "\n").getBytes(StandardCharsets.UTF_8));
    }

    // ---- blob streaming (spec §14.6) -------------------------------------------

    /**
     * Streams a blob upload straight into the store (spec §14.6): the request body is read
     * through a size-capped stream so an over-sized upload is rejected without buffering it. The
     * store is content-addressed, so upload is idempotent (identical content dedups to one blob).
     */
    private Object putBlob(ServerExchange ex) throws IOException {
        try {
            BlobRef ref = blobs.put(new CappedInputStream(ex.requestBody(), maxBlobBytes));
            return Json.obj("ref", ref.hash());
        } catch (PayloadTooLargeException tooBig) {
            ex.requestBody().readAllBytes(); // drain the rest so the client's send completes cleanly
            throw tooBig;
        }
    }

    /** Streams a blob download out as raw bytes over a chunked response, or 404 if absent. */
    private Object getBlob(ServerExchange ex, String hash) throws IOException {
        BlobRef ref = new BlobRef(hash);
        if (!blobs.contains(ref)) {
            respond(ex, 404, Json.obj("error", "no such blob: " + hash));
            return HANDLED;
        }
        ex.setResponseHeader("Content-Type", "application/octet-stream");
        try (InputStream in = blobs.open(ref); OutputStream os = ex.beginResponse(200, ServerExchange.CHUNKED)) {
            in.transferTo(os);
        }
        return HANDLED;
    }

    /** Wraps a stream so reading past {@code cap} bytes throws instead of buffering the excess. */
    private static final class CappedInputStream extends InputStream {
        private final InputStream in;
        private final long cap;
        private long read;

        CappedInputStream(InputStream in, long cap) {
            this.in = in;
            this.cap = cap;
        }

        @Override
        public int read() throws IOException {
            int b = in.read();
            if (b >= 0 && ++read > cap) {
                throw new PayloadTooLargeException("blob exceeds the " + cap + "-byte limit");
            }
            return b;
        }

        @Override
        public int read(byte[] buffer, int off, int len) throws IOException {
            int n = in.read(buffer, off, len);
            if (n > 0 && (read += n) > cap) {
                throw new PayloadTooLargeException("blob exceeds the " + cap + "-byte limit");
            }
            return n;
        }
    }

    // ---- HTTP plumbing ---------------------------------------------------------

    /** Rate-limit bucket: the session for authenticated calls, else the client IP (e.g. login). */
    private static String rateLimitKey(ServerExchange ex) {
        String session = ex.requestHeader(SESSION_HEADER);
        if (session != null && !session.isEmpty()) {
            return "session:" + session;
        }
        String remote = ex.remoteAddress();
        return "ip:" + (remote == null ? "unknown" : remote);
    }

    /**
     * Emits allowlisted CORS response headers so a browser SPA on a listed {@code Origin} can call the API
     * (ADR 0015 phase 0). No-op when no origins are configured (same-origin only — the secure default) or when the
     * request's {@code Origin} is not an exact match. Advertises the repository API's real methods
     * (GET/POST/PUT/DELETE), the request headers a browser client sends ({@code X-Session-Id},
     * {@code X-Idempotency-Key}, correlation/trace), and exposes the response headers JS must read
     * ({@code X-Quota-Scope} for a 402, correlation id, {@code Retry-After} for 429/503, and the
     * {@code X-Vellum-Residency-*} trio for a 451 — a browser client that cannot read those has the same
     * problem the Java client had before they existed, with the message as its only copy). No credentials mode is
     * enabled — browser realtime auth uses short-lived stream tickets, not cookies (phase 0.2+).
     */
    private void applyCors(ServerExchange ex) {
        if (allowedOrigins.isEmpty()) {
            return; // same-origin only (the secure default)
        }
        String origin = ex.requestHeader("Origin");
        if (origin != null && allowedOrigins.contains(origin)) {
            ex.setResponseHeader("Access-Control-Allow-Origin", origin);
            ex.setResponseHeader("Vary", "Origin");
            ex.setResponseHeader("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS");
            ex.setResponseHeader("Access-Control-Allow-Headers",
                    "X-Session-Id, X-Idempotency-Key, Content-Type, X-Correlation-Id, traceparent");
            ex.setResponseHeader("Access-Control-Expose-Headers",
                    "X-Quota-Scope, X-Vellum-Conflict, X-Vellum-Unavailable, X-Correlation-Id, Retry-After, "
                            + RESIDENCY_TENANT_HEADER + ", " + RESIDENCY_PINNED_HEADER + ", "
                            + RESIDENCY_NODE_HEADER);
            ex.setResponseHeader("Access-Control-Max-Age", "600");
        }
    }

    private SessionId requireSession(ServerExchange ex) {
        String value = ex.requestHeader(SESSION_HEADER);
        if (value == null || value.isEmpty()) {
            throw new AuthenticationException("missing " + SESSION_HEADER);
        }
        return new SessionId(value);
    }

    /**
     * Resolves the session for a streaming request (SSE / presence, ADR 0015 phase 0.3): the {@code X-Session-Id}
     * header when present (header-auth clients — RCP/CLI — are unchanged), else a {@code ?ticket=} query parameter
     * redeemed once against the {@link StreamTicketStore} (browser {@code EventSource}/{@code WebSocket}, which cannot
     * set headers). The ticket, when project-bound, must match {@code projectId}. Throws {@link AuthenticationException}
     * (mapped to 401) when neither is present or the ticket is invalid/expired. Authorization is still enforced
     * downstream — this only acquires the session. Package-visible for tests.
     */
    SessionId resolveStreamSession(ServerExchange ex, Map<String, String> query, String projectId) {
        String header = ex.requestHeader(SESSION_HEADER);
        if (header != null && !header.isEmpty()) {
            return new SessionId(header);
        }
        return streamTickets.redeem(query.get("ticket"), projectId)
                .orElseThrow(() -> new AuthenticationException("missing " + SESSION_HEADER + " or a valid stream ticket"));
    }

    /**
     * The request body as JSON, inflated first and capped second.
     *
     * <p>The order is the whole point. {@link CappedInputStream} counts bytes as it reads them, so wrapping it
     * around a <em>compressed</em> stream would measure the wrong number and let a small body inflate past the
     * ceiling unchecked. Inflating underneath the cap keeps the limit a limit on what this handler allocates,
     * which is what it was always for.
     */
    /**
     * A required base64 field, decoded — or a 400 naming it.
     *
     * <p>Three routes decoded these inline as {@code Base64.getDecoder().decode((String) body.get(field))}, so a
     * request without the field threw NPE out to the error mapper and the port answered <b>500</b>. An earlier
     * commit put {@code sessions.resolve(sid)} ahead of each decode, which fixed the <em>unauthenticated</em>
     * case and left this one: once the session resolves, the decode is reached exactly as before. A client doing
     * the obvious wrong thing — omitting a field — could not tell a server fault from its own bad request, which
     * is the whole purpose of the 4xx/5xx split.
     */
    private static byte[] requiredBase64(Map<String, Object> body, String field) {
        Object value = body.get(field);
        if (!(value instanceof String encoded)) {
            throw new IllegalArgumentException(field + " is required and must be a base64 string");
        }
        try {
            return java.util.Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException malformed) {
            throw new IllegalArgumentException(field + " is not valid base64", malformed);
        }
    }

    private Map<String, Object> body(ServerExchange ex) throws IOException {
        byte[] bytes = new CappedInputStream(
                HttpCompression.inflate(ex.requestBody(), ex.requestHeader("Content-Encoding")),
                maxRequestBytes).readAllBytes();
        if (bytes.length == 0) {
            return Map.of();
        }
        return Json.parseObject(new String(bytes, StandardCharsets.UTF_8));
    }

    private void respond(ServerExchange ex, int status, Object body) throws IOException {
        respondText(ex, status, "application/json; charset=utf-8", Json.write(body));
    }

    /**
     * Writes a complete (non-streamed) body, gzipped when the client asked for it and the body is big enough to
     * be worth it.
     *
     * <p>This is the only response path that compresses, and that is by construction rather than by a filter's
     * exclusion list: the event stream and blob downloads write through {@code beginResponse(…, CHUNKED)}
     * directly and never come here. Gzip buffers, and a buffered SSE stream stops being a notification channel;
     * a blob is content-addressed and often already compressed.
     *
     * <p>The length stays exact — the compressed bytes are in hand — so this adds no chunking and no second
     * round trip.
     */
    private void respondText(ServerExchange ex, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.setResponseHeader("Content-Type", contentType);
        if (HttpCompression.worthCompressing(ex.requestHeader("Accept-Encoding"), bytes.length)) {
            bytes = HttpCompression.deflate(bytes);
            ex.setResponseHeader("Content-Encoding", HttpCompression.GZIP);
        }
        try (OutputStream os = ex.beginResponse(status, bytes.length)) {
            os.write(bytes);
        }
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> q = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) {
            return q;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) {
                q.put(URLDecoder.decode(pair, StandardCharsets.UTF_8), "");
            } else {
                q.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return q;
    }
}
