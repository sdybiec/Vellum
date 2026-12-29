package com.humanfactor.emf.repository.config;

import java.util.List;

/**
 * The registry of Vellum server configuration keys (production-readiness PROD-06) — the single source of
 * truth for boot validation ({@link #SCHEMA}) and the documented config reference
 * ({@code docs/config-reference.md}, generated from {@link ConfigSchema#toMarkdown()}). Secrets (DB password,
 * TLS keystore password, keyring master) are declared here but resolved through the {@link SecretsProvider},
 * never stored in a config source.
 */
public final class VellumConfigKeys {

    private VellumConfigKeys() {
    }

    // Store.
    public static final String DB_URL = "vellum.db.url";
    public static final String DB_USER = "vellum.db.user";
    public static final String DB_PASSWORD = "vellum.db.password";               // secret
    public static final String DB_POOL_SIZE = "vellum.db.pool.size";

    // Transport (two ports: the client-facing repository port and the operator admin port).
    public static final String REPOSITORY_PORT = "vellum.repository.port";
    public static final String ADMIN_PORT = "vellum.admin.port";
    public static final String HESSIAN_PORT = "vellum.hessian.port";
    public static final String WORKER_THREADS = "vellum.worker.threads";
    public static final String HTTP_PROVIDER = "vellum.http.provider";
    public static final String REQUEST_TIMEOUT = "vellum.request.timeout";
    public static final String REQUEST_MAX_BYTES = "vellum.request.max-bytes";
    public static final String IMPORT_MAX_BYTES = "vellum.import.max-bytes";
    public static final String EVENTS_ENABLED = "vellum.events.enabled";
    public static final String PRESENCE_ENABLED = "vellum.presence.enabled";
    public static final String PRESENCE_RELAY = "vellum.presence.relay";
    /**
     * Opt in to the speculation WebSocket — a peer's <em>uncommitted</em> operations, previewed live
     * (offline-client spec §10.6, ADR 0006 phase 5).
     *
     * <p>Separate from {@link #PRESENCE_ENABLED} on purpose. Every other push channel in Vellum carries pointers and
     * never payloads; this one carries model content, because an uncommitted operation <em>is</em> the content and
     * there is nothing to pull. An operator must therefore be able to run presence — "show me who else is here" —
     * without also fanning out everyone's work-in-progress, which a single flag would have made one decision.
     */
    public static final String SPECULATION_ENABLED = "vellum.speculation.enabled";
    /** Comma-separated browser Origins allowed cross-origin (SPA/CORS, ADR 0015); empty ⇒ same-origin only. */
    public static final String ALLOWED_ORIGINS = "vellum.allowed.origins";
    /** Directory of a built SPA the server serves at {@code /} off its own origin (ADR 0015 phase 5); absent ⇒ API-only. */
    public static final String UI_DIR = "vellum.ui.dir";
    public static final String BLOB_DIR = "vellum.blob.dir";
    public static final String REPOSITORY_TLS_KEYSTORE = "vellum.repository.tls.keystore";
    public static final String REPOSITORY_TLS_PASSWORD = "vellum.repository.tls.password"; // secret (optional)
    public static final String ADMIN_TLS_KEYSTORE = "vellum.admin.tls.keystore";
    public static final String ADMIN_TLS_PASSWORD = "vellum.admin.tls.password";           // secret (optional)
    public static final String HESSIAN_TLS_KEYSTORE = "vellum.hessian.tls.keystore";
    public static final String HESSIAN_TLS_PASSWORD = "vellum.hessian.tls.password";       // secret (optional)

    // Authentication seam. vellum.auth.provider selects the identity provider: the built-in vellum.users map
    // (memory, the development default), a directory bind (ldap, +the two ldap keys), or OIDC bearer-token
    // verification (oidc, +the oidc keys).
    public static final String AUTH_PROVIDER = "vellum.auth.provider";
    public static final String AUTH_LDAP_URL = "vellum.auth.ldap.url";
    public static final String AUTH_LDAP_DN_PATTERN = "vellum.auth.ldap.dn-pattern";
    public static final String AUTH_OIDC_ISSUER = "vellum.auth.oidc.issuer";
    public static final String AUTH_OIDC_AUDIENCE = "vellum.auth.oidc.audience";
    public static final String AUTH_OIDC_JWKS_URI = "vellum.auth.oidc.jwks-uri";
    public static final String AUTH_OIDC_USERNAME_CLAIM = "vellum.auth.oidc.username-claim";
    // Local credential-store provider (oidc's opposite: Vellum is the IdP). The pepper and bootstrap password
    // resolve through the SecretsProvider (VELLUM_SECRET_*) when supplied that way, else as plain config values.
    public static final String AUTH_LOCAL_PBKDF2_ITERATIONS = "vellum.auth.local.pbkdf2-iterations";
    public static final String AUTH_LOCAL_PEPPER = "vellum.auth.local.pepper";
    public static final String AUTH_LOCAL_BOOTSTRAP_USERNAME = "vellum.auth.local.bootstrap-username";
    public static final String AUTH_LOCAL_BOOTSTRAP_PASSWORD = "vellum.auth.local.bootstrap-password";
    // Local provider account protection (Phase 3): failed-login backoff and password policy — both opt-in (off at 0).
    public static final String AUTH_LOCAL_MAX_LOGIN_FAILURES = "vellum.auth.local.max-login-failures";
    public static final String AUTH_LOCAL_LOCKOUT_SECONDS = "vellum.auth.local.lockout-seconds";
    public static final String AUTH_LOCAL_MIN_PASSWORD_LENGTH = "vellum.auth.local.min-password-length";
    public static final String AUTH_LOCAL_PASSWORD_DENYLIST = "vellum.auth.local.password-denylist";
    public static final String USERS = "vellum.users";
    public static final String OPERATORS = "vellum.operators";

    // Quotas.
    public static final String IDENTITY_MAX_COMMITS = "vellum.identity.max-commits";
    public static final String IDENTITY_MAX_OPERATIONS = "vellum.identity.max-operations";

    // Overload protection + observability (runtime-mutable — the incident-response knobs).
    public static final String RATE_LIMIT_MAX = "vellum.ratelimit.max";
    public static final String RATE_LIMIT_WINDOW = "vellum.ratelimit.window";
    public static final String ADMISSION_MAX_CONCURRENT = "vellum.admission.max-concurrent";
    public static final String LOG_LEVEL = "vellum.log.level";
    public static final String TRACING_SAMPLE_RATE = "vellum.tracing.sample-rate";

    // Engine.
    public static final String SNAPSHOT_INTERVAL = "vellum.snapshot.interval";

    // Snapshot cache (the store↔engine middle tier; docs/snapshot-cache.md).
    public static final String CACHE_ENABLED = "vellum.cache.enabled";
    public static final String CACHE_BUDGET = "vellum.cache.budget";
    public static final String CACHE_DISABLED_TENANTS = "vellum.cache.disabled-tenants";
    public static final String CACHE_REUSE_PROFILER_SAMPLE_RATE = "vellum.cache.reuse-profiler.sample-rate";

    // Governance — data residency (PROD-16; docs/governance.md).
    public static final String GOVERNANCE_REGION = "vellum.governance.region";
    public static final String GOVERNANCE_TENANT_REGIONS = "vellum.governance.tenant-regions";
    public static final String GOVERNANCE_PROJECT_TENANTS = "vellum.governance.project-tenants";

    // Crypto.
    public static final String KEYRING_MASTER = "vellum.keyring.master";         // secret

    // Operations — the controls the production-readiness rows claim, wired at the composition root.
    public static final String DB_MIGRATE = "vellum.db.migrate";
    public static final String DB_RESILIENCE = "vellum.db.resilience";
    public static final String AUDIT_WORM_RETENTION = "vellum.audit.worm.retention";
    public static final String RETENTION_INTERVAL = "vellum.retention.interval";
    public static final String RETENTION_KEEP_VERSIONS = "vellum.retention.keep-versions";
    public static final String RETENTION_ARCHIVE_DIR = "vellum.retention.archive.dir";
    public static final String BACKUP_DIR = "vellum.backup.dir";
    public static final String ADMIN_CONSOLE = "vellum.admin.console";
    public static final String ENCRYPTION_AT_REST = "vellum.encryption.at-rest";
    public static final String TENANTS = "vellum.tenants";
    public static final String SOFT_CONFLICT_INTERVAL = "vellum.soft-conflicts.interval";
    public static final String SOFT_CONFLICT_CONTAINMENT = "vellum.soft-conflicts.containment-features";

    // Settings that had a `withX` builder and no key, so only an embedder could reach them. Each one was
    // declared UNTUNED in CompositionSurfaceTest with its reason; these are those decisions, taken.
    public static final String DRAIN_TIMEOUT = "vellum.drain.timeout";
    public static final String EVENTS_MAX_STREAMS = "vellum.events.max-streams";
    public static final String EVENTS_REAUTHORIZATION_INTERVAL = "vellum.events.reauthorization-interval";
    public static final String CAMPAIGN_LEASE = "vellum.campaign.lease";
    public static final String CAMPAIGN_MAX_ATTEMPTS = "vellum.campaign.max-attempts";
    public static final String STORE_REENCODE_ON_READ = "vellum.store.reencode-on-read";
    public static final String SYNC_LOCK_LEASE = "vellum.sync.lock-lease";
    public static final String COMMIT_TOKEN_RETENTION = "vellum.commit.token-retention";
    public static final String DB_FORCE_WRITES = "vellum.db.force-writes";

    /** The full schema — validate against this on boot; render this into the config reference doc. */
    public static final ConfigSchema SCHEMA = new ConfigSchema(List.of(
            ConfigKey.required(DB_URL, "JDBC URL of the shared store (omit for a standalone in-memory node)"),
            ConfigKey.optional(DB_USER, null,
                    "Database username. There is no default: absent, the node connects with no "
                            + "credentials at all (DriverManager.getConnection(url)), which is the "
                            + "identity an H2 file store created by an unconfigured node is owned by. "
                            + "H2 binds a store to whichever identity created it, so adding sa to an "
                            + "existing unconfigured store makes it unopenable, and removing it from a "
                            + "store created as sa does the same. Set it before the store exists, not "
                            + "after"),
            ConfigKey.secret(DB_PASSWORD, "Database password"),
            ConfigKey.optional(DB_POOL_SIZE, "10", "Max pooled connections on the fleet path (0 = unpooled)"),
            ConfigKey.optional(DB_FORCE_WRITES, "false",
                    "fsync every store write so a power cut cannot lose an acknowledged commit. H2 does not "
                            + "fsync on commit at any WRITE_DELAY, so a file-backed node is process-crash "
                            + "durable and not power-loss durable without this. Costs ~3.2 fsyncs per commit; "
                            + "needs a StorageDurability provider on the classpath (repository-h2 for H2) and "
                            + "refuses to start without one"),
            ConfigKey.optional(REPOSITORY_PORT, "8080", "Client-facing repository HTTP(S) port (0 = ephemeral)"),
            ConfigKey.optional(ADMIN_PORT, "8081", "Operator admin HTTP(S) port (0 = ephemeral)"),
            ConfigKey.optional(HESSIAN_PORT, null, "Legacy Hessian binary-RPC port on embedded Jetty (omit to disable; internal/trusted network only)"),
            ConfigKey.optional(WORKER_THREADS, "16", "Repository-port request worker threads"),
            ConfigKey.optional(HTTP_PROVIDER, "auto", "HTTP server provider: auto (default — embedded Jetty 12 when its jars are on the classpath, else the zero-dependency com.sun JDK host), jetty (force embedded Jetty; HTTP/2, real per-request timeout, WebSocket presence), or jdk (force the lean com.sun host)"),
            ConfigKey.optional(REQUEST_TIMEOUT, "30s", "Server-side per-request receive/response deadline (e.g. 30s, 2m)"),
            ConfigKey.optional(REQUEST_MAX_BYTES, "268435456", "Largest request body either port will parse (256 MiB by default). Unlike the other edge controls this defaults to ON: an RPC skeleton deserialises a call's whole argument graph before any guarded code runs, so an absent ceiling is unbounded decoding rather than a neutral default. Over it, the JSON port and a declared Content-Length on the binary port answer 413; a chunked binary body is stopped at the same ceiling while being read."),
            ConfigKey.optional(IMPORT_MAX_BYTES, "1073741824", "Largest history bundle POST /projects/{id}/importHistoryBinary will read (1 GiB by default, and never more than one Java array holds). A ceiling of its own because a history is a whole project by design: under vellum.request.max-bytes a base64 bundle of a hundred-thousand-track library was refused. The session is resolved before the body is read."),
            ConfigKey.optional(EVENTS_ENABLED, "false", "Opt in to publishing version-event notifications over the GET /projects/{id}/events SSE stream so clients auto-update on commit (best-effort; node-local in a fleet). Off by default: the stream is heartbeat-only until enabled."),
            ConfigKey.optional(PRESENCE_ENABLED, "false", "Opt in to the ephemeral presence WebSocket at GET /presence/{id} so clients see who else is editing a project (advisory; READ-gated; node-local; requires the jetty http provider). Off by default."),
            ConfigKey.optional(PRESENCE_RELAY, "none", "Cross-node presence fan-out: none (node-local, default) or jdbc (fleet-wide over the shared DB, so a user on one node is visible to peers on another). jdbc requires a configured datasource; it is best-effort and adds no durability."),
            ConfigKey.optional(SPECULATION_ENABLED, "false", "Opt in to the speculation WebSocket at GET /speculation/{id}, which fans a peer's UNCOMMITTED operations out to the project's other editors for live preview (READ-gated; node-local always, since relaying it would mean writing uncommitted content to the shared DB; requires the jetty http provider). Off by default, and deliberately a separate flag from vellum.presence.enabled: this is the only push channel that carries model content rather than pointers, so running presence must not imply running it."),
            ConfigKey.optional(ALLOWED_ORIGINS, null, "Comma-separated browser Origins allowed cross-origin for the SPA client (CORS, ADR 0015), e.g. https://app.example.com. Empty (default) ⇒ same-origin only; a same-origin browser needs no entry."),
            ConfigKey.optional(UI_DIR, null, "Directory of a built single-page app the server serves at / off its own origin (ADR 0015 phase 5 — the web-tech desktop host points this at its bundled UI so the SPA's absolute asset paths and the offline engine's secure context work same-origin). Absent (default) ⇒ the server is API-only."),
            ConfigKey.optional(BLOB_DIR, null, "Directory backing the content-addressed blob store behind the attachment endpoints POST /blobs and GET /blobs/{hash} (spec §14.6). Absent (default) ⇒ the blob endpoints are not routed and a client attaching a file gets \"no route\"; set it and attachments work against this server. Filesystem-backed, so blobs outlive a restart — unlike the in-memory store the desktop-embedded local server uses for its throwaway workspace."),
            ConfigKey.optional(REPOSITORY_TLS_KEYSTORE, null, "Repository-port TLS keystore (PKCS#12); omit for plaintext"),
            ConfigKey.optionalSecret(REPOSITORY_TLS_PASSWORD, "Repository-port TLS keystore password"),
            ConfigKey.optional(ADMIN_TLS_KEYSTORE, null, "Admin-port TLS keystore (PKCS#12); omit for plaintext"),
            ConfigKey.optionalSecret(ADMIN_TLS_PASSWORD, "Admin-port TLS keystore password"),
            ConfigKey.optional(HESSIAN_TLS_KEYSTORE, null, "Hessian-port TLS keystore (PKCS#12); omit for plaintext"),
            ConfigKey.optionalSecret(HESSIAN_TLS_PASSWORD, "Hessian-port TLS keystore password"),
            ConfigKey.optional(AUTH_PROVIDER, "memory", "Authentication provider(s): memory (the vellum.users map), ldap (bind against a directory), oidc (verify OIDC/JWT bearer tokens), or local (Vellum's own hashed username/password store). A comma-separated list is an ordered fallback chain tried first-to-last — e.g. ldap,local makes the local store a break-glass admin path that still works when the directory rejects an account or is unreachable"),
            ConfigKey.optional(AUTH_LDAP_URL, null, "LDAP(S) provider URL, required when vellum.auth.provider=ldap (e.g. ldaps://ldap.example.com:636)"),
            ConfigKey.optional(AUTH_LDAP_DN_PATTERN, null, "LDAP bind-DN pattern with {0} for the username, required when vellum.auth.provider=ldap (e.g. uid={0},ou=people,dc=example,dc=com)"),
            ConfigKey.optional(AUTH_OIDC_ISSUER, null, "OIDC issuer (iss) URL, required when vellum.auth.provider=oidc (e.g. https://idp.example.com/realms/vellum)"),
            ConfigKey.optional(AUTH_OIDC_AUDIENCE, null, "Expected token audience (aud), required when vellum.auth.provider=oidc"),
            ConfigKey.optional(AUTH_OIDC_JWKS_URI, null, "JWKS URI whose RSA/EC/Ed25519 keys verify token signatures, required when vellum.auth.provider=oidc (e.g. https://idp.example.com/.../certs)"),
            ConfigKey.optional(AUTH_OIDC_USERNAME_CLAIM, "preferred_username", "Token claim used as the principal under the oidc provider (falls back to sub)"),
            ConfigKey.optional(AUTH_LOCAL_PBKDF2_ITERATIONS, "600000", "PBKDF2 iteration count (work factor) for the local provider's password hashing"),
            ConfigKey.optional(AUTH_LOCAL_PEPPER, null, "Optional server-wide pepper HMAC'd into local password hashes (prefer VELLUM_SECRET_*); kept out of the datastore. Rotating it (or adding/removing it) invalidates every existing local verifier — a reset migration, not a hot swap (see authentication-and-access-control.md)"),
            ConfigKey.optional(AUTH_LOCAL_BOOTSTRAP_USERNAME, null, "If set with a bootstrap password, seeds this admin user into the local store once when absent"),
            ConfigKey.optional(AUTH_LOCAL_BOOTSTRAP_PASSWORD, null, "Bootstrap admin password for the local provider (prefer VELLUM_SECRET_*); used only to seed a missing bootstrap user"),
            ConfigKey.optional(AUTH_LOCAL_MAX_LOGIN_FAILURES, "5", "Consecutive failed logins before the local provider locks an account with exponential backoff; 0 disables lockout"),
            ConfigKey.optional(AUTH_LOCAL_LOCKOUT_SECONDS, "60", "Base lockout window (seconds) for the local provider's failed-login backoff; doubles per further failure up to a cap"),
            ConfigKey.optional(AUTH_LOCAL_MIN_PASSWORD_LENGTH, "0", "Minimum length the local provider requires of new passwords; 0 disables the length check"),
            ConfigKey.optional(AUTH_LOCAL_PASSWORD_DENYLIST, null, "Comma-separated passwords the local provider rejects (breached/common); matched case-insensitively"),
            ConfigKey.optional(USERS, "admin:admin", "memory-provider auth: user:password[,user:password] (select vellum.auth.provider=ldap for a directory in production)"),
            ConfigKey.optional(OPERATORS, null, "Usernames granted the operator role (default: the first user)"),
            ConfigKey.mutableOptional(IDENTITY_MAX_COMMITS, null, "Per-identity commit budget (omit for uncapped)"),
            ConfigKey.mutableOptional(IDENTITY_MAX_OPERATIONS, null, "Per-identity operation budget (omit for uncapped)"),
            ConfigKey.mutableOptional(RATE_LIMIT_MAX, null, "Per-key request limit per window (omit to disable the rate limiter)"),
            ConfigKey.mutableOptional(RATE_LIMIT_WINDOW, "1s", "Rate-limit window length (e.g. 1s, 500ms)"),
            ConfigKey.mutableOptional(ADMISSION_MAX_CONCURRENT, null, "Max concurrent in-flight requests (omit to disable the load-shedder)"),
            ConfigKey.mutableOptional(LOG_LEVEL, "INFO", "Root log level: TRACE/DEBUG/INFO/WARN/ERROR/OFF (Logback binding)"),
            ConfigKey.mutableOptional(TRACING_SAMPLE_RATE, "0", "Trace sampling rate (0 = off, 1 = every trace, N = ~1-in-N)"),
            ConfigKey.optional(SNAPSHOT_INTERVAL, "5", "Versions between full snapshots"),
            ConfigKey.optional(CACHE_ENABLED, "true", "Wrap the store with the snapshot cache (docs/snapshot-cache.md)"),
            ConfigKey.optional(CACHE_BUDGET, "256MB", "Snapshot-cache byte budget; hot-reloadable at runtime"),
            ConfigKey.optional(CACHE_DISABLED_TENANTS, null, "Tenants whose projects bypass the cache (plaintext opt-out)"),
            ConfigKey.optional(CACHE_REUSE_PROFILER_SAMPLE_RATE, "0", "Reuse-distance diagnostic sampling (0 = off, N = 1-in-N)"),
            ConfigKey.optional(GOVERNANCE_REGION, null,
                    "This node's region. Unset = residency enforcement off; set = every project-scoped call "
                            + "refuses a tenant pinned elsewhere (HTTP 451)"),
            ConfigKey.optional(GOVERNANCE_TENANT_REGIONS, null,
                    "Tenant region pins, tenant=region,...; an unlisted tenant is servable anywhere"),
            ConfigKey.optional(GOVERNANCE_PROJECT_TENANTS, null,
                    "Project ownership, project=tenant,...; an unlisted project belongs to the default tenant"),
            ConfigKey.secret(KEYRING_MASTER, "Master key protecting the tenant keyring"),
            ConfigKey.optional(DB_MIGRATE, "migrate",
                    "Schema handling at boot on the fleet path (PROD-02): migrate (default — apply every "
                            + "pending migration, idempotent, safe when nodes race), verify (fail fast unless the "
                            + "schema is exactly current, for deployments that migrate out of band), or off. Ignored "
                            + "without a datasource."),
            ConfigKey.optional(DB_RESILIENCE, "true",
                    "Wrap the datasource's connection acquisition, and the keyring's key acquisition, in bounded "
                            + "retry with exponential backoff plus a circuit breaker (PROD-12), so a momentary blip "
                            + "is ridden out and a sustained outage fails fast instead of queueing every request "
                            + "onto a dead dependency. The two have separate breakers, so a failing keyring does not "
                            + "trip the database's. Crypto stays fail-closed either way: a refused key is never "
                            + "retried, and never counted as a failure. Set false to hand the raw pool to the "
                            + "stores and the raw keyring to the cipher."),
            ConfigKey.optional(AUDIT_WORM_RETENTION, null,
                    "Retention floor for the tamper-evident WORM audit chain (PROD-16), e.g. 2555d. Set it and "
                            + "every audit event is additionally sealed into a hash chain that GET /admin/audit/"
                            + "integrity verifies and that refuses to drop a record before its floor elapses or "
                            + "while under legal hold. Absent (default) ⇒ the audit trail is the durable log alone."),
            ConfigKey.optional(RETENTION_INTERVAL, null,
                    "How often the node sweeps every project for prunable history and orphaned versions (PROD-09), "
                            + "e.g. 24h. Each sweep archives then deletes, skipping anything a head still needs or "
                            + "a legal hold covers, and audits every removal. Absent (default) ⇒ no scheduled "
                            + "sweep; an operator can still run the retention campaign on demand."),
            ConfigKey.optional(RETENTION_KEEP_VERSIONS, "50",
                    "How many of a branch's most recent versions the scheduled sweep keeps before older interior "
                            + "history becomes prunable. The root and the head are never selected."),
            ConfigKey.optional(RETENTION_ARCHIVE_DIR, null,
                    "Directory a prune archives each version into before deleting it (PROD-09) -- point it at a "
                            + "mounted object-storage bucket, a WORM volume or an NFS export for cold storage. "
                            + "Versions are written in exactly the form the live store held them, so with "
                            + "encryption at rest the archive is ciphertext and a crypto-shred makes it "
                            + "unreadable too -- a plaintext archive would be a recovery path around the shred. "
                            + "Absent (default) => a prune deletes without archiving."),
            ConfigKey.optional(BACKUP_DIR, null,
                    "Directory a model upgrade writes its backup into: the whole store, read back and checked, before "
                            + "the first project is changed. Put it on a disk with room for the store and, in a fleet, on "
                            + "one every node can reach. The files are never deleted by the server, and hold what the "
                            + "admin port's backup holds, so with encryption at rest they are ciphertext. Absent "
                            + "(default) => an upgrade is refused unless its operator says to run without a backup."),
            ConfigKey.optional(ENCRYPTION_AT_REST, "false",
                    "Seal every version with its project's tenant data key before it reaches the store (spec "
                            + "\u00a714.5), so the fleet database holds ciphertext and a tenant's history is "
                            + "readable only with that tenant's key -- which is what makes the PROD-10 "
                            + "crypto-shred delete an erasure rather than a status change. Requires "
                            + "vellum.keyring.master; keys are derived from it and a per-tenant salt held in "
                            + "tenant_key_salts, so they survive a restart and are destroyed for good by a "
                            + "shred. IRREVERSIBLE DIRECTION OF TRAVEL: enabling it over a store that already "
                            + "holds plaintext versions makes those versions unreadable, and disabling it over "
                            + "a store that holds ciphertext does the same, so switch it on at provisioning "
                            + "time, not on a populated store."),
            ConfigKey.optional(SOFT_CONFLICT_INTERVAL, null,
                    "How often the node checks every project's branch heads for model-integrity violations -- "
                            + "soft conflicts (spec §8.5), e.g. 6h. These are global and expensive, which is why "
                            + "they run here and not on the commit path, and why they are advisory: a violation "
                            + "is reported, never a refused commit. The one that cannot be found any other way "
                            + "is a containment cycle -- two clients each moving one element under the other, "
                            + "each side legal alone -- which no pair of operations and no single commit can "
                            + "see. Absent (default) ⇒ no scheduled sweep; the admin surface can still check one "
                            + "project on demand."),
            ConfigKey.optional(SOFT_CONFLICT_CONTAINMENT, null,
                    "Feature names that hold containment (parent→child), comma-separated, e.g. "
                            + "chapters,sections. Required for the single-container and containment-acyclic "
                            + "checks to look at anything: the server stores metamodels as opaque .ecore bytes "
                            + "and so cannot read EReference.isContainment() for itself. Absent, those two "
                            + "constraints are installed and INERT -- they walk no edges and report nothing -- "
                            + "while the referential-integrity and sibling-uniqueness checks, which need no "
                            + "policy, still run. Boot logs which of the two states this node is in. THIS IS "
                            + "THE COARSE FORM AND IS NO LONGER AT PARITY WITH A PUBLISHED POLICY (ADR 0018 "
                            + "section 6.5): a client publishes Type.feature pairs derived from the metamodel, "
                            + "which tell a containment reference apart from a cross-reference reusing its "
                            + "name, and a bare name here cannot -- so it is containment for EVERY type that "
                            + "carries the feature. That is the safe direction, over-owning rather than "
                            + "stranding a child, and it is why this key stays a name list: a precise "
                            + "vocabulary runs to a few hundred entries and is not hand-writable. A fallback "
                            + "for projects shared before publishing existed, not a substitute for one."),
            ConfigKey.optional(TENANTS, null,
                    "Tenants to provision at boot, comma-separated (e.g. acme,euCo). Each is registered ACTIVE "
                            + "with the tenant lifecycle (PROD-10) so it can be suspended, resumed, held and "
                            + "deleted from the admin surface, and so a suspended tenant's projects refuse "
                            + "writes. Absent, only the default tenant exists."),
            ConfigKey.optional(ADMIN_CONSOLE, "false",
                    "Run the operator CLI (PROD-18) on this process's stdin/stdout after boot, so an attached "
                            + "terminal (docker run -it, a systemd console) drives the same AdminControlApi the "
                            + "admin port fronts, with the same operator auth and admin-action audit."),
            ConfigKey.optional(DRAIN_TIMEOUT, "0s",
                    "How long a shutdown waits for in-flight requests to finish before forcing sockets closed "
                            + "(PROD-04, spec §14.7), e.g. 30s. This is the setting that makes a rolling "
                            + "deploy invisible to clients: the default of 0s severs whatever is in flight, "
                            + "which for a large commit is a client-visible failure on every node restart. Size "
                            + "it above your slowest ordinary request and below your orchestrator's kill "
                            + "deadline -- past that the platform sends SIGKILL and the drain is moot."),
            ConfigKey.optional(EVENTS_MAX_STREAMS, "256",
                    "How many version-event SSE streams this node admits at once (PROD-14) -- the explicit "
                            + "follower budget. Streams have their own executor and permits, so this does not "
                            + "come out of vellum.worker.threads or the load shedder. Subscribing past it is "
                            + "refused with 503 + Retry-After; watch vellum_event_streams_open against it."),
            ConfigKey.optional(EVENTS_REAUTHORIZATION_INTERVAL, "20s",
                    "How often an already-open event stream or presence socket re-runs the authorization gate "
                            + "that admitted it -- the window in which a session that has expired or been logged "
                            + "out keeps receiving. Revocation of a role does not wait for this: it is pushed and "
                            + "severs the connection at once, so this covers only what nothing can announce. One "
                            + "key drives both transports deliberately, because an operator who tightened the "
                            + "window on SSE and left it open on WebSocket would have tightened nothing."),
            ConfigKey.optional(CAMPAIGN_LEASE, "30s",
                    "How long a node's claim on a campaign (PROD-11) stays valid between checkpoints. Another "
                            + "node takes over an expired lease, so this is the delay before a crashed node's "
                            + "campaign resumes -- and the window in which a merely SLOW node can have its "
                            + "in-progress item taken. Set it above the slowest single item, not the slowest "
                            + "campaign: it is renewed at every checkpoint."),
            ConfigKey.optional(CAMPAIGN_MAX_ATTEMPTS, "3",
                    "How many times a campaign tries one item before recording it as failed and moving on "
                            + "(PROD-11) -- 1 try plus N-1 retries. A campaign never abandons the run for one "
                            + "bad item; this bounds how long it dwells on it."),
            ConfigKey.optional(COMMIT_TOKEN_RETENTION, "30d",
                    "How long the server knows a commit again by its idempotency token (spec 14.3). A client that lost the "
                            + "answer to a commit and asks again within this time gets the version it had made; later it "
                            + "is told that its base is stale, and its own change comes back in an update, as a conflict "
                            + "for example. So set it above the longest time a workspace may be offline. Each commit "
                            + "costs one small row until then. 0s keeps them until the project is deleted."),
            ConfigKey.optional(SYNC_LOCK_LEASE, "30s",
                    "How long a granted `sync` lock (spec 7.3) stays valid before another client may break it "
                            + "open. This is NOT sized to how long a sync takes -- a lock is held for a measured "
                            + "p95 of 1ms, so the default is around 30,000x the typical hold. It is sized to the "
                            + "case where the holder never releases because its process died: until the lease "
                            + "expires, that project is locked. Lowering it speeds recovery from a dead client "
                            + "and risks expiring under a LIVE one, which lets a contender break in and defeats "
                            + "the mutual exclusion sync exists to provide -- so set it above the slowest "
                            + "legitimate hold on your slowest substrate, not near the median."),
            ConfigKey.optional(STORE_REENCODE_ON_READ, "false",
                    "Rewrite a version in the current blob format when a read finds it in an older one "
                            + "(PROD-01) -- lazy, traffic-driven format migration, so warm history converges "
                            + "without a maintenance window. Off by default because it turns reads into writes: "
                            + "enable it deliberately during a format rollout, and note that cold history is "
                            + "never reached this way and still needs a campaign.")));
}
