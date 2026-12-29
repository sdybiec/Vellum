package com.humanfactor.emf.repository.launch;

import com.humanfactor.emf.repository.admin.AdminCli;
import com.humanfactor.emf.repository.admin.AdminControlApi;
import com.humanfactor.emf.repository.admin.event.AdminEventBus;
import com.humanfactor.emf.repository.admin.audit.SecurityEventShipper;
import com.humanfactor.emf.repository.admin.audit.ShippingAuditLog;
import com.humanfactor.emf.repository.admin.job.CampaignRunner;
import com.humanfactor.emf.repository.admin.retention.ArchiveSink;
import com.humanfactor.emf.repository.admin.retention.FileArchiveSink;
import com.humanfactor.emf.repository.admin.retention.RetentionExecutor;
import com.humanfactor.emf.repository.admin.retention.RetentionPolicy;
import com.humanfactor.emf.repository.api.admin.AuditEvent;
import com.humanfactor.emf.repository.admin.tenant.InMemoryTenantStatusStore;
import com.humanfactor.emf.repository.admin.tenant.JdbcTenantStatusStore;
import com.humanfactor.emf.repository.admin.tenant.TenantLifecycle;
import com.humanfactor.emf.repository.admin.tenant.TenantStatusStore;
import com.humanfactor.emf.repository.crypto.AuditingTenantKeyring;
import com.humanfactor.emf.repository.crypto.TenantKeyring;
import com.humanfactor.emf.repository.governance.LegalHoldRegistry;
import com.humanfactor.emf.repository.server.codec.EncryptingVersionCodec;
import com.humanfactor.emf.repository.server.codec.VersionCodec;
import com.humanfactor.emf.repository.server.crypto.DerivedTenantKeyring;
import com.humanfactor.emf.repository.server.crypto.InMemoryTenantKeySalts;
import com.humanfactor.emf.repository.server.crypto.JdbcTenantKeySalts;
import com.humanfactor.emf.repository.server.crypto.ResilientTenantKeyring;
import com.humanfactor.emf.repository.server.crypto.TenantKeySalts;
import com.humanfactor.emf.repository.governance.WormAuditLog;
import com.humanfactor.emf.repository.server.persistence.ResilientDataSource;
import com.humanfactor.emf.repository.server.persistence.SchemaMigrator;
import com.humanfactor.emf.repository.admin.health.HealthProbe;
import com.humanfactor.emf.repository.admin.audit.AuditLog;
import com.humanfactor.emf.repository.admin.event.InMemoryAdminEventBus;
import com.humanfactor.emf.repository.admin.audit.InMemoryAuditLog;
import com.humanfactor.emf.repository.admin.job.InMemoryJobStore;
import com.humanfactor.emf.repository.admin.event.JdbcAdminEventBus;
import com.humanfactor.emf.repository.admin.audit.JdbcAuditLog;
import com.humanfactor.emf.repository.admin.job.JdbcJobStore;
import com.humanfactor.emf.repository.admin.job.JobStore;
import com.humanfactor.emf.repository.admin.health.NodeHealth;
import com.humanfactor.emf.repository.config.ConfigSource;
import com.humanfactor.emf.repository.config.MutableConfig;
import com.humanfactor.emf.repository.config.SecretsProvider;
import com.humanfactor.emf.repository.governance.ResidencyRegistry;
import com.humanfactor.emf.repository.server.resolver.SingleTenantResolver;
import com.humanfactor.emf.repository.config.VellumConfigKeys;
import com.humanfactor.emf.repository.logging.LogLevelController;
import com.humanfactor.emf.repository.observability.MetricsTracer;
import com.humanfactor.emf.repository.protocol.LoadShedder;
import com.humanfactor.emf.repository.protocol.RateLimiter;
import com.humanfactor.emf.repository.resilience.ReloadableSslContext;
import com.humanfactor.emf.repository.resilience.CircuitBreaker;
import com.humanfactor.emf.repository.tracing.SamplingTracer;
import com.humanfactor.emf.repository.security.AclAuthorizationStrategy;
import com.humanfactor.emf.repository.security.AclStore;
import com.humanfactor.emf.repository.security.AuthenticationStrategy;
import com.humanfactor.emf.repository.security.ChainedAuthenticationStrategy;
import com.humanfactor.emf.repository.security.AuthorizationStrategy;
import com.humanfactor.emf.repository.security.InMemoryAclStore;
import com.humanfactor.emf.repository.security.InMemoryAuthenticationStrategy;
import com.humanfactor.emf.repository.security.BasicPasswordPolicy;
import com.humanfactor.emf.repository.security.CredentialStore;
import com.humanfactor.emf.repository.security.InMemoryCredentialStore;
import com.humanfactor.emf.repository.security.InMemoryLoginThrottle;
import com.humanfactor.emf.repository.security.LoginThrottle;
import com.humanfactor.emf.repository.security.PasswordHasher;
import com.humanfactor.emf.repository.security.PasswordPolicy;
import com.humanfactor.emf.repository.security.Pbkdf2PasswordHasher;
import com.humanfactor.emf.repository.security.StoredCredential;
import com.humanfactor.emf.repository.security.server.HttpJwkSource;
import com.humanfactor.emf.repository.security.server.JdbcAclStore;
import com.humanfactor.emf.repository.security.server.JdbcCredentialStore;
import com.humanfactor.emf.repository.security.server.JdbcLoginThrottle;
import com.humanfactor.emf.repository.security.server.JdbcSessionStore;
import com.humanfactor.emf.repository.security.server.JndiDirectoryBinder;
import com.humanfactor.emf.repository.security.server.JwtBearerAuthenticationStrategy;
import com.humanfactor.emf.repository.security.server.LdapAuthenticationStrategy;
import com.humanfactor.emf.repository.security.server.LocalPasswordAuthenticationStrategy;
import com.humanfactor.emf.repository.security.server.LocalUserAdmin;
import com.humanfactor.emf.repository.security.SessionManager;
import com.humanfactor.emf.repository.server.codec.BinaryVersionCodec;
import com.humanfactor.emf.repository.server.snapshot.ConfigurableSnapshotPolicy;
import com.humanfactor.emf.repository.server.quota.InMemoryIdentityQuota;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.server.snapshot.InMemorySnapshotPolicy;
import com.humanfactor.emf.repository.server.commit.JdbcCommitCoordinator;
import com.humanfactor.emf.repository.server.quota.JdbcIdentityQuota;
import com.humanfactor.emf.repository.server.commit.JdbcCommitTokenStore;
import com.humanfactor.emf.repository.server.tag.JdbcTagStore;
import com.humanfactor.emf.repository.server.lock.JdbcLockStore;
import com.humanfactor.emf.repository.server.lock.LockManager;
import com.humanfactor.emf.repository.server.persistence.CachingProviderFactory;
import com.humanfactor.emf.repository.server.persistence.AlreadyDurableEngines;
import com.humanfactor.emf.repository.server.persistence.StorageDurability;
import com.humanfactor.emf.repository.server.persistence.SnapshotCache;
import com.humanfactor.emf.repository.observability.CacheStatsSource;
import com.humanfactor.emf.repository.observability.PerformanceMetrics;
import com.humanfactor.emf.repository.server.persistence.JdbcPersistenceProvider;
import com.humanfactor.emf.repository.server.snapshot.JdbcSnapshotPolicy;
import com.humanfactor.emf.repository.server.quota.IdentityQuota;
import com.humanfactor.emf.repository.server.persistence.PersistenceProvider;
import com.humanfactor.emf.repository.event.InMemoryNotificationTransport;
import com.humanfactor.emf.repository.event.NotificationTransport;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.SecuredRepositoryService;
import com.humanfactor.emf.repository.server.SessionScopedRepository;
import com.humanfactor.emf.repository.server.persistence.StoreBackup;
import com.humanfactor.emf.repository.server.SoftConflictService;
import com.humanfactor.emf.repository.server.VersioningEngine;
import com.humanfactor.emf.repository.integrity.ContainmentAcyclicConstraint;
import com.humanfactor.emf.repository.integrity.IntegrityChecker;
import com.humanfactor.emf.repository.integrity.IntegrityViolation;
import com.humanfactor.emf.repository.integrity.ReferentialIntegrityConstraint;
import com.humanfactor.emf.repository.integrity.SiblingUniquenessConstraint;
import com.humanfactor.emf.repository.integrity.KeyedUniquenessConstraint;
import com.humanfactor.emf.repository.integrity.SingleContainerConstraint;
import com.humanfactor.emf.repository.model.ContainmentPolicy;
import com.humanfactor.emf.repository.transport.http.server.AdminHttpServer;
import com.humanfactor.emf.repository.transport.http.server.RepositoryHttpServer;
import com.humanfactor.emf.repository.transport.EmbeddedServerPolicy;
import com.humanfactor.emf.repository.transport.EmbeddedServerProvider;
import com.humanfactor.emf.repository.transport.jetty.JettyHttpServer;
import com.humanfactor.emf.repository.transport.Tls;

import javax.net.ssl.SSLContext;
import java.util.ServiceLoader;
import javax.sql.DataSource;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The runnable server bootstrap (spec §3.2, §14.7): assembles one Vellum node and boots its <b>two</b> HTTP
 * ports — the client-facing repository transport and the internal operator admin surface — from a single
 * {@link Config}. It is the composition root the individual pieces (persistence, sessions, quotas, health,
 * event bus) were built to plug into; wiring them here once means the admin surface reconciles the very quota
 * instances the commit path enforces (via {@link SecuredRepositoryService#quotas()}), and node drain triggered
 * from the admin port gates commits on the repository port through one shared {@link NodeHealth}.
 *
 * <p><b>Durability follows the datasource.</b> With {@link Config#jdbcUrl a JDBC URL} the node is a member of a
 * horizontally-scaled fleet — persistence, sessions, the identity budget, the snapshot-interval overrides, and
 * the admin event bus all live in the shared database, so many launched nodes behind a load balancer share one
 * consistent state. Without one it is a single, non-durable in-memory node (development / demo). Everything
 * else is identical.
 *
 * <p>Run it: {@code java com.humanfactor.emf.repository.launch.ServerLauncher}, configured by environment
 * variables (see {@link Config#fromEnvironment()}). {@link #launch(Config)} returns a live {@link Node} for
 * embedding and tests; {@code main} adds a shutdown hook and blocks until the process is signalled.
 */
public final class ServerLauncher {

    /**
     * The default {@code vellum.http.provider} value: resolve the HTTP host against the runtime classpath — embedded
     * Jetty when its jars are present (the standalone server ships them), else the zero-dependency JDK
     * {@code com.sun.net.httpserver} host. An explicit {@code jetty} or {@code jdk} always overrides. This makes the
     * production server default to Jetty (HTTP/2, real per-request timeouts, WebSocket presence) while a lean embed
     * that ships no Jetty jars degrades gracefully to the JDK host instead of failing to boot.
     */
    public static final String HTTP_PROVIDER_AUTO = "auto";

    private ServerLauncher() {
    }

    /** Whether to host on embedded Jetty, resolving the {@code auto} default against the runtime classpath. */
    static boolean useJetty(String provider) {
        return useJetty(provider, jettyOnClasspath());
    }

    /**
     * Pure provider resolution (unit-testable): an explicit {@code jetty}/{@code jdk} wins; anything else — the
     * {@code auto} default, or an unrecognized value — prefers Jetty when it is available, else the JDK host.
     */
    static boolean useJetty(String provider, boolean jettyAvailable) {
        if ("jetty".equalsIgnoreCase(provider)) {
            return true;
        }
        if ("jdk".equalsIgnoreCase(provider)) {
            return false;
        }
        return jettyAvailable;
    }

    /** Whether the embedded-Jetty classes are on the runtime classpath (they are {@code provided} scope, so a lean
     * deployment may ship without them). */
    private static boolean jettyOnClasspath() {
        try {
            Class.forName("org.eclipse.jetty.server.Server", false, ServerLauncher.class.getClassLoader());
            return true;
        } catch (Throwable absent) { // ClassNotFoundException / NoClassDefFoundError / other LinkageError
            return false;
        }
    }

    /**
     * One node's launch configuration. {@code jdbcUrl} null/blank selects the in-memory single-node build;
     * otherwise its driver must be on the classpath. {@code auth} selects the authentication provider (spec §10):
     * the built-in {@code users} map (username → password, the development default), a directory bind, or OIDC
     * bearer-token verification — a real deployment sets {@code vellum.auth.provider=ldap} or {@code =oidc} rather
     * than composing the node by hand. {@code operators}
     * names the usernames granted the server-operator role. A null quota cap leaves that
     * dimension uncapped; both null ⇒ the identity quota is off. Each {@code *TlsKeystore} (a PKCS#12 path)
     * turns its port to HTTPS; null/blank leaves that port plaintext (loopback / development only). The two
     * ports take independent keystores — the repository port often faces clients with a public certificate
     * while the admin port uses an internal CA. {@code hessianPort} optionally exposes the legacy Hessian
     * binary-RPC transport on an embedded Jetty server (negative ⇒ off, the default) with its own independent
     * {@code hessianTls*} keystore — an internal/trusted-network surface, since Hessian RPC carries no per-call
     * authentication, so it typically presents an internal-CA certificate distinct from the client-facing one.
     */
    public record Config(
            int repositoryPort,
            int adminPort,
            int hessianPort,
            String jdbcUrl,
            String jdbcUser,
            String jdbcPassword,
            Map<String, String> users,
            Set<String> operators,
            Auth auth,
            Long identityMaxCommits,
            Long identityMaxOperations,
            int snapshotInterval,
            int workerThreads,
            String adminTlsKeystore,
            String adminTlsPassword,
            String repositoryTlsKeystore,
            String repositoryTlsPassword,
            String hessianTlsKeystore,
            String hessianTlsPassword,
            int jdbcPoolSize,
            String keyringMaster,
            Tuning tuning) {

        /**
         * The shape before the tenant keyring was wired. {@code keyringMaster} joins the datasource and TLS
         * passwords this record already carries; a config built without it gets no keyring, and therefore no
         * encryption at rest and no crypto-shred.
         */
        public Config(int repositoryPort, int adminPort, int hessianPort, String jdbcUrl, String jdbcUser,
                      String jdbcPassword, Map<String, String> users, Set<String> operators, Auth auth,
                      Long identityMaxCommits, Long identityMaxOperations, int snapshotInterval,
                      int workerThreads, String adminTlsKeystore, String adminTlsPassword,
                      String repositoryTlsKeystore, String repositoryTlsPassword, String hessianTlsKeystore,
                      String hessianTlsPassword, int jdbcPoolSize, Tuning tuning) {
            this(repositoryPort, adminPort, hessianPort, jdbcUrl, jdbcUser, jdbcPassword, users, operators, auth,
                    identityMaxCommits, identityMaxOperations, snapshotInterval, workerThreads, adminTlsKeystore,
                    adminTlsPassword, repositoryTlsKeystore, repositoryTlsPassword, hessianTlsKeystore,
                    hessianTlsPassword, jdbcPoolSize, null, tuning);
        }

        /**
         * The runtime-mutable overload knobs ({@code null} field ⇒ that protection is off). Seeded from
         * {@code vellum.ratelimit.*} / {@code vellum.admission.*} and retunable live via the admin surface.
         */
        public record Tuning(Integer rateLimitMax, long rateLimitWindowMillis, Integer admissionMaxConcurrent,
                             String logLevel, int tracingSampleRate, String httpProvider, long requestTimeoutMillis,
                             boolean eventsEnabled, boolean presenceEnabled, String presenceRelay,
                             boolean speculationEnabled,
                             List<String> allowedOrigins, String uiDir, String blobDir,
                             String region, String tenantRegions, String projectTenants,
                             Operations operations) {

            /**
             * The operational controls the production-readiness rows claim, gathered as one component rather than
             * six more on {@link Tuning} -- which already carries sixteen, and whose every widening breaks
             * construction sites that predate it.
             *
             * <p>Each of these exists because the control it configures was written, unit-tested, cited by a
             * checklist row marked done, and reached by nothing in the shipped server.
             *
             * @param dbMigrate            {@code migrate} (default), {@code verify}, or {@code off} -- PROD-02
             * @param dbResilience         retry + circuit breaker around connection acquisition -- PROD-12
             * @param auditWormRetentionMillis  retention floor for the tamper-evident chain, 0 = no chain -- PROD-16
             * @param retentionIntervalMillis   scheduled prune/orphan sweep period, 0 = no sweep -- PROD-09
             * @param retentionKeepVersions how many recent versions a sweep keeps per branch -- PROD-09
             * @param adminConsole         run the operator CLI on stdin/stdout after boot -- PROD-18
             * @param retentionArchiveDir  cold-storage directory a prune archives into, null = discard -- PROD-09
             * @param caching              the vellum.cache.* snapshot-cache tier -- PROD-06
             * @param tunables             the settings that had a builder and no key -- PROD-06
             * @param softConflicts        the scheduled model-integrity sweep -- spec §8.5
             * @param backupDir            where a model upgrade writes its backup, null = nowhere
             */
            public record Operations(String dbMigrate, boolean dbResilience, long auditWormRetentionMillis,
                                     long retentionIntervalMillis, int retentionKeepVersions,
                                     boolean adminConsole, boolean encryptionAtRest, List<String> tenants,
                                     String retentionArchiveDir, CachingProviderFactory.Settings caching,
                                     Tunables tunables, SoftConflicts softConflicts, String backupDir) {

                /** The shape before a model upgrade had somewhere to put its backup. */
                public Operations(String dbMigrate, boolean dbResilience, long auditWormRetentionMillis,
                                  long retentionIntervalMillis, int retentionKeepVersions,
                                  boolean adminConsole, boolean encryptionAtRest, List<String> tenants,
                                  String retentionArchiveDir, CachingProviderFactory.Settings caching,
                                  Tunables tunables, SoftConflicts softConflicts) {
                    this(dbMigrate, dbResilience, auditWormRetentionMillis, retentionIntervalMillis,
                            retentionKeepVersions, adminConsole, encryptionAtRest, tenants, retentionArchiveDir,
                            caching, tunables, softConflicts, null);
                }

                /**
                 * <b>The settings that had a {@code withX} builder and no config key.</b> Each was a real knob on
                 * a shipped component, reachable only by an embedder that constructed the component itself — so
                 * for anyone deploying the server they were constants wearing the shape of settings. They were
                 * declared, with reasons, as {@code UNTUNED} in {@code CompositionSurfaceTest}; this record is
                 * those decisions taken, and the declarations are gone.
                 *
                 * <p>Grouped rather than added to {@link Operations} field by field for the reason that record
                 * already exists: every widening breaks construction sites that predate it, and six more
                 * components would be six more compatibility overloads.
                 *
                 * <p>{@code reauthorizationIntervalMillis} drives <em>both</em> the SSE stream gate and the
                 * presence socket gate on purpose. They answer the same question for two transports, and an
                 * operator who tightened one and left the other would have tightened nothing.
                 *
                 * @param drainTimeoutSeconds  shutdown's wait for in-flight requests, 0 = sever at once -- PROD-04
                 * @param maxEventStreams      concurrent SSE follower budget on this node -- PROD-14
                 * @param reauthorizationIntervalMillis  how often an open stream/socket re-checks authorization
                 * @param campaignLeaseMillis  a node's claim on a campaign between checkpoints -- PROD-11
                 * @param campaignMaxAttempts  tries per campaign item, 1 try + N-1 retries -- PROD-11
                 * @param reencodeOnRead       rewrite an old-format version when a read finds one -- PROD-01
                 * @param maxRequestBytes      largest body the binary RPC port decodes -- see EmbeddedServerPolicy
                 * @param syncLockLeaseMillis  how long a granted sync lock runs before another owner may break it
                 *                             open -- the time a project stays blocked by a client that died
                 *                             mid-sync. See LockManager.DEFAULT_LEASE_MILLIS for the trade; it is
                 *                             not sized to how long a sync takes (a measured p95 hold is 1 ms) but
                 *                             to how long the slowest legitimate hold might be, since expiring
                 *                             under a live holder breaks the mutual exclusion sync exists for.
                 * @param maxImportBytes     largest history bundle the JSON port's importHistoryBinary reads --
                 *                             see RepositoryHttpServer.maxImportBytes
                 * @param commitTokenRetentionMillis  how long a commit is known again by its token, 0 = until its project
                 *                             is deleted -- spec 14.3
                 */
                public record Tunables(int drainTimeoutSeconds, int maxEventStreams,
                                       long reauthorizationIntervalMillis, long campaignLeaseMillis,
                                       int campaignMaxAttempts, boolean reencodeOnRead,
                                       long maxRequestBytes, long syncLockLeaseMillis, long maxImportBytes,
                                       long commitTokenRetentionMillis) {

                    /** The default of {@code vellum.commit.token-retention}: 30 days. */
                    public static final long DEFAULT_COMMIT_TOKEN_RETENTION_MILLIS =
                            java.time.Duration.ofDays(30).toMillis();

                    /** Every component's own default, so an embedder that names none is unaffected. */
                    public static Tunables defaults() {
                        return new Tunables(0, 256, 20_000L, 30_000L, 3, false,
                                EmbeddedServerPolicy.DEFAULT_MAX_REQUEST_BYTES,
                                LockManager.DEFAULT_LEASE_MILLIS, RepositoryHttpServer.DEFAULT_MAX_IMPORT_BYTES);
                    }

                    /** The shape before commit tokens had a limit; it takes the documented default. */
                    public Tunables(int drainTimeoutSeconds, int maxEventStreams,
                                    long reauthorizationIntervalMillis, long campaignLeaseMillis,
                                    int campaignMaxAttempts, boolean reencodeOnRead, long maxRequestBytes,
                                    long syncLockLeaseMillis, long maxImportBytes) {
                        this(drainTimeoutSeconds, maxEventStreams, reauthorizationIntervalMillis,
                                campaignLeaseMillis, campaignMaxAttempts, reencodeOnRead, maxRequestBytes,
                                syncLockLeaseMillis, maxImportBytes, DEFAULT_COMMIT_TOKEN_RETENTION_MILLIS);
                    }

                    /** The shape before the history-import ceiling got a key; it takes the documented default. */
                    public Tunables(int drainTimeoutSeconds, int maxEventStreams,
                                    long reauthorizationIntervalMillis, long campaignLeaseMillis,
                                    int campaignMaxAttempts, boolean reencodeOnRead, long maxRequestBytes,
                                    long syncLockLeaseMillis) {
                        this(drainTimeoutSeconds, maxEventStreams, reauthorizationIntervalMillis,
                                campaignLeaseMillis, campaignMaxAttempts, reencodeOnRead, maxRequestBytes,
                                syncLockLeaseMillis, RepositoryHttpServer.DEFAULT_MAX_IMPORT_BYTES);
                    }

                    /** The shape before the sync-lock lease got a key; it takes the documented default. */
                    public Tunables(int drainTimeoutSeconds, int maxEventStreams,
                                    long reauthorizationIntervalMillis, long campaignLeaseMillis,
                                    int campaignMaxAttempts, boolean reencodeOnRead, long maxRequestBytes) {
                        this(drainTimeoutSeconds, maxEventStreams, reauthorizationIntervalMillis,
                                campaignLeaseMillis, campaignMaxAttempts, reencodeOnRead, maxRequestBytes,
                                LockManager.DEFAULT_LEASE_MILLIS);
                    }

                    /** The shape before the RPC body ceiling got a key; it takes the documented default. */
                    public Tunables(int drainTimeoutSeconds, int maxEventStreams,
                                    long reauthorizationIntervalMillis, long campaignLeaseMillis,
                                    int campaignMaxAttempts, boolean reencodeOnRead) {
                        this(drainTimeoutSeconds, maxEventStreams, reauthorizationIntervalMillis,
                                campaignLeaseMillis, campaignMaxAttempts, reencodeOnRead,
                                EmbeddedServerPolicy.DEFAULT_MAX_REQUEST_BYTES,
                                LockManager.DEFAULT_LEASE_MILLIS);
                    }
                }

                /**
                 * <b>The scheduled model-integrity sweep (spec §8.5), and the policy it needs to mean anything.</b>
                 *
                 * <h2>Why containment features are configured here rather than read from the metamodel</h2>
                 * Two of the four integrity constraints — {@code single-container} and {@code containment-acyclic}
                 * — take a {@code ContainmentPolicy}, which says which feature names hold parent→child edges.
                 * The authoritative answer is {@code EReference.isContainment()}, and the server cannot ask it:
                 * a project's metamodel is stored as <b>opaque {@code .ecore} bytes</b> (ADR 0008, Option B(i)),
                 * deliberately, so that only {@code repository-clientkit-emf} depends on EMF. Parsing them here
                 * would put EMF in the server to answer one predicate.
                 *
                 * <p>So the feature names are declared by the operator, which is the same shape
                 * {@code ContainmentFragmentingStrategy} already took ({@code Set<String>} injected) before
                 * {@code ContainmentPolicy} existed. The cost is honest and worth stating: <b>a wrong or empty
                 * declaration makes those two constraints silently inert rather than wrong</b> — they install,
                 * walk no edges and report nothing. That is why {@code containmentFeatures} being empty is
                 * reported at boot rather than treated as a configured choice.
                 *
                 * <h2>What the interval buys, and why zero is the default</h2>
                 * The check is global and expensive — it materializes a branch head per project — which is the
                 * reason §8.5 puts it on the server and off the commit path in the first place. Zero means no
                 * sweep, matching {@code retentionIntervalMillis}: a node that was never told to run a periodic
                 * job does not acquire one by upgrading. The on-demand admin call works either way.
                 *
                 * @param intervalMillis      sweep period, 0 = no scheduled sweep (the on-demand call still works)
                 * @param containmentFeatures feature names holding containment, for the two constraints that
                 *                            need a policy; empty ⇒ those two are installed and inert
                 */
                public record SoftConflicts(long intervalMillis, List<String> containmentFeatures) {

                    public SoftConflicts {
                        containmentFeatures = containmentFeatures == null
                                ? List.of() : List.copyOf(containmentFeatures);
                    }

                    /** No sweep, no declared containment — the shape of a node that was told nothing. */
                    public static SoftConflicts defaults() {
                        return new SoftConflicts(0L, List.of());
                    }
                }

                public Operations {
                    tenants = tenants == null ? List.of() : List.copyOf(tenants);
                    caching = caching == null ? CachingProviderFactory.Settings.defaults() : caching;
                    tunables = tunables == null ? Tunables.defaults() : tunables;
                    softConflicts = softConflicts == null ? SoftConflicts.defaults() : softConflicts;
                }

                /** The shape before the soft-conflict sweep got keys; it takes the no-sweep default. */
                public Operations(String dbMigrate, boolean dbResilience, long auditWormRetentionMillis,
                                  long retentionIntervalMillis, int retentionKeepVersions,
                                  boolean adminConsole, boolean encryptionAtRest, List<String> tenants,
                                  String retentionArchiveDir, CachingProviderFactory.Settings caching,
                                  Tunables tunables) {
                    this(dbMigrate, dbResilience, auditWormRetentionMillis, retentionIntervalMillis,
                            retentionKeepVersions, adminConsole, encryptionAtRest, tenants, retentionArchiveDir,
                            caching, tunables, SoftConflicts.defaults());
                }

                /**
                 * Migrations on, DB resilience on, no WORM chain, no scheduled retention sweep, no console, no
                 * encryption at rest, no provisioned tenants beyond the default, and no soft-conflict sweep.
                 */
                public static Operations defaults() {
                    return new Operations("migrate", true, 0L, 0L, 50, false, false, List.of(), null,
                            CachingProviderFactory.Settings.defaults(), Tunables.defaults());
                }

                /** The shape before the untuned settings got keys; they take their components' defaults. */
                public Operations(String dbMigrate, boolean dbResilience, long auditWormRetentionMillis,
                                  long retentionIntervalMillis, int retentionKeepVersions,
                                  boolean adminConsole, boolean encryptionAtRest, List<String> tenants,
                                  String retentionArchiveDir, CachingProviderFactory.Settings caching) {
                    this(dbMigrate, dbResilience, auditWormRetentionMillis, retentionIntervalMillis,
                            retentionKeepVersions, adminConsole, encryptionAtRest, tenants, retentionArchiveDir,
                            caching, Tunables.defaults());
                }

                /** The shape before encryption at rest and tenant provisioning were wired. */
                public Operations(String dbMigrate, boolean dbResilience, long auditWormRetentionMillis,
                                  long retentionIntervalMillis, int retentionKeepVersions,
                                  boolean adminConsole) {
                    this(dbMigrate, dbResilience, auditWormRetentionMillis, retentionIntervalMillis,
                            retentionKeepVersions, adminConsole, false, List.of(), null,
                            CachingProviderFactory.Settings.defaults(), Tunables.defaults());
                }

                /** The shape before the retention archive had a destination and every prune discarded. */
                public Operations(String dbMigrate, boolean dbResilience, long auditWormRetentionMillis,
                                  long retentionIntervalMillis, int retentionKeepVersions,
                                  boolean adminConsole, boolean encryptionAtRest, List<String> tenants) {
                    this(dbMigrate, dbResilience, auditWormRetentionMillis, retentionIntervalMillis,
                            retentionKeepVersions, adminConsole, encryptionAtRest, tenants, null,
                            CachingProviderFactory.Settings.defaults(), Tunables.defaults());
                }
            }

            public Tuning {
                allowedOrigins = allowedOrigins == null ? List.of() : List.copyOf(allowedOrigins);
                operations = operations == null ? Operations.defaults() : operations;
            }

            /**
             * The shape before the speculation channel existed, with it off.
             *
             * <p>Off is the only defensible default for a new overload here: this is the channel that fans out
             * <em>uncommitted model content</em>, and an embedder that was built before it existed cannot have
             * decided to want that. The same reasoning as the two overloads below, with more at stake.
             */
            public Tuning(Integer rateLimitMax, long rateLimitWindowMillis, Integer admissionMaxConcurrent,
                          String logLevel, int tracingSampleRate, String httpProvider, long requestTimeoutMillis,
                          boolean eventsEnabled, boolean presenceEnabled, String presenceRelay,
                          List<String> allowedOrigins, String uiDir, String blobDir,
                          String region, String tenantRegions, String projectTenants,
                          Operations operations) {
                this(rateLimitMax, rateLimitWindowMillis, admissionMaxConcurrent, logLevel, tracingSampleRate,
                        httpProvider, requestTimeoutMillis, eventsEnabled, presenceEnabled, presenceRelay,
                        false, allowedOrigins, uiDir, blobDir, region, tenantRegions, projectTenants, operations);
            }

            /**
             * The shape before the operational controls were wired. Same reason as the residency overload below:
             * an embedder that built a {@code Tuning} before this component existed must keep compiling, and it
             * gets the documented defaults.
             */
            public Tuning(Integer rateLimitMax, long rateLimitWindowMillis, Integer admissionMaxConcurrent,
                          String logLevel, int tracingSampleRate, String httpProvider, long requestTimeoutMillis,
                          boolean eventsEnabled, boolean presenceEnabled, String presenceRelay,
                          List<String> allowedOrigins, String uiDir, String blobDir,
                          String region, String tenantRegions, String projectTenants) {
                this(rateLimitMax, rateLimitWindowMillis, admissionMaxConcurrent, logLevel, tracingSampleRate,
                        httpProvider, requestTimeoutMillis, eventsEnabled, presenceEnabled, presenceRelay,
                        false, allowedOrigins, uiDir, blobDir, region, tenantRegions, projectTenants,
                        Operations.defaults());
            }

            /**
             * The shape before data residency was added, with enforcement off. An optional control should not
             * break the construction sites that predate it — widening the record alone did, which one launcher
             * test caught immediately and any embedder would have caught later.
             */
            public Tuning(Integer rateLimitMax, long rateLimitWindowMillis, Integer admissionMaxConcurrent,
                          String logLevel, int tracingSampleRate, String httpProvider, long requestTimeoutMillis,
                          boolean eventsEnabled, boolean presenceEnabled, String presenceRelay,
                          List<String> allowedOrigins, String uiDir, String blobDir) {
                this(rateLimitMax, rateLimitWindowMillis, admissionMaxConcurrent, logLevel, tracingSampleRate,
                        httpProvider, requestTimeoutMillis, eventsEnabled, presenceEnabled, presenceRelay,
                        allowedOrigins, uiDir, blobDir, null, null, null);
            }
            /**
             * No overload protection wired; log level at the default; tracing off; {@code auto} HTTP provider (Jetty
             * when on the classpath, else the JDK host); 30s timeout; version-event SSE off (opt in with
             * {@code vellum.events.enabled=true} so clients auto-update on commit); presence off (opt in with
             * {@code vellum.presence.enabled=true}, requires the jetty provider); presence fan-out node-local
             * ({@code vellum.presence.relay=jdbc} for fleet-wide over the shared DB); speculation off (opt in with
             * {@code vellum.speculation.enabled=true}, independently of presence because it is the one push channel
             * that carries uncommitted model content); no static UI; and no blob
             * store, so the attachment endpoints are not routed (opt in with {@code vellum.blob.dir=<path>}).
             */
            public static Tuning none() {
                return new Tuning(null, 1_000, null, "INFO", 0, HTTP_PROVIDER_AUTO, 30_000, false, false, "none",
                        false, List.of(), null, null, null, null, null, Operations.defaults());
            }
        }

        public Config {
            if (repositoryPort < 0 || adminPort < 0) {
                throw new IllegalArgumentException("ports must be >= 0 (0 selects an ephemeral port)");
            }
            if (repositoryPort != 0 && repositoryPort == adminPort) {
                throw new IllegalArgumentException("repository and admin ports must differ: " + repositoryPort);
            }
            // The Hessian port is opt-in: a negative value disables it; 0 is an ephemeral bind; a fixed port
            // must not collide with the other two.
            if (hessianPort > 0 && (hessianPort == repositoryPort || hessianPort == adminPort)) {
                throw new IllegalArgumentException("hessian port must differ from the repository and admin ports: "
                        + hessianPort);
            }
            if (users == null || users.isEmpty()) {
                throw new IllegalArgumentException("at least one user must be configured");
            }
            if (snapshotInterval < 1) {
                throw new IllegalArgumentException("snapshotInterval must be >= 1: " + snapshotInterval);
            }
            if (workerThreads < 1) {
                throw new IllegalArgumentException("workerThreads must be >= 1: " + workerThreads);
            }
            if (jdbcPoolSize < 0) {
                throw new IllegalArgumentException("jdbcPoolSize must be >= 0 (0 disables pooling): " + jdbcPoolSize);
            }
            users = Map.copyOf(users);
            operators = Set.copyOf(operators == null ? Set.of() : operators);
            auth = auth == null ? Auth.memory() : auth;
            tuning = tuning == null ? Tuning.none() : tuning;
        }

        /**
         * The authentication provider selection (spec §10), seeded from {@code vellum.auth.*}. {@code MEMORY}
         * authenticates against the built-in {@link Config#users() users} map — the development default;
         * {@code LDAP} binds each login against a directory through
         * {@link com.humanfactor.emf.repository.security.server.LdapAuthenticationStrategy LdapAuthenticationStrategy}
         * over {@link com.humanfactor.emf.repository.security.server.JndiDirectoryBinder JndiDirectoryBinder};
         * {@code OIDC} verifies an identity-provider-issued JWT bearer token offline through
         * {@link com.humanfactor.emf.repository.security.server.JwtBearerAuthenticationStrategy JwtBearerAuthenticationStrategy}
         * against the IdP's JWKS ({@link com.humanfactor.emf.repository.security.server.HttpJwkSource HttpJwkSource});
         * {@code LOCAL} makes Vellum its own username/password identity provider through
         * {@link com.humanfactor.emf.repository.security.server.LocalPasswordAuthenticationStrategy LocalPasswordAuthenticationStrategy}
         * over a {@link com.humanfactor.emf.repository.security.CredentialStore CredentialStore}, hashing with
         * PBKDF2 ({@code local*}: work factor, optional pepper, optional one-time bootstrap admin).
         * Each provider's required keys ({@code ldap*}: URL + {@code {0}} DN pattern; {@code oidc*}: issuer,
         * audience, JWKS URI; {@code local*}: a sane iteration floor) are validated here, so a misconfiguration
         * fails at boot rather than at the first login. All four ship in this module and are selected directly; a
         * provider shipped in another module would plug in through its own SPI, as the Hessian transport does
         * (ADR&nbsp;0001).
         */
        public record Auth(List<Provider> providers, String ldapUrl, String ldapDnPattern,
                           String oidcIssuer, String oidcAudience, String oidcJwksUri, String oidcUsernameClaim,
                           int localIterations, String localPepper, String localBootstrapUsername,
                           String localBootstrapPassword, int localMaxLoginFailures, int localLockoutSeconds,
                           int localMinPasswordLength, String localPasswordDenylist) {

            /** The built-in authentication providers selectable through {@code vellum.auth.provider}. */
            public enum Provider { MEMORY, LDAP, OIDC, LOCAL }

            public Auth {
                providers = providers == null || providers.isEmpty()
                        ? List.of(Provider.MEMORY) : List.copyOf(providers);
                // Each provider named in the chain (primary or break-glass fallback) must have its own keys present.
                for (Provider provider : providers) {
                    if (provider == Provider.LDAP) {
                        if (ldapUrl == null || ldapUrl.isBlank()) {
                            throw new IllegalArgumentException(
                                    "vellum.auth.ldap.url is required when vellum.auth.provider includes ldap");
                        }
                        if (ldapDnPattern == null || ldapDnPattern.isBlank()) {
                            throw new IllegalArgumentException(
                                    "vellum.auth.ldap.dn-pattern is required when vellum.auth.provider includes ldap");
                        }
                        if (!ldapDnPattern.contains("{0}")) {
                            throw new IllegalArgumentException(
                                    "vellum.auth.ldap.dn-pattern must contain the {0} username placeholder: "
                                            + ldapDnPattern);
                        }
                    }
                    if (provider == Provider.OIDC) {
                        if (oidcIssuer == null || oidcIssuer.isBlank()) {
                            throw new IllegalArgumentException(
                                    "vellum.auth.oidc.issuer is required when vellum.auth.provider includes oidc");
                        }
                        if (oidcAudience == null || oidcAudience.isBlank()) {
                            throw new IllegalArgumentException(
                                    "vellum.auth.oidc.audience is required when vellum.auth.provider includes oidc");
                        }
                        if (oidcJwksUri == null || oidcJwksUri.isBlank()) {
                            throw new IllegalArgumentException(
                                    "vellum.auth.oidc.jwks-uri is required when vellum.auth.provider includes oidc");
                        }
                    }
                    if (provider == Provider.LOCAL) {
                        if (localIterations < MIN_PBKDF2_ITERATIONS) {
                            throw new IllegalArgumentException(
                                    "vellum.auth.local.pbkdf2-iterations must be >= " + MIN_PBKDF2_ITERATIONS
                                            + " when vellum.auth.provider includes local: " + localIterations);
                        }
                        if (localMaxLoginFailures < 0) {
                            throw new IllegalArgumentException(
                                    "vellum.auth.local.max-login-failures must be >= 0: " + localMaxLoginFailures);
                        }
                        if (localMinPasswordLength < 0) {
                            throw new IllegalArgumentException(
                                    "vellum.auth.local.min-password-length must be >= 0: " + localMinPasswordLength);
                        }
                    }
                }
            }

            /** The primary provider — the first tried, and the sole provider in a single-provider config. */
            public Provider provider() {
                return providers.get(0);
            }

            /** The development default: authenticate against the in-memory {@code vellum.users} map. */
            public static Auth memory() {
                return new Auth(List.of(Provider.MEMORY), null, null, null, null, null, null, 0, null, null, null,
                        0, 60, 0, null);
            }
        }

        /** True when this node joins a shared-database fleet rather than running standalone in memory. */
        public boolean isFleet() {
            return jdbcUrl != null && !jdbcUrl.isBlank();
        }

        /**
         * True when the legacy Hessian binary-RPC port is enabled — a non-negative {@code vellum.hessian.port}
         * ({@code 0} for an ephemeral bind, a positive value for a fixed one). A negative value (the default when
         * the key is absent) leaves it off.
         */
        public boolean isHessian() {
            return hessianPort >= 0;
        }

        /** True when the Hessian port is configured for HTTPS (its own keystore is set). */
        public boolean isHessianTls() {
            return hessianTlsKeystore != null && !hessianTlsKeystore.isBlank();
        }

        /** True when the admin port is configured for HTTPS (a keystore is set). */
        public boolean isAdminTls() {
            return adminTlsKeystore != null && !adminTlsKeystore.isBlank();
        }

        /** True when the repository (client-facing) port is configured for HTTPS (a keystore is set). */
        public boolean isRepositoryTls() {
            return repositoryTlsKeystore != null && !repositoryTlsKeystore.isBlank();
        }

        /**
         * Reads a {@link Config} from the environment through the validated, layered
         * {@link com.humanfactor.emf.repository.config.Config} facade keyed by {@link VellumConfigKeys} — the
         * single, documented source of truth ({@code docs/config-reference.md}). Every {@code vellum.*} key maps
         * to its {@code VELLUM_*} environment variable ({@code vellum.repository.port} → {@code VELLUM_REPOSITORY_PORT});
         * passwords additionally resolve through the {@code SecretsProvider} ({@code VELLUM_SECRET_DB_PASSWORD}).
         * Development defaults ({@code admin:admin}, ports 8080/8081, standalone in-memory when no
         * {@code vellum.db.url}) let it boot with no configuration.
         */
        public static Config fromEnvironment() {
            return fromEnvironment(System.getenv());
        }

        /** As {@link #fromEnvironment()} but reading from an explicit map — the testable core. */
        public static Config fromEnvironment(Map<String, String> env) {
            return from(com.humanfactor.emf.repository.config.Config.of(ConfigSource.env(env))
                    .withSecrets(SecretsProvider.env(env)));
        }

        /**
         * Builds a launch config from the validated {@link com.humanfactor.emf.repository.config.Config} — the
         * production path, so ports, worker threads, pool size, quotas, and TLS are all typed, boot-validated
         * {@code vellum.*} keys ({@link VellumConfigKeys}) rather than ad-hoc env reads. Passwords resolve as
         * secrets when supplied that way, else as a plain config value (dev / simple deployments).
         */
        public static Config from(com.humanfactor.emf.repository.config.Config cfg) {
            Map<String, String> users = parseUsers(cfg.get(VellumConfigKeys.USERS, "admin:admin"));
            String operatorsRaw = cfg.find(VellumConfigKeys.OPERATORS).orElse(null);
            Set<String> operators = operatorsRaw == null || operatorsRaw.isBlank()
                    ? Set.of(users.keySet().iterator().next())
                    : names(operatorsRaw);
            Auth auth = parseAuth(cfg);
            Integer rateLimitMax = cfg.find(VellumConfigKeys.RATE_LIMIT_MAX).map(Integer::parseInt).orElse(null);
            long rateLimitWindowMillis =
                    cfg.getDuration(VellumConfigKeys.RATE_LIMIT_WINDOW, java.time.Duration.ofSeconds(1)).toMillis();
            Integer admissionMaxConcurrent =
                    cfg.find(VellumConfigKeys.ADMISSION_MAX_CONCURRENT).map(Integer::parseInt).orElse(null);
            String logLevel = cfg.get(VellumConfigKeys.LOG_LEVEL, "INFO");
            int tracingSampleRate = cfg.getInt(VellumConfigKeys.TRACING_SAMPLE_RATE, 0);
            String httpProvider = cfg.get(VellumConfigKeys.HTTP_PROVIDER, HTTP_PROVIDER_AUTO);
            long requestTimeoutMillis =
                    cfg.getDuration(VellumConfigKeys.REQUEST_TIMEOUT, java.time.Duration.ofSeconds(30)).toMillis();
            boolean eventsEnabled = cfg.getBoolean(VellumConfigKeys.EVENTS_ENABLED, false);
            boolean presenceEnabled = cfg.getBoolean(VellumConfigKeys.PRESENCE_ENABLED, false);
            String presenceRelay = cfg.get(VellumConfigKeys.PRESENCE_RELAY, "none");
            boolean speculationEnabled = cfg.getBoolean(VellumConfigKeys.SPECULATION_ENABLED, false);
            List<String> allowedOrigins = cfg.find(VellumConfigKeys.ALLOWED_ORIGINS)
                    .filter(s -> !s.isBlank())
                    .map(s -> java.util.Arrays.stream(s.split(","))
                            .map(String::trim)
                            .filter(o -> !o.isEmpty())
                            .toList())
                    .orElse(List.of());
            String uiDir = cfg.find(VellumConfigKeys.UI_DIR).filter(s -> !s.isBlank()).orElse(null);
            String blobDir = cfg.find(VellumConfigKeys.BLOB_DIR).filter(s -> !s.isBlank()).orElse(null);
            Tuning tuning = new Tuning(rateLimitMax, rateLimitWindowMillis, admissionMaxConcurrent, logLevel,
                    tracingSampleRate, httpProvider, requestTimeoutMillis, eventsEnabled, presenceEnabled,
                    presenceRelay, speculationEnabled, allowedOrigins, uiDir, blobDir,
                    cfg.find(VellumConfigKeys.GOVERNANCE_REGION).filter(v -> !v.isBlank()).orElse(null),
                    cfg.find(VellumConfigKeys.GOVERNANCE_TENANT_REGIONS).orElse(null),
                    cfg.find(VellumConfigKeys.GOVERNANCE_PROJECT_TENANTS).orElse(null),
                    new Tuning.Operations(
                            cfg.get(VellumConfigKeys.DB_MIGRATE, "migrate"),
                            cfg.getBoolean(VellumConfigKeys.DB_RESILIENCE, true),
                            cfg.find(VellumConfigKeys.AUDIT_WORM_RETENTION).filter(v -> !v.isBlank())
                                    .map(v -> cfg.getDuration(VellumConfigKeys.AUDIT_WORM_RETENTION,
                                            java.time.Duration.ZERO).toMillis())
                                    .orElse(0L),
                            cfg.find(VellumConfigKeys.RETENTION_INTERVAL).filter(v -> !v.isBlank())
                                    .map(v -> cfg.getDuration(VellumConfigKeys.RETENTION_INTERVAL,
                                            java.time.Duration.ZERO).toMillis())
                                    .orElse(0L),
                            cfg.getInt(VellumConfigKeys.RETENTION_KEEP_VERSIONS, 50),
                            cfg.getBoolean(VellumConfigKeys.ADMIN_CONSOLE, false),
                            cfg.getBoolean(VellumConfigKeys.ENCRYPTION_AT_REST, false),
                            cfg.find(VellumConfigKeys.TENANTS).filter(v -> !v.isBlank())
                                    .map(v -> java.util.Arrays.stream(v.split(","))
                                            .map(String::trim).filter(s -> !s.isEmpty()).toList())
                                    .orElse(List.of()),
                            cfg.find(VellumConfigKeys.RETENTION_ARCHIVE_DIR)
                                    .filter(v -> !v.isBlank()).orElse(null),
                            CachingProviderFactory.settingsFrom(cfg),
                            new Tuning.Operations.Tunables(
                                    (int) cfg.getDuration(VellumConfigKeys.DRAIN_TIMEOUT,
                                            java.time.Duration.ZERO).toSeconds(),
                                    cfg.getInt(VellumConfigKeys.EVENTS_MAX_STREAMS, 256),
                                    cfg.getDuration(VellumConfigKeys.EVENTS_REAUTHORIZATION_INTERVAL,
                                            java.time.Duration.ofSeconds(20)).toMillis(),
                                    cfg.getDuration(VellumConfigKeys.CAMPAIGN_LEASE,
                                            java.time.Duration.ofSeconds(30)).toMillis(),
                                    cfg.getInt(VellumConfigKeys.CAMPAIGN_MAX_ATTEMPTS, 3),
                                    cfg.getBoolean(VellumConfigKeys.STORE_REENCODE_ON_READ, false),
                                    cfg.getBytes(VellumConfigKeys.REQUEST_MAX_BYTES,
                                            EmbeddedServerPolicy.DEFAULT_MAX_REQUEST_BYTES),
                                    cfg.getDuration(VellumConfigKeys.SYNC_LOCK_LEASE,
                                            java.time.Duration.ofMillis(
                                                    LockManager.DEFAULT_LEASE_MILLIS)).toMillis(),
                                    cfg.getBytes(VellumConfigKeys.IMPORT_MAX_BYTES,
                                            RepositoryHttpServer.DEFAULT_MAX_IMPORT_BYTES),
                                    cfg.getDuration(VellumConfigKeys.COMMIT_TOKEN_RETENTION,
                                            java.time.Duration.ofMillis(Tuning.Operations.Tunables
                                                    .DEFAULT_COMMIT_TOKEN_RETENTION_MILLIS)).toMillis()),
                            new Tuning.Operations.SoftConflicts(
                                    cfg.find(VellumConfigKeys.SOFT_CONFLICT_INTERVAL).filter(v -> !v.isBlank())
                                            .map(v -> cfg.getDuration(VellumConfigKeys.SOFT_CONFLICT_INTERVAL,
                                                    java.time.Duration.ZERO).toMillis())
                                            .orElse(0L),
                                    cfg.find(VellumConfigKeys.SOFT_CONFLICT_CONTAINMENT).filter(v -> !v.isBlank())
                                            .map(v -> java.util.Arrays.stream(v.split(","))
                                                    .map(String::trim).filter(s -> !s.isEmpty()).toList())
                                            .orElse(List.of())),
                            cfg.find(VellumConfigKeys.BACKUP_DIR).filter(v -> !v.isBlank()).orElse(null)));
            return new Config(
                    cfg.getInt(VellumConfigKeys.REPOSITORY_PORT, 8080),
                    cfg.getInt(VellumConfigKeys.ADMIN_PORT, 8081),
                    cfg.getInt(VellumConfigKeys.HESSIAN_PORT, -1), // absent ⇒ off (opt-in, internal transport)
                    forceWritesIfRequested(cfg, cfg.find(VellumConfigKeys.DB_URL).orElse(null)),
                    cfg.find(VellumConfigKeys.DB_USER).orElse(null),
                    secretOrPlain(cfg, VellumConfigKeys.DB_PASSWORD),
                    users,
                    operators,
                    auth,
                    cfg.find(VellumConfigKeys.IDENTITY_MAX_COMMITS).map(Long::parseLong).orElse(null),
                    cfg.find(VellumConfigKeys.IDENTITY_MAX_OPERATIONS).map(Long::parseLong).orElse(null),
                    cfg.getInt(VellumConfigKeys.SNAPSHOT_INTERVAL, 5),
                    cfg.getInt(VellumConfigKeys.WORKER_THREADS, 16),
                    cfg.find(VellumConfigKeys.ADMIN_TLS_KEYSTORE).orElse(null),
                    secretOrPlain(cfg, VellumConfigKeys.ADMIN_TLS_PASSWORD),
                    cfg.find(VellumConfigKeys.REPOSITORY_TLS_KEYSTORE).orElse(null),
                    secretOrPlain(cfg, VellumConfigKeys.REPOSITORY_TLS_PASSWORD),
                    cfg.find(VellumConfigKeys.HESSIAN_TLS_KEYSTORE).orElse(null),
                    secretOrPlain(cfg, VellumConfigKeys.HESSIAN_TLS_PASSWORD),
                    cfg.getInt(VellumConfigKeys.DB_POOL_SIZE, 10),
                    secretOrPlain(cfg, VellumConfigKeys.KEYRING_MASTER),
                    tuning);
        }

        /** A password read as a {@code SecretsProvider} secret when present, else as a plain config value. */
        private static String secretOrPlain(com.humanfactor.emf.repository.config.Config cfg, String key) {
            return cfg.secrets().find(key).map(String::new).orElseGet(() -> cfg.find(key).orElse(null));
        }

        /**
         * Resolves the {@link Auth} provider selection from {@code vellum.auth.provider} (default {@code memory}) and
         * the per-provider {@code vellum.auth.*} keys. The value is an ordered, comma-separated chain — the first is
         * the primary, the rest are tried in turn (e.g. {@code ldap,local} makes the local store a break-glass admin
         * path behind the directory). An unrecognized provider name fails here with a clear message; each named
         * provider's keys are then validated by {@link Auth}.
         */
        private static Auth parseAuth(com.humanfactor.emf.repository.config.Config cfg) {
            String raw = cfg.get(VellumConfigKeys.AUTH_PROVIDER, "memory").trim();
            List<Auth.Provider> providers = new ArrayList<>();
            for (String token : raw.split("\\s*,\\s*")) {
                if (token.isBlank()) {
                    continue;
                }
                providers.add(switch (token.toLowerCase(java.util.Locale.ROOT)) {
                    case "memory" -> Auth.Provider.MEMORY;
                    case "ldap" -> Auth.Provider.LDAP;
                    case "oidc" -> Auth.Provider.OIDC;
                    case "local" -> Auth.Provider.LOCAL;
                    default -> throw new IllegalArgumentException("unknown vellum.auth.provider '" + token + "' in '"
                            + raw + "' (expected a comma-separated list of 'memory', 'ldap', 'oidc', 'local')");
                });
            }
            if (providers.isEmpty()) {
                providers.add(Auth.Provider.MEMORY);
            }
            return new Auth(providers,
                    cfg.find(VellumConfigKeys.AUTH_LDAP_URL).orElse(null),
                    cfg.find(VellumConfigKeys.AUTH_LDAP_DN_PATTERN).orElse(null),
                    cfg.find(VellumConfigKeys.AUTH_OIDC_ISSUER).orElse(null),
                    cfg.find(VellumConfigKeys.AUTH_OIDC_AUDIENCE).orElse(null),
                    cfg.find(VellumConfigKeys.AUTH_OIDC_JWKS_URI).orElse(null),
                    cfg.find(VellumConfigKeys.AUTH_OIDC_USERNAME_CLAIM).orElse(null),
                    cfg.getInt(VellumConfigKeys.AUTH_LOCAL_PBKDF2_ITERATIONS, DEFAULT_PBKDF2_ITERATIONS),
                    secretOrPlain(cfg, VellumConfigKeys.AUTH_LOCAL_PEPPER),
                    cfg.find(VellumConfigKeys.AUTH_LOCAL_BOOTSTRAP_USERNAME).orElse(null),
                    secretOrPlain(cfg, VellumConfigKeys.AUTH_LOCAL_BOOTSTRAP_PASSWORD),
                    cfg.getInt(VellumConfigKeys.AUTH_LOCAL_MAX_LOGIN_FAILURES, DEFAULT_MAX_LOGIN_FAILURES),
                    cfg.getInt(VellumConfigKeys.AUTH_LOCAL_LOCKOUT_SECONDS, 60),
                    cfg.getInt(VellumConfigKeys.AUTH_LOCAL_MIN_PASSWORD_LENGTH, 0),
                    cfg.find(VellumConfigKeys.AUTH_LOCAL_PASSWORD_DENYLIST).orElse(null));
        }

        /**
         * {@code user:password[,user:password]} into a map.
         *
         * <h2>A username given twice with two passwords is refused, where it used to be last-wins</h2>
         *
         * The same rule {@code names} and {@code parsePairs} carry, applied to the one list whose elements have
         * two halves: <b>tolerate what is unambiguous, refuse what is not.</b> An exact repeat of a whole entry
         * says one thing twice and is kept. Two passwords for one username say two different things, and the
         * map silently kept whichever came last — so an operator editing a long line and appending a rotated
         * credential got the rotation or didn't <em>depending on which side of the old entry they typed it</em>,
         * with the discarded password failing to log in and nothing saying why.
         *
         * <p><b>The message names the username and neither password.</b> A configuration error about
         * credentials is the one place where echoing the offending value — which every other refusal in this
         * class does, deliberately — would write a secret into whatever collects the boot log.
         */
        private static Map<String, String> parseUsers(String raw) {
            Map<String, String> users = new LinkedHashMap<>();
            for (String pair : raw.split("\\s*,\\s*")) {
                if (pair.isBlank()) {
                    continue;
                }
                int colon = pair.indexOf(':');
                if (colon < 0) {
                    throw new IllegalArgumentException("VELLUM_USERS entry must be user:password: " + pair);
                }
                String user = pair.substring(0, colon);
                String password = pair.substring(colon + 1);
                String existing = users.put(user, password);
                if (existing != null && !existing.equals(password)) {
                    throw new IllegalArgumentException(VellumConfigKeys.USERS + " gives '" + user
                            + "' two different passwords. Only one of them would work, and which one depends on "
                            + "the order they are written in -- so the credential an operator believes they set "
                            + "may be the one that was discarded. Write the user once (passwords are not echoed "
                            + "here)");
                }
            }
            return users;
        }
    }

    /**
     * A live two-port node. {@link #stop()} drains and shuts down both ports and releases the shared
     * resources; {@link #awaitShutdown()} blocks the caller until then. Implements {@link AutoCloseable} so it
     * can be used in a try-with-resources block (tests do this).
     */
    public static final class Node implements AutoCloseable {

        private final int repositoryPort;
        private final int adminPort;
        private final int hessianPort;
        private final AdminControlApi admin;
        private final SessionManager sessions;
        private final List<Runnable> closers; // ordered: server stops first, then resource releases
        private final SnapshotCache snapshotCache;    // null when vellum.cache.enabled=false
        private final Object shutdown = new Object();
        private volatile boolean stopped;
        private final Runnable reloadTls;

        private Node(int repositoryPort, int adminPort, int hessianPort, AdminControlApi admin,
                     SessionManager sessions, List<Runnable> closers, SnapshotCache snapshotCache,
                     Runnable reloadTls) {
            this.reloadTls = reloadTls;
            this.repositoryPort = repositoryPort;
            this.adminPort = adminPort;
            this.hessianPort = hessianPort;
            this.admin = admin;
            this.sessions = sessions;
            this.closers = closers;
            this.snapshotCache = snapshotCache;
        }

        /**
         * The operator control surface this node assembled -- the same instance the admin port fronts and the
         * console drives, wired to the same live health, jobs, quotas, audit trail and campaigns the commit path
         * uses. Exposed for embedding and for tests that need to assert what the composition root actually
         * installed, which is a question no test of a control can answer from the control's side.
         */
        /**
         * Live snapshot-cache statistics, or {@code null} when {@code vellum.cache.enabled=false}.
         *
         * <p>Exists because without it nothing outside the launcher can tell whether the cache is in the read
         * path at all. That is not a hypothetical: the first tests written for this wire asserted the cache's
         * <em>config</em> was parsed and its reads were correct, and both stayed green with the assembly
         * bypassed entirely — a cache is transparent, so behaviour alone cannot distinguish one that is
         * installed from one that is not. This is also the source a deployment exports through
         * {@code PerformanceMetrics.trackSnapshotCache}.
         */
        public CacheStatsSource cacheStats() {
            return snapshotCache == null ? null : snapshotCache.stats();
        }

        public AdminControlApi admin() {
            return admin;
        }

        /** This node's session manager, so an embedder can log in to drive {@link #admin()}. */
        public SessionManager sessions() {
            return sessions;
        }

        /** The bound repository (client-facing) port — the real port even when {@code 0} was requested. */
        public int repositoryPort() {
            return repositoryPort;
        }

        /** The bound admin (operator) port. */
        public int adminPort() {
            return adminPort;
        }

        /**
         * Re-reads every configured TLS keystore from disk and swaps it into the live connectors (PROD-12) —
         * the repository, admin and Hessian ports together, without dropping a connection or restarting.
         *
         * <p>All of them at once because a certificate is renewed on the node: rotating the ports one at a time
         * would leave a node briefly presenting two different certificates, and rotating only the ports someone
         * remembered would leave the rest serving the expired one until the next restart.
         *
         * <p>A no-op for a plaintext node — this is the embedding entry point, and an embedder that calls it
         * blindly should not have to branch on which ports carry TLS. The <em>operator</em> command is stricter:
         * it is wired only when the node has a certificate, so a rotation against a plaintext node is refused
         * rather than reported as done.
         */
        public void reloadTls() {
            reloadTls.run();
        }

        /** The bound Hessian RPC port, or {@code -1} when the Hessian transport is not enabled. */
        public int hessianPort() {
            return hessianPort;
        }

        /** Stops both ports and releases shared resources, in order; idempotent. */
        public void stop() {
            synchronized (shutdown) {
                if (stopped) {
                    return;
                }
                stopped = true;
                for (Runnable closer : closers) {
                    try {
                        closer.run();
                    } catch (RuntimeException ignored) {
                        // best-effort shutdown; keep releasing the rest
                    }
                }
                shutdown.notifyAll();
            }
        }

        /** Blocks until {@link #stop()} is called (e.g. by the shutdown hook). */
        public void awaitShutdown() throws InterruptedException {
            synchronized (shutdown) {
                while (!stopped) {
                    shutdown.wait();
                }
            }
        }

        @Override
        public void close() {
            stop();
        }
    }

    /**
     * Assembles and starts a node from {@code config}, returning the live two-port {@link Node}. When the
     * config names a JDBC URL the node is a fleet member over a {@link PooledDataSource} (a bounded connection
     * pool of {@code jdbcPoolSize}, or an unpooled {@link DriverManagerDataSource} when the size is 0);
     * otherwise it runs standalone in memory. The launcher owns and closes this datasource on {@link Node#stop()}.
     */
    public static Node launch(Config config) {
        DataSource ds = config.isFleet() ? buildDataSource(config) : null;
        return launchWith(config, ds, ds != null); // the launcher owns the datasource it built
    }

    /**
     * Assembles and starts a node against a caller-supplied {@code dataSource} — the embedding path a real
     * deployment uses to hand in its own pooled datasource (HikariCP, the app server's pool) instead of the
     * launcher's built-in {@link PooledDataSource}. A non-null datasource makes the node a fleet member
     * regardless of {@code config.jdbcUrl}; a null one runs it standalone in memory. Authorization follows the
     * datasource too: a fleet gets a {@link JdbcAclStore}-backed ACL (shared across nodes), a standalone node
     * the in-memory ACL. The caller owns the datasource's lifecycle — {@link Node#stop()} does not close it.
     */
    public static Node launch(Config config, DataSource ds) {
        return launchWith(config, ds, false); // the caller owns the datasource
    }

    private static Node launchWith(Config config, DataSource ds, boolean ownsDataSource) {
        DataSource guarded = guard(ds, config);
        // One ACL store, shared by the enforcing authorization strategy and the operator ACL-admin surface —
        // durable/fleet-wide over a datasource, node-local in memory otherwise.
        AclStore aclStore = guarded != null ? new JdbcAclStore(guarded) : new InMemoryAclStore();
        return launch(config, guarded, new AclAuthorizationStrategy(aclStore), aclStore, ownsDataSource);
    }

    /**
     * A keyring whose {@code shred} also evicts that tenant's projects from the snapshot cache.
     *
     * <p><b>Wiring the cache created a hole in the crypto-shred.</b> The cache holds <em>decoded</em> versions,
     * so with encryption at rest on the database holds ciphertext and the cache holds the plaintext behind it.
     * Destroying the tenant's key makes the store unreadable and leaves the cache serving that tenant's history
     * from memory until eviction or restart — a plaintext copy outside the reach of the erasure PROD-10 claims.
     * {@code CryptoShredTest} caught it the moment the cache was wired, which is the whole reason that test
     * asserts on a read rather than on the key being gone.
     *
     * <p>Eviction is per project and coarse by design: a shred is rare and correctness beats hit rate.
     */
    private static TenantKeyring shreddingKeyring(TenantKeyring delegate,
                                                  java.util.concurrent.atomic.AtomicReference<SnapshotCache> cache,
                                                  PersistenceProvider provider,
                                                  java.util.function.Function<String, String> tenantOfProject) {
        return new TenantKeyring() {
            @Override
            public com.humanfactor.emf.repository.crypto.PayloadCipher cipherFor(String tenant) {
                return delegate.cipherFor(tenant);
            }

            @Override
            public void shred(String tenant) {
                delegate.shred(tenant);
                SnapshotCache live = cache.get();
                if (live != null) {
                    for (String projectId : provider.projectIds()) {
                        if (tenant.equals(tenantOfProject.apply(projectId))) {
                            live.invalidateProject(projectId);
                        }
                    }
                }
            }
        };
    }

    /**
     * Wraps the datasource in retry + a circuit breaker (PROD-12) unless {@code vellum.db.resilience=false}.
     *
     * <p>Called from each public entry point rather than from the private assembly, because the ACL store is
     * built one frame earlier than that — so wrapping inside the assembly left {@code JdbcAclStore}, and only
     * it, drawing from the raw pool. The comment there said "every {@code Jdbc*} store draws from the guarded
     * one" and it was not true of the first one constructed. An integration test that injected a transient
     * failure at boot caught it; nothing structural would have, since the wrap was present and looked right.
     */
    private static DataSource guard(DataSource ds, Config config) {
        return ds != null && config.tuning().operations().dbResilience() ? new ResilientDataSource(ds) : ds;
    }

    /**
     * As {@link #launch(Config, DataSource)} but with a caller-supplied {@link AuthorizationStrategy} — for a
     * deployment whose authorization lives in its own system (an external policy service, LDAP groups) rather
     * than the repository database. The datasource-driven overload already shares the ACL fleet-wide via
     * {@link JdbcAclStore}; use this only to override that with a different authorization backend. The built-in
     * ACL-admin surface is off in this mode (the deployment administers its own authorization).
     */
    public static Node launch(Config config, DataSource ds, AuthorizationStrategy authorization) {
        return launch(config, guard(ds, config), authorization, null, false);
    }

    private static Node launch(Config config, DataSource ds, AuthorizationStrategy authorization, AclStore aclStore,
                               boolean ownsDataSource) {
        List<Runnable> closers = new ArrayList<>();
        Config.Tuning.Operations ops = config.tuning().operations();

        // `ds` arrives already wrapped in retry + circuit breaker by guard(), so every Jdbc* store below draws
        // from the guarded one — including the ACL store, which is built by the caller a frame up.
        if (ownsDataSource && ds instanceof AutoCloseable closeable) {
            closers.add(() -> closeQuietly(closeable)); // the launcher built the pool; close it on shutdown
        }

        // Schema migrations (PROD-02), before any store touches a table. The migrator is the single source of
        // truth for the schema; the per-store CREATE TABLE IF NOT EXISTS that predates it stays idempotent and
        // harmless behind it, but the ledger now records what version this database is at, and a node whose
        // build is older than the schema refuses to run rather than corrupt it.
        if (ds != null) {
            migrateSchema(ds, ops.dbMigrate());
        }

        // Authentication seam + sessions (shared in the DB for a fleet, so a login works on any node). The
        // strategy is selected by vellum.auth.provider; the local provider shares the fleet datasource too, so
        // its credential store resolves on every node like sessions and ACLs do. For local we build the
        // credential store + hasher once here so the same instances back both the login strategy and the
        // operator user-admin surface.
        LocalComponents local = config.auth().providers().contains(Config.Auth.Provider.LOCAL)
                ? localComponents(config.auth(), ds) : null;
        AuthenticationStrategy auth = authenticationStrategy(config, ds, local);
        SessionManager sessions = ds != null
                ? new SessionManager(auth, new JdbcSessionStore(ds))
                : new SessionManager(auth);

        // Project -> tenant, the one mapping residency, encryption at rest and the tenant lifecycle all
        // resolve through, so a project cannot be in one tenant for one control and another for the next.
        Map<String, String> projectTenants =
                parsePairs(VellumConfigKeys.GOVERNANCE_PROJECT_TENANTS, config.tuning().projectTenants());
        java.util.function.Function<String, String> tenantOfProject =
                projectId -> projectTenants.getOrDefault(projectId, SingleTenantResolver.DEFAULT_TENANT);

        // The tenant keyring (PROD-10). Keys are derived from the master secret and a per-tenant salt, so they
        // survive a restart and a crypto-shred destroys them for good -- see DerivedTenantKeyring for why both
        // halves are needed and why every keyring that came before had neither. Built only when a master
        // secret is configured; without one there is no keyring and no crypto-shred.
        TenantKeySalts keySalts = ds != null ? new JdbcTenantKeySalts(ds) : new InMemoryTenantKeySalts();
        String master = config.keyringMaster();
        TenantKeyring derivedKeyring = master == null || master.isBlank() ? null
                : new DerivedTenantKeyring(master.getBytes(StandardCharsets.UTF_8), keySalts);

        // ...guarded by retry + a circuit breaker (PROD-12's keyring half, the counterpart to
        // ResilientDataSource). Key acquisition is idempotent, so a reachability blip in the salt store or in
        // whatever HSM sits behind this seam is ridden out rather than surfacing as a failed checkout; a
        // sustained outage opens the breaker and fails fast on its own circuit, not the database's. Crypto
        // stays fail-closed: a refused key -- a shredded tenant -- is never retried and, just as importantly,
        // never counted as a dependency failure, or one deleted tenant's stale clients would open the breaker
        // for every other tenant on the node.
        TenantKeyring keyring = derivedKeyring == null || !ops.dbResilience() ? derivedKeyring
                : new ResilientTenantKeyring(derivedKeyring);

        // Legal holds (PROD-16): one registry shared by the audit chain's retention floor and the retention
        // executor, so a hold placed by an operator stops both a WORM purge and a history prune.
        LegalHoldRegistry legalHolds = new LegalHoldRegistry();

        // The admin-action audit trail: durable + fleet-wide over the DB, else this node's memory.
        AuditLog durableAudit = ds != null ? new JdbcAuditLog(ds) : new InMemoryAuditLog();

        // The tamper-evident WORM chain (PROD-16), when a retention floor is configured. Composed rather than
        // substituted: the durable log stays the queryable, fleet-wide record and every event is ALSO sealed
        // into the hash chain, because WormAuditLog keeps its records in this node's heap and swapping it in as
        // the audit log would have traded durability for tamper-evidence. ShippingAuditLog already has exactly
        // this shape — record locally first, then forward — and WormAuditLog::record is an AuditSink.
        WormAuditLog worm = ops.auditWormRetentionMillis() > 0
                ? new WormAuditLog(ops.auditWormRetentionMillis(), legalHolds, AuditEvent::target)
                : null;
        AuditLog audit = worm == null ? durableAudit : new ShippingAuditLog(durableAudit, worm::record);

        // SIEM security events (PROD-08): denied key-opens and authentication failures, shipped under stable
        // action names a SIEM rule can match. The sink is this node's audit trail, so a security event lands in
        // the durable log, in the WORM chain when one is configured, and in whatever the deployment ships that
        // trail onward to — rather than needing a second, separately-configured destination to be reachable
        // at all. Both halves have a live source: the auth-failure half from the HTTP login path below, and
        // the key-usage half from the audited keyring built next.
        SecurityEventShipper securityEvents = new SecurityEventShipper(audit::record);

        // ...and the key-usage half. AuditingTenantKeyring writes a KeyUsageEvent for every seal and open; the
        // shipper forwards only the denials, which is the wrong-key / tampered-blob signal a SIEM pages on.
        // This is the source PROD-08's first bullet needed and did not have: onKeyUsage was reachable code
        // with nothing upstream of it.
        //
        // Note the ordering constraint this block is subject to, which is the whole reason it sits HERE rather
        // than beside the rest of the admin plumbing further down: the codec is wired below, so a keyring
        // constructed after it is a decorator the cipher path never sees. That is exactly what the first
        // version of this wire did — auditedKeyring existed, was correct, and was built two hundred lines too
        // late, so the codec took the raw keyring and no KeyUsageEvent was ever produced.
        TenantKeyring auditedKeyring = keyring == null ? null
                : new AuditingTenantKeyring(keyring, securityEvents::onKeyUsage);

        // Holder for the snapshot cache, which is assembled below but must be reachable from the shred path
        // wired further down. See shreddingKeyring() for why a shred has to reach the cache at all.
        java.util.concurrent.atomic.AtomicReference<SnapshotCache> liveCache =
                new java.util.concurrent.atomic.AtomicReference<>();

        // Persistence + the snapshot policy the versioning engine consults (durable overrides for a fleet).
        // `storeCodec` is kept in a local because the retention archive must write versions in exactly the form
        // the live store held them -- see FileArchiveSink on why a plaintext archive of an encrypted store is a
        // recovery path around the PROD-10 shred.
        PersistenceProvider store;
        VersionCodec storeCodec = new BinaryVersionCodec();
        // The same object as `storeCodec` when encryption at rest is on, kept at its own type because the
        // tracer it needs is not built until ~100 lines below and `VersionCodec` does not declare withTracer.
        EncryptingVersionCodec encryptingCodec = null;
        if (ds != null) {
            JdbcPersistenceProvider jdbc = new JdbcPersistenceProvider(ds);
            if (ops.tunables().reencodeOnRead()) {
                // Lazy, traffic-driven blob-format migration (PROD-01): a read that finds an older format
                // rewrites it in the current one. Off unless asked for, because it turns reads into writes --
                // and it reaches only warm history, so a format rollout still needs a campaign for the cold tail.
                jdbc.withReencodeOnRead();
            }
            if (ops.encryptionAtRest()) {
                // Every version is sealed with its project's tenant key on the way to the `data` column, so the
                // database holds ciphertext and a tenant's history is readable only with that tenant's key.
                // This is what makes the PROD-10 shred an erasure: without it, destroying a key removes the
                // ability to decrypt nothing at all, and `delete` is a status change with an audit record.
                //
                // The AUDITED keyring, not the raw one. Every seal and open then writes a KeyUsageEvent, and
                // the shipper forwards the denials as security.key-open-denied — the SIEM signal PROD-08 names
                // first. Handing the raw keyring here instead is a wire that looks complete and emits nothing:
                // the decorator exists, is constructed, is correct, and sits on a path no cipher call takes.
                encryptingCodec = new EncryptingVersionCodec(new BinaryVersionCodec(),
                        requireKeyring(auditedKeyring), tenantOfProject);
                storeCodec = encryptingCodec;
                jdbc.withCodec(storeCodec);
            }
            store = jdbc;
        } else {
            // The in-memory provider holds Version objects, not bytes, so there is nothing at rest to seal.
            // Refusing rather than silently ignoring the flag: "encryption at rest is on" must not be a
            // sentence an operator can believe about a node that is not encrypting anything.
            if (ops.encryptionAtRest()) {
                throw new IllegalArgumentException(VellumConfigKeys.ENCRYPTION_AT_REST
                        + " requires a datasource: the in-memory provider stores objects, not bytes, so there "
                        + "is nothing at rest to encrypt");
            }
            store = new InMemoryPersistenceProvider();
        }
        // The snapshot-cache tier (PROD-06). CachingProviderFactory reads the four `vellum.cache.*` keys and,
        // until this call existed, was constructed by nothing: the keys were documented in the config
        // reference, defaulted in the schema, and read only by a class the shipped server never built. The
        // factory's own javadoc carried the wiring as a code sample -- the same shape as PROD-02's boot
        // sequence before it was wired, and the same lesson: a sample is not a caller.
        CachingProviderFactory.Assembly cache =
                CachingProviderFactory.assemble(ops.caching(), store, tenantOfProject, storeCodec, null);

        // Everything downstream -- the engine, retention, the campaigns -- takes the CACHED provider, not the
        // raw store. Handing the raw one to retention while the engine reads through the cache would let a
        // prune delete a version the cache goes on serving, which is a correctness bug rather than a missed
        // optimisation, and one that only shows up with the cache enabled and a prune in the same run.
        PersistenceProvider provider = cache.provider();
        liveCache.set(cache.cache());

        ConfigurableSnapshotPolicy snapshots = ds != null
                ? new JdbcSnapshotPolicy(ds, config.snapshotInterval())
                : new InMemorySnapshotPolicy(config.snapshotInterval());

        // The spec §13.3 performance slice: replay depth, optimistic-commit contention, sync-lock
        // grant/reject/hold/stale-break, and the snapshot-cache hit ratio. Every one of those recording call
        // sites already existed, correct, guarded by `if (metrics != null)` -- and no production code ever
        // constructed a PerformanceMetrics, so the guard was always false and the counters lived only in unit
        // tests. Found while measuring PROD-06's follow-on.
        //
        // Four things have to agree for this to be worth anything: the engine records replay depth, the
        // service records commits and stale-base rejections (and passes the same instance down to the lock
        // manager), the cache is attached as a stats source, and the HTTP server exports it on /metrics.
        // Any one of them missing leaves a scrape that renders zeroes -- and a dashboard reading zero lock
        // rejections cannot tell "no contention" from "not measured".
        PerformanceMetrics performanceMetrics = new PerformanceMetrics();
        if (cache.cache() != null) {
            performanceMetrics.trackSnapshotCache(cache.cache()::stats);
        }
        if (cache.profiler() != null) {
            performanceMetrics.trackReuseDistance(cache.profiler());
        }
        if (store instanceof JdbcPersistenceProvider jdbcStore) {
            // The raw store, not the cached provider: the fallbacks happen below the cache (Sonoteca D-1034).
            performanceMetrics.trackBlobFallbacks(jdbcStore::blobFallbacks);
        }

        VersioningEngine engine = new VersioningEngine(provider, snapshots).withMetrics(performanceMetrics);
        RepositoryService repositoryService = new RepositoryService(engine).withMetrics(performanceMetrics);
        if (ds == null && ops.tunables().syncLockLeaseMillis() != LockManager.DEFAULT_LEASE_MILLIS) {
            // A single node keeps its node-local lock store but still honours a configured lease. Applied only
            // when it differs, so the default path keeps the LockManager RepositoryService built for itself.
            repositoryService.withLockManager(
                    new LockManager().withLeaseMillis(ops.tunables().syncLockLeaseMillis()));
        }
        if (ds != null) {
            repositoryService.withCommitCoordinator(new JdbcCommitCoordinator(ds)); // fleet-safe commit ordering
            // ...and the two other fleet seams RepositoryService defaults to node-local implementations for.
            // Both defaults are correct for a single node and silently wrong for a fleet, which is why neither
            // showed up as a failure: a `sync` lock taken on node A was invisible to node B (spec §7.3, §14.8),
            // and a commit retried onto a different node was not recognised as a duplicate (spec §14.3), so
            // exactly-once held per node and not per fleet. The `locks` and `commit_tokens` tables have been in
            // the schema since V1 with nothing writing to them.
            repositoryService.withLockManager(
                    new LockManager(new JdbcLockStore(ds)).withLeaseMillis(ops.tunables().syncLockLeaseMillis()));
            repositoryService.withCommitTokenStore(new JdbcCommitTokenStore(ds));
            // ...and tags, which were the same defect a third time and outlasted the other two. A tag is state
            // an author creates deliberately and expects to find later: `vellum tag v1.0`, the history browser's
            // label, the step both sample tours perform. It lived in a ConcurrentHashMap on RepositoryService,
            // so it lapsed on restart and no other node ever saw it, and nothing said so — the seam's javadoc
            // offered to swap in a durable store that did not exist.
            repositoryService.withTagStore(new JdbcTagStore(ds));
        }

        // Version-event notifications (spec §14.5): when enabled, one shared transport carries each commit's
        // VersionEvent from the service (publisher) to the repository port's GET /projects/{id}/events SSE stream
        // (subscriber), so a connected client auto-updates the moment another client commits — the multi-user demo's
        // "watch B update live" path. Best-effort hints only: clients still pull via update, which stays
        // authoritative. In-memory and therefore node-local in a fleet (a subscriber on node A is not notified of a
        // commit taken on node B; its periodic/manual update still catches up). Off ⇒ the stream only heartbeats.
        NotificationTransport versionEvents =
                config.tuning().eventsEnabled() ? new InMemoryNotificationTransport() : null;
        if (versionEvents != null) {
            repositoryService.withNotifications(versionEvents);
        }

        // Tracing: operation spans feed the /metrics latency histograms, gated by a runtime-mutable sampler
        // (off by default — raise vellum.tracing.sample-rate live to capture a problem).
        MetricsTracer metricsTracer = new MetricsTracer();
        SamplingTracer tracer = new SamplingTracer(metricsTracer, config.tuning().tracingSampleRate());
        repositoryService.withTracer(tracer);
        if (encryptingCodec != null) {
            // The SAME tracer the service gets. `EncryptingVersionCodec.withTracer` had no caller outside its
            // own test, so on an encrypting node the cipher.seal/cipher.open spans PROD-07 names were never
            // emitted: a commit's trace showed the commit and not the seal inside it, which is where the time
            // goes on a large version. The decorator above warns about this exact shape one field over -- "a
            // wire that looks complete and emits nothing" -- about the keyring, and the tracer beside it was
            // the unwired one.
            encryptingCodec.withTracer(tracer);
        }

        // The secured service, with an optional identity budget (shared fleet-wide when backed by the DB;
        // runtime-mutable through vellum.identity.max-* once wired).
        SecuredRepositoryService secured =
                new SecuredRepositoryService(repositoryService, sessions, authorization);
        IdentityQuota identityQuota = (config.identityMaxCommits() != null || config.identityMaxOperations() != null)
                ? identityQuota(ds, config) : null;
        if (identityQuota != null) {
            secured.withIdentityQuota(identityQuota);
        }
        wireResidency(secured, config.tuning(), tenantOfProject);
        // The node's operators are the catalog's operators. A namespace pointer is append-only for
        // everyone else, so this is the only correction path — and it belongs to the same people who can
        // already drain the node and shred a tenant rather than to a role of its own.
        secured.withCatalogOperators(config.operators());

        // One shared health monitor: the admin port's drain flips readiness and gates commits on the repo port.
        NodeHealth health = new NodeHealth().addReadinessProbe(HealthProbe.of("store", provider::projectIds));
        // PROD-04's drain gate, on the guarded service rather than in one port's route table: while this
        // node is draining, share and commit are refused on EVERY transport it opens. The repository port
        // keeps its own route-level gate as an early-out that refuses before reading a large body.
        secured.withNodeHealth(health);
        if (ds instanceof ResilientDataSource resilient) {
            // An open breaker is the node saying the database is unreachable, and it is the readiness answer a
            // load balancer needs: stop sending this node work while it cools down. Without this the breaker is
            // an internal fast-fail that nothing outside the process can see.
            health.addReadinessProbe(HealthProbe.of("db-circuit", () -> {
                if (resilient.circuitState() == CircuitBreaker.State.OPEN) {
                    throw new IllegalStateException("database circuit open");
                }
            }));
        }

        // The real-time admin event bus (fleet-wide over the DB, else per-node).
        AdminEventBus events;
        if (ds != null) {
            JdbcAdminEventBus jdbcBus = new JdbcAdminEventBus(ds);
            closers.add(jdbcBus::close); // stops its tail poller on shutdown
            events = jdbcBus;
        } else {
            events = new InMemoryAdminEventBus();
        }

        // Campaign jobs: durable + fleet-coordinated over the DB (a job survives restart and only one node
        // runs it), else this node's memory.
        JobStore jobs = ds != null ? new JdbcJobStore(ds) : new InMemoryJobStore();

        // Overload protection (optional), retunable live: build the rate limiter and load-shedder from config,
        // and register them on a MutableConfig so an operator can retune them through the admin surface.
        Config.Tuning tuning = config.tuning();
        RateLimiter rateLimiter = tuning.rateLimitMax() != null
                ? new RateLimiter(tuning.rateLimitMax(), tuning.rateLimitWindowMillis()) : null;
        LoadShedder loadShedder = tuning.admissionMaxConcurrent() != null
                ? new LoadShedder(tuning.admissionMaxConcurrent()) : null;
        // One per node, not one per transport: /metrics reports this node's request rate, and a port that keeps
        // its own tally is a port whose traffic is missing from it.
        com.humanfactor.emf.repository.protocol.RequestCounters requestCounters =
                new com.humanfactor.emf.repository.protocol.RequestCounters();
        MutableConfig runtimeConfig = runtimeConfig(config, rateLimiter, loadShedder, tracer, identityQuota);

        // History retention (PROD-09/16): archive-then-delete over the same store the commit path writes, with
        // every removal audited and anything under legal hold skipped. Built unconditionally — an operator can
        // run it on demand as a campaign — and additionally swept on a timer when one is configured.
        // Cold storage (PROD-09's third bullet): a directory a prune archives into before deleting, written
        // through the store's own codec so the archive is ciphertext whenever the store was. Without a
        // configured directory the sink discards, which is what shipped -- an audit trail recording an
        // archive-then-delete whose archive half did nothing.
        ArchiveSink archive = ops.retentionArchiveDir() == null || ops.retentionArchiveDir().isBlank()
                ? ArchiveSink.DISCARD
                : new FileArchiveSink(java.nio.file.Path.of(ops.retentionArchiveDir()), storeCodec);
        RetentionExecutor retention = new RetentionExecutor(provider, archive, audit)
                .withLegalHolds(legalHolds);

        // Tenant lifecycle (PROD-10): provision / suspend / resume / crypto-shred delete, over the SAME legal
        // hold registry retention and the audit chain consult, so one hold means one thing everywhere. Built
        // only with a keyring -- delete is a crypto-shred, and a lifecycle whose delete cannot destroy a key
        // would be a status change wearing the word "erasure".
        // Status lives in the database whenever there is one (PROD-10). It used to be a map on the lifecycle,
        // which gave the two halves of that lifecycle different durability: the shred outlived a restart because
        // its salt tombstone did, while a suspend lapsed on the next bounce and was never visible to any other
        // node. Suspend is a containment action, so "held on the node that served the admin call, until it
        // restarts" is not containment -- the other nodes accepted writes throughout.
        TenantStatusStore tenantStatus = ds != null ? new JdbcTenantStatusStore(ds) : new InMemoryTenantStatusStore();
        TenantLifecycle tenants = auditedKeyring == null ? null
                : new TenantLifecycle(shreddingKeyring(auditedKeyring, liveCache, provider, tenantOfProject),
                        null, audit, legalHolds, tenantStatus);
        if (tenants != null) {
            for (String tenant : ops.tenants()) {
                // A shredded tenant is NOT re-provisioned, however it is still listed in vellum.tenants. Its
                // shred is durable; provisioning it ACTIVE again would present a live tenant over history no key
                // can open, which reads to an operator as "the delete did not work" and to a write as a crash
                // deep in the cipher.
                if (keySalts.shredded(tenant)) {
                    audit.record(new AuditEvent("tenant-admin", System.currentTimeMillis(),
                            "tenant-provision-refused", tenant, "crypto-shredded; not re-provisioned"));
                    continue;
                }
                // Now that status is durable, boot must not re-provision a tenant it already knows: `provision`
                // refuses an existing tenant, and -- worse if it did not -- seeding ACTIVE over a SUSPENDED row
                // is exactly the restart that used to silently lift a suspension.
                if (tenants.status(tenant) == null) {
                    tenants.provision(tenant, t -> { });
                }
            }
            // The write-path guard PROD-10 claims and nothing installed: a suspended or deleted tenant's
            // projects refuse writes with TenantNotWritableException. It goes on the secured service, which
            // funnels every project-scoped verb through one gate -- the same reasoning as residency, and for
            // the same reason: a per-verb list is a list that has to agree with the verb set.
            secured.withTenantLifecycle(tenants, tenantOfProject);
        }

        // Campaign execution (PROD-11). The runner supplies the lease, the per-item checkpoint, the bounded
        // retry, cancellation and the audit trail; these are the work-lists this node knows how to put through
        // it. `retention` prunes every branch of each project; `orphan-gc` collects versions no head reaches.
        String nodeId = java.util.UUID.randomUUID().toString();
        CampaignRunner campaigns = new CampaignRunner(jobs, audit, nodeId)
                // The lease is the delay before a crashed node's campaign resumes elsewhere -- and the window in
                // which a merely slow node has its in-progress item taken. Renewed at every checkpoint, so it is
                // sized against the slowest ITEM, not the slowest campaign.
                .withLeaseMillis(ops.tunables().campaignLeaseMillis())
                .withMaxAttempts(ops.tunables().campaignMaxAttempts());
        Map<String, AdminControlApi.Campaign> campaignTypes = Map.of(
                "retention", new AdminControlApi.Campaign(
                        () -> List.copyOf(provider.projectIds()),
                        projectId -> pruneProject(provider, retention, ops.retentionKeepVersions(), projectId)),
                "orphan-gc", new AdminControlApi.Campaign(
                        () -> List.copyOf(provider.projectIds()),
                        retention::collectOrphans));

        // Model integrity (spec §8.5), over the SAME engine the commit path resolves through. These checks are
        // global and expensive, which is why they are here and not on the commit path, and advisory: a violation
        // is reported and never refuses a commit. The family that makes this worth wiring at all is the one no
        // commit and no operation PAIR can see -- two clients each moving one element under the other, each side
        // legal alone, composing into a containment cycle.
        SoftConflictService softConflicts = new SoftConflictService(engine,
                projectId -> softConflictChecker(containmentFor(provider, projectId,
                        ops.softConflicts().containmentFeatures())));

        StoreBackup storeBackup = new StoreBackup(storeCodec).withKeySalts(keySalts).withAclStore(aclStore);
        // The operator control surface, wired from the SAME live pieces the commit path uses.
        AdminControlApi adminApi = new AdminControlApi(sessions, config.operators(), audit)
                .withSoftConflicts(softConflicts)
                .withHealth(health)
                .withJobs(jobs)
                .withCampaigns(campaigns, campaignTypes)
                .withLegalHolds(legalHolds)
                .withSnapshotPolicy(snapshots)
                // Model inspection for the `digest`, `canonical` and `diff` commands: the operator's route to
                // "the digests disagree, where?" without a running client that can still reach the server.
                .withRepository(repositoryService)
                // The operator's project listing reads this store; withBackup below wires the same one, and this
                // says so on its own, so the listing does not hang on a backup wiring it has no other reason to need.
                .withStore(provider)
                .withQuotas(secured.quotas())
                // The STORE's codec, and the store's salts (PROD-05). Both halves were wrong here and each was
                // severe on its own. A hardcoded BinaryVersionCodec meant `backup` re-encoded versions the
                // provider had already decrypted on read, so the operator backup of an encrypted node wrote
                // PLAINTEXT -- a copy of every tenant's history in the one artifact most likely to leave the
                // box, and a way around the PROD-10 crypto-shred, while the live store beside it was ciphertext.
                // And without the salts an encrypted archive cannot be restored at all: the keys are
                // HKDF(master, salt), the master is outside the database, and the salts were not archived.
                // The ACL travels in the archive too: the same store the authorization strategy enforces, so a
                // restored node comes back with its grants instead of readable by nobody (null on a node whose
                // embedder supplied its own authorization backend, which then archives none, as before).
                .withBackup(storeBackup, provider)
                .withEventBus(events)
                .withMutableConfig(runtimeConfig);
        // Metamodel migration (spec §13.4), on every node: the operator's `migrate` command re-baselines a
        // project. A strategy is code built from metamodels the server holds only as opaque bytes, so this node runs
        // those its embedder registers on admin().withMigration and those a MigrationProvider on its class path brings.
        // Closed projects are rows when there is a database, so every node of a fleet refuses changes to one, and a
        // restart in the middle of an upgrade does not open it.
        var maintenance = new com.humanfactor.emf.repository.admin.health.MaintenanceMode(ds != null
                ? new com.humanfactor.emf.repository.admin.health.JdbcMaintenanceStore(ds)
                : new com.humanfactor.emf.repository.admin.health.InMemoryMaintenanceStore());
        repositoryService.withMaintenance(maintenance);
        adminApi.withMigrations(new com.humanfactor.emf.repository.migration.MigrationService(engine, maintenance),
                maintenance);
        adminApi.withUpgrades(new com.humanfactor.emf.repository.migration.UpgradeRunner(repositoryService, maintenance,
                new com.humanfactor.emf.repository.migration.ProjectUpgrader(engine, repositoryService::validatorFor),
                campaigns, jobs, audit, storeBackup, provider,
                ops.backupDir() == null ? null : java.nio.file.Path.of(ops.backupDir())));
        // The upgrades a jar in lib/ brings, for a packaged server, which nobody's code embeds.
        java.util.Set<String> provided = new java.util.HashSet<>();
        for (var migrations : java.util.ServiceLoader.load(com.humanfactor.emf.repository.migration.MigrationProvider.class)) {
            migrations.migrations().forEach((name, strategy) -> {
                if (!provided.add(name)) {
                    throw new IllegalStateException("two migrations are called '" + name + "'; one is from " + migrations);
                }
                adminApi.withMigration(name, strategy);
            });
        }
        if (worm != null) {
            adminApi.withWormAuditLog(worm); // so `audit-verify` can ask whether the chain is intact
        }
        if (tenants != null) {
            adminApi.withTenants(tenants); // tenant-status / suspend / resume / delete / hold reach a real one
        }
        if (aclStore != null) {
            adminApi.withAcl(aclStore); // the SAME ACL the authorization strategy enforces
        }
        if (local != null) {
            // The operator user-lifecycle surface over the SAME credential store the login path verifies, with
            // session revocation bound to this node's SessionManager (fleet-wide over a shared session store) and
            // the SAME password policy the provider enforces on login-time rehashes.
            adminApi.withLocalUsers(new LocalUserAdmin(
                    local.store(), local.hasher(), sessions::revokeUser, local.policy()));
        }

        // The HTTP provider (production-readiness PROD-13): the embedded Jetty 12 binding (HTTP/2-capable connector,
        // real per-request timeout, WebSocket presence), or the zero-dependency JDK com.sun.net.httpserver host. The
        // default is "auto" — Jetty when its jars are on the classpath (the standalone server ships them), else the JDK
        // host (a lean embed, e.g. the bundled Local Vellum, which also pins vellum.http.provider=jdk explicitly).
        boolean jetty = useJetty(config.tuning().httpProvider());

        // PROD-12's certificate rotation, made reachable. The capability shipped in `resilience` and both Jetty
        // and JDK servers accept a ReloadableSslContext, but nothing outside a test had ever constructed one:
        // the launcher handed every port a fixed SSLContext, so rotating a certificate meant restarting the node
        // and the zero-downtime claim was true only of code nobody ran. One context per configured port, built
        // here and shared by whichever server binds that socket, so Node.reloadTls can swap all of them at once.
        ReloadableSslContext repositoryTls = config.isRepositoryTls()
                ? new ReloadableSslContext(tls(config.repositoryTlsKeystore(), config.repositoryTlsPassword()))
                : null;
        ReloadableSslContext adminTls = config.isAdminTls()
                ? new ReloadableSslContext(tls(config.adminTlsKeystore(), config.adminTlsPassword()))
                : null;
        ReloadableSslContext hessianTlsContext = config.isHessian() && config.isHessianTls()
                ? new ReloadableSslContext(tls(config.hessianTlsKeystore(), config.hessianTlsPassword()))
                : null;

        // The configured request handlers. Under Jetty the JDK servers are built handler-only — they route via
        // handle(ServerExchange) and bind no socket — and Jetty serves the real ports; under the JDK provider
        // they ARE the servers on the real ports.
        RepositoryHttpServer repository = jetty
                ? RepositoryHttpServer.handler(secured, sessions)
                : (config.isRepositoryTls()
                        ? new RepositoryHttpServer(secured, sessions, config.repositoryPort(),
                                repositoryTls, 0)
                        : new RepositoryHttpServer(secured, sessions, config.repositoryPort()));
        java.time.Duration reauthorizeEvery =
                java.time.Duration.ofMillis(ops.tunables().reauthorizationIntervalMillis());
        repository.withHealth(health)
                .withMetricsTracer(metricsTracer)          // sampled operation-latency histograms
                .withPerformanceMetrics(performanceMetrics) // spec §13.3 replay/contention/lock/cache
                // A drain deadline is what makes a rolling deploy invisible: the built-in default of 0 severs
                // whatever is in flight, so every node restart fails a client mid-commit (PROD-04, spec §14.7).
                .withGracefulStopSeconds(ops.tunables().drainTimeoutSeconds())
                // The explicit follower budget replacing the emergent one (PROD-14): streams hold their own
                // permits, so this is not taken from the worker pool or the load shedder.
                .withMaxEventStreams(ops.tunables().maxEventStreams())
                // How long an already-admitted stream keeps flowing for a session that has since expired or
                // logged out. Revocation is pushed and does not wait for this; nothing announces the rest.
                .withStreamReauthorizationInterval(reauthorizeEvery);
        repository.withAuditLog(audit); // login success/failure/lockout land in the same trail as admin actions
        repository.withSecurityEvents(securityEvents); // ...and a rejected login also ships as a SIEM event
        repository.withAllowedOrigins(config.tuning().allowedOrigins()); // CORS for browser SPAs (ADR 0015; empty ⇒ off)
        // Serve a built SPA at "/" off the same origin as the API when vellum.ui.dir (env VELLUM_UI_DIR) points at its
        // build dir (ADR 0015 phase 5). The web-tech desktop host sets this so its bundled UI's absolute asset paths +
        // the engine worker's secure context (OPFS) work — unlike a file:// load. Off by default: the server stays API-only.
        if (config.tuning().uiDir() != null) {
            repository.withStaticUi(Path.of(config.tuning().uiDir()));
        }
        // Attachments (spec §14.6): POST /blobs and GET /blobs/{hash} are routed only when a blob store is wired, so
        // until vellum.blob.dir (env VELLUM_BLOB_DIR) names a directory this server answers "no route" to an upload.
        // That default is deliberate — a standalone server should not silently accept file bytes it has nowhere
        // durable to put — but it was previously unreachable: the launcher had no way to wire one at all, so every
        // client's attachment feature (the browser's AttachmentService, the workbench's BlobService) had no server to
        // talk to here, while the desktop-embedded local server wired an in-memory store and worked.
        //
        // Filesystem-backed rather than in-memory on purpose: this server's versions outlive a restart, and blobs
        // that did not would turn every restart into a project full of File nodes whose bytes are gone.
        if (config.tuning().blobDir() != null) {
            repository.withBlobStore(new com.humanfactor.emf.repository.blob.FilesystemBlobStore(
                    Path.of(config.tuning().blobDir())));
        }
        // One shared stream-ticket store (ADR 0015 phases 0.2-0.4): the SSE endpoint and the presence WebSocket both
        // redeem browser tickets from it, so a ticket minted at POST /stream-tickets works for either stream.
        com.humanfactor.emf.repository.transport.http.server.StreamTicketStore streamTickets =
                new com.humanfactor.emf.repository.transport.http.server.StreamTicketStore();
        repository.withStreamTickets(streamTickets);
        if (!jetty) {
            repository.withWorkerThreads(config.workerThreads()); // the JDK server's worker pool; Jetty has its own
        }
        if (versionEvents != null) {
            // same transport the service publishes to → the repository port's SSE stream carries each commit
            repository.withNotifications(versionEvents);
        }
        if (rateLimiter != null) {
            repository.withRateLimiter(rateLimiter);
        }
        repository.withRequestCounters(requestCounters);
        // The same ceiling the binary port reads from its policy, from the same key. Both ports parse
        // request bodies and both can be handed a large one; a cap on one of them is half a control.
        repository.maxRequestBytes(ops.tunables().maxRequestBytes());
        // And the history import's own, which a base64 bundle under the line above could not fit (see the key).
        repository.maxImportBytes(ops.tunables().maxImportBytes());
        if (loadShedder != null) {
            repository.withLoadShedder(loadShedder);
        }
        AdminHttpServer admin = jetty
                ? AdminHttpServer.handler(adminApi, sessions)
                : (config.isAdminTls()
                        ? new AdminHttpServer(adminApi, sessions, config.adminPort(),
                                adminTls.current())
                        : new AdminHttpServer(adminApi, sessions, config.adminPort()));
        admin.withEvents(events);
        // The SAME allowlist the repository port gets. `AdminHttpServer.withAllowedOrigins` existed, was tested,
        // and had no caller outside that test — so `vellum.allowed-origins` reached one of the two ports and a
        // launched node's admin CORS was dead: an empty allowlist makes applyCors return before it writes a
        // header, which is indistinguishable from "this node does not do CORS". The cross-node console the
        // admin allowlist exists for is exactly a browser on another origin, and it could not call this port.
        //
        // Found while trying to point the browser CORS tier at this port, and it had a second consequence worth
        // stating: the expose list added to this port one commit earlier could not be emitted by any launched
        // node, so the fix for one half-wire was itself half-wired until this line.
        admin.withAllowedOrigins(config.tuning().allowedOrigins());

        // Boot both ports. Each serves HTTPS when its keystore is configured (the production posture — neither
        // client traffic nor the operator control surface should travel in the clear), plaintext otherwise.
        int repositoryPort;
        int adminPort;
        List<Runnable> stops = new ArrayList<>(); // server stops, run before the resource closers
        if (jetty) {
            java.time.Duration requestTimeout = java.time.Duration.ofMillis(config.tuning().requestTimeoutMillis());
            JettyHttpServer jettyRepository = (config.isRepositoryTls()
                    ? new JettyHttpServer(repository::handle, config.repositoryPort(), repositoryTls)
                    : new JettyHttpServer(repository::handle, config.repositoryPort()))
                    .withRequestTimeout(requestTimeout)
                    // Jetty is the default provider and the thing that actually holds the socket, so the drain
                    // has to be set HERE as well as on the handler above -- setting it only on the JDK server
                    // would be a configured-looking knob on a path no default deployment takes.
                    .withGracefulStopSeconds(ops.tunables().drainTimeoutSeconds());
            if (config.tuning().presenceEnabled()) {
                // Ephemeral presence on the repository host (WebSocket, so Jetty only). READ-gated at the handshake
                // by the same session/ACL the version-event stream uses; a revoked READ severs the user's sockets.
                // Node-local by default; over the shared DB (vellum.presence.relay=jdbc, fleet member only) a user on
                // one node is visible to peers on another — best-effort, no durability, TTL-healed.
                com.humanfactor.emf.repository.presence.PresenceHub presenceHub;
                if ("jdbc".equalsIgnoreCase(config.tuning().presenceRelay()) && ds != null) {
                    com.humanfactor.emf.repository.presence.JdbcPresenceRelay presenceRelay =
                            new com.humanfactor.emf.repository.presence.JdbcPresenceRelay(ds);
                    closers.add(presenceRelay::close); // stops its tail poller on shutdown
                    presenceHub = new com.humanfactor.emf.repository.presence.PresenceHub(
                            java.time.Duration.ofSeconds(30), System::currentTimeMillis, presenceRelay,
                            java.util.UUID.randomUUID().toString());
                    closers.add(presenceHub::close); // detach from the relay on shutdown
                } else {
                    presenceHub = new com.humanfactor.emf.repository.presence.PresenceHub();
                }
                secured.withRevocationListener(presenceHub::disconnect);
                // Browser presence (ADR 0015 phase 0.4): allow-listed cross-origin upgrades (anti-CSWSH) and
                // ?ticket= auth redeemed from the shared ticket store, since a browser WebSocket sends no headers.
                // The same re-authorization interval the SSE stream gate uses. One key drives both because they
                // answer the same question for two transports: an operator who tightened the window on SSE and
                // left the socket on its own default would have tightened nothing.
                jettyRepository.withPresence(presenceHub,
                        new com.humanfactor.emf.repository.presence.RepositoryPresenceAuthorizer(secured, sessions),
                        java.time.Duration.ofSeconds(60), // socket idle timeout, unchanged
                        java.util.Set.copyOf(config.tuning().allowedOrigins()),
                        (ticket, projectId) -> streamTickets.redeem(ticket, projectId).map(sid -> sid.value()),
                        reauthorizeEvery);
            }
            if (config.tuning().speculationEnabled()) {
                // The speculative-shadow channel (offline-client spec §10.6): a peer's UNCOMMITTED operations fanned
                // out to the project's other editors for live preview. READ-gated at the handshake by the same
                // session/ACL gate presence uses, and a revoked READ severs the sockets and drops the previews.
                //
                // Mounted on its own flag, not presence's. This is the only push channel that carries model content,
                // and always node-local: the fleet presence relay publishes each change into a shared DB table, and
                // putting uncommitted content there would break §10.6's two load-bearing promises at once — never
                // persisted, and an abandoned edit leaves no trace — in the durable store of all places.
                com.humanfactor.emf.repository.speculation.SpeculationHub speculationHub =
                        new com.humanfactor.emf.repository.speculation.SpeculationHub();
                secured.withRevocationListener(speculationHub::disconnect);
                jettyRepository.withSpeculation(speculationHub,
                        new com.humanfactor.emf.repository.presence.RepositoryPresenceAuthorizer(secured, sessions),
                        java.time.Duration.ofSeconds(60), // socket idle timeout, as presence
                        java.util.Set.copyOf(config.tuning().allowedOrigins()),
                        (ticket, projectId) -> streamTickets.redeem(ticket, projectId).map(sid -> sid.value()),
                        reauthorizeEvery);
            }
            jettyRepository.start();
            JettyHttpServer jettyAdmin = (config.isAdminTls()
                    ? new JettyHttpServer(admin::handle, config.adminPort(), adminTls)
                    : new JettyHttpServer(admin::handle, config.adminPort()))
                    .withRequestTimeout(requestTimeout)
                    .withGracefulStopSeconds(ops.tunables().drainTimeoutSeconds())
                    .start();
            repositoryPort = jettyRepository.port();
            adminPort = jettyAdmin.port();
            stops.add(jettyAdmin::stop);      // the handler-only JDK servers hold no socket/pool — nothing to stop
            stops.add(jettyRepository::stop);
        } else {
            admin.start();
            repository.start();
            repositoryPort = repository.port();
            adminPort = admin.port();
            stops.add(admin::stop);       // stop the control surface first
            stops.add(repository::stop);  // then drain and stop client traffic
        }

        // Optional legacy Hessian binary-RPC transport on embedded Jetty (opt-in via vellum.hessian.port). It
        // fronts the SAME GUARDED service the JSON ports do — `secured`, not the raw repositoryService — so the
        // session check, the ACL, the tenant-lifecycle write gate, residency and the identity quota all apply on
        // this port exactly as they do on the other two, on its streaming-checkout route as well as on RPC.
        //
        // It used to be handed `repositoryService`, one identifier away and invisible in the diff, which made the
        // port an unauthenticated write path into every project on the node: anyone who could open the socket
        // could commit as anyone, and stream any project's full history out of /checkout. It was documented as a
        // trusted-network surface, which is a real deployment posture but not one the code should depend on --
        // "we told the operator to firewall it" is not an access control, and the port has never had a reason to
        // be exempt from the one the rest of the node enforces. Callers authenticate with the X-Session-Id from
        // the JSON port's login, so a session works on every port this node opens.
        //
        // It presents its own vellum.hessian.tls.* keystore (an internal-CA cert, typically) when configured.
        int hessianPort = -1;
        if (config.isHessian()) {
            // The Hessian RPC port is served by the optional repository-transport-hessian binding, resolved
            // through the EmbeddedServerProvider SPI so the server tier never depends on it (ADR 0001).

            // The same RateLimiter instance the repository port uses, keyed the same way, so a caller who
            // spreads traffic over both ports spends one budget rather than two — and `vellum.ratelimit.*`
            // stays one setting with one runtime-mutable value, not a per-port pair that can drift.
            // Every edge control the JSON ports get, not just the limiter. Three of these were configured on two
            // of the node's three ports until someone compared them: the request timeout, the drain window and
            // the admission ceiling are all documented vellum.* keys, and this port ran on Jetty's defaults for
            // the first two and no ceiling at all for the third.
            EmbeddedServerProvider.Handle hessian = embeddedTransport().start(
                    SessionScopedRepository.resolver(secured),
                    new EmbeddedServerPolicy(rateLimiter, loadShedder,
                            java.time.Duration.ofMillis(config.tuning().requestTimeoutMillis()),
                            ops.tunables().drainTimeoutSeconds(), requestCounters,
                            ops.tunables().maxRequestBytes()),
                    config.hessianPort(), hessianTlsContext);
            hessianPort = hessian.port();
            stops.add(0, hessian::stop); // stop the RPC surface first, before the JSON ports drain
        }

        // The scheduled retention sweep (PROD-09), when an interval is configured. One daemon thread, one project
        // at a time, first run one interval after boot so a restart loop cannot turn into a prune loop. A failure
        // on one project is logged into the audit trail and the sweep continues — a retention pass that aborts on
        // the first bad project silently stops maintaining every project after it.
        if (ops.retentionIntervalMillis() > 0) {
            java.util.concurrent.ScheduledExecutorService sweeper =
                    java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread t = new Thread(r, "vellum-retention");
                        t.setDaemon(true);
                        return t;
                    });
            sweeper.scheduleWithFixedDelay(
                    () -> sweepRetention(provider, retention, audit, ops.retentionKeepVersions()),
                    ops.retentionIntervalMillis(), ops.retentionIntervalMillis(),
                    java.util.concurrent.TimeUnit.MILLISECONDS);
            closers.add(sweeper::shutdownNow);
        }

        // Old commit tokens (spec §14.3) go every hour, or more often when they are kept for less. On its own thread and
        // not on a commit's: the first time, everything older than the upgrade goes at once.
        long tokenRetention = ops.tunables().commitTokenRetentionMillis();
        if (tokenRetention > 0) {
            java.util.concurrent.ScheduledExecutorService tokenSweeper =
                    java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread t = new Thread(r, "vellum-commit-tokens");
                        t.setDaemon(true);
                        return t;
                    });
            long every = Math.min(tokenRetention, java.time.Duration.ofHours(1).toMillis());
            tokenSweeper.scheduleWithFixedDelay(() -> {
                try {
                    repositoryService.forgetCommitTokensOlderThan(java.time.Duration.ofMillis(tokenRetention));
                } catch (RuntimeException e) { // thrown on, it would end the schedule
                    audit.record(new AuditEvent("retention", System.currentTimeMillis(), "commit-token-sweep-failed",
                            "<store>", String.valueOf(e.getMessage())));
                }
            }, every, every, java.util.concurrent.TimeUnit.MILLISECONDS);
            closers.add(tokenSweeper::shutdownNow);
        }

        // The scheduled soft-conflict sweep (spec §8.5), when an interval is configured. Same shape as the
        // retention sweep above and for the same reasons: one daemon thread, one project at a time, first run
        // one interval after boot, and a project that throws is audited and the sweep carries on rather than
        // abandoning every project after it.
        if (ops.softConflicts().intervalMillis() > 0) {
            long every = ops.softConflicts().intervalMillis();
            List<String> declared = ops.softConflicts().containmentFeatures();
            // Recorded at boot, not on the first pass, and recorded WHICH of the two states this node is in.
            // An inert containment policy and a sound store produce the same silence at every later pass, so
            // the one moment the distinction can be stated is before any result exists to be misread.
            audit.record(new AuditEvent("soft-conflicts", System.currentTimeMillis(),
                    "soft-conflict-sweep-configured", "<store>",
                    declared.isEmpty()
                            ? "every " + every + "ms; containment checks INERT — no "
                                    + VellumConfigKeys.SOFT_CONFLICT_CONTAINMENT + " declared, so cycles and "
                                    + "double containers are NOT being looked for"
                            : "every " + every + "ms; containment features " + declared));
            java.util.concurrent.ScheduledExecutorService softSweeper =
                    java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread t = new Thread(r, "vellum-soft-conflicts");
                        t.setDaemon(true);
                        return t;
                    });
            softSweeper.scheduleWithFixedDelay(
                    () -> sweepSoftConflicts(provider, softConflicts, audit, performanceMetrics),
                    every, every, java.util.concurrent.TimeUnit.MILLISECONDS);
            closers.add(softSweeper::shutdownNow);
        }

        // The operator console (PROD-18): the CLI on this process's stdin/stdout, over the very AdminControlApi
        // the admin port fronts. A daemon thread, so an unattached process (no terminal, stdin at EOF) exits the
        // loop immediately and never holds up shutdown.
        if (ops.adminConsole()) {
            Thread console = new Thread(
                    () -> new AdminCli(adminApi, sessions).run(System.in, System.out),
                    ADMIN_CONSOLE_THREAD);
            console.setDaemon(true);
            console.start();
            // Interrupted on shutdown so an embedded node does not leave a reader behind. A thread parked in a
            // blocking stdin read may not wake until the stream closes, which for a console is process exit —
            // hence the daemon flag as well, so it can never hold the JVM open.
            closers.add(console::interrupt);
        }

        stops.addAll(closers);
        // Re-reads each configured keystore from disk and hot-swaps it. Reading here rather than caching the
        // bytes at boot is the point: an operator renews a certificate by replacing the file, and a rotation
        // that re-installed what the node started with would report success and change nothing.
        Runnable reloadTls = () -> {
            if (repositoryTls != null) {
                repositoryTls.reload(tls(config.repositoryTlsKeystore(), config.repositoryTlsPassword()));
            }
            if (adminTls != null) {
                adminTls.reload(tls(config.adminTlsKeystore(), config.adminTlsPassword()));
            }
            if (hessianTlsContext != null) {
                hessianTlsContext.reload(tls(config.hessianTlsKeystore(), config.hessianTlsPassword()));
            }
        };
        // Only when there is something to rotate. Wiring it unconditionally would make the command a silent
        // no-op on a plaintext node — an operator told the certificate was reloaded when nothing changed, which
        // is discovered when the old one expires and the reassuring log line is months old.
        if (repositoryTls != null || adminTls != null || hessianTlsContext != null) {
            adminApi.withTlsReload(reloadTls);
        }

        return new Node(repositoryPort, adminPort, hessianPort, adminApi, sessions, stops, cache.cache(),
                reloadTls);
    }

    /** The operator console's thread name, so a test can assert the console was actually started. */
    public static final String ADMIN_CONSOLE_THREAD = "vellum-admin-console";

    /**
     * Applies the schema at boot per {@code vellum.db.migrate} (PROD-02). {@code migrate} (the default) applies
     * every pending migration and is idempotent and race-safe; {@code verify} refuses to boot unless the schema
     * is exactly current, for a deployment that migrates out of band; {@code off} skips both.
     */
    static void migrateSchema(DataSource ds, String mode) {
        SchemaMigrator migrator = new SchemaMigrator(ds);
        switch (mode == null ? "migrate" : mode.toLowerCase(java.util.Locale.ROOT)) {
            case "off" -> { /* the deployment manages the schema entirely; nothing to do */ }
            case "verify" -> migrator.verify();
            case "migrate" -> migrator.migrate();
            default -> throw new IllegalArgumentException(
                    VellumConfigKeys.DB_MIGRATE + " must be migrate, verify or off: " + mode);
        }
    }

    /**
     * A retention policy keeping the {@code keep} most recent versions of a branch. Everything older is offered
     * for pruning; {@link RetentionExecutor} is what decides which of those are actually safe to remove (it keeps
     * anything a head still needs, any referenced merge parent, and anything under legal hold), so this only has
     * to answer "how much recent history is definitely not up for discussion".
     */
    static RetentionPolicy keepRecent(int keep) {
        return history -> history.size() <= keep
                ? List.of()
                : history.subList(0, history.size() - keep).stream().map(v -> v.id()).toList();
    }

    /**
     * Prunes every branch of one project. {@link RetentionExecutor#execute} takes a single branch and resolves it
     * through {@code store.branch(projectId, name)}, which answers null for a null name — so passing null there
     * prunes nothing at all, silently, while still auditing a successful-looking {@code retention-execute}. A
     * retention wire that reports success and removes nothing is the same defect as a retention executor nobody
     * calls, one level further in.
     */
    private static void pruneProject(PersistenceProvider provider, RetentionExecutor retention, int keep,
                                     String projectId) {
        for (var branch : provider.branches(projectId)) {
            retention.execute(projectId, branch.name(), keepRecent(keep));
        }
    }

    /** One retention pass over every project: prune old history, then collect what the prune stranded. */
    private static void sweepRetention(PersistenceProvider provider, RetentionExecutor retention, AuditLog audit,
                                       int keep) {
        for (String projectId : List.copyOf(provider.projectIds())) {
            try {
                pruneProject(provider, retention, keep, projectId);
                retention.collectOrphans(projectId);
            } catch (RuntimeException e) {
                audit.record(new AuditEvent("retention", System.currentTimeMillis(), "retention-sweep-failed",
                        projectId, String.valueOf(e.getMessage())));
            }
        }
    }

    /**
     * The containment features for one project: what its client <b>published</b> at share time, or the node's
     * configured set when nothing was published.
     *
     * <h2>Why published beats configured, rather than the other way round</h2>
     * The published set is derived from the project's own metamodel by the only component that can read one.
     * The configured set is a human's declaration covering every project on the node, which is right only while
     * they all share a vocabulary. So the specific answer wins where it exists, and the general one remains for
     * projects shared before publishing existed — which is the whole reason the fallback is kept rather than
     * removed once this landed.
     */
    static List<String> containmentFor(PersistenceProvider provider, String projectId, List<String> configured) {
        return provider.containment(projectId)
                .filter(published -> !published.isBlank())
                .map(published -> java.util.Arrays.stream(published.split(","))
                        .map(String::trim).filter(f -> !f.isEmpty()).toList())
                .orElse(configured);
    }

    /**
     * The constraint set the soft-conflict checks run (spec §8.5).
     *
     * <h2>Two of the four need a policy this node cannot derive, and they are installed anyway</h2>
     * {@code single-container} and {@code containment-acyclic} take a {@link ContainmentPolicy} — which feature
     * names hold parent→child edges. The authoritative answer is {@code EReference.isContainment()}, and the
     * server cannot ask it: metamodels are stored as opaque {@code .ecore} bytes so that only
     * {@code repository-clientkit-emf} depends on EMF. So the names are declared by the operator.
     *
     * <p>They are installed even when nothing is declared, which makes them <b>inert</b> — present, walking no
     * edges, reporting nothing. The alternative, installing them only when configured, was rejected because it
     * makes the checker's <em>shape</em> carry the information, and nothing downstream reads the shape: the
     * metric and the operator's on-demand result would look identical either way. Inert-and-announced is
     * checkable; absent-and-silent is the failure mode this whole service exists to end.
     *
     * <p>Two need no policy and always run: {@code referential-integrity} (a reference to an element that is not
     * there) and {@code sibling-uniqueness} (two children of one parent claiming the same name).
     *
     * <h2>The fifth takes its policy from the project itself</h2>
     * {@code keyed-uniqueness} catches a duplicate key that arrived across two <em>separate</em> commits, which no
     * merge ever compares. It needs a {@code FeatureConflictPolicy}, which used to come only from a metamodel, so
     * it was built and never installed here. The keys now come from each project's reserved settings model, read
     * from the very state being checked (docs/design/reserved-settings-model.md), so the check runs exactly where a
     * project has declared a key and costs nothing where it has not. Unlike the two above it is not inert when
     * unconfigured in a way an operator could mistake: a project without keys has nothing for it to check.
     */
    static IntegrityChecker softConflictChecker(List<String> containmentFeatures) {
        ContainmentPolicy containment = ContainmentPolicy.of(new java.util.LinkedHashSet<>(containmentFeatures));
        return new IntegrityChecker(new SiblingUniquenessConstraint(), new ReferentialIntegrityConstraint())
                .add(new SingleContainerConstraint(containment))
                .add(new ContainmentAcyclicConstraint(containment))
                .add(KeyedUniquenessConstraint.declaredBySettings());
    }

    /**
     * One pass of the soft-conflict sweep: every project's branch heads, audited when anything is found.
     *
     * <p>The metric is recorded once for the whole pass rather than per project, because the violation count is
     * standing state — see {@code PerformanceMetrics.recordSoftConflictSweep}. A project that throws is counted
     * separately and does not zero the pass: "could not be checked" is not "clean".
     */
    static void sweepSoftConflicts(PersistenceProvider provider, SoftConflictService service,
                                   AuditLog audit, PerformanceMetrics metrics) {
        long violations = 0;
        for (String projectId : List.copyOf(provider.projectIds())) {
            try {
                Map<String, List<IntegrityViolation>> byBranch = service.checkProjectHeads(projectId);
                for (Map.Entry<String, List<IntegrityViolation>> branch : byBranch.entrySet()) {
                    violations += branch.getValue().size();
                    audit.record(new AuditEvent("soft-conflicts", System.currentTimeMillis(),
                            "soft-conflict-found", projectId,
                            branch.getKey() + ": " + branch.getValue()));
                }
            } catch (RuntimeException e) {
                metrics.recordSoftConflictSweepFailure();
                audit.record(new AuditEvent("soft-conflicts", System.currentTimeMillis(),
                        "soft-conflict-sweep-failed", projectId, String.valueOf(e.getMessage())));
            }
        }
        metrics.recordSoftConflictSweep(violations);
    }

    /** The optional embedded-transport binding (Hessian RPC), or a clear failure if none is on the classpath. */
    private static EmbeddedServerProvider embeddedTransport() {
        return ServiceLoader.load(EmbeddedServerProvider.class).findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "an embedded transport port is configured (e.g. vellum.hessian.port) but no "
                                + "EmbeddedServerProvider is on the classpath — add repository-transport-hessian"));
    }

    /** Clock-skew leeway applied to a bearer token's {@code exp}/{@code nbf} under the {@code oidc} provider. */
    private static final long OIDC_CLOCK_SKEW_MILLIS = 60_000;

    /** Default and minimum PBKDF2 iteration count for the {@code local} provider's password hashing. */
    static final int DEFAULT_PBKDF2_ITERATIONS = 600_000;
    static final int MIN_PBKDF2_ITERATIONS = 10_000;

    /**
     * Default failed-login threshold for the {@code local} provider — on by default so a local-password deployment
     * gets brute-force protection out of the box (exponential backoff, not a permanent lock). Set
     * {@code vellum.auth.local.max-login-failures=0} to disable. Kept in sync with the {@link VellumConfigKeys}
     * registry default.
     */
    static final int DEFAULT_MAX_LOGIN_FAILURES = 5;

    /** As {@link #authenticationStrategy(Config, DataSource)} with no datasource — the {@code local} store is in-memory. */
    static AuthenticationStrategy authenticationStrategy(Config config) {
        return authenticationStrategy(config, null);
    }

    /**
     * The authentication strategy selected by {@code vellum.auth.provider} (spec §10): the built-in
     * {@code vellum.users} map ({@code memory}, the development default), a directory bind ({@code ldap}) via
     * {@link LdapAuthenticationStrategy} over a {@link JndiDirectoryBinder}, OIDC bearer-token verification
     * ({@code oidc}) via {@link JwtBearerAuthenticationStrategy} against the IdP's JWKS ({@link HttpJwkSource}), or
     * Vellum's own hashed username/password store ({@code local}) via {@link LocalPasswordAuthenticationStrategy}
     * over a {@link JdbcCredentialStore} (fleet, when a datasource is present) or an
     * {@link InMemoryCredentialStore}. All shipped strategies live in this module, so the launcher selects them
     * directly; a provider packaged in another module would plug in through its own SPI, as the Hessian transport
     * does (ADR&nbsp;0001). Each provider's {@code vellum.auth.*} values were already validated when the
     * {@link Config.Auth} was built.
     */
    static AuthenticationStrategy authenticationStrategy(Config config, DataSource ds) {
        LocalComponents local = config.auth().providers().contains(Config.Auth.Provider.LOCAL)
                ? localComponents(config.auth(), ds) : null;
        return authenticationStrategy(config, ds, local);
    }

    /**
     * As {@link #authenticationStrategy(Config, DataSource)} but reusing a {@link LocalComponents} the caller already
     * built, so the {@code local} provider's credential store, hasher, one-time admin seed and Phase-3 protections are
     * created once and shared with the operator user-admin surface (the production wiring needs both). A single
     * configured provider yields its bare strategy; two or more yield a {@link ChainedAuthenticationStrategy} that
     * tries them in order — the provider-precedence / break-glass chain.
     */
    static AuthenticationStrategy authenticationStrategy(Config config, DataSource ds, LocalComponents local) {
        List<AuthenticationStrategy> chain = new ArrayList<>();
        for (Config.Auth.Provider provider : config.auth().providers()) {
            chain.add(buildStrategy(provider, config, ds, local));
        }
        return chain.size() == 1 ? chain.get(0) : new ChainedAuthenticationStrategy(chain);
    }

    /** Builds one provider's strategy; the {@code local} provider reuses {@code local}, building it on demand only if absent. */
    private static AuthenticationStrategy buildStrategy(Config.Auth.Provider provider, Config config, DataSource ds,
                                                        LocalComponents local) {
        Config.Auth auth = config.auth();
        return switch (provider) {
            case MEMORY -> {
                InMemoryAuthenticationStrategy memory = new InMemoryAuthenticationStrategy();
                config.users().forEach(memory::addUser);
                yield memory;
            }
            case LDAP -> new LdapAuthenticationStrategy(
                    auth.ldapDnPattern(), new JndiDirectoryBinder(auth.ldapUrl()));
            case OIDC -> new JwtBearerAuthenticationStrategy(
                    auth.oidcIssuer(), auth.oidcAudience(), auth.oidcUsernameClaim(),
                    new HttpJwkSource(URI.create(auth.oidcJwksUri())),
                    System::currentTimeMillis, OIDC_CLOCK_SKEW_MILLIS);
            case LOCAL -> (local != null ? local : localComponents(auth, ds)).strategy();
        };
    }

    /** Base lockout window cap for the {@code local} provider's failed-login backoff. */
    private static final long LOCKOUT_MAX_MILLIS = 900_000; // 15 minutes

    /** The {@code local} provider's shared pieces: the store/hasher back both login and user-admin; the policy gates new passwords. */
    private record LocalComponents(CredentialStore store, PasswordHasher hasher, AuthenticationStrategy strategy,
                                   PasswordPolicy policy) {
    }

    /** Builds the {@code local} provider: a PBKDF2 hasher (+ optional pepper), a credential store, a one-time admin seed, and Phase-3 protections. */
    private static LocalComponents localComponents(Config.Auth auth, DataSource ds) {
        byte[] pepper = auth.localPepper() == null
                ? new byte[0] : auth.localPepper().getBytes(StandardCharsets.UTF_8);
        PasswordHasher hasher = new Pbkdf2PasswordHasher(auth.localIterations(), pepper);
        CredentialStore store = ds != null ? new JdbcCredentialStore(ds) : new InMemoryCredentialStore();
        bootstrapAdmin(auth, store, hasher);

        LoginThrottle throttle = loginThrottle(auth, ds);
        PasswordPolicy policy = passwordPolicy(auth);
        return new LocalComponents(store, hasher,
                new LocalPasswordAuthenticationStrategy(store, hasher, throttle), policy);
    }

    /**
     * The {@code local} provider's failed-login throttle: fleet-shared over the datasource
     * ({@link JdbcLoginThrottle}) so backoff can't be reset by rotating nodes, per-node
     * ({@link InMemoryLoginThrottle}) for a standalone node, or {@link LoginThrottle#NONE} when lockout is off.
     */
    private static LoginThrottle loginThrottle(Config.Auth auth, DataSource ds) {
        if (auth.localMaxLoginFailures() <= 0) {
            return LoginThrottle.NONE;
        }
        long base = auth.localLockoutSeconds() * 1000L;
        return ds != null
                ? new JdbcLoginThrottle(ds, auth.localMaxLoginFailures(), base, LOCKOUT_MAX_MILLIS, System::currentTimeMillis)
                : new InMemoryLoginThrottle(auth.localMaxLoginFailures(), base, LOCKOUT_MAX_MILLIS, System::currentTimeMillis);
    }

    /** The {@code local} provider's password policy (a length floor + optional deny list), or NONE when unconfigured. */
    private static PasswordPolicy passwordPolicy(Config.Auth auth) {
        String denyRaw = auth.localPasswordDenylist();
        java.util.Set<String> denied = denyRaw == null || denyRaw.isBlank()
                ? java.util.Set.of()
                : names(denyRaw);
        if (auth.localMinPasswordLength() <= 0 && denied.isEmpty()) {
            return PasswordPolicy.NONE;
        }
        return new BasicPasswordPolicy(auth.localMinPasswordLength(), denied);
    }

    /** Seeds the configured bootstrap admin once, only when both username and password are set and the user is absent. */
    private static void bootstrapAdmin(Config.Auth auth, CredentialStore store, PasswordHasher hasher) {
        String user = auth.localBootstrapUsername();
        String password = auth.localBootstrapPassword();
        if (user == null || user.isBlank() || password == null || password.isEmpty()
                || store.find(user).isPresent()) {
            return;
        }
        char[] pw = password.toCharArray();
        try {
            store.put(new StoredCredential(user, hasher.hash(pw), true));
        } finally {
            java.util.Arrays.fill(pw, '\0');
        }
    }

    /**
     * A {@link MutableConfig} seeded with the overload knobs' boot values, with the built rate limiter and
     * load-shedder registered as listeners — so a {@code setConfig} on the admin surface retunes them live.
     */
    private static MutableConfig runtimeConfig(Config config, RateLimiter rateLimiter, LoadShedder loadShedder,
                                               SamplingTracer tracer, IdentityQuota identityQuota) {
        Config.Tuning tuning = config.tuning();
        Map<String, String> seed = new LinkedHashMap<>();
        if (tuning.rateLimitMax() != null) {
            seed.put(VellumConfigKeys.RATE_LIMIT_MAX, String.valueOf(tuning.rateLimitMax()));
            seed.put(VellumConfigKeys.RATE_LIMIT_WINDOW, tuning.rateLimitWindowMillis() + "ms");
        }
        if (tuning.admissionMaxConcurrent() != null) {
            seed.put(VellumConfigKeys.ADMISSION_MAX_CONCURRENT, String.valueOf(tuning.admissionMaxConcurrent()));
        }
        if (config.identityMaxCommits() != null) {
            seed.put(VellumConfigKeys.IDENTITY_MAX_COMMITS, String.valueOf(config.identityMaxCommits()));
        }
        if (config.identityMaxOperations() != null) {
            seed.put(VellumConfigKeys.IDENTITY_MAX_OPERATIONS, String.valueOf(config.identityMaxOperations()));
        }
        seed.put(VellumConfigKeys.LOG_LEVEL, tuning.logLevel());
        seed.put(VellumConfigKeys.TRACING_SAMPLE_RATE, String.valueOf(tuning.tracingSampleRate()));
        MutableConfig runtime = new MutableConfig(
                com.humanfactor.emf.repository.config.Config.of(ConfigSource.map(seed)), VellumConfigKeys.SCHEMA);

        // Identity commit/operation budget: retune the cap live (only when a quota was wired at boot).
        if (identityQuota != null) {
            runtime.onChange((key, value) -> {
                if (key.equals(VellumConfigKeys.IDENTITY_MAX_COMMITS)
                        || key.equals(VellumConfigKeys.IDENTITY_MAX_OPERATIONS)) {
                    long maxCommits = runtime.find(VellumConfigKeys.IDENTITY_MAX_COMMITS)
                            .map(Long::parseLong).orElse(IdentityQuota.UNLIMITED);
                    long maxOperations = runtime.find(VellumConfigKeys.IDENTITY_MAX_OPERATIONS)
                            .map(Long::parseLong).orElse(IdentityQuota.UNLIMITED);
                    identityQuota.reconfigure(maxCommits, maxOperations);
                }
            });
        }

        // Trace sampling: retune the rate live (raise to capture a problem, drop to spare the collector).
        runtime.onChange((key, value) -> {
            if (key.equals(VellumConfigKeys.TRACING_SAMPLE_RATE)) {
                tracer.setSampleRate(runtime.getInt(VellumConfigKeys.TRACING_SAMPLE_RATE, tracer.sampleRate()));
            }
        });

        // Root log level: apply the boot value now, and retune it live on change (the incident knob).
        LogLevelController logLevel = new LogLevelController(tuning.logLevel());
        runtime.onChange((key, value) -> {
            if (key.equals(VellumConfigKeys.LOG_LEVEL)) {
                logLevel.setLevel(runtime.get(VellumConfigKeys.LOG_LEVEL, logLevel.level()));
            }
        });
        if (rateLimiter != null) {
            runtime.onChange((key, value) -> {
                if (key.startsWith("vellum.ratelimit.")) {
                    rateLimiter.reconfigure(
                            runtime.getInt(VellumConfigKeys.RATE_LIMIT_MAX, rateLimiter.maxPerWindow()),
                            runtime.getDuration(VellumConfigKeys.RATE_LIMIT_WINDOW,
                                    Duration.ofMillis(rateLimiter.windowMillis())).toMillis());
                }
            });
        }
        if (loadShedder != null) {
            runtime.onChange((key, value) -> {
                if (key.equals(VellumConfigKeys.ADMISSION_MAX_CONCURRENT)) {
                    loadShedder.resize(runtime.getInt(
                            VellumConfigKeys.ADMISSION_MAX_CONCURRENT, loadShedder.maxConcurrent()));
                }
            });
        }
        return runtime;
    }

    /**
     * Routes the JDBC URL through a {@link StorageDurability} provider when {@code vellum.db.force-writes} is on.
     *
     * <p>H2 issues no {@code fsync} while committing at any {@code WRITE_DELAY}, so a file-backed node is
     * process-crash durable and not power-loss durable: it acknowledges a commit whose bytes are in the page
     * cache and nowhere else. Turning this on interposes a filesystem that fsyncs every write, at a measured
     * ~3.2 fsyncs per commit. See {@code docs/design/the-forcing-filesystem.md}.
     *
     * <p><b>Refuses to start when it cannot honour the setting.</b> If forced writes are requested and no
     * provider on the classpath handles this URL, {@link StorageDurability#required} throws rather than falling
     * back. Starting unforced would give the operator the configuration they asked against, silently, and the
     * first evidence would be a power cut — so this is one of the few places where failing to boot is the
     * kinder outcome.
     */
    private static String forceWritesIfRequested(com.humanfactor.emf.repository.config.Config cfg, String jdbcUrl) {
        if (!cfg.getBoolean(VellumConfigKeys.DB_FORCE_WRITES, false)) {
            return jdbcUrl;
        }
        if (jdbcUrl == null) {
            throw new IllegalStateException(
                    "vellum.db.force-writes is on but no " + VellumConfigKeys.DB_URL + " is set. A standalone "
                            + "in-memory node has nothing to fsync, so this setting cannot be honoured and is "
                            + "more likely a misconfiguration than a no-op worth ignoring.");
        }
        // No log line here: the outcome is reported by the startup banner (see durabilityPosture), which reads
        // the rewritten URL rather than this flag and therefore cannot announce a setting that failed to take
        // effect. Whether the provider is then actually reached is a third question, answered only by its own
        // forced-write counter. An engine that is already durable answers AlreadyDurable and keeps its URL, so
        // the setting is a no-op on PostgreSQL rather than a refusal to boot.
        return StorageDurability.assuredUrl(jdbcUrl);
    }

    /** How long a borrow blocks for a pooled connection before failing when all are checked out. */
    private static final long POOL_BORROW_TIMEOUT_MILLIS = 10_000;

    /** The launcher's default fleet datasource: a bounded {@link PooledDataSource}, or unpooled at size 0. */
    private static DataSource buildDataSource(Config config) {
        DriverManagerDataSource physical =
                new DriverManagerDataSource(config.jdbcUrl(), config.jdbcUser(), config.jdbcPassword());
        return config.jdbcPoolSize() > 0
                ? new PooledDataSource(physical, config.jdbcPoolSize(), POOL_BORROW_TIMEOUT_MILLIS)
                : physical;
    }

    private static void closeQuietly(AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (Exception ignored) {
            // best-effort resource release on shutdown
        }
    }

    private static SSLContext tls(String keystore, String password) {
        return Tls.fromKeyStore(Path.of(keystore), (password == null ? "" : password).toCharArray());
    }

    /**
     * Wires data residency (PROD-16) onto the secured service when {@code vellum.governance.region} is set.
     *
     * <p>Absent that key this is a no-op and the server behaves exactly as before, which is what keeps the
     * change safe to ship: enforcement is opt-in, and even once enabled an unpinned tenant is servable
     * anywhere, so a region-local fleet that pins nothing sees no behaviour change either.
     *
     * <p>The project-to-tenant mapping is explicit config rather than an inferred convention. This launcher is
     * single-tenant by default ({@code SingleTenantResolver.DEFAULT_TENANT}), so the common deployment —
     * "this whole node serves one tenant, pinned to eu-west" — needs only the region and one pin. A
     * multi-tenant fleet lists the projects it owns.
     */
    private static void wireResidency(SecuredRepositoryService secured, Config.Tuning tuning,
                                      java.util.function.Function<String, String> tenantOfProject) {
        if (tuning.region() == null) {
            return;
        }
        ResidencyRegistry residency = new ResidencyRegistry(tuning.region());
        parsePairs(VellumConfigKeys.GOVERNANCE_TENANT_REGIONS, tuning.tenantRegions()).forEach(residency::pin);
        // The SAME project->tenant resolver encryption at rest and the tenant lifecycle use. Three controls
        // disagreeing about which tenant owns a project would be three different answers to "whose data is
        // this", which is the one question all of them exist to answer.
        secured.withResidency(residency, tenantOfProject);
    }

    /** The keyring, or a boot failure naming the key that would supply one. */
    private static TenantKeyring requireKeyring(TenantKeyring keyring) {
        if (keyring == null) {
            throw new IllegalArgumentException(VellumConfigKeys.ENCRYPTION_AT_REST + " requires "
                    + VellumConfigKeys.KEYRING_MASTER + ": without a master secret there is no tenant key to "
                    + "seal with, and no key to destroy on a crypto-shred delete");
        }
        return keyring;
    }

    /**
     * A comma-separated list of names into a set: trimmed, empty elements skipped, repeats collapsed.
     *
     * <h2>Why not {@code Set.of} on the split, which is what this replaced</h2>
     *
     * {@code Set.of} rejects duplicates, so {@code vellum.operators=ana,ana} and a password denylist naming
     * one entry twice each refused to start the node — with {@code IllegalArgumentException: duplicate
     * element: ana}, which names no key, no file and no setting. A repeated name in a comma list is a typo
     * that means exactly what it says once, and collapsing it loses nothing. The same expression also admitted
     * an empty-string element from a leading or doubled comma: an operator named {@code ""} and a denied
     * password of {@code ""}.
     *
     * <h2>Why this tolerates where {@link #parsePairs} refuses</h2>
     *
     * The two are not inconsistent, and the difference is whether the input is ambiguous. {@code ana,ana} has
     * one reading, and nothing is lost by taking it. A pair entry without its {@code =} has two — a name whose
     * value was forgotten, or a name containing a space — and the parser's old answer, dropping it, silently
     * disabled a control the operator had configured. Tolerate what is unambiguous and harmless; refuse what
     * is ambiguous and leaves a guard off.
     */
    private static Set<String> names(String raw) {
        return java.util.Arrays.stream(raw.split("\\s*,\\s*"))
                .map(String::strip)
                .filter(s -> !s.isEmpty())
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /**
     * {@code a=1,b=2} into a map; blank or null is empty, and an empty entry (a leading or doubled comma — a
     * trailing one never gets here, because {@code String.split} discards trailing empty fields) is skipped. A
     * non-blank entry that is not {@code name=value} <b>fails the boot</b>, naming the entry.
     *
     * <h2>Why this refuses rather than skipping, which is what it used to do</h2>
     *
     * Both callers are governance mappings — {@code vellum.governance.tenant-regions} and
     * {@code vellum.governance.project-tenants} — and a skipped entry is indistinguishable from an entry nobody
     * wrote. A mistyped residency pin leaves its tenant <em>servable anywhere</em>, which is the documented
     * meaning of an unpinned tenant, so the node enforces nothing for it and reports nothing; a mistyped
     * project mapping puts the project under the default tenant, which decides both which pin applies and —
     * because the launcher passes one resolver to both — which tenant's key encrypts it, so a crypto-shred of
     * the tenant the operator meant would leave that project readable. In every case the operator configured a
     * control and nothing applied it.
     *
     * <p>{@link Config.Auth#parseUsers} in this same class has always refused an entry without its separator,
     * for the smaller consequence of a user who cannot log in. The asymmetry was the whole argument: a dropped
     * login is noticed within a minute, a dropped pin only by whoever audits the jurisdiction later.
     */
    private static Map<String, String> parsePairs(String key, String raw) {
        Map<String, String> pairs = new java.util.LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return pairs;
        }
        for (String entry : raw.split(",")) {
            if (entry.isBlank()) {
                continue; // a leading or doubled comma carries no mapping and never meant one
            }
            int eq = entry.indexOf('=');
            String name = eq < 0 ? "" : entry.substring(0, eq).strip();
            String value = eq < 0 ? "" : entry.substring(eq + 1).strip();
            if (name.isEmpty() || value.isEmpty()) {
                throw new IllegalArgumentException(key + " entry must be name=value: '" + entry.strip()
                        + "' in '" + raw + "'. An entry this malformed was silently dropped before, which "
                        + "leaves a mapping the operator configured and nothing applies");
            }
            pairs.put(name, value);
        }
        return pairs;
    }

    private static IdentityQuota identityQuota(DataSource ds, Config config) {
        long maxCommits = config.identityMaxCommits() == null
                ? JdbcIdentityQuota.UNLIMITED : config.identityMaxCommits();
        long maxOperations = config.identityMaxOperations() == null
                ? JdbcIdentityQuota.UNLIMITED : config.identityMaxOperations();
        return ds != null
                ? new JdbcIdentityQuota(ds, maxCommits, maxOperations)
                : new InMemoryIdentityQuota(maxCommits, maxOperations);
    }

    public static void main(String[] args) throws InterruptedException {
        com.humanfactor.emf.repository.config.Config cfg = com.humanfactor.emf.repository.config.Config
                .of(ConfigSource.env()).withSecrets(SecretsProvider.env());
        // Server-side slow-client / slowloris backstop: apply vellum.request.timeout as the per-request
        // receive/response deadline before any server is created (the JDK reads these once, process-wide).
        Duration requestTimeout = cfg.getDuration(VellumConfigKeys.REQUEST_TIMEOUT, Duration.ofSeconds(30));
        RepositoryHttpServer.tuneRequestProcessingLimits(requestTimeout, requestTimeout);

        Config config = Config.from(cfg);
        Node node = launch(config);
        Runtime.getRuntime().addShutdownHook(new Thread(node::stop, "vellum-shutdown"));
        // Self-reap if the process that launched us (the workbench) dies abruptly without stopping us — otherwise a
        // persistent (H2-file) child orphan keeps the workspace database locked, blocking the next build or start.
        // VELLUM_PARENT_PID is set by the workbench's child launcher; absent (a manually run server) ⇒ no watchdog.
        watchParent(System.getenv("VELLUM_PARENT_PID"));
        System.out.println(startupBanner(config, node.repositoryPort(), node.adminPort(), node.hessianPort(),
                cfg.find(VellumConfigKeys.DB_URL).orElse(null)));
        System.out.println("Press Ctrl-C to stop.");
        node.awaitShutdown();
    }

    /**
     * The line a node prints when it comes up: bound ports and their transport security, the backend, the
     * datastore's durability posture, and the optional subsystems that are on.
     *
     * <p>Pure and separate from {@link #main} so it can be asserted. The banner is the only place several of
     * these postures are ever stated, and a posture nothing checks is one that drifts from what the node is
     * actually doing — which is the failure this method's newest field exists to prevent, so it would be a poor
     * joke to leave the field itself unguarded.
     *
     * @param configuredJdbcUrl the URL as the operator wrote it, <em>before</em> {@code forceWritesIfRequested}
     *                          may have routed it through a {@link StorageDurability} provider. It is compared
     *                          against {@link Config#jdbcUrl()}, which is the URL after that routing; see
     *                          {@link #durabilityPosture}.
     */
    static String startupBanner(Config config, int repositoryPort, int adminPort, int hessianPort,
                                String configuredJdbcUrl) {
        String backend = config.isFleet()
                ? "fleet, shared database" + (config.jdbcPoolSize() > 0
                        ? " (pool " + config.jdbcPoolSize() + ")" : " (unpooled)")
                : "standalone, in-memory";
        String hessian = config.isHessian()
                ? String.format(", hessian :%d %s", hessianPort,
                        config.isHessianTls() ? "[TLS]" : "[plaintext]")
                : "";
        String events = config.tuning().eventsEnabled() ? ", live events on (SSE)" : "";
        String blobs = config.tuning().blobDir() != null ? ", attachments on (" + config.tuning().blobDir() + ")" : "";
        boolean presenceOn = config.tuning().presenceEnabled()
                && useJetty(config.tuning().httpProvider());
        boolean presenceFleet = presenceOn && "jdbc".equalsIgnoreCase(config.tuning().presenceRelay()) && config.isFleet();
        String presence = presenceOn ? ", presence on (WebSocket" + (presenceFleet ? ", fleet relay)" : ")") : "";
        // Said on the banner for the same reason [plaintext] is: this is the one channel that puts uncommitted
        // model content on the wire, and an operator who enabled it by copying a config file should see it.
        String speculation = config.tuning().speculationEnabled() && useJetty(config.tuning().httpProvider())
                ? ", speculation on (uncommitted ops previewed, node-local)" : "";
        String durability = durabilityPosture(configuredJdbcUrl, config.jdbcUrl());
        return String.format("Vellum node up — repository :%d %s, admin :%d %s%s (%s)%s%s%s",
                repositoryPort, config.isRepositoryTls() ? "[TLS]" : "[plaintext]",
                adminPort, config.isAdminTls() ? "[TLS]" : "[plaintext]",
                hessian, backend, durability, events, presence + speculation + blobs);
    }

    /**
     * How this node's datastore stands with respect to a power cut, as a bracketed marker beside the ports'
     * {@code [TLS]}/{@code [plaintext]} — or empty when there is no datastore.
     *
     * <h2>Why a banner says this at all</h2>
     * {@code [plaintext]} is on this line because shipping unencrypted by accident is a thing that happens to
     * people. Shipping non-durable by accident is also a thing that happens to people, and it is quieter: a node
     * with {@code vellum.db.force-writes} off and one with it on are indistinguishable — same throughput, same
     * API, same logs, same metrics — until a machine loses power, which may be never. Without a line like this an
     * operator has to already know the setting exists in order to discover they do not have it.
     *
     * <h2>Why it reads the outcome rather than the setting</h2>
     * The posture is decided by comparing the URL the operator configured against the URL the node actually
     * opened. A {@link StorageDurability} provider that forced writes did so by rewriting the URL, so a rewrite
     * <em>is</em> the evidence — and reading the evidence rather than re-reading {@code vellum.db.force-writes}
     * means the banner cannot report a setting that failed to take effect. The launcher does not know, and must
     * not know, what a provider's rewrite looks like; it only knows that something changed.
     *
     * <h2>What each marker claims, and what it does not</h2>
     * <ul>
     *   <li>{@code [forced writes]} — a provider is fsyncing every store write. Note this is <em>installed</em>,
     *       not <em>engaged</em>: a provider's own forced-write counter is what distinguishes those, and no
     *       banner printed at boot could.</li>
     *   <li>{@code [engine-durable by default]} — the engine acknowledges after a durable write <em>in its
     *       default configuration</em>. "by default" is load-bearing: a PostgreSQL running with
     *       {@code synchronous_commit=off} is not power-loss durable and looks identical from a JDBC URL. The
     *       marker names its assumption because a durability claim that does not say what it is assuming is
     *       indistinguishable from one that checked.</li>
     *   <li>{@code [no forced writes]} — a statement about <em>Vellum</em>, not a verdict on the engine. It is
     *       the honest marker for a file-backed H2 store, which is process-crash durable and not power-loss
     *       durable, and equally for an engine nothing here has a fact about. It cannot be wrong, and it names
     *       the setting so a reader can find it.</li>
     * </ul>
     *
     * <p>An in-memory node gets no marker at all: the banner already says {@code standalone, in-memory}, which
     * says more than any durability marker could, and {@code [no forced writes]} there would imply that forcing
     * writes was the missing piece. So every node with a datastore carries a marker and only those do — absence
     * means "nothing to sync", never "not checked".
     *
     * @param configuredJdbcUrl the operator's URL, or null for an in-memory node
     * @param effectiveJdbcUrl  the URL the node opened, after any provider rewrote it
     */
    static String durabilityPosture(String configuredJdbcUrl, String effectiveJdbcUrl) {
        if (effectiveJdbcUrl == null || effectiveJdbcUrl.isBlank()) {
            return "";
        }
        if (!effectiveJdbcUrl.equals(configuredJdbcUrl)) {
            return " [forced writes]";
        }
        return AlreadyDurableEngines.durableByDefault(effectiveJdbcUrl).isPresent()
                ? " [engine-durable by default]"
                : " [no forced writes]";
    }

    /**
     * Start the parent-death watchdog from a {@code VELLUM_PARENT_PID} string. When the parent PID is set but its
     * process is already gone (a hard-killed launcher whose child somehow outlived it), exit at once; otherwise poll
     * and exit when the parent later dies. {@code System.exit(0)} runs the registered shutdown hook, which stops the
     * node and releases its files/ports. A blank or unparseable value disables the watchdog (e.g. a hand-run server).
     */
    private static void watchParent(String parentPidValue) {
        if (parentPidValue == null || parentPidValue.isBlank()) {
            return;
        }
        long parentPid;
        try {
            parentPid = Long.parseLong(parentPidValue.trim());
        } catch (NumberFormatException notAPid) {
            return;
        }
        Runnable exit = () -> {
            System.err.println("Vellum node: launching process " + parentPid
                    + " has exited — shutting down to release the workspace database and ports.");
            System.exit(0);
        };
        Optional<ParentProcessWatchdog> watchdog =
                ParentProcessWatchdog.forParentPid(parentPid, Duration.ofSeconds(2), exit);
        watchdog.ifPresentOrElse(ParentProcessWatchdog::start, exit); // absent ⇒ parent already gone ⇒ exit now
    }
}
