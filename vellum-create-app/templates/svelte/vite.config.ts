/// <reference types="vitest" />
import { svelte } from "@sveltejs/vite-plugin-svelte";
import { defineConfig } from "vite";
import { vellumEngine } from "./vite-plugin-vellum-engine.mjs";

export default defineConfig({
  // `vellumEngine` bridges in the Maven-built J2CL merge-core bundle (served in dev, copied on build).
  // `worker.format: "iife"` keeps the engine Web Worker a *classic* worker, so it can `importScripts` those bundles
  // at runtime — a module worker cannot, and it fails at runtime rather than at build time.
  plugins: [svelte({ compilerOptions: { hydratable: false } }), vellumEngine()],
  worker: { format: "iife" },
  test: {
    environment: "jsdom",
    include: ["test/**/*.test.ts"],
    // `@emf-vellum/svelte` publishes its components as source; let vitest compile them.
    server: { deps: { inline: [/\.svelte$/] } },
  },
});
