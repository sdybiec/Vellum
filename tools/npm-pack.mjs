// Packs the publishable npm packages (every top-level package.json not marked private) into tarballs a registry
// would accept, in dependency order.
//
//   node tools/npm-pack.mjs <out-dir>        # writes one .tgz per package and prints them, dependencies first
//
// What it changes on the way: in this repository the packages link one another by `file:` (so a change to the client
// reaches every adapter without a publish), and a `file:` spec in a published package resolves to nothing. For each
// `@emf-vellum/*` entry in `dependencies`, `peerDependencies` and `devDependencies` the packed package.json states the
// version instead, which is the one version every package carries (they move in lockstep with Maven:
// tools/ReleaseGate.java rule 7). npm never installs a dependency's devDependencies, but a published manifest naming a
// path on the maintainer's disk is wrong all the same, and the rehearsal refuses it.
//
// It rewrites package.json in place for the `npm pack` and restores the exact bytes afterwards, even on failure. It
// builds nothing: the dists must be built and fresh (the caller checks; `npm-rehearsal.mjs` does), and the engine's
// `prepack` copies the Maven-built bundles itself.
import { execFileSync } from "node:child_process";
import { existsSync, mkdirSync, readdirSync, readFileSync, writeFileSync } from "node:fs";
import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

export const REPO = fileURLToPath(new URL("../", import.meta.url));
const SCOPE = "@emf-vellum/";

/** The publishable packages, keyed by name: every top-level directory whose package.json is not private. */
export function publishablePackages(root = REPO) {
  const found = new Map();
  for (const entry of readdirSync(root, { withFileTypes: true })) {
    if (!entry.isDirectory()) continue;
    const manifest = join(root, entry.name, "package.json");
    if (!existsSync(manifest)) continue;
    const json = JSON.parse(readFileSync(manifest, "utf8"));
    if (json.private) continue;
    found.set(json.name, { name: json.name, dir: entry.name, version: json.version, json });
  }
  return found;
}

/** The scoped names a package needs at install time: its dependencies and peer dependencies on this scope. */
function needs(json) {
  return Object.keys({ ...json.dependencies, ...json.peerDependencies }).filter((n) => n.startsWith(SCOPE));
}

/** Dependencies before dependants; refuses a cycle or a dependency on a scoped package that is not publishable. */
export function packOrder(packages) {
  const order = [];
  const state = new Map();
  const visit = (name, from) => {
    const pkg = packages.get(name);
    if (!pkg) throw new Error(`${from} depends on ${name}, which is not a publishable package here`);
    if (state.get(name) === "done") return;
    if (state.get(name) === "visiting") throw new Error(`dependency cycle through ${name}`);
    state.set(name, "visiting");
    for (const dep of needs(pkg.json)) visit(dep, name);
    state.set(name, "done");
    order.push(pkg);
  };
  for (const name of [...packages.keys()].sort()) visit(name, name);
  return order;
}

/** The package.json a registry should see: every scoped `file:` link replaced by `version`. */
export function publishedManifest(json, version) {
  const out = structuredClone(json);
  for (const field of ["dependencies", "peerDependencies", "devDependencies"]) {
    for (const [name, spec] of Object.entries(out[field] ?? {})) {
      if (name.startsWith(SCOPE) && typeof spec === "string" && spec.startsWith("file:")) out[field][name] = version;
    }
  }
  return out;
}

/** Packs every publishable package into `outDir`; returns `{name, dir, version, tarball}` in dependency order. */
export function packAll(outDir, root = REPO) {
  mkdirSync(outDir, { recursive: true });
  const packages = publishablePackages(root);
  const versions = new Set([...packages.values()].map((p) => p.version));
  if (versions.size !== 1) {
    throw new Error(`the publishable packages disagree on their version (${[...versions].join(", ")}); run the release gate`);
  }
  const packed = [];
  for (const pkg of packOrder(packages)) {
    const manifest = join(root, pkg.dir, "package.json");
    const original = readFileSync(manifest);
    try {
      writeFileSync(manifest, JSON.stringify(publishedManifest(pkg.json, pkg.version), null, 2) + "\n");
      const stdout = execFileSync("npm", ["pack", "--json", "--pack-destination", resolve(outDir)], {
        cwd: join(root, pkg.dir),
        encoding: "utf8",
        stdio: ["ignore", "pipe", "inherit"],
      });
      // A lifecycle script (the engine's prepack) can print before npm's report, so read from the report's start.
      const report = JSON.parse(stdout.slice(stdout.search(/^\[/m)));
      packed.push({ name: pkg.name, dir: pkg.dir, version: pkg.version, tarball: join(resolve(outDir), report[0].filename) });
    } finally {
      writeFileSync(manifest, original);
    }
  }
  return packed;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const out = process.argv[2];
  if (!out) {
    console.error("usage: node tools/npm-pack.mjs <out-dir>");
    process.exit(2);
  }
  for (const p of packAll(out)) console.log(`${p.name}@${p.version}  ${p.tarball}`);
}
