/**
 * The checks CI runs, derived from the workflows that run them.
 *
 * ## What this replaces
 *
 * A hand-copied list. Every gate run recorded in the audit ledger covered engine-soak, browser-storage and multi-process and nothing else — never
 * stated as a limit, which is why the four TCK contract tiers could break on 2026-09-11 and stay dark through four
 * green gate runs. The list covered the checks somebody thought of.
 *
 * Deriving it is not a tidiness argument. A second list is wrong in both directions and was: the hand-copied one
 * ran `engine-soak.mjs` with no flags, which CI never runs, and omitted `engine-soak.mjs --selftest-shrink`, which
 * CI does. **A subset maintained by memory drifts toward what was interesting when it was written**, and neither
 * direction announces itself.
 *
 * ## What counts as a check
 *
 * A workflow step that *verifies* something, as opposed to installing, building or publishing. Five kinds exist
 * across the six workflows and all five are resolved:
 *
 *   - `node vellum-client-web/torture/engine-soak.mjs --soak` — a Node runner, direct and repo-relative.
 *   - `npm --prefix vellum-client-web/e2e run test:browser-storage:soak` — a package script. If it resolves to a Node runner it
 *     is run directly; otherwise it is run through npm, in that package, because that is what npm does and the
 *     scripts rely on it.
 *   - `mvn … verify` / `mvn … test` — a Maven check.
 *   - `python3 docs/design/tools/replay-falsifications.py --self-test` — a tool run as a guard.
 *   - `java tools/ReleaseGate.java --self-test` — the same, in single-file Java. The release gate moved off
 *     Python because a JDK is already a prerequisite of this build and Python is not, so a gate that refuses to
 *     run on a maintainer's Windows machine is a gate that gets skipped on the one commit it exists for.
 *
 * Setup falls out rather than being excluded. `npm ci` names no script; `npm run build` names one that is not a
 * verifying verb; `mvn … package` and `mvn … install` name goals that produce artifacts rather than verdicts.
 * **An exclusion list is the second list coming back wearing the clothes of a filter**, so there is none.
 *
 * <p>The one genuine list here is {@link VERIFYING} — five verbs, not N tiers. A tier added as `test:whatever` is
 * picked up with no edit; only a new *kind* of verb needs one, and a workflow whose checks all vanish trips its
 * floor. That is a much flatter surface than a roster of scripts, and it is still a surface: said plainly rather
 * than dressed up as a derivation.
 *
 * <p>`-DskipTests` deliberately does **not** decide. `mvn -DskipTests -Ptycho verify` is the RCP resolve guard —
 * a real check whose whole point is that a resolve break and a test break are different reds — while
 * `mvn -DskipTests -pl repository-dist -am package` is setup. The goal decides, because the goal is what says
 * whether the step produces a verdict or an artifact.
 *
 * ## The floor, and why it is not the same kind of number as a count
 *
 * Each workflow declares a minimum number of checks it must resolve to. A parse that silently stops matching
 * returns an empty list, and an empty list is a run that passes having done nothing — the failure this whole
 * sequence of work keeps finding. The floor is a bound rather than a count, deliberately: adding a check to a
 * workflow must not require editing this file, and losing them all must fail.
 */

import { readFileSync } from "node:fs";
import { basename, dirname, join, resolve } from "node:path";
import { Socket } from "node:net";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const REPO = resolve(here, "..");

/**
 * The workflows that run checks, and the fewest each may resolve to.
 *
 * Whether a check can run here is **not** decided per job. The old `supply-chain` workflow alone mixed the full reactor, a
 * check needing a live PostgreSQL, and self-tests that run anywhere — so a per-workflow flag would skip
 * two runnable checks to avoid one that is not, and a per-check roster would be the hand-maintained list this file
 * exists to delete. The requirement is read off the invocation instead; see {@link REQUIREMENTS}.
 *
 * ## `release` is absent, and that is a decision rather than an oversight
 *
 * `.github/workflows/release.yml` runs `mvn -B -ntp verify`, which is a verifying goal, so the parser below would
 * happily resolve it as a check. It is left out because **it is the same check**: the `java` job already runs the
 * full reactor, and a release runs it again on its own commit precisely so that publishing does not trust another
 * invocation's history. Listing it would add a second identical `mvn verify` to every local `--all`, buying no
 * coverage and several minutes.
 *
 * The rest of that workflow is publishing — `deploy`, `gh release create` — which this file never treats as a
 * check, and one thing that genuinely is a gate: `tools/ReleaseGate.java`. That is why the gate also runs in
 * the `checks` job, where it is picked up here like any other check. **A release-only gate is one that first speaks
 * on the day its findings are least actionable.**
 *
 * Written down because the failure this file exists to end is a list that quietly covers what somebody thought
 * of. An omission with a reason is a different object from an omission.
 */
export const WORKFLOWS = [
  // One gate workflow since CI phase 2 (ledger, 2026-12-18), so each entry is a JOB of it: `job` names the block
  // under `jobs:` whose steps are read. `windows` is absent for the reason `release` is: it runs the same
  // `mvn verify` as `java`, on another OS, and a second identical run here buys nothing.
  { name: "browser", file: ".github/workflows/ci.yml", job: "browser", minimum: 25 },
  { name: "web", file: ".github/workflows/ci.yml", job: "web", minimum: 16 },
  { name: "workbench", file: ".github/workflows/ci.yml", job: "workbench", minimum: 3 },
  { name: "java", file: ".github/workflows/ci.yml", job: "java", minimum: 1 },
  { name: "postgres", file: ".github/workflows/ci.yml", job: "postgres", minimum: 1 },
  { name: "checks", file: ".github/workflows/ci.yml", job: "checks", minimum: 3 },
];

/**
 * The text of one job under `jobs:`, from its `  name:` line to the next job's, or the whole file when `job` is
 * absent. A job that is not there is an error, not an empty list: an empty list runs clean.
 */
function jobText(text, file, job) {
  if (!job) return text;
  const lines = text.split("\n");
  const start = lines.findIndex((l) => l === `  ${job}:`);
  if (start < 0) throw new Error(`${file} has no job named "${job}"`);
  let end = lines.length;
  for (let i = start + 1; i < lines.length; i++) {
    if (/^  [A-Za-z0-9_-]+:\s*$/.test(lines[i])) { end = i; break; }
  }
  return lines.slice(start, end).join("\n");
}

/**
 * What a check needs beyond a checkout — detected from the invocation, then **probed** rather than assumed.
 *
 * <h2>The mistake this shape exists to prevent, which it made first</h2>
 * The first version read `-Ppostgres-it` and `-Ptycho` off the command line and skipped both, on the reasoning
 * that a developer machine has neither a PostgreSQL service nor a P2 target platform. Detecting *what a check
 * wants* from its own flags was right. Deciding *whether this machine has it* by reasoning about it was not, and
 * two of the three were wrong: the Tycho resolve runs here in 63 s, and the SWTBot tier runs 76 tests green under
 * `xvfb-run`. Both were skipped for a fortnight of nothing, on my say-so.
 *
 * > **A skip has to be earned by a probe.** An assumed skip is the exact failure this whole tool was built to
 * > end — a check that does not run, reported in a way nobody reads as "did not run" — with the aggravation that
 * > it was written by the same hand that wrote the rule. The flag says what a check wants; only a probe says
 * > whether it can have it.
 *
 * So `-Ptycho` carries no requirement at all now, because running it proved there was none, and the one that
 * remains states its probe. A probe is a real check of the dependency, cheap enough to run before every gate: a
 * TCP connect to the port the workflow's container publishes, not a guess about what machines have.
 */
const REQUIREMENTS = [
  {
    flag: "-Ppostgres-it",
    needs: "a PostgreSQL service on 127.0.0.1:5432",
    // ci.yml's postgres job starts postgres:16 on 5432 and points POSTGRES_URL at it. Probed, not assumed: this is the
    // one requirement that survived being tested, and it survived because it was tested.
    probe: () => tcpOpen("127.0.0.1", 5432),
  },
];

/** Whether something is listening. The whole probe: a dependency that is not accepting connections is not there. */
function tcpOpen(host, port, timeoutMs = 750) {
  return new Promise((done) => {
    const socket = new Socket();
    const settle = (answer) => { socket.destroy(); done(answer); };
    socket.setTimeout(timeoutMs);
    socket.once("connect", () => settle(true));
    socket.once("timeout", () => settle(false));
    socket.once("error", () => settle(false));
    socket.connect(port, host);
  });
}

/**
 * Resolves each check's requirement against the machine it is about to run on.
 *
 * Returns the checks to run and the ones to skip, each skip carrying what it wanted. Asynchronous because a probe
 * is I/O, and doing it any other way would mean guessing again.
 */
export async function partitionByAvailability(tiers) {
  const available = new Map();
  const run = [];
  const skip = [];
  for (const tier of tiers) {
    if (!tier.requires) { run.push(tier); continue; }
    if (!available.has(tier.requires.flag)) {
      available.set(tier.requires.flag, await tier.requires.probe());
    }
    (available.get(tier.requires.flag) ? run : skip).push(tier);
  }
  return { run, skip };
}

/** Script names that verify. Five verbs, not a roster of checks — see the class note on why that distinction. */
// `test:no-artifacts` and `test:artifacts` are vellum-client-web's suite split around the two files that need the
// built server dist, engine bundle and a JDK (test/freshness.test.ts says which): web-ci runs the first,
// browser-e2e the second.
const VERIFYING = new Set(["test", "typecheck", "verify", "check", "lint", "test:no-artifacts", "test:artifacts"]);

/** Maven goals that produce a verdict. `package` and `install` produce artifacts and are setup. */
const MAVEN_GOALS = new Set(["verify", "test"]);

const NODE = /^node\s+([\w./-]+\.mjs)((?:\s+--?[\w:-]+)*)/;
const NPM = /^npm\s+--prefix\s+([\w./-]+)\s+(?:run\s+)?([\w:.-]+)/;
const PYTHON = /^python3?\s+([\w./-]+\.py)((?:\s+--?[\w:-]+)*)/;
// Single-file source launching: `java tools/ReleaseGate.java --self-test` is a program, not a compile step.
// Added when the release gate stopped being Python. Without it `classify` returns null for both of its steps,
// so supply-chain resolves 3 checks instead of 5 and the gate silently leaves the roster -- the exact shape of
// failure this file exists to end. The floor would have caught the count; nothing would have named the cause.
const JAVA = /^java\s+([\w./-]+\.java)((?:\s+--?[\w:-]+)*)/;
const MAVEN = /(?:^|\s)mvn\s+(.*)$/;

/**
 * One resolved check: what to run, from where, which workflow step asked for it, and what it needs.
 *
 * <p>`wrapper` is the part that has to survive classification. `xvfb-run -a mvn …` is stripped so the Maven goal
 * can be read, and then it must be put BACK to execute — running that command without it launches the UI test
 * application with no display, which fails at error code 13 having already passed the headless bundles. The first
 * version dropped it, and the SWTBot tier that had just passed by hand went red inside the runner: **a command
 * you rewrote to understand is not the command you were asked to run.**
 */
function check(workflow, step, kind, command, args, cwd, wrapper = [], env = {}, wantsEnv = []) {
  const label = `${wrapper.length ? wrapper.join(" ") + " " : ""}${command}${args.length ? " " + args.join(" ") : ""}`;
  const requires = REQUIREMENTS.find((r) => args.includes(r.flag)) ?? null;
  return { workflow, step, kind, command, args, cwd, label, requires, wrapper, env, wantsEnv };
}

/** A package's `scripts`, for resolving `npm run <name>` without depending on npm being runnable. */
function scriptsOf(packageDir) {
  try {
    return JSON.parse(readFileSync(join(REPO, packageDir, "package.json"), "utf8")).scripts ?? {};
  } catch {
    return {};
  }
}

/**
 * Every step's command text, with block scalars reassembled.
 *
 * Necessary rather than fastidious: `rcp-resolve` writes one `mvn` invocation as a folded `run: >` whose goal sits
 * on its own line, so a line-wise reader sees `mvn -B -e -ntp -DskipTests` with no goal at all and quietly decides
 * it is not a check. That is the shape of every failure in this sequence — a reader that finds nothing and says so
 * by saying nothing.
 */
function steps(text) {
  const lines = text.split("\n");
  const found = [];
  let name = null;
  let env = {};
  let wantsEnv = [];

  for (let i = 0; i < lines.length; i++) {
    const raw = lines[i];
    if (raw.trim().startsWith("#")) continue;

    const named = /^\s*-\s*name:\s*(.+?)\s*$/.exec(raw);
    if (named) {
      name = named[1].replace(/^['"]|['"]$/g, "");
      env = {};
      wantsEnv = [];
      continue;
    }

    // A step's `env:` block is part of its invocation, and dropping it is how a gated test reports PASS having
    // asserted nothing. Scoped to a named step on purpose: the same key appears under `services:` before any
    // step, where it configures the service container and not the command.
    const envKey = /^(\s*)env:\s*$/.exec(raw);
    if (envKey && name !== null) {
      for (let j = i + 1; j < lines.length; j++) {
        const next = lines[j];
        if (next.trim() === "" || next.trim().startsWith("#")) { i = j; continue; }
        if (next.match(/^\s*/)[0].length <= envKey[1].length) break;
        const pair = /^\s*([A-Za-z_][A-Za-z0-9_]*)\s*:\s*(.*?)\s*$/.exec(next);
        i = j;
        if (!pair) continue;
        const value = pair[2].replace(/^['"]|['"]$/g, "");
        // A `${{ … }}` expression is resolved by Actions, not here. Exporting its literal text would be worse
        // than leaving it unset, so it is recorded as wanted and left out.
        if (value.includes("${{")) { wantsEnv.push(pair[1]); continue; }
        env[pair[1]] = value;
      }
      continue;
    }

    // `- run:` is a step with no name. The first version of this regex required `run:` to start the line, so
    // that form was invisible: the step did not exist as far as this scanner was concerned, and only the
    // per-workflow `minimum` floor would have noticed, and only if the loss crossed it. No gate workflow uses
    // the form today (`release.yml`'s verify job does, and it is not a gate), so widening it changes nothing about what
    // runs here -- which is exactly why it is worth doing before a gate workflow adopts it.
    const run = /^(\s*)(?:-\s*)?run:\s*(\|-?|>-?)?\s*(.*)$/.exec(raw);
    if (!run) continue;
    const [, indent, scalar, inline] = run;

    if (!scalar) {
      found.push({ name: name ?? "(unnamed)", command: inline, env, wantsEnv });
      continue;
    }
    // A block scalar owns every following line indented past the `run:` key itself.
    const body = [];
    for (let j = i + 1; j < lines.length; j++) {
      const next = lines[j];
      if (next.trim() === "") { body.push(""); continue; }
      const lead = next.match(/^\s*/)[0].length;
      if (lead <= indent.length) break;
      body.push(next.trim());
      i = j;
    }
    // `|` keeps each line a separate command; `>` folds them into one.
    const commands = scalar.startsWith("|") ? body : [body.join(" ")];
    for (const command of commands) {
      if (command.trim() !== "" && !command.trim().startsWith("#")) {
        found.push({ name: name ?? "(unnamed)", command: command.trim(), env, wantsEnv });
      }
    }
  }
  return found;
}

/** Classifies one command, or returns null when it builds, installs or publishes rather than verifying. */
function classify(workflow, step, command, env = {}, wantsEnv = []) {
  // `xvfb-run -a mvn …` is the same check with a display in front of it. Stripped to classify, kept to run.
  const wrapping = /^(xvfb-run(?:\s+-a)?)\s+/.exec(command);
  const wrapper = wrapping ? wrapping[1].split(/\s+/) : [];
  const bare = wrapping ? command.slice(wrapping[0].length).trim() : command.trim();

  const node = NODE.exec(bare);
  if (node) return check(workflow, step, "node", node[1], flagsIn(node[2]), ".", wrapper, env, wantsEnv);

  const npm = NPM.exec(bare);
  if (npm) {
    const [, packageDir, script] = npm;
    const resolved = scriptsOf(packageDir)[script];
    const inner = resolved ? NODE.exec(resolved.trim()) : null;
    if (inner) return check(workflow, step, "node", inner[1], flagsIn(inner[2]), packageDir, wrapper, env, wantsEnv);
    if (resolved && VERIFYING.has(script)) {
      return check(workflow, step, "npm", script, [], packageDir, wrapper, env, wantsEnv);
    }
    return null; // `ci` names no script; `build` names one that does not verify
  }

  const python = PYTHON.exec(bare);
  if (python) return check(workflow, step, "python", python[1], flagsIn(python[2]), ".", wrapper, env, wantsEnv);

  const java = JAVA.exec(bare);
  if (java) return check(workflow, step, "java", java[1], flagsIn(java[2]), ".", wrapper, env, wantsEnv);

  const maven = MAVEN.exec(bare);
  if (maven) {
    const argv = maven[1].split(/\s+/).filter(Boolean);
    // A goal is a bare token: not a flag, not a flag's value, not a plugin invocation like cyclonedx:makeAggregateBom.
    const goals = argv.filter((a, n) => !a.startsWith("-") && !(argv[n - 1] ?? "").match(/^-(pl|f|P|D)$/));
    if (!goals.some((g) => MAVEN_GOALS.has(g))) return null;
    return check(workflow, step, "maven", "mvn", argv, ".", wrapper, env, wantsEnv);
  }

  return null;
}

function flagsIn(group) {
  return group.trim().length === 0 ? [] : group.trim().split(/\s+/);
}

/**
 * The environment a check runs in: the step's own `env:` block, with the real environment on top.
 *
 * <p>Dropping the block is how this runner reported `PASS` over a test that asserted nothing. The PostgreSQL
 * tier is gated inside the JVM on `@EnabledIfEnvironmentVariable(POSTGRES_URL)`, which `ci.yml`'s `postgres` job sets
 * in the step. Spawning with `process.env` alone left it unset, so all five tests self-skipped, Maven exited 0
 * and the check printed PASS — and it printed PASS *more* confidently once a database was running here, because
 * the port probe then succeeded and moved the tier out of the honest SKIP list. **A probe and an in-process gate
 * can check different things, and a passed probe is not evidence that a test ran.**
 *
 * <p>The real environment wins, so exporting `POSTGRES_URL` by hand still points the tier wherever you say.
 */
export function envFor(tier) {
  return { ...tier.env, ...process.env };
}

/** The checks one workflow runs, in the order it runs them. */
export function tiersOf(workflow) {
  const text = jobText(readFileSync(join(REPO, workflow.file), "utf8"), workflow.file, workflow.job);
  const found = [];
  for (const { name, command, env, wantsEnv } of steps(text)) {
    // A `&&` chain is several commands sharing a line, and the interesting half is rarely the first.
    for (const part of command.split("&&")) {
      const one = classify(workflow.name, name, part.trim(), env, wantsEnv);
      if (one) found.push(one);
    }
  }

  if (found.length < workflow.minimum) {
    throw new Error(
      `${workflow.file}${workflow.job ? ` (job ${workflow.job})` : ""} resolved to ${found.length} check(s), expected at least ${workflow.minimum}. Either the `
        + "workflow lost them or this file stopped parsing it -- and an empty list runs clean, which is the one "
        + "outcome that must never be mistaken for a pass.",
    );
  }
  return found;
}

/** Every check CI runs, across every workflow that runs one. */
export function ciTiers(workflows = WORKFLOWS) {
  return workflows.flatMap((workflow) => tiersOf(workflow));
}

/** The checks that need nothing beyond a checkout. Prefer {@link partitionByAvailability}, which also probes. */
export function unconditional(tiers = ciTiers()) {
  return tiers.filter((t) => t.requires === null);
}
