# Vellum server configuration reference

Generated from `config.VellumConfigKeys.SCHEMA` (the source of truth — `ConfigSchema.toMarkdown()`). See the
production-readiness note PROD-06 for the design.

The runnable server (`launch.ServerLauncher`) reads its configuration through this schema —
`ServerLauncher.Config.from(config.Config)` maps each `vellum.*` key below to the launch config, so ports,
worker threads, connection-pool size, quotas, and TLS are all typed, documented keys rather than ad-hoc
environment reads.

## How configuration is resolved

- **Layered sources, in precedence order** (earlier wins): environment variables → config file
  (`vellum.properties`) → built-in defaults. A key is looked up in each source until one has it.
- **Environment mapping:** a key `vellum.db.url` is read from `VELLUM_DB_URL` (uppercase; `.` and `-` → `_`).
- **Typed, fail-fast:** numeric/boolean/duration accessors reject malformed values naming the offending key;
  durations are written like `500ms`, `30s`, `5m`, `2h`, `1d`.
- **Boot validation:** `Config.validate(VellumConfigKeys.SCHEMA)` reports **every** missing/invalid key at
  once, so a misconfigured deployment surfaces its full error set on the first boot.

## Secrets are never in config files

Keys marked **Secret** are resolved through the `SecretsProvider`, not any config source — so credentials stay
out of files and images. The default binding reads injected environment: a secret `vellum.db.password` comes
from **`VELLUM_SECRET_DB_PASSWORD`** (a leading `vellum.` is dropped). A Vault/KMS binding implements the same
one-method seam. Secrets are returned as `char[]` (wipeable) and never logged.

## Runtime-mutable keys (retune without a restart)

Keys marked **Mutable** can be retuned live through the operator control surface — no restart. Boot loads and
validates the layered config once; a `MutableConfig` overlay then holds runtime overrides for the mutable keys,
and the owning subsystem re-reads its setting on each change. This is the incident-response path: raise a rate
limit under abuse, drop the admission cap under an OOM risk, then revert.

- **Set:** `AdminControlApi.setConfig(session, key, value)` — operator-gated, validated the same way boot is
  (an unknown key, a boot-only key, or a malformed value is rejected), applied live, and written to the admin
  **audit log** (`config-set`). `resetConfig(session, key)` clears the override, reverting to the boot value.
- **Read:** `configEntries(session)` returns each mutable key's effective value, its default, and whether it is
  currently overridden.
- **Over the admin HTTP port** (`AdminHttpClient` / the operator console): `GET /admin/config` lists the
  mutable keys; `POST /admin/config/{key}` with body `{"value":"…"}` retunes one; `POST /admin/config/{key}/reset`
  reverts it. A boot-only or unknown key returns `400`, a non-operator `403`, and an unwired node `501`.
- **From the operator CLI** ([`AdminCli`](admin-control.md)): `config` lists the mutable keys and their
  effective values, `config-set <key> <value>` retunes one, `config-reset <key>` reverts it.
- **Quota budgets by dimension.** `vellum.identity.max-*` above drives the launcher-wired identity budget. The
  other registered quota dimensions (tenant, project, branch, role) are retuned **by name** rather than by a
  config key — `AdminControlApi.setQuotaBudget(quota, maxCommits, maxOperations)` / `POST
  /admin/quotas/{q}/budget` / CLI `quota-budget <quota> <maxCommits> <maxOperations>` — since which of them a
  deployment wires is a deployment choice, not a fixed key. `-1` leaves a dimension uncapped.
- **Scope today:** `vellum.ratelimit.max` / `vellum.ratelimit.window` (the per-key `RateLimiter`),
  `vellum.admission.max-concurrent` (the `LoadShedder`), `vellum.identity.max-commits` /
  `vellum.identity.max-operations` (the per-identity `CommitQuota` budget), `vellum.log.level` (the root log
  level, applied to a Logback binding), and `vellum.tracing.sample-rate` (the `SamplingTracer` in front of the
  operation-latency tracer). The subsystem-backed knobs (overload protection, the identity budget) are live only
  when that subsystem was enabled at boot — setting a rate limit or a budget does not *create* one that was off
  at startup; `vellum.log.level` and `vellum.tracing.sample-rate` are always present. A lowered budget rejects
  new commits until usage falls back under it (confirmed usage is untouched); in a fleet, apply the budget
  change on every node. Trace sampling is **head-based** — the rate gates whole traces (`0` off, `1` all,
  `N` ~1-in-N), so a sampled trace is never missing spans; applying a log level is best-effort (Logback).
- **Boot-only keys** (Mutable = no) reject a runtime `setConfig`; change them in config and restart.

## Keys

| Key | Required | Default | Secret | Mutable | Description |
|---|---|---|---|---|---|
| `vellum.db.url` | yes | — | no | no | JDBC URL of the shared store (omit for a standalone in-memory node) |
| `vellum.db.user` | no | — | no | no | Database username. There is no default: absent, the node connects with no credentials at all (DriverManager.getConnection(url)), which is the identity an H2 file store created by an unconfigured node is owned by. H2 binds a store to whichever identity created it, so adding sa to an existing unconfigured store makes it unopenable, and removing it from a store created as sa does the same. Set it before the store exists, not after |
| `vellum.db.password` | yes | — | yes | no | Database password |
| `vellum.db.pool.size` | no | `10` | no | no | Max pooled connections on the fleet path (0 = unpooled) |
| `vellum.db.force-writes` | no | `false` | no | no | fsync every store write so a power cut cannot lose an acknowledged commit. H2 does not fsync on commit at any WRITE_DELAY, so a file-backed node is process-crash durable and not power-loss durable without this. Costs ~3.2 fsyncs per commit; needs a StorageDurability provider on the classpath (repository-h2 for H2) and refuses to start without one |
| `vellum.repository.port` | no | `8080` | no | no | Client-facing repository HTTP(S) port (0 = ephemeral) |
| `vellum.admin.port` | no | `8081` | no | no | Operator admin HTTP(S) port (0 = ephemeral) |
| `vellum.hessian.port` | no | — | no | no | Legacy Hessian binary-RPC port on embedded Jetty (omit to disable; internal/trusted network only) |
| `vellum.worker.threads` | no | `16` | no | no | Repository-port request worker threads |
| `vellum.http.provider` | no | `auto` | no | no | HTTP server provider: auto (default — embedded Jetty 12 when its jars are on the classpath, else the zero-dependency com.sun JDK host), jetty (force embedded Jetty; HTTP/2, real per-request timeout, WebSocket presence), or jdk (force the lean com.sun host) |
| `vellum.request.timeout` | no | `30s` | no | no | Server-side per-request receive/response deadline (e.g. 30s, 2m) |
| `vellum.request.max-bytes` | no | `268435456` | no | no | Largest request body either port will parse (256 MiB by default). Unlike the other edge controls this defaults to ON: an RPC skeleton deserialises a call's whole argument graph before any guarded code runs, so an absent ceiling is unbounded decoding rather than a neutral default. Over it, the JSON port and a declared Content-Length on the binary port answer 413; a chunked binary body is stopped at the same ceiling while being read. |
| `vellum.import.max-bytes` | no | `1073741824` | no | no | Largest history bundle POST /projects/{id}/importHistoryBinary will read (1 GiB by default, and never more than one Java array holds). A ceiling of its own because a history is a whole project by design: under vellum.request.max-bytes a base64 bundle of a hundred-thousand-track library was refused. The session is resolved before the body is read. |
| `vellum.events.enabled` | no | `false` | no | no | Opt in to publishing version-event notifications over the GET /projects/{id}/events SSE stream so clients auto-update on commit (best-effort; node-local in a fleet). Off by default: the stream is heartbeat-only until enabled. |
| `vellum.presence.enabled` | no | `false` | no | no | Opt in to the ephemeral presence WebSocket at GET /presence/{id} so clients see who else is editing a project (advisory; READ-gated; node-local; requires the jetty http provider). Off by default. |
| `vellum.presence.relay` | no | `none` | no | no | Cross-node presence fan-out: none (node-local, default) or jdbc (fleet-wide over the shared DB, so a user on one node is visible to peers on another). jdbc requires a configured datasource; it is best-effort and adds no durability. |
| `vellum.speculation.enabled` | no | `false` | no | no | Opt in to the speculation WebSocket at GET /speculation/{id}, which fans a peer's UNCOMMITTED operations out to the project's other editors for live preview (READ-gated; node-local always, since relaying it would mean writing uncommitted content to the shared DB; requires the jetty http provider). Off by default, and deliberately a separate flag from vellum.presence.enabled: this is the only push channel that carries model content rather than pointers, so running presence must not imply running it. |
| `vellum.allowed.origins` | no | — | no | no | Comma-separated browser Origins allowed cross-origin for the SPA client (CORS, ADR 0015), e.g. https://app.example.com. Empty (default) ⇒ same-origin only; a same-origin browser needs no entry. |
| `vellum.ui.dir` | no | — | no | no | Directory of a built single-page app the server serves at / off its own origin (ADR 0015 phase 5 — the web-tech desktop host points this at its bundled UI so the SPA's absolute asset paths and the offline engine's secure context work same-origin). Absent (default) ⇒ the server is API-only. |
| `vellum.blob.dir` | no | — | no | no | Directory backing the content-addressed blob store behind the attachment endpoints POST /blobs and GET /blobs/{hash} (spec §14.6). Absent (default) ⇒ the blob endpoints are not routed and a client attaching a file gets "no route"; set it and attachments work against this server. Filesystem-backed, so blobs outlive a restart — unlike the in-memory store the desktop-embedded local server uses for its throwaway workspace. |
| `vellum.repository.tls.keystore` | no | — | no | no | Repository-port TLS keystore (PKCS#12); omit for plaintext |
| `vellum.repository.tls.password` | no | — | yes | no | Repository-port TLS keystore password |
| `vellum.admin.tls.keystore` | no | — | no | no | Admin-port TLS keystore (PKCS#12); omit for plaintext |
| `vellum.admin.tls.password` | no | — | yes | no | Admin-port TLS keystore password |
| `vellum.hessian.tls.keystore` | no | — | no | no | Hessian-port TLS keystore (PKCS#12); omit for plaintext |
| `vellum.hessian.tls.password` | no | — | yes | no | Hessian-port TLS keystore password |
| `vellum.auth.provider` | no | `memory` | no | no | Authentication provider(s): memory (the vellum.users map), ldap (bind against a directory), oidc (verify OIDC/JWT bearer tokens), or local (Vellum's own hashed username/password store). A comma-separated list is an ordered fallback chain tried first-to-last — e.g. ldap,local makes the local store a break-glass admin path that still works when the directory rejects an account or is unreachable |
| `vellum.auth.ldap.url` | no | — | no | no | LDAP(S) provider URL, required when vellum.auth.provider=ldap (e.g. ldaps://ldap.example.com:636) |
| `vellum.auth.ldap.dn-pattern` | no | — | no | no | LDAP bind-DN pattern with {0} for the username, required when vellum.auth.provider=ldap (e.g. uid={0},ou=people,dc=example,dc=com) |
| `vellum.auth.oidc.issuer` | no | — | no | no | OIDC issuer (iss) URL, required when vellum.auth.provider=oidc (e.g. https://idp.example.com/realms/vellum) |
| `vellum.auth.oidc.audience` | no | — | no | no | Expected token audience (aud), required when vellum.auth.provider=oidc |
| `vellum.auth.oidc.jwks-uri` | no | — | no | no | JWKS URI whose RSA/EC/Ed25519 keys verify token signatures, required when vellum.auth.provider=oidc (e.g. https://idp.example.com/.../certs) |
| `vellum.auth.oidc.username-claim` | no | `preferred_username` | no | no | Token claim used as the principal under the oidc provider (falls back to sub) |
| `vellum.auth.local.pbkdf2-iterations` | no | `600000` | no | no | PBKDF2 iteration count (work factor) for the local provider's password hashing |
| `vellum.auth.local.pepper` | no | — | no | no | Optional server-wide pepper HMAC'd into local password hashes (prefer VELLUM_SECRET_*); kept out of the datastore. Rotating it (or adding/removing it) invalidates every existing local verifier — a reset migration, not a hot swap (see authentication-and-access-control.md) |
| `vellum.auth.local.bootstrap-username` | no | — | no | no | If set with a bootstrap password, seeds this admin user into the local store once when absent |
| `vellum.auth.local.bootstrap-password` | no | — | no | no | Bootstrap admin password for the local provider (prefer VELLUM_SECRET_*); used only to seed a missing bootstrap user |
| `vellum.auth.local.max-login-failures` | no | `5` | no | no | Consecutive failed logins before the local provider locks an account with exponential backoff; 0 disables lockout |
| `vellum.auth.local.lockout-seconds` | no | `60` | no | no | Base lockout window (seconds) for the local provider's failed-login backoff; doubles per further failure up to a cap |
| `vellum.auth.local.min-password-length` | no | `0` | no | no | Minimum length the local provider requires of new passwords; 0 disables the length check |
| `vellum.auth.local.password-denylist` | no | — | no | no | Comma-separated passwords the local provider rejects (breached/common); matched case-insensitively |
| `vellum.users` | no | `admin:admin` | no | no | memory-provider auth: user:password[,user:password] (select vellum.auth.provider=ldap for a directory in production) |
| `vellum.operators` | no | — | no | no | Usernames granted the operator role (default: the first user) |
| `vellum.identity.max-commits` | no | — | no | yes | Per-identity commit budget (omit for uncapped) |
| `vellum.identity.max-operations` | no | — | no | yes | Per-identity operation budget (omit for uncapped) |
| `vellum.ratelimit.max` | no | — | no | yes | Per-key request limit per window (omit to disable the rate limiter) |
| `vellum.ratelimit.window` | no | `1s` | no | yes | Rate-limit window length (e.g. 1s, 500ms) |
| `vellum.admission.max-concurrent` | no | — | no | yes | Max concurrent in-flight requests (omit to disable the load-shedder) |
| `vellum.log.level` | no | `INFO` | no | yes | Root log level: TRACE/DEBUG/INFO/WARN/ERROR/OFF (Logback binding) |
| `vellum.tracing.sample-rate` | no | `0` | no | yes | Trace sampling rate (0 = off, 1 = every trace, N = ~1-in-N) |
| `vellum.snapshot.interval` | no | `5` | no | no | Versions between full snapshots |
| `vellum.cache.enabled` | no | `true` | no | no | Wrap the store with the snapshot cache (docs/snapshot-cache.md) |
| `vellum.cache.budget` | no | `256MB` | no | no | Snapshot-cache byte budget; hot-reloadable at runtime |
| `vellum.cache.disabled-tenants` | no | — | no | no | Tenants whose projects bypass the cache (plaintext opt-out) |
| `vellum.cache.reuse-profiler.sample-rate` | no | `0` | no | no | Reuse-distance diagnostic sampling (0 = off, N = 1-in-N) |
| `vellum.governance.region` | no | — | no | no | This node's region. Unset = residency enforcement off; set = every project-scoped call refuses a tenant pinned elsewhere (HTTP 451) |
| `vellum.governance.tenant-regions` | no | — | no | no | Tenant region pins, tenant=region,...; an unlisted tenant is servable anywhere |
| `vellum.governance.project-tenants` | no | — | no | no | Project ownership, project=tenant,...; an unlisted project belongs to the default tenant |
| `vellum.keyring.master` | yes | — | yes | no | Master key protecting the tenant keyring |
| `vellum.db.migrate` | no | `migrate` | no | no | Schema handling at boot on the fleet path (PROD-02): migrate (default — apply every pending migration, idempotent, safe when nodes race), verify (fail fast unless the schema is exactly current, for deployments that migrate out of band), or off. Ignored without a datasource. |
| `vellum.db.resilience` | no | `true` | no | no | Wrap the datasource's connection acquisition, and the keyring's key acquisition, in bounded retry with exponential backoff plus a circuit breaker (PROD-12), so a momentary blip is ridden out and a sustained outage fails fast instead of queueing every request onto a dead dependency. The two have separate breakers, so a failing keyring does not trip the database's. Crypto stays fail-closed either way: a refused key is never retried, and never counted as a failure. Set false to hand the raw pool to the stores and the raw keyring to the cipher. |
| `vellum.audit.worm.retention` | no | — | no | no | Retention floor for the tamper-evident WORM audit chain (PROD-16), e.g. 2555d. Set it and every audit event is additionally sealed into a hash chain that GET /admin/audit/integrity verifies and that refuses to drop a record before its floor elapses or while under legal hold. Absent (default) ⇒ the audit trail is the durable log alone. |
| `vellum.retention.interval` | no | — | no | no | How often the node sweeps every project for prunable history and orphaned versions (PROD-09), e.g. 24h. Each sweep archives then deletes, skipping anything a head still needs or a legal hold covers, and audits every removal. Absent (default) ⇒ no scheduled sweep; an operator can still run the retention campaign on demand. |
| `vellum.retention.keep-versions` | no | `50` | no | no | How many of a branch's most recent versions the scheduled sweep keeps before older interior history becomes prunable. The root and the head are never selected. |
| `vellum.retention.archive.dir` | no | — | no | no | Directory a prune archives each version into before deleting it (PROD-09) -- point it at a mounted object-storage bucket, a WORM volume or an NFS export for cold storage. Versions are written in exactly the form the live store held them, so with encryption at rest the archive is ciphertext and a crypto-shred makes it unreadable too -- a plaintext archive would be a recovery path around the shred. Absent (default) => a prune deletes without archiving. |
| `vellum.backup.dir` | no | — | no | no | Directory a model upgrade writes its backup into: the whole store, read back and checked, before the first project is changed. Put it on a disk with room for the store and, in a fleet, on one every node can reach. The files are never deleted by the server, and hold what the admin port's backup holds, so with encryption at rest they are ciphertext. Absent (default) => an upgrade is refused unless its operator says to run without a backup. |
| `vellum.encryption.at-rest` | no | `false` | no | no | Seal every version with its project's tenant data key before it reaches the store (spec §14.5), so the fleet database holds ciphertext and a tenant's history is readable only with that tenant's key -- which is what makes the PROD-10 crypto-shred delete an erasure rather than a status change. Requires vellum.keyring.master; keys are derived from it and a per-tenant salt held in tenant_key_salts, so they survive a restart and are destroyed for good by a shred. IRREVERSIBLE DIRECTION OF TRAVEL: enabling it over a store that already holds plaintext versions makes those versions unreadable, and disabling it over a store that holds ciphertext does the same, so switch it on at provisioning time, not on a populated store. |
| `vellum.soft-conflicts.interval` | no | — | no | no | How often the node checks every project's branch heads for model-integrity violations -- soft conflicts (spec §8.5), e.g. 6h. These are global and expensive, which is why they run here and not on the commit path, and why they are advisory: a violation is reported, never a refused commit. The one that cannot be found any other way is a containment cycle -- two clients each moving one element under the other, each side legal alone -- which no pair of operations and no single commit can see. Absent (default) ⇒ no scheduled sweep; the admin surface can still check one project on demand. |
| `vellum.soft-conflicts.containment-features` | no | — | no | no | Feature names that hold containment (parent→child), comma-separated, e.g. chapters,sections. Required for the single-container and containment-acyclic checks to look at anything: the server stores metamodels as opaque .ecore bytes and so cannot read EReference.isContainment() for itself. Absent, those two constraints are installed and INERT -- they walk no edges and report nothing -- while the referential-integrity and sibling-uniqueness checks, which need no policy, still run. Boot logs which of the two states this node is in. THIS IS THE COARSE FORM AND IS NO LONGER AT PARITY WITH A PUBLISHED POLICY (ADR 0018 section 6.5): a client publishes Type.feature pairs derived from the metamodel, which tell a containment reference apart from a cross-reference reusing its name, and a bare name here cannot -- so it is containment for EVERY type that carries the feature. That is the safe direction, over-owning rather than stranding a child, and it is why this key stays a name list: a precise vocabulary runs to a few hundred entries and is not hand-writable. A fallback for projects shared before publishing existed, not a substitute for one. |
| `vellum.tenants` | no | — | no | no | Tenants to provision at boot, comma-separated (e.g. acme,euCo). Each is registered ACTIVE with the tenant lifecycle (PROD-10) so it can be suspended, resumed, held and deleted from the admin surface, and so a suspended tenant's projects refuse writes. Absent, only the default tenant exists. |
| `vellum.admin.console` | no | `false` | no | no | Run the operator CLI (PROD-18) on this process's stdin/stdout after boot, so an attached terminal (docker run -it, a systemd console) drives the same AdminControlApi the admin port fronts, with the same operator auth and admin-action audit. |
| `vellum.drain.timeout` | no | `0s` | no | no | How long a shutdown waits for in-flight requests to finish before forcing sockets closed (PROD-04, spec §14.7), e.g. 30s. This is the setting that makes a rolling deploy invisible to clients: the default of 0s severs whatever is in flight, which for a large commit is a client-visible failure on every node restart. Size it above your slowest ordinary request and below your orchestrator's kill deadline -- past that the platform sends SIGKILL and the drain is moot. |
| `vellum.events.max-streams` | no | `256` | no | no | How many version-event SSE streams this node admits at once (PROD-14) -- the explicit follower budget. Streams have their own executor and permits, so this does not come out of vellum.worker.threads or the load shedder. Subscribing past it is refused with 503 + Retry-After; watch vellum_event_streams_open against it. |
| `vellum.events.reauthorization-interval` | no | `20s` | no | no | How often an already-open event stream or presence socket re-runs the authorization gate that admitted it -- the window in which a session that has expired or been logged out keeps receiving. Revocation of a role does not wait for this: it is pushed and severs the connection at once, so this covers only what nothing can announce. One key drives both transports deliberately, because an operator who tightened the window on SSE and left it open on WebSocket would have tightened nothing. |
| `vellum.campaign.lease` | no | `30s` | no | no | How long a node's claim on a campaign (PROD-11) stays valid between checkpoints. Another node takes over an expired lease, so this is the delay before a crashed node's campaign resumes -- and the window in which a merely SLOW node can have its in-progress item taken. Set it above the slowest single item, not the slowest campaign: it is renewed at every checkpoint. |
| `vellum.campaign.max-attempts` | no | `3` | no | no | How many times a campaign tries one item before recording it as failed and moving on (PROD-11) -- 1 try plus N-1 retries. A campaign never abandons the run for one bad item; this bounds how long it dwells on it. |
| `vellum.commit.token-retention` | no | `30d` | no | no | How long the server knows a commit again by its idempotency token (spec 14.3). A client that lost the answer to a commit and asks again within this time gets the version it had made; later it is told that its base is stale, and its own change comes back in an update, as a conflict for example. So set it above the longest time a workspace may be offline. Each commit costs one small row until then. 0s keeps them until the project is deleted. |
| `vellum.sync.lock-lease` | no | `30s` | no | no | How long a granted `sync` lock (spec 7.3) stays valid before another client may break it open. This is NOT sized to how long a sync takes -- a lock is held for a measured p95 of 1ms, so the default is around 30,000x the typical hold. It is sized to the case where the holder never releases because its process died: until the lease expires, that project is locked. Lowering it speeds recovery from a dead client and risks expiring under a LIVE one, which lets a contender break in and defeats the mutual exclusion sync exists to provide -- so set it above the slowest legitimate hold on your slowest substrate, not near the median. |
| `vellum.store.reencode-on-read` | no | `false` | no | no | Rewrite a version in the current blob format when a read finds it in an older one (PROD-01) -- lazy, traffic-driven format migration, so warm history converges without a maintenance window. Off by default because it turns reads into writes: enable it deliberately during a format rollout, and note that cold history is never reached this way and still needs a campaign. |

## Secret environment variables

| Secret key | Environment variable |
|---|---|
| `vellum.db.password` | `VELLUM_SECRET_DB_PASSWORD` |
| `vellum.repository.tls.password` | `VELLUM_SECRET_REPOSITORY_TLS_PASSWORD` |
| `vellum.admin.tls.password` | `VELLUM_SECRET_ADMIN_TLS_PASSWORD` |
| `vellum.hessian.tls.password` | `VELLUM_SECRET_HESSIAN_TLS_PASSWORD` |
| `vellum.keyring.master` | `VELLUM_SECRET_KEYRING_MASTER` |

The three TLS keystore passwords (repository, admin, Hessian) are **optional** secrets — needed only when that
port serves HTTPS. Each may also be supplied as a plain config value (`VELLUM_REPOSITORY_TLS_PASSWORD` /
`VELLUM_ADMIN_TLS_PASSWORD` / `VELLUM_HESSIAN_TLS_PASSWORD`) for development; the `SecretsProvider` form above is
preferred in production.
