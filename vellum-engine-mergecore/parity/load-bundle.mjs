/**
 * Shared loader for the J2CL-transpiled merge core (ADR 0015 phase 2). It evaluates the `BUNDLE_JAR` output — the goog
 * bootstrap + JRE-emulation + app bundles, produced by `mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore package`
 * — in a Node `vm` context and returns the raw `vellum.MergeCoreBundle` object (`mergeJson` / `maxSeverity`). Both the
 * direct parity harness (`run-parity.mjs`) and the worker-runtime harness (`run-parity-worker.mjs`) build on this, so
 * the "load the real transpiled engine" logic lives in one place.
 */
import { readFileSync, readdirSync, existsSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import vm from "node:vm";
import { requireFreshEngineBundle } from "./freshness.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const repoRoot = resolve(here, "..", "..");
const bundleDir = resolve(repoRoot, "vellum-engine-mergecore/target/vellum-engine-mergecore-1.10.0");
const fixturesDir = resolve(repoRoot, "vellum-client-web/parity/merge");

/** Orders the bundle files: goog bootstrap first, then the JRE emulation, then the app closure. */
function rank(file) {
  if (file.includes("bootstrap")) return 0;
  if (file.includes("-jre-")) return 1;
  return 2;
}

const ROLES = ["the goog bootstrap", "the JRE emulation", "the app closure"];

/**
 * Orders the three bundles this loader must evaluate, and refuses anything but exactly one per role.
 *
 * <p>The j2cl plugin names its output by content hash and does <b>not</b> remove the previous build's file, so a
 * rebuild without `clean` leaves two app closures side by side. This loader evaluates every `*.bundle.js` in the
 * directory, so the second one re-declares every namespace the first did and Closure throws
 * `Namespace "…" already declared` — an error that names goog's bootstrap and says nothing about the two files
 * that actually caused it. That is a bad failure for the gate the merge-parity and torture runs depend on, so the
 * count is checked here rather than discovered downstream.
 *
 * Exported for its own test: it is pure, so the rule can be proven without the multi-minute transpile.
 */
export function selectBundles(files) {
  const bundles = files.filter((f) => f.endsWith(".bundle.js"));
  const byRole = [[], [], []];
  for (const f of bundles) {
    byRole[rank(f)].push(f);
  }
  byRole.forEach((found, role) => {
    if (found.length === 1) {
      return;
    }
    throw new Error(
      found.length === 0
        ? `no bundle for ${ROLES[role]} in ${bundleDir}\n` +
            "the transpile output is incomplete — rebuild:  " +
            "mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore clean package"
        : `${found.length} bundles for ${ROLES[role]}, expected 1:\n  ${found.sort().join("\n  ")}\n` +
            "The j2cl plugin writes a content-hashed bundle per build and leaves the previous one in place, so a\n" +
            "rebuild without `clean` accumulates them. Every bundle here is evaluated, so a second copy re-declares\n" +
            "every namespace and Closure fails with a confusing \"Namespace already declared\".\n" +
            "Fix:  mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore clean package   (or delete the stale file)",
    );
  });
  return byRole.map(([only]) => only);
}

/**
 * Loads the transpiled bundle and returns the raw `MergeCoreBundle` (with `mergeJson` / `maxSeverity`). Throws a
 * build-hint error if the bundle is not present — run the Maven package first (`target/` is git-ignored) — and
 * refuses a bundle that is present but **older than the sources it was transpiled from**.
 *
 * <p>The freshness refusal is here, rather than in each harness, because every consumer of the transpiled engine
 * comes through this function: the engine-soak tier and the five parity harnesses. When the check lived only beside the
 * browser harnesses, engine-soak ran green against a stale bundle while browser-storage and multi-process correctly refused to start, and the
 * parity harnesses — which decide whether the JS engine agrees with the Java one byte for byte — had no check at
 * all. Enforcing it at the load point means a harness cannot obtain the engine without also being current.
 */
export function loadMergeCoreBundle() {
  if (!existsSync(bundleDir)) {
    throw new Error(
      `transpiled bundle not found at ${bundleDir}\n` +
        "build it first:  mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore package",
    );
  }
  requireFreshEngineBundle();
  const sandbox = {
    // Closure's uncompiled bootstrap: identity eval-prefilter, no debug loader / deps fetch (no DOM in Node).
    CLOSURE_EVAL_PREFILTER: (s) => s,
    CLOSURE_NO_DEPS: true,
    CLOSURE_UNCOMPILED_DEFINES: { "goog.ENABLE_DEBUG_LOADER": false },
    Math, Date, JSON, Object, Array, String, Number, Boolean,
    Error, TypeError, RangeError, isNaN, isFinite, parseInt, parseFloat,
    Symbol, Map, Set, WeakMap, RegExp, console,
  };
  sandbox.globalThis = sandbox;
  sandbox.self = sandbox;
  sandbox.window = sandbox;
  vm.createContext(sandbox);

  for (const file of selectBundles(readdirSync(bundleDir))) {
    vm.runInContext(readFileSync(join(bundleDir, file), "utf8"), sandbox, { filename: file });
  }

  const bundle = vm.runInContext("goog.module.get('vellum.MergeCoreBundle')", sandbox);
  if (!bundle || typeof bundle.mergeJson !== "function" || typeof bundle.maxSeverity !== "function") {
    throw new Error("vellum.MergeCoreBundle not found (or wrong shape) in the transpiled bundle");
  }
  return bundle;
}

/**
 * The operation families the golden corpus must span, and the smallest corpus that counts as one.
 *
 * The floor is a lower bound, so adding fixtures never trips it; shrinking the corpus has to be deliberate
 * enough to edit this line. The **family** clause is the one that matters, and it is not a stand-in for the
 * count: a corpus that quietly lost every `featureMap` fixture while gaining two `attribute` ones would sail
 * past any count. Getting all six families into this corpus took two separate pieces of work — the last of them
 * existed only to close the `featureMap` gap — and nothing was watching that they stayed.
 *
 * <p>The list is now **all eleven families `WireCodec` encodes**, and it got there in two steps that are worth
 * keeping separate. `map` was added the day the corpus first contained one — before that the corpus held no
 * `MapOperation` at all, so the list was six because the corpus was six. The three `move*` families and
 * `composite` followed in the next change, once five fixtures carried them; until then naming them here would
 * have turned a floor into a wish.
 *
 * <p>**That order is the discipline, not an accident of scheduling.** A list like this must never claim more
 * than the corpus holds: a name added in advance of the fixture converts a guard that fails into a guard that
 * cannot pass, and the usual repair is to delete the name. Each entry here was added *after* the fixture that
 * satisfies it, which is why the constant is still called `REQUIRED_` rather than `ALL_` — it states what the
 * corpus must not lose, and it happens to be exhaustive today rather than by assertion.
 */
const MINIMUM_FIXTURES = 19;
const REQUIRED_FAMILIES = [
  "attribute", "composite", "createDelete", "featureMap", "map",
  "moveAttr", "moveFeatureMap", "moveRef", "multiAttr", "multiRef", "singleRef",
];

/**
 * The thirteen value kinds `WireCodec` tags, all of which this corpus must keep carrying.
 *
 * <p>This list exists because the family list could not stand in for it, and the gap was measured rather than
 * imagined. **Ten of the thirteen kinds live in exactly one fixture each** — `d` and `l` in
 * `attribute-double-formatting`, `t` in `attribute-instant-precision`, `bd`/`bi` in
 * `attribute-arbitrary-precision`, `f` in `attribute-float-narrowing`, `b`/`sh`/`by` in
 * `attribute-scalar-kinds`, `c` in `attribute-text-escaping` — so deleting one ordinary-looking `attribute`
 * fixture silently removes a kind. Deleting `attribute-double-formatting` was tried: the gate reported
 * **31/31 ✓ and exited 0** with `d` and `l` gone from the corpus entirely.
 *
 * <p>What that costs is the whole of the browser-digest §3 sweep. Eleven kinds crossed the transpile boundary for
 * the first time in that work and **three were broken** — `d` and `l` wrote text the two runtimes disagreed on,
 * and `t` could not be decoded in the browser at all. Every one of those defects is now caught only because a
 * fixture still carries the kind. **A guard that depends on a workload needs the workload asserted, or the guard
 * quietly reverts to the state it was fixed from** — and here the reversion costs a formatter divergence that is
 * invisible from either runtime alone.
 *
 * <p>Kinds, not fixtures, on purpose: a fixture may be renamed or rewritten, and the corpus is free to move `d`
 * somewhere else. What it may not do is stop carrying it.
 */
const REQUIRED_KINDS = ["s", "b", "i", "l", "d", "f", "sh", "by", "c", "bi", "bd", "t", "ref"];

/** Every tagged value kind appearing anywhere in a fixture — a `{k, v}` pair, wherever it is nested. */
function kindsIn(fixture) {
  const found = new Set();
  (function walk(node) {
    if (Array.isArray(node)) {
      node.forEach(walk);
    } else if (node && typeof node === "object") {
      if (typeof node.k === "string" && "v" in node) found.add(node.k);
      Object.values(node).forEach(walk);
    }
  })(fixture);
  return found;
}

/** Every `op` value appearing anywhere in a fixture's change packages. */
function familiesIn(fixture) {
  const found = new Set();
  (function walk(node) {
    if (Array.isArray(node)) {
      node.forEach(walk);
    } else if (node && typeof node === "object") {
      if (typeof node.op === "string") found.add(node.op);
      Object.values(node).forEach(walk);
    }
  })(fixture);
  return found;
}

/**
 * Loads the committed golden fixtures under `vellum-client-web/parity/merge/`, sorted by name.
 *
 * **Throws if the corpus is too small or has stopped spanning all six operation families.** Every parity gate
 * reports `${fixtures.length}/${fixtures.length}`, so an empty or narrowed corpus does not fail them — it makes
 * them print a tick over nothing, which for a gate whose entire subject *is* the corpus is the worst available
 * outcome. This is the one choke point all four fixture-driven gates share, so the check lives here rather than
 * four times over.
 */
/**
 * The committed fixture files as **raw text**, keyed by fixture name, in the same order `loadFixtures` returns.
 *
 * <p>Every comparison in every runner works on `JSON.parse`d values, which is the right shape for asking *did the
 * two engines reach the same model?* — and is structurally unable to ask *did they write the same bytes?*, because
 * parsing normalises away exactly the thing that could differ. `1.0E21` and `1e+21` parse to the same JavaScript
 * number. So a harness that wants the byte question has to keep the text, and that is what this returns.
 */
export function loadFixtureTexts() {
  const texts = new Map();
  for (const f of readdirSync(fixturesDir).filter((n) => n.endsWith(".json")).sort()) {
    const text = readFileSync(join(fixturesDir, f), "utf8");
    texts.set(JSON.parse(text).name, text);
  }
  return texts;
}

/**
 * The cross-order digest corpus — a separate directory because it is built the opposite way round.
 *
 * <p>The merge fixtures are constructed so both engines produce the same serialisation, which is what makes a
 * byte comparison meaningful and what makes a digest over them meaningless: they agree for the same reason the
 * bytes agree. These pairs disagree on serialisation on purpose, so the digest has to do actual work.
 *
 * <p>The floor is the same idea as `loadFixtures`' and guards a different failure: **a corpus of only positive
 * cases would be passed by a canonicaliser that sorted the whole document**, which is precisely the mistake
 * `ProjectDigest` rule 3 exists to prevent. So both polarities are required here, not just a count.
 */
export function loadDigestFixtures() {
  const dir = resolve(repoRoot, "vellum-client-web/parity/digest");
  if (!existsSync(dir)) {
    throw new Error(`cross-order digest corpus not found at ${dir} — regenerate it:\n`
      + "  mvn test -pl repository-core -Dtest=CrossOrderDigestFixturesTest -Dvellum.parity.write=true");
  }
  const fixtures = readdirSync(dir)
    .filter((f) => f.endsWith(".json"))
    .sort()
    .map((f) => JSON.parse(readFileSync(join(dir, f), "utf8")));

  const positive = fixtures.filter((f) => f.expected.digestsEqual).length;
  const negative = fixtures.length - positive;
  if (positive < 3 || negative < 2) {
    throw new Error(
      `cross-order digest corpus has ${positive} cross-order case(s) and ${negative} order-sensitive control(s), `
        + "expected at least 3 and 2 — a corpus of only positive cases is passed by a canonicaliser that sorts "
        + "everything, and that canonicaliser is wrong",
    );
  }
  // The two FACET controls, pinned by name, and the polarity count above cannot stand in for them.
  //
  // Stage five — the torture-oracle cross-examination — can only catch an oracle that is blind to a whole facet
  // if some pair differs in exactly that facet. `facet-sensitive-element-type` and `facet-sensitive-map-value`
  // are those pairs, and they are what caught the browser oracle comparing id/attributes/references/
  // multiAttributes/featureMaps while omitting element `type` and `maps` — a divergence read as a convergence,
  // in the two tiers whose whole job is to notice one.
  //
  // They are also negatives, so the `negative >= 2` floor is satisfied without them by the two order-sensitive
  // controls. That was measured: deleting both facet pairs leaves the gate at `6/6 pairs` and exit 0 — and with
  // them gone, re-breaking the oracle exactly as it originally was (dropping `type` and `maps` from its facet
  // list) still reports `torture-oracle cross-examination: 6/6 pairs agree with the digest`. **The defect comes
  // back and the gate that exists to catch it says everything agrees.**
  //
  // Named rather than counted because that is the only form that works here: any count is satisfied by controls
  // of the wrong kind, and what stage five needs is not "two negatives" but "a pair that differs in a facet".
  const FACET_CONTROLS = ["facet-sensitive-element-type", "facet-sensitive-map-value"];
  const names = new Set(fixtures.map((f) => f.name));
  const missingControls = FACET_CONTROLS.filter((n) => !names.has(n));
  if (missingControls.length > 0) {
    throw new Error(
      `cross-order digest corpus is missing its facet control(s): ${missingControls.join(", ")}`
        + ` (present: ${[...names].sort().join(", ")}). Without these, the torture-oracle cross-examination`
        + " cannot detect an oracle blind to a whole facet, and it passes — which is how that defect shipped.",
    );
  }
  return fixtures;
}

export function loadFixtures() {
  const fixtures = readdirSync(fixturesDir)
    .filter((f) => f.endsWith(".json"))
    .sort()
    .map((f) => JSON.parse(readFileSync(join(fixturesDir, f), "utf8")));

  if (fixtures.length < MINIMUM_FIXTURES) {
    throw new Error(
      `merge-parity corpus has ${fixtures.length} fixtures, expected at least ${MINIMUM_FIXTURES} `
        + `(looked in ${fixturesDir}) — a parity gate over a shrunken corpus reports a green that means nothing`,
    );
  }
  const present = new Set();
  for (const fixture of fixtures) for (const family of familiesIn(fixture)) present.add(family);
  const missing = REQUIRED_FAMILIES.filter((f) => !present.has(f));
  if (missing.length > 0) {
    throw new Error(
      `merge-parity corpus no longer spans every operation family — missing: ${missing.join(", ")}`
        + ` (present: ${[...present].sort().join(", ")})`,
    );
  }
  const kinds = new Set();
  for (const fixture of fixtures) for (const kind of kindsIn(fixture)) kinds.add(kind);
  const missingKinds = REQUIRED_KINDS.filter((k) => !kinds.has(k));
  if (missingKinds.length > 0) {
    throw new Error(
      `merge-parity corpus no longer carries every value kind — missing: ${missingKinds.join(", ")}`
        + ` (present: ${[...kinds].sort().join(", ")}). See REQUIRED_KINDS: most kinds live in a single fixture,`
        + " so deleting one ordinary-looking attribute fixture removes a kind and every runner still reports N/N.",
    );
  }
  return fixtures;
}
