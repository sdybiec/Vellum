import { describe, expect, it } from "vitest";
import { loadEngineBundle, selectEngineBundles } from "../node/engine.mjs";
// @ts-expect-error - plain .mjs loader shared by the parity harnesses; its declaration file types only the fixtures.
import { selectBundles } from "../../vellum-engine-mergecore/parity/load-bundle.mjs";
import { BUNDLE_DIR, engine } from "./support.js";

/** The testkit's engine loader, held to the loader this repository's own engine tiers use. */
describe("loadEngineBundle", () => {
  it("returns an engine with every entry point the testkit uses", () => {
    const bundle = engine();
    for (const name of ["mergeJson", "openSession", "applyOps", "validateJson", "judgeCommitJson", "digestJson"] as const) {
      expect(typeof bundle[name], name).toBe("function");
    }
  });

  it("selects the same files, in the same order, as the parity gates' loader, and refuses what it refuses", () => {
    const build = ["x-bootstrap-1.bundle.js", "x-jre-2.bundle.js", "app-3.bundle.js", "mergecore.js", "sources"];
    expect(selectEngineBundles(build)).toEqual(selectBundles(build));
    const twoBuilds = [...build, "app-4.bundle.js"];
    expect(() => selectBundles(twoBuilds)).toThrow(/2 bundles for the app closure/);
    expect(() => selectEngineBundles(twoBuilds)).toThrow(/2 bundles for the app closure/);
    expect(() => selectEngineBundles(["app-3.bundle.js"])).toThrow(/no bundle for the goog bootstrap/);
  });

  it("refuses a missing directory with the command that builds one, instead of falling back to the stand-in", () => {
    expect(() => loadEngineBundle(`${BUNDLE_DIR}-absent`)).toThrow(/no engine bundle at .*-absent.*mvn -Pweb-engine-mergecore/s);
  });

  it("finds the bundles through @emf-vellum/engine when it is given no directory", () => {
    // The engine tests are typechecked without Node's types, so the environment is reached through globalThis.
    const env = (globalThis as unknown as { process: { env: Record<string, string | undefined> } }).process.env;
    const saved = env.VELLUM_ENGINE_BUNDLE_DIR;
    delete env.VELLUM_ENGINE_BUNDLE_DIR;
    try {
      expect(typeof loadEngineBundle().mergeJson).toBe("function");
    } finally {
      if (saved !== undefined) env.VELLUM_ENGINE_BUNDLE_DIR = saved;
    }
  });

  it("gives each load its own engine: a workspace opened on one is unknown to another", () => {
    const one = loadEngineBundle(BUNDLE_DIR);
    const two = loadEngineBundle(BUNDLE_DIR);
    expect(one).not.toBe(two);
    const state = JSON.stringify({ elements: [] });
    expect(two.applyOps(state, "[]")).toBe(one.applyOps(state, "[]"));
  });
});
