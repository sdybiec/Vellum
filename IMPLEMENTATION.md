# Vellum — Implementation Status

Implementation of **Vellum** — the design in
[`docs/Vellum-Specification.md`](docs/Vellum-Specification.md), following
its phased plan (spec §17). Brand on top, `com.humanfactor.emf.repository` library
identity underneath.

## Contents

- [Build](#build) · [Progress by phase](#progress) · [Module layout](#module-layout)
- [Design note: EMF-independent core](#design-note-operation-core-is-emf-independent) · [EMF binding](#emf-binding)
- [What the tests verify](#what-the-tests-verify) · [Extension points (SPIs)](#extension-points-custom-strategy-spis)
- Summary: [Transports & deployments](#networking-transports-and-deployments) · [Performance & benchmarks](#performance-and-benchmarks) · [EMF example suite](#the-emf-example-suite) · [Design notes](#design-notes) · [Streaming & the edge](#streaming-and-the-networking-edge) · [Fleet quotas](#fleet-quotas) · [Browser tier](#browser-tier-adr-0015) · [Scope boundaries](#scope-boundaries)

## Build

Maven, **Java 17+** (consistent with the sibling Cambium and Tessera frameworks):

```bash
mvn test        # compile + run the test suite
mvn package     # build the jar
```

- Group `com.humanfactor.emf`, base package `com.humanfactor.emf.repository`. There is no single
  `repository` artifact: the reactor parent is `repository-parent` and each module publishes its own
  (`repository-core`, `repository-server`, …).

## Progress

| Phase (spec §17) | Status |
|------------------|--------|
| **0 — Foundations**: operation model + `apply`/`reverse`/`canonize` + axiom tests | ✅ done |
| **1 — Client change tracking (Core SDK)**: `ChangeRecorder` SPI, composite grouping, `ProjectSpace`, durable pending log | ✅ done |
| **2 — Server versioning & persistence**: `PersistenceProvider` + in-memory backend, `VersioningEngine`, `RepositoryService` skeleton | ✅ done |
| **3 — Synchronization**: optimistic commit/update, locked sync, leased locks, offline reconcile | ✅ done |
| **4 — Conflict detection**: strategy SPI, AlwaysTrue + FineGrained (§8.4/§8.5), detector, requires-closure, wired into sync | ✅ done |
| **5 — Merging**: two-phase merge (decisions + rerecording), `HeadlessMergePolicy` (abort/prefer-local/prefer-incoming), wired into update | ✅ done (interactive RCP **Merge Wizard** built in the Tycho `repository-rcp` workbench, opened on a `CONFLICT` update) |
| **6 — Security**: pluggable authn (+sessions) & authz (ACL), `SecuredRepositoryService` guarding all calls | ✅ done (LDAP = production authn binding) |
| **7 — History, soft-conflicts, mining**: history/diff view-model, integrity soft-conflicts, mining API | ✅ done (RCP **History Browser** view — version-graph column + element-level diff — built in the workbench; EMF Validation = production integrity binding) |
| **8 — Operations & administration**: AdminService (audited), retention/quota, maintenance mode, metrics, Cambium-style migration | ✅ done (CLI/console = frontends; Cambium `UpgradingResourceSet` = production migration binding) |
| **9 — Client frontends beyond RCP**: CLI over the Core SDK + REST/JSON gateway seam | ✅ done (CLI + read-only REST console; browser *editing* — a v1 non-goal — since delivered by the ADR 0015 browser tier, see [Browser tier](#browser-tier-adr-0015)) |
| **10 — Robustness, scale & compatibility**: trust-boundary validation, idempotent commit, format negotiation, BLOBs, eventing, partitioning, rate limit | ✅ done |
| **11 — Extension & hardening**: JDBC persistence provider + end-to-end multi-frontend integration test + SPI docs | ✅ done |

**All 11 phases complete, plus the full EMF integration layer and every SPI production
binding — the suite is green.** For scale: `mvn verify` ran **3,552 tests** across the Java reactor on
2026-08-27 (excluding the RCP/Tycho bundles, which build under `-pl repository-rcp`), and the browser tier
adds **373** under vitest. Those two numbers are measurements of a commit, not properties of the project —
re-run the commands rather than trusting them; what this line asserts about *today* is only that the suite
is green.

## Module layout

The Java code is `com.humanfactor.emf.repository.*`, grouped by concern below. **There is no top-level
`src/`** — the root `pom.xml` is an aggregator and each package lives in the Maven module that owns it
(`repository-core/src/main/java/…`, `repository-server/src/main/java/…`, and so on); this section groups by
*package*, which is the axis the design notes and the code use, not by module. Packages large enough to become
their own trees (`server`, `transport`, `admin`) are split into sub-packages — see the
[package-structure design notes](docs/design) for the decompositions.

**Core model & operations**
- `model/` — `ModelElementId`, `ModelElement` (+`InMemoryModelElement`), `Project` (+`InMemoryProject`) (§4.1)
- `operation/` — the §4.2 taxonomy: `AbstractOperation → FeatureOperation → Attribute/Reference…`, `CreateDeleteOperation`, `CompositeOperation`
- `change/` — `ChangePackage`, `LogMessage` (§4.3)
- `version/` — `VersionId`, `Version`, `Branch`, `Snapshot` — the version tree (§4.3)

**Client Core SDK**
- `client/` — `ChangeRecorder` SPI (+`ApiChangeRecorder`), `ProjectSpace` (§3.1), `DurablePendingLog` (§14.2), `SynchronizationController` (§7)
- `conflict/` — `ConflictDetectionStrategy` SPI, `FineGrained`/`AlwaysTrue`, `ConflictDetector` (§8.3–8.5)
- `merge/` — two-phase `Merger`, `HeadlessMergePolicy` (+Abort/PreferLocal/PreferIncoming) (§9, §3.2)

**Server & fleet coordination** — `server/` is the service surface (`RepositoryService`, `SecuredRepositoryService`, `VersioningEngine`, `RepositoryEndpoint`); the rest is split by concern:
- `server.persistence/` — `PersistenceProvider` SPI (+InMemory/Jdbc), schema tooling, `StoreBackup` (§12)
- `server.commit/` — `CommitCoordinator` + `CommitTokenStore` (+Local/InMemory/Jdbc) — commit-under-lock & idempotency (§7.1, §14.3)
- `server.lock/` — `LockManager`, `LockStore` (+InMemory/Jdbc) — leased sync locks (§7.3, §14.8)
- `server.snapshot/` — `SnapshotPolicy` cadence + `SnapshotSource`
- `server.codec/` — `VersionCodec` (Binary/Java/Encrypting), `IntegrityVerifier` (§12, §14.5)
- `server.quota/` — the `CommitQuota` family: identity / tenant / project / branch / role / window / op-type / metamodel-type budgets, each +InMemory/Jdbc (§13.2)
- `server.resolver/` — `TenantResolver` / `RoleResolver` — commit attribution feeding the quotas

**Security** — `security/` — pluggable authn (+`Ldap` over `DirectoryBinder`) & sessions (`SessionStore` +InMemory/Jdbc), authz (`AclAuthorizationStrategy`, `AclStore`) (§10, §14.7)

**Administration & operations** — `admin/` is the control surface (`AdminControlApi`, `AdminService`, `AdminCli`); split by subsystem:
- `admin.audit/` — `AuditLog` (+InMemory/Jdbc) + sink chain + `SecurityEventShipper` (§13.5)
- `admin.job/` — `JobStore` (+InMemory/Jdbc), `CampaignRunner`
- `admin.retention/` — `RetentionPolicy` / `QuotaPolicy` families, `RetentionExecutor`, `ArchiveSink` (§13.2)
- `admin.event/` — `AdminEventBus` (+InMemory / Jdbc DB-tail)
- `admin.health/` — `HealthProbe`, `NodeHealth` (drain), `MaintenanceMode`, `ServerMetrics`
- `admin.tenant/` — `TenantLifecycle` provisioning
- `observability/` — Prometheus exporter, request counters (§13.3); `governance/`

**History, mining, integrity**
- `history/` — `HistoryBrowser` view-model: `VersionInfo` / `Diff` / `ChangeSummary` (§6.3)
- `mining/` — `RepositoryMiner` + `MiningReport` (§11)
- `integrity/` — `IntegrityConstraint` SPI + `ReferentialIntegrityConstraint`, `SoftConflictService` (§8.5)

**Transport & frontends**
- `transport/` — the wire core (`WireCodec`, `Json`, `Tls`) over two protocol bindings:
  - `transport.http/` — Admin / Repository / EditView HTTP(S) client+servers (JDK `jdk.httpserver`)
  - `transport.hessian/` — the Hessian binary stack (RPC, hybrid, Jetty/Caucho servlet deployments, snapshot streaming); `provided` deps
- `gateway/` — framework-agnostic REST/JSON seam, Tiers B/C (§3.2)
- `cli/` — headless command frontend over the Core SDK, Tier A
- `editsession/` — server-hosted edit-session multiplex (Tier B extension)
- `event/` — `NotificationTransport` + `VersionEvent` (§14.5)

**Robustness, scale & platform**
- `protocol/` — `ProtocolNegotiator`, `CommitToken`, `RateLimiter`, `LoadShedder` (§14.3, §14.7)
- `validation/` — `CommitValidator` trust boundary (§14.1)
- `blob/` — `BlobStore` (+InMemory / Filesystem; content-addressed, streaming) (§14.6)
- `partition/` — `PartitioningStrategy` (Tessera seam) (§14.4)
- `resilience/`, `chaos/`, `config/`, `launch/` (`ServerLauncher`), `logging/`, `tracing/`

**EMF & ecosystem bindings** (all `provided`; the core stays Eclipse-free)
- `emf/` — `EmfModelMapper`, `NotificationChangeRecorder`, `EmfProject`, `EmfValidationConstraint` (§4.1/§5/§8.5)
- `cambium/` — `CambiumMigrationStrategy` over the `ModelUpgrader` seam (§13.4)
- `tessera/` — `TesseraPartitioningStrategy` over `FragmentationPolicy` (§14.4)
- `migration/` — `MigrationStrategy` SPI + `MigrationService` (§13.4)

**Cryptography** (§14.5)
- `crypto/` — cipher suites & payload ciphers, tenant keyrings, KEM/signature schemes, escrow, HSM, key-usage audit
- `signing/` — signed commits, history audit, chain-of-custody

The test tree (`src/test/java/…`) mirrors these packages; what each suite verifies is in
[What the tests verify](#what-the-tests-verify) below.

## Design note: operation core is EMF-independent

The operation algebra (spec §4.2) is defined over the abstract attributed-graph model
(spec §4.1), independent of any concrete metamodel. Phase 0 therefore implements it as
plain Java against a `Project` interface, with `InMemoryProject` as the reference
backing store. This keeps the algebra self-contained and unit-testable without EMF
code generation.

The **EMF/Ecore binding** — an EMF-`Resource`-backed `Project`, notification-driven
change recording (spec §5), and Cambium/Tessera integration — arrives with the
model-integration layer, implementing the same interfaces.

### EMF binding

#### 1 · EmfModelMapper — the share/checkout boundary

The first increment of the EMF integration layer is landed: **`EmfModelMapper`**
(`emf/` package) bridges a real EMF `Resource` (EObjects, XMI) and the repository's
metamodel-agnostic `Project` — the share/checkout boundary where EMF models enter and
leave the repository. Each `EObject`'s XMI id is its stable `ModelElementId`, so identity
survives the round trip; operations run unchanged on the `Project` and materialize back
to the EMF model. Verified against a real EMF runtime (dynamic Ecore metamodel):
Project→EMF, EMF→Project (identity-preserving), operation-drives-EMF, and XMI
serialization round-trip. EMF is a `provided` dependency, so the Eclipse-free core is
unaffected for consumers who don't use the binding.

#### 2 · NotificationChangeRecorder (§5.2)

Second increment landed: **`NotificationChangeRecorder`** (spec §5.2) — the
EMF-notification-driven `ChangeRecorder`. It attaches an `EContentAdapter` to the model
resource and translates each EMF `Notification` (attribute set, single/multi reference
add/remove/move, containment create/delete, resource-level create) into the matching
operation — producing the *same* operations `ApiChangeRecorder` produces by hand.
Verified against a real EMF runtime: editing a live EMF model records operations that
replay to exactly the mapped EMF state, and attribute operations carry the correct
old/new values.

#### 3 · Write-through EmfProject

Third increment landed: a **write-through EMF-backed `Project`** (`EmfProject` +
`EmfModelElement`). `ModelElement` is now an interface (`InMemoryModelElement` is the
default impl); the EMF-backed element's mutators write directly to `EObject`s, and its
`references(feature)` returns a live `List<ModelElementId>` view over the EObject's
`EList` (translating ids ⇄ EObjects). Operations therefore apply straight to the EMF
model — no in-memory mirror. `EmfProject.copy()` yields a detached serializable
`InMemoryProject` snapshot, so version snapshots stay serializable. Verified: attribute/
create/reference operations mutate real EObjects, and recorded operations replay onto a
fresh EMF-backed project reproducing the model.

#### 4 · Cambium migration adapter (§13.4)

Fourth increment landed: the **Cambium migration adapter** (`cambium/` package, spec
§13.4). `CambiumMigrationStrategy` implements the `MigrationStrategy` SPI and owns the
`Project ⇄ EMF-stream` round trip: it materializes the head state as an EMF `XMIResource`
under the *source* metamodel, hands the serialized stream to a `ModelUpgrader` for the
`stream → stream` metamodel-evolution replay, then reads the upgraded stream back into a
metamodel-agnostic `Project` under the *target* metamodel. `ModelUpgrader` is the
one-method Cambium seam — its production binding is Cambium's `UpgradingResourceSet` /
`EModelEvolutionModelUpgrader`, keyed by the version-stamped content types of the §13.4
identity triangle — so the versioning engine and operation algebra stay EMF/Cambium-free.
Verified against a real EMF runtime: a version-stamped `title → name` upgrade migrates a
project's state, leaves the input untouched, and re-baselines the branch head through
`MigrationService` (older history preserved read-only under the old schema).

#### 5 · Tessera partitioning adapter (§14.4)

Fifth increment landed: the **Tessera partitioning adapter** (`tessera/` package, spec
§14.4). `TesseraPartitioningStrategy` implements the core `PartitioningStrategy` SPI and
bridges Tessera's EMF-metamodel fragmentation decision to the repository's
metamodel-agnostic split: it scans the metamodel's *containment* references, asks a
`FragmentationPolicy` (the one-method Tessera seam, mirroring Tessera's
`PartitioningStrategy.isFragmenting(EReference)`) which of them fragment, and delegates to
the core `ContainmentFragmentingStrategy` with the resulting feature-name sets. The
production binding is a Tessera `com.humanfactor.emf.partitioning.strategy.PartitioningStrategy`
(built from Ecore `EAnnotation`s and/or its programmatic designation API); the versioning
engine sees only the SPI it already knows. Verified against a real EMF runtime with a
dynamic Book/Chapter/Section metamodel: fragmenting on `chapters` splits at chapter
boundaries (sections stay inside their chapter), fragmenting on nothing yields one
whole-project partition, and fragmenting on every containment gives total partitioning.

#### 6 · Command-stack listener (§5.2/§5.4)

Sixth increment landed: the **EMF command-stack listener** (`CommandStackChangeRecorder`,
spec §5.2/§5.4). It wraps the `NotificationChangeRecorder` and registers as an EMF
`CommandStackListener`: the operations translated from the notifications a command fires
while it executes are buffered, and at each command boundary (`commandStackChanged`, raised
after execute/undo/redo) the buffer is flushed to the project space as one
`CompositeOperation` — so one `EditingDomain` command becomes one atomic operation for
conflict detection and merging, with no manual `beginComposite`/`endComposite`. A command
that produced a single operation is recorded as-is (no singleton composite). This required
only a small sink seam on `NotificationChangeRecorder` (translated ops route through a
`Consumer` so they can be buffered per command). Verified against a real EMF
`BasicCommandStack`: a multi-edit command groups into one composite of the right size, a
single-edit command is not wrapped, separate commands stay separate, and the grouped
composite replays to the mapped EMF state.

#### 7 · EMF Validation integrity binding (§8.5)

Seventh increment landed: the **EMF Validation integrity binding** (`EmfValidationConstraint`,
spec §8.5). It implements the `IntegrityConstraint` SPI by materializing the project state as
an EMF resource under the metamodel and validating each root with an EMF `Diagnostician` — the
standard EMF Validation entry point. The default `Diagnostician` runs the intrinsic constraints
(required features, multiplicity bounds, datatype value constraints) plus any `EValidator`
registered for the package; injecting a `Diagnostician` backed by a domain `EValidator` plugs
in generated/OCL constraints without touching the core. Each leaf `Diagnostic` at or above the
severity threshold becomes one `IntegrityViolation`, its offending elements resolved from the
diagnostic's data back to `ModelElementId`s. Verified against a real EMF runtime: an intrinsic
required-feature constraint flags an unset `title`, a custom `EValidator` domain rule is
surfaced as a violation, a clean model reports nothing, and it composes with
`ReferentialIntegrityConstraint` in one `IntegrityChecker`.

With the mapper, the notification recorder, the command-stack listener, the write-through
project, the Cambium adapter, the Tessera adapter, and the EMF Validation binding, the EMF
integration layer is functionally complete: EMF models can be checked in, edited as ordinary
`EObject`s through `EditingDomain` commands with correctly-scoped composites recorded and
applied directly, versioned, migrated across metamodel versions, partitioned for large-model
handling, validated with EMF Validation, and materialized back to EMF/XMI.

#### 8 · LDAP authentication binding (§10)

Eighth increment landed: the **LDAP production authentication binding** (`security/`
package, spec §10). `LdapAuthenticationStrategy` implements the `AuthenticationStrategy` SPI
and authenticates by binding to the directory as the user — the standard, safe LDAP flow. It
builds the user's DN from a pattern (`uid={0},ou=people,…` or an AD `{0}@corp` UPN) with the
username RFC 4514-escaped so it can't alter the DN, then binds through the one-method
`DirectoryBinder` seam. The production binding, `JndiDirectoryBinder`, is a simple bind over
JDK JNDI (`javax.naming`, no external dependency); tests substitute an in-memory directory.
Security-critical: an empty password is rejected before contacting the directory (an empty
password can be an anonymous bind that "succeeds"), and a directory outage surfaces as
`DirectoryException`, never as a silent login. Verified: valid credentials bind and return
the principal, wrong/unknown credentials are rejected, the empty-password guard never reaches
the directory, an injection-style username is escaped into the DN, the strategy plugs into
`SessionManager`, and an outage is not mistaken for a rejection.

This completes the SPI production bindings: every pluggable seam in the table below now has
both its default and a real production binding wired and tested.

## What the tests verify

Phase 0:
- `ModelElementId`: uniqueness, deterministic derivation (spec §13.5 / Appendix B).
- Each operation's `apply` effect and application robustness (no-op when the target
  is absent, spec §8).
- Algebra axioms: reverse determinism `(o⁻¹)⁻¹ = o` and cancellation
  `(m + o) + o⁻¹ = m` across all operation types, including composites.

Phase 1:
- Recording captures correct `oldValue`/`newValue`; create/delete; references; move.
- Recorded pending operations replay onto a fresh base to reproduce the exact local
  state (recording ⇔ algebra consistency).
- Command boundaries group edits into one (possibly nested) `CompositeOperation`.
- `ProjectSpace`: pending accumulation/clear, base version, canonization (§5.3 — flatten
  composites, annihilate inverse-adjacent pairs, merge sequential attribute sets; applied
  on commit so an edit-then-undo stores nothing), and a durable per-commit idempotency
  token (§14.3) reused across retries — even after a restart — so a lost-ack commit is
  deduplicated, not double-applied.
- Durability (§14.2): pending list + base version survive a simulated restart, local
  state is reconstructed as base + pending, and a torn trailing log record is
  discarded.

Phase 2:
- `share` creates a snapshotted root (v0); commits are materializable via nearest
  snapshot + replay; `getChanges` returns the operation-level diff between versions.
- Snapshot spacing: root and every N-th version are snapshotted; resolving a
  post-snapshot version replays from the nearest snapshot.
- Branching forks history, snapshots the branch point, leaves the parent branch head
  untouched, and inherits ancestry; `RepositoryService` exposes share/checkout/
  history/branches/getChanges.

Phase 3:
- Optimistic `commit` appends only if the base is still the branch head, else rejects
  (§7.1); a stale second committer is rejected and must update.
- `update` fast path applies incoming changes when there are no local pending ops;
  with pending ops the conservative default reports a conflict (merge → Phase 5).
- `sync` acquires a leased project lock, updates, and commits; a plain commit is
  rejected while another client holds the lock (§7.3).
- Leased locks: a live lease blocks other owners; an expired lease is reclaimable
  (stale-lock break, §14.8). Offline reconcile = update-then-commit on reconnect.

The conservative `AlwaysConflictDetection` is the Phase 3 default (spec §8.3
AlwaysTrue); Phase 4's fine-grained strategy plugs into the same `ConflictDetection`
seam.

Phase 4:
- `ConflictDetectionStrategy` SPI returning `Severity` for `conflicts` and a boolean
  for `requires`; `ConflictDetectionConfig` swaps the strategy at runtime (§8.3).
- `FineGrainedConflictStrategy` (§8.4/§8.5): same-feature single-valued edits to a
  different value = hard; delete vs any op referring to the element = hard;
  multi-reference add/remove/move severity per the §8.5 index tables (hard/soft/none);
  composites conflict if any contained op does; `requires` covers create-requirement
  and remove-requires-prior-add.
- `ConflictDetector` detects conflicts across incoming/local sets and computes the
  transitive `requires` closure (identity-based) used by merging (Phase 5).
- Wired into sync: with `FineGrainedConflictDetection`, disjoint concurrent edits now
  merge on `update` (only hard conflicts block); overlapping edits still conflict.

Phase 5:
- `Merger` two-phase merge (§9): builds `Decision`s from hard-conflict connected
  components (soft auto-merged), resolves each via a `HeadlessMergePolicy`, then
  rerecords — rewind local pending, apply incoming, re-apply kept local — so the
  kept operations become the new pending list.
- Rejecting an operation cascades to any local operation that requires it (§8.4);
  an aborted merge leaves the workspace untouched.
- `HeadlessMergePolicy` (§3.2): default `AbortOnHardConflictPolicy`, plus
  `PreferLocalPolicy`/`PreferIncomingPolicy`. The interactive RCP **Merge Wizard**
  (in the Tycho `repository-rcp` workbench) is a frontend implementing the same seam —
  a per-conflict choose-side UI opened on a `CONFLICT` update.
- `SynchronizationController.update(policy)` turns a hard conflict into a resolved
  merge (`MERGED`) or reports `CONFLICT` on abort.

Phase 6:
- Pluggable `AuthenticationStrategy` (in-memory default; LDAP is the production
  binding) and a `SessionManager` issuing bounded, refreshable, expirable sessions
  (§10, §14.7).
- Pluggable `AuthorizationStrategy` with the default per-project ACL
  (`AclAuthorizationStrategy`): cumulative READER/WRITER/ADMIN roles mapped to
  READ/WRITE/ADMINISTER actions; sharing a project grants the owner ADMIN.
- `SecuredRepositoryService` resolves the session and authorizes the action on every
  call; unauthorized read/write and invalid/expired sessions are rejected; ADMIN can
  grant roles (permission administration, §13.2).

Phase 7:
- `HistoryBrowser` view-model (§6.3): per-version `VersionInfo` (author/time/message +
  `ChangeSummary`) change logs and operation-level `Diff`s between versions
  (`OperationStats` counts creates/deletes/attribute/reference/composite). The RCP
  history-browser UI renders this model.
- Server-side model-integrity soft conflicts (§8.5): `IntegrityConstraint` SPI with a
  built-in `ReferentialIntegrityConstraint` (no dangling links), `IntegrityChecker`,
  and `SoftConflictService` that resolves a version and reports violations (per-version
  or whole-branch batch). EMF Validation is the production constraint binding.
- Repository mining (§11): `RepositoryMiner` aggregates version/author/change-size
  metrics and replays a conflict-detection strategy across adjacent commits — the
  paper's strategy-comparison methodology.

Phase 8:
- `AdminService` (§13.1): authenticated, authorized, **audited** admin surface —
  server-operator role for cross-project ops (metrics), project-ADMIN for
  project-scoped ops (maintenance mode, retention dry-run). CLI/console are frontends.
- Policies (§13.2): `RetentionPolicy` (`KeepAll` default, `MaxHistoryLength`) selects
  prune candidates; `QuotaPolicy` (`Unlimited` default, `MaxVersions`) enforced at
  commit; `MaintenanceMode` quiesces a project; `AuditLog`/`ServerMetrics`.
- Metamodel migration (§13.4): `MigrationStrategy` SPI (Cambium `UpgradingResourceSet`
  is the production binding) with an `AttributeRenameMigration` example; `MigrationService`
  runs under maintenance mode and **re-baselines** the head (fresh migrated snapshot,
  older history retained read-only and still resolvable under the old schema).

Phase 9:
- `Cli` — a headless command frontend over the Client Core SDK (§3.2, Tier A):
  login/share/checkout/create/set/commit/update/sync/branch/history, driving the
  `SecuredRepositoryService` with the session and a `HeadlessMergePolicy`
  (`update --prefer-local|--prefer-incoming`). `execute(line)` returns output (fully
  testable); a runnable REPL `main` wires an in-memory server.
- `RepositoryGateway` — a framework-agnostic REST/JSON seam (§3.2, Tiers B/C): login +
  read routes (history/head/branches) over the secured service, with 401/403/404 error
  mapping. The read-only web console consumes these; a concrete HTTP server adapts
  `GatewayRequest`/`GatewayResponse`. Browser *editing* (Tier B) was a v1 non-goal here;
  it has since been delivered as a separate track — the offline-first browser tier (ADR 0015,
  see [Browser tier](#browser-tier-adr-0015)) — so this REST console stays read-only.

Phase 10:
- **Trust boundary (§14.1)**: `CommitValidator` runs on every optimistic commit —
  bounded size, create-before-use, delete-of-known — rejecting bad change packages
  before any state change (metamodel-type validity is the EMF-bound production check).
- **Idempotent commit (§14.3)**: a `CommitToken` de-duplicates retried commits
  (exactly-once); `FormatVersion` + `ProtocolNegotiator` negotiate a compatible
  protocol range at session start.
- **BLOBs (§14.6)**: content-addressed `BlobStore` with dedup and GC; the
  `FilesystemBlobStore` backend streams each blob to a hash-named file on disk (durable,
  deduplicated, never buffered whole), the production stand-in for the in-memory default.
- **Eventing (§14.5)**: `NotificationTransport` — the server publishes a best-effort
  `VersionEvent` on commit; pull remains authoritative.
- **Partitioning (§14.4)**: `PartitioningStrategy` (Tessera seam) — `NoPartitioning`
  default and a worked `ContainmentFragmenting` splitting at fragmenting features.
- **Rate limiting (§14.7)**: fixed-window `RateLimiter`.
- (Durable pending log §14.2, session expiry §14.7, leased locks + atomic per-branch
  append §14.8 were delivered in Phases 1/3/6.)

### Recording backend note

`ApiChangeRecorder` is the metamodel-agnostic default: edits go through an explicit
API that mutates and records in one step. Three EMF recorders implement the same
`ChangeRecorder` SPI over a shared `NotificationTranslator`, differing only in where the
composite/durability boundary falls: `NotificationChangeRecorder` (one operation per EMF
notification), `CommandStackChangeRecorder` (one composite per command), and
`TransactionalChangeRecorder` (the **net change** of a committed EMF transaction as one
composite — one durable write per transaction, the high-volume/high-arrival-rate boundary;
a created element is captured with its final state and redundant intra-transaction edits to
it are dropped). The transaction binding is a four-line post-commit `ResourceSetListener`
the consumer registers; `org.eclipse.emf.transaction` stays a provided/opt-in dependency
like the rest of the EMF layer.

Phase 11:
- **JDBC persistence provider** (§12 extension point): `JdbcPersistenceProvider` stores
  versions as serialized blobs and branch heads in tables, using only `java.sql` (no
  vendor lock-in; tested against in-memory H2). Proves persistence is a genuine seam —
  the same `VersioningEngine` runs unchanged over it or the in-memory provider. Branch
  heads now persist through `PersistenceProvider.setBranchHead` rather than by mutating
  a returned object.
- **End-to-end integration test**: multiple frontends (two CLI clients, gateway, admin,
  migration) over one shared backend — collaboration + conflict resolution, permission
  enforcement across CLI and gateway, gateway reads what the CLI wrote, operator
  metrics + maintenance + rename migration, trust-boundary rejection, and eventing.
- **Real LDAP + H2 integration test** (`LdapH2IntegrationTest`): the production
  authentication and persistence bindings exercised for real — `LdapAuthenticationStrategy`
  binds over the wire (JDK JNDI) against an embedded UnboundID `InMemoryDirectoryServer`,
  while the repository persists to an embedded H2 database via `JdbcPersistenceProvider`.
  An LDAP-authenticated session shares and commits, the state is read back from a freshly
  reopened engine over the same H2 DB (proving durability), a wrong password is rejected by
  the real directory, the empty-password guard never reaches the server, and ACL
  authorization is enforced over the LDAP-authenticated stack (authenticated ≠ authorized).
  Unlike the unit tests, this fakes nothing: real JNDI binds, real SQL round trips.

## Extension points (custom-strategy SPIs)

Everything pluggable, with its default and production binding, in one place:

| Concern (spec) | SPI | Default | Production binding |
|----------------|-----|---------|--------------------|
| Change recording (§5.4) | `ChangeRecorder` | `ApiChangeRecorder` | EMF `NotificationChangeRecorder` / `CommandStackChangeRecorder` (auto-composite) / `TransactionalChangeRecorder` |
| Conflict detection (§8.3) | `ConflictDetectionStrategy` | `FineGrainedConflictStrategy` | custom strategy |
| Update-time conflict check (§7.2) | `ConflictDetection` | `FineGrainedConflictDetection` | — |
| Headless merge (§3.2) | `HeadlessMergePolicy` | `AbortOnHardConflictPolicy` | RCP interactive merge UI |
| Authentication (§10) | `AuthenticationStrategy` | `InMemoryAuthenticationStrategy` | `LdapAuthenticationStrategy` over `DirectoryBinder` |
| LDAP bind seam (§10) | `DirectoryBinder` | in-memory fake directory (test) | `JndiDirectoryBinder` (JDK JNDI simple bind) |
| Session store (§14.7, horizontal scale) | `SessionStore` | `InMemorySessionStore` (single node) | `JdbcSessionStore` (shared across the fleet) |
| Sync lock store (§7.3, horizontal scale) | `LockStore` | `InMemoryLockStore` (single node) | `JdbcLockStore` (row-locked, shared) |
| Commit critical section (§7.1, horizontal scale) | `CommitCoordinator` | `LocalCommitCoordinator` (per-JVM monitor) | `JdbcCommitCoordinator` (row-locked, fleet-wide) |
| Idempotent-commit dedup (§14.3, horizontal scale) | `CommitTokenStore` | `InMemoryCommitTokenStore` (single node) | `JdbcCommitTokenStore` (shared, exactly-once fleet-wide) |
| Authorization (§10) | `AuthorizationStrategy` | `AclAuthorizationStrategy` | custom ACL/RBAC |
| Persistence (§12) | `PersistenceProvider` | `InMemoryPersistenceProvider` | `JdbcPersistenceProvider` / remote Tessera store |
| Version storage codec (§12, §14.5) | `VersionCodec` | `JavaSerializationVersionCodec` (plaintext) | `EncryptingVersionCodec` (per-tenant seal at rest) |
| Encryption at rest (§14.5) | `PayloadCipher` / `TenantKeyring` | `AesGcmPayloadCipher` + `InMemoryTenantKeyring` | KMS/HSM-backed keyring behind the same seam |
| Key rotation (§14.5) | `TenantKeyring` (generations) + `reencode` | `InMemoryTenantKeyring.rotate` / `retireOldKeys`, `VersionedPayloadCipher` | KMS rotation + background re-encryption job |
| Key escrow & recovery (§14.5) | `EscrowVault` + `EscrowDepositor` / `EscrowRecoveryAgent` | `InMemoryEscrowVault` + RSA-OAEP wrap, keyring `withEscrow` / `restoreGeneration` | KMS/HSM escrow with a custodian-held recovery key |
| Hardware security module (§14.5) | `HsmDevice` + `HsmTenantKeyring` | `SoftHsmDevice` (in-process, keys by handle) | PKCS#11 token / cloud HSM behind the same seam |
| Key-usage audit (§14.5, §13.5) | `KeyUsageLog` + `AuditingTenantKeyring` | `InMemoryKeyUsageLog` (queryable) | forward to `ShippingAuditLog` → NDJSON SIEM sink |
| Key-compromise revocation (§14.5) | `TenantKeyring.revoke` (fail-closed) | `InMemoryTenantKeyring.revoke`, `KeyRevokedException` | KMS key-state `DISABLED`/`revoked` + re-encryption |
| Crypto agility (§14.5) | `CipherSuite` (per-generation algorithm) | `AesGcmCipherSuite` / `ChaCha20CipherSuite`, `rotate(tenant, suite)` | additional/post-quantum suites behind the same seam |
| Post-quantum suite (§14.5) | `CipherSuite` (hybrid AEAD) | `PostQuantumCipherSuite` + `HybridPayloadCipher` (AES-GCM ∘ ChaCha20, HKDF legs) | lattice KEM/AEAD (ML-KEM) leg behind the same seam |
| Post-quantum KEM (§14.5) | `KeyEncapsulation` + `PostQuantumKeyEncapsulation` | `DhKemKeyEncapsulation` X25519 + X448 hybrid, KEM/DEM envelope | ML-KEM leg behind the `KeyEncapsulation` seam |
| Post-quantum signature (§14.5) | `SignatureScheme` + `PostQuantumSignatureScheme` | `EdDsaSignatureScheme` Ed25519 + Ed448 dual-signature | ML-DSA leg behind the `SignatureScheme` seam |
| Signed-commit verification (§14.5) | `CommitSigner` / `CommitVerifier` + `SigningTrustStore` | context-bound `SignedCommit`, `CommitTrust` outcome | PKI/key-directory trust store, gate on the commit path |
| Signed-history audit (§14.5) | `HistoryAuditor` over `SignedCommitLog` | `AuditReport` / `CommitAudit` (signature + chain) | attest history in-server or offline against the trust store |
| Chain-of-custody export (§14.5) | `ChainOfCustody` → `CustodyBundle` | custodian-sealed bundle (commits + anchors), export/import/verify | portable evidence bundle for third-party offline verification |
| Chain-of-custody transfer (§14.5) | `CustodyTransferChain` → `CustodyChain` | linked, signed `CustodyTransfer`s (fingerprint + prior-link) | traceable multi-custodian hand-off trail |
| Chain-of-custody revocation (§14.5) | `CustodyRevocationList` (fail-closed) | revoke custodian / hand-off, `trustedPath()` prefix | CRL/OCSP-style custodian revocation at verify time |
| Model-integrity (§8.5) | `IntegrityConstraint` | `ReferentialIntegrityConstraint` | `EmfValidationConstraint` (EMF `Diagnostician`/`EValidator`) |
| Audit-log shipping (§13.5) | `AuditSink` (via `ShippingAuditLog`) | local-only (`InMemoryAuditLog`) | `JsonLinesAuditSink` (NDJSON to a collector) / SIEM |
| History retention (§13.2) | `RetentionPolicy` | `KeepAllRetentionPolicy` | `MaxHistoryLengthRetentionPolicy` / custom |
| Quotas (§13.2) | `QuotaPolicy` | `UnlimitedQuotaPolicy` | `MaxVersionsQuotaPolicy` / custom |
| Metamodel migration (§13.4) | `MigrationStrategy` | `AttributeRenameMigration` (example) | `CambiumMigrationStrategy` over `ModelUpgrader` |
| Cambium upgrade seam (§13.4) | `ModelUpgrader` | reference EMF-level rename (test) | Cambium `UpgradingResourceSet` / `EModelEvolutionModelUpgrader` |
| Large-model partitioning (§14.4) | `PartitioningStrategy` | `NoPartitioningStrategy` / `ContainmentFragmentingStrategy` | `TesseraPartitioningStrategy` over `FragmentationPolicy` |
| Tessera fragmentation seam (§14.4) | `FragmentationPolicy` | policy lambda over containment refs | Tessera `PartitioningStrategy.isFragmenting` |
| Update notifications (§14.5) | `NotificationTransport` | `InMemoryNotificationTransport` | WebSocket/SSE gateway |
| Large-value storage (§14.6) | `BlobStore` | `InMemoryBlobStore` | `FilesystemBlobStore` (streaming, disk-backed, content-addressed) → object store |
| Commit validation (§14.1) | `CommitValidator` | bounded + create-before-use | + EMF metamodel-type check |
| Client↔server transport (§3.2, §14.7) | `RepositoryEndpoint` binding + `WireCodec` | JSON over HTTPS (JDK-only) | JSON/HTTPS default **and** a Hessian binary binding (`HessianRepositoryServer`/`RemoteRepositoryService`, `provided` dep) behind the same seam; gRPC/etc. slot in likewise |
| Identity quota (§13.2, §14.7) | `IdentityQuota` (a `CommitQuota`) | `UnlimitedIdentityQuota` (off) / `InMemoryIdentityQuota` | `JdbcIdentityQuota` (shared, fleet-wide per-identity budget) |
| Tenant quota (§13.2, §14.7) | `CommitQuota` + `TenantResolver` | `UnlimitedCommitQuota` (off) / `InMemoryTenantQuota`; `SingleTenantResolver` / `MapTenantResolver` | `JdbcTenantQuota` (shared, fleet-wide per-tenant budget, own table) |
| Project quota (§13.2, §14.7) | `CommitQuota` | `UnlimitedCommitQuota` (off) / `InMemoryProjectQuota` | `JdbcProjectQuota` (shared, fleet-wide per-project budget, own table) |
| Branch quota (§13.2, §14.7) | `CommitQuota` (keyed by project+branch) | `UnlimitedCommitQuota` (off) / `InMemoryBranchQuota` | `JdbcBranchQuota` (shared, fleet-wide per-branch budget, own table) |
| Role quota (§10, §13.2, §14.7) | `CommitQuota` + `RoleResolver` | `UnlimitedCommitQuota` (off) / `InMemoryRoleQuota`; `AclRoleResolver` | `JdbcRoleQuota` (shared, fleet-wide per-role budget, own table) |
| Time-window quota (§13.2, §14.7) | `CommitQuota` (windowed) | `UnlimitedCommitQuota` (off) / `WindowedCommitQuota` (resets per window) | `JdbcWindowedQuota` (shared, fleet-wide windowed throughput ceiling, own table) |
| Operation-type quota (§4.2, §13.2, §14.7) | `CommitQuota` + `OperationClassifier` | `UnlimitedCommitQuota` (off) / `InMemoryOperationTypeQuota`; `byLeafType()` | `JdbcOperationTypeQuota` (shared, fleet-wide per-type budget, own table) |
| Metamodel-type quota (§4.1, §13.2, §14.7) | `CommitQuota` (keyed by element EClass) | `UnlimitedCommitQuota` (off) / `InMemoryMetamodelTypeQuota` | `JdbcMetamodelTypeQuota` (shared, fleet-wide per-metamodel-type budget, own table) |

## Summary

All 11 phases of the spec's implementation plan (§17) are implemented and tested (**the suite is green** —
see the note on counts at the top), across the 41 top-level packages of `com.humanfactor.emf.repository`: the
operation algebra, client change
tracking, server versioning/persistence, synchronization, conflict detection, merging,
security (incl. the LDAP production authentication binding and a shared `SessionStore` for
horizontal scale), history/mining, administration, migration, CLI/gateway frontends, a
JSON/HTTPS client↔server transport, the §14 robustness/scale/compatibility features (incl. a
shared `LockStore` for distributed sync locking, a `CommitCoordinator` that serializes
commit-under-lock across a node fleet, and a shared `CommitTokenStore` for fleet-wide
exactly-once commit, and a Prometheus `/metrics` scrape endpoint and
audit-log shipping for observability export), and the EMF integration layer (mapper, notification
recorder, command-stack listener, write-through project, Cambium migration adapter, Tessera
partitioning adapter, EMF Validation integrity binding).

## Networking transports and deployments

### JSON/HTTPS transport (§3.2, §14.7)

The **JSON/HTTPS transport** (`transport/` package, spec §3.2/§14.7) is the first networking
increment beyond the in-process service: `RepositoryHttpServer` binds the
`SecuredRepositoryService` to a socket over TLS (JDK `jdk.httpserver`), and
`RepositoryHttpClient` is a remote stub that speaks the same protocol from
`java.net.http`, returning domain objects and re-throwing the server's exception types
(stale-base → `CommitRejectedException`, etc.) so client logic is transport-agnostic. A
dependency-free `WireCodec`/`Json` carries the whole operation taxonomy — including typed
attribute values and nested composites — with no reflective deserialization, the safe-by-
construction property that motivates JSON as the interoperable default. It is deliberately a
pluggable **seam** (encode/decode isolated in `WireCodec`), and a binary binding now sits behind
it (see the Hessian binding below). Verified against a real embedded TLS server (self-signed cert):
share/commit/checkout/history over HTTPS, the full taxonomy round-tripping over the wire,
server errors mapping back to the original exception types, and an untrusting client being
refused at the TLS handshake. **Idempotent commit is wired end to end** (spec §14.3): a client
may send an `X-Idempotency-Key` header, which the server turns into a `CommitToken` and passes
through `SecuredRepositoryService`, so a retried commit after a lost response returns the
already-committed version instead of appending a duplicate (verified both at the secured layer
and over the wire).

### Hessian binary binding

**The Hessian binary binding realizes the seam** (spec §3.2, §14.7): `HessianRepositoryServer` and
`RemoteRepositoryService` (which `implements RepositoryEndpoint`) speak the same `WireCodec` neutral
representation the JSON transport uses, but carried as a Hessian-2 binary body instead of JSON text —
so the sync controller drives Hessian exactly as it drives JSON or the in-process service, and the
server's exception types are reconstructed client-side. Because the wire is neutral (maps/lists/
strings/numbers), no domain object is ever reflectively deserialized. The **type-allowlist guard**
(`HessianTypeAllowlist`) puts Hessian's `ClassFactory` in whitelist mode, so the decoder refuses to
construct any application class from an untrusted stream — a deserialization-gadget payload degrades
to a plain `HashMap` rather than being instantiated. Hessian is a `provided` dependency (opt-in, like
EMF), keeping the JDK-only core free of it. Verified over real sockets: commit / headOf / getChanges
and lock acquire+release round-trip, the full operation taxonomy (typed values and nested composites)
survives the Hessian wire, a stale commit maps back to `CommitRejectedException`, and the guard
refuses to instantiate an unlisted class while the neutral wire round-trips intact.

### Hessian RPC variant (prototype)

*A prototype RPC variant also exists* (`HessianRpcServer`/`HessianRpcClient`), built on
`HessianSkeleton` + `HessianProxyFactory` behind the same `RepositoryEndpoint` seam — deliberately
on the skeleton, not `HessianServlet`, so it is servlet-namespace-agnostic and drops onto Jetty 12
`jakarta` (via the Eclipse Transformer or a jakarta-fied Hessian) unchanged. It marshals the *raw*
domain graph rather than neutral maps, which requires `HessianDomainSerializerFactory` — custom
serializers for Java records (written inline as value types so Hessian reference tables stay
aligned), `java.time.Instant`, and JDK immutable collections (forced element-wise). Its guard is a
domain-package allowlist (`allow("com.humanfactor.emf.repository.*")` + `java.time`). Verified over
real sockets: the full taxonomy round-trips as raw domain objects (records, nested composites, typed
values, shared references), a stale commit re-throws as `CommitRejectedException` through the Hessian
fault, and the guard refuses to construct a class outside the allowed packages. The trade-offs vs
the neutral-map binding — it forgoes streaming (RPC buffers the whole graph) and costs the custom
serializer factory — are why the neutral-map binding remains the production default.

### Hybrid RPC + streaming

*A hybrid resolves the RPC-vs-streaming trade-off* (`HybridRepositoryServer`/`HybridRepositoryClient`):
one server on one port with an RPC context (`/rpc`, `HessianSkeleton`) for the small chatty calls
(`headOf`/`acquireLock`/`releaseLock` and sub-threshold `commit`s) and length-framed streaming
contexts (`/commit-stream`, `/changes-stream`, via `HessianFrames`) for the bulk transfers. The
client routes each `RepositoryEndpoint` call by size, so a large change package is written one bounded
frame at a time (never one buffered graph) and an arbitrarily large change set streams back the same
way, while the chatty calls stay cheap over binary RPC. Verified over real sockets: a 1-operation
commit goes via RPC and a 3-operation commit streams (the client reports which transport it used), the
full taxonomy round-trips through the framed commit + change streams, lock round-trips via RPC, and a
stale streamed commit is rejected through the frame protocol. *Both wires ride one TLS `SSLContext`*:
the server binds over `HttpsServer`, and the client drives one `SSLContext`-backed `java.net.http.HttpClient`
— natively for the streaming paths, and through `JavaNetHessianConnectionFactory` (a `HessianConnectionFactory`
that reroutes `HessianProxyFactory` off its default `URLConnection` stack) for the RPC path — so RPC and
framed streaming share the same handshake. Verified over a real self-signed HTTPS socket: `headOf` and a
small `commit` go through RPC over TLS, a large `commit` streams over TLS, `getChanges` streams back over
TLS, and a client without the cert in its trust store is refused at the handshake.

### Jetty 12 (Jakarta) deployment

*The RPC endpoint also stands up on a real Jetty 12 (`jakarta.servlet`) container*
(`JettyHessianServer` + `VellumHessianServlet`): because `HessianSkeleton` is servlet-namespace-agnostic
(`invoke(InputStream, OutputStream, SerializerFactory)`), the Jakarta deployment needs *no* jar rewriting
— `VellumHessianServlet` is a ~15-line `jakarta.servlet.http.HttpServlet` that wraps the skeleton, mounted
on an embedded Jetty 12 EE10 server (an ephemeral port, plaintext or over a Jetty `SslConnectionFactory`
from the same `SSLContext`). Both `jakarta.servlet-api` and `jetty-ee10-servlet` are `provided`, so the
JDK-only core never sees a servlet API or a container — a deployer opts in exactly as with EMF and Hessian.
Verified over real Jetty sockets: the full raw-domain taxonomy round-trips through the servlet, locks
round-trip, and both the JDK `HessianRpcClient` and the TLS `java.net.http` client stack reach it. The
Eclipse Transformer is *not* needed for that skeleton-wrapping deployment — it is exercised in a
separate, CI-verified proof (`HessianJakartaTransformTest`, driving the transformer embedded, no
`System.exit`) showing that Caucho's own `com.caucho.hessian.server.HessianServlet` ports
`javax.servlet`→`jakarta.servlet` cleanly (its superclass flips, and the output loads as a genuine
Jakarta servlet) — the trivial string-replacement port, for anyone who would rather subclass Caucho's
servlet than wrap the skeleton.

### Transformed Caucho-servlet deployment

*And that transformed servlet is wired onto Jetty as an alternative deployment* (`TransformedHessianServer`):
it mounts Caucho's own `HessianServlet`, ported by the transformer, from a supplied jakarta jar. The subtlety
is classloading. The transformer rewrites exactly five servlet-touching classes (`HessianServlet`,
`BurlapServlet`, and `com.caucho.services.server` `Service`/`GenericService`/`ServiceContext`) and leaves the
rest of Hessian byte-for-byte identical, so a small child-first classloader takes **only those five** from the
ported jar and delegates everything else — the whole `com.caucho.hessian.io` `SerializerFactory`/`Serializer`
registry, `HessianSkeleton`, `jakarta.servlet.*`, the domain types — to the application loader. That surgical
split is load-bearing: Caucho's `ContextSerializerFactory` is classloader-keyed and validates the serializer
registry against *its own* `Serializer` interface off `getSystemClassLoader()`, so a second copy of the `io`
package would fail with "StringValueSerializer does not implement Serializer". Keeping a single `io` copy (the
application's) sidesteps it — the transformed servlet is handed the ordinary `HessianDomainSerializerFactory`
through `setSerializerFactory`, the live endpoint through `setHome`/`setHomeAPI`, and Jetty's own `init()`
builds the skeleton. Verified over real Jetty sockets, plaintext and TLS: Caucho's transformed servlet serves
the full raw-domain taxonomy, identical to the skeleton-wrapping deployment — the difference is purely which
servlet class dispatches.

### Deployment benchmark

*Benchmarked under load, the two deployments are equivalent* (`DeploymentBenchmarkTest`, opt-in via
`-Dvellum.bench=true` so it stays out of the normal suite). Sixteen concurrent client threads drive both
Jetty servers at once — warming both, then taking the median of five interleaved rounds — over a small call
(`headOf`) and a **bulk** call (`getChanges` over a 1,500-operation committed change set, the payload where
change-set serialization dominates). On a 4-core box the medians land within measurement noise of each other
(~17–18k `headOf` ops/s at ~0.6 ms p50; ~2.4k `getChanges` ops/s at ~5–6 ms p50), and the throughput ratio
swings either side of 1.0 across the two workloads — so Caucho's servlet layer and the surgical child-first
classloader add no measurable runtime cost over the direct skeleton wrapper. The methodology matters: the
first naïve pass (measure one server, stop it, then the other) made the second deployment look ~3× faster
purely because it inherited a warmed JVM — running both concurrently and reporting the median round removes
that bias. A deliberately loose 0.4×–2.5× guard fails the benchmark only on an order-of-magnitude regression
(per-request class reloading, a serializer factory rebuilt per call), never on ordinary variance.

The large `getChanges` payload also confirms the decode fix *end to end*, not just in the isolated harness:
with the untyped-collection serializer reverted to Hessian's default, the same 1,500-op `getChanges` runs at
~840 (skeleton) / ~750 (transformed) ops/s at ~18–20 ms p50; with the fix it is ~2,370 / ~2,470 ops/s at
~5–6 ms p50 — a **~2.8–3.3× throughput gain** (and ~3–3.7× lower p50) over the full Jetty/HTTP path. The
pure-decode 5.5× is diluted by the network, encode, and server work, but the bulk-transfer win is decisive
and both deployments benefit equally.

## Performance and benchmarks

### getChanges serialization profiling

*Profiling the `getChanges` serialization* (`GetChangesSerializationProfile`, a standalone JFR harness)
isolates the change-set marshalling the RPC path does — `Hessian2Output.writeObject(List<Operation>)` on the
server, `Hessian2Input.readObject()` on the client — and times each direction over a 2,000-operation change
set. **Decode ran ~3.7× slower than encode** (≈2.3 µs/op vs ≈0.6 µs/op; 11.5 vs 44.5 MB/s). JFR pins why:
the timer-based execution sampler is throttled in the sandbox (a handful of samples), but *allocation*
sampling gives ~10k samples, and **≈55% of all decode allocation was `Throwable.fillInStackTrace`** — Hessian
threw and caught an exception per collection on the read hot path. The site is
`CollectionDeserializer.createList()`, which calls `Class.newInstance()` on the collection's declared type; for
the domain's JDK immutable collections (`List.of(...)`, no no-arg constructor) that throws — `NoSuchMethodException`
or `InstantiationException` — and fills in a stack trace before falling back to `ArrayList`. The encode path
allocated *zero* stack traces, so this was entirely a read-side cost.

The fix took one wrong turn worth recording. The obvious lever, `CollectionSerializer.setSendJavaType(false)`,
does **not** work: `CollectionSerializer.writeObject` hard-codes emitting the runtime class name for *any*
`java.util` collection other than a plain `ArrayList`, regardless of that flag — so the concrete immutable type
still reached the reader and the probe still fired (verified: bytes unchanged, exceptions unchanged). The
effective fix is a small custom serializer (`HessianDomainSerializerFactory.COLLECTION_SERIALIZER`) that writes
the list **untyped** (`writeListBegin(size, null)`); the reader then builds an `ArrayList` directly, no
`newInstance` probe, no exception. (List equality is content-based, so the receive-side type is irrelevant; the
whole suite still round-trips, shared references included.) Re-profiled result: `fillInStackTrace` drops to
**zero**, and **decode goes from ≈2,317 to ≈419 ns/op — a ~5.5× speedup** (11.5 → 61.9 MB/s), so decode is now
*faster* than encode. End to end this lands as a ~2.8–3.3× `getChanges` throughput gain on a 1,500-op change
set (see the deployment benchmark above) — the pure-decode win diluted by network, encode, and server work.
Reproduce with:
`java -XX:StartFlightRecording=filename=dec.jfr,settings=profile -Dmode=decode -cp <cp>
com.humanfactor.emf.repository.transport.GetChangesSerializationProfile`, then `jfr view allocation-by-class dec.jfr`.

The same untyped treatment is applied to **maps** (`MAP_SERIALIZER`) — not a current hot spot (the domain's
maps are mutable `LinkedHashMap`, which instantiate cleanly), but symmetric and defensive: a `Map.of` field
would otherwise hit the identical `createMap()` `newInstance` probe. `MapSerializer` hard-codes the runtime
type the same way `CollectionSerializer` does, so the fix is likewise a small serializer that writes the map
untyped. Maps differ from lists in one respect: an untyped map defaults to an unordered `HashMap` on read
(lists keep order for free), so the paired deserializer rebuilds a `LinkedHashMap` — via Hessian's own
`MapDeserializer(LinkedHashMap.class)`, which also handles the object-instance form the type-allowlist uses
when it denies a hostile class and degrades it to a map. Verified: `Map.of` round-trips without throwing,
domain field-map insertion order survives (`LinkedHashMap`), the allowlist guard still refuses to construct
denied types, and decode stays at ≈0.4 µs/op (maps were never the bottleneck).

### Offline-workflow benchmark

*The offline client workflow is benchmarked against a real EMF model* (`OfflineWorkflowBenchmarkTest`, opt-in
via `-Dvellum.bench=true`). It loads an **Extended Library** metamodel from `src/test/resources/models/library.ecore`
and a "Project Gutenberg" instance (`GutenbergModel`, a deterministic, size-scalable generator that stands in
for the real gutenberg `.xmi` in the sibling Cambium project) through the mapper's new file-based entry points
— `EmfModelMapper.loadMetamodel(rs, ecoreUri)` (registers the `.ecore` factory + every `EPackage`) and
`loadXmi(rs, uri, Path)` (streams a large instance instead of buffering it as a `String`). Two workloads probe
the flow that previously had *no* performance coverage: a **durable-pending-log** micro (record + `recover`)
and the full **offline-commit cycle** (check out → record N edits durably → reopen via `ProjectSpace.recover`
→ `SynchronizationController.commit`), phase-timed. The benchmark found a clear bottleneck: the original
per-record `fsync` in `DurablePendingLog` cost **~280× an in-memory record** (~1,000 vs ~285,000 ops/s on a
1,000-book model) and **dominated the offline cycle — ~195 ms of ~207 ms (94%)** for a 200-edit burst, with
checkout (~2 ms), reopen (~5 ms), and commit-encode+server (~4 ms) negligible beside it. Offline edit
throughput was disk-`fsync`-bound at ~1k ops/s.

### Group-commit durability

*Group-commit fixes it.* `DurablePendingLog` gained a fsync policy (`ProjectSpace.DurabilityMode` —
`SYNC_EACH`, the unchanged default, or `GROUP_COMMIT`): under group-commit `append` only <em>writes</em> the
record — so it is durable across a process restart (the §14.2 property: the bytes are in the file), which
`DurabilityTest` verifies even without an explicit flush — and the `fsync` is batched into an explicit
`ProjectSpace.flush()` save point, amortizing one fsync over the whole burst. A power loss can only drop
records written since the last flush; a torn tail is still discarded on recovery, unchanged. Re-measured:
group-commit records at **~62,000 ops/s — ~61× the sync-each ~1,000** (now serialization-bound, not
fsync-bound), the offline cycle's record phase drops from **~195 ms to ~6 ms (~32×)**, and the **full cycle
from ~207 ms to ~18 ms (~11×, 4.8 → 54 cycles/s)** — the phases are now balanced (checkout ~2.5, record ~6,
reopen ~5, commit ~4.5 ms) with no single dominator.

### Compact pending-log codec

*A compact per-record codec then removes the remaining serialization cost.* Each record was ~480 bytes of
Java `ObjectOutputStream` (fresh class descriptors every record), which bounded both the write (record) and
read (reopen/recover) phases. `DurablePendingLog` now serializes each op with `WireCodec.encodeOpBinary` —
tagged binary built on the *same* op↔neutral mapping as the JSON transport (`encodeOp`/`decodeOp`, so there is
no second copy of the taxonomy), just without JSON punctuation or Java class descriptors. Records shrink to
**~122 bytes (~3.9×)**, and — since it drops `ObjectInputStream`'s reflection — **recover jumps ~4.7× (≈20k →
≈94k ops/s)** and group-commit record climbs to **~100k ops/s**. The reopen phase, the last serialization-bound
one, falls from ~5 ms to ~1.9 ms. End to end the two fixes together take the offline-commit cycle from the
original **~207 ms (sync-each + Java serialization) to ~13 ms — a ~16× speedup** — and offline edit throughput
from ~1k to ~100k ops/s.

### Sync-side scenario benchmarks

*Four server / sync-side scenarios round out the picture* (`SyncScenarioBenchmarkTest`, opt-in), each against
the real gutenberg model. **Large checkout** materializes the model into a client in ~0.9 ms for ~1,150
elements (~1.2M elements/s), scaling linearly with model size — the in-memory `resolve` is not a bottleneck.
**Contended commit** (N clients optimistically committing to one branch, reject → `update` → retry through a
single-lock server) costs almost nothing in retries when commits are fast: 8 threads × 100 commits saw only
~0.05 retries/commit — optimistic concurrency's tax is negligible until the commit itself is slow. **Secured
commit** — routing through `SecuredRepositoryService` (session resolve + ACL authorization + the reserve/confirm
quota stack) — runs **~27% slower than the raw service** (~290k vs ~367k commits/s of a 10-op change),
measured over median-of-rounds with both paths pre-warmed and each commit made constant-cost (overwriting a
fixed feature set) so neither element-growth nor JIT ordering skews it — the same measurement traps the earlier
benchmarks taught. **Merge** — an operation-based `update` with a `PreferLocalPolicy` and fine-grained conflict
detection over two diverging 100-op edits — completes in ~0.3 ms (p95 ~0.45 ms), so headless merging is cheap
per sync. None of the four is a current bottleneck; the benchmark exists so a regression in any would show.

## The EMF example suite

### Worked EMF-client tutorial

*A worked EMF-client tutorial runs on the real Gutenberg library model* (`example` package), covering all
three of its goals — multi-client editing over the network, near-real-time sync, and command-driven
do/undo/redo. Phase-1 groundwork: **enum round-tripping** at the EMF boundary (`EmfEnums`) — an `EEnum`-typed attribute
like a book's `BookCategory` travels through the metamodel-agnostic operation / wire layer as its literal
*name* (a plain String, so the core and `WireCodec` stay EMF-free) and is reconstructed to the `EEnumLiteral`
on the way back into a live model, applied at every `EObject`↔operation crossing (mapper, write-through
`EmfProject`/`EmfModelElement`, and the notification recorder); the **faithful** `library220` metamodel
(`models/library220.ecore` — the uploaded Gutenberg `Book`/`Writer`/`Library`/`BookCategory` *including* the
`books` `EFeatureMapEntry` group with its derived `borrowedBooks`/`returnedBooks` subsets and the external
`patrons : Person` reference into a separate `person.ecore` metamodel — the mapper resolves feature-map
subsets as ordinary containment references and the cross-metamodel `Person` type by name via `EmfTypes`,
reaching a package only referenced through `patrons`) with **real vendored data**
(`models/gutenberg.library`, the complete uploaded corpus — all 7,204 writers and 22,565 books (2,257
borrowed / 20,308 returned) and 522 `Person` patrons, with
author names / titles / birth-death years / `BookCategory` values extracted from the uploaded instance); and
`org.eclipse.emf.edit` (`provided`) for the editing story. Phase-2 (near-real-time sync over the real
network) is landed on top: two EMF clients share the library over a **`JettyHessianServer`** (Jetty 12 /
`jakarta.servlet`, Hessian RPC), and client B runs a **`RealtimeSynchronizer`** — a background poller
that drives `SynchronizationController.update()` on a short cadence — so when client A edits a book in its
live EMF model (a plain `eSet`, captured by a `NotificationChangeRecorder`) and commits over the wire, B's
local model converges within a poll interval, the `BookCategory` enum included. Because B's model is itself
observed by a recorder, the poller applies each remote update through an `UpdateGuard` that **suspends B's
recorder** (`NotificationChangeRecorder.suspend()`/`resume()`), so applied remote operations are not
re-recorded as fresh local edits (B's pending change set stays empty — no commit-back loop). Phase-3
(EMF.Edit command editing with do/undo/redo, over the same wire) closes the loop: an editing client drives
its local model exclusively through an `emf.edit` `EditingDomain` + `SetCommand` + `BasicCommandStack`, its
`CommandStackChangeRecorder` turning each command boundary — execute, undo, *and* redo — into recorded
operations; it works up an offline batch (two commands, then an undo), commits it over Hessian RPC, later
redoes and commits again, and a `RealtimeSynchronizer` peer converges on every net state in real time. The
point: the very operation-based recording that makes an EMF.Edit command undoable locally is what travels
the wire, so undo/redo are *just more operations* — no special network protocol for them. The **streaming
remote-checkout** then retires the last local-file shortcut: the Jetty deployment mounts a
`SnapshotStreamServlet` beside its RPC servlet (over a new `SnapshotSource` seam that `RepositoryService`
implements), and a fresh client bootstraps the *entire* library over the wire through a
`SnapshotStreamClient` — the whole 22,565-book / 7,204-writer corpus as NDJSON, one model element per line,
never one buffered body — reconstructs it into a live EMF model, and syncs over Hessian RPC from there, with
only the schema (`library220.ecore`) loaded locally. The server is now the single source of the instance.
Finally the mapper grew **feature-map and external-metamodel support** so `library220` no longer has to be
simplified: the `Library.books` feature-map group maps through its derived `borrowedBooks`/`returnedBooks`
containment subsets, and the external `Person` `patrons` type reconstructs by name via `EmfTypes` (which
searches the metamodel, every package reachable from it through reference target types, and the resource-set
registry) — the whole real model round-trips share → checkout → sync.

### The example tests — one per capability

**Forty-two example tests prove the foundation** — a worked `client` tutorial on the real
Gutenberg library model, one example test per capability:

- `EnumRoundTripTest` (enum survives EMF → String → binary codec → `EEnumLiteral`)
- `TwoClientSyncTest` (server shares the library; two clients check out into write-through `EmfProject`s; A edits a book's title and category *and a patron's profession* and commits; B updates and sees all of it — enum and cross-metamodel Person included, in-process)
- `RealtimeSyncOverJettyTest` (the same two-client flow over Jetty Hessian RPC with near-real-time polling and recorder suspension — book and patron edits ride one commit)
- `EditingDomainCommandTest` (an EMF.Edit `AdapterFactoryEditingDomain` + `BasicCommandStack` wired through `CommandStackChangeRecorder`: a `SetCommand` records one operation, and undo/redo replay as further operations, in-process)
- `EditingDomainSyncOverJettyTest` (command-stack editing with do/undo/redo driven over Jetty Hessian RPC — a `SetCommand` on a book *and* on an external Person patron, and an `AddCommand` that creates a whole new Person and links it into the library, each with do/undo/redo — a realtime peer converging on every commit; the add/undo path is what drove `EmfElementIds` to remember an element's id across an `XMIResource` detach, so a notification-recorded delete carries the element's real id, not a freshly minted one)
- `StreamingCheckoutOverJettyTest` (two fresh clients stream the whole corpus — patrons included — over the wire with no vendored file, then edit a book and a patron and update between each other)
- `FeatureMapAndPersonMappingTest` (the feature-map `borrowedBooks`/`returnedBooks` split and the external `Person` patrons round-trip EMF ⇄ `Project`, on both a hand-built instance and the vendored corpus — 2,257 borrowed / 20,308 returned / 522 patrons)
- `ConflictResolutionSyncTest` (two EMF clients edit the shared library in parallel and the `SynchronizationController` with `FineGrainedConflictDetection` tells coexisting edits from colliding ones: concurrent edits to *different* features of one book merge cleanly, overlapping edits to the *same* feature are reported as a hard conflict, and the collision is resolved by re-recording under a headless policy — keep-local `PreferLocalPolicy` or take-incoming `PreferIncomingPolicy` — or under an `InteractiveMergePolicy` that resolves two independent collisions *differently* in one merge, keeping local for one book and taking incoming for the other, the per-conflict control a merge UI gives a user)
- `BranchMergeSyncTest` (the shared library forks a `feature` branch beside `trunk` via `createBranch`; the two diverge with commits on each; then a branch's work is *merged across* into trunk — take the feature branch's changes since the branch point, re-record them over trunk's head with the `Merger`, and commit the survivors — with non-overlapping edits integrating untouched and a same-book collision resolved to the feature branch or to trunk by policy, the feature branch itself never altered by the merge)
- `HistoryAndDiffSyncTest` (after several commits by different authors, a `HistoryBrowser` exposes the change **log** — each version's author / time / message and a `ChangeSummary` of what it changed — and the operation-level **diff** between any two versions; because Vellum versions operations, a diff *is* the exact edit that happened, so `history.diff(v0, v1).summary()` equals the log row for `v1`, and a diff names the real elements and features touched)
- `OfflineReconnectSyncTest` (a roaming client edits the library *disconnected* with durability enabled — the pending operations mirrored to a crash-recoverable log — then the process *crashes* (only the on-disk log survives) while a colleague commits; on restart the roamer `ProjectSpace.recover`s its offline work from disk and reconnects, `update` pulling the colleague's change and `commit` pushing its own, the two coexisting by fine-grained detection and the durable log drained once committed)
- `ValidationAndIntegritySyncTest` (the two guards that keep a shared model well-formed: **EMF Validation** — an `EmfValidationConstraint` run by an `IntegrityChecker` — surfaces a metamodel constraint violation (a `Book` missing its required `author`, `lowerBound=1`) as an integrity violation naming the offending book, while a well-formed model reports none; and **trust-boundary validation** — the server's `CommitValidator` — rejects a structurally malformed change package (an operation on a non-existent element) before any state changes, leaving the repository untouched)
- `SecurityAndAuthorizationSyncTest` (the library is served through a `SecuredRepositoryService`, so every call carries a `SessionId` that is authenticated then authorized: a bad password never yields a session; the sharer becomes the project's ADMIN owner and reads/writes freely; a user with no ACL entry is refused even a checkout; a granted READER may check out but not commit; and granting WRITER lets that user commit — `ADMIN ⊇ WRITER ⊇ READER`, checkout needing READ and commit needing WRITE)
- `CambiumMigrationSyncTest` (the Gutenberg metamodel evolves v2.2.0 → v2.3.0 — a `Book`'s `title` renamed to `name` — and the instance migrates through **Cambium**: a `CambiumMigrationStrategy` owns `Project ⇄ EMF-stream` and delegates the stream upgrade to a `ModelUpgrader` (a reference implementation doing the real EMF-level rename between the two version-stamped metamodels, standing in for Cambium's runtime), then the `MigrationService` re-baselines the head under maintenance mode — the new head in v2.3.0 form (books have `name`), older versions still resolving under v2.2.0 (books have `title`), the feature-map grouping and external Person patrons passing through untouched)
- `TesseraPartitioningSyncTest` (the library is split into disjoint containment fragments through **Tessera**: a `TesseraPartitioningStrategy` scans the metamodel's containment references and a `FragmentationPolicy` decides which fragment — fragment on the book features and each book becomes its own partition while the library skeleton, writers and patrons, is one; fragment on `patrons` and each person splits off with the books staying in the core; with nothing fragmenting, the whole model is a single partition, so small models are unaffected)
- `CliFrontendSyncTest` (the whole collaboration workflow driven through the headless `Cli` one text command at a time — `login` / `share` / build a library with `create`/`set` / `commit` / `branch` / `history` — with two users collaborating over the same `SecuredRepositoryService`, a stale commit `rejected` and then resolved with `update --prefer-local`; `Cli.execute` runs one line and returns its output, so the frontend is exercised exactly as a user would type it, plus its guards: mutating without a login is an actionable error and an unknown command is reported, not thrown)
- `RestGatewayFrontendSyncTest` (a read-only web console reads the library over the framework-agnostic `RepositoryGateway` — `POST /login` then `GET /projects/{id}/head|history|branches` carrying the session, the history rows carrying author / message / op-count — over the same `SecuredRepositoryService`, so it inherits authentication and authorization: a bad password is 401, a caller with no ACL entry is 403, an unknown project is 403 too (existence isn't leaked) while an unknown resource on a visible project is 404, and this REST console stays read-only — it reads, the SDK/CLI write; browser-side *editing*, a v1 non-goal here, was since delivered by the separate ADR 0015 offline-first client)
- `ObservabilityMetricsSyncTest` (an operator monitors a running server by scraping its `/metrics` endpoint: a colleague logs in, shares the library, commits twice, and makes one failing request over real HTTPS, then the Prometheus-format scrape reports `vellum_http_requests_total 5` / `vellum_http_errors_total 1` at the edge and live repository gauges fed from the engine — `vellum_projects 1`, `vellum_versions_total 3`, `vellum_versions{project="gutenberg"} 3` — with the scrape itself unauthenticated and *uncounted*, so monitoring never perturbs what it measures)
- `AdminAndAuditSyncTest` (privileged operations go through an `AdminService` that gates each on the caller's role — a server operator, or the project's ADMIN — and writes an append-only `AuditEvent`: the operator reads metrics, the project admin enters maintenance, dry-runs a retention policy, and exits, leaving four who/what/target/when records in a `ShippingAuditLog` that keeps a queryable local copy *and* ships each as NDJSON to a SIEM sink (`JsonLinesAuditSink`); a denied attempt — metrics is operator-only, maintenance needs ADMIN — throws before it records, so refused calls never pollute the trail)
- `RepositoryMiningSyncTest` (after the library accumulates a history, a `RepositoryMiner` reports aggregate statistics — version count, commits per author, total change composition, average/max change-package size — and replays a `ConflictDetectionStrategy` over adjacent commits: the fine-grained strategy reports *fewer* conflicts than the maximally-coarse always-true baseline, because it distinguishes edits to different features of the same book — the operation-based-conflict-detection paper's methodology in miniature)
- `BlobStoreLargeValueSyncTest` (a book's large cover scan (~1 MB) goes into a content-addressed, streaming, disk-backed `FilesystemBlobStore` and the model holds only the compact `BlobRef` hash, so change packages stay lean: identical content is stored once (two books sharing a cover reference one blob), the bytes round-trip by value and by stream, and a cover no longer referenced by any element is reclaimed by GC against the set of hashes the model still points at)
- `EventNotificationSyncTest` (the server pushes a best-effort `VersionEvent` to subscribers when a project advances — `RepositoryService.withNotifications` publishes on each commit — so a client reacts by pulling with `update` instead of polling on a timer (the push complement to the phase-2 poller): each commit publishes an event with the new version, delivery is best-effort (a throwing subscriber doesn't block others) and scoped per project, and a subscriber that calls `update()` on the event converges the moment a peer commits, no poll loop)
- `JdbcHorizontalScaleSyncTest` (the library lives in a shared JDBC datastore and two `RepositoryService`s stand in for two server nodes — separate `JdbcPersistenceProvider`s over one H2 database, sharing one `JdbcCommitCoordinator`: work committed on one node is visible from and buildable on the other (one shared history, either node), and the shared coordinator makes the commit critical section fleet-wide — concurrent commits against the same base from two nodes serialize so exactly one wins and the other is cleanly rejected as stale, and a stale commit from the lagging node is refused — no lost update across the cluster)
- `SharedSessionAndQuotaSyncTest` (two secured nodes share the two pieces of per-user state a stateless fleet can't keep in one node's memory — sessions in a `JdbcSessionStore` and the per-identity commit budget in a `JdbcIdentityQuota`: a user logs in on one node and that session authorizes a commit on the other (and a logout there clears it everywhere), and a per-identity `maxCommits` budget is enforced fleet-wide — two commits split across the nodes exhaust it, and the third is refused with `IdentityQuotaExceededException` whichever node it hits, the confirmed usage reading the same from either node)
- `RateLimitAndIdempotentCommitSyncTest` (the two guards that keep the server upright on a lossy, noisy network: **idempotent commit** — a client stamps its commit with a `CommitToken` and, when the response is lost, retries the identical request; the token check runs inside the commit critical section *before* the stale-base check, so the retry returns the *original* version even though its base is now stale, no duplicate appended (exactly-once), while a genuinely new request under a fresh token advances the head as normal; and **edge rate limiting** — a fixed-window `RateLimiter` (an injected clock, keyed by session then client IP) throttles at the transport edge before routing or authentication, so an abusive client's fourth read inside the window is refused with `RateLimitedException` (HTTP 429) and served again the moment the window rolls over)
- `MultiTenantIsolationSyncTest` (one `SecuredRepositoryService` — a shared SaaS control plane — serves two tenants, Acme and Globex, and walls them off on the two axes a tenant must never leak across: **data isolation** — a `MapTenantResolver` maps identities to tenants and each tenant's projects are owned through the per-project ACL, so a caller from another tenant, however well authenticated, is refused every read and write with `AccessDeniedException`, and the refusal is authorization not existence (a project the neighbour has never heard of is refused the same way, so the wall never leaks which projects a tenant owns); and **budget isolation** — the same tenant-keyed `InMemoryTenantQuota` gives each tenant its own aggregate commit budget, so Acme exhausting its ceiling (`TenantQuotaExceededException` on the third commit) leaves Globex's identical budget untouched, while two teammates *inside* Acme share that one budget — the boundary is drawn over the identities, not between them)
- `PerTenantEncryptionAtRestSyncTest` (two publisher tenants — Penguin and Harper — keep their Gutenberg libraries in one shared JDBC datastore, but each tenant's bytes are sealed under its own AES-GCM data key: encryption slots in at the storage seam as an `EncryptingVersionCodec` over the `JdbcPersistenceProvider`, so the versioning engine above it never knows — the running server shares, commits and checks out plaintext exactly as always, while a raw `SELECT` of the `data` column shows the book title is *absent* from the stored bytes (an unencrypted control provider leaves it in the clear, so the assertion proves real encryption, not an empty table); and because the key is per tenant (an `InMemoryTenantKeyring` stands in for a KMS), Penguin's stored history cannot be opened with Harper's key — a codec mis-mapping the project to the wrong tenant, or a keyring simply missing Penguin's key, is refused with `CipherException` — and authenticated AES-GCM rejects both the wrong key and a single-byte tampering of the sealed blob, so a stolen database is inert)
- `KeyRotationSyncTest` (a tenant's data key rotates at rest with no downtime and no up-front rewrite: an `InMemoryTenantKeyring` carries the key as a series of *generations* and each sealed blob is stamped with the generation that wrote it, so after `rotate` new commits seal under the new key while versions written before it still open under a retained generation — the whole history reads back cleanly across the boundary; when the operator is ready to retire the old key, a re-encryption pass (`JdbcPersistenceProvider.reencode`) re-seals every stored version under the current key and `retireOldKeys` drops the superseded generation — and the cautionary path is proven too: retiring the old generation *before* re-encrypting strands the old versions (`CipherException` on read); rotation is per tenant, so rotating Penguin's key advances only its generation count and never disturbs Harper's unrotated key)
- `KeyEscrowRecoverySyncTest` (losing the operational keyring doesn't mean losing the encrypted-at-rest library: as each tenant data key is minted, a keyring armed `withEscrow` wraps it under the escrow *public* key (an `EscrowDepositor`, RSA-OAEP) and parks it in an `InMemoryEscrowVault` that holds only ciphertext; when the keyring is gone — a fresh empty keyring can't open a single blob — the custodian holding the escrow *private* key (an `EscrowRecoveryAgent`) unwraps the vault's deposits and rebuilds the keyring, every rotated generation restored, so a server on the recovered keyring reads the whole history again; recovery is gated on that one private key (a different key pair's agent is refused with `CipherException`, so a stolen vault is as inert as a stolen database) and scoped to the tenant recovered — rebuilding Penguin's keyring reads Penguin's library but not Harper's)
- `HsmEncryptionSyncTest` (the per-tenant data keys never leave a hardware-security-module boundary: an `HsmTenantKeyring` over a `SoftHsmDevice` — the dependency-free stand-in for a PKCS#11 token — holds each tenant's key *inside* the device, addressable only by an opaque handle, and runs the AES-GCM seal/open in the device, so plaintext key material never reaches the JVM heap; it drops into the same `EncryptingVersionCodec` seam, so the server round-trips plaintext while the `data` column holds ciphertext (no title at rest) and application code holds only a handle; and because the only copy of a key lives in the device, shredding it there (`destroyKey`) makes the encrypted-at-rest data permanently unrecoverable — the behavioural proof the application never held the key — while a stolen database wired to another device can't open a single version, and each tenant's key is an independent in-device object so one tenant's HSM key can't open another's blob)
- `KeyUsageAuditSyncTest` (every use of a tenant's data key is written to an append-only trail: an `AuditingTenantKeyring` decorates any keyring and records a `KeyUsageEvent` for each seal on write and open on read — all attributed to the right tenant and stamped with an injected clock — and crucially for each *refused* open (keyring B with a different key can't read keyring A's datastore), the denial recorded before the `CipherException` propagates, which is the signal a SIEM watches for; usage is attributed per tenant (each tenant's key has its own sub-trail and the two together are the whole log); and the trail forwards into the server's existing audit-log-shipping pipeline — mapped to an `AuditEvent` and recorded through a `ShippingAuditLog` — so key usage is retained locally *and* shipped as one NDJSON line per event (`key.seal` / `key.open`) into the same SIEM feed privileged administrative actions use)
- `KeyCompromiseRevocationSyncTest` (when a tenant's data key is found compromised, the operator revokes that generation and it fails *closed* — the emergency counterpart to the clean `retireOldKeys` path: the keyring refuses to open any blob sealed under a revoked generation even though rotation left its key material on the ring (a compromised key must not decrypt data one more time, so the read throws `KeyRevokedException`); the safe runbook is **rotate → re-encrypt → revoke** — rotate to a fresh key while the old one can still read, `reencode` all data under it, then revoke generation 1 so nothing live remains under it and everything reads; the active (current) key can't be revoked without rotating first — there would be nothing left to seal with, so the guardrail throws `IllegalStateException` — and revocation is scoped to one tenant's one generation, Penguin's revoked generation leaving Harper and Penguin's surviving generation untouched)
- `CryptoAgilityMigrationSyncTest` (the encryption-at-rest layer isn't welded to one algorithm: each key generation is bound to a `CipherSuite` — `AesGcmCipherSuite` or `ChaCha20CipherSuite`, both real authenticated ciphers verified genuinely distinct (an AES-GCM blob can't be opened as ChaCha20 and vice versa) — so migrating algorithms is just `rotate(tenant, new ChaCha20CipherSuite())`: new commits seal under ChaCha20 while versions sealed under AES-GCM still open (that generation retained), the mixed-algorithm history reading through; a re-encryption pass (`reencode`) then migrates every version to ChaCha20 so `retireOldKeys` can drop the AES-GCM generation with everything still readable (proving the data was migrated, not that AES-GCM is quietly still in use), and `currentSuite` reports the live algorithm; retiring the old algorithm before re-encrypting strands the old-algorithm data, the same cautionary rule as key rotation at the algorithm level)
- `PostQuantumCipherSuiteSyncTest` (the migration target the agility seam promised: a `PostQuantumCipherSuite` seals under a `HybridPayloadCipher` — an AES-256-GCM leg cascaded with a ChaCha20-Poly1305 leg, the two leg-keys derived from one stored key by HKDF (HMAC-SHA-256) — so an adversary must break *both* primitives to recover plaintext (the harvest-now-decrypt-later defence: a quantum attack eroding one family leaves the other protecting the data); the library migrates to it with the same rotate → `reencode` → `retireOldKeys` flow with everything still reading and the bytes at rest doubly enciphered, breaking only the outer ChaCha20 leg is shown to recover the inner AES-GCM ciphertext and *not* the plaintext (still opaque, still needing the second break), the HKDF leg-key derivation is deterministic so a cipher the keyring rebuilds from the stored key opens what an earlier instance sealed (with a wrong key and a tampered blob both rejected since each leg authenticates), and the PQ suite is distinct from the classical ones — a hybrid blob can't be opened by a plain AES-GCM cipher; a real lattice KEM/AEAD (ML-KEM) drops into a leg behind the same `CipherSuite` seam once the platform ships one)
- `PostQuantumKeyEncapsulationSyncTest` (the KEM counterpart to the hybrid cipher suite — where that hardened the payload/DEM layer, this hardens the *data key* itself, the asymmetric layer Shor's algorithm breaks in RSA/ECDH key transport: a `PostQuantumKeyEncapsulation` runs two independent KEMs — a `DhKemKeyEncapsulation` over X25519 (classical) and over X448 (standing in for a lattice ML-KEM on a JDK without one) — and combines their shared secrets, so an adversary who records a wrapped key today and later breaks *one* leg still can't form the combined secret (harvest-now-decrypt-later, applied to key transport/escrow); the combined secret keys an AES-GCM wrap of the data key (the KEM/DEM envelope), and the end-to-end case delivers a wrapped key that, once decapsulated with both leg private keys, decrypts the encrypted-at-rest library — while a recipient holding only one leg's key (the other broken) is refused with `CipherException`, encapsulation is fresh per call and tamper-evident, and the PQ leg is pluggable behind the `KeyEncapsulation` seam so a real ML-KEM drops in)
- `PostQuantumSignatureSyncTest` (the third crypto pillar after confidentiality and key transport — the *authenticity* of a commit, the layer a quantum computer attacks by forging classical signatures (Shor breaks RSA/ECDSA/EdDSA): a `PostQuantumSignatureScheme` signs the canonical bytes of a real `ChangePackage` with two independent `EdDsaSignatureScheme` legs — Ed25519 (classical) and Ed448 (standing in for a lattice ML-DSA) — that verify only *together* (a dual/composite signature), so a signed commit is attributable and tamper-evident: altering one operation's value or presenting a different signer's key both fail verification; a forger who has broken only one scheme (wielding the committer's key on that leg but not the other) still can't produce a signature that verifies — both directions shown — so forging history requires breaking both; EdDSA is deterministic so re-signing a commit is byte-identical while a different commit signs differently (the signature binds the message); and the second leg is pluggable behind the `SignatureScheme` seam so a real ML-DSA drops in)
- `SignedCommitVerificationSyncTest` (the signature scheme wired into the commit *workflow*: a `CommitSigner` signs a commit's change package bound to its canonical context — project, branch and base version — and a `CommitVerifier` checks it against the author's key in a `SigningTrustStore` before it is applied, returning `TRUSTED` / `BAD_SIGNATURE` / `UNKNOWN_AUTHOR`; a verified commit is applied to a `RepositoryService` and the head reflects it, while an attacker who swaps the operations under alice's signature is `BAD_SIGNATURE` (the canonical bytes no longer match), an unregistered author is `UNKNOWN_AUTHOR`, an impostor signing under the wrong key while claiming a registered name fails against that author's real key, and a signature replayed onto a different branch or project fails because the context is part of the signed bytes — so a change that lands in the history is attributable and untampered)
- `SignedCommitHistoryAuditSyncTest` (auditing an *entire* signed history, not a single commit: each commit is mirrored into a `SignedCommitLog` alongside the version it produced, and a `HistoryAuditor` walks the chain, verifying every commit's signature against the trust store *and* that each commit's base links to its predecessor (the first to the root), returning an ordered `AuditReport` with `fullyTrusted` / `firstProblemIndex` and a per-commit `CommitAudit`; a fully signed three-commit history (alice, bob, alice) audits as trusted, a middle commit whose operations were rewritten under the old signature is pinpointed at index 1 as `BAD_SIGNATURE` while its neighbours stay `ok`, a commit *removed* from the ledger leaves its successor still validly signed but no longer chained (`TRUSTED` yet `chained=false` — the property beyond single-commit verification), and a commit by an unregistered author is flagged `UNKNOWN_AUTHOR` — so a spliced, excised, or reordered commit is caught even when every signature it carries is genuine)
- `ChainOfCustodyExportSyncTest` (exporting a signed history for a third party to verify *offline*: a `ChainOfCustody` seals the ordered signed commits *and* the authors' trust anchors into a portable `CustodyBundle` with the custodian's own signature over a deterministic canonical encoding, exports it to bytes and re-imports it unchanged, and a holder verifies it with only the bundle and the custodian's public key — the seal valid *and* the enclosed history re-audited against the bundle's embedded anchors — returning a `CustodyVerification` whose `trusted()` requires both; the seal binds everything, so rewriting a commit's operations in transit breaks it, verifying under the wrong custodian key fails, and — the sharp case — an attacker who forges a commit *and* swaps the embedded author anchor to their own key makes the enclosed audit pass in isolation (`fullyTrusted()` true) yet the custodian seal still catches the anchor swap (`sealValid()` false), so the evidence is attributable end to end)
- `CustodyTransferSyncTest` (the sealed evidence is *handed off* through a chain of custodians — an evidence locker, a forensics lab, a court registry — each signing the transfer it makes with a `CustodyTransferChain`, binding the bundle's SHA-256 fingerprint and the previous hand-off's signature so the transfers form a linked, attributable chain; `verify` walks it against a directory of custodian keys, confirming each hand-off's signature, that each `from` is the running holder, that the evidence fingerprint is unchanged throughout, and that the prior-links are contiguous — while also re-verifying the underlying bundle — and returns a `TransferVerification` whose `custodyPath` names every custodian that held the evidence (`evidence-locker → forensics-lab → court-registry`); a forged hand-off re-signed under an impostor key fails against the lab's registered key, a commit rewritten while the lab holds the bundle changes the fingerprint so both the bundle seal and every hand-off fail, and excising the middle custodian leaves the next hand-off no longer starting from the running holder with a prior-link pointing at a transfer that is gone — each pinpointed by `firstProblemIndex`)
- `CustodyRevocationSyncTest` (a custodian is found compromised *after* handling the evidence — its signing key leaked or it is decertified — so a `CustodyRevocationList` names it and `verify` fails *closed* from that custodian's hand-off on, the custody analog of key-compromise revocation: revoking the forensics lab repudiates its lab → court hand-off even though the signature is intact, so `chainValid` is false at index 1 while the evidence bundle itself still verifies (this is revocation, not tampering) and `trustedPath()` attests custody was sound through `evidence-locker → forensics-lab`; a single hand-off can be revoked by its signature (`revokeTransfer`) rather than the whole custodian; revocation is scoped — a custodian absent from the chain has no effect, and revoking a *later* custodian (the court) breaks only from its hand-off so the earlier `trustedPath()` extends to `court-registry`; and it is a policy layer enforced against the list supplied at verification time — the same chain is trusted with no list or an empty list and untrusted once the lab is on it, the signatures never changing)
- `JettySnapshotStreamTest` (the streaming checkout result-identical to an in-process one, a 5,000-element project in full, a specific version, over TLS, and a clean error before any bytes flow).

One EMF-semantics note surfaced: setting an enum
to its *default* literal (`Mystery`, value 0) leaves the feature `eIsSet`-false, so it reads back as unset —
the metamodel-agnostic layer distinguishes null from a default-valued enum, worth handling as the tutorial
grows.

### Structure-metamodel design spike

A **design spike** (`StructureManipulationSpikeTest` over `structure.ecore`) validates
[the reserved structure metamodel design note](docs/design/reserved-structure-metamodel.md) — how a project
names and hierarchically organizes the multiple models it holds. It confirms the `structure` metamodel
(`ProjectStructure` / `Folder` / `Model`) loads well-formed, and that create / rename / move-across-folders
ride the existing operation algebra while concurrent structural edits go through the real `Merger` (a rename
and a move of the same model coexist; two renames collide and resolve by policy). The **resource-per-model
serialization** is then implemented for real as `emf.ResourcePerModelMapper` and exercised by
`ResourcePerModelSerializationTest` (over a small `catalog.ecore`): a project holding several models organized
by `structure` folders writes to one `project.structure` resource plus one `XMIResource` per model at a
folder-path URI, cross-model references and each `Model.root` serialize as cross-resource `href`s, and the
split layout round-trips to one unified `Project`. It is then **wired into share/checkout** as
`emf.StructuredEmfRepository` (`StructuredShareCheckoutTest`): a client shares a structured workspace (its
structure resource is the entry point; models are discovered by following `Model.root`) as one versioned
project and checks the head back out into a fresh workspace split the same way — and because the folder tree
drives the layout, renaming a model in a commit *moves its file* on the next checkout. The server still
versions the single unified `Project` (one history), and secured overloads (a `SecuredRepositoryService` +
`SessionId`) gate the structured flow on the per-project ACL (a caller without READ is refused before any
resource is written), while a `RepositoryHttpClient` overload runs the same share/checkout **over the
JSON/HTTPS wire** (`StructuredShareCheckoutOverHttpsTest`). Exploratory design validation, kept out of the
42-demo tutorial roster.

## Design notes

The [persistence & fleet-coordination design note](docs/design/persistence-and-fleet-coordination.md) traces
the storage layer end to end: exactly what bytes a commit writes (the delta-or-snapshot `Version` blob, its
Java-serialized / AES-GCM-sealed layout, and the `versions` + `branches` rows), how the `Jdbc*` collaborators
coordinate a fleet against one shared store (the per-project `commit_latch` mutex, leased locks, idempotency
tokens, and per-subject quota rows — all `SELECT … FOR UPDATE`), and the lock-free checkout/resolve read path
(nearest snapshot + forward replay, bounded by the snapshot cadence, consistent by append-only immutability).
Building on it, the [history/audit projection design note](docs/design/history-audit-projection.md) sketches a
first CQRS query side: an async, rebuildable read model (`commit_log` + `commit_elements`) that tails the
append-only version log by `seq` and answers history, blame, and audit queries without decoding version
blobs — off the commit path, eventually consistent with a checkpoint staleness gate, and inside the tenant
encryption boundary. The [real-time pub/sub design note](docs/design/realtime-pubsub-notifications.md) then
sketches a fleet-capable, SSE-fronted binding for the existing `NotificationTransport` seam: it pushes thin
"project advanced to vM" hints (bridged across nodes by tailing the shared `versions` log, or Postgres
`LISTEN/NOTIFY`) so clients pull promptly instead of polling — best-effort by design, since `update` stays
authoritative, with `subscribe` authorized like a read and never coupled to the commit path. Finally, the
[production-readiness assessment](docs/design/production-readiness.md) is a P0/P1/P2 gap analysis of the
administrative and operational features still needed to run Vellum as a service — the security/correctness
layer is production-grade, the operability layer is the gap — with deep-dives on the two sharpest risks: the
Java-serialization blob format (needs a versioned format behind `VersionCodec`) and deletion under an
append-only log (crypto-shredding per-tenant keys as a first-class, audited tenant-delete).

## Streaming and the networking edge

### Client sync protocol over the wire

The **client sync protocol runs unchanged over the network**: the server operations a
synchronizing client needs (commit / head / getChanges / acquire+release lock) are extracted
as the `RepositoryEndpoint` interface, which both the in-process `RepositoryService` and the
remote `RepositoryHttpClient` implement. `SynchronizationController` depends only on that
interface, so the same optimistic commit/update and locked-sync code drives either — verified
by a test where the controller commits, updates, and locked-syncs entirely through the HTTPS
client (the transport adds `lock`/`unlock` endpoints; lock ownership is the authenticated
session principal, and a lock held by another client surfaces as `423 Locked` →
`LockUnavailableException`).

### Large change packages stream

**Large change packages stream** (spec §3.2): a commit over the stream threshold (or
`commitStream`) is sent as NDJSON — one header line, then one operation per line — so neither
side buffers the whole package as a single JSON string/tree. The client emits lines lazily
(`BodyPublishers.ofByteArrays` over a per-operation iterator) and the server parses them
incrementally into the operation list, with a per-commit cap as a DoS backstop (the body is
fully drained before an over-limit stream is rejected, so the client still gets a clean
response). The final `ChangePackage` is still materialized — the versioning engine commits
atomically — so this streams the *transfer and parse*, not the storage. Verified: a streamed
commit matches a buffered one, a 5,000-operation package round-trips, `commit` auto-streams
above the threshold, and an over-cap stream is rejected without advancing the branch.

### Large checkouts stream

**Large checkouts stream too** (spec §3.2): `checkoutStream` / `checkoutVersionStream` receive
the snapshot as NDJSON over a chunked response — one header line, then one model element per
line — which the server writes element-by-element and the client decodes element-by-element,
so a large project is never buffered whole in either direction. The checkout is resolved before
any bytes are sent, so authorization/lookup failures still map cleanly to their status codes.
Verified result-identical to a buffered checkout, on a 5,000-element project, for a specific
version, and with a 403 mapping back to `AccessDeniedException` through the streaming path.

### Binary blobs stream

**Binary blobs stream too** (spec §14.6): a `/blobs` upload streams the request body straight
into the content-addressed store through a size-capped stream (`putBlob`, dedup means upload is
idempotent), and `/blobs/{hash}` streams the bytes back over a chunked octet-stream response
(`getBlob` to a byte array or an `OutputStream` sink). The `BlobStore` SPI gained streaming
`put(InputStream)`/`open(BlobRef)` default methods so a production filesystem/object store can
stream straight to storage while the in-memory default buffers; blob access requires a live
session, an over-cap upload is drained then rejected with `413 → PayloadTooLargeException`, and
a missing blob is `404`. Verified: round-trip + dedup, an 8&nbsp;MiB blob streamed up (from an
`InputStream`) and down (into an `OutputStream`), a missing blob 404, unauthenticated rejection,
and the size cap.

### Filesystem blob backend

**The production blob backend streams to disk** (spec §14.6): `FilesystemBlobStore` is the
disk-backed, content-addressed store that stands in for the in-memory default behind the same
`withBlobStore` seam. An upload is hashed *while* streaming to a temp file (`DigestInputStream`
→ `transferTo`, never materialized whole), then atomically moved into a hash-named, prefix-sharded
path (`root/<2-char>/<64-hex>`); identical content deduplicates to one file, `open` streams the
bytes back straight from the file, and `gc` deletes only unreferenced blob files. Blobs are on
disk, so they survive a process restart. JDK-only — no external dependency. Verified in isolation
(round-trip, single-file dedup, 5&nbsp;MiB streamed put/open, durability across store instances
over the same directory, GC leaving referenced and non-blob files untouched) and end to end over
the transport (an 8&nbsp;MiB blob streamed up to a single on-disk file and back down, and a blob
still readable through a *fresh* server started over the same root).

### Edge rate limiting

**Edge rate limiting is wired** (spec §14.7): with `withRateLimiter(...)`, every request is
checked at the transport edge — before routing or authentication — keyed by the caller's
session (authenticated) or client IP (unauthenticated, e.g. login, which also blunts credential
stuffing). An over-limit request is rejected with `429 → RateLimitedException` and a
`Retry-After` hint, without touching the service. Verified: per-session requests are throttled
past the limit, and one throttled client does not starve another (each key has its own budget).

### Connection & timeout tuning

**Connection and timeout tuning is wired** (spec §14.7): the server takes an explicit connection
backlog (constructor), serves requests on a bounded worker pool via `withWorkerThreads(n)` /
`withExecutor(...)` — instead of the JDK default that runs every exchange on the single dispatcher
thread, so slow or concurrent clients no longer serialize — drains in-flight exchanges on
`withGracefulStopSeconds(n)`, and caps per-request/response processing time via the static
`tuneRequestProcessingLimits(...)` (the `jdk.httpserver` slow-client backstop). The client bounds
each call with `withRequestTimeout(...)` and a connect timeout through the
`https(uri, tls, connect, request)` factory, so a hung server fails fast with a
`TransportException` (cause `HttpTimeoutException`) instead of blocking forever. Verified: requests
run on the named worker pool (and the default executor does not), the backlog constructor serves,
a graceful stop returns cleanly and the endpoint stops serving, and a 250&nbsp;ms request timeout
fails fast against a server that hangs for seconds.

## Fleet quotas

### Identity quota

**Identity-keyed quota enforcement is wired** (spec §13.2, §14.7): `SecuredRepositoryService`
`.withIdentityQuota(...)` charges every commit to the authenticated caller's *cumulative* budget —
total commits and/or total operations — regardless of which project it targets, so one principal
cannot exhaust shared storage across every project it can reach. Distinct from the short-window
rate limiter (flow control) and the per-project `QuotaPolicy`: this is a lifetime budget attributed
to *who* is writing. Enforcement is a two-phase reservation, so it is both race-safe and refunded
on failure — `reserve(identity, ops)` atomically checks and holds capacity, the commit path
`confirm`s it once the version lands or `cancel`s it if the commit is rejected (e.g. a stale base),
so a failed commit costs no quota and two concurrent commits from one identity cannot both slip a
bare pre-check. The `InMemoryIdentityQuota` default guards a single node; the shared
`JdbcIdentityQuota` enforces one budget fleet-wide (reservations serialize on the identity's
`SELECT … FOR UPDATE` row, so no node dodges the cap by writing through another). Over the
transport an exhausted budget maps to `402 → IdentityQuotaExceededException`. Verified: confirmed
usage accrues while cancelled reservations refund, an over-budget commit is rejected while a
stale-base rejection consumes no quota, 16 threads racing one budget grant exactly the cap (no
over-count), the JDBC binding shares and refunds across two nodes, and the 402 maps back over both
the buffered and streamed commit paths.

### Tenant quota

**Tenant-level quota enforcement layers on top** (spec §13.2, §14.7): the same `CommitQuota`
contract, keyed by *tenant* rather than identity, enforces an aggregate budget shared by every
identity in a tenant — so a commit that fits the caller's own budget can still be rejected because
a teammate has exhausted the tenant's shared ceiling. `SecuredRepositoryService.withTenantQuota(...)`
reserves against both budgets and confirms/cancels them together, mapping identity → tenant through
a pluggable `TenantResolver` (`SingleTenantResolver` / `MapTenantResolver`). The identity- and
tenant-scoped quotas are thin facades over one shared reservation engine (`InMemoryKeyedQuota` /
`JdbcKeyedQuota`), so there is no duplicated logic — they differ only in the subject key, the
exception type (`IdentityQuotaExceededException` vs `TenantQuotaExceededException`), and, for the
shared binding, the table (`identity_quota` vs `tenant_quota`, so keys never collide). Both overruns
map to `402`; an `X-Quota-Scope` response header (`identity`/`tenant`) lets the client reconstruct
the right type, so a remote caller sees exactly which ceiling it hit. Verified: teammates draw down
one tenant budget (a per-identity-fine commit rejected on the tenant cap, then refunded), the JDBC
tenant table does not collide with an identity quota over the same datasource, tenant usage is
readable per caller, and each scope's 402 maps back to its own exception type over the wire
(buffered and streamed).

### Project quota

**Per-project quota** (spec §13.2, §14.7): the same `CommitQuota` contract keyed by
*project id* caps the total commits and/or operations one project may accumulate — a bound on the
size of a project's history — regardless of who writes. Because the project id is a direct commit
argument, no resolver is needed: `SecuredRepositoryService.withProjectQuota(...)` just reserves the
projectId. `InMemoryProjectQuota` / `JdbcProjectQuota` are the same thin facades over the shared
engine on their own `project_quota` table, throwing `ProjectQuotaExceededException` (402 with
`X-Quota-Scope: project`). Verified: a project is capped independently of other projects, a
rejected commit consumes no project quota, the JDBC quotas coexist on one datasource without
key collision, and the project 402 maps back to its own type (buffered and streamed) while an
identity overrun on the same server still maps to the identity type.

### Branch quota

**Per-branch quota is the finest scope** (spec §13.2, §14.7): the same contract keyed by the
composite *(project, branch)* pair caps one branch's commits and/or operations, so branches of the
same project — and same-named branches (`trunk`) across different projects — are budgeted
independently. `SecuredRepositoryService.withBranchQuota(...)` composes the `project/branch` subject
at the enforcement point; `InMemoryBranchQuota` / `JdbcBranchQuota` on their own `branch_quota` table
throw `BranchQuotaExceededException` (402 with `X-Quota-Scope: branch`). The commit path now reserves
against **all four** budgets — identity, tenant, project, branch — in one list and confirms or
cancels them together, so any single refusal, or a rejected commit, releases every hold and nothing
is charged unless the commit sticks. Verified: sibling branches of one project are capped
independently (one exhausted, the other keeps its full budget), a rejected commit consumes no branch
quota, all four JDBC quota tables coexist on one datasource under the same key string, and the branch
402 maps back to its own type (buffered and streamed) while a project overrun still maps to project.

### Role quota

**Per-role quota meters by who-you-are-acting-as** (spec §10, §13.2, §14.7): the same contract keyed
by the *role* the writer holds on the project caps a role's commits and/or operations, so everyone
sharing a role draws down one budget — a `contributor` role can be metered more tightly than a
`maintainer` one. The role is resolved through a pluggable `RoleResolver`; the default
`AclRoleResolver` reads the caller's per-project `Role` from the ACL strategy and returns its name.
`SecuredRepositoryService.withRoleQuota(quota, resolver)` reserves the resolved role;
`InMemoryRoleQuota` / `JdbcRoleQuota` on their own `role_quota` table throw
`RoleQuotaExceededException` (402 with `X-Quota-Scope: role`). The commit path now reserves against
**all five** budgets — identity, tenant, project, branch, role — in one list, confirmed or cancelled
together. Verified: two writers pool the shared `WRITER` budget while an `ADMIN` writer has its own,
a rejected commit consumes no role quota, all five JDBC quota tables coexist on one datasource under
the same key string, and the role 402 maps back to its own type (buffered and streamed) while an
identity overrun still maps to identity.

### Time-window quota

**A time-window quota caps aggregate throughput** (spec §13.2, §14.7): distinct from the five
cumulative subject budgets, this is a repository-wide ceiling on the commits and/or operations
accepted *per rolling window* (e.g. "N operations per hour") that refreshes when the window advances
— and distinct from the edge rate limiter, it weighs operations and enforces in the commit path with
the same reserve/confirm/cancel semantics (a rejected commit costs no window budget). Each
reservation is tied to the window it was taken in, so a reservation that settles after the window
rolls adjusts the old (orphaned) window and never corrupts the fresh one — in the shared
`JdbcWindowedQuota` the settlement `UPDATE` is gated on `window_start`, so a rolled window matches no
row. `SecuredRepositoryService.withWindowedQuota(...)` reserves one global key; `WindowedCommitQuota`
(in-memory, clock-injectable) and `JdbcWindowedQuota` (shared, own `windowed_quota` table) throw
`WindowedQuotaExceededException` (402 with `X-Quota-Scope: window`). Verified with an injected clock:
the budget fills within a window, refuses the overflow, then refreshes on the next window (single-node
and fleet-wide across two nodes); a reservation held across a roll does not corrupt the new window; a
rejected commit consumes no window budget; and the window 402 maps back to its own type (buffered and
streamed) while an identity overrun still maps to identity.

### Operation-type quota

**A per-operation-type quota caps a kind of change** (spec §4.2, §13.2, §14.7): the same contract
keyed by the *operation type* from the taxonomy (attribute edits, reference changes, create/delete,
…) bounds how much of one kind of change may accumulate, independently of total volume — e.g.
capping bulk deletes while leaving edits free. Unlike the other scopes, a single commit charges
*several* type budgets at once: it is flattened to leaf operations (composites expanded), tallied by
an `OperationClassifier` (default `byLeafType()` → the operation's class name), and each type is
reserved weighted by its count — all added to the same reservation list, so any one type over budget
rolls back every hold. `SecuredRepositoryService.withOperationTypeQuota(...)` drives this;
`InMemoryOperationTypeQuota` / `JdbcOperationTypeQuota` on their own `op_type_quota` table throw
`OperationTypeQuotaExceededException` (402 with `X-Quota-Scope: operation-type`). Verified: a mixed
commit charges each type by its own count, one type's cap rejects a commit while another type still
has room, composites are flattened to their leaf types (a 2-leaf composite counts as 2), a rejected
commit refunds every type it touched, the JDBC table does not collide with other scopes, and the
type 402 maps back to its own type (buffered and streamed) while an identity overrun still maps to
identity.

### Metamodel-type quota

**A per-metamodel-type quota caps churn on a kind of element** (spec §4.1, §13.2, §14.7): the
companion to the operation-type quota, keyed by the *metamodel type* (EClass) of the element each
operation touches rather than the kind of change — e.g. bounding edits to `Book` elements
independently of `Author` ones. Each leaf operation is charged to its target element's type; the type
is read from elements created in the same commit, else resolved against the base version — the one
scope that needs an extra checkout, so it runs only when enabled. `InMemoryMetamodelTypeQuota` /
`JdbcMetamodelTypeQuota` on their own `metamodel_type_quota` table throw
`MetamodelTypeQuotaExceededException` (402 with `X-Quota-Scope: metamodel-type`). Verified: edits to an
existing element are charged to its base-resolved type, a create-then-edit charges the newly created
element's type, one type's cap rejects a commit while another type has room, a rejected commit
consumes no type quota, the JDBC table does not collide with the operation-type (or other) scopes, and
the type 402 maps back to its own type (buffered and streamed) while an identity overrun still maps to
identity.

With commit, checkout, and blob streaming, edge rate limiting, connection/timeout tuning, and
identity-, tenant-, project-, branch-, role-, time-window, per-operation-type, *and* per-metamodel-type quota enforcement, the transport and secured service cover the
large-payload, abuse-protection, slow-client, and fair-use concerns from §13–§14.

## Browser tier (ADR 0015)

Browser-side *editing* was a v1 non-goal (§1.2); it has since been built as a separate track —
the **offline-first browser tier** ([ADR 0015](docs/adr/0015-vellum-in-the-browser-offline-first-spas.md)),
a set of npm packages **outside the Maven reactor** (Node 20 + npm; the merge engine itself is a Maven
`-Pweb-engine-mergecore` J2CL build). It brings the same operation-based model, merge, and sync to the
browser — not a reimplementation, but the real `repository-core` merge engine transpiled to JS.

- **`@emf-vellum/client`** (`vellum-client-web`) — the TypeScript SDK. The `repository-core` merge engine is
  **transpiled to JS by J2CL** and driven in a **Web Worker** over browser storage: an OPFS synchronous
  pending log + an IndexedDB snapshot store (crash-recoverable, single-writer via Web Locks + the OPFS
  handle, with a typed `WorkspaceBusyError`). A `fetch` `RepositoryEndpoint` speaks the byte-identical
  `WireCodec` the Java server accepts — both the buffered body **and** the NDJSON `commit-stream` path,
  with idempotent commit tokens (§14.3). Realtime **consumption** (version-event SSE auto-update + the
  presence channel) and a network-first **service-worker read cache** round it out, all behind the typed
  `WorkspaceFacade` — the whole `WorkspaceSdk` verb surface (share / checkout / edit / commit /
  commit-first `commitWithRebase` / update / conflicts+resolve / previewUpdate / history / list / dir).
- **`@emf-vellum/react` · `@emf-vellum/svelte` · `@emf-vellum/vue`** — the three framework adapters the ADR names:
  reactive projects / presence / version-events, plus the offline-editing binding (`useWorkspace` /
  `workspaceStore`) over the facade.
- **`@emf-vellum/desktop`** (`vellum-desktop`) — the **web-tech desktop host** (Option D): runs the real Java
  server as a loopback sidecar that serves the SPA same-origin (`VELLUM_UI_DIR`), with a jlink-JRE
  `electron-builder` packaging recipe (the Linux installer built end to end; signed macOS/Windows wired as
  the `desktop-installers` CI workflow, pending only the code-signing certificates).
- **`vellum-example-spa`** — a Rubric-driven reference SPA over the adapters + the offline engine.

**Verified.** Unit suites run under vitest, gated in CI by the `web` job of the `ci` workflow — **373 tests** as measured
on 2026-08-27 (client 278, react 13, svelte 15, vue 15, desktop 32, example SPA 20); run
`npm --prefix <package> test` for the current figure. The **merge-algebra parity** gate runs
19 golden fixtures spanning every operation family through the transpiled engine and asserts byte-for-byte
agreement with the Java `Merger`. Opt-in **real-browser + live-server** exercises (`vellum-client-web/e2e`)
drive the transpiled engine in real Chromium against a live server: the single-actor offline loop, the
multi-actor **Tier WB/WC** torture tiers, the SPA offline editor (proxy and server-serves-UI), and a
two-client live auto-update over SSE.

## Scope boundaries

**Deliberate scope boundaries** (consistent throughout): the operation core is
EMF-independent by design (the algebra is metamodel-agnostic, §4.1). The EMF/Ecore binding
(mapper, notification + command-stack recorders, write-through project), the Cambium
migration adapter, the Tessera partitioning adapter, the EMF Validation integrity binding,
and the LDAP authentication binding are all landed and tested — the EMF ones against a real
EMF runtime (EMF as a `provided` dependency), LDAP over JDK JNDI with an in-memory directory
in tests. The remaining external runtimes bind behind their seams: the Cambium evolution
runtime behind `ModelUpgrader`, the Tessera fragmentation strategy behind `FragmentationPolicy`,
a domain `EValidator` behind the injected `Diagnostician`, and a live directory behind
`DirectoryBinder`. The two frontends this Maven reactor does not itself contain both **exist in
separate trees**: the RCP workbench UIs (the Merge Wizard, the History Browser, the commit/update
dialogs) live in the Tycho-only `repository-rcp` tree, compiled by the `workbench` job of the `ci` workflow; and
browser-based editing (Tier B) — a v1 non-goal in §1.2 — has since been built as the offline-first
browser tier (ADR 0015; see [Browser tier](#browser-tier-adr-0015)).
