package com.humanfactor.emf.repository.transport.http.client;

import com.humanfactor.emf.repository.api.UpdateSpan;
import com.humanfactor.emf.repository.transport.HttpCompression;
import com.humanfactor.emf.repository.transport.Json;
import com.humanfactor.emf.repository.transport.TransportException;
import com.humanfactor.emf.repository.transport.VersionSummary;
import com.humanfactor.emf.repository.transport.WireCodec;
import com.humanfactor.emf.repository.validate.ConformanceDryRun;
import com.humanfactor.emf.repository.validate.ConformanceSchema;
import com.humanfactor.emf.repository.validate.ConformanceSchemaCodec;
import com.humanfactor.emf.repository.validate.Violation;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.client.progress.Cancellation;
import com.humanfactor.emf.repository.client.progress.SafePoint;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.api.BlobRef;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.protocol.CommitToken;
import com.humanfactor.emf.repository.security.AccessDeniedException;
import com.humanfactor.emf.repository.security.LastAdminException;
import com.humanfactor.emf.repository.security.Role;
import com.humanfactor.emf.repository.security.ResidencyViolationException;
import com.humanfactor.emf.repository.security.AuthenticationException;
import com.humanfactor.emf.repository.api.quota.BranchQuotaExceededException;
import com.humanfactor.emf.repository.api.AlreadyExistsException;
import com.humanfactor.emf.repository.api.ModelUpgradedException;
import com.humanfactor.emf.repository.api.ProjectInMaintenanceException;
import com.humanfactor.emf.repository.api.CommitRejectedException;
import com.humanfactor.emf.repository.api.quota.IdentityQuotaExceededException;
import com.humanfactor.emf.repository.api.LockToken;
import com.humanfactor.emf.repository.api.quota.MetamodelTypeQuotaExceededException;
import com.humanfactor.emf.repository.api.quota.OperationTypeQuotaExceededException;
import com.humanfactor.emf.repository.api.quota.ProjectQuotaExceededException;
import com.humanfactor.emf.repository.api.quota.RoleQuotaExceededException;
import com.humanfactor.emf.repository.api.quota.TenantQuotaExceededException;
import com.humanfactor.emf.repository.api.quota.WindowedQuotaExceededException;
import com.humanfactor.emf.repository.api.LockUnavailableException;
import com.humanfactor.emf.repository.api.RepositoryEndpoint;
import com.humanfactor.emf.repository.api.CheckoutResult;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.api.PartitionRead;
import com.humanfactor.emf.repository.api.PartitionCheckout;
import com.humanfactor.emf.repository.api.ValidationException;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;
import com.humanfactor.emf.repository.transport.http.NodeDrainingException;
import com.humanfactor.emf.repository.transport.http.NodeOverloadedException;
import com.humanfactor.emf.repository.transport.http.PayloadTooLargeException;
import com.humanfactor.emf.repository.transport.http.RateLimitedException;
import com.humanfactor.emf.repository.transport.TransportHeaders;

import javax.net.ssl.SSLContext;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The remote repository client (spec §3.2): drives a {@link com.humanfactor.emf.repository.transport.http.server.RepositoryHttpServer RepositoryHttpServer} over
 * JSON/HTTP(S), returning domain objects so callers work in terms of the same types they
 * would use in-process. It authenticates once via {@link #login} and carries the resulting
 * session token on every request.
 *
 * <p>Server-side failures are mapped back to their original exception types
 * ({@link AuthenticationException}, {@link AccessDeniedException},
 * {@link CommitRejectedException}, {@link ValidationException}, …), so a remote commit that is
 * rejected for a stale base throws exactly what an in-process commit would — the property that
 * lets client logic (e.g. the sync/update loop) be transport-agnostic.
 */
public final class RepositoryHttpClient implements RepositoryEndpoint {

    private static final String SESSION_HEADER = TransportHeaders.SESSION;
    private static final String IDEMPOTENCY_HEADER = "X-Idempotency-Key";
    /**
     * The metamodel id this client declares it was generated from (§14.1's vintage check), sent only when a
     * caller declares one. A header rather than a body field so the streaming path carries it identically, and
     * so a server that does not know it ignores it instead of failing to parse the commit.
     */
    private static final String DECLARED_METAMODEL_HEADER = "X-Declared-Metamodel";
    private static final String QUOTA_SCOPE_HEADER = "X-Quota-Scope";
    /** Which domain outcome a 409 carries; absent from a server that predates it. */
    private static final String CONFLICT_KIND_HEADER = "X-Vellum-Conflict";
    /** Which kind of unavailability a 503 carries; absent from a server that predates it. */
    private static final String UNAVAILABLE_KIND_HEADER = "X-Vellum-Unavailable";
    /** The three parts of a 451, so routing on a residency refusal does not mean parsing the message. */
    private static final String METAMODEL_HEADER = "X-Vellum-Metamodel";
    private static final String RESIDENCY_TENANT_HEADER = "X-Vellum-Residency-Tenant";
    private static final String RESIDENCY_PINNED_HEADER = "X-Vellum-Residency-Pinned-Region";
    private static final String RESIDENCY_NODE_HEADER = "X-Vellum-Residency-Node-Region";
    /** Above this operation count a commit is streamed as NDJSON instead of one buffered body. */
    private static final int DEFAULT_STREAM_THRESHOLD = 1024;

    private final URI base;
    private final HttpClient http;
    private volatile String sessionId;
    private volatile String reauthUsername; // non-null ⇒ transparently re-login + retry once on a session-invalid 401
    private volatile String reauthPassword;
    private volatile ReauthenticationListener reauthListener; // observes the transparent re-auth (for ClientSession)
    private volatile int streamThreshold = DEFAULT_STREAM_THRESHOLD;
    private volatile Duration requestTimeout; // null ⇒ no per-request deadline
    private volatile HttpClient.Version lastResponseVersion; // the protocol the last call negotiated (HTTP/2 or 1.1)

    public RepositoryHttpClient(URI baseUri, HttpClient http) {
        this.base = baseUri;
        this.http = http;
    }

    /**
     * The base URI this client was built on ({@code scheme://host:port[/repo]}). Read-only; exposed so a
     * diagnostic surface can derive sibling endpoints on the same server — e.g. the unauthenticated
     * {@code /metrics} scrape or an {@link AdminHttpClient} — without re-deriving the address from connection
     * coordinates (drill-down {@code vellum-rcp-developer-perspective.md} §4).
     */
    public URI baseUri() {
        return base;
    }

    /**
     * Builds a client with an HTTPS trust configuration (the production path). It <b>negotiates HTTP/2</b> over
     * TLS via ALPN when the server offers it (the embedded Jetty provider does), and transparently falls back
     * to HTTP/1.1 otherwise (the JDK {@code com.sun} provider) — the wire protocol is invisible to callers, who
     * get the same domain objects either way. {@link #httpVersion()} reports what the last call negotiated.
     */
    public static RepositoryHttpClient https(URI baseUri, SSLContext tls) {
        return new RepositoryHttpClient(baseUri,
                HttpClient.newBuilder().sslContext(tls).version(HttpClient.Version.HTTP_2).build());
    }

    /**
     * Builds an HTTPS client with connection and request timeouts (spec §14.7). {@code connectTimeout}
     * bounds how long establishing the TCP/TLS connection may take; {@code requestTimeout} bounds how
     * long each individual request may take once sent (a hung or slow server fails with a
     * {@link TransportException} whose cause is an {@link HttpTimeoutException} instead of blocking
     * forever). Either may be {@code null} to leave it unbounded.
     */
    public static RepositoryHttpClient https(URI baseUri, SSLContext tls,
                                             Duration connectTimeout, Duration requestTimeout) {
        HttpClient.Builder builder = HttpClient.newBuilder().sslContext(tls).version(HttpClient.Version.HTTP_2);
        if (connectTimeout != null) {
            builder.connectTimeout(connectTimeout);
        }
        return new RepositoryHttpClient(baseUri, builder.build()).withRequestTimeout(requestTimeout);
    }

    /**
     * Sets the per-request timeout applied to every call (spec §14.7): if a response is not received
     * within this duration the call fails rather than hanging. {@code null} clears it. Connect
     * timeout is a property of the underlying {@link HttpClient} (see {@link #https(URI, SSLContext,
     * Duration, Duration)} or supply your own client).
     */
    public RepositoryHttpClient withRequestTimeout(Duration requestTimeout) {
        this.requestTimeout = requestTimeout;
        return this;
    }

    public String sessionId() {
        return sessionId;
    }

    /**
     * The HTTP protocol version the most recent call negotiated ({@code HTTP_2} against an HTTP/2 server such as
     * the Jetty provider, {@code HTTP_1_1} against the JDK provider), or {@code null} before any call. A
     * diagnostic — the protocol never changes the returned domain objects.
     */
    public HttpClient.Version httpVersion() {
        return lastResponseVersion;
    }

    /** Reuses an existing session token (e.g. one obtained out of band). */
    public RepositoryHttpClient useSession(String sessionId) {
        this.sessionId = sessionId;
        return this;
    }

    /**
     * Enables transparent session recovery. A server session has a bounded lifetime, so after an idle period (the
     * user shares, then time passes before committing) the session expires and the next request that carries the now
     * stale token comes back {@code 401} — {@code no such session} / {@code session expired}. With re-authentication
     * enabled, the client re-logs-in with these credentials and <em>retries the request once</em> with the fresh
     * token, so the expiry is invisible to the caller. The retry is safe even for a commit: a {@code 401} is rejected
     * <em>before</em> the operation executes, so the first attempt had no effect (and a streaming commit re-encodes
     * its idempotency-token-bearing body on the retry). Only a {@code 401} on a request that actually carried a
     * session triggers it, and only once per call, so a genuine bad-credentials failure surfaces rather than looping.
     * Opt-in — supply the same credentials {@link #login} used. Pass {@code null}, {@code null} to disable.
     */
    public RepositoryHttpClient withAutoReauthentication(String username, String password) {
        this.reauthUsername = username;
        this.reauthPassword = password;
        return this;
    }

    /**
     * Observes the transparent re-authentication ({@link #withAutoReauthentication}) so a higher layer — the
     * workbench's {@code ClientSession} state machine (ADR&nbsp;0006) — can reflect a "reconnecting" blip and a lost
     * identity. {@link ReauthenticationListener#onReauthenticating()} fires when the client actually attempts a
     * re-login after a session-invalid 401, and {@link ReauthenticationListener#onReauthenticated(boolean)} fires with
     * the outcome. Purely observational; it never changes whether or how re-auth happens. Pass {@code null} to clear.
     */
    public RepositoryHttpClient withReauthenticationListener(ReauthenticationListener listener) {
        this.reauthListener = listener;
        return this;
    }

    /** Callback for the transparent re-authentication lifecycle (see {@link #withReauthenticationListener}). */
    public interface ReauthenticationListener {
        /** A re-login is about to be attempted after the server rejected an expired session. */
        default void onReauthenticating() {
        }

        /** The re-login finished: {@code true} if a fresh session was obtained, {@code false} if it was refused. */
        default void onReauthenticated(boolean succeeded) {
        }
    }

    // ---- calls -----------------------------------------------------------------

    public String login(String username, String password) {
        Map<String, Object> resp = post("/login", Json.obj("username", username, "password", password));
        this.sessionId = (String) resp.get("sessionId");
        return sessionId;
    }

    /**
     * Ends the current server session ({@code POST /logout}) and clears the local token. Best-effort: a network blip
     * or an already-expired session must not fail the caller's disconnect. Auto-reauthentication is disabled first, so
     * a logout that races an expired session cannot transparently re-login and mint a fresh one.
     */
    public void logout() {
        this.reauthUsername = null; // stop transparent re-auth before the call, so a 401 here does not re-login
        this.reauthPassword = null;
        String carried = sessionId;
        if (carried == null) {
            return; // no live session to end
        }
        try {
            post("/logout", Map.of());
        } catch (RuntimeException ignored) {
            // best-effort — the session is being discarded regardless of the server's response
        } finally {
            this.sessionId = null;
        }
    }

    public VersionId share(String projectId, Project initial, LogMessage log) {
        return share(projectId, initial, log, null);
    }

    /** Shares a project, recording its metamodel id (ADR 0008); {@code null} shares without one. */
    public VersionId share(String projectId, Project initial, LogMessage log, String metamodelId) {
        return share(projectId, initial, log, metamodelId, null);
    }

    /**
     * Shares a project, recording its metamodel id (ADR 0008) and its metamodel-neutral content-type (ADR 0014);
     * either {@code null} shares without that value.
     */
    public VersionId share(String projectId, Project initial, LogMessage log, String metamodelId, String contentType) {
        return share(projectId, initial, log, metamodelId, contentType, null);
    }

    /**
     * Shares a project, additionally publishing its <b>containment policy</b> (spec §8.5) — the feature names
     * holding parent→child edges, comma-separated, as {@code EcoreContainmentPolicy.published} renders them.
     *
     * <p>An optional key on the same payload as the metamodel id and the content-type, so an older server
     * ignores it and a client that has no metamodel simply passes {@code null}. Without it the server's
     * containment checks are installed and walk no edges, which reports every project as clean.
     */
    public VersionId share(String projectId, Project initial, LogMessage log, String metamodelId, String contentType,
                           String containmentFeatures) {
        return share(projectId, initial, log, metamodelId, contentType, containmentFeatures,
                com.humanfactor.emf.repository.progress.WorkCounter.NONE);
    }

    /**
     * {@link #share(String, Project, LogMessage, String, String, String)}, counting the elements encoded on the
     * way — the publish-side counterpart of {@code ServerConnection.checkout(String, WorkCounter)}.
     *
     * <p>The encode runs here, in the client, so unlike a checkout over this same transport there is real work
     * on this side of the wire to report. {@code WireCodec.encodeProject} says what it counts and why it states
     * no total.
     *
     * <p><b>The counter is the last parameter of the longest form, and there is no shorter counting overload
     * on purpose.</b> This chain delegates by passing {@code null} for each value it does not carry —
     * {@code share(id, initial, log)} calls {@code share(id, initial, log, null)} — so a four-argument
     * {@code (…, WorkCounter)} would make those existing calls ambiguous between it and the {@code String}
     * form. Adding the parameter where nothing passes {@code null} leaves the chain alone.
     */
    public VersionId share(String projectId, Project initial, LogMessage log, String metamodelId, String contentType,
                           String containmentFeatures,
                           com.humanfactor.emf.repository.progress.WorkCounter counter) {
        return share(projectId, initial, log, metamodelId, contentType, containmentFeatures, counter,
                Cancellation.NONE);
    }

    /**
     * {@link #share(String, Project, LogMessage, String, String, String, com.humanfactor.emf.repository.progress.WorkCounter)},
     * stoppable at {@code SafePoint.BEFORE_THE_PROJECT_IS_SENT}.
     *
     * <p>The check sits <b>between the encode and the dispatch</b>, which is the one instant in a share where
     * stopping costs nothing: the encoded map is in this client's memory and the server has not been told
     * anything. That constant's own note argues why, and why no later point in a share qualifies.
     *
     * <p>A press during the encode is therefore honoured here rather than mid-loop — the encode is in
     * {@code repository-core}, which cannot see {@code client.progress}, and the counter it does call must not
     * throw. The consequence is a stop that lands at the end of the encode instead of during it, which the
     * safe point states.
     */
    public VersionId share(String projectId, Project initial, LogMessage log, String metamodelId, String contentType,
                           String containmentFeatures,
                           com.humanfactor.emf.repository.progress.WorkCounter counter,
                           Cancellation stop) {
        Map<String, Object> encoded = WireCodec.encodeProject(initial, counter);
        Cancellation.guarded(stop).stopIfRequested(SafePoint.BEFORE_THE_PROJECT_IS_SENT);
        Map<String, Object> resp = post("/projects/" + seg(projectId) + "/share",
                Json.obj("initial", encoded, "log", WireCodec.encodeLog(log),
                        "metamodel", metamodelId, "contentType", contentType,
                        "containment", containmentFeatures));
        return VersionId.of((String) resp.get("version"));
    }

    /** The project's recorded metamodel id (ADR 0008), or {@code null} for a legacy project shared without one. */
    public String metamodelOf(String projectId) {
        return (String) get("/projects/" + seg(projectId) + "/metamodel").get("metamodel");
    }

    /** The project's recorded content-type (ADR 0014), or {@code null} when none was recorded. */
    public String contentTypeOf(String projectId) {
        return (String) get("/projects/" + seg(projectId) + "/contentType").get("contentType");
    }

    /** Uploads the project's metamodel content (Option B(i)) — opaque {@code .ecore} bytes; requires ADMINISTER. */
    public void uploadMetamodel(String projectId, byte[] ecore) {
        Map<String, Object> body = Json.obj("content", java.util.Base64.getEncoder().encodeToString(ecore));
        againIfTheSessionHadExpired(() -> post("/projects/" + seg(projectId) + "/metamodelContent", body));
    }

    /** The project's metamodel content (Option B(i)), or {@code null} when none was uploaded; requires READ. */
    public byte[] downloadMetamodel(String projectId) {
        Object content = get("/projects/" + seg(projectId) + "/metamodelContent").get("content");
        return content == null ? null : java.util.Base64.getDecoder().decode((String) content);
    }

    /**
     * Puts a metamodel into the server-wide catalog (Option B(ii)), keyed by nsURI and content-addressed. Returns the
     * content hash. Requires an authenticated session.
     */
    public String putCatalogMetamodel(String nsUri, byte[] ecore) {
        Map<String, Object> body =
                Json.obj("nsUri", nsUri, "content", java.util.Base64.getEncoder().encodeToString(ecore));
        Map<String, Object> resp = againIfTheSessionHadExpired(() -> post("/metamodels", body));
        return (String) resp.get("hash");
    }

    /** The catalog metamodel for {@code nsUri} (Option B(ii)), or {@code null} when absent; requires a session. */
    public byte[] catalogMetamodel(String nsUri) {
        Object content = get("/metamodels?nsUri=" + q(nsUri)).get("content");
        return content == null ? null : java.util.Base64.getDecoder().decode((String) content);
    }

    /** The content hash recorded for {@code nsUri} in the catalog (Option B(ii)), or {@code null} when absent. */
    public String catalogMetamodelHash(String nsUri) {
        return (String) get("/metamodels?nsUri=" + q(nsUri)).get("hash");
    }

    /** The namespace URIs present in the server-wide catalog (Option B(ii)). */
    public List<String> catalogNsUris() {
        List<String> out = new ArrayList<>();
        for (Object nsUri : asList(get("/metamodels").get("nsUris"))) {
            out.add((String) nsUri);
        }
        return out;
    }

    private final java.util.concurrent.atomic.AtomicLong scopedFallbacks =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * The head of {@code branch}, as tagged binary when the server has the route and as JSON when it does not.
     *
     * <p>Binary because a checkout is this client's largest read and JSON was a third of its cost: on a
     * 628,146-element checkout over loopback, gzip, inflate, parse and decode were about 9 s of 30 (Sonoteca
     * D-1024). {@code checkout-binary} carries the same structure without the text. A server from before the route
     * answers {@code no route:}, and only then is the JSON route asked.
     */
    public CheckoutResult checkout(String projectId, String branch) {
        String path = "/projects/" + seg(projectId);
        HttpResponse<InputStream> resp = exchangeStream(HttpRequest.newBuilder(
                base.resolve(path + "/checkout-binary?branch=" + q(branch)))
                .header("Accept-Encoding", HttpCompression.GZIP).GET());
        try (InputStream body = HttpCompression.inflate(
                resp.body(), resp.headers().firstValue("content-encoding").orElse(null))) {
            if (resp.statusCode() / 100 != 2) {
                BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
                RuntimeException refused = mapError(resp.statusCode(), errorMessage(reader, resp.statusCode()),
                        resp.headers().firstValue(QUOTA_SCOPE_HEADER).orElse(null),
                        resp.headers().firstValue(CONFLICT_KIND_HEADER).orElse(null),
                        resp.headers().firstValue(UNAVAILABLE_KIND_HEADER).orElse(null),
                        LockUnavailableException.UNKNOWN_LEASE, resp.headers());
                if (refused instanceof IllegalArgumentException && String.valueOf(refused.getMessage())
                        .contains("no route:")) {
                    return decodeCheckout(get(path + "/checkout?branch=" + q(branch)));
                }
                throw refused;
            }
            WireCodec.BinaryCheckout read = WireCodec.readCheckoutBinary(body);
            return new CheckoutResult(read.project(), VersionId.of(read.version()), read.branch());
        } catch (IOException e) {
            throw new TransportException("failure reading a binary checkout from " + base, e);
        }
    }

    public CheckoutResult checkoutVersion(String projectId, VersionId version) {
        return decodeCheckout(get("/projects/" + seg(projectId) + "/checkoutVersion?version=" + q(version.value())));
    }

    /**
     * Checks out <b>one partition</b> of a branch head, or empty when the server cannot serve a scoped checkout
     * — step 3 of {@code docs/design/partition-scoped-reads.md}.
     *
     * <h2>Empty is a normal answer, and this client counts it</h2>
     *
     * The server answers 200 with {@code scoped: false} rather than an error status, because "this project
     * cannot serve a scoped read" is not a failure and the tempting statuses all say something untrue — a 404
     * would be indistinguishable from a mistyped project id. So the flag is the answer, and
     * {@link #scopedCheckoutFallbacks()} counts the negatives.
     *
     * <p><b>The count is the point, not a nicety.</b> Nothing in this design falls back silently, precisely so
     * that the feature cannot be believed without evidence: a deployment where every call returns empty is
     * indistinguishable from one where the feature works, unless someone is counting. Falling back is the
     * caller's to do — with {@link #checkout} — and is deliberately two calls rather than one convenience
     * method, so that the code says which of the two answers it got.
     *
     * <h2>What comes back is a fragment</h2>
     *
     * {@link PartitionCheckout} is not a {@link CheckoutResult} and must never be used as a commit base: a
     * fragment in that position states that every element outside the partition was deleted. Until step 4's
     * proxies land it is also not navigable — references leaving the partition point at elements it does not
     * contain.
     *
     * @param member any element of the wanted partition; the result names the partition's real root
     */
    public java.util.Optional<PartitionCheckout> checkoutPartition(
            String projectId, String branch, ModelElementId member) {
        return decodePartitionCheckout(get("/projects/" + seg(projectId) + "/checkout-partition?branch="
                + q(branch) + "&member=" + q(member.toString())));
    }

    /** Shared by both addressing forms; a negative counts as a fallback either way. */
    private java.util.Optional<PartitionCheckout> decodePartitionCheckout(Map<String, Object> resp) {
        if (!Boolean.TRUE.equals(resp.get("scoped"))) {
            scopedFallbacks.incrementAndGet();
            return java.util.Optional.empty();
        }
        PartitionRead read = new PartitionRead(
                ModelElementId.fromString((String) resp.get("root")),
                (String) resp.get("declaration"),
                WireCodec.decodeProject(resp.get("project")),
                ((Number) resp.get("snapshotElementCount")).intValue());
        return java.util.Optional.of(new PartitionCheckout(
                read, VersionId.of((String) resp.get("version")), (String) resp.get("branch")));
    }

    /**
     * Checks out one partition at a <b>specific version</b> — the form a partition proxy's resolve needs.
     *
     * <p>A proxy carries the version it was created at so that following a reference cannot mix a fragment from
     * that version with a neighbour from the present. Only the branch-addressed form existed until a client was
     * wired through all four steps, and it could not honour that pinning. Counted in the same tally as the
     * branch form, because a fallback is a fallback whichever way the subject was named.
     */
    public java.util.Optional<PartitionCheckout> checkoutPartitionAt(
            String projectId, VersionId version, ModelElementId member) {
        return decodePartitionCheckout(get("/projects/" + seg(projectId) + "/checkout-partition?version="
                + q(version.value()) + "&member=" + q(member.toString())));
    }

    /**
     * How many scoped checkouts this client asked for and could not get — the instrument that makes the
     * feature's absence visible. A deployment reading this as high as its call count is one where partitioning
     * is doing nothing, which is otherwise indistinguishable from one where it works.
     */
    public long scopedCheckoutFallbacks() {
        return scopedFallbacks.get();
    }

    /**
     * Both halves of a project's partitioning declaration, or empty when it has not published both. Requires
     * READ.
     *
     * <p>This is the answer to "why did my scoped checkout come back unscoped?" — {@code scoped: false} has
     * five causes and an absent declaration is the one a client can fix. Reading it costs one small request and
     * is the difference between a counted fallback and a diagnosed one.
     */
    public java.util.Optional<Declaration> declaration(String projectId) {
        Map<String, Object> resp = get("/projects/" + seg(projectId) + "/declaration");
        return decodeDeclaration(resp);
    }

    /**
     * Publishes both halves of the project's declaration, and returns it as stored. Requires <b>ADMINISTER</b>.
     *
     * <p>One call, because a declaration is one fact: the server has no route that sets a single half, for the
     * reason {@code PersistenceProvider.setDeclaration} gives — a reader that saw one half of a publish would
     * stamp a snapshot with a fingerprint nothing can ever match.
     *
     * <p><b>It applies to snapshots written after it.</b> Publishing a declaration does not re-partition
     * history, so a scoped read of an existing version still comes back unscoped; the first commit after this
     * call is the first one that can be read by partition.
     */
    public java.util.Optional<Declaration> setDeclaration(
            String projectId, String containmentFeatures, String fragmentingFeatures) {
        return decodeDeclaration(post("/projects/" + seg(projectId) + "/declaration",
                Json.obj("containment", containmentFeatures, "fragmenting", fragmentingFeatures)));
    }

    /** A project's declaration as the server reports it. */
    public record Declaration(String containmentFeatures, String fragmentingFeatures) {
    }

    private static java.util.Optional<Declaration> decodeDeclaration(Map<String, Object> resp) {
        return Boolean.TRUE.equals(resp.get("declared"))
                ? java.util.Optional.of(new Declaration(
                        (String) resp.get("containment"), (String) resp.get("fragmenting")))
                : java.util.Optional.empty();
    }

    /**
     * Streaming checkout of the branch head (spec §3.2): the snapshot arrives as NDJSON and is
     * decoded element-by-element into the project, so a large checkout is never buffered whole.
     * Result-identical to {@link #checkout}; prefer it for large models.
     */
    public CheckoutResult checkoutStream(String projectId, String branch) {
        return receiveCheckoutStream("/projects/" + seg(projectId) + "/checkout-stream?branch=" + q(branch));
    }

    /** Streaming checkout of a specific version (spec §3.2). Result-identical to {@link #checkoutVersion}. */
    public CheckoutResult checkoutVersionStream(String projectId, VersionId version) {
        return receiveCheckoutStream(
                "/projects/" + seg(projectId) + "/checkoutVersion-stream?version=" + q(version.value()));
    }

    public VersionId headOf(String projectId, String branch) {
        return VersionId.of((String) get("/projects/" + seg(projectId) + "/head?branch=" + q(branch)).get("version"));
    }

    /** Lowers/raises the operation count above which a commit auto-streams as NDJSON. */
    /**
     * Attaches the client's counters and app-facing state (options A and B of the client-diagnostics note).
     *
     * <p>The same {@link com.humanfactor.emf.repository.client.health.ClientHealth} should be given to the
     * {@code SynchronizationController} over this client: one object per client, so a snapshot is a reading of one
     * thing. Two would split a project's counters and leave nobody able to say which was the client's.
     */
    public RepositoryHttpClient withHealth(com.humanfactor.emf.repository.client.health.ClientHealth health) {
        this.health = health;
        return this;
    }

    public RepositoryHttpClient withStreamThreshold(int operations) {
        this.streamThreshold = operations;
        return this;
    }

    public VersionId commit(String projectId, String branch, VersionId expectedBase,
                            ChangePackage changePackage, LogMessage log) {
        return commit(projectId, branch, expectedBase, changePackage, log, (CommitToken) null);
    }

    /**
     * Optimistic commit carrying an idempotency token (spec §14.3): retrying with the same
     * {@code token} after a lost response returns the already-committed version rather than
     * appending a duplicate. With a {@code null} token the client makes one of its own, which covers the attempts it
     * makes within this call but not a second call. Large packages
     * (over the stream threshold) are transferred as NDJSON automatically.
     */
    public VersionId commit(String projectId, String branch, VersionId expectedBase,
                            ChangePackage changePackage, LogMessage log, CommitToken token) {
        Map<String, Object> resp = doCommit(projectId, branch, expectedBase, changePackage, log, token, false);
        return VersionId.of((String) resp.get("version"));
    }

    /**
     * Forces the streaming (NDJSON) commit path regardless of size (spec §3.2): the header and
     * each operation are sent as their own line so neither side buffers the whole change package.
     */
    public VersionId commitStream(String projectId, String branch, VersionId expectedBase,
                                  ChangePackage changePackage, LogMessage log, CommitToken token) {
        Map<String, Object> resp = doCommit(projectId, branch, expectedBase, changePackage, log, token, true);
        return VersionId.of((String) resp.get("version"));
    }

    // ---- RepositoryEndpoint (the transport-agnostic sync contract) -------------

    /**
     * Optimistic commit as the {@link RepositoryEndpoint}, returning a receipt {@link Version}
     * (id/branch/sequence from the server; tree links resolve server-side). The {@code owner}
     * argument is advisory — the server owns the lock under the authenticated session identity —
     * so a {@link com.humanfactor.emf.repository.client.SynchronizationController} drives this
     * client exactly as it drives the in-process service, and large sync commits auto-stream.
     */
    @Override
    public Version commit(String projectId, String branch, VersionId expectedBase,
                          ChangePackage changePackage, LogMessage log, String owner) {
        return commit(projectId, branch, expectedBase, changePackage, log, owner, null);
    }

    /**
     * Optimistic commit as the {@link RepositoryEndpoint} carrying the caller's idempotency token (spec §14.3):
     * the token rides the {@code Idempotency-Key} header, so a
     * {@link com.humanfactor.emf.repository.client.SynchronizationController}'s durable per-commit token
     * de-duplicates a retried commit over HTTP exactly as it does in-process. Large sync commits still
     * auto-stream (the token rides the streaming path too).
     */
    @Override
    public Version commit(String projectId, String branch, VersionId expectedBase,
                          ChangePackage changePackage, LogMessage log, String owner, CommitToken token) {
        Map<String, Object> resp = doCommit(projectId, branch, expectedBase, changePackage, log, token, false);
        return new Version(VersionId.of((String) resp.get("version")), (String) resp.get("branch"),
                ((Number) resp.get("sequence")).intValue(), null, null, changePackage, null);
    }

    /**
     * Optimistic commit declaring the metamodel this client was generated from (§14.1): the declaration rides
     * the {@code X-Declared-Metamodel} header and the server refuses the commit with
     * {@link CommitRejectedException.Reason#METAMODEL_SKEW} when it is not the project's. A {@code null}
     * declaration sends no header and is exactly the tokened commit above — which is what every client written
     * before this method does, and why an undeclared client is unaffected.
     *
     * <p>Overridden rather than inherited for the reason {@link RepositoryEndpoint#commitDeclaring} states: the
     * default <em>throws</em> when a declaration is made, so an endpoint that can carry one must say so, and one
     * that cannot cannot silently drop it.
     */
    @Override
    public Version commitDeclaring(String projectId, String branch, VersionId expectedBase,
                                   ChangePackage changePackage, LogMessage log, String owner, CommitToken token,
                                   String declaredMetamodelId) {
        return commitMergeDeclaring(projectId, branch, expectedBase, null, changePackage, log, owner, token,
                declaredMetamodelId);
    }

    /** {@inheritDoc} The merged version rides the {@code mergedFrom} query parameter of the ordinary commit route. */
    @Override
    public Version commitMergeDeclaring(String projectId, String branch, VersionId expectedBase, VersionId mergedFrom,
                                        ChangePackage changePackage, LogMessage log, String owner, CommitToken token,
                                        String declaredMetamodelId) {
        Map<String, Object> resp = doCommit(projectId, branch, expectedBase, changePackage, log, token, false,
                mergedFrom, declaredMetamodelId);
        return new Version(VersionId.of((String) resp.get("version")), (String) resp.get("branch"),
                ((Number) resp.get("sequence")).intValue(), null, mergedFrom, changePackage, null);
    }

    /**
     * <b>Would this commit be accepted?</b> — §14.1's pre-flight over HTTP (ADR 0019 slice 6). One
     * {@code POST /projects/{id}/validate} carrying the base and the change package; nothing is written.
     *
     * <p>Overridden rather than inherited for the reason {@code RepositoryEndpoint.dryRunConformance} gives: the
     * default throws, so a client that can ask has to say so and one that cannot cannot answer "clean" by
     * accident. The {@code owner} argument is ignored on the wire — the server attributes the question to the
     * authenticated session, because a posture is per writer and a client naming someone else would be asking
     * about a writer it is not.
     */
    @Override
    public ConformanceDryRun dryRunConformance(String projectId, String branch, VersionId expectedBase,
                                               ChangePackage changePackage, String owner) {
        Map<String, Object> resp = post(
                "/projects/" + seg(projectId) + "/validate?branch=" + q(branch),
                Json.obj("expectedBase", expectedBase.value(),
                        "changePackage", WireCodec.encodeChangePackage(changePackage)));
        List<Violation> violations = new ArrayList<>();
        Object raw = resp.get("violations");
        if (raw instanceof List<?> list) {
            for (Object entry : list) {
                if (entry instanceof Map<?, ?> m) {
                    violations.add(new Violation(str(m.get("code")), str(m.get("element")),
                            str(m.get("feature")), str(m.get("message"))));
                }
            }
        }
        return new ConformanceDryRun(
                Boolean.TRUE.equals(resp.get("governed")), Boolean.TRUE.equals(resp.get("enforced")), violations);
    }

    /**
     * The project's metamodel as data (§14.1, ADR 0019 slice 6), or empty when this server cannot describe what it
     * checks. Requires READ.
     *
     * <p>Empty is not "unconstrained": it means the project's validator cannot be projected (a registry entry is
     * an arbitrary predicate), so a client that wants a verdict asks {@link #dryRunConformance} instead. Treating
     * it as "nothing to check" is the one misreading this method makes possible, which is why the javadoc says so
     * rather than leaving the {@code Optional} to speak for itself.
     */
    public java.util.Optional<ConformanceSchema> conformanceSchemaOf(String projectId) {
        Map<String, Object> resp = get("/projects/" + seg(projectId) + "/conformanceSchema");
        Object schema = resp.get("schema");
        if (!(schema instanceof Map<?, ?>)) {
            return java.util.Optional.empty();
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> tree = (Map<String, Object>) schema;
        return java.util.Optional.of(ConformanceSchemaCodec.decodeFromMap(tree));
    }

    /** A JSON string field, or null — a violation's {@code feature} is null for an element-level one. */
    private static String str(Object value) {
        return value == null ? null : (String) value;
    }

    private Map<String, Object> doCommit(String projectId, String branch, VersionId expectedBase,
                                         ChangePackage cp, LogMessage log, CommitToken token, boolean forceStream) {
        return doCommit(projectId, branch, expectedBase, cp, log, token, forceStream, null);
    }

    private Map<String, Object> doCommit(String projectId, String branch, VersionId expectedBase,
                                         ChangePackage cp, LogMessage log, CommitToken token, boolean forceStream,
                                         VersionId mergedFrom) {
        return doCommit(projectId, branch, expectedBase, cp, log, token, forceStream, mergedFrom, null);
    }

    private Map<String, Object> doCommit(String projectId, String branch, VersionId expectedBase,
                                         ChangePackage cp, LogMessage log, CommitToken token, boolean forceStream,
                                         VersionId mergedFrom, String declaredMetamodelId) {
        // Always one, so that the server knows this commit again if exchangeOrFail has to send it twice.
        CommitToken known = token != null ? token : CommitToken.create();
        if (forceStream || cp.size() >= streamThreshold) {
            return sendCommitStream(projectId, branch, expectedBase, cp, log, known, mergedFrom,
                    declaredMetamodelId);
        }
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(IDEMPOTENCY_HEADER, known.value());
        if (declaredMetamodelId != null) {
            headers.put(DECLARED_METAMODEL_HEADER, declaredMetamodelId);
        }
        return post("/projects/" + seg(projectId) + "/commit?branch=" + q(branch) + mergedFromParam(mergedFrom),
                Json.obj("expectedBase", expectedBase.value(),
                        "changePackage", WireCodec.encodeChangePackage(cp),
                        "log", WireCodec.encodeLog(log)),
                headers);
    }

    /** Streams the change package as NDJSON: one header line, then one operation per line. */
    private Map<String, Object> sendCommitStream(String projectId, String branch, VersionId expectedBase,
                                                 ChangePackage cp, LogMessage log, CommitToken token,
                                                 VersionId mergedFrom, String declaredMetamodelId) {
        Object header = Json.obj("expectedBase", expectedBase.value(), "log", WireCodec.encodeLog(log));
        Iterable<byte[]> lines = () -> ndjson(header, cp.operations());
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        base.resolve("/projects/" + seg(projectId) + "/commit-stream?branch=" + q(branch)
                                + mergedFromParam(mergedFrom)))
                .header("Content-Type", "application/x-ndjson")
                .header(IDEMPOTENCY_HEADER, token.value())
                .POST(HttpRequest.BodyPublishers.ofByteArrays(lines));
        if (declaredMetamodelId != null) {
            builder.header(DECLARED_METAMODEL_HEADER, declaredMetamodelId);
        }
        return send(builder, signsInAgain() && isLarge(lines));
    }

    /** Whether {@code lines} have {@link #LARGE} bytes or more. Encodes no more of them than it takes to know. */
    private static boolean isLarge(Iterable<byte[]> lines) {
        long size = 0;
        for (byte[] line : lines) {
            size += line.length;
            if (size >= LARGE) {
                return true;
            }
        }
        return false;
    }

    /** A lazy NDJSON line iterator: the header, then one line per operation, encoded on demand. */
    private static Iterator<byte[]> ndjson(Object header, List<AbstractOperation> ops) {
        return new Iterator<>() {
            private int i = -1; // -1 = header not yet emitted

            @Override
            public boolean hasNext() {
                return i < ops.size();
            }

            @Override
            public byte[] next() {
                String json = i < 0 ? Json.write(header) : Json.write(WireCodec.encodeOp(ops.get(i)));
                i++;
                return (json + "\n").getBytes(StandardCharsets.UTF_8);
            }
        };
    }

    @Override
    public LockToken acquireLock(String projectId, String owner) {
        return WireCodec.decodeLock(post("/projects/" + seg(projectId) + "/lock", Json.obj()).get("token"));
    }

    @Override
    public LockToken renewLock(String projectId, LockToken held) {
        Map<String, Object> answer = post("/projects/" + seg(projectId) + "/renewlock",
                Json.obj("token", WireCodec.encodeLock(held)));
        // false ⇒ this server predates renewal, or declines to; the lease runs as granted. Not an error.
        return Boolean.TRUE.equals(answer.get("renewed")) ? WireCodec.decodeLock(answer.get("token")) : null;
    }

    @Override
    public void releaseLock(String projectId, LockToken token) {
        post("/projects/" + seg(projectId) + "/unlock", Json.obj("token", WireCodec.encodeLock(token)));
    }

    @Override
    public List<AbstractOperation> getChanges(String projectId, VersionId from, VersionId to) {
        // from may be null — everything from the start of history. Omitted rather than sent empty, so the server
        // sees an absent parameter rather than a blank one it would have to special-case.
        Map<String, Object> resp = get("/projects/" + seg(projectId) + "/changes?"
                + (from == null ? "" : "from=" + q(from.value()) + "&") + "to=" + q(to.value()));
        return WireCodec.decodeOps(resp.get("operations"));
    }

    /**
     * One GET for the head and the span to it — the reason {@link UpdateSpan} exists.
     *
     * <p>The interface default would issue {@code headOf} then {@code getChanges}, which is what this client did
     * before and what any transport that has not implemented the route still does. Overriding it here is the whole
     * saving: on a link with a 200 ms RTT an update stops costing 400 ms of waiting before any work begins.
     */
    @Override
    public UpdateSpan update(String projectId, String branch, VersionId base) {
        Map<String, Object> resp = get("/projects/" + seg(projectId)
                + "/update?branch=" + q(branch) + "&base=" + q(base.value()));
        // An absent headDigest is null, which is the "no digest stored for this head" answer rather than an
        // error — and is also what an older server that predates the field sends, which reads the same way and
        // degrades to the client asking separately if it wants to.
        return new UpdateSpan(VersionId.of((String) resp.get("version")),
                WireCodec.decodeOps(resp.get("operations")),
                (String) resp.get("headDigest"),
                (String) resp.get("headChain"));
    }

    /**
     * The server's history chain for a version (option D) — the starting point a client folds forward from.
     *
     * <p>Null is "no chain recorded for this version", which is what a version written before FORMAT_4 has. Not
     * an error, and not a mismatch: a chain comparison with no starting point cannot run, and must not pretend to.
     */
    @Override
    public String historyChain(String projectId, VersionId version) {
        Map<String, Object> resp =
                get("/projects/" + seg(projectId) + "/historyChain?version=" + q(version.value()));
        Object chain = resp.get("historyChain");
        return chain == null ? null : String.valueOf(chain);
    }

    /**
     * Whether the server already holds a digest for a version — the cheap question, which never makes it compute.
     *
     * <p>Null is "none stored", not "could not answer": the route is asked with {@code stored=true} and a server
     * that answers at all has looked. A caller that wants an answer whichever it costs calls {@link #stateDigest}.
     */
    @Override
    public String storedDigest(String projectId, VersionId version) {
        Map<String, Object> resp = get("/projects/" + seg(projectId) + "/stateDigest?version="
                + q(version.value()) + "&stored=true");
        Object digest = resp.get("stateDigest");
        return digest == null ? null : String.valueOf(digest);
    }

    /**
     * The server's digest of a version's state (option C) — one round trip, no local materialisation.
     *
     * <p>Never returns null on success: a server that answered this route computed something. A version the
     * server cannot resolve is an error from the route, not a blank, for the reason the interface default spells
     * out — a client cannot tell "no answer" from "no difference" once both arrive as nothing.
     */
    @Override
    public String stateDigest(String projectId, VersionId version) {
        Map<String, Object> resp = get("/projects/" + seg(projectId) + "/stateDigest?version=" + q(version.value()));
        Object digest = resp.get("stateDigest");
        if (digest == null) {
            throw new TransportException("the server returned no state digest for " + projectId + "@"
                    + version.value() + ", which a drift check must not read as agreement");
        }
        return String.valueOf(digest);
    }

    /**
     * The server's canonical form for a version — the other half of the comparison a drift report names.
     *
     * <p>Empty is rejected as hard as null. A canonical form is never empty for a project that has elements, so an
     * empty string here means the route answered without materialising anything — and an operator comparing two
     * sides would read that as "the server's state is empty", which is a conclusion about the model rather than
     * about the call that failed to produce one.
     */
    @Override
    public String canonicalForm(String projectId, VersionId version) {
        Map<String, Object> resp =
                get("/projects/" + seg(projectId) + "/canonicalForm?version=" + q(version.value()));
        Object form = resp.get("canonicalForm");
        if (form == null || String.valueOf(form).isEmpty()) {
            throw new TransportException("the server returned no canonical form for " + projectId + "@"
                    + version.value() + ", which must not be read as an empty model");
        }
        return String.valueOf(form);
    }

    public List<VersionSummary> history(String projectId, String branch) {
        Map<String, Object> resp = get("/projects/" + seg(projectId) + "/history?branch=" + q(branch));
        List<VersionSummary> out = new ArrayList<>();
        for (Object row : asList(resp.get("versions"))) {
            Map<?, ?> m = (Map<?, ?>) row;
            out.add(new VersionSummary(
                    VersionId.of((String) m.get("id")),
                    (String) m.get("branch"),
                    (String) m.get("author"),
                    (String) m.get("message"),
                    ((Number) m.get("operations")).intValue(),
                    Boolean.TRUE.equals(m.get("hasSnapshot")),
                    (String) m.get("stateDigest"),
                    m.get("previous") == null ? null : VersionId.of((String) m.get("previous")),
                    m.get("mergedFrom") == null ? null : VersionId.of((String) m.get("mergedFrom")),
                    decodeTags(m.get("tags")),
                    m.get("time") == null ? null : java.time.Instant.parse((String) m.get("time")),
                    (String) m.get("metamodel"),
                    (String) m.get("committedBy")));
        }
        return out;
    }

    private static List<String> decodeTags(Object raw) {
        if (raw == null) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (Object name : asList(raw)) {
            names.add((String) name);
        }
        return names;
    }

    /** Binds a named tag to a version (spec §6.3), moving it if the name already exists. Requires {@code WRITE}. */
    public void tag(String projectId, VersionId version, String name) {
        post("/projects/" + seg(projectId) + "/tags", Json.obj("name", name, "version", version.value()));
    }

    /** Removes a named tag; returns {@code true} if it existed. Requires {@code WRITE}. */
    public boolean removeTag(String projectId, String name) {
        return Boolean.TRUE.equals(
                delete("/projects/" + seg(projectId) + "/tags?name=" + q(name)).get("removed"));
    }

    /** The project's tags as a {@code name → version} map. */
    public Map<String, VersionId> tags(String projectId) {
        Map<String, Object> resp = get("/projects/" + seg(projectId) + "/tags");
        Map<String, VersionId> out = new java.util.LinkedHashMap<>();
        Object tags = resp.get("tags");
        if (tags instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                out.put((String) e.getKey(), VersionId.of((String) e.getValue()));
            }
        }
        return out;
    }

    /**
     * Records a <b>merge commit</b> on {@code branch}: an optimistic commit whose new version carries
     * {@code mergedFrom} — the tip of the branch being merged in — as a second parent, which is what puts the
     * cross-branch merge edge into the version graph (spec §6).
     *
     * <p>The change package is the merge <em>result</em> already reconciled onto {@code branch}: the server records
     * the edge, it does not re-run the merge. That split is deliberate and matches the desktop flow — the merge
     * algebra runs where the conflict policy and the user's choices are, and the server stays the arbiter of
     * ordering and validity rather than of intent.
     */
    public VersionId commitMerge(String projectId, String branch, VersionId expectedBase, VersionId mergedFrom,
                                 ChangePackage changePackage, LogMessage log, CommitToken token) {
        Map<String, Object> resp =
                doCommit(projectId, branch, expectedBase, changePackage, log, token, false, mergedFrom);
        return VersionId.of((String) resp.get("version"));
    }

    /**
     * Creates a branch named {@code name} whose head starts at {@code from} (the fork point), and returns it.
     * Passing a null {@code from} forks from the current head of the server's default branch.
     */
    public Branch createBranch(String projectId, String name, VersionId from) {
        Map<String, Object> body = from == null
                ? Json.obj("name", name)
                : Json.obj("name", name, "from", from.value());
        Map<String, Object> resp = post("/projects/" + seg(projectId) + "/branches", body, Map.of());
        return new Branch((String) resp.get("name"), VersionId.of((String) resp.get("head")));
    }

    /** The `?mergedFrom=` query fragment, or empty for an ordinary commit. */
    private static String mergedFromParam(VersionId mergedFrom) {
        return mergedFrom == null ? "" : "&mergedFrom=" + q(mergedFrom.value());
    }

    public List<String> branches(String projectId) {
        Map<String, Object> resp = get("/projects/" + seg(projectId) + "/branches");
        List<String> out = new ArrayList<>();
        for (Object name : asList(resp.get("branches"))) {
            out.add((String) name);
        }
        return out;
    }

    /** Lists the projects on this server the logged-in caller may READ (M4 extension). */
    public List<String> listProjects() {
        Map<String, Object> resp = get("/projects");
        List<String> out = new ArrayList<>();
        for (Object id : asList(resp.get("projects"))) {
            out.add((String) id);
        }
        return out;
    }

    /**
     * Deletes a project on the server (M4 extension): requires ADMINISTER on the project and a typed
     * confirmation equal to {@code projectId}. Drops the version log, branches, and ACL.
     */
    public void deleteProject(String projectId, String confirmation) {
        post("/projects/" + seg(projectId) + "/delete", Json.obj("confirm", confirmation));
    }

    /**
     * Exports a project's full history as an opaque bundle (spec §13.4): requires ADMINISTER. The bundle is the same
     * bytes {@link #importHistory} consumes; the caller writes it to a file or feeds it to another server.
     */
    public byte[] exportHistory(String projectId) {
        // As raw bytes first, the export half of importHistory's binary route (Sonoteca D-1031): the JSON route below
        // wraps the bundle in base64, and at 628,146 elements took 5.5-5.9 s over HTTP for an export the server made
        // in about one. A server from before the route answers "no route:", and only then is the JSON route asked.
        String path = "/projects/" + seg(projectId);
        HttpResponse<InputStream> resp = exchangeStream(HttpRequest.newBuilder(
                base.resolve(path + "/exportHistoryBinary"))
                .header("Accept-Encoding", HttpCompression.GZIP).GET());
        try (InputStream body = HttpCompression.inflate(
                resp.body(), resp.headers().firstValue("content-encoding").orElse(null))) {
            if (resp.statusCode() / 100 != 2) {
                BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
                RuntimeException refused = mapError(resp.statusCode(), errorMessage(reader, resp.statusCode()),
                        resp.headers().firstValue(QUOTA_SCOPE_HEADER).orElse(null),
                        resp.headers().firstValue(CONFLICT_KIND_HEADER).orElse(null),
                        resp.headers().firstValue(UNAVAILABLE_KIND_HEADER).orElse(null),
                        LockUnavailableException.UNKNOWN_LEASE, resp.headers());
                if (refused instanceof IllegalArgumentException && String.valueOf(refused.getMessage())
                        .contains("no route:")) {
                    Map<String, Object> json = get(path + "/exportHistory");
                    return java.util.Base64.getDecoder().decode((String) json.get("bundle"));
                }
                throw refused;
            }
            return body.readAllBytes();
        } catch (IOException e) {
            throw new TransportException("failure reading a history bundle from " + base, e);
        }
    }

    /**
     * Imports a history bundle (from {@link #exportHistory}) as a new project {@code projectId}; the caller owns it.
     *
     * <p><b>As raw bytes, not base64 in JSON.</b> The JSON route wraps the bundle in a base64 string, a third
     * larger, inside a body the server caps at {@code vellum.request.max-bytes} (256 MiB by default): a
     * 198 MiB bundle went over at 264 MiB and was refused, so a client could not move a library of about a
     * hundred thousand tracks to a server at all. {@code importHistoryBinary} takes the bundle as the body, under
     * a ceiling of its own sized for histories ({@code vellum.import.max-bytes}).
     *
     * <p>A server from before that route answers {@code no route}, and only then does this fall back to the JSON
     * route, which is what such a server has always taken. Any other refusal is the server's answer about the
     * import and is thrown as it is.
     *
     * <p>Repeated if the session had expired ({@link #withAutoReauthentication}). A server that had imported the
     * bundle after all refuses the second one, because the project exists.
     */
    public void importHistory(String projectId, byte[] bundle) {
        try {
            againIfTheSessionHadExpired(() -> send(HttpRequest.newBuilder(
                            base.resolve("/projects/" + seg(projectId) + "/importHistoryBinary"))
                    .header("Content-Type", "application/octet-stream")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(bundle))));
        } catch (IllegalArgumentException refused) {
            if (refused.getMessage() == null || !refused.getMessage().contains("no route:")) {
                throw refused;
            }
            Map<String, Object> body = Json.obj("bundle", java.util.Base64.getEncoder().encodeToString(bundle));
            againIfTheSessionHadExpired(() -> post("/projects/" + seg(projectId) + "/importHistory", body));
        }
    }

    /** Reconnect pacing for a dropped version-event stream: immediate first retry, then capped exponential backoff. */
    private static final int MAX_SSE_RECONNECT_ATTEMPTS = 10;

    // Optional (client-diagnostics-and-metrics.md §3); null ⇒ nothing counted and no state reported.
    private volatile com.humanfactor.emf.repository.client.health.ClientHealth health;
    private static final long SSE_RECONNECT_BASE_MILLIS = 500;
    private static final long SSE_RECONNECT_MAX_MILLIS = 30_000;

    /**
     * Subscribes to a project's {@code VersionEvent}s over SSE ({@code GET /projects/&#123;id&#125;/events},
     * spec §14.5) — real-time commit notifications for a remote server. Delivers each event to {@code listener}
     * on a daemon reader thread; the returned handle's {@code close()} ends the stream. Blocks until the server's
     * connected handshake, so no event is missed between subscribing and reading. Requires READ on the project.
     *
     * <p><b>Resilient across session expiry and stream drops.</b> The connect applies the same transparent
     * re-authentication as every other call: if the session has expired (an idle period before Real-time Updates is
     * switched on), the client re-logs-in and reconnects. And because an SSE stream is long-lived — a server restart,
     * a session invalidated mid-stream, or a network blip can sever it — the reader <em>reconnects</em> when the
     * stream ends unexpectedly (re-authenticating as needed), with a capped exponential backoff, until the caller
     * {@code close()}s it. A single event after a reconnect drives a full {@code update}, so any commits missed during
     * the gap are still caught up. It stops retrying only when the caller closes it, when the session can no longer be
     * re-established, or after a prolonged run of failures. The stream carries no per-request deadline (that would
     * sever a healthy long-lived connection); the connect timeout still bounds establishing it.
     */
    public AutoCloseable subscribeVersionEvents(String projectId,
                                                java.util.function.Consumer<com.humanfactor.emf.repository.event.VersionEvent> listener) {
        return subscribeVersionEvents(projectId, listener, new SubscriptionListener() { });
    }

    /** Told when a version-event subscription may have missed something. Called on the subscription's reader thread. */
    public interface SubscriptionListener {
        /** The stream was lost and is there again. What was committed in between was not reported. */
        default void reconnected() {
        }

        /**
         * The subscription has given up, after a prolonged run of failures or because its session can no longer be
         * re-established, and reports nothing more. Not called when the caller closed it.
         */
        default void ended() {
        }
    }

    /**
     * {@link #subscribeVersionEvents(String, java.util.function.Consumer)}, telling the caller when it may have missed
     * events. A caller that lives longer than an outage would otherwise take silence for "nothing new".
     */
    public AutoCloseable subscribeVersionEvents(String projectId,
                                                java.util.function.Consumer<com.humanfactor.emf.repository.event.VersionEvent> listener,
                                                SubscriptionListener about) {
        VersionEventSubscription subscription = new VersionEventSubscription(projectId, listener,
                java.util.Objects.requireNonNull(about, "about"));
        subscription.connectInitial(); // blocks until connected; throws if the very first connect cannot be made
        subscription.start();
        return subscription;
    }

    /**
     * Opens the version-event stream and reads past the {@code ": connected"} handshake, so the returned reader is
     * positioned on real event frames. Applies auto-reauth (re-login + retry once) on a 401, but deliberately no
     * per-request timeout — the stream is long-lived. Throws on a connect that cannot be established.
     */
    private BufferedReader openEventStream(String projectId) {
        HttpRequest.Builder builder =
                HttpRequest.newBuilder(base.resolve("/projects/" + seg(projectId) + "/events")).GET();
        String carried = sessionId;
        if (carried != null) {
            builder.setHeader(SESSION_HEADER, carried);
        }
        HttpResponse<InputStream> resp = sendStream(builder);
        if (resp.statusCode() == 401 && carried != null && reauthenticate(carried)) {
            drain(resp);
            builder.setHeader(SESSION_HEADER, sessionId);
            resp = sendStream(builder);
        }
        if (resp.statusCode() / 100 != 2) {
            // Read the refusal rather than draining it. This is the path the event-stream follower budget
            // refuses, so the server's message ("event-stream capacity reached") and its X-Vellum-Unavailable
            // are exactly what a caller needs — and this path used to discard both and substitute a literal,
            // which made a full budget indistinguishable from a draining node.
            String reason = errorBody(resp, "version-event stream unavailable");
            throw mapError(resp.statusCode(), reason,
                    resp.headers().firstValue(QUOTA_SCOPE_HEADER).orElse(null),
                    resp.headers().firstValue(CONFLICT_KIND_HEADER).orElse(null),
                    resp.headers().firstValue(UNAVAILABLE_KIND_HEADER).orElse(null),
                    retryAfterMillis(resp), resp.headers());
        }
        BufferedReader in = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8));
        String first;
        try {
            while ((first = in.readLine()) != null && first.isEmpty()) {
                // skip blank frame terminators until the ": connected" handshake
            }
        } catch (IOException e) {
            throw new TransportException("version-event stream failed to connect", e);
        }
        if (first == null) { // EOF before the handshake — the stream closed immediately
            throw new TransportException("version-event stream closed before connecting", new java.io.EOFException());
        }
        return in;
    }

    /** A resilient version-event subscription: one daemon reader that reconnects (re-authenticating) on a drop. */
    private final class VersionEventSubscription implements AutoCloseable {

        private final String projectId;
        private final java.util.function.Consumer<com.humanfactor.emf.repository.event.VersionEvent> listener;
        private final SubscriptionListener about;
        private final Thread reader;
        private volatile boolean closed;
        private volatile BufferedReader current;

        VersionEventSubscription(String projectId,
                                 java.util.function.Consumer<com.humanfactor.emf.repository.event.VersionEvent> listener,
                                 SubscriptionListener about) {
            this.about = about;
            this.projectId = projectId;
            this.listener = listener;
            this.reader = new Thread(this::runToTheEnd, "vellum-version-sse");
            this.reader.setDaemon(true);
        }

        void connectInitial() {
            current = openEventStream(projectId);
        }

        void start() {
            reader.start();
        }

        private void runToTheEnd() {
            try {
                run();
            } finally {
                if (!closed) {
                    about.ended();
                }
            }
        }

        private void run() {
            BufferedReader in = current;
            int failures = 0;
            while (!closed) {
                try {
                    readEvents(in);
                } catch (Exception streamEnded) {
                    // fall through to reconnect
                }
                if (closed) {
                    break;
                }
                // The stream ended unexpectedly (server restart, session invalidated, network blip). Reconnect —
                // immediately on the first try, then backing off — re-authenticating inside openEventStream as needed.
                BufferedReader next = null;
                while (!closed && next == null) {
                    try {
                        next = openEventStream(projectId);
                    } catch (AuthenticationException sessionUnrecoverable) {
                        return; // credentials can no longer establish a session — stop retrying
                    } catch (RuntimeException reconnectFailed) {
                        if (++failures >= MAX_SSE_RECONNECT_ATTEMPTS || !sleep(backoffMillis(failures))) {
                            return; // gave up after a prolonged outage, or the caller interrupted us
                        }
                    }
                }
                if (next == null) {
                    break;
                }
                if (closed) { // closed while we were reconnecting — drop the fresh stream and stop
                    closeQuietly(next);
                    break;
                }
                in = next;
                current = next;
                failures = 0;
                about.reconnected();
            }
        }

        private void readEvents(BufferedReader in) throws IOException {
            String line;
            while ((line = in.readLine()) != null) {
                // Checked here, not only in run()'s loop, because close() is deliberately asynchronous: it flips
                // this flag and hands the actual socket close to a throwaway thread so a UI thread toggling
                // Real-time Updates off is never blocked draining a connection. That leaves a window in which the
                // socket is still open and this reader is still parked in readLine(), and without this check an
                // event arriving in that window is delivered to a listener that has already been closed — the
                // workbench applies an update after the user switched updates off.
                //
                // Cheap to close and cheap to check: the flag is volatile, and by the time any caller observes
                // close() returning, a subsequent commit costs a network round trip, so the write is long visible.
                if (closed) {
                    return;
                }
                if (line.startsWith("data:")) {
                    Map<String, Object> m = Json.parseObject(line.substring(5).trim());
                    listener.accept(new com.humanfactor.emf.repository.event.VersionEvent(
                            (String) m.get("projectId"), (String) m.get("branch"),
                            VersionId.of((String) m.get("version"))));
                }
            }
        }

        @Override
        public void close() {
            closed = true;
            reader.interrupt(); // interrupts a backoff sleep between reconnects
            // Close the stream on a throwaway daemon thread: closing a still-open streamed response can block the
            // caller while the client drains the connection, and close() is called from the UI thread (toggling
            // Real-time Updates off, or shutting the workbench down) — it must return immediately. Closing from
            // another thread still unblocks the reader's in-progress readLine.
            BufferedReader stream = current;
            if (stream != null) {
                Thread closer = new Thread(() -> closeQuietly(stream), "vellum-version-sse-closer");
                closer.setDaemon(true);
                closer.start();
            }
        }
    }

    private static long backoffMillis(int failures) {
        long millis = SSE_RECONNECT_BASE_MILLIS << Math.min(failures, 6); // 500ms → 32s, then capped
        return Math.min(millis, SSE_RECONNECT_MAX_MILLIS);
    }

    private static boolean sleep(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    // ---- presence WebSocket channel (design note presence-websocket-channel.md) ----------------------------------

    /** A live, bidirectional presence connection: send text frames and reconnect transparently on a drop. */
    public interface PresenceConnection extends AutoCloseable {

        /** Send one text frame (asynchronous, serialized so a burst never overlaps a pending send; best-effort). */
        void send(String text);

        /** Stop reconnecting and close the socket. Non-blocking; idempotent. */
        @Override
        void close();
    }

    /**
     * Open a bidirectional presence channel to {@code ws(s)://host/presence/{projectId}} (design note
     * {@code presence-websocket-channel.md}) — the presence counterpart of {@link #subscribeVersionEvents}. Inbound
     * text frames are delivered to {@code onText} on the WebSocket reader; after a dropped connection is
     * re-established, {@code onReconnect} runs so the caller can re-announce its position on the fresh socket.
     *
     * <p><b>Resilient like the version-event stream.</b> The handshake carries the session and transparently
     * re-authenticates once on a session-rejected (401/403) status; a dropped socket reconnects with the same capped
     * exponential backoff, re-authenticating as needed, until {@link PresenceConnection#close()} or a prolonged
     * outage. Presence is advisory, so a send while disconnected is dropped — the reconnect's {@code onReconnect}
     * re-announce restores the view.
     */
    public PresenceConnection openPresenceChannel(String projectId,
            java.util.function.Consumer<String> onText, Runnable onReconnect) {
        PresenceWebSocketConnection connection =
                new PresenceWebSocketConnection("presence", projectId, onText, onReconnect);
        connection.connectInitial(); // blocks until connected; throws if the very first connect cannot be made
        return connection;
    }

    /**
     * Open a bidirectional <b>speculation</b> channel to {@code ws(s)://host/speculation/{projectId}}
     * (offline-client spec §10.6) — the channel that carries a peer's uncommitted operations for preview.
     *
     * <p>Identical plumbing to {@link #openPresenceChannel}: the same handshake, the same transparent 401 re-auth, the
     * same terminal 403, the same capped-backoff reconnect. Only the path differs, which is why it is the same class
     * with a different prefix rather than a second copy — the resilience behaviour here is security-relevant (a
     * revoked READ must stick) and two copies of it would be two places for that to stop being true.
     *
     * <p>The one difference that matters is what {@code onReconnect} must do. A presence channel re-announces its
     * position, because presence is an absolute snapshot. A speculation channel cannot resume: while it was down it
     * missed frames, so the caller's {@code onReconnect} must <em>drop every preview</em> rather than continue a
     * numbered stream across the gap. {@code SpeculationTransport.Sink.reset} is that contract.
     */
    public PresenceConnection openSpeculationChannel(String projectId,
            java.util.function.Consumer<String> onText, Runnable onReconnect) {
        PresenceWebSocketConnection connection =
                new PresenceWebSocketConnection("speculation", projectId, onText, onReconnect);
        connection.connectInitial();
        return connection;
    }

    private URI channelUri(String channel, String projectId) {
        String wsScheme = "https".equalsIgnoreCase(base.getScheme()) ? "wss" : "ws";
        return URI.create(wsScheme + "://" + base.getAuthority() + "/" + channel + "/" + seg(projectId));
    }

    /** The HTTP status a failed handshake was rejected with, or -1 if the failure was not an HTTP rejection. */
    private static int handshakeStatus(java.util.concurrent.CompletionException handshakeFailure) {
        Throwable cause = handshakeFailure.getCause();
        if (cause instanceof java.net.http.WebSocketHandshakeException handshake) {
            return handshake.getResponse().statusCode();
        }
        return -1;
    }

    /**
     * A resilient push WebSocket: reconnects (re-authenticating) on a drop; sends serialized on a worker.
     *
     * <p>Serves both {@code /presence/{id}} and {@code /speculation/{id}} — {@code channel} is the path segment and
     * the thread-name suffix. Kept one class because the valuable part is the 401/403/backoff behaviour, not the path.
     */
    private final class PresenceWebSocketConnection implements PresenceConnection {

        private final String channel;
        private final String projectId;
        private final java.util.function.Consumer<String> onText;
        private final Runnable onReconnect;
        private final java.util.concurrent.ExecutorService reconnector;
        private final java.util.concurrent.ExecutorService sender;
        private final java.util.concurrent.atomic.AtomicBoolean reconnecting =
                new java.util.concurrent.atomic.AtomicBoolean();
        private volatile java.net.http.WebSocket socket;
        private volatile boolean closed;

        PresenceWebSocketConnection(String channel, String projectId, java.util.function.Consumer<String> onText,
                Runnable onReconnect) {
            this.channel = channel;
            this.projectId = projectId;
            this.onText = onText;
            this.onReconnect = onReconnect;
            this.reconnector = daemonExecutor("vellum-" + channel + "-reconnect");
            this.sender = daemonExecutor("vellum-" + channel + "-send");
        }

        void connectInitial() {
            this.socket = handshake(newListener());
        }

        private java.net.http.WebSocket.Listener newListener() {
            return new java.net.http.WebSocket.Listener() {
                private final StringBuilder buffer = new StringBuilder();

                @Override
                public void onOpen(java.net.http.WebSocket webSocket) {
                    webSocket.request(Long.MAX_VALUE); // demand every frame; presence frames are small
                }

                @Override
                public java.util.concurrent.CompletionStage<?> onText(java.net.http.WebSocket webSocket,
                        CharSequence data, boolean last) {
                    buffer.append(data);
                    if (last) {
                        String frame = buffer.toString();
                        buffer.setLength(0);
                        try {
                            onText.accept(frame);
                        } catch (RuntimeException ignored) {
                            // a listener must never break the reader
                        }
                    }
                    return null;
                }

                @Override
                public java.util.concurrent.CompletionStage<?> onClose(java.net.http.WebSocket webSocket,
                        int statusCode, String reason) {
                    scheduleReconnect();
                    return null;
                }

                @Override
                public void onError(java.net.http.WebSocket webSocket, Throwable error) {
                    scheduleReconnect();
                }
            };
        }

        /**
         * Perform the upgrade. A 401 (expired/absent session) transparently re-authenticates and retries once; a 403
         * (a valid session without READ) is terminal — it throws {@link AccessDeniedException} so the reconnect loop
         * gives up rather than hammering a denied resource. This is what makes a revoked READ stick.
         */
        private java.net.http.WebSocket handshake(java.net.http.WebSocket.Listener listener) {
            URI uri = channelUri(channel, projectId);
            String carried = sessionId;
            java.net.http.WebSocket.Builder builder = http.newWebSocketBuilder();
            if (carried != null) {
                builder.header(SESSION_HEADER, carried);
            }
            try {
                return builder.buildAsync(uri, listener).join();
            } catch (java.util.concurrent.CompletionException rejected) {
                int status = handshakeStatus(rejected);
                if (status == 403) {
                    throw new AccessDeniedException(channel + " denied — no READ on " + projectId);
                }
                if (status == 401 && carried != null && reauthenticate(carried)) {
                    return http.newWebSocketBuilder().header(SESSION_HEADER, sessionId)
                            .buildAsync(uri, listener).join();
                }
                throw rejected; // other statuses or no re-auth available → retryable by the reconnect loop
            }
        }

        private void scheduleReconnect() {
            if (closed || !reconnecting.compareAndSet(false, true)) {
                return; // shutting down, or a reconnect is already in flight
            }
            reconnector.execute(this::reconnectLoop);
        }

        private void reconnectLoop() {
            reportHealth(h -> h.streamDisconnected());
            int failures = 0;
            java.net.http.WebSocket next = null;
            while (!closed && next == null) {
                try {
                    next = handshake(newListener());
                } catch (AuthenticationException | AccessDeniedException unrecoverable) {
                    reconnecting.set(false);
                    return; // session cannot be re-established, or READ was revoked — stop retrying
                } catch (RuntimeException retry) {
                    if (++failures >= MAX_SSE_RECONNECT_ATTEMPTS || !sleep(backoffMillis(failures))) {
                        reconnecting.set(false);
                        return; // gave up after a prolonged outage, or interrupted
                    }
                }
            }
            reconnecting.set(false);
            if (closed) {
                if (next != null) {
                    next.abort();
                }
                return;
            }
            socket = next;
            reportHealth(h -> h.streamReconnected());
            try {
                onReconnect.run(); // re-announce the local position on the fresh socket
            } catch (RuntimeException ignored) {
                // best-effort
            }
        }

        @Override
        public void send(String text) {
            if (closed) {
                return;
            }
            sender.execute(() -> {
                java.net.http.WebSocket s = socket;
                if (s != null && !closed) {
                    try {
                        s.sendText(text, true).join(); // serialized here → never overlaps a pending send
                    } catch (RuntimeException sendFailed) {
                        // advisory — a failed send is dropped; the drop's reconnect + re-announce recovers state
                    }
                }
            });
        }

        @Override
        public void close() {
            closed = true;
            reconnector.shutdownNow(); // interrupts a backoff sleep between reconnects
            sender.shutdownNow();
            java.net.http.WebSocket s = socket;
            if (s != null) {
                s.abort(); // immediate, non-blocking
            }
        }
    }

    private static java.util.concurrent.ExecutorService daemonExecutor(String name) {
        return java.util.concurrent.Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        });
    }

    private static void closeQuietly(java.io.Closeable resource) {
        if (resource != null) {
            try {
                resource.close();
            } catch (Exception ignored) {
                // best-effort
            }
        }
    }

    /** Lists a project's role grants (M8 extension) — requires ADMINISTER on the project. */
    public Map<String, Role> listGrants(String projectId) {
        Map<String, Object> resp = get("/projects/" + seg(projectId) + "/acl");
        Map<?, ?> raw = (Map<?, ?>) resp.get("grants");
        Map<String, Role> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : raw.entrySet()) {
            out.put((String) e.getKey(), Role.valueOf((String) e.getValue()));
        }
        return out;
    }

    /**
     * Grants or changes a user's role on a project (M8 extension) — requires ADMINISTER. The server rejects a
     * change that would demote the project's last ADMIN.
     */
    public void grantRole(String projectId, String username, Role role) {
        put("/projects/" + seg(projectId) + "/acl/" + seg(username), Json.obj("role", role.name()));
    }

    /**
     * Revokes a user's grant on a project (M8 extension) — requires ADMINISTER. The server rejects revoking the
     * project's last ADMIN.
     */
    public void revokeRole(String projectId, String username) {
        delete("/projects/" + seg(projectId) + "/acl/" + seg(username));
    }

    // ---- blob streaming (spec §14.6) -------------------------------------------

    /** Uploads a blob and returns its content-addressed reference (deduplicated server-side). */
    public BlobRef putBlob(byte[] data) {
        return putBlob(HttpRequest.BodyPublishers.ofByteArray(data), data.length >= LARGE);
    }

    /**
     * Streams a blob upload from an {@link InputStream} without holding it whole in memory (spec §3.2). What has been
     * sent is kept until the upload ends, in a temporary file if it is large, so that all of it can be sent again when
     * the session turns out to have expired ({@link #withAutoReauthentication}). The stream is not closed.
     */
    public BlobRef putBlob(InputStream data) {
        try (ReplayableBody body = new ReplayableBody(data)) {
            boolean large = signsInAgain() && body.fillsMemory();
            return putBlob(HttpRequest.BodyPublishers.ofInputStream(body), large);
        } catch (IOException e) {
            throw new TransportException("cannot read the content to upload to " + base, e);
        }
    }

    /** Uploading twice is safe, because a blob is stored under the hash of its content. */
    private BlobRef putBlob(HttpRequest.BodyPublisher body, boolean large) {
        return againIfTheSessionHadExpired(() -> upload(body, large));
    }

    private BlobRef upload(HttpRequest.BodyPublisher body, boolean large) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(base.resolve("/blobs"))
                .header("Content-Type", "application/octet-stream")
                .POST(body);
        return new BlobRef((String) send(builder, large).get("ref"));
    }

    /** Downloads a blob's bytes. */
    public byte[] getBlob(BlobRef ref) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        getBlob(ref, out);
        return out.toByteArray();
    }

    /** Streams a blob download straight into {@code sink} without buffering it whole (spec §3.2). */
    public void getBlob(BlobRef ref, OutputStream sink) {
        HttpResponse<InputStream> resp = exchangeStream(
                HttpRequest.newBuilder(base.resolve("/blobs/" + seg(ref.hash()))).GET());
        try (InputStream in = resp.body()) {
            if (resp.statusCode() / 100 != 2) {
                String body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                Map<String, Object> json = body.isEmpty() ? Map.of() : Json.parseObject(body);
                throw mapError(resp.statusCode(),
                        String.valueOf(json.getOrDefault("error", "HTTP " + resp.statusCode())),
                        resp.headers().firstValue(QUOTA_SCOPE_HEADER).orElse(null),
                        resp.headers().firstValue(CONFLICT_KIND_HEADER).orElse(null),
                        resp.headers().firstValue(UNAVAILABLE_KIND_HEADER).orElse(null),
                        retryAfterMillis(resp), resp.headers());
            }
            in.transferTo(sink);
        } catch (IOException e) {
            throw new TransportException("failure reading blob stream from " + base, e);
        }
    }

    // ---- HTTP plumbing ---------------------------------------------------------

    private CheckoutResult decodeCheckout(Map<String, Object> resp) {
        return new CheckoutResult(
                WireCodec.decodeProject(resp.get("project")),
                VersionId.of((String) resp.get("version")),
                (String) resp.get("branch"));
    }

    /** Reads a streamed (NDJSON) checkout: header line, then one element per line. */
    private CheckoutResult receiveCheckoutStream(String pathAndQuery) {
        HttpResponse<InputStream> resp = exchangeStream(
                HttpRequest.newBuilder(base.resolve(pathAndQuery)).header("Accept-Encoding", HttpCompression.GZIP).GET());
        // Inflated here rather than by the handler, because this path deliberately never buffers the body: gzip
        // is a stream format, so a GZIPInputStream keeps the element-at-a-time decode the caller asked for.
        try (InputStream body = HttpCompression.inflate(
                     resp.body(), resp.headers().firstValue("content-encoding").orElse(null));
             BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            if (resp.statusCode() / 100 != 2) {
                // The discriminating headers are read here too, not passed as nulls. This path used to drop
                // them, so a streamed checkout refused by a shed node reported the wrong 503 even on a server
                // that said which one it was.
                throw mapError(resp.statusCode(), errorMessage(reader, resp.statusCode()),
                        resp.headers().firstValue(QUOTA_SCOPE_HEADER).orElse(null),
                        resp.headers().firstValue(CONFLICT_KIND_HEADER).orElse(null),
                        resp.headers().firstValue(UNAVAILABLE_KIND_HEADER).orElse(null),
                        LockUnavailableException.UNKNOWN_LEASE, resp.headers());
            }
            Map<String, Object> header = Json.parseObject(reader.readLine());
            InMemoryProject project = new InMemoryProject();
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                if (!line.isBlank()) {
                    project.addElement(WireCodec.decodeElement(Json.parse(line)));
                }
            }
            return new CheckoutResult(project, VersionId.of((String) header.get("version")),
                    (String) header.get("branch"));
        } catch (IOException e) {
            throw new TransportException("failure reading checkout stream from " + base, e);
        }
    }

    private static String errorMessage(BufferedReader reader, int status) throws IOException {
        StringBuilder body = new StringBuilder();
        for (String line = reader.readLine(); line != null; line = reader.readLine()) {
            body.append(line);
        }
        if (body.isEmpty()) {
            return "HTTP " + status;
        }
        Map<String, Object> json = Json.parseObject(body.toString());
        return String.valueOf(json.getOrDefault("error", "HTTP " + status));
    }

    /** From this size on, the client asks whether its session is still good before it sends a request. */
    private static final int LARGE = ReplayableBody.IN_MEMORY;

    /** Whether there is a session, and the credentials to replace it when it has expired. */
    private boolean signsInAgain() {
        return sessionId != null && reauthUsername != null;
    }

    /**
     * Asks the server for something small before something {@link #LARGE} is sent, so that an expired session is found
     * out first and not after the whole content has gone out for nothing. It costs one round trip.
     *
     * <p>HTTP has {@code Expect: 100-continue} for this, and it is not used. The JDK's client then waits for an answer
     * that a proxy or server which ignores the header never sends, and the JDK's own server says to go on before it
     * has looked at the session. A request of its own works with every server, older ones included.
     *
     * <p>If signing in fails, the request is not sent. Any other answer is left to the request itself. The session can still expire
     * in between, for which {@link #againIfTheSessionHadExpired} stays.
     */
    private void signInAgainIfTheSessionHasExpired() {
        if (!signsInAgain()) {
            return;
        }
        String carried = sessionId;
        // One lookup by key, on a route that looks at the session first.
        HttpRequest.Builder question = HttpRequest.newBuilder(base.resolve("/metamodels?nsUri=" + q("vellum:session")))
                .GET().setHeader(SESSION_HEADER, carried);
        applyRequestTimeout(question);
        HttpResponse<String> answer = exchange(question);
        if (answer.statusCode() == 401 && !reauthenticate(carried)) {
            parse(answer); // throws: without a session there is no point in sending the content
        }
    }

    /**
     * Makes {@code request}, and once more if the session had expired without the client being told. For the routes on
     * which the server refuses an expired session <em>before</em> it reads the content, and then closes the
     * connection: {@link #send} sees the 401 of a small request; a large one is still being written, so all the client
     * sees is that the connection broke. A small call tells the two apart: only if that had to sign in again was the
     * session the reason.
     *
     * <p>The connection can also have broken after the server did what was asked, just before the session expired. So
     * this is only for a request that does no harm when it is made twice.
     */
    private <T> T againIfTheSessionHadExpired(java.util.function.Supplier<T> request) {
        String carried = sessionId;
        try {
            return request.get();
        } catch (TransportException broken) {
            if (carried == null || reauthUsername == null || !(broken.getCause() instanceof IOException)
                    || broken.getCause() instanceof HttpTimeoutException) {
                throw broken;
            }
            try {
                listProjects();
            } catch (RuntimeException stillUnavailable) {
                broken.addSuppressed(stillUnavailable);
                throw broken;
            }
            if (carried.equals(sessionId)) {
                throw broken; // the session was good, so the connection broke for another reason
            }
            return request.get();
        }
    }

    private Map<String, Object> get(String pathAndQuery) {
        return send(HttpRequest.newBuilder(base.resolve(pathAndQuery)).GET());
    }

    private Map<String, Object> post(String path, Map<String, Object> body) {
        return post(path, body, Map.of());
    }

    private Map<String, Object> post(String path, Map<String, Object> body, Map<String, String> headers) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(base.resolve(path))
                .header("Content-Type", "application/json");
        builder.POST(jsonBody(body, builder));
        headers.forEach(builder::header);
        return send(builder);
    }

    private Map<String, Object> put(String path, Map<String, Object> body) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(base.resolve(path))
                .header("Content-Type", "application/json");
        return send(builder.PUT(jsonBody(body, builder)));
    }

    /**
     * The JSON body, gzipped above {@link HttpCompression#MIN_WORTH_COMPRESSING} with the header to say so.
     *
     * <p>Uploads are the direction that matters on an asymmetric link — a commit carries the operations, and a
     * 200-operation package is 29 KB of JSON against 1.2 KB gzipped. A commit below the threshold goes as it is,
     * because a {@code headOf} does not need a compressor.
     */
    private static HttpRequest.BodyPublisher jsonBody(Map<String, Object> body, HttpRequest.Builder builder) {
        byte[] json = Json.write(body).getBytes(StandardCharsets.UTF_8);
        if (json.length < HttpCompression.MIN_WORTH_COMPRESSING) {
            return HttpRequest.BodyPublishers.ofByteArray(json);
        }
        try {
            byte[] gzipped = HttpCompression.deflate(json);
            builder.header("Content-Encoding", HttpCompression.GZIP);
            return HttpRequest.BodyPublishers.ofByteArray(gzipped);
        } catch (IOException e) {
            return HttpRequest.BodyPublishers.ofByteArray(json); // compression is an optimisation, never a gate
        }
    }

    private Map<String, Object> delete(String path) {
        return send(HttpRequest.newBuilder(base.resolve(path)).DELETE());
    }

    private Map<String, Object> send(HttpRequest.Builder builder) {
        return send(builder, builder.build().bodyPublisher()
                .map(HttpRequest.BodyPublisher::contentLength).orElse(0L) >= LARGE);
    }

    private Map<String, Object> send(HttpRequest.Builder builder, boolean large) {
        if (large) {
            signInAgainIfTheSessionHasExpired();
        }
        // Asked for on every request, at the one place every request passes through. A server that does not
        // compress ignores it and sends plain bytes, which INFLATING passes straight through.
        builder.header("Accept-Encoding", HttpCompression.GZIP);
        builder.header(com.humanfactor.emf.repository.logging.CorrelationContext.HEADER,
                com.humanfactor.emf.repository.logging.CorrelationContext.currentOrNew());
        builder.header(com.humanfactor.emf.repository.tracing.TraceContext.HEADER,
                com.humanfactor.emf.repository.tracing.TraceContext.currentTraceparent());
        applyRequestTimeout(builder);
        String carried = sessionId;
        if (carried != null) {
            builder.setHeader(SESSION_HEADER, carried);
        }
        HttpResponse<String> resp = exchange(builder);
        // Transparent session recovery: an idle period can expire the server session, so a request that carried a
        // now-stale token comes back 401 (no such session / session expired). If auto-reauth is enabled, re-login and
        // retry the request once with the fresh token — the rejected first attempt had no effect, so this is safe.
        if (resp.statusCode() == 401 && carried != null && reauthenticate(carried)) {
            builder.setHeader(SESSION_HEADER, sessionId);
            resp = exchange(builder);
        }
        return parse(resp);
    }

    /**
     * A body handler that reads bytes and inflates them when the response says {@code Content-Encoding: gzip}.
     *
     * <p>Written as a handler rather than a wrapper around {@link HttpResponse} because a handler is given the
     * {@code ResponseInfo} — headers included — which is exactly what deciding whether to inflate needs, and it
     * hands back an {@code HttpResponse<String>} that every caller here already expects.
     */
    private static final HttpResponse.BodyHandler<String> INFLATING = info ->
            HttpResponse.BodySubscribers.mapping(
                    HttpResponse.BodySubscribers.ofByteArray(),
                    bytes -> inflate(bytes, info.headers().firstValue("content-encoding").orElse(null)));

    private static String inflate(byte[] bytes, String contentEncoding) {
        if (!HttpCompression.isGzipped(contentEncoding)) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        try (InputStream in = HttpCompression.inflate(new ByteArrayInputStream(bytes), contentEncoding)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new TransportException("the server sent a gzipped body that could not be inflated", e);
        }
    }

    /**
     * Sends a built request, translating transport failures — no session/retry policy (that is {@link #send}'s
     * job).
     *
     * <p><b>The body is read as bytes and inflated here because {@code java.net.http.HttpClient} will not do
     * it.</b> Unlike most HTTP clients it neither sends {@code Accept-Encoding} nor decodes
     * {@code Content-Encoding}: ask for gzip without decoding and every response parses as garbage. So the
     * header is set on the way out (see {@link #withCompression}) and the response is decoded on the way back,
     * as a pair. A server that ignores the header sends plain bytes and this passes them through.
     */
    private HttpResponse<String> exchange(HttpRequest.Builder builder) {
        try {
            return exchangeOrFail(builder);
        } catch (TransportException noAnswer) {
            // Wrapped rather than reported at each of the five throw sites below: one of them was added after the
            // others (the retry-once path), which is exactly how a site gets missed and a counter quietly
            // under-reports the thing it exists to count.
            reportHealth(h -> h.exchangeFailed());
            // Typed, at the throw site: the class name is the diagnosis. A record saying NodeOverloadedException
            // carries "wait here" where NodeDrainingException carries "leave this node", and a capture that
            // flattened both into "the exchange failed" would throw away the only thing the wire distinction buys.
            reportHealth(h -> h.incidents().recordThrown("exchange", noAnswer));
            throw noAnswer;
        }
    }

    private HttpResponse<String> exchangeOrFail(HttpRequest.Builder builder) {
        AtomicBoolean answered = new AtomicBoolean();
        try {
            return attempt(builder, answered);
        } catch (HttpTimeoutException e) {
            throw new TransportException("request to " + base + " timed out", e);
        } catch (IOException e) {
            if (!endedEarly(e)) {
                throw new TransportException("transport failure calling " + base, e);
            }
            if ((answered.get() || brokeOffInTheHead(e)) && !harmlessTwice(builder.build())) {
                throw new TransportException("the connection to " + base
                        + " ended in the middle of the answer, so the request may have been carried out", e);
            }
            // Nothing came back, or asking again does no harm — retry once, which gets a fresh connection.
            try {
                return attempt(builder, answered);
            } catch (HttpTimeoutException retryTimeout) {
                throw new TransportException("request to " + base + " timed out", retryTimeout);
            } catch (IOException retryFailure) {
                throw new TransportException("transport failure calling " + base
                        + " (retried once after the connection closed early)", retryFailure);
            } catch (InterruptedException retryInterrupt) {
                Thread.currentThread().interrupt();
                throw new TransportException("interrupted calling " + base, retryInterrupt);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TransportException("interrupted calling " + base, e);
        }
    }

    /** One attempt, which sets {@code answered} once the head of a response has arrived. */
    private HttpResponse<String> attempt(HttpRequest.Builder builder, AtomicBoolean answered)
            throws IOException, InterruptedException {
        HttpResponse<String> resp = http.send(builder.build(), info -> {
            answered.set(true);
            return INFLATING.apply(info);
        });
        lastResponseVersion = resp.version();
        return resp;
    }

    /**
     * Whether {@code failure} is the connection ending before the whole response had arrived. A request is made again
     * after that if <b>not a single byte of a response</b> had come, or if it is {@link #harmlessTwice}.
     *
     * <h2>Why a request without any response is retried</h2>
     * An HTTP/1.1 client pools keep-alive connections, and a server may close one at any moment — an idle timeout,
     * a request count limit, a node going down in a fleet. When the close lands between the client taking a
     * connection out of the pool and the server reading from it, the request is written into a socket that is
     * already finished and the client reads EOF where the status line should be. Nothing was served, so nothing
     * happened, and the fix everywhere is the same: try once more, which cannot reuse the dead connection because
     * it is gone.
     *
     * <p>Observed rather than anticipated: one run in twenty of the full reactor failed
     * {@code FleetSeamsTest.aSyncLockTakenOnOneNodeIsHonouredOnAnother} with exactly this — {@code EOFException:
     * EOF reached while reading} under {@code HTTP/1.1 header parser received no bytes}, on the request after an
     * error response on the same pooled connection. The nineteen clean runs are the point: it is rare, it is real,
     * and it surfaces to a caller as a failed lock or a failed commit for no reason the caller can act on.
     *
     * <p>The restriction to no response is what keeps this safe for a {@code POST}. A retry is sound only
     * when the first attempt provably had no effect, and "the response head never began" is that proof for the
     * overwhelmingly common cause, a connection the server had already closed. A failure <em>after</em> bytes
     * arrived means the server was answering, so the request was processed, and retrying it would be a second
     * commit. The {@code EOFException} alone does not tell: the JDK reports it wherever the response ends, so what had
     * arrived is asked separately ({@link #attempt}, {@link #brokeOffInTheHead}). The residual case, a server that read the request and died before writing anything, is covered by the commit idempotency
     * token (spec §14.3), which deduplicates a repeated commit server-side.
     */
    private static boolean endedEarly(IOException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof EOFException) {
                return true;
            }
            if (cause.getCause() == cause) {
                break; // a self-referential cause chain; nothing more to learn and not worth looping over
            }
        }
        return false;
    }

    /**
     * Whether the connection ended between the first byte of a response and the end of its headers. No handler has been
     * called by then, and only the JDK's message tells it from no response: "parsing HTTP/1.1 status line, receiving
     * [HTT], parser state [STATUS_LINE]" and not "HTTP/1.1 header parser received no bytes".
     */
    private static boolean brokeOffInTheHead(IOException failure) {
        return failure.getMessage() != null && failure.getMessage().contains("parser state [");
    }

    /** A read, or a commit, which always has a token by which the server knows it again. */
    private static boolean harmlessTwice(HttpRequest request) {
        return request.method().equals("GET") || request.headers().firstValue(IDEMPOTENCY_HEADER).isPresent();
    }

    /**
     * Sends a streaming GET with the same transparent session recovery as {@link #send}: on a 401 for a request that
     * carried a session, re-login and retry once. Reads are idempotent, so the retry is always safe. Returns the final
     * response — 2xx for the caller to stream, or a non-2xx (a non-auth error, or a 401 that re-login could not clear)
     * for the caller to map with its own error handling.
     */
    private HttpResponse<InputStream> exchangeStream(HttpRequest.Builder builder) {
        applyRequestTimeout(builder);
        String carried = sessionId;
        if (carried != null) {
            builder.setHeader(SESSION_HEADER, carried);
        }
        HttpResponse<InputStream> resp = sendStream(builder);
        if (resp.statusCode() == 401 && carried != null && reauthenticate(carried)) {
            drain(resp); // discard the rejected response's body before reusing the connection
            builder.setHeader(SESSION_HEADER, sessionId);
            resp = sendStream(builder);
        }
        return resp;
    }

    private HttpResponse<InputStream> sendStream(HttpRequest.Builder builder) {
        try {
            HttpResponse<InputStream> resp = http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            lastResponseVersion = resp.version();
            return resp;
        } catch (HttpTimeoutException e) {
            throw new TransportException("request to " + base + " timed out", e);
        } catch (IOException e) {
            throw new TransportException("transport failure calling " + base, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TransportException("interrupted calling " + base, e);
        }
    }

    /** Discards a response body we are not going to read (a 401 we are about to retry), best-effort. */
    /**
     * The {@code error} field of a JSON error body, or {@code fallback} when there is nothing readable.
     *
     * <p>Consumes the body, so it replaces {@link #drain} on a path that is about to throw — the body is not
     * being discarded there, it is the only place the server explains itself.
     */
    private static String errorBody(HttpResponse<InputStream> resp, String fallback) {
        try (InputStream body = resp.body()) {
            String text = new String(body.readAllBytes(), StandardCharsets.UTF_8);
            if (text.isBlank()) {
                return fallback;
            }
            Object error = Json.parseObject(text).get("error");
            return error == null ? fallback : String.valueOf(error);
        } catch (RuntimeException | IOException unreadable) {
            return fallback;
        }
    }

    private static void drain(HttpResponse<InputStream> resp) {
        try (InputStream body = resp.body()) {
            body.readAllBytes();
        } catch (IOException ignored) {
            // best-effort: we are discarding an error body before retrying
        }
    }

    /** Parses a 2xx JSON body, or maps a non-2xx status to the corresponding domain exception. */
    private Map<String, Object> parse(HttpResponse<String> resp) {
        Map<String, Object> json = resp.body() == null || resp.body().isEmpty()
                ? Map.of() : Json.parseObject(resp.body());
        int status = resp.statusCode();
        if (status / 100 == 2) {
            reportHealth(h -> h.exchangeSucceeded());
            return json;
        }
        String quotaScope = resp.headers().firstValue(QUOTA_SCOPE_HEADER).orElse(null);
        String conflictKind = resp.headers().firstValue(CONFLICT_KIND_HEADER).orElse(null);
        String unavailableKind = resp.headers().firstValue(UNAVAILABLE_KIND_HEADER).orElse(null);
        // One place, because every answered response comes through here. Told apart by the SAME header the client
        // already uses to pick an exception: a shed means wait here, a drain means leave this node, and a counter
        // that merged them would lose the only thing that distinction is carried on the wire for.
        if (status == 503 && "overloaded".equals(unavailableKind)) {
            reportHealth(h -> h.exchangeShed());
        } else if (status == 503 && "maintenance".equals(unavailableKind)) {
            reportHealth(h -> h.exchangeAnswered()); // one project is closed; the node is well
        } else if (status == 503) {
            reportHealth(h -> h.exchangeRefusedDraining());
        } else {
            reportHealth(h -> h.exchangeAnswered());
        }
        String message = String.valueOf(json.getOrDefault("error", "HTTP " + status));
        if (status == 503 && "maintenance".equals(unavailableKind)) {
            // Here and not in mapError, which has no body: only a write is refused so, and every write is answered here.
            throw new ProjectInMaintenanceException(message, (String) json.get("reason"));
        }
        throw mapError(status, message, quotaScope,
                conflictKind, unavailableKind, retryAfterMillis(resp), resp.headers());
    }

    /**
     * Re-establishes an expired session by re-logging-in with the stored credentials, returning whether a live token
     * is now available. Serialized so concurrent callers re-login once: a caller whose {@code staleSessionId} is no
     * longer current reuses the session a peer just refreshed. Goes straight through {@link #exchange} (no session
     * header, no retry) so a failed re-login cannot recurse — it simply returns false and the original 401 surfaces.
     */
    private synchronized boolean reauthenticate(String staleSessionId) {
        if (reauthUsername == null) {
            return false; // auto-reauth not enabled
        }
        if (sessionId != null && !sessionId.equals(staleSessionId)) {
            return true; // a concurrent call already refreshed the session — reuse it (not our re-auth to report)
        }
        notifyReauthenticating();
        boolean succeeded = false;
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(base.resolve("/login"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            Json.write(Json.obj("username", reauthUsername, "password", reauthPassword)),
                            StandardCharsets.UTF_8));
            applyRequestTimeout(builder);
            HttpResponse<String> resp = exchange(builder);
            if (resp.statusCode() / 100 == 2 && resp.body() != null && !resp.body().isEmpty()) {
                String fresh = (String) Json.parseObject(resp.body()).get("sessionId");
                if (fresh != null) {
                    this.sessionId = fresh;
                    succeeded = true;
                }
            }
        } catch (RuntimeException reloginFailed) {
            // fall through: surface the caller's original 401 rather than a re-login error
        }
        notifyReauthenticated(succeeded);
        return succeeded;
    }

    private void reportHealth(java.util.function.Consumer<com.humanfactor.emf.repository.client.health.ClientHealth> event) {
        com.humanfactor.emf.repository.client.health.ClientHealth attached = health;
        if (attached != null) {
            event.accept(attached);
        }
    }

    private void notifyReauthenticating() {
        reportHealth(h -> h.reauthenticating());
        ReauthenticationListener listener = reauthListener;
        if (listener != null) {
            try {
                listener.onReauthenticating();
            } catch (RuntimeException ignored) {
                // an observer must never break the re-auth path
            }
        }
    }

    private void notifyReauthenticated(boolean succeeded) {
        ReauthenticationListener listener = reauthListener;
        if (listener != null) {
            try {
                listener.onReauthenticated(succeeded);
            } catch (RuntimeException ignored) {
                // an observer must never break the re-auth path
            }
        }
    }

    /**
     * Reconstructs the server-side exception type from the HTTP status. {@code quotaScope} (from the
     * {@code X-Quota-Scope} header, may be {@code null}) disambiguates a 402 between the identity and
     * tenant budgets.
     */
    /**
     * {@code Retry-After} as milliseconds, or {@link LockUnavailableException#UNKNOWN_LEASE} when absent or
     * unparseable. Only the delta-seconds form is read — the HTTP-date form would need the two clocks to agree,
     * which is the reason this value travels as a duration at all.
     */
    private static long retryAfterMillis(HttpResponse<?> resp) {
        String header = resp.headers().firstValue("Retry-After").orElse(null);
        if (header == null) {
            return LockUnavailableException.UNKNOWN_LEASE;
        }
        try {
            return Long.parseLong(header.trim()) * 1000L;
        } catch (NumberFormatException notDeltaSeconds) {
            return LockUnavailableException.UNKNOWN_LEASE;
        }
    }

    /** One response header, or {@code null} — including when a server predates it and sent none. */
    private static String header(java.net.http.HttpHeaders headers, String name) {
        return headers == null ? null : headers.firstValue(name).orElse(null);
    }

    /** A percent-encoded header's value; null for one that is absent or that a proxy has mangled. */
    private static String decoded(String value) {
        try {
            return value == null ? null : java.net.URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException mangled) {
            return null;
        }
    }

    private static RuntimeException mapError(int status, String message, String quotaScope,
            String conflictKind, String unavailableKind, long retryAfterMillis,
            java.net.http.HttpHeaders headers) {
        return switch (status) {
            case 401 -> new AuthenticationException(message);
            case 402 -> switch (quotaScope == null ? "identity" : quotaScope) {
                case "tenant" -> new TenantQuotaExceededException(message);
                case "project" -> new ProjectQuotaExceededException(message);
                case "branch" -> new BranchQuotaExceededException(message);
                case "role" -> new RoleQuotaExceededException(message);
                case "window" -> new WindowedQuotaExceededException(message);
                case "operation-type" -> new OperationTypeQuotaExceededException(message);
                case "metamodel-type" -> new MetamodelTypeQuotaExceededException(message);
                default -> new IdentityQuotaExceededException(message);
            };
            case 403 -> new AccessDeniedException(message);
            // 451 is a refusal on jurisdictional grounds, and the server picked it over 403 precisely so a
            // caller could tell "your credentials are wrong" from "retry against the right fleet". Until this
            // case existed the client collapsed it into TransportException("server error 451: …"), so the
            // distinction survived as text and a caller acting on it had to match a message.
            // The three parts come straight from the headers rather than being extracted at every call site
            // like quotaScope and the two kinds above: those pick WHICH exception a status becomes, so one
            // string each is all mapError needs, while these are payload for one type and extracting them
            // four times over would be four chances to forget one.
            case 451 -> new ResidencyViolationException(message,
                    header(headers, RESIDENCY_TENANT_HEADER),
                    header(headers, RESIDENCY_PINNED_HEADER),
                    header(headers, RESIDENCY_NODE_HEADER));
            // 409 carries more than one domain outcome, told apart by X-Vellum-Conflict. Absent (an older
            // server, or a path that does not forward the header) falls back to CommitRejectedException, which is
            // what every 409 used to become.
            case 409 -> switch (conflictKind == null ? "commit-rejected" : conflictKind) {
                case "last-admin" -> new LastAdminException(message);
                case "already-exists" -> new AlreadyExistsException(message);
                case "model-upgraded" -> new ModelUpgradedException(message, decoded(header(headers, METAMODEL_HEADER)));
                // The versions are deliberately not carried: the reason is what a client branches on, and shipping
                // ids it cannot resolve against its own history would invite comparisons that mean nothing. A
                // client that needs the head asks for it.
                case "stale-base" -> new CommitRejectedException(
                        message, CommitRejectedException.Reason.STALE_BASE, null, null);
                case "locked" -> new CommitRejectedException(
                        message, CommitRejectedException.Reason.LOCKED, null, null);
                case "metamodel-skew" -> new CommitRejectedException(
                        message, CommitRejectedException.Reason.METAMODEL_SKEW, null, null);
                default -> new CommitRejectedException(message); // older server: Reason.UNKNOWN
            };
            case 413 -> new PayloadTooLargeException(message);
            case 422 -> new ValidationException(message);
            case 423 -> new LockUnavailableException(message, retryAfterMillis);
            case 429 -> new RateLimitedException(message);
            // 503 is two opposite instructions behind one status, told apart by X-Vellum-Unavailable.
            // Draining says LEAVE THIS NODE; overloaded says WAIT AND COME BACK — a client that answers an
            // overload by moving to a peer redistributes the load it was asked to relieve. Absent (an older
            // server) keeps the historical type, which is the same call the 409 mapping above makes: a stale
            // client keeps its old behaviour rather than acquiring a new one it was never tested with.
            case 503 -> switch (unavailableKind == null ? "draining" : unavailableKind) {
                case "overloaded", "event-stream-capacity" ->
                        new NodeOverloadedException(message, retryAfterMillis);
                case "maintenance" -> new ProjectInMaintenanceException(message);
                default -> new NodeDrainingException(message);
            };
            case 400, 404 -> new IllegalArgumentException(message);
            default -> new TransportException("server error " + status + ": " + message);
        };
    }

    /** Applies the configured per-request deadline, if any, to a request builder before sending. */
    private void applyRequestTimeout(HttpRequest.Builder builder) {
        Duration timeout = requestTimeout;
        if (timeout != null) {
            builder.timeout(timeout);
        }
    }

    /** Encodes a path segment. In a path "+" is a plus; only a query reads it as a space. */
    private static String seg(String pathSegment) {
        return q(pathSegment).replace("+", "%20");
    }

    private static String q(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object o) {
        return o == null ? List.of() : (List<Object>) o;
    }
}
