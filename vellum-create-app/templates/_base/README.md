# __APP_TITLE__

An offline-first [Vellum](https://github.com/sdybiec/Vellum) SPA, scaffolded by `create-vellum-app` for
**__FRAMEWORK__**. It signs in to a Vellum server, lists the projects you can read, opens one into a local workspace
backed by the browser's own storage, lets you edit it with the network off, and pushes your work back with the
commit-first `commitWithRebase` loop.

## Run it

```sh
npm install
npm run dev     # http://localhost:5173
npm test        # the starter tests
npm run build   # a production bundle in dist/
```

`npm run dev` prints a warning if the offline engine is missing (see below). Everything except editing still works
without it — connect, browse, read.

## The offline engine

Editing runs Vellum's real merge engine in your browser: the Java merge core, transpiled to JavaScript with J2CL and
run inside a Web Worker. That bundle is a build artifact of the Vellum checkout, not an npm package, so it has to be
built once:

```sh
cd <your vellum checkout>
mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore package -DskipTests
```

`package.json` links `@emf-vellum/engine`, `@emf-vellum/client` and the adapter to the checkout this app was
generated from with `file:` specs, and the engine package finds the bundles in that checkout. If you move either
one, those three lines are what to fix.

The wiring is the engine package's Vite plugin (`vellumEngine()` in `vite.config.ts`, which serves the three
transpiled bundles at stable URLs in dev and copies them into `dist/engine/` on build) and two files copied verbatim
from Vellum's own example apps — a drift test in the Vellum repository fails if they diverge, so they are safe to
leave alone:

| File | What it does |
| --- | --- |
| `src/engine.worker.ts` | The classic Web Worker that `importScripts` those bundles and runs the engine. |

`worker.format: "iife"` in `vite.config.ts` is what keeps the worker *classic* — a module worker cannot
`importScripts`, and the failure is a runtime error rather than a build error, so leave that setting alone too.

## Dependencies

`@emf-vellum/client` and the framework adapter resolve through `file:` paths into the Vellum checkout this app was
generated from — they are not published to a registry. When they are, replace the two `file:` specs in
`package.json` with version ranges and nothing else changes.

## Where to go next

- **`docs/vellum-web-cookbook.md`** in the Vellum checkout — task-shaped recipes (connect, edit offline, resolve a
  conflict, manage local state), each one a compiled, executed snippet rather than prose.
- **`vellum-example-spa*/`** — the full example apps this starter is a reduction of: server catalog, project
  structure, version history, live presence, auto-update, storage administration, and a dev-mode Sync Trace panel.
- **`DiagnosticsRecorder`** in `@emf-vellum/client` — wrap your `fetch` with `recordingFetch` and your worker RPC with
  `recordingRpc` to get a timed trace whose correlation ids join to the server's log.
