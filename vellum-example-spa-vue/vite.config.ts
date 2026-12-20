/// <reference types="vitest" />
import vue from "@vitejs/plugin-vue";
import { defineConfig } from "vite";
import { vellumEngine } from "@emf-vellum/engine/vite";

export default defineConfig({
  // `vellumEngine` bridges the Maven-built J2CL merge-core bundle in for the offline editor (served in dev, copied on
  // build). `worker.format: "iife"` keeps the engine Web Worker a *classic* worker, so it can `importScripts` those
  // bundle URLs at runtime. Both are identical to the React example — the engine wiring is framework-neutral.
  plugins: [vue(), vellumEngine()],
  worker: { format: "iife" },
  test: {
    environment: "jsdom",
    include: ["test/**/*.test.ts"],
  },
});
