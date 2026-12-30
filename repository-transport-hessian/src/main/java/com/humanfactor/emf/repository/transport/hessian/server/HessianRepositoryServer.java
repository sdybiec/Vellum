package com.humanfactor.emf.repository.transport.hessian.server;

import com.humanfactor.emf.repository.api.UpdateSpan;
import com.humanfactor.emf.repository.transport.TransportException;
import com.humanfactor.emf.repository.transport.WireCodec;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.protocol.CommitToken;
import com.humanfactor.emf.repository.api.AlreadyExistsException;
import com.humanfactor.emf.repository.api.ModelUpgradedException;
import com.humanfactor.emf.repository.api.ProjectInMaintenanceException;
import com.humanfactor.emf.repository.api.CommitRejectedException;
import com.humanfactor.emf.repository.api.LockToken;
import com.humanfactor.emf.repository.api.LockUnavailableException;
import com.humanfactor.emf.repository.api.RepositoryEndpoint;
import com.humanfactor.emf.repository.api.ValidationException;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;
import com.humanfactor.emf.repository.transport.hessian.HessianWire;
import com.humanfactor.emf.repository.transport.hessian.HessianTypeAllowlist;

import com.caucho.hessian.io.SerializerFactory;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The Hessian binary transport endpoint (spec §3.2, §14.7) — the binary binding the JSON/HTTPS
 * transport's docs promised "drops in behind the same seam." It binds a {@link RepositoryEndpoint}
 * (the transport-agnostic sync contract) to a socket and serves it over Hessian-2: the same
 * {@link WireCodec} neutral representation the JSON transport uses, carried as a Hessian binary body
 * instead of JSON text. Every request is decoded through the {@link HessianTypeAllowlist} guard, so a
 * hostile peer cannot smuggle a deserialization gadget.
 *
 * <p>Paired with {@link RemoteRepositoryService}, which speaks the same protocol, so the sync
 * controller runs over Hessian exactly as it does over JSON or in-process.
 */
public final class HessianRepositoryServer {

    private final RepositoryEndpoint endpoint;
    private final HttpServer http;
    private final SerializerFactory serializers;

    public HessianRepositoryServer(RepositoryEndpoint endpoint, int port) {
        this(endpoint, port, HessianTypeAllowlist.strict());
    }

    public HessianRepositoryServer(RepositoryEndpoint endpoint, int port, HessianTypeAllowlist allowlist) {
        this.endpoint = endpoint;
        this.serializers = allowlist.serializerFactory();
        try {
            this.http = HttpServer.create(new InetSocketAddress(port), 0);
        } catch (IOException e) {
            throw new TransportException("cannot bind Hessian server on port " + port, e);
        }
        http.createContext("/", this::dispatch);
    }

    public HessianRepositoryServer start() {
        http.start();
        return this;
    }

    public void stop() {
        http.stop(0);
    }

    public int port() {
        return http.getAddress().getPort();
    }

    // ---- dispatch --------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private void dispatch(HttpExchange exchange) throws IOException {
        try {
            if (!exchange.getRequestMethod().equals("POST")) {
                respond(exchange, map("error", error("illegal-argument", "expected POST")));
                return;
            }
            Map<String, Object> request = (Map<String, Object>) HessianWire.read(exchange.getRequestBody(), serializers);
            Object result = route(String.valueOf(request.get("method")), request);
            respond(exchange, map("result", result));
        } catch (RuntimeException e) {
            respond(exchange, map("error", errorFor(e)));
        } finally {
            exchange.close();
        }
    }

    private Object route(String method, Map<String, Object> req) {
        switch (method) {
            case "commit": {
                Object tokenValue = req.get("token");
                CommitToken token = tokenValue == null ? null : new CommitToken((String) tokenValue);
                // commitMergeDeclaring rather than commit, unconditionally: its contract is that with a null merge and
                // a null declaration it behaves exactly like the plain commit, so routing every call through it keeps
                // one path here and makes an absent field mean "undeclared" rather than "unchecked by accident".
                Version v = endpoint.commitMergeDeclaring(
                        (String) req.get("projectId"),
                        (String) req.get("branch"),
                        VersionId.of((String) req.get("expectedBase")),
                        req.get("mergedFrom") == null ? null : VersionId.of((String) req.get("mergedFrom")),
                        WireCodec.decodeChangePackage(req.get("changePackage")),
                        WireCodec.decodeLog(req.get("log")),
                        (String) req.get("owner"),
                        token,
                        (String) req.get("declaredMetamodel"));
                return map("version", v.id().value(), "branch", v.branch(), "sequence", (long) v.sequence());
            }
            case "headOf": {
                VersionId head = endpoint.headOf((String) req.get("projectId"), (String) req.get("branch"));
                return map("version", head.value());
            }
            case "getChanges": {
                List<AbstractOperation> ops = endpoint.getChanges((String) req.get("projectId"),
                        req.get("from") == null ? null : VersionId.of((String) req.get("from")),
                        VersionId.of((String) req.get("to")));
                return map("operations", WireCodec.encodeOps(ops));
            }
            case "update": {
                UpdateSpan span = endpoint.update((String) req.get("projectId"),
                        (String) req.get("branch"), VersionId.of((String) req.get("base")));
                // headDigest travels here too, or this port would be the one where an opportunistic drift check
                // silently falls back to the expensive pull — a capability difference between transports that
                // nothing in the client would reveal.
                Map<String, Object> reply = map(
                        "version", span.head().value(), "operations", WireCodec.encodeOps(span.operations()));
                if (span.headDigest() != null) {
                    reply.put("headDigest", span.headDigest());
                }
                if (span.headChain() != null) {
                    reply.put("headChain", span.headChain());
                }
                return reply;
            }
            case "acquireLock": {
                LockToken token = endpoint.acquireLock((String) req.get("projectId"), (String) req.get("owner"));
                return map("token", WireCodec.encodeLock(token));
            }
            case "renewLock": {
                LockToken renewed = endpoint.renewLock(
                        (String) req.get("projectId"), WireCodec.decodeLock(req.get("token")));
                // A node that cannot renew omits the token rather than erroring; the caller carries on.
                return renewed == null ? map() : map("token", WireCodec.encodeLock(renewed));
            }
            case "releaseLock": {
                endpoint.releaseLock((String) req.get("projectId"), WireCodec.decodeLock(req.get("token")));
                return map("released", Boolean.TRUE);
            }
            default:
                throw new IllegalArgumentException("no such method: " + method);
        }
    }

    // ---- helpers ---------------------------------------------------------------

    /** Builds a mutable wire map; Hessian cannot serialize the JDK immutable collections. */
    private static Map<String, Object> map(Object... keyValues) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            m.put((String) keyValues[i], keyValues[i + 1]);
        }
        return m;
    }

    private static Map<String, Object> error(String type, String message) {
        return map("type", type, "message", message);
    }

    /**
     * The error envelope for {@code e}, carrying the remaining lease when it is a lock refusal.
     *
     * <p>An extra map key rather than a new envelope shape, so it degrades both ways: an older client ignores it,
     * and a newer client reading an older server simply finds it absent and reports the lease as unknown.
     */
    private static Map<String, Object> errorFor(RuntimeException e) {
        Map<String, Object> envelope = error(errorType(e), String.valueOf(e.getMessage()));
        if (e instanceof LockUnavailableException refused && refused.hasRemainingLease()) {
            envelope.put("retryAfterMillis", refused.remainingLeaseMillis());
        }
        if (e instanceof ProjectInMaintenanceException closed && closed.reason() != null) {
            envelope.put("reason", closed.reason()); // absent from an older server, as the lease is
        }
        if (e instanceof ModelUpgradedException upgraded && upgraded.metamodelId() != null) {
            envelope.put("metamodel", upgraded.metamodelId()); // absent from an older server, as the lease is
        }
        return envelope;
    }

    private static String errorType(RuntimeException e) {
        if (e instanceof CommitRejectedException rejected) {
            // The reason, not just the family — a stale base and a held lock need opposite responses from the
            // client (update vs wait). "commit-rejected" stays the wire name for an unknown reason so an older
            // client keeps matching it.
            return switch (rejected.reason()) {
                case STALE_BASE -> "commit-rejected:stale-base";
                case METAMODEL_SKEW -> "commit-rejected:metamodel-skew";
                case LOCKED -> "commit-rejected:locked";
                case UNKNOWN -> "commit-rejected";
            };
        }
        if (e instanceof LockUnavailableException) {
            return "lock-unavailable";
        }
        if (e instanceof AlreadyExistsException) {
            return "already-exists";
        }
        if (e instanceof ProjectInMaintenanceException) {
            return "maintenance";
        }
        if (e instanceof ModelUpgradedException) {
            return "model-upgraded";
        }
        if (e instanceof ValidationException) {
            return "validation";
        }
        if (e instanceof IllegalArgumentException) {
            return "illegal-argument";
        }
        return "error";
    }

    private void respond(HttpExchange exchange, Object body) throws IOException {
        byte[] bytes = HessianWire.encode(body, serializers);
        exchange.getResponseHeaders().set("Content-Type", HessianWire.CONTENT_TYPE);
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
