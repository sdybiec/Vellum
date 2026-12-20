# Use the browser packages

A browser app talks to a Vellum server through `@emf-vellum/client`, which runs Vellum's own merge engine (the Java
merge core, transpiled to JavaScript) in a Web Worker, so the browser merges, validates and records edits exactly as
the desktop client and the server do.

!!! note "Not on npm yet"

    The packages are prepared for npm under the `@emf-vellum` scope, at the same version as Vellum's Maven artifacts,
    and are published from a release by the `npm` workflow. Until the first release that publishes them, build them
    from a checkout ([Build from source](build.md)); the example apps and `create-vellum-app` link them that way.

## The packages

| Package | What it is |
| --- | --- |
| `@emf-vellum/client` | The client: workspaces, sync, realtime events, the offline store. |
| `@emf-vellum/engine` | The transpiled merge engine (three script bundles) and a Vite plugin that serves them. |
| `@emf-vellum/react`, `@emf-vellum/svelte`, `@emf-vellum/vue` | Bindings that expose a workspace as hooks, stores or composables. |
| `@emf-vellum/sapwood` | A [Sapwood](https://github.com/sdybiec/Sapwood) live model synced through a workspace. |
| `@emf-vellum/testkit` | Test doubles, the real engine for app tests, and a conformance contract. |

All of them carry one version, Vellum's: a 1.2.0 client goes with a 1.2.0 engine and a 1.2.0 server.

## Install

```bash
npm install @emf-vellum/client @emf-vellum/engine @emf-vellum/react   # or svelte, or vue
```

## Serve the engine

The engine is loaded into a classic Web Worker with `importScripts`, so the app serves its three bundles at fixed
URLs. With Vite, add the plugin and keep workers classic:

```ts
// vite.config.ts
import { defineConfig } from "vite";
import { vellumEngine } from "@emf-vellum/engine/vite";

export default defineConfig({
  plugins: [vellumEngine()],
  worker: { format: "iife" },
});
```

The plugin serves the bundles during `vite dev` and writes them to `dist/engine/` on `vite build`. The app hands
their URLs to the engine worker:

```ts
import { ENGINE_BUNDLE_URLS } from "@emf-vellum/engine";
```

The quickest working start is `create-vellum-app`, which generates a React, Svelte or Vue app with this wiring in
place.
