# @emf-vellum/engine

Vellum's merge engine for the browser: the Java merge core that the desktop client, the command line and the server
run, transpiled to JavaScript by J2CL. `@emf-vellum/client` runs it in a Web Worker so a browser app merges, validates
and records edits exactly as every other Vellum client does.

The package holds the three transpiled bundles (the Closure bootstrap, the JRE emulation and the engine, about 6 MB
unpacked) and a Vite plugin that serves them.

## Using it

```ts
// vite.config.ts
import { defineConfig } from "vite";
import { vellumEngine } from "@emf-vellum/engine/vite";

export default defineConfig({
  plugins: [vellumEngine()],
  // The engine worker must be a classic worker so it can importScripts the bundles.
  worker: { format: "iife" },
});
```

```ts
// in the app
import { ENGINE_BUNDLE_URLS } from "@emf-vellum/engine";
// hand ENGINE_BUNDLE_URLS to the engine worker as its bundleScripts
```

`vellumEngine()` serves the bundles at `ENGINE_BUNDLE_URLS` (`/engine/bootstrap.bundle.js`, `/engine/jre.bundle.js`,
`/engine/app.bundle.js`) during `vite dev` and writes them to `dist/engine/` on `vite build`. If the bundles cannot be
found it warns and serves nothing: the app still builds and runs, and its offline editor reports the engine as
unavailable.

| Entry point | For |
| --- | --- |
| `@emf-vellum/engine` | `ENGINE_BUNDLE_URLS`. Browser-safe. |
| `@emf-vellum/engine/vite` | `vellumEngine()`, the Vite plugin. Node only. |
| `@emf-vellum/engine/bundles` | `bundleDir()` and `engineBundles()`: where the bundles are, in load order. Node only; `@emf-vellum/testkit` uses it to load the engine into tests. |

## In the Vellum repository

Here the package carries no bundles. It finds the Maven build output instead, named once in `engine-bundle-dir.mjs`:

```sh
mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore clean package -DskipTests
```

`npm pack` copies that output into `bundles/` under fixed names (`prepack.mjs`) and removes it again afterwards. The
repository's own build output is preferred whenever it exists, so a `bundles/` left by an interrupted pack is never
used in place of the engine the tree builds.

`npm test` runs the package's own tests; they need no build.

Licensed under the Eclipse Public License 2.0.
