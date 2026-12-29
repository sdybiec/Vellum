# Admin control — API, CLI, UI

PROD-18 gives operators a single, audited control surface over the fleet, layered so the substance (an
authenticated API + a CLI) lands first and a thin UI rides on top.

## The operator API

[`AdminControlApi`](../repository-server/src/main/java/com/humanfactor/emf/repository/admin/AdminControlApi.java) ties together
the fleet controls built across the backlog behind **one operator auth tier** and a **complete admin-action
audit trail**:

| Command | Subsystem | Built in |
|---|---|---|
| `nodeReadiness` / `drainNode` | `NodeHealth` | PROD-04 |
| `listJobs` / `cancelJob` | `JobStore` (campaigns) | PROD-11 |
| `tenantStatus` / `suspendTenant` / `resumeTenant` / `deleteTenant` | `TenantLifecycle` | PROD-10 |
| `placeLegalHold` / `releaseLegalHold` | `TenantLifecycle` + `LegalHoldRegistry` | PROD-16 |
| `quotaUsage` / `reconcileQuota` | `CommitQuota` (leaked-reservation recovery) | §13.2 |
| `listAcl` / `aclRoleOf` / `grantRole` / `revokeRole` | `AclStore` (per-project role grants) | §10, §13.2 |
| `recentAudit` | `AuditLog` (the durable admin-action trail) | §13.5 |

Every call resolves the session, checks it holds the **server-operator role** (a username set, distinct from
project ACLs), and records an `AuditEvent` — so who did what privileged action, and when, is always on the
record. A command against a subsystem the deployment didn't wire is refused, not silently ignored.

**The audit trail is durable and fleet-wide.** Those `AuditEvent`s flow into the wired
[`AuditLog`](../repository-server/src/main/java/com/humanfactor/emf/repository/admin/audit/AuditLog.java): the default
`InMemoryAuditLog` is node-local and lost on restart, but a
[`JdbcAuditLog`](../repository-server/src/main/java/com/humanfactor/emf/repository/admin/audit/JdbcAuditLog.java) makes the trail
append-only in the shared database — an action recorded on any node is visible from every node and survives the
fleet restarting. A database-generated sequence gives every event a stable total order across nodes even when
two share a millisecond. An operator reads it back with `recentAudit(sid, limit)` (newest first, bounded);
nothing is pruned, since retention of an audit trail is a deployment policy. `ShippingAuditLog` still composes
on top to forward each event to an external SIEM.

**Per-project snapshot interval.** The snapshot cadence (default every 5 versions, plus branch points) is a
per-project override an operator can change at runtime — the space/time knob behind `resolve` (lower = faster
checkout, more storage). It flows through a `ConfigurableSnapshotPolicy` that the deployer wires into **both**
the `VersioningEngine` and `AdminControlApi.withSnapshotPolicy`, so a change here takes effect on future
commits; existing snapshots are untouched. `InMemorySnapshotPolicy` is per-node; `JdbcSnapshotPolicy` makes
overrides fleet-durable (honored on whichever node commits), with a short-TTL read cache on the commit path.

```java
AdminControlApi admin = new AdminControlApi(sessions, Set.of("alice-ops"), auditLog)
        .withHealth(nodeHealth)
        .withJobs(jobStore)
        .withTenants(tenantLifecycle)
        .withSnapshotPolicy(snapshotPolicy) // the SAME policy the VersioningEngine consults
        .withQuotas(securedService.quotas()) // the SAME quota instances the commit path reserves against
        .withBackup(new StoreBackup(storeCodec).withAclStore(aclStore), persistenceProvider); // DR: backup/verify/restore
```

**ACL administration (§10, §13.2).** An operator grants, revokes, and reads the per-project role a user holds
— the permission-administration surface over the same [`AclStore`](../repository-core/src/main/java/com/humanfactor/emf/repository/security/AclStore.java)
the authorization strategy enforces. Wire it with `withAcl(aclStore)`, passing the store behind
`new AclAuthorizationStrategy(store)`; a change is enforced on the **next commit**, and over a durable
[`JdbcAclStore`](../repository-server/src/main/java/com/humanfactor/emf/repository/security/server/JdbcAclStore.java) it is authoritative
**fleet-wide** — a grant on any node is honored on every node. Roles are cumulative (`ADMIN ⊇ WRITER ⊇
READER`); each grant/revoke is operator-gated and audited (`acl-grant` / `acl-revoke`). The operator role that
guards this surface is distinct from the project ACL it edits — an operator administers grants without needing
a grant on the project itself.

Grant roles on a project after it is shared. Sharing or importing a project ends every grant already made on its id,
because those of a deleted project's members look the same. In a fleet, use a deleted project's id again only once every
node has schema V21: an older one can still serve the deleted project's versions under it, and does not keep a client that
has the deleted project open from changing the new one. The new project's version numbers go on from the deleted one's, so its
first version is not `v0`. A client with the old one open is told to check the project out again.

**Quota reconcile (leaked-reservation crash recovery, §13.2).** A commit quota holds capacity with a
**two-phase reservation**: `reserve` before the model commit, then `confirm` (book it) or `cancel` (refund it)
as the commit settles. A node that dies **mid-commit**, between reserve and settle, leaves the reservation
held forever — permanently shrinking a cumulative (identity/tenant/…) budget, since those never self-heal (a
windowed quota reclaims it on the next window roll). `reconcileQuota(sid, quota, subject)` is the operator
recovery path: it resets the subject's held `reserved_*` counters to zero and returns the capacity reclaimed.
It is provably safe **only once the subject has no commit in flight** — any reservation still held is then
stale — so it is a deliberate operator action, not a background sweep (the counters carry no per-reservation
timestamp a sweeper could age out). Confirmed usage is untouched. **Wire the same `CommitQuota` instances the
secured commit path reserves against** — `SecuredRepositoryService.quotas()` hands back exactly those, by
operator-facing name (`identity` / `tenant` / `project` / `branch` / `role` / `operation-type` /
`metamodel-type`), so `AdminControlApi.withQuotas(securedService.quotas())` is the whole wiring and there is no
way to reconcile a divergent copy. Only quotas actually configured are returned (an unset quota is off and has
nothing to reconcile), and the repository-wide windowed quota is excluded because it self-heals on window roll.
The in-memory and JDBC quotas both implement `reconcile` (the in-memory default reclaims nothing, since it
loses reservations on restart anyway — only a durable quota can leak one).

**Backup & restore (disaster recovery, PROD-05).** [`StoreBackup`](../repository-server/src/main/java/com/humanfactor/emf/repository/server/persistence/StoreBackup.java)
is wired into the control surface so an operator can **download a point-in-time archive**, **verify** an
archive, and **restore** into a fresh node — over the API, the CLI (`backup`/`verify`/`restore <file>`), the
HTTP endpoint, and the console. The archive respects the storage codec (ciphertext under an encrypting codec,
so it is protected at rest exactly like the live store — restoring one needs the tenant keys too). Backup is a
full data export, so it is operator-gated and **audited**; verify is a read-only integrity check that mutates
nothing. **Restore is break-glass**: it is refused unless the target store is empty *and* the caller supplies
the confirmation `"restore"`, so it can only rebuild a fresh recovery node and never clobber a live store.
Given the ACL store (`StoreBackup.withAclStore`, as the launcher does), the archive also carries each project's ACL grants:
verify checks them and restore puts them back, and both say in their result whether the archive carried any —
an older archive restores with the target's ACLs left as they were. User accounts are never in the archive
([backup-restore-dr.md](backup-restore-dr.md#access-control-in-the-archive)).

**Maintenance and model upgrades.** `enterMaintenance(sid, project, reason)` closes a project to changes on every node,
once no commit to it is still being written; `exitMaintenance` opens it. `previewUpgrade` tries a model upgrade on every
branch and writes nothing; `startUpgrade` closes the projects, backs the store up, upgrades them and opens them, as a
background job. [Upgrade a model](upgrading-a-model.md) is the guide. The older `migrate` upgrades one branch, with no
preview and no backup.

**Project listing.** `listProjects(sid, after, limit)` — `GET /admin/projects`, `AdminHttpClient.listProjects` /
`listAllProjects`, the CLI's `projects [after|-] [n]` — lists every project on the node from its durable store
(wired by `withBackup`, or by `withStore` on a node without backups), so an operator sees projects they hold no
grant on. Per project: the metamodel and content type recorded at share, how many versions and branches it holds,
its latest version (the most recent branch head by log time) with that version's time, the user the server
authenticated for it — `null`, "unknown" in the CLI, for a version from before the server recorded committers —
and the author the client wrote, and its ACL grants and owners (the `ADMIN` holders). Pages run in project-id order
and `next` is the cursor for the following one, so a project created or deleted between pages neither repeats
nor skips another. There is no size column: no store can say what a project occupies without reading all of it.
It reads, takes no lock and is not audited, like the other read-only queries; non-operators get `403`.

## The CLI

[`AdminCli`](../repository-server/src/main/java/com/humanfactor/emf/repository/admin/AdminCli.java) drives the API from a
terminal. `execute(String)` runs one command and returns its output, so it is fully unit-testable; a `main`
wires it to stdin/stdout.

```
> login alice-ops <pw>
logged in as alice-ops
> status
node: state=RUNNING ready=true checks=2
> jobs
reencode-acme reencode RUNNING 40/120
> hold acme
legal hold placed on acme
> delete acme acme
error: tenant 'acme' is under legal hold; release it first
> release acme
legal hold released on acme
> delete acme acme
deleted (crypto-shred) acme
> backup /var/backups/vellum-2026-08-05.vellum
backup written to /var/backups/vellum-2026-08-05.vellum
> projects - 2
acme-docs: 41 version(s), latest v41 on trunk at 2026-08-05T09:12:44Z by alice, metamodel urn:acme:docs, owners alice
archive: 3 version(s), latest v3 on trunk at 2025-11-02T16:01:09Z by unknown, owners (none)
more: projects archive 2
> verify /var/backups/vellum-2026-08-05.vellum
archive OK (/var/backups/vellum-2026-08-05.vellum)
  note: the archive carries 12 ACL grant(s) across 5 project(s)
> quotas
identity tenant
> quota-usage identity alice
identity alice: commits=42 ops=1337
> reconcile identity alice
reconciled identity alice: released commits=1 ops=8
> quota-budget tenant 100000 -1
budget for tenant set: maxCommits=100000 maxOperations=-1
> acl-grant gutenberg bob WRITER
granted WRITER to bob on gutenberg
> acl gutenberg
alice ADMIN
bob WRITER
> acl-revoke gutenberg bob
revoked bob on gutenberg
> config
vellum.ratelimit.max = 100
vellum.admission.max-concurrent = 256
vellum.log.level = INFO
vellum.tracing.sample-rate = 0
> config-set vellum.log.level DEBUG
set vellum.log.level = DEBUG
> config-reset vellum.log.level
reset vellum.log.level
> audit 3
1700000003000 alice acl-revoke gutenberg (bob)
1700000002000 alice acl-grant gutenberg (bob=WRITER)
1700000001000 alice tenant-suspend acme
```

Privileged commands require an operator login first; each flows through the API's operator-auth check and
audit — the CLI adds no privilege of its own.

## Observability

Grafana over the PROD-08 metrics is the observability half of admin control — the dashboards and alerts in
[`deploy/observability`](../deploy/observability) and [slos-and-alerting.md](slos-and-alerting.md). Operators
watch there and act through the API/CLI here.

## The admin HTTP endpoint

[`AdminHttpServer`](../repository-server/src/main/java/com/humanfactor/emf/repository/transport/http/server/AdminHttpServer.java) binds the
in-process `AdminControlApi` to a socket, so a web UI or scripts can drive it over HTTP — the prerequisite the
design note isolates. It is shaped exactly like the repository transport (JSON via `Json`, a per-request
correlation + trace scope, domain-exception → status mapping) and **reuses the operator session/role gate and
audit verbatim** — the transport adds no privilege of its own. Run it on a **separate internal port** (TLS in
production) so the control surface is firewalled apart from the repository transport.

| Route | Action |
|---|---|
| `POST /login` | open an operator session |
| `GET /admin/node` · `POST /admin/node/drain` | readiness · begin drain |
| `GET /admin/jobs` · `POST /admin/jobs/{id}/cancel` | list campaigns and model upgrades · cancel |
| `GET /admin/maintenance` · `POST /admin/maintenance/{p}/{enter\|exit}` | the projects closed to changes · close one, `{"reason": "…"}` · open it |
| `GET /admin/migrations` · `POST /admin/migrations/{m}/{preview\|upgrade}` | the model upgrades this node can run · try one, writing nothing · start one ([Upgrade a model](upgrading-a-model.md)) |
| `GET /admin/tenants/{t}` | tenant status |
| `POST /admin/tenants/{t}/{suspend\|resume\|delete\|hold\|release}` | lifecycle + legal hold (delete carries `{"confirm": t}`) |
| `GET /admin/snapshots/{p}` · `POST /admin/snapshots/{p}` · `POST /admin/snapshots/{p}/clear` | per-project snapshot interval — read / set override `{"interval": n}` / revert to default |
| `GET /admin/quotas` · `GET /admin/quotas/{q}/{subject}` · `POST /admin/quotas/{q}/{subject}/reconcile` | list quotas · read a subject's usage · reclaim a leaked reservation |
| `POST /admin/quotas/{q}/budget` | retune a quota's budget live — `{"maxCommits": n, "maxOperations": n}` (-1 = uncapped) |
| `GET /admin/acl/{p}` · `GET /admin/acl/{p}/{u}` · `POST /admin/acl/{p}/{u}/{grant\|revoke}` | list grants · read a user's role · grant `{"role": "WRITER"}` / revoke |
| `GET /admin/config` · `POST /admin/config/{key}` · `POST /admin/config/{key}/reset` | runtime-mutable config — list · retune `{"value": "…"}` / revert ([config reference](config-reference.md)) |
| `GET /admin/projects?after=ID&limit=N` | every project, a page at a time in id order: metamodel, version and branch counts, the latest version with who the server authenticated for it (null = unknown), owners and grants; `next` is the following page's `after` |
| `GET /admin/audit?limit=N` | the durable admin-action trail, newest first (fleet-wide over a JDBC log) |
| `GET /admin/backup` · `POST /admin/backup/verify` · `POST /admin/backup/restore?confirm=restore` | download an archive · verify an uploaded archive · restore into a fresh store |

Status mapping: `401` no session, `403` not an operator, `409` legal hold / illegal transition / restore over a
non-empty store, `400` bad confirmation, `501` a subsystem this deployment did not wire.

The routes are specified in [`deploy/api/admin-openapi.yaml`](../deploy/api/admin-openapi.yaml) (drift-guarded
by `AdminOpenApiSpecTest`), and
[`transport/http/AdminHttpClient`](../repository-client/src/main/java/com/humanfactor/emf/repository/transport/http/client/AdminHttpClient.java)
is the typed remote client — `nodeReadiness()` / `listJobs()` / `tenantStatus()` and the command methods
return the same domain objects as the in-process API, and map server statuses back to the original exception
types, so a TUI/script drives the fleet identically whether local or remote.

## The operator console (thin UI)

The `AdminHttpServer` also **serves a self-contained operator console** at `GET /` (or `/ui`) —
[`src/main/resources/admin-ui.html`](../repository-server/src/main/resources/admin-ui.html), a single page with inline CSS and
vanilla JS, no external dependencies (served under a strict CSP). It is a **thin client over
`AdminControlApi`**: it renders `nodeReadiness` / `listJobs` / `tenantStatus` and posts `drain` / `cancelJob`
/ `suspend|resume|delete|hold|release`, carrying the operator session on `X-Session-Id`. It adds **no
capability the API lacks** — every action is checked by the operator gate and recorded in the audit trail.

Destructive actions carry hard confirmation UX: **drain** and **cancel** prompt; **crypto-shred delete**
requires typing the tenant id (the button stays disabled until it matches — mirroring the API's
confirmation), warns that it is irreversible, and surfaces the `409` if the tenant is under legal hold. The
**quota-reconcile** panel lists the wired quotas, reads a subject's confirmed usage, and (behind a confirm
that spells out the "no commit in flight" precondition) reclaims a leaked reservation, reporting the capacity
released. The **project-access (ACL)** panel lists a project's grants, grants or updates a user's role from a
picker, and revokes per row — the permission-administration surface, enforced on the next commit and (over a
shared ACL) fleet-wide. The **project-maintenance** panel lists the projects closed to changes, by whom and why, and
closes or opens one. The **model-upgrade** panel previews an upgrade on every branch, and then runs it on the projects the
preview listed; the API needs no preview first, the console does ([Upgrade a model](upgrading-a-model.md)). The
**audit-trail** panel reads the recent admin-action history (newest first) and
refreshes live as actions occur — over a durable log, the whole fleet's trail from any node. Observability
stays in Grafana (PROD-08); the console is the *control* pane, and links out for dashboards.

**Real-time push.** The console subscribes to `GET /admin/events` — an operator-gated SSE stream — via a
header-authenticated fetch-stream (the session stays in `X-Session-Id`, not the URL). `AdminControlApi`
publishes an `AdminEvent` hint on each command to an `AdminEventBus`; the endpoint fans those to open streams,
and the console **re-pulls authoritative state** on each (the same hint-then-pull model as `VersionEvent`), so
a lost or coalesced event self-heals. A **● live** indicator shows the stream is connected; on drop it
reconnects, and absent a wired bus the console simply keeps working via manual refresh. A running job publishes its start
and nothing after it, so while one is active the console asks for the jobs every two seconds. The SSE handler runs
on the server's worker pool so a held-open stream never starves other requests.

The bus has two implementations behind the one interface: `InMemoryAdminEventBus` (per-node, single JVM) and
`JdbcAdminEventBus` (**fleet-wide**). The Jdbc bus makes `publish` an append to a shared `admin_events` table;
each node runs a **tail poller** that reads rows newer than it has seen and fans them to its local SSE
streams — so a command on **any** node reaches consoles on **every** node (proven end to end by
`CrossNodeAdminPushTest`). It is best-effort by design (an event is a hint; the console re-pulls), a node that
joins later tails only new events, and a retention window prunes the table. Swap it in with
`AdminControlApi.withEventBus(jdbcBus)` + `AdminHttpServer.withEvents(jdbcBus)` — no other change.

**Multi-node picker.** Drain is *per-node* while campaigns and tenants are *fleet-wide* (shared store), so
the console has a node picker: node-scoped calls (readiness, drain) target the selected node's admin
endpoint, while fleet-scoped calls stay on the serving node. The node list is operator-managed and persisted
in `localStorage`. Reaching another node cross-origin needs that node to allow the console's origin —
`AdminHttpServer.withAllowedOrigins(...)`, an **opt-in, allowlisted** CORS grant (off by default = same-origin
only; the operator session travels in a header, not a cookie, so a cross-origin request can't be forged
without the token). Keep the admin port internal-only.

Options and considerations behind this — and why the admin HTTP transport had to come first — are in the
design note [`docs/design/admin-operator-ui.md`](design/admin-operator-ui.md). Building the API and CLI
before the page meant the UI is a rendering exercise, not a second implementation of the control logic — and
every privileged path is already tested at the API level.

## Running a node (both ports)

[`ServerLauncher`](../repository-server/src/main/java/com/humanfactor/emf/repository/launch/ServerLauncher.java) is the runnable
composition root — it assembles one node and boots **both** ports from a single `Config`: the client-facing
repository transport and the internal operator admin surface. Wiring them together in one place is what makes
the two cohere: the admin surface reconciles the very quota instances the commit path enforces
(`AdminControlApi.withQuotas(securedService.quotas())`), and node drain triggered on the admin port gates
commits on the repository port through **one shared `NodeHealth`**.

```
java com.humanfactor.emf.repository.launch.ServerLauncher
```

Durability follows the datasource. With a `VELLUM_JDBC_URL` the node joins a horizontally-scaled fleet —
persistence, sessions, the identity budget, snapshot-interval overrides, and the admin event bus all live in
the shared database, so many launched nodes behind a load balancer share one consistent state; without it, the
node is a single, non-durable in-memory instance (development / demo). Everything else is identical.

| Env var | Default | Meaning |
|---|---|---|
| `VELLUM_REPOSITORY_PORT` / `VELLUM_ADMIN_PORT` | `8080` / `8081` | the two ports (keep the admin port internal-only) |
| `VELLUM_JDBC_URL` · `VELLUM_JDBC_USER` · `VELLUM_JDBC_PASSWORD` | — | shared-DB fleet member; omit for in-memory |
| `VELLUM_USERS` | `admin:admin` | `user:password` pairs (the auth seam — swap the strategy for a real IdP) |
| `VELLUM_OPERATORS` | first user | usernames granted the server-operator role |
| `VELLUM_IDENTITY_MAX_COMMITS` · `VELLUM_IDENTITY_MAX_OPERATIONS` | — | per-identity budget; omit to leave it off |
| `VELLUM_SNAPSHOT_INTERVAL` · `VELLUM_WORKER_THREADS` | `5` · `16` | snapshot cadence · repository worker pool |
| `VELLUM_ADMIN_TLS_KEYSTORE` · `VELLUM_ADMIN_TLS_PASSWORD` | — | PKCS#12 keystore to serve the admin port over HTTPS; omit for plaintext (loopback / dev only) |
| `VELLUM_REPOSITORY_TLS_KEYSTORE` · `VELLUM_REPOSITORY_TLS_PASSWORD` | — | the same for the client-facing repository port |
| `VELLUM_JDBC_POOL_SIZE` | `10` | max pooled connections on the fleet path; `0` opens a fresh connection per operation (unpooled) |

Both ports serve HTTPS when a keystore is configured — set `VELLUM_ADMIN_TLS_KEYSTORE` for the admin port and
`VELLUM_REPOSITORY_TLS_KEYSTORE` for the client-facing repository port (each a PKCS#12 holding that port's key +
cert), and the launcher serves them over HTTPS via
[`Tls.fromKeyStore`](../repository-core/src/main/java/com/humanfactor/emf/repository/transport/Tls.java); omit a keystore only
for a loopback/dev node. The two ports take **independent** keystores on purpose — the repository port often
faces clients with a public certificate while the admin port uses an internal CA. `ServerLauncherTest` proves,
for each port, that an HTTPS client trusting the keystore CA drives it while a plaintext client to the same port
is refused.

`ServerLauncher.launch(config)` returns a live `Node` (`repositoryPort()`, `adminPort()`, `stop()`,
`awaitShutdown()`) for embedding and tests; `main` adds a shutdown hook and blocks. On the fleet path the
launcher builds a bounded [`PooledDataSource`](../repository-server/src/main/java/com/humanfactor/emf/repository/launch/PooledDataSource.java)
over the JDBC URL (`VELLUM_JDBC_POOL_SIZE` connections, default 10; `0` opts back to an unpooled
`DriverManagerDataSource`) — a dependency-free pool that reuses connections, resets a returned connection to a
clean state, validates on reuse, and bounds concurrency, keeping the "`java.sql` only, no vendor lock-in"
posture rather than pulling in HikariCP. The launcher owns and closes that pool on `stop()`. A deployment that
prefers a battle-tested pool hands its own `DataSource` to the `launch(config, dataSource)` overload instead
(the caller then owns its lifecycle). `ServerLauncherTest` proves the whole thing end to end: both ports serve
their traffic, an admin-port drain gates the repository port through the shared health monitor, two nodes
launched on one datasource share persisted state as a fleet, and the fleet path runs the real stores over the
launcher-owned pool; `PooledDataSourceTest` covers the pool's reuse, reset, bounding, and shutdown behavior.

**PostgreSQL integration profile.** The JDBC stores and the pool are unit-tested on H2; `PostgresStoreIntegrationTest`
re-runs the dialect-sensitive paths — the audit log's `GENERATED … AS IDENTITY` ordering, the job-store and
quota `SELECT … FOR UPDATE` leases, the ACL/session upserts, all through the launcher's `PooledDataSource` —
against a **real PostgreSQL**. It is opt-in: the whole class self-skips unless `POSTGRES_URL` is set, and the
PostgreSQL driver ships only in the `postgres-it` Maven profile (inactive by default, so the offline `mvn -o`
build never resolves it — the same posture as the CI/SBOM profile). Run it against a database with
`POSTGRES_URL=… POSTGRES_USER=… POSTGRES_PASSWORD=… mvn -Ppostgres-it test -Dtest=PostgresStoreIntegrationTest`.
Cases key their rows by a unique per-run tag, so reruns against a persistent database neither collide nor
interfere.

Authorization is shared fleet-wide too: with a datasource the launcher backs the ACL with a
[`JdbcAclStore`](../repository-server/src/main/java/com/humanfactor/emf/repository/security/server/JdbcAclStore.java), so a project
shared or a role granted on one node is authoritative on every node — the same one-row-per-`(project, user)`
model as the in-memory ACL, just durable and shared (proven by `JdbcAclStoreTest`, and end to end through the
launcher by `ServerLauncherTest`). Over a datasource the launcher also wires the durable, fleet-coordinated
[`JdbcJobStore`](../repository-server/src/main/java/com/humanfactor/emf/repository/admin/job/JdbcJobStore.java) (a campaign survives a
node restart and its atomic claim-lease means only one node runs it) and the durable, fleet-wide
[`JdbcAuditLog`](../repository-server/src/main/java/com/humanfactor/emf/repository/admin/audit/JdbcAuditLog.java). So sessions, quotas,
snapshot overrides, the event bus, the ACL, campaign jobs, and the audit trail are **all** consistent across the
fleet — every piece of node state and every operator control. A deployment whose authorization lives elsewhere
(an external policy service, LDAP groups) can still hand `launch(config, dataSource, authorization)` its own
`AuthorizationStrategy` to override the default.
