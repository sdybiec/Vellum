# @emf-vellum/vue

Thin **Vue 3 bindings** for the Vellum browser client (ADR 0015 phase 4) — composables over the framework-neutral
[`@emf-vellum/client`](../vellum-client-web). The client holds all the logic; these are just the Vue glue (a
provide/inject helper + composables that expose `ref`s and use `watch` for stream lifecycle), mirroring the RCP
"headless kit + thin UI" split — and the sibling [`@emf-vellum/react`](../vellum-react-web) and
[`@emf-vellum/svelte`](../vellum-svelte-web) adapters. Together they're the proof the phase-1 client is genuinely
framework-neutral: one core drives React hooks, Svelte stores, and Vue composables unchanged.

## Install

Not yet on a registry: no Vellum JavaScript package is published, and a release ships the Java artifacts
only. Build it from a checkout of this repository and depend on it by path, as the example apps do.
The builds are ordered, because each adapter links the client's built output:

```bash
# in the Vellum checkout
npm --prefix vellum-client-web ci && npm --prefix vellum-client-web run build
npm --prefix vellum-vue-web ci && npm --prefix vellum-vue-web run build
```

Then add them to your app's `package.json`, with `vue` from npm as usual:

```json
"dependencies": {
    "@emf-vellum/client": "file:<checkout>/vellum-client-web",
    "@emf-vellum/vue": "file:<checkout>/vellum-vue-web"
}
```

`vue` is a peer dependency (3.4+); `@emf-vellum/client` is the core. For the full API surface, see the
[Web SDK reference](../docs/vellum-web-sdk-reference.md).

## Usage

```vue
<!-- App.vue -->
<script setup lang="ts">
import { VellumClient } from "@emf-vellum/client";
import { provideVellumClient } from "@emf-vellum/vue";

const client = VellumClient.open("https://vellum.example");
provideVellumClient(client); // descendants read it with useVellumClient()
</script>

<template><Workspace project-id="my-project" /></template>
```

```vue
<!-- Workspace.vue -->
<script setup lang="ts">
import { toRef } from "vue";
import { useVellumClient, useProjects, useVersionEvents, usePresence } from "@emf-vellum/vue";

const props = defineProps<{ projectId: string }>();
const client = useVellumClient();

const { projects, loading, error, reload } = useProjects(client);
const { event, status } = useVersionEvents(client, toRef(props, "projectId")); // reactive projectId
const { peers, announce } = usePresence(client, toRef(props, "projectId"));
</script>

<template>
  <button @click="reload">Refresh</button>
  <ul><li v-for="id in projects" :key="id">{{ id }}</li></ul>

  <p>Latest version: {{ event?.version ?? "—" }} ({{ status }})</p>

  <h3>Also here ({{ peers.length }})</h3>
  <ul><li v-for="p in peers" :key="`${p.user}:${p.node}`">{{ p.user }} @ {{ p.node }}</li></ul>
</template>
```

`projectId` is reactive (a ref, getter, or plain value): `useVersionEvents` / `usePresence` re-open their SSE /
WebSocket when it changes and close it when the owning component unmounts (a `watch` with cleanup, disposed with the
component's effect scope). A null `projectId` subscribes to nothing.

## Composables

| Composable | Returns |
| --- | --- |
| `useVellumClient()` | the `VellumClient` from the nearest `provideVellumClient` |
| `useProjects(client)` | `{ projects, loading, error, reload }` (refs) |
| `useVersionEvents(client, projectId, onEvent?)` | `{ event, status }` — the auto-update trigger |
| `usePresence(client, projectId)` | `{ peers, status, announce }` — the "also here" list |
| `useWorkspace(facade)` | `{ project, pending, hasPending, baseVersion, busy, error, edit, update, commit, commitWithRebase, sync, resolve, mergeFrom, mergeBranch, revert, checkoutVersion, forget, refresh }` (refs + verbs) |

`provideVellumClient(client)` / `useVellumClient()` pass the client through Vue's provide/inject (the equivalent of
React's `<VellumProvider>`); the composables also take the client explicitly, so that is a convenience, not a
requirement.

`useWorkspace` binds the **offline engine** (a `WorkspaceFacade`, running in a Web Worker) to Vue refs — the working
reads plus the SDK edit verbs, each of which runs the facade call and then re-reads the working state so the refs
update. `facade` is reactive (a ref/getter), so the refs reset and reload when it changes (e.g. null → an opened
facade) — hold it in a **`shallowRef`**, not a `ref`: `WorkspaceFacade` keeps its transport and registry
context in private fields, and `ref`'s deep unwrapping walks the class into a structural type without them,
which no longer typechecks as a `WorkspaceFacade`. `shallowRef` is also the right choice on its own terms,
since a worker handle is not something to deep-proxy. It does not open the workspace (the app calls `facade.open()` / `checkout()`); a null facade holds an inert
binding whose verbs reject. For auto-update, call `update` from a `useVersionEvents` handler: it pulls and merges the
remote commit, then refreshes. `refresh` alone only re-reads the engine, which a remote commit has not moved — this
page used to say "`refresh` (or `update`)", and all three example apps followed it and never showed a remote commit in
their editor. Every verb refreshes after it fails as well as after it succeeds, because `sync` and `commitWithRebase`
can merge and then reject. `resolve` (finish an aborted update), `mergeFrom` (merge another branch in and commit), `mergeBranch` (merge it and leave the result pending), `revert`
(discard local edits) and `checkoutVersion` (open at a past version) are wrapped too, since each changes the workspace.
`forget` (delete the local workspace) is the one verb that does not refresh: it resets the display to empty, because
there is nothing left to read, and a read already in flight when it ran is discarded rather than repainting the
deleted workspace.
Prefer `commitWithRebase` over `sync` to push — it commits first, so a lost-ack retry de-duplicates via the idempotency
token before an update could double-apply a non-idempotent edit. With this, the offline-editing binding is at parity
across `@emf-vellum/react`, `@emf-vellum/svelte`, and `@emf-vellum/vue`.

## Develop

```bash
npm install
npm run typecheck   # tsc -p tsconfig.check.json — src *and* test (vitest does not typecheck)
npm test            # vitest — runs each composable in an effectScope against the real client with fake SSE/WebSocket
npm run build       # tsc → dist/
```

The tests need no `.vue` compiler or DOM: each composable runs inside a Vue `effectScope` (so `watch` cleanup fires on
`scope.stop()`) against a real `VellumClient` wired to a scripted `fetch` and fake `EventSource`/`WebSocket` — the same
harness the `@emf-vellum/react` and `@emf-vellum/svelte` tests use.
