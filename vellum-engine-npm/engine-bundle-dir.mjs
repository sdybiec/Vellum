import { fileURLToPath } from "node:url";

/**
 * Where the Maven build writes the transpiled engine in this repository:
 * `mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore clean package -DskipTests`. Used only when this package has
 * no `bundles/` of its own, which is the case inside the repository; a published package carries them (see
 * `prepack.mjs`). The version in the directory name is a release surface: `mvn -Pbump` rewrites it.
 */
export const REPOSITORY_BUNDLE_DIR = fileURLToPath(
  new URL("../vellum-engine-mergecore/target/vellum-engine-mergecore-1.12.0/", import.meta.url),
);
