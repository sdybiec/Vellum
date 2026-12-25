package com.humanfactor.emf.repository.transport.http.client;

import com.humanfactor.emf.repository.transport.Json;
import com.humanfactor.emf.repository.transport.TransportException;
import com.humanfactor.emf.repository.api.admin.AdminNotConfiguredException;
import com.humanfactor.emf.repository.api.admin.Job;
import com.humanfactor.emf.repository.api.admin.JobStatus;
import com.humanfactor.emf.repository.api.admin.MigrationInfo;
import com.humanfactor.emf.repository.api.admin.ProjectMaintenance;
import com.humanfactor.emf.repository.api.admin.TenantStatus;
import com.humanfactor.emf.repository.api.admin.UpgradePreview;
import com.humanfactor.emf.repository.security.AccessDeniedException;
import com.humanfactor.emf.repository.security.AuthenticationException;
import com.humanfactor.emf.repository.api.admin.NodeState;
import com.humanfactor.emf.repository.api.admin.NodeReadiness;
import com.humanfactor.emf.repository.api.admin.ProbeResult;
import com.humanfactor.emf.repository.transport.TransportHeaders;

import javax.net.ssl.SSLContext;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The remote operator-console client: drives an {@link com.humanfactor.emf.repository.transport.http.server.AdminHttpServer AdminHttpServer} over JSON/HTTP(S) and returns the same
 * domain types the in-process {@link com.humanfactor.emf.repository.admin.AdminControlApi} does, so a UI, TUI,
 * or script works against one API whether local or remote. Authenticate once via {@link #login}; the operator
 * session token rides on every request, alongside the correlation/trace headers.
 *
 * <p>Server-side failures map back to their original types — {@link AuthenticationException} (401),
 * {@link AccessDeniedException} (403), {@link AdminNotConfiguredException} (501),
 * {@link IllegalStateException} (409, e.g. legal hold), {@link IllegalArgumentException} (400) — so a remote
 * admin call fails exactly as the equivalent in-process call would.
 */
public final class AdminHttpClient {

    private static final String SESSION_HEADER = TransportHeaders.SESSION;
    private static final String NOT_CONFIGURED_PREFIX = "admin control not configured with ";

    private final URI base;
    private final HttpClient http;
    private volatile String sessionId;

    public AdminHttpClient(URI baseUri, HttpClient http) {
        this.base = baseUri;
        this.http = http;
    }

    /** Builds a client with an HTTPS trust configuration (the production path — the admin port is TLS). */
    public static AdminHttpClient https(URI baseUri, SSLContext tls) {
        return new AdminHttpClient(baseUri, HttpClient.newBuilder().sslContext(tls).build());
    }

    public String sessionId() {
        return sessionId;
    }

    /** Reuses an existing operator session token. */
    public AdminHttpClient useSession(String sessionId) {
        this.sessionId = sessionId;
        return this;
    }

    // ---- calls -----------------------------------------------------------------

    public String login(String username, String password) {
        Map<String, Object> resp = post("/login", Json.obj("username", username, "password", password));
        this.sessionId = (String) resp.get("sessionId");
        return sessionId;
    }

    /** The node's readiness snapshot. */
    public NodeReadiness nodeReadiness() {
        return decodeReadiness(get("/admin/node"));
    }

    /** Begins draining this node. */
    public void drainNode() {
        post("/admin/node/drain", Map.of());
    }

    /** Rotates this node's TLS certificates from disk, hot-swapping every port's connector (PROD-12). */
    public void reloadTls() {
        post("/admin/node/tls-reload", Map.of());
    }

    /** All jobs, upgrades among them (a display view — owner and lease are not carried over the wire). */
    public List<Job> listJobs() {
        Map<String, Object> resp = get("/admin/jobs");
        List<Job> jobs = new ArrayList<>();
        for (Object o : asList(resp.get("jobs"))) {
            Map<?, ?> j = (Map<?, ?>) o;
            jobs.add(new Job((String) j.get("id"), (String) j.get("type"), (String) j.get("target"),
                    JobStatus.valueOf((String) j.get("status")), intOf(j.get("total")), intOf(j.get("completed")),
                    Boolean.TRUE.equals(j.get("cancelRequested")),
                    j.get("detail") == null ? "" : (String) j.get("detail"), null, 0L));
        }
        return jobs;
    }

    /** Requests cancellation of a running campaign. */
    public void cancelJob(String jobId) {
        post("/admin/jobs/" + seg(jobId) + "/cancel", Map.of());
    }

    /** The projects closed to changes, and who closed each and why. */
    public List<ProjectMaintenance> maintenance() {
        List<ProjectMaintenance> closed = new ArrayList<>();
        for (Object o : asList(get("/admin/maintenance").get("projects"))) {
            Map<?, ?> m = (Map<?, ?>) o;
            closed.add(new ProjectMaintenance((String) m.get("project"), (String) m.get("reason"),
                    (String) m.get("enteredBy"), longOf(m.get("enteredAt"))));
        }
        return closed;
    }

    /**
     * Closes a project to changes, on every node, until {@link #exitMaintenance}; its users go on reading it, and are told
     * {@code reason} when a commit is refused. Returns whether this call closed it, and false when it was closed already.
     */
    public boolean enterMaintenance(String project, String reason) {
        return Boolean.TRUE.equals(post("/admin/maintenance/" + seg(project) + "/enter",
                Json.obj("reason", reason == null ? "" : reason)).get("changed"));
    }

    /** Opens a project to changes again; returns whether it was closed. */
    public boolean exitMaintenance(String project) {
        return Boolean.TRUE.equals(post("/admin/maintenance/" + seg(project) + "/exit", Map.of()).get("changed"));
    }

    /** The model upgrades the server can run. */
    public List<MigrationInfo> migrations() {
        List<MigrationInfo> known = new ArrayList<>();
        for (Object o : asList(get("/admin/migrations").get("migrations"))) {
            Map<?, ?> m = (Map<?, ?>) o;
            known.add(new MigrationInfo((String) m.get("name"), (String) m.get("source"), (String) m.get("target")));
        }
        return known;
    }

    /**
     * What an upgrade would do to {@code projects}, every branch of them, without writing anything. Null means every project
     * under the metamodel it upgrades from. The server runs the upgrade to answer, so allow it the time.
     */
    public List<UpgradePreview> previewUpgrade(String migration, List<String> projects) {
        List<UpgradePreview> previews = new ArrayList<>();
        Map<String, Object> resp = post("/admin/migrations/" + seg(migration) + "/preview",
                projects == null ? Map.of() : Json.obj("projects", List.copyOf(projects)));
        for (Object o : asList(resp.get("projects"))) {
            Map<?, ?> p = (Map<?, ?>) o;
            List<UpgradePreview.BranchPreview> branches = new ArrayList<>();
            for (Object each : asList(p.get("branches"))) {
                Map<?, ?> b = (Map<?, ?>) each;
                branches.add(new UpgradePreview.BranchPreview((String) b.get("branch"), (String) b.get("head"),
                        UpgradePreview.State.valueOf((String) b.get("state")), (String) b.get("problem"),
                        intOf(b.get("elementsBefore")), intOf(b.get("elementsAfter")), counts(b.get("valuesGone")),
                        counts(b.get("valuesNew")), Boolean.TRUE.equals(b.get("repeatable")),
                        b.get("violations") == null ? null : strings(b.get("violations"))));
            }
            previews.add(new UpgradePreview((String) p.get("project"), branches));
        }
        return previews;
    }

    /**
     * Starts an upgrade in the background and returns its job's id; {@link #listJobs} says how it is doing. The projects are
     * closed to changes while it runs.
     *
     * @param projects those to upgrade; null means every project under the metamodel the migration upgrades from
     * @param backup   whether the server backs the whole store up first, into its {@code vellum.backup.dir}, and checks it
     */
    public String startUpgrade(String migration, List<String> projects, boolean backup) {
        return (String) post("/admin/migrations/" + seg(migration) + "/upgrade", projects == null
                ? Json.obj("backup", backup)
                : Json.obj("backup", backup, "projects", List.copyOf(projects))).get("job");
    }

    private static Map<String, Integer> counts(Object value) {
        Map<String, Integer> counts = new java.util.TreeMap<>();
        ((Map<?, ?>) value).forEach((feature, n) -> counts.put((String) feature, intOf(n)));
        return counts;
    }

    /** A tenant's lifecycle status, or {@code null} if the tenant is unknown. */
    public TenantStatus tenantStatus(String tenant) {
        Map<String, Object> resp = get("/admin/tenants/" + seg(tenant));
        String status = (String) resp.get("status");
        return status == null ? null : TenantStatus.valueOf(status);
    }

    public void suspendTenant(String tenant) {
        post("/admin/tenants/" + seg(tenant) + "/suspend", Map.of());
    }

    public void resumeTenant(String tenant) {
        post("/admin/tenants/" + seg(tenant) + "/resume", Map.of());
    }

    /** Crypto-shred deletes a tenant; {@code confirmation} must equal the tenant id (refused under legal hold). */
    public void deleteTenant(String tenant, String confirmation) {
        post("/admin/tenants/" + seg(tenant) + "/delete", Json.obj("confirm", confirmation));
    }

    public void placeLegalHold(String tenant) {
        post("/admin/tenants/" + seg(tenant) + "/hold", Map.of());
    }

    public void releaseLegalHold(String tenant) {
        post("/admin/tenants/" + seg(tenant) + "/release", Map.of());
    }

    /** A project's snapshot interval — effective value, override (or null), and the default. */
    public com.humanfactor.emf.repository.api.admin.SnapshotInterval snapshotInterval(String project) {
        Map<String, Object> r = get("/admin/snapshots/" + seg(project));
        Object override = r.get("override");
        return new com.humanfactor.emf.repository.api.admin.SnapshotInterval(
                (String) r.get("project"), intOf(r.get("effective")),
                override == null ? null : intOf(override), intOf(r.get("default")));
    }

    /** Overrides a project's snapshot interval (future commits only; {@code interval >= 1}). */
    public void setSnapshotInterval(String project, int interval) {
        post("/admin/snapshots/" + seg(project), Json.obj("interval", (long) interval));
    }

    /** Clears a project's snapshot-interval override, reverting it to the default. */
    public void clearSnapshotInterval(String project) {
        post("/admin/snapshots/" + seg(project) + "/clear", Map.of());
    }

    // ---- local-provider user administration (ADR 0003 Phase 2) -----------------

    /** Lists local-store users (username + enabled), name-sorted; operator-gated server-side. */
    public List<com.humanfactor.emf.repository.api.admin.UserAccount> listUsers() {
        List<com.humanfactor.emf.repository.api.admin.UserAccount> out = new ArrayList<>();
        for (Object o : asList(get("/admin/users").get("users"))) {
            Map<String, Object> u = castMap((Map<?, ?>) o);
            out.add(new com.humanfactor.emf.repository.api.admin.UserAccount(
                    (String) u.get("username"), Boolean.TRUE.equals(u.get("enabled"))));
        }
        return List.copyOf(out);
    }

    /** Creates a local user with an initial password. */
    public void createUser(String username, String password) {
        post("/admin/users", Json.obj("username", username, "password", password));
    }

    /** Administratively resets a local user's password (revokes their sessions server-side). */
    public void resetUserPassword(String username, String newPassword) {
        post("/admin/users/" + seg(username) + "/password", Json.obj("password", newPassword));
    }

    /** Enables or disables a local user (disabling revokes their sessions server-side). */
    public void setUserEnabled(String username, boolean enabled) {
        post("/admin/users/" + seg(username) + "/enabled", Json.obj("enabled", enabled));
    }

    /** Deletes a local user (revokes their sessions server-side). */
    public void deleteUser(String username) {
        post("/admin/users/" + seg(username) + "/delete", Map.of());
    }

    /** Self-service: changes the authenticated caller's own password (logs them out everywhere on success). */
    public void changeOwnPassword(String oldPassword, String newPassword) {
        post("/admin/users/self-password", Json.obj("oldPassword", oldPassword, "newPassword", newPassword));
    }

    /** The names of the commit quotas this node exposes for inspection and reconcile, sorted. */
    public List<String> quotaNames() {
        List<String> names = new ArrayList<>();
        for (Object o : asList(get("/admin/quotas").get("quotas"))) {
            names.add((String) o);
        }
        return List.copyOf(names);
    }

    /** A subject's confirmed usage under a named quota. */
    public com.humanfactor.emf.repository.api.quota.QuotaUsage quotaUsage(String quota, String subject) {
        return decodeUsage(get("/admin/quotas/" + seg(quota) + "/" + seg(subject)));
    }

    /**
     * Reclaims a stale reservation leaked into a named quota (crash recovery, spec §13.2) and returns the
     * capacity reclaimed. Only run once the subject has no commit in flight — any reservation still held is
     * then stale from a node that died mid-commit.
     */
    public com.humanfactor.emf.repository.api.quota.QuotaUsage reconcileQuota(String quota, String subject) {
        Map<String, Object> r = post("/admin/quotas/" + seg(quota) + "/" + seg(subject) + "/reconcile", Map.of());
        Object released = r.get("released");
        return decodeUsage(released instanceof Map<?, ?> m ? castMap(m) : r);
    }

    /**
     * Retunes a registered quota's budget live — the commit / operation caps for a whole dimension (identity,
     * tenant, project, branch, role). {@code -1} leaves a dimension uncapped. On a fleet each node holds its
     * own cap, so run this against every node.
     */
    public void setQuotaBudget(String quota, long maxCommits, long maxOperations) {
        post("/admin/quotas/" + seg(quota) + "/budget", Json.obj("maxCommits", maxCommits, "maxOperations", maxOperations));
    }

    /** Every ACL grant on a project — {@code (username, role)}, sorted by username. */
    public List<com.humanfactor.emf.repository.api.admin.AclGrant> listAcl(String project) {
        List<com.humanfactor.emf.repository.api.admin.AclGrant> grants = new ArrayList<>();
        for (Object o : asList(get("/admin/acl/" + seg(project)).get("grants"))) {
            Map<?, ?> g = (Map<?, ?>) o;
            grants.add(new com.humanfactor.emf.repository.api.admin.AclGrant(
                    (String) g.get("username"),
                    com.humanfactor.emf.repository.security.Role.valueOf((String) g.get("role"))));
        }
        return grants;
    }

    /** The role a user holds on a project, or {@code null} if none. */
    public com.humanfactor.emf.repository.security.Role aclRoleOf(String project, String username) {
        Object role = get("/admin/acl/" + seg(project) + "/" + seg(username)).get("role");
        return role == null ? null : com.humanfactor.emf.repository.security.Role.valueOf((String) role);
    }

    /** Grants a user a role on a project (replacing any existing grant); fleet-wide over a durable ACL. */
    public void grantRole(String project, String username,
            com.humanfactor.emf.repository.security.Role role) {
        post("/admin/acl/" + seg(project) + "/" + seg(username) + "/grant", Json.obj("role", role.name()));
    }

    /** Revokes a user's grant on a project; a no-op if there was none. */
    public void revokeRole(String project, String username) {
        post("/admin/acl/" + seg(project) + "/" + seg(username) + "/revoke", Map.of());
    }

    /**
     * One page of the node's projects in project-id order: {@code after} is the previous page's
     * {@link com.humanfactor.emf.repository.api.admin.ProjectListingPage#next() next} (null for the first page) and
     * {@code limit} the page size, which the server clamps to 1..1000. See
     * {@link com.humanfactor.emf.repository.api.admin.ProjectListing} for each field.
     */
    public com.humanfactor.emf.repository.api.admin.ProjectListingPage listProjects(String after, int limit) {
        String query = "/admin/projects?limit=" + limit
                + (after == null ? "" : "&after=" + java.net.URLEncoder.encode(after, java.nio.charset.StandardCharsets.UTF_8));
        Map<?, ?> page = get(query);
        List<com.humanfactor.emf.repository.api.admin.ProjectListing> rows = new ArrayList<>();
        for (Object o : asList(page.get("projects"))) {
            Map<?, ?> p = (Map<?, ?>) o;
            List<com.humanfactor.emf.repository.api.admin.AclGrant> grants = new ArrayList<>();
            for (Object g : asList(p.get("grants"))) {
                Map<?, ?> grant = (Map<?, ?>) g;
                grants.add(new com.humanfactor.emf.repository.api.admin.AclGrant((String) grant.get("username"),
                        com.humanfactor.emf.repository.security.Role.valueOf((String) grant.get("role"))));
            }
            Object time = p.get("latestTime");
            rows.add(new com.humanfactor.emf.repository.api.admin.ProjectListing(
                    (String) p.get("project"), (String) p.get("metamodel"), (String) p.get("contentType"),
                    (int) longOf(p.get("versions")), (int) longOf(p.get("branches")),
                    (String) p.get("latestVersion"), (String) p.get("latestBranch"),
                    time == null ? null : java.time.Instant.parse((String) time),
                    (String) p.get("latestCommittedBy"), (String) p.get("latestAuthor"), grants));
        }
        return new com.humanfactor.emf.repository.api.admin.ProjectListingPage(rows, (String) page.get("next"));
    }

    /** Every project on the node, following {@link #listProjects(String, int)} page by page. */
    public List<com.humanfactor.emf.repository.api.admin.ProjectListing> listAllProjects() {
        List<com.humanfactor.emf.repository.api.admin.ProjectListing> all = new ArrayList<>();
        String after = null;
        do {
            var page = listProjects(after, 1000);
            all.addAll(page.projects());
            after = page.next();
        } while (after != null);
        return all;
    }

    /** The most recent {@code limit} audit events, newest first — over a durable log, the whole fleet's trail. */
    public List<com.humanfactor.emf.repository.api.admin.AuditEvent> recentAudit(int limit) {
        List<com.humanfactor.emf.repository.api.admin.AuditEvent> events = new ArrayList<>();
        for (Object o : asList(get("/admin/audit?limit=" + limit).get("events"))) {
            Map<?, ?> e = (Map<?, ?>) o;
            events.add(new com.humanfactor.emf.repository.api.admin.AuditEvent(
                    (String) e.get("actor"), longOf(e.get("timestamp")), (String) e.get("action"),
                    (String) e.get("target"), (String) e.get("detail"), (String) e.get("traceId")));
        }
        return events;
    }

    /** The runtime-mutable config keys with their effective values, defaults, and override state (operator only). */
    public List<com.humanfactor.emf.repository.config.MutableConfig.Entry> configEntries() {
        List<com.humanfactor.emf.repository.config.MutableConfig.Entry> entries = new ArrayList<>();
        for (Object o : asList(get("/admin/config").get("entries"))) {
            Map<?, ?> e = (Map<?, ?>) o;
            entries.add(new com.humanfactor.emf.repository.config.MutableConfig.Entry(
                    (String) e.get("key"), (String) e.get("value"), (String) e.get("default"),
                    Boolean.TRUE.equals(e.get("overridden")), (String) e.get("description")));
        }
        return entries;
    }

    /** Retunes a runtime-mutable config key live (operator only, audited server-side). */
    public void setConfig(String key, String value) {
        post("/admin/config/" + seg(key), Json.obj("value", value));
    }

    /** Clears a config override, reverting the key to its boot value. */
    public void resetConfig(String key) {
        post("/admin/config/" + seg(key) + "/reset", Map.of());
    }

    /** Downloads a point-in-time archive of the whole durable store (a full data export). */
    public byte[] backupStore() {
        return sendBytes(HttpRequest.newBuilder(base.resolve("/admin/backup")).GET());
    }

    /** Verifies an archive server-side without mutating any store; returns the integrity report. */
    public com.humanfactor.emf.repository.api.backup.IntegrityReport verifyBackup(byte[] archive) {
        Map<String, Object> r = send(HttpRequest.newBuilder(base.resolve("/admin/backup/verify"))
                .header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofByteArray(archive)));
        List<com.humanfactor.emf.repository.api.backup.IntegrityProblem> problems = new ArrayList<>();
        for (Object o : asList(r.get("problems"))) {
            Map<?, ?> pr = (Map<?, ?>) o;
            problems.add(new com.humanfactor.emf.repository.api.backup.IntegrityProblem(
                    (String) pr.get("project"), (String) pr.get("detail")));
        }
        // "notes" is absent from a server older than it, which reads as none.
        return new com.humanfactor.emf.repository.api.backup.IntegrityReport(List.copyOf(problems), strings(r.get("notes")));
    }

    /**
     * Restores an archive into a fresh store — the break-glass DR path. The server refuses it (409) unless its
     * store is empty; the required {@code "restore"} confirmation is sent for you.
     */
    public void restoreStore(byte[] archive) {
        restoreBackup(archive);
    }

    /**
     * {@link #restoreStore}, returning what the restore did: the crypto-shredded tenants kept deleted, whether the
     * archive carried project ACL grants and how many were restored, and notes — among them, for an archive that
     * carries no grants, that this node's ACLs were left as they were. A server older than the report answers
     * only {@code ok}, which reads as an archive that carried no ACL and restored none, with no notes.
     */
    public com.humanfactor.emf.repository.api.backup.RestoreReport restoreBackup(byte[] archive) {
        Map<String, Object> r = send(HttpRequest.newBuilder(base.resolve("/admin/backup/restore?confirm=restore"))
                .header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofByteArray(archive)));
        Object grants = r.get("aclGrantsRestored");
        return new com.humanfactor.emf.repository.api.backup.RestoreReport(strings(r.get("shreddedTenants")),
                Boolean.TRUE.equals(r.get("aclCarried")),
                grants instanceof Number n ? n.intValue() : 0,
                strings(r.get("notes")));
    }

    /** A JSON array of strings, or empty when the field is absent (a server older than it). */
    private static List<String> strings(Object array) {
        List<String> out = new ArrayList<>();
        for (Object o : asList(array)) {
            out.add(String.valueOf(o));
        }
        return List.copyOf(out);
    }

    // ---- decoding --------------------------------------------------------------

    private static NodeReadiness decodeReadiness(Map<String, Object> resp) {
        List<ProbeResult> checks = new ArrayList<>();
        for (Object o : asList(resp.get("checks"))) {
            Map<?, ?> c = (Map<?, ?>) o;
            checks.add(new ProbeResult((String) c.get("name"),
                    Boolean.TRUE.equals(c.get("healthy")), (String) c.get("detail")));
        }
        return new NodeReadiness(Boolean.TRUE.equals(resp.get("ready")),
                NodeState.valueOf((String) resp.get("state")), List.copyOf(checks));
    }

    private static com.humanfactor.emf.repository.api.quota.QuotaUsage decodeUsage(Map<String, Object> r) {
        return new com.humanfactor.emf.repository.api.quota.QuotaUsage(
                longOf(r.get("commits")), longOf(r.get("operations")));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Map<?, ?> m) {
        return (Map<String, Object>) m;
    }

    private static long longOf(Object value) {
        return value instanceof Number n ? n.longValue() : 0L;
    }

    private static List<?> asList(Object value) {
        return value instanceof List<?> list ? list : List.of();
    }

    private static int intOf(Object value) {
        return value instanceof Number n ? n.intValue() : 0;
    }

    // ---- transport -------------------------------------------------------------

    private Map<String, Object> get(String pathAndQuery) {
        return send(HttpRequest.newBuilder(base.resolve(pathAndQuery)).GET());
    }

    private Map<String, Object> post(String path, Map<String, Object> body) {
        return send(HttpRequest.newBuilder(base.resolve(path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body), StandardCharsets.UTF_8)));
    }

    private Map<String, Object> send(HttpRequest.Builder builder) {
        HttpResponse<String> resp = exchange(builder, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() / 100 != 2) {
            throw errorFrom(resp.statusCode(), safeParse(resp.body()));
        }
        return safeParse(resp.body());
    }

    /** Like {@link #send} but returns the raw response bytes (a backup download); errors still map by status. */
    private byte[] sendBytes(HttpRequest.Builder builder) {
        HttpResponse<byte[]> resp = exchange(builder, HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() / 100 != 2) {
            throw errorFrom(resp.statusCode(), safeParse(new String(resp.body(), StandardCharsets.UTF_8)));
        }
        return resp.body();
    }

    private RuntimeException errorFrom(int status, Map<String, Object> json) {
        return mapError(status, String.valueOf(json.getOrDefault("error", "HTTP " + status)));
    }

    private <T> HttpResponse<T> exchange(HttpRequest.Builder builder, HttpResponse.BodyHandler<T> handler) {
        if (sessionId != null) {
            builder.header(SESSION_HEADER, sessionId);
        }
        builder.header(com.humanfactor.emf.repository.logging.CorrelationContext.HEADER,
                com.humanfactor.emf.repository.logging.CorrelationContext.currentOrNew());
        builder.header(com.humanfactor.emf.repository.tracing.TraceContext.HEADER,
                com.humanfactor.emf.repository.tracing.TraceContext.currentTraceparent());
        try {
            return http.send(builder.build(), handler);
        } catch (HttpTimeoutException e) {
            throw new TransportException("admin request to " + base + " timed out", e);
        } catch (java.io.IOException e) {
            throw new TransportException("admin transport failure calling " + base, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TransportException("interrupted calling " + base, e);
        }
    }

    private static Map<String, Object> safeParse(String body) {
        if (body == null || body.isEmpty()) {
            return Map.of();
        }
        return Json.parseObject(body);
    }

    /** Reconstructs the server-side exception type from the HTTP status (inverse of {@code AdminHttpServer.statusFor}). */
    private static RuntimeException mapError(int status, String message) {
        return switch (status) {
            case 401 -> new AuthenticationException(message);
            case 403 -> new AccessDeniedException(message);
            case 501 -> new AdminNotConfiguredException(
                    message.startsWith(NOT_CONFIGURED_PREFIX) ? message.substring(NOT_CONFIGURED_PREFIX.length()) : message);
            case 409 -> new IllegalStateException(message);
            case 400, 404 -> new IllegalArgumentException(message);
            default -> new TransportException("admin server error " + status + ": " + message);
        };
    }

    private static String seg(String pathSegment) {
        return URLEncoder.encode(pathSegment, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
