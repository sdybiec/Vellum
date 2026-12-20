import { existsSync, mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterAll, describe, expect, it } from "vitest";
import { BASE_SHARED, CHECKOUT_ROOT, FRAMEWORKS, ScaffoldError, scaffold, titleFor } from "../src/scaffold.mjs";

/**
 * What a starter template has to be right about is not its UI but its *wiring*, and wiring rots silently: someone
 * fixes the engine plugin in an example app, nobody touches the template, and six months later a generated app fails
 * with a runtime error nobody can place. So the template copies that wiring verbatim and these tests compare the
 * scaffolded output against the checkout byte for byte — the same technique as the cookbook's drift guard, where the
 * document quotes the source and a test fails when they disagree.
 *
 * These tests do not build the generated apps; `npm run verify` does, because a real `vite build` needs an installed
 * `node_modules` and the Maven-built engine bundle. A test that quietly skipped when those were missing would report
 * green for a starter nobody had built.
 */

const temporaries = [];

/** Scaffolds `framework` into a fresh temp directory and returns its path. */
function generate(framework, options = {}) {
  const dir = mkdtempSync(join(tmpdir(), `create-vellum-app-${framework}-`));
  temporaries.push(dir);
  scaffold({ target: join(dir, "app"), framework, appName: "app", force: true, ...options });
  return join(dir, "app");
}

afterAll(() => {
  for (const dir of temporaries) rmSync(dir, { recursive: true, force: true });
});

describe.each(Object.keys(FRAMEWORKS))("the %s template", (framework) => {
  const spec = FRAMEWORKS[framework];
  const app = generate(framework);

  it("carries the engine wiring verbatim from the example app", () => {
    const shared = { ...BASE_SHARED };
    for (const [templatePath, examplePath] of Object.entries(spec.shared)) {
      shared[templatePath] = `${spec.exampleDir}/${examplePath}`;
    }
    // Three from `_base` and one per framework since the engine plugin moved into `@emf-vellum/engine`.
    expect(Object.keys(shared).length).toBeGreaterThanOrEqual(4);

    for (const [generated, source] of Object.entries(shared)) {
      const mine = readFileSync(join(app, generated), "utf8");
      const theirs = readFileSync(join(CHECKOUT_ROOT, source), "utf8");
      expect(mine.length, `${generated} is too small to be the real thing`).toBeGreaterThan(200);
      expect(mine, `${generated} has drifted from ${source}`).toBe(theirs);
    }
  });

  it("takes the engine and its Vite plugin from the checkout's @emf-vellum/engine, not from a copy", () => {
    // Until the engine became a package, the plugin and a per-checkout `engine-bundle-dir.mjs` were copied into every
    // app. Neither may come back: the package is the one place the bundle directory is named.
    const pkg = JSON.parse(readFileSync(join(app, "package.json"), "utf8"));
    expect(pkg.dependencies["@emf-vellum/engine"]).toBe(`file:${join(CHECKOUT_ROOT, "vellum-engine-npm").split("\\").join("/")}`);
    expect(readFileSync(join(app, "vite.config.ts"), "utf8")).toContain('from "@emf-vellum/engine/vite"');
    for (const gone of ["engine-bundle-dir.mjs", "vite-plugin-vellum-engine.mjs", "src/engine-bundles.ts"]) {
      expect(existsSync(join(app, gone)), `${gone} is back`).toBe(false);
    }
  });

  it("pins the same dependency versions as the example app", () => {
    const mine = JSON.parse(readFileSync(join(app, "package.json"), "utf8"));
    const theirs = JSON.parse(readFileSync(join(CHECKOUT_ROOT, spec.exampleDir, "package.json"), "utf8"));

    let compared = 0;
    for (const field of ["dependencies", "devDependencies"]) {
      for (const [name, version] of Object.entries(mine[field] ?? {})) {
        const expected = theirs[field]?.[name];
        // `@emf-vellum/*` are `file:` links into this checkout rather than versions, so they are not comparable.
        if (!expected || name.startsWith("@emf-vellum/")) continue;
        compared += 1;
        expect(version, `${name} drifted from ${spec.exampleDir}`).toBe(expected);
      }
    }
    expect(compared, "no versions were actually compared").toBeGreaterThan(5);
  });

  it("links @emf-vellum/client and the framework adapter into this checkout", () => {
    const pkg = JSON.parse(readFileSync(join(app, "package.json"), "utf8"));
    expect(pkg.dependencies["@emf-vellum/client"]).toBe(`file:${join(CHECKOUT_ROOT, "vellum-client-web")}`);
    expect(pkg.dependencies[spec.adapter]).toBe(`file:${join(CHECKOUT_ROOT, spec.adapterDir)}`);
  });

  it("writes an entry module the generated index.html actually points at", () => {
    const html = readFileSync(join(app, "index.html"), "utf8");
    const entry = `src/main.${spec.mainExt}`;
    expect(html).toContain(`src="/${entry}"`);
    expect(existsSync(join(app, entry))).toBe(true);
  });

  it("leaves no placeholder behind, in any file", () => {
    // `scaffold` throws on a leftover placeholder, so reaching here already means none survived; assert it directly
    // too, because that check is the one thing whose failure would be silently invisible in the generated app.
    const { files } = scaffold({ target: join(app, "..", "recheck"), framework, appName: "app", force: true });
    for (const file of files) {
      expect(readFileSync(join(app, "..", "recheck", file), "utf8")).not.toMatch(/__[A-Z_]+__/);
    }
  });
});

describe("the scaffolder's contract", () => {
  it("names the app from the directory, and titles it for the page", () => {
    const dir = mkdtempSync(join(tmpdir(), "create-vellum-app-named-"));
    temporaries.push(dir);
    const app = join(dir, "shared-notes");
    scaffold({ target: app, framework: "react" }); // no appName — it comes from the directory

    expect(JSON.parse(readFileSync(join(app, "package.json"), "utf8")).name).toBe("shared-notes");
    expect(readFileSync(join(app, "index.html"), "utf8")).toContain("<title>Shared Notes</title>");
    expect(titleFor("my-shared-notes")).toBe("My Shared Notes");
  });

  it("rejects a name that is not a legal package (and IndexedDB database) name", () => {
    expect(() => scaffold({ target: "/tmp/x", appName: "My App" })).toThrow(ScaffoldError);
    expect(() => scaffold({ target: "/tmp/x", appName: "-leading" })).toThrow(/app name/);
  });

  it("rejects an unknown framework by name, listing the ones that exist", () => {
    expect(() => scaffold({ target: "/tmp/x", appName: "app", framework: "solid" })).toThrow(/react, svelte, vue/);
  });

  it("refuses to overwrite an existing directory unless forced", () => {
    const app = generate("react");
    expect(() => scaffold({ target: app, framework: "react", appName: "app" })).toThrow(/already exists/);
    expect(() => scaffold({ target: app, framework: "react", appName: "app", force: true })).not.toThrow();
  });

  it("pre-fills the login form with the server it was given", () => {
    const app = generate("react", { serverUrl: "https://vellum.internal:8443" });
    expect(readFileSync(join(app, "src/components/LoginForm.tsx"), "utf8")).toContain("https://vellum.internal:8443");
  });

  it("uses a relative link when the app is generated inside the checkout", () => {
    // Not written to disk under the checkout — `scaffold` is called with a path that does not exist, and only the
    // resulting package.json matters. Keeping the app inside the checkout is the case where a relative `file:` spec
    // survives moving the whole tree, so it is worth pinning that it is chosen.
    const inside = join(CHECKOUT_ROOT, "tmp-scaffold-relative-check");
    try {
      scaffold({ target: inside, framework: "react", appName: "app", force: true });
      const pkg = JSON.parse(readFileSync(join(inside, "package.json"), "utf8"));
      expect(pkg.dependencies["@emf-vellum/client"]).toBe("file:../vellum-client-web");
      expect(pkg.dependencies["@emf-vellum/engine"]).toBe("file:../vellum-engine-npm");
    } finally {
      rmSync(inside, { recursive: true, force: true });
    }
  });
});
