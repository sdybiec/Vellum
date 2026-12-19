/**
 * The stable, ordered URLs of the transpiled J2CL engine bundles (bootstrap → jre → app — the `importScripts` load
 * order the worker needs). The `vellum-engine` Vite plugin serves the Maven-built bundles at exactly these paths (in
 * memory during `vite dev`, copied into `dist/engine/` on `vite build`); the app hands them to the engine worker as
 * `bundleScripts`. Kept in this browser-safe module (no Node imports) so both the app and the plugin can share it.
 */
export const ENGINE_BUNDLE_URLS = [
  "/engine/bootstrap.bundle.js",
  "/engine/jre.bundle.js",
  "/engine/app.bundle.js",
] as const;
