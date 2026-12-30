# The Vellum web cookbook — offline-first recipes

**Status:** built, and guarded. One executed recipe per task an SPA developer actually has to perform, for the browser
SDK. Every code block below is quoted **verbatim from compiled, executed source** —
[`cookbook/cookbook.ts`](../vellum-client-web/cookbook/cookbook.ts) in `vellum-client-web` — and
[`test/cookbook.test.ts`](../vellum-client-web/test/cookbook.test.ts) both runs every recipe and asserts these blocks
have not drifted from it. Prose and code cannot diverge: change a recipe and the drift guard fails, naming the recipe,
until this page is re-quoted.

This is the task-shaped companion to [the web SDK reference](vellum-web-sdk-reference.md), which is organized by API
surface. Start here; go there for the full signature of anything you meet.

| # | Recipe | Answers |
|---|---|---|
| 1 | [Connect and read the catalog](#1--connect-and-read-the-catalog) | how do I reach a Vellum server from the browser? |
| 2 | [Edit offline, push when you reconnect](#2--edit-offline-push-when-you-reconnect) | what does offline-first actually look like in code? |
| 3 | [Resolve a conflict](#3--resolve-a-conflict) | two people edited the same thing — now what? |
| 4 | [Manage local client state](#4--manage-local-client-state) | what is on this device, what does it cost, how do I clear it safely? |
| 5 | [React](#5--react) | how do I bind all that to components? |
| 6 | [Svelte](#6--svelte) | …in Svelte? |
| 7 | [Vue](#7--vue) | …in Vue? |
| 8 | [Test it, without a server](#8--test-it-without-a-server) | how do I test an offline feature in CI? |
| 9 | [Stay signed in across a reload](#9--stay-signed-in-across-a-reload) | the user refreshed — now what? |
| 10 | [Render connectivity, don't guess it](#10--render-connectivity-dont-guess-it) | how do I show online/offline honestly? |
| 11 | [Expect another tab](#11--expect-another-tab) | why did opening the workspace fail in my second tab? |
| 12 | [Shed local state under pressure](#12--shed-local-state-under-pressure) | the browser is about to evict me — what do I delete? |
| — | [Shipping it](#shipping-it) | how do I actually serve this? |

## Starting from scratch

If you have no app yet, generate one rather than assembling it from the recipes below:

```sh
node vellum-create-app/bin/create-vellum-app.mjs my-notes --framework react   # or svelte, vue
cd my-notes && npm install && npm run dev
```

[`create-vellum-app`](../vellum-create-app/README.md) writes a small working app — connect, pick a project, edit
offline, commit — with the part that is genuinely awkward already wired: the classic Web Worker that runs the
J2CL-transpiled engine, and the Vite plugin that serves its bundles. Those files are byte-identical to the example
apps' and drift-guarded against them. The recipes below are then how you extend it.

## What these recipes run against

The code in each block is what your app writes: the real `VellumClient`, `WorkspaceFacade` and `WorkspaceAdmin`, over
the real transport, host, stores and worker RPC. Two things at the edges are stand-ins so the recipes can run in an
ordinary `vitest` process:

- the **server** is a scripted `SyncEndpoint` / `fetch` rather than a live Vellum server, and
- the **merge algebra** is an orchestration-level fake rather than the J2CL-transpiled engine.

Everything between those ends is production code. That split is deliberate — the transpiled engine against a live
server is already covered, in real Chromium, by the
[engine-soak, browser-storage and multi-process torture tiers](design/spa-offline-torture-test-harness.md); these recipes exist to keep the *documented shape
of the API* honest, which is the thing that rots.

## What you wire together

Before the recipes, the shape of the thing. Vellum gives you three objects on the main thread and runs the merge
engine in a Web Worker; you write the components, the provider, and the `Worker` itself. **Amber is yours, blue is
Vellum's.**

```mermaid
flowchart TB
  subgraph L1["Your app — you write and own this"]
    UI["Components<br/>editor · project list · status"]
    PROV["Provider / context<br/>VellumProvider · setVellumClient · provideVellumClient"]
    WK["The Worker<br/>new Worker('vellum-worker.js')"]
  end

  subgraph L2["The framework adapter"]
    BIND["@emf-vellum/react · @emf-vellum/svelte · @emf-vellum/vue<br/>four bindings — workspace · projects · presence · versionEvents"]
  end

  subgraph L3["@emf-vellum/client — main thread"]
    WF["WorkspaceFacade<br/>checkout · edit · update<br/>commitWithRebase · resolve"]
    ADM["WorkspaceAdmin<br/>list · usage · revert<br/>forget · reset"]
    VC["VellumClient<br/>login · projects · acl<br/>history · realtime"]
  end

  subgraph L4["Web Worker — one per open workspace"]
    HOST["WorkspaceHost<br/>stores + write lock"]
    ENG["Transpiled merge engine<br/>the same code the desktop runs"]
  end

  SRV[("Vellum server")]

  UI --> BIND
  PROV --> BIND
  BIND --> WF
  BIND --> VC
  ADM --> WF
  WK -. "you own its lifecycle" .-> HOST
  WF -. "Promise RPC" .-> HOST
  HOST --> ENG
  HOST -- "checkout · getChanges · commit" --> SRV
  VC -- "HTTP · SSE · WebSocket" --> SRV

  classDef mine fill:#fde9b8,stroke:#a8730a,stroke-width:2px,color:#3b2b00
  classDef given fill:#dce8fd,stroke:#2b56b8,color:#0d2450
  classDef remote fill:#e4e4e4,stroke:#555,color:#222
  class UI,PROV,WK mine
  class BIND,WF,VC,ADM,HOST,ENG given
  class SRV remote
  style L1 fill:#fffdf5,stroke:#d9c48a
  style L2 fill:#fafcff,stroke:#c3d3f0
  style L3 fill:#fafcff,stroke:#c3d3f0
  style L4 fill:#fafcff,stroke:#c3d3f0
```

*Figure: [vellum-web-integration-components.svg](diagrams/vellum-web-integration-components.svg) — the same picture, pre-rendered.*

Two boundaries in that picture are worth internalising early, because they explain most of the API's shape:

- **The worker boundary.** Every workspace verb is a Promise across a worker RPC, so `edit` / `commit` / `update` are
  all `async` — there is no synchronous read of the model. That is what keeps a large merge off the UI thread.
- **Two paths to the server.** `VellumClient` talks to it over HTTP/SSE/WebSocket for catalog, ACL, history and
  realtime; the worker talks to it *separately* for checkout, changes and commits. An app can be offline for the
  second while still online for the first, which is why connectivity is a signal rather than a mode.

Each recipe receives its workspace as an argument. The fixture that assembles one — stores, host, loopback RPC — sits
just outside the quoted regions in the source, the way a browser app would instead pass a `Worker` and a
`RepositoryEndpoint`. The app-facing half, `workspaceFacade(client)`, is identical either way.

## 1 · Connect and read the catalog

Open a client, check the server is up, sign in, list what you can see. `fetch` is injectable — which is how these
recipes run outside a browser, and how you stub the server in your own tests.

<!-- recipe: connect -->
```ts
const client = VellumClient.open(baseUrl, { fetch: fetchImpl });

const { ready } = await client.readyz();
if (!ready) throw new Error("server is not ready");

await client.login("ada", "secret");         // stores the session; every later call carries it
const projectIds = await client.projects.listProjects();

return projectIds;
```

The session is stored on the client, so every later call carries it. To survive a page reload, persist the id and hand
it back with `client.useSession(id)` — see the reference's
[connectivity & session persistence](vellum-web-sdk-reference.md#connectivity--session-persistence--now) section.

## 2 · Edit offline, push when you reconnect

The core loop. `checkout` materializes the server's state into a local workspace once; after that, edits go into a
**durable pending log** and the app keeps working with no network at all. Nothing is sent until you push.

<!-- recipe: offline-edit -->
```ts
await ws.checkout();                        // materialize the server's state locally (or recover an existing copy)

// …the network goes away. Edits are recorded into the durable pending log, not sent.
await ws.edit([{ op: "setAttribute", element: "doc", feature: "title", value: "written on a train" }]);
await ws.edit([{ op: "setAttribute", element: "doc", feature: "subtitle", value: "offline-first" }]);

const pendingWhileOffline = (await ws.pending()).length;
const dirty = await ws.hasPending();        // drive a "N unsynced edits" indicator from this

// …the network comes back. Commit-first: push, and rebase only if our base went stale.
const pushed = await ws.commitWithRebase("offline edits");
if (pushed.phase !== "commit") throw new Error("a hard conflict needs resolving — see recipe 3");

return { pendingWhileOffline: dirty ? pendingWhileOffline : 0, version: pushed.commit.version };
```

**Reach for `commitWithRebase`, not `sync`.** Both push, but `commitWithRebase` commits *first* and reconciles only if
the base turned out stale. That ordering is what makes it safe to retry after an uncertain commit — if the ack was lost
mid-flight, the durable idempotency token de-dupes your own already-committed change, where an update-first path could
double-apply a non-idempotent operation. `sync` (update-then-commit) is the right verb when your intent is genuinely
"catch up, then commit".

**It waits between attempts, and the budget is a clock.** A refused commit means someone else's landed, so retrying
instantly means every contender re-asks at the same moment — measured at 100 clients on one project, that shape left
98 of them landing nothing. `commitWithRebase` backs off with jitter and gives up on a **30-second wall-clock
deadline**, not on a number of attempts: how long an attempt takes is a property of the server's datastore, so a
count that is generous against one is silently lossy against another. Pass your own tolerance if the default is
wrong for you — a background sync can afford far longer than a save behind a button:

```ts
new WorkspaceHost({ …, retry: SyncRetry.defaults({ deadlineMillis: 120_000 }) });
```

When the budget runs out it throws `SyncNotConvergedError`, carrying the attempts made and the time spent. Nothing
was committed and the edits are still pending, so the next push carries them; the two numbers together tell you which
kind of trouble it was, since many attempts over a short span is contention (a longer deadline helps) and few over a
long one is a saturated server (it does not).

`hasPending()` and `pending()` are cheap reads: drive an "N unsynced edits" indicator straight off them.

## 3 · Resolve a conflict

Under `AbortOnHardConflict` the engine refuses to guess. Nothing is applied, and the clashing pairs are parked in an
inbox for the app to render — then re-merged under a policy the user chose.

<!-- recipe: resolve-conflict -->
```ts
const outcome = await ws.update("AbortOnHardConflict");

if (outcome.status !== "ABORTED") return { parked: 0, status: outcome.status };

// Nothing was applied. The clashing pairs are parked, so the UI can show them side by side.
const inbox = await ws.conflicts();
for (const { local, incoming } of inbox) {
  console.log("conflict", { mine: local, theirs: incoming });
}

// The user picks a side; re-merge the inbox under that policy.
const resolved = await ws.resolve("PreferIncoming");

return { parked: inbox.length, status: resolved.status };
```

`ABORTED` means exactly that: the workspace is untouched, so it is safe to show the inbox and wait. `resolve` re-merges
the parked pairs under `PreferLocal` or `PreferIncoming` and rebases on a clean merge. To show a user what an update
*would* do before committing to it, `previewUpdate` runs the same reconcile as a dry run.

Recipes 2 and 3 are two paths through one state machine. The whole local lifecycle is small enough to hold in your
head, and every transition is a verb you have now seen:

```mermaid
stateDiagram-v2
  direction TB

  [*] --> NotLocal
  NotLocal --> Clean: checkout()
  Clean --> Dirty: edit(ops)
  Dirty --> Clean: commitWithRebase(msg) → phase "commit"
  Dirty --> Conflicted: update("AbortOnHardConflict") → status "ABORTED"
  Conflicted --> Clean: resolve(policy)
  Dirty --> Clean: revert() — discard edits, keep the checkout
  Clean --> NotLocal: forget() — drops workspace + registry entry

  note right of NotLocal
    Nothing on this device yet.
    share() creates the project
    server-side and opens it here.
  end note

  note right of Dirty
    Edits are durable in the pending
    log the moment edit() resolves.
    hasPending() drives your
    "N unsynced edits" indicator.
  end note

  note right of Conflicted
    Nothing was applied — the
    workspace is untouched, so it is
    safe to show conflicts() and wait
    for the user to pick a side.
  end note
```

*Figure: [vellum-web-workspace-lifecycle.svg](diagrams/vellum-web-workspace-lifecycle.svg) — the workspace lifecycle, with the verb that drives each transition.*

The two states to design your UI around are **Dirty** (work exists only here — show it) and **Conflicted** (nothing
was applied — ask, do not guess).


## 4 · Manage local client state

`WorkspaceAdmin` is the single object for everything on the device: what is checked out, what it costs, and the tiered
ways to get rid of it.

<!-- recipe: local-state -->
```ts
const open = await admin.list();             // which projects are checked out locally
const report = await admin.usage();          // snapshot + registry bytes, and the origin's storage estimate

// Safe: drops only re-fetchable derived state.
await admin.clearCaches();

// Destructive verbs are guarded — never discard work the server has not seen.
let discarded = false;
if (!(await admin.hasUnsyncedWork(projectId))) {
  await admin.revert(projectId);             // undo local edits, keep the checkout
  discarded = true;
}

return { open: open.length, snapshotBytes: report.snapshotBytes, discarded };
```

Which is worth a picture of its own, because "local state" is four different stores with different
durability, and the destructive verbs hit different ones:

```mermaid
flowchart TB
  subgraph browser["The browser origin — none of this is shared with anyone else"]
    direction TB

    subgraph opfs["OPFS — durable, worker-only"]
      PL["Pending log<br/>your uncommitted edits<br/>survives a crash or a closed tab"]
    end

    subgraph idb["IndexedDB — durable, main thread"]
      SNAP["Snapshots<br/>one per checked-out project"]
      REG["Registry blob<br/>which projects are local"]
      SET["Settings + conflict policy"]
    end

    subgraph vol["Volatile — gone on reload"]
      SESS["Session id<br/>unless you persist it"]
      CACHE["Service-worker read cache"]
    end
  end

  SRV[("Vellum server<br/>the only shared truth")]

  PEND["hasPending() · pending() · usage()"] --> PL
  PROJ["project() · baseVersion()"] --> SNAP
  LIST["admin.list() · WorkspaceRegistry"] --> REG
  CONF["admin.settings · admin.conflictPolicy"] --> SET
  AUTH["client.session() · useSession()"] --> SESS
  CLR["admin.clearCaches()"] --> CACHE

  PL -- "commitWithRebase()" --> SRV
  SRV -- "checkout() · update()" --> SNAP

  classDef durable fill:#dff0e3,stroke:#137333,color:#0b3d1a
  classDef volatile fill:#fbe0dd,stroke:#b3261e,color:#4a0f0b
  classDef api fill:#dce8fd,stroke:#2b56b8,color:#0d2450
  classDef remote fill:#e4e4e4,stroke:#555,color:#222
  class PL,SNAP,REG,SET durable
  class SESS,CACHE volatile
  class PEND,PROJ,LIST,CONF,AUTH,CLR api
  class SRV remote
  style browser fill:#fcfcfc,stroke:#bbb
  style opfs fill:#f5fbf6,stroke:#9ccaa8
  style idb fill:#f5fbf6,stroke:#9ccaa8
  style vol fill:#fdf6f5,stroke:#e0b3ae
```

*Figure: [vellum-web-state-residency.svg](diagrams/vellum-web-state-residency.svg) — where each piece of local state lives, and which call reads it.*

The green boxes survive a reload and a crash; the red ones do not. The pending log is the one that matters most: an
edit is durable the moment `edit()` resolves, before any network call, which is the whole basis of the offline
guarantee.

Safety is tiered on purpose, and the tiers are worth learning before you wire a settings screen:

| Verb | Drops | Guard first with |
|---|---|---|
| `clearCaches` | derived, re-fetchable state only | — |
| `revert(id)` | local edits; **keeps** the checkout | `hasUnsyncedWork(id)` |
| `forget(id)` | the whole local workspace + its registry entry | `hasUnsyncedWork(id)` |
| `reset()` | every workspace, then the store — a factory reset | `hasAnyUnsyncedWork()` |

`usage()` reports snapshot and registry bytes plus the origin's `navigator.storage.estimate()`; per-project pending
bytes come from `usageOf(id)`, since each workspace's pending log lives in its own worker.

## The framework adapters

Recipes 5–7 are deliberately **the same task in three spellings**: render the working state, record an edit, show an
unsynced indicator, and push. The adapters are symmetric by design — one context provider plus four bindings
(`workspace`, `projects`, `presence`, `versionEvents`) — so reading one recipe teaches you all three.

What differs is only how each framework spells reactivity:

| | Provide the client | Bind a workspace | Read a value |
|---|---|---|---|
| React | `<VellumProvider client>` | `useWorkspace(facade)` | destructured plain values |
| Svelte | `setVellumClient(client)` | `workspaceStore(facade)` | `$workspace.hasPending` |
| Vue | `provideVellumClient(client)` | `useWorkspace(facade)` | `hasPending.value` (unwrapped in templates) |

Each binding owns the same contract: reactive reads (`project` / `pending` / `hasPending` / `baseVersion` / `busy` /
`error`) and the SDK verbs (`edit` / `update` / `commit` / `commitWithRebase` / `sync` / `refresh`), each of which
refreshes the reads when it settles. You never call `refresh` by hand except from a version-event handler after a
*remote* commit.

Each framework also has a **runnable example app** — the same SPA three times, so you can read a whole application
rather than a snippet: [React](../vellum-example-spa/README.md), [Svelte](../vellum-example-spa-svelte/README.md),
[Vue](../vellum-example-spa-vue/README.md). Each README opens with a table of what its framework forces to differ from
the React original, which is a shorter list than you might expect.

## 5 · React

`useWorkspace` returns plain values, so a component reads them directly. `busy` gates the controls while a verb is in
flight; `hasPending` drives the offline-first affordance.

<!-- recipe: react-editor -->
```tsx
export function DocumentEditor({ workspace }: { workspace: WorkspaceFacade }) {
  const { project, hasPending, pending, busy, error, edit, commitWithRebase } = useWorkspace(workspace);

  if (error) return <p role="alert">Could not reach the workspace.</p>;
  if (!project) return <p>Opening…</p>;

  return (
    <>
      <button disabled={busy} onClick={() => edit([{ op: "setAttribute", element: "doc", feature: "title", value: "renamed" }])}>
        Rename
      </button>

      {/* `hasPending` is the offline-first affordance: work is safe locally, it just has not been pushed yet. */}
      {hasPending && <span>{pending.length} unsynced edits</span>}

      <button disabled={busy || !hasPending} onClick={() => commitWithRebase("from the editor")}>
        Push
      </button>
    </>
  );
}
```

Provide the client once at the root with `<VellumProvider client={client}>`; `useProjects`, `usePresence` and
`useVersionEvents` all read it from context and throw a named error if used outside the provider.

## 6 · Svelte

Svelte's adapter is a **store**, so the recipe is store usage — which is exactly what a component's `$workspace`
auto-subscription compiles to. In a `.svelte` file you write `$workspace.hasPending` and the compiler writes the
subscription and teardown for you.

<!-- recipe: svelte-editor -->
```ts
const workspace = workspaceStore(facade);

// In a .svelte component this is `$workspace` — the compiler writes this subscription for you.
const stop = workspace.subscribe((state: WorkspaceState) => {
  if (state.error) return render("Could not reach the workspace.");
  if (!state.project) return render("Opening…");

  // `hasPending` is the offline-first affordance: work is safe locally, it just has not been pushed yet.
  render(state.hasPending ? `${state.pending.length} unsynced edits` : "All changes pushed");
});

const rename = () => workspace.edit([{ op: "setAttribute", element: "doc", feature: "title", value: "renamed" }]);
const push = () => workspace.commitWithRebase("from the editor");
```

The store is lazy: it reads the working state when the first subscriber arrives and stops when the last one leaves, so
an unmounted component costs nothing.

## 7 · Vue

Vue's adapter is a **composable** returning refs. This is the `<script setup>` half; refs unwrap in the template, so
`<span v-if="hasPending">{{ status }}</span>` needs no `.value`.

<!-- recipe: vue-editor -->
```ts
const { project, pending, hasPending, busy, error, edit, commitWithRebase } = useWorkspace(facade);

// Refs unwrap in the template, so `<span v-if="hasPending">{{ status }}</span>` just works.
const status = computed(() => {
  if (error.value) return "Could not reach the workspace.";
  if (!project.value) return "Opening…";
  // `hasPending` is the offline-first affordance: work is safe locally, it just has not been pushed yet.
  return hasPending.value ? `${pending.value.length} unsynced edits` : "All changes pushed";
});

const rename = () => edit([{ op: "setAttribute", element: "doc", feature: "title", value: "renamed" }]);
const push = () => commitWithRebase("from the editor");
```

`useWorkspace` accepts a `MaybeRefOrGetter`, so passing a ref that swaps to a different workspace re-binds the
composable rather than requiring you to tear it down.

## 8 · Test it, without a server

Every recipe above is a thing your app does; this is how you keep it working. `@emf-vellum/testkit`'s
`openTestWorkspace` hands you a **real** `WorkspaceFacade`, over the real host, the real stores and the real worker
RPC protocol — substituting only the two things a unit test cannot have, the J2CL engine bundle and the network. So
there is no second implementation of the verbs to drift out of step with the first, and the scenarios that matter
most offline are reachable: a stale-base 409, an idempotency key de-duplicating a lost acknowledgement, and
uncommitted work surviving a reload.

<!-- recipe: test-workspace -->
```ts
// A real WorkspaceFacade over the real host and stores — only the engine and the network are in-memory.
const ws = await openTestWorkspace({ initial: project({ book: { title: "orig", pages: "100" } }) });

// Edit offline. `edit()` reads the current value so the change package carries a faithful `oldValue`.
await ws.facade.edit([edit(await ws.facade.project(), "book", "title", "my title")]);

// Someone else commits while we were offline — this is how a test creates an incoming change at all.
ws.server.commitAs(ws.projectId, [edit(ws.server.state(ws.projectId), "book", "pages", "200")]);

// Push. Our base is stale, so this rides a real 409 → reconcile → retry inside `commitWithRebase`.
const outcome = await ws.facade.commitWithRebase("my edit");

const committed = ws.server.state(ws.projectId);
const landed = {
  phase: outcome.phase, // "commit"
  title: attribute(committed, "book", "title"), // "my title" — ours survived the rebase
  pages: attribute(committed, "book", "pages"), // "200" — so did theirs
  stillPending: await ws.facade.hasPending(), // false
};

// Uncommitted work survives a reload, because the pending log and snapshot are the real ones.
await ws.facade.edit([edit(await ws.facade.project(), "book", "title", "not yet pushed")]);
const reloaded = await ws.reopen();
const recovered = attribute(await reloaded.facade.project(), "book", "title"); // "not yet pushed"
```

Reach for `mockFetch` instead when the HTTP shape is the subject, and `vellumServerFetch(server)` to serve the
online reads — login, the catalog, per-project head — out of the same in-memory server the workspace commits to, so
the list a component renders and the project it edits cannot disagree.

Attachments come with it: `ws.files` is a real `AttachmentService` over `ws.server.blobs` and a blob cache on the
durable side, so an attachment survives `reopen()` as it would a reload, and `ws.server.blobs.has(hash)` answers the
question recipe 13 turns on — was the content up there before the reference was published?

The contract those semantics are pinned by is published too, at `@emf-vellum/testkit/contract`: run
`workspaceContract(name, open)` against your own workspace implementation if you build one. It is a contract that has
been watched failing — the testkit's drift test breaks its own engine in four realistic ways and asserts which check
catches each.

## 9 · Stay signed in across a reload

The first thing that breaks in an SPA after login is the refresh. `VellumClient` holds the session in memory only — on
purpose, because a session id is a **bearer token** and persisting one widens the blast radius of an XSS. Persistence is
therefore opt-in, and this is what opting in looks like.

<!-- recipe: restore-session -->
```ts
// `sessionStorage` is the shared-device choice (cleared when the tab closes); `localStorage` survives a restart.
const sessions = new WebStorageSessionStore(storage);
const client = VellumClient.open(baseUrl, { fetch: fetchImpl });

// On boot, before showing a login form: adopt what the last visit stored. Returns null when there is nothing,
// or when the stored id belongs to a different server — a token is never cross-adopted.
const restored = await restoreSession(sessions, client);

if (!restored) {
  await client.login("ada", "secret");
  // Persist the session **id**, never the password: a token the server can revoke, not a reusable credential.
  await rememberSession(sessions, client, { username: "ada" });
}

// A restored id is a hint, not a proof. The first real call is what re-validates it — handle a 401 here by
// clearing the store and falling back to the login form.
await client.projects.listProjects();
```

Pick the storage deliberately: `sessionStorage` clears when the tab closes (the shared-device choice), `localStorage`
survives a restart. Clear it on logout — `WorkspaceAdmin.signOut()` does that as one atomic step along with dropping the
read cache.

## 10 · Render connectivity, don't guess it

`navigator.onLine` tells you the radio is on, not that your server is reachable. The monitor is one explicit state the
UI renders and the sync loop reads, learned from the calls the app already makes — it never busy-polls while healthy.

<!-- recipe: connectivity -->
```ts
const monitor = new ConnectivityMonitor();
const stop = monitor.subscribe(render); // "online" | "offline" | "checking" — fired only on a real transition

// Learn passively from a call the app was making anyway. `observe` classifies the outcome and rethrows
// unchanged, so it is transparent: a NetworkError means unreachable, any other error means the server answered.
try {
  await monitor.observe(client.projects.listProjects());
} catch {
  // Handle the failure as the feature requires — the monitor has already recorded what it meant.
}

// Only when in doubt, confirm once. In a browser, `bindNavigatorConnectivity(monitor, readinessProbe(client))`
// wires the window's online/offline events to this same probe, so a reconnect confirms instead of assuming.
const state = await monitor.checkNow(readinessProbe(client));

stop();
return state;
```

The distinction that matters: **the server being unreachable does not stop the workspace.** Edits keep recording into
the durable pending log, and `commitWithRebase` pushes them when the server comes back. Offline is a banner, not a
disabled editor — which is the whole reason for the offline tier.

## 11 · Expect another tab

One workspace, one writer, per browser. A second tab that opens the same project gets a typed error rather than a
corrupted log, and this is a normal state of a multi-tab app rather than a failure to report.

<!-- recipe: single-writer -->
```ts
try {
  const ws = await open(); // your `new Worker(…)` + `connectMergeCoreWorker(…)`
  await ws.checkout();
  return { mode: "editing" };
} catch (error) {
  if (error instanceof WorkspaceBusyError) {
    // Another tab of this browser holds the single-writer lock. Do not retry in a loop — defer to it, and offer
    // a read-only view. The lock is released when that tab closes the workspace.
    return { mode: "read-only", message: "This project is open for editing in another tab." };
  }
  throw error; // anything else is a real failure
}
```

Do not retry in a loop: the lock is released when the holding tab closes the workspace, and until then a retry is just
noise. The [browser-storage torture tier](design/spa-offline-torture-test-harness.md) proves both halves — the refusal, and the
admission once the holder releases.

## 12 · Shed local state under pressure

A browser can evict an origin's storage, and an offline-first app is exactly the kind that fills it. What keeps
eviction from costing a user their work is shedding in the right order, before the browser picks for you.

<!-- recipe: storage-pressure -->
```ts
const report = await admin.usage();
const estimate = report.estimate; // navigator.storage.estimate(), where the browser offers it
const tight = estimate?.quota ? (estimate.usage ?? 0) / estimate.quota > 0.9 : false;

const forgotten: string[] = [];
if (tight) {
  // 1. Derived state first — always safe, always re-fetchable.
  await admin.clearCaches();

  // 2. Then whole workspaces, but only ones the server has already seen. `hasUnsyncedWork` is the guard that
  //    makes this policy safe to run automatically; without it this loop would silently destroy a user's work.
  for (const entry of await admin.list()) {
    if (!(await admin.hasUnsyncedWork(entry.projectId))) {
      await admin.forget(entry.projectId);
      forgotten.push(entry.projectId);
    }
  }
}
```

`hasUnsyncedWork` is what makes this safe to run automatically; without it the loop would silently destroy work the
server has never seen. Note that `estimate` is injectable on `WorkspaceAdmin` — a policy that decides what to delete is
not one to leave untested, and `navigator.storage.estimate()` exists only in a browser.

## 13 · Attach a file offline

An attachment's content does not travel in the version history. It lives in a content-addressed blob store, and the
project holds a `File` node carrying only the hash. Everything about attachments follows from that split — including
the one way an offline-first app can publish something broken.

<!-- recipe: attachments -->
```ts
// The cache must be durable — in a browser, `await IndexedDbBlobCache.open()`. Between the attach and the upload
// the user's file exists nowhere else, so a cache that a reload clears turns a pending attachment into a
// reference to nothing.
const files = new AttachmentService(ws, blobs, { cache });

// Attaching is entirely local: hash the bytes, cache them, record a `File` node pointing at the hash. No network,
// so this works on a plane, and identical content attached twice stores one blob.
const attached = await files.attach(folderId, name, content, "application/pdf");

// It reads back the whole time it is pending, from the cache — the user never sees a file they cannot open.
const readBack = await files.open(attached);

// One call, because the order is not a preference: content up first, then the commit that publishes the
// reference. Commit first and the next client to check out gets a `File` node whose bytes nobody can serve —
// and nothing about the project looks wrong until someone opens it.
const { uploaded } = await files.commitWithAttachments(`add ${name}`);
```

`blobs` is `client.blobs` — the `BlobTransport` over `POST /blobs` and `GET /blobs/{hash}`. The pieces stay public
because `commitWithAttachments` is only the common sequencing: an app with its own commit flow calls `uploadPending()`
itself, and the rule it must keep is the same one.

Three things are worth knowing before you build UI on this:

- **`isPendingUpload(attachment)` is your badge**, and it is honest in both directions — a file that arrived in a
  checkout is never marked pending, because `open` records what it fetched as already on the server. After a reload the
  service has forgotten what it uploaded and may re-upload; the store is content-addressed, so that costs bandwidth,
  never correctness.
- **`open` throws `BlobUnavailableError`** when neither the cache nor the server has the bytes. Render it — the usual
  cause is a file another client attached and has not pushed yet, which is a normal state, not a fault.
- **`remove` drops the reference, not the content.** An older version may still point at it; the server's GC is what
  eventually collects a blob nothing references. `evictUnreferenced()` is the local counterpart, and it is safe by the
  same argument: anything still referenced is either re-fetchable or still pending upload.

A file conflict needs no special handling. Two clients repointing the same `File` at different bytes is an ordinary
attribute conflict on `blobHash`, so recipe 3 resolves it unchanged — that is the payoff of a file being an ordinary
element.

## 14 · Branch and merge

A branch is a **pointer at a version**, not a copy. Creating one costs nothing, copies nothing, and cannot lose
anything — which is why an app can offer it as an ordinary action rather than a ceremony. Merging is an ordinary
optimistic commit that happens to carry a second parent.

<!-- recipe: branch-merge -->
```ts
// A branch starts at a version — here, wherever this workspace currently is. Nothing is copied; its head *is*
// that version until something is committed onto it, which is why this is safe to offer as an ordinary action.
const branch = await ws.createBranch(name);

// This workspace stays on its own branch: switching it in place would strand the pending log, whose operations
// were recorded against the branch it is on. `BranchWorkspaces` holds one workspace per branch and does the
// switching — including giving each branch its own storage slot, without which they share a snapshot.
const all = await ws.branches(); // [{ name, head }] — enough for a picker, no round trip per branch

// …work happens on both branches, over hours or days…

// Merging brings the other branch's work since the fork into this one, as a single merge commit whose second
// parent is that branch's tip. Only the fork-point-onward work is carried: the fork is computed from the two
// histories, not assumed.
const outcome = await ws.mergeFrom(name, "PreferLocal");

if (outcome.status === "ABORTED") {
  // A hard conflict stops the merge *before* anything is committed — show the clusters and let the user choose,
  // exactly as recipe 3 does for an update. A half-landed merge would be far worse than none.
  console.log("merge conflicts", outcome.conflicts);
}
```

Five things to know before building UI on this:

- **The workspace does not switch branches — `BranchWorkspaces` does.** A `WorkspaceHost` is open on one branch for
  its lifetime; repointing it would strand the pending log. The helper holds one workspace per branch, switches
  between them (`switchTo`, `branchFromHere`), reports which parked branches still hold uncommitted work
  (`unsyncedBranches`), and — the part that is not bookkeeping — gives each branch **its own storage slot**. Without
  that they share one snapshot, and because `checkout` recovers rather than overwrites, the second branch silently
  adopts the first's state while reporting the branch you asked for.
- **`mergeFrom` refuses to run with uncommitted edits.** A merge commit's change package is derived from committed
  state on both sides; landing one over un-pushed work would either drop that work or commit it under a merge
  message. Commit or revert first, or use `mergeBranch`, which works beside them.
- **To let the user look first, use `ws.mergeBranch(name)`.** It leaves the other branch's changes pending and commits nothing;
  the next `commit` records the merge, and `revert` drops it. On `ABORTED` nothing has changed: ask, then call again with
  `{ keepingTheirs: [elementIds] }` for the elements to take from the other branch. It also starts from the last merge between the
  two branches, where `mergeFrom` starts from the fork every time.
- **The reconciliation runs in your browser, not on the server.** The merge algebra belongs where the conflict policy
  and the user's choices are; the server records the second parent and stays the arbiter of ordering and validity. So
  a merge is refused on a stale base, de-duplicated by its idempotency token, and quota-charged exactly like any other
  commit — because it *is* one.
- **The second parent is the point.** Without it the model state would still be right and the version graph would be
  wrong: history would show the branch's work appearing from nowhere, and every reader of `mergedFrom` — including the
  workbench's history graph — would draw a straight line where a merge happened.

There is no separate conflict path for branches: a cross-branch clash is the same attribute conflict as any other, so
recipe 3 resolves it unchanged.

## 15 · Save under the project lock

Every other push in this document is optimistic: commit first, reconcile if the base turned out stale, and never
stop anyone else. `syncLocked` is the opposite trade — it holds the project's server-side lock across *both* the
update and the commit, so no other writer can land anything in between. Reach for it when interleaving is not
merely awkward but wrong, and understand what it costs: a contended project serializes, and the lock is a **lease**.

<!-- recipe: locked-save -->
```ts
// Reach for this only when writers must not interleave AT ALL. `commitWithRebase` is the default push: it commits
// first, so an uncertain commit is safe to retry, and it never blocks anyone. `syncLocked` serializes the project
// — every other client's commit is refused for as long as this section runs — and holds a *lease*, so the section
// itself can fail in a way the optimistic path cannot.
try {
  const out = await ws.syncLocked("locked save");
  return out.phase === "commit"
    ? `saved as ${out.commit.version}`
    : "a hard conflict needs resolving before this can save — see recipe 3";
} catch (error) {
  // OUR OWN lease ran out. A holder that dies must not block the project forever, and from the server's side a
  // slow holder looks exactly like a dead one — so a section that outlives its lease loses the project and its
  // commit is refused after all the merge work. Nothing was committed and the pending edits are intact, but the
  // merge was computed against a project we no longer owned: REDO the sync, do not resend it. Recurrence is a
  // sizing problem — the section is too wide, or the lease too short — not a reason to retry harder.
  if (error instanceof LeaseExpiredError) {
    return `this save ran ${error.heldForMillis} ms and outlived its turn; starting it again`;
  }

  // SOMEONE ELSE holds the lock. Wait — do not update: updating cannot release another client's lock, and if we
  // are already at head it is a round trip that changes nothing. `retryAfterSeconds` is the holder's remaining
  // lease: a CEILING on the wait, not a delay to sleep out. A lock is held for about a millisecond in practice
  // against a 30-second lease, so backing off and retrying beats waiting it out by four orders of magnitude.
  if (error instanceof LockUnavailableError) {
    return "someone else is saving right now; waiting for them to finish";
  }

  // Anything else is not contention — an outage, or a bug. Let it propagate: reporting a server that has stopped
  // answering as "someone else is saving" sends a retry loop at a database that cannot serve it.
  throw error;
}
```

The lease is what makes this different from every other recipe here, and it is worth stating plainly. The server
cannot tell a slow holder from a dead one, and a dead holder must not block the project forever — so the lock
expires on its own. `syncLocked` renews it on a timer for as long as the section runs, which is why the failure
below is rare rather than routine; but a section that outruns even that loses the project, and its commit is
refused **after** all the merge work is done.

Three consequences for an app:

- **A lost lease means redo, not resend.** The update, the merge and the change package were all computed against a
  project this client no longer owned. Nothing was committed and the pending edits are intact — the next
  `syncLocked` will carry them — but re-sending the same package would be re-sending a merge against the wrong base.
- **Keep the section narrow.** Anything that waits for a human inside the lock will eventually outrun the lease. An
  interactive merge is the classic version; do the reconciling *outside*, then take the lock to land it.
- **Recurrence is a number, not a mystery.** `LeaseExpiredError.heldForMillis` is how long the section actually ran.
  Compare it against the server's `vellum.sync.lock-lease` (30 seconds by default): if the honest sync is longer,
  raise the lease; if it is not, the section is doing something that does not belong inside it.

`commitWithRebase` remains the verb to reach for by default — it is the one whose crash recovery is exactly-once,
since the durable idempotency token de-duplicates an already-committed change that a lost acknowledgement would
otherwise repeat.

## Shipping it

Not a recipe, because there is no runnable snippet — this is build configuration, and the parts that *can* be executed
are already covered by [`create-vellum-app`'s](../vellum-create-app/README.md) verify step. Four things decide whether
a Vellum SPA works once it leaves your machine:

1. **The engine is three scripts, not a module.** The J2CL bundle is `goog` output — a bootstrap, the JRE, and the app,
   loaded in that order. They are a Maven build artifact (`mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore
   package`), not an npm dependency, so your bundler has to be told where they are.
2. **The worker must stay classic.** `worker.format: "iife"` in the Vite config. A module worker cannot
   `importScripts`, and the failure is a runtime error in the worker rather than a build error.
3. **A missing engine builds fine.** The plugin logs a hint and emits nothing, so a production build succeeds with no
   engine at all and the app degrades to read-only. Assert the bundles are in your build output; the exit code will not
   tell you.
4. **Same-origin is the simple path.** The SPA and the JSON API on one origin means no CORS and no preflight on the
   commit path. The [desktop host](../vellum-desktop) and the `run-spa-server-ui` e2e exercise both use that shape.

## Adding a recipe

Recipes live in the package they exercise, each in a `cookbook/` directory beside `src/`:

| Package | Source | Runs it |
|---|---|---|
| `vellum-client-web` | [`cookbook/cookbook.ts`](../vellum-client-web/cookbook/cookbook.ts) | [`test/cookbook.test.ts`](../vellum-client-web/test/cookbook.test.ts) |
| `vellum-react-web` | [`cookbook/cookbook.tsx`](../vellum-react-web/cookbook/cookbook.tsx) | [`test/cookbook.test.tsx`](../vellum-react-web/test/cookbook.test.tsx) |
| `vellum-svelte-web` | [`cookbook/cookbook.ts`](../vellum-svelte-web/cookbook/cookbook.ts) | [`test/cookbook.test.ts`](../vellum-svelte-web/test/cookbook.test.ts) |
| `vellum-vue-web` | [`cookbook/cookbook.ts`](../vellum-vue-web/cookbook/cookbook.ts) | [`test/cookbook.test.ts`](../vellum-vue-web/test/cookbook.test.ts) |
| `vellum-testkit-web` | [`cookbook/cookbook.ts`](../vellum-testkit-web/cookbook/cookbook.ts) | [`test/cookbook.test.ts`](../vellum-testkit-web/test/cookbook.test.ts) |

1. Write it in the right package's `cookbook/`, wrapped in `// #region <id>` … `// #endregion <id>`. Keep fixtures
   outside the region — the region is what a reader copies.
2. Add a test in that package that actually runs it.
3. Quote it here under `<!-- recipe: <id> -->` in a fenced `ts` or `tsx` block.
4. If the package is new, add its source path to `RECIPE_SOURCES` in `vellum-client-web/test/cookbook.test.ts`.

The **drift guard is repo-wide** and lives in `vellum-client-web`: it reads every source above and this document, and
checks them in both directions, so an un-quoted recipe and an orphaned block both fail. Each package still *runs* its
own recipes in its own suite — the two halves answer different questions, and only executing the code can tell you it
still works.

## See also

- [`@emf-vellum/testkit`](../vellum-testkit-web/README.md) — the testing kit: an offline workspace with no worker,
  no engine bundle and no server, plus the conformance contract.
- [`create-vellum-app`](../vellum-create-app/README.md) — the starter template: a working React / Svelte / Vue app
  with the engine worker already wired.
- [Vellum Web SDK — reference](vellum-web-sdk-reference.md) — every surface, by API.
- [The Vellum cookbook](design/vellum-sdk-cookbook.md) — the same discipline for the Java/desktop SDK.
- [The offline client design note](design/vellum-offline-client.md) — how the engine, stores and seams fit together.
- [SPA offline torture harness](design/spa-offline-torture-test-harness.md) — what proves the engine correct.
