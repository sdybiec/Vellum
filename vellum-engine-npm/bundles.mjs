import { existsSync, readdirSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { REPOSITORY_BUNDLE_DIR } from "./engine-bundle-dir.mjs";

/** The bundles a published package carries, under fixed names (`prepack.mjs` writes them). */
export const PACKAGED_BUNDLE_DIR = fileURLToPath(new URL("./bundles/", import.meta.url));

const BUILD = "mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore clean package -DskipTests";

/** goog bootstrap first, then the JRE emulation, then the engine: the order they must be evaluated in. */
function rank(file) {
  if (file.includes("bootstrap")) return 0;
  if (file.includes("-jre-")) return 1;
  return 2;
}

/**
 * The directory holding the engine's bundles: the Maven build output when this package sits in the Vellum repository,
 * else its own `bundles/`, which only an installed package has. The repository comes first so a `bundles/` left
 * behind by an interrupted `npm pack` can never stand in for the engine the tree builds now.
 */
export function bundleDir() {
  return existsSync(REPOSITORY_BUNDLE_DIR) ? REPOSITORY_BUNDLE_DIR : PACKAGED_BUNDLE_DIR;
}

/**
 * The three bundle files of `dir`, as absolute paths in load order. Refuses anything but exactly one per role: the
 * J2CL build names its output by content hash and leaves the previous build's file behind, so a rebuild without
 * `clean` leaves two engines, and loading both fails inside Closure with an error that names neither.
 */
export function engineBundles(dir = bundleDir()) {
  if (!existsSync(dir)) {
    throw new Error(`no engine bundles at ${dir}. In the Vellum repository, build them with:  ${BUILD}`);
  }
  const byRole = [[], [], []];
  for (const f of readdirSync(dir).filter((name) => name.endsWith(".bundle.js"))) byRole[rank(f)].push(f);
  const roles = ["the goog bootstrap", "the JRE emulation", "the engine"];
  byRole.forEach((found, role) => {
    if (found.length !== 1) {
      throw new Error(`${found.length} bundles for ${roles[role]} in ${dir}, expected 1${found.length ? `: ${found.join(", ")}` : ""}. Rebuild:  ${BUILD}`);
    }
  });
  return byRole.map(([only]) => join(dir, only));
}
