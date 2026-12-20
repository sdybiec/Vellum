/// <reference types="vitest" />
import { svelte } from "@sveltejs/vite-plugin-svelte";
import { defineConfig } from "vite";
import { vellumEngine } from "@emf-vellum/engine/vite";

export default defineConfig({
  // `vellumEngine` bridges the Maven-built J2CL merge-core bundle in for the offline editor (served in dev, copied on
  // build). `worker.format: "iife"` keeps the engine Web Worker a *classic* worker, so it can `importScripts` those
  // bundle URLs at runtime. Both are identical to the React example — the engine wiring is framework-neutral.
  plugins: [svelte({ compilerOptions: { hydratable: false } }), vellumEngine()],
  worker: { format: "iife" },
  test: {
    environment: "jsdom",
    include: ["test/**/*.test.ts"],
    // The adapter is published as source; let vitest compile the Svelte components it imports.
    server: { deps: { inline: [/\.svelte$/] } },
  },
});
