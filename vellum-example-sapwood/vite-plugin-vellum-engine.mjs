import { existsSync, readdirSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { BUNDLE_DIR } from "./engine-bundle-dir.mjs";
import { ENGINE_BUNDLE_URLS } from "./src/engine-bundles.js";

/**
 * Bridges the Maven-built J2CL merge-core engine into the SPA (ADR 0015 phase 2/4). The transpiled engine is three
 * `goog` bundle scripts under `vellum-engine-mergecore/target/…` (a bootstrap, the JRE, and the app), produced by
 * `mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore package` and git-ignored. This plugin locates them under the
 * `BUNDLE_DIR` its sibling module names — the one thing that differs between an app in this checkout and one
 * `create-vellum-app` generates, which is why it lives in its own module and this file does not — orders them
 * (bootstrap → jre → app, the `importScripts` load order the worker needs), and exposes them at stable URLs: served
 * from memory in `vite dev`, and copied into `dist/engine/` on `vite build`. The app loads them from the shared
 * `ENGINE_BUNDLE_URLS` (in `src/engine-bundles.ts`, browser-safe so the app can import it without this Node code).
 *
 * If the target directory is absent the plugin logs a hint and serves nothing — the SPA still builds and runs
 * read-only; the offline editor reports the engine as unavailable rather than the build failing.
 */

/** Load-order rank for a transpiled bundle filename: bootstrap first, then the JRE, then the app. */
function rank(f) {
  return f.includes("bootstrap") ? 0 : f.includes("-jre-") ? 1 : 2;
}

/** The three bundle files in load order, or null with a logged hint when the Maven output is absent. */
function locateBundles(logger) {
  if (!existsSync(BUNDLE_DIR)) {
    logger(
      `[vellum-engine] transpiled engine not found at ${BUNDLE_DIR}\n` +
        "  the offline editor will be unavailable — build it with:\n" +
        "  mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore package -DskipTests",
    );
    return null;
  }
  const files = readdirSync(BUNDLE_DIR)
    .filter((f) => f.endsWith(".bundle.js"))
    .sort((a, b) => rank(a) - rank(b));
  if (files.length !== ENGINE_BUNDLE_URLS.length) {
    logger(`[vellum-engine] expected ${ENGINE_BUNDLE_URLS.length} bundle scripts in ${BUNDLE_DIR}, found ${files.length}`);
    return null;
  }
  return files.map((f, i) => ({ url: ENGINE_BUNDLE_URLS[i], source: readFileSync(join(BUNDLE_DIR, f)) }));
}

/** @returns {import('vite').Plugin} */
export function vellumEngine() {
  return {
    name: "vellum-engine",

    // Dev: serve the ordered bundles from memory at their stable URLs.
    configureServer(server) {
      const bundles = locateBundles((m) => server.config.logger.warn(m));
      if (!bundles) return;
      const byUrl = new Map(bundles.map((b) => [b.url, b.source]));
      server.middlewares.use((req, res, next) => {
        const source = req.url && byUrl.get(req.url.split("?")[0]);
        if (!source) return next();
        res.setHeader("Content-Type", "application/javascript; charset=utf-8");
        res.end(source);
      });
    },

    // Build: emit the ordered bundles as static assets under dist/engine/.
    generateBundle() {
      const bundles = locateBundles((m) => this.warn(m));
      if (!bundles) return;
      for (const b of bundles) {
        this.emitFile({ type: "asset", fileName: b.url.replace(/^\//, ""), source: b.source });
      }
    },
  };
}
