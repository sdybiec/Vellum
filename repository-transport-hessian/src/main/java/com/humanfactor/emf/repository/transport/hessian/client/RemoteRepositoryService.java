package com.humanfactor.emf.repository.transport.hessian.client;

import com.humanfactor.emf.repository.api.UpdateSpan;
import com.humanfactor.emf.repository.transport.TransportException;
import com.humanfactor.emf.repository.transport.WireCodec;
import com.humanfactor.emf.repository.transport.http.client.RepositoryHttpClient;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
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
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The remote repository client stub over the Hessian binary transport (spec §3.2, §14.7): the binary
 * counterpart of {@link RepositoryHttpClient}. It implements {@link RepositoryEndpoint} by encoding
 * each call as a {@link WireCodec} neutral map, shipping it to a {@link HessianRepositoryServer} as a
 * Hessian-2 body, and decoding the reply back into domain objects — so a
 * {@link com.humanfactor.emf.repository.client.SynchronizationController} drives it exactly as it
 * drives the in-process service or the JSON client. Server-side failures are reconstructed to their
 * original exception types, and every reply is decoded through the {@link HessianTypeAllowlist} guard.
 */
public final class RemoteRepositoryService implements RepositoryEndpoint {

    private final URI base;
    private final HttpClient http;
    private final SerializerFactory serializers;

    public RemoteRepositoryService(URI base, HttpClient http) {
        this(base, http, HessianTypeAllowlist.strict());
    }

    public RemoteRepositoryService(URI base, HttpClient http, HessianTypeAllowlist allowlist) {
        this.base = base;
        this.http = http;
        this.serializers = allowlist.serializerFactory();
    }

    /** Builds a client over a default {@link HttpClient} (plaintext loopback / behind a TLS proxy). */
    public static RemoteRepositoryService of(URI base) {
        return new RemoteRepositoryService(base, HttpClient.newHttpClient());
    }

    @Override
    public Version commit(String projectId, String branch, VersionId expectedBase,
                          ChangePackage changePackage, LogMessage log, String owner) {
        return commit(projectId, branch, expectedBase, changePackage, log, owner, null);
    }

    /**
     * Optimistic commit carrying the caller's idempotency token (spec §14.3): the token travels as a request
     * field, so a {@link com.humanfactor.emf.repository.client.SynchronizationController}'s durable per-commit
     * token de-duplicates a retried commit over Hessian exactly as it does in-process. A {@code null} token
     * is omitted and behaves like the plain commit.
     */
    @Override
    public Version commit(String projectId, String branch, VersionId expectedBase,
                          ChangePackage changePackage, LogMessage log, String owner, CommitToken token) {
        return commitMergeDeclaring(projectId, branch, expectedBase, null, changePackage, log, owner, token, null);
    }

    /**
     * The declaring commit over the map wire: the declaration travels as one more request field, so an older
     * server simply does not see it and an older client never sends it. Both directions degrade to today's
     * behaviour, which is what makes this additive.
     */
    @Override
    public Version commitDeclaring(String projectId, String branch, VersionId expectedBase,
                                   ChangePackage changePackage, LogMessage log, String owner, CommitToken token,
                                   String declaredMetamodelId) {
        return commitMergeDeclaring(projectId, branch, expectedBase, null, changePackage, log, owner, token,
                declaredMetamodelId);
    }

    /** The version merged is one more request field, like the declaration. */
    @Override
    public Version commitMergeDeclaring(String projectId, String branch, VersionId expectedBase, VersionId mergedFrom,
                                        ChangePackage changePackage, LogMessage log, String owner, CommitToken token,
                                        String declaredMetamodelId) {
        Map<String, Object> req = request("commit");
        req.put("projectId", projectId);
        req.put("branch", branch);
        req.put("expectedBase", expectedBase.value());
        req.put("changePackage", WireCodec.encodeChangePackage(changePackage));
        req.put("log", WireCodec.encodeLog(log));
        req.put("owner", owner);
        if (token != null) {
            req.put("token", token.value());
        }
        if (declaredMetamodelId != null) {
            req.put("declaredMetamodel", declaredMetamodelId);
        }
        if (mergedFrom != null) {
            req.put("mergedFrom", mergedFrom.value());
        }
        Map<String, Object> r = call(req);
        return new Version(VersionId.of((String) r.get("version")), (String) r.get("branch"),
                ((Number) r.get("sequence")).intValue(), null, null, changePackage, null);
    }

    @Override
    public VersionId headOf(String projectId, String branch) {
        Map<String, Object> req = request("headOf");
        req.put("projectId", projectId);
        req.put("branch", branch);
        return VersionId.of((String) call(req).get("version"));
    }

    @Override
    public List<AbstractOperation> getChanges(String projectId, VersionId from, VersionId to) {
        Map<String, Object> req = request("getChanges");
        req.put("projectId", projectId);
        if (from != null) { // absent means "from the beginning of history" — see VersioningEngine.getChanges
            req.put("from", from.value());
        }
        req.put("to", to.value());
        return WireCodec.decodeOps(call(req).get("operations"));
    }

    /**
     * Implemented rather than inherited, for the reason {@code HessianRpcClientSurfaceTest} exists to state: an
     * inherited default composes the call <em>on the client</em>, so this stub would issue two requests and return
     * an answer indistinguishable from the right one. A remote stub that silently declines the cheaper protocol is
     * the same defect as one that silently drops a field.
     */
    @Override
    public UpdateSpan update(String projectId, String branch, VersionId base) {
        Map<String, Object> req = request("update");
        req.put("projectId", projectId);
        req.put("branch", branch);
        req.put("base", base.value());
        Map<String, Object> reply = call(req);
        return new UpdateSpan(VersionId.of((String) reply.get("version")),
                WireCodec.decodeOps(reply.get("operations")),
                (String) reply.get("headDigest"), // absent = none stored, same as an older peer
                (String) reply.get("headChain"));
    }

    @Override
    public LockToken acquireLock(String projectId, String owner) {
        Map<String, Object> req = request("acquireLock");
        req.put("projectId", projectId);
        req.put("owner", owner);
        return WireCodec.decodeLock(call(req).get("token"));
    }

    @Override
    public LockToken renewLock(String projectId, LockToken held) {
        Map<String, Object> req = request("renewLock");
        req.put("projectId", projectId);
        req.put("token", WireCodec.encodeLock(held));
        Object renewed = call(req).get("token");
        // absent ⇒ this server predates renewal; the lease runs as granted, which is not a failure
        return renewed == null ? null : WireCodec.decodeLock(renewed);
    }

    @Override
    public void releaseLock(String projectId, LockToken token) {
        Map<String, Object> req = request("releaseLock");
        req.put("projectId", projectId);
        req.put("token", WireCodec.encodeLock(token));
        call(req);
    }

    // ---- HTTP plumbing ---------------------------------------------------------

    private static Map<String, Object> request(String method) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("method", method);
        return req;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> call(Map<String, Object> request) {
        HttpRequest httpRequest = CleartextHttpVersion.pin(HttpRequest.newBuilder(base), base)
                .header("Content-Type", HessianWire.CONTENT_TYPE)
                .POST(HttpRequest.BodyPublishers.ofByteArray(HessianWire.encode(request, serializers)))
                .build();
        HttpResponse<byte[]> response;
        try {
            response = http.send(httpRequest, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new TransportException("transport failure calling " + base, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TransportException("interrupted calling " + base, e);
        }
        Map<String, Object> body = (Map<String, Object>) HessianWire.decode(response.body(), serializers);
        Object error = body.get("error");
        if (error != null) {
            Map<String, Object> details = (Map<String, Object>) error;
            throw mapError(details);
        }
        return (Map<String, Object>) body.get("result");
    }

    /** Reconstructs the server-side exception type from the error envelope. */
    private static RuntimeException mapError(Map<String, Object> details) {
        String type = String.valueOf(details.get("type"));
        String message = String.valueOf(details.get("message"));
        return switch (type) {
            case "commit-rejected" -> new CommitRejectedException(message); // older server: Reason.UNKNOWN
            case "commit-rejected:stale-base" -> new CommitRejectedException(
                    message, CommitRejectedException.Reason.STALE_BASE, null, null);
            case "commit-rejected:locked" -> new CommitRejectedException(
                    message, CommitRejectedException.Reason.LOCKED, null, null);
            case "commit-rejected:metamodel-skew" -> new CommitRejectedException(
                    message, CommitRejectedException.Reason.METAMODEL_SKEW, null, null);
            case "lock-unavailable" -> new LockUnavailableException(message);
            case "already-exists" -> new AlreadyExistsException(message);
            case "model-upgraded" -> new ModelUpgradedException(message, (String) details.get("metamodel"));
            case "maintenance" -> new ProjectInMaintenanceException(message, (String) details.get("reason"));
            case "validation" -> new ValidationException(message);
            case "illegal-argument" -> new IllegalArgumentException(message);
            default -> new TransportException("remote error: " + message);
        };
    }
}
