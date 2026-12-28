package com.humanfactor.emf.repository.server;

import com.humanfactor.emf.repository.server.resolver.AclRoleResolver;
import com.humanfactor.emf.repository.server.resolver.RoleResolver;
import com.humanfactor.emf.repository.server.resolver.SingleTenantResolver;
import com.humanfactor.emf.repository.server.resolver.TenantResolver;
import com.humanfactor.emf.repository.server.quota.CommitQuota;
import com.humanfactor.emf.repository.server.quota.IdentityQuota;
import com.humanfactor.emf.repository.server.quota.OperationClassifier;
import com.humanfactor.emf.repository.api.UpdateSpan;
import com.humanfactor.emf.repository.api.quota.QuotaUsage;
import com.humanfactor.emf.repository.server.quota.UnlimitedCommitQuota;
import com.humanfactor.emf.repository.server.quota.UnlimitedIdentityQuota;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.settings.Settings;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.protocol.CommitToken;
import com.humanfactor.emf.repository.security.Action;
import com.humanfactor.emf.repository.governance.ResidencyRegistry;
import com.humanfactor.emf.repository.security.ResidencyViolationException;
import com.humanfactor.emf.repository.security.AccessDeniedException;
import com.humanfactor.emf.repository.security.AuthorizationStrategy;
import com.humanfactor.emf.repository.security.LastAdminException;
import com.humanfactor.emf.repository.security.Role;
import com.humanfactor.emf.repository.security.Session;
import com.humanfactor.emf.repository.security.SessionId;
import com.humanfactor.emf.repository.security.SessionManager;
import com.humanfactor.emf.repository.transport.http.NodeDrainingException;
import com.humanfactor.emf.repository.api.LockToken;
import com.humanfactor.emf.repository.api.CheckoutResult;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.validate.ConformanceDryRun;
import com.humanfactor.emf.repository.validate.ConformanceSchema;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Guards every {@link RepositoryService} call with authentication and authorization
 * (spec §10): each method carries a {@link SessionId}, which is resolved to a live
 * {@link Session} and checked against the required {@link Action} for the project before
 * the call is delegated. Sharing a project grants its owner {@code ADMIN}.
 */
public final class SecuredRepositoryService {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(SecuredRepositoryService.class);

    private final RepositoryService delegate;
    private final SessionManager sessions;
    private final AuthorizationStrategy authorization;
    private IdentityQuota identityQuota = new UnlimitedIdentityQuota();
    private CommitQuota tenantQuota = new UnlimitedCommitQuota();
    private TenantResolver tenantResolver = new SingleTenantResolver();
    private ResidencyRegistry residency;
    private com.humanfactor.emf.repository.admin.health.NodeHealth nodeHealth;
    private java.util.Set<String> catalogOperators = java.util.Set.of(); // empty ⇒ strictly append-only
    private com.humanfactor.emf.repository.admin.tenant.TenantLifecycle tenants; // null ⇒ no lifecycle gate
    private java.util.function.Function<String, String> tenantOfProject;
    private CommitQuota projectQuota = new UnlimitedCommitQuota();
    private CommitQuota branchQuota = new UnlimitedCommitQuota();
    private CommitQuota roleQuota = new UnlimitedCommitQuota();
    private RoleResolver roleResolver = (identity, projectId) -> AclRoleResolver.NO_ROLE;
    private CommitQuota windowQuota = new UnlimitedCommitQuota();
    private CommitQuota operationTypeQuota = new UnlimitedCommitQuota();
    private OperationClassifier operationClassifier = OperationClassifier.byLeafType();
    private CommitQuota metamodelTypeQuota = new UnlimitedCommitQuota();
    private boolean metamodelTypeQuotaEnabled; // gates the extra base-version resolution it needs
    // Notified (projectId, username) after a role is revoked, so an ephemeral READ-scoped channel (presence) can drop
    // the affected connections. Off by default — a no-op — so nothing changes unless a deployment wires it.
    private final java.util.List<java.util.function.BiConsumer<String, String>> revocationListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    /** Metamodel-type key used when an element's type is null or unresolvable. */
    private static final String UNKNOWN_TYPE = "unknown";

    /** The single subject the repository-wide time-window quota is keyed by. */
    private static final String WINDOW_SUBJECT = "repository";

    public SecuredRepositoryService(RepositoryService delegate, SessionManager sessions,
                                    AuthorizationStrategy authorization) {
        this.delegate = delegate;
        this.sessions = sessions;
        this.authorization = authorization;
    }

    /**
     * Enforces an identity-keyed commit quota (spec §13.2, §14.7): every commit is reserved against
     * the authenticated caller's cumulative budget before it is applied and confirmed only once it
     * lands, so a rejected commit consumes nothing. Defaults to {@link UnlimitedIdentityQuota} (off).
     */
    /**
     * Gates new versions on the node's drain state (PROD-04): while draining, {@code share} and {@code commit}
     * are refused with {@link NodeDrainingException} so the client retries against another node. Applies on every
     * transport, which is the point — see {@code refuseWhileDraining}. Off unless wired.
     */
    public SecuredRepositoryService withNodeHealth(com.humanfactor.emf.repository.admin.health.NodeHealth health) {
        this.nodeHealth = health;
        return this;
    }

    /**
     * The usernames allowed to repoint a catalog namespace at different bytes; empty — the default — means
     * nobody, and the catalog is then strictly append-only.
     *
     * <p>Deliberately a <em>narrow</em> override rather than an authorization model. The protection is that a
     * namespace pointer does not move (see {@link #putCatalogMetamodel}); this exists so a correction is possible
     * at all, by the same people who can already drain the node and shred a tenant. An unconfigured server has no
     * override, which is the behaviour to reason about first.
     */
    public SecuredRepositoryService withCatalogOperators(java.util.Set<String> operators) {
        this.catalogOperators = operators == null ? java.util.Set.of() : java.util.Set.copyOf(operators);
        return this;
    }

    public SecuredRepositoryService withIdentityQuota(IdentityQuota identityQuota) {
        this.identityQuota = identityQuota;
        return this;
    }

    /**
     * Enforces a tenant-level commit quota (spec §13.2, §14.7): every commit is also reserved
     * against the aggregate budget of the caller's tenant (as mapped by {@code tenantResolver}), so
     * a commit that fits the caller's own budget can still be rejected because the tenant's shared
     * ceiling is exhausted. Layered on top of the identity quota — both must admit the commit, and
     * both are refunded if it is rejected. Defaults to {@link UnlimitedCommitQuota} (off).
     */
    public SecuredRepositoryService withTenantQuota(CommitQuota tenantQuota, TenantResolver tenantResolver) {
        this.tenantQuota = tenantQuota;
        this.tenantResolver = tenantResolver;
        return this;
    }

    /**
     * Enforces data residency (PROD-16): every project-scoped call refuses a tenant this node's region may not
     * serve, throwing {@link ResidencyViolationException} — mapped to HTTP <b>451 Unavailable For Legal
     * Reasons</b>. Off unless configured, and even then a no-op for unpinned tenants.
     *
     * <p>Residency's primary mechanism is the deployment topology: region-local fleets over region-local
     * stores, where it holds by construction. This is the belt-and-braces second line for the case where
     * routing sends a request to the wrong fleet anyway, which is exactly when a silent success is worst.
     *
     * @param residency      this node's registry, constructed with the region the node runs in
     * @param tenantOfProject maps a project to its owning tenant — the same boundary
     *                        {@code EncryptingVersionCodec} and {@code CachingProviderFactory} already use,
     *                        so a deployment has one answer to "whose data is this", not three
     */
    public SecuredRepositoryService withResidency(ResidencyRegistry residency,
                                                  java.util.function.Function<String, String> tenantOfProject) {
        this.residency = Objects.requireNonNull(residency, "residency");
        this.tenantOfProject = requireOneResolver(tenantOfProject, "withResidency");
        return this;
    }

    /**
     * Enforces the tenant lifecycle on the write path (production-readiness PROD-10): a commit, share, branch
     * or delete against a project whose tenant is {@code SUSPENDED} or {@code DELETED} is refused with
     * {@link com.humanfactor.emf.repository.admin.tenant.TenantNotWritableException}.
     *
     * <p>PROD-10's acceptance names this guard and the exception by name, and
     * {@code TenantNotWritableException}'s own javadoc says "wire {@code TenantLifecycle.requireWritable} into
     * the write path". Nothing did: the method had no caller anywhere in the tree, so suspending a tenant
     * changed a status field and nothing else.
     */
    public SecuredRepositoryService withTenantLifecycle(
            com.humanfactor.emf.repository.admin.tenant.TenantLifecycle tenants,
            java.util.function.Function<String, String> tenantOfProject) {
        this.tenants = Objects.requireNonNull(tenants, "tenants");
        this.tenantOfProject = requireOneResolver(tenantOfProject, "withTenantLifecycle");
        return this;
    }

    /**
     * The project-to-tenant resolver, which <b>two</b> {@code with*} methods supply and <b>one</b> field holds.
     *
     * <h2>What this refuses, and the run that found it</h2>
     *
     * {@link #withResidency} and {@link #withTenantLifecycle} each take a resolver and each wrote this field,
     * so the later call silently won for <em>both</em> controls and the earlier call's argument was dead. The
     * launcher passes the same function to both, so the behaviour was correct — but the shape allowed exactly
     * the state the residency javadoc above says must never exist, and allowed it invisibly: an argument that
     * looks load-bearing, is ignored, and leaves residency enforcing against whichever boundary the tenant
     * lifecycle was given.
     *
     * <p>Found by an injection that failed to fire. A test replaced the resolver handed to {@code wireResidency}
     * in the launcher, expecting a residency test to redden; the integration test that configures
     * {@code vellum.tenants} stayed <b>green</b>, because installing a tenant lifecycle overwrote the injected
     * resolver with the real one, while the test that configures no tenants reddened as predicted. The
     * difference between two residency tests was which one happened to install a lifecycle afterwards.
     *
     * <p>So the field stays single — one deployment, one answer to "whose data is this" — and a second,
     * <em>different</em> resolver is now a loud failure instead of a silent overwrite. Compared by identity on
     * purpose: two lambdas that behave alike are still two statements of one boundary, and the fix for that is
     * to pass the same one, which is what the launcher does.
     */
    private java.util.function.Function<String, String> requireOneResolver(
            java.util.function.Function<String, String> incoming, String caller) {
        Objects.requireNonNull(incoming, "tenantOfProject");
        if (tenantOfProject != null && tenantOfProject != incoming) {
            throw new IllegalStateException(caller + " was given a different project-to-tenant resolver than "
                    + "the one already installed. One field holds it, so the second call would silently decide "
                    + "the boundary for residency AND the tenant lifecycle, and the first caller's resolver "
                    + "would be dead. Pass the same resolver to both -- a deployment has one answer to 'whose "
                    + "data is this', not two");
        }
        return incoming;
    }

    /**
     * Enforces a per-project commit quota (spec §13.2, §14.7): every commit is also reserved against
     * the target project's budget — a cap on the total commits and/or operations one project may
     * accumulate, regardless of who writes them (a bound on the size of a project's history). Layered
     * alongside the identity and tenant quotas — all must admit the commit, and all are refunded if
     * it is rejected. The subject is the project id directly, so no resolver is needed. Defaults to
     * {@link UnlimitedCommitQuota} (off).
     */
    public SecuredRepositoryService withProjectQuota(CommitQuota projectQuota) {
        this.projectQuota = projectQuota;
        return this;
    }

    /**
     * Enforces a per-branch commit quota (spec §13.2, §14.7): every commit is also reserved against
     * the target branch's budget — a cap on the total commits and/or operations one branch may
     * accumulate. The finest scope: the subject is the composite {@code (project, branch)} key, so
     * branches of the same project — and same-named branches in different projects — are budgeted
     * independently. Layered alongside the identity, tenant, and project quotas — all must admit the
     * commit, and all are refunded if it is rejected. Defaults to {@link UnlimitedCommitQuota} (off).
     */
    public SecuredRepositoryService withBranchQuota(CommitQuota branchQuota) {
        this.branchQuota = branchQuota;
        return this;
    }

    /**
     * Enforces a per-role commit quota (spec §10, §13.2, §14.7): every commit is also reserved
     * against the budget of the role the caller acts in on the project — as mapped by
     * {@code roleResolver} (see {@link AclRoleResolver}) — so a role can be metered independently
     * (e.g. a {@code contributor} role capped more tightly than a {@code maintainer} one). Layered
     * alongside the identity, tenant, project, and branch quotas — all must admit the commit, and all
     * are refunded if it is rejected. Defaults to {@link UnlimitedCommitQuota} (off).
     */
    public SecuredRepositoryService withRoleQuota(CommitQuota roleQuota, RoleResolver roleResolver) {
        this.roleQuota = roleQuota;
        this.roleResolver = roleResolver;
        return this;
    }

    /**
     * Enforces a repository-wide time-window commit quota (spec §13.2, §14.7): a throughput ceiling
     * on the total commits and/or operations accepted per rolling window (e.g. "N operations per
     * hour"), refreshed when the window advances. Layered alongside the subject-scoped quotas — it
     * bounds aggregate write rate rather than any one subject's lifetime total. Defaults to
     * {@link UnlimitedCommitQuota} (off).
     */
    public SecuredRepositoryService withWindowedQuota(CommitQuota windowQuota) {
        this.windowQuota = windowQuota;
        return this;
    }

    /**
     * Enforces a per-operation-type commit quota (spec §4.2, §13.2, §14.7): each commit is charged
     * against a budget per kind of operation it carries (attribute edits, reference changes,
     * create/delete, …), so a specific kind of change can be capped independently of total volume —
     * e.g. bounding bulk deletes. A commit reserves each type it contains, weighted by that type's
     * count; composites are flattened to their leaves and classified by {@code classifier}. Defaults
     * to {@link UnlimitedCommitQuota} (off) with the {@link OperationClassifier#byLeafType()}
     * classifier.
     */
    public SecuredRepositoryService withOperationTypeQuota(CommitQuota operationTypeQuota) {
        return withOperationTypeQuota(operationTypeQuota, OperationClassifier.byLeafType());
    }

    /** As {@link #withOperationTypeQuota(CommitQuota)}, with a custom operation classifier. */
    public SecuredRepositoryService withOperationTypeQuota(CommitQuota operationTypeQuota,
                                                           OperationClassifier classifier) {
        this.operationTypeQuota = operationTypeQuota;
        this.operationClassifier = classifier;
        return this;
    }

    /**
     * Enforces a per-metamodel-type commit quota (spec §4.1, §13.2, §14.7): each commit is charged
     * against a budget per metamodel type (EClass) of the elements its operations touch, so churn on
     * one kind of element can be capped independently of another — e.g. bounding edits to
     * {@code Book} elements while leaving {@code Author} ones free. Each operation is charged to the
     * type of the element it targets; the type is read from elements created in the same commit, else
     * resolved against the base version (an extra checkout this quota needs, done only when enabled).
     * Defaults to {@link UnlimitedCommitQuota} (off).
     */
    public SecuredRepositoryService withMetamodelTypeQuota(CommitQuota metamodelTypeQuota) {
        this.metamodelTypeQuota = metamodelTypeQuota;
        this.metamodelTypeQuotaEnabled = true;
        return this;
    }

    /** The authenticated caller's confirmed identity-quota usage (spec §13.2) — for admin/metrics. */
    public QuotaUsage quotaUsage(SessionId sid) {
        return identityQuota.usage(sessions.resolve(sid).username());
    }

    /** The confirmed usage of the caller's tenant against the tenant quota (spec §13.2). */
    public QuotaUsage tenantQuotaUsage(SessionId sid) {
        return tenantQuota.usage(tenantResolver.tenantOf(sessions.resolve(sid).username()));
    }

    /** A project's confirmed usage against the project quota (spec §13.2). */
    public QuotaUsage projectQuotaUsage(String projectId) {
        return projectQuota.usage(projectId);
    }

    /** A branch's confirmed usage against the branch quota (spec §13.2). */
    public QuotaUsage branchQuotaUsage(String projectId, String branch) {
        return branchQuota.usage(branchSubject(projectId, branch));
    }

    /** A role's confirmed usage against the role quota (spec §13.2). */
    public QuotaUsage roleQuotaUsage(String role) {
        return roleQuota.usage(role);
    }

    /** Confirmed usage of the current time window against the repository-wide windowed quota (spec §13.2). */
    public QuotaUsage windowQuotaUsage() {
        return windowQuota.usage(WINDOW_SUBJECT);
    }

    /** An operation type's confirmed usage against the per-operation-type quota (spec §4.2, §13.2). */
    public QuotaUsage operationTypeQuotaUsage(String operationType) {
        return operationTypeQuota.usage(operationType);
    }

    /** Flattens composites and tallies leaf operations by their classifier key. */
    private Map<String, Integer> operationTypeCounts(ChangePackage cp) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (AbstractOperation op : cp.operations()) {
            tallyLeaves(op, counts);
        }
        return counts;
    }

    private void tallyLeaves(AbstractOperation op, Map<String, Integer> counts) {
        List<AbstractOperation> subs = op.subOperations();
        if (subs.isEmpty()) {
            counts.merge(operationClassifier.classify(op), 1, Integer::sum);
        } else {
            for (AbstractOperation sub : subs) {
                tallyLeaves(sub, counts);
            }
        }
    }

    /** An element's confirmed usage against the per-metamodel-type quota (spec §4.1, §13.2). */
    public QuotaUsage metamodelTypeQuotaUsage(String metamodelType) {
        return metamodelTypeQuota.usage(metamodelType);
    }

    /**
     * The live, enforced commit quotas by operator-facing name — the single source of truth for the admin
     * reconcile surface (wire it straight into {@code AdminControlApi.withQuotas}). Returning the very
     * instances this service reserves against guarantees an operator reconciles a leaked reservation (spec
     * §13.2) on the same budget the commit path enforces, never a divergent copy. Only quotas actually
     * configured appear — an unset quota is off ({@link UnlimitedCommitQuota}) and has nothing to reconcile.
     * The repository-wide windowed quota is deliberately excluded: its reservations self-heal when the window
     * rolls, so it needs no operator action (and its reconcile would be a no-op that misleads).
     */
    public Map<String, CommitQuota> quotas() {
        Map<String, CommitQuota> live = new LinkedHashMap<>();
        putIfEnforced(live, "identity", identityQuota);
        putIfEnforced(live, "tenant", tenantQuota);
        putIfEnforced(live, "project", projectQuota);
        putIfEnforced(live, "branch", branchQuota);
        putIfEnforced(live, "role", roleQuota);
        putIfEnforced(live, "operation-type", operationTypeQuota);
        putIfEnforced(live, "metamodel-type", metamodelTypeQuota);
        return live;
    }

    private static void putIfEnforced(Map<String, CommitQuota> live, String name, CommitQuota quota) {
        if (!(quota instanceof UnlimitedCommitQuota) && !(quota instanceof UnlimitedIdentityQuota)) {
            live.put(name, quota); // an Unlimited quota is off — nothing to reconcile
        }
    }

    /** Tallies leaf operations by the metamodel type of the element each one targets. */
    private Map<String, Integer> metamodelTypeCounts(ChangePackage cp, Project base) {
        Map<ModelElementId, String> createdTypes = new HashMap<>();
        for (AbstractOperation op : cp.operations()) {
            indexCreatedTypes(op, createdTypes);
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (AbstractOperation op : cp.operations()) {
            tallyLeavesByMetamodelType(op, base, createdTypes, counts);
        }
        return counts;
    }

    private void indexCreatedTypes(AbstractOperation op, Map<ModelElementId, String> createdTypes) {
        if (op instanceof CreateDeleteOperation cd && !cd.isDelete()) {
            for (ModelElement element : cd.elements()) {
                createdTypes.put(element.id(), element.type());
            }
        }
        for (AbstractOperation sub : op.subOperations()) {
            indexCreatedTypes(sub, createdTypes);
        }
    }

    private void tallyLeavesByMetamodelType(AbstractOperation op, Project base,
                                            Map<ModelElementId, String> createdTypes, Map<String, Integer> counts) {
        List<AbstractOperation> subs = op.subOperations();
        if (subs.isEmpty()) {
            counts.merge(metamodelTypeOf(op.modelElementId(), base, createdTypes), 1, Integer::sum);
        } else {
            for (AbstractOperation sub : subs) {
                tallyLeavesByMetamodelType(sub, base, createdTypes, counts);
            }
        }
    }

    private static String metamodelTypeOf(ModelElementId id, Project base,
                                          Map<ModelElementId, String> createdTypes) {
        String type = id == null ? null : createdTypes.get(id);
        if (type == null && id != null && base.contains(id)) {
            type = base.element(id).type();
        }
        return type == null ? UNKNOWN_TYPE : type;
    }

    /** Resolves the base version's project for type lookup; an unresolvable base yields an empty one. */
    private Project resolveBaseForTypes(String projectId, VersionId expectedBase) {
        try {
            return delegate.resolve(projectId, expectedBase);
        } catch (RuntimeException unresolvable) {
            return new InMemoryProject(); // stale/unknown base — types come from created-in-commit only
        }
    }

    /** The composite subject key that scopes a branch quota to one {@code (project, branch)} pair. */
    private static String branchSubject(String projectId, String branch) {
        return projectId + "/" + branch;
    }

    /** Shares a project; the authenticated caller becomes its ADMIN (spec §6.1). */
    public Version share(SessionId sid, String projectId, Project initial, LogMessage log) {
        return share(sid, projectId, initial, log, null);
    }

    /** As {@link #share(SessionId, String, Project, LogMessage)}, also recording the project's metamodel id (ADR 0008). */
    public Version share(SessionId sid, String projectId, Project initial, LogMessage log, String metamodelId) {
        return share(sid, projectId, initial, log, metamodelId, null);
    }

    /**
     * As {@link #share(SessionId, String, Project, LogMessage, String)}, also recording the project's metamodel-neutral
     * content-type (ADR 0014).
     */
    public Version share(SessionId sid, String projectId, Project initial, LogMessage log, String metamodelId,
                         String contentType) {
        return share(sid, projectId, initial, log, metamodelId, contentType, null);
    }

    /**
     * As above, also publishing the project's containment policy (spec §8.5) — the feature names holding
     * parent→child edges, comma-separated. Requires nothing beyond an authenticated share: it is a fact about
     * the metamodel the sharer is already publishing, not a privilege.
     */
    public Version share(SessionId sid, String projectId, Project initial, LogMessage log, String metamodelId,
                         String contentType, String containmentFeatures) {
        Session session = sessions.resolve(sid); // must be authenticated
        refuseWhileDraining();
        return delegate.creating(projectId, () -> forgetMembers(projectId, session.username()), () -> {
            Version root = delegate.share(projectId, initial, log, metamodelId, contentType, containmentFeatures);
            // Who shared it, from the session -- not log.author(), which is whatever the client wrote.
            delegate.recordCommitter(projectId, root.id(), session.username());
            authorization.grantOwner(projectId, session.username());
            return root;
        });
    }

    /**
     * Ends the rights that users have on an id no project has: those of a deleted project's members, which would
     * otherwise hold on the project now being created. Before it exists, so that there is no moment at which they do.
     * Rights that an operator granted ahead of the project end too; nothing tells them apart.
     */
    private void forgetMembers(String projectId, String newOwner) {
        for (String username : authorization.forgetProject(projectId)) {
            if (!username.equals(newOwner)) {
                severChannels(projectId, username);
            }
        }
    }

    /** The project's recorded metamodel id (ADR 0008), or empty for a legacy project; requires READ. */
    public java.util.Optional<String> metamodel(SessionId sid, String projectId) {
        guard(sid, projectId, Action.READ);
        return delegate.metamodel(projectId);
    }

    /** The project's recorded content-type (ADR 0014), or empty when none; requires READ (the checkout-time read). */
    public java.util.Optional<String> contentType(SessionId sid, String projectId) {
        guard(sid, projectId, Action.READ);
        return delegate.contentType(projectId);
    }

    /**
     * Uploads the project's metamodel content (Option B(i)) — opaque {@code .ecore} bytes. Requires ADMINISTER: the
     * metamodel defines the shape of every model in the project, so only the project's admin may set it.
     */
    public void uploadMetamodel(SessionId sid, String projectId, byte[] ecore) {
        guard(sid, projectId, Action.ADMINISTER);
        delegate.uploadMetamodel(projectId, ecore);
    }

    /**
     * Publishes both halves of the project's partitioning declaration. Requires <b>ADMINISTER</b>, on
     * {@link #uploadMetamodel}'s reasoning rather than {@code share}'s: publishing containment <em>at share
     * time</em> is a fact the sharer is already stating about the metamodel, but changing the declaration of a
     * project that exists changes how every later snapshot is cut, and which reads can be scoped. That is a
     * project-configuration decision, like the metamodel it is derived from.
     */
    public void setDeclaration(SessionId sid, String projectId, String containmentFeatures,
                               String fragmentingFeatures) {
        guard(sid, projectId, Action.ADMINISTER);
        delegate.setDeclaration(projectId, containmentFeatures, fragmentingFeatures);
    }

    /** Both halves of the project's declaration, or empty unless both were published. Requires READ. */
    public java.util.Optional<com.humanfactor.emf.repository.server.persistence.PersistenceProvider.Declaration>
            declaration(SessionId sid, String projectId) {
        guard(sid, projectId, Action.READ);
        return delegate.declaration(projectId);
    }

    /**
     * <b>Would this commit be accepted?</b> — §14.1's pre-flight (ADR 0019 slice 6). Requires <b>WRITE</b>, and
     * is charged against no budget.
     *
     * <h2>Why WRITE and not READ</h2>
     * It answers a question only a writer can act on, and it leaks the project's schema verdict about a state
     * the caller composed — which a reader has no business learning in a form this precise. Gating it at READ
     * would also let a session that cannot commit spend a resolve per call, which is the expensive half of a
     * commit with none of the accounting.
     *
     * <h2>Why no quota reservation</h2>
     * The budgets meter <em>operations landed</em>: a reservation is held across the commit and confirmed only
     * if it sticks, so charging a dry run would bill a writer for work it explicitly did not do, and the same
     * change would then be billed twice when it was finally committed. What bounds this is the edge rate
     * limiter, which is the right instrument for "an expensive read a client may repeat" — the same answer
     * {@code checkout} gets. That is a deliberate choice and not an oversight: it is written here because the
     * cost is real (one resolve and one full validation per call) and an operator sizing a deployment needs to
     * know which dial governs it.
     */
    public ConformanceDryRun dryRunConformance(SessionId sid, String projectId, String branch,
                                               VersionId expectedBase, ChangePackage cp) {
        Session session = guard(sid, projectId, Action.WRITE);
        refuseWhileDraining();
        // The session's own username, never a caller-supplied one: the posture is chosen per writer, and a dry
        // run that let a client name someone else would report the posture of a writer it is not.
        return delegate.dryRunConformance(projectId, branch, expectedBase, cp, session.username());
    }

    /**
     * The project's metamodel as data (§14.1, ADR 0019 slice 6) — requires <b>READ</b>, like the {@code .ecore}
     * it is projected from. It describes the schema, not anyone's model, and a reader that may check out the
     * project may know what shape it is in.
     */
    public java.util.Optional<ConformanceSchema> conformanceSchemaOf(SessionId sid, String projectId) {
        guard(sid, projectId, Action.READ);
        return delegate.conformanceSchemaOf(projectId);
    }

    /** The project's metamodel content (Option B(i)), or empty; requires READ — the checkout-time fetch. */
    public java.util.Optional<byte[]> downloadMetamodel(SessionId sid, String projectId) {
        guard(sid, projectId, Action.READ);
        return delegate.downloadMetamodel(projectId);
    }

    /**
     * Puts a metamodel into the server-wide catalog (Option B(ii)). The catalog is not project-scoped — a metamodel is
     * a shared schema, not project data — so this requires only an authenticated session (any logged-in user may
     * publish a metamodel). Returns the content hash.
     */
    public String putCatalogMetamodel(SessionId sid, String nsUri, byte[] ecore) {
        Session session = sessions.resolve(sid); // must be authenticated
        // Append-only, for everyone. The blobs were always content-addressed and immutable; the nsURI -> hash
        // pointer was not, so any authenticated caller could repoint a namespace every project resolving it
        // depends on, and nothing recorded that this was allowed. Republishing identical bytes stays idempotent,
        // because the address is the same and the pointer does not move.
        //
        // A data-model answer to what presented as an authorization question, and the smaller change: a metamodel
        // that genuinely differs is a different metamodel and takes its own namespace, which is what EMF's own
        // conventions expect. The operator override exists so a correction is possible at all.
        //
        // Decided before delegating, not after. Publishing and then restoring on refusal would leave a window in
        // which the pointer was wrong, and a refusal that has already half-happened is not a refusal.
        String incoming = com.humanfactor.emf.repository.server.persistence.CatalogAddress.of(ecore);
        java.util.Optional<String> current = delegate.catalogMetamodelHash(nsUri);
        if (current.isPresent() && !current.get().equals(incoming)
                && !catalogOperators.contains(session.username())) {
            throw new AccessDeniedException("the catalog namespace " + nsUri + " already publishes a different "
                    + "metamodel, and a namespace pointer is append-only: publish under a new namespace, or ask "
                    + "an operator to repoint this one");
        }
        return delegate.putCatalogMetamodel(nsUri, ecore);
    }

    /**
     * The catalog metamodel for {@code nsUri} (Option B(ii)), or empty; requires only an authenticated session.
     *
     * <h2>The catalog's read posture, decided rather than inherited</h2>
     * These three reads — this, {@link #catalogMetamodelHash} and {@link #catalogNsUris} — are
     * <b>authentication-only and server-wide</b>: any user with a session can list every namespace the node holds
     * and download its bytes. No ACL, because there is no project to check one against.
     *
     * <p>That is a decision, and the reason is that a metamodel is a <em>schema</em> rather than data. It says
     * what shapes exist, not what anyone modelled; a client that cannot read it cannot interpret a project it has
     * legitimate access to, and the catalog exists precisely so a client need not ship one. The confidential
     * thing is the model, and the model is behind the project ACL.
     *
     * <p>Written down because it stops reading like an oversight only once it is. The <em>write</em> side is
     * where the sharp edge was, and it is closed differently: a namespace pointer is append-only for everyone
     * (see {@link #putCatalogMetamodel}), with the node's operators as the correction path. If a deployment ever
     * needs private schemas, this is the paragraph to argue with — not a silence to fill in.
     */
    public java.util.Optional<byte[]> catalogMetamodel(SessionId sid, String nsUri) {
        sessions.resolve(sid);
        return delegate.catalogMetamodel(nsUri);
    }

    /** The content hash recorded for {@code nsUri} in the catalog (Option B(ii)); requires an authenticated session. */
    public java.util.Optional<String> catalogMetamodelHash(SessionId sid, String nsUri) {
        sessions.resolve(sid);
        return delegate.catalogMetamodelHash(nsUri);
    }

    /** The namespace URIs in the server-wide catalog (Option B(ii)); requires an authenticated session. */
    public java.util.Set<String> catalogNsUris(SessionId sid) {
        sessions.resolve(sid);
        return delegate.catalogNsUris();
    }

    public CheckoutResult checkout(SessionId sid, String projectId) {
        guard(sid, projectId, Action.READ);
        return delegate.checkout(projectId);
    }

    public CheckoutResult checkout(SessionId sid, String projectId, String branch) {
        guard(sid, projectId, Action.READ);
        return delegate.checkout(projectId, branch);
    }

    /**
     * One partition of a branch head, gated on <b>READ — the same permission as checking the project out</b>.
     *
     * <p>The same gate and not a weaker one, for the reason that makes it obvious once stated: this returns a
     * <em>subset</em> of what {@link #checkout(SessionId, String, String)} returns. A caller who may read the
     * whole project may read part of it, and a caller who may not must not be handed a part — anything less than
     * READ here would be a hole in the gate above it, reachable by asking for every partition in turn.
     *
     * <p>Empty is a normal answer meaning "the scoped read could not be served" and carries no authorization
     * meaning; a caller without READ is refused by {@code guard} before this can return anything at all.
     */
    public java.util.Optional<com.humanfactor.emf.repository.api.PartitionCheckout> checkoutPartition(
            SessionId sid, String projectId, String branch,
            com.humanfactor.emf.repository.model.ModelElementId member) {
        guard(sid, projectId, Action.READ);
        return delegate.checkoutPartition(projectId, branch, member);
    }

    /**
     * One partition at a specific version, gated on READ — the same gate as {@link #checkoutPartition} and for
     * the same reason: a subset of what a checkout of that version returns.
     */
    public java.util.Optional<com.humanfactor.emf.repository.api.PartitionCheckout> checkoutPartitionAt(
            SessionId sid, String projectId, VersionId version,
            com.humanfactor.emf.repository.model.ModelElementId member) {
        guard(sid, projectId, Action.READ);
        return delegate.checkoutPartitionAt(projectId, version, member);
    }

    /**
     * A version's state digest, gated on READ — the same permission as checking that version out.
     *
     * <p>The same gate rather than a weaker one, because a digest is a (very lossy) function of state: anyone who
     * can obtain the digest of an arbitrary version can confirm guesses about the model it holds. Gating it below
     * READ would be a small oracle attached to a large secret.
     */
    public String stateDigest(SessionId sid, String projectId, VersionId version) {
        guard(sid, projectId, Action.READ);
        return delegate.stateDigest(projectId, version);
    }

    /**
     * A version's history chain, gated on READ — the same gate as the digest, and for a sharper reason.
     *
     * <p>A chain is a hash over the operations a project's history contains. Anyone who can obtain chains for
     * arbitrary versions can confirm guesses about what was committed, which is the same oracle concern the
     * digest has, so it takes the same permission as reading the project at all.
     */
    public String historyChain(SessionId sid, String projectId, VersionId version) {
        guard(sid, projectId, Action.READ);
        return delegate.historyChain(projectId, version);
    }

    /** Whether a digest is stored for a version, gated on READ — it is a digest, so the digest's gate applies. */
    public String storedDigest(SessionId sid, String projectId, VersionId version) {
        guard(sid, projectId, Action.READ);
        return delegate.storedDigest(projectId, version);
    }

    /**
     * A version's canonical form, gated on READ — the same permission as checking that version out, and for a
     * blunter reason than the digest's.
     *
     * <p>The digest is a lossy function of state and is gated on READ so it cannot become an oracle. The canonical
     * form is not lossy at all: it <b>is</b> the model, as text. Anything weaker than the checkout gate here would
     * hand out the whole project to a caller who is not allowed to check it out — a diagnostic endpoint quietly
     * becoming the widest read path in the system.
     */
    public String canonicalForm(SessionId sid, String projectId, VersionId version) {
        guard(sid, projectId, Action.READ);
        return delegate.canonicalForm(projectId, version);
    }

    /** Element-level differences between two versions, gated on READ — it reveals content from both. */
    public java.util.List<String> differences(SessionId sid, String projectId,
                                              VersionId expected, VersionId actual, int limit) {
        guard(sid, projectId, Action.READ);
        return delegate.differences(projectId, expected, actual, limit);
    }

    public CheckoutResult checkoutVersion(SessionId sid, String projectId, VersionId version) {
        guard(sid, projectId, Action.READ);
        return delegate.checkoutVersion(projectId, version);
    }

    public Project resolve(SessionId sid, String projectId, VersionId version) {
        guard(sid, projectId, Action.READ);
        return delegate.resolve(projectId, version);
    }

    public List<AbstractOperation> getChanges(SessionId sid, String projectId, VersionId from, VersionId to) {
        guard(sid, projectId, Action.READ);
        return delegate.getChanges(projectId, from, to);
    }

    public List<Version> getHistory(SessionId sid, String projectId, String branch) {
        guard(sid, projectId, Action.READ);
        return delegate.getHistory(projectId, branch);
    }

    /** A page of a branch's history — the newest {@code limit} versions, oldest first. */
    public List<Version> getHistory(SessionId sid, String projectId, String branch, int limit) {
        guard(sid, projectId, Action.READ);
        return delegate.getHistory(projectId, branch, limit);
    }

    /**
     * Element-scoped history: the versions whose operations involve one of {@code elements}.
     *
     * <p>One {@code READ} on the project, like {@link #getHistory}, because that is the resource being read.
     * Element-level authorization is not a thing this server has — a reader who can read the project can read
     * every change in it — so narrowing the question does not narrow the check, and pretending otherwise here
     * would be a guard that looks like one and is not.
     */
    public List<Version> getHistoryTouching(
            SessionId sid, String projectId, String branch,
            java.util.Set<com.humanfactor.emf.repository.model.ModelElementId> elements, int limit) {
        guard(sid, projectId, Action.READ);
        return delegate.getHistoryTouching(projectId, branch, elements, limit);
    }

    /** One version's log message, links and operations, without the project it stored. */
    public Version getVersionMetadata(SessionId sid, String projectId, VersionId versionId) {
        guard(sid, projectId, Action.READ);
        return delegate.getVersionMetadata(projectId, versionId);
    }

    public List<Branch> getBranches(SessionId sid, String projectId) {
        guard(sid, projectId, Action.READ);
        return delegate.getBranches(projectId);
    }

    /**
     * The single-call update (spec §7.2), behind one {@code READ} check.
     *
     * <p>One guard rather than two, which is the point of it being one call: the two-call form checked {@code READ}
     * for {@code headOf} and again for {@code getChanges}, and a caller whose grant was revoked between them saw
     * half an update. This cannot.
     */
    public UpdateSpan update(SessionId sid, String projectId, String branch, VersionId base) {
        guard(sid, projectId, Action.READ);
        return delegate.update(projectId, branch, base);
    }

    public VersionId headOf(SessionId sid, String projectId, String branch) {
        guard(sid, projectId, Action.READ);
        return delegate.headOf(projectId, branch);
    }

    /** Tags a version (spec §6.3). A write to project metadata, so it needs {@code WRITE}. */
    public void tag(SessionId sid, String projectId, VersionId version, String name) {
        guard(sid, projectId, Action.WRITE);
        delegate.tag(projectId, version, name);
    }

    /** Removes a named tag; returns {@code true} if it existed. A metadata write, so it needs {@code WRITE}. */
    public boolean removeTag(SessionId sid, String projectId, String name) {
        guard(sid, projectId, Action.WRITE);
        return delegate.removeTag(projectId, name);
    }

    /** The project's {@code name → version} tags. A read, like history. */
    public java.util.Map<String, VersionId> tags(SessionId sid, String projectId) {
        guard(sid, projectId, Action.READ);
        return delegate.tags(projectId);
    }

    /**
     * Who committed each version ({@code version id → authenticated username}); requires READ. Versions committed
     * before the record existed, or through no authenticated session, are absent and read as unknown.
     */
    public java.util.Map<String, String> versionCommitters(SessionId sid, String projectId) {
        guard(sid, projectId, Action.READ);
        return delegate.versionCommitters(projectId);
    }

    /**
     * Records the committer of a version that has landed. Best effort by design: the commit is durable already, so
     * a store failure here leaves the version unattributed (unknown) rather than reporting a committed version as
     * failed, which would invite a retry of work that is already in.
     */
    private void recordCommitter(String projectId, Version v, String username) {
        try {
            delegate.recordCommitter(projectId, v.id(), username);
        } catch (RuntimeException unrecorded) {
            LOG.warn("committer not recorded project={} version={} user={}: {}",
                    projectId, v.id().value(), username, unrecorded.toString());
        }
    }

    /** The metamodel each version was stored under ({@code version id → metamodel id}); requires READ. */
    public java.util.Map<String, String> versionMetamodels(SessionId sid, String projectId) {
        guard(sid, projectId, Action.READ);
        return delegate.versionMetamodels(projectId);
    }

    public Version commit(SessionId sid, String projectId, String branch, VersionId expectedBase,
                          ChangePackage cp, LogMessage log) {
        return commit(sid, projectId, branch, expectedBase, cp, log, null);
    }

    /**
     * Optimistic commit carrying an idempotency token (spec §14.3): a retry that presents the
     * same {@link CommitToken} returns the already-committed version instead of appending a
     * duplicate, giving exactly-once semantics under network loss. A {@code null} token behaves
     * like the plain optimistic commit.
     */
    public Version commit(SessionId sid, String projectId, String branch, VersionId expectedBase,
                          ChangePackage cp, LogMessage log, CommitToken token) {
        return commit(sid, projectId, branch, expectedBase, cp, log, token, null);
    }

    /**
     * Optimistic commit that may carry a second parent — see
     * {@link RepositoryService#commit(String, String, VersionId, ChangePackage, LogMessage, String, CommitToken, VersionId)}.
     * A merge commit is authorized and charged exactly like any other commit: it is a WRITE on the target branch, and
     * its operations count against every budget, because the work it lands is real work regardless of where the
     * operations were first recorded.
     */
    public Version commit(SessionId sid, String projectId, String branch, VersionId expectedBase,
                          ChangePackage cp, LogMessage log, CommitToken token, VersionId mergedFrom) {
        return commit(sid, projectId, branch, expectedBase, cp, log, token, mergedFrom, null);
    }

    /**
     * The same commit, carrying the <b>metamodel id the committing client declares</b> — the vintage half of
     * §14.1's trust boundary, refused by {@link RepositoryService} when it is not the project's.
     *
     * <p>Authorization and the quotas are unchanged and still happen first, which is the order that matters: a
     * client that may not write here learns that, not which metamodel the project is under. And because the
     * refusal is thrown by the delegate inside the reserved block, every held reservation is cancelled — a
     * commit refused for skew is charged against no budget, exactly like one refused for a stale base.
     *
     * @param declaredMetamodelId the client's declared metamodel id, or null to declare nothing
     */
    public Version commit(SessionId sid, String projectId, String branch, VersionId expectedBase,
                          ChangePackage cp, LogMessage log, CommitToken token, VersionId mergedFrom,
                          String declaredMetamodelId) {
        Session session = guard(sid, projectId, Action.WRITE);
        if (Settings.touchesAny(cp.operations())) {
            // The project's settings decide how every merge of it resolves, so changing them is ADMIN's alone
            // (docs/design/reserved-settings-model.md, "Who may change them"). The whole commit is refused, as
            // ADR 0002's Phase B specifies for a model-scoped refusal, so the atomic commit and its idempotency
            // token keep their meaning. Asked of the operations alone -- no state is resolved -- so a commit that
            // does not touch the settings pays one walk of its own operations for it. This is ADR 0002's Phase A
            // resolver specialised to one subtree; when 0002 lands it becomes one instance of it.
            authorization.authorize(session, projectId, Action.ADMINISTER);
        }
        refuseWhileDraining();
        String user = session.username();
        int operations = cp.size();
        // Reserve against every configured budget — the subject scopes (identity, tenant, project,
        // branch, role), the repository-wide time window, and one reservation per operation type the
        // commit carries — before applying it, and confirm only if it actually lands. If any
        // reservation is refused, or the commit is rejected (e.g. a stale base), every held
        // reservation is released, so nothing is charged unless the commit sticks.
        List<CommitQuota.Reservation> reservations = new ArrayList<>();
        try {
            reservations.add(identityQuota.reserve(user, operations));
            reservations.add(tenantQuota.reserve(tenantResolver.tenantOf(user), operations));
            reservations.add(projectQuota.reserve(projectId, operations));
            reservations.add(branchQuota.reserve(branchSubject(projectId, branch), operations));
            reservations.add(roleQuota.reserve(roleResolver.roleOf(user, projectId), operations));
            reservations.add(windowQuota.reserve(WINDOW_SUBJECT, operations));
            for (Map.Entry<String, Integer> type : operationTypeCounts(cp).entrySet()) {
                reservations.add(operationTypeQuota.reserve(type.getKey(), type.getValue()));
            }
            if (metamodelTypeQuotaEnabled) {
                Project base = resolveBaseForTypes(projectId, expectedBase);
                for (Map.Entry<String, Integer> type : metamodelTypeCounts(cp, base).entrySet()) {
                    reservations.add(metamodelTypeQuota.reserve(type.getKey(), type.getValue()));
                }
            }
        } catch (RuntimeException overBudget) {
            reservations.forEach(CommitQuota.Reservation::cancel);
            throw overBudget;
        }
        try {
            Version v = delegate.commit(projectId, branch, expectedBase, cp, log, user, token, mergedFrom,
                    declaredMetamodelId);
            reservations.forEach(CommitQuota.Reservation::confirm);
            // The authenticated principal, recorded beside the version. log.author() is the client's to write
            // and stays as it was sent; this is the server's statement of who it let commit. First record wins,
            // so an idempotent retry that returned the already-committed version re-attributes nothing. A
            // failure here does not undo a commit that has landed: the version simply reads as unknown.
            recordCommitter(projectId, v, user);
            return v;
        } catch (RuntimeException e) {
            reservations.forEach(CommitQuota.Reservation::cancel);
            throw e;
        }
    }

    public Branch createBranch(SessionId sid, String projectId, VersionId from, String name) {
        guard(sid, projectId, Action.WRITE);
        return delegate.createBranch(projectId, from, name);
    }

    public LockToken acquireLock(SessionId sid, String projectId) {
        Session session = guard(sid, projectId, Action.WRITE);
        return delegate.acquireLock(projectId, session.username());
    }

    /** Extends a lease this session still holds (spec §7.3). Gated as a WRITE, like acquiring it. */
    public LockToken renewLock(SessionId sid, String projectId, LockToken held) {
        guard(sid, projectId, Action.WRITE);
        return delegate.renewLock(projectId, held);
    }

    public void releaseLock(SessionId sid, String projectId, LockToken token) {
        guard(sid, projectId, Action.WRITE);
        delegate.releaseLock(projectId, token);
    }

    /** Assigns a role to a user — requires ADMIN on the project (spec §13.2). */
    public void grantAccess(SessionId sid, String projectId, String targetUser, Role role) {
        guard(sid, projectId, Action.ADMINISTER);
        authorization.grant(projectId, targetUser, role);
    }

    /** Every role grant on a project (M8 extension) — requires ADMINISTER. */
    public Map<String, Role> listGrants(SessionId sid, String projectId) {
        guard(sid, projectId, Action.ADMINISTER);
        return authorization.grantsFor(projectId);
    }

    /**
     * Grants or changes a user's role on a project (M8 extension) — requires ADMINISTER. Enforces the
     * last-admin invariant: demoting the project's sole ADMIN is rejected.
     */
    public void grantRole(SessionId sid, String projectId, String targetUser, Role role) {
        guard(sid, projectId, Action.ADMINISTER);
        if (role != Role.ADMIN && isSoleAdmin(projectId, targetUser)) {
            throw new LastAdminException("cannot demote the last ADMIN of project '" + projectId + "'");
        }
        authorization.grant(projectId, targetUser, role);
    }

    /**
     * Revokes a user's grant on a project (M8 extension) — requires ADMINISTER. Enforces the last-admin
     * invariant: revoking the project's sole ADMIN is rejected.
     */
    public void revokeRole(SessionId sid, String projectId, String targetUser) {
        guard(sid, projectId, Action.ADMINISTER);
        if (isSoleAdmin(projectId, targetUser)) {
            throw new LastAdminException("cannot revoke the last ADMIN of project '" + projectId + "'");
        }
        authorization.revoke(projectId, targetUser);
        severChannels(projectId, targetUser);
    }

    /**
     * Severs every live channel a user holds on this project. Listeners are independent and a failing one must not stop
     * the others: a half-applied revocation is the failure this exists to prevent.
     */
    private void severChannels(String projectId, String username) {
        for (java.util.function.BiConsumer<String, String> listener : revocationListeners) {
            try {
                listener.accept(projectId, username);
            } catch (RuntimeException failed) {
                // best-effort per channel; the grant is already gone, so the next handshake denies regardless
            }
        }
    }

    /**
     * Registers a listener notified with {@code (projectId, username)} immediately after a role is revoked
     * (design notes {@code presence-websocket-channel.md} and {@code realtime-pubsub-notifications.md}).
     *
     * <p><b>Listeners accumulate; they do not replace one another.</b> That is load-bearing rather than incidental:
     * a user can hold more than one live channel on a project — a presence socket <em>and</em> a version-event SSE
     * stream — and each is registered by the component that owns it. A setter would mean whichever subsystem was
     * wired last silently disarmed the other, which is exactly the shape of bug that leaves a revoked reader still
     * connected. The production wiring registers {@code presenceHub::disconnect}; {@code RepositoryHttpServer}
     * registers its own SSE drop when it is constructed.
     *
     * <p>Each listener severs its channel so the client learns it was revoked; the client then reconnects,
     * re-handshakes, and is denied — which is what makes the revocation stick rather than merely blocking future
     * grants. A listener that throws is isolated, since a half-applied revocation is worse than a slow one.
     */
    public SecuredRepositoryService withRevocationListener(java.util.function.BiConsumer<String, String> listener) {
        this.revocationListeners.add(java.util.Objects.requireNonNull(listener, "listener"));
        return this;
    }

    private boolean isSoleAdmin(String projectId, String username) {
        Map<String, Role> grants = authorization.grantsFor(projectId);
        if (grants.get(username) != Role.ADMIN) {
            return false;
        }
        return grants.values().stream().filter(role -> role == Role.ADMIN).count() == 1;
    }

    /**
     * Lists the projects the authenticated caller may READ (M4 extension). Every project id is filtered through
     * the ACL, so the result never reveals a project the caller cannot see.
     */
    public List<String> listProjects(SessionId sid) {
        Session session = sessions.resolve(sid);
        List<String> visible = new ArrayList<>();
        for (String projectId : delegate.projects()) {
            if (canRead(session, projectId)) {
                visible.add(projectId);
            }
        }
        return visible;
    }

    /**
     * Deletes a project on the server (M4 extension): requires ADMINISTER (the project owner, not a
     * server-operator) and a typed confirmation equal to the project id, mirroring {@code deleteTenant}. Drops
     * the version log, branches, tags, and — with them — the project's blob reachability.
     *
     * <p>The grants stay until the id is used again. Without them, everyone who had the project open would be told that
     * they may not read it, not that it is gone. {@link #share} and {@link #importHistory} drop them before a new
     * project of that id exists.
     */
    public void deleteProject(SessionId sid, String projectId, String confirmation) {
        guard(sid, projectId, Action.ADMINISTER);
        if (!projectId.equals(confirmation)) {
            throw new IllegalArgumentException("delete confirmation must equal the project id");
        }
        delegate.deleteProject(projectId);
    }

    /** Exports a project's full history (spec §13.4). ADMINISTER-gated — it extracts the whole version graph. */
    public byte[] exportHistory(SessionId sid, String projectId) {
        guard(sid, projectId, Action.ADMINISTER);
        return delegate.exportHistory(projectId);
    }

    /**
     * Imports a history bundle as a new project. The caller is authenticated and becomes the new project's owner
     * (there is no prior ACL to authorize against — the {@code share} precedent), then the history is re-materialized.
     */
    public void importHistory(SessionId sid, String projectId, byte[] bundle) {
        Session session = sessions.resolve(sid); // must be authenticated
        // The same gate share carries, and this call needed it more: a share lands one root version, an import
        // re-materialises an entire version graph. It was missing on every port — the JSON route table names
        // share/commit/commit-stream and the guarded service named share/commit — which is the third time PROD-04's
        // rule has turned out to be as complete as a list somebody wrote out by hand.
        refuseWhileDraining();

        // ...and the budgets, for the same reason. An import lands real work, and until now it landed all of it
        // free: a caller at their commit ceiling could export a project and re-import it as many times as they
        // liked. Reserved before applying and confirmed only if it lands, exactly as commit does, so a rejected
        // import is charged nothing.
        //
        // FOUR of the eight, and which four is a decision rather than an oversight. Identity, tenant, project
        // and the repository-wide window are all well defined for a project that does not exist yet. The other
        // four are not: `branch` is keyed per branch and an import creates several at once; `role` is keyed on
        // the caller's role in a project they do not yet have one in (they become owner on the line below); and
        // the operation-type and metamodel-type quotas classify against a base version there is no base for.
        // Charging a made-up subject would be worse than not charging, because it would look enforced.
        int operations = importedOperationCount(projectId, bundle);
        String user = session.username();
        List<CommitQuota.Reservation> reservations = new ArrayList<>();
        try {
            reservations.add(identityQuota.reserve(user, operations));
            reservations.add(tenantQuota.reserve(tenantResolver.tenantOf(user), operations));
            reservations.add(projectQuota.reserve(projectId, operations));
            reservations.add(windowQuota.reserve(WINDOW_SUBJECT, operations));
        } catch (RuntimeException overBudget) {
            reservations.forEach(CommitQuota.Reservation::cancel);
            throw overBudget;
        }
        try {
            delegate.creating(projectId, () -> forgetMembers(projectId, user), () -> {
                delegate.importHistory(projectId, bundle);
                authorization.grantOwner(projectId, user);
                return null;
            });
            reservations.forEach(CommitQuota.Reservation::confirm);
        } catch (RuntimeException e) {
            reservations.forEach(CommitQuota.Reservation::cancel);
            throw e;
        }
    }

    /**
     * How many operations a bundle would land, decoded without applying anything.
     *
     * <p>A second decode of the same bytes, which the delegate then repeats. Deliberate: the alternative is to
     * apply first and charge afterwards, and a budget that is checked after the work has landed is not a budget.
     * A malformed bundle fails here, before any reservation is taken, which is also where a caller would rather
     * hear about it.
     */
    private int importedOperationCount(String projectId, byte[] bundle) {
        int operations = 0;
        for (Version v : new com.humanfactor.emf.repository.server.codec.ProjectHistoryBundle()
                .decode(projectId, bundle).versions()) {
            if (v.changePackage() != null) {
                operations += v.changePackage().size();
            }
        }
        return operations;
    }

    private boolean canRead(Session session, String projectId) {
        try {
            authorization.authorize(session, projectId, Action.READ);
            return true;
        } catch (AccessDeniedException denied) {
            return false;
        }
    }

    /**
     * Refuses a new version while the node is draining (PROD-04), throwing {@link NodeDrainingException} — mapped
     * to HTTP 503 by the JSON ports and carried as a Hessian fault by the RPC one. Reads and in-flight work are
     * untouched; only {@code share} and {@code commit} are gated.
     *
     * <p>It lives here rather than in a transport because that is where it was, and one port therefore did not
     * have it. {@code RepositoryHttpServer} gates by matching the route (POST .../share, .../commit,
     * .../commit-stream), so the check was only ever as complete as that route table — the Hessian port appends
     * versions without touching it, and a draining node went on accepting commits there. A rule with no need of
     * request context does not belong above the service that enforces every other rule about a commit.
     *
     * <p>The JSON port keeps its route gate. That is not duplication left by accident: refusing before the body
     * is read is worth having when the body is a large change package, and this is the backstop that holds for
     * every transport, including ones not written yet.
     */
    private void refuseWhileDraining() {
        if (nodeHealth != null && nodeHealth.draining()) {
            throw new NodeDrainingException();
        }
    }

    private Session guard(SessionId sid, String projectId, Action action) {
        Session session = sessions.resolve(sid);
        authorization.authorize(session, projectId, action);
        requireResidency(projectId);
        requireTenantWritable(projectId, action);
        return session;
    }

    /**
     * Refuses a write to a project whose tenant is suspended or deleted (PROD-10), with
     * {@link com.humanfactor.emf.repository.admin.tenant.TenantNotWritableException}. A no-op unless
     * {@link #withTenantLifecycle} was called, and a no-op for a tenant the lifecycle has never seen, so an
     * unconfigured server behaves exactly as before.
     *
     * <p><b>Reads are deliberately still served.</b> Suspend is described as "block writes, keep data" — a
     * billing or compliance hold, not a blackout — so a suspended tenant can still be read while its writes
     * are refused. A <em>deleted</em> tenant needs no read gate here: its history is ciphertext under a key
     * that no longer exists, so a read fails on its own, at the layer that actually enforces the erasure.
     */
    private void requireTenantWritable(String projectId, Action action) {
        if (tenants != null && action != Action.READ) {
            String tenant = tenantOfProject.apply(projectId);
            if (tenants.status(tenant) != null) {
                tenants.requireWritable(tenant);
            }
        }
    }

    /**
     * Refuses to serve a tenant pinned to another region (PROD-16 data residency). A no-op unless
     * {@link #withResidency} was called, and a no-op for unpinned tenants, so an unconfigured server behaves
     * exactly as before.
     *
     * <p><b>Why here.</b> Every project-scoped method on this class funnels through {@link #guard}: 25 call
     * sites, one gate. Putting the check on each verb instead would be a list that has to agree with the verb
     * set, and this repository's ledger records what happens to those — the residency check itself was
     * documented as running for months while no call site existed at all.
     *
     * <p><b>Why after authorization.</b> A caller who cannot read the project gets the same
     * {@code AccessDeniedException} as before, and learns nothing about where the tenant is pinned; only a
     * caller who would otherwise have been served is told the node is in the wrong jurisdiction. Residency is
     * a property of the node and the data, not of the caller, so it cannot substitute for access control and
     * is not asked to.
     */
    private void requireResidency(String projectId) {
        if (residency != null) {
            residency.requireServable(tenantOfProject.apply(projectId));
        }
    }
}
