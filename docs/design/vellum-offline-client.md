# Specification — Vellum Offline Client

**Status:** **spec, since built — twice.** The offline workspace it specifies ships in Java as
`client/{ProjectSpace,PendingLog,DurablePendingLog}` + `client/workspace/{Workspace,WorkspaceStore,
FilesystemWorkspaceStore,WorkspaceSdk}`, and again for the browser under ADR 0015 (`@emf-vellum/client` over
OPFS/IndexedDB in a worker, with its own `PendingLogStore`) — the two pinned to each other by the merge-parity
corpus and the Tier engine-soak/browser-storage/multi-process torture harnesses. Its **vocabulary is now reconciled** against the built code —
see [Reconciled against the code](#reconciled-against-the-code) for the sketch-name → shipped-name map. This
note remains the pre-implementation spec; where it and the code differ the code
wins. · **Scope:** the client-side offline workspace that manages
project spaces, server connections, user sessions, offline project data, and the folder
overlay for a Vellum model repository.
**Grounded in:** the existing `client/` Core SDK (`ProjectSpace`,
`SynchronizationController`, `DurablePendingLog`), the reserved structure metamodel
([reserved-structure-metamodel.md](reserved-structure-metamodel.md)), and the sync
protocols (spec §7).
**Related:** spec §3.1/§3.2 (client tiers), §4.1 (model & id), §7 (sync), §8/§9
(conflict/merge), §14.2 (client durability), §14.7 (session lifecycle).

> **Conventions in this document.** `reused` = a type that already exists in the codebase
> and is depended on unchanged. `NEW` = a type this spec introduces. No production code
> appears here — only pseudo-code where an algorithm needs pinning down. Every diagram is
> Mermaid.

---

## Table of Contents

1. [Purpose & Scope](#1-purpose--scope)
2. [Terminology](#2-terminology)
3. [Architecture Overview](#3-architecture-overview)
4. [Domain Model — Core Concepts](#4-domain-model--core-concepts)
5. [Local Persistence — the Managed Store](#5-local-persistence--the-managed-store)
6. [Workspace Directory — the Folder Overlay](#6-workspace-directory--the-folder-overlay)
7. [Offline Editing & Synchronization](#7-offline-editing--synchronization)
8. [Versioning, History & Conflict/Merge](#8-versioning-history--conflictmerge)
9. [Import / Export](#9-import--export)
10. [Near-Real-Time Synchronization (later phase)](#10-near-real-time-synchronization-later-phase)
11. [Workspace SDK (facade)](#11-workspace-sdk-facade)
12. [CLI Surface](#12-cli-surface)
13. [Security & Credentials](#13-security--credentials)
14. [Non-Functional Requirements](#14-non-functional-requirements)
15. [Extension Points (SPIs)](#15-extension-points-spis)
16. [Implementation Plan](#16-implementation-plan)
- [Appendix A — Code Structure](#appendix-a--code-structure)

---

## 1. Purpose & Scope

The Vellum Offline Client is the **local, client-side environment** that lets a developer
work against a Vellum model repository without a live connection: it holds local copies of
projects, records edits as operations, tracks change history, and reconciles with a remote
server on reconnect.

Today the codebase has a per-project Core SDK (`ProjectSpace` + `SynchronizationController`)
but **no aggregating workspace**: nothing names or persists the set of checked-out projects,
the servers they came from, or the sessions used to reach them. This spec fills that gap.

### 1.1 In scope

- A **Workspace** aggregate over one or more `ProjectSpace`s.
- **Server Info** and client-side **User Session** management, with a credential store.
- A **Workspace Locator** that initializes, retrieves, and persists workspace state on the
  local file system as a **managed opaque store**.
- Surfacing the **Workspace Directory** (folder overlay) for naming, organizing and finding
  models within a project.
- **Offline editing**: share / checkout / commit / update / sync over the existing protocols.
- **Change tracking & versioning**, including time-travel to any stored version and diffs.
- **Import / Export** of workspace state.
- The **Workspace SDK** facade and the **extended `Cli`** command surface over it.

### 1.2 Non-goals (v1)

- **Near-real-time collaboration** is specified only as a phased extension (§10); the seam
  (`RealtimeSynchronizer`) already exists.
- **Browser / server-hosted editing** (Tier B) — offline is a Tier A property (spec §3.2).
- A graphical UI — the RCP/desktop frontend consumes this SDK but is out of scope here.
- **Per-folder ACLs** and **per-model history** — deferred (see reserved-structure note).

### 1.3 Design principles

1. **Aggregate, don't reinvent.** The workspace is a thin durable container over the proven
   Core SDK; sync, merge, conflict and change-recording are reused verbatim.
2. **Identity is immutable; names are metadata.** `ModelElementId` (UUID, offline-assignable)
   is canonical; folder paths and labels are mutable and never break references.
3. **The directory rides the operation algebra.** Folders/models are ordinary versioned
   elements (reserved structure metamodel), so organizing is diffable, mergeable, offline.
4. **Managed store, not hand-edited files.** The client owns the on-disk format; developers
   interact through SDK/CLI, never by editing the store.
5. **Crash-safe by construction.** Every uncommitted edit is durable before it is acknowledged.

---

## 2. Terminology

| Term | Meaning |
|------|---------|
| **Workspace** *(NEW)* | The top-level local container: project spaces + server infos + user sessions + directory state. |
| **Project Space** *(reused: `ProjectSpace`)* | Local copy of one project: model state, base version, pending operations. |
| **Server Info** *(NEW: `ServerInfo`)* | Connection metadata for a remote server (host, port, protocol, repo). |
| **User Session** *(NEW: `UserSession`)* | Client-side binding of a user + credentials + live `SessionId` to a `ServerInfo`. |
| **Workspace Locator** *(NEW: `WorkspaceLocator`)* | Component that initializes, loads, and persists the workspace on disk. |
| **Workspace Directory** *(reused: reserved structure)* | Folder overlay (`ProjectStructure`/`Folder`/`Model`) naming & organizing models in a project. |
| **Managed Store** *(NEW)* | The opaque on-disk area holding all workspace state. |
| **Pending log** *(reused: `DurablePendingLog`)* | Append-only, crash-consistent log of uncommitted operations. |
| **Base version** *(reused: `VersionId`)* | The last server version a project space is known to sit on. |

---

## 3. Architecture Overview

The offline client adds one layer — the **Workspace layer** — above the existing Core SDK,
and a **managed store** beneath it. Nothing in the Core SDK, sync, or server changes.

```mermaid
graph LR
    subgraph Surfaces["Surfaces"]
      direction TB
      CLI["Extended Cli (§12)"]
      SDKUSER["Programmatic callers / IDE frontend"]
    end

    subgraph WL["Workspace Layer — NEW"]
      direction TB
      WS["Workspace<br/>(aggregate root)"]
      LOC["WorkspaceLocator<br/>(init / open / persist / recover)"]
      SI["ServerInfo registry"]
      US["UserSession registry"]
      DIR["Directory facade<br/>(over reserved structure)"]
      CRED["CredentialStore SPI"]
    end

    subgraph Core["Client Core SDK — reused"]
      direction TB
      PS["ProjectSpace"]
      SYNC["SynchronizationController"]
      REC["ChangeRecorder / ApiChangeRecorder"]
      MRG["Merger + HeadlessMergePolicy"]
      DPL["DurablePendingLog + Header"]
    end

    subgraph Store["Managed Store — NEW (opaque, on disk)"]
      direction TB
      REG["workspace registry"]
      PSTATE["per-ProjectSpace state<br/>(pending log, header, materialized snapshot)"]
      SECRETS["secrets (keychain / encrypted file)"]
    end

    RE["RepositoryEndpoint<br/>(RepositoryHttpClient / HessianRpcClient)"]
    SRV["Remote Vellum server"]

    CLI --> WS
    SDKUSER --> WS
    WS --> LOC
    WS --> SI
    WS --> US
    WS --> DIR
    US --> CRED
    WS --> PS
    PS --> REC
    WS --> SYNC
    SYNC --> MRG
    PS --> DPL
    LOC --> Store
    CRED --> SECRETS
    SYNC --> RE --> SRV
    DIR --> PS
```

*Figure: [vellum-offline-client-architecture.svg](../diagrams/vellum-offline-client-architecture.svg) — a pre-rendered version of the diagram above.*

**Reading the diagram.** The `Workspace` owns the registries and the locator; it delegates
all model work to `ProjectSpace`/`SynchronizationController`. The `WorkspaceLocator` is the
only component that touches the managed store. The `RepositoryEndpoint` is the sole path to
the server, so the same workspace code runs against in-process, HTTP, or Hessian bindings.

---

## 4. Domain Model — Core Concepts

Five concepts make up the workspace. `ProjectSpace` is reused; the other four are new
aggregation/registry types.

```mermaid
classDiagram
    class Workspace {
        <<NEW, aggregate root>>
        +String workspaceId
        +open(ProjectSpaceHandle) ProjectSpace
        +projectSpaces() List
        +servers() List~ServerInfo~
        +sessions() List~UserSession~
    }
    class ProjectSpaceHandle {
        <<NEW>>
        +ProjectId projectId
        +String localName
        +ServerRef origin
        +VersionId baseVersion
        +Path stateDir
    }
    class ProjectSpace {
        <<reused>>
        +Project project
        +VersionId baseVersion
        +List~AbstractOperation~ pending
        +DurablePendingLog log
    }
    class ServerInfo {
        <<NEW>>
        +String id
        +String host
        +int port
        +Protocol protocol
        +String repository
        +endpoint() RepositoryEndpoint
    }
    class UserSession {
        <<NEW>>
        +String id
        +ServerRef server
        +String username
        +SessionId session
        +Instant expiresAt
        +isActive() boolean
    }
    class WorkspaceLocator {
        <<NEW>>
        +locate() Workspace
        +persist(Workspace) void
        +recover() Workspace
    }
    class DirectoryFacade {
        <<NEW, over reserved structure>>
        +tree(ProjectSpace) DirNode
        +resolve(path) ModelElementId
        +create/rename/move/delete/search(...)
    }

    Workspace "1" o-- "*" ProjectSpaceHandle : tracks
    ProjectSpaceHandle "1" --> "1" ProjectSpace : materializes
    Workspace "1" o-- "*" ServerInfo : registers
    Workspace "1" o-- "*" UserSession : registers
    UserSession "*" --> "1" ServerInfo : authenticates against
    ProjectSpaceHandle "*" --> "1" ServerInfo : origin
    Workspace "1" --> "1" WorkspaceLocator : persisted by
    DirectoryFacade "1" --> "1" ProjectSpace : reads/edits structure of
```

*Figure: [vellum-offline-client-domain-model.svg](../diagrams/vellum-offline-client-domain-model.svg) — a pre-rendered version of the diagram above.*

### 4.1 Workspace *(NEW)*

The aggregate root. Holds:

- a set of **`ProjectSpaceHandle`s** — durable descriptors of checked-out projects (id, local
  name, origin server, base version, on-disk state dir). A handle is *materialized* on demand
  into a live `ProjectSpace` (lazy load — see §5.3).
- a **`ServerInfo`** registry and a **`UserSession`** registry.

The `Workspace` never talks to the server directly; it constructs a `SynchronizationController`
per project from the handle's origin `ServerInfo` and the matching `UserSession`.

### 4.2 ProjectSpace *(reused)*

Unchanged. Local project state, base version, pending operations, durable pending log, commit
token. The workspace layer only adds the **materialized-state persistence** that the Core SDK
lacks today (§5.2).

### 4.3 ServerInfo *(NEW)*

Immutable connection descriptor. `endpoint()` builds the right `RepositoryEndpoint`:

```
ServerInfo.endpoint():
    switch protocol:
        HTTPS   -> RepositoryHttpClient.https(uri(), tlsContext)
        HESSIAN -> RemoteEndpointProvider("HESSIAN").connect(uri(), tlsContext)  // SPI; /rpc on the Hessian port
        IN_PROCESS -> the shared in-JVM RepositoryService   // tests / embedded
```

`ServerInfo` carries **no secret** — credentials live in the `UserSession` / credential store.

### 4.4 UserSession *(NEW)*

Client-side session record. Binds a `username` + a **live `SessionId`** to a `ServerInfo`,
plus an `expiresAt`. Obtaining/refreshing it:

```
UserSession.login(server, credentials):
    endpoint = server.endpoint()
    sessionId = endpoint.login(credentials.user, credentials.password)   // reused HTTP login
    return UserSession(server, credentials.user, sessionId, now + ttl)
```

Offline tolerance: an expired session **does not block local editing**; it is re-established
lazily at the next sync (§7.4). Credentials may be persisted (opt-in) so re-login is silent.

### 4.5 WorkspaceLocator *(NEW)*

The one component that reads/writes the managed store (§5). Responsibilities: `locate()`
(open the workspace at a known root, creating it if absent), `persist()` (flush registries),
`recover()` (rebuild after a crash). It is the client analog of the server's persistence seam.

### 4.6 Workspace Directory *(reused: reserved structure)*

Not a new model — the folder overlay is the reserved `ProjectStructure`/`Folder`/`Model`
metamodel already in the repo. The workspace exposes a **`DirectoryFacade`** over it (§6).

---

## 5. Local Persistence — the Managed Store

The store is **opaque and client-owned**. Developers never hand-edit it.

### 5.1 On-disk layout

```mermaid
graph TB
    ROOT["~/.vellum/  (workspace root)"]
    ROOT --> WSJSON["workspace.json<br/>(registry: handles, servers, sessions-sans-secrets)"]
    ROOT --> SECRETS["secrets/  (encrypted-file fallback only)"]
    ROOT --> PROJECTS["projects/"]
    PROJECTS --> P1["&lt;projectId-1&gt;/"]
    PROJECTS --> P2["&lt;projectId-2&gt;/"]
    P1 --> HDR["header  (projectId, baseVersion, commitToken)"]
    P1 --> LOG["pending.log  (append-only ops, WireCodec binary)"]
    P1 --> SNAP["state.snap  (materialized Project snapshot)"]
    P1 --> META["meta.json  (localName, origin serverId)"]
```

*Figure: [vellum-offline-client-store-layout.svg](../diagrams/vellum-offline-client-store-layout.svg) — a pre-rendered version of the diagram above.*

- `workspace.json` — the registry. Contains `ProjectSpaceHandle`s, `ServerInfo`s, and
  `UserSession`s **with secrets stripped** (only username + non-secret session metadata).
- `projects/<id>/header` + `pending.log` — **reused** `Header` + `DurablePendingLog`.
- `projects/<id>/state.snap` — **NEW**: the materialized `Project` state (§5.2).
- `secrets/` — only used by the encrypted-file credential fallback (§13); with the OS keychain
  it is absent.

### 5.2 Materialized-state persistence *(NEW — the key gap)*

Today `ProjectSpace.recover(dir, baseState)` replays the pending log onto a **caller-supplied**
base state — the client must re-fetch it. Offline, there may be no server. So the workspace
persists a **materialized snapshot** of the project at the current base version:

- `Project` and `InMemoryModelElement` are already `Serializable`; `state.snap` is
  `Snapshot.of(project)` written on checkout and after each successful commit/update.
- On open, recovery = load `state.snap` as base, then replay `pending.log` on top — no server
  needed. This makes the workspace **fully openable offline**.

```
persistProjectSpace(handle, ps):
    Header.write(handle.stateDir, ps.projectId, ps.baseVersion, ps.commitToken)
    // pending.log is already durable via DurablePendingLog (append-on-record)
    if baseChanged:  write state.snap = Snapshot.of(ps.project.copy())
```

### 5.3 Open / recover flow

```mermaid
flowchart LR
    A["locate(root)"] --> B{"workspace.json<br/>exists?"}
    B -- no --> C["init empty Workspace<br/>persist()"]
    B -- yes --> D["load registries<br/>(handles, servers, sessions)"]
    D --> E["Workspace ready<br/>(project spaces lazy)"]
    E --> F["open(handle) requested"]
    F --> G{"state.snap<br/>present?"}
    G -- yes --> H["base = load(state.snap)"]
    G -- no --> I["base = endpoint.checkout(projectId)<br/>(requires connection)"]
    H --> J["ps = ProjectSpace.recover(stateDir, base)<br/>replay pending.log"]
    I --> J
    J --> K["install ApiChangeRecorder<br/>enableDurability(stateDir)"]
    K --> L["live ProjectSpace"]
```

*Figure: [vellum-offline-client-open-recover.svg](../diagrams/vellum-offline-client-open-recover.svg) — a pre-rendered version of the diagram above.*

**Torn-write safety** is inherited: `DurablePendingLog.readAll()` drops a torn trailing
record; `Header` is a small atomic sidecar; `state.snap` is written to a temp file then
atomically renamed. A crash never yields a half-open workspace.

> **As built (2026-12-09): a checkpoint and a journal, paired with the log by version.** The
> sketch above rewrites `state.snap` after each sync. What shipped differs in two ways, both
> recorded with their measurements in the design ledger:
>
> - **The snapshot is paired with the log.** `state.snap` carries the version it is the base of.
>   Every move of the base is staged *before* the pending log's commit point, and on open the
>   store keeps what the log names and drops the rest, refusing a snapshot and a log that name
>   different versions. Written after the log, as sketched here, a crash between the two reopened
>   a replica labelled with the new version over the old content, which then never received the
>   changes in between.
> - **A move is journaled, not copied.** `state.snap` is a *checkpoint*. Each commit or update
>   appends one entry to `state.journal`: the operations that moved the base, checksummed, with
>   the version they moved it from and to. The base at the log's version is the checkpoint plus
>   that chain. On a 628,146-element live model this took a sync from about 2.2 s, 0.8–1.1 s of
>   it on the display thread, to the cost of the sync itself. Open folds the journal into a new
>   checkpoint once it passes a quarter of the checkpoint's size or 256 entries. A caller that
>   does not say what moved the base falls back to staging a full copy. Reopening across a long
>   journal costs little at that size: against an open of about 3 s, 4,096 single-edit syncs added
>   nothing measurable, a 27 MB journal of 200,000 edits added 0.1–0.8 s, and the fold that
>   follows a long session adds 0.15–1.2 s once.
>
> **As built (2026-12-10): the browser keeps its base the same way.** The browser host re-encoded
> and wrote the whole base project at every sync, twice, staged and then in place. It now keeps a
> labelled checkpoint in the snapshot slot and one IndexedDB entry per sync beside it (`#j1`,
> `#j2`, …), holding the operations that moved the base: the update's or resolve's incoming span,
> or the committed batch. Each entry is written before the pending log's `replace`, which stays
> the only commit point. On open the host replays entries from the checkpoint's version to the
> one the log names through the engine's `advanceBase`, deletes the rest, refuses a chain that
> cannot reach that version, and folds the journal on the desktop's thresholds. Unlike the
> desktop's, entries carry no checksum: an IndexedDB write lands whole or not at all, which is
> what the power-loss model assumes of it. An engine without `advanceBase`, or a sync whose
> operations the host does not hold, saves the whole base as before. A merging update with
> 100,000 books went from 6.2 s to 3 ms in Node, and reopening was unchanged at about 5.8 s.
> Replaying the server's operations exposed a defect in the engine: the base it derives by undoing
> pending edits went wrong when an app recorded an operation with a wrong old value, so
> `recordAll` now records operations as the model holds them.

---

## 6. Workspace Directory — the Folder Overlay

The directory is the reserved structure metamodel (see
[reserved-structure-metamodel.md](reserved-structure-metamodel.md)). This spec adds only the
**offline-client facade and surface**; the model, operations, conflict behavior and
serialization already exist and are validated.

### 6.1 Node model

```mermaid
graph TB
    ROOT["ProjectStructure<br/>(structure:root — well-known id)"]
    ROOT --> F1["Folder 'Fiction'"]
    ROOT --> F2["Folder 'Reference'"]
    F1 --> M1["Model 'Grimm'<br/>root → domainRootId"]
    F1 --> C1["Folder 'Classics'"]
    C1 --> M2["Model 'Andersen'<br/>root → domainRootId"]
    F2 --> M3["Model 'Atlas'<br/>root → domainRootId"]
```

*Figure: [vellum-offline-client-directory-tree.svg](../diagrams/vellum-offline-client-directory-tree.svg) — a pre-rendered version of the diagram above.*

- `ProjectStructure` — the single root folder, at the **derivable** id
  `ModelElementId.fromString("structure:root")`, so any client finds it with no lookup.
- `Folder` — organizational node; `name` mutable, `contents`/`container` form the tree.
- `Model` — a named leaf whose `root` **cross-references** (not contains) a domain root
  element. Renaming/moving a `Model` never touches the domain tree.

### 6.2 Path ⇄ id addressing

A folder **path** (`Fiction/Classics/Andersen`) is a convenience over immutable ids:

```
resolve(ps, path):
    node = STRUCTURE_ROOT
    for segment in path.split("/"):
        node = child of node where child.name == segment   // sibling-unique (§6.4)
        if none: return NOT_FOUND
    return node.id     // a ModelElementId — the stable handle

pathOf(ps, id):   // reverse: walk container links up to root, join names
```

References and edits always use the `ModelElementId`; the path is recomputed on demand. This
is the "id canonical, path metadata" rule made concrete.

### 6.3 Operations (all ordinary versioned operations)

The facade emits the operations the reserved-structure note already defines — so create /
rename / move / delete are offline-recordable, diffable, and mergeable for free:

| Facade call | Emitted operation | Conflict unit |
|---|---|---|
| `rename(id, newName)` | `AttributeOperation(id, "name", old, new)` | `(id,"name")` |
| `move(id, toFolder)` | `SingleReferenceOperation(id, "container", …, from, to)` | `(id,"container")` |
| `reorder(folder, id, i→j)` | `MReferenceMoveOperation(folder, "contents", id, i, j)` | `(folder,"contents")` |
| `createFolder(parent, name)` | `CompositeOperation[create + link container]` | — |
| `createModel(folder, name, root)` | `CompositeOperation[create domain root + create Model + link + point root]` | — |
| `delete(id)` | require-empty `CompositeOperation`, or cascade over requires-closure | — |
| `search(query, …)` | read-only walk from `STRUCTURE_ROOT` | — |

### 6.4 Uniqueness & search

- **Uniqueness is per-folder**, by `name` across all `StructureNode`s (folders and models share
  one sibling namespace). Global uniqueness is deliberately avoided — it is hostile to merges.
  Enforced by a **NEW `SiblingUniquenessConstraint`** (`IntegrityConstraint`, soft) and
  hard-checked in `CommitValidator`.
- **Search** — a read-only walk of the structure elements already in the checked-out `Project`
  (no server round-trip): fuzzy name match + filters (folder scope, metamodel, kind), returning
  `(id, path, kind)` with the full path answering "where does this live".

### 6.5 Collision UX

A collision is a **duplicate `name` among siblings**. Offline turns this from one interaction
into a problem with **three surfaces** and a distinction the online design never needed:
*name-collision* (different ids, same name) vs *element-conflict* (same id, same feature).

#### 6.5.1 Two axes — never conflate them

| | Same element (same `ModelElementId`) | Different elements |
|---|---|---|
| **Same feature edited** (`name`/`container`) | **element-conflict** → operation-level **HARD**; `Merger` + policy (§8) | n/a |
| **Same resulting name** in one folder | rename onto own old name = no-op | **name-collision** → integrity **SOFT** (spec §8.5); suffix/prompt |

`ConflictDetector` sees only *element-conflicts* — two edits to `(id,"name")`. It **cannot** see
a *name-collision*: two creates/renames on different ids touch different features, so they merge
cleanly and only *then* violate sibling-uniqueness. That violation is caught by the integrity
layer as a **soft** conflict — which is exactly why name-collisions are mergeable and
element-conflicts are not.

#### 6.5.2 Three surfaces where a collision appears

```mermaid
sequenceDiagram
    participant F as Facade (local)
    participant CV as CommitValidator (server)
    participant IC as Integrity (post-merge)
    Note over F: 1 · LOCAL — same checked-out project
    F->>F: pre-check siblings before recording
    F-->>F: no-clobber default → resolved offline
    Note over CV: 2 · COMMIT — head gained a sibling since base
    F->>CV: commit(changePackage)
    CV-->>F: REJECT (sibling-uniqueness / stale base)
    F->>F: update → sibling now local → resolve → re-commit
    Note over IC: 3 · MERGE — concurrent same name, different ids
    F->>IC: update integrates both (no op-conflict)
    IC-->>F: SOFT conflict (duplicate name)
    F->>F: auto-suffix or prompt
```

*Figure: [vellum-offline-client-collision-surfaces.svg](../diagrams/vellum-offline-client-collision-surfaces.svg) — a pre-rendered version of the diagram above.*

1. **Local (facade-time).** The facade holds the whole checked-out structure and pre-checks
   siblings *before* recording. Default is **no-clobber**: refuse, return the conflicting id + a
   deterministic suggested name. Fully resolvable with no network.
2. **Commit-time.** Local was clean but head gained a colliding sibling since base. Optimistic
   `commit` is rejected (`CommitValidator` sibling-uniqueness, or plain stale-base). Recovery:
   `update` pulls the sibling → the collision becomes *local* → resolve → re-commit.
3. **Merge/update-time.** Two clients concurrently create/rename to one name on **different ids**
   under one folder. `Merger` integrates both (no operation conflict); the integrity layer then
   raises a **soft** conflict, resolved by auto-suffix or the interactive resolver.

#### 6.5.3 Taxonomy by node kind

| Incoming vs existing | Default | Resolvable by |
|---|---|---|
| Model vs Model (diff id, same name) | refuse / soft conflict | rename · skip · replace |
| Folder vs Folder | refuse / soft conflict | rename · skip · **merge** (union children, recurse) |
| Model vs Folder (type-mismatch) | **hard, structural** | rename · skip only — never replace/merge |
| Move a folder into its own subtree (cycle) | **hard reject** | never — acyclicity invariant |

Type-mismatch and cycles are structural: no `on_conflict` strategy overrides them, at the facade
*or* in `CommitValidator`.

#### 6.5.4 Resolution strategies

`on_conflict = {fail | skip | rename | replace | merge}`, mirroring the `mv` contract, with
structure-specific semantics:

- **rename** — auto-suffix the incoming node's `name` (deterministic, §6.5.5). Touches only
  `(id,"name")`; never needs force.
- **replace** — the incoming node takes the name; the **displaced** node is handled explicitly.
  Because `Model.root` is a **cross-reference by id**, replace can never dangle a domain
  reference — the only question is the displaced `Model`'s domain tree:
  - `replace --keep-orphan` (default): displaced `Model` is auto-renamed, its domain root
    untouched.
  - `replace --cascade`: a `CompositeOperation` deletes the displaced `Model` **and** its domain
    subtree (requires-closure), reversible.
- **merge** — folders only: re-parent each child of the incoming folder into the existing one
  (`SingleReferenceOperation(child,"container",…)` per child), recursing the policy on each
  child; a cycle check runs before any move.
- **skip / fail** — leave both in place / abort with a report.

**Reference safety.** No strategy dangles a domain reference: `name`/`container` are the only
mutated features and `root` is by immutable id. Only `replace --cascade` deletes domain content,
and only on explicit request.

#### 6.5.5 Deterministic offline auto-rename

A counter suffix is wrong offline: two disconnected clients would both mint `Grimm-2`, which
re-collides on merge. Auto-rename therefore suffixes with a **short digest of the node's own
`ModelElementId`** — stable, and distinct across independently-created nodes:

```
autoName(node):
    return node.name + "-" + shortHash(node.id.value())    // e.g. "Grimm-a1b2"
```

Two clients' auto-renames differ (different ids) and never re-collide; re-running resolution is
idempotent (a node already carrying its own-id suffix is left alone).

#### 6.5.6 Interactive resolution

The facade drives the same interactive flow specified for `mv` — per-collision prompt
(`skip / rename / replace / view`), an "apply to all remaining" shortcut, and a `view` sub-view
rendering **structure-aware** diffs (folder → child-set compare; model → name + metamodel +
domain-root identity, with a "same content / copied-from" signal). It is a resolver seam a
frontend can implement:

```
interface DirectoryConflictResolver:                    // NEW
    resolve(Collision) -> Resolution{ SKIP | RENAME(name) | REPLACE(disposition) | MERGE }
```

For **merge-time** soft collisions the resolver is invoked during `update`/`sync`, layered on the
existing `InteractiveMergePolicy` seam — one pass settles element-conflicts (hard) and
name-collisions (soft) together, each logged to `MergeAuditLog`. A headless caller supplies a
fixed policy instead (e.g. always auto-rename incoming) — the directory analog of
`HeadlessMergePolicy`.

#### 6.5.7 Where enforced

| Check | Facade (local) | `SiblingUniquenessConstraint` (soft) | `CommitValidator` (hard) |
|---|---|---|---|
| sibling-unique name | pre-check, no-clobber | warn / soft conflict post-merge | reject at commit |
| tree acyclic (move) | pre-check | — | reject |
| type-mismatch name | pre-check | — | reject |
| `Model.root` resolves to a live domain root | — | warn | reject |

The facade catches the common case early and offline; the constraint surfaces merge-time
duplicates as soft conflicts; `CommitValidator` is the backstop that never lets a malformed
structure reach a version.

### 6.6 Offline identity

New folders/models get a `ModelElementId.create()` (UUID) **at creation, offline**. Ids are
final immediately, so an offline-created model reconciles at sync with no rewrite — the same
property the domain model already relies on (spec §4.1).

---

## 7. Offline Editing & Synchronization

The lifecycle reuses `SynchronizationController` and `SyncResults` unchanged; the workspace
orchestrates it.

### 7.1 Project-space lifecycle

```mermaid
stateDiagram-v2
    [*] --> Absent
    Absent --> Local: share(projectId)  (new project, base=v0)
    Absent --> Local: checkout(projectId)  (fetch head → state.snap)
    Local --> Dirty: edit (ApiChangeRecorder records op → pending.log)
    Dirty --> Dirty: more edits
    Dirty --> Local: commit  (COMMITTED → clear pending, advance base)
    Local --> Local: update  (UP_TO_DATE / UPDATED)
    Dirty --> Conflicted: update finds hard conflict
    Conflicted --> Local: merge via HeadlessMergePolicy (MERGED)
    Conflicted --> Dirty: abort (CONFLICT, workspace untouched)
    Dirty --> Local: sync  (locked update+commit → SYNCED)
    Local --> [*]: close (persist)
```

*Figure: [vellum-offline-client-projectspace-lifecycle.svg](../diagrams/vellum-offline-client-projectspace-lifecycle.svg) — a pre-rendered version of the diagram above.*

### 7.2 Commit / update / sync sequence

```mermaid
sequenceDiagram
    actor Dev
    participant WS as Workspace SDK
    participant PS as ProjectSpace
    participant SC as SynchronizationController
    participant EP as RepositoryEndpoint
    participant SRV as Server

    Dev->>WS: edit model (offline)
    WS->>PS: ApiChangeRecorder.setAttribute(...)
    PS->>PS: record op → pending.log (durable)
    Note over Dev,PS: ...network returns...
    Dev->>WS: sync("msg")
    WS->>SC: sync(logMessage)
    SC->>EP: acquireLock(projectId)
    SC->>EP: headOf / getChanges(base, head)
    EP->>SRV: fetch incoming ops
    SC->>SC: conflict gate + Merger (if pending)
    SC->>EP: commit(base, ChangePackage, CommitToken)
    EP->>SRV: optimistic append (exactly-once via token)
    SRV-->>SC: new VersionId
    SC->>EP: releaseLock
    SC-->>WS: SyncResult(SYNCED, newBase)
    WS->>PS: clear pending, advance base, rewrite state.snap
```

*Figure: [vellum-offline-client-sync-sequence.svg](../diagrams/vellum-offline-client-sync-sequence.svg) — a pre-rendered version of the diagram above.*

### 7.3 Change tracking

Edits flow through a `ChangeRecorder` (default `ApiChangeRecorder`; EMF frontends use
`NotificationChangeRecorder`/`CommandStackChangeRecorder`/`TransactionalChangeRecorder`). Each
edit is an attribute/reference/create-delete operation appended to the durable pending log,
already carrying old/new values for reversibility. Composites group atomic units. Canonization
(`ProjectSpace.canonizePending()`) collapses redundant edits at commit (edit-then-undo stores
nothing).

### 7.4 Offline capability

Per spec §7.4 and unchanged here: operations record locally against the last base version. On
reconnect the workspace runs `update` (integrating others' work, merging if needed) then
`commit`. If the `UserSession` expired while offline, the workspace re-establishes it lazily
(re-login via stored credentials, or prompt) **before** the first server call — local editing
never blocks on session state.

---

## 8. Versioning, History & Conflict/Merge

The engine is reused verbatim (spec §8/§9); this section specifies how the offline client
**surfaces** it — turning `ConflictResult` / `MergeResult` into something a developer can act on.

### 8.1 Time-travel & history

- **Time-travel.** `VersioningEngine.resolve(projectId, VersionId)` materializes any stored
  version (nearest snapshot + replay); the workspace exposes `checkoutVersion(id, version)` into
  a detached read-only project space for inspection or diff.
- **History & diff.** `HistoryBrowser` gives per-version `VersionInfo` (author/time/message +
  `ChangeSummary`) and operation-level `Diff` (`OperationStats`) between any two versions —
  surfaced as `history` / `diff` facade calls and CLI commands.

### 8.2 One inbox, three conflict sources

An `update`/`sync` can surface conflicts from three engines. The offline client unifies them into
**one conflict inbox** (a `ConflictInbox` — blocking `Decision`s plus non-blocking soft warnings)
per sync, tagged by source and severity — so the developer sees a single list, not three:

```mermaid
graph LR
    subgraph Sources
      direction TB
      OP["operation conflicts<br/>ConflictDetector.detect<br/>(HARD | SOFT)"]
      IN["integrity soft-conflicts<br/>SoftConflictService<br/>(referential)"]
      DIR["directory name-collisions<br/>SiblingUniquenessConstraint (§6.5)<br/>(SOFT)"]
    end
    OP --> BOX["Conflict inbox (per sync)"]
    IN --> BOX
    DIR --> BOX
    BOX --> HARD["blocking: HARD → Decisions<br/>(must resolve before MERGED)"]
    BOX --> SOFT["non-blocking: SOFT → warnings<br/>(auto-merged, reported)"]
```

*Figure: [vellum-offline-client-conflict-inbox.svg](../diagrams/vellum-offline-client-conflict-inbox.svg) — a pre-rendered version of the diagram above.*

- **HARD** (operation-level element-conflicts) → `Decision`s that **block** the merge until
  resolved.
- **SOFT** (operation-level per spec §8.5 index tables, plus integrity/referential and directory
  name-collisions) → **auto-merged, then reported** as warnings the developer may fix or ignore.

### 8.3 The Decision — the unit of interaction

A `Decision(localOperations, incomingOperations)` is a connected component of mutually
hard-conflicting operations — the atom the developer resolves. The surface renders it
**semantically**, not as raw `AbstractOperation`s:

| Raw | Surfaced (structure-aware) |
|---|---|
| `AttributeOperation(id,"name","Grimm","A")` vs `(…,"Grimm","B")` | "**Grimm** (Fiction/): you renamed → *A*, incoming → *B*" |
| `SingleReferenceOperation(id,"container",…,F1,F2)` vs `(…,F1,F3)` | "**Atlas**: you moved to *Reference/*, incoming to *Archive/*" |
| `AttributeOperation(bookId,"title",…)` (both) | "**Book #42** title: yours *X*, incoming *Y*" |

Rendering resolves ids → names/paths against the checked-out project (reusing the §6.5 `view`),
so a Decision reads as "which of these two edits to *this thing* wins."

### 8.4 The `requires`-cascade disclosure

Resolving a Decision **rejects one side** — and rejection is not local:
`Merger.closeRejectionUnderRequires` drops any pending op that `requires` a rejected op (spec
§8.4). The surface **discloses that blast radius before the choice is committed**:

```
previewRejection(decision, choice):
    rejected = (choice == ACCEPT_INCOMING) ? decision.localOperations : decision.incomingOperations
    return requiresClosure(rejected, allPending)     // the ops that will ALSO be dropped
```

Example: *"Taking the incoming rename also drops your 2 dependent edits: add-Chapter,
set-summary."* Hiding this is how a merge quietly loses work — so it is shown, per Decision,
before apply.

### 8.5 Merge preview & the two-phase outcome

Merge is two-phase (decide → rewind-apply-reapply → new pending). The client runs it
**speculatively on copies** to preview the outcome before committing to it:

```mermaid
sequenceDiagram
    actor Dev
    participant WS as Workspace
    participant MG as Merger
    Dev->>WS: update --preview  (tentative policy)
    WS->>MG: merge(copy, local, incoming, policy)
    MG-->>WS: MergeResult{ decisions, mergedPending }
    WS-->>Dev: per-Decision choice + resulting pending + project diff
    alt accept
        Dev->>WS: apply → new pending, advance base (MERGED)
    else redo / abort
        Dev->>WS: change choices, or abort (workspace untouched)
    end
```

*Figure: [vellum-offline-client-merge-preview.svg](../diagrams/vellum-offline-client-merge-preview.svg) — a pre-rendered version of the diagram above.*

`MergeResult.mergedPending()` is the exact pending list the workspace will hold post-merge; a
`Diff` against pre-merge state shows the net effect — both shown before the developer commits. An
**aborted** merge (`MergeAbortedException`) leaves the workspace byte-for-byte unchanged, and the
surface says so.

### 8.6 Resolution — headless vs interactive, one pass

Both modes drive the same engine through one seam, and one pass settles **hard and soft
together** (element-conflicts via `MergeChoice`, name-collisions via the §6.5
`DirectoryConflictResolver`):

| Mode | Seam | Behavior |
|---|---|---|
| Headless (default) | `AbortOnHardConflictPolicy` | any hard conflict → `CONFLICT`, nothing applied |
| Headless (bulk) | `PreferLocalPolicy` / `PreferIncomingPolicy` | pick a side for every Decision |
| Interactive | `InteractiveMergePolicy` | prompt per Decision (accept-local / accept-incoming / view); soft collisions inline |

The interactive prompt reuses the §6.5 flow (per-item, `view` sub-view, apply-to-all); every
choice is journaled (below).

### 8.7 Provenance — what the merge discarded

A merge **silently drops one side of every hard conflict** — so the discard is recorded, never
lost. Each resolution appends a `MergeAuditEvent` to the `MergeAuditLog`: outcome, base from→to,
each hard conflict with element ids and **the side kept**
(`ACCEPT_LOCAL`/`ACCEPT_INCOMING`/`ABORT`), and which models were rewritten. Surfaced as:

> *"Merged v7→v9: kept your rename of **Grimm**; took incoming move of **Andersen**; discarded
> incoming rename of Grimm."*

The trail is queryable (`history --merges`), exportable and integrity-sealed (`MergeAuditExport`),
so "which side did we drop, and who chose?" always has an answer.

### 8.8 Surfacing through SDK / CLI

| Surface | Returns / shows |
|---|---|
| `update(localName, policy)` | `UpdateResult{ UP_TO_DATE \| UPDATED \| MERGED \| CONFLICT, decisions, softWarnings }` |
| **`conflicts <localName>`** | pending `Decision`s (semantic) + soft warnings + blast-radius per Decision |
| **`resolve <localName> [--local\|--incoming\|--interactive]`** | drives `Merger`, returns `MergeResult` |
| **`update --preview`** | the §8.5 preview (no state change) |
| `history --merges` | the `MergeAuditLog` trail |
| `status` | count of unresolved Decisions + soft warnings |

`CONFLICT` never leaves the workspace half-merged: it stays `Dirty` (§7.1), and the developer
resolves via `resolve` or re-runs `update` with a policy.

Structure and domain edits share **one per-project history**, so a cross-model refactor (create a
folder, move models, re-point a reference) surfaces, merges, and reverts as **one** unit.

---

## 9. Import / Export

Whole-workspace and per-project portability for backup and transfer. The format reuses the
codebase's neutral codec and mirrors the existing **sealed portable-bundle** pattern already used
by `MergeAuditExport` (canonical form + digest), so nothing here is a bespoke serializer.

### 9.1 The bundle — logical model

A bundle is a **`WorkspaceExport`** — the direct analog of `MergeAuditExport`: an ordered set of
entries, a deterministic `canonical` serialization, and a `digest` that **seals** it.

```
record WorkspaceExport:                         // NEW — mirrors MergeAuditExport
    FormatVersion   formatVersion               // reused protocol.FormatVersion (major, minor)
    List<ServerInfo>        servers             // connection metadata — NO secrets
    List<ProjectEntry>      projects
    List<BlobRef>           blobs               // content-addressed (§9.5)
    bytes           canonical                   // deterministic encoding of the above
    Digest          digest                      // SHA-256 seal over `canonical` (default)

record ProjectEntry:
    ProjectId       projectId
    String          localName
    ServerRef       origin
    VersionId       baseVersion
    CommitToken     commitToken                 // in-flight idempotency, so a mid-commit export resumes
    bytes           state                       // WireCodec.encodeProject(Snapshot.of(project))
    bytes           pending                     // WireCodec.encodeOps(pendingOperations)
    bytes?          mergeAudit                  // optional MergeAuditExport (§8.7)
```

**Serialization is `WireCodec`** — the same neutral encoder the pending log (`encodeOpBinary`) and
the wire already use. It carries the full operation taxonomy (typed values, nested composites)
as maps/lists/strings/numbers, **never a reflectively-deserialized domain object** — the
safe-by-construction property that makes importing an untrusted bundle tractable (§9.6).

### 9.2 Physical container

The `canonical` bytes may ship as one file or unpacked into a container that mirrors the managed
store (§5.1) for inspectability:

```mermaid
graph TB
    B["bundle.vlmx (zip/tar or dir)"]
    B --> M["manifest<br/>(formatVersion, servers, handle index, digest)"]
    B --> PJ["projects/"]
    PJ --> P1["&lt;projectId&gt;/"]
    P1 --> S["state    (WireCodec project snapshot)"]
    P1 --> PD["pending  (WireCodec ops)"]
    P1 --> H["header   (baseVersion, commitToken)"]
    P1 --> MA["merge-audit  (optional, sealed)"]
    B --> BL["blobs/  (content-addressed by hash, deduped)"]
```

*Figure: [vellum-offline-client-bundle-layout.svg](../diagrams/vellum-offline-client-bundle-layout.svg) — a pre-rendered version of the diagram above.*

`exportProject(localName, target)` emits a single-`ProjectEntry` bundle; `export(target)` emits
the whole set. The container is exactly the store artifacts plus a manifest — no new per-artifact
format to maintain.

### 9.3 Determinism & integrity seal

Export is **deterministic** so bundles diff and checksum cleanly: projects ordered by
`projectId`, operations in recorded order, map keys sorted. The `digest` seals the canonical form
exactly as `MergeAuditExport` does:

- `verify(expectedDigest)` — a recipient holding the digest out-of-band detects any alteration
  (a flipped op, a dropped entry, a swapped snapshot).
- `isIntact()` — internal self-consistency (stored digest ↔ its canonical form), catching transit
  corruption.

This is an integrity checksum, not an attributable signature; a chain-of-custody signature is a
later option behind the existing `crypto`/`signing` seams.

### 9.4 What travels, what is scrubbed

| Data | In bundle? | Note |
|---|---|---|
| `ServerInfo` (host/port/protocol/repo) | ✅ | so an import can reconnect |
| `ProjectSpaceHandle` (id, localName, origin, baseVersion) | ✅ | rebuilds the registry |
| Materialized `state` + `pending` ops | ✅ | offline-complete restore (no server needed) |
| `CommitToken` | ✅ | a mid-commit export resumes exactly-once on import |
| `MergeAuditLog` trail | ✅ (opt) | provenance travels with the project |
| Referenced blobs | ✅ | content-addressed, deduped (§9.5) |
| **Credentials / secrets** | ❌ **never** | mirrors "never commit credentials" |
| **Live `SessionId`** | ❌ | sessions are re-established at first sync, never restored |

Secret-scrubbing is the **default and non-negotiable**; there is no flag to include credentials.

### 9.5 Blobs & optional encryption

- **Blobs.** Large-value data referenced by the models (spec §14.6) is included **content-
  addressed** — each blob stored once under its hash and shared across projects/entries, so a
  bundle never duplicates a blob two models share. Import re-populates the local `BlobStore` by
  hash (idempotent: an already-present blob is skipped).
- **Encryption at rest (opt-in).** `export(target, cipher)` wraps the canonical bytes with the
  existing `PayloadCipher` (AES-GCM) under a caller key, for a bundle that leaves the machine.
  Import unwraps before decode. Orthogonal to the digest seal (integrity vs confidentiality).

### 9.6 Import is a trust boundary

A bundle can arrive from anywhere, so import validates before anything becomes live — reusing the
neutral decode and the server's `CommitValidator` checks rather than trusting the payload:

```mermaid
flowchart LR
    A["import(bundle, expectedDigest?)"] --> B{"decode (WireCodec, neutral)"}
    B --> C{"seal ok?<br/>verify / isIntact"}
    C -- no --> X["reject (IntegrityException)<br/>nothing written"]
    C -- yes --> D{"formatVersion compatible?"}
    D -- newer major --> X2["refuse (§9.7)"]
    D -- older --> E["migrate bundle format forward"]
    D -- same --> F["structural validation"]
    E --> F
    F --> G{"CommitValidator-style checks<br/>(bounded size, create-before-use,<br/>containment tree, sibling-unique §6.5)"}
    G -- fail --> X
    G -- pass --> H["reconstitute handles + registries;<br/>replay pending on state; repopulate blobs"]
```

*Figure: [vellum-offline-client-import-trust-boundary.svg](../diagrams/vellum-offline-client-import-trust-boundary.svg) — a pre-rendered version of the diagram above.*

Key properties: **neutral decode** means no deserialization-gadget can execute from a hostile
bundle (the same guarantee the Hessian allowlist gives on the wire); **seal verification** catches
tampering; **structural validation** rejects a malformed project before it reaches a
`ProjectSpace`; and a failed import leaves the target workspace untouched.

### 9.7 Two version axes — do not conflate

- **Bundle format version** (`FormatVersion`): how the *envelope* is encoded. Import refuses a
  newer major and forward-migrates an older one — the envelope's own migration, independent of any
  model content.
- **Model metamodel version**: the *domain models* inside travel as-is. Import does **not** migrate
  them; if the target server's head is under a newer metamodel, that is handled at the next
  `update`/`sync` by the existing `MigrationService` (spec §13.4) — the same path a normal checkout
  would take. Keeping these separate means a bundle restores faithfully even against an evolving
  server.

### 9.8 Import modes & collisions

- **New workspace** (`import(bundle, into=freshRoot)`) — reconstitute wholesale.
- **Merge into existing** (`import(bundle)`) — fold entries into the current workspace. On a
  `localName`/`projectId` collision with an existing handle, the same `on_conflict` policy as §6.5
  applies **at the project-handle level** (skip / rename the local alias / replace). Because ids
  are immutable, re-importing the *same* project is idempotent (matched by `projectId`, not name).

---

## 10. Near-Real-Time Synchronization (later phase)

Specified as a seam, not built in v1. The primitives already exist: `RealtimeSynchronizer`
(background `update()` loop behind an `UpdateGuard`) and `NotificationTransport` + `VersionEvent`
(best-effort server-push on commit, pull authoritative). This section pins the design so v1
doesn't foreclose it.

### 10.1 The invariant: live sits *above* the durable core

The one rule everything else follows: **`commit` remains the durable, versioned, authoritative
checkpoint.** Live sync is a *faster propagation of committed work* (and, at the frontier, a
*speculative preview* of uncommitted work) — never a replacement for commit, and never a second
source of durable truth.

```mermaid
graph LR
    subgraph Live["Live layer — ephemeral (NEW, phased)"]
      direction TB
      EV["event-driven pull<br/>(VersionEvent → update)"]
      PR["presence<br/>(who edits what — soft state)"]
      SP["speculative op stream<br/>(pre-commit preview — frontier)"]
    end
    subgraph Core["Durable core — reused, unchanged"]
      direction TB
      SC["SynchronizationController.update"]
      MG["Merger + conflict engine (§8)"]
      PS["ProjectSpace pending + commit"]
    end
    EV --> SC
    SP -. reconciled against .-> SC
    SC --> MG
    SC --> PS
    PR -. advisory only .-> Core
```

*Figure: [vellum-offline-client-live-layer.svg](../diagrams/vellum-offline-client-live-layer.svg) — a pre-rendered version of the diagram above.*

**Reading it.** Only the core writes durable state. The live layer *triggers* the core faster
(event pull), *annotates* it (presence), or *previews* it (speculation) — and speculation is
always reconciled back to the authoritative `getChanges` when the origin actually commits.

### 10.2 Three capabilities, three sub-phases

| Sub-phase | Capability | Reuses | Adds | Risk |
|---|---|---|---|---|
| **L1** | event-driven pull | `SynchronizationController`, `VersionEvent`, `Merger` | swap polling → push trigger | low |
| **L2** | presence | session identity, structure ids | ephemeral presence service | low |
| **L3** | speculative op streaming | `Merger`, `ProjectSpace` | shadow layer + reconcile-on-commit | high (channel and display built) |

L1 + L2 deliver the user-visible "collaborators sync in near-real-time." L3 is the Google-Docs-
style live-cursor tier — opt-in (`vellum.speculation.enabled`, off by default), and explicitly
speculative. Its channel, client model and display are built (§10.6) — the display in the form a
tree editor can give it: who is editing, what, and whether it collides with your pending edits.
What is not built is painting a peer's edit as model *state*, which does wait on an editor that
has somewhere to render it.

### 10.3 L1 — event-driven pull

Replace the poll cadence with a `VersionEvent` push; the pull itself is the **authoritative**
step (events are best-effort, so a missed event is caught by the next event or a slow-cadence
safety poll).

```mermaid
sequenceDiagram
    participant NT as NotificationTransport (push)
    participant RT as RealtimeSynchronizer
    participant UG as UpdateGuard
    participant SC as SynchronizationController
    participant EP as RepositoryEndpoint
    NT-->>RT: VersionEvent(projectId, newVersionId)
    RT->>UG: safe to apply now?
    alt guard defers (mid-edit / dirty)
        UG-->>RT: DEFER (queue, retry on idle)
    else clear
        UG-->>RT: PROCEED
        RT->>SC: update(headlessPolicy)
        SC->>EP: getChanges(base, head) — authoritative delta
        alt no local pending
            SC-->>RT: UPDATED (fast-path apply)
        else pending + hard conflict
            SC-->>RT: CONFLICT → pause live, surface (§8)
        end
    end
```

*Figure: [vellum-offline-client-event-pull.svg](../diagrams/vellum-offline-client-event-pull.svg) — a pre-rendered version of the diagram above.*

- **Best-effort + pull-authoritative.** A `VersionEvent` only *hints* "head moved"; the client
  pulls `getChanges(base, head)` for the real delta. Losing an event costs latency, never
  correctness — a low-frequency safety poll (e.g. 60 s) and the next event both recover it.
- **Catch-up on reconnect.** If the client was offline across many commits, one `getChanges` from
  its base to head replays them all; if that span crosses a snapshot boundary the server resolves
  from the nearest snapshot (spec §12) — bounded read cost.

### 10.4 UpdateGuard — when *not* to auto-pull

Auto-applying incoming changes while the user is mid-edit is hostile. The existing `UpdateGuard`
seam decides admissibility; this spec defines its policies:

| Policy | Applies incoming when | Use |
|---|---|---|
| `DIRECT` (exists) | always | headless bots, read-mostly |
| `defer-while-dirty` | local pending empty **and** no composite open | interactive editors (default) |
| `idle-only` | editor idle ≥ N ms | typing-heavy sessions |

Deferred events are coalesced (only head matters) and drained on the next safe boundary.
Critically, a background `update` that hits a **hard conflict never silently picks a side**: it
returns `CONFLICT`, **pauses** the live loop, and surfaces to the user for explicit resolution
(the §8 resolver / §6.5 directory resolver) — background auto-merge is limited to soft/disjoint
changes.

### 10.5 L2 — presence

Awareness, not state. Presence is **ephemeral, un-versioned, and never persisted** to a
`ProjectSpace` or the managed store.

- Granularity is the **structure node**: "Alice is editing `Fiction/Grimm`", keyed by the
  `Model`/`Folder` `ModelElementId` — reusing the reserved-structure ids (§6) so presence lines up
  with the folder overlay the user sees.
- Delivered over the same push channel (`NotificationTransport` extension) under the caller's
  session; a client only sees presence for projects it has READ on.
- **Advisory only.** Presence *warns* of a likely collision ("someone else has this model open")
  to prompt an early `sync`; it never blocks an edit. Enforcement stays with commit-time conflict
  detection — presence reduces surprises, it doesn't replace merge.

### 10.6 L3 — speculative operation streaming

Broadcasting *uncommitted* operations for instant preview. Genuinely speculative, so it needs a
strict boundary between preview and truth:

- Incoming speculative ops are applied to a **shadow layer** over the checked-out project — a
  separate, discardable overlay, **not** the durable `ProjectSpace.pending` and **not** the
  pending log.
- Local pending edits are rebased over the shadow for display via `Merger`, exactly as an
  `update` would, but **nothing is committed or persisted**.
- **Reconcile-on-commit:** when the origin client actually commits, its authoritative
  `getChanges` delta arrives (via L1) and **replaces** the shadow — the speculative ops are
  discarded and the real version applied. If the origin *abandons* its edit, the shadow is
  dropped with no trace.

```mermaid
stateDiagram-v2
    [*] --> Clean
    Clean --> Shadowed: incoming speculative ops (preview only)
    Shadowed --> Shadowed: more previews / local edits rebased for display
    Shadowed --> Clean: origin commits → L1 delta replaces shadow (authoritative)
    Shadowed --> Clean: origin abandons → drop shadow (no trace)
```

*Figure: [vellum-offline-client-speculative-shadow.svg](../diagrams/vellum-offline-client-speculative-shadow.svg) — a pre-rendered version of the diagram above.*

Because the shadow never touches durable state, a crash mid-preview loses only the preview;
recovery (§5.3) rebuilds base + real pending as always. L3 is opt-in; L1+L2 are the
near-real-time deliverable.

#### The channel — built, and the four things it had to settle

`SpeculativeShadow` modelled the lifecycle above for several releases with **nothing feeding it**;
the realtime design note said so in those words, because a class that models a feature is easy to
mistake for the feature. The channel now exists — `SpeculationTransport`/`SpeculationChannel` and
`SpeculationRegistry` in `clientkit.realtime`, `SpeculationHub`/`SpeculationEndpoint` on the
server, a WebSocket at `/speculation/{projectId}` — and building it forced four decisions:

1. **It is its own channel, not a second use of the presence socket.** Presence was tempting: it
   is already bidirectional, READ-gated, re-authorized on the heartbeat, and severed on
   revocation. But every other push channel here carries pointers and never payloads, and this one
   cannot — an uncommitted operation *is* the content, and there is nothing to pull. Sharing the
   socket would make "show me who else is here" and "fan out everyone's work-in-progress" a single
   decision. `vellum.speculation.enabled` is separate from `vellum.presence.enabled` and off by
   default, so an operator can refuse the content channel and keep presence.
2. **The server relays the payload uninterpreted.** It reads the envelope — frame type, stream
   number — and passes the operations through as an opaque JSON value, the way it passes the
   opaque presence pointer. It validates *syntax* and never *semantics*, which keeps the operation
   taxonomy entirely client-side (ADR 0001) and means one malformed frame fails at one connection
   instead of at every peer.
3. **Node-local, always — no relay.** The fleet presence binding publishes each change into a
   shared `presence_updates` table. Putting uncommitted content in a durable table would break
   both of this section's load-bearing promises at once — *never persisted*, and *dropped with no
   trace* — in the one place a trace is permanent. So peers on another node see each other's
   presence and not each other's previews. A real limitation of a multi-node deployment, recorded
   rather than quietly fixed the wrong way.
4. **Every frame is numbered, and loss fails closed.** This is the sharpest difference from the
   other two channels and the reason the rest of the design looks the way it does. A version event
   and a presence snapshot are *absolute*: a dropped one is replaced by the next, and nothing is
   wrong in between. A speculative operation is an *increment* — drop one and the preview is not
   stale, it is **fabricated**: a complete, plausible rendering of an edit that never happened.
   So frames carry a stream number from 1, the server relays it without renumbering (renumbering
   would make every stream look contiguous and hide an upstream gap), a receiver that sees a
   non-successor **drops the shadow** instead of appending, a reconnect resets both directions
   rather than resuming, and the server **announces** the frames it refuses — a cap breach or a
   malformed frame sends `abandoned` rather than being swallowed. The budget for all of this is
   that the preview was never authoritative and the peer's next commit replaces it anyway.

Two consequences are worth stating because they read as missing features. A **late joiner** gets
no preview of an edit already in flight: the hub stores no peer's in-progress work, so there is
nothing to catch it up with, and the peer's next frame is correctly refused as a gap. And a
**user's own second editor** is not previewed, because previews are keyed by origin username and
two streams under one name would interleave into a permanent gap; keying by connection id would
lift it and is not built.

#### The display — and the premise that had ruled out the best part of it

This section said for a while that the display needed "an editor with somewhere to render a
foreign in-progress change", and that the tree/form editors had nowhere. That was reasoning from
the Google-Docs picture of the feature, and it ruled out the most valuable part. A tree editor
cannot paint a peer's model state — but it can say **who** is editing, **what** they are changing,
and **whether it collides with your own pending edits**. The third is the one thing this channel
can tell a user that presence cannot, and it needs no new editor at all.

`SpeculativeView` is the rebase this section asks for. It merges the peer's speculation (as
*incoming*) over the local pending edits (as *local*) on a `Project.copy()`, exactly as an
`update` would and on a copy as §8.5's preview does, so the workspace is never touched. The policy
is `AbortOnHardConflictPolicy`, and **the abort is the finding rather than the failure** — an
inversion worth naming:

| | an `update` | a speculative display |
|---|---|---|
| a clean merge | apply it | preview it |
| an abort | stop; a human must resolve | **warn: this peer's edit will collide with yours** |

A resolving policy would have been the obvious alternative and is the wrong one: it would pick a
winner nobody chose and hand back a clean-looking preview, hiding the collision the user needs. On
a collision there is no rebased state to show — `Merger` leaves the workspace untouched on abort —
so the view reports no preview rather than the un-rebased project, which would render as a preview
the peer's edit had silently vanished from.

The rows to decorate come from each operation's **whole footprint**
(`involvedModelElements()`), not its named subject: setting `book.shelf` names only `book` and
affects the shelf too, and a row that is affected and undecorated is the failure a decoration
exists to avoid. The text comes from the same `OperationRenderer` the commit, update, merge and
history trees use, phrased in the present progressive — "ana is editing", never "ana edited",
because nothing has happened and the peer may still abandon.

`SpeculationManager` is the orchestration, and the half that is easy to overlook is that it
**publishes** as well as receives — without that there is a viewer and nothing to view. Turning a
pending list into an increment stream is the delicate part, because the list is not append-only: a
commit empties it, an undo shortens it, and `canonizePending` can rewrite it in place at the same
length. So the rule is a **prefix check**, not a length check. A length check would miss the
canonize case entirely, publish nothing, and leave every peer previewing operations that no longer
exist — with the stream numbering perfectly contiguous, so the gap rule could never catch it.

In the workbench (`SpeculationService`): the Model Explorer paints `· editing: ana (collides)` on
a project row and `· ana is editing: …` on the exact element rows, refreshing as peers type,
abandon or commit. The preference defaults **off**, unlike presence — presence publishes a
pointer, this publishes the user's uncommitted operations — and it is one flag for both
directions, so nobody can watch other people's drafts while publishing none of their own.

**Still open, and narrower than before:** painting a peer's edit as model *state* — the ghost-text
overlay a text or diagram editor could render — and remote text carets. Those do wait on an editor
this workbench does not have, which is the same wall the character-level cursors reached.
`SpeculativeView.preview()` hands such a renderer the rebased state the day it exists.

### 10.7 Offline ⇄ live transitions

Live is a mode layered on the offline-first client, entered and left cleanly:

```mermaid
stateDiagram-v2
    [*] --> Offline
    Offline --> CatchingUp: connectivity + live enabled
    CatchingUp --> Live: getChanges(base→head) applied
    Live --> Live: VersionEvent → guarded update
    Live --> Paused: hard conflict → await explicit resolve (§8)
    Paused --> Live: resolved
    Live --> Offline: disconnect / live disabled (keep editing locally)
    CatchingUp --> Offline: connection lost mid-catch-up (retry later)
```

*Figure: [vellum-offline-client-offline-live-transitions.svg](../diagrams/vellum-offline-client-offline-live-transitions.svg) — a pre-rendered version of the diagram above.*

Dropping to `Offline` is never an error — it is the client's ground state (§7.4). Editing
continues locally; reconnect re-enters `CatchingUp`.

### 10.8 Consistency, security & resource notes

- **Causality.** Each `VersionEvent` carries the new `VersionId`; a client ignores an event whose
  version it already has (idempotent) and orders application by the version chain, not event
  arrival order.
- **Divergence bound.** With events flowing, a live client trails head by at most one un-pulled
  delta plus the guard-defer window; the safety poll bounds it absolutely.
- **Security.** The push stream is authenticated by `SessionId` and scoped by per-project READ
  (`SecuredRepositoryService`); events and presence for unauthorized projects are never delivered.
- **Resource.** Push replaces busy-polling (battery/network win); events are debounced per project;
  the safety poll runs at a long cadence only as a backstop.

---

## 11. Workspace SDK (facade)

A single façade over the registries, locator, and Core SDK. Pseudo-code of the surface:

```
class WorkspaceSdk:                              // NEW — Tier A, headless
    // --- lifecycle ---
    static open(root = ~/.vellum) -> WorkspaceSdk        // locate + recover
    close()                                              // persist all

    // --- servers & sessions ---
    addServer(id, host, port, protocol, repo) -> ServerInfo
    removeServer(id)
    login(serverId, username, password, remember=false) -> UserSession
    logout(serverId)

    // --- projects ---
    share(serverId, localName, fromProject) -> ProjectSpace
    checkout(serverId, projectId, localName) -> ProjectSpace
    list() -> List<ProjectSpaceHandle>
    use(localName) -> ProjectSpace                       // materialize (lazy)
    forget(localName, purge=false)                       // drop handle (+delete state)

    // --- editing & sync (delegate to Core SDK) ---
    edit(localName) -> ApiChangeRecorder                 // records to durable pending log
    commit(localName, message) -> CommitResult
    update(localName, policy=abort, preview=false) -> UpdateResult   // preview = §8.5
    conflicts(localName) -> ConflictInbox                // Decisions + soft warnings (§8.2)
    resolve(localName, policy | resolver) -> MergeResult // §8.6
    sync(localName, message) -> SyncResult

    // --- directory (over reserved structure) ---
    dir(localName) -> DirectoryFacade                    // tree / resolve / create / rename / move / delete / search
    // move/rename/delete take on_conflict={fail|skip|rename|replace|merge} + optional DirectoryConflictResolver (§6.5)

    // --- history ---
    history(localName) -> List<VersionInfo>
    diff(localName, fromVersion, toVersion) -> Diff
    checkoutVersion(localName, version) -> ReadOnlyProjectSpace

    // --- portability (§9) ---
    export(target, cipher=none) -> WorkspaceExport          // sealed (digest); secrets scrubbed
    exportProject(localName, target, cipher=none)
    static import(bundle, into=~/.vellum, expectedDigest=none, on_conflict=fail)
```

**Invariants the facade guarantees:** every mutating call leaves the managed store durable
before returning; `use()` is idempotent (returns the live space if already open); sync calls
route through the origin server's `ServerInfo` + matching active `UserSession`, re-logging in
if expired.

---

## 12. CLI Surface

Extend the existing `cli/Cli` (which already has `login/share/checkout/use/create/set/commit/
update/sync/branch/history`) with workspace, server, and directory commands. New commands in
**bold**; existing ones gain durability by routing through `WorkspaceSdk`.

| Command | Purpose | Backing |
|---|---|---|
| **`remote add <id> <host> <port> [--hessian] <repo>`** | register a server | `addServer` |
| **`remote list`** | list servers | registry |
| `login <id> <user> <pw> [--remember]` | authenticate | `UserSession.login` |
| `share <localName> <projectId>` | publish a new project | `share` |
| `checkout <id> <projectId> <localName>` | fetch a project | `checkout` |
| **`projects`** | list local project spaces | `list` |
| `use <localName>` | select active project | `use` |
| **`ls [path]` / `tree [path]`** | browse the folder overlay | `dir().tree` |
| **`mkdir <path>`** | create a folder | `dir().createFolder` |
| **`newmodel <path> <metamodel>`** | create a model | `dir().createModel` |
| **`mv <path> <dest> [--on-conflict …]`** | rename/move a model or folder | `dir().move/rename` |
| **`rm <path> [-r]`** | delete (require-empty / cascade) | `dir().delete` |
| **`find <query> [--in <path>] [--kind …]`** | search models | `dir().search` |
| `set <id> <feature> <value>` | edit a domain element | `edit()` |
| `commit <msg>` / `update [--prefer-… \| --preview]` / `sync <msg>` | synchronize | Core SDK |
| **`conflicts`** / **`resolve [--local\|--incoming\|--interactive]`** | inspect & resolve the conflict inbox (§8.2–8.7) | `Merger` / resolvers |
| `history [--merges]` / **`diff <v1> <v2>`** | inspect versions & merge provenance | `HistoryBrowser` / `MergeAuditLog` |
| **`export <file>` / `import <file>`** | portability | `export`/`import` |

The CLI stays **headless and scriptable** (`execute(line) -> String`), and uses a
`HeadlessMergePolicy` (no interactive prompt) — the interactive resolver is a frontend concern.

---

## 13. Security & Credentials

The server-side model is reused wholesale (`SessionManager`, `AuthenticationStrategy`,
`AuthorizationStrategy`/ACL, `SecuredRepositoryService`, TLS). This section specifies the
**client-side** additions offline introduces — secret storage on the laptop, and authentication
across a disconnected gap.

### 13.1 Threat model

| Threat | Mitigation |
|---|---|
| **Laptop theft / offline disk attacker** | Secrets in OS keychain (or encrypted-file, §13.3); model data optionally encrypted at rest (§13.5). |
| **Casual disk inspection / a leaked bundle** | No secret ever in `workspace.json`, export bundles, logs, or presence (§13.9). |
| **Network MITM** | TLS with server-cert validation; `SessionId` only ever sent over TLS (§13.6). |
| **Bearer-token theft** | Live `SessionId` is not persisted; short server TTL; re-login lazily (§13.2, §13.4). |
| **Unauthorized commit** (offline edit to a project the user may not write) | Server re-authorizes every call; rejected at sync, local work preserved (§13.4, §13.7). |
| **Tampered import bundle** | Neutral decode + digest seal + structural validation (§9.6). |

### 13.2 Two secrets — and where each lives

Offline handles two distinct secrets. Conflating them is the classic mistake:

```mermaid
graph LR
    subgraph Persisted["Persisted on disk"]
      CS["CredentialStore<br/>(keychain / encrypted-file)"]
    end
    subgraph Memory["Process memory only"]
      LS["live SessionId<br/>(bearer token)"]
    end
    REG["workspace.json / bundles / logs"]
    CRED["password / refresh secret"] -->|only if --remember| CS
    CRED -->|login| SRV["server"]
    SRV -->|issues| LS
    LS -->|X-Session-Id over TLS| SRV
    CS -.->|NEVER| REG
    LS -.->|NEVER persisted| REG
```

*Figure: [vellum-offline-client-secret-residency.svg](../diagrams/vellum-offline-client-secret-residency.svg) — a pre-rendered version of the diagram above.*

- **The credential** (password or refresh secret) — persisted **only** in the `CredentialStore`,
  and **only** if the user passed `--remember`. Otherwise it lives for one login and is discarded.
- **The live `SessionId`** — a bearer token; kept **in memory only**, never written to disk. On a
  new process it is re-obtained by login (from a stored credential, or a prompt). This means a
  stolen disk yields no usable session, only (at most) an encrypted credential.

`workspace.json` persists a `UserSession` **stripped to non-secret metadata** (server ref,
username, `expiresAt`) — never the token, never the password.

### 13.3 CredentialStore — SPI, bindings, and honest limits

```
interface CredentialStore:                       // NEW
    store(serverId, username, secret)            // keyed per (serverId, username)
    load(serverId, username) -> secret?
    delete(serverId, username)
```

| Binding | Protection | Notes |
|---|---|---|
| **OS keychain** (default) | OS-enforced, unlocked with the OS login | macOS Keychain / Windows Credential Manager / libsecret. Preferred. |
| **encrypted-file** (fallback) | AES-GCM via `PayloadCipher` under a local key | Where no keychain exists (headless servers, minimal containers). |
| **in-memory** (test/embedded) | none (process only) | Never written to disk. |

**Honest residual risk on the encrypted-file binding.** An encrypted file needs a key, and that
key has to come from somewhere the client can reach unattended:

- With a **user passphrase** (prompted, argon2/PBKDF2-derived key): strong against an offline
  attacker, at a usability cost — recommended for shared/high-risk machines.
- With a **machine/user-derived key** (no passphrase): protects against *casual* disk inspection
  and against a secret copied out of the file, but **not** against an attacker who has both the
  file and the derivation inputs on the same machine — it is obfuscation-grade in that case.

The spec states this plainly rather than implying the fallback equals the keychain. Default policy:
**prefer keychain; offer passphrase-derived encrypted-file; document the residual risk** where the
no-passphrase variant is used.

Scoping: entries are keyed per `(serverId, username)`, so multi-server / multi-identity workspaces
keep credentials isolated.

### 13.4 Authentication across the offline gap

Local editing is **entirely local** — it records operations to the pending log and needs **no
session at all**. Authentication is required only when the client actually talks to the server
(share / checkout / commit / update / sync).

```mermaid
sequenceDiagram
    actor Dev
    participant WS as Workspace
    participant CS as CredentialStore
    participant SRV as Server (SecuredRepositoryService)
    Dev->>WS: edit offline (no session needed)
    Dev->>WS: sync (reconnect)
    WS->>WS: session present & unexpired?
    alt expired / absent
        WS->>CS: load(serverId, user)
        alt remembered
            CS-->>WS: credential
            WS->>SRV: login → new SessionId
        else not remembered
            WS-->>Dev: prompt for credentials
        end
    end
    WS->>SRV: commit(SessionId, …) — authorized fresh
    alt authorized
        SRV-->>WS: committed
    else AccessDeniedException
        SRV-->>WS: 403 — local work preserved, surfaced
    end
```

*Figure: [vellum-offline-client-offline-auth.svg](../diagrams/vellum-offline-client-offline-auth.svg) — a pre-rendered version of the diagram above.*

- **Lazy (re)auth.** An expired/absent session never blocks local work; it is re-established at the
  first server call — silently if remembered, else by prompt.
- **Authenticated ≠ authorized.** Being logged in says nothing about permissions. An offline edit
  to a project the user has since lost WRITE on is **created locally but rejected at commit**
  (`AccessDeniedException`). The rejection is surfaced clearly and the **local pending work is
  preserved** (not discarded) — the user can export it (§9), seek a re-grant, or discard it. The
  client never pretends an offline edit is committed.
- **No offline authorization cache.** The client stores **no** permissions and makes **no** local
  allow/deny decision — every server call is authorized fresh (§13.7), so a stale local view can
  never grant access.

### 13.5 Data at rest

Two tiers, because model data and secrets have different exposure:

- **Secrets** — always protected (keychain or encrypted-file, §13.3). Non-negotiable.
- **Model data** (`state.snap`, `pending.log`) — plaintext `WireCodec`/`Serializable` **by
  default**, for speed and inspectability. For sensitive projects, **opt-in at-rest encryption**
  seals the managed store's per-project artifacts with the same `PayloadCipher` used for export
  (§9.5), keyed via the `CredentialStore`/keychain. Default is documented as plaintext so the
  choice is explicit, not assumed.

### 13.6 Transport security

- **TLS everywhere.** The HTTPS binding (`RepositoryHttpClient.https(uri, SSLContext)`) validates
  the server certificate against a trust store; a client that cannot verify the server **fails at
  the handshake** rather than downgrading. The Hessian binding runs over the same TLS.
- **Token on TLS only.** The `X-Session-Id` header is transmitted exclusively over a verified TLS
  channel; there is no plaintext transport for authenticated calls.
- **Protocol negotiation** (`ProtocolNegotiator`) and server-side `RateLimiter`/`LoadShedder` are
  reused; the client backs off on `RateLimitedException` and drains on `NodeDrainingException`.

### 13.7 Authorization stays server-side

The workspace holds **no ACL, no roles, no cached decision**. `SecuredRepositoryService` resolves
the `SessionId` to a `Session` and authorizes the `Action` (READ / WRITE / ADMINISTER) on **every**
call; `share` grants the owner ADMIN. The offline client's only job is to carry the session and
surface the outcome — which is what makes "authenticated ≠ authorized" safe rather than a footgun.

### 13.8 Logout, rotation & deletion

- **`logout(serverId)`** — invalidates the live session server-side (`SessionManager.logout`),
  drops the in-memory token, and (with `--forget`) deletes the stored credential.
- **`removeServer(id)`** — purges the server's stored credentials for all identities.
- **Credential rotation.** If the server password changes, the stored credential goes stale; the
  next sync fails auth, prompts, and — on success — **updates** the stored credential. No silent
  retry loop against a rotated password (which could trip lockouts).

### 13.9 Audit & non-leakage

- **Server-side audit (reused).** Every call that reaches the server is audited (`AuditLog`,
  `SecurityEventShipper` → SIEM). Failed logins and access-denied at sync are recorded there.
- **Client-side provenance.** Merge decisions — which side of a conflict was discarded — are
  journaled locally (`MergeAuditLog`, §8.7); that is the client's security-relevant trail.
- **Non-leakage invariant.** Secrets appear in **exactly one** place: the `CredentialStore`. Never
  in `workspace.json`, export bundles (§9.4), presence (§10.5), logs, or error messages.

---

## 14. Non-Functional Requirements

| Concern | Requirement |
|---|---|
| **Crash safety** | Any acknowledged edit survives a crash; recovery yields base + replayed pending, never partial state. |
| **Offline completeness** | A workspace opens and edits with no network; `state.snap` removes the re-fetch dependency. |
| **Durability latency** | `SYNC_EACH` (fsync per op) vs `GROUP_COMMIT` (batched) selectable per project space (reused `DurabilityMode`). |
| **Transport independence** | All server access via `RepositoryEndpoint`; HTTP/Hessian/in-process interchangeable. |
| **Metamodel independence** | Core path is EMF-free; the EMF binding (`StructuredEmfRepository`, resource-per-model) is opt-in `provided`. |
| **Scalability** | Large models stream-checkout per partition (Tessera fragmentation on `Model.root`), not whole-project. |
| **Determinism** | Export bundles and canonized change packages are deterministic (diffable, checksummable). |
| **Security** | Secrets only in the `CredentialStore`; live token in memory only; TLS with cert validation; sessions expire and re-auth lazily; server-side authorization on every call; optional at-rest model encryption (§13). |

---

## 15. Extension Points (SPIs)

Reusing the codebase's strategy-everywhere style. **Bold** = introduced by this spec.

| Concern | SPI | Default | Production binding |
|---|---|---|---|
| **Credential storage** | **`CredentialStore`** | **encrypted-file** | **OS keychain** (Keychain / Cred Mgr / libsecret) |
| **Workspace persistence** | **`WorkspaceStore`** (behind `WorkspaceLocator`) | **filesystem managed store** | custom (e.g. encrypted volume) |
| Change recording | `ChangeRecorder` | `ApiChangeRecorder` | EMF Notification/CommandStack/Transactional |
| Server transport | `RepositoryEndpoint` | `RepositoryHttpClient` (JSON/HTTPS) | `HessianRpcClient` (Hessian, via `RemoteEndpointProvider`) |
| Conflict detection | `ConflictDetection` | `FineGrainedConflictDetection` | custom |
| Headless merge | `HeadlessMergePolicy` | `AbortOnHardConflictPolicy` | prefer-local / prefer-incoming / interactive |
| Directory delete policy | `FolderDeletePolicy` (**NEW**, over reserved structure) | require-empty | cascade |
| **Directory collision resolution** (§6.5) | **`DirectoryConflictResolver`** | **fixed policy** (auto-rename incoming) | interactive frontend resolver |
| **Sibling-name integrity** (§6.5) | **`SiblingUniquenessConstraint`** (an `IntegrityConstraint`) | **per-folder, name-based** | custom (e.g. case-insensitive/normalized) |
| Realtime trigger (§10) | `NotificationTransport` | polling `RealtimeSynchronizer` | server `VersionEvent` push (WebSocket/SSE) |
| **Auto-update admissibility** (§10.4) | `UpdateGuard` | `DIRECT` | `defer-while-dirty` / `idle-only` |
| **Presence** (§10.5) | **`PresenceService`** | none (off) | ephemeral push over the notification channel |

---

## 16. Implementation Plan

Phased so each step is independently testable and lands on the existing green suite. Every
phase reuses the Core SDK; new code is the workspace layer, persistence, and surface.

```mermaid
graph LR
    P1["P1<br/>ServerInfo +<br/>UserSession +<br/>CredentialStore"] --> P2["P2<br/>Managed store +<br/>WorkspaceLocator +<br/>state.snap recover"]
    P2 --> P3["P3<br/>Workspace aggregate +<br/>lazy ProjectSpace,<br/>route sync via handle"]
    P3 --> P4["P4<br/>DirectoryFacade over<br/>reserved structure<br/>(resolve/create/mv/rm/find)"]
    P4 --> P5["P5<br/>WorkspaceSdk facade +<br/>extended Cli commands"]
    P5 --> P6["P6<br/>Import/Export +<br/>format versioning"]
    P6 --> P7["P7 (later)<br/>L1 event pull +<br/>L2 presence +<br/>L3 speculative"]
```

*Figure: [vellum-offline-client-implementation-plan.svg](../diagrams/vellum-offline-client-implementation-plan.svg) — a pre-rendered version of the diagram above.*

**P1 — Connections & identity (§13).** `ServerInfo` (+`endpoint()` factory over the existing
clients), client-side `UserSession` (login/refresh/expiry over `RepositoryHttpClient.login`),
`CredentialStore` SPI with in-memory + encrypted-file (passphrase- and machine-key variants) +
keychain bindings. *Tests:* endpoint selection per protocol; session expiry & lazy re-login;
live `SessionId` never written to disk; secret never in `workspace.json`; credential keyed per
`(serverId, username)`; authenticated≠authorized (offline edit → `AccessDeniedException` at
commit, pending work preserved); credential rotation updates the store without a retry loop.

**P2 — Managed store & recovery.** Filesystem store layout; `WorkspaceLocator.locate/persist/
recover`; add `state.snap` materialized persistence and offline `recover` (base = snap + replay
pending, no server). *Tests:* open offline; crash mid-op → torn record dropped, state intact;
atomic snap rename.

**P3 — Workspace aggregate.** `Workspace` + `ProjectSpaceHandle`; lazy `use()`; construct
`SynchronizationController` per handle from origin `ServerInfo` + `UserSession`; persist on
every mutation. *Tests:* two project spaces from two servers in one workspace; commit/update/
sync routed correctly; reopen restores handles.

**P4 — Directory facade & collisions.** `DirectoryFacade` over the reserved structure
(`resolve`/`pathOf`, create/rename/move/delete emitting the structure operations, search); the
`SiblingUniquenessConstraint`; and the three-surface collision UX (§6.5) — facade no-clobber
pre-check, `on_conflict` strategies with deterministic id-hash auto-rename, and the
`DirectoryConflictResolver` seam wired into `update`/`sync` for merge-time soft collisions.
*Tests:* path↔id round-trip; local move no-clobber + each strategy; type-mismatch/cycle hard
reject; offline create gets a final id; two clients' same-name creates auto-rename distinctly
(no re-collision); element-conflict (same id) stays a hard merge while name-collision resolves
soft; commit-time rejection → update → re-commit loop.

**P5 — SDK & CLI.** `WorkspaceSdk` façade; extend `cli/Cli` with `remote/projects/ls/tree/
mkdir/newmodel/mv/rm/find/diff` plus the conflict surface (`conflicts`, `resolve`,
`update --preview`, `history --merges`) over §8.2–8.7, and route existing verbs through the SDK
(gaining durability). *Tests:* scripted `execute(line)` end-to-end; the conflict inbox unifies
operation + integrity + directory sources; a Decision renders semantically with its
requires-blast-radius; `--preview` mutates nothing; merge provenance is journaled; durable across
a simulated restart.

**P6 — Import/Export (§9).** `WorkspaceExport` over `WireCodec` (mirroring `MergeAuditExport`):
deterministic canonical form + digest seal, secret-scrubbed, content-addressed blobs, optional
`PayloadCipher` at-rest encryption, and import as a trust boundary (neutral decode → seal verify →
`FormatVersion` gate → `CommitValidator`-style structural validation → reconstitute). *Tests:*
export→import round-trip; deterministic bytes; tampered bundle fails `verify`; secrets/session
absent; blob dedup on import; newer-major refused / older migrated; malformed project rejected
before it becomes a `ProjectSpace`; re-import of the same `projectId` idempotent; handle-level
collision policy.

**P7 — Near-real-time (later, §10).** Three independently-shippable sub-phases, all over the §8
engine with commit remaining the durable checkpoint:

- **L1 — event-driven pull.** Swap `RealtimeSynchronizer` polling for `VersionEvent` push over
  `NotificationTransport`; pull stays authoritative; `UpdateGuard` policies (`defer-while-dirty`,
  `idle-only`) gate application; a background hard conflict pauses and surfaces, never auto-picks.
  *Tests:* event triggers an authoritative pull; missed event recovered by safety poll; guard
  defers while dirty then drains; hard conflict pauses the loop.
- **L2 — presence.** Ephemeral `PresenceService` over the push channel, keyed by structure ids,
  READ-scoped, never persisted, advisory-only. *Tests:* presence delivered only for authorized
  projects; not written to any `ProjectSpace`/store; never blocks an edit.
- **L3 — speculative op streaming (optional, channel built).** Shadow-layer preview of uncommitted
  ops, reconciled to the authoritative `getChanges` on the origin's commit and dropped on
  abandon, over a WebSocket at `/speculation/{id}` (`vellum.speculation.enabled`, off by default).
  *Tests:* shadow never enters the pending log; commit replaces the shadow and removes the overlay
  so the change is not rendered twice; crash mid-preview loses only the preview; a numbered stream
  with a gap in it drops the preview rather than showing part of an edit; the rebase-for-display reports a
  *collision* with the local pending edits before the peer commits, which is what this tier can say and presence
  cannot. *Not built:* painting a peer's edit as model state, and remote text carets — both wait on an editor this
  workbench does not have.

---

## Appendix A — Code Structure

How the offline client lands in the repo: package layout, dependency boundaries, and the path to
a future module split. All new code is **additive** — nothing in the Core SDK, server, or tests
moves.

### A.1 Module strategy — single module now, split-*ready* boundaries

The repo is one Maven module, one artifact (`repository.jar`).

| Option | What | Verdict |
|---|---|---|
| **A. Additive packages, one module** | New packages under the base package; still one jar | zero churn, tests keep passing |
| **B. Multi-module reactor** | Split `core`/`client`/`server`/`transport`/`emf`/`cli` | real value (a client app shouldn't pull `server/`), but a large refactor — defer |
| **C. A now, boundaries drawn for B** | Do A, keep dependencies clean so B is later mechanical | **Recommended** |

A and C differ only in **discipline**: if the offline-client code never reaches into `server/`
internals (only `RepositoryEndpoint`), the future `repository-client` module falls out for free.
The work now is dependency hygiene, not module descriptors.

### A.2 Package layout (additive, under `com.humanfactor.emf.repository`)

The existing `client/` package *is* the Tier-A Core SDK (flat). The offline client is the layer
**above** it — nest it under a `client.workspace` umbrella, mirroring how `server.*` / `transport.*`
/ `admin.*` are already split:

```
client/                         # existing Core SDK — leave flat, unchanged
  workspace/                    # NEW umbrella — the aggregation layer
    Workspace, ProjectSpaceHandle,
    WorkspaceLocator, WorkspaceStore (SPI) + FilesystemWorkspaceStore
    ServerInfo, UserSession                 # small — keep in the umbrella root
    credential/                             # own sub-pkg: SPI + bindings + deps
      CredentialStore, InMemoryCredentialStore, EncryptedFileCredentialStore
      keychain/  KeychainCredentialStore    # optional/provided dep (A.4)
    directory/                              # folder-overlay surface
      DirectoryFacade, DirectoryConflictResolver, FolderDeletePolicy,
      Structure (STRUCTURE_ROOT + feature-name constants)
    exchange/                               # import / export
      WorkspaceExport, ProjectEntry, BundleCodec
    WorkspaceSdk                            # the façade
```

- **Umbrella, not fragments.** One `client.workspace` unit keeps the offline client discoverable
  and leaves the Core SDK untouched. `ServerInfo`/`UserSession` sit in the root; only `credential/`
  and `directory/` earn sub-packages because each carries an SPI plus multiple bindings.
- **No moving existing types.** `ProjectSpace` et al. stay put; relocating them would break imports
  across the test tree for no benefit.

### A.3 Cross-cutting placement — one feature, three packages

The directory's sibling-uniqueness rule does **not** live entirely in `client.workspace.directory`;
it follows the repo's by-concern homes:

| Piece | Package | Why |
|---|---|---|
| `DirectoryFacade`, resolver, delete policy | `client.workspace.directory` | client-side surface |
| `SiblingUniquenessConstraint` (soft) | existing `integrity/` | it's an `IntegrityConstraint`, beside `ReferentialIntegrityConstraint` |
| hard sibling / acyclic check | existing `validation/` | it extends `CommitValidator` |

### A.4 Dependency boundaries

```mermaid
graph LR
    subgraph client_workspace["client.workspace.* — NEW"]
      direction TB
      SDK["WorkspaceSdk"]
      DIRP["directory / credential / exchange"]
    end
    subgraph coresdk["client.* — Core SDK (reused)"]
      direction TB
      PS["ProjectSpace / SynchronizationController"]
    end
    subgraph corealg["core — model / operation / change / version / conflict / merge"]
      direction TB
      ALG["operation algebra"]
    end
    EP["RepositoryEndpoint<br/>(transport client stubs)"]
    SRV["server.* (internals)"]
    EMF["emf.* (provided)"]
    KC["keychain lib (provided, optional)"]

    client_workspace --> coresdk --> corealg
    client_workspace --> EP
    client_workspace -.->|credential.keychain only| KC
    client_workspace -.->|NEVER| SRV
    EMF -.->|provided binding| coresdk
```

*Figure: [vellum-offline-client-code-structure.svg](../diagrams/vellum-offline-client-code-structure.svg) — a pre-rendered version of the diagram above.*

Three hard rules:

- **EMF-free core stays EMF-free.** The Workspace layer is metamodel-agnostic (over
  `ApiChangeRecorder` and the metamodel-agnostic `Project`). The directory overlay is *ordinary
  operations* on reserved-structure elements, so `DirectoryFacade` is EMF-free; only the
  resource-per-model materialization (`StructuredEmfRepository`, `ResourcePerModelMapper`) stays in
  `emf/` as a `provided` binding. No `org.eclipse.emf` import in `client.workspace.*`.
- **Optional deps use `provided` scope**, like EMF/Hessian. OS-keychain access lives behind a
  `provided` optional dependency in `credential/keychain/`, so the JDK-only default (encrypted-file)
  adds **no** new hard dependency to the core jar.
- **Client → endpoint, not server.** `client.workspace.*` depends on `RepositoryEndpoint` + client
  stubs + value types (`security` session records, `change`, `version`) — **never** on `server/`
  internals. The one exception, the CLI's in-process demo REPL wiring a `SecuredRepositoryService`,
  stays in `cli/`, keeping the SDK server-free (and the future module split clean).

### A.5 SPI pattern

New SPIs (`CredentialStore`, `WorkspaceStore`, `DirectoryConflictResolver`, `PresenceService`,
`FolderDeletePolicy`) follow the repo's established form: **interface + default binding co-located,
production binding separate, wired by constructor/factory** (the repo injects strategies via
constructors, not `ServiceLoader`) — consistent with `AuthenticationStrategy` / `InMemory…` /
`Ldap…` and the §15 table.

### A.6 CLI structuring

`cli/Cli` is one class with a big `execute(line)` switch. Two options as the workspace commands land:

- **Thin route-through (recommended now):** `Cli` stays the parser; each command calls
  `WorkspaceSdk`. Logic lives in the SDK; lowest risk.
- **Command objects (`cli/command/*`):** refactor the switch into a registry — cleaner past ~25
  commands, but a refactor of a tested class. Revisit only if `Cli` gets unwieldy.

### A.7 Test tree & the future module cut

- **Mirror packages** in `src/test/java` (repo convention), plus one end-to-end integration test in
  the spirit of `LdapH2IntegrationTest`: open → offline edit → crash/recover → reconnect → sync,
  exercising keychain vs encrypted-file and the authenticated≠authorized path.
- **When B happens**, the clean cut is `repository-core` (model/operation/change/version/conflict/
  merge) · `repository-client` (`client/` + `client.workspace`, on core + transport-client) ·
  `repository-server` · `repository-transport-*` · `repository-emf` (provided) · `repository-cli`.
  The boundaries above are drawn so no would-be module has a cyclic dependency on another — the
  whole point of choosing C over plain A.

### A.8 Class inventory per package

Implementation-ready sketch. **NEW** unless marked *reused*. `SPI` = pluggable interface;
`rec` = record; `enum`. Responsibilities are one line; signatures are in the body sections cited.

**`client.workspace`** — the aggregation layer's root.

| Class | Kind | Responsibility |
|---|---|---|
| `Workspace` | NEW | aggregate root; owns handle/server/session registries; lazy `open(handle)` (§4.1) |
| `ProjectSpaceHandle` | rec | durable descriptor: `projectId`, `localName`, `origin`, `baseVersion`, `stateDir` (§4.1) |
| `WorkspaceLocator` | NEW | `locate` / `persist` / `recover` — the only toucher of the store (§4.5, §5.3) |
| `WorkspaceStore` | SPI | persistence backend behind the locator (§15) |
| `FilesystemWorkspaceStore` | NEW | default managed-store impl (§5.1) |
| `ServerInfo` | rec | host/port/protocol/repo + `endpoint()` factory (§4.3) |
| `ServerRef` | rec | lightweight id handle to a `ServerInfo` (used by handles/sessions) |
| `Protocol` | enum | `HTTPS` / `HESSIAN` / `IN_PROCESS` |
| `UserSession` | NEW | client session: `ServerRef` + username + `SessionId` + `expiresAt`; `login` / `isActive` (§4.4) |
| `WorkspaceSdk` | NEW | the façade over everything (§11) |
| `ConflictInbox` | rec | `Decision`s + soft warnings, returned by `conflicts()` (§8.2) |

**`client.workspace.credential`** — secret storage (own sub-pkg: carries deps).

| Class | Kind | Responsibility |
|---|---|---|
| `CredentialStore` | SPI | `store` / `load` / `delete`, keyed per `(serverId, username)` (§13.3) |
| `InMemoryCredentialStore` | NEW | test/embedded default |
| `EncryptedFileCredentialStore` | NEW | AES-GCM via reused `PayloadCipher`; passphrase- & machine-key variants |
| `Secret` | rec | zeroable secret wrapper (avoid `String` interning of passwords) |
| `keychain.KeychainCredentialStore` | NEW | OS keychain binding — **provided** optional dep (§13.3, A.4) |
| `keychain.NativeKeychain` | SPI | thin seam over the platform lib (Keychain / Cred Mgr / libsecret) |

**`client.workspace.directory`** — the folder-overlay surface (EMF-free).

| Class | Kind | Responsibility |
|---|---|---|
| `DirectoryFacade` | NEW | `tree` / `resolve` / `pathOf` / `create*` / `rename` / `move` / `delete` / `search` (§6) |
| `Structure` | NEW | reserved-structure constants: `STRUCTURE_ROOT` id, feature/type names (EMF-free) (§6.1) |
| `DirNode` | rec | node view: `id`, `name`, `kind`, `path` |
| `NodeKind` | enum | `FOLDER` / `MODEL` |
| `OnConflict` | enum | `FAIL` / `SKIP` / `RENAME` / `REPLACE` / `MERGE` (§6.5.4) |
| `Collision` | rec | existing vs incoming node + kind (§6.5) |
| `DirectoryConflictResolver` | SPI | `resolve(Collision) → Resolution` (§6.5.6) |
| `Resolution` | rec | `SKIP` / `RENAME(name)` / `REPLACE(disposition)` / `MERGE` |
| `FolderDeletePolicy` | SPI | require-empty (default) vs cascade (§15) |
| `AutoRename` | NEW | deterministic id-hash suffixing (§6.5.5) |
| `SearchQuery` / `SearchResult` | rec | faceted query + `(id, path, kind)` hits (§6.4) |

**`client.workspace.exchange`** — import/export (§9).

| Class | Kind | Responsibility |
|---|---|---|
| `WorkspaceExport` | rec | sealed bundle: `formatVersion`, servers, projects, blobs, `canonical`, `digest`; `verify`/`isIntact` (§9.1) |
| `ProjectEntry` | rec | per-project `state` + `pending` + `commitToken` + optional `mergeAudit` (§9.1) |
| `BlobRef` | rec | content-addressed blob hash (§9.5) |
| `BundleCodec` | NEW | deterministic encode/decode over reused `WireCodec` + digest seal (§9.3) |
| `WorkspaceExporter` | NEW | drives `export` / `exportProject`, secret-scrubbed (§9.4) |
| `WorkspaceImporter` | NEW | the trust boundary: decode → verify → format gate → validate → reconstitute (§9.6) |

**`client.workspace.realtime`** *(later phase, §10)* — extends the reused `RealtimeSynchronizer`.

| Class | Kind | Responsibility |
|---|---|---|
| `DeferWhileDirtyGuard` | NEW | `UpdateGuard` policy: apply only when pending empty & no composite open (§10.4) |
| `IdleOnlyGuard` | NEW | `UpdateGuard` policy: apply after editor idle ≥ N (§10.4) |
| `PresenceService` | SPI | ephemeral, READ-scoped presence keyed by structure ids (§10.5) |
| `Presence` | rec | `(user, structureNodeId, since)` — never persisted |
| `SpeculativeShadow` | NEW | L3 discardable preview overlay, reconciled on commit (§10.6) |
| `SpeculationTransport` | SPI | the channel that streams a peer's uncommitted ops (§10.6) — kit seam + WebSocket binding |
| `SpeculativeView` | NEW | §10.6's rebase for display: the preview, the rows to decorate, and the collision with local pending |
| `SpeculationManager` | NEW | publishes the local pending stream and serves the per-peer views (§10.6) |
| `SpeculationRegistry` | NEW | one shadow per peer per project; drops a stream with a gap rather than showing it (§10.6) |

**Cross-cutting — companions in existing packages** (per A.3, not under `client.workspace`).

| Class | Package | Kind | Responsibility |
|---|---|---|---|
| `SiblingUniquenessConstraint` | `integrity/` | NEW | per-folder name uniqueness as an `IntegrityConstraint` (soft) (§6.4) |
| structure checks | `validation/` | NEW | sibling-unique + acyclic hard checks in `CommitValidator` (§6.5.7) |
| workspace commands | `cli/` | NEW | `remote`/`login`/`ls`/`tree`/`mv`/`conflicts`/`resolve`/`export`… routed through `WorkspaceSdk` (§12) |

Reused throughout and **not** re-listed: `ProjectSpace`, `SynchronizationController`,
`ApiChangeRecorder`, `Merger`/`HeadlessMergePolicy`/`InteractiveMergePolicy`, `MergeAuditLog`,
`ConflictDetector`, `RepositoryEndpoint` (+HTTP/Hessian stubs), `SessionId`/`Credentials`,
`CommitToken`, `ChangePackage`, `Snapshot`, `WireCodec`, `VersionId`/`ModelElementId`,
`HistoryBrowser`, `RealtimeSynchronizer`/`UpdateGuard`, `NotificationTransport`/`VersionEvent`,
`PayloadCipher`, `BlobStore`, `MigrationService`.

---

*End of specification.*


## Reconciled against the code

The Status line above records that this note is the **pre-implementation spec** and that the code is
authoritative where the two differ. This section is that reconciliation, done the cheap and durable way: rather
than rewrite a design document into a description of its own outcome, it maps the **sketch vocabulary below to
the built vocabulary**, so a reader who greps a name from this note lands on the type that actually exists.
Everything not listed was checked and matches.

| In this note | Built as |
|---|---|
| `ProjectStructure` | **still `ProjectStructure`** — it is an EClass in `structure.ecore`, not a Java type. The client-side Java view of the same tree is `client.workspace.directory.{Structure,DirNode}`; `Structure` is a constants holder (`STRUCTURE_ROOT` + the feature names), not a rename of this EClass. |
| `StructureNode` | `client.workspace.directory.DirNode` |
| `FOLDER` / `MODEL` node kinds | `NodeKind.{FOLDER,MODEL}` (plus `FILE`, added later) — the client-side projection of the `Folder`/`Model` EClasses, which keep their own names in `structure.ecore` |

`Offline`, `Dirty`, `CatchingUp` and the other lifecycle words in this spec are **prose state names**, not
types — no class or enum carries them, and none is needed: the conditions they describe are read from
`ProjectSpace.hasUncommittedChanges()`, the pending log, and `ConnectivityMonitor`.

Verified unchanged: `ProjectSpace`, `PendingLog`, `DurablePendingLog`, `Workspace`, `WorkspaceStore`,
`FilesystemWorkspaceStore`, `WorkspaceSdk`, and the `ACCEPT_LOCAL`/`ACCEPT_INCOMING`/`ABORT` merge vocabulary.
The browser realisation of this same spec (ADR 0015) uses its own names — `@emf-vellum/client`, `PendingLogStore`,
`WorkspaceHost` — and is pinned to the Java line by the merge-parity corpus rather than by shared identifiers.
