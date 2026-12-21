# `create-vellum-app` — the starter template

Scaffolds a working offline-first Vellum SPA in React, Svelte or Vue: sign in, list projects, open one into a local
workspace backed by the browser's own storage, edit it with the network off, push the work back.

```sh
node vellum-create-app/bin/create-vellum-app.mjs my-notes --framework svelte
cd my-notes && npm install && npm run dev
```

Flags: `--framework react|svelte|vue` (default `react`) · `--name <app-name>` (default: the directory name, and also
the IndexedDB database name) · `--server <url>` to pre-fill the login form · `--force` to overwrite · `--help`.

There are no prompts. A `create-*` tool that interrogates the terminal cannot be run from a script, a CI job or a
test — and the prompts would be the part that went unexercised — so every option has a defensible default instead.

## What it generates, and why that shape

The UI is small on purpose. What is hard to get right from scratch is not a login form; it is the **wiring** that
puts Vellum's real merge engine — the Java merge core, transpiled to JavaScript by J2CL — inside a Web Worker in
your app:

| File | What it does | Where it comes from |
| --- | --- | --- |
| `vite.config.ts` | Adds `vellumEngine()` from `@emf-vellum/engine/vite`, which serves the three transpiled bundles at stable URLs in dev and copies them into `dist/engine/` on build. | the template |
| `src/engine.worker.ts` | The classic Web Worker that `importScripts` those bundles and runs the engine. | verbatim |
| `src/targets.ts` | Picks a string attribute out of the working state, so the starter's edit carries a faithful `oldValue`. | verbatim |
| `src/useEngineWorkspace.ts` (React) · `src/engineWorkspace.ts` (Svelte, Vue) | Opens the worker, checks out the project, owns the teardown; reports `busy` for the single-writer lock and `unavailable` for a missing bundle. | verbatim |
| `package.json` | Links `@emf-vellum/engine` (and the client and adapter) to this checkout with `file:` specs. | **the one local detail** |

"Verbatim" is literal: those files are byte-identical to the ones in this repository's example apps, and
`test/scaffold.test.mjs` fails if they diverge. A starter whose wiring silently rots is worse than no starter,
because the failure surfaces months later in someone else's project as a runtime error they cannot place.

Everything else — the shell, the login form, the project picker, the edit panel — is meant to be deleted and
replaced. It is there to show the shape: `VellumProvider` / `setVellumClient` / `provideVellumClient` puts the client
where the adapter's hooks can find it; the engine is *not* in that context because it belongs to one project at a
time; `edit` carries a faithful `oldValue`; and pushing goes through `commitWithRebase`, not `commit`.

## Verifying it

```sh
npm test      # drift guards + the scaffolder's contract (24 tests, no build)
npm run verify  # scaffolds all three, builds them, typechecks them, runs their starter tests (12 checks)
```

The split is deliberate. `npm test` compares text and runs anywhere. `npm run verify` compares *behaviour* — it is
the only thing that proves the generated Vite config, the engine plugin and `worker.format: "iife"` still work
together, because each of those fails at build or run time rather than at type-check time. It needs the example apps'
`node_modules` (the generated apps borrow them, since their dependency sets are identical) and the Maven-built engine
bundle, and it **fails loudly** when either is missing rather than skipping: a check that quietly no-ops reports green
for a starter nobody built.

One check there earns its place by not following from the exit code: `vite build` succeeds even when the engine
bundles are absent — the plugin logs a hint and emits nothing, so the app still builds and runs read-only — so the
runner asserts the three bundles appear in the build output. Pointing the bundle directory at a nonexistent path
makes `vite build` pass and that check fail, which is how it was confirmed to be doing work. (The directory is named
once, in `vellum-engine-npm/engine-bundle-dir.mjs`; until the engine became a package each app carried its own copy.)

## Dependencies of a generated app

`@emf-vellum/client` and the framework adapter resolve through `file:` specs into this checkout. The packages have
been on npm since Vellum 1.1.2, but the generator still links the checkout, so a generated app builds against the same
sources as the checkout's own tests. The path is relative when the generated app sits inside the checkout (so moving
the pair together keeps working) and absolute when it does not. To use the published packages instead, change the two
`file:` specs in the generated `package.json` to version ranges; nothing else changes.

Every other dependency version is pinned to whatever the matching example app uses, and a test asserts they stay
equal — so bumping Vite in `vellum-example-spa` fails here until the template is bumped too.
