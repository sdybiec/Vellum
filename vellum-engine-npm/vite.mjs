import { readFileSync } from "node:fs";
import { bundleDir, engineBundles } from "./bundles.mjs";
import { ENGINE_BUNDLE_URLS } from "./index.mjs";

/**
 * A Vite plugin that serves the engine's three bundles at {@link ENGINE_BUNDLE_URLS}: from memory in `vite dev`, and
 * as assets under `dist/engine/` on `vite build`. The app's engine worker must be a classic worker
 * (`worker: { format: "iife" }`) so it can `importScripts` them.
 *
 * When the bundles cannot be found the plugin warns and serves nothing: the app still builds and runs online, and its
 * offline editor reports the engine as unavailable rather than the build failing.
 *
 * @returns {import("vite").Plugin}
 */
export function vellumEngine() {
  function locate(warn) {
    try {
      return engineBundles().map((file, i) => ({ url: ENGINE_BUNDLE_URLS[i], source: readFileSync(file) }));
    } catch (error) {
      warn(`[vellum-engine] ${error.message}\n  the offline editor will be unavailable (looked in ${bundleDir()})`);
      return null;
    }
  }
  return {
    name: "vellum-engine",
    configureServer(server) {
      const bundles = locate((m) => server.config.logger.warn(m));
      if (!bundles) return;
      const byUrl = new Map(bundles.map((b) => [b.url, b.source]));
      server.middlewares.use((req, res, next) => {
        const source = req.url && byUrl.get(req.url.split("?")[0]);
        if (!source) return next();
        res.setHeader("Content-Type", "application/javascript; charset=utf-8");
        res.end(source);
      });
    },
    generateBundle() {
      const bundles = locate((m) => this.warn(m));
      if (!bundles) return;
      for (const b of bundles) this.emitFile({ type: "asset", fileName: b.url.replace(/^\//, ""), source: b.source });
    },
  };
}
