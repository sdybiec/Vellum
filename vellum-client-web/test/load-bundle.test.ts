import { describe, expect, it } from "vitest";
// @ts-expect-error - plain .mjs loader, shared by the parity harnesses; no types published for it.
import { selectBundles } from "../../vellum-engine-mergecore/parity/load-bundle.mjs";

/**
 * The transpiled bundle is the gate every parity run and the engine-soak harness depend on, and it is loaded by
 * evaluating *every* `*.bundle.js` in the j2cl output directory.
 *
 * The plugin names its output by content hash and leaves the previous build's file in place, so a rebuild without
 * `clean` puts two app closures in that directory. Loading both re-declares every namespace, and Closure fails with
 * `Namespace "com.humanfactor.emf.repository.GwtIncompatible$impl" already declared` — pointing at goog's bootstrap
 * and saying nothing about the two files that caused it. This happened, and cost a diagnosis.
 *
 * `selectBundles` is pure so the rule can be proven here in milliseconds, rather than only by a multi-minute
 * transpile that has to go wrong first.
 */
const BOOTSTRAP = "org.kie.j2cl.tools-bootstrap-v20260527-1-jszip-3eac2a8b.bundle.js";
const JRE = "org.kie.j2cl.tools-jre-v20260527-1-jszip-1bb1a0ba.bundle.js";
const APP = "com.humanfactor.emf-vellum-engine-mergecore-1.10.0-a3a136dd.bundle.js";
const STALE_APP = "com.humanfactor.emf-vellum-engine-mergecore-1.10.0-7887efb5.bundle.js";

describe("selectBundles", () => {
  it("orders the trio bootstrap → JRE → app, whatever order the directory lists them in", () => {
    expect(selectBundles([APP, JRE, BOOTSTRAP])).toEqual([BOOTSTRAP, JRE, APP]);
  });

  it("ignores non-bundle files sitting in the same directory", () => {
    expect(selectBundles([BOOTSTRAP, "index.html", JRE, "sourcemap.json", APP])).toEqual([BOOTSTRAP, JRE, APP]);
  });

  it("refuses two app closures, naming both files and the rebuild that fixes it", () => {
    expect(() => selectBundles([BOOTSTRAP, JRE, APP, STALE_APP])).toThrow(/2 bundles for the app closure/);
    expect(() => selectBundles([BOOTSTRAP, JRE, APP, STALE_APP])).toThrow(/clean package/);
    // The message must name the actual files — that is the whole difference from the Closure error it replaces.
    expect(() => selectBundles([BOOTSTRAP, JRE, APP, STALE_APP])).toThrow(/7887efb5/);
    expect(() => selectBundles([BOOTSTRAP, JRE, APP, STALE_APP])).toThrow(/a3a136dd/);
  });

  it("refuses a duplicated bootstrap or JRE too — the same accumulation, a different role", () => {
    expect(() => selectBundles([BOOTSTRAP, BOOTSTRAP, JRE, APP])).toThrow(/2 bundles for the goog bootstrap/);
    expect(() => selectBundles([BOOTSTRAP, JRE, JRE, APP])).toThrow(/2 bundles for the JRE emulation/);
  });

  it("reports an incomplete transpile by the role that is missing, not by a later shape error", () => {
    expect(() => selectBundles([BOOTSTRAP, JRE])).toThrow(/no bundle for the app closure/);
    expect(() => selectBundles([BOOTSTRAP, APP])).toThrow(/no bundle for the JRE emulation/);
    expect(() => selectBundles([])).toThrow(/no bundle for the goog bootstrap/);
  });
});
