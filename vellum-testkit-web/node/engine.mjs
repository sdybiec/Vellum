// The real merge engine for an app's tests: loads the transpiled J2CL bundle — the same `Merger`, `WireCodec` and
// `SchemaModelValidator` the desktop, the command line and the server run — into this Node process, so a testkit
// workspace merges exactly as the browser will. Node-only, and a plain module rather than part of the TypeScript
// build, so the testkit's browser-safe sources never see a Node type.
//
//   import { loadEngineBundle } from "@emf-vellum/testkit/engine";
//   const engine = loadEngineBundle();
//   const ws = await openTestWorkspace({ engine, initial });
//
// The bundles are the ones `@emf-vellum/engine` carries — the package whose Vite plugin already serves them to the
// app — unless a directory is passed or `VELLUM_ENGINE_BUNDLE_DIR` names one. Nothing is fetched or built here: a missing or incomplete
// directory is refused with the command that produces it, because a test that quietly fell back to the stand-in
// engine would pass for the wrong reason.
import vm from "node:vm";
import { existsSync, readFileSync, readdirSync } from "node:fs";
import { join } from "node:path";

const BUILD = "mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore clean package";

/** `@emf-vellum/engine`'s bundle lookup, when the app has that package installed (an optional peer). */
const enginePackage = await import("@emf-vellum/engine/bundles").catch(() => null);
const ROLES = ["the goog bootstrap", "the JRE emulation", "the app closure"];

/** goog bootstrap first, then the JRE emulation, then the app closure: the order they must be evaluated in. */
function rank(file) {
  if (file.includes("bootstrap")) return 0;
  if (file.includes("-jre-")) return 1;
  return 2;
}

/**
 * The three bundle files of a build directory, in evaluation order; refuses anything but exactly one per role. The
 * j2cl plugin names its output by content hash and leaves the previous build's file behind, so a rebuild without
 * `clean` leaves two app closures, and evaluating both fails inside Closure with an error that names neither.
 */
export function selectEngineBundles(files, dir = "the bundle directory") {
  const byRole = [[], [], []];
  for (const f of files.filter((name) => name.endsWith(".bundle.js"))) byRole[rank(f)].push(f);
  byRole.forEach((found, role) => {
    if (found.length === 1) return;
    throw new Error(
      found.length === 0
        ? `no bundle for ${ROLES[role]} in ${dir} — the engine build is incomplete. Rebuild:  ${BUILD}`
        : `${found.length} bundles for ${ROLES[role]} in ${dir}, expected 1:\n  ${found.sort().join("\n  ")}\n` +
            `A rebuild without \`clean\` leaves the previous build's file beside the new one. Rebuild:  ${BUILD}`,
    );
  });
  return byRole.map(([only]) => only);
}

/** The engine entry points the testkit relies on; a bundle without one of them is older than this testkit. */
const REQUIRED = ["mergeJson", "openSession", "applyOps", "validateJson", "judgeCommitJson", "digestJson"];

/**
 * Loads the transpiled engine from `dir` and returns its `MergeCoreBundle`: what `openTestWorkspace({ engine })` and
 * `new MemoryVellumServer({ engine })` take. Each call evaluates the bundle in a fresh context, so two engines never
 * share state; one engine can serve any number of workspaces and servers.
 */
export function loadEngineBundle(dir = process.env.VELLUM_ENGINE_BUNDLE_DIR || enginePackage?.bundleDir()) {
  if (!dir) {
    throw new Error(
      "loadEngineBundle needs the built engine: install @emf-vellum/engine beside the testkit, pass the directory " +
        "of the bundles, or set VELLUM_ENGINE_BUNDLE_DIR.",
    );
  }
  if (!existsSync(dir)) {
    throw new Error(`no engine bundle at ${dir} — build it first:  ${BUILD}`);
  }
  const sandbox = {
    // Closure's uncompiled bootstrap: an identity eval-prefilter, and no debug loader or deps fetch (no DOM here).
    CLOSURE_EVAL_PREFILTER: (s) => s,
    CLOSURE_NO_DEPS: true,
    CLOSURE_UNCOMPILED_DEFINES: { "goog.ENABLE_DEBUG_LOADER": false },
    Math, Date, JSON, Object, Array, String, Number, Boolean,
    Error, TypeError, RangeError, isNaN, isFinite, parseInt, parseFloat,
    Symbol, Map, Set, WeakMap, RegExp, console,
  };
  sandbox.globalThis = sandbox;
  sandbox.self = sandbox;
  sandbox.window = sandbox;
  vm.createContext(sandbox);
  for (const file of selectEngineBundles(readdirSync(dir), dir)) {
    vm.runInContext(readFileSync(join(dir, file), "utf8"), sandbox, { filename: file });
  }
  const bundle = vm.runInContext("goog.module.get('vellum.MergeCoreBundle')", sandbox);
  const missing = REQUIRED.filter((name) => typeof bundle?.[name] !== "function");
  if (missing.length > 0) {
    throw new Error(
      `the engine bundle at ${dir} has no ${missing.join(", ")} — it was built from sources older than this ` +
        `testkit. Rebuild:  ${BUILD}`,
    );
  }
  return bundle;
}
