import { fileURLToPath } from "node:url";

/**
 * Where the Maven-built J2CL merge-core bundles live, for the `vellum-engine` Vite plugin.
 *
 * This is the *only* thing that differs between this checkout's example apps and an app scaffolded by
 * `create-vellum-app` — an example sits inside the reactor and points at the sibling module's `target/`, while a
 * generated app points wherever its author's checkout is. Keeping it in its own module lets the plugin itself be
 * byte-identical everywhere, which is what `vellum-create-app`'s drift guard asserts.
 */
export const BUNDLE_DIR = fileURLToPath(
  new URL("../vellum-engine-mergecore/target/vellum-engine-mergecore-1.1.0/", import.meta.url),
);
