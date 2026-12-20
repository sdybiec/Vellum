/// <reference types="vitest" />
import { defineConfig } from "vite";
import { vellumEngine } from "./vite-plugin-vellum-engine.mjs";

export default defineConfig({
  // The engine wiring is the other examples': `vellumEngine` serves the Maven-built merge-core bundles (copied into
  // dist/engine/ on build), and `worker.format: "iife"` keeps the engine worker classic so it can importScripts them.
  plugins: [vellumEngine()],
  worker: { format: "iife" },
  // ONE copy of each. @emf-vellum/sapwood is linked by file: and resolves @emf-vellum/client and Sapwood from its own
  // node_modules; without dedupe the bundle holds two copies of Sapwood's core, and an object made by one is not an
  // EObject to the other (ADR 0022 §11j, where the spike's tests failed exactly so).
  resolve: { dedupe: ["@emf-vellum/client", "@emf-sapwood/core", "@emf-sapwood/xmi"] },
  test: {
    environment: "jsdom",
    include: ["test/**/*.test.ts"],
  },
});
