/**
 * Copies the Maven-built engine into `bundles/` before `npm pack` or `npm publish`, under fixed names, so the
 * published package carries the engine and needs no checkout. Refuses when the build is missing or holds more than one
 * file per role, which a rebuild without `clean` leaves behind.
 */
import { copyFileSync, mkdirSync, rmSync } from "node:fs";
import { engineBundles, PACKAGED_BUNDLE_DIR } from "./bundles.mjs";
import { REPOSITORY_BUNDLE_DIR } from "./engine-bundle-dir.mjs";

const NAMES = ["engine-bootstrap.bundle.js", "engine-jre-emulation.bundle.js", "engine-app.bundle.js"];
const files = engineBundles(REPOSITORY_BUNDLE_DIR);
rmSync(PACKAGED_BUNDLE_DIR, { recursive: true, force: true });
mkdirSync(PACKAGED_BUNDLE_DIR, { recursive: true });
files.forEach((file, i) => copyFileSync(file, PACKAGED_BUNDLE_DIR + NAMES[i]));
console.log(`@emf-vellum/engine: packed the engine from ${REPOSITORY_BUNDLE_DIR}`);
