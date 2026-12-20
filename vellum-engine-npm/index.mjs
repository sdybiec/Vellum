/**
 * The stable URLs an app serves the engine's three bundles at, in the order the worker must load them: the goog
 * bootstrap, the JRE emulation, then the engine itself. Browser-safe: an app imports this into the code that starts its
 * engine worker (`connectMergeCoreWorker({ bundleScripts: [...ENGINE_BUNDLE_URLS], ... })`), and the Vite plugin in
 * `@emf-vellum/engine/vite` serves the bundles at exactly these paths.
 */
export const ENGINE_BUNDLE_URLS = Object.freeze([
  "/engine/bootstrap.bundle.js",
  "/engine/jre.bundle.js",
  "/engine/app.bundle.js",
]);
