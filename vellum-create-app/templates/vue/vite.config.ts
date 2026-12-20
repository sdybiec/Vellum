/// <reference types="vitest" />
import vue from "@vitejs/plugin-vue";
import { defineConfig } from "vite";
import { vellumEngine } from "@emf-vellum/engine/vite";

export default defineConfig({
  // `vellumEngine` bridges in the Maven-built J2CL merge-core bundle (served in dev, copied on build).
  // `worker.format: "iife"` keeps the engine Web Worker a *classic* worker, so it can `importScripts` those bundles
  // at runtime — a module worker cannot, and it fails at runtime rather than at build time.
  plugins: [vue(), vellumEngine()],
  worker: { format: "iife" },
  test: {
    environment: "jsdom",
    include: ["test/**/*.test.ts"],
  },
});
