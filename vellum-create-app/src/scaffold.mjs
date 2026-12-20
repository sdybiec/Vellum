import { cpSync, existsSync, mkdirSync, readdirSync, readFileSync, renameSync, rmSync, statSync, writeFileSync } from "node:fs";
import { join, relative, resolve, sep } from "node:path";
import { fileURLToPath } from "node:url";

/**
 * The scaffolder behind `create-vellum-app` — the starter template for an offline-first Vellum SPA.
 *
 * It is a plain function rather than a script so the tests can drive it: {@link scaffold} writes a directory and
 * returns what it wrote, and the CLI in `bin/` is only argument parsing and console output around it. The generated
 * app is deliberately small — connect, pick a project, open the offline engine, edit, commit — because the thing
 * that is genuinely hard to get right from scratch is not the UI but the *wiring*: a classic Web Worker that can
 * `importScripts` the transpiled J2CL bundles, a Vite plugin that serves those bundles at stable URLs, and a
 * component that owns the worker's lifecycle. Those four files are copied verbatim from this repository's example
 * apps, and `test/scaffold.test.mjs` fails if they ever drift apart.
 */

const TEMPLATES = fileURLToPath(new URL("../templates/", import.meta.url));

/** The checkout this scaffolder ships inside — the source of the `@emf-vellum/*` packages a generated app links to. */
export const CHECKOUT_ROOT = fileURLToPath(new URL("../../", import.meta.url));

/** The J2CL bundle output directory, relative to the checkout root. Mirrors the examples' `engine-bundle-dir.mjs`. */
export const ENGINE_BUNDLE_DIR = "vellum-engine-mergecore/target/vellum-engine-mergecore-1.1.0/";

/**
 * The three supported frameworks. `adapterDir` and `exampleDir` name this checkout's packages: the first is what a
 * generated app depends on, the second is what its shared wiring is copied from (and drift-checked against).
 */
export const FRAMEWORKS = {
  react: {
    /** The entry module's extension — `index.html` is shared, so it needs to know. */
    mainExt: "tsx",
    adapter: "@emf-vellum/react",
    adapterDir: "vellum-react-web",
    exampleDir: "vellum-example-spa",
    /** How this template typechecks — each framework needs its own checker. */
    typecheck: ["tsc", "--noEmit"],
    /** Files this template shares verbatim with its example app, beyond `_base`'s — paths relative to each. */
    shared: { "src/useEngineWorkspace.ts": "src/useEngineWorkspace.ts" },
  },
  svelte: {
    mainExt: "ts",
    adapter: "@emf-vellum/svelte",
    adapterDir: "vellum-svelte-web",
    exampleDir: "vellum-example-spa-svelte",
    /** How this template typechecks — each framework needs its own checker. */
    typecheck: ["svelte-check", "--tsconfig", "./tsconfig.json"],
    shared: { "src/engineWorkspace.ts": "src/engineWorkspace.ts" },
  },
  vue: {
    mainExt: "ts",
    adapter: "@emf-vellum/vue",
    adapterDir: "vellum-vue-web",
    exampleDir: "vellum-example-spa-vue",
    /** How this template typechecks — each framework needs its own checker. */
    typecheck: ["vue-tsc", "--noEmit"],
    shared: { "src/engineWorkspace.ts": "src/engineWorkspace.ts" },
  },
};

/**
 * Files `_base` carries verbatim from an example app in this checkout, as `template path → checkout path`. These are
 * the wiring a starter cannot afford to get subtly wrong, so they are copies rather than reimplementations, and
 * `test/scaffold.test.mjs` compares the scaffolded output against the checkout byte for byte.
 */
export const BASE_SHARED = {
  "public/sw.js": "vellum-example-spa/public/sw.js",
  "src/engine-bundles.ts": "vellum-example-spa/src/engine-bundles.ts",
  "src/engine.worker.ts": "vellum-example-spa/src/engine.worker.ts",
  "src/targets.ts": "vellum-example-spa-vue/src/targets.ts",
  "vite-plugin-vellum-engine.mjs": "vellum-example-spa/vite-plugin-vellum-engine.mjs",
};

/** npm package names are lowercase, and the app name also becomes an IndexedDB database name — keep it boring. */
const NAME = /^[a-z0-9][a-z0-9-]*$/;

/** Extensions written through the placeholder substitution. Everything else is copied byte for byte. */
const TEXT = new Set([".ts", ".tsx", ".mjs", ".js", ".json", ".html", ".css", ".md", ".svelte", ".vue", ""]);

export class ScaffoldError extends Error {}

/**
 * How a generated app refers back to the checkout: a POSIX relative path when the app sits *inside* the checkout
 * (`../vellum-client-web`, which survives moving the pair together), and an absolute path when it does not — where a
 * relative path would be a long run of `../` that nobody can read or check.
 */
function linkPath(fromDir, toPath, checkoutRoot) {
  const inside = !relative(checkoutRoot, fromDir).startsWith("..");
  // No trailing separator either way: callers that need a directory URL append the slash themselves.
  if (!inside) return toPath.split(sep).join("/").replace(/\/+$/, "");
  const rel = relative(fromDir, toPath).split(sep).join("/");
  return rel.startsWith(".") ? rel : `./${rel}`;
}

/** "my-notes" → "My Notes", for the page title and the app heading. */
export function titleFor(name) {
  return name
    .split("-")
    .filter(Boolean)
    .map((word) => word[0].toUpperCase() + word.slice(1))
    .join(" ");
}

/** Every file under `dir`, as paths relative to it, in sorted order. */
function walk(dir, prefix = "") {
  const out = [];
  for (const entry of readdirSync(dir, { withFileTypes: true }).sort((a, b) => a.name.localeCompare(b.name))) {
    const rel = prefix ? `${prefix}/${entry.name}` : entry.name;
    if (entry.isDirectory()) out.push(...walk(join(dir, entry.name), rel));
    else out.push(rel);
  }
  return out;
}

/**
 * Writes a new Vellum SPA into `target`.
 *
 * The generated `package.json` depends on `@emf-vellum/client` and the framework adapter through `file:` specs pointing
 * back at `checkoutRoot`, because those packages are not published to a registry — a generated app is a real, running
 * app against a real checkout rather than a promise about one. The generated README says so, and says what to change
 * when they are published.
 *
 * @returns {{ target: string, framework: string, files: string[] }} the written paths, relative to `target`.
 */
export function scaffold({
  target,
  framework = "react",
  appName,
  serverUrl = "https://localhost:8443",
  checkoutRoot = CHECKOUT_ROOT,
  force = false,
}) {
  const spec = FRAMEWORKS[framework];
  if (!spec) {
    throw new ScaffoldError(`unknown framework: ${framework} (expected one of ${Object.keys(FRAMEWORKS).join(", ")})`);
  }
  const dir = resolve(target);
  const name = appName ?? dir.split(sep).filter(Boolean).pop();
  if (!NAME.test(name)) {
    throw new ScaffoldError(`app name must match ${NAME} (lowercase, digits, dashes): ${name}`);
  }
  if (existsSync(dir)) {
    if (!force) throw new ScaffoldError(`${dir} already exists — pass --force to overwrite it`);
    rmSync(dir, { recursive: true, force: true });
  }

  const substitutions = {
    __APP_NAME__: name,
    __APP_TITLE__: titleFor(name),
    __SERVER_URL__: serverUrl,
    __VELLUM_CLIENT__: `file:${linkPath(dir, join(checkoutRoot, "vellum-client-web"), checkoutRoot)}`,
    __VELLUM_ADAPTER__: `file:${linkPath(dir, join(checkoutRoot, spec.adapterDir), checkoutRoot)}`,
    __ENGINE_BUNDLE_DIR__: `${linkPath(dir, join(checkoutRoot, ENGINE_BUNDLE_DIR), checkoutRoot)}/`,
    __FRAMEWORK__: framework,
    __MAIN_EXT__: spec.mainExt,
  };

  mkdirSync(dir, { recursive: true });
  for (const source of [join(TEMPLATES, "_base"), join(TEMPLATES, framework)]) {
    cpSync(source, dir, { recursive: true });
  }
  // npm strips a `.gitignore` out of a published package, so the template carries it under a plain name.
  if (existsSync(join(dir, "gitignore"))) renameSync(join(dir, "gitignore"), join(dir, ".gitignore"));

  const files = walk(dir);
  for (const file of files) {
    const path = join(dir, file);
    const ext = file.includes(".") ? file.slice(file.lastIndexOf(".")) : "";
    if (!TEXT.has(ext) || !statSync(path).isFile()) continue;
    const before = readFileSync(path, "utf8");
    let after = before;
    for (const [token, value] of Object.entries(substitutions)) after = after.split(token).join(value);
    if (after !== before) writeFileSync(path, after);
  }

  const leftover = files.filter((f) => /__[A-Z_]+__/.test(safeRead(join(dir, f))));
  if (leftover.length > 0) {
    throw new ScaffoldError(`unsubstituted placeholders left in: ${leftover.join(", ")}`);
  }

  return { target: dir, framework, files };
}

/** Reads a file as text, or "" if it is not decodable text — used only to look for leftover placeholders. */
function safeRead(path) {
  try {
    return readFileSync(path, "utf8");
  } catch {
    return "";
  }
}
