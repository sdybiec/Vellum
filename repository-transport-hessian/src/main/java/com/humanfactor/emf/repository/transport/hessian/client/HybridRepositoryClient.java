package com.humanfactor.emf.repository.transport.hessian.client;

import com.humanfactor.emf.repository.transport.TransportException;
import com.humanfactor.emf.repository.transport.WireCodec;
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
import com.humanfactor.emf.repository.transport.HttpCompression;
import com.humanfactor.emf.repository.transport.TransportHeaders;
import com.humanfactor.emf.repository.transport.hessian.HessianFrames;
import com.humanfactor.emf.repository.transport.hessian.HessianPaths;
import com.humanfactor.emf.repository.transport.hessian.HessianTypeAllowlist;

import com.caucho.hessian.io.SerializerFactory;
import javax.net.ssl.SSLContext;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.zip.GZIPOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The hybrid Hessian transport client (spec §3.2, §14.7): a {@link RepositoryEndpoint} that routes
 * each call to the right protocol on the {@link HybridRepositoryServer}.
 *
 * <ul>
 *   <li>{@code headOf} / {@code acquireLock} / {@code releaseLock}, and any {@code commit} below the
 *       {@linkplain #withStreamThreshold(int) stream threshold} → <b>RPC</b> (a
 *       {@link HessianRpcClient} proxy over {@code /rpc}).</li>
 *   <li>A {@code commit} at or above the threshold → <b>streamed</b> to {@code /commit-stream}, one
 *       operation frame at a time (never buffered as one graph); {@code getChanges} → streamed from
 *       {@code /changes-stream}, since the change set can be arbitrarily large.</li>
 * </ul>
 *
 * So the sync controller drives one endpoint while chatty calls stay cheap (binary RPC) and bulk
 * transfers stay bounded (framed streaming).
 *
 * <h2>The credential</h2>
 * {@link #useSession} binds the session id every route on a guarded node requires, and it reaches <b>both</b>
 * wires — the RPC proxy and the two streaming requests. That is worth stating because it was the defect that
 * kept this client from being deployable: the streaming requests set {@code Content-Type} and nothing else, so
 * against a resolver-backed node every streamed call would have arrived unauthenticated and been refused, while
 * the RPC half worked. Neither of this class's tests could see it, because both serve a fixed endpoint to every
 * caller — {@code EndpointResolver.fixed} — which is precisely the configuration in which a missing credential
 * is invisible.
 */
public final class HybridRepositoryClient implements RepositoryEndpoint {

    /** Default operation count at or above which a commit streams instead of using RPC. */
    public static final int DEFAULT_STREAM_THRESHOLD = 256;

    private final URI base;
    private final HessianRpcClient rpc;
    private final HttpClient http;
    private final SerializerFactory frameSerializers = HessianTypeAllowlist.strict().serializerFactory();
    private volatile int streamThreshold = DEFAULT_STREAM_THRESHOLD;
    private volatile String lastCommitTransport; // "rpc" or "stream" — for observability/tests
    private volatile String session; // null ⇒ send no credential, for an unguarded embedding

    public HybridRepositoryClient(URI base) {
        this(base, HttpClient.newHttpClient());
    }

    /** Builds a TLS client: one {@link SSLContext}-backed {@link HttpClient} drives both wires. */
    public HybridRepositoryClient(URI base, SSLContext tls) {
        this(base, HttpClient.newBuilder().sslContext(tls).build());
    }

    public HybridRepositoryClient(URI base, HttpClient http) {
        // The RPC path rides the same HttpClient, so it shares the streaming path's TLS configuration.
        this(base, http, new HessianRpcClient(base.resolve(HessianPaths.RPC_PATH), http));
    }

    /**
     * Routes over a caller-supplied RPC half, so a facade that already built one — {@link VellumHessianClient},
     * whose four routes share one connection factory and one session binding — does not end up with two.
     */
    public HybridRepositoryClient(URI base, HttpClient http, HessianRpcClient rpc) {
        this.base = base;
        this.http = http;
        this.rpc = rpc;
    }

    /**
     * Presents {@code sessionId} on every call this client makes, over both wires; null clears it.
     *
     * <p>The RPC half and the streaming half authenticate through different machinery — Hessian's connection
     * abstraction and a bare {@link HttpRequest} — so this sets both from one place. Splitting it is how the
     * streaming routes came to send no credential at all.
     */
    public HybridRepositoryClient useSession(String sessionId) {
        this.session = sessionId;
        rpc.useSession(sessionId);
        return this;
    }

    /** Sets the operation count at or above which a commit streams instead of using RPC. */
    public HybridRepositoryClient withStreamThreshold(int operations) {
        this.streamThreshold = operations;
        return this;
    }

    /** Which transport the last {@link #commit} used ("rpc" or "stream"). */
    public String lastCommitTransport() {
        return lastCommitTransport;
    }

    // ---- small calls → RPC -----------------------------------------------------

    @Override
    public VersionId headOf(String projectId, String branch) {
        return rpc.headOf(projectId, branch);
    }

    @Override
    public LockToken acquireLock(String projectId, String owner) {
        return rpc.acquireLock(projectId, owner);
    }

    @Override
    public LockToken renewLock(String projectId, LockToken held) {
        return rpc.renewLock(projectId, held);
    }

    @Override
    public void releaseLock(String projectId, LockToken token) {
        rpc.releaseLock(projectId, token);
    }

    // ---- commit: RPC when small, streamed when large ---------------------------

    @Override
    public Version commit(String projectId, String branch, VersionId expectedBase,
                          ChangePackage changePackage, LogMessage log, String owner) {
        if (changePackage.size() < streamThreshold) {
            lastCommitTransport = "rpc";
            return rpc.commit(projectId, branch, expectedBase, changePackage, log, owner);
        }
        lastCommitTransport = "stream";
        return streamCommit(projectId, branch, expectedBase, null, changePackage, log, owner, null, null);
    }

    /**
     * Optimistic commit carrying the caller's idempotency token (spec §14.3), so a
     * {@link com.humanfactor.emf.repository.client.SynchronizationController}'s durable per-commit token
     * de-duplicates a retried commit over this hybrid transport. A tokened commit always takes the
     * <b>streaming</b> wire — which carries the token as a neutral header field — because the RPC skeleton
     * cannot dispatch the tokened {@code commit} overload; the small efficiency cost buys exactly-once. A
     * {@code null} token falls back to the size-based RPC/stream routing.
     */
    @Override
    public Version commit(String projectId, String branch, VersionId expectedBase,
                          ChangePackage changePackage, LogMessage log, String owner, CommitToken token) {
        if (token == null) {
            return commit(projectId, branch, expectedBase, changePackage, log, owner);
        }
        lastCommitTransport = "stream";
        return streamCommit(projectId, branch, expectedBase, null, changePackage, log, owner, token, null);
    }

    /**
     * The declaring commit, routed to the <b>streaming</b> wire for the same reason a tokened one is: that wire
     * carries neutral header fields and the RPC proxy's skeleton dispatches a fixed set of overloads. A
     * declaration must not be silently dropped — that is the whole lesson of the idempotency token — so it picks
     * the wire that can carry it rather than the wire that would lose it. A {@code null} declaration falls back
     * to the ordinary size-based routing, so an undeclared client is unaffected.
     */
    @Override
    public Version commitDeclaring(String projectId, String branch, VersionId expectedBase,
                                   ChangePackage changePackage, LogMessage log, String owner, CommitToken token,
                                   String declaredMetamodelId) {
        if (declaredMetamodelId == null) {
            return commit(projectId, branch, expectedBase, changePackage, log, owner, token);
        }
        lastCommitTransport = "stream";
        return streamCommit(projectId, branch, expectedBase, null, changePackage, log, owner, token,
                declaredMetamodelId);
    }

    /** The commit of a merge, on the streaming wire for the reason a declaring one is. */
    @Override
    public Version commitMergeDeclaring(String projectId, String branch, VersionId expectedBase, VersionId mergedFrom,
                                        ChangePackage changePackage, LogMessage log, String owner, CommitToken token,
                                        String declaredMetamodelId) {
        if (mergedFrom == null) {
            return commitDeclaring(projectId, branch, expectedBase, changePackage, log, owner, token,
                    declaredMetamodelId);
        }
        lastCommitTransport = "stream";
        return streamCommit(projectId, branch, expectedBase, mergedFrom, changePackage, log, owner, token,
                declaredMetamodelId);
    }

    private Version streamCommit(String projectId, String branch, VersionId expectedBase, VersionId mergedFrom,
                                 ChangePackage cp, LogMessage log, String owner, CommitToken token,
                                 String declaredMetamodelId) {
        Map<String, Object> header = map("projectId", projectId, "branch", branch,
                "expectedBase", expectedBase.value(), "log", WireCodec.encodeLog(log), "owner", owner);
        if (token != null) {
            header.put("token", token.value());
        }
        if (declaredMetamodelId != null) {
            header.put("declaredMetamodel", declaredMetamodelId);
        }
        if (mergedFrom != null) {
            header.put("mergedFrom", mergedFrom.value());
        }
        Iterable<byte[]> body = () -> deflating(new Iterator<byte[]>() {
            private int i = -1; // -1 emits the header frame first, then one operation per frame

            @Override
            public boolean hasNext() {
                return i < cp.operations().size();
            }

            @Override
            public byte[] next() {
                byte[] frame = i < 0
                        ? HessianFrames.frame(header, frameSerializers)
                        : HessianFrames.frame(WireCodec.encodeOp(cp.operations().get(i)), frameSerializers);
                i++;
                return frame;
            }
        });
        Map<String, Object> response = asMap(sendForFrame(HessianPaths.COMMIT_STREAM_PATH,
                HttpRequest.BodyPublishers.ofByteArrays(body), true));
        Map<String, Object> result = resultOrThrow(response);
        return new Version(VersionId.of((String) result.get("version")), (String) result.get("branch"),
                ((Number) result.get("sequence")).intValue(), null, null, cp, null);
    }

    /**
     * Routed to RPC, not to the change stream — and that is a judgement about payload rather than an oversight.
     *
     * <p>{@code getChanges} always streams here because its result is bulk by assumption. An update's span usually
     * is not: the common case in a polling client is empty or a handful of operations, and the reply carries a
     * version id besides. Sending it as one buffered RPC reply costs one round trip and gzip above 512 bytes; a
     * client pulling a genuinely large backlog still has {@code getChanges} and pays two.
     */
    @Override
    public com.humanfactor.emf.repository.api.UpdateSpan update(String projectId, String branch, VersionId base) {
        return rpc.update(projectId, branch, base);
    }

    // ---- getChanges: always streamed -------------------------------------------

    @Override
    public List<AbstractOperation> getChanges(String projectId, VersionId from, VersionId to) {
        Map<String, Object> query = map("projectId", projectId, "to", to.value());
        if (from != null) { // absent means "from the beginning of history"
            query.put("from", from.value());
        }
        HttpRequest request = authenticated(base.resolve(HessianPaths.CHANGES_STREAM_PATH))
                .header("Accept-Encoding", HttpCompression.GZIP)
                .POST(HttpRequest.BodyPublishers.ofByteArray(HessianFrames.frame(query, frameSerializers)))
                .build();
        HttpResponse<InputStream> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException e) {
            throw new TransportException("transport failure calling " + base, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TransportException("interrupted calling " + base, e);
        }
        try (InputStream in = HttpCompression.inflate(response.body(),
                response.headers().firstValue("content-encoding").orElse(null))) {
            Map<String, Object> status = asMap(HessianFrames.readFrame(in, frameSerializers)); // ok / error
            Object error = status.get("error");
            if (error != null) {
                throw mapError(asMap(error));
            }
            List<AbstractOperation> operations = new ArrayList<>();
            for (Object frame = HessianFrames.readFrame(in, frameSerializers); frame != null;
                 frame = HessianFrames.readFrame(in, frameSerializers)) {
                operations.add(WireCodec.decodeOp(frame));
            }
            return operations;
        } catch (IOException e) {
            throw new TransportException("failure reading change stream from " + base, e);
        }
    }

    // ---- HTTP plumbing ---------------------------------------------------------

    /** A request carrying the content type and, when one is bound, the session every guarded route requires. */
    private HttpRequest.Builder authenticated(URI uri) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .header("Content-Type", "x-application/hessian");
        String credential = session;
        if (credential != null) {
            builder.header(TransportHeaders.SESSION, credential);
        }
        // Cleartext is pinned to HTTP/1.1; the whole reasoning lives on CleartextHttpVersion, which is where it
        // moved when it turned out the checkout stream and the RPC routes needed it too and had not got it.
        return CleartextHttpVersion.pin(builder, uri);
    }

    private Object sendForFrame(String path, HttpRequest.BodyPublisher body, boolean gzipped) {
        HttpRequest.Builder builder = authenticated(base.resolve(path));
        if (gzipped) {
            builder.header("Content-Encoding", HttpCompression.GZIP);
        }
        HttpRequest request = builder.POST(body).build();
        HttpResponse<byte[]> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new TransportException("transport failure calling " + base, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TransportException("interrupted calling " + base, e);
        }
        try {
            return HessianFrames.readFrame(new java.io.ByteArrayInputStream(response.body()), frameSerializers);
        } catch (IOException e) {
            throw new TransportException("failure reading response frame from " + base, e);
        }
    }

    /**
     * Wraps a frame iterator so the request body is <b>one gzip member across the whole stream</b>, produced
     * lazily: each source frame is written into a deflater and whatever it emits is drained as the next chunk.
     *
     * <h2>Why whole-stream and not per frame</h2>
     * Measured, on frames built through this very encoder. Compressing each frame on its own is <em>larger</em>
     * than sending them uncompressed — 1.04× to 1.06× across every payload size — because an operation frame is
     * about 150 bytes and gzip's header and trailer are about 20, with no dictionary carried between frames.
     * Almost the entire saving is that shared dictionary: at 2,000 operations whole-stream reaches 5.4% of the
     * raw bytes, restarting every 64 frames reaches 7.3%, and every 16 frames only 12.4%.
     *
     * <h2>Why this does not undo the framing</h2>
     * The obvious objection to one member per stream is that it sounds like buffering the payload, which is what
     * the framing exists to avoid. It is not: the deflater's window is 32 KiB whatever the payload size, this
     * drains it after every frame rather than accumulating, and the server reads frames one at a time out of the
     * inflated stream. A commit of any size stays bounded at both ends — so the property that would have
     * justified paying for per-frame compression is not actually at risk.
     */
    private static Iterator<byte[]> deflating(Iterator<byte[]> frames) {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        GZIPOutputStream deflater;
        try {
            deflater = new GZIPOutputStream(sink);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot start the commit stream's deflater", e);
        }
        return new Iterator<byte[]>() {
            private boolean finished;

            @Override
            public boolean hasNext() {
                return frames.hasNext() || !finished;
            }

            @Override
            public byte[] next() {
                try {
                    if (frames.hasNext()) {
                        deflater.write(frames.next());
                    } else {
                        // The trailer, which carries the CRC and the length: without finish() the member is
                        // truncated and the server's inflater fails at the end of an otherwise perfect body.
                        deflater.finish();
                        finished = true;
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException("cannot deflate the commit stream", e);
                }
                byte[] chunk = sink.toByteArray();
                sink.reset(); // drained per frame, so this holds a window and not the payload
                return chunk;
            }
        };
    }

    private Map<String, Object> resultOrThrow(Map<String, Object> response) {
        Object error = response.get("error");
        if (error != null) {
            throw mapError(asMap(error));
        }
        return asMap(response.get("result"));
    }

    private static RuntimeException mapError(Map<String, Object> error) {
        String type = String.valueOf(error.get("type"));
        String message = String.valueOf(error.get("message"));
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
            case "model-upgraded" -> new ModelUpgradedException(message);
            case "maintenance" -> new ProjectInMaintenanceException(message, (String) error.get("reason"));
            case "validation" -> new ValidationException(message);
            case "illegal-argument" -> new IllegalArgumentException(message);
            default -> new TransportException("remote error: " + message);
        };
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        if (!(o instanceof Map)) {
            throw new TransportException("expected a frame map, got " + o);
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
}
