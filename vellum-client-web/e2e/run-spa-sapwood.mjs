/**
 * The **Sapwood example in a real browser** (ADR 0022 phase 5): two Chromium clients edit one Vellum project as a live
 * Ecore model, through `vellum-example-sapwood`, against the real server.
 *
 * <p>Until this tier the binding (`@emf-vellum/sapwood`) had run only in Node, on the testkit's engine and in-memory server.
 * Here the app is built by Vite (Sapwood's core and XMI reader, the binding and the engine worker in one bundle), served
 * by the server at its own origin, and driven as a user would: log in, open the project, edit, Sync. Nothing in the
 * page writes an operation; every one comes from the binding's recorder.
 *
 * <p>The project is seeded with its `.ecore` uploaded as the project's metamodel content, which is what the app reads to
 * build its Sapwood package; the app ships no metamodel of its own. The scenario: A retitles i0 and syncs; B retitles
 * i1 and syncs, merging A's commit; A syncs again and takes B's. Then A adds an item and B deletes i0, each syncing,
 * and each must end holding the other's change. The server's head is read back as the last word.
 *
 *   node vellum-client-web/e2e/run-spa-sapwood.mjs
 *
 * Same prerequisites as the other SPA tiers (a JDK; the server dist; the transpiled engine bundle; Playwright's
 * Chromium) plus the example's installed node_modules. Exits 2 when one is absent.
 */
import { spawnSync } from "node:child_process";
import { existsSync, readFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { chromium } from "playwright";
import { requirePrereqs, resolveHeadlessShell, startServer, SKIP } from "./harness.mjs";
import { VellumClient } from "../dist/index.js";
import { assertDeclaredCount } from "../declared-count.mjs";

const REPO = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
const APP = join(REPO, "vellum-example-sapwood");
const DIST = join(APP, "dist");
const ECORE = readFileSync(join(APP, "test", "library.ecore"));
const NS_URI = "http://example.org/plain-clients";
const PROJECT = "sapwood-library";
const BRANCH = "trunk";

requirePrereqs({ reads: [APP] });
if (!existsSync(join(APP, "node_modules"))) {
  console.log("SKIP: vellum-example-sapwood deps not installed — run `npm --prefix vellum-example-sapwood ci`");
  process.exit(SKIP);
}
console.log("building vellum-example-sapwood (vite build)…");
const build = spawnSync("npm", ["run", "build"], { cwd: APP, encoding: "utf8" });
if (build.status !== 0) {
  console.log(build.stdout + build.stderr);
  console.log("FAILED: vellum-example-sapwood did not build");
  process.exit(1);
}
if (!existsSync(join(DIST, "engine", "app.bundle.js"))) {
  console.log("FAILED: the build staged no engine bundle under dist/engine/: the app could not open a workspace");
  process.exit(1);
}

const s = (v) => ({ k: "s", v });
const element = (id, type, attributes, references = {}) =>
  ({ id, type, attributes, references, maps: {}, featureMaps: {}, multiAttributes: {} });
/** A library `lib` holding i0 and i1, in Vellum's wire form: what the binding writes for the same model. */
const BASE = {
  elements: [
    element("lib", "Library", { name: s("City") }, { items: ["i0", "i1"] }),
    element("i0", "Item", { title: s("zero") }),
    element("i1", "Item", { title: s("one") }),
  ],
};

const server = await startServer({ VELLUM_UI_DIR: DIST });
const seed = VellumClient.open(server.serverUrl);
await seed.login("e2e", "e2epass");
const shared = await seed.endpoint.share(PROJECT, BASE, { author: "e2e", timestamp: null, message: "init" }, { metamodel: NS_URI });
await seed.metamodels.upload(PROJECT, new Uint8Array(ECORE));
console.log(`server ${server.serverUrl} serving the app; seeded ${PROJECT}@${shared.version} with its .ecore`);

const browser = await chromium.launch({ executablePath: resolveHeadlessShell(), args: ["--no-sandbox"] });
const result = {};
const errors = [];
const contexts = [];

async function openClient(label) {
  const context = await browser.newContext();
  contexts.push(context);
  const page = await context.newPage();
  page.on("pageerror", (e) => { errors.push(`${label}: ${e.message}`); console.log(`[${label} pageerror]`, e.message); });
  await page.goto(server.serverUrl + "/");
  await page.getByLabel("Username").fill("e2e");
  await page.getByLabel("Password").fill("e2epass");
  await page.getByRole("button", { name: "Connect" }).click();
  await page.getByRole("button", { name: PROJECT }).click({ timeout: 15000 });
  await page.getByRole("status").getByText("Ready").waitFor({ timeout: 60000 });
  return page;
}

/** Edits a text field and leaves it, which is when the view writes the value to the Sapwood model. */
async function retitle(field, value) {
  await field.fill(value);
  await field.press("Tab");
}

async function sync(page) {
  await page.getByRole("button", { name: "Sync", exact: true }).click();
  await page.getByRole("status").getByText(/^Synced|^Sync failed/).waitFor({ timeout: 30000 });
  return page.getByRole("status").innerText();
}

const value = (field) => field.inputValue({ timeout: 5000 }).catch(() => null);
const titleCount = (page) => page.locator('input[aria-label$=" title"]').count();

try {
  const a = await openClient("A");
  const b = await openClient("B");
  result.opened = true;
  result.aSeed = await value(a.getByLabel("i0 title", { exact: true }));
  result.aAbout = await a.locator(".about").innerText();

  await retitle(a.getByLabel("i0 title", { exact: true }), "Dune");
  result.aEdited = await a.getByRole("status").innerText();
  result.aSync1 = await sync(a);

  await retitle(b.getByLabel("i1 title", { exact: true }), "Emma");
  result.bSync1 = await sync(b);
  result.bSeesA = await value(b.getByLabel("i0 title", { exact: true }));

  result.aSync2 = await sync(a);
  result.aSeesB = await value(a.getByLabel("i1 title", { exact: true }));

  await a.getByRole("button", { name: "Add items to lib" }).click();
  result.aSync3 = await sync(a);
  await b.getByRole("button", { name: "Delete i0" }).click();
  result.bSync2 = await sync(b);
  result.bItems = await titleCount(b);
  result.aSync4 = await sync(a);
  result.aItems = await titleCount(a);
  result.aHasI0 = (await a.getByLabel("i0 title", { exact: true }).count()) > 0;

  const checkout = await seed.endpoint.checkout(PROJECT, BRANCH);
  const elements = checkout.project?.elements ?? [];
  const byId = Object.fromEntries(elements.map((e) => [e.id, e]));
  result.head = await seed.endpoint.headOf(PROJECT, BRANCH);
  result.serverItems = byId.lib?.references?.items ?? [];
  result.serverI1 = byId.i1?.attributes?.title?.v ?? null;
  result.serverHasI0 = "i0" in byId;
} catch (e) {
  result.error = String(e?.stack ?? e);
} finally {
  for (const context of contexts) await context.close();
  await browser.close();
  server.kill();
}

const committed = (text) => typeof text === "string" && /commit COMMITTED/.test(text);
const checks = [
  ["both clients logged in, opened the project and read its metamodel from the server", result.opened === true && /plain · http:\/\/example\.org\/plain-clients/.test(result.aAbout ?? "")],
  ["the Sapwood model was filled from the workspace: i0 shows its seeded title", result.aSeed === "zero"],
  ["an edit in the page reached the Sapwood model and was noticed (\"not synced\")", /not synced/.test(result.aEdited ?? "")],
  ["A's sync committed its edit", committed(result.aSync1)],
  ["B's sync merged A's commit and committed B's own edit", /update MERGED/.test(result.bSync1 ?? "") && committed(result.bSync1)],
  ["B's page shows A's title after its sync: the merge was written back into B's Sapwood model", result.bSeesA === "Dune"],
  ["A's second sync, with nothing pending, took B's commit", /update MERGED|update UP_TO_DATE/.test(result.aSync2 ?? "") && result.aSync2 !== undefined],
  ["A's page shows B's title: the update reached A's Sapwood model", result.aSeesB === "Emma"],
  ["a child created in A's Sapwood model was committed", committed(result.aSync3)],
  ["B's delete of i0 was committed, after merging A's new item", committed(result.bSync2)],
  ["B holds A's new item and not i0 (2 items)", result.bItems === 2],
  ["A holds 2 items after taking B's delete, and i0 is gone from its page", result.aItems === 2 && result.aHasI0 === false],
  ["the server's head lists 2 items, without i0", Array.isArray(result.serverItems) && result.serverItems.length === 2 && !result.serverItems.includes("i0") && result.serverHasI0 === false],
  ["the server's head holds B's title for i1", result.serverI1 === "Emma"],
  ["the head advanced past the seed", !!result.head && result.head !== shared.version],
  ["no page threw", errors.length === 0],
];

console.log("\n=== assertions ===");
// A floor, as every tier has one: losing checks fails here, adding them never does. Raise it deliberately.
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
if (exitCode !== 0) {
  console.log("\nresult:\n" + JSON.stringify(result, null, 2));
  if (errors.length) console.log("\npage errors:\n" + errors.join("\n"));
  console.log("\nserver tail:\n" + server.logTail());
}
console.log(
  exitCode === 0
    ? `\nSapwood example exercise: ${checks.length}/${checks.length} checks pass — two Chromium clients edited one project as a\n` +
        "Sapwood model built from the project's own .ecore, synced through the offline engine, and each ended holding the\n" +
        "other's retitle, new item and delete, as the server's head does ✓"
    : "\nFAILED",
);
assertDeclaredCount(checks.length);
process.exit(exitCode);
