package com.humanfactor.emf.repository.transport.http.server;

import com.humanfactor.emf.repository.transport.Json;
import com.humanfactor.emf.repository.transport.TransportException;
import com.humanfactor.emf.repository.admin.AdminControlApi;
import com.humanfactor.emf.repository.admin.event.AdminEvent;
import com.humanfactor.emf.repository.admin.event.AdminEventBus;
import com.humanfactor.emf.repository.api.admin.MigrationInfo;
import com.humanfactor.emf.repository.api.admin.ProjectMaintenance;
import com.humanfactor.emf.repository.api.admin.UpgradePreview;
import com.humanfactor.emf.repository.api.admin.AdminNotConfiguredException;
import com.humanfactor.emf.repository.api.admin.Job;
import com.humanfactor.emf.repository.api.admin.TenantStatus;
import com.humanfactor.emf.repository.security.AccessDeniedException;
import com.humanfactor.emf.repository.security.AuthenticationException;
import com.humanfactor.emf.repository.security.Credentials;
import com.humanfactor.emf.repository.security.Session;
import com.humanfactor.emf.repository.security.SessionId;
import com.humanfactor.emf.repository.security.SessionManager;
import com.humanfactor.emf.repository.transport.ServerExchange;
import com.humanfactor.emf.repository.api.admin.NodeReadiness;
import com.humanfactor.emf.repository.api.admin.AclGrant;
import com.humanfactor.emf.repository.api.admin.SnapshotInterval;
import com.humanfactor.emf.repository.api.admin.UserAccount;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The operator admin HTTP endpoint (production-readiness PROD-18 follow-on; design note
 * {@code docs/design/admin-operator-ui.md}). It binds the in-process {@link AdminControlApi} to a socket so a
 * web control UI (or scripts) can drive node drain, campaign jobs, and tenant lifecycle / legal hold over
 * HTTP — reusing the API's operator session/role gate and admin-action audit verbatim, so the transport adds
 * no privilege of its own.
 *
 * <p>Shaped like {@link RepositoryHttpServer}: JSON in/out via {@link Json}, a per-request correlation +
 * trace scope, and domain-exception → HTTP-status mapping the same way. Run it on a <b>separate, internal
 * port</b> (TLS in production) so the control surface can be firewalled apart from the repository transport.
 *
 * <p>Routes: {@code POST /login}; {@code GET /admin/node}, {@code POST /admin/node/drain}, {@code POST /admin/node/tls-reload};
 * {@code GET /admin/jobs}, {@code POST /admin/jobs/{id}/cancel}; {@code GET /admin/tenants/{t}},
 * {@code POST /admin/tenants/{t}/{suspend|resume|delete|hold|release}} (delete carries {@code {"confirm": t}});
 * {@code GET /admin/quotas}, {@code GET /admin/quotas/{quota}/{subject}},
 * {@code POST /admin/quotas/{quota}/{subject}/reconcile} (leaked-reservation crash recovery, spec §13.2);
 * {@code GET /admin/acl/{project}}, {@code GET /admin/acl/{project}/{user}},
 * {@code POST /admin/acl/{project}/{user}/{grant|revoke}} (grant carries {@code {"role": "WRITER"}});
 * {@code GET /admin/projects?after=ID&limit=N} (every project, a page at a time in id order);
 * {@code GET /admin/audit?limit=N} (the durable admin-action trail, spec §13.5);
 * {@code GET /admin/backup} (archive download), {@code POST /admin/backup/verify},
 * {@code POST /admin/backup/restore?confirm=restore} (disaster recovery, PROD-05).
 */
public final class AdminHttpServer {

    private static final String SESSION_HEADER = "X-Session-Id";
    /** Sentinel: the handler already wrote its own (non-JSON) response; dispatch must not respond again. */
    private static final Object HANDLED = new Object();

    private final AdminControlApi api;
    private final SessionManager sessions;
    private final HttpServer http;
    private final ExecutorService pool;
    private volatile String adminUi; // cached console HTML
    private volatile java.util.Set<String> allowedOrigins = java.util.Set.of(); // empty ⇒ same-origin only
    private volatile AdminEventBus events; // null ⇒ SSE stream disabled

    /** Plaintext server (loopback / internal testing only). */
    public AdminHttpServer(AdminControlApi api, SessionManager sessions, int port) {
        this(api, sessions, port, null);
    }

    /** HTTPS when {@code tls} is non-null (the production configuration for the internal admin port). */
    public AdminHttpServer(AdminControlApi api, SessionManager sessions, int port, SSLContext tls) {
        this.api = api;
        this.sessions = sessions;
        try {
            if (tls != null) {
                HttpsServer https = HttpsServer.create(new InetSocketAddress(port), 0);
                https.setHttpsConfigurator(new HttpsConfigurator(tls));
                this.http = https;
            } else {
                this.http = HttpServer.create(new InetSocketAddress(port), 0);
            }
        } catch (IOException e) {
            throw new TransportException("cannot bind admin server on port " + port, e);
        }
        // A worker pool so a held-open SSE stream (/admin/events) never starves other requests, which the
        // JDK default single-dispatcher executor would.
        this.pool = Executors.newCachedThreadPool(daemonFactory());
        http.setExecutor(pool);
        http.createContext("/", this::dispatch);
    }

    private static ThreadFactory daemonFactory() {
        AtomicInteger seq = new AtomicInteger();
        return runnable -> {
            Thread t = new Thread(runnable, "vellum-admin-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }

    /**
     * Enables real-time push: the console's {@code GET /admin/events} SSE stream delivers {@link AdminEvent}
     * hints from this {@link AdminEventBus} (the same one wired into {@code AdminControlApi.withEventBus}), so
     * consoles refresh live. Absent it, the stream endpoint is unavailable and the console falls back to polling.
     */
    public AdminHttpServer withEvents(AdminEventBus events) {
        this.events = events;
        return this;
    }

    /**
     * Allows a single operator console to reach <b>this</b> node's admin endpoint cross-origin from the listed
     * console origins (for the multi-node picker: one console served by node A drives node B's drain). CORS is
     * <b>opt-in and allowlisted</b> — empty (the default) means same-origin only. Because the operator session
     * travels in the {@code X-Session-Id} header (not a cookie), a cross-origin request cannot be forged
     * without the token, and the allowlist bounds who may preflight it. Keep the admin port internal-only.
     */
    public AdminHttpServer withAllowedOrigins(String... origins) {
        this.allowedOrigins = java.util.Set.of(origins);
        return this;
    }

    /**
     * As {@link #withAllowedOrigins(String...)}, from a collection — which is what a parsed
     * {@code vellum.allowed-origins} is, and the form {@link RepositoryHttpServer} has always had.
     *
     * <p>{@code Set.copyOf} rather than {@code Set.of}: the varargs form above rejects duplicates, and a
     * configured list may repeat an origin the way any comma-separated list may repeat an entry. That is the
     * same trap `vellum.operators` and the password denylist were built on, and routing a parsed list through
     * the varargs form would have made a repeated origin fail the boot with {@code duplicate element}, naming
     * no key. Deduplicating is right here for the reason it was right there: a repeated origin has one reading.
     */
    public AdminHttpServer withAllowedOrigins(java.util.Collection<String> origins) {
        this.allowedOrigins = java.util.Set.copyOf(origins);
        return this;
    }

    /**
     * A <b>handler-only</b> server: it routes via {@link #handle(ServerExchange)} but binds no JDK socket — for
     * hosting on another HTTP provider (embedded Jetty). {@link #start()} / {@link #port()} throw on it.
     */
    public static AdminHttpServer handler(AdminControlApi api, SessionManager sessions) {
        return new AdminHttpServer(api, sessions);
    }

    private AdminHttpServer(AdminControlApi api, SessionManager sessions) {
        this.api = api;
        this.sessions = sessions;
        this.http = null; // no JDK socket — handle(ServerExchange) is driven by an external provider
        this.pool = null;
    }

    public AdminHttpServer start() {
        if (http == null) {
            throw new IllegalStateException("handler-only server has no JDK socket; host handle() on another provider");
        }
        http.start();
        return this;
    }

    public void stop() {
        if (http != null) {
            http.stop(0);
        }
        if (pool != null) {
            pool.shutdownNow(); // interrupt any long-lived SSE streams
        }
    }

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
     * The transport-neutral request entry point (production-readiness PROD-13): any HTTP provider — the JDK
     * default or an embedded server such as Jetty — drives the identical admin routing by supplying its own
     * {@link ServerExchange} binding.
     */
    public void handle(ServerExchange exchange) throws IOException {
        try (com.humanfactor.emf.repository.logging.CorrelationContext.Scope scope =
                     com.humanfactor.emf.repository.logging.CorrelationContext.begin(
                             exchange.requestHeader(com.humanfactor.emf.repository.logging.CorrelationContext.HEADER));
             com.humanfactor.emf.repository.tracing.TraceContext.Scope trace =
                     com.humanfactor.emf.repository.tracing.TraceContext.begin(
                             exchange.requestHeader(com.humanfactor.emf.repository.tracing.TraceContext.HEADER))) {
            // Echo the id this request is logged under, exactly as the repository port does and in the same
            // place — at the edge, so a refusal carries it too. Both ports have always opened this scope and
            // logged under it; only one of them told the caller, and an operator debugging an admin call is
            // the reader least able to shrug that off, since the admin port is the one they drive by hand.
            exchange.setResponseHeader(com.humanfactor.emf.repository.logging.CorrelationContext.HEADER,
                    com.humanfactor.emf.repository.logging.CorrelationContext.correlationId());
            dispatch0(exchange);
        }
    }

    private void dispatch0(ServerExchange exchange) throws IOException {
        applyCors(exchange);
        try {
            String method = exchange.method();
            if (method.equals("OPTIONS")) { // CORS preflight — headers already applied
                exchange.beginResponse(204, 0).close(); // 204, no body
                return;
            }
            String[] p = exchange.path().replaceAll("^/|/$", "").split("/");
            Object result = route(exchange, method, p);
            if (result != HANDLED) {
                respond(exchange, 200, result);
            }
        } catch (RuntimeException e) {
            respond(exchange, statusFor(e), Json.obj("error", String.valueOf(e.getMessage())));
        } finally {
            exchange.close();
        }
    }

    /** Emits allowlisted CORS response headers so a cross-node console (the node picker) can call this node. */
    private void applyCors(ServerExchange ex) {
        if (allowedOrigins.isEmpty()) {
            return; // same-origin only (the secure default)
        }
        String origin = ex.requestHeader("Origin");
        if (origin != null && allowedOrigins.contains(origin)) {
            ex.setResponseHeader("Access-Control-Allow-Origin", origin);
            ex.setResponseHeader("Vary", "Origin");
            ex.setResponseHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
            ex.setResponseHeader("Access-Control-Allow-Headers", "X-Session-Id, Content-Type, X-Correlation-Id, traceparent");
            // The correlation id is now echoed on every response (see handle), and a header a browser cannot
            // read is one it was not sent: the cross-node console this allowlist exists for would get the id
            // and no permission to use it. This is the admin port's first expose list, and it names only what
            // this port actually sends — the repository port's advertises six because it sends six.
            ex.setResponseHeader("Access-Control-Expose-Headers", "X-Correlation-Id");
            ex.setResponseHeader("Access-Control-Max-Age", "600");
        }
    }

    private Object route(ServerExchange ex, String method, String[] p) throws IOException {
        // The operator console (a self-contained static page). Unauthenticated to serve — every action it
        // performs authenticates via /login and is checked by the API's operator gate.
        if (method.equals("GET") && (p.length == 0 || p[0].isEmpty() || p[0].equals("ui"))) {
            respondHtml(ex, adminUi());
            return HANDLED;
        }
        if (method.equals("POST") && p.length == 1 && p[0].equals("login")) {
            return login(body(ex));
        }
        if (p.length >= 2 && p[0].equals("admin")) {
            SessionId sid = requireSession(ex);
            if (method.equals("GET") && p.length == 2 && p[1].equals("events")) {
                streamEvents(ex, sid); // real-time push (SSE)
                return HANDLED;
            }
            switch (p[1]) {
                case "node":
                    if (method.equals("GET") && p.length == 2) {
                        return renderReadiness(api.nodeReadiness(sid));
                    }
                    if (method.equals("POST") && p.length == 3 && p[2].equals("tls-reload")) {
                        api.reloadTls(requireSession(ex));
                        return Json.obj("reloaded", true);
                    }
                    if (method.equals("POST") && p.length == 3 && p[2].equals("drain")) {
                        api.drainNode(sid);
                        return Json.obj("ok", true, "action", "node-drain");
                    }
                    break;
                case "jobs":
                    if (method.equals("GET") && p.length == 2) {
                        return renderJobs(api.listJobs(sid));
                    }
                    if (method.equals("POST") && p.length == 4 && p[3].equals("cancel")) {
                        api.cancelJob(sid, p[2]);
                        return Json.obj("ok", true, "action", "job-cancel", "job", p[2]);
                    }
                    break;
                case "maintenance":
                    if (method.equals("GET") && p.length == 2) {
                        List<Object> closed = new ArrayList<>();
                        for (ProjectMaintenance m : api.maintenance(sid)) {
                            closed.add(Json.obj("project", m.projectId(), "reason", m.reason(), "enteredBy", m.enteredBy(),
                                    "enteredAt", m.enteredAt()));
                        }
                        return Json.obj("projects", closed);
                    }
                    if (method.equals("POST") && p.length == 4 && p[3].equals("enter")) {
                        Object reason = body(ex).get("reason");
                        return Json.obj("ok", true, "action", "maintenance-enter", "project", p[2],
                                "changed", api.enterMaintenance(sid, p[2], reason == null ? "" : String.valueOf(reason)));
                    }
                    if (method.equals("POST") && p.length == 4 && p[3].equals("exit")) {
                        return Json.obj("ok", true, "action", "maintenance-exit", "project", p[2],
                                "changed", api.exitMaintenance(sid, p[2]));
                    }
                    break;
                case "migrations":
                    if (method.equals("GET") && p.length == 2) {
                        List<Object> known = new ArrayList<>();
                        for (MigrationInfo m : api.migrations(sid)) {
                            known.add(Json.obj("name", m.name(), "source", m.sourceMetamodel(), "target", m.targetMetamodel()));
                        }
                        return Json.obj("migrations", known);
                    }
                    if (method.equals("POST") && p.length == 4 && p[3].equals("preview")) {
                        return renderPreviews(api.previewUpgrade(sid, p[2], projectsField(body(ex))));
                    }
                    if (method.equals("POST") && p.length == 4 && p[3].equals("upgrade")) {
                        Map<String, Object> body = body(ex);
                        Job job = api.startUpgrade(sid, p[2], projectsField(body), boolField(body, "backup"));
                        return Json.obj("ok", true, "action", "upgrade-start", "job", job.id(), "projects", (long) job.total());
                    }
                    break;
                case "tenants":
                    if (p.length == 3 && method.equals("GET")) {
                        TenantStatus status = api.tenantStatus(sid, p[2]);
                        return Json.obj("tenant", p[2], "status", status == null ? null : status.name());
                    }
                    if (p.length == 4 && method.equals("POST")) {
                        return tenantCommand(ex, sid, p[2], p[3]);
                    }
                    break;
                case "snapshots":
                    if (p.length == 3 && method.equals("GET")) {
                        SnapshotInterval si = api.snapshotInterval(sid, p[2]);
                        return Json.obj("project", si.project(), "effective", (long) si.effective(),
                                "override", si.override() == null ? null : (long) (int) si.override(),
                                "default", (long) si.defaultInterval());
                    }
                    if (p.length == 3 && method.equals("POST")) {
                        api.setSnapshotInterval(sid, p[2], intField(body(ex), "interval"));
                        return Json.obj("ok", true, "action", "snapshot-set", "project", p[2]);
                    }
                    if (p.length == 4 && p[3].equals("clear") && method.equals("POST")) {
                        api.clearSnapshotInterval(sid, p[2]);
                        return Json.obj("ok", true, "action", "snapshot-clear", "project", p[2]);
                    }
                    break;
                case "quotas":
                    if (method.equals("GET") && p.length == 2) {
                        return Json.obj("quotas", List.copyOf(api.quotaNames(sid)));
                    }
                    if (method.equals("GET") && p.length == 4) {
                        return renderUsage(p[2], p[3], api.quotaUsage(sid, p[2], p[3]));
                    }
                    if (method.equals("POST") && p.length == 5 && p[4].equals("reconcile")) {
                        var released = api.reconcileQuota(sid, p[2], p[3]);
                        return Json.obj("ok", true, "action", "quota-reconcile", "quota", p[2], "subject", p[3],
                                "released", renderUsage(p[2], p[3], released));
                    }
                    if (method.equals("POST") && p.length == 4 && p[3].equals("budget")) {
                        Map<String, Object> body = body(ex);
                        api.setQuotaBudget(sid, p[2], longField(body, "maxCommits"), longField(body, "maxOperations"));
                        return Json.obj("ok", true, "action", "quota-budget-set", "quota", p[2]);
                    }
                    break;
                case "acl":
                    if (method.equals("GET") && p.length == 3) {
                        return renderAcl(p[2], api.listAcl(sid, p[2]));
                    }
                    if (method.equals("GET") && p.length == 4) {
                        var role = api.aclRoleOf(sid, p[2], p[3]);
                        return Json.obj("project", p[2], "username", p[3],
                                "role", role == null ? null : role.name());
                    }
                    if (method.equals("POST") && p.length == 5 && p[4].equals("grant")) {
                        api.grantRole(sid, p[2], p[3], parseRole(body(ex)));
                        return Json.obj("ok", true, "action", "acl-grant", "project", p[2], "username", p[3]);
                    }
                    if (method.equals("POST") && p.length == 5 && p[4].equals("revoke")) {
                        api.revokeRole(sid, p[2], p[3]);
                        return Json.obj("ok", true, "action", "acl-revoke", "project", p[2], "username", p[3]);
                    }
                    break;
                case "users":
                    // Local-provider user lifecycle (ADR 0003 Phase 2). Operator-gated by the API, except the
                    // self-service password change, which authenticates the caller and acts on their own account.
                    if (method.equals("GET") && p.length == 2) {
                        return renderUsers(api.listLocalUsers(sid));
                    }
                    if (method.equals("POST") && p.length == 2) {
                        Map<String, Object> body = body(ex);
                        String username = stringField(body, "username");
                        api.createLocalUser(sid, username, stringField(body, "password"));
                        return Json.obj("ok", true, "action", "user-create", "username", username);
                    }
                    if (method.equals("POST") && p.length == 3 && p[2].equals("self-password")) {
                        Map<String, Object> body = body(ex);
                        api.changeOwnPassword(sid, stringField(body, "oldPassword"), stringField(body, "newPassword"));
                        return Json.obj("ok", true, "action", "user-change-password");
                    }
                    if (method.equals("POST") && p.length == 4 && p[3].equals("delete")) {
                        api.deleteLocalUser(sid, p[2]);
                        return Json.obj("ok", true, "action", "user-delete", "username", p[2]);
                    }
                    if (method.equals("POST") && p.length == 4 && p[3].equals("password")) {
                        api.resetLocalUserPassword(sid, p[2], stringField(body(ex), "password"));
                        return Json.obj("ok", true, "action", "user-reset-password", "username", p[2]);
                    }
                    if (method.equals("POST") && p.length == 4 && p[3].equals("enabled")) {
                        api.setLocalUserEnabled(sid, p[2], boolField(body(ex), "enabled"));
                        return Json.obj("ok", true, "action", "user-set-enabled", "username", p[2]);
                    }
                    break;
                case "config":
                    if (method.equals("GET") && p.length == 2) {
                        return renderConfig(api.configEntries(sid));
                    }
                    if (method.equals("POST") && p.length == 3) {
                        api.setConfig(sid, p[2], stringField(body(ex), "value"));
                        return Json.obj("ok", true, "action", "config-set", "key", p[2]);
                    }
                    if (method.equals("POST") && p.length == 4 && p[3].equals("reset")) {
                        api.resetConfig(sid, p[2]);
                        return Json.obj("ok", true, "action", "config-reset", "key", p[2]);
                    }
                    break;
                case "projects":
                    if (method.equals("GET") && p.length == 2) {
                        int limit = parseLimit(queryParam(ex, "limit"), 100);
                        return renderProjects(api.listProjects(sid, queryParam(ex, "after"), limit));
                    }
                    break;
                case "audit":
                    if (method.equals("GET") && p.length == 2) {
                        int limit = parseLimit(queryParam(ex, "limit"), 100);
                        return renderAudit(api.recentAudit(sid, limit));
                    }
                    break;
                case "backup":
                    if (method.equals("GET") && p.length == 2) {
                        return streamBackup(ex, sid);
                    }
                    if (method.equals("POST") && p.length == 3 && p[2].equals("verify")) {
                        return renderReport(api.verifyBackup(sid, ex.requestBody()));
                    }
                    if (method.equals("POST") && p.length == 3 && p[2].equals("restore")) {
                        var restored = api.restoreStore(sid, ex.requestBody(), queryParam(ex, "confirm"));
                        return Json.obj("ok", true, "action", "store-restore",
                                "shreddedTenants", restored.shreddedTenants(),
                                "aclCarried", restored.archiveCarriedAcl(),
                                "aclGrantsRestored", (long) restored.aclGrantsRestored(),
                                "notes", restored.notes());
                    }
                    break;
                default:
                    break;
            }
        }
        throw new IllegalArgumentException("no route: " + method + " /" + String.join("/", p));
    }

    private Object tenantCommand(ServerExchange ex, SessionId sid, String tenant, String command)
            throws IOException {
        switch (command) {
            case "suspend" -> api.suspendTenant(sid, tenant);
            case "resume" -> api.resumeTenant(sid, tenant);
            case "delete" -> api.deleteTenant(sid, tenant, String.valueOf(body(ex).get("confirm")));
            case "hold" -> api.placeLegalHold(sid, tenant);
            case "release" -> api.releaseLegalHold(sid, tenant);
            default -> throw new IllegalArgumentException("no such tenant command: " + command);
        }
        return Json.obj("ok", true, "action", "tenant-" + command, "tenant", tenant);
    }

    /**
     * Streams {@link AdminEvent}s to a console as Server-Sent Events (design note admin-operator-ui, real-time
     * push). Operator-gated. The connection is held open on a pooled worker; each published event is written as
     * one {@code data:} frame, with a periodic heartbeat comment so idle streams and proxies stay alive. On
     * client disconnect (a failed write) or server stop (thread interrupt) the subscription is dropped.
     */
    private void streamEvents(ServerExchange ex, SessionId sid) throws IOException {
        api.authorizeOperator(sid); // operator role required — this runs no command, so gate it here
        AdminEventBus bus = events;
        if (bus == null) {
            throw new AdminNotConfiguredException("events");
        }
        ex.setResponseHeader("Content-Type", "text/event-stream; charset=utf-8");
        ex.setResponseHeader("Cache-Control", "no-cache");
        ex.setResponseHeader("Connection", "keep-alive");

        BlockingQueue<AdminEvent> queue = new LinkedBlockingQueue<>();
        AdminEventBus.Subscription sub = bus.subscribe(queue::offer);
        try (OutputStream os = ex.beginResponse(200, ServerExchange.CHUNKED)) {
            os.write(": connected\n\n".getBytes(StandardCharsets.UTF_8));
            os.flush();
            while (!Thread.currentThread().isInterrupted()) {
                AdminEvent e = queue.poll(20, TimeUnit.SECONDS);
                if (e == null) {
                    os.write(": ping\n\n".getBytes(StandardCharsets.UTF_8)); // heartbeat keeps the stream alive
                } else {
                    String frame = "data: " + Json.write(
                            Json.obj("kind", e.kind(), "action", e.action(), "target", e.target())) + "\n\n";
                    os.write(frame.getBytes(StandardCharsets.UTF_8));
                }
                os.flush();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); // server stop
        } catch (IOException disconnected) {
            // client closed the stream — normal
        } finally {
            sub.close();
        }
    }

    /**
     * Streams a store archive as an {@code application/octet-stream} download. The archive is produced fully
     * before the response is sent so a wiring/authorization failure maps to a clean JSON status (nothing
     * half-written); it is bounded by the store's size.
     */
    private Object streamBackup(ServerExchange ex, SessionId sid) throws IOException {
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        api.backupStore(sid, buf);
        byte[] archive = buf.toByteArray();
        ex.setResponseHeader("Content-Type", "application/octet-stream");
        ex.setResponseHeader("Content-Disposition", "attachment; filename=\"vellum-backup.vellum\"");
        try (OutputStream os = ex.beginResponse(200, archive.length)) {
            os.write(archive);
        }
        return HANDLED;
    }

    private static Object renderUsage(String quota, String subject,
            com.humanfactor.emf.repository.api.quota.QuotaUsage u) {
        return Json.obj("quota", quota, "subject", subject, "commits", u.commits(), "operations", u.operations());
    }

    private static Object renderProjects(com.humanfactor.emf.repository.api.admin.ProjectListingPage page) {
        List<Object> rows = new ArrayList<>();
        for (com.humanfactor.emf.repository.api.admin.ProjectListing p : page.projects()) {
            List<Object> grants = new ArrayList<>();
            for (AclGrant g : p.grants()) {
                grants.add(Json.obj("username", g.username(), "role", g.role().name()));
            }
            rows.add(Json.obj("project", p.projectId(), "metamodel", p.metamodelId(), "contentType", p.contentType(),
                    "versions", (long) p.versionCount(), "branches", (long) p.branchCount(),
                    "latestVersion", p.latestVersion(), "latestBranch", p.latestBranch(),
                    "latestTime", p.latestTime() == null ? null : p.latestTime().toString(),
                    "latestCommittedBy", p.latestCommittedBy(), "latestAuthor", p.latestAuthor(),
                    "owners", new ArrayList<Object>(p.owners()), "grants", grants));
        }
        return Json.obj("projects", rows, "next", page.next());
    }

    private static Object renderAcl(String project, List<AclGrant> grants) {
        List<Object> rows = new ArrayList<>();
        for (AclGrant g : grants) {
            rows.add(Json.obj("username", g.username(), "role", g.role().name()));
        }
        return Json.obj("project", project, "grants", rows);
    }

    private static Object renderConfig(List<com.humanfactor.emf.repository.config.MutableConfig.Entry> entries) {
        List<Object> rows = new ArrayList<>();
        for (com.humanfactor.emf.repository.config.MutableConfig.Entry e : entries) {
            rows.add(Json.obj("key", e.key(), "value", e.value(), "default", e.defaultValue(),
                    "overridden", e.overridden(), "description", e.description()));
        }
        return Json.obj("entries", rows);
    }

    private static Object renderAudit(List<com.humanfactor.emf.repository.api.admin.AuditEvent> events) {
        List<Object> rows = new ArrayList<>();
        for (com.humanfactor.emf.repository.api.admin.AuditEvent e : events) {
            rows.add(Json.obj("actor", e.actor(), "timestamp", e.timestamp(), "action", e.action(),
                    "target", e.target(), "detail", e.detail(), "traceId", e.traceId()));
        }
        return Json.obj("events", rows);
    }

    /** Parses a positive {@code limit} query param, clamped to a sane maximum; falls back to {@code fallback}. */
    private static int parseLimit(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Math.max(1, Math.min(1000, Integer.parseInt(raw.trim())));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("limit must be a positive integer: " + raw);
        }
    }

    /** Reads the required {@code role} field from a grant body, mapping a bad/absent value to 400. */
    private static com.humanfactor.emf.repository.security.Role parseRole(Map<String, Object> body) {
        Object v = body.get("role");
        if (!(v instanceof String s) || s.isBlank()) {
            throw new IllegalArgumentException("missing 'role' (READER|WRITER|ADMIN)");
        }
        try {
            return com.humanfactor.emf.repository.security.Role.valueOf(s.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException bad) {
            throw new IllegalArgumentException("unknown role '" + s + "' (expected READER|WRITER|ADMIN)");
        }
    }

    private static Object renderReport(com.humanfactor.emf.repository.api.backup.IntegrityReport report) {
        List<Object> problems = new ArrayList<>();
        report.problems().forEach(pr -> problems.add(Json.obj("project", pr.projectId(), "detail", pr.detail())));
        return Json.obj("ok", report.ok(), "problems", problems, "notes", report.notes());
    }

    /** Reads a query-string parameter (the archive is the request body, so restore's confirm rides the URL). */
    private static String queryParam(ServerExchange ex, String key) {
        String query = ex.rawQuery();
        if (query == null) {
            return null;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq < 0 ? pair : pair.substring(0, eq);
            if (k.equals(key)) {
                return eq < 0 ? "" : java.net.URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private Object login(Map<String, Object> body) {
        // A missing field is a malformed request (400), not a server fault — the same fix as the repository
        // port's login, found by the same probe, because both faulted on POST /login {} with no credentials.
        if (body.get("username") == null || body.get("password") == null) {
            throw new IllegalArgumentException("username and password are required");
        }
        Session s = sessions.login(new Credentials((String) body.get("username"), (String) body.get("password")));
        return Json.obj("sessionId", s.id().value(), "username", s.username());
    }

    private static Object renderReadiness(NodeReadiness r) {
        List<Object> checks = new ArrayList<>();
        r.checks().forEach(c -> checks.add(Json.obj("name", c.name(), "healthy", c.healthy(), "detail", c.detail())));
        return Json.obj("ready", r.ready(), "state", r.state().name(), "checks", checks);
    }

    private static Object renderJobs(List<Job> jobs) {
        List<Object> rows = new ArrayList<>();
        for (Job j : jobs) {
            rows.add(Json.obj("id", j.id(), "type", j.type(), "target", j.target(), "status", j.status().name(),
                    "total", (long) j.total(), "completed", (long) j.completed(),
                    "cancelRequested", j.cancelRequested(), "detail", j.detail()));
        }
        return Json.obj("jobs", rows);
    }

    /** The projects a body names, or null when it leaves them out, which means every one that needs the upgrade. */
    private static List<String> projectsField(Map<String, Object> body) {
        Object v = body.get("projects");
        if (v == null) {
            return null;
        }
        if (!(v instanceof List<?> named) || named.isEmpty() || !named.stream().allMatch(String.class::isInstance)) {
            throw new IllegalArgumentException("'projects' must be a list of project ids; leave it out for all of them");
        }
        return named.stream().map(String.class::cast).toList();
    }

    private static Object renderPreviews(List<UpgradePreview> previews) {
        List<Object> projects = new ArrayList<>();
        for (UpgradePreview preview : previews) {
            List<Object> branches = new ArrayList<>();
            for (UpgradePreview.BranchPreview b : preview.branches()) {
                branches.add(Json.obj("branch", b.branch(), "head", b.head(), "state", b.state().name(),
                        "problem", b.problem(), "elementsBefore", (long) b.elementsBefore(),
                        "elementsAfter", (long) b.elementsAfter(), "valuesGone", counts(b.valuesGone()),
                        "valuesNew", counts(b.valuesNew()), "repeatable", b.repeatable(),
                        "violations", b.violations() == null ? null : List.<Object>copyOf(b.violations())));
            }
            projects.add(Json.obj("project", preview.projectId(), "branches", branches));
        }
        return Json.obj("projects", projects);
    }

    private static Map<String, Object> counts(Map<String, Integer> counts) {
        Map<String, Object> rendered = new java.util.LinkedHashMap<>();
        counts.forEach((feature, n) -> rendered.put(feature, (long) n));
        return rendered;
    }

    /** Maps a domain exception to its HTTP status (mirrors {@code RepositoryHttpServer.statusFor}). */
    private static int statusFor(RuntimeException e) {
        if (e instanceof AuthenticationException) {
            return 401;
        }
        if (e instanceof AccessDeniedException) {
            return 403;
        }
        if (e instanceof AdminNotConfiguredException) {
            return 501; // a command against a subsystem this deployment did not wire
        }
        if (e instanceof com.humanfactor.emf.repository.config.ConfigException) {
            return 400; // unknown key, a boot-only (non-mutable) key, or a malformed value
        }
        if (e instanceof IllegalArgumentException) {
            return 400; // bad confirmation, no such tenant, unknown route
        }
        if (e instanceof IllegalStateException) {
            return 409; // legal hold, already-provisioned, deleted-cannot-resume
        }
        return 500;
    }

    // ---- helpers (mirroring RepositoryHttpServer) ------------------------------

    private SessionId requireSession(ServerExchange ex) {
        String value = ex.requestHeader(SESSION_HEADER);
        if (value == null || value.isEmpty()) {
            throw new AuthenticationException("missing " + SESSION_HEADER);
        }
        return new SessionId(value);
    }

    /** Reads a required integer field from a JSON body, or 400s if it is missing / not a number. */
    private static int intField(Map<String, Object> body, String key) {
        Object v = body.get(key);
        if (!(v instanceof Number n)) {
            throw new IllegalArgumentException("missing or non-numeric '" + key + "'");
        }
        return n.intValue();
    }

    private static long longField(Map<String, Object> body, String key) {
        Object v = body.get(key);
        if (!(v instanceof Number n)) {
            throw new IllegalArgumentException("missing or non-numeric '" + key + "'");
        }
        return n.longValue();
    }

    private static String stringField(Map<String, Object> body, String key) {
        Object v = body.get(key);
        if (v == null) {
            throw new IllegalArgumentException("missing '" + key + "'");
        }
        return String.valueOf(v);
    }

    private static boolean boolField(Map<String, Object> body, String key) {
        Object v = body.get(key);
        if (!(v instanceof Boolean b)) {
            throw new IllegalArgumentException("missing or non-boolean '" + key + "'");
        }
        return b;
    }

    private static Object renderUsers(List<UserAccount> users) {
        List<Object> arr = new ArrayList<>();
        for (UserAccount u : users) {
            arr.add(Json.obj("username", u.username(), "enabled", u.enabled()));
        }
        return Json.obj("users", arr);
    }

    private Map<String, Object> body(ServerExchange ex) throws IOException {
        byte[] bytes = ex.requestBody().readAllBytes();
        if (bytes.length == 0) {
            return Map.of();
        }
        return Json.parseObject(new String(bytes, StandardCharsets.UTF_8));
    }

    private void respond(ServerExchange ex, int status, Object body) throws IOException {
        byte[] bytes = Json.write(body).getBytes(StandardCharsets.UTF_8);
        ex.setResponseHeader("Content-Type", "application/json; charset=utf-8");
        try (OutputStream os = ex.beginResponse(status, bytes.length)) {
            os.write(bytes);
        }
    }

    private void respondHtml(ServerExchange ex, String html) throws IOException {
        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        ex.setResponseHeader("Content-Type", "text/html; charset=utf-8");
        // The console is self-contained (inline CSS/JS); a strict CSP keeps it that way and blocks injection.
        // connect-src allows same-origin plus any https node endpoint (the multi-node picker targets other
        // nodes' admin ports by URL); everything else is locked down.
        ex.setResponseHeader("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; "
                + "script-src 'unsafe-inline'; connect-src 'self' https:; base-uri 'none'; form-action 'none'");
        try (OutputStream os = ex.beginResponse(200, bytes.length)) {
            os.write(bytes);
        }
    }

    /** Loads and caches the self-contained operator-console page from the classpath. */
    private String adminUi() throws IOException {
        String cached = adminUi;
        if (cached != null) {
            return cached;
        }
        try (InputStream in = AdminHttpServer.class.getResourceAsStream("/admin-ui.html")) {
            if (in == null) {
                throw new IOException("admin-ui.html not found on the classpath");
            }
            cached = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            adminUi = cached;
            return cached;
        }
    }
}
