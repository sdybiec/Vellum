# Vellum · Rubric SPA — Svelte

The Svelte port of the [reference example SPA](../vellum-example-spa/README.md), on `@emf-vellum/client` + `@emf-vellum/svelte`
(ADR 0015 phase 4). Same app, same features, same engine wiring — a browser workspace over a live Vellum server that
connects, browses the server and local catalogs, opens a Rubric project to see its schema / structure / history /
collaborators with auto-update, and **edits it offline** through the J2CL merge engine in a Web Worker.

It exists so the three adapters are demonstrated, not just documented: `@emf-vellum/react`, `@emf-vellum/svelte` and
`@emf-vellum/vue` are symmetric in code and in tests, and now in runnable examples too.

```bash
# 1. Build the client and the adapter (these packages are consumed from dist/, which is git-ignored):
(cd ../vellum-client-web && npx tsc -p tsconfig.json)
(cd ../vellum-svelte-web  && npx tsc -p tsconfig.json)

# 2. Build the transpiled merge engine (a Maven prerequisite for offline editing; git-ignored under target/):
mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore package -DskipTests

# 3. Run the SPA (from this directory):
npm install
npm run dev            # http://localhost:5173 — connect to a running vellum-server
npm run build          # production build into dist/ (copies the engine bundles into dist/engine/)
npm test               # component tests (jsdom)
```

## What it shows

- **Online + realtime** (@emf-vellum/svelte stores): the server catalog, auto-update on a remote commit, "also here" presence,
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

| | React | Svelte |
|---|---|---|
| Provide the client | `<VellumProvider client>` anywhere in the tree | `setVellumClient(client)` — **context, settable only during a component's init** |
| Bind a workspace | `useWorkspace(facade)` → plain values | `workspaceStore(facade)` → `$ws.hasPending` |
| Engine lifecycle | `useEngineWorkspace` — an effect with a cleanup | `engineWorkspace` — a `readable` store whose *start* function returns the teardown |
| Child → parent | callback props (`onSelect`) | `createEventDispatcher` + `on:select` |

The context rule is the one structural consequence: because `setVellumClient` can only run while a component
initialises, the client cannot be provided from a branch that renders *after* login. So `App.svelte` owns only the
session and renders `Connected.svelte`, which provides the client during its own init and owns everything else.
`{#key client}` then gives a new session a fresh subtree with fresh context.

The store shape also does the worker lifecycle for free: `engineWorkspace` is a `readable` whose start function opens
the worker and whose return value terminates it, so the worker dies exactly when the last subscriber goes away —
which is what `$: engine = engineWorkspace(...)` in `ProjectEditor.svelte` triggers when the project changes.
