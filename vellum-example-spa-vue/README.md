# Vellum · Rubric SPA — Vue

The Vue port of the [reference example SPA](../vellum-example-spa/README.md), on `@emf-vellum/client` + `@emf-vellum/vue`
(ADR 0015 phase 4). Same app, same features, same engine wiring — a browser workspace over a live Vellum server that
connects, browses the server and local catalogs, opens a Rubric project to see its schema / structure / history /
collaborators with auto-update, and **edits it offline** through the J2CL merge engine in a Web Worker.

It exists so the three adapters are demonstrated, not just documented: `@emf-vellum/react`, `@emf-vellum/svelte` and
`@emf-vellum/vue` are symmetric in code and in tests, and now in runnable examples too.

```bash
# 1. Build the client and the adapter (these packages are consumed from dist/, which is git-ignored):
(cd ../vellum-client-web && npx tsc -p tsconfig.json)
(cd ../vellum-vue-web  && npx tsc -p tsconfig.json)

# 2. Build the transpiled merge engine (a Maven prerequisite for offline editing; git-ignored under target/):
mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore package -DskipTests

# 3. Run the SPA (from this directory):
npm install
npm run dev            # http://localhost:5173 — connect to a running vellum-server
npm run build          # production build into dist/ (copies the engine bundles into dist/engine/)
npm test               # component tests (jsdom)
```

## What it shows

- **Online + realtime** (@emf-vellum/vue composables): the server catalog, auto-update on a remote commit, "also here" presence,
  and the local "opened" catalog via `WorkspaceRegistry`. A service-worker read cache keeps the catalog / history /
  metadata views alive across a network blip.
- **Offline editing** (the workspace binding over a `WorkspaceFacade`): the project editor opens the offline engine in
  a Web Worker, checks the project out into the local workspace (OPFS pending log + IndexedDB snapshot), and drives a
  real edit → commit round-trip. It edits a string attribute picked from the live working state (so the operation's
  `oldValue` is faithful), records it into the durable pending log, and pushes with the commit-first
  **`commitWithRebase`** loop — exactly-once-safe on a lost-ack retry (spec §7.1 / §14.3).
- **Local-state management** (`WorkspaceAdmin`, ADR 0016): the storage footprint, and the tiered levers — clear
  caches, forget one, forget all, factory reset — with a two-click confirm on the sweeps that drop every project.
- **Dev-mode diagnostics** (`DiagnosticsRecorder`): a Sync Trace panel — every HTTP call and every worker verb the
  session made, with the `X-Correlation-Id` that joins a row to the server's log, plus an errors-only filter and
  NDJSON export. Opt-in: it appears under `?dev` or on a `vite dev` server, so a production bundle never records.

## What differs from the React example, and why

The apps are deliberately the same shape; every difference below is forced by the framework, not by taste.

| | React | Vue |
|---|---|---|
| Provide the client | `<VellumProvider client>` anywhere in the tree | `provideVellumClient(client)` during setup — **`provide` does not unwrap refs** |
| Bind a workspace | `useWorkspace(facade)` → plain values | `useWorkspace(() => facade)` → refs (`hasPending.value`) |
| Engine lifecycle | `useEngineWorkspace` — an effect with a cleanup | `useEngineWorkspace` — a `watch` plus `onScopeDispose` |
| Child → parent | callback props (`onSelect`) | `defineEmits` + `@select` |

The provide rule is the one structural consequence, and it is a trap worth naming: `provide` stores whatever you hand
it, so providing a `Ref<VellumClient | null>` gives every `useVellumClient()` caller the *ref object* rather than the
client — the components then fail at runtime on `client.projects`. So `App.vue` owns only the session and renders
`Connected.vue`, which provides the real client during its own setup. `:key` on the session id gives a new login a
fresh subtree.

The reactive-source signature is the other difference to notice: `useWorkspace` and `useEngineWorkspace` take a
`MaybeRefOrGetter`, so passing `() => props.facade` re-binds them when the project changes instead of needing a
remount.
