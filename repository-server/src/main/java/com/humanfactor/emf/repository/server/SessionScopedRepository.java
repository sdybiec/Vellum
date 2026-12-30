package com.humanfactor.emf.repository.server;

import com.humanfactor.emf.repository.api.UpdateSpan;
import com.humanfactor.emf.repository.api.CheckoutResult;
import com.humanfactor.emf.repository.api.LockToken;
import com.humanfactor.emf.repository.api.MetamodelEndpoint;
import com.humanfactor.emf.repository.api.ProjectManagementEndpoint;
import com.humanfactor.emf.repository.api.RepositoryEndpoint;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.protocol.CommitToken;
import com.humanfactor.emf.repository.security.AuthenticationException;
import com.humanfactor.emf.repository.security.Role;
import com.humanfactor.emf.repository.security.SessionId;
import com.humanfactor.emf.repository.server.snapshot.SnapshotSource;
import com.humanfactor.emf.repository.transport.EndpointResolver;
import com.humanfactor.emf.repository.transport.TransportHeaders;
import com.humanfactor.emf.repository.transport.VersionSummaries;
import com.humanfactor.emf.repository.transport.VersionSummary;
import com.humanfactor.emf.repository.validate.ConformanceDryRun;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;

/**
 * One authenticated caller's view of the guarded repository: a {@link RepositoryEndpoint} (and
 * {@link SnapshotSource}) that carries a fixed {@link SessionId} into every {@link SecuredRepositoryService}
 * call. It is what lets a transport whose wire has no room for a session argument — Hessian RPC dispatches the
 * bare {@code RepositoryEndpoint} interface — still be guarded: the transport authenticates the request, binds
 * the session here, and the resulting endpoint serves exactly that one call.
 *
 * <p>The {@code owner} argument the transport-neutral interface carries is <b>ignored</b>, deliberately and per
 * {@link RepositoryEndpoint}'s own contract: over an authenticated transport the lock owner and the commit
 * author are the session's principal, not a string the caller chose. Honouring it would let any authenticated
 * peer take a lock in someone else's name.
 */
public final class SessionScopedRepository
        implements RepositoryEndpoint, SnapshotSource, ProjectManagementEndpoint, MetamodelEndpoint {

    private final SecuredRepositoryService secured;
    private final SessionId session;

    public SessionScopedRepository(SecuredRepositoryService secured, SessionId session) {
        this.secured = secured;
        this.session = session;
    }

    /**
     * An {@link EndpointResolver} over {@code secured}: a request's credential becomes the session every call it
     * makes is checked against, and a request that carried none gets an endpoint that refuses — with the same
     * {@code missing X-Session-Id} the JSON port raises, so one wrong answer does not read as two different
     * problems depending on which port a client happened to hit.
     */
    public static EndpointResolver resolver(SecuredRepositoryService secured) {
        return credential -> credential == null || credential.isEmpty()
                ? unauthenticated("missing " + TransportHeaders.SESSION)
                : new SessionScopedRepository(secured, new SessionId(credential));
    }

    @Override
    public Version commit(String projectId, String branch, VersionId expectedBase,
                          ChangePackage changePackage, LogMessage log, String owner) {
        return secured.commit(session, projectId, branch, expectedBase, changePackage, log);
    }

    @Override
    public Version commit(String projectId, String branch, VersionId expectedBase,
                          ChangePackage changePackage, LogMessage log, String owner, CommitToken token) {
        return secured.commit(session, projectId, branch, expectedBase, changePackage, log, token);
    }

    /**
     * The declaring commit, carried into the guarded call rather than inherited — and that distinction is the
     * whole point of this override.
     *
     * <p>Every guarded transport serves this class: Hessian RPC dispatches the bare {@code RepositoryEndpoint}
     * interface, so a session has nowhere else to live. {@code commitDeclaring} is a {@code default} on that
     * interface, and a concrete class resolves an inherited default <em>locally</em> — so without this override
     * a client declaring a metamodel over any guarded Hessian route would be told, by its own server-side
     * adapter, that the endpoint cannot check a declaration. The one thing that must not happen is the other
     * failure mode: the default is written to throw rather than commit undeclared, so the declaration could not
     * have been silently dropped. {@code HessianRpcClientSurfaceTest} guards the client side of this same trap.
     */
    @Override
    public Version commitDeclaring(String projectId, String branch, VersionId expectedBase,
                                   ChangePackage changePackage, LogMessage log, String owner, CommitToken token,
                                   String declaredMetamodelId) {
        return secured.commit(session, projectId, branch, expectedBase, changePackage, log, token, null,
                declaredMetamodelId);
    }

    @Override
    public Version commitMergeDeclaring(String projectId, String branch, VersionId expectedBase, VersionId mergedFrom,
                                        ChangePackage changePackage, LogMessage log, String owner, CommitToken token,
                                        String declaredMetamodelId) {
        return secured.commit(session, projectId, branch, expectedBase, changePackage, log, token, mergedFrom,
                declaredMetamodelId);
    }

    @Override
    public VersionId headOf(String projectId, String branch) {
        return secured.headOf(session, projectId, branch);
    }

    /**
     * The conformance pre-flight (§14.1, ADR 0019 slice 6), overridden rather than inherited for the reason this
     * adapter exists: the interface default throws, because a {@code RepositoryEndpoint} with no server behind it
     * cannot validate a hypothetical state. Inherited, every guarded transport would answer a client's "would
     * this be accepted?" with an exception — and the {@code owner} argument the interface carries is ignored here
     * in favour of the session's own user, since the posture is per writer and a caller must not name someone
     * else's.
     */
    @Override
    public ConformanceDryRun dryRunConformance(String projectId, String branch, VersionId expectedBase,
                                               ChangePackage changePackage, String owner) {
        return secured.dryRunConformance(session, projectId, branch, expectedBase, changePackage);
    }

    @Override
    public List<AbstractOperation> getChanges(String projectId, VersionId from, VersionId to) {
        return secured.getChanges(session, projectId, from, to);
    }

    /** Overridden rather than inherited: the interface default would make two guarded calls out of one. */
    @Override
    public UpdateSpan update(String projectId, String branch, VersionId base) {
        return secured.update(session, projectId, branch, base);
    }

    @Override
    public LockToken acquireLock(String projectId, String owner) {
        return secured.acquireLock(session, projectId);
    }

    /**
     * Lease renewal, carried into the guarded call — found, and fixed, by the guard below this class's own
     * commit methods.
     *
     * <p>{@code renewLock} is a {@code default} that returns {@code null}, whose documented meaning is "this
     * endpoint cannot renew, so your lease runs as granted". Inheriting it here made that true of <b>every
     * guarded Hessian route</b>: {@code HessianRepositoryServer} dispatches {@code renewLock} to this object,
     * which answered "cannot renew" while {@code SecuredRepositoryService.renewLock} sat one call away. A long
     * critical section over that transport could lose the project on a lease it was entitled to extend, and
     * nothing failed to say so — the same silent-capability-loss shape as the dropped idempotency token, which
     * is why {@code SessionScopedRepositoryCarriesEveryEndpointCallTest} now covers this class.
     */
    @Override
    public LockToken renewLock(String projectId, LockToken held) {
        return secured.renewLock(session, projectId, held);
    }

    @Override
    public void releaseLock(String projectId, LockToken token) {
        secured.releaseLock(session, projectId, token);
    }

    @Override
    public CheckoutResult checkout(String projectId, String branch) {
        return secured.checkout(session, projectId, branch);
    }

    @Override
    public CheckoutResult checkoutVersion(String projectId, VersionId version) {
        return secured.checkoutVersion(session, projectId, version);
    }

    @Override
    public String stateDigest(String projectId, VersionId version) {
        return secured.stateDigest(session, projectId, version);
    }

    @Override
    public String canonicalForm(String projectId, VersionId version) {
        return secured.canonicalForm(session, projectId, version);
    }

    @Override
    public String historyChain(String projectId, VersionId version) {
        return secured.historyChain(session, projectId, version);
    }

    @Override
    public String storedDigest(String projectId, VersionId version) {
        return secured.storedDigest(session, projectId, version);
    }

    // ---- ProjectManagementEndpoint --------------------------------------------

    @Override
    public Version share(String projectId, Project initial, LogMessage log, String metamodelId,
                         String contentType, String containmentFeatures) {
        return secured.share(session, projectId, initial, log, metamodelId, contentType,
                containmentFeatures);
    }

    @Override
    public List<String> listProjects() {
        return secured.listProjects(session);
    }

    @Override
    public void deleteProject(String projectId, String confirmation) {
        secured.deleteProject(session, projectId, confirmation);
    }

    @Override
    public List<Branch> branches(String projectId) {
        return secured.getBranches(session, projectId);
    }

    @Override
    public Branch createBranch(String projectId, VersionId from, String name) {
        return secured.createBranch(session, projectId, from, name);
    }

    @Override
    public List<VersionSummary> history(String projectId, String branch) {
        // Both reads are guarded; the summary is assembled here so a Version's change package and snapshot
        // never reach the wire for what is a listing.
        return VersionSummaries.from(
                secured.getHistory(session, projectId, branch), secured.tags(session, projectId),
                secured.versionMetamodels(session, projectId), secured.versionCommitters(session, projectId));
    }

    @Override
    public Version commitMerge(String projectId, String branch, VersionId expectedBase, VersionId mergedFrom,
                               ChangePackage changePackage, LogMessage log) {
        return secured.commit(session, projectId, branch, expectedBase, changePackage, log, null, mergedFrom);
    }

    @Override
    public byte[] exportHistory(String projectId) {
        return secured.exportHistory(session, projectId);
    }

    @Override
    public void importHistory(String projectId, byte[] bundle) {
        secured.importHistory(session, projectId, bundle);
    }

    @Override
    public Map<String, VersionId> tags(String projectId) {
        return secured.tags(session, projectId);
    }

    @Override
    public void tag(String projectId, VersionId version, String name) {
        secured.tag(session, projectId, version, name);
    }

    @Override
    public boolean removeTag(String projectId, String name) {
        return secured.removeTag(session, projectId, name);
    }

    @Override
    public Map<String, Role> listGrants(String projectId) {
        return secured.listGrants(session, projectId);
    }

    @Override
    public void grantRole(String projectId, String username, Role role) {
        secured.grantRole(session, projectId, username, role);
    }

    @Override
    public void revokeRole(String projectId, String username) {
        secured.revokeRole(session, projectId, username);
    }

    // ---- MetamodelEndpoint ------------------------------------------------------
    //
    // The service returns Optional here; the wire cannot carry one (the encoder refuses a non-Serializable
    // Optional outright), so absence is unwrapped to null at this boundary rather than leaking a type that
    // fails at encode time.

    @Override
    public String metamodelOf(String projectId) {
        return secured.metamodel(session, projectId).orElse(null);
    }

    @Override
    public String contentTypeOf(String projectId) {
        return secured.contentType(session, projectId).orElse(null);
    }

    @Override
    public java.util.List<String> declarationOf(String projectId) {
        return secured.declaration(session, projectId)
                .map(d -> java.util.List.of(d.containmentFeatures(), d.fragmentingFeatures()))
                .orElse(null);
    }

    @Override
    public void setDeclaration(String projectId, String containmentFeatures, String fragmentingFeatures) {
        secured.setDeclaration(session, projectId, containmentFeatures, fragmentingFeatures);
    }

    @Override
    public void uploadMetamodel(String projectId, byte[] ecore) {
        secured.uploadMetamodel(session, projectId, ecore);
    }

    @Override
    public byte[] downloadMetamodel(String projectId) {
        return secured.downloadMetamodel(session, projectId).orElse(null);
    }

    @Override
    public List<String> catalogNsUris() {
        // Copied into a List deliberately: a Set is re-read as a list on the wire, so declaring one would hand
        // the caller a ClassCastException instead of a value.
        return List.copyOf(secured.catalogNsUris(session));
    }

    @Override
    public byte[] catalogMetamodel(String nsUri) {
        return secured.catalogMetamodel(session, nsUri).orElse(null);
    }

    @Override
    public String catalogMetamodelHash(String nsUri) {
        return secured.catalogMetamodelHash(session, nsUri).orElse(null);
    }

    @Override
    public String putCatalogMetamodel(String nsUri, byte[] ecore) {
        return secured.putCatalogMetamodel(session, nsUri, ecore);
    }

    /**
     * The endpoint handed to a caller who presented no credential: every method throws. The refusal is deferred
     * to the call rather than raised at resolution so it travels the transport's own error path — over Hessian
     * RPC that means a fault carrying the real {@link AuthenticationException}, which the client re-throws as
     * itself, instead of a bare HTTP status the client would surface as a connection failure.
     *
     * <p>A proxy rather than a hand-written stub, and that is not laziness. It implements <em>every</em> surface
     * this class does, so an anonymous call to any of them is refused as unauthenticated instead of dying on the
     * binding's cast — and it keeps doing so when a surface gains a method, which a stub of thirty throwing
     * overrides would not. The one thing worth getting right by hand is {@link Object}'s methods: a proxy that
     * throws from {@code toString} is unusable in a debugger and in a log line.
     *
     * <p><b>The surface list is derived, and this paragraph used to claim more than the code delivered.</b> It
     * said the proxy keeps implementing every surface "when a surface gains a method <em>or the port gains a
     * surface</em>" — and the two are not the same guarantee. Reflection does cover a new method for free. A new
     * <em>interface</em> on this class reached nothing: the list was four names typed by hand, so an anonymous
     * call on the fifth surface would have died on exactly the cast this proxy exists to prevent, while the
     * javadoc said it could not. {@code getInterfaces()} makes the sentence true instead of aspirational.
     */
    private static RepositoryEndpoint unauthenticated(String why) {
        Class<?>[] surfaces = SessionScopedRepository.class.getInterfaces();
        return (RepositoryEndpoint) Proxy.newProxyInstance(
                SessionScopedRepository.class.getClassLoader(), surfaces, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "toString":
                            if (args == null) {
                                return "unauthenticated(" + why + ")";
                            }
                            break;
                        case "hashCode":
                            if (args == null) {
                                return System.identityHashCode(proxy);
                            }
                            break;
                        case "equals":
                            if (args != null && args.length == 1) {
                                return proxy == args[0];
                            }
                            break;
                        default:
                            break;
                    }
                    throw new AuthenticationException(why);
                });
    }
}
