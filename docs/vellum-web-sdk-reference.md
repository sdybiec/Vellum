# Vellum Web SDK — reference

The browser client tier for Vellum (ADR 0015), mirroring the headless Java
[`WorkspaceSdk`](../repository-client/src/main/java/com/humanfactor/emf/repository/client/workspace/WorkspaceSdk.java)
so the mental model transfers between the two. Two packages:

- **`@emf-vellum/client`** ([`vellum-client-web`](../vellum-client-web)) — the framework-neutral core: transport, the
  gateway contracts, the sync endpoint, realtime consumption, the browser storage seams, and the offline engine runtime
  (the J2CL transpile has landed) with the typed `WorkspaceFacade` over it.
- **`@emf-vellum/react`** ([`vellum-react-web`](../vellum-react-web)) — thin React hooks over the core;
  **`@emf-vellum/svelte`** ([`vellum-svelte-web`](../vellum-svelte-web)) — Svelte stores; **`@emf-vellum/vue`**
  ([`vellum-vue-web`](../vellum-vue-web)) — Vue composables. The same surface, three reactivity models.

A runnable **example SPA** ([`vellum-example-spa`](../vellum-example-spa)) wires both packages together — login →
catalog → a Rubric project's schema/history/presence with auto-update — as the copy-me starting point for a new app.

For a **web-tech desktop** app (ADR 0015 phase 5, Option D), [`@emf-vellum/desktop`](../vellum-desktop) runs the real
Vellum server as a loopback sidecar and points `@emf-vellum/client` at it — full server fidelity with zero engine port.

## Mental model

`WorkspaceSdk`'s lifecycle is **open → addServer → login → share/checkout → use → edit → commit/update/sync/resolve →
close**. The browser mirrors it with one simplification: a `VellumClient` targets **one** server (its base URL), so
`open` and `addServer` collapse into `VellumClient.open(baseUrl)`.

```
VellumClient.open(baseUrl)          // open + addServer
  → login(user, pass)               // authenticate; session carried on every call
  → projects / acl / history        // read the catalog, ACLs, version graph (online now)
  → endpoint                        // the sync transport: commit / head / changes / lock
  → realtime + VersionEventStream   // react to remote commits (auto-update) …
  + PresenceSession                 // … and to who else is here
  → [offline engine]                // share/checkout/use/edit/commit/update/sync/resolve — in a Web Worker
  → logout()                        // close
```

## Status legend

| Mark | Meaning |
| --- | --- |
| **✅ now** | Implemented and tested in `@emf-vellum/client` today (online baseline + realtime). |
| **✅ engine** | Delivered by the transpiled offline engine in a Web Worker and exposed by the typed `WorkspaceFacade` — the J2CL transpile has landed and the loop is verified in real Chromium (ADR 0015 phase 2 complete). |
| **⚙️ engine** | Provided by the offline engine, but not yet exposed on the façade — the remaining façade compositions (they need a further engine verb or server endpoint). |
| **🚫 n/a** | Desktop-only (local filesystem); not applicable to a browser, or replaced by a browser idiom. |

## `WorkspaceSdk` → browser mapping

| `WorkspaceSdk` (Java) | Browser equivalent | Status |
| --- | --- | --- |
| `open(Path root[, ConnectionProvider])` | `VellumClient.open(baseUrl, options?)` — no local root; the browser workspace is IndexedDB/OPFS | ✅ now |
| `addServer(id, host, port, protocol, repo)` | folded into `open(baseUrl)` (one server per client) | ✅ now |
| `login(serverId, user, pass, remember)` | `client.login(user, pass)` → session id | ✅ now |
| `logout(serverId)` | `client.logout()` | ✅ now |
| `servers()` | — (one server per client) | 🚫 n/a |
| `list()` | `WorkspaceRegistry.list()` — the local checked-out catalog | ✅ now |
| `share(serverId, projectId, localName, initial)` | `ws.share(initial, message?)` — creates the project, opens it locally | ✅ engine |
| `checkout(serverId, projectId, localName)` | `ws.checkout()` — materializes the server's state into a local workspace | ✅ engine |
| `checkoutVersion(localName, version)` | `ws.checkoutVersion(version)` — open a fresh workspace at a past version | ✅ engine |
| `project(localName)` / `use(localName)` | `ws.open(...)` (recovers/opens the local workspace) | ✅ engine |
| `edit(localName)` → `ApiChangeRecorder` | `ws.edit(ops)` (records operations into the pending log) | ✅ engine |
| `commit(localName, message)` | `ws.commit(message)` → drives `endpoint.commit` under the hood | ✅ engine |
| `update(localName, policy)` | `ws.update(policy)` (fetch changes + merge) | ✅ engine |
| `sync(localName, message[, policy])` | `ws.sync(message, policy)` (update then commit) | ✅ engine |
| `resolve(localName, policy)` | `ws.resolve(policy)` — re-merge the conflict inbox under a policy | ✅ engine |
| `conflicts(localName)` → `ConflictInbox` | `ws.conflicts()` — the unresolved local-vs-incoming clusters | ✅ engine |
| `previewUpdate(localName, policy)` → `MergePreview` | `ws.previewUpdate(policy)` — dry-run reconcile, no mutation | ✅ engine |
| `dir(localName)` → `DirectoryFacade` | `ws.dir()` → `WorkspaceDirectory` — navigate the project's element graph | ✅ now |
| `forget(localName, purge)` | `ws.forget()` (drops the snapshot + pending log + session) | ✅ engine |
| `export(Path)` / `importBundle(Path, …)` | browser download/upload of a bundle (future) | 🚫 n/a |
| `close()` | `client.logout()` + close streams + worker teardown | ✅ now |
| kit `BlobService` (attach/open/replace/remove) | `AttachmentService` over `client.blobs` + a `BlobCache` | ✅ now |
| `EmfWorkspaceProject.mergeBranch` / `conflictsWith` / `mergedFrom` | `ws.mergeBranch(branch, options?)` / `ws.conflictsWithBranch(branch)` / `ws.mergedFrom()` — merges and leaves the result pending | ✅ engine |
| `RepositoryService.createBranch` / `commitMerge` | `ws.createBranch(name, from?)` / `ws.mergeFrom(branch, policy)` | ✅ now |
| — (browser addition) | `client.readyz()` — server readiness | ✅ now |
| — (browser addition) | version-event + presence consumption | ✅ now |

---

## `VellumClient` — open, auth, readiness (✅ now)

```ts
import { VellumClient } from "@emf-vellum/client";

const client = VellumClient.open("https://vellum.example", options?);
```

| Member | Signature | Notes |
| --- | --- | --- |
| `VellumClient.open` | `(baseUrl: string, options?: VellumClientOptions) => VellumClient` | `options`: `fetch`, `correlationId`, `eventSourceFactory`, `webSocketFactory` (all injectable for tests/non-browser hosts). |
| `login` | `(username: string, password: string) => Promise<string>` | Stores the session; resolves the session id. |
| `logout` | `() => Promise<void>` | Best-effort; clears the local session even if the network call fails. |
| `useSession` | `(sessionId: string \| null) => void` | Adopt a session restored from a prior page load. |
| `session` | `() => string \| null` | The current session id. |
| `readyz` | `() => Promise<Readiness>` | `GET /readyz`; a 503 resolves to `{ ready: false }`. |
| `transport` | `VellumTransport` | The HTTP transport (session + correlation headers, typed errors). |
| `projects` / `acl` / `history` / `metamodels` | gateways | See below. |
| `endpoint` | `RepositoryEndpoint` | The sync transport. |
| `realtime` | `Realtime` | The SSE/WebSocket openers. |

## `client.projects` — catalog & metadata (✅ now)

The `RepositoryGateway` contract, over HTTP.

| Method | Signature |
| --- | --- |
| `listProjects` | `() => Promise<string[]>` |
| `headOf` | `(projectId: string, branch?: string) => Promise<string>` |
| `branches` | `(projectId: string) => Promise<string[]>` |
| `contentTypeOf` | `(projectId: string) => Promise<string \| null>` |
| `metamodelOf` | `(projectId: string) => Promise<string \| null>` |
| `details` | `(projectId: string) => Promise<ProjectDetails>` — head + branches + contentType + metamodel, fetched concurrently |
| `deleteProject` | `(projectId: string, confirmation: string) => Promise<void>` — typed confirmation guards a mis-click |

## `client.acl` — role grants (✅ now)

The `AclGateway` contract; requires ADMIN on the project. The server enforces the last-admin invariant.

| Method | Signature |
| --- | --- |
| `grants` | `(projectId: string) => Promise<Grants>` (`Record<user, "READER" \| "WRITER" \| "ADMIN">`) |
| `grant` | `(projectId: string, username: string, role: RemoteRole) => Promise<void>` |
| `revoke` | `(projectId: string, username: string) => Promise<void>` |

## `client.history` — version graph and tags (✅ now)

The `HistoryGateway` contract. The tag verbs carry the same names as their Java counterparts on
`clientkit`'s `HistoryGateway` — `tag` / `removeTag` / `tags` — so the operation reads the same way whichever
client you arrive from. Tagging requires WRITE; reading does not.

| Method | Signature |
| --- | --- |
| `history` | `(projectId: string, branch?: string) => Promise<VersionSummary[]>` — **oldest-first**, ending at the head (the server's order; the gateway contract asserts it); `{ id, branch, author?, committedBy?, message?, time?, operations, hasSnapshot, previous?, mergedFrom?, tags, metamodel? }`. `metamodel` is the id of the metamodel that version was stored under: after a model upgrade, read an older version with its own. It is absent when unknown, which never means the project's current one |
| `tags` | `(projectId: string) => Promise<Record<string, string>>` — `name → version id`, the direction you ask in ("where does `v2.0` point"). A version's own names are on `VersionSummary.tags`. |
| `tag` | `(projectId: string, version: string, name: string) => Promise<void>` — re-tagging an existing name **moves** it, as the server's map assignment does |
| `removeTag` | `(projectId: string, name: string) => Promise<boolean>` — `false` when the name was never attached, which is not an error |

## `client.metamodels` — the schema surface (✅ now)

The `MetamodelGateway` (ADR 0008). Two endpoints with deliberately different scope: a project's own `.ecore`
content, and a server-wide catalog of shared schemas. Content is `Uint8Array` in both directions — the wire carries
it base64-encoded inside JSON, and that stops at this gateway.

| Method | Signature |
| --- | --- |
| `contentOf` | `(projectId: string) => Promise<Uint8Array \| null>` — this project's `.ecore` bytes, or `null` when none was uploaded. Requires READ. Distinct from `projects.metamodelOf`, which is the schema's *identifier*: a project can name a metamodel it never uploaded |
| `upload` | `(projectId: string, ecore: Uint8Array) => Promise<void>` — **requires ADMINISTER**; the server stores the bytes opaquely and never parses them |
| `catalog` | `() => Promise<string[]>` — every nsURI the server-wide catalog holds; what a metamodel picker is populated from |
| `catalogEntry` | `(nsUri: string) => Promise<{ content: Uint8Array; hash: string } \| null>` — one entry, content and hash in a single round trip; `null` when the nsURI is not in the catalog |
| `publish` | `(nsUri: string, ecore: Uint8Array) => Promise<string>` — puts a metamodel into the catalog and returns its content hash. Needs only a session: the catalog is shared, not owned by a project |

The catalog is **content-addressed by plain SHA-256**, so `publish`'s hash equals `sha256Hex(ecore)` computed in the
browser — the conformance contract asserts exactly that rather than trusting the server's answer. Re-publishing an
nsURI replaces its content and moves the hash with it. The catalog is server-wide, so it outlives any one project:
deleting a project does not unpublish a schema others depend on.

## `client.endpoint` — sync transport (✅ now)

The `RepositoryEndpoint` seam — the five operations the sync loop drives. The offline engine composes higher-level
verbs (`commit`/`update`/`sync`) on top of these.

| Method | Signature |
| --- | --- |
| `commit` | `(projectId, branch, expectedBase, changePackage, log, options?) => Promise<CommitReceipt>` — `options.idempotencyKey` de-dupes a retried commit; auto-routes to the NDJSON stream at/above `options.streamThreshold` ops (default `DEFAULT_STREAM_THRESHOLD` = 1024), or on `options.forceStream`; payloads are opaque `WireCodec` values |
| `commitStream` | `(projectId, branch, expectedBase, operations, log, options?) => Promise<CommitReceipt>` — the explicit NDJSON streaming commit (`POST /commit-stream`): a header line then one op per line, byte-identical to the desktop client |
| `checkout` | `(projectId, branch) => Promise<CheckoutResult>` — the buffered snapshot at head |
| `checkoutVersion` | `(projectId, version) => Promise<CheckoutResult>` — the buffered snapshot at a past version |
| `checkoutStream` | `(projectId, branch) => Promise<CheckoutResult>` — the same snapshot over NDJSON (`GET /checkout-stream`): a `{version, branch}` header line then one element per line, reassembled into the identical `CheckoutResult` |
| `checkoutVersionStream` | `(projectId, version) => Promise<CheckoutResult>` — the by-version half (`GET /checkoutVersion-stream`) |
| `headOf` | `(projectId, branch) => Promise<string>` |
| `getChanges` | `(projectId, from, to) => Promise<WireOperations>` |
| `acquireLock` | `(projectId) => Promise<WireLockToken>` |
| `releaseLock` | `(projectId, token) => Promise<void>` |

For a very large change package the streaming path lets the server parse operations incrementally under its op cap
instead of buffering the whole tree. It rides the full stack automatically: the offline engine's `commit`/`sync` verbs
go through `endpoint.commit`, which routes by operation count.

Reading has the same pair, and for the mirror-image reason: a buffered checkout holds the whole project as one JSON
string and then as one parse tree before the result exists, so its peak is several copies of a snapshot that grows
without bound. `checkoutStream` reads the body line by line and peaks at one line plus the elements so far. Unlike
`commit`, it does **not** auto-route — `checkout` cannot know how large the answer is before it asks — so an app that
opens arbitrarily large projects should call it outright. Both routes return the identical `CheckoutResult`; the
conformance contract asserts exactly that, element for element, against a project large enough to arrive in several
chunks.

## `client.realtime` + consumers — auto-update & presence (✅ now)

The transports mint a short-lived, single-use stream ticket (a browser `EventSource`/`WebSocket` can't set the session
header), then connect with `?ticket=`.

```ts
import { VersionEventStream, PresenceSession } from "@emf-vellum/client";

const events = VersionEventStream.open(client.realtime, projectId, {
  onEvent: (e) => engine.update(e.projectId, e.branch), // e = { projectId, branch, version }
});
const presence = PresenceSession.open(client.realtime, projectId, {
  onPeers: (peers) => render(peers), // peers = [{ user, node, since }]
});
presence.announce("structure-node-id");
```

Both reconnect with capped exponential backoff, minting a **fresh ticket** each time (native auto-reconnect can't reuse
a single-use ticket). `client.realtime` also exposes the lower-level `mintTicket`, `openVersionEvents`, `openPresence`.

## Service-worker read cache — offline reads (✅ now)

A **network-first** service-worker cache over the safe, idempotent `GET` reads (the catalog, `head`/`branches`/
`contentType`/`metamodel`, `history`, `checkout`/`checkoutVersion`, `changes`, and the project-scoped `acl`), so an SPA
keeps rendering the last-known catalog / history / metadata across a network blip or an offline reload. Fresh always
wins — each matched request goes to the network first and a successful response is both returned and cached; only a
genuine network failure triggers the cached fallback. Mutations, auth (`/login`, `/stream-tickets`), the SSE
version-event stream, and the presence socket are never intercepted, so writes and realtime always hit the live server.

The worker script calls `installReadCache(self)`; the page registers it and drops it on logout:

```ts
// sw.js (the service-worker script)
import { installReadCache } from "@emf-vellum/client";
installReadCache(self); // network-first over the read allowlist; clears on a postMessage

// in the app
import { registerReadCache, clearReadCache } from "@emf-vellum/client";
await registerReadCache("/sw.js"); // null (no-op) where service workers are unavailable
// …on logout:
await clearReadCache(); // asks the worker to drop its cache, and purges local buckets
```

A service worker served as a static file (unbundled) can't `import` a bare specifier; such a worker inlines the same
network-first strategy over the exported `READ_ENDPOINT_PATTERNS` allowlist (see the example SPA's `public/sw.js`). The
predicate (`isCacheableReadRequest`), the strategy (`readCacheRespond`), and the install wiring are all exported and
injectable, so they unit-test in Node against fakes.

**Bounded (ADR 0016 phase 5).** The cache holds at most `maxEntries` responses (default `DEFAULT_READ_CACHE_MAX_ENTRIES`
= 64; `installReadCache(self, { maxEntries })` to tune, `0` to disable). Because a network-first `put` re-inserts the
request — moving it to the end of `keys()` — evicting the oldest keys is an access-ordered LRU: a frequently-refreshed
read survives, a stale one is dropped first. `readCacheUsage(caches)` reports the current entry count for a "manage
storage" view (origin bytes come from `workspaceUsage`'s `navigator.storage.estimate()`); `trimReadCache(cache, max)` is
the exported eviction step. The Java kit's in-memory attachment cache (`LocalBlobCache`) is bounded the same way — a
byte budget with LRU eviction, `bytes()` for accounting, and `clear()`/`evict()`.

## Offline engine surface — `WorkspaceFacade` (✅ engine)

The `WorkspaceSdk` verbs that touch a local workspace are provided by the **offline engine**: the J2CL transpile of the
Java client tier, running in a **Web Worker** and driven from the main thread. `WorkspaceClient` is the low-level
Promise-RPC channel (`call(method, …args)`); **`WorkspaceFacade`** is the typed surface an app uses, mirroring the SDK
verb names:

```ts
import { connectMergeCoreWorker, workspaceFacade } from "@emf-vellum/client";

const client = await connectMergeCoreWorker(new Worker("./vellum-worker.js"), workerConfig);
const ws = workspaceFacade(client);

await ws.checkout();                      // materialize the server's state into a local workspace (or recover it)
await ws.edit([titleOp("edited")]);       // record edits into the pending log
const result = await ws.sync("offline edit"); // update-then-commit; result.phase === "commit" on success
```

| `WorkspaceFacade` | Signature | Notes |
| --- | --- | --- |
| `share` | `(initial: unknown, message?) => Promise<{ version }>` | Creates a new project on the server from `initial` (`POST /share`) and opens it locally; fails if a local workspace already exists for it. |
| `open` | `(initialBase?, initialVersion?) => Promise<void>` | No args reopens/recovers from the persisted snapshot + pending log. |
| `checkout` | `() => Promise<void>` | Materializes the server's project state into a fresh local workspace (`GET /checkout`); recovers the local copy if already checked out (never clobbers local edits). |
| `edit` | `(ops: unknown[]) => Promise<void>` | Records operations into the durable pending log. |
| `update` | `(policy?, options?) => Promise<UpdateOutcome>` | Fetch + reconcile the server's changes; `policy` defaults to `"PreferLocal"`. The outcome carries the whole merged project as `mergedProject` only with `{ withProject: true }`, which costs a full encoding of the model; otherwise read `project()` when you need the state. When the project's metamodel was upgraded, a workspace without uncommitted edits takes the project again and the outcome has `reloaded: true`: feature names may have changed, so an app written for the old metamodel should have its user load the new build. With uncommitted edits it throws a `ConflictError` whose `reason` is `"model-upgraded"` and changes nothing; `revert()` gives the edits up, and the next `update()` reloads. |
| `previewUpdate` | `(policy?) => Promise<PreviewOutcome>` | Dry run of `update` — status + conflict clusters + the would-be merged state, without mutating the workspace. |
| `commit` | `(message: string) => Promise<CommitOutcome>` | Send pending edits; `COMMITTED` or `NOTHING_TO_COMMIT`. Before the package is built, references still naming an element the batch deletes are removed, as recorded edits that join the pending log and the commit. So a delete need not remove the references to its target first, and afterwards `project()` shows them gone. Only references to what *this batch* deletes. |
| `commitWithRebase` | `(message, policy?) => Promise<CommitRebaseOutcome>` | **Commit-first** optimistic push (spec §7.1): commit, and on a stale base reconcile under `policy` and retry. The exactly-once-safe push, and the **correct recovery path** after an uncertain commit (crash/ack-loss mid-commit) — committing before the update lets the durable idempotency token (§14.3) de-dupe our own already-committed change before an update could double-apply a non-idempotent op. Stops at `phase: "update"` on a hard conflict. |
| `sync` | `(message, policy?) => Promise<SyncOutcome>` | Update-then-commit; stops at `phase: "update"` if the update did not reconcile (conflict/abort). Prefer `commitWithRebase` when the intent is "push my edits" or recovering an in-flight commit — `sync` reconciles *before* committing, which re-applies pending onto our own just-committed version on ack-loss recovery. |
| `conflicts` | `() => Promise<WorkspaceConflict[]>` | The unresolved-conflict inbox from the last aborted `update` — each entry `{ local, incoming }`. |
| `resolve` | `(policy?, options?) => Promise<UpdateOutcome>` | Re-merge the inbox under `policy` (`PreferLocal` / `PreferIncoming`); rebases on a clean merge. `mergedProject` as for `update`. |
| `checkoutVersion` | `(version) => Promise<{ version }>` | Open a fresh local workspace at a past version (fails if one already exists locally). |
| `revert` | `() => Promise<void>` | Discard the uncommitted local edits and clear any in-flight commit token, **keeping the checkout** at its base version (ADR 0016). The data-loss-free "undo my local changes" — unlike `forget`, the workspace stays open. Idempotent on a clean workspace. |
| `forget` | `() => Promise<void>` | Drop the local workspace — snapshot + pending log + session — leaving no local trace. **Atomic** when the façade was built with a `WorkspaceContext` (`workspaceFacade(rpc, { registry, projectId })`): it also removes the project's `WorkspaceRegistry` entry, so the catalog never outlives the workspace. |
| `dir` | `() => Promise<WorkspaceDirectory>` | Fetch the working project once and wrap it in a read-only element-graph navigator. |
| `project` / `pending` / `baseVersion` / `hasPending` | reads | The working state, the uncommitted ops, the anchor version, and the dirty flag. |
| `usage` | `() => Promise<WorkspaceUsage>` | Local-storage accounting for this workspace (ADR 0016): pending-op count + byte footprint and the snapshot size. A read — no write lock — cheap to poll for a "N unsynced edits, M KB local" indicator. |
| `pendingCommit` | `() => Promise<CommitStatus \| null>` | The in-flight (unconfirmed) commit's exactly-once state — its idempotency token, base version, and op count — or null when none is outstanding (ADR 0016 FO-3; mirrors Java's `commitToken()`). A read. |
| `clearStuckCommit` | `() => Promise<boolean>` | Clears a **stuck** in-flight commit token, keeping the pending edits (mirrors `clearCommitToken()`). **Hazardous** — the next commit mints a fresh token, so only use it after confirming the original commit did not land; `commitWithRebase` is the safe recovery. |

The engine runs the *same* server-validated merge/protocol code the desktop runs (parity guaranteed by construction,
gated by the merge-algebra fixture suite, and exercised in real Chromium against a live server). It persists through the
browser seams: `OpfsPendingLogStore` (the durable pending-op log), `IndexedDbWorkspaceStore` (snapshots), and
`RepositoryEndpoint` (fetch). Web Locks enforce one writer per workspace across tabs.

Both store seams can be replaced: `PendingLogStore` and `WorkspaceStore` are interfaces. A replacement owes an offline
user more than reading back what it wrote, because the base snapshot, the pending log and the log's header only mean
something together and the pending edits exist nowhere else. `@emf-vellum/testkit` ships the test for that as a contract:
`powerCutContract` cuts the power at every write your stores make during an edit, a merging update, a revert, a commit
and a reopen, and holds the reopened workspace to the state before the operation or the state after it. Its
`PowerCutDisk` is the disk model the shipped stores were made crash-safe against, torn writes included. See the
testkit's README, "Power cuts, for a custom store".

**`WorkspaceRegistry`** is the cross-project catalog beside the per-project `WorkspaceFacade` — `WorkspaceSdk.list()`.
Backed by the `WorkspaceStore` registry blob, it records which projects are checked out locally
(`register` / `list` / `get` / `remove`, each `{ projectId, branch, baseVersion, name? }`), so an app can render a
"your projects" view and, with a registry-aware `WorkspaceFacade.forget()`, drop one completely — catalog entry and
all — in a single call. To wipe every workspace, `forgetAllWorkspaces(registry, forgetOne)` walks the catalog and
forgets each (the caller supplies `forgetOne(projectId)` — how to reach that project's worker — since each runs in its
own worker). The [ADR 0016](adr/0016-workspace-admin-facade.md) `WorkspaceAdmin` surface builds up from these:

- **`workspaceUsage(registry, store, { estimate? })`** → `StorageReport` — a whole-workspace storage report:
  per-project snapshot bytes + the registry-blob size (main-thread-visible state), plus the origin's
  `navigator.storage.estimate()` when available (per-project *pending* bytes come from each worker via
  `WorkspaceFacade.usage()`).
- **`resetWorkspaces(registry, store, forgetOne, { clearCaches? })`** — the factory reset: forget every project, then
  `store.reset()` (wipes the registry blob + residual snapshots; `IndexedDbWorkspaceStore.reset()` clears both object
  stores, `MemoryWorkspaceStore.reset()` empties its maps), then an optional `clearCaches` hook (e.g. `clearReadCache`).
  **Destructive** — it drops uncommitted local edits along with everything else, so gate it behind a "has unsynced
  work?" confirmation.

**`WorkspaceDirectory`** is the read-only navigator over a working project's element graph — `WorkspaceSdk.dir()`.
`WorkspaceFacade.dir()` fetches `project()` once and wraps it; the navigator lists elements (`all`), inspects a node
(`node` — type, attributes, outgoing references, and who references it), flattens a node's referenced children
(`children`), finds the graph `roots` (elements nothing references), and expands a reference `subtree` (cycles shown
once as truncated leaves). The neutral wire model carries references uniformly (no containment flag — that is
metamodel knowledge), so the directory navigates the reference graph itself rather than an EMF-style single-rooted
containment tree.

With `dir`, the **entire `WorkspaceSdk` surface is now available in the browser** — every row above is ✅.

## Client settings & conflict policy (✅ now)

Two persisted, main-thread client-config stores (ADR 0016 phase 3), backed by a new `WorkspaceStore` settings blob
(`loadSettings` / `saveSettings`) — the browser counterparts to the Java kit's `KeyValueStore` and
`ConflictPolicyStore`. They survive reloads and are dropped by a factory `resetWorkspaces`.

- **`SettingsStore(store)`** — a namespaced string key/value store persisted as one JSON blob:
  `get(key)` / `getOr(key, fallback)` / `has(key)` / `set(key, value)` / `remove(key)` / `keys()` / `entries()` /
  `clear()`. Where small durable app prefs live; a corrupt blob reads as empty rather than throwing.
- **`ConflictPolicyStore(settings, fallbackDefault?)`** — a persisted **per-project override + workspace default**
  merge policy, so the policy is no longer a per-call string with nothing remembered. `policyFor(projectId)` (override
  or default), `hasOverride`, `setPolicy(projectId, policy)`, `clearOverride(projectId)`, `defaultPolicy()`,
  `setDefaultPolicy(policy)`, `overrides()`, and `subscribe(listener)` (fires on an **effective**-policy change — a
  project's resolved policy actually moved — or `null` when the default moved, matching the Java store). Policies are
  strings (`MERGE_POLICIES` = `PreferLocal` / `PreferIncoming` / `AbortOnHardConflict`, or any custom engine policy);
  `DEFAULT_MERGE_POLICY` is `PreferLocal`.
  What each policy does to two colliding edits, case by case, is in [merge-cases.md](merge-cases.md): every merge
  fixture in words, generated from the fixtures.

The usage pattern mirrors the desktop sync engine: resolve `const policy = await policies.policyFor(projectId)` once,
then pass it to `ws.update(policy)` / `ws.sync(msg, policy)` / `ws.resolve(policy)` — a per-project or workspace default
that persists, rather than a literal re-typed at every call site.

## Connectivity & session persistence (✅ now)

Two client-lifecycle seams (ADR 0016 phase 4) — the browser counterparts to the Java kit's `ConnectivityMonitor` and
`CredentialStore`.

- **`ConnectivityMonitor`** — one reachability signal (`"online"` / `"offline"` / `"checking"`) replacing scattered
  per-call `catch (NetworkError)`. Passive-first: `reportReachable()` / `reportUnreachable()`, and `reportFailure(err)`
  classifies for you (a `NetworkError` is unreachable; any other `VellumError` means the server answered). `observe(promise)`
  wraps a call so its outcome updates the state and rethrows; `checkNow(probe)` actively confirms (marking `"checking"`),
  with `readinessProbe(client)` = `GET /readyz`. `subscribe(listener)` fires on transitions only. `bindNavigatorConnectivity(monitor, probe?, env?)`
  is the opt-in browser binding — it seeds from `navigator.onLine` and, on an `online` event, runs the readiness probe
  rather than blindly asserting online (the OS says the *network* is up, not that Vellum is reachable).
- **`SessionStore`** — opt-in session persistence; the default is **no persistence** (the client holds the session id in
  memory only). `MemorySessionStore` (ephemeral) and `WebStorageSessionStore(storage, key?)` (over `sessionStorage` or
  `localStorage`); `rememberSession(store, client, { username? })` after login and `restoreSession(store, client)` on boot
  (which adopts a stored id only for the **same** server — never cross-origin).

> **Security.** A persisted session id is a **bearer token** readable by any script on the origin, so enabling
> `WebStorageSessionStore` widens an XSS's blast radius. Persist the session id (never the password); keep server
> sessions short-lived and treat a restored id as a hint re-validated by the first call; back the store with
> `sessionStorage` on shared devices; and always `clear()` on logout. Storage access is guarded, so private-mode / quota
> failures degrade to "nothing stored" rather than throwing.

## `WorkspaceAdmin` — one object for local-state management (✅ now)

The unifying facade (ADR 0016) that composes everything above into a single object, mirroring the desktop kit's admin
surface. Construct it with the cross-project pieces plus a `facadeFor(projectId)` resolver (each workspace runs in its
own worker, so the app owns worker lifecycle); the persisted `settings` / `conflictPolicy` stores and a
`ConnectivityMonitor` default in.

```ts
import { WorkspaceAdmin } from "@emf-vellum/client";

const admin = new WorkspaceAdmin({ registry, store, facadeFor: (id) => facades.get(id)! });

await admin.list();                       // opened projects
await admin.usage();                      // StorageReport (snapshot + registry bytes + storage estimate)
if (!(await admin.hasUnsyncedWork(id))) await admin.revert(id); // safe discard, guarded
await admin.forget(id);                   // atomic: worker state + registry entry
await admin.clearCaches();                // derived state only
if (!(await admin.hasAnyUnsyncedWork())) await admin.reset({ signOut: true }); // factory reset
admin.conflictPolicy; admin.settings;     // the persisted config stores
admin.onConnectivityChange((s) => …);     // online / offline / checking
```

Safety is tiered in the surface: `clearCaches` drops only re-fetchable derived state, while `revert` / `forget` /
`forgetAll` / `reset` are destructive and pair with `hasUnsyncedWork` / `hasAnyUnsyncedWork`. `signOut({ purge })` logs
out and clears the session store, optionally resetting the local workspace for a shared device. See the
[parity checklist](design/workspace-admin-parity.md) for how this maps to the Java kit.

## Branches — create and merge (✅ now)

The browser counterpart of the Java tour's scene 13. Until this landed neither operation had an HTTP route at all:
`GET /projects/{id}/branches` listed them, and creating or merging was reachable only in-process, so the gap was on
the *server* before it was in the browser.

```ts
import { DEFAULT_BRANCH } from "@emf-vellum/client";

await ws.branches();                            // [{ name, head }] — a picker, and where a merge starts
await ws.createBranch("second-edition");        // forks at this workspace's current base
await ws.createBranch("from-a-tag", "v42");     // …or at a named version
const outcome = await ws.mergeFrom("second-edition", "PreferLocal");
if (outcome.status === "ABORTED") show(outcome.conflicts); // nothing was committed
```

| Piece | What it is |
| --- | --- |
| `POST /projects/{id}/branches` | `{name, from?}` → `{name, head}`. WRITE-gated; refuses a duplicate name. `from` defaults to the branch's current head |
| `GET /projects/{id}/branches` | `{branches: [name], heads: [{name, head}]}` — `heads` is additive, so an older server still answers |
| `?mergedFrom=` on `/commit` and `/commit-stream` | Makes the commit a **merge commit**: the new version carries that version as a second parent |
| `DEFAULT_BRANCH` | `"trunk"` — Java's `Branch.DEFAULT`. The one constant every branch-defaulting site imports |
| `mergeBase(ours, theirs)` | The fork point, from the two first-parent chains — so a merge carries only work done since they diverged |

**The workspace never switches branches.** A `WorkspaceHost` is open on one branch for its lifetime; repointing it
would strand the pending log, whose operations were recorded against that branch. `BranchWorkspaces` owns the second
workspace for you:

```ts
import { BranchWorkspaces, branchSlot } from "@emf-vellum/client";

const branches = new BranchWorkspaces({
  projectId: "proj",
  // The app builds the host, so it owns worker lifecycle — and MUST pass `slot` through, plus a pending log of its own.
  openOn: ({ projectId, branch, slot }) => openWorkspaceWorker({ projectId, branch, slot }),
});

await branches.current();                     // the active branch's workspace
await branches.switchTo("second-edition");    // work on another branch; the one you left is parked, not lost
await branches.on("second-edition");          // reach a branch without making it current (a merge source)
await branches.branchFromHere("third");       // create + open + switch, the one-button gesture
await branches.unsyncedBranches();            // which parked branches still hold uncommitted work — badge these
branches.close("second-edition");             // release a workspace; durable state survives, reopening recovers
```

> **`slot` is not optional bookkeeping.** A `WorkspaceStore`'s default slot is the project id, so two branches of one
> project share one snapshot — and because `checkout` *recovers* from an existing snapshot rather than overwriting,
> the second branch silently adopts the first's state and reports the branch you asked for while holding another
> branch's base. `branchSlot(projectId, branch)` mints the separated key; the default branch keeps the bare project
> id, so nothing existing has to migrate.

**Merging reconciles client-side and commits the result.** That is the same split the desktop uses: the merge algebra
runs where the conflict policy and the user's choices are, and the server records the edge. The consequence worth
relying on is that a merge is refused on a stale base, de-duplicated by its idempotency token, and quota-charged like
any commit — because it rides the ordinary commit route rather than one of its own.

**`mergeFrom` throws on a dirty workspace** rather than guessing what to do with uncommitted edits, and returns
`ABORTED` with the conflict clusters — having committed nothing — when the reconcile needs a human.

**`mergeBranch` merges and commits nothing.** The other branch's changes are pending afterwards, beside any edits that already
were, and the next commit records the merge. `ws.mergedFrom()` names the version until then, also after a reload.

```ts
const outcome = await ws.mergeBranch("second-edition");
if (outcome.status === "ABORTED") {
  // Nothing has changed. In each conflict `local` is this branch and `incoming` the other.
  const fromTheirs: string[] = await ask(outcome.conflicts); // ids of the elements to take from second-edition
  await ws.mergeBranch("second-edition", { keepingTheirs: fromTheirs });
}
await ws.commit("Merge the second edition"); // or ws.revert()
```

It brings in only what is newer than the last merge between the two branches, in either direction, and answers `UP_TO_DATE` when
there is nothing. A merge that brings no edits still leaves `hasPending()` true, because its commit is what the next merge starts
from. It is refused while an earlier commit is unconfirmed, and while a merge of a third branch waits.

> **The default branch is interop, not preference.** It must equal Java's `Branch.DEFAULT`. A mismatch does not throw:
> every read of a real project 404s, and the version-event filter silently matches nothing, so auto-update never
> fires. That exact bug was live in four files here; `test/branches.test.ts` now reads `Branch.java` and compares.

## `AttachmentService` — file attachments (✅ now)

The browser counterpart of the desktop kit's `BlobService` (M9), and the browser side of the Java tour's scenes 8 and
17. Content is content-addressed (lowercase-hex SHA-256) and lives in the blob store; the project holds a `File`
element carrying only `blobHash`, `size`, `name` and `contentType`, plus a `container` reference. That split is the
whole design — an attachment versions, checks out and merges like any element, and a file conflict is an ordinary
attribute conflict on `blobHash` with no merge machinery of its own.

```ts
import { AttachmentService, IndexedDbBlobCache } from "@emf-vellum/client";

const files = new AttachmentService(ws, client.blobs, { cache: await IndexedDbBlobCache.open() });

const a = await files.attach(folderId, "contract.pdf", bytes, "application/pdf"); // local: hash, cache, record
await files.open(a);                       // cache first, then GET /blobs/{hash}, caching what it fetches
await files.commitWithAttachments("add the contract"); // uploadPending() then commitWithRebase() — that order
await files.list(folderId); await files.byId(id);      // Attachment[] read out of the working project
await files.isPendingUpload(a); await files.pendingUploadCount(); // the "not on the server yet" badge
await files.replace(a, newBytes); await files.remove(a);
await files.cacheBytes(); await files.evictUnreferenced();        // local storage accounting
```

| Piece | What it is |
| --- | --- |
| `client.blobs` (`BlobTransport`) | `POST /blobs` (octet-stream → `{ ref }`) and `GET /blobs/{hash}` (404 ⇒ null), over the shared transport |
| `BlobCache` | `MemoryBlobCache` for tests; **`IndexedDbBlobCache` for a real app** — between `attach` and the upload the bytes exist nowhere else |
| `sha256Hex` / `isBlobHash` | the content address, matching Java's `HexFormat` output byte for byte |
| `Attachment`, `attachmentsIn`, `referencedHashes` | read a `File` node without going through the service |
| `BlobUnavailableError` | neither cached nor on the server — expected and renderable, usually a file another client has not pushed |

Two rules the surface will not keep for you. **Upload before you commit** — `commitWithAttachments` does it, and a
caller with its own commit flow must call `uploadPending()` first, or it publishes a reference whose bytes nobody can
serve. **Removing drops the reference, not the content** — an older version may still point at it, and the server's GC
is what collects an unreferenced blob. `uploadPending` also verifies the server filed the content under the hash the
reference was recorded with, and fails rather than leave a dangling reference.

`@emf-vellum/testkit` covers this end to end: `openTestWorkspace()` hands back a real `AttachmentService` in `files`, over
`server.blobs` and a blob cache on the durable side, so an attachment survives `reopen()` exactly as it would a reload.

## `DiagnosticsRecorder` — the Sync Trace (✅ now)

The browser counterpart of the workbench's Developer perspective (M10). A bounded ring buffer of timed
operations, fed by thin decorators over seams the client already has — **nothing records unless an app opts in**,
so the normal path pays nothing.

```ts
import { DiagnosticsRecorder, recordingFetch, recordingRpc } from "@emf-vellum/client";

const recorder = new DiagnosticsRecorder();                                   // default capacity 200
const client = VellumClient.open(baseUrl, { fetch: recordingFetch(fetch, recorder) });
const ws = workspaceFacade(recordingRpc(rpc, recorder, projectId));
```

| Member | Signature | Notes |
| --- | --- | --- |
| `new DiagnosticsRecorder` | `(options?: { capacity?: number; now?: () => number })` | `capacity` defaults to 200 (the desktop recorder's); `now` is injectable for deterministic tests. |
| `around` | `(op, projectId, action, summarize?, detail?) => Promise<T>` | Times `action`, records the outcome, **rethrows** on failure — recording never changes what the app sees. |
| `record` | `(entry: Omit<TraceEntry, "seq">) => TraceEntry` | For events that are not a call — going offline, a realtime reconnect. |
| `entries` / `size` | `() => TraceEntry[]` / `() => number` | Oldest first; `entries` is a copy. |
| `subscribe` | `(listener: () => void) => () => void` | Fires on record and on clear; returns an unsubscribe. |
| `clear` | `() => void` | Drops every row; sequence ids keep going, so they stay unique across a clear. |
| `summary` | `() => { count, errors, totalMillis, slowest }` | Derived here so every framework's panel shows the same numbers. |
| `toNdjson` | `() => string` | One JSON object per line, for a bug report. |
| `recordingFetch` | `(fetch, recorder, projectId?) => FetchLike` | Records every HTTP call with the **`X-Correlation-Id` that actually went on the wire**, so a row joins to the server's log for the same request. A non-2xx is marked as an error and still returned. |
| `recordingRpc` | `(rpc, recorder, projectId?) => WorkspaceRpc` | Records every worker verb (`ws.commit`, `ws.update`, …) with the status it resolved to. These make no HTTP of their own, so without this a trace shows the network and hides the engine — backwards when diagnosing an offline session. |

A `TraceEntry` carries `seq`, `startMillis`, `durationMillis`, `op`, `projectId`, `correlationId`, `status`,
`error` and `detail` — the same field set as the desktop kit's `TraceEntry`, so a trace exported from a browser
and one exported from the workbench read the same way.

All three example apps render it as a **dev-mode** panel (`?dev`, or any `vite dev` server), so a production
bundle never constructs a recorder at all.

## `@emf-vellum/react` — hooks (✅ now)

Runnable example: [`vellum-example-spa`](../vellum-example-spa/README.md) — the same SPA in each framework.

```tsx
import { VellumProvider, useProjects, useVersionEvents, usePresence, useWorkspace } from "@emf-vellum/react";
```

| Hook | Returns |
| --- | --- |
| `useVellumClient()` | the `VellumClient` from the nearest `<VellumProvider>` |
| `useProjects()` | `{ projects, loading, error, reload }` |
| `useVersionEvents(projectId, onEvent?)` | `{ event, status }` — the auto-update trigger |
| `usePresence(projectId)` | `{ peers, announce, status }` — the "also here" list |
| `useWorkspace(facade)` | `{ project, pending, hasPending, baseVersion, busy, error, edit, update, commit, commitWithRebase, sync, refresh }` — reactive binding over the offline `WorkspaceFacade`: the working reads plus the edit verbs, each of which mutates then re-reads. Pass `null` for an inert binding; call `refresh` (or `update`) from a `useVersionEvents` handler to auto-update. |

The offline-editing binding is at parity across all three adapters: `useWorkspace` (React hook / Vue composable) and
`workspaceStore` (Svelte store), each binding a `WorkspaceFacade`'s working reads + edit verbs to that framework's
reactivity model.

## `@emf-vellum/svelte` — stores (✅ now)

Runnable example: [`vellum-example-spa-svelte`](../vellum-example-spa-svelte/README.md) — the same SPA in each framework.

The same surface as `@emf-vellum/react`, as Svelte stores — one of three adapters over the one framework-neutral core (React
hooks, Svelte stores, Vue composables). Each store opens its work lazily (fetch/SSE/WebSocket on the first subscriber) and closes it when the
last subscriber leaves, which Svelte's `$store` auto-subscription drives on component mount/teardown.

```svelte
<script lang="ts">
  import { setVellumClient, getVellumClient, projectsStore, versionEventsStore, presenceStore } from "@emf-vellum/svelte";
  // setVellumClient(client) in a parent; then:
  const projects = projectsStore(getVellumClient());
</script>
{#each $projects.projects as id}<li>{id}</li>{/each}
```

| Store | Value | Extra |
| --- | --- | --- |
| `projectsStore(client)` | `{ projects, loading, error }` | `reload()` |
| `versionEventsStore(client, projectId, onEvent?)` | `{ event, status }` — the auto-update trigger | each event also calls `onEvent` |
| `presenceStore(client, projectId)` | `{ peers, status }` — the "also here" list | `announce(node)` |

`setVellumClient` / `getVellumClient` pass the client through Svelte context (the equivalent of `<VellumProvider>`); the
stores also take the client explicitly, so context is a convenience.

## `@emf-vellum/vue` — composables (✅ now)

Runnable example: [`vellum-example-spa-vue`](../vellum-example-spa-vue/README.md) — the same SPA in each framework.

The same surface again, as Vue 3 composables — the third adapter over the one framework-neutral core (React hooks,
Svelte stores, Vue composables, unchanged). `projectId` is reactive (a ref, getter, or plain value): the realtime
composables re-open on change and clean up on unmount via a scoped `watch`.

```vue
<script setup lang="ts">
import { useVellumClient, useProjects, useVersionEvents, usePresence } from "@emf-vellum/vue";
// provideVellumClient(client) in a parent; then:
const { projects } = useProjects(useVellumClient());
</script>
```

| Composable | Returns (refs) |
| --- | --- |
| `useProjects(client)` | `{ projects, loading, error, reload }` |
| `useVersionEvents(client, projectId, onEvent?)` | `{ event, status }` — the auto-update trigger |
| `usePresence(client, projectId)` | `{ peers, status, announce }` — the "also here" list |
| `useWorkspace(facade)` | `{ project, pending, hasPending, baseVersion, busy, error, edit, update, commit, commitWithRebase, sync, refresh }` — the offline `WorkspaceFacade` binding; `facade` is reactive (a ref/getter), so the refs reset + reload when it changes — hold it in a `shallowRef`, since `ref`'s deep unwrapping strips the facade's private fields and the result no longer typechecks as one |

`provideVellumClient` / `useVellumClient` pass the client through Vue's provide/inject; the composables also take the
client explicitly, so that is a convenience.

## Errors

Every rejection is a typed `VellumError` subclass, so callers branch on the failure kind:

| Status | Error | Meaning |
| --- | --- | --- |
| 401 | `AuthError` | no/invalid/expired session — re-`login` |
| 403 | `ForbiddenError` | session valid, permission missing |
| 404 | `NotFoundError` | project/version does not exist |
| 409 | `ConflictError` | optimistic conflict (stale base) — update and retry |
| 402 | `QuotaError` | quota exhausted (`.scope`) |
| 429/503 | `UnavailableError` | rate-limited / draining (`.retryAfterSeconds`) |
| 422 | `ValidationError` | commit rejected: the model failed validation |
| 423 | `LockUnavailableError` | the project's `sync` lock is held |
| 413 | `PayloadTooLargeError` | request body over the server limit |
| 0 | `NetworkError` | no HTTP response — offline, TLS, or a CORS block |

## Server requirements

The server must have the phase-0 browser-readiness wiring enabled: CORS with the SPA's origin on the allowlist
(`vellum.allowed.origins`, credential-free), and stream tickets (`POST /stream-tickets`) with ticket-authenticated
SSE/presence endpoints. See [ADR 0015](adr/0015-vellum-in-the-browser-offline-first-spas.md) phase 0.

## See also

- [ADR 0015](adr/0015-vellum-in-the-browser-offline-first-spas.md) — the decision, phased plan, and current progress.
- [`vellum-client-web/README.md`](../vellum-client-web/README.md) — the core package, per-area detail.
- [`vellum-react-web/README.md`](../vellum-react-web/README.md) — the React bindings.
- [`WorkspaceSdk.java`](../repository-client/src/main/java/com/humanfactor/emf/repository/client/workspace/WorkspaceSdk.java)
  — the Java façade this mirrors.
