# Vellum Workbench — Drill-down: Share & Checkout (M4)

- **Status:** ✅ **M4 complete.** Server APIs (listProjects/deleteProject/branches) + Model Repositories view done. **Checkout / Checkout Branch**, **Share**, Share's source — **Import Model** (EMF `.xmi` → LOCAL project, M2 onboarding) — and **Delete on server** all wired (RCP, over the kit-tested `WorkspaceView.checkout`/`.share`/`.createLocal` and `ModelRepositoriesModel.deleteProject`). Delete-on-server is destructive → context-menu only (not the Vellum top menu), typed-confirmation gated (input must equal the project id), and re-lists the view on success.
- **Parent:** [vellum-rcp-application.md](vellum-rcp-application.md) (§7.2, §7.3, M4)
- **Grounded in:** `server/SecuredRepositoryService.{share,checkout,checkoutVersion}`, `api/CheckoutResult`,
  `client/…/RepositoryHttpClient.{share,checkout,checkoutVersion,branches}`, `emf/StructuredEmfRepository`,
  `client/Workspace`/`ProjectSpace`; security gating reuses the project-role model of
  [vellum-rcp-local-server-and-acl.md](vellum-rcp-local-server-and-acl.md).

The **Model Repositories** view and its context menu (reference prototype: *Checkout…*, *Checkout Branch…*,
*Delete on server*), plus **Share** for local projects. The sync primitives exist; M4 adds the two dialogs, the
repository tree, and **two small server APIs** the prototype needs but the code lacks (list projects, delete
project).

---

## 1. Project lifecycle

```mermaid
stateDiagram-v2
  [*] --> LOCAL: New project (workspace only)
  LOCAL --> SHARED: Share → server v0 (owner = ADMIN)
  SHARED --> SHARED: commit / update
  [*] --> ONSERVER: (exists on a server)
  ONSERVER --> CHECKED_OUT: Checkout / Checkout Branch
  CHECKED_OUT --> CHECKED_OUT: commit / update / merge
  ONSERVER --> GONE: Delete on server (owner)
  CHECKED_OUT --> ORPHANED: server project deleted
```

## 2. SDK surface

| Need | Surface | Status |
|---|---|---|
| share local → server | `share(sid, projectId, Project, LogMessage) → Version` (grants owner ADMIN) | exists |
| EMF-level share | `StructuredEmfRepository.share(client, projectId, ResourceSet, …) → VersionId` | exists |
| checkout HEAD / branch | `checkout(sid, projectId[, branch]) → CheckoutResult` | exists |
| EMF-level checkout | `StructuredEmfRepository.checkout(client, projectId, into ResourceSet, structurePkg, baseUri) → Checkout` | exists |
| checkout a version (read-only) | `checkoutVersion(sid, projectId, versionId)` (see M7) | exists |
| list branches | `client.branches(projectId) → List<String>` | exists |
| streaming checkout | `checkoutStream` / `checkoutVersionStream` (large projects) | exists |
| **list a server's projects** | — | **gap (§3)** |
| **delete a project on the server** | — | **gap (§3)** |

## 3. Two required server extensions

The Model Repositories view must **enumerate** a server's projects, and the *Delete on server* action must
**remove** one. Both are additive and reuse the project-role gate from the ACL drill-down (READ to see,
ADMINISTER to delete) — not the operator role.

```text
// repository-server (SecuredRepositoryService) + transport + client

listProjects(sid) -> List<ProjectInfo>:
    session = sessions.resolve(sid)                         // authenticated
    return [ ProjectInfo(id, headOf(id, trunk)) for id in allProjectIds
             if authorizeQuietly(session, id, READ) ]        // only projects the caller may read
    // wire: GET /projects ; client: projects() -> List<ProjectInfo>

deleteProject(sid, projectId, confirmation) -> void:
    guard(sid, projectId, ADMINISTER)                       // project owner, NOT server-operator
    require confirmation == projectId                        // typed confirm (mirrors deleteTenant)
    versioning.deleteProject(projectId)                     // drop the version log, branches and tags;
                                                             // the ACL goes before the id is used again
    // blob GC reachability drops with the versions (M9 §7)
    audit("project-delete", projectId)
    // wire: POST /projects/{id}/delete {confirm} ; client: deleteProject(id, confirm)
```

| Op | Gate | Notes |
|---|---|---|
| `listProjects` | READ (per project, filtered) | never lists projects the caller can't read. |
| `deleteProject` | ADMINISTER (project owner) | typed confirmation; audited; destructive. |

## 4. Share (local → server)

```mermaid
sequenceDiagram
  actor U as User
  participant D as Share dialog
  participant SR as StructuredEmfRepository
  participant C as client
  participant S as server
  U->>D: Share "Clients" → pick server + initial log
  D->>SR: share(client, projectId, workspace ResourceSet, log)
  SR->>SR: serialize structure + per-model resources into one Project
  SR->>C: share(projectId, Project, log)
  C->>S: share
  S-->>C: v0 + grantOwner(caller = ADMIN)
  C-->>D: SHARED @ v0
  D-->>U: project promoted to SHARED — History enabled
```

- The Share dialog collects **target server**, **project name/id**, and an **initial log message**.
- `StructuredEmfRepository.share` serializes the workspace `ResourceSet` (structure resource + one resource per
  model, per M2) into the single initial `Project`; the sharer becomes the project **ADMIN** (`grantOwner`), which
  is what makes project-owner ACL (M8) work.

## 5. Checkout / Checkout Branch (server → workspace)

```mermaid
sequenceDiagram
  actor U as User
  participant RB as Model Repositories
  participant C as client
  participant SR as StructuredEmfRepository
  participant W as Workspace
  U->>RB: expand server → (projects() list) → select "TestProject"
  opt Checkout Branch
    RB->>C: branches(projectId)
    C-->>RB: [trunk, April, …] → user picks one
  end
  U->>RB: Checkout [branch]
  RB->>C: checkout(projectId, branch) → CheckoutResult(Project, base)
  RB->>SR: checkout(client, projectId, into new ResourceSet, structurePkg, baseUri)
  SR-->>W: materialize folders/models → new CHECKED_OUT ProjectSpace(base)
  W-->>U: project appears in Model Explorer — recorder installed
```

- **Metamodel guard (M2 handoff):** materializing needs the project's `EPackage`(s) registered. If missing, prompt
  *Import Ecore* (or install the bundle) before completing — the M2 edge case.
- **Large projects:** offer `checkoutStream` (progress `Job`, no whole-project buffering).
- On success a fresh `ProjectSpace` is created at `base`, and the change recorder (M2) is installed so subsequent
  edits record onto its pending change package.

## 6. Delete on server

```mermaid
sequenceDiagram
  actor O as Project owner
  participant RB as Model Repositories
  participant C as client
  participant S as server (extended)
  O->>RB: Delete on server "TestProject"
  RB-->>O: confirm (type project name)
  O->>RB: confirmed
  RB->>C: deleteProject(projectId, confirm)
  C->>S: POST /projects/{id}/delete
  S->>S: authorize ADMINISTER · drop versions/branches/ACL · audit
  S-->>RB: ok
  RB-->>O: project removed from server tree
  Note over RB: local CHECKED_OUT copies become ORPHANED —<br/>offer Keep-local (detach) or Remove
```

## 7. Model Repositories view model

```mermaid
classDiagram
  class ModelRepositoriesView {
    +servers: ServerNode[*]
    +addServer() / login() / logout()
  }
  class ServerNode {
    +info: ServerInfo (url, transport)
    +session: SessionId?
    +projects: ProjectSpaceView[*]  ~via projects()~
  }
  class ProjectSpaceView {
    +id
    +actions: Checkout / Checkout Branch / Delete on server
  }
  ModelRepositoriesView o-- ServerNode
  ServerNode o-- ProjectSpaceView
```

- A server node is populated by `projects()` after login (§3); *Local Vellum* (M3) is just another server node.
- Actions enable by role: *Checkout*/*Checkout Branch* need READ; *Delete on server* needs ADMINISTER (owner).

## 8. Workspace state & persistence

- The `Workspace` records each `ProjectSpaceHandle` (LOCAL/SHARED/CHECKED_OUT), its `ProjectSpace`, origin server, and
  branch — persisted under the Eclipse workspace so state survives restart (parent §5, §11).
- Re-opening reconnects a CHECKED_OUT project to its server for commit/update; an ORPHANED one stays editable
  locally (a detached LOCAL project).

## 9. Edge cases

| Case | Handling |
|---|---|
| Checkout, metamodel not registered | prompt *Import Ecore* / install bundle (M2), then complete. |
| Share an already-shared project | disabled; offer *Commit* instead. |
| Name/id collision on share | reject with a clear message; suggest a new id. |
| Offline / logged out | Share/Checkout/Delete disabled with reason; local editing still works. |
| Delete with outstanding checkouts | server delete succeeds; local copies → ORPHANED (Keep-local or Remove). |
| Large project | streaming checkout with progress + cancel. |

## 10. Extensibility

- **Transport per server:** `ServerInfo.transport` selects HTTP/JSON (default) or Hessian via the existing
  `RemoteEndpointProvider` SPI — the dialogs are transport-agnostic.
- **Server discovery:** the add-server dialog is the one place to plug alternative discovery (e.g. a fixed
  corporate list).

## 11. Testing (M4)

- **Server/SDK:** `listProjects` filters by READ; `deleteProject` needs ADMINISTER + confirmation, drops
  versions/branches/tags, and lets GC reclaim the blobs (M9). A later project of the same id does not inherit
  the ACL.
- **Integration:** share → another client `projects()` sees it → checkout → equal graph (ids preserved, M2);
  checkout a non-default branch; delete → checked-out copy becomes orphaned.
- **UI (SWTBot):** Share dialog, repository tree populate/login, Checkout + Checkout-Branch, Delete-on-server
  confirm, and the not-registered-metamodel prompt.

## 12. Steps feeding M4

1. **`listProjects` + `deleteProject`** (server + transport + client) **+ tests** — additive, project-role gated.
2. **Model Repositories view** — server tree, login/logout, `projects()` population, context menu.
3. **Share dialog** → `StructuredEmfRepository.share` (server + name + log); promote LOCAL → SHARED.
4. **Checkout / Checkout Branch** → `checkout` + `StructuredEmfRepository.checkout`; new `ProjectSpace` + recorder;
   metamodel-guard handoff to M2; streaming option.
5. **Delete on server** — confirm + `deleteProject`; orphan handling.
6. **Persistence + tests** — workspace handles survive restart; the round-trip/branch/delete matrices.

Step 1 is headless server/SDK; 2–6 are RCP. M4 is the plumbing M5 (commit/update) and M7 (history) sit on.
