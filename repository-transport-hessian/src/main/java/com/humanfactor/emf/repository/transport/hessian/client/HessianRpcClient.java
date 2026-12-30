package com.humanfactor.emf.repository.transport.hessian.client;

import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.api.UpdateSpan;
import com.humanfactor.emf.repository.api.LockToken;
import com.humanfactor.emf.repository.api.CheckoutResult;
import com.humanfactor.emf.repository.api.RepositoryEndpoint;
import com.humanfactor.emf.repository.protocol.CommitToken;
import com.humanfactor.emf.repository.validate.ConformanceDryRun;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;
import com.humanfactor.emf.repository.transport.hessian.HessianDomainSerializerFactory;

import com.caucho.hessian.client.HessianProxyFactory;
import com.caucho.hessian.io.SerializerFactory;
import java.net.URI;
import com.humanfactor.emf.repository.transport.TransportHeaders;
import java.net.http.HttpClient;
import java.util.List;
import java.util.Map;

/**
 * The prototype <em>RPC</em> Hessian client stub (spec §3.2) — the interface-proxy alternative to the
 * neutral-map {@link RemoteRepositoryService}. There is almost no client code: a
 * {@link HessianProxyFactory} produces a dynamic proxy that already implements
 * {@link RepositoryEndpoint} and turns each method call into a Hessian request over HTTP, and this
 * class simply delegates to it (so a {@code SynchronizationController} drives it exactly as any other
 * {@code RepositoryEndpoint}). Domain objects travel raw, marshaled by
 * {@link HessianDomainSerializerFactory}; server exceptions re-throw through the proxy as Hessian
 * faults; every reply is decoded under the type-allowlist guard.
 *
 * <p>Note {@code HessianProxyFactory} uses its own {@code URLConnection}-based HTTP stack (not
 * {@code java.net.http}); {@code setConnectTimeout}/{@code setReadTimeout} configure it.
 */
public final class HessianRpcClient implements RepositoryEndpoint {

    private final RepositoryEndpoint proxy;
    private final JavaNetHessianConnectionFactory connections;

    public HessianRpcClient(URI base) {
        this(base, HessianDomainSerializerFactory.serializerFactory(), HttpClient.newHttpClient());
    }

    public HessianRpcClient(URI base, SerializerFactory serializers) {
        this(base, serializers, HttpClient.newHttpClient());
    }

    /**
     * Routes RPC over the given {@link HttpClient} — supply one built with an {@code SSLContext} to
     * run RPC over TLS (and pick up its timeout / HTTP-2 configuration), so it shares the transport's
     * TLS with the streaming path.
     */
    public HessianRpcClient(URI base, HttpClient http) {
        this(base, HessianDomainSerializerFactory.serializerFactory(), http);
    }

    private HessianRpcClient(URI base, SerializerFactory serializers, HttpClient http) {
        // Always our own connection factory, never Hessian's URLConnection stack. Not only for TLS: it is the
        // only place a request header can be added, and a guarded RPC port refuses a call that carries no
        // X-Session-Id. A client that could not set one could not talk to a secured node at all.
        this(base, serializers, new JavaNetHessianConnectionFactory(http));
    }

    /** Over a connection factory shared with the other routes, so one session binding reaches them all. */
    HessianRpcClient(URI base, SerializerFactory serializers, JavaNetHessianConnectionFactory connections) {
        this.connections = connections;
        this.proxy = HessianProxies.create(RepositoryEndpoint.class, base, serializers, connections);
    }

    /**
     * Presents {@code sessionId} — a {@code SessionId} from the JSON port's {@code login} — on every subsequent
     * call, which is what a guarded Hessian port requires; {@code null} clears it. The counterpart of
     * {@code RepositoryHttpClient.useSession}, and the same session value: one login serves every port a node
     * opens. Without it a secured port answers every call with {@code AuthenticationException}.
     */
    public HessianRpcClient useSession(String sessionId) {
        connections.headers(sessionId == null ? Map.of() : Map.of(TransportHeaders.SESSION, sessionId));
        return this;
    }

    @Override
    public Version commit(String projectId, String branch, VersionId expectedBase,
                          ChangePackage changePackage, LogMessage log, String owner) {
        return proxy.commit(projectId, branch, expectedBase, changePackage, log, owner);
    }

    /**
     * The token-carrying commit, marshalled instead of resolved locally.
     *
     * <p><b>There was no override here, and that silently disabled exactly-once over this port.</b> The overload
     * is a {@code default} on {@link RepositoryEndpoint} — a convenience for endpoints with no
     * {@code CommitTokenStore} — so with nothing declared here the call resolved against this object, fell
     * through to the six-argument commit above, and dropped the token. Nothing failed: the commit landed,
     * {@code commit_tokens} stayed empty, and spec §14.3 quietly became at-least-once for every caller. The cost
     * appears only on the retry the guarantee exists for, and on a fleet that retry usually lands on another
     * node, where the reply is a stale-base {@code CommitRejectedException} rather than the idempotent success
     * the client was entitled to.
     *
     * <p>The comment that stood here reasoned that the default was safe to omit because a skeleton serves an
     * interface's declared methods and this one is not declared. That is wrong twice over: {@code getMethods()}
     * on an interface returns its defaults too, so the server has always had the overload in its map — and even
     * if it had not, dropping a client's idempotency token without telling it is not a safe way to be
     * unsupported.
     *
     * <p>Which leaves the general rule, and it is the opposite of what the old comment assumed: a concrete stub
     * inherits an interface default and executes it <em>locally</em>, where a dynamic proxy over the same
     * interface routes it through its handler and sends it. So a hand-written stub must override <b>every</b>
     * method of a remote interface, defaults included — {@code HessianRpcClientSurfaceTest} is the check that
     * this one still does.
     */
    @Override
    public Version commit(String projectId, String branch, VersionId expectedBase,
                          ChangePackage changePackage, LogMessage log, String owner, CommitToken token) {
        return proxy.commit(projectId, branch, expectedBase, changePackage, log, owner, token);
    }

    /**
     * The metamodel-declaring commit, marshalled rather than resolved locally — for the reason the paragraph
     * above this one exists.
     *
     * <p>{@code commitDeclaring} is a {@code default} on {@link RepositoryEndpoint} whose body <em>throws</em>
     * when a declaration is made, precisely so that an endpoint which cannot check one cannot silently drop it.
     * Without this override that default would resolve against this object and refuse every declared commit over
     * this port, which is the same class of bug as the dropped token and the opposite symptom: loud instead of
     * silent. {@code HessianRpcClientSurfaceTest} is the check that this override still exists.
     */
    @Override
    public Version commitDeclaring(String projectId, String branch, VersionId expectedBase,
                                   ChangePackage changePackage, LogMessage log, String owner, CommitToken token,
                                   String declaredMetamodelId) {
        return proxy.commitDeclaring(projectId, branch, expectedBase, changePackage, log, owner, token,
                declaredMetamodelId);
    }

    /** The commit of a merge, marshalled for the reason {@link #commitDeclaring} is. */
    @Override
    public Version commitMergeDeclaring(String projectId, String branch, VersionId expectedBase, VersionId mergedFrom,
                                        ChangePackage changePackage, LogMessage log, String owner, CommitToken token,
                                        String declaredMetamodelId) {
        return proxy.commitMergeDeclaring(projectId, branch, expectedBase, mergedFrom, changePackage, log, owner, token,
                declaredMetamodelId);
    }

    /**
     * Drift detection's on-demand digest, forwarded to the server rather than inherited.
     *
     * <p>{@link RepositoryEndpoint#stateDigest} has a default body that throws, which is right for an endpoint
     * that genuinely cannot materialise state and wrong for this one: inheriting it would mean a Hessian client
     * with drift detection switched on fails at the first check, or — worse, had the default been permissive —
     * verifies nothing while reporting success. The surface test that caught this names the precedent: the commit
     * idempotency token was silently dropped over Hessian in exactly this way.
     */
    @Override
    public String stateDigest(String projectId, VersionId version) {
        return proxy.stateDigest(projectId, version);
    }

    /**
     * The cheap digest question, forwarded — and it has to be forwarded rather than inherited, because the
     * interface default <em>throws</em>. Left inherited, a Hessian caller asking "is a digest already stored?"
     * would get "this endpoint cannot say" from its own JVM, having never asked the server that could.
     */
    @Override
    public String storedDigest(String projectId, VersionId version) {
        return proxy.storedDigest(projectId, version);
    }

    /** The history chain a client folds forward from — forwarded, or the default would throw in-process. */
    @Override
    public String historyChain(String projectId, VersionId version) {
        return proxy.historyChain(projectId, version);
    }

    /** The canonical form a drift report sends an operator to compare — forwarded for the same reason. */
    @Override
    public String canonicalForm(String projectId, VersionId version) {
        return proxy.canonicalForm(projectId, version);
    }

    /** The checkout a drift repair rebuilds a corrupt base from — forwarded for the same reason. */
    @Override
    public CheckoutResult checkoutVersion(String projectId, VersionId version) {
        return proxy.checkoutVersion(projectId, version);
    }

    @Override
    public VersionId headOf(String projectId, String branch) {
        return proxy.headOf(projectId, branch);
    }

    /**
     * The conformance pre-flight (§14.1, ADR 0019 slice 6). Overridden for the reason this class exists: the
     * interface default throws, so an inherited one would answer "would this be accepted?" locally, with an
     * exception, and never reach the server. {@code owner} rides along because the interface carries it; the
     * server ignores it and uses the session's own user, since the posture is per writer.
     */
    @Override
    public ConformanceDryRun dryRunConformance(String projectId, String branch, VersionId expectedBase,
                                               ChangePackage changePackage, String owner) {
        return proxy.dryRunConformance(projectId, branch, expectedBase, changePackage, owner);
    }

    @Override
    public List<AbstractOperation> getChanges(String projectId, VersionId from, VersionId to) {
        return proxy.getChanges(projectId, from, to);
    }

    /**
     * Overridden rather than inherited, or the single call would be composed <em>on the client</em>.
     *
     * <p>{@code RepositoryEndpoint.update} carries a default body — the old {@code headOf} + {@code getChanges}
     * composition — so that no existing implementation breaks. Inheriting it here would run that composition
     * locally and issue two RPCs, which is the exact cost the call exists to remove, while returning an answer
     * indistinguishable from the right one. {@code HessianRpcClientSurfaceTest} caught precisely that: this method
     * was left inherited, an integration test asserting the <em>answer</em> passed, and the round trip was still
     * being paid. The same shape once silently dropped the commit idempotency token.
     */
    @Override
    public UpdateSpan update(String projectId, String branch, VersionId base) {
        return proxy.update(projectId, branch, base);
    }

    @Override
    public LockToken acquireLock(String projectId, String owner) {
        return proxy.acquireLock(projectId, owner);
    }

    @Override
    public LockToken renewLock(String projectId, LockToken held) {
        return proxy.renewLock(projectId, held);
    }

    @Override
    public void releaseLock(String projectId, LockToken token) {
        proxy.releaseLock(projectId, token);
    }
}
