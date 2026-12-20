# ADR 0016 — A unified `WorkspaceAdmin` facade for managing local client state

- **Status:** **Accepted — steps 1–5 implemented**, step 6 (the parity checklist) written. It stopped
  being a proposal once the phasing shipped; the step-by-step record below is kept as history. Step 1: `WorkspaceFacade.revert()`, atomic registry-aware
  `forget()`, `forgetAllWorkspaces()`. Step 2: `WorkspaceStore.reset()` (Memory + IndexedDB), `WorkspaceHost.usage()` /
  `WorkspaceFacade.usage()`, and the main-thread `workspaceUsage()` + `resetWorkspaces()` helpers. Step 3: a persisted
  `SettingsStore` (KV) and `ConflictPolicyStore` (per-project override + workspace default + effective-change listeners)
  over a new `WorkspaceStore` settings blob. Step 4: a `ConnectivityMonitor` (online / offline / checking, classifying
  `NetworkError` vs domain errors, `observe` / `checkNow` / navigator binding) and an opt-in `SessionStore` (`Memory` /
  `WebStorage`, off by default, with a documented threat model). Step 5: cache bounds/eviction/usage in **both** kits —
  the web read cache gains a `maxEntries` LRU cap (`trimReadCache` / `readCacheUsage`) and the Java `LocalBlobCache`
  becomes a byte-budgeted LRU (`bytes()` / `clear()` / `evict()`). Unit-tested (`LocalBlobCacheTest` 6/6 on the Java side; the
  web suite is green — its size is stated once and dated in [IMPLEMENTATION.md](../../IMPLEMENTATION.md)
  rather than pinned into an ADR that would then have to track it). Step 6: the Java↔web parity checklist — [workspace-admin-parity.md](../design/workspace-admin-parity.md).
  All six phasing steps landed. Beyond them, the parity-note follow-ons FO-0/FO-1/FO-2 are now built: the
  **web `WorkspaceAdmin`** (`src/admin/workspace-admin.ts`), and the **Java arc** — `WorkspaceView.usage()` /
  `WorkspaceStorageReport` (FO-1), `WorkspaceView.forgetAll()` / `reset()` (FO-2), and the **Java `WorkspaceAdmin`**
  (`repository-clientkit/.../WorkspaceAdmin.java`) aggregator (FO-0). Both kits now expose the single named facade over
  the same surface. FO-3 (web commit-token introspection — `WorkspaceHost.pendingCommit()` / `clearStuckCommit()`,
  through the facade and admin) is now built too, so **every parity-checklist row is green** — the two kits are at full
  parity. The [checklist](../design/workspace-admin-parity.md) records the deliberate divergences that remain by design
  (browser credential threat model; footprint metric).
- **Date:** 2026-08-25
- **Deciders:** Vellum maintainers
- **Related:** [ADR 0004](0004-offline-client-kit.md) (the SWT-free `repository-clientkit`),
  [ADR 0003](0003-local-credential-store.md) (the local credential store the Java kit already has and the web kit lacks),
  [ADR 0006](0006-offline-first-client-architecture.md) (the offline-first runtime — connectivity monitor, client
  session state machine — the web kit must reproduce),
  [ADR 0011](0011-headless-vellum-sdk.md) (the headless `WorkspaceSdk` façade this admin surface sits beside),
  [ADR 0015](0015-vellum-in-the-browser-offline-first-spas.md) (the browser tier — `@emf-vellum/client`, OPFS/IndexedDB,
  the single-writer lock — whose local state this manages).

---

## Context

An offline-first Vellum client accumulates **local state** that outlives any single request: the opened-project
registry, **pending (uncommitted) edits**, base-state snapshots, blob and read caches, sessions and credentials,
conflict-policy/config, realtime subscriptions, and exactly-once commit tokens. Applications embedding Vellum need to
**manage** that state — inspect it, get back to a clean baseline, keep it bounded, and drive sign-out and offline UI.

Today the pieces exist but the management surface is uneven, and it differs sharply between the two kits.

**The Java kit (`repository-client` + `repository-clientkit`) is nearly complete.** It has a well-managed opened-project
registry (`WorkspaceView` — `projects`/`checkout`/`remove`/`rename`/`makeLocal`), op-level discard
(`ProjectSpace.revert()`, which also clears the commit token), a persisted conflict-policy store
(`ConflictPolicyStore`/`ConflictPolicyManager`), an auth state machine and connectivity monitor
(`ClientSession`, `ConnectivityMonitor`), a credential store (`CredentialStore`, ADR 0003), local-server lifecycle
(`LocalServerController`/`LocalServerRegistry`), symmetric realtime (`AutoUpdater`/`PresenceManager`, both
`AutoCloseable`), and an explicit commit-token lifecycle (`commitToken()`/`clearCommitToken()`).

**The web kit (`@emf-vellum/client`) is missing several of those levers.** Concretely:

- **No discard-pending.** There is no `revert()`. The only way to drop uncommitted edits is `WorkspaceHost.forget()`,
  which destroys the whole local project — data loss where the intent was "undo my local changes."
- **No conflict-policy or config store.** Merge policy is a per-call string (`update("PreferLocal")`, `resolve(policy)`);
  nothing persists a per-project override or a workspace default. There is no client settings store at all.
- **Registry ↔ host inconsistency.** `WorkspaceHost.forget()` does not update `WorkspaceRegistry`; callers must call
  both by hand, and there is no `forgetAll`.
- **No whole-store reset.** `IndexedDbWorkspaceStore` has no `deleteDatabase`; there is no helper to enumerate and forget
  every workspace or drop the OPFS tree. Reset is per-project only.
- **Session/credentials are in-memory only.** No web counterpart to `CredentialStore`; `useSession(id)` pushes
  persistence onto the app. No connectivity signal — offline is inferred by catching `NetworkError` per call.
- **Commit-token state is private.** No peek/clear for stuck-sync recovery, unlike Java.

And in **both** kits, local caches grow unbounded with no eviction or introspection — Java's `LocalBlobCache`
(`size()` only) and its `onServer` set; the web service-worker read cache (cleared only wholesale via
`clearReadCache()` on logout).

The result: every application team re-invents the same management glue, the web teams cannot build it at all for the
missing capabilities, and a team moving between the desktop (Java) and web kits faces two different mental models for the
same job.

## Decision

Introduce a **`WorkspaceAdmin`** facade in **each** kit — one object that owns the cross-cutting management of local
client state — presenting the **same conceptual surface** on both, organized around five capabilities: **Inspect**,
**Reset**, **Bound**, **Session**, **Config**. It is a thin aggregator over the existing components, plus the few new
capabilities the web kit is missing.

The organizing rule that shapes the whole surface: **every reset is classified by whether it can destroy un-synced
work.** Two tiers, and the type surface keeps them apart:

- **Derived state** (snapshots, blob cache, read cache) is re-fetchable — safe to drop anytime.
- **Local edits** (pending ops, and the checkout itself) are not — dropping them is data loss.

Destructive operations are named explicitly and pair with a `hasUnsyncedWork()` check; the safe ones never touch
pending state.

### The conceptual surface (both kits)

**Inspect**
- `openProjects()` → per-project status: id, `ProjectState`, `hasUnsyncedWork`, `pendingCount`, `baseVersion`.
- `hasUnsyncedWork()` / `hasUnsyncedWork(projectId)` — the guard for any destructive call.
- `usage()` → a storage report: per-project and total pending bytes, snapshot bytes, blob-cache bytes, read-cache
  entries; the web kit folds in `navigator.storage.estimate()`.

**Reset** (safety-tiered, three granularities)
- `clearCaches()` — drop **derived** state only; never touches pending. Safe under storage pressure.
- `revert(projectId)` — discard uncommitted edits **and** clear the commit token; keep the checkout. (Java: delegates to
  `ProjectSpace.revert()`; web: **new**.)
- `forget(projectId)` — atomic: revert + drop checkout + registry entry + snapshot + pending log + token. (Web: fixes the
  registry↔host split.)
- `forgetAll()` — forget every opened project. (**new**, both.)
- `reset(options)` — factory reset: `forgetAll` + drop the store (IndexedDB `deleteDatabase` / OPFS subtree; Java store
  iterate-and-delete) + `clearCaches` + optional `signOut`. Atomic across interruption. (**new**, both.)

**Bound**
- Cache budgets (max bytes / entries) configured at construction, with LRU eviction; `usage()` exposes the current size.
  Replaces today's unbounded `LocalBlobCache`/`onServer`/read-cache growth.

**Session**
- `signOut({ purge })` — this device; `purge:false` keeps local data for offline-first re-login, `purge:true` runs
  `reset`. Makes the shared-device vs keep-working choice explicit.
- `pendingCommit(projectId)` → an in-flight/unconfirmed-commit status, and `clearStuckCommit(projectId)` — the guarded
  recovery lever. (Web: parity with Java `commitToken()`/`clearCommitToken()`.)
- Web only, closing ADR-0006 gaps: a pluggable `CredentialStore`/`SessionStore` seam so session survival isn't ad hoc,
  and an observable `onConnectivityChange` (online/offline/checking) mirroring `ConnectivityMonitor`.

**Config**
- A `conflictPolicy` sub-API: `policyFor(projectId)`, `setPolicy(projectId, policy)`, `clearOverride(projectId)`,
  `defaultPolicy()`/`setDefaultPolicy(policy)` — the web kit gains a **persisted** `ConflictPolicyStore` mirroring Java.
- A general `settings` key-value store (analog of Java's `KeyValueStore`) for app prefs that must survive reload.

**Events**
- `addListener` / `on(event)` for state changes, **storage-pressure**, **single-writer-lost** (the OPFS
  `WorkspaceBusyError` — "another tab holds the writer"), and connectivity — so UI reflects reality instead of polling.

### Per-kit shape

The facade is **the same idea, idiomatic on each side** — Java records/listeners and checked lifecycle; TypeScript
Promises and an event emitter.

```java
// repository-clientkit: new `admin` package, aggregating existing components.
public interface WorkspaceAdmin {
    List<ProjectStatus> openProjects();
    boolean hasUnsyncedWork();
    StorageReport usage();

    void clearCaches();                 // derived only
    void revert(String localName);      // -> ProjectSpace.revert()
    void forget(String localName);      // -> WorkspaceView.remove()
    void forgetAll();
    void reset(ResetOptions options);   // forgetAll + store wipe + clearCaches [+ signOut]

    void signOut(SignOutOptions options);
    Optional<CommitStatus> pendingCommit(String localName);
    void clearStuckCommit(String localName);

    ConflictPolicyAdmin conflictPolicy();   // over ConflictPolicyManager
    KeyValueStore settings();
    void addListener(WorkspaceAdminListener l);
}
```

```ts
// @emf-vellum/client: new WorkspaceAdmin over registry + facade + store + new stores.
export interface WorkspaceAdmin {
  openProjects(): Promise<ProjectStatus[]>;
  hasUnsyncedWork(projectId?: string): Promise<boolean>;
  usage(): Promise<StorageReport>;

  clearCaches(): Promise<void>;          // snapshots + blob + service-worker read cache
  revert(projectId: string): Promise<void>;   // NEW: discard pending, keep checkout
  forget(projectId: string): Promise<void>;    // atomic host.forget + registry.remove
  forgetAll(): Promise<void>;
  reset(options?: ResetOptions): Promise<void>; // + IndexedDB deleteDatabase / OPFS drop

  signOut(options?: { purge?: boolean }): Promise<void>;
  pendingCommit(projectId: string): Promise<CommitStatus | null>;
  clearStuckCommit(projectId: string): Promise<void>;

  conflictPolicy: ConflictPolicyStore;   // NEW persisted store
  settings: SettingsStore;               // NEW
  onConnectivityChange(cb: (s: Connectivity) => void): () => void;  // NEW
  on(event: WorkspaceAdminEvent, cb: (e: unknown) => void): () => void;
}
```

In the Java kit `WorkspaceAdmin` is **mostly aggregation** — `WorkspaceView`, `WorkspaceStore`,
`ConflictPolicyManager`, `ServerSession`, `BlobService`/`LocalBlobCache`, and the realtime managers already exist; the
new work is `clearCaches`, `forgetAll`, `reset`, `usage`, and cache bounds. In the web kit it is **aggregation plus the
missing capabilities**: `revert`, atomic `forget`/`forgetAll`, `reset` (store wipe), `usage`, the persisted
`ConflictPolicyStore`/`settings`, the connectivity signal and credential seam, and commit-token introspection.

## Options considered

**A. Do nothing — leave apps to stitch it together.** Each team wires `WorkspaceRegistry` + `WorkspaceHost` + the store
+ caches itself. Rejected: it cannot deliver the capabilities the web kit lacks (revert, policy store, store wipe) at
all, and it guarantees every team ships subtly different, unsafe reset glue (the registry↔host inconsistency is exactly
this failure already).

**B. Extend each kit independently, ad hoc.** Add the missing web methods where they happen to fit
(`facade.revert`, a `deleteDatabase` on the store, a policy store somewhere) with no unifying object. Rejected: it fixes
the capability gaps but not the coherence problem — no single place to reason about "all local state," the two kits keep
diverging, and the safety tiering (derived vs destructive) is not expressed anywhere, so nothing stops an app from
calling a data-losing reset by accident.

**C. A unified `WorkspaceAdmin` facade in both kits.** *(Chosen.)* One object per kit, same conceptual surface, safety
tiering in the type surface, aggregating existing components and adding the missing ones. Gives applications one mental
model across desktop and web, one place to enforce atomicity and the unsynced-work guard, and a natural home for the
capabilities the web kit is missing.

**D. Fold the operations into the existing facades** (`WorkspaceView` / `WorkspaceFacade`) with no new type. Rejected:
those facades are the *per-project working* surface (checkout, edit, commit); admin/lifecycle concerns
(reset-everything, sign-out-and-purge, storage accounting, policy config) are a different audience and a different blast
radius. Mixing "delete my whole workspace" into the same object as "commit this change" invites accidents and bloats the
working API. A separate, explicitly-named admin facade is the safer seam — while still delegating to those facades under
the hood.

## Consequences

**Positive**
- One coherent management surface per kit, and the **same** surface across both — desktop and web teams share a mental
  model.
- Closes the web kit's real gaps: safe **revert**, a **persisted conflict-policy/settings** store, atomic
  **forget/forgetAll**, whole-store **reset**, a **connectivity** signal and credential seam, and **stuck-commit**
  recovery.
- Safety tiering is explicit and enforced: derived-state clears can never lose work; destructive ops are named and
  guarded by `hasUnsyncedWork()`.
- A single home for **atomicity across interruption** (the append-only/idempotent story already supports this) and for
  the browser **single-writer** coordination (`WorkspaceBusyError` surfaced as an event; `reset` respects the lock).
- Unbounded caches gain budgets, eviction, and `usage()` introspection.

**Negative / costs**
- New public surface to design, test, and keep in parity across two languages — parity is now a maintenance obligation
  (mitigated by a shared conformance checklist, in the spirit of the existing TCK).
- The web kit gains genuinely new subsystems (persisted policy store, credential/session persistence, connectivity
  monitor) — the larger share of the implementation cost lands there.
- A credential/session store in the browser is security-sensitive (where the token rests, XSS exposure); it must ship
  opt-in with a documented threat model, defaulting to no persistence.

**Risks**
- `reset`/`forgetAll` are destructive by definition; a bug is data loss. They must be transactional-enough to be safe
  under a tab close or crash, and gated behind the unsynced-work check.
- Scope creep toward a "manage the local server too" surface — explicitly **out of scope**; local-server lifecycle stays
  in `LocalServerController`/`LocalServerRegistry`, and `WorkspaceAdmin` only references it.

**Follow-on / phasing** (each a shippable slice, web-first where the gaps bite)
1. ~~Web `revert()` + atomic `forget()`/`forgetAll()`~~ — **done**: `WorkspaceHost.revert()` (discard pending + clear
   the in-flight commit token, keep the checkout) wired through the worker verb table and `WorkspaceFacade.revert()`; a
   registry-aware `WorkspaceFacade.forget()` that drops the workspace and its `WorkspaceRegistry` entry atomically; and
   `forgetAllWorkspaces()` sweeping the catalog. The highest-value, data-loss-free levers.
2. ~~Web `reset()` and `usage()`~~ — **done**: `WorkspaceStore.reset()` wipes the store (IndexedDB clears both object
   stores; Memory empties its maps) and `resetWorkspaces()` composes it with `forgetAll` + an optional cache clear for
   a full factory reset; `WorkspaceHost.usage()` / `WorkspaceFacade.usage()` give per-workspace pending + snapshot
   accounting, and `workspaceUsage()` aggregates a `StorageReport` (per-project snapshot bytes, registry bytes, and the
   `navigator.storage.estimate()` quota where available). The OPFS pending logs are dropped by the per-project forgets
   that `resetWorkspaces` runs first.
3. ~~Web persisted `ConflictPolicyStore` + `settings`~~ — **done**: a `SettingsStore` (namespaced string KV persisted
   as one JSON blob through a new `WorkspaceStore` settings slot, mirroring Java's `KeyValueStore`) and a
   `ConflictPolicyStore` on top of it (per-project override + workspace default, lazily cached, write-through, with
   effective-change listeners — the browser counterpart to Java's `ConflictPolicyStore`/`ConflictPolicyManager`).
   Parity with Java; policy is no longer a per-call string with nothing remembered.
4. ~~Web connectivity signal + opt-in credential/session persistence seam~~ — **done**: a `ConnectivityMonitor`
   (`online`/`offline`/`checking`, passive-first with `reportFailure` classifying `NetworkError` as unreachable vs a
   domain error as reachable, plus `observe`/`checkNow`/`readinessProbe` and an opt-in `bindNavigatorConnectivity`), and
   an opt-in `SessionStore` (`MemorySessionStore` / `WebStorageSessionStore` with `rememberSession`/`restoreSession`) —
   off by default (in-memory only), guarded against storage failures, restoring a session id only for the same server,
   with a documented threat model (persist the token not the password; short-lived sessions; `sessionStorage` on shared
   devices; clear on logout).
5. ~~Cache bounds + eviction + `usage()` in **both** kits~~ — **done**: the web service-worker read cache holds at most
   `maxEntries` (default 64, `0` disables), evicting the least-recently-refreshed reads via `trimReadCache` (an
   access-ordered LRU, since a network-first `put` re-inserts the request), with `readCacheUsage` for entry-count
   introspection; the Java `LocalBlobCache` is now a byte-budgeted LRU (`DEFAULT_MAX_BYTES` = 64&nbsp;MiB) with `bytes()`
   accounting and `clear()` / `evict()`. (The Java `WorkspaceAdmin` aggregator over the existing components is deferred
   to a follow-on — the individual components it would wrap are the ones bounded here.)
6. ~~A shared parity checklist pinning the two surfaces to the same conceptual contract~~ — **done**:
   [workspace-admin-parity.md](../design/workspace-admin-parity.md), a living design note mapping every capability
   (inspect / reset / bound / session / config / realtime) across the two kits with a status per row, the deliberate
   divergences, and the numbered follow-ons (Java usage/reset accounting; web commit-token introspection; the unifying
   `WorkspaceAdmin` object). It stays in step with the code; this ADR keeps the rationale.

### Reference UIs

Both kits now ship a working "manage local data" screen over `WorkspaceAdmin`, so the surface is exercised end-to-end,
not just unit-tested — and the two read almost identically, which is the point of one conceptual surface.

- **Web** — the example SPA's `ManageLocalData` panel (`vellum-example-spa/src/components/ManageLocalData.tsx`): the
  storage footprint (per-project snapshot bytes + the origin's `navigator.storage.estimate()`), a per-project **Forget**,
  and the sweeps — **Clear caches** (safe), **Forget all** and **Reset** (two-click confirm). `App` owns the admin and
  spins up transient per-project workers only for the destructive levers; the panel is presentational.
- **Desktop** — the workbench's `ManageLocalDataView` (`repository-rcp/.../ui/ManageLocalDataView.java`): a table of the
  checked-out projects (state + live pending-edit count) with a summary line, and **Revert / Forget / Forget All / Clear
  Caches / Reset**, each destructive lever confirming and warning when the project(s) carry uncommitted work. It composes
  a `WorkspaceAdmin` over the restored local `WorkspaceView` and stays useful offline. The row wording is the shared,
  display-free `WorkspaceStorageFormat` in the kit (unit-tested without SWT), so desktop and web say the same thing.
