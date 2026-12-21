// Installs the packed npm packages the way an adopter would, from tarballs into empty projects, and checks they work.
//
//   node tools/npm-rehearsal.mjs
//
// The repository's own checks never see a package as published: every app and test here links the packages by
// `file:`, so a file left out of `files`, a `file:` link left in a published package.json, a type that resolves only
// from source, or an engine that loads only from the Maven output would all pass them. This packs every publishable
// package (tools/npm-pack.mjs) and then, with nothing from the checkout on the resolution path:
//
//   1. every tarball holds a package.json with no `file:` link in what it installs
//   2. all of them install together into an empty project, with their peers from the registry
//   3. every export of every package imports in Node
//   4. TypeScript resolves every typed entry point from the installed packages
//   5. the testkit loads the engine from the installed @emf-vellum/engine and merges with it
//   6. a create-vellum-app React app, its @emf-vellum links pointed at the tarballs, installs, builds with the three
//      engine bundles emitted through the packaged Vite plugin, typechecks and passes its own tests
//
// It needs the registry for third-party packages (React, Vite and the rest), the dists built and fresh, and the engine
// bundle built and fresh; it refuses, naming the rebuild, when either is stale. It publishes nothing.
import { execFileSync } from "node:child_process";
import { existsSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { packAll, publishablePackages, REPO } from "./npm-pack.mjs";
import {
  describe,
  engineBundleStaleness,
  linkedPackages,
  staleLinkedDists,
} from "../vellum-engine-mergecore/parity/freshness.mjs";
import { scaffold } from "../vellum-create-app/src/scaffold.mjs";

/** The repository npm's provenance check expects every package's repository.url to name. */
const PROVENANCE_REPOSITORY = "https://github.com/sdybiec/Vellum";

/** Entry points that only load inside a test runner. */
const INSIDE_VITEST = new Set(["@emf-vellum/testkit/contract"]);

const results = [];
const check = (name, ok, detail = "") => {
  results.push({ name, ok });
  console.log(`${ok ? "PASS" : "FAIL"}  ${name}${ok || !detail ? "" : `\n      ${detail.split("\n").join("\n      ")}`}`);
};
const run = (cmd, args, cwd) =>
  execFileSync(cmd, args, { cwd, encoding: "utf8", stdio: ["ignore", "pipe", "pipe"], maxBuffer: 64 << 20 });
const attempt = (fn) => {
  try {
    return { ok: true, out: fn() };
  } catch (e) {
    return { ok: false, out: `${e.message}\n${e.stdout ?? ""}${e.stderr ?? ""}`.trim().slice(-3000) };
  }
};

// ---- refuse to pack stale output ------------------------------------------------------------------------------
const packages = publishablePackages();
const stale = staleLinkedDists(linkedPackages(), [...packages.values()].map((p) => p.dir));
const bundle = engineBundleStaleness();
if (bundle) stale.push(bundle);
if (stale.length) {
  console.log(stale.map((s) => describe(s)).join("\n"));
  console.log("\nFAILED: packing stale output would rehearse code that is not in the tree");
  process.exit(1);
}

// Third-party versions from the example apps, so the rehearsal installs what the repository already tests against.
const exampleVersions = (dir) => {
  const json = JSON.parse(readFileSync(join(REPO, dir, "package.json"), "utf8"));
  return { ...json.dependencies, ...json.devDependencies };
};
const react = exampleVersions("vellum-example-spa");
const third = {
  react: react.react,
  "react-dom": react["react-dom"],
  svelte: exampleVersions("vellum-example-spa-svelte").svelte,
  vue: exampleVersions("vellum-example-spa-vue").vue,
  vite: react.vite,
  typescript: react.typescript,
  // The testkit's contract runs inside an app's own vitest suite, so vitest is the testkit's (optional) peer.
  vitest: exampleVersions("vellum-testkit-web").vitest,
  "@types/react": react["@types/react"],
  "@emf-sapwood/core": exampleVersions("vellum-example-sapwood")["@emf-sapwood/core"],
};

const work = mkdtempSync(join(tmpdir(), "vellum-npm-rehearsal-"));
try {
  // ---- 1. pack -------------------------------------------------------------------------------------------------
  const packed = packAll(join(work, "tarballs"));
  check(`packed ${packed.length} packages: ${packed.map((p) => p.name).join(", ")}`, packed.length === packages.size);
  for (const p of packed) {
    const manifest = JSON.parse(run("tar", ["-xOzf", p.tarball, "package/package.json"]));
    const links = Object.entries({ ...manifest.dependencies, ...manifest.peerDependencies }).filter(
      ([, spec]) => String(spec).startsWith("file:"),
    );
    check(`${p.name}: the packed package.json installs nothing by file:`, links.length === 0, JSON.stringify(links));
    // npm's provenance check refuses a package whose repository.url does not name the repository that built it, and
    // only at publish time: v1.1.1's first publish failed on exactly that (E422), for the five packages without one.
    const repo = manifest.repository ?? {};
    const url = String(repo.url ?? "").replace(/^git\+/, "").replace(/\.git$/, "");
    check(
      `${p.name}: the packed package.json names this repository and its directory, as npm provenance requires`,
      url === PROVENANCE_REPOSITORY && repo.directory === p.dir,
      `repository is ${JSON.stringify(manifest.repository ?? null)}; expected url ${PROVENANCE_REPOSITORY} and directory ${p.dir}`,
    );
  }

  // ---- 2. install into an empty project -----------------------------------------------------------------------
  const app = join(work, "app");
  run("mkdir", ["-p", app]);
  writeFileSync(join(app, "package.json"), JSON.stringify({ name: "rehearsal", private: true, type: "module" }));
  const installed = attempt(() =>
    run(
      "npm",
      ["install", "--no-audit", "--no-fund", ...packed.map((p) => p.tarball), ...Object.entries(third).map(([n, v]) => `${n}@${v}`)],
      app,
    ),
  );
  check("all of them install together into an empty project, peers from the registry", installed.ok, installed.out);
  if (!installed.ok) throw new Error("stop");
  const fromCheckout = readdirSync(join(app, "node_modules", "@emf-vellum")).filter((n) =>
    readFileSync(join(app, "node_modules", "@emf-vellum", n, "package.json"), "utf8").includes('"file:'),
  );
  check("nothing installed links back into the checkout", fromCheckout.length === 0, fromCheckout.join(", "));

  // ---- 3. every export imports ---------------------------------------------------------------------------------
  for (const p of packed) {
    const manifest = JSON.parse(readFileSync(join(app, "node_modules", p.name, "package.json"), "utf8"));
    for (const sub of Object.keys(manifest.exports ?? { ".": null })) {
      const specifier = sub === "." ? p.name : `${p.name}/${sub.slice(2)}`;
      if (INSIDE_VITEST.has(specifier)) {
        // Built on vitest's describe/it, which only load inside a vitest run, so it is imported from one: the way an
        // app's own suite uses it.
        writeFileSync(
          join(app, "contract.test.mjs"),
          `import { expect, it } from "vitest";\nimport * as m from ${JSON.stringify(specifier)};\n` +
            'it("imports", () => expect(Object.keys(m).length).toBeGreaterThan(0));\n',
        );
        const imported = attempt(() => run(join(app, "node_modules", ".bin", "vitest"), ["run", "contract.test.mjs"], app));
        check(`${specifier} imports inside a vitest run from the installed package`, imported.ok, imported.out);
        continue;
      }
      const imported = attempt(() =>
        run("node", ["--input-type=module", "-e", `const m = await import(${JSON.stringify(specifier)}); if (!Object.keys(m).length) throw new Error("no exports");`], app),
      );
      check(`${specifier} imports in Node from the installed package`, imported.ok, imported.out);
    }
  }

  // ---- 4. types ------------------------------------------------------------------------------------------------
  writeFileSync(
    join(app, "tsconfig.json"),
    JSON.stringify({
      compilerOptions: { target: "ES2022", module: "ESNext", moduleResolution: "bundler", strict: true, noEmit: true, skipLibCheck: true, lib: ["ES2022", "DOM"] },
      include: ["check.ts"],
    }),
  );
  writeFileSync(
    join(app, "check.ts"),
    [
      'import * as client from "@emf-vellum/client";',
      'import * as react from "@emf-vellum/react";',
      'import * as svelte from "@emf-vellum/svelte";',
      'import * as vue from "@emf-vellum/vue";',
      'import * as testkit from "@emf-vellum/testkit";',
      'import * as contract from "@emf-vellum/testkit/contract";',
      'import { loadEngineBundle } from "@emf-vellum/testkit/engine";',
      'import * as sapwood from "@emf-vellum/sapwood";',
      'import { ENGINE_BUNDLE_URLS } from "@emf-vellum/engine";',
      'import { vellumEngine } from "@emf-vellum/engine/vite";',
      'import { engineBundles } from "@emf-vellum/engine/bundles";',
      "const urls: readonly string[] = ENGINE_BUNDLE_URLS;",
      'const plugin: { name: string } = vellumEngine();',
      "export const all = [client, react, svelte, vue, testkit, contract, loadEngineBundle, sapwood, urls, plugin, engineBundles];",
      "",
    ].join("\n"),
  );
  const typed = attempt(() => run(join(app, "node_modules", ".bin", "tsc"), ["-p", "tsconfig.json"], app));
  check("TypeScript resolves every typed entry point from the installed packages", typed.ok, typed.out);

  // ---- 5. the packaged engine works ----------------------------------------------------------------------------
  const engine = attempt(() =>
    run(
      "node",
      [
        "--input-type=module",
        "-e",
        [
          'import { loadEngineBundle } from "@emf-vellum/testkit/engine";',
          'import { bundleDir } from "@emf-vellum/engine/bundles";',
          'if (!bundleDir().includes("node_modules")) throw new Error("engine found outside the installed package: " + bundleDir());',
          "const e = loadEngineBundle();",
          'const state = JSON.stringify({ elements: [{ id: "a", type: "T", attributes: { name: { k: "s", v: "x" } } }] });',
          'const out = JSON.parse(e.applyOps(state, JSON.stringify([{ op: "attribute", element: "a", feature: "name", oldValue: { k: "s", v: "x" }, newValue: { k: "s", v: "y" } }])));',
          'if (JSON.stringify(out).indexOf("\\"y\\"") < 0) throw new Error("the edit did not apply: " + JSON.stringify(out));',
        ].join("\n"),
      ],
      app,
    ),
  );
  check("the testkit loads the engine from the installed @emf-vellum/engine and applies an edit with it", engine.ok, engine.out);

  // ---- 6. a starter app, built from the tarballs --------------------------------------------------------------
  const starter = join(work, "starter");
  scaffold({ target: starter, framework: "react", appName: "rehearsal-app" });
  const starterJson = JSON.parse(readFileSync(join(starter, "package.json"), "utf8"));
  const byName = new Map(packed.map((p) => [p.name, p.tarball]));
  for (const field of ["dependencies", "devDependencies"]) {
    for (const name of Object.keys(starterJson[field] ?? {})) {
      if (byName.has(name)) starterJson[field][name] = `file:${byName.get(name)}`;
    }
  }
  writeFileSync(join(starter, "package.json"), JSON.stringify(starterJson, null, 2));
  for (const [label, args] of [
    ["installs from the tarballs", ["install", "--no-audit", "--no-fund"]],
    ["builds", ["run", "build"]],
    ["typechecks", ["run", "typecheck"]],
    ["passes its own tests", ["test"]],
  ]) {
    const step = attempt(() => run("npm", args, starter));
    check(`create-vellum-app's React app, linked to the tarballs, ${label}`, step.ok, step.out);
    if (!step.ok) break;
  }
  const emitted = existsSync(join(starter, "dist", "engine")) ? readdirSync(join(starter, "dist", "engine")).sort() : [];
  check(
    "its build emitted the three engine bundles through the packaged Vite plugin",
    JSON.stringify(emitted) === JSON.stringify(["app.bundle.js", "bootstrap.bundle.js", "jre.bundle.js"]),
    `dist/engine holds: ${emitted.join(", ") || "(nothing)"}`,
  );
} catch (e) {
  if (e.message !== "stop") check("the rehearsal ran to the end", false, e.stack ?? String(e));
} finally {
  rmSync(work, { recursive: true, force: true });
}

const failed = results.filter((r) => !r.ok).length;
console.log("");
if (failed || results.length === 0) {
  console.log(`FAILED: ${failed} of ${results.length} checks`);
  process.exit(1);
}
console.log(
  `npm rehearsal: ${results.length}/${results.length} checks pass — every publishable package packed, installed into an ` +
    "empty project from its tarball, imported, typechecked and, for the engine, run; and a starter app built from " +
    "the tarballs with the engine bundles emitted ✓",
);
