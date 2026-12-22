# Production-readiness checklist (tracked backlog)

Trackable backlog derived from [`production-readiness.md`](production-readiness.md). Each entry is
issue-ready: a stable id, priority, the have→need, acceptance criteria, and dependencies. Check the box when
an item ships. `Status`: `todo` · `in-progress` · `blocked` · `done`.

> **P0 gates every release** — the two ⚠️ items (`PROD-01` blob format, `PROD-05` key DR) are the sharpest
> risks and are deep-dived in the assessment note. **All 18 production-readiness items (P0 + P1 + P2) are
> now ✅ done** — issues [#1–#18](https://github.com/sdybiec/Vellum/issues) closed, and all 58
> acceptance criteria beneath them are `[x]`.

> ### ⚠️ What "done" was found to mean, and what it means now
>
> A reachability audit asked a question this checklist had never been asked: **for each row marked done, does
> the shipped server actually reach the classes the row cites as evidence?** For eight of them it did not.
> `SchemaMigrator` had never run against a live database; `SecurityEventShipper.onAuthFailure` had no caller;
> `RetentionExecutor` was never constructed, so nothing was ever pruned; `CampaignRunner` never ran a campaign;
> `Retry` and `CircuitBreaker` guarded no call; `WormAuditLog` was never the audit log; `AdminCli` had no
> `main`; and `TenantLifecycle` — with it, PROD-10's whole crypto-shred story — was unreachable.
>
> Every acceptance box was legitimately `[x]`: each control existed and each had a passing unit test. **A unit
> test constructs its own subject, so it is green whether or not the shipped system installs the control** —
> the passing test and the unreachable component are the same observation.
>
> Closing the eight then exposed the more interesting result. **"Cited, tested, and not true" is not one
> mistake; it is at least five, and each one defeats the guard that catches the one before it.** They are the
> transferable part of this exercise, so they are catalogued in
> [`testing-the-apparatus.md`](testing-the-apparatus.md) with the case that produced each:
>
> | # | Shape | The case |
> |---|---|---|
> | §2.3 | Nothing reaches it | the original eight |
> | §2.9 | Unreachable because nothing underneath it works | the keyring PROD-08's signal needed |
> | §2.10 | Present, correct, **built in the wrong order** | `AuditingTenantKeyring`, constructed two hundred lines after the codec that would have used it — so the cipher path took the undecorated keyring and the decorator sat on a branch no `seal` or `open` entered |
> | §2.11 | One component, **two halves with different durability** | `TenantLifecycle`: the shred survived a restart, the suspension did not, and the dramatic half's correctness is what kept the quiet half's gap out of sight |
> | §2.12 | Reached, exercised, **drilled against the wrong subject** | PROD-05's ⚠️ P0 key-DR drill, aimed at a keyring the launcher does not build |
> | §2.13 | Passing **because** the defect is there | the Hessian port's end-to-end test, which committed and read without ever logging in — and could only pass while the port was unguarded |
>
> §2.12 is the sharpest, because no reachability guard can catch it *by construction*: it asks whether a cited
> class is reached, and that one is — by the test. The question that found it was different, and is worth
> keeping: **does this drill exercise what a deployment actually runs?**
>
> Two findings cut across the shapes rather than sitting in one. **A row can be broken by a change entirely
> inside another row**: PROD-09's cold-storage sink, written the obvious way, would have made PROD-10's erasure
> claim false, and PROD-05's archive was writing plaintext because the launcher handed it the wrong codec —
> the same defect, mirrored, in the two archives. Neither row's tests could see it; the tests that do had to be
> written across the seam. And **a guard that reads a claim's bookkeeping rather than the thing claimed reports
> health right up to the failure**: `SchemaMigrator.verify()` passed against a schema missing a third of itself,
> because it compares a ledger version number and never looks at a table.
>
> **Everything found is now closed** — the eight wires, the four residuals they left (PROD-08's denied-key-open
> signal, PROD-12's keyring guard, PROD-09's cold storage, PROD-02's per-store DDL), and the two after those
> (PROD-10's node-local tenant status, PROD-06's seven settings that had a builder and no config key). Each is
> proven by a test that boots a node and observes the control's *effect*, each paired with a control that rules
> out its boring explanation, and each falsified by deleting its wire and watching the test go red for the
> stated reason. The injections are data:
> [`falsification-manifest.tsv`](falsification-manifest.tsv) holds **376 rows, all reproducing**.
>
> **One finding arrived after the account was settled, from outside the audit entirely** — a question about
> which functions the optional Hessian port serves. It served all of them to anyone: the launcher opened it on
> the raw `RepositoryService` where the JSON ports get `secured`, so that port had no session check, no ACL, no
> tenant-lifecycle gate, no residency and no quota, on its `/checkout` full-history stream as well as on RPC.
> No row on this page claimed otherwise — the port is not a PROD item and its posture was documented as
> trusted-network — which is the point worth keeping: **the audit's question was "is each cited control
> reached?", and this control was never cited, so no amount of answering that question could find it.** It is
> now guarded (§2.13), with the refusals falsified. A settled account is settled with respect to the questions
> it was asked.
>
> Closing that led straight to a second, milder instance of the same shape. **PROD-04's drain gate matched a
> route table** — `POST /projects/…/share|commit` in `RepositoryHttpServer` — so it was exactly as complete as
> that table, and the Hessian port appends versions without going near it: a node pulled from rotation went on
> accepting commits there, which is the one thing draining exists to stop. The rate limiter had no second call
> site at all. Neither is a row that was wrong; PROD-04 is met on the ports it was written for. It is that a
> control's *reach* is a separate property from its correctness, and nothing on this page was asking about
> reach. The drain gate now sits on the guarded service where no transport can lack it, the rate limit is
> handed to a binding through the SPI, and both are falsified.
>
> **Three things are still not true, and they are of a different kind** — not unmet claims but stated limits,
> each written where it applies rather than here: escrow is *inapplicable* to a derived key and key rotation is
> a deliberate non-goal (PROD-10); a DR archive cannot be reached by a later crypto-shred, and carries project
> ACL grants but not user accounts (PROD-05); and one link in the node drain's wiring is held by a source assertion because no effect test can
> reach it (PROD-06). A `[x]` on this page means the acceptance bullet is met. It does not license a broader
> claim than the bullet makes, and where the two could be confused the row says so.
>
> **Adding a row to this checklist now means adding a citation the build checks.** A control cited here and
> reached by nothing fails
> [`ProductionControlReachabilityTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/docs/ProductionControlReachabilityTest.java)
> the day it is written — and a `withX` builder the composition root stops calling fails
> [`CompositionSurfaceTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/docs/CompositionSurfaceTest.java),
> which pins the unwired set by equality so a new gap and a paid debt are both visible events.

**Filed as GitHub issues** [#1–#18](https://github.com/sdybiec/Vellum/issues) (the id maps directly:
`PROD-NN` = issue `#NN`). Track status on the issues; this table is the index.

## Summary

| ✔ | Id | Pri | Issue | Title | Depends on |
|---|---|---|---|---|---|
| [x] | PROD-01 | P0 | [#1](https://github.com/sdybiec/Vellum/issues/1) | Versioned, evolution-safe blob format ⚠️ **✅ done** | — |
| [x] | PROD-02 | P0 | [#2](https://github.com/sdybiec/Vellum/issues/2) | Versioned DB schema migrations **✅ done** | — |
| [x] | PROD-03 | P0 | [#3](https://github.com/sdybiec/Vellum/issues/3) | Structured logging + correlation ids **✅ done** | — |
| [x] | PROD-04 | P0 | [#4](https://github.com/sdybiec/Vellum/issues/4) | Health/readiness endpoints + node drain **✅ done** | — |
| [x] | PROD-05 | P0 | [#5](https://github.com/sdybiec/Vellum/issues/5) | Backup / restore / DR, incl. key DR ⚠️ **✅ done** | PROD-06 |
| [x] | PROD-06 | P0 | [#6](https://github.com/sdybiec/Vellum/issues/6) | Configuration + secrets management **✅ done** | — |
| [x] | PROD-07 | P1 | [#7](https://github.com/sdybiec/Vellum/issues/7) | Distributed tracing **✅ done** | PROD-03 |
| [x] | PROD-08 | P1 | [#8](https://github.com/sdybiec/Vellum/issues/8) | Alerting / SLOs + security-event SIEM shipping **✅ done** | PROD-03 |
| [x] | PROD-09 | P1 | [#9](https://github.com/sdybiec/Vellum/issues/9) | Retention execution + orphan-version GC **✅ done** | PROD-02 |
| [x] | PROD-10 | P1 | [#10](https://github.com/sdybiec/Vellum/issues/10) | Tenant lifecycle (provision/suspend/delete via crypto-shred) **✅ done** | PROD-05, PROD-11 |
| [x] | PROD-11 | P1 | [#11](https://github.com/sdybiec/Vellum/issues/11) | Admin job orchestration (campaigns) **✅ done** | — |
| [x] | PROD-12 | P1 | [#12](https://github.com/sdybiec/Vellum/issues/12) | Resilience: retry/backoff/breakers, TLS/cert lifecycle, pool tuning **✅ done** | — |
| [x] | PROD-13 | P1 | [#13](https://github.com/sdybiec/Vellum/issues/13) | API docs (OpenAPI) + deploy artifacts **✅ done** | PROD-06 |
| [x] | PROD-14 | P2 | [#14](https://github.com/sdybiec/Vellum/issues/14) | Capacity / load-shedding + autoscaling signals **✅ done** | PROD-08 |
| [x] | PROD-15 | P2 | [#15](https://github.com/sdybiec/Vellum/issues/15) | Chaos / fault-injection testing + read-replica story **✅ done** | PROD-07 |
| [x] | PROD-16 | P2 | [#16](https://github.com/sdybiec/Vellum/issues/16) | Governance: audit WORM/retention, data residency, legal hold **✅ done** | PROD-09 |
| [x] | PROD-17 | P2 | [#17](https://github.com/sdybiec/Vellum/issues/17) | Supply chain: SBOM, artifact signing, dependency/vuln scan **✅ done** | — |
| [x] | PROD-18 | P2 | [#18](https://github.com/sdybiec/Vellum/issues/18) | Admin control UI / CLI **✅ done** | PROD-11, PROD-13 |

---

## P0 — production blockers

### PROD-01 — Versioned, evolution-safe blob format ⚠️ — ✅ **DONE**
- **Have → Need:** ~~Java serialization~~ → a versioned wire format behind the `VersionCodec` seam, so a
  domain-class refactor can't break decode of historical versions. **Shipped** as `BinaryVersionCodec`,
  now the default for `JdbcPersistenceProvider` and `EncryptingVersionCodec`.
- **Acceptance:**
  - [x] a format-version byte (`'V' 'C' 0x01`) + explicit encoding for `Version`/`ChangePackage`/every op —
        `server/codec/BinaryVersionCodec.java`;
  - [x] a **golden-blob compatibility test** — `BinaryVersionCodecTest` pins a frozen format-1 golden (encode
        + decode lock) and a legacy Java-serialized golden (fallback-read lock), under
        `src/test/resources/golden/`;
  - [x] a format-migration path — `JdbcPersistenceProvider.reencode` reads legacy (auto-detected by the
        `0xAC 0xED` vs `'V''C'` magic) and rewrites in binary in place (tested);
  - [x] legacy blobs keep decoding via the self-dispatching fallback — no flag day.
- **Refs:** `server/codec/BinaryVersionCodec.java`, `server/BinaryVersionCodecTest.java`,
  `server/JdbcPersistenceProviderTest.reencodeMigratesLegacyBlobsToTheBinaryFormat`.

### PROD-02 — Versioned DB schema migrations — ✅ **DONE**
> **Wiring** — proven by [`WiredProductionControlsTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/launch/WiredProductionControlsTest.java), held by [`ProductionControlReachabilityTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/docs/ProductionControlReachabilityTest.java). `SchemaMigrator` now runs at boot on the fleet path (`ServerLauncher.migrateSchema`, `vellum.db.migrate` = migrate | verify | off), so `schema_migrations` records the version this database is at. It had never run anywhere: the fourteen `Jdbc*` stores each issued their own `CREATE TABLE IF NOT EXISTS` and nothing called `migrate()`. Those per-store statements are gone: every store now calls `VellumSchema.ensure` for the table it owns, so the migrator and a directly-constructed store issue the *same* statements and cannot drift. Closing that also exposed what the split had been hiding — `MIGRATIONS` described **eight fewer tables than the server writes to** (`acl`, `admin_events`, `audit_log`, `credentials`, `jobs`, `login_throttle`, `presence_updates`, `project_snapshot_interval`) plus a `projects.content_type` column no migration added. V5 adds them.
- **Have → Need:** ~~`CREATE TABLE IF NOT EXISTS` in every `Jdbc*` store~~ → ordered, tracked, versioned
  migrations. **Shipped** as `server/persistence/SchemaMigrator` + `server/persistence/VellumSchema`.
- **Acceptance:**
  - [x] a `schema_migrations` ledger + ordered migrations — V1 baseline covers the 15 tables it was
        written for (`projects`/`versions`/`branches`, `commit_latch`, `locks`, `commit_tokens`,
        `sessions`, and every `*_quota`), V2/V3 are additive columns, V4 adds `tenant_key_salts`, and
        V5 adds the eight tables only their stores had been creating. **Every table is now created by a
        migration**, held by `WiredProductionControlsTest#everyDeclaredTableIsCreatedByAMigration` and
        `#aMigratedSchemaNeedsNothingFurtherFromTheStores`;
  - [x] `migrate()` idempotent; `verify()` fails fast on an unmigrated schema; a **newer** schema is refused
        (older node vs newer store); tested against a populated DB;
  - [x] documented zero-downtime additive path — `docs/schema-migrations.md` (V2 = nullable `versions.seq`);
  - [x] one source of truth — every `CREATE TABLE` in the production tree lives in `VellumSchema`,
        enforced by `SchemaSourceOfTruthTest`, and a store asking `ensure` for an undeclared table is
        refused rather than quietly creating something no migration describes.
- **Refs:** `server/persistence/{SchemaMigrator,Migration,VellumSchema,SchemaMigrationException}.java`,
  `launch/ServerLauncher.migrateSchema` (boot wiring, `vellum.db.migrate`),
  `server/SchemaMigratorTest.java`, `it/launch/WiredProductionControlsTest.java`,
  `it/docs/SchemaSourceOfTruthTest.java`, `docs/schema-migrations.md`.

### PROD-03 — Structured logging + correlation ids — ✅ **DONE**
- **Have → Need:** ~~*no logging framework*~~ → slf4j + JSON logs, a correlation id threaded gateway → commit
  → persistence, shippable per node. **Shipped** as the `logging` package + slf4j-api (compile) with a
  deployer-supplied binding and `logback.xml`.
- **Acceptance:**
  - [x] slf4j facade compiled in (API only; a deployer supplies the binding, exactly like EMF/Hessian are
        `provided`) + a sample JSON encoder — `src/main/resources/logback.xml`; the JDK-only core stays
        framework-free (NOP without a binding). Commit accept/reject now log through slf4j, no `System.out`;
  - [x] a correlation id generated at the gateway (`RepositoryHttpServer` mints one per request, or honors an
        inbound `X-Correlation-Id`) and propagated through the call chain and **across the wire** —
        `RepositoryHttpClient` stamps the header, proven end-to-end by `CorrelationPropagationTest`;
  - [x] logs carry project/tenant/session context via `CorrelationContext` (thread-local mirrored to slf4j
        MDC), never secrets or model content — only ids and names.
- **Refs:** `logging/CorrelationContext.java`, `logging/CorrelationContextTest.java`,
  `transport/CorrelationPropagationTest.java`, `src/main/resources/logback.xml`, `docs/logging.md`.

### PROD-04 — Health/readiness endpoints + node drain — ✅ **DONE**
- **Have → Need:** ~~`AdminService.metrics` (operator-gated), `MaintenanceMode` (per-*project*)~~ → cheap
  `/healthz`·`/readyz` and a **node** drain lifecycle for rolling deploys. **Shipped** as `admin/health/NodeHealth`
  + `admin/health/HealthProbe`, wired into `RepositoryHttpServer.withHealth`.
- **Acceptance:**
  - [x] unauthenticated-cheap `/healthz` (process alive; fails only on `markFatal`) and `/readyz` (runs a
        pluggable probe per dependency — DB, keyring/HSM — reachable), handled before auth/rate-limit/count
        exactly like `/metrics`; `/readyz` body lists each check;
  - [x] graceful drain: **two-phase** — `beginDrain()` flips `/readyz` to 503 and refuses new commits
        (`share`/`commit`/`commit-stream` → `NodeDrainingException` → 503, reconstructed client-side) while
        reads and in-flight finish; `completeDrain()` runs `onDrain` hooks once (release locks, deregister)
        after the graceful-stop window;
  - [x] orchestrator manifests wired to the probes — `docs/health-and-drain.md` (k8s liveness/readiness +
        preStop drain, HAProxy `httpchk /readyz`).
- **Refs:** `admin/{NodeHealth,HealthProbe}.java`, `transport/http/NodeDrainingException.java`,
  `admin/NodeHealthTest.java`, `transport/HealthEndpointTest.java`, `docs/health-and-drain.md`.

### PROD-05 — Backup / restore / DR, incl. key DR ⚠️ — ✅ **DONE**
> **Wiring** — the key-DR bullet was ticked on a drill against a keyring the launcher does not build. [`KeyDisasterRecoveryDrillTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/example/KeyDisasterRecoveryDrillTest.java) is a correct drill for `InMemoryTenantKeyring` armed with escrow; an encrypted node runs `DerivedTenantKeyring`, which has no escrow and no wrapped key copy, and recovers from the master secret plus the per-tenant salt. **Not an unreachable control — a control drilled against the wrong subject**, which the reachability guard cannot see because the class it names *is* reached, by the test. [`ShippedKeyringDisasterRecoveryTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/launch/ShippedKeyringDisasterRecoveryTest.java) now drills the shipped one through the admin surface: back up an encrypted node, lose the database, stand up a new node with only the master secret, restore, read.
>
> Measuring it found **three defects, and the worst was not the one being looked for**:
>
> 1. **The operator backup was plaintext.** The launcher built `StoreBackup` with a hardcoded `BinaryVersionCodec` instead of the store's codec. The provider decrypts on read, so `backupStore` re-encoded in the clear: on an encrypted node it wrote an unencrypted copy of every tenant's history — into the artifact most likely to leave the machine, and around the PROD-10 crypto-shred, while the live store beside it was correctly ciphertext. `StoreBackup`'s javadoc promises the opposite and the class was right; **the defect was one argument at the composition root**. This is PROD-09's lesson inverted: the fix that made the *retention* archive respect the codec is exactly what the *DR* archive was missing.
> 2. **The archive could not be restored.** It carried no salts, so a restore into a fresh database had ciphertext and no key material — and since `saltFor` mints on first use, the first read silently created a *different* key and left a healthy-looking tenant over permanently unreadable history. Archive format 3 carries the salts, tombstones included.
> 3. **One shred ended backups forever.** Reading a project decrypts it, so a shredded tenant made `backup` throw and took the whole archive with it — discovered only because the drill could not be written. Those projects are now skipped and the omission audited.
>
> The first two hid each other: a plaintext archive needs no keys, so the missing salts could not surface.
>
> **Now true:** the archive carries each archived project's ACL grants, verify checks them and restore puts them back, so a restored store is readable by its users without an operator re-granting by hand; an archive from before that restores with the target's ACLs untouched and says so. The drill asserts the grants came back instead of re-granting. User accounts and password verifiers stay out of the archive, by decision (`docs/backup-restore-dr.md`). **Not yet true:** **a crypto-shred does not reach DR archives taken before it**, which is the price of making the archive restorable at all; it is a backup-expiry obligation on the operator, and pinned in both directions so nobody "fixes" it by dropping the salts and silently restoring defect 2.
- **Have → Need:** ~~append-only store (easy to copy)~~ → point-in-time backup + a **rehearsed** restore +
  key backup/DR (key loss = data loss for encrypted tenants). **Shipped** as `server/persistence/StoreBackup` +
  `server/codec/IntegrityVerifier`, over the existing escrow key-DR machinery.
- **Acceptance:**
  - [x] documented, automated backup of the store with an RPO — `StoreBackup.backup` writes a portable
        archive of every project (versions + branch heads) through the store's own `VersionCodec`, so an
        `EncryptingVersionCodec` archive is ciphertext at rest; RPO = cadence, incremental-by-sequence noted
        (`docs/backup-restore-dr.md`). Coordination tables' reset is a documented caveat;
  - [x] a **tested** restore runbook with an RTO — `StoreBackup.restore` rebuilds a fresh provider
        (createProject at root, append in sequence order, rebuild branch heads + forward links);
        round-trip + child-link tests, runbook + RTO in the doc;
  - [x] key/keyring backup + DR drilled end-to-end, **for both keyrings**. The escrow-armed one:
        `KeyDisasterRecoveryDrillTest` — encrypted store → ciphertext archive → keyring lost (restore fails
        `CipherException`, verify flags missing key) → escrow-recover → restore + verify clean → history reads.
        The **shipped** one: `ShippedKeyringDisasterRecoveryTest` — encrypted node → operator backup (asserted
        ciphertext, with a plaintext control) → database gone → new node holding only the master secret →
        restore → history reads, and a node with the wrong master cannot. **Data *and* keys, proven against
        what the launcher actually builds;**
  - [x] integrity-verification tooling — `IntegrityVerifier` (live store) + `StoreBackup.verify` (archive)
        share one rule set: one root, resolvable `previous`/`mergedFrom`, unique sequences, branch heads
        exist; archive verify also decodes every version (a missing key ⇒ a reported problem, not a throw).
- **Depends on:** PROD-06 (secrets/keyring config) — done. **Refs:** `server/persistence/StoreBackup.java`, `server/codec/IntegrityVerifier.java`,
  `server/{StoreBackupTest,IntegrityVerifierTest}.java`, `example/KeyDisasterRecoveryDrillTest.java`,
  `crypto/{EscrowRecoveryAgent,EscrowVault}.java`,
  `server/persistence/StoreBackup.withKeySalts` (archive format 3) and `TenantKeySalts.{exportAll,importAll}`,
  `admin/tenant/TenantLifecycle.adoptShredded` (a restore must not resurrect a shredded tenant),
  `launch/ServerLauncher` (the backup tool's codec + salts),
  `it/launch/ShippedKeyringDisasterRecoveryTest.java`, `docs/backup-restore-dr.md`.

### PROD-06 — Configuration + secrets management — ✅ **DONE**
> **Wiring** — proven by [`SnapshotCacheWiringTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/launch/SnapshotCacheWiringTest.java) and [`FleetSeamsTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/launch/FleetSeamsTest.java), held by [`CompositionSurfaceTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/docs/CompositionSurfaceTest.java). The follow-on this row carried — "wire the existing `withX` builders to read from `Config`" — was closed by first **measuring** it: 69 builders, 35 called by the launcher. The gap was not a list of missing knobs. It held a snapshot-cache tier that four documented `vellum.cache.*` keys configured and **nothing constructed**, and two seams left at node-local defaults so that a `sync` lock was not honoured across a fleet (§7.3, §14.8) and exactly-once commit held per node rather than per fleet (§14.3) — with the `locks` and `commit_tokens` tables written by nobody since V1. All three are wired; the remaining unwired builders are declared by kind, with reasons, and pinned by set equality. Wiring the cache also **opened a hole in PROD-10** and `CryptoShredTest` caught it immediately: the cache holds decoded versions, so a crypto-shredded tenant's history stayed readable from memory after its key was destroyed. A shred now evicts the tenant's projects (`SnapshotCache.invalidateProject`).
> **The seven untuned settings now have keys**, and the `UNTUNED` list is empty. They were the node-drain timeout, the SSE follower budget, the two stream/socket re-authorization intervals, the campaign lease and retry budget, and read-repair — each a real knob on a shipped component that only an embedder constructing the component itself could reach, which for anyone deploying the server made them constants wearing the shape of settings. Now `vellum.drain.timeout`, `vellum.events.max-streams`, `vellum.events.reauthorization-interval` (one key for both transports, so a window cannot be tightened on SSE and left open on WebSocket), `vellum.campaign.lease`, `vellum.campaign.max-attempts` and `vellum.store.reencode-on-read`, proven by effect in [`TunableSettingsWiringTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/launch/TunableSettingsWiringTest.java) with a control apiece.
>
> **Three of them changed the shape of the work, and each is a reminder that "add a config key" is not always a small job.** The drain lives on *two* classes: `RepositoryHttpServer.withGracefulStopSeconds` is the call a reader of the launcher sees, and under the default Jetty provider it does nothing, because that object is handler-only and Jetty holds the socket — so `JettyHttpServer` grew its own drain and the launcher sets both, or the key would have read as configured and severed every request anyway (§2.10 again). The campaign lease and retry budget were **unobservable**: `finish` zeroes `jobs.lease_expiry` and the attempt count appeared nowhere, so no test could distinguish a budget of 1 from a budget of 5. Rather than settle for asserting the launcher constructs a runner, `CampaignRunner` now reports the lease in its start record and the attempts in its failure — information an operator watching a stuck or failing campaign wants regardless. **A setting nothing can observe is a setting nothing can test**; the fix is to make it observable, not to lower the standard of proof.
>
> **Not yet true:** that the launcher passes the drain to the *Jetty* servers is the one edge no effect test reaches — no request a launched node serves holds a Jetty handler for seconds — and `CompositionSurfaceTest` cannot see it either, since `withGracefulStopSeconds` is now defined on two classes and that guard matches by name. It is held by a narrow source assertion, declared in `TunableSettingsWiringTest` as the weak check it is.
- **Have → Need:** ~~Java `withX` builders only~~ → external config with precedence + startup validation, and
  a secrets backend. **Shipped** as the `config` package.
- **Acceptance:**
  - [x] layered sources with precedence (env → file → defaults), typed fail-fast accessors, and boot
        `Config.validate(schema)` reporting **every** missing/invalid key at once — `config/Config.java`;
  - [x] secrets via a `SecretsProvider` seam (env `VELLUM_SECRET_*` default; Vault/KMS pluggable), never read
        from config sources — `config/SecretsProvider.java`;
  - [x] a documented config reference generated from the schema — `docs/config-reference.md`.
- **Refs:** `config/{Config,ConfigSource,SecretsProvider,ConfigKey,ConfigSchema,VellumConfigKeys}.java`,
  `config/ConfigTest.java`, `server/persistence/CachingProviderFactory` (+`Settings`/`settingsFrom`),
  `launch/ServerLauncher` (the cache assembly, `withLockManager`, `withCommitTokenStore`, `Node.cacheStats`),
  `it/launch/{SnapshotCacheWiringTest,FleetSeamsTest,TunableSettingsWiringTest}.java`,
  `launch/ServerLauncher.Config.Tuning.Operations.Tunables` (the six settings that had a builder and no key),
  `transport/jetty/JettyHttpServer.withGracefulStopSeconds`, `admin/job/CampaignRunner` (lease + attempts now
  reported, so they can be observed), `it/docs/CompositionSurfaceTest.java`, `docs/config-reference.md`.

---

## P1 — operational maturity

### PROD-07 — Distributed tracing — ✅ **DONE**
- **Need:** ~~OpenTelemetry spans across the commit path and fleet~~, correlated with PROD-03 ids. **Shipped**
  as the `tracing` package — a JDK-only span seam (no-op default, deployer supplies an OpenTelemetry adapter,
  exactly like the SLF4J binding), with W3C `traceparent` propagation.
- **Acceptance:**
  - [x] spans for commit/checkout/getChanges + the commit critical section (criticalSection → validate →
        append) and cipher (`cipher.seal`/`cipher.open` via `EncryptingVersionCodec.withTracer`) — nested in
        one trace, attributes are ids/counts only;
  - [x] context propagated over the HTTP transport — client stamps `traceparent`, server continues the same
        trace on its thread (inside the correlation scope); trace id derives from the correlation id when
        absent, so logs and traces cross-reference. Proven by `TracePropagationTest`;
  - [x] exported to an OTLP collector — documented deployer adapter bridging the seam to the OpenTelemetry
        SDK/OTLP exporter (`docs/tracing.md`); the OTel API is not a core dependency (kept JDK-only + offline).
- **Depends on:** PROD-03 — done. **Refs:** `tracing/{Tracer,Span,SpanContext,TraceContext,RecordingTracer}.java`,
  `tracing/{TraceContextTest,TracerInstrumentationTest}.java`, `transport/TracePropagationTest.java`,
  `docs/tracing.md`.

### PROD-08 — Alerting / SLOs + security-event SIEM shipping — ✅ **DONE**
> **Wiring** — proven by [`WiredProductionControlsTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/launch/WiredProductionControlsTest.java), held by [`ProductionControlReachabilityTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/docs/ProductionControlReachabilityTest.java). `SecurityEventShipper` is on the authentication path: a rejected login ships a `security.auth-failure` event alongside the ordinary audit record. The key-usage half is closed too: the encrypting codec is handed the *audited* keyring, so every seal and open writes a `KeyUsageEvent` and the shipper forwards the denials as `security.key-open-denied`, naming the tenant and the operation. That wire was dead twice — first for want of a keyring, then because `AuditingTenantKeyring` was constructed after the codec that would have used it, leaving a correct decorator on a path no cipher call took. `CryptoShredTest#aRefusedDecryptionIsShippedAsASecurityEvent` proves it, and its control pins that a *successful* read ships nothing — ship the successes and a SIEM rule on `security.key-open-denied` fires on ordinary traffic.
- **Need:** ~~Grafana + alerts~~, and security events shipped to a SIEM. **Shipped** as the `observability`
  metrics layer (`MetricsTracer` + `Histogram`) + deploy artifacts + `admin/audit/SecurityEventShipper`.
- **Acceptance:**
  - [x] dashboards + alerts on commit latency, latch wait (`commit.criticalSection`), cipher latency, error
        rates, edge rate-limiting — `MetricsTracer` turns the PROD-07 spans into
        `vellum_operation_duration_seconds` histograms + `vellum_operation_errors_total` counters on
        `/metrics`; `deploy/observability/{prometheus-alerts.yml,grafana-dashboard.json}`;
  - [x] SLOs defined (commit p99 < 500ms, commit/HTTP error ratio < 5%, latch/cipher health) with page/ticket
        thresholds — `docs/slos-and-alerting.md` (rejections excluded from the availability SLO);
  - [x] security events shipped to a SIEM — `SecurityEventShipper` forwards denied key-opens and auth failures
        as `AuditEvent`s through the existing `AuditSink`/`ShippingAuditLog` path; SIEM alerts on spikes.
> **Wiring (§13.3 slice)** — proven by [`PerformanceMetricsWiringTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/launch/PerformanceMetricsWiringTest.java). `PerformanceMetrics` was **constructed by no production code**: every recording call site existed and was correct, each behind an `if (metrics != null)` guard nothing ever made true, so replay depth, optimistic-commit contention, sync-lock grant/reject/hold/stale-break and the cache hit ratio existed only in unit tests. Four wires now agree — the engine records replay depth, the service records commits and hands the same instance to its `LockManager`, the cache is attached as a stats source, and `RepositoryHttpServer.withPerformanceMetrics` exports it on `/metrics`. The tests assert on **values after driving the behaviour**, not on series being present: a scrape rendering `vellum_lock_acquires_rejected_total 0` is what a correctly-wired quiet server and a completely unwired one both produce.
- **Depends on:** PROD-03 — done. **Refs:** `observability/{MetricsTracer,Histogram,PrometheusExporter}.java`,
  `admin/audit/SecurityEventShipper.java`, `transport/http/server/RepositoryHttpServer.withSecurityEvents`
  (the auth-failure call site), `crypto/AuditingTenantKeyring` (the key-usage source),
  `observability/MetricsTracerTest.java`, `admin/audit/SecurityEventShipperTest.java`,
  `crypto/{AuditingTenantKeyring,AuditingPayloadCipher,KeyUsageEvent,KeyUsageLog}.java` (the key-usage
  source, wired into the encrypting codec by `launch/ServerLauncher`),
  `it/launch/WiredProductionControlsTest.java`, `it/launch/CryptoShredTest.java`,
  `observability/PerformanceMetrics.java` (+`RepositoryHttpServer.withPerformanceMetrics`),
  `it/launch/PerformanceMetricsWiringTest.java`,
  `deploy/observability/*`, `docs/slos-and-alerting.md`.

### PROD-09 — Retention execution + orphan-version GC — ✅ **DONE**
> **Wiring** — proven by [`WiredProductionControlsTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/launch/WiredProductionControlsTest.java), held by [`ProductionControlReachabilityTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/docs/ProductionControlReachabilityTest.java). `RetentionExecutor` is built by the launcher, run on demand as the `retention` and `orphan-gc` campaigns, and swept on a timer when `vellum.retention.interval` is set. The cold-storage half is wired too: set `vellum.retention.archive.dir` and each pruned version is written to `<dir>/<project>/<versionId>.vv` before it is deleted, through the store's own codec — so with encryption at rest the archive is ciphertext and a crypto-shred makes it unreadable, rather than a plaintext recovery path around PROD-10's erasure. Absent, the sink discards, which is now a documented default rather than the only behaviour.
- **Have → Need:** ~~`RetentionPolicy`/`retentionCandidates` *identify*~~ → a safe executor + orphan cleanup.
  **Shipped** as `admin/retention/RetentionExecutor` + `admin/retention/ArchiveSink`, plus a `PersistenceProvider.remove` primitive.
- **Acceptance:**
  - [x] archive-then-delete executor that respects snapshots and branch ancestry — prunes only policy
        candidates that are reachable but **not required to resolve any head** (nearest-snapshot-to-head chain
        over all branches) and not a referenced merge parent; unsafe candidates are skipped. Proven: head
        still resolves + `IntegrityVerifier` passes after a re-baseline prune;
  - [x] cleanup of orphan version rows from the insert-before-advance crash window — orphan GC removes
        versions reachable from no head, run on the **post-prune** graph (also collects prune-stranded roots);
  - [x] cold-storage/archival option; every prune audited — `ArchiveSink` (archive-then-delete;
        `InMemoryArchiveSink` reference), every removal an `AuditEvent`.
- **Depends on:** PROD-02 — done. **Refs:** `admin/{RetentionExecutor,ArchiveSink,InMemoryArchiveSink,FileArchiveSink}.java`,
  `server/persistence/PersistenceProvider.remove` (InMemory + Jdbc), `server/codec/IntegrityVerifier` (snapshot-aware root),
  `launch/ServerLauncher` (the `retention`/`orphan-gc` campaigns + the `vellum.retention.interval` sweep),
  `admin/RetentionExecutorTest.java`, `admin/retention/FileArchiveSinkTest.java`,
  `it/launch/WiredProductionControlsTest.java`, `docs/retention.md`.

### PROD-10 — Tenant lifecycle (provision / suspend / delete via crypto-shred) — ✅ **DONE**
> **Wiring** — proven by [`CryptoShredTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/launch/CryptoShredTest.java) and [`DerivedTenantKeyringTest`](../../repository-server/src/test/java/com/humanfactor/emf/repository/server/crypto/DerivedTenantKeyringTest.java), held by [`ProductionControlReachabilityTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/docs/ProductionControlReachabilityTest.java). `TenantLifecycle` is on `AdminControlApi`, `requireWritable` is on the secured service's one write gate, and delete is a real crypto-shred. **Three things had to be built before the shred could mean anything**, because the row was ticked while none of them existed: nothing constructed a keyring; every keyring in the tree held its keys in a map, so a shred lasted until the next restart and a restart erased every tenant anyway; and nothing sealed a single byte with a tenant key, so destroying one erased nothing. `DerivedTenantKeyring` derives each key from `vellum.keyring.master` and a per-tenant salt in `tenant_key_salts` — durable across restarts, and **underivable by the holder of the master secret once the salt is destroyed**, which is the difference between erasure and bookkeeping. Enable the sealing with `vellum.encryption.at-rest`.
> **Status is now durable and fleet-wide**, which it was not. The lifecycle kept ACTIVE/SUSPENDED in a `ConcurrentHashMap` field, so the two halves of one lifecycle had different durability: the shred outlived a restart because its salt tombstone did, while a suspension lapsed on the next bounce and was never visible to any other node. **Suspend is a containment action** — an operator reaches for it on a billing stop, a compromised credential, a regulator's instruction — and "held on whichever node served the admin call, until that node restarts" is not containment; the rest of the fleet accepted writes throughout. Every existing test suspended and asserted on the same node object in one process, a topology in which the map *is* the whole fleet and never restarts, so the two conditions that make the field wrong were the two conditions no test created. Status now lives in `tenant_status` (schema `V6`), proven by [`TenantSuspensionDurabilityTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/launch/TenantSuspensionDurabilityTest.java) across a restart and across two nodes, each half paired with the control that rules out its boring explanation.
>
> One knock-on worth recording: `CryptoShredTest#aShreddedTenantIsNotResurrectedByRelistingIt` asserted the shredded tenant came back `null` after a restart. That was true only because the DELETED was *forgotten* — the tenant was unknown, not known-destroyed — so the assertion pinned the weaker half of the "deleted or not at all" it was written to express. It now asserts `DELETED`.
>
> **Not yet true:** escrow is not wired (a derived key has no wrapped copy to escrow, so `EscrowVault.destroy` has nothing to destroy — the second half of this row's delete bullet is inapplicable by design rather than unmet), and the keyring has no rotation, so one generation per tenant. Rotation is a deliberate non-goal here, not an oversight: it needs re-encryption of existing history under the new generation, which is a campaign and a migration, not a wire.
- **Need:** ~~first-class tenant provision/suspend/**delete**~~, with delete as audited crypto-shred.
  **Shipped** as `admin/tenant/TenantLifecycle` over new `TenantKeyring.shred` + `EscrowVault.destroy` primitives.
- **Acceptance:**
  - [x] provision (keys, quotas, ACL seed via a seed hook) and suspend (block writes, keep data) with a
        `requireWritable` write-path guard + `TenantNotWritableException`;
  - [x] **delete = destroy every key generation** (`keyring.shred`) **incl. escrow copies**
        (`escrow.destroy`), rendering the encrypted history unreadable without mutating the log; audited;
        irreversible-confirmation (confirm == tenant id) + legal-hold window. **Proven**: after delete the
        history reads `CipherException` *and* escrow recovery has nothing to rebuild from;
  - [x] documented caveat: unencrypted/shared-key data has no crypto-shred path — `docs/tenant-lifecycle.md`.
- **Depends on:** PROD-05, PROD-11 — both done. **Refs:** `admin/{TenantLifecycle,TenantStatus,TenantNotWritableException}.java`,
  `crypto/{TenantKeyring.shred,InMemoryTenantKeyring.shred,AuditingTenantKeyring.shred,EscrowVault.destroy,InMemoryEscrowVault.destroy}`,
  `server/crypto/{DerivedTenantKeyring,TenantKeySalts,JdbcTenantKeySalts,InMemoryTenantKeySalts,ShreddedTenantException}.java`
  (the durable, shreddable keyring the crypto-shred claim needs),
  `server/SecuredRepositoryService.withTenantLifecycle` (the `requireWritable` write gate),
  `server/codec/EncryptingVersionCodec` (wired by `vellum.encryption.at-rest`, so there is ciphertext to strand),
  `server/persistence/VellumSchema` V4 (`tenant_key_salts`) and V6 (`tenant_status`),
  `admin/tenant/{TenantStatusStore,InMemoryTenantStatusStore,JdbcTenantStatusStore}.java`
  (the durable, fleet-shared status the suspend claim needs),
  `admin/TenantLifecycleTest.java`, `server/crypto/DerivedTenantKeyringTest.java`,
  `it/launch/{CryptoShredTest,TenantSuspensionDurabilityTest}.java`, `docs/tenant-lifecycle.md`.

### PROD-11 — Admin job orchestration (campaigns) — ✅ **DONE**
> **Wiring** — proven by [`WiredProductionControlsTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/launch/WiredProductionControlsTest.java), held by [`ProductionControlReachabilityTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/docs/ProductionControlReachabilityTest.java). `CampaignRunner` executes: `AdminControlApi.startCampaign` creates the job and puts the work-list through the runner's lease/checkpoint/retry/cancel/audit machinery. Two campaign types are registered (`retention`, `orphan-gc`). Before this the API could list and cancel jobs that nothing created and nothing ran.
- **Need:** ~~tracked, resumable, idempotent jobs~~ for long-running fleet actions. **Shipped** as the
  `Job`/`JobStore`/`CampaignRunner` model with a fleet-durable `JdbcJobStore`.
- **Acceptance:**
  - [x] a job model (progress, checkpoint, retry, audit) — `Job` (completed/total checkpoint, cancel flag,
        lease) + `CampaignRunner` (per-item checkpoint, bounded retry, lifecycle audit) for
        key-rotation→reencode / migration / bulk re-ACL / tenant-delete;
  - [x] jobs survive node restarts and coordinate across the fleet — `JdbcJobStore` persists the checkpoint
        and gates execution with an atomic `claim` lease (`SELECT … FOR UPDATE`), so exactly one node runs a
        job and another resumes from the checkpoint on lease expiry;
  - [x] operator-visible status + cancel — `JobStore.list`/`find` and `requestCancel` (observed at the next
        item boundary).
- **Refs:** `admin/{Job,JobStatus,JobStore,InMemoryJobStore,JdbcJobStore,CampaignRunner}.java`,
  `admin/AdminControlApi.startCampaign` (+`withCampaigns`), `admin/AdminCli` (`campaigns`, `campaign-run`),
  `admin/{CampaignRunnerTest,JdbcJobStoreTest}.java`, `it/launch/WiredProductionControlsTest.java`,
  `docs/campaigns.md`.

### PROD-12 — Resilience: retry/backoff/breakers, TLS/cert lifecycle, pool tuning — ✅ **DONE**
> **Wiring** — proven by [`WiredProductionControlsTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/launch/WiredProductionControlsTest.java), held by [`ProductionControlReachabilityTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/docs/ProductionControlReachabilityTest.java). `Retry` and `CircuitBreaker` guard connection acquisition through `ResilientDataSource`, wrapped around the datasource before any `Jdbc*` store is built (`vellum.db.resilience`). Wiring them exposed a defect in the breaker itself: `call` held the object's monitor across the guarded action, which would have serialized every database acquisition in the server — correct for its single-threaded unit test, wrong for its only real use. The keyring/HSM half is wired too, as `ResilientTenantKeyring` around key acquisition, on its own breaker so a failing HSM does not trip the database's. It closes a gap the datasource guard leaves by design: `ResilientDataSource` retries `getConnection()` and stops, because replaying a statement mid-transaction is not idempotent, while deriving a key is — so a statement-level failure on the salt query is ridden out only by this guard. Building it surfaced the property that decides whether it helps or harms: **a refusal is not a failure.** A `CipherException` — a crypto-shredded tenant — is the keyring answering no, and counting it toward the breaker would let one completed deletion, polled by clients that have not noticed, open the circuit for every other tenant on the node.
- **Have → Need:** ~~throws / fail-closed~~ → transient-failure handling around DB and keyring/HSM.
  **Shipped** as the `resilience` package (`Retry`, `CircuitBreaker`, `ReloadableSslContext`).
- **Acceptance:**
  - [x] retry/backoff + circuit-breakers on DB and keyring/HSM calls — `Retry` (exponential backoff, a
        `retryOn` predicate that keeps crypto **fail-closed** — key-denial is never retried) + `CircuitBreaker`
        (CLOSED/OPEN/HALF_OPEN, opens fast, `CircuitOpenException` never fabricates a result);
  - [x] TLS cert rotation without downtime — `ReloadableSslContext` + a new `RepositoryHttpServer`
        constructor; the configurator reads the live context per handshake, so `reload` needs no restart
        (proven by `TlsRotationTest` against a live server);
  - [x] connection-pool sizing/health documented and tuned — `docs/resilience.md` (size from
        `commit.criticalSection` latency, validate connections, tie pool health to the `db` readiness probe).
- **Refs:** `resilience/{Retry,CircuitBreaker,CircuitOpenException,ReloadableSslContext}.java`,
  `server/persistence/ResilientDataSource.java` (the DB call site, ahead of every `Jdbc*` store),
  `server/crypto/ResilientTenantKeyring.java` (the keyring call site, around key acquisition),
  `resilience/{RetryTest,CircuitBreakerTest}.java`, `server/crypto/ResilientTenantKeyringTest.java`,
  `transport/TlsRotationTest.java`, `it/launch/WiredProductionControlsTest.java`, `docs/resilience.md`.

### PROD-13 — API docs (OpenAPI) + deploy artifacts — ✅ **DONE**
- **Need:** ~~an OpenAPI spec + reproducible deploy artifacts~~. **Shipped** as `deploy/api/openapi.yaml`,
  `deploy/Dockerfile`, `deploy/helm/vellum`, and `docs/deployment.md`.
- **Acceptance:**
  - [x] OpenAPI for `RepositoryHttpServer` routes — `deploy/api/openapi.yaml` (all routes + session/correlation/
        trace/idempotency headers + the full error-status map); `OpenApiSpecTest` guards it against drift
        (every server route must be documented); generate client SDKs/docs with any OpenAPI generator;
  - [x] signed container images — `deploy/Dockerfile` builds `repository-dist` (the same distribution as the
        release tarball) two-stage and non-root, and CI **builds + `/healthz` smoke-tests it on every run**,
        not only on a release tag; documented cosign sign / SBOM / attest + admission verification;
  - [x] Helm chart / IaC — `deploy/helm/vellum` (fleet replicas, `VELLUM_*` config + referenced Secret,
        `/healthz`·`/readyz` probes + drain, TLS keystore Secret for rotation);
  - [x] pinned dependencies + reproducible build — all `pom.xml` versions pinned ✅, base digests pinned ✅,
        and jars **timestamp-normalised** by `<project.build.outputTimestamp>` in the root pom ✅. Verified by
        building twice and diffing (byte-identical), and by overriding the property (bytes change; the
        ISO-8601 and epoch-seconds forms agree). `ENV SOURCE_DATE_EPOCH` alone does nothing — Maven never
        reads it — which is what the earlier `[~]` recorded, alongside a Dockerfile that could not build the
        reactor at all. Both fixed; `ContainerBuildTest` guards the property, the module the image builds, the
        launcher's executable bit, and the CI gate.
- **Depends on:** PROD-06 — done. **Refs:** `deploy/api/openapi.yaml`, `deploy/Dockerfile`, `.dockerignore`,
  `deploy/helm/vellum/*`, `transport/OpenApiSpecTest.java`, `it/docs/ContainerBuildTest.java`,
  `docs/deployment.md`.

---

## P2 — scale, polish, governance

### PROD-14 — Capacity / load-shedding + autoscaling signals — ✅ **DONE**
- **Shipped** as `protocol/LoadShedder` + `/metrics` autoscaling gauges + a commit-ceiling benchmark.
- **Acceptance:**
  - [x] connection/DoS-level throttling beyond the windowed quota — `LoadShedder` caps node-wide in-flight
        work and sheds the overflow with `503` at admission (before routing/auth), wired via
        `RepositoryHttpServer.withLoadShedder`;
  - [x] autoscaling signals — `/metrics` exports `vellum_inflight_requests` / `_capacity` /
        `vellum_saturation_ratio` / `vellum_load_shed_total` (HPA targets the saturation ratio);
  - [x] documented + benchmarked per-project commit-serialization ceiling — `CommitCeilingBenchmarkTest`
        measures the single-writer sequential ceiling; `docs/capacity.md` explains it and the mitigations
        (branch/batch/shard) plus the lock-free read path.
- **Depends on:** PROD-08 — done. **Refs:** `protocol/LoadShedder.java`, `protocol/{LoadShedderTest,CommitCeilingBenchmarkTest}.java`,
  `transport/http/RepositoryHttpServer` (withLoadShedder + gauges), `docs/capacity.md`.

### PROD-15 — Chaos / fault-injection testing + read-replica story — ✅ **DONE**
- **Shipped** as `chaos/FaultInjectingPersistenceProvider` + chaos tests + the documented read-replica topology.
- **Acceptance:**
  - [x] fault injection in CI — `FaultInjectingPersistenceProvider` (deterministic countdown of read/write
        faults) drives `ChaosFaultInjectionTest`: a failed commit leaves no partial state, a read failure is
        surfaced not corrupting, and the PROD-12 `Retry`/`CircuitBreaker` recover/trip. The decorator pattern
        extends to keyring/HSM + node-kill/partition in a staging harness (documented);
  - [x] documented read-replica topology for the lock-free read path — service-level split (writes→primary
        with strongly-consistent commit reads, checkout/history→replicas), demonstrated by
        `ReadReplicaRoutingTest` (replication via `StoreBackup`), `docs/chaos-and-replicas.md`.
- **Depends on:** PROD-07 — done. **Refs:** `chaos/FaultInjectingPersistenceProvider.java`,
  `chaos/ChaosFaultInjectionTest.java`, `server/ReadReplicaRoutingTest.java`, `docs/chaos-and-replicas.md`.

### PROD-16 — Governance: audit WORM/retention, data residency, legal hold — ✅ **DONE**
> **Wiring** — proven by [`WiredProductionControlsTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/launch/WiredProductionControlsTest.java), held by [`ProductionControlReachabilityTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/docs/ProductionControlReachabilityTest.java). `WormAuditLog` seals every audit event into a tamper-evident chain when `vellum.audit.worm.retention` is set, composed over the durable log rather than replacing it (the WORM log keeps records in this node's heap). `AdminControlApi.verifyAuditIntegrity` is the operator question it exists to answer, and legal holds are wired to the same registry the retention executor consults.
- **Shipped** as the `governance` package (`WormAuditLog`, `ResidencyRegistry`, `LegalHoldRegistry`).
- **Acceptance:**
  - [x] WORM/retention for the audit trails — `WormAuditLog`: append-only, SHA-256 hash-chained
        (tamper-evident, `verifyIntegrity`/static `verifyChain`), with a retention floor (`purgeExpired`
        removes only past-retention records and re-seals);
  - [x] data-residency controls — `ResidencyRegistry` pins a tenant to a region and `requireServable`
        refuses out-of-region access (`ResidencyViolationException`), enforced in
        `SecuredRepositoryService.guard` — the one method every project-scoped call funnels through, so reads,
        writes, locks and administration are covered by construction rather than by a list of verbs. Refusal is
        HTTP **451**; the check runs *after* authorization, so an unauthorized caller learns nothing about
        pinning; and it is **off until configured** (`vellum.governance.region` / `.tenant-regions` /
        `.project-tenants`), with an unpinned tenant servable anywhere. Residency still holds primarily by
        deployment topology (region-local fleets over region-local stores); this is the belt-and-braces second
        line. Wired late: for months the row named no call site while this page implied one — see the
        [audit ledger](design-note-audit-ledger.md#residency);
  - [x] legal-hold overrides retention and crypto-shred — one shared `LegalHoldRegistry`:
        `RetentionExecutor.withLegalHolds` skips held projects, `TenantLifecycle` refuses to delete a held
        tenant, `WormAuditLog` never purges a held record.
- **Depends on:** PROD-09 — done. **Refs:** `governance/{WormAuditLog,ResidencyRegistry,ResidencyViolationException,LegalHoldRegistry}.java`,
  `governance/{WormAuditLogTest,GovernanceControlsTest}.java`, `server/SecuredRepositoryService.guard`
  (+`withResidency`), `server/SecuredResidencyEnforcementTest.java`, `launch/ServerLauncher` (config wiring),
  `admin/retention/RetentionExecutor.withLegalHolds`, `admin/tenant/TenantLifecycle` (shared registry),
  `admin/audit/ShippingAuditLog` (the chain is composed over the durable log, not substituted for it),
  `admin/AdminControlApi.verifyAuditIntegrity` (+`auditChainLength`), `admin/AdminCli` (`audit-verify`),
  `it/launch/WiredProductionControlsTest.java`, `docs/governance.md`.

### PROD-17 — Supply chain: SBOM, artifact signing, dependency/vuln scan — ✅ **DONE**
- **Shipped** as the `supply-chain` CI workflow + a CI-only SBOM Maven profile + `docs/supply-chain.md`.
- **Acceptance:**
  - [x] SBOM generated per build — CycloneDX via the `-Pci` profile (`target/bom.json`), uploaded as an
        artifact; kept out of the offline default build so `mvn -o` is unaffected;
  - [x] artifacts signed — keyless cosign signs the release image and attaches the SBOM as a CycloneDX
        attestation bound to the digest;
  - [x] dependency/vuln scanning gating releases — Trivy scan **fails the build on HIGH/CRITICAL**
        (`exit-code: 1`), the release gate.
- **Refs:** `.github/workflows/supply-chain.yml`, `pom.xml` (ci profile), `SupplyChainConfigTest.java`,
  `docs/supply-chain.md` (composes with `docs/deployment.md`).

### PROD-18 — Admin control UI / CLI — ✅ **DONE**
> **Wiring** — proven by [`WiredProductionControlsTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/launch/WiredProductionControlsTest.java), held by [`ProductionControlReachabilityTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/docs/ProductionControlReachabilityTest.java). `AdminCli` has a run loop (`AdminCli.run`) and the launcher starts it on stdin/stdout when `vellum.admin.console=true`. It previously had no `main`, no loop and no caller, so the CLI this row describes could not be run.
- **Shipped** as `admin/AdminControlApi` + `admin/AdminCli` + `docs/admin-control.md`.
- **Acceptance:**
  - [x] admin API (read + privileged command) with an operator auth tier and admin-action audit —
        `AdminControlApi` gates every call on the server-operator role and audits it, tying together node
        drain (PROD-04), campaign jobs (PROD-11), and tenant lifecycle + legal hold (PROD-10/16); an unwired
        subsystem is refused;
  - [x] CLI over the admin API — `AdminCli.execute` (login + status/drain/jobs/job-cancel/tenant-status/
        suspend/resume/delete/hold/release), fully unit-testable, adds no privilege of its own;
  - [x] Grafana for observability — the PROD-08 dashboard/alerts (`deploy/observability`);
  - [x] a thin control UI last — documented as a thin client over `AdminControlApi` (presentation only, same
        auth + audit).
- **Depends on:** PROD-11, PROD-13 — both done. **Refs:** `admin/{AdminControlApi,AdminCli}.java`,
  `admin/AdminCli.run` (the stdin/stdout loop), `launch/ServerLauncher.ADMIN_CONSOLE_THREAD`
  (started by `vellum.admin.console`), `admin/{AdminControlApiTest,AdminCliTest}.java`,
  `it/launch/WiredProductionControlsTest.java`, `docs/admin-control.md`.
