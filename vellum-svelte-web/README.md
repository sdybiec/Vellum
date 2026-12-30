# @emf-vellum/svelte

Thin **Svelte bindings** for the Vellum browser client (ADR 0015 phase 4) — Svelte stores over the framework-neutral
[`@emf-vellum/client`](../vellum-client-web). The client holds all the logic; these are just the Svelte glue (a context
helper + [readable stores](https://svelte.dev/docs/svelte-store) whose start/stop lifecycle opens and closes the
underlying streams), mirroring the RCP "headless kit + thin UI" split — and the sibling [`@emf-vellum/react`](../vellum-react-web)
adapter. It's the proof the phase-1 client is genuinely framework-neutral: the same core drives React hooks and Svelte
stores unchanged.

## Install

Not yet on a registry: no Vellum JavaScript package is published, and a release ships the Java artifacts
only. Build it from a checkout of this repository and depend on it by path, as the example apps do.
The builds are ordered, because each adapter links the client's built output:

```bash
# in the Vellum checkout
npm --prefix vellum-client-web ci && npm --prefix vellum-client-web run build
npm --prefix vellum-svelte-web ci && npm --prefix vellum-svelte-web run build
```

Then add them to your app's `package.json`, with `svelte` from npm as usual:

```json
"dependencies": {
    "@emf-vellum/client": "file:<checkout>/vellum-client-web",
    "@emf-vellum/svelte": "file:<checkout>/vellum-svelte-web"
}
```

`svelte` is a peer dependency (4 or 5); `@emf-vellum/client` is the core. For the full API surface, see the
[Web SDK reference](../docs/vellum-web-sdk-reference.md).

## Usage

```svelte
<!-- App.svelte -->
<script lang="ts">
  import { VellumClient } from "@emf-vellum/client";
  import { setVellumClient } from "@emf-vellum/svelte";

  const client = VellumClient.open("https://vellum.example");
  setVellumClient(client); // descendants read it with getVellumClient()
</script>

<Workspace projectId="my-project" />
```

```svelte
<!-- Workspace.svelte -->
<script lang="ts">
  import { getVellumClient, projectsStore, versionEventsStore, presenceStore } from "@emf-vellum/svelte";
  export let projectId: string;

  const client = getVellumClient();
  const projects = projectsStore(client);                    // { projects, loading, error } + reload()
  const events = versionEventsStore(client, projectId);      // { event, status } — the auto-update trigger
  const presence = presenceStore(client, projectId);         // { peers, status } + announce()
</script>

<button on:click={projects.reload}>Refresh</button>
<ul>{#each $projects.projects as id}<li>{id}</li>{/each}</ul>

<p>Latest version: {$events.event?.version ?? "—"} ({$events.status})</p>

<h3>Also here ({$presence.peers.length})</h3>
<ul>{#each $presence.peers as p}<li>{p.user} @ {p.node}</li>{/each}</ul>
```

Each store opens its underlying work **lazily** — `projectsStore` fetches only once something subscribes (`$projects`
or an explicit `.subscribe`), and `versionEventsStore` / `presenceStore` open the SSE / WebSocket on the first
subscriber and close it when the last one leaves (Svelte auto-unsubscribes `$store` refs on component teardown). A null
`projectId` subscribes to nothing.

## Stores

| Store | Value | Extra |
| --- | --- | --- |
| `projectsStore(client)` | `{ projects, loading, error }` | `reload()` |
| `versionEventsStore(client, projectId, onEvent?)` | `{ event, status }` | — (each event also calls `onEvent`) |
| `presenceStore(client, projectId)` | `{ peers, status }` | `announce(node)` |
| `workspaceStore(facade)` | `{ project, pending, hasPending, baseVersion, busy, error }` | `edit`, `update`, `commit`, `commitWithRebase`, `sync`, `resolve`, `mergeFrom`, `mergeBranch`, `revert`, `checkoutVersion`, `forget`, `refresh` |

`setVellumClient(client)` / `getVellumClient()` pass the client through Svelte context (the equivalent of React's
`<VellumProvider>`); the stores also accept the client explicitly, so context is a convenience, not a requirement.

`workspaceStore` binds the **offline engine** (a `WorkspaceFacade`, running in a Web Worker) to a Svelte store — the
working reads plus the SDK edit verbs, each of which runs the facade call and then re-reads the working state so
subscribers update. It reads on first subscribe and stops on the last unsubscribe, like the other stores. It does not
open the workspace (the app calls `facade.open()` / `checkout()`); pass `null` for an inert store before then, in which
case the verbs reject. For auto-update, call `update` from a `versionEventsStore` subscription: it pulls and merges the
remote commit, then refreshes. `refresh` alone only re-reads the engine, which a remote commit has not moved — this
page used to say "`refresh` (or `update`)", and all three example apps followed it and never showed a remote commit in
their editor. Every verb refreshes after it fails as well as after it succeeds, because `sync` and `commitWithRebase`
can merge and then reject. `resolve` (finish an aborted update), `mergeFrom` (merge another branch in and commit), `mergeBranch` (merge it and leave the result pending), `revert`
(discard local edits) and `checkoutVersion` (open at a past version) are wrapped too, since each changes the workspace.
`forget` (delete the local workspace) is the one verb that does not refresh: it resets the display to empty, because
there is nothing left to read, and a read already in flight when it ran is discarded rather than repainting the
deleted workspace.
Prefer `commitWithRebase` over `sync` to push — it commits first, so a lost-ack retry de-duplicates via the idempotency
token before an update could double-apply a non-idempotent edit. This is the Svelte counterpart of `@emf-vellum/react`'s
`useWorkspace`; the `@emf-vellum/vue` composable follows.

## Develop

```bash
npm install
npm run typecheck   # tsc -p tsconfig.check.json — src *and* test (vitest does not typecheck)
npm test            # vitest — subscribes to the stores against the real client with fake SSE/WebSocket + scripted fetch
npm run build       # tsc → dist/
```

The tests need no Svelte compiler or DOM: a Svelte store is just an object with a `subscribe` method, so they drive the
stores directly (`store.subscribe` / `get(store)`) against a real `VellumClient` wired to a scripted `fetch` and fake
`EventSource`/`WebSocket` — the same harness the `@emf-vellum/react` hook tests use.
