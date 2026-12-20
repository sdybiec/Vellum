# Vellum · Rubric SPA (reference example)

The reference single-page app for `@emf-vellum/client` + `@emf-vellum/react` (ADR 0015 phase 4): a browser workspace over a
live Vellum server that exercises the whole surface end to end — connect, browse the server and local catalogs, open a
Rubric project to see its schema/structure/history/collaborators with auto-update, and **edit it offline** through the
J2CL merge engine in a Web Worker.

```bash
# 1. Build the transpiled merge engine (a Maven prerequisite for offline editing; git-ignored under target/):
mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore package -DskipTests

# 2. Run the SPA (from this directory):
npm install
npm run dev            # http://localhost:5173 — connect to a running vellum-server
npm run build          # production build into dist/ (copies the engine bundles into dist/engine/)
npm test               # component tests (jsdom)
```

## What it shows

- **Online + realtime** (`@emf-vellum/react`): `useProjects` (server catalog), `useVersionEvents` (auto-update on a remote
  commit), `usePresence` ("also here"), and the local "opened" catalog via `WorkspaceRegistry`. A service-worker read
  cache keeps the catalog/history/metadata views alive across a network blip.
- **Offline editing** (`useWorkspace` over a `WorkspaceFacade`): the `ProjectEditor` opens the offline engine in a Web
  Worker (`useEngineWorkspace`), checks the project out into the local workspace (OPFS pending log + IndexedDB
  snapshot), and drives a real edit → commit round-trip. It edits a string attribute picked from the live working state
  (so the operation's `oldValue` is faithful), records it into the durable pending log, and pushes with the
  commit-first **`commitWithRebase`** loop — exactly-once-safe on a lost-ack retry (spec §7.1 / §14.3). It auto-refreshes
  when a remote commit arrives.
- **Dev-mode diagnostics** (`DiagnosticsRecorder`): a Sync Trace panel — every HTTP call and every worker verb the
  session made, with the `X-Correlation-Id` that joins a row to the server's log, plus an errors-only filter and
  NDJSON export. Opt-in: it appears under `?dev` or on a `vite dev` server, so a production bundle never records.

## The engine bundle bridge

The offline engine is three transpiled `goog` bundles produced by Maven (`vellum-engine-mergecore`), not part of the
Vite build. The `vellum-engine` Vite plugin (`vellumEngine()` from `@emf-vellum/engine/vite`) locates them under
`vellum-engine-mergecore/target/…`, orders them (bootstrap → jre → app), and serves them at stable `/engine/*.bundle.js`
URLs — in memory during `vite dev`, copied into `dist/engine/` on `vite build`. The app hands those URLs to the classic
engine Web Worker (`worker.format: "iife"` in `vite.config.ts`), which `importScripts` them at startup.

If the Maven output is absent the plugin logs a hint and the SPA still runs — read-only, with the editor reporting the
engine as unavailable — rather than failing the build. Build the bundle (step 1 above) to enable editing.
