/**
 * The operator console (`repository-server/src/main/resources/admin-ui.html`) in a real browser, on a real server's admin
 * port: an operator closes a project and opens it again, and previews and runs a model upgrade. Every outcome is judged on
 * the server, through the repository port, and not only by what the page says.
 *
 * The server is the packaged one with migrations registered, `UpgradableServer.java`: a packaged server has none.
 *
 *   node vellum-client-web/e2e/run-operator-console.mjs
 *
 * Prerequisites as for every runner here (a JDK, the server dist, Chromium). `VELLUM_SCREENSHOT=<file>` keeps a picture of
 * the two panels.
 */
import { mkdtempSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { chromium } from "playwright";
import { requirePrereqs, resolveHeadlessShell, sleep, startServer } from "./harness.mjs";
import { VellumClient } from "../dist/index.js";
import { assertDeclaredCount } from "../declared-count.mjs";

requirePrereqs();
const HERE = dirname(fileURLToPath(import.meta.url));
const OLD = "http://example.org/library/1.0.0";
const log = (message) => ({ author: "e2e", timestamp: null, message });
const book = {
  elements: [{ id: "book", type: "Book", attributes: { title: { k: "s", v: "EMF" } }, references: {}, maps: {}, featureMaps: {}, multiAttributes: {} }],
};
const retitle = (to) => ({
  operations: [{ op: "attribute", element: "book", feature: "title", oldValue: { k: "s", v: "EMF" }, newValue: { k: "s", v: to } }],
  logMessage: log(to),
});

const checks = [];
const check = (name, ok, seen) => {
  checks.push([name, ok === true]);
  console.log(`${ok === true ? "PASS" : "FAIL"}  ${name}${ok === true ? "" : "\n      saw: " + JSON.stringify(seen)}`);
};

const scratch = mkdtempSync(join(tmpdir(), "vellum-console-"));
const backups = join(scratch, "backups");
writeFileSync(backups, "a file where the backup directory should be"); // so the first upgrade cannot back up
const server = await startServer({ VELLUM_BACKUP_DIR: backups }, null, join(HERE, "UpgradableServer.java"));
const browser = await chromium.launch({ executablePath: resolveHeadlessShell(), args: ["--no-sandbox"] });
try {
  const user = VellumClient.open(server.serverUrl);
  await user.login("e2e", "e2epass");
  const heads = {};
  for (const id of ["fiction", "poetry"]) heads[id] = (await user.endpoint.share(id, book, log("init"), { metamodel: OLD })).version;
  const attributes = async (id) => (await user.endpoint.checkout(id, "trunk")).project.elements[0].attributes;
  const commit = (id, to) => user.endpoint.commit(id, "trunk", heads[id], retitle(to), log(to)).then(() => "accepted", (e) => e);

  const page = await browser.newPage({ viewport: { width: 1000, height: 1100 }, deviceScaleFactor: 2 });
  const errors = [], asked = [];
  let answer = true;
  page.on("pageerror", (e) => errors.push(e.message));
  page.on("console", (m) => m.type() === "error" && errors.push(m.text()));
  page.on("dialog", (d) => { asked.push(d.message()); return answer ? d.accept() : d.dismiss(); });
  const text = (selector) => page.locator(selector).innerText();
  /** The text of `selector` once it matches, or as it last was after 30 s. */
  const until = async (selector, pattern) => {
    for (let i = 0; ; i++) {
      const now = await text(selector);
      if (pattern.test(now) || i > 300) return now;
      await sleep(100);
    }
  };

  await page.goto(server.adminUrl + "/");
  check("before sign-in neither panel shows", !(await page.locator("#maintenancePanel").isVisible()) && !(await page.locator("#upgradePanel").isVisible()));
  await page.fill("#user", "e2e");
  await page.fill("#pw", "e2epass");
  await page.click("#loginPanel button");
  let seen = await until("#maintenanceTable", /every project is open/);
  check("signed in, it says every project is open", /every project is open/.test(seen), seen);
  await page.waitForFunction(() => document.querySelectorAll("#projectIds option").length > 0);
  seen = await page.locator("#projectIds option").evaluateAll((all) => all.map((o) => o.value));
  check("it suggests the server's projects", seen.join() === "fiction,poetry", seen);

  // --- maintenance ---
  answer = false;
  await page.fill("#maintProject", "fiction");
  await page.fill("#maintReason", "new <i>shelves</i>, back at noon");
  await page.click("#maintBtn");
  check("declined, closing a project closes nothing", asked.length === 1 && /every project is open/.test(await text("#maintenanceTable")), asked);
  answer = true;
  await page.click("#maintBtn");
  seen = await until("#maintenanceTable", /fiction/);
  check("closed, it is listed with its reason as written and who closed it", /fiction/.test(seen) && seen.includes("new <i>shelves</i>, back at noon") && /e2e/.test(seen), seen);
  seen = await commit("fiction", "mine");
  check("the server refuses a commit to it, giving the reason", seen.kind === "maintenance" && seen.reason === "new <i>shelves</i>, back at noon", { seen: String(seen), reason: seen.reason });
  await page.click("#maintenanceTable tbody button");
  seen = await until("#maintenanceTable", /every project is open/);
  check("opened again, it leaves the list", /every project is open/.test(seen), seen);
  await until("#auditTable", /maintenance-exit/);
  seen = await text("#auditTable");
  check("both are in the audit trail", /maintenance-enter/.test(seen) && /maintenance-exit/.test(seen), seen);

  // --- upgrade ---
  const migrations = await page.locator("#migrationSelect option").allInnerTexts();
  check("it offers the node's migrations, each with its versions", migrations.length === 4 && migrations.some((m) => m === `library-2: ${OLD} → http://example.org/library/2.0.0`), migrations);
  check("nothing can be upgraded before a preview", await page.locator("#upgradeBtn").isDisabled());

  await page.selectOption("#migrationSelect", "broken");
  await page.click("#previewBtn");
  seen = await until("#previewTable", /shelf/);
  check("a preview that fails says why, as text, for each project", seen.split("no <b>shelf</b> for it").length === 3, seen);
  check("and it cannot be run", await page.locator("#upgradeBtn").isDisabled());

  await page.selectOption("#migrationSelect", "library-2");
  check("choosing another migration forgets the preview", !(await page.locator("#previewBox").isVisible()));
  await page.click("#previewBtn"); // no project named: every one that needs it
  seen = await until("#previewTable", /poetry[^]*Book/);
  check("the preview lists every project that needs it, with what changes",
    /fiction/.test(seen) && /poetry/.test(seen) && /ready/.test(seen) && /no longer holds values: Book\.title \(1\)/.test(seen) && /now holds values: Book\.name \(1\)/.test(seen), seen);
  check("the preview wrote nothing", (await attributes("fiction")).title?.v === "EMF");

  await page.fill("#upgradeProjects", "fiction");
  check("changing the projects forgets the preview too", await page.locator("#upgradeBtn").isDisabled());
  await page.click("#previewBtn");
  await until("#upgradeInfo", /1 project\(s\) ready/);
  if (process.env.VELLUM_SCREENSHOT) await page.locator("#upgradePanel").screenshot({ path: process.env.VELLUM_SCREENSHOT });

  // The backup is on unless the operator takes it off, and here it cannot be made: nothing may be upgraded.
  await page.click("#upgradeBtn");
  seen = await until("#jobsTable", /FAILED/);
  check("an upgrade that cannot back up fails, and the job says why, with nobody pressing Refresh", /upgrade:library-2/.test(seen) && /FAILED/.test(seen) && /stopped: /.test(seen), seen);
  check("it said that it would back up first", /backed up first/.test(asked.at(-1)), asked.at(-1));
  check("nothing was upgraded", (await attributes("fiction")).title?.v === "EMF");
  seen = await until("#maintenanceTable", /every project is open/);
  check("and the project is open again", /every project is open/.test(seen), seen);

  rmSync(backups);
  await page.click("#previewBtn");
  await until("#upgradeInfo", /1 project\(s\) ready/);
  await page.click("#upgradeBtn");
  seen = await until("#jobsTable", /COMPLETED/);
  check("with somewhere to back up to, it completes", /COMPLETED/.test(seen) && /1\/1/.test(seen), seen);
  check("the server holds the upgraded project", (await attributes("fiction")).name?.v === "EMF");
  check("and left alone the one that was not named", (await attributes("poetry")).title?.v === "EMF");
  check("the backup is there", readdirSync(backups).some((f) => f.endsWith(".vellum-backup")), readdirSync(backups));
  await page.click("#previewBtn");
  seen = await until("#previewTable", /already upgraded/);
  check("previewed again, it is upgraded already and cannot be run", /already upgraded/.test(seen) && (await page.locator("#upgradeBtn").isDisabled()), seen);

  // Without a backup, for the other project: the question has to say so.
  // This one takes a few seconds, so that the page has to follow it.
  await page.selectOption("#migrationSelect", "slow");
  await page.fill("#upgradeProjects", "poetry");
  await page.uncheck("#upgradeBackup");
  await page.click("#previewBtn");
  await until("#upgradeInfo", /1 project\(s\) ready/);
  await page.click("#upgradeBtn");
  seen = await until("#maintenanceTable", /poetry/);
  check("while it runs, its project is listed as closed by it", /its model is being upgraded/.test(seen) && /upgrade slow by e2e/.test(seen), seen);
  seen = await until("#jobsTable", /upgrade:slow[^]*?COMPLETED[^]*upgrade:library-2|upgrade:library-2[^]*upgrade:slow[^]*?COMPLETED/);
  const slow = await page.locator("#jobsTable tr", { hasText: "upgrade:slow" }).innerText();
  check("the page follows it to its end by itself", /COMPLETED/.test(slow), slow);
  seen = await until("#maintenanceTable", /every project is open/);
  check("and shows its project open again", /every project is open/.test(seen), seen);
  check("unticked, it warns that there is no backup, and runs without one",
    /NO BACKUP/.test(asked.at(-1)) && (await attributes("poetry")).name?.v === "EMF" && readdirSync(backups).length === 1, asked.at(-1));

  await page.click("#logoutBtn");
  check("signed out, both panels are gone", !(await page.locator("#maintenancePanel").isVisible()) && !(await page.locator("#upgradePanel").isVisible()));
  check("no script error on the page", errors.length === 0, errors);
} catch (e) {
  console.error("harness error:", e.message, "\nserver tail:\n" + server.logTail());
  checks.push(["the exercise ran to its end", false]);
} finally {
  await browser.close();
  server.kill();
  rmSync(scratch, { recursive: true, force: true });
}

// A floor, as every runner here carries: losing checks fails, adding them never does. Raise it deliberately.
const MINIMUM = 31;
let exitCode = checks.every(([, ok]) => ok) ? 0 : 1;
if (checks.length < MINIMUM) {
  console.log(`\nFAILED: only ${checks.length} check(s) were assembled; this exercise has ${MINIMUM}.`);
  exitCode = 1;
}
console.log(exitCode === 0 ? `\noperator console in a real browser: ${checks.length}/${checks.length} checks pass ✓` : "\nFAILED");
assertDeclaredCount(checks.length);
process.exit(exitCode);
