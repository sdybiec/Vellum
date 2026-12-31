/**
 * Is a prebuilt artifact behind the sources it was built from?
 *
 * <p>Four builds in this repository run against something prebuilt rather than compiled from source, and each is
 * a place where a green result can describe code that is not in the tree. This module holds the rules for the
 * three on the JavaScript side — the transpiled engine bundle, the `file:`-linked package dists, and (through
 * {@link newestOf}, from the e2e harness) the server dist. The fourth — the Vellum jars in the Maven local
 * repository, which the Tycho build resolves — is guarded by a `validate`-phase check in `repository-rcp/pom.xml`.
 *
 * <p><b>Why it lives here rather than in the e2e harness.</b> It started next to the browser harnesses, which
 * meant the Node torture tier and the five parity harnesses — every other consumer of the transpiled engine —
 * had no check at all. That is not a hypothetical: the engine-soak tier ran green against a bundle two rebuilds out of date
 * while browser-storage and multi-process refused to start, because engine-soak loads the bundle directly through {@link ./load-bundle.mjs} and
 * never went near the harness. The parity harnesses are the worse case, since a stale bundle there means the
 * Java-vs-JS byte-parity corpus is agreeing with an engine nobody is shipping.
 *
 * <p>So the engine-bundle rule sits beside the loader that every one of them calls, and the loader enforces it.
 * A new harness gets the check by loading the engine, which is the only way to forget it that also stops working.
 */
import { existsSync, readFileSync, readdirSync, statSync } from "node:fs";
import { dirname, join, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
export const REPO_ROOT = resolve(HERE, "..", "..");

/** Set to `1` to downgrade every freshness refusal to a warning — for deliberately running against an old build. */
export const OVERRIDE = "VELLUM_SKIP_FRESHNESS";

export const lenient = () => process.env[OVERRIDE] === "1";

/** The newest mtime (ms) under `dir`, recursively, with the file that carries it. */
export function newestUnder(dir) {
  if (!existsSync(dir)) return { at: 0, path: null };
  let newest = { at: 0, path: null };
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const child = join(dir, entry.name);
    const found = entry.isDirectory() ? newestUnder(child) : { at: statSync(child).mtimeMs, path: child };
    if (found.at > newest.at) newest = found;
  }
  return newest;
}

/** The newest mtime among several files or directories, whichever exist. */
export function newestOf(paths) {
  let newest = { at: 0, path: null };
  for (const p of paths) {
    if (!existsSync(p)) continue;
    const found = statSync(p).isDirectory() ? newestUnder(p) : { at: statSync(p).mtimeMs, path: p };
    if (found.at > newest.at) newest = found;
  }
  return newest;
}

export const BUNDLE_DIR = join(REPO_ROOT, "vellum-engine-mergecore/target/vellum-engine-mergecore-1.12.0");

const BUNDLE_REBUILD = "mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore clean package -DskipTests";

/**
 * The transpiled engine's inputs: the three source roots `vellum-engine-mergecore/pom.xml` names (`core.src`,
 * `client.src`, and its own), plus the pom itself — whose antrun `replace` rules rewrite the copied sources, and
 * so change what the transpiler sees without any source file changing.
 *
 * <h2>Whole source roots, deliberately, and the pom is not an afterthought</h2>
 *
 * These are the entire `src/main/java` trees and not the narrower include/exclude closure the pom declares, so
 * the rule over-refuses on files the transpiler never reads. That is the documented trade: the alternative is a
 * second copy of the pom's rules in JavaScript, which can drift silently, and over-refusing costs one ~18-second
 * rebuild. The pom belongs in the list for a reason that is easy to tidy away — it is not a source file, so a
 * pass cleaning up "sources" would drop it, and the antrun rewrites mean a pom edit alone changes what gets
 * transpiled.
 *
 * <p><b>Hand-written, which is why the test asserts they all exist.</b> {@link newestOf} skips a path that is
 * not there, so a renamed module or a moved source root narrows this list in silence and the guard stops
 * watching whatever left it — the same vacuity the server dist's jar mapping has, reached by a different route.
 */
export function engineBundleSources(root = REPO_ROOT) {
  return [
    join(root, "repository-core/src/main/java"),
    join(root, "repository-client/src/main/java"),
    join(root, "vellum-engine-mergecore/src/main/java"),
    join(root, "vellum-engine-mergecore/pom.xml"),
  ];
}

/**
 * Is the transpiled bundle behind the sources it was built from?
 *
 * <p>Parameterised for the reason the server dist's rule was moved: a rule that can only be run against the real
 * checkout can only be exercised in the states a container happens to be in, and `engineBundleStaleness` was the
 * last of the three surfaces with no test at all.
 *
 * @returns {{what: string, source: string, hint: string} | null} the staleness, or null when the bundle is current
 *          or absent (absent is not this module's problem — callers report a missing bundle themselves)
 */
export function engineBundleStaleness(bundle = BUNDLE_DIR, sources = engineBundleSources()) {
  if (!existsSync(bundle)) return null;
  const source = newestOf(sources);
  if (source.at <= newestUnder(bundle).at) return null;
  return { what: "the transpiled engine bundle", source: source.path, hint: BUNDLE_REBUILD };
}

export const SERVER_DIST = join(REPO_ROOT, "repository-dist/target/vellum-server");

const DIST_REBUILD = "mvn -pl repository-dist -am package -DskipTests";

/**
 * The module a packaged jar was built from — `<module>-<version>.jar` → `<module>`.
 *
 * <p>Spelled with placeholders, and this doc comment may not hold an example. It once named a real module's
 * artifact id joined to a literal version, which made the file a <b>release surface</b>: `ReleaseGate` derives
 * version-bearing artifact paths from the real artifact ids in the poms, and the bump's Ant half rewrites only
 * the engine bundle's own directory across `.mjs`/`.ts`/`.js`. So the literal agreed with the project while the
 * version happened to match and disagreed the moment it moved — green gate, broken release, and a bump round
 * trip is the only thing that shows it.
 *
 * <p>The replacement sentence then quoted the literal it had just removed, and failed the gate identically. A
 * scanner's needle must stay out of the prose about the needle; `InvocationInventoryTest` has the same note for
 * the same reason. See the `moduleOfJar` block in `vellum-client-web/test/freshness.test.ts` for the long form.
 *
 * <p><b>This is the version-coupled half of the server dist's rule, and it is exported to be tested rather than
 * read.</b> A qualifier the pattern does not know (`-RC1`, `.Final`) leaves the version on the name, no
 * directory matches it, and the caller's `existsSync` filter drops that module — so the dist's inputs shrink
 * silently and its guard goes dark over whatever it dropped. That is the failure this repository's own rule
 * calls the only one that is never fine: runs, reports success, verifies nothing. The population floor in
 * `freshness.test.ts` is what makes it loud, and it is a floor rather than a list for the usual reason.
 */
export function moduleOfJar(jar) {
  return jar.replace(/-\d[^-]*(-SNAPSHOT)?\.jar$/, "");
}

/**
 * The module source roots the server dist is built from, derived from the jars it actually contains: a
 * `<module>-<version>.jar` in `lib/` that names a sibling module directory contributes that module's
 * `src/main`. If the dist starts packaging another module this notices without being edited.
 *
 * <p>Three today — `repository-core`, `repository-h2`, `repository-server`. Not `repository-client`, which is
 * why editing it leaves this surface fresh and the engine bundle stale; the two rules watch different trees and
 * that is the distinction `CLAUDE.md` records.
 */
export function serverDistSourceDirs(dist = SERVER_DIST, root = REPO_ROOT) {
  const libDir = join(dist, "lib");
  if (!existsSync(libDir)) return [];
  return readdirSync(libDir)
    .filter((jar) => jar.endsWith(".jar"))
    .map((jar) => join(root, moduleOfJar(jar), "src/main"))
    .filter((src) => existsSync(src));
}

/**
 * Is the packaged server older than the modules it was built from?
 *
 * <h2>Why this lives here now, and not where it was written</h2>
 *
 * It was computed inline in `vellum-client-web/e2e/harness.mjs`, which this module's own opening paragraph
 * already described as the odd one out — "the server dist, through {@link newestOf}, from the e2e harness" —
 * while claiming to hold the rules for all three JavaScript-side surfaces. The move makes that sentence true,
 * and it is not tidying: the harness imports `playwright`, which is declared in `vellum-client-web/e2e`'s own
 * `package.json` and not the parent's, so **nothing in `vellum-client-web`'s vitest tier could import the
 * harness to test this**. One of the three surfaces was therefore untestable by construction, and the ledger
 * entry that declined to test `staleArtifacts` said its three computations were "covered by `freshness.test.ts`
 * at the level below" — true of the dist links, and not of this one or the engine bundle's.
 *
 * <p><b>Absent is null, like the engine bundle's.</b> The inline version called `readdirSync` on `lib/` with no
 * existence check, which is safe in `requirePrereqs` — it skips on a missing `lib/` before it gets here — and
 * not safe in the pre-flight `CLAUDE.md` tells a reader to run by hand on any tree. Reporting nothing for an
 * artifact that is not there is the sibling rule's documented convention, and callers report a missing dist
 * themselves.
 *
 * <p><b>Two versions of one jar is stale too, whatever their dates.</b> The server runs on `lib/*`, whose order Java
 * leaves to the file system, so it may start the old one. Packaging used to add to `lib/` and never clear it; a checkout
 * that had seen seven releases held seven servers and ran whichever came first, with every date in order.
 *
 * @returns {{what: string, source?: string, problem?: string, hint: string} | null}
 */
export function serverDistStaleness(dist = SERVER_DIST, root = REPO_ROOT) {
  const libDir = join(dist, "lib");
  if (!existsSync(libDir)) return null;
  const twice = packagedTwice(libDir);
  if (twice) return { what: "the server dist", problem: twice, hint: DIST_REBUILD };
  const source = newestOf(serverDistSourceDirs(dist, root));
  if (source.at <= newestUnder(libDir).at) return null;
  return { what: "the server dist", source: source.path, hint: DIST_REBUILD };
}

/** What is wrong when `libDir` holds one artifact in two versions, or null. */
function packagedTwice(libDir) {
  const versions = new Map();
  for (const jar of readdirSync(libDir).filter((name) => name.endsWith(".jar")).sort()) {
    const module = moduleOfJar(jar);
    versions.set(module, [...(versions.get(module) ?? []), jar]);
  }
  const twice = [...versions.values()].filter((jars) => jars.length > 1);
  return twice.length === 0 ? null : `holds more than one version of a jar: ${twice.map((jars) => jars.join(", ")).join("; ")}`;
}

/** Renders one staleness for a console, paths relative to the repo root. */
export function describe({ what, source, problem, hint }, label = "STALE") {
  if (problem) return `${label}: ${what} ${problem}\n       rebuild: ${hint}`;
  return `${label}: ${what} is older than its sources\n`
    // `relative` and not a string replace: on Windows the paths are `\`-separated, so a `/`-spelled literal
    // never matches and the refusal prints an absolute path. Cosmetic -- the verdict is unaffected -- but it
    // is the same shape as three of the six defects the Windows build was added to catch, where a `/`-spelled
    // comparison changed an answer rather than a message.
    + `       newer: ${relative(REPO_ROOT, source)}\n`
    + `       rebuild: ${hint}`;
}

/**
 * The JavaScript packages in this checkout, as a graph: what each one publishes and what it links by `file:`.
 *
 * <p>`@emf-vellum/client` compiles to `vellum-client-web/dist`, and five packages depend on it as
 * `file:../vellum-client-web`; three more depend on those. Every one of them consumes its dependency through
 * `dist` — `exports` and `types` both point there — so a dist is a prebuilt artifact in exactly the sense the
 * engine bundle is, and a consumer reading a stale one is testing against code that is not in the tree.
 *
 * <p>Derived rather than listed, like the server dist's inputs: a directory with a `package.json` is a package,
 * and its `file:` specs are its edges. A new adapter or example app is covered by existing, with no list to
 * update — which is the only kind of coverage that survives someone adding a package in a hurry.
 *
 * @returns {Map<string, {dir: string, name: string, links: string[], source: {at: number, path: string|null},
 *          distAt: number|null}>} keyed by directory name, relative to the repo root
 */
export function linkedPackages(root = REPO_ROOT) {
  const packages = new Map();
  for (const entry of readdirSync(root, { withFileTypes: true })) {
    if (!entry.isDirectory()) continue;
    const dir = join(root, entry.name);
    const manifest = join(dir, "package.json");
    if (!existsSync(manifest)) continue;
    const json = JSON.parse(readFileSync(manifest, "utf8"));
    const specs = { ...json.dependencies, ...json.devDependencies, ...json.peerDependencies };
    const links = Object.values(specs)
      .filter((spec) => typeof spec === "string" && spec.startsWith("file:"))
      .map((spec) => relative(root, resolve(dir, spec.slice("file:".length))));
    packages.set(entry.name, {
      dir: entry.name,
      name: json.name ?? entry.name,
      links,
      // `tsconfig.json` is an input because it decides what is emitted; `package.json` is not, so that an
      // `npm install` touching it cannot invent staleness.
      source: newestOf([join(dir, "src"), join(dir, "tsconfig.json")]),
      distAt: existsSync(join(dir, "dist")) ? newestUnder(join(dir, "dist")).at : null,
    });
  }
  return packages;
}

/**
 * Which of `wanted`'s dists — and their `file:` dependencies' dists — are behind the sources they were built
 * from, deepest dependency first so the rebuilds come out in the order they have to be run.
 *
 * <h2>Staleness propagates along the links, and that is the whole point</h2>
 *
 * A package's effective source time is the newest of its own sources and <b>its dependencies' effective source
 * times</b> — not their build times. Editing `vellum-client-web/src` therefore ages the client's dist and every
 * dist downstream of it in one pass, so one refusal lists every rebuild instead of surfacing them one container
 * round at a time. It is also the ordering CI produces by construction: each package is built after everything it
 * links, in one job, which is why CI cannot be stale and a working tree can.
 *
 * <p>This over-refuses on a dependant whose emitted output happens not to embed anything from the dependency that
 * moved. That is deliberate, for the engine bundle's reason: the alternative is deciding which `.d.ts` inlined an
 * inferred type from upstream, which cannot be done from mtimes, and the cost of being wrong the other way is a
 * green check against last month's client. Over-refusing costs one `npm run build`.
 *
 * <p>Pure, so the rule can be proven in milliseconds against a described graph rather than by arranging real
 * directories to be stale — the same reason `selectBundles` is pure.
 *
 * @param packages a graph shaped like {@link linkedPackages}'
 * @param wanted   directory names whose dists are consumed
 */
export function staleLinkedDists(packages, wanted) {
  const sourceStamp = (dir, path) => {
    const pkg = packages.get(dir);
    if (!pkg) return { at: 0, path: null };
    // A `file:` cycle is not a thing this repository has; breaking the back edge rather than recursing forever
    // keeps a malformed graph a wrong answer instead of a stack overflow.
    if (path.has(dir)) return pkg.source;
    const next = new Set(path).add(dir);
    let newest = pkg.source;
    for (const link of pkg.links) {
      const upstream = sourceStamp(link, next);
      if (upstream.at > newest.at) newest = upstream;
    }
    return newest;
  };

  const stale = [];
  const seen = new Set();
  const visit = (dir, path) => {
    const pkg = packages.get(dir);
    if (!pkg || seen.has(dir) || path.has(dir)) return;
    const next = new Set(path).add(dir);
    for (const link of pkg.links) visit(link, next);
    seen.add(dir);
    // Absent is not this module's problem, for the same reason the engine bundle's absence is not: a consumer of
    // a dist that was never built says so itself, loudly, with `Cannot find module`.
    if (pkg.distAt === null) return;
    const source = sourceStamp(dir, new Set());
    if (source.at <= pkg.distAt) return;
    stale.push({
      what: `${pkg.name}'s dist`,
      source: source.path,
      hint: `npm --prefix ${pkg.dir} run build`,
    });
  };
  for (const dir of wanted) visit(dir, new Set());
  return stale;
}

/**
 * The stale dists that the packages in `dependants` <b>read</b> — their `file:` dependencies' dists, transitively,
 * and never their own.
 *
 * <p>Own-dist-excluded is the distinction that decides whether this guard is usable. `vellum-client-web`'s own
 * typecheck and test compile from `src` and never look at `dist`, and the five `run-spa-*` tiers rebuild
 * `vellum-example-spa/dist` themselves with `vite build`. Checking a dependant's own dist would refuse all seven
 * of those on an edit they handle correctly, which is the kind of false refusal that gets a guard switched off.
 * What a package cannot rebuild for itself is what it links, and that is exactly what this returns.
 *
 * @param dependants directory names of packages doing the reading — a tier's working directory, an example app
 */
export function staleDependencyDists(packages, dependants) {
  const wanted = [];
  for (const dependant of dependants) {
    for (const link of packages.get(dependant)?.links ?? []) wanted.push(link);
  }
  return staleLinkedDists(packages, wanted);
}

/** {@link staleDependencyDists} against this checkout. */
export function dependencyDistStaleness(dependants, root = REPO_ROOT) {
  return staleDependencyDists(linkedPackages(root), dependants);
}

/**
 * Refuses to continue when a dist these packages read is behind its sources, after the pattern of
 * {@link requireFreshEngineBundle}. For a caller that reports rather than throws — the tier runner does, so that
 * one stale dist fails the checks that read it and not the run — use {@link dependencyDistStaleness} directly.
 */
export function requireFreshDependencyDists(dependants, root = REPO_ROOT) {
  const stale = dependencyDistStaleness(dependants, root);
  if (stale.length === 0) return;
  if (lenient()) {
    for (const s of stale) console.warn(describe(s, "WARN"));
    return;
  }
  throw new Error(
    `${stale.map((s) => describe(s)).join("\n")}\n\n`
      + "A dist this check reads was built before the sources behind it, so a pass here would describe code that "
      + `is not in your working tree. Set ${OVERRIDE}=1 to run anyway.`,
  );
}

/**
 * Refuses to continue when the engine bundle is behind its sources. Called by the loader, so every consumer of
 * the transpiled engine is covered whether or not its author thought about it.
 */
export function requireFreshEngineBundle() {
  const stale = engineBundleStaleness();
  if (!stale) return;
  if (lenient()) {
    console.warn(describe(stale, "WARN"));
    return;
  }
  throw new Error(
    `${describe(stale)}\n\n`
      + "This harness would run against an engine that is not the one in your working tree and report a result "
      + `that looks real. Set ${OVERRIDE}=1 to run anyway.`,
  );
}
