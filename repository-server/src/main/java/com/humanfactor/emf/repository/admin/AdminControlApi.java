package com.humanfactor.emf.repository.admin;

import com.humanfactor.emf.repository.admin.tenant.TenantLifecycle;
import com.humanfactor.emf.repository.api.admin.MigrationInfo;
import com.humanfactor.emf.repository.api.admin.ProjectMaintenance;
import com.humanfactor.emf.repository.api.admin.UpgradePreview;
import com.humanfactor.emf.repository.api.admin.TenantStatus;
import com.humanfactor.emf.repository.api.admin.Job;
import com.humanfactor.emf.repository.admin.job.CampaignRunner;
import com.humanfactor.emf.repository.admin.job.JobStore;
import com.humanfactor.emf.repository.governance.LegalHoldRegistry;
import com.humanfactor.emf.repository.governance.WormAuditLog;
import com.humanfactor.emf.repository.admin.event.AdminEvent;
import com.humanfactor.emf.repository.admin.event.AdminEventBus;
import com.humanfactor.emf.repository.admin.health.NodeHealth;
import com.humanfactor.emf.repository.api.admin.AuditEvent;
import com.humanfactor.emf.repository.admin.audit.AuditLog;
import com.humanfactor.emf.repository.config.MutableConfig;
import com.humanfactor.emf.repository.api.admin.UserAccount;
import com.humanfactor.emf.repository.security.AccessDeniedException;
import com.humanfactor.emf.repository.security.AclStore;
import com.humanfactor.emf.repository.security.Role;
import com.humanfactor.emf.repository.security.server.LocalUserAdmin;
import com.humanfactor.emf.repository.security.Session;
import com.humanfactor.emf.repository.security.SessionId;
import com.humanfactor.emf.repository.security.SessionManager;
import com.humanfactor.emf.repository.server.quota.CommitQuota;
import com.humanfactor.emf.repository.server.persistence.PersistenceProvider;
import com.humanfactor.emf.repository.api.quota.QuotaUsage;
import com.humanfactor.emf.repository.server.persistence.StoreBackup;
import com.humanfactor.emf.repository.api.backup.IntegrityReport;
import com.humanfactor.emf.repository.api.backup.RestoreReport;
import com.humanfactor.emf.repository.integrity.IntegrityViolation;
import com.humanfactor.emf.repository.api.admin.AdminNotConfiguredException;
import com.humanfactor.emf.repository.api.admin.NodeReadiness;
import com.humanfactor.emf.repository.api.admin.AclGrant;
import com.humanfactor.emf.repository.api.admin.ProjectListing;
import com.humanfactor.emf.repository.api.admin.ProjectListingPage;
import com.humanfactor.emf.repository.api.admin.SnapshotInterval;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import com.humanfactor.emf.repository.version.VersionId;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * The operator control surface (production-readiness PROD-18): the read + privileged-command API that ties
 * together the fleet controls built across the backlog — node drain (PROD-04), campaign jobs (PROD-11), and
 * tenant lifecycle / legal hold (PROD-10, PROD-16) — behind a single <b>operator auth tier</b> and a complete
 * admin-action audit trail. Every call resolves the session, checks it holds the server-operator role
 * (distinct from project ACLs), and records the action.
 *
 * <p>The dependencies are optional (a deployment may not wire all of them); a command against an unwired
 * subsystem is refused. This is the API the {@link AdminCli} and any thin control UI drive.
 */
public final class AdminControlApi {

    private final SessionManager sessions;
    private final Set<String> operators;
    private final AuditLog audit;
    private final LongSupplier clock;

    private NodeHealth health;          // node drain / readiness
    private Runnable tlsReload;         // PROD-12 certificate rotation; null ⇒ the node cannot rotate
    private JobStore jobs;              // campaign jobs
    private TenantLifecycle tenants;    // tenant lifecycle + legal hold
    private com.humanfactor.emf.repository.server.snapshot.ConfigurableSnapshotPolicy snapshots; // per-project snapshot interval
    private StoreBackup backup;         // point-in-time archive / restore (PROD-05)
    private PersistenceProvider store;  // the durable store backup/restore operate on
    private AdminEventBus events;       // null ⇒ no real-time push
    private final Map<String, CommitQuota> quotas = new ConcurrentHashMap<>(); // named commit quotas (reconcile)
    private AclStore acl;               // per-project role grants (ACL administration)
    private MutableConfig runtimeConfig; // runtime-mutable config keys (retune without a restart)
    private LocalUserAdmin localUsers;  // local-provider user lifecycle (null unless vellum.auth.provider=local)
    private CampaignRunner campaignRunner;  // null ⇒ jobs can be listed and cancelled but not started
    private WormAuditLog worm;          // null ⇒ audit integrity is unverifiable
    private LegalHoldRegistry legalHolds; // holds without the full tenant lifecycle
    private com.humanfactor.emf.repository.server.RepositoryService repository; // null ⇒ no model inspection
    private com.humanfactor.emf.repository.server.SoftConflictService softConflicts; // null ⇒ §8.5 unreachable
    private com.humanfactor.emf.repository.migration.MigrationService migration; // null ⇒ no metamodel migration
    private com.humanfactor.emf.repository.admin.health.MaintenanceMode maintenance; // the one migration checks
    private com.humanfactor.emf.repository.migration.UpgradeRunner upgrades; // null ⇒ only `migrate`, branch by branch
    private final Map<String, com.humanfactor.emf.repository.migration.MigrationStrategy> migrations =
            new ConcurrentHashMap<>(); // the migrations this node can run, by name

    /** The campaign types this node can run: the work-list to cover, and the step to apply to each item. */
    private final Map<String, Campaign> campaigns = new ConcurrentHashMap<>();

    /**
     * One runnable campaign type — what the work-list is, and what to do with each item. The work-list is
     * computed at start rather than stored, so a campaign over "every project" covers the projects that exist
     * when the operator starts it.
     */
    public record Campaign(java.util.function.Supplier<List<String>> workList, CampaignRunner.Step step) {
    }

    /** The confirmation an operator must supply to restore over the durable store. */
    static final String RESTORE_CONFIRMATION = "restore";

    public AdminControlApi(SessionManager sessions, Set<String> operators, AuditLog audit) {
        this(sessions, operators, audit, System::currentTimeMillis);
    }

    public AdminControlApi(SessionManager sessions, Set<String> operators, AuditLog audit, LongSupplier clock) {
        this.sessions = sessions;
        this.operators = ConcurrentHashMap.newKeySet();
        this.operators.addAll(operators);
        this.audit = audit;
        this.clock = clock;
    }

    /**
     * Wires the node's certificate rotation (PROD-12). Absent it, {@link #reloadTls} refuses rather than
     * silently doing nothing — an operator who is told a rotation succeeded and whose certificate did not change
     * is worse off than one who is told the node cannot do it.
     */
    public AdminControlApi withTlsReload(Runnable tlsReload) {
        this.tlsReload = tlsReload;
        return this;
    }

    public AdminControlApi withHealth(NodeHealth health) {
        this.health = health;
        return this;
    }

    public AdminControlApi withJobs(JobStore jobs) {
        this.jobs = jobs;
        return this;
    }

    /**
     * Attaches the runner that <b>executes</b> campaigns, plus the campaign types this node can run and the
     * work-list each covers.
     *
     * <p>Without this the API is a job <em>viewer</em>: {@link #listJobs} and {@link #cancelJob} read and
     * interrupt jobs that nothing creates and nothing runs. PROD-11's acceptance is campaign orchestration, and
     * the runner that provides it — lease, checkpoint, retry, cancel, audit — had no caller in the tree. This is
     * the wire that lets {@link #startCampaign} put work through it.
     */
    public AdminControlApi withCampaigns(CampaignRunner runner, Map<String, Campaign> campaigns) {
        this.campaignRunner = runner;
        this.campaigns.clear();
        this.campaigns.putAll(campaigns);
        return this;
    }

    /**
     * Attaches the tamper-evident WORM chain the audit trail is additionally sealed into, so an operator can
     * ask {@link #verifyAuditIntegrity} whether the record has been altered. Optional: absent it, the audit
     * trail is the durable log alone and integrity is unverifiable — which is what "WORM audit log" meant in
     * practice while nothing wired one.
     */
    /**
     * Attaches the repository, enabling the model-inspection commands an operator needs when a digest is disputed
     * ({@link #stateDigest}, {@link #canonicalForm}, {@link #stateDifferences}).
     *
     * <p>Optional like every other collaborator here, so a node that does not serve projects refuses these
     * commands by name rather than shipping a CLI verb that does nothing. Absent it, the operator is told this
     * node cannot inspect model state — which is a different fact from "the versions are identical", and the
     * distinction is the whole reason the diagnostic exists.
     */
    public AdminControlApi withRepository(com.humanfactor.emf.repository.server.RepositoryService repository) {
        this.repository = repository;
        return this;
    }

    /**
     * The model-integrity (soft-conflict) checker, so an operator can check one project on demand (spec §8.5).
     *
     * <p>Wired independently of the scheduled sweep: the sweep answers "is anything wrong across the store,
     * periodically", and this answers "is this project wrong, now" — which is the question during an incident,
     * when waiting for the next pass is not an option. A node with the sweep switched off still has this.
     */
    public AdminControlApi withSoftConflicts(
            com.humanfactor.emf.repository.server.SoftConflictService softConflicts) {
        this.softConflicts = softConflicts;
        return this;
    }

    public AdminControlApi withWormAuditLog(WormAuditLog worm) {
        this.worm = worm;
        return this;
    }

    /**
     * Attaches the legal-hold registry directly, for a node that enforces holds without the full tenant
     * lifecycle (which needs a keyring and an escrow vault). {@link #placeLegalHold} prefers
     * {@link #withTenants} when both are wired, so a deployment with tenant lifecycle behaves exactly as before.
     */
    public AdminControlApi withLegalHolds(LegalHoldRegistry holds) {
        this.legalHolds = holds;
        return this;
    }

    public AdminControlApi withTenants(TenantLifecycle tenants) {
        this.tenants = tenants;
        return this;
    }

    /**
     * Attaches an {@link AdminEventBus} (real-time push): each command publishes an {@link AdminEvent} hint so
     * subscribed consoles refresh live. Wire the same bus into {@code AdminHttpServer.withEvents} for the SSE
     * stream. Optional — absent it, the API behaves identically, just without push.
     */
    public AdminControlApi withEventBus(AdminEventBus events) {
        this.events = events;
        return this;
    }

    /**
     * Manages per-project snapshot-interval overrides (the space/time knob behind {@code resolve}). Supply the
     * same {@link com.humanfactor.emf.repository.server.snapshot.ConfigurableSnapshotPolicy} the versioning engine
     * consults, so a change here takes effect on future commits.
     */
    public AdminControlApi withSnapshotPolicy(
            com.humanfactor.emf.repository.server.snapshot.ConfigurableSnapshotPolicy snapshots) {
        this.snapshots = snapshots;
        return this;
    }

    /**
     * Wires the disaster-recovery path (PROD-05): a {@link StoreBackup} tool and the durable {@code store} it
     * archives / restores. Pass the store's own codec-bound {@code StoreBackup} and the same
     * {@link PersistenceProvider} the repository service uses. Optional — absent it, the backup commands are refused.
     */
    public AdminControlApi withBackup(StoreBackup backup, PersistenceProvider store) {
        this.backup = backup;
        this.store = store;
        return this;
    }

    /**
     * Wires the durable store the {@linkplain #listProjects project listing} reads, for a node that lists projects
     * without offering backups. {@link #withBackup} wires the same store, so a node that has one needs nothing more.
     * Optional — absent both, the listing is refused.
     */
    public AdminControlApi withStore(PersistenceProvider store) {
        this.store = store;
        return this;
    }

    /**
     * Registers the named commit quotas an operator may inspect and {@linkplain #reconcileQuota reconcile}
     * (crash-recovery for leaked reservations, spec §13.2). The key is the operator-facing name — {@code
     * "identity"}, {@code "tenant"}, {@code "project"}, {@code "branch"}, {@code "role"}, {@code
     * "operation-type"}, {@code "metamodel-type"}, {@code "window"} — the value the {@link CommitQuota} the
     * secured commit path reserves against. Merged into any already registered. Optional — absent it, the quota
     * commands are refused.
     */
    public AdminControlApi withQuotas(Map<String, ? extends CommitQuota> quotas) {
        this.quotas.putAll(quotas);
        return this;
    }

    /**
     * Wires per-project ACL administration (spec §10, §13.2): grant / revoke / read the role a user holds on a
     * project, fleet-wide. Pass the same {@link AclStore} the authorization strategy reads
     * ({@code new AclAuthorizationStrategy(store)}), so a grant here is enforced on the very next commit — a
     * {@link com.humanfactor.emf.repository.security.server.JdbcAclStore} makes it authoritative across every node.
     * Optional — absent it, the ACL commands are refused.
     */
    public AdminControlApi withAcl(AclStore acl) {
        this.acl = acl;
        return this;
    }

    /**
     * Wires the runtime-mutable configuration (the {@code vellum.*} keys marked
     * {@link com.humanfactor.emf.repository.config.ConfigKey#mutable() mutable}), so an operator can retune the
     * incident-response knobs — the rate limiter, the admission cap — live through {@link #setConfig}. Absent
     * it, the config commands are refused. The owning subsystems register as listeners on this same instance,
     * so a set here reconfigures them at once.
     */
    public AdminControlApi withMutableConfig(MutableConfig runtimeConfig) {
        this.runtimeConfig = runtimeConfig;
        return this;
    }

    /** Authorizes {@code sid} as a server operator or throws — for gating the SSE stream, which runs no command. */
    public void authorizeOperator(SessionId sid) {
        requireOperator(sid);
    }

    // ---- backup / restore (disaster recovery, PROD-05) -------------------------

    /**
     * Streams a point-in-time archive of the whole durable store to {@code out} — a full data export, so it is
     * operator-gated and audited. The archive holds whatever the store's codec produced (ciphertext under an
     * encrypting codec), so it is protected at rest exactly like the live store.
     */
    public void backupStore(SessionId sid, OutputStream out) {
        Session s = requireOperator(sid);
        StoreBackup tool = require(backup, "backup");
        // Crypto-shredded projects are omitted — their bytes are under a key nobody can derive — and the
        // omission is audited rather than silent, because "the archive has fewer projects than the store" is
        // exactly the kind of thing an operator must be able to find out before they need the archive.
        List<String> skipped = tool.backup(store, out);
        record(s, "store-backup", "<store>", skipped.isEmpty()
                ? "archive export"
                : "archive export; omitted " + skipped.size() + " crypto-shredded project(s): " + skipped);
        emit("backup", "create", "<store>");
    }

    /**
     * Verifies an archive is intact and restorable <i>without</i> mutating any store (an operator read): decodes
     * every version and checks each project's chain, returning the problems found (empty ⇒ sound).
     */
    public IntegrityReport verifyBackup(SessionId sid, InputStream archive) {
        requireOperator(sid);
        return require(backup, "backup").verify(archive);
    }

    /**
     * Model-integrity violations at every branch head of one project (spec §8.5), keyed by branch — an empty
     * map means sound. An operator read: nothing is mutated and no commit is refused.
     *
     * <h2>What this catches that the commit path cannot</h2>
     * Soft conflicts are the violations no single commit and no <em>pair</em> of operations can see, because
     * each side is legal on its own and only the composed state is wrong. The containment cycle is the clearest
     * case: one client moves X under Y while another moves Y under X, both commits validate, and the merged
     * state contains a loop. Grading operations against each other cannot find it — there is no wrong operation
     * to find — so a check over materialized state is the only instrument that reaches it.
     *
     * <p><b>It is only as strong as the containment policy the node was given.</b> The server holds metamodels
     * as opaque bytes, so the containment features come from {@code vellum.soft-conflicts.containment-features};
     * undeclared, the two containment constraints are installed and walk no edges, and this reports only the
     * referential-integrity and sibling-uniqueness families. The audit event written at boot says which.
     *
     * @throws AdminNotConfiguredException if this node has no soft-conflict service wired
     */
    public Map<String, List<IntegrityViolation>> softConflicts(SessionId sid, String projectId) {
        Session s = requireOperator(sid);
        Map<String, List<IntegrityViolation>> byBranch =
                require(softConflicts, "soft-conflicts").checkProjectHeads(projectId);
        // Audited even when clean: "checked and sound" is a fact an operator may need to prove later, and a
        // record that appears only on failure cannot distinguish a clean project from one nobody looked at.
        record(s, "soft-conflict-check", projectId, byBranch.isEmpty()
                ? "no violations at any branch head"
                : byBranch.values().stream().mapToInt(List::size).sum()
                        + " violation(s) across branch(es): " + byBranch.keySet());
        return byBranch;
    }

    /**
     * Restores an archive into the durable store — the break-glass recovery path. Refused unless {@code
     * confirmation} equals {@code "restore"} <b>and</b> the store is empty, so a restore can only rebuild a
     * fresh recovery node and never clobber a live store. Destructive and audited.
     *
     * <p>Project ACL grants the archive carries are written into the {@link StoreBackup#withAclStore ACL store the
     * backup tool was given}; an archive that carries none (one written before archives carried them) leaves this
     * node's grants as they are, and the returned report's notes say so.
     */
    public RestoreReport restoreStore(SessionId sid, InputStream archive, String confirmation) {
        Session s = requireOperator(sid);
        StoreBackup tool = require(backup, "backup");
        if (!RESTORE_CONFIRMATION.equals(confirmation)) {
            throw new IllegalArgumentException("restore confirmation must equal \"" + RESTORE_CONFIRMATION + "\"");
        }
        if (!store.projectIds().isEmpty()) {
            throw new IllegalStateException(
                    "restore refused: the store is not empty (restore only rebuilds a fresh recovery node)");
        }
        // A recovery node boots BEFORE this runs, so it has already provisioned every configured tenant ACTIVE.
        // Any tenant the archive carries a shred tombstone for must be put back to DELETED, or the restore
        // leaves a live-looking tenant over history whose key can no longer be derived.
        RestoreReport report = tool.recover(archive, store);
        List<String> shredded = report.shreddedTenants();
        if (tenants != null) {
            shredded.forEach(tenants::adoptShredded);
        }
        String acl = report.archiveCarriedAcl()
                ? "; " + report.aclGrantsRestored() + " ACL grant(s) restored"
                : "; archive carries no ACL grants, ACLs left as they were";
        record(s, "store-restore", "<store>", (shredded.isEmpty()
                ? "disaster recovery"
                : "disaster recovery; " + shredded.size() + " crypto-shredded tenant(s) kept deleted: " + shredded)
                + acl);
        emit("backup", "restore", "<store>");
        return report;
    }

    /** A project's snapshot interval — effective value, override (or null), and the default. */
    public SnapshotInterval snapshotInterval(SessionId sid, String projectId) {
        requireOperator(sid);
        var policy = require(snapshots, "snapshots");
        return new SnapshotInterval(projectId, policy.intervalFor(projectId),
                policy.overrideFor(projectId), policy.defaultInterval());
    }

    /** Overrides a project's snapshot interval (affects future commits only; {@code interval >= 1}). */
    public void setSnapshotInterval(SessionId sid, String projectId, int interval) {
        Session s = requireOperator(sid);
        require(snapshots, "snapshots").setInterval(projectId, interval);
        record(s, "snapshot-interval-set", projectId, "interval=" + interval);
        emit("snapshot", "set", projectId);
    }

    /** Clears a project's override, reverting it to the default. */
    public void clearSnapshotInterval(SessionId sid, String projectId) {
        Session s = requireOperator(sid);
        require(snapshots, "snapshots").clear(projectId);
        record(s, "snapshot-interval-clear", projectId, "");
        emit("snapshot", "clear", projectId);
    }

    /** The runtime-mutable config keys with their effective values (operator only). */
    public List<MutableConfig.Entry> configEntries(SessionId sid) {
        requireOperator(sid);
        return require(runtimeConfig, "runtime-config").mutableEntries();
    }

    /**
     * Retunes a runtime-mutable config key live and reconfigures the owning subsystem (operator only, audited).
     * Rejects an unknown key, a boot-only (non-mutable) key, or a malformed value — validated as boot would be.
     */
    public void setConfig(SessionId sid, String key, String value) {
        Session s = requireOperator(sid);
        require(runtimeConfig, "runtime-config").set(key, value);
        record(s, "config-set", key, "value=" + value);
        emit("config", "set", key);
    }

    /** Clears a config override, reverting the key to its boot value (operator only, audited). */
    public void resetConfig(SessionId sid, String key) {
        Session s = requireOperator(sid);
        require(runtimeConfig, "runtime-config").reset(key);
        record(s, "config-reset", key, "");
        emit("config", "reset", key);
    }

    // ---- reads -----------------------------------------------------------------

    /** The node's readiness snapshot (operator only). */
    public NodeReadiness nodeReadiness(SessionId sid) {
        requireOperator(sid);
        return require(health, "health").readiness();
    }

    /** All campaign jobs (operator only). */
    public List<Job> listJobs(SessionId sid) {
        requireOperator(sid);
        return require(jobs, "jobs").list();
    }

    /** A tenant's lifecycle status (operator only). */
    public TenantStatus tenantStatus(SessionId sid, String tenant) {
        requireOperator(sid);
        return require(tenants, "tenants").status(tenant);
    }

    /** The names of the registered commit quotas, sorted — what an operator may reconcile (operator only). */
    public List<String> quotaNames(SessionId sid) {
        requireOperator(sid);
        return List.copyOf(new TreeMap<>(quotas).keySet());
    }

    /** A subject's confirmed usage under a named quota (operator only). */
    public QuotaUsage quotaUsage(SessionId sid, String quota, String subject) {
        requireOperator(sid);
        return requireQuota(quota).usage(subject);
    }

    /** Every ACL grant on a project — {@code (username, role)}, sorted by username (operator only). */
    public List<AclGrant> listAcl(SessionId sid, String projectId) {
        requireOperator(sid);
        List<AclGrant> grants = new ArrayList<>();
        require(acl, "acl").grantsFor(projectId).forEach((user, role) -> grants.add(new AclGrant(user, role)));
        return grants;
    }

    /** The most projects one page of {@link #listProjects} returns, whatever {@code limit} asks for. */
    public static final int MAX_PROJECT_PAGE = 1000;

    /**
     * Every project on the node, one page at a time in project-id order (operator only): what it is, how many
     * versions it holds, which version it last moved to and who the server authenticated for that commit, and who
     * holds which role on it. See {@link ProjectListing} for what each field means and when it is null.
     *
     * <p>Read from the {@linkplain #withStore durable store} the node's history lives in, through
     * {@link PersistenceProvider} calls every provider answers — the in-memory, JDBC (H2 or PostgreSQL) and caching
     * stores alike — and not through a session's view, so an operator sees every project whatever their own grants.
     * Per project it reads the version count, the branch heads, each head's metadata (never a snapshot) and the
     * head's committer; nothing that grows with the project's history but the count. It takes no lock, so a commit
     * landing meanwhile is either in a project's row or not, and a project deleted between listing ids and reading
     * it is left out of the page. Not audited, like the other read-only admin queries.
     *
     * @param after the last project id of the previous page ({@link ProjectListingPage#next()}), or null for the
     *              first page
     * @param limit how many projects the page may hold, clamped to 1..{@value #MAX_PROJECT_PAGE}
     */
    public ProjectListingPage listProjects(SessionId sid, String after, int limit) {
        requireOperator(sid);
        PersistenceProvider projects = require(store, "store");
        int pageSize = Math.max(1, Math.min(MAX_PROJECT_PAGE, limit));
        List<String> ids = new ArrayList<>(projects.projectIds());
        ids.sort(null);
        List<ProjectListing> page = new ArrayList<>();
        String last = null;
        boolean more = false;
        for (String id : ids) {
            if (after != null && id.compareTo(after) <= 0) {
                continue;
            }
            if (page.size() == pageSize) {
                more = true;
                break;
            }
            last = id;
            ProjectListing row = listing(projects, id);
            if (row != null) {
                page.add(row);
            }
        }
        return new ProjectListingPage(page, more ? last : null);
    }

    /** One project's row, or null when the project vanished while it was being read. */
    private ProjectListing listing(PersistenceProvider projects, String id) {
        try {
            if (!projects.hasProject(id)) {
                return null;
            }
            var branches = projects.branches(id);
            com.humanfactor.emf.repository.version.Version latest = null;
            java.time.Instant latestTime = null;
            String latestBranch = null;
            for (var branch : branches) {
                if (branch.head() == null) {
                    continue;
                }
                var head = projects.versionMetadata(id, branch.head());
                var log = head.changePackage() == null ? null : head.changePackage().logMessage();
                java.time.Instant time = log == null ? null : log.timestamp();
                if (latest == null || newer(time, branch.name(), latestTime, latestBranch)) {
                    latest = head;
                    latestTime = time;
                    latestBranch = branch.name();
                }
            }
            String author = null;
            String committedBy = null;
            if (latest != null) {
                var log = latest.changePackage() == null ? null : latest.changePackage().logMessage();
                author = log == null ? null : log.author();
                committedBy = projects.versionCommitter(id, latest.id());
            }
            List<AclGrant> grants = new ArrayList<>();
            if (acl != null) {
                new TreeMap<>(acl.grantsFor(id)).forEach((user, role) -> grants.add(new AclGrant(user, role)));
            }
            return new ProjectListing(id, projects.metamodel(id).orElse(null), projects.contentType(id).orElse(null),
                    projects.versionCount(id), branches.size(),
                    latest == null ? null : latest.id().value(), latestBranch, latestTime, committedBy, author,
                    grants);
        } catch (RuntimeException deletedMeanwhile) {
            if (projects.hasProject(id)) {
                throw deletedMeanwhile;
            }
            return null;
        }
    }

    /** Whether a head at {@code time} on {@code branch} is later than the one held: by time, then branch name. */
    private static boolean newer(java.time.Instant time, String branch, java.time.Instant heldTime, String heldBranch) {
        if (time == null || heldTime == null) {
            return heldTime == null && (time != null || branch.compareTo(heldBranch) < 0);
        }
        int byTime = time.compareTo(heldTime);
        return byTime > 0 || (byTime == 0 && branch.compareTo(heldBranch) < 0);
    }

    /** The role a user holds on a project, or {@code null} if none (operator only). */
    public Role aclRoleOf(SessionId sid, String projectId, String username) {
        requireOperator(sid);
        return require(acl, "acl").roleOf(projectId, username);
    }

    /**
     * The most recent {@code limit} audit events, newest first (operator only) — the queryable admin-action
     * trail. Over a durable {@link JdbcAuditLog} this reads the whole fleet's history from whichever node the
     * operator reaches; over the default {@link InMemoryAuditLog} it is this node's history only.
     */
    public List<AuditEvent> recentAudit(SessionId sid, int limit) {
        requireOperator(sid);
        return audit.recent(limit);
    }

    // ---- privileged commands (each audited) ------------------------------------

    /**
     * Reloads this node's TLS certificates from disk and swaps them into the live connectors (PROD-12), with no
     * restart and no dropped connection. Audited like every other privileged command: a certificate rotation is
     * exactly the kind of change someone needs to place on a timeline afterwards.
     */
    public void reloadTls(SessionId sid) {
        Session s = requireOperator(sid);
        require(tlsReload, "tls-reload").run();
        record(s, "node-tls-reload", "<node>", "");
        emit("node", "tls-reload", "<node>");
    }

    /** Begins draining this node for a rolling deploy. */
    public void drainNode(SessionId sid) {
        Session s = requireOperator(sid);
        require(health, "health").beginDrain();
        record(s, "node-drain", "<node>", "");
        emit("node", "drain", "<node>");
    }

    /**
     * Attaches metamodel migration (spec §13.4): the service that re-baselines a project and the maintenance mode
     * it checks. The launcher wires this on every node; which migrations a node can run is up to its embedder,
     * through {@link #withMigration}.
     */
    public AdminControlApi withMigrations(com.humanfactor.emf.repository.migration.MigrationService migration,
                                          com.humanfactor.emf.repository.admin.health.MaintenanceMode maintenance) {
        this.migration = migration;
        this.maintenance = maintenance;
        return this;
    }

    /**
     * Registers a migration this node can run as {@code name}, replacing any registered under that name. An
     * embedder builds each strategy — for an EMF model, a {@code CambiumMigrationStrategy} from one metamodel
     * version to the next — because the server holds metamodels only as opaque bytes and cannot build one itself.
     * So no configuration key can name one: an embedder registers it on the launched node's {@code admin()}.
     */
    public AdminControlApi withMigration(String name, com.humanfactor.emf.repository.migration.MigrationStrategy strategy) {
        migrations.put(java.util.Objects.requireNonNull(name, "name"),
                java.util.Objects.requireNonNull(strategy, "strategy"));
        return this;
    }

    /** The migrations this node can run, sorted (operator only). */
    public List<String> migrationNames(SessionId sid) {
        requireOperator(sid);
        return migrations.keySet().stream().sorted().toList();
    }

    /**
     * Migrates a branch of a project with the migration registered as {@code name} (spec §13.4): re-baselines its
     * head in the migrated form and, when the migration names its target metamodel, records it, so clients on the
     * new metamodel can commit and clients on the old one are refused as metamodel skew. The project is put in
     * maintenance mode for the run unless it already is, and taken out again afterwards only if this call put it
     * there. Audited as {@code migrate}.
     *
     * @return the re-baselined version
     * @throws IllegalArgumentException for a name this node has no migration for
     * @throws IllegalStateException when a commit landed while the migration ran; nothing was written
     */
    public com.humanfactor.emf.repository.version.Version migrate(SessionId sid, String projectId, String branch,
                                                                    String name) {
        Session s = requireOperator(sid);
        var service = require(migration, "migration");
        var strategy = strategy(name);
        // Through the repository when there is one, which waits for a commit that is being written.
        boolean entered = repository != null
                ? repository.enterMaintenance(projectId, "migrate " + name + " by " + s.username(), "its model is being upgraded")
                : maintenance.enter(projectId, "migrate " + name + " by " + s.username(), "its model is being upgraded");
        try {
            var version = service.migrate(projectId, branch, strategy,
                    new com.humanfactor.emf.repository.change.LogMessage(s.username(),
                            java.time.Instant.ofEpochMilli(clock.getAsLong()), "migrate " + name),
                    s.username()); // the operator's session is who committed the re-baseline
            record(s, "migrate", projectId, "branch=" + branch + " migration=" + name + " version=" + version.id());
            emit("migration", "migrate", projectId);
            return version;
        } finally {
            if (entered) {
                maintenance.exit(projectId);
            }
        }
    }

    private com.humanfactor.emf.repository.migration.MigrationStrategy strategy(String name) {
        var strategy = migrations.get(name);
        if (strategy == null) {
            throw new IllegalArgumentException("no migration named '" + name + "' (known: "
                    + migrations.keySet().stream().sorted().toList() + ")");
        }
        return strategy;
    }

    /** Attaches whole-project upgrades: {@link #previewUpgrade} and {@link #startUpgrade}. The launcher does. */
    public AdminControlApi withUpgrades(com.humanfactor.emf.repository.migration.UpgradeRunner upgrades) {
        this.upgrades = upgrades;
        return this;
    }

    /** The upgrades this node can run, with what each is from and to, by name (operator only). */
    public List<MigrationInfo> migrations(SessionId sid) {
        requireOperator(sid);
        return new java.util.TreeMap<>(migrations).entrySet().stream()
                .map(e -> new MigrationInfo(e.getKey(), e.getValue().sourceMetamodelId().orElse(null),
                        e.getValue().targetMetamodelId().orElse(null)))
                .toList();
    }

    /**
     * What upgrading {@code projects} with the migration registered as {@code name} would do, every branch of them, writing
     * nothing and closing nothing (operator only). Null means every project under the metamodel it upgrades from.
     */
    public List<UpgradePreview> previewUpgrade(SessionId sid, String name, List<String> projects) {
        Session s = requireOperator(sid);
        List<UpgradePreview> previews = require(upgrades, "upgrades").preview(strategy(name), projects);
        record(s, "upgrade-preview", "<store>", "migration=" + name + " projects=" + previews.size());
        return previews;
    }

    /**
     * Starts upgrading {@code projects}, every branch of them, in the background: closes them to changes, backs the store up
     * and checks the backup unless {@code withBackup} is false, upgrades each and opens it again. Returns the job at once;
     * {@link #listJobs} says how it is doing and {@link #cancelJob} stops it between two projects (operator only).
     */
    public Job startUpgrade(SessionId sid, String name, List<String> projects, boolean withBackup) {
        Session s = requireOperator(sid);
        Job job = require(upgrades, "upgrades").start(name, strategy(name), projects, withBackup, s.username());
        record(s, "upgrade-start", "job:" + job.id(), "migration=" + name + " projects=" + job.total()
                + " backup=" + withBackup);
        emit("job", "start", job.id());
        return job;
    }

    /** The projects closed to changes, and who closed each and why (operator only). */
    public List<ProjectMaintenance> maintenance(SessionId sid) {
        requireOperator(sid);
        return require(maintenance, "maintenance").list();
    }

    /**
     * Closes a project to changes (operator only): commits, new branches and metamodel uploads are refused, on every node,
     * until {@link #exitMaintenance}. Reading goes on working. When this returns no commit is still being written.
     *
     * @param reason what its users are told; may be empty
     * @return whether this call closed it, and false when it was closed already
     */
    public boolean enterMaintenance(SessionId sid, String projectId, String reason) {
        Session s = requireOperator(sid);
        boolean entered = require(repository, "maintenance").enterMaintenance(projectId, s.username(), reason);
        if (entered) {
            record(s, "maintenance-enter", projectId, reason);
            emit("project", "maintenance-enter", projectId);
        }
        return entered;
    }

    /** Opens a project to changes again; returns whether it was closed (operator only). */
    public boolean exitMaintenance(SessionId sid, String projectId) {
        Session s = requireOperator(sid);
        boolean exited = require(repository, "maintenance").exitMaintenance(projectId);
        if (exited) {
            record(s, "maintenance-exit", projectId, "");
            emit("project", "maintenance-exit", projectId);
        }
        return exited;
    }

    /** The campaign types this node can run, sorted — what an operator may start (operator only). */
    public List<String> campaignTypes(SessionId sid) {
        requireOperator(sid);
        return campaigns.keySet().stream().sorted().toList();
    }

    /**
     * Starts campaign {@code type}, returning the job snapshot after the run. Creates the {@link Job} over the
     * campaign's work-list, then puts it through the {@link CampaignRunner} — lease, per-item checkpoint,
     * bounded retry, cancellation at each item boundary, and an audit record for start, each item, and the
     * terminal outcome.
     *
     * <p><b>This runs the campaign on the calling thread</b>, so an operator invoking it over the admin port
     * blocks until it finishes or is cancelled from another connection. That is deliberate for now: a campaign
     * whose result the operator never sees is how PROD-11 got into its previous state. A deployment wanting
     * fire-and-forget submits it from a scheduler; the runner is resumable either way.
     */
    public Job startCampaign(SessionId sid, String type) {
        Session s = requireOperator(sid);
        CampaignRunner runner = require(campaignRunner, "campaigns");
        Campaign campaign = campaigns.get(type);
        if (campaign == null) {
            throw new IllegalArgumentException("unknown campaign type '" + type + "'; known: "
                    + campaigns.keySet().stream().sorted().toList());
        }
        List<String> items = campaign.workList().get();
        String jobId = type + "-" + clock.getAsLong();
        require(jobs, "jobs").create(Job.pending(jobId, type, "<fleet>", items.size()));
        record(s, "campaign-start", "job:" + jobId, "type=" + type + " items=" + items.size());
        emit("job", "start", jobId);
        return runner.run(jobId, items, campaign.step());
    }

    /**
     * Whether the WORM audit chain is intact — every record still hashes to its recorded place, so no event has
     * been edited, reordered, or removed (operator only). The point of a tamper-evident log is that somebody can
     * ask; until this existed, {@code WormAuditLog.verifyIntegrity} had no caller outside its own unit test.
     */
    // ---- model inspection: answering "the digests disagree, where?" ------------------------------------------
    //
    // The gap these close is not that the comparison did not exist — ProjectDigest.differences has been in the
    // core all along. It is that the only route to it was a *running client that could still reach the server*.
    // A support engineer holding a customer's exported model and a server had no way to ask either question, which
    // is the EMFStore complaint this feature was built to answer, surviving in the one situation where somebody is
    // actually investigating.

    /**
     * A version's state digest (operator). Audited like every other admin read: which version was inspected, by
     * whom, is itself worth knowing when the answer is disputed.
     */
    public String stateDigest(SessionId sid, String projectId, VersionId version) {
        Session s = requireOperator(sid);
        String digest = require(repository, "repository").stateDigest(projectId, version);
        record(s, "state-digest", projectId, version.value() + " => " + digest);
        return digest;
    }

    /**
     * A version's canonical form (operator) — the text the digest is computed from.
     *
     * <p>The audit record deliberately stores the <em>length</em> and the digest rather than the form itself. An
     * audit log that inlines whole project states stops being readable and starts being a second copy of the data,
     * including for tenants whose data is meant to be shreddable.
     */
    public String canonicalForm(SessionId sid, String projectId, VersionId version) {
        Session s = requireOperator(sid);
        String form = require(repository, "repository").canonicalForm(projectId, version);
        record(s, "canonical-form", projectId, version.value() + " (" + form.length() + " chars)");
        return form;
    }

    /** Element-level differences between two versions of one project (operator). */
    public List<String> stateDifferences(SessionId sid, String projectId,
                                         VersionId expected, VersionId actual, int limit) {
        Session s = requireOperator(sid);
        List<String> differences =
                require(repository, "repository").differences(projectId, expected, actual, limit);
        record(s, "state-differences", projectId,
                expected.value() + " vs " + actual.value() + " => " + differences.size() + " difference(s)");
        return differences;
    }

    public boolean verifyAuditIntegrity(SessionId sid) {
        Session s = requireOperator(sid);
        boolean intact = require(worm, "worm-audit").verifyIntegrity();
        record(s, "audit-verify", "<audit>", "intact=" + intact);
        return intact;
    }

    /**
     * How many records the WORM chain holds (operator only).
     *
     * <p>This exists because {@link #verifyAuditIntegrity} <b>answers true for an empty chain</b>, correctly and
     * uselessly: nothing has been tampered with because nothing is there. A test that asserted only "the chain
     * verifies" therefore stayed green with the sealing wire removed, which is how it was found. The count is
     * the positive control — an operator, or a test, can establish that the thing being verified exists before
     * trusting the verdict.
     */
    public int auditChainLength(SessionId sid) {
        requireOperator(sid);
        return require(worm, "worm-audit").sealed().size();
    }

    /** Requests cancellation of a running campaign. */
    public void cancelJob(SessionId sid, String jobId) {
        Session s = requireOperator(sid);
        require(jobs, "jobs").requestCancel(jobId);
        record(s, "job-cancel", "job:" + jobId, "");
        emit("job", "cancel", jobId);
    }

    /** Suspends a tenant (block writes, keep data). */
    public void suspendTenant(SessionId sid, String tenant) {
        Session s = requireOperator(sid);
        require(tenants, "tenants").suspend(tenant);
        record(s, "tenant-suspend", tenant, "");
        emit("tenant", "suspend", tenant);
    }

    /** Resumes a suspended tenant. */
    public void resumeTenant(SessionId sid, String tenant) {
        Session s = requireOperator(sid);
        require(tenants, "tenants").resume(tenant);
        record(s, "tenant-resume", tenant, "");
        emit("tenant", "resume", tenant);
    }

    /** Crypto-shred deletes a tenant (confirmation must equal the tenant id; refused under legal hold). */
    public void deleteTenant(SessionId sid, String tenant, String confirmation) {
        Session s = requireOperator(sid);
        require(tenants, "tenants").delete(tenant, confirmation);
        record(s, "tenant-delete", tenant, "crypto-shred");
        emit("tenant", "delete", tenant);
    }

    /**
     * Places a legal hold. Routed through the tenant lifecycle when one is wired (it holds the same registry),
     * else directly onto a {@link #withLegalHolds registry} — so a node that enforces retention and holds
     * without a keyring and escrow vault can still place one.
     */
    public void placeLegalHold(SessionId sid, String tenant) {
        Session s = requireOperator(sid);
        if (tenants != null) {
            tenants.placeLegalHold(tenant);
        } else {
            require(legalHolds, "legal-holds").place(tenant);
        }
        record(s, "legal-hold-place", tenant, "");
        emit("tenant", "hold", tenant);
    }

    public void releaseLegalHold(SessionId sid, String tenant) {
        Session s = requireOperator(sid);
        if (tenants != null) {
            tenants.releaseLegalHold(tenant);
        } else {
            require(legalHolds, "legal-holds").release(tenant);
        }
        record(s, "legal-hold-release", tenant, "");
        emit("tenant", "release", tenant);
    }

    /**
     * Reclaims a stale reservation leaked into a named quota (crash recovery, spec §13.2): resets the subject's
     * held {@code reserved_*} counters to zero and returns the capacity reclaimed. Only safe once the subject
     * has no commit in flight — a reservation still held then is stale from a node that died mid-commit, so
     * this is a deliberate operator action, gated and audited. Returns {@code (0,0)} when nothing was held.
     */
    public QuotaUsage reconcileQuota(SessionId sid, String quota, String subject) {
        Session s = requireOperator(sid);
        QuotaUsage released = requireQuota(quota).reconcile(subject);
        record(s, "quota-reconcile", quota + ":" + subject,
                "released commits=" + released.commits() + " ops=" + released.operations());
        emit("quota", "reconcile", quota + ":" + subject);
        return released;
    }

    /**
     * Retunes a registered quota's budget live — the commit and operation caps for a whole dimension (identity,
     * tenant, project, branch, role) — without a restart (operator only, audited). Use {@code -1} to leave a
     * dimension uncapped. Throws if the named quota does not support runtime reconfigure (e.g. a fixed window).
     * Applies to the next reservation; confirmed usage is untouched, and a lowered cap rejects new commits until
     * usage falls back under it. On a fleet each node holds its own cap, so run this on every node.
     */
    public void setQuotaBudget(SessionId sid, String quota, long maxCommits, long maxOperations) {
        Session s = requireOperator(sid);
        try {
            requireQuota(quota).reconfigure(maxCommits, maxOperations);
        } catch (UnsupportedOperationException e) {
            throw new IllegalArgumentException("quota '" + quota + "' does not support runtime budget changes");
        }
        record(s, "quota-budget-set", quota, "maxCommits=" + maxCommits + " maxOperations=" + maxOperations);
        emit("quota", "budget", quota);
    }

    /**
     * Grants {@code username} a {@code role} on {@code projectId} (permission administration, spec §13.2),
     * replacing any existing grant. Fleet-wide when the wired {@link AclStore} is durable, and enforced on the
     * next commit. Operator-gated and audited.
     */
    public void grantRole(SessionId sid, String projectId, String username, Role role) {
        Session s = requireOperator(sid);
        require(acl, "acl").put(projectId, username, role);
        record(s, "acl-grant", projectId, username + "=" + role.name());
        emit("acl", "grant", projectId);
    }

    /** Revokes {@code username}'s grant on {@code projectId}; a no-op if there was none. Audited. */
    public void revokeRole(SessionId sid, String projectId, String username) {
        Session s = requireOperator(sid);
        require(acl, "acl").remove(projectId, username);
        record(s, "acl-revoke", projectId, username);
        emit("acl", "revoke", projectId);
    }

    /**
     * Wires the local-provider user-lifecycle service (ADR&nbsp;0003 Phase&nbsp;2). Present only when
     * {@code vellum.auth.provider=local}; absent it, the {@code local-user*} operations report
     * {@link AdminNotConfiguredException}. Fluent, like the other optional dependencies.
     */
    public AdminControlApi withLocalUsers(LocalUserAdmin localUsers) {
        this.localUsers = localUsers;
        return this;
    }

    /** Creates a local user with an initial password (operator-gated, audited). */
    public void createLocalUser(SessionId sid, String username, String password) {
        Session s = requireOperator(sid);
        char[] pw = password.toCharArray();
        try {
            require(localUsers, "local-users").create(username, pw);
        } finally {
            Arrays.fill(pw, '\0');
        }
        record(s, "user-create", username, null);
        emit("users", "create", username);
    }

    /** Administratively resets a local user's password; revokes their sessions (operator-gated, audited). */
    public void resetLocalUserPassword(SessionId sid, String username, String newPassword) {
        Session s = requireOperator(sid);
        char[] pw = newPassword.toCharArray();
        try {
            require(localUsers, "local-users").resetPassword(username, pw);
        } finally {
            Arrays.fill(pw, '\0');
        }
        record(s, "user-reset-password", username, null);
        emit("users", "reset-password", username);
    }

    /** Enables or disables a local user; disabling also revokes their sessions (operator-gated, audited). */
    public void setLocalUserEnabled(SessionId sid, String username, boolean enabled) {
        Session s = requireOperator(sid);
        require(localUsers, "local-users").setEnabled(username, enabled);
        record(s, enabled ? "user-enable" : "user-disable", username, null);
        emit("users", enabled ? "enable" : "disable", username);
    }

    /** Deletes a local user and revokes their sessions (operator-gated, audited). */
    public void deleteLocalUser(SessionId sid, String username) {
        Session s = requireOperator(sid);
        require(localUsers, "local-users").delete(username);
        record(s, "user-delete", username, null);
        emit("users", "delete", username);
    }

    /** Lists local users (username + enabled), carrying no password material (operator-gated). */
    public List<UserAccount> listLocalUsers(SessionId sid) {
        requireOperator(sid);
        return require(localUsers, "local-users").list();
    }

    /**
     * Self-service password change for the <em>caller's own</em> account: authenticated but <b>not</b>
     * operator-gated. Verifies the old password, sets the new one, and revokes every session for the user — so
     * the change logs them out everywhere and they re-authenticate with the new password. Audited under the
     * caller's own name.
     */
    public void changeOwnPassword(SessionId sid, String oldPassword, String newPassword) {
        Session s = sessions.resolve(sid); // authenticated caller; identity comes from the session, not a parameter
        char[] oldPw = oldPassword.toCharArray();
        char[] newPw = newPassword.toCharArray();
        try {
            require(localUsers, "local-users").changePassword(s.username(), oldPw, newPw);
        } finally {
            Arrays.fill(oldPw, '\0');
            Arrays.fill(newPw, '\0');
        }
        record(s, "user-change-password", s.username(), null);
        emit("users", "change-password", s.username());
    }

    // ---- gating ----------------------------------------------------------------

    private Session requireOperator(SessionId sid) {
        Session s = sessions.resolve(sid);
        if (!operators.contains(s.username())) {
            throw new AccessDeniedException("server-operator role required: " + s.username());
        }
        return s;
    }

    private static <T> T require(T dependency, String name) {
        if (dependency == null) {
            throw new AdminNotConfiguredException(name);
        }
        return dependency;
    }

    private CommitQuota requireQuota(String quota) {
        CommitQuota q = quotas.get(quota);
        if (q == null) {
            throw new AdminNotConfiguredException("quota:" + quota);
        }
        return q;
    }

    private void record(Session s, String action, String target, String detail) {
        audit.record(new AuditEvent(s.username(), clock.getAsLong(), action, target, detail, currentTraceId()));
    }

    /** The W3C trace id of the current request (propagated by the client), or {@code null} outside a request. */
    private static String currentTraceId() {
        com.humanfactor.emf.repository.tracing.SpanContext span =
                com.humanfactor.emf.repository.tracing.TraceContext.current();
        return span == null ? null : span.traceId();
    }

    private void emit(String kind, String action, String target) {
        if (events != null) {
            events.publish(new AdminEvent(kind, action, target));
        }
    }
}
