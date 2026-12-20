import type { EngineBundle } from "../dist/index.js";

/**
 * Loads the transpiled merge engine from `dir` (default: `VELLUM_ENGINE_BUNDLE_DIR`, else the bundles
 * `@emf-vellum/engine` carries) into this Node process. Throws,
 * naming the build command, when the directory is missing, incomplete, holds two builds, or is older than this
 * testkit. See `engine.mjs`.
 */
export function loadEngineBundle(dir?: string): EngineBundle;

/** The three bundle files of a build directory in evaluation order; refuses anything but exactly one per role. */
export function selectEngineBundles(files: string[], dir?: string): string[];
