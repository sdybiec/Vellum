import type { Plugin } from "vite";
/** Serves the engine's three bundles at ENGINE_BUNDLE_URLS: from memory in dev, as dist/engine/ assets on build. */
export declare function vellumEngine(): Plugin;
