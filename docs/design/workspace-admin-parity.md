# WorkspaceAdmin parity checklist — Java kit ↔ web kit

The companion to [ADR 0016](../adr/0016-workspace-admin-facade.md). The ADR argues for **one conceptual
`WorkspaceAdmin` surface** — inspect / reset / bound / session / config — presented by both client kits so a team
moving between the desktop (Java: `repository-client` + `repository-clientkit`) and the web (`@emf-vellum/client`) keeps a
single mental model. This note is the **contract that pins the two surfaces together**: a capability-by-capability map
of what each kit exposes today, and the deliberate asymmetries. Unlike the ADR (a fixed decision record), this is a
design note that **stays in step with the code** — when a capability lands in one kit, flip its row and either match it
in the other or record the deferral in [Follow-ons](#follow-ons).

## Status legend

| Mark | Meaning |
| --- | --- |
| ✅ | At parity — both kits expose the capability. |
| ◐ | Partial — one kit is ahead, or the two diverge **on purpose** (a note says which). |
| ⬜ | Gap — neither kit, or one kit only, with a follow-on tracked below. |

## Inspect

| Capability | Java kit | Web kit | Status |
| --- | --- | --- | --- |
| List locally-opened projects + state | `WorkspaceView.projects()` / `ProjectState` | `WorkspaceRegistry.list()` / `WorkspaceEntry` | ✅ |
| "Has unsynced work?" + pending ops | `ProjectSpace.hasPendingOperations()` / `pendingOperations()` (via `ProjectSpaceView.hasUncommittedChanges()`) | `WorkspaceFacade.hasPending()` / `pending()` | ✅ |
| Per-workspace usage (pending ops + open state) | `WorkspaceView.usage()` → `WorkspaceUsage` (peek); `WorkspaceAdmin` opens for a live count | `WorkspaceHost.usage()` / `WorkspaceFacade.usage()` → `WorkspaceUsage` | ✅ |
| Aggregate storage report | `WorkspaceAdmin.usage()` → `WorkspaceStorageReport` (per-project + `blobCacheBytes`) | `workspaceUsage()` → `StorageReport`; `readCacheUsage()` | ✅ (footprint metric differs — see below) |

## Reset (safety-tiered: derived is re-fetchable, local edits are not)

| Capability | Java kit | Web kit | Status |
| --- | --- | --- | --- |
| Discard uncommitted edits, keep the checkout (`revert`) | `ProjectSpace.revert()` (also clears the commit token) | `WorkspaceFacade.revert()` (also clears the commit token) | ✅ |
| Forget one project **atomically** (workspace + catalog) | `WorkspaceView.remove()` (drops handle + durable state + closes the pending log) | `WorkspaceFacade.forget()` (registry-aware — drops worker state + registry entry) | ✅ |
| Forget every project | `WorkspaceView.forgetAll()` / `WorkspaceAdmin.forgetAll()` | `forgetAllWorkspaces(registry, forgetOne)` | ✅ |
| Whole-store / factory reset | `WorkspaceView.reset()` (forget all + drop servers) / `WorkspaceAdmin.reset()` | `WorkspaceStore.reset()` + `resetWorkspaces(registry, store, forgetOne, { clearCaches })` | ✅ |
| Clear **derived** caches only (safe) | `BlobService.clearCache()` (`WorkspaceAdmin.clearCaches()`) | `clearReadCache()` / the `resetWorkspaces` `clearCaches` hook | ✅ |

## Bound

| Capability | Java kit | Web kit | Status |
| --- | --- | --- | --- |
| Cache budget + LRU eviction | `LocalBlobCache` — byte budget (`DEFAULT_MAX_BYTES` = 64 MiB), LRU eviction on `put` | read cache — `maxEntries` cap (default 64), `trimReadCache` (access-ordered LRU) | ✅ |
| Cache footprint accounting | `LocalBlobCache.bytes()` / `size()` | `readCacheUsage().entries` | ✅ (bytes vs entries — different metric, both bounded) |
| Drop one entry / all entries | `LocalBlobCache.evict(hash)` / `clear()` | `trimReadCache` (bulk) / `clearReadCache` | ✅ |

## Session / identity

| Capability | Java kit | Web kit | Status |
| --- | --- | --- | --- |
| Login / logout | `ServerSession.login()` / `logout()` | `VellumClient.login()` / `logout()` | ✅ |
| Adopt a restored session id | via `CredentialStore` + `UserSession` | `VellumClient.useSession()` | ✅ |
| Credential / session **persistence** | `CredentialStore` (`store`/`load`/`delete` username+secret; `{EncryptedFile,InMemory,Keychain,EquinoxSecure}CredentialStore` — the last is the RCP tier's, all bound to the same client-side interface) | `SessionStore` (session id only; `Memory` / `WebStorage`; `rememberSession` / `restoreSession`) | ◐ **intentional divergence** — browser threat model persists the *token*, never the password; off by default |
| Connectivity signal | `ConnectivityMonitor` (`checkNow` / `startHeartbeat` / `reportFailure`) | `ConnectivityMonitor` (`checkNow` / `observe` / `bindNavigatorConnectivity`) | ✅ |
| Commit-token introspection / stuck-commit recovery | `ProjectSpace.commitToken()` / `clearCommitToken()` / `currentCommitToken()` | `WorkspaceFacade.pendingCommit()` → `CommitStatus` / `clearStuckCommit()` (`WorkspaceAdmin.pendingCommit` / `clearStuckCommit`) | ✅ |

## Config

| Capability | Java kit | Web kit | Status |
| --- | --- | --- | --- |
| Persisted conflict policy (per-project override + workspace default) | `ConflictPolicyStore` / `ConflictPolicyManager` | `ConflictPolicyStore` | ✅ |
| General settings key/value store | `KeyValueStore` (`InMemoryKeyValueStore`) | `SettingsStore` | ✅ |
| Effective-policy change listeners | `ConflictPolicyStore.addListener(BiConsumer)` | `ConflictPolicyStore.subscribe(listener)` | ✅ |

## Realtime (already symmetric before ADR 0016)

| Capability | Java kit | Web kit | Status |
| --- | --- | --- | --- |
| Version-event subscribe / close | `SseCommitNotifier` / `AutoUpdater` / `AutoUpdateManager` | `VersionEventStream` / `AutoUpdater` | ✅ |
| Presence subscribe / close | `PresenceManager` | `PresenceSession` | ✅ |

## Follow-ons

**All follow-ons are now closed — the two surfaces are at full parity.** The record is kept below.

- ~~**FO-0 — the unifying `WorkspaceAdmin` object.**~~ **Done, both kits.** Web: `WorkspaceAdmin`
  (`vellum-client-web/src/admin/workspace-admin.ts`) over the registry, store, a per-project `facadeFor` resolver, and
  the persisted `ConflictPolicyStore` / `SettingsStore` / `ConnectivityMonitor`. Java: `WorkspaceAdmin`
  (`repository-clientkit/.../clientkit/WorkspaceAdmin.java`) over `WorkspaceView` and the optional `BlobService` /
  `ConflictPolicyManager` / `ServerSession` / `ConnectivityMonitor`. Both present the same
  `list` / `usage` / `hasUnsyncedWork` / `revert` / `forget` / `forgetAll` / `clearCaches` / `reset` / `signOut`
  surface, with the derived-vs-destructive safety tiering explicit.
- ~~**FO-1 — Java usage accounting.**~~ **Done** — `WorkspaceView.usage()` → `WorkspaceUsage` and
  `WorkspaceAdmin.usage()` → `WorkspaceStorageReport` (per-project rows + `BlobService.cacheBytes()`).
- ~~**FO-2 — Java whole-store reset / forget-all.**~~ **Done** — `WorkspaceView.forgetAll()` and `WorkspaceView.reset()`
  (forget all + drop servers), composed by `WorkspaceAdmin.reset()`.
- ~~**FO-3 — web commit-token introspection.**~~ **Done** — `WorkspaceHost.pendingCommit()` → `CommitStatus` and the
  guarded `WorkspaceHost.clearStuckCommit()` (keeps pending edits, mints a fresh token next commit), surfaced through
  `WorkspaceFacade` and `WorkspaceAdmin`, mirroring Java's `commitToken()` / `clearCommitToken()`.

## Deliberate divergences (keep, do not "fix")

- **Credential persistence** (Session row). The Java `CredentialStore` persists a username + secret and can bind an OS
  keychain; the web `SessionStore` persists only a session id and defaults to no persistence — because Web Storage is
  readable by any script on the origin, so a browser must persist a revocable token, not a reusable credential. Same
  capability, different threat model; the two are *supposed* to differ.
- **Footprint metric** (Bound row). Java bounds attachment bytes and reports `bytes()`; the web read cache bounds entry
  count and reports `entries` (origin bytes come from `navigator.storage.estimate()` via `workspaceUsage`). Both are
  bounded and introspectable; the natural unit differs per kit.

## Keeping this honest

When you add or change a capability in one kit: update its row here, and either land the mirror in the other kit or add
a numbered follow-on above. A PR that widens one kit's admin surface without touching this note is the drift this note
exists to catch. The *why* for any choice belongs in [ADR 0016](../adr/0016-workspace-admin-facade.md); the *state*
belongs here.
