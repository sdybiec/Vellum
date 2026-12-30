package com.humanfactor.emf.repository.transport.hessian.server;

import com.humanfactor.emf.repository.api.AlreadyExistsException;
import com.humanfactor.emf.repository.api.ModelUpgradedException;
import com.humanfactor.emf.repository.api.ProjectInMaintenanceException;
import com.humanfactor.emf.repository.api.CommitRejectedException;
import com.humanfactor.emf.repository.api.LockUnavailableException;
import com.humanfactor.emf.repository.api.RepositoryEndpoint;
import com.humanfactor.emf.repository.api.ValidationException;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.protocol.CommitToken;
import com.humanfactor.emf.repository.transport.WireCodec;
import com.humanfactor.emf.repository.transport.hessian.HessianFrames;
import com.humanfactor.emf.repository.transport.hessian.HessianTypeAllowlist;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;

import com.caucho.hessian.io.SerializerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The hybrid transport's two streaming calls, as a protocol rather than as a server: read frames from a stream,
 * drive a {@link RepositoryEndpoint}, write frames back.
 *
 * <p>It exists because the same wire now has two hosts. {@link HybridRepositoryServer} drives it over the JDK
 * {@code com.sun.net.httpserver} and {@link HessianStreamServlet} drives it over {@code jakarta.servlet} inside
 * the node's Jetty — and a wire format implemented twice is a wire format that drifts, silently, in whichever
 * host has fewer tests. Nothing here knows what an {@code HttpExchange} or an {@code HttpServletRequest} is; the
 * host supplies the two streams and owns the status code, the credential and the edge policy.
 *
 * <h2>The two backstops, and why a streaming route still needs them</h2>
 * A streaming route exists to accept a payload too large to buffer, so "refuse anything large" is not available
 * to it. What it can do is refuse anything <em>unbounded</em>, and that is two separate limits:
 *
 * <ul>
 *   <li><b>Per frame</b> — {@link HessianFrames#DEFAULT_MAX_FRAME_BYTES}, applied by the codec on the declared
 *       length before the body is read. One operation is not allowed to be arbitrarily large.</li>
 *   <li><b>Per commit</b> — {@link #DEFAULT_MAX_STREAMED_OPERATIONS}, the operation count. This mirrors
 *       {@code RepositoryHttpServer.maxStreamedOperations} exactly, including the part that is easy to leave
 *       out: on overflow the body is <b>drained rather than abandoned</b>, so the client's send completes and it
 *       reads a clean rejection instead of a connection reset it has to guess at.</li>
 * </ul>
 *
 * <p>Together with the byte cap the host wraps the request stream in, a hostile peer can make this route spend a
 * bounded amount of memory whatever it sends. Before adoption none of the three existed here.
 */
public final class RepositoryStreamProtocol {

    /**
     * Operations one streamed commit may carry, matching the JSON port's default: a DoS backstop, not a product
     * limit. Deliberately the same number as {@code RepositoryHttpServer.DEFAULT_MAX_STREAMED_OPS} — a client
     * that can commit a change package over one port and not the other, for a reason neither port documents, is
     * the kind of difference that is only ever discovered in production.
     */
    public static final int DEFAULT_MAX_STREAMED_OPERATIONS = 5_000_000;

    /**
     * Frames are neutral {@link WireCodec} maps under the strict allowlist, not domain objects.
     *
     * <p>This is the guard {@code HessianTypeAllowlist} was written for and, until these routes were mounted, did
     * not actually guard anything — the deployed RPC route declares its own allowlist inline in
     * {@code HessianDomainSerializerFactory}. It does now.
     */
    private final SerializerFactory frames = HessianTypeAllowlist.strict().serializerFactory();

    private final int maxOperations;
    private final int maxFrameBytes;

    public RepositoryStreamProtocol() {
        this(DEFAULT_MAX_STREAMED_OPERATIONS, HessianFrames.DEFAULT_MAX_FRAME_BYTES);
    }

    public RepositoryStreamProtocol(int maxOperations, int maxFrameBytes) {
        this.maxOperations = maxOperations;
        this.maxFrameBytes = maxFrameBytes;
    }

    /** The serializer factory the frames on this wire use — the host needs it for nothing but tests. */
    SerializerFactory frameSerializers() {
        return frames;
    }

    // ---- commit ----------------------------------------------------------------------------------------

    /**
     * Reads a header frame then one operation frame at a time, commits, and writes one result frame.
     *
     * <p>Errors travel as a frame rather than as a status, because by the time one can happen the response is a
     * frame stream and the client is reading it as one. The host still answers {@code 200}: this mirrors the RPC
     * route, where a server-side exception is a Hessian fault inside a {@code 200}, and it is why this returns
     * whether the call succeeded rather than leaving the host to infer it from the status.
     *
     * @return false when the reply is an error frame, so the host can count a failed request
     */
    public boolean commitStream(InputStream in, OutputStream out, RepositoryEndpoint endpoint) throws IOException {
        Object response;
        boolean ok = true;
        try {
            response = doCommit(in, endpoint);
        } catch (RuntimeException e) {
            response = map("error", error(e));
            ok = false;
        } catch (IOException e) {
            // A truncated or over-sized frame. Reported as a frame like any other refusal, because the host has
            // not written a status yet and a client mid-stream can read this; rethrowing would reset the socket.
            response = map("error", map("type", "error", "message", String.valueOf(e.getMessage())));
            ok = false;
        }
        HessianFrames.writeFrame(out, response, frames);
        return ok;
    }

    private Map<String, Object> doCommit(InputStream in, RepositoryEndpoint endpoint) throws IOException {
        Map<String, Object> header = asMap(HessianFrames.readFrame(in, frames, maxFrameBytes));
        List<AbstractOperation> operations = new ArrayList<>();
        boolean overflow = false;
        for (Object frame = HessianFrames.readFrame(in, frames, maxFrameBytes); frame != null;
             frame = HessianFrames.readFrame(in, frames, maxFrameBytes)) {
            if (overflow || operations.size() >= maxOperations) {
                overflow = true; // keep draining, so the client's send completes and it reads the refusal below
                continue;
            }
            operations.add(WireCodec.decodeOp(frame));
        }
        if (overflow) {
            throw new ValidationException("streamed change package exceeds the " + maxOperations
                    + "-operation limit");
        }
        LogMessage log = WireCodec.decodeLog(header.get("log"));
        Object tokenValue = header.get("token");
        CommitToken token = tokenValue == null ? null : new CommitToken((String) tokenValue);
        // commitMergeDeclaring unconditionally, as the map wire does: without a merge or a declaration it is
        // contractually the plain commit, so one path serves all and an absent header field means there is none.
        Version v = endpoint.commitMergeDeclaring((String) header.get("projectId"), (String) header.get("branch"),
                VersionId.of((String) header.get("expectedBase")),
                header.get("mergedFrom") == null ? null : VersionId.of((String) header.get("mergedFrom")),
                new ChangePackage(operations, log), log, (String) header.get("owner"), token,
                (String) header.get("declaredMetamodel"));
        return map("result", map("version", v.id().value(), "branch", v.branch(), "sequence", (long) v.sequence()));
    }

    // ---- getChanges ------------------------------------------------------------------------------------

    /**
     * Reads a small query frame, then writes a status frame followed by one operation frame per change.
     *
     * <p>The endpoint is called before anything is written so a refusal can be the first frame the client sees.
     * Past that point the reply has begun and an error can no longer be reported in band — which is a property of
     * streaming, not of this codec, and the same one the JSON port's checkout stream has.
     *
     * @return false when the reply is an error frame, so the host can count a failed request
     */
    public boolean changesStream(InputStream in, OutputStream out, RepositoryEndpoint endpoint) throws IOException {
        List<AbstractOperation> operations;
        try {
            Map<String, Object> query = asMap(HessianFrames.readFrame(in, frames, maxFrameBytes));
            operations = endpoint.getChanges((String) query.get("projectId"),
                    query.get("from") == null ? null : VersionId.of((String) query.get("from")),
                    VersionId.of((String) query.get("to")));
        } catch (RuntimeException e) {
            HessianFrames.writeFrame(out, map("error", error(e)), frames);
            return false;
        } catch (IOException e) {
            HessianFrames.writeFrame(out, map("error",
                    map("type", "error", "message", String.valueOf(e.getMessage()))), frames);
            return false;
        }
        HessianFrames.writeFrame(out, map("ok", Boolean.TRUE), frames); // status frame
        for (AbstractOperation op : operations) {
            HessianFrames.writeFrame(out, WireCodec.encodeOp(op), frames);
        }
        return true;
    }

    // ---- helpers ---------------------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        if (!(o instanceof Map)) {
            throw new IllegalArgumentException("expected a frame map, got " + o);
        }
        return (Map<String, Object>) o;
    }

    private static Map<String, Object> map(Object... keyValues) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            m.put((String) keyValues[i], keyValues[i + 1]);
        }
        return m;
    }

    /**
     * The error envelope for {@code e}, carrying the remaining lease when it is a lock refusal.
     *
     * <p>An extra map key rather than a new envelope shape, so it degrades both ways: an older client ignores it,
     * and a newer client reading an older server finds it absent and reports the lease as unknown.
     */
    private static Map<String, Object> error(RuntimeException e) {
        Map<String, Object> envelope = map("type", errorType(e), "message", String.valueOf(e.getMessage()));
        if (e instanceof LockUnavailableException refused && refused.hasRemainingLease()) {
            envelope.put("retryAfterMillis", refused.remainingLeaseMillis());
        }
        if (e instanceof ProjectInMaintenanceException closed && closed.reason() != null) {
            envelope.put("reason", closed.reason()); // absent from an older server, as the lease is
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
}
