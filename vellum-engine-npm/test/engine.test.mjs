import { strict as assert } from "node:assert";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { ENGINE_BUNDLE_URLS } from "../index.mjs";
import { engineBundles } from "../bundles.mjs";

function dirWith(names) {
  const dir = mkdtempSync(join(tmpdir(), "vellum-engine-"));
  for (const name of names) writeFileSync(join(dir, name), "// " + name);
  return dir;
}

test("the URLs are the three stable ones, in load order", () => {
  assert.deepEqual([...ENGINE_BUNDLE_URLS], ["/engine/bootstrap.bundle.js", "/engine/jre.bundle.js", "/engine/app.bundle.js"]);
});

test("the Maven build's hashed names are ordered bootstrap, JRE, engine", () => {
  const dir = dirWith([
    "com.humanfactor.emf-vellum-engine-mergecore-1.11.0-077e.bundle.js",
    "org.kie.j2cl.tools-jre-v20260527-1-jszip-1bb1.bundle.js",
    "org.kie.j2cl.tools-bootstrap-v20260527-1-jszip-3eac.bundle.js",
    "mergecore.js",
  ]);
  try {
    assert.deepEqual(engineBundles(dir).map((f) => f.slice(dir.length + 1)), [
      "org.kie.j2cl.tools-bootstrap-v20260527-1-jszip-3eac.bundle.js",
      "org.kie.j2cl.tools-jre-v20260527-1-jszip-1bb1.bundle.js",
      "com.humanfactor.emf-vellum-engine-mergecore-1.11.0-077e.bundle.js",
    ]);
  } finally { rmSync(dir, { recursive: true }); }
});

test("the packaged names prepack writes sort into the same order", () => {
  const dir = dirWith(["engine-app.bundle.js", "engine-jre-emulation.bundle.js", "engine-bootstrap.bundle.js"]);
  try {
    assert.deepEqual(engineBundles(dir).map((f) => f.slice(dir.length + 1)),
      ["engine-bootstrap.bundle.js", "engine-jre-emulation.bundle.js", "engine-app.bundle.js"]);
  } finally { rmSync(dir, { recursive: true }); }
});

test("two engines left by a rebuild without clean are refused, naming both", () => {
  const dir = dirWith(["x-bootstrap-1.bundle.js", "x-jre-1.bundle.js", "a.bundle.js", "b.bundle.js"]);
  try {
    assert.throws(() => engineBundles(dir), /2 bundles for the engine.*a\.bundle\.js, b\.bundle\.js/);
  } finally { rmSync(dir, { recursive: true }); }
});

test("a missing directory is refused with the build command", () => {
  assert.throws(() => engineBundles(join(tmpdir(), "no-such-vellum-engine")), /mvn -Pweb-engine-mergecore/);
});
