# Vellum — Specification

**An operation-based, offline-capable version control repository for EMF models.**

*Every change, written to last.*

Status: **Built** — all 17 sections describe shipped behaviour except the one marked
*Designed, not built* below. Audience: implementers & architects.
Per-phase state lives in [`IMPLEMENTATION.md`](../IMPLEMENTATION.md); this document is the design it
implements, not a record of progress.

> ### One section describes a design that was never built
>
> Everything here is written in the present tense, which for §1–§16 is simply true: all eleven phases of
> §17 shipped, and 19 of the 20 extension points in §16 are types you can open. The exception:
>
> | Not built | Where | What exists instead |
> |-----------|-------|---------------------|
> | `OperationMigrator` — full-fidelity operation-history migration | **§13.5**, its §16 row, §17 item 30, Appendix B.4/B.5 | `MigrationStrategy` + `MigrationService` (§13.4): snapshot upgrade and re-baseline. Pre-migration versions stay readable under their old metamodel, but are not replayed operation-by-operation. |
>
> `SpecNamesTest` fails the build if any other type named in this document stops existing, and if this
> list stops matching what is on disk — so a second unbuilt section cannot arrive quietly.

> ### There are two specifications, and both number their sections
>
> This document is the **server-and-protocol specification**. The client-side offline workspace has its own —
> [Specification — Vellum Offline Client](design/vellum-offline-client.md) — and it numbers *its* sections
> independently. Both have a §4, a §6, a §9, a §10.
>
> A bare "spec §6.5" is therefore ambiguous, and for a while the code resolved it the wrong way: 61 javadoc
> citations said "spec §" while meaning the offline-client document, across 45 files. They now say
> **"offline-client spec §…"**, and `SpecCitationTest` fails the build if either form names a section its
> document does not have.
>
> The sections that live in the offline-client specification, not this one: **§4.4–4.6** (session, workspace
> locator, workspace directory), **§6.4–6.5.7** (uniqueness, search, and the whole directory-collision
> taxonomy), **§8.6–8.7** (resolve and the merge-audit export), **§9.4–9.9** (export bundles, the
> content-addressed blob set, neutral-object import, metamodel distribution), **§10.1–10.7** (the live layer:
> event-driven pull, admission, presence, speculative shadow, offline↔live transitions) and **§13.7–13.9**
> (server removal and the secret-handling rules).

> **Vellum** is the product brand and the name of this system. Until 2026-12-18 it also had a
> codename, *EMFStore-NG*, which older history and the design ledger still use. Underneath, the library carries the
> neutral `com.humanfactor.emf.repository` package identity (artifact `repository`) — a
> descriptive name chosen to avoid reusing the existing Eclipse *EMFStore* project's name,
> consistent with the sibling **Cambium** (`…emf.emodel`) and **Tessera**
> (`…emf.partitioning`) frameworks. Brand on top, library underneath.

---

## Table of Contents

- [1. Purpose & Scope](#1-purpose--scope)
  - [1.1 Features in scope](#11-features-in-scope)
  - [1.2 Non-goals](#12-non-goals)
  - [1.3 Design principles](#13-design-principles)
- [2. Terminology (Glossary)](#2-terminology-glossary)
- [3. Architecture Overview](#3-architecture-overview)
  - [3.1 Component responsibilities](#31-component-responsibilities)
  - [3.2 Client core SDK & frontends](#32-client-core-sdk--frontends)
- [4. Domain Model](#4-domain-model)
  - [4.1 Model & element model](#41-model--element-model)
  - [4.2 Operation taxonomy](#42-operation-taxonomy)
  - [4.3 Version model](#43-version-model)
- [5. Change Tracking (Client)](#5-change-tracking-client)
  - [5.1 Recording via EMF notifications](#51-recording-via-emf-notifications)
  - [5.2 Detecting composites via the command stack](#52-detecting-composites-via-the-command-stack)
  - [5.3 Canonization](#53-canonization)
  - [5.4 Change-recording backends](#54-change-recording-backends)
- [6. Repository & Versioning (Server)](#6-repository--versioning-server)
  - [6.1 Project lifecycle](#61-project-lifecycle)
  - [6.2 Version tree, branches, snapshots](#62-version-tree-branches-snapshots)
  - [6.3 History & differencing API](#63-history--differencing-api)
- [7. Synchronization Protocols](#7-synchronization-protocols)
  - [7.1 Commit (optimistic)](#71-commit-optimistic)
  - [7.2 Update (optimistic, with conflict detection)](#72-update-optimistic-with-conflict-detection)
  - [7.3 Sync (locked update + commit)](#73-sync-locked-update--commit)
  - [7.4 Offline capability](#74-offline-capability)
- [8. Conflict Detection](#8-conflict-detection)
  - [8.1 Formal relations](#81-formal-relations)
  - [8.2 Conservative approximation](#82-conservative-approximation)
  - [8.3 Strategy pattern (pluggable)](#83-strategy-pattern-pluggable)
  - [8.4 Fine-grained strategy (default) — pseudo-code](#84-fine-grained-strategy-default--pseudo-code)
  - [8.5 Severity levels: hard vs soft](#85-severity-levels-hard-vs-soft)
- [9. Interactive Merging](#9-interactive-merging)
  - [9.1 Phase 1 — Decisions](#91-phase-1--decisions)
  - [9.2 Phase 2 — Rerecording](#92-phase-2--rerecording)
  - [9.3 Merge UI & extensibility](#93-merge-ui--extensibility)
- [10. Authentication & Authorization](#10-authentication--authorization)
- [11. Repository Mining / Data Extraction](#11-repository-mining--data-extraction)
- [12. Persistence](#12-persistence)
- [13. Operations & Administration](#13-operations--administration)
  - [13.1 Administration architecture](#131-administration-architecture)
  - [13.2 Administrative features (content, access, history)](#132-administrative-features-content-access-history)
  - [13.3 Operational features (running the server)](#133-operational-features-running-the-server)
    - [13.3.1 Performance-tuning metrics](#1331-performance-tuning-metrics)
  - [13.4 Metamodel evolution & model migration (Cambium)](#134-metamodel-evolution--model-migration-cambium)
  - [13.5 Operation-history migration (full-fidelity)](#135-operation-history-migration-full-fidelity--designed-not-built)
  - [13.6 Cross-cutting considerations](#136-cross-cutting-considerations)
- [14. Robustness, Scale & Compatibility](#14-robustness-scale--compatibility)
  - [14.1 Server-side operation validation (trust boundary)](#141-server-side-operation-validation-trust-boundary)
  - [14.2 Client-side durability of pending operations](#142-client-side-durability-of-pending-operations)
  - [14.3 Wire & storage format versioning](#143-wire--storage-format-versioning)
  - [14.4 Large-model handling via partitioning (Tessera)](#144-large-model-handling-via-partitioning-tessera)
  - [14.5 Live update notifications (eventing)](#145-live-update-notifications-eventing)
  - [14.6 Binary / large-value data (BLOBs)](#146-binary--large-value-data-blobs)
  - [14.7 Transport security & session lifecycle](#147-transport-security--session-lifecycle)
  - [14.8 Concurrency & atomicity of version-tree writes](#148-concurrency--atomicity-of-version-tree-writes)
  - [14.9 Performance & concurrency benchmarks](#149-performance--concurrency-benchmarks)
- [15. Non-Functional Requirements](#15-non-functional-requirements)
- [16. Extension Points (Summary)](#16-extension-points-summary)
- [17. Implementation Plan](#17-implementation-plan)
  - [Phase 0 — Foundations](#phase-0--foundations)
  - [Phase 1 — Client change tracking (Core SDK)](#phase-1--client-change-tracking-core-sdk)
  - [Phase 2 — Server versioning & persistence](#phase-2--server-versioning--persistence)
  - [Phase 3 — Synchronization (Core SDK)](#phase-3--synchronization-core-sdk)
  - [Phase 4 — Conflict detection (Core SDK)](#phase-4--conflict-detection-core-sdk)
  - [Phase 5 — Merging (Core SDK + RCP frontend)](#phase-5--merging-core-sdk--rcp-frontend)
  - [Phase 6 — Security](#phase-6--security)
  - [Phase 7 — History UI, soft-conflict server, mining](#phase-7--history-ui-soft-conflict-server-mining)
  - [Phase 8 — Operations & administration (§13)](#phase-8--operations--administration-13)
  - [Phase 9 — Client frontends beyond RCP (§3.2)](#phase-9--client-frontends-beyond-rcp-32)
  - [Phase 10 — Robustness, scale & compatibility (§14)](#phase-10--robustness-scale--compatibility-14)
  - [Phase 11 — Extension & hardening](#phase-11--extension--hardening)
- [Appendix A — Conflict/Requires Cheat Sheet](#appendix-a--conflictrequires-cheat-sheet)
- [Appendix B — Worked Migration Example (Phase 8 fixture)](#appendix-b--worked-migration-example-phase-8-fixture)

---

## 1. Purpose & Scope

Vellum is a repository to **store, distribute, and collaborate** on EMF-based
entities (models/data). It is an **operation-based Version Control System (VCS)** for
models built on the Eclipse Modeling Framework. Unlike file-based VCS (Git, SVN)
that manage the *textual serialization* of models, Vellum understands the
model **graph structure** and therefore performs change tracking, conflict
detection, and merging on the **model level**. Invalid serializations or dangling
links after a merge cannot occur.

This is a **modernized re-design** ("NG") of the classic EMFStore, retaining the
proven operation-based core but with a cleaner, fully pluggable architecture. It
targets the **classic technology surface**: EMF/Ecore models, Java server and
client, Eclipse RCP for the merge and history UIs.

### 1.1 Features in scope

| Area | Feature |
|------|---------|
| Collaboration | Synchronization of clients with the server (commit / update / sync) |
| Collaboration | Offline capability (optimistic concurrency) |
| Collaboration | Conflict detection of concurrent changes (fine-grained, model level) |
| Collaboration | Interactive merging (operation-based, two-phase) |
| Security | Authentication (pluggable; **LDAP** default) & Authorization (pluggable; **ACL** default) |
| Versioning | Fine-grained history (attribute-level change log) |
| Versioning | Branching |
| Versioning | Differencing / comparison of versions |
| Versioning | History browser |
| Analytics | Repository mining / data extraction |
| Evolution | Model upgrade across metamodel versions (via **Cambium**; §13.4) |
| — | Every strategy (conflict detection, merge, auth) is **extensible & customizable** |

### 1.2 Non-goals

- Not a general file/document VCS; it versions EMF models, not arbitrary files.
- Real-time co-editing (operational transformation on keystrokes) is out of scope;
  synchronization is commit/update-based.
- Eclipse RCP is the **reference editing frontend**; the headless Client Core SDK,
  CLI, and read/admin web console are in scope (§3.2), but **browser-based editing**
  (Tier B, server-hosted edit sessions) is a v1 non-goal — it forgoes offline
  capability and is deferred to a later extension.

### 1.3 Design principles

1. **Operation-based**: changes are *recorded as operations* as they happen — no
   post-mortem differencing needed for change tracking.
2. **Model-level, not text-level**: eliminates the impedance mismatch between flat
   textual VCS and graph-based models; one structural change = one operation, not
   many line changes.
3. **Optimistic by default**: supports offline work and scales in the number of
   clients; conflicts are detected and resolved when they occur.
4. **Conservative correctness**: the conflict detector may over-report (false
   positives allowed) but must **never miss a real conflict** (no false negatives).
5. **Pluggable everything**: conflict detection, merge behavior, authentication,
   authorization, and persistence are strategies replaceable at runtime.

---

## 2. Terminology (Glossary)

| Term | Definition |
|------|------------|
| **Entity / Model** | An EMF (Ecore) model instance — a directed attributed graph. |
| **ModelElement** | A node of the model graph, uniquely identified by a `ModelElementId`, holding attribute values and references to other nodes. |
| **ModelElementId** | Stable unique identifier of a model element (`id: String`). |
| **Feature** | A structural property of an element: an **attribute** (simple value) or a **reference** (link to element(s)). |
| **Project** | The unit of sharing/versioning; a container of model elements. |
| **Operation** | A recorded, reversible transformation of the model (see §4). |
| **ChangePackage** | The ordered list of operations that transform one version into the next, plus admin info (user, timestamp, log message). |
| **Version** | An immutable stored state of a project, identified by a version identifier; a node in the version tree. |
| **Branch** | A named line of versions diverging from a common ancestor. |
| **Snapshot** | A full serialized project state attached to some versions for fast checkout. Its serialized content type embeds the metamodel version (§13.4). |
| **EModelEvolution** | Cambium's declarative record of a model family's version lineage and one-step migrators; the server's versioned-metamodel registry (§13.4). |
| **Migrator** | Cambium's one-step, delta-only transform from one metamodel version to its successor (a `VersionCopier`). |
| **OperationMigrator** | *Designed, not built (§13.5).* The full-fidelity migration component that **would** rewrite stored operations in change packages for one lineage step, reusing the `Migrator`'s delta maps so pre-migration history stays replayable. No implementation exists; §13.4's snapshot upgrade + re-baseline is what runs. |
| **Partition** | A disjoint, containment-based fragment of a model, loaded lazily and evicted under a memory budget (Tessera; §14.4). Inter-partition references are EMF proxies keyed by `ModelElementId`. |
| **BlobStore** | Content-addressed store for large attribute/attachment values, referenced by hash from operations and snapshots (§14.6). |
| **Workspace** | The client-side container of local project copies. |
| **ProjectSpace** | Client-side handle for one shared/checked-out project: local state + pending (uncommitted) operations + base version. |
| **Base version** | The server version a local ProjectSpace was last synchronized to. |
| **Session** | An authenticated connection between a client and the server. |

---

## 3. Architecture Overview

> For a diagnosis-oriented view — the request lifecycles, the per-operation **cost model**, the memory
> model, and the pluggable-**seam** catalog — see [`docs/server-internals.md`](server-internals.md).

Vellum has two deployable components: a **standalone server** (the model
repository) and a **client** (embedded into a modeling application).

```mermaid
graph TB
    subgraph Client["Client (embedded in modeling app)"]
        APP[Modeling Application / Editors]
        CT[Change Tracker<br/>EMF notifications + command stack]
        WS[Workspace / ProjectSpace<br/>local state + pending ops + base version]
        SYNC[Sync Controller<br/>commit / update / sync]
        MRG[Merger + Merge UI]
        HB[History Browser UI]
        API_C[Server Access Layer<br/>client stub]
    end

    subgraph Server["Server (standalone repository)"]
        API_S[Service Interface<br/>projects, versions, sync, history]
        AUTH[Auth Subsystem<br/>AuthN + AuthZ strategies]
        VCS[Versioning Engine<br/>version tree, change packages, snapshots]
        CDM[Conflict/Merge Support<br/>strategies, soft-conflict computation]
        PERS[Persistence<br/>change-package log + snapshots]
        MINE[Repository Mining / Extraction]
    end

    APP --> CT --> WS
    WS <--> SYNC
    SYNC <--> MRG
    SYNC --> API_C
    HB --> API_C
    API_C <-->|Service protocol| API_S
    API_S --> AUTH
    API_S --> VCS
    API_S --> CDM
    VCS --> PERS
    CDM --> VCS
    MINE --> PERS
```

### 3.1 Component responsibilities

**Server**
- **Service Interface** — remote API for sharing/checkout, commit/update/sync,
  history and diff queries. Every call carries a `SessionId` and is guarded by Auth.
- **Auth Subsystem** — authenticates users and authorizes each operation against
  project permissions; both are pluggable strategies.
- **Versioning Engine** — owns the version tree; appends change packages, creates
  branches, materializes any version from snapshots + change packages.
- **Conflict/Merge Support** — hosts the conflict-detection strategy; computes
  server-side soft conflicts (e.g. model-integrity checks) asynchronously.
- **Persistence** — durably stores versions, change packages, and snapshots
  (primary design in §12; DB backend as extension point).
- **Repository Mining** — batch data extraction over the stored history for
  analytics (e.g. reconstructing update events, conflict statistics).

**Client** — the boxed items split into a reusable **Client Core SDK** (headless,
Eclipse-free) and **frontends** built on it (§3.2):
- **Change Tracker** *(core)* — records operations from EMF notifications and groups
  them into composites via the command-stack listener (§5).
- **Workspace / ProjectSpace** *(core)* — holds local project copies, the list of
  pending operations, and the base version per project.
- **Sync Controller** *(core)* — executes commit/update/sync protocols (§7).
- **Merger** *(core)* — drives the two-phase operation-based merge (§9); the
  interactive decision UI is a **frontend** concern, and non-interactive frontends
  supply a `HeadlessMergePolicy` (§3.2) instead.
- **Server Access Layer** *(core)* — the service-protocol client stub.
- **Merge UI / History Browser** *(frontend)* — the RCP presentation of merge
  decisions and of the version tree, branches, change logs, and diffs.

### 3.2 Client core SDK & frontends

The RCP UI is one **frontend**; the reusable asset is the **Client Core SDK**. The
SDK's defining responsibilities — change tracking, ProjectSpace, sync, and
merge/rerecording — require an **EMF runtime on the client**. That constraint sorts
client options into three tiers.

```mermaid
graph TB
    subgraph CoreSDK["Client Core SDK — headless, Eclipse-free, EMF runtime"]
      CT[Change Tracker] ; WS[Workspace / ProjectSpace]
      SC[Sync Controller] ; MG[Merger + HeadlessMergePolicy]
      SA[Server Access Layer]
    end
    subgraph TierA["Tier A — full editing clients (JVM + EMF)"]
      RCP[Eclipse RCP UI<br/>reference frontend]
      CLI[CLI client]
      IDE[Other JVM IDE integrations]
      BOT[Automation / CI / bots]
    end
    subgraph TierB["Tier B — thin / remote-model clients"]
      WEBED[Web editor<br/>server-hosted EMF session]
    end
    subgraph TierC["Tier C — read / query / admin clients"]
      WEBCON[Web console: history, diff, admin]
      REST[REST clients — any language]
      VIEW[Mobile / read-only viewers]
    end
    TierA --> CoreSDK
    TierB -. gateway .-> GW[REST/JSON Gateway] --> CoreSDK
    TierC -. query / admin API .-> GW
```

| Client | Tier / capability | Offline | Notes |
|--------|-------------------|---------|-------|
| **Headless client SDK** (pure-Java library) | A — full edit, programmatic | Yes | The foundation the RCP UI and all other clients sit on; must be **Eclipse-free** so it embeds in any JVM app or server job. |
| **CLI client** | A — full edit, scriptable | Yes | share/checkout/commit/update/sync/history/branch for automation & CI; uses a `HeadlessMergePolicy` (no interactive merge). |
| **Other JVM IDE integrations** | A — full edit | Yes | Reuse the SDK; only the UI layer differs. |
| **Automation / CI / bots** | A — full edit, non-interactive | Yes | Generate-and-commit, CI conflict/validation checks, migration runners. |
| **Web editing client** | B — full edit, model server-side | No | Editing/change-tracking in a **server-hosted EMF session**; browser is a view (GLSP/EMF.cloud style). Needs the gateway; **no offline**. |
| **Web console** | C — read + admin | No | Read-only over the query API (§6.3) + `AdminService` (§13.1). |
| **REST clients / language bindings** | C — read / query / mining / admin | No | Non-JVM clients can't track model changes locally → scoped to history, diff, mining (§11), administration; **not editing**. |
| **Mobile / read-only viewers** | C — review | No | Browse history, review diffs, approve. |

Cross-cutting:
- **Core-vs-frontend split** is the key structural choice: RCP, CLI, IDEs, and bots
  are thin frontends over one SDK.
- **`HeadlessMergePolicy`** (extension point, §16) lets non-interactive clients
  resolve conflicts without a UI — e.g. *abort on hard conflict*,
  *prefer-local/prefer-incoming*, or a supplied resolver — reusing the §8/§9 engine.
- **REST/JSON gateway** over the §3 service interface enables Tiers B/C (non-JVM,
  browser); it is the transport extension point noted in §16.
- **EMF runtime = offline boundary**: only Tier A gets true offline capability
  (§7.4); Tiers B/C are connectivity-dependent by construction.

---

## 4. Domain Model

### 4.1 Model & element model

A model is a **directed attributed graph** with exactly one spanning tree defined
by *containment* edges; the containment-tree constraint must hold at all times
(no dangling/orphaned elements, no containment cycles).

- `∈` (element operator): is element `e` in model `m`?
- `sub(e)`: elements directly contained in `e`.
- `sub*(e)`: all elements in `e`'s containment subtree.

**`ModelElementId` generation.** Each element gets a stable id at creation that is
**globally unique, immutable, and client-assignable offline** (so elements created
without a server connection already have final ids). The default scheme is a
**random UUID**, which satisfies all three properties without coordination. Ids are
**never reused or reassigned** — they persist across commits, checkouts, partitions
(§14.4), and metamodel migrations (§13). Where an evolution step must *derive* a new
element's id deterministically (e.g. extract-class, Appendix B), it is computed from
an existing element's id by a documented, reproducible rule so all parties mint the
same id.

### 4.2 Operation taxonomy

Every change is an `Operation` referring to exactly **one** `ModelElement` (by
`ModelElementId`). Operations are the atomic units of history, conflict detection,
and merging. Two contracts every operation implements:

- `apply(project)` — transform the project.
- `reverse(): Operation` — produce the inverse operation. Reverse is deterministic
  (`(o⁻¹)⁻¹ = o`) and cancels (`(m + o) + o⁻¹ = m`).
- `canonize()` — normalize the operation (see §5.3).

```mermaid
classDiagram
    class AbstractOperation {
        +apply(project) void
        +reverse() AbstractOperation
        +canonize() void
    }
    class CompositeOperation {
        +subOperations : List~AbstractOperation~
    }
    class CreateDeleteOperation {
        +isDelete : boolean
        +element : ModelElement
    }
    class FeatureOperation {
        +featureName : String
    }
    class AttributeOperation {
        +oldValue : simpleType
        +newValue : simpleType
    }
    class ReferenceOperation {
        +bidirectional : boolean
        +oppositeFeature : String
    }
    class SingleReferenceOperation {
        +oldValue : ModelElementId
        +newValue : ModelElementId
    }
    class MultiReferenceOperation {
        +isAdd : boolean
        +index : int
        +values : List~ModelElementId~
    }
    class MReferenceMoveOperation {
        +oldIndex : int
        +newIndex : int
        +values : List~ModelElementId~
    }
    class ModelElement {
        +id : ModelElementId
    }
    class ModelElementId {
        +id : String
    }

    AbstractOperation <|-- CompositeOperation
    AbstractOperation <|-- CreateDeleteOperation
    AbstractOperation <|-- FeatureOperation
    FeatureOperation <|-- AttributeOperation
    FeatureOperation <|-- ReferenceOperation
    ReferenceOperation <|-- SingleReferenceOperation
    ReferenceOperation <|-- MultiReferenceOperation
    MultiReferenceOperation <|-- MReferenceMoveOperation
    ModelElement "1" --> "*" ModelElementId : refers to
```

Operation classes and semantics:

| Operation | Meaning |
|-----------|---------|
| **CreateDeleteOperation** (`isDelete=false`) | Creates an element together with its containment subtree; the created element is embedded in the operation. |
| **CreateDeleteOperation** (`isDelete=true`) | Deletes an element together with its contents; the deleted element is embedded (so it is reversible). |
| **AttributeOperation** | Sets an attribute feature from `oldValue` to `newValue`. |
| **SingleReferenceOperation** | Sets a single-valued reference from `oldValue` to `newValue`. |
| **MultiReferenceOperation** | Adds (`isAdd=true`) or removes (`isAdd=false`) one or more referenced elements (`values`) at `index` in a multi-valued reference. |
| **MReferenceMoveOperation** | Moves a referenced element from `oldIndex` to `newIndex` in an ordered multi-valued reference. |
| **CompositeOperation** | Groups related sub-operations into one semantic unit (e.g. a refactoring). Atomic for conflict/merge purposes. |

`subOps(co)` yields directly contained operations; `subOps*(co)` yields all,
including nested composites.

### 4.3 Version model

The repository history is a **tree of versions with revision links**. Each version
holds a `ChangePackage` (the operations that produced it from its predecessor) and
**may** hold a full-state `Snapshot`. Any version is materialized by taking the
nearest ancestor snapshot and applying the intervening change packages.

```mermaid
classDiagram
    class Repository {
        +projects : List~ProjectHistory~
    }
    class ProjectHistory {
        +branches : List~Branch~
        +rootVersion : Version
    }
    class Branch {
        +name : String
        +head : Version
    }
    class Version {
        +identifier : VersionId
        +branch : String
        +previous : Version
        +next : List~Version~
        +mergedFrom : Version
    }
    class ChangePackage {
        +operations : List~AbstractOperation~
        +logMessage : LogMessage
    }
    class LogMessage {
        +author : String
        +timestamp : DateTime
        +message : String
    }
    class Snapshot {
        +projectState : SerializedProject
    }

    Repository "1" --> "*" ProjectHistory
    ProjectHistory "1" --> "*" Branch
    ProjectHistory "1" --> "*" Version
    Version "1" --> "1" ChangePackage
    Version "1" --> "0..1" Snapshot
    ChangePackage "1" --> "1" LogMessage
    Version --> Version : previous / next / mergedFrom
```

A `ChangePackage` also records **accounting information** (author, timestamp, log
message) — this is the fine-grained, attribute-level change log surfaced by the
history browser and used by repository mining. The log message is the *client's*: its
`author` is whatever the committing client wrote, and a client library may write its
own name there. Its `timestamp` is the client's too when it sends one; for a client that
sends none, as the browser client does, the server records its own time. It is null only for
a version stored without one before the server did so. **Who committed** is the server's statement instead: each version
records the username of the session the server authenticated for it
(`versions.committed_by`, schema V18), beside the version and not in its blob, and a
history row reports it as `VersionSummary.committedBy` (`"committedBy"` in the JSON
route's rows). A share records the sharer, a commit the committer, a migration's
re-baseline the operator who ran it; an import keeps the exporting server's record and
does not name the importer. The first record wins, so an idempotent retry cannot
re-attribute a version. Null means unknown — a version from before the record, or
written through an unauthenticated in-process embedding — never the log's author.

---

## 5. Change Tracking (Client)

### 5.1 Recording via EMF notifications

The Change Tracker registers as an EMF **adapter/notification** listener on the
project's contents. Each EMF `Notification` (set attribute, add/remove reference,
create/delete containment) is translated into the corresponding primitive
operation and appended to the ProjectSpace's pending-operation list.

### 5.2 Detecting composites via the command stack

To capture *semantic* groupings (refactorings, higher-level editor commands), the
tracker registers as a **command-stack listener**, following the command pattern.
All primitive operations recorded during the execution of one editor command are
wrapped into a single `CompositeOperation`. This decouples Vellum from the
modeling tool — no editor-specific code is required.

This command-stack approach is the composite boundary for the **default**
`NotificationChangeRecorder`; the opt-in `TransactionalChangeRecorder` uses the
transaction boundary instead (see §5.4).

```mermaid
sequenceDiagram
    participant Editor
    participant CmdStack as Command Stack
    participant Tracker as Change Tracker
    participant PS as ProjectSpace (pending ops)

    Editor->>CmdStack: execute(command)
    CmdStack-->>Tracker: commandStackChanged (start)
    activate Tracker
    CmdStack->>Editor: run command body
    Editor-->>Tracker: EMF Notification (set attr)
    Tracker->>Tracker: record AttributeOperation
    Editor-->>Tracker: EMF Notification (add ref)
    Tracker->>Tracker: record MultiReferenceOperation
    CmdStack-->>Tracker: commandStackChanged (end)
    Tracker->>PS: append CompositeOperation(recorded ops)
    deactivate Tracker
```

### 5.3 Canonization

Before storage/comparison, operation lists are **canonized**: redundant or
inverse-adjacent operations are simplified (e.g. set A→B then B→C becomes A→C;
create-then-delete of the same element collapses). Canonization reduces history
noise and the number of spurious conflicts.

### 5.4 Change-recording backends

The mechanism that turns model edits into operations is a **pluggable backend**
(consistent with §1.3), not a fixed choice. Two are specified.

```
interface ChangeRecorder {
    install(editingDomain, projectSpace)   // begin recording into projectSpace.pendingOps
    uninstall()
}
```

Both backends emit `CompositeOperation`s into the ProjectSpace pending list; they
differ in *how* changes are observed and *where* the composite boundary lies.

**`NotificationChangeRecorder` (default).** Adapter-based, per-notification
recording (§5.1) with the command-stack listener for composites (§5.2). Minimal
host requirements — works with any EMF `EditingDomain`, or none. Preserves the
decoupling goal: no assumption about the host's editing infrastructure.

**`TransactionalChangeRecorder` (opt-in).** Uses **EMF Transaction**
(`org.eclipse.emf.transaction`): the host's `ResourceSet` is managed by a
`TransactionalEditingDomain`, and the recorder registers a `ResourceSetListener`.
Changes are recorded from **batched notifications delivered at transaction
boundaries** rather than one-by-one.

```mermaid
sequenceDiagram
    participant Editor
    participant TED as TransactionalEditingDomain
    participant Rec as TransactionalChangeRecorder
    participant PS as ProjectSpace (pending ops)

    Editor->>TED: begin write transaction
    Editor->>TED: mutate model (n changes)
    TED-->>Rec: transactionAboutToCommit(event)
    Rec->>Rec: run local integrity checks (§8.5)<br/>optional trigger command
    alt commit
        TED-->>Rec: resourceSetChanged(event.getNotifications())
        Rec->>Rec: canonize batch (§5.3)
        Rec->>PS: append CompositeOperation(batch)
    else rollback
        Note over Rec,PS: no notifications delivered → nothing recorded
    end
```

Properties this backend adds:

| Property | Benefit |
|----------|---------|
| **Transaction = composite** | Replaces the command-stack listener with a more precise boundary; nested transactions map to nested composites. |
| **Batched notifications** | One delivery per transaction; the whole batch is canonized (§5.3) at once — cheaper on large edits/imports. |
| **Rollback safety** | Aborted edits deliver no notifications, so nothing is recorded — no record-then-reverse cleanup. |
| **Consistent post-state** | The batch includes cascaded/inverse-reference updates; the containment-tree invariant (§4.1) holds at the boundary. |
| **Isolation** | Write-transaction locking gives a defined boundary for **rerecording** (§9.2) and `update` apply (§7.2), which must run inside a write transaction. |
| **Pre-commit integrity** | `transactionAboutToCommit` can evaluate model-integrity (soft) conflicts (§8.5) locally at edit time, not only server-side. |

**Host precondition & trade-off.** This backend requires the host to use a
`TransactionalEditingDomain` and to perform model writes **only inside
transactions** (unprotected writes throw). That increases coupling to a specific
EMF stack, which is why it is **opt-in** and the notification recorder remains the
default. A `NotificationFilter` scopes recording to model resources and
non-transient features.

**The four backends at a glance.** Beyond the two specified above, the Client
Core SDK ships two more over the same `ChangeRecorder` SPI — the command-stack
recorder of §5.2 and a metamodel-agnostic `ApiChangeRecorder` for headless,
EMF-free hosts. All four emit `CompositeOperation`s into the same ProjectSpace
pending list and differ only in *how* edits are observed and *where* the
composite boundary falls. The three notification-based backends share one
`NotificationTranslator` (SET/UNSET, multi-reference ordering, cascading
containment deletes); the API recorder mutates and records in one step.

```mermaid
flowchart TB
    subgraph API["ApiChangeRecorder · explicit · EMF-free"]
        direction TB
        A1["edit via<br/>editing API"] --> A2["mutate + record<br/>in one step"] --> A3["explicit bracket:<br/>beginComposite / endComposite"]
    end
    subgraph NOT["NotificationChangeRecorder · default"]
        direction TB
        N1["live EMF<br/>model edit"] --> N2["EContentAdapter<br/>one op per notification"] --> N3["explicit bracket<br/>for composites"]
    end
    subgraph CMD["CommandStackChangeRecorder · §5.2"]
        direction TB
        C1["execute(command)"] --> C2["commandStackChanged<br/>start / end"] --> C3["one composite<br/>per command"]
    end
    subgraph TXN["TransactionalChangeRecorder · opt-in"]
        direction TB
        T1["write transaction<br/>(n edits)"] --> T2["ResourceSetListener<br/>batched net change"] --> T3["one composite<br/>per transaction"]
    end

    A3 --> PS
    N3 --> PS
    C3 --> PS
    T3 --> PS
    PS(["ProjectSpace — pending CompositeOperations → commit"])

    NT["NotificationTranslator<br/>SET·UNSET · multi-ref order · cascading deletes"]
    NT -. shared .-> N2
    NT -. shared .-> C2
    NT -. shared .-> T2
```

The three that observe EMF differ in the composite boundary — per notification,
per command, per transaction — while the API recorder needs no observer at all.
All replay to the same operations; they trade transparency, host coupling, and
how much intra-boundary churn each collapses.

---

## 6. Repository & Versioning (Server)

### 6.1 Project lifecycle

```mermaid
stateDiagram-v2
    [*] --> LocalOnly : new project (client)
    LocalOnly --> Shared : share() → creates ProjectHistory v0 on server
    Shared --> CheckedOut : checkout() by another client
    Shared --> Shared : commit / update / sync
    CheckedOut --> CheckedOut : commit / update / sync
    Shared --> [*] : delete (authorized)
```

- **Share** — a client pushes a local project to the server, creating a new
  `ProjectHistory` with an initial version (v0, with a snapshot). If the project id was used before
  and its project deleted, the numbers go on from there instead: no version number is given twice under one id.
- **Checkout** — a client pulls a project at a chosen version into a new
  ProjectSpace (base version = checked-out version).

### 6.2 Version tree, branches, snapshots

- Every commit creates a **new version** whose `previous` link points at the
  commit's base version; the branch head advances.
- A **branch** is created by committing against a non-head base version with a new
  branch name; `mergedFrom` links record cross-branch merges. A merge brings in what the
  other branch did since the two last met, counting earlier merges in either direction.
- **Snapshot policy**: v0 always has a snapshot; thereafter a snapshot is written
  every *N* versions (configurable) and on branch creation. Materializing a version
  walks back to the nearest snapshot and replays change packages forward. This
  bounds checkout cost while keeping storage compact.

### 6.3 History & differencing API

The server exposes read queries (all authorized):

| Query | Result |
|-------|--------|
| `getHistory(project, range/branch)` | Ordered versions + log messages (change log). |
| `resolveVersion(project, versionSpec)` | Materialized project state at a version. |
| `getChanges(project, from, to)` | Change package(s) between two versions = the diff. |
| `getBranches(project)` | Branch structure of the project history. |

Differencing is **free**: because changes are recorded as operations, the diff
between two versions is simply the concatenation (and canonization) of the change
packages on the path between them — no state comparison required. The history
browser renders this tree, its branches, and per-version change logs.

---

## 7. Synchronization Protocols

Three operations synchronize a ProjectSpace with the server. `commit` and `update`
use **optimistic concurrency**; `sync` uses **pessimistic locking**.

### 7.1 Commit (optimistic)

Push local pending operations to the server as a new version.

```mermaid
sequenceDiagram
    participant C as Client (ProjectSpace)
    participant S as Server (Versioning)

    C->>S: commit(project, baseVersion, changePackage, logMessage)
    alt baseVersion == branch head
        S->>S: append version, advance head
        S-->>C: newVersion
        C->>C: base := newVersion, clear pending ops
    else base is stale (others committed)
        S-->>C: REJECT (head moved)
        Note over C: client must update() first
    end
```

Commit succeeds only if the ProjectSpace's base version is still the branch head.
If other clients committed in the meantime, the commit is **rejected** and the
client must `update` (and possibly merge) first. No locking is held.

### 7.2 Update (optimistic, with conflict detection)

Pull remote change packages committed since the base version and integrate them.

```mermaid
flowchart TD
    A[update: fetch change packages base..head from server] --> B{local pending ops?}
    B -- no --> C[apply incoming ops to local state]
    C --> D[base := head] --> Z[done]
    B -- yes --> E[run Conflict Detector<br/>incoming ops vs local pending ops]
    E --> F{hard conflicts?}
    F -- no --> G[apply incoming ops<br/>local pending ops kept] --> D
    F -- yes --> H[invoke Merger — §9] --> I[rerecord merged ops on local workspace]
    I --> D
```

If the local workspace has no pending changes, incoming operations are simply
applied (conditional associativity guarantees a consistent result regardless of
serialization for non-conflicting ops). If there are pending changes, conflict
detection runs between the **incoming** and **local pending** operation lists; hard
conflicts trigger interactive merging.

### 7.3 Sync (locked update + commit)

`sync` combines update and commit atomically, holding a **project lock** for the
duration so no other client can interleave a commit. It is offered for workflows
that require a guaranteed round-trip without a rejection/retry loop.

```mermaid
sequenceDiagram
    participant C as Client
    participant S as Server

    C->>S: acquireLock(project)
    S-->>C: lock granted
    C->>S: update() (fetch base..head)
    C->>C: detect conflicts + merge locally if needed
    C->>S: commit(mergeResult)
    S-->>C: newVersion
    C->>S: releaseLock(project)
```

The lock is scoped to the project and released on completion or timeout. Because
`commit`/`update` remain lock-free, `sync` is an opt-in, not the default path.

### 7.4 Offline capability

A ProjectSpace works fully offline: operations are recorded locally into the
pending list against the last known base version. On reconnect the client runs
`update` (integrating others' work, merging if needed) then `commit`. This mirrors
distributed VCS workflows but operates on the model, not on files.

---

## 8. Conflict Detection

Conflict detection determines whether two sets of changes interfere. Two operations
**conflict** if the result of applying both depends on their serialization order,
or if applying one renders the other meaningless. Detection is performed on the
**attribute and reference level** of model elements.

### 8.1 Formal relations

Two relations underpin detection and merging (from the operation algebra):

**`conflicts` (`!`)** — symmetric:

| Property | Statement |
|----------|-----------|
| Symmetry | `o ! p ⇒ p ! o` |
| Non-commutability | `∃m: (m+o)+p ≠ (m+p)+o ⇒ o ! p` |
| Non-applicability | `∃m: m+p ≠ m ∧ (m+o)+p = m+o ⇒ o ! p` |
| Composition | `o ! p ∧ o ∈ subOps*(co) ⇒ co ! p` |
| Conditional associativity | `¬(o ! p) ⇒ (m+o)+p = (m+p)+o` |

**`requires` (`≻`)** — asymmetric, transitive: `p ≻ o` means `o` needs `p`.

| Property | Statement |
|----------|-----------|
| Asymmetry | `o ≻ p ⇒ ¬(p ≻ o)` (hence `¬(o ≻ o)`) |
| Transitivity | `o ≻ p ∧ p ≻ q ⇒ o ≻ q` |
| Non-applicability | `∃m: (m+o)+p ≠ m+o ∧ m+p = m ⇒ o ≻ p` |
| Create requirement | `c(e) ≻ o(e)` — any op on `e` requires `e`'s creation |
| Composition | `o ≻ p ∧ p ∈ subOps*(co) ⇒ o ≻ co` |

Merging needs `requires` because operations cannot simply be discarded: an op that
requires another must not be accepted without it.

### 8.2 Conservative approximation

Computing the exact relations for every operation pair is too expensive. The
implemented operators `!!` (conflicts) and `≻≻` (requires) are **conservative
approximations**:

```
o !  p  ⇒  o !! p        (no false negatives; false positives tolerated)
o ≻  p  ⇒  o ≻≻ p
```

The detector may raise a conflict where none strictly exists, but must never miss a
real one.

### 8.3 Strategy pattern (pluggable)

Conflict detection is a **strategy** selected at runtime, so users can supply
custom behavior.

```mermaid
classDiagram
    class ConflictDetector {
        +conflicts(a, b) int
        +requires(a, b) int
    }
    class ConflictDetectionStrategy {
        <<interface>>
        +conflicts(a, b) int
        +requires(a, b) int
    }
    class AlwaysTrueConflictStrategy
    class FineGrainedConflictStrategy
    class CustomConflictStrategy

    ConflictDetector o--> ConflictDetectionStrategy : configured with
    ConflictDetectionStrategy <|.. AlwaysTrueConflictStrategy
    ConflictDetectionStrategy <|.. FineGrainedConflictStrategy
    ConflictDetectionStrategy <|.. CustomConflictStrategy
```

- **AlwaysTrueConflictStrategy** — the safest baseline: everything conflicts. Correct but
  maximally coarse.
- **FineGrainedConflictStrategy** — the shipped default (§8.4); operates on attribute and
  reference level.
- Methods return an **int severity level** (§8.5), not a boolean.

### 8.4 Fine-grained strategy (default) — pseudo-code

```
function conflicts(a, b):
    if a is Composite:  return max over sub in subOps*(a) of conflicts(sub, b)
    if b is Composite:  return max over sub in subOps*(b) of conflicts(a, sub)

    # delete vs any op touching the same element
    if a is CreateDelete and a.isDelete and b refersTo(a.element):  return HARD
    if b is CreateDelete and b.isDelete and a refersTo(b.element):  return HARD

    if not sameElement(a, b) or not sameFeature(a, b):  return NONE

    # single-valued feature: different target ⇒ hard conflict
    if a,b are (SingleReference | Attribute):
        return HARD if a.newValue != b.newValue else NONE

    # multi-valued reference: consult severity tables (§8.5)
    if a,b are (MultiReference | MReferenceMove):
        return referenceConflictSeverity(a, b)     # HARD | SOFT | NONE

    return NONE

function requires(a, b):
    # any op on an element requires that element's creation
    if b is CreateDelete and not b.isDelete and a refersTo(b.element):  return true
    # add(x) later removed by remove(x) with overlapping values
    if a is MultiReference and not a.isAdd and b is MultiReference and b.isAdd
       and intersect(a.values, b.values) not empty:  return true
    if a is Composite:  return any sub in subOps*(a): requires(sub, b)
    if b is Composite:  return any sub in subOps*(b): requires(a, b_sub)
    return false
```

`refersTo(element)` is true if the op changes one of the element's attributes/
references, or names the element's id as a value in a reference operation.

### 8.5 Severity levels: hard vs soft

Every raised conflict has a severity; only **hard** conflicts require user
interaction, **soft** conflicts are auto-merged with a warning. This minimizes
user decisions.

- **Hard conflict** — both changes cannot coexist without losing one's intent
  (e.g. *delete element* vs *change its attribute*; *add x* vs *remove x*).
- **Soft conflict** — both changes can be incorporated; only a secondary property
  (e.g. reference ordering) is serialization-dependent, or a meta-model integrity
  constraint may be violated.

The relations partition accordingly: `≻ = ≻⁺ ⊎ ≻⁻` and `! = !⁺ ⊎ !⁻` (hard/soft),
with the same conservative-approximation guarantee per partition.

Two soft-conflict families are supported:

1. **Reference-index conflicts** — multi-valued reference changes that differ only
   in resulting order. Severity per the paper's tables:

   *Same referenced element `x` on both sides:*

   |            | add x | remove x | move x |
   |------------|:-----:|:--------:|:------:|
   | **add x**    | soft | **hard** | soft |
   | **remove x** | **hard** | — | — |
   | **move x**   | soft | — | soft |

   *Different referenced elements `x` (one side) and `y` (other side):*

   |            | add x | remove x | move x |
   |------------|:-----:|:--------:|:------:|
   | **add y**    | soft | soft | soft |
   | **remove y** | soft | — | soft |
   | **move y**   | soft | soft | soft |

   (— = no conflict; result is order-independent.)

2. **Model-integrity conflicts** — violations of meta-model constraints (e.g.
   acyclic hierarchies) detected via the **EMF Validation framework**. These are
   global and expensive, need no direct user interaction, and are therefore
   computed **server-side, asynchronously** at configurable intervals (build-server
   style) and surfaced as warnings.

---

## 9. Interactive Merging

When hard conflicts exist, changes are reconciled by **operation-based merging**,
which differs fundamentally from textual merging (RCS/CVS/SVN). It has two phases.

### 9.1 Phase 1 — Decisions

The merger builds a set of **decisions** from the conflict-detection result. Each
decision is a pair of operation sets:

- **local set** — the developer's own not-yet-committed operations,
- **incoming set** — operations already committed by others,

constructed (via the `conflicts`/`requires` transitive closures) so that **at least
one operation in one set can only be accepted if the operations of the other set
are rejected**. The user resolves each decision by choosing which side to keep.

```mermaid
flowchart TD
    A[Conflict Detector: conflicts + requires closures] --> B[Group into Decisions<br/>local set ⟷ incoming set]
    B --> C{for each decision}
    C --> D[User picks: accept local / accept incoming]
    D --> E[Collect accepted ops<br/>+ their required ops]
    E --> F[Merged operation list]
    F --> G[Phase 2: Rerecording]
```

### 9.2 Phase 2 — Rerecording

The merged operation list is **re-applied on the local workspace**. This yields two
properties:

1. The local model now reflects the full merge result.
2. Operations are **executed again in the new context** — semantic operations may
   behave differently than when first recorded. For example, a recorded refactoring
   may now apply to *more* model elements than it originally did. Rerecording
   captures that context-dependent effect, which naive replay of the raw operations
   would miss.

**Where the model's structure is known, versions are merged instead.** A live EMF model says what each of its references is, and a
project with a conformance schema does for a client without EMF. The merger then works out the base, the local and the incoming
version from the operations, merges them property by property, and records what turns the incoming version into the
result as the new pending operations. A change that loses gives the base value back; changes that need each other are decided
together. Decisions still name operations, so §9.1 and the merge UI are the same. A project whose structure is unknown, or that has
conflict rules of its own written against operations, is merged as described above
([design note](design/merging-states-instead-of-edits.md) §9).

### 9.3 Merge UI & extensibility

The Eclipse RCP client ships a **merge UI** that presents decisions and lets the
user choose per decision, then triggers rerecording. Merge behavior is driven by
the pluggable conflict-detection strategy, so custom strategies change what
decisions are produced without changing the UI.

```mermaid
sequenceDiagram
    participant U as User
    participant M as Merger
    participant CD as ConflictDetectionStrategy
    participant WS as Local Workspace

    M->>CD: detect conflicts (incoming vs local)
    CD-->>M: conflicts + requires closures
    M->>M: build decisions
    loop each hard decision
        M->>U: present decision (local vs incoming)
        U-->>M: choose side
    end
    M->>M: assemble merged op list (+ required ops)
    M->>WS: rerecord (re-apply) merged ops
    WS-->>M: merged local state
```

---

## 10. Authentication & Authorization

Both are **pluggable strategies**; the shipped defaults are **LDAP** (authn) and
**ACL** (authz), consistent with the extensibility theme.

```mermaid
classDiagram
    class AuthenticationStrategy {
        <<interface>>
        +login(credentials) Session
        +logout(session) void
    }
    class LDAPAuthentication
    class CustomAuthentication
    class AuthorizationStrategy {
        <<interface>>
        +checkAccess(session, project, action) void
    }
    class ACLAuthorization
    class CustomAuthorization

    AuthenticationStrategy <|.. LDAPAuthentication
    AuthenticationStrategy <|.. CustomAuthentication
    AuthorizationStrategy <|.. ACLAuthorization
    AuthorizationStrategy <|.. CustomAuthorization
```

- **Authentication** — `login` verifies credentials and returns a `Session`
  (carried as `SessionId` on every subsequent call). LDAP is the default backend.
- **Authorization** — every service call resolves to a `(session, project, action)`
  triple checked by the strategy. The default ACL model assigns per-project
  permissions to users/groups:

  | Action | Requires |
  |--------|----------|
  | read / checkout / history / diff | READER |
  | commit / update / sync | WRITER |
  | share / delete / manage permissions | ADMIN |

- Permissions are stored server-side and administered by project admins.

---

## 11. Repository Mining / Data Extraction

Because the full operation history is retained, the server supports **batch mining**
over stored change packages for analytics. A key derived artifact is the
**update event**: a client update records its base and target versions, letting the
miner reconstruct, for any commit, the incoming changes it was merged against.

```mermaid
graph LR
    v4 --> v5 --> v6 --> v7 --> v8
    subgraph cp[Change Packages]
      c5[5to6] ; c6[6to7] ; c7[7to8]
    end
    UE[UpdateEvent<br/>base=v5, target=v7] -.contained in.-> v8
    UE -->|incoming: 5to6 + 6to7| ANALYSIS
    v8 -->|local: 7to8| ANALYSIS[Conflict / metric analysis]
```

Mining runs post-mortem in a batch fashion and can, for example, replay any
conflict-detection strategy across history to measure conflicting-commit ratios and
conflict sizes — the methodology used to validate the fine-grained strategy.

---

## 12. Persistence

**Primary design — change-package log + snapshots.** The server stores, per
project history:

- an append-only ordered log of **change packages** (one per version) with their
  log messages, and
- **full-state snapshots** at v0, every *N* versions, and at branch points.

Any version is materialized by loading the nearest ancestor snapshot and replaying
change packages forward. This keeps storage compact, makes commits cheap (append
only), and bounds checkout/resolve cost via snapshot spacing. Snapshot loading
routes through Cambium's `UpgradingResourceSet` (§13.4), so a snapshot serialized
against an older metamodel version is transparently upgraded to the current version
on resolve/checkout.

**Extension point — database-backed store.** The persistence layer is an interface;
an alternative implementation may store versions, change packages, and operations
in a relational or document **database**. This benefits queryability and the
repository-mining feature (indexed queries over operations/authors/time) at the
cost of a schema mapping. The versioning engine depends only on the persistence
interface, so the backend is swappable.

```mermaid
classDiagram
    class PersistenceProvider {
        <<interface>>
        +append(version, changePackage) void
        +writeSnapshot(version, state) void
        +load(versionId) Version
        +resolveState(versionId) Project
        +query(criteria) Result
    }
    class FileChangePackageStore
    class DatabaseStore
    PersistenceProvider <|.. FileChangePackageStore
    PersistenceProvider <|.. DatabaseStore
    note for FileChangePackageStore "Primary: change-package log + periodic snapshots"
    note for DatabaseStore "Extension: relational/document DB for mining & queries"
```

**Middle tier — snapshot cache.** A byte-backed store re-reads and re-decodes every version on each
`resolve` / `getChanges` / `history`, so a `CachingPersistenceProvider` decorator sits between the
versioning engine and the store, serving decoded versions from a `SnapshotCache` (an SPI; the default is a
**size-weighted LRU with a byte budget** — the right knob given snapshot sizes vary ~45× across models). It
is the missing middle between the two provider extremes: the in-memory provider keeps the whole history
resident (heap grows with history), the database provider keeps nothing resident (a decode per read), and
the cache keeps a **bounded hot set** — the store's flat baseline heap plus the working set. Correctness is
free from the append-only model: a cached version is **never stale** while its project exists, so eviction is
purely for memory (never coherence), and the nodes of a fleet send each other no invalidations. A project's id
can be used again after a deletion, and the version ids can then be the same if an older node deleted it: each node reads the project's
`projects.incarnation` (schema V20, a random token) at the start of an operation, and drops what it remembers when
the token has changed. Sharing a cached version is safe because `resolve` reads `snapshot().state()`, which copies
per call. Because cached versions are **decoded (plaintext) in heap**, caching is togglable per project, so
an **encryption-sensitive tenant can opt out** — its versions bypass the cache and keep decoded state only
for a resolve's transient lifetime. A hot-head resolve is ~9× faster cached than raw JDBC (§14.9), and the cache's **hit ratio** and
residency export through `PerformanceMetrics` (§13.3.1) as the signal for sizing the budget against the
working set, and the budget is **resizable at runtime** (`resize` — shrinking evicts LRU-first to fit), so
an operator retunes it from those signals without a restart. An optional **reuse-distance histogram** (weighted, bucketed relative to the budget, with a
cold bucket for never-reused accesses) collapses the "is a low hit ratio a thrash or a no-reuse workload?"
question into one distribution: mass just above the budget means a bigger cache would help; a dominant cold
bucket means the workload has no reuse to capture and the cache cannot help at any size. The operator's
view — sizing, runtime retuning, the diagnostic runbook, and the per-tenant opt-out — is in
[`docs/snapshot-cache.md`](snapshot-cache.md).

---

## 13. Operations & Administration

Running and managing the repository is a first-class concern. Three principles
apply throughout: **delegate where possible** (identity lives in LDAP, §10),
**expose administration as an authorized, pluggable service** rather than a
separate god-mode, and **audit every privileged action**.

### 13.1 Administration architecture

Administration is an `ADMIN`-gated service surface (§10) reachable through three
tiers: a boot-time **config file** (restart-only settings), an **`AdminService`
API** exposed via both a **CLI** and a **console UI**, and **delegation** to
external systems (LDAP, backup/monitoring tooling). Every `AdminService` call is
recorded in an append-only **audit log**.

```mermaid
graph TB
    subgraph Interfaces
      CFG[Config file<br/>restart-only settings]
      CLI[Admin CLI]
      CON[Admin Console UI]
    end
    subgraph AdminService["AdminService — ADMIN-gated, audited"]
      PROJ[Project admin]
      ACL[Access-control admin]
      HIST[History / branch / retention]
      OPS[Ops: sessions, locks, snapshots, backup]
      MIG[Metamodel evolution / migration]
    end
    AUD[(Audit log<br/>append-only)]
    LDAP[(LDAP / external tooling)]
    CFG --> AdminService
    CLI --> AdminService
    CON --> AdminService
    AdminService --> AUD
    AdminService --> VCS[Versioning Engine]
    AdminService --> PERS[Persistence]
    AdminService --> AUTHZ[Authorization strategy]
    AdminService -. delegate .-> LDAP
```

Two operator roles are distinguished: **project-admin** (`ADMIN` on a project —
manage its ACLs, branches, retention) and a higher **server-operator** role for
server lifecycle, configuration, and cross-project maintenance.

### 13.2 Administrative features (content, access, history)

| Feature | Options | Considerations |
|---------|---------|----------------|
| **Project administration** | Create / rename / delete / list; per-project metadata | Delete is destructive → prefer **soft-delete + retention window**; requires project lock; audited. |
| **Access-control administration** | Assign ACL roles per project (reader/writer/admin, §10); map to LDAP groups | Group-based vs per-user grants; effective-permission preview; when changes take effect (next session vs immediate). |
| **User / group management** | (a) delegate fully to LDAP; (b) internal store; (c) hybrid (LDAP identity + internal roles) | Recommend (a)/(c) — don't reinvent identity; internal store only for roles LDAP can't express. |
| **History / branch administration** | List / rename / delete branches; tag versions; set **retention policy** | Pruning versions must not orphan `previous`/`mergedFrom` links — prune from branch tips or re-snapshot then truncate. |
| **Import / export** | Dump / load a project (state + history) | Portable format = change-package log + snapshots; preserve version-tree fidelity on re-import. |
| **Quotas** | Per-user / per-project storage or version-count limits | Enforced at commit; needs storage accounting from persistence. |

Retention and quota behavior are pluggable policies (`RetentionPolicy`,
`QuotaPolicy`).

### 13.3 Operational features (running the server)

| Feature | Options | Considerations |
|---------|---------|----------------|
| **Configuration** | Startup config + env overrides: transport, persistence backend, snapshot interval, conflict/auth strategies | Which settings are **hot-reloadable** (strategy swaps, §8.3/§16) vs restart-only (transport, persistence). |
| **Server lifecycle** | Start / stop / status; **graceful drain** (finish in-flight commits, reject new) | Shutdown must release `sync` locks and flush pending snapshots. |
| **Persistence maintenance** | Snapshot re-spacing; **change-package compaction / GC**; orphan cleanup | Online (incremental) vs offline (quiesced); compaction must preserve materializability of every retained version (§6.2). |
| **Backup & restore** | Cold (stop + copy) vs online snapshot-consistent backup; point-in-time restore | Consistency across change-package log + snapshots; test the restore path; ties to import/export. |
| **Monitoring & health** | Health/readiness endpoint; metrics (commits/s, active sessions, conflict rate, storage growth, lock waits) | Live metrics separate from analytical metrics (reuse mining plumbing, §11). |
| **Logging & audit** | Structured operational log + separate **append-only audit log** of privileged actions | Audit is distinct from the model change log (§4.3); tamper-evident and queryable. |
| **Session & lock management** | List active sessions; force-logout; view / **break stale `sync` locks** (§7.3) | Only break a lock after client-timeout to avoid corrupting an in-flight `sync`; audited. |
| **Security operations** | TLS, credential/secret handling, cert rotation, LDAP connection config | Config-only surface; never in PR-visible artifacts. |
| **Scaling / HA** | Single-node (default) → read replicas → clustered write on shared persistence | Optimistic commit (§7.1) scales in clients on one node; multi-writer version-tree coordination is a **later extension** (v1 non-goal). |

#### 13.3.1 Performance-tuning metrics

The **Monitoring & health** row above splits into two audiences. SLO/latency signals —
operation-duration histograms and error counters from the tracing seam (§14.5), see
[`docs/slos-and-alerting.md`](slos-and-alerting.md) — answer *is the server healthy?*
This subsection covers the complementary **tuning** signals: the numbers an operator
weighs when turning the two knobs the version tree is most sensitive to — **snapshot
spacing** (§6.2) and **commit / lock contention** (§7).

They are gathered by an opt-in `PerformanceMetrics` collector, attached with
`withMetrics(…)` on the `VersioningEngine`, `RepositoryService`, and `LockManager`, and
rendered onto the same Prometheus exporter that backs `/metrics` — so they reach the
existing scrape with no new plumbing, and are inert until an operator wires the collector
in.

```mermaid
graph LR
    RES[VersioningEngine.resolve] -->|replay depth| PM[PerformanceMetrics]
    COM[RepositoryService.commit] -->|commit / stale-base reject| PM
    LK[LockManager acquire+release] -->|grant / reject / hold / stale-break| PM
    PM --> EXP[PrometheusExporter] --> SCRAPE["/metrics"]
```

| Signal (knob it tunes) | Metric family | Read as |
|---|---|---|
| **Snapshot spacing** (§6.2) — replay cost vs snapshot storage | `vellum_resolve_replay_depth` (histogram), `vellum_resolve_replay_depth_peak` (gauge) | Change packages replayed to materialize a version. Rising depth ⇒ shorten the interval; the storage half of the tradeoff is already visible on disk. |
| **Optimistic-commit contention** (§7.1) | `vellum_commits_total`, `vellum_commit_stale_base_rejections_total` | A high rejection/attempt ratio ⇒ clients keep colliding on the branch head; move to locked `sync` or finer branching. |
| **Client vintage** (§14.1) | `vellum_commit_metamodel_skew_rejections_total` | Commits refused because the client declared a metamodel the project is not under. One is a misconfigured client; a rising rate during a rollout **is** the rollout — the new build is pointed at a library it does not match. Zero forever on a deployment where no client declares. |
| **Metamodel conformance** (§14.1) | `vellum_commit_conformance_findings_total`, `vellum_commit_conformance_validator_failures_total` | Under the `FLAG` posture the commit is *kept*, so the first counter is the only trace a non-conformant write leaves in a scrape: read it per writer from the log line beside it, because a rising rate usually names one client rather than a trend. The second is separate on purpose — a validator that throws reports no violations and therefore looks exactly like a conformant fleet. Zero on a deployment that governs nobody. |
| **Conformance audit** (§14.1, ADR 0019 slice 5) | `vellum_commit_conformance_audit_backlog`, `vellum_commit_conformance_audits_total`, `vellum_commit_conformance_audit_backpressure_total` | Only when the `FLAG` validation runs off the committing thread. The **backlog** is the one that changes how the two counters above are read: while it is non-zero, "no findings" means "nothing found *yet*", and nothing else in a scrape says which. It exports as `-1` when no audit is attached, so "flagging runs inline" and "the audit has caught up" are different readings rather than the same quiet zero. A non-zero backlog with a flat `audits_total` is an audit that has stopped running — which otherwise looks exactly like a conformant fleet. `backpressure_total` counts examinations that had to run on the committing thread because the queue was full or the executor refused: a slower commit, never a lost finding, and the signal that sizes the executor. |
| **Sync-lock behavior** (§7.3, §14.8) | `vellum_lock_hold_seconds` (histogram); `vellum_lock_acquires_granted_total`, `vellum_lock_acquires_rejected_total`, `vellum_lock_stale_breaks_total` | Long holds or many stale-breaks ⇒ clients lock too coarsely or crash mid-`sync`; a high reject ratio ⇒ the lease is a bottleneck. |

**The lease model has no server-side wait.** `sync` locks are **non-blocking leases**
(§7.3): a client that cannot take the lease is *rejected* and backs off, so there is no
queue to time on the server. `vellum_lock_acquires_rejected_total` (and the derived reject
ratio) **is** the contention/"wait" signal; true retry latency, if ever wanted, is a
client-side metric. A **stale-break** counts each time an expired lease was reclaimed
automatically from a *different* owner — the dead-holder recovery of §7.3 / §14.8, distinct
from an operator manually breaking a lock (§13.3, *Session & lock management*).

The two contention ratios are also available as in-process reads
(`staleBaseRejectionRatio()`, `lockContentionRatio()`) for a health probe or admin view;
the raw counters on `/metrics` let Prometheus compute the same ratios across a fleet.

### 13.4 Metamodel evolution & model migration (Cambium)

Stored models evolve: when the Ecore **metamodel** changes across releases
(attributes renamed/added/removed, classes restructured), previously stored
instances become invalid against the newer metamodel. Vellum delegates model
upgrade to the **Cambium** framework (the `com.humanfactor.emf.emodel` / EModel
engine — <https://github.com/sdybiec/EMF-Model-Evolution>), which migrates old
instances up to the current version by **chaining one-step, delta-only migrators**
along an explicit linear lineage.

**Why Cambium fits.** It is the concrete engine behind the `MigrationStrategy`
extension point (§16). Its model is a natural match for a repository:

- **`EModelEvolution`** — a declarative record of the whole evolution history of a
  model family (every `EModel` version, its dependent EPackages, its content type,
  and the `Migrator` to its successor). This **is** the "versioned metamodel
  registry" the server needs — no separate mechanism.
- **Version-stamped content types (the identity triangle).** Each version's root
  `nsURI` embeds its version (e.g. `http://…/RML/1.4.0`) and maps 1:1:1 to a content
  type and an `EModel`. Because a stored snapshot's serialized bytes carry that
  content type, **detecting the content type *is* detecting the metamodel version** —
  so EMFStore knows which metamodel version each stored version was recorded
  against, for free, from the data itself.
- **Delta-only migrators (`VersionCopier`).** A migration author codes only the
  differences between adjacent versions (`getMatchingTargetEClass` /
  `getMatchingTargetEStructuralFeature` / `finalize`); everything unchanged is copied
  automatically.

**Constraints inherited from Cambium**: upgrade is **forward-only** (no downgrade;
saves always write the newest format), the metamodel lineage is a **strict linear
chain** (no branching — orthogonal to EMFStore's *model-version* branches, §6.2),
delta logic is authored (no automatic inference), and the engine requires **JDK 17+**.

#### Integration points

```mermaid
graph TD
    subgraph EMFStore Server
      RES[resolve / checkout a version] --> SNAP[load snapshot bytes]
      SNAP --> URS[Cambium UpgradingResourceSet<br/>transparent read-through upgrade]
      URS --> CUR[current-metamodel EObject]
      CUR --> REPLAY[replay change packages<br/>recorded against current metamodel]
      ADMIN[AdminService: migrate project] --> BULK[Cambium BatchUpgradeCli /<br/>emodel:batch-upgrade]
      BULK --> REBASE[re-baseline: write fresh<br/>current-format snapshot]
    end
    EVO[(EModelEvolution<br/>version lineage + migrators)] -.drives.-> URS
    EVO -.drives.-> BULK
```

- **Persistence / checkout (on-load).** Snapshot loading (§12) routes through
  Cambium's **`UpgradingResourceSet`**, so resolving or checking out an old version
  transparently yields the current metamodel version with no caller changes. This is
  the low-friction default.
- **Bulk migration (server-side).** An `AdminService` operation runs Cambium's
  **`BatchUpgradeCli`** (or the `emodel:batch-upgrade` goal) under **maintenance
  mode** to convert all of a project's snapshots to the newest format at once.
- **Migrating a branch (as built).** `MigrationService.migrate` re-baselines a
  branch head through a `MigrationStrategy` (`CambiumMigrationStrategy` for EMF) under
  maintenance mode. When the strategy names its target metamodel
  (`targetMetamodelId`, the target package's `nsURI` for Cambium), the project then
  records it (ADR 0008), so clients declaring the new metamodel can commit and clients
  still on the old one are refused as metamodel skew; the stored metamodel file is
  replaced by the strategy's, or cleared. The re-baseline is refused, with nothing written,
  if the branch moved while the strategy ran, for an embedder whose maintenance mode is
  not wired to its repository service. Each version keeps the metamodel it was stored under (`versions.metamodel`,
  schema V17): a commit records the project's metamodel id at the time it lands, the
  re-baseline records the target, and the migration first records the metamodel it
  migrates *from* on every version that has none recorded — versions a server older
  than the record wrote. A history row reports it as `VersionSummary.metamodel`
  (`"metamodel"` in the JSON route's rows), so a client can open a pre-migration
  version under its own metamodel and upgrade it. A null there means unknown, not the
  project's current metamodel. Operators run it with `AdminControlApi.migrate` (console: `migrations`,
  `migrate <project> <branch> <migration>`). Every launched node wires the service
  (`withMigrations`); the migrations it can run are the ones its embedder registers on
  the node's `admin()` with `withMigration(name, strategy)`, because a strategy is code
  built from metamodels the server holds only as opaque bytes. The call enters
  maintenance mode for the run unless the project is already in it.
- **Upgrading whole projects (as built).** `AdminControlApi.startUpgrade` upgrades every
  branch of the projects that need it, in the background: it closes them, backs the store
  up and reads the backup back, tries each project on all its branches before writing to
  it, and opens it. A branch counts as upgraded when its head was stored under the target
  metamodel, so running it again finishes one that stopped, and until then a half-upgraded
  project stays closed. `previewUpgrade` reports what it would do and writes nothing. A
  packaged server takes its strategies from `MigrationProvider`s on its class path.
- **Maintenance mode (as built).** A project closed with `enterMaintenance` refuses
  commits, new branches and replacing its metamodel file or containment declaration, with
  `ProjectInMaintenanceException` (HTTP 503, `X-Vellum-Unavailable: maintenance`). Reads,
  tags and deletion go on. The state is a row in `project_maintenance` (schema V19), so
  every node over one database refuses, and a restart does not open the project. The check
  runs inside the commit's critical section and entering takes the same section, so when
  entering returns no commit is still being written.

#### What to migrate — two options

Cambium upgrades **model instances (snapshots)**; it does not, by itself, rewrite
the **operation objects** in change packages, which reference old feature/class
identity. Hence:

- **Snapshot upgrade + re-baseline (default).** Upgrade the current-state snapshot
  via Cambium, write a fresh snapshot in the new metamodel's content type, and treat
  pre-migration change packages as **read-only history** (retained for audit but no
  longer replayable; prune per `RetentionPolicy`, §13.2). Simple and robust; loses
  fine-grained replay of pre-migration versions.
- **Full operation-history migration (advanced).** Keep every version materializable
  by also rewriting the stored operations, reusing Cambium's per-step delta mappings.
  Full fidelity, significantly more complex, opt-in — specified in **§13.5**.

Both run under **maintenance mode** (project quiesced/locked) and are selected via
the pluggable **`MigrationStrategy`**, whose default binds to Cambium
(`EModelEvolution` lineage + `UpgradingResourceSet` / `BatchUpgradeCli`).

### 13.5 Operation-history migration (full-fidelity) — *designed, not built*

> **This section describes a design with no implementation.** `OperationMigrator` is the one type named in
> this specification that does not exist on disk; everything below is the shape it would take, not behaviour
> you can call. What ships today is §13.4's snapshot upgrade + re-baseline. Read this as a plan.

The default of §13.4 upgrades snapshots and re-baselines, dropping fine-grained
replay of pre-migration versions. When history **must stay fully replayable** across
a metamodel change (audit, diffing old versions, blame), the stored **operations**
themselves are migrated. This is **opt-in** (`MigrationStrategy = FullHistory`)
because it is expensive and not always losslessly possible.

**Why it is a separate problem.** Cambium migrates model *instances* (snapshots);
change packages hold `AbstractOperation` records (§4.2) that reference **metamodel
identity** — `featureName`, the `EClass` of embedded created/deleted elements, and
metamodel-typed attribute values. A rename/retype/move at the metamodel level makes
those operations non-applicable under the new metamodel until rewritten.

**Key enablers.** Two properties make it tractable:
1. **Stable `ModelElementId`s.** Element identity is preserved across migration
   (§4.1), so every reference *by id* survives untouched — only feature/class/value
   identity needs remapping.
2. **Reuse of Cambium's delta maps.** The migrator author already encodes the
   per-step deltas in the `VersionCopier` hooks (`getMatchingTargetEClass`,
   `getMatchingTargetEStructuralFeature`, metadata extractor, `finalize`). The
   `OperationMigrator` consumes the **same** maps, so the rename/move/retype logic is
   authored once and applied to both instances and operations.

#### Per-operation transformation

An `OperationMigrator` walks each change package and rewrites every operation for
one lineage step, using the step's delta maps:

| Operation (§4.2) | Transformation |
|------------------|----------------|
| **AttributeOperation** | Remap `featureName` via `getMatchingTargetEStructuralFeature`; convert `oldValue`/`newValue` if the attribute datatype changed; **drop** (→ warning) if the feature was removed. |
| **SingleReferenceOperation** | Remap `featureName`; `oldValue`/`newValue` are `ModelElementId`s → **unchanged**; drop if the reference was removed. |
| **MultiReferenceOperation / MReferenceMoveOperation** | Remap `featureName`; `values` are `ModelElementId`s → unchanged; carry `index`/`isAdd`; honor changed `oppositeFeature`/`bidirectional`. |
| **CreateDeleteOperation** | The embedded created/deleted element is a full instance subtree → migrate it with Cambium's `VersionCopier` (`EClass` remap + `finalize`); `ModelElementId`s preserved. |
| **CompositeOperation** | Recurse into `subOperations`; a composite survives if any sub-operation survives. |

```text
OperationMigrator.migrateChangePackage(cp, step):        # step = one lineage hop
    out = []
    for op in cp.operations:
        m = migrateOp(op, step.deltaMaps)                 # same maps as VersionCopier
        if m != DROP: out.append(m)
        else: problems.record(op)                         # collected, not fatal
    return canonize(out)                                  # §5.3 — collapse now-inert ops

migrateOp(op, maps):
    switch type(op):
      Composite         -> op.subOps = [migrateOp(s,maps) for s]; drop if all dropped
      CreateDelete      -> op.element = versionCopier.copy(op.element)   # instance migration
      FeatureOperation  -> f = maps.feature(op.featureName)
                           if f == null: return DROP                      # feature removed
                           op.featureName = f.name
                           if op is Attribute: op.oldValue/newValue = convert(f, …)
      # reference values are ModelElementIds → identity-stable, untouched
```

Migrated operations must still satisfy the `apply` / `reverse` / `canonize`
contracts (§4.2) under the **new** metamodel; canonization (§5.3) then removes
operations rendered inert by the migration.

#### Verification — the commute property

Full-fidelity migration is correct iff, for **every** retained version *v*, the two
paths to *v*'s new-metamodel state agree:

```mermaid
graph LR
    subgraph old["old metamodel"]
      SB0["base snapshot (old)"] -->|replay old CPs base..v| SV0["state@v (old)"]
    end
    subgraph new["new metamodel"]
      SB1["base snapshot (new)"] -->|replay migrated CPs base..v| SV1["state@v (new)"]
    end
    SB0 -->|Cambium upgrade| SB1
    SV0 -->|Cambium upgrade| SVchk["state@v (new)"]
    SV1 -. must equal .- SVchk
```

- **Path A** — materialize *v* under the old metamodel, then Cambium-upgrade the
  instance.
- **Path B** — replay the *migrated* change packages onto the migrated base snapshot.

The migration verifier checks A ≡ B at each snapshotted version (and samples others).
A mismatch aborts the migration in maintenance mode, before anything is committed.

#### Losslessness limits & partial fidelity

Some evolutions cannot be losslessly expressed on operations:

- **Feature removed** — operations on it become no-ops (dropped; warned).
- **Class split/merge** — a target element/feature maps to *many* or *none*; requires
  author-supplied semantics in `finalize`, and may be undecidable for a bare
  attribute-set recorded long ago.
- **New required feature** — has no source value in old operations; only a default
  can be supplied, not the original intent.

When a step is not losslessly migratable, the strategy degrades to **partial
fidelity**: migrate history back only to the earliest cleanly-migratable version and
**re-baseline** everything older (§13.4 default) — with the cut-over version and the
dropped operations recorded in the audit log.

#### Process

Runs under **maintenance mode** (project quiesced/locked), and is **idempotent and
resumable** (checkpoint per lineage step / per version):

1. Migrate the base snapshot via Cambium (§13.4).
2. For each lineage step, run `OperationMigrator` over every affected change package.
3. Re-snapshot at the current snapshot spacing (§6.2) in the new content type.
4. Run the commute verifier; abort-and-roll-back on mismatch.
5. Record cut-over version, dropped operations, and problems to the audit log.

`OperationMigrator` is a pluggable extension point (§16), paired with — and sharing
the delta maps of — the Cambium `VersionCopier` for the same step.

### 13.6 Cross-cutting considerations

- **Authorization** — admin ops require `ADMIN`; lifecycle/config/cross-project
  maintenance require the higher **server-operator** role.
- **Auditability** — every privileged action logs actor / time / target, reusing
  the accounting pattern of §4.3.
- **Destructive-op safety** — delete project, purge history, break lock, quota
  purge: require confirmation, prefer soft-delete + retention, always audited.
- **Online vs offline** — compaction, restore, and metamodel migration may need a
  quiesced server or per-project lock via **maintenance mode**.
- **Extensibility** — `AdminService`, `RetentionPolicy`, `QuotaPolicy`,
  and `MigrationStrategy` are pluggable, consistent with §16 (`OperationMigrator` would be too —
  it is designed but not built, §13.5).

---

## 14. Robustness, Scale & Compatibility

Concerns a production repository must address that the operation-based core leaves
open: the client→server trust boundary, durability of offline work, format
evolution, very large models, change eventing, large binary values, transport
security, and concurrent writes to the version tree.

### 14.1 Server-side operation validation (trust boundary)

The server appends **client-submitted** operations to authoritative history. It must
**never trust them blindly** — a malformed, stale, unauthorized, or malicious change
package must be rejected before it touches storage. Validation runs on every
`commit`/`sync` at the trust boundary.

```mermaid
graph LR
    C["Client change package"] -->|commit / sync| TB{{"Trust boundary — server-side validation"}}
    TB --> V1["Well-formed: schema/format valid, ops parse"]
    TB --> V2["Metamodel-valid: features/classes exist, types match current metamodel"]
    TB --> V3["Referential: element ids resolve; create precedes use (requires, §8)"]
    TB --> V4["Authorized: session has WRITER on project (§10)"]
    TB --> V5["Bounded: size/op-count within quota (§14.7)"]
    V1 & V2 & V3 & V4 & V5 -->|all pass| AP["append version"]
    V1 & V2 & V3 & V4 & V5 -->|any fail| RJ["reject — no state change, audited"]
```

- **Well-formedness** — operations deserialize and satisfy the taxonomy contracts
  (§4.2); `apply`/`reverse` are total (application robustness, §8).
- **Metamodel validity** — every `featureName`/`EClass` exists in the project's
  current metamodel version (§13.4); attribute values are type-correct.
- **Referential integrity** — referenced `ModelElementId`s resolve; a create
  precedes any operation that requires it (§8); the containment-tree invariant
  (§4.1) holds after apply.
- **Authorization** — the session holds `WRITER` on the project (§10).
- **Bounds** — the change package respects size/op-count limits (§14.7).

Rejection is atomic and audited; the client is told which check failed. This makes
the server the integrity authority, not the client.

**What the implementation enforces, and the one bullet it does not.** `CommitValidator` runs on every commit,
from the engine's id index rather than a materialised project, and enforces bounds, create-before-use three
ways, and no introduced edge to an id that will not exist. The **metamodel-validity** bullet above is enforced
only in its vintage form: a client may declare the metamodel id it was generated from
(`RepositoryEndpoint.commitDeclaring`, or the `X-Declared-Metamodel` header over the JSON port), and a
declaration that is not the project's recorded id (§13.4) is refused with
`CommitRejectedException.Reason.METAMODEL_SKEW` — before the lock and head checks, because that refusal means
"do not retry" where theirs mean "retry differently". It is a string comparison against the project row:
O(1), no resolve, no walk. A client that declares nothing, or a project with no recorded id, is not checked.

Per-feature, per-type conformance — "this `featureName` exists in this `EClass`" — is **deliberately not
enforced on the commit path**. It requires resolving the base and validating the state the change would
produce: measured at 31 resolves against 2, and 4.5× the transient garbage, per commit
([`ResolvesPerCommitBenchmarkTest`](../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/server/ResolvesPerCommitBenchmarkTest.java)),
against a client whose generated API already makes an undeclared feature unsettable. The reasoning, the audit
of what stays reachable, and the alternative — EMF's own validation on a schedule rather than on the commit —
are in [`docs/design/scoping-an-ecore-conformance-validator.md`](design/scoping-an-ecore-conformance-validator.md).
An embedder that needs it can still register a `ModelValidator` per project through the `ConformanceRegistry`
(ADR 0013), or let the server reconstruct one from the uploaded artifact through a `ConformanceValidatorFactory`,
which is opt-in and pays that cost knowingly. **For Ecore that factory now exists** — `EcoreConformance`
(ADR 0019 slice 2, in `repository-emf`) builds a per-element validator from the `.ecore` a client uploaded at
share, so a governed Ecore project is enforced from the schema that travelled with it and the server still holds
nothing but opaque bytes. It interprets the metamodel as data rather than materialising the project as
`EObject`s, which is what keeps it off the commit path's memory profile; EMF's own `Diagnostician`
(`EmfValidationConstraint`) remains the more thorough instrument and remains a scheduled one. Measured on a
30,292-element model, over two runs: 31–37 ms for a full validation, under 0.01 ms for an attribute edit, and
6–7 ms for a structural change (the referrer scan) — so the common commit is proportional to the change and the
worst case is a fraction of a full pass. `EcoreConformanceOnARealModelTest` prints the figures on every build
rather than this section quoting one as a fact.

**What a governed project does about a violation is chosen per writer, and the default accepts it.**
[ADR 0019](adr/0019-optional-per-writer-metamodel-conformance.md) replaces the single opt-in switch with a
`ConformancePolicy` — asked once per commit, *before anything is resolved*, so declining to govern a writer costs
a map lookup — returning one of three postures:

| Posture | What the server does | Cost |
|---|---|---|
| `OFF` | does not validate; indistinguishable from an ungoverned project | a map lookup |
| `FLAG` | **the default.** Validates *after* the version is appended and records what is wrong, never refuses | one resolve + one validation, on the committing thread |
| `REJECT` | validates before the append and refuses a non-conformant commit with no state change | the same |

`FLAG` is the default for a reason that is about correctness and not only about gentleness. ADR 0013's
load-bearing rule is that **a reject at or after the merge boundary is unsafe** — if one replica's rebased state
validates and another's does not, they diverge or a client wedges — and this commit seam *is* that boundary.
`FLAG` is the posture that rule permits unconditionally; `REJECT` additionally needs the writer population uniform
enough for every replica to refuse identically, which in practice means the metamodel vintage is pinned, and the
skew check above is what pins it.

`REJECT` has one exception. A list whose reference declares `eKeys` may hold two elements with the same key from
before the server checked for it, so a duplicate key is refused only when the commit **introduces** it; one that was
already there is recorded, as under `FLAG` ([ekeys-support.md](design/ekeys-support.md)).

Three consequences worth stating at the boundary itself. **Flagging removes the refusal, not the cost**: a flagged
commit resolves and validates exactly as a rejected one would. **A validator that throws is counted, never
propagated** — the commit has already landed, and that failure otherwise reads as a conformant fleet, which is why
it has a counter of its own. And **only a clean validation proves a base**, because the incremental contract
(§14.1's `validate(resulting, change)` path) promises the same violations a full validation would return *given a
conformant base*; marking a flagged version conformant would make every later incremental validation on that line
unsound.

**The proven base is durable** (ADR 0019 slice 4): `projects.conformant_version` and
`projects.conformant_proof`, added by migration V14, so a restart or a second node does not re-validate the whole
model to get back to where it was. The record stores *what proved it* — the metamodel id, a SHA-256 of the stored
artifact, and the validator's own provenance — and the incremental path is taken only when the proof the server
would compute now matches. The artifact hash is the load-bearing part: `uploadMetamodel` replaces a project's
`.ecore` **without changing its id**, so nothing but the content can see that change. Any mismatch, an absent
record, an unreadable one and an unwritable one all fall to full validation, which is always correct;
`forgetConformanceWatermark` discards a project's proof for an operator who wants it re-established.

**Where the validation runs is the embedder's choice** (ADR 0019 slice 5).
`RepositoryService.withAsyncConformanceAudit(Executor)` moves `FLAG`'s validation off the committing thread: the
commit appends, queues the version's id and returns, and an examiner re-resolves that version and validates it
on the supplied pool. Without it — the default — `FLAG` resolves, applies, hashes and validates *inside the
per-project critical section*, so it removes the refusal and not the cost. `REJECT` cannot use it and does not:
a refusal that arrives after the version exists is not a refusal.

**The price is paid by the report, not by the commit, and it is a real one.** While the audit has a backlog, the
absence of a finding for a version no longer means "examined and clean" — it means that *or* "not examined yet".
A reader that needs a statement about a branch head compares `ConformanceAudit.examined(projectId)` with it, or
waits for the backlog to reach zero; §13.3's `vellum_commit_conformance_audit_backlog` is the same answer for a
dashboard. A full queue, a refusing executor and a closed audit each send the examination back to the committing
thread, so the degradation is a slower commit and never an unexamined version. Because one project's
examinations are drained in commit order by a single examiner, each one proves the next one's base, so the
incremental path of slice 4 survives a burst; back-pressure is what loses it.

The posture is chosen from a `WriterIdentity`, whose two fields are **not equally trustworthy** and are named
separately for that reason: `owner` is the authenticated session's username behind `SecuredRepositoryService` and
self-asserted on the bare service, while the declared metamodel id is *always* self-asserted — the skew check
catches a lie, but a writer that declares nothing is merely undeclared, and silence is not an identity. A policy
keyed on the declaration in front of the secured facade is telling untrusted writers how to reach the lax path.

**A client can check an edit itself, against the schema the server enforces** (ADR 0019 slice 6).
`GET /projects/{projectId}/conformanceSchema` serves the project's metamodel as **data** — the same
`ConformanceSchema` the server's own validator holds — and `SchemaModelValidator`, which is the interpreter both
sides run, is in the browser closure. So the validator the TypeScript kit exposes *is* the server's validator
rather than a second reading of the rules: there is one implementation, and nothing for a client and a server to
disagree about. `vellum-engine-mergecore/parity/run-parity-conformance.mjs` holds the transpiled build to the
JVM's verdicts over eight generated goldens, since the remaining risk is the compiler and J2CL has already
diverged once (`Double.toString`).

`schema: null` means **the server cannot describe what it checks** — a `ConformanceRegistry` entry is an
arbitrary predicate, and describing itself is the opt-in `ConformanceSchemaSource` capability. The only correct
reading is "ask the server", never "nothing is checked": a client that treats an absent schema as no constraints
reports every project clean while the server enforces rules it cannot see.

**And any client can ask whether a change would be accepted, before sending it.**
`POST /projects/{projectId}/validate` resolves `expectedBase`, applies the change package to that copy and
validates it under the caller's own posture, writing nothing at all — no version, no finding, no watermark, no
counter. It answers three fields rather than a boolean, because they are three different facts: `governed` (is
anything checking this writer), `enforced` (would a violation *refuse* it — true only under `REJECT`), and the
violations. Under `FLAG`, `wouldBeAccepted()` is true while `wouldBeFlagged()` is also true: the commit lands and
is recorded against the writer, which a client should treat as its own failure even though the server will not.
It requires **WRITE**: the verdict is about a state the caller composed, it costs a resolve with none of a
commit's accounting, and only a writer can act on the answer. A verdict describes the base it was asked about, so
a head that moves afterwards can still change the outcome.

**Upgrading.** `withConformance` / `withConformanceFactory` used to *mean* reject. They now mean flag unless a
policy says otherwise, so an embedder that wants the previous behaviour must say
`.withConformancePolicy(ConformancePolicy.REJECT_EVERY_WRITER)`.

### 14.2 Client-side durability of pending operations

Offline capability (§7.4) is only real if the ProjectSpace's **pending-operation
list survives a client crash or restart**. The Core SDK (§3.2) persists pending
operations locally and durably:

- The pending log is **appended to local durable storage** as operations are
  recorded (§5), not held only in memory.
- On restart the SDK **recovers** the ProjectSpace: base version + replayed pending
  log → the exact pre-crash local state.
- The local log is **crash-consistent** (append-then-fsync or a small WAL); a
  torn final record is discarded, never half-applied.
- Pending operations are cleared only after a **confirmed** commit (§7.1); an
  interrupted commit re-drives from the durable log (idempotent, §14.3).

Without this, a browser refresh or process kill silently loses offline work.

### 14.3 Wire & storage format versioning

Distinct from **model** metamodel evolution (§13): the **operation/change-package
serialization** and the **service protocol** themselves evolve. A `FormatVersion`
stamps both, with an explicit compatibility policy:

| Surface | Rule |
|---------|------|
| **Service protocol** | Client and server negotiate a protocol version at session start; the server supports a documented **range** of older clients. Unknown newer client → clear "upgrade server" error, not a crash. |
| **Stored change packages** | Every stored package/snapshot carries its `FormatVersion`; readers upgrade older formats on read (a storage-format migration, separate from model migration). |
| **Idempotency** | Each commit carries a client-generated **commit token**; a retried commit (network loss, §14.2) is de-duplicated server-side, giving exactly-once semantics. The server forgets a token after `vellum.commit.token-retention` (30 days); a retry after that is judged like a new commit. |

Format migration of the repository's own storage runs under maintenance mode
(§13.3), independent of Cambium model migration.

### 14.4 Large-model handling via partitioning (Tessera)

The core assumes a project loads into memory and materializes as one resource. Large
models break that. Vellum integrates the **Tessera** partitioning framework
(`com.humanfactor.emf.partitioning` —
<https://github.com/sdybiec/EMF-Model-Partitioning>), which splits a model into
**disjoint, containment-based partitions** loaded lazily and evicted under a memory
budget — transparently to EMF code.

```mermaid
graph TB
    subgraph SDK["Client Core SDK / Server materialization"]
      PM["Tessera PartitionManager<br/>owns the ResourceSet"]
      EV["EvictionManager (LRU, memory budget)"]
      MAS["ModelAccessStrategy<br/>PLAIN | EMF_TRANSACTION"]
    end
    subgraph MODEL["Project model"]
      P0["partition (root)"] -. inter-partition proxy .-> P1["partition"]
      P1 -. proxy .-> P2["partition (lazy)"]
    end
    PM --> P0
    EV -.evicts unused.-> P2
    MAS -.change source + commit boundary.-> CT["Change Tracker (§5)"]
```

Integration points:

- **Fragment boundaries** are designated on the metamodel (Ecore `EAnnotation`) or
  programmatically; inter-partition references become **EMF proxies** with
  **self-describing, catalog-free URIs** keyed by stable identifiers.
- **Stable identifiers = `ModelElementId`s** (§4.1) — the same ids that drive
  identity, references, and migration determinism also key partition membership and
  proxy resolution. One identity scheme, reused.
- **Change tracking is unaffected**: Tessera's `ModelAccessStrategy` (PLAIN vs
  EMF_TRANSACTION) is the **same seam** as the `ChangeRecorder` backends (§5.4), so
  operations are recorded per partition exactly as before.
- **Server snapshots** are stored **file-per-partition** (§12), so materializing or
  resolving a version loads only the touched partitions — bounding checkout/resolve
  cost for large projects. A remote/distributed store backend is a Tessera
  `URIHandler` (pairs with the DB/persistence extension point, §12).
- **Migration interplay**: Cambium's `UpgradingResourceSet` (§13.4) upgrades
  partitions on load; large-model migration proceeds partition-by-partition.

Partitioning is a pluggable concern (`PartitioningStrategy`); the default is no
partitioning (whole project = one partition), so small projects are unaffected.

### 14.5 Live update notifications (eventing)

Synchronization is **pull-only** today: a client learns another client committed only
when its own commit is rejected (§7.1). A server→client **notification channel** lets
clients react to new versions — reducing stale-commit rejections and enabling live
UIs.

```mermaid
sequenceDiagram
    participant A as Client A
    participant S as Server
    participant B as Client B (subscribed)
    B->>S: subscribe(project)
    A->>S: commit → new version vN
    S-->>B: notify(project, vN) (best-effort push)
    Note over B: badge "updates available"
    B->>S: update() (pull vN — authoritative)
    S-->>B: change packages base..vN
```

- Subscriptions are **per project**, authorized like any read (`READER`, §10).
- Notifications are **best-effort hints**, never the source of truth: the client
  still pulls via `update` (§7.2), which remains authoritative. A missed
  notification degrades to the existing pull/rejection flow — no correctness impact.
- The transport is a pluggable `NotificationTransport` (e.g. WebSocket/SSE via the
  gateway §3.2, or server push to RCP); delivery is at-most-once with periodic
  reconcile.

### 14.6 Binary / large-value data (BLOBs)

Large string/byte attributes and attachments must not bloat every change package or
snapshot. Large values are **externalized**:

- An attribute value above a configurable threshold is stored in a
  **content-addressed `BlobStore`** (keyed by hash); the operation/snapshot carries
  the **reference (hash), not the bytes**.
- Blobs are **immutable and deduplicated** by hash; identical content across versions
  is stored once.
- Blob lifetime follows history retention (§13.2): a blob is collectable when no
  retained version references it (GC).
- The `BlobStore` is a pluggable extension point (filesystem, object store; shares
  the remote-backend seam with §14.4/§12).

This keeps change packages lean (important for conflict detection §8 and mining §11,
which scan operations) while still versioning large values.

### 14.7 Transport security & session lifecycle

- **Transport security is required**, not optional: all client↔server traffic uses
  **TLS**; the server rejects plaintext. Certificate/secret handling is config-only
  (§13.3), never in repository artifacts.
- **Session lifecycle** — sessions (§10) have a bounded lifetime with **expiry and
  refresh**; expired sessions are re-authenticated, not silently extended. Logout and
  admin **force-logout** (§13.3) invalidate immediately.
- **Rate limiting & DoS** — per-session/per-project **rate limits** and a **maximum
  change-package size** (enforced at §14.1 validation) protect against oversized or
  abusive commits; violations are rejected and audited, not queued unboundedly.

### 14.8 Concurrency & atomicity of version-tree writes

Optimistic `commit` (§7.1) requires the server's **append + head-advance to be
atomic and serialized per branch**:

- A commit is a single atomic transaction: check base = branch head → append version
  → advance head. Two racing commits on the same branch head: exactly one wins; the
  loser is rejected (base now stale) and must `update` — never a lost update or a
  forked head.
- **Isolation** — commits to **different projects/branches proceed concurrently**;
  serialization is scoped to a single branch head, not the whole repository.
- **`sync` locks** (§7.3) are **leased**: a lock has a timeout and is auto-released
  on client death (§13.3 stale-lock break); lock acquisition is ordered to avoid
  deadlock, and a client holding a lock past its lease loses it.
- Snapshot writes (§6.2) and change-package appends for one version commit together,
  so a version is never visible without its change package.

These guarantees underpin the **Consistency** and **Correctness** NFRs (§15).

### 14.9 Performance & concurrency benchmarks

Two complementary harnesses verify the properties above, split by goal — one *hunts
bottlenecks*, the other *hunts races* — and they need opposite designs (deterministic
single-thread timing vs adversarial multi-thread interleaving), so they are kept separate.

The suite at a glance — every benchmark fed by the shared `GutenbergFixture`, grouped by the
dimension it stresses (a rendered copy is in [`docs/diagrams`](diagrams/benchmark-index.svg)):

```mermaid
graph TB
    FX["GutenbergFixture · SYNTHETIC_SMALL · REAL_LARGE"]
    FX --> ROW1
    ROW1 ~~~ ROW2
    ROW2 ~~~ ROW3

    subgraph ROW1[" "]
        direction LR
        subgraph CLIENT["Client / offline"]
            direction TB
            L1["EndToEndScenario"]
            L2["OfflineWorkflow"]
            L3["LongDivergenceMerge"]
            L4["HighLatencyTransport"]
        end
        subgraph SERVER["Server throughput & scale"]
            direction TB
            S1["SyncScenario"]
            S2["CommitCeiling"]
            S3["FleetThroughput"]
            S4["NotificationFanout"]
            S5["Deployment"]
        end
        subgraph STORAGE["Storage & tuning"]
            direction TB
            T1["SnapshotPolicyCurve"]
            T2["CodecCipher"]
            T3["HistorySoakRetention"]
            T4["SnapshotCache"]
        end
    end

    subgraph ROW2[" "]
        direction LR
        subgraph CORRECT["Correctness (CI)"]
            direction TB
            C1["ConcurrencyInvariant"]
        end
        subgraph MEMORY["Memory"]
            direction TB
            M1["RetainedHeapByProvider"]
            M2["TransientHeapConcurrency"]
        end
    end

    subgraph ROW3[" "]
        direction LR
        PM(["PerformanceMetrics §13.3.1 — snapshot replay depth · commit & lock contention"])
    end

    classDef rowbox fill:none,stroke:none
    class ROW1,ROW2,ROW3 rowbox
```

**Test data (`GutenbergFixture`).** Both draw on the real EMF Extended Library model at two
scales, because the choice of data changes what the numbers reveal:

| Dataset | Metamodel | Size | What it exposes |
|---|---|---|---|
| `SYNTHETIC_SMALL` | `library.ecore` (extlibrary 1.0.0) | tunable (books knob) | fast, CI-friendly size sweeps for bottleneck curves |
| `REAL_LARGE` | `library220.ecore` (2.2.0) | ~30k elements (`gutenberg.library`) | `BookCategory` EEnum + `books` feature-map group + external Person metamodel + real author→book skew; the snapshot-interval tradeoff (§13.3.1) only becomes visible at this scale |

**Performance benchmarks** (opt-in via `-Dvellum.bench`; the heavy real dataset separately gated
behind `-Dvellum.bench.large`) time the full path length and attribute cost through the §13.3.1
metrics:

- `EndToEndScenarioBenchmarkTest` — the full offline round-trip (edit → durable log → recover →
  commit → server versioning/snapshot → checkout) over **both** datasets: cold checkout, offline
  edit→commit cycle (per-phase p50/p95/p99), a **snapshot-interval sweep** wired to
  `vellum_resolve_replay_depth`, and two-client contention (`staleBaseRejectionRatio`). On the
  real model the sweep shows ~15× faster head resolve under tight vs wide snapshotting — against
  ~1.1× on the 576-element synthetic, which is the reason to carry the large dataset.
- `SnapshotPolicyCurveBenchmarkTest` — the operator's snapshot-interval tuning table: sweeps the
  interval across a range and prints both halves of the tradeoff per interval — snapshots retained
  and their serialized storage vs mean replay depth and the resolve time it drives — so the knee is
  visible rather than a wide/tight binary (§6.2, §13.3.1).
- `OfflineWorkflowBenchmarkTest` — the durable pending log (sync-each vs group-commit vs recover)
  and the offline-commit cycle in isolation (§14.2).
- `SyncScenarioBenchmarkTest` — server-side: large checkout, contended commit, secured-commit
  overhead, and operation-based merge cost.
- `CommitCeilingBenchmarkTest` — the single-project sequential commit ceiling, for capacity planning.
- `FleetThroughputBenchmarkTest` — commit throughput as the node fleet grows over one shared datastore,
  contrasting a hot project (the per-project serialization ceiling, where more nodes add retry tax not
  capacity) against many projects (cross-project parallelism that scales) — the horizontal-scale headroom
  behind §7.1 / §14.8.
- `CodecCipherBenchmarkTest` — storage-format and encryption-at-rest cost: the plaintext codecs
  (Java-serialization vs binary — size and encode/decode throughput), the cipher suites (AES-GCM,
  ChaCha20-Poly1305, hybrid, post-quantum — seal/open MB/s and per-record overhead), and the end-to-end
  `EncryptingVersionCodec` overhead as the % paid to seal at the storage boundary (§12, §14.5, §14.6).
- `LongDivergenceMergeBenchmarkTest` — the offline-for-a-long-time case: sweeps how far a client's base is
  behind head and measures both sync-back paths — a clean catch-up (`update` → `UPDATED`) and an
  operation-based merge (`update` with a policy → `MERGED`). The span is built from a distinct feature per
  version so it grows linearly with divergence (asserted), showing sync-back cost tracks the span (incoming
  × local ops), not total model size (§7.2, §8).
- `NotificationFanoutBenchmarkTest` — the live layer: one commit notifies every subscriber, and the
  in-process transport dispatches synchronously on the commit thread, so fan-out is O(subscribers) inline
  work. Sweeps the subscriber count and measures both the isolated fan-out cost (~flat per subscriber) and
  the tax on commit throughput — negligible for typical counts, but material at large fleets (halving
  throughput near 10k), which is why the production binding offloads delivery to a WebSocket/SSE gateway
  (§14.5).
- `HistorySoakRetentionBenchmarkTest` — the repository over its lifetime: grows one branch to many versions,
  showing storage climbs ~linearly (snapshots dominating) while resolve stays flat (bounded by the snapshot
  interval), then runs the `RetentionExecutor` and measures the compaction cost, the storage it reclaims
  (~80%), and the safety invariant — the head resolves to the identical model over a structurally sound
  store, with the re-baseline snapped to a snapshot boundary (§6.2, §13.2).
- `HighLatencyTransportBenchmarkTest` — offline-first behavior on a WAN: wraps the `RepositoryEndpoint` in a
  decorator that sleeps one RTT per RPC and counts round-trips, then sweeps the RTT. Offline editing makes
  zero round-trips (flat cost on any link), while sync-back scales as round-trips × RTT — commit is 1, update
  2, sync 5 — so the number of round-trips per operation, not bandwidth, is what a high-latency link costs
  (§7, §14.7). The round-trip counts are exact protocol invariants and are asserted.
- `RetainedHeapByProviderBenchmarkTest` — how server memory scales with history, by persistence provider:
  sweeps the version count and measures the retained heap (a post-GC `Runtime` used-heap delta) for the
  in-memory provider (which keeps every version's live `Project` object graph resident, so heap grows ~linearly
  with history) against a file-backed JDBC provider (which spills encoded bytes to disk and decodes on demand,
  so heap stays flat — ~5 MB at any depth vs ~200 MB in-memory at 1k versions). The reason production runs on
  JDBC; heap magnitudes are read as a scaling law, only the structural facts asserted (§12, §14).
- `TransientHeapConcurrencyBenchmarkTest` — the OOM-under-load question: each checkout materializes a full,
  independent model, so N concurrent checkouts hold N live models. Resolves the head on N threads at once and
  measures both the peak heap during the concurrent resolve (transient replay garbage included, via
  `MemoryPoolMXBean.resetPeakUsage`) and the retained heap once N are held, then reports how many concurrent
  checkouts the current heap holds before OOM. Server memory under load scales with concurrent in-flight
  checkouts × model size — the knob a checkout semaphore / request admission must bound, and what streaming
  partitioned checkout (§14.4) relaxes (§6.2, §14).
- `SnapshotCacheBenchmarkTest` — the payoff of the `CachingPersistenceProvider` (the cache "missing middle"
  over a byte-backed store): a hot-head resolve is ~9× faster cached than raw JDBC (decode once vs every
  time), and a budget sweep over a fixed working set shows the hit ratio climb (~0.03 → ~0.86) and resolve
  time fall as the byte budget grows to hold the working set — the curve that sizes the cache (§12, §13.3.1).

**Concurrency-invariant harness** (`ConcurrencyInvariantTest`) asserts the §14.8 guarantees under
many-thread, many-round interleaving, each server invariant run on **both** an in-memory single
server and a JDBC-backed H2 fleet (`JdbcCommitCoordinator` / `JdbcLockStore` /
`JdbcCommitTokenStore`):

| Invariant | Asserts |
|---|---|
| No lost update | N threads commit one base per round → exactly one wins, history advances by one, the chain stays contiguous (§7.1, §14.8) |
| Exactly-once | N threads fire the same commit token concurrently → all dedupe to one version, one append (§14.3) |
| Lease exclusion | N owners race one free `sync` lease → exactly one holder at any instant (§7.3, §14.8) |
| Durable-log isolation | Independent workspaces record + flush + recover concurrently → each recovers exactly its own log, in order (§14.2) |

A violated invariant is a hard failure, not a slow number, so — unlike the opt-in benchmarks —
this harness runs in the normal CI suite; `-Dvellum.stress=true` cranks the thread and round
counts up for a soak.

---

## 15. Non-Functional Requirements

| Concern | Requirement |
|---------|-------------|
| **Consistency** | Server and all clients converge to identical state. Non-conflicting operations are order-independent (conditional associativity), so commit-order differences between client and server do not diverge state. |
| **Correctness** | Conflict detection admits false positives but **no false negatives**. Merges never yield invalid serialization or dangling links (containment-tree invariant preserved). |
| **Scalability** | Optimistic `commit`/`update` require no locks and no constant connection; scales in number of clients. `sync` locking is opt-in and short-lived. |
| **Performance** | Conflict detection uses conservative approximations, not exhaustive pairwise application. Snapshot spacing bounds version-resolve cost. Expensive integrity (soft) conflicts computed asynchronously server-side. |
| **Offline** | Clients fully functional while disconnected; reconcile on reconnect. |
| **Extensibility** | Conflict detection, merge, authentication, authorization, persistence are runtime-replaceable strategies. |
| **Auditability** | Every version carries author, timestamp, and log message; full fine-grained history retained. |
| **Integrity / trust** | The server validates all client operations at the trust boundary (§14.1); malformed/unauthorized change packages are rejected, never stored. |
| **Durability** | Offline pending operations are crash-consistent and recovered on restart (§14.2); commits are idempotent (exactly-once via commit token, §14.3). |
| **Compatibility** | Protocol and stored formats are versioned with a documented compatibility range (§14.3), independent of model metamodel evolution (§13). |
| **Scale (large models)** | Partitioned lazy loading + LRU eviction (Tessera, §14.4) bound memory; file-per-partition snapshots bound checkout/resolve cost. |
| **Security** | TLS-only transport, bounded sessions, rate limits, and max change-package size (§14.7). |

---

## 16. Extension Points (Summary)

| Extension point | Interface | Default |
|-----------------|-----------|---------|
| Change recording | `ChangeRecorder` | `NotificationChangeRecorder` (opt-in `TransactionalChangeRecorder`, EMF Transaction) |
| Conflict detection | `ConflictDetectionStrategy` | `FineGrainedConflictStrategy` |
| Merge / decision building | driven by strategy + `Merger` | two-phase interactive |
| Headless merge (non-interactive clients) | `HeadlessMergePolicy` | abort on hard conflict |
| Client frontend | frontend over Client Core SDK | Eclipse RCP UI |
| Service transport / gateway | service interface binding | native protocol (opt-in REST/JSON gateway) |
| Authentication | `AuthenticationStrategy` | LDAP |
| Authorization | `AuthorizationStrategy` | ACL |
| Persistence | `PersistenceProvider` | change-package log + snapshots |
| Soft-conflict / integrity checks | EMF Validation constraints | meta-model constraints |
| Administration | `AdminService` | CLI + console over ADMIN-gated API |
| History retention | `RetentionPolicy` | keep-all |
| Quotas | `QuotaPolicy` | unlimited |
| Metamodel migration | `MigrationStrategy` | Cambium (`EModelEvolution` + `UpgradingResourceSet` / `BatchUpgradeCli`), snapshot upgrade + re-baseline |
| Operation-history migration (full-fidelity, §13.5) — **designed, not built** | `OperationMigrator` | *no implementation*; §13.4's snapshot upgrade + re-baseline is what runs |
| Large-model partitioning (§14.4) | `PartitioningStrategy` (Tessera) | no partitioning (whole project = one partition) |
| Update notifications (§14.5) | `NotificationTransport` | best-effort push (WebSocket/SSE); pull remains authoritative |
| Large-value storage (§14.6) | `BlobStore` | content-addressed filesystem store |

---

## 17. Implementation Plan

Phased, each phase independently testable. Earlier phases are prerequisites for
later ones. **Phases 1, 3, 4, and 5 together constitute the headless
Client Core SDK (§3.2)**; frontends (RCP, CLI, web) build on it.

### Phase 0 — Foundations
1. Define the operation metamodel (Ecore): `AbstractOperation` hierarchy (§4.2),
   `ModelElementId`, `ChangePackage`, `Version`, `Branch`, `LogMessage`, `Snapshot`.
2. Implement `apply` / `reverse` / `canonize` for every operation type; unit-test
   reverse-determinism and cancellation axioms.

### Phase 1 — Client change tracking (Core SDK)
3. `ChangeRecorder` SPI (§5.4); default `NotificationChangeRecorder`:
   EMF notification adapter → primitive operations.
4. Command-stack listener → composite grouping (default backend).
5. ProjectSpace: pending-operation list (durable, crash-recoverable, §14.2), base
   version, canonization on the log.
6. Opt-in `TransactionalChangeRecorder` (EMF Transaction): batched
   transaction-boundary recording, transaction = composite (§5.4).

### Phase 2 — Server versioning & persistence
7. `PersistenceProvider` interface + primary change-package/snapshot backend.
8. Versioning engine: append version, branch, materialize version (snapshot +
   replay), snapshot-spacing policy.
9. Service interface skeleton: share, checkout, history, resolve, getChanges.

### Phase 3 — Synchronization (Core SDK)
10. `commit` with optimistic base-version check + rejection path (atomic per-branch
    append, §14.8).
11. `update` fetch + apply (no-pending fast path).
12. `sync` with project locking.
13. Offline record/reconcile flow.

### Phase 4 — Conflict detection (Core SDK)
14. `ConflictDetectionStrategy` interface + `ConflictDetector` context + config.
15. `AlwaysTrueConflictStrategy` (baseline) and `FineGrainedConflictStrategy` (§8.4).
16. Severity levels (hard/soft); reference-index tables; `requires`/`conflicts`
    transitive-closure computation.

### Phase 5 — Merging (Core SDK + RCP frontend)
17. Decision builder from conflict/requires closures.
18. Rerecording (re-apply merged ops on workspace).
19. `HeadlessMergePolicy` SPI (§3.2) for non-interactive clients; default
    *abort on hard conflict*.
20. Eclipse RCP merge UI (reference frontend).

### Phase 6 — Security
21. `AuthenticationStrategy` + LDAP default; session management (TLS, expiry/refresh,
    §14.7).
22. `AuthorizationStrategy` + ACL default; per-project permissions; guard all
    service calls.

### Phase 7 — History UI, soft-conflict server, mining
23. History browser (version tree, branches, change logs, diffs).
24. Async server-side model-integrity (EMF Validation) soft-conflict computation.
25. Repository-mining batch API (update-event reconstruction, metrics).

### Phase 8 — Operations & administration (§13)
26. `AdminService` (ADMIN-gated, audited) + CLI + console UI; server-operator role.
27. Project/ACL admin; `RetentionPolicy` and `QuotaPolicy` for history and storage.
28. Ops: config (hot vs restart-only), graceful drain, session & stale-lock
    management, health/metrics endpoint, audit log.
29. Persistence maintenance: snapshot re-spacing, change-package compaction/GC,
    backup & point-in-time restore, maintenance mode.
30. Metamodel evolution via **Cambium** (§13.4): wire `EModelEvolution` lineage +
    migrators; route snapshot load through `UpgradingResourceSet`; `AdminService`
    bulk upgrade (`BatchUpgradeCli`) under maintenance mode; `MigrationStrategy`
    default = snapshot upgrade + re-baseline; optional full-fidelity
    `OperationMigrator` (§13.5) reusing `VersionCopier` delta maps + commute verifier.

### Phase 9 — Client frontends beyond RCP (§3.2)
31. **CLI client** (Tier A) over the Core SDK: share/checkout/commit/update/sync/
    history/branch; uses `HeadlessMergePolicy`.
32. **REST/JSON gateway** over the service interface (enables Tiers B/C).
33. **Web console** (Tier C): read-only history/diff + `AdminService` over the gateway.
34. **Web editing client** (Tier B, extension): server-hosted EMF edit session;
    no offline.

### Phase 10 — Robustness, scale & compatibility (§14)
35. Trust-boundary validation on `commit`/`sync` (§14.1): well-formed,
    metamodel-valid, referential, authorized, bounded.
36. Client-side durable pending log + crash recovery (§14.2); idempotent commit
    tokens for exactly-once commit (§14.3).
37. `FormatVersion` for protocol + stored packages: session negotiation, supported
    range, storage-format migration (§14.3).
38. Tessera partitioning (§14.4): `PartitioningStrategy`, file-per-partition
    snapshots, self-describing proxy URIs keyed by `ModelElementId`.
39. `NotificationTransport` eventing (§14.5); `BlobStore` externalized large values
    with dedup + GC (§14.6).
40. Transport TLS + session expiry/refresh + rate limits + max change-package size
    (§14.7); atomic per-branch version-tree writes + leased `sync` locks (§14.8).

### Phase 11 — Extension & hardening
41. Database-backed `PersistenceProvider` + remote Tessera store backend
    (extension points).
42. Documentation of custom-strategy SPIs; end-to-end multi-client tests
    (concurrent commit, offline merge, branch/merge, permission enforcement,
    admin/retention/migration flows, CLI & gateway clients, partition eviction,
    trust-boundary rejection, crash recovery).

---

## Appendix A — Conflict/Requires Cheat Sheet

- **Delete vs anything on that element** → hard conflict.
- **Two single-valued sets (attr / single-ref) same feature, different value** → hard.
- **add x vs remove x (same element target)** → hard; **two removes / remove+move** → none.
- **Ordering-only differences on multi-references** → soft (auto-merge + warn).
- **Meta-model constraint violation** → soft (async, server-side).
- **op on element** *requires* **that element's create**; **remove(x)** *requires* a
  prior **add(x)** with overlapping values.
- Composite conflicts/requires iff **any** contained op does.

---

## Appendix B — Worked Migration Example (Phase 8 fixture)

A concrete metamodel evolution traced through **both** a snapshot (§13.4) and its
change packages (§13.5), ending in the commute check. It mixes a **lossless rename**
with an **extract-class (class split)** — the case that needs `finalize` semantics —
and is intended as a validation fixture for Phase 8 (§17).

### B.1 Metamodel evolution `1.0.0 → 1.1.0`

```mermaid
classDiagram
    direction LR
    class Book_v1 {
        title : EString
        author : EString
    }
    class Book_v11 {
        name : EString
    }
    class Author_v11 {
        name : EString
    }
    Book_v11 --> Author_v11 : writtenBy (containment)
```

Two deltas:
1. **Rename** `Book.title` → `Book.name`.
2. **Extract class** `Book.author : EString` → new class `Author { name }`, contained
   via `Book.writtenBy : Author` (a class split).

Delta maps authored once in the Cambium `VersionCopier` (reused by the
`OperationMigrator`, §13.5):

| Source (v1.0.0) | Target (v1.1.0) | Handled by |
|-----------------|-----------------|-----------|
| `Book.title` | `Book.name` | `getMatchingTargetEStructuralFeature` (rename) |
| `Book` | `Book` | `getMatchingTargetEClass` (unchanged) |
| `Book.author` | *(no direct match)* → `Author.name` via `writtenBy` | `finalize` (extract) |

**Determinism invariant.** The extracted `Author`'s `ModelElementId` is derived
deterministically from its owner — `authorId(b) = id(b)+"/writtenBy"` — so snapshot
migration and operation migration mint the **same** id (required for commute, §13.5).

### B.2 History under the old metamodel (v1.0.0)

Two commits produce versions v1 and v2 (ids: book `b1`):

| Version | Change package (operations) |
|---------|-----------------------------|
| v0→**v1** | `Create(b1: Book)` · `Attr(b1, title: ∅→"EMF")` · `Attr(b1, author: ∅→"Ed")` |
| v1→**v2** | `Attr(b1, title: "EMF"→"EMF, 2nd ed")` · `Attr(b1, author: "Ed"→"Ed Merks")` |

Old-metamodel state @v2: `Book b1 { title:"EMF, 2nd ed", author:"Ed Merks" }`.

### B.3 Path A — snapshot migration (Cambium, §13.4)

Cambium's `UpgradingResourceSet` upgrades the **state@v2** instance; `finalize`
extracts the author:

```
Book b1 { name:"EMF, 2nd ed", writtenBy: Author a1 { name:"Ed Merks" } }
   where a1.id = authorId(b1)
```

### B.4 Path B — operation-history migration (`OperationMigrator`, §13.5) — *designed, not built*

B.4 and B.5 work the §13.5 design through the fixture. They are **not** a description of running code —
`OperationMigrator` has no implementation. Path A (B.3) is what the repository actually does.

Each change package is rewritten step-by-step. Feature renames remap in place;
the extracted `author` set **expands** into create + attribute + containment ops:

| Original op | Migrated op(s) |
|-------------|----------------|
| `Create(b1: Book)` | `Create(b1: Book)` *(class unchanged)* |
| `Attr(b1, title: ∅→"EMF")` | `Attr(b1, name: ∅→"EMF")` *(rename)* |
| `Attr(b1, author: ∅→"Ed")` | `Create(a1: Author)` · `Attr(a1, name: ∅→"Ed")` · `SingleRef(b1, writtenBy: ∅→a1)` |
| `Attr(b1, title: "EMF"→"EMF, 2nd ed")` | `Attr(b1, name: "EMF"→"EMF, 2nd ed")` *(rename)* |
| `Attr(b1, author: "Ed"→"Ed Merks")` | `Attr(a1, name: "Ed"→"Ed Merks")` *(a1 already exists → **update, not re-create**)* |

**Context-dependence** (mirrors rerecording, §9.2): the *first* `author` set creates
`a1` (via the deterministic id); the *second* recognizes `a1` already exists and only
updates `Author.name`. The migrator tracks minted ids across the change-package
sequence.

Replaying the migrated change packages onto the migrated base (empty v0):

```
after v0→v1 : Book b1 { name:"EMF",         writtenBy: a1 { name:"Ed" } }
after v1→v2 : Book b1 { name:"EMF, 2nd ed",  writtenBy: a1 { name:"Ed Merks" } }
```

### B.5 Commute check (§13.5)

```mermaid
graph LR
    A["state@v2 old<br/>author = Ed Merks"] -->|"Cambium upgrade (Path A)"| PA["Book.name + writtenBy a1.name = Ed Merks"]
    B["migrated base v0 new"] -->|"replay migrated CPs (Path B)"| PB["Book.name + writtenBy a1.name = Ed Merks"]
    PA -. "equal: same values, same a1.id" .- PB
```

Path A ≡ Path B — identical structure **and** identical `a1.id` (thanks to the
deterministic-id invariant). The migration verifier confirms this at v2 (a
snapshotted version); full-fidelity migration is accepted.

### B.6 What this fixture exercises

- Lossless attribute **rename** (`title→name`) — pure feature remap.
- **Extract class** — one operation expanding into `Create` + `Attr` + containment
  `SingleRef`, needing `finalize` semantics.
- **Deterministic id** generation as the precondition for commute.
- **Context-dependence** across the change-package sequence (create-once, then update).
- The **commute verifier** as the acceptance test.

A negative variant — e.g. *drop* `Book.author` with no replacement — should instead
exercise the §13.5 **partial-fidelity fallback**: the `author` operations are dropped
(warned, audited) and versions older than the cut-over are re-baselined.
