#!/usr/bin/env node
import { execFileSync } from "node:child_process";
import { existsSync, mkdtempSync, readdirSync, rmSync, symlinkSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { REPOSITORY_BUNDLE_DIR } from "../../vellum-engine-npm/engine-bundle-dir.mjs";
import { CHECKOUT_ROOT, FRAMEWORKS, scaffold } from "../src/scaffold.mjs";
import { OVERRIDE, dependencyDistStaleness, describe, lenient }
  from "../../vellum-engine-mergecore/parity/freshness.mjs";

/**
 * Scaffolds every template and *builds* it — the check the vitest suite deliberately does not do.
 *
 * The drift guards in `test/scaffold.test.mjs` compare text; this compares behaviour. It is the only thing that
 * proves the generated Vite config, the engine plugin and the classic-worker setting still work together, because
 * every one of those fails at build or run time rather than at type-check time.
 *
 * Prerequisites, and it fails loudly rather than skipping when they are missing:
 *   1. the example apps have their dependencies installed (`npm install` in each `vellum-example-spa*`), which is
 *      where the generated apps borrow their `node_modules` from — a real `npm install` per app would re-download
 *      the same trees three times for no extra coverage;
 *   2. the J2CL engine bundle is built, so a successful build can be checked for actually emitting it:
 *      `mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore package -DskipTests`.
 */

const checks = [];
function check(name, ok, detail = "") {
  checks.push({ name, ok, detail });
  process.stdout.write(`${ok ? "PASS" : "FAIL"}  ${name}${detail ? `  ${detail}` : ""}\n`);
}

/** What the build actually left in `dist/engine` — the ground truth for "emitted". Empty when absent. */
function engineFiles(app) {
  try {
    return readdirSync(join(app, "dist", "engine"));
  } catch {
    return [];
  }
}

/**
 * Vite's own asset lines, as failure evidence — ANSI stripped, because the escape sequences vite puts *inside*
 * these paths are exactly what made the old version of this check unreadable, and an unreadable diagnostic
 * would have hidden its own cause a second time.
 */
function distLines(out) {
  const plain = out.replace(/\[[0-9;]*m/g, "");
  const lines = plain.split("\n").filter((l) => l.includes("dist/"));
  return lines.length ? `\n${lines.join("\n")}` : "(vite printed NO dist/ lines on stdout)";
}

const bundles = REPOSITORY_BUNDLE_DIR;
if (!existsSync(bundles)) {
  process.stderr.write(
    `the transpiled engine is not built at ${bundles}\n` +
      "  build it with: mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore package -DskipTests\n",
  );
  process.exit(1);
}

/**
 * A generated app depends on `@emf-vellum/client` and its framework adapter through `file:` specs into this checkout,
 * and resolves both through their built `dist/` — so a stale dist here means this verifies a starter template
 * against an adapter nobody is shipping. The example app whose `node_modules` each generated app borrows has the
 * same two links, which is what makes the set checkable without naming it: the table below is `FRAMEWORKS`.
 *
 * Missing is reported by the borrow check in the loop; this is the stale-but-present case, which has no other
 * symptom.
 */
const staleDists = dependencyDistStaleness(Object.values(FRAMEWORKS).map((spec) => spec.exampleDir), CHECKOUT_ROOT);
if (staleDists.length > 0 && !lenient()) {
  process.stderr.write(`${staleDists.map((s) => describe(s)).join("\n")}\n\n`
    + `a template built against these would not reflect your working tree; set ${OVERRIDE}=1 to verify anyway\n`);
  process.exit(1);
}
for (const s of lenient() ? staleDists : []) process.stdout.write(`${describe(s, "WARN")}\n`);

const workspace = mkdtempSync(join(tmpdir(), "create-vellum-app-verify-"));
try {
  for (const [framework, spec] of Object.entries(FRAMEWORKS)) {
    const modules = join(CHECKOUT_ROOT, spec.exampleDir, "node_modules");
    if (!existsSync(modules)) {
      process.stderr.write(`${spec.exampleDir} has no node_modules — run \`npm install\` there first\n`);
      process.exit(1);
    }

    const app = join(workspace, framework);
    scaffold({ target: app, framework, appName: `starter-${framework}` });
    // The generated app's dependency set is the example's, so borrowing its tree is exact rather than approximate.
    symlinkSync(modules, join(app, "node_modules"));

    const run = (label, argv) => {
      try {
        const out = execFileSync("npx", argv, { cwd: app, encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] });
        check(`${framework}: ${label}`, true);
        return out;
      } catch (err) {
        check(`${framework}: ${label}`, false, `\n${err.stdout ?? ""}${err.stderr ?? ""}`);
        return "";
      }
    };

    const built = run("vite build", ["vite", "build"]);
    // A build that silently omitted the engine would still "succeed" — the plugin logs and serves nothing — so the
    // bundles being emitted is the assertion, not the exit code.
    //
    // ON DISK, NOT IN THE LOG. This read `built.includes("dist/engine/bootstrap.bundle.js")` against vite's
    // stdout, and failed on every GitHub run while passing on every local one. The bundles were there the whole
    // time. Vite dims the directory and colours the filename, so with colour enabled its output is
    //
    //     ESC[2m dist/ ESC[22m ESC[32m engine/bootstrap.bundle.js ESC[39m   167.05 kB
    //
    // and the substring `dist/engine/bootstrap.bundle.js` does not occur in it — there are two escape sequences
    // in the middle. Colour is off when piped locally and ON in Actions, so this check could not fail on a
    // developer machine and could not pass in CI, for a reason with nothing to do with what it was checking.
    //
    // Reproduced by running this script with FORCE_COLOR=1, which fails the same three checks here and prints
    // `dist/engine on disk: app.bundle.js, bootstrap.bundle.js, jre.bundle.js` alongside "missing" — the
    // contradiction that names the defect.
    //
    // The filesystem is what "emitted" means. Vite's log was only ever a proxy for it, and a proxy that a
    // dependency's formatting can invalidate. Its lines are kept, ANSI stripped, as failure evidence.
    const wanted = ["bootstrap.bundle.js", "jre.bundle.js", "app.bundle.js"];
    const emitted = engineFiles(app);
    const missing = wanted.filter((f) => !emitted.includes(f));
    check(`${framework}: the build emitted the three engine bundles`, missing.length === 0,
        missing.length === 0 ? "" : `missing from dist/engine: ${missing.join(", ")}`
            + ` | dist/engine on disk: ${emitted.length ? emitted.join(", ") : "(absent or empty)"}`
            + ` | vite's dist/ lines: ${distLines(built)}`);
    run("the starter tests pass", ["vitest", "run"]);
    run("typecheck", spec.typecheck ?? ["tsc", "--noEmit"]);
  }
} finally {
  rmSync(workspace, { recursive: true, force: true });
}

const failed = checks.filter((c) => !c.ok);

/**
 * Anti-vacuity floor: four checks per framework (scaffold, build, starter tests, typecheck) across three
 * frameworks. This reports `${checks.length}/${checks.length}`, so a `FRAMEWORKS` map that lost an entry — or a
 * loop that returned early — would print a shorter green and exit 0. That was survivable while a person ran this
 * and knew what the number should be; it runs unattended now.
 *
 * A floor, not an exact match: adding a framework or a per-template check never trips it.
 */
const MINIMUM = 12;
if (checks.length < MINIMUM) {
  process.stdout.write(`\nFAILED: only ${checks.length} checks ran, expected at least ${MINIMUM}`
    + ` (${Object.keys(FRAMEWORKS).length} frameworks × 4)\n`);
  process.exit(1);
}
process.stdout.write(
  failed.length === 0
    ? `\ncreate-vellum-app: ${checks.length}/${checks.length} checks pass — every template scaffolds, builds with ` +
        `the engine bundles emitted, typechecks, and passes its own starter tests\n`
    : `\ncreate-vellum-app: ${failed.length} of ${checks.length} checks FAILED: ${failed.map((c) => c.name).join(", ")}\n`,
);
process.exit(failed.length === 0 ? 0 : 1);
