/**
 * A model upgrade as a browser meets it (docs/design/clients-across-a-model-upgrade.md, step 4): the live server upgrades
 * two projects while browser workspaces hold copies of them, and this asserts that the copy without edits reloads
 * itself, durably, and that the one with an edit is refused and keeps it.
 *
 * The server is the packaged one with a migration registered, `UpgradableServer.java`: a packaged server has none of its
 * own to run. Everything else is the shared harness: the transpiled engine in a real Web Worker over real OPFS and
 * IndexedDB, in Chromium.
 *
 *   node vellum-client-web/e2e/run-model-upgrade.mjs
 *
 * Prerequisites as for every runner here (a JDK, the server dist, the transpiled engine bundle, Chromium).
 */
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { runHarness } from "./harness.mjs";
import { assertDeclaredCount } from "../declared-count.mjs";

const HERE = dirname(fileURLToPath(import.meta.url));
const CLEAN = "upgrade-clean";
const EDITED = "upgrade-edited";
const OLD = "http://example.org/library/1.0.0"; // as model-upgrade.browser.ts shares them
const NEW = "http://example.org/library/2.0.0"; // UpgradableServer.TO

const { before, upgraded, after } = await runHarness({
  pages: [{ path: "/main.bundle.js", entry: join(HERE, "model-upgrade.browser.ts") }],
  serverMain: join(HERE, "UpgradableServer.java"),
  async drive({ browser, origin, bundleNames, ask }) {
    const page = await browser.newPage();
    page.on("console", (m) => console.log("[page]", m.text()));
    page.on("pageerror", (e) => console.log("[pageerror]", e.message));
    await page.goto(origin + "/");
    const cfg = { serverUrl: origin, workerUrl: "/worker.bundle.js", bundleScripts: bundleNames, clean: CLEAN, edited: EDITED };
    const before = await page.evaluate((c) => window.modelUpgrade.before(c), cfg);
    const upgraded = {};
    for (const id of [CLEAN, EDITED]) {
      const [, how, version] = await ask(id, /(UPGRADED|FAILED) \S+ (.*)\n/); // one line asked, one answered
      upgraded[id] = { how, version };
    }
    return { before, upgraded, after: await page.evaluate((c) => window.modelUpgrade.after(c), cfg) };
  },
});

const eq = (a, b) => JSON.stringify(a) === JSON.stringify(b);
const s = (v) => ({ k: "s", v });
const checks = [
  ["before: both workspaces hold the old model, one of them with an uncommitted edit",
    eq(before.clean.book, { title: s("EMF") }) && before.clean.pending.length === 0 &&
      eq(before.edited.book, { title: s("mine") }) && before.edited.pending.length === 1],
  ["the live server upgraded both projects", upgraded[CLEAN].how === "UPGRADED" && upgraded[EDITED].how === "UPGRADED"],
  ["clean: the preview says it would reload, at the head", after.preview.reloaded === true && after.preview.version === after.theirs],
  ["clean: the preview changed nothing", eq(after.afterPreview, before.clean)],
  ["clean: the update reloads (MERGED, reloaded, nothing decided)",
    after.update.status === "MERGED" && after.update.reloaded === true && after.update.decisionCount === 0],
  ["clean: it names the book among what changed", after.update.changes?.elements?.[0]?.id === "book"],
  ["clean: the workspace holds the upgraded project, with the other user's later edit, at the head",
    eq(after.reloaded, { book: { name: s("theirs") }, base: after.theirs, pending: [] })],
  ["clean: the next update is ordinary (UP_TO_DATE)", after.again.status === "UP_TO_DATE" && after.again.reloaded === undefined],
  ["clean: a restarted worker opens the upgraded project from browser storage", eq(after.reopened, after.reloaded)],
  ["clean: an edit in the new model commits, and the server holds it",
    after.commit.status === "COMMITTED" && eq(after.server, { version: after.commit.version, book: { name: s("after") } })],
  ["history: each version names the metamodel it is in, the old one before the upgrade and the new one from it on",
    eq(after.versions.metamodels, [OLD, NEW, NEW, NEW]) &&
    // An upgrade is listed whole and with no operations, which MemoryVellumServer copies.
    eq(after.versions.stored, [[0, true], [0, true], [1, false], [1, false]])],
  ["history: the version from before the upgrade still reads in the old model", eq(after.versions.first, { title: s("EMF") })],
  ["edited: update, preview and commitWithRebase are all refused as model-upgraded",
    after.refusals.length === 3 && after.refusals.every((r) => r?.reason === "model-upgraded")],
  ["edited: the workspace and its edit are as they were", eq(after.kept, before.edited)],
  ["edited: and still are after a restart", eq(after.keptAfterRestart, before.edited)],
  ["edited: reverted, it reloads", after.gaveUp.reloaded === true &&
    eq(after.editedReloaded, { book: { name: s("EMF") }, base: upgraded[EDITED].version.trim(), pending: [] })],
];

console.log("\n=== assertions ===");
// A floor, as every runner here carries: losing checks fails, adding them never does. Raise it deliberately.
const MINIMUM = 16;
let exitCode = 0;
if (checks.length < MINIMUM) {
  console.log(`\nFAILED: only ${checks.length} check(s) were assembled; this exercise has ${MINIMUM}.`);
  exitCode = 1;
}
for (const [name, ok] of checks) {
  console.log(`${ok ? "PASS" : "FAIL"}  ${name}`);
  if (!ok) exitCode = 1;
}
if (exitCode !== 0) console.log("\nresult:\n" + JSON.stringify({ before, upgraded, after }, null, 1).slice(0, 6000));
console.log(
  exitCode === 0
    ? `\nmodel upgrade in a real browser: ${checks.length}/${checks.length} checks pass — the workspace without edits took\n` +
        "the upgraded project by itself and kept it across a restart, and the one with an edit was refused, unharmed ✓"
    : "\nFAILED",
);
assertDeclaredCount(checks.length);
process.exit(exitCode);
