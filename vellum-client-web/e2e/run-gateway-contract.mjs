/**
 * Tier: the **gateway** conformance contract against a live server.
 *
 * `GATEWAY_CONTRACT` — the project-administration surface (`RepositoryGateway`, `AclGateway`, `HistoryGateway`) —
 * run here through the production classes over real HTTP. The other binding runs *the same three classes* over the
 * testkit's in-memory `vellumServerFetch`, so the pair pins the double against the server it stands in for. A
 * `mockFetch` unit test cannot do that: a canned reply agrees with whoever wrote it.
 *
 * Two users, because the ACL checks grant and revoke somebody. Only `e2e` ever authenticates; `ada` is the subject
 * of the grants.
 *
 *   node vellum-client-web/e2e/run-gateway-contract.mjs
 */
import { execSync } from "node:child_process";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { runHarness } from "./harness.mjs";
import { assertDeclaredCount } from "../declared-count.mjs";

const HERE = dirname(fileURLToPath(import.meta.url));
const TESTKIT = resolve(HERE, "../../vellum-testkit-web");

// The one artifact this tier consumes that the harness does not build. It is the *contract itself*, so a stale copy
// would run an old list of checks and report a green that describes nothing in the working tree — the same failure
// mode the freshness guards exist for, at the one place they do not reach. Building it is cheaper than detecting it.
console.log("building the testkit (the contract this tier runs)…");
execSync("npx tsc -p tsconfig.json", { cwd: TESTKIT, stdio: "inherit" });

const { expected, results } = await runHarness({
  pages: [{ path: "/main.bundle.js", entry: join(HERE, "gateway-contract.browser.ts") }],
  // `ada` is who the ACL checks grant to and revoke; it never logs in.
  serverEnv: { VELLUM_USERS: "e2e:e2epass,ada:adapass" },
  async drive({ browser, origin }) {
    const ctx = await browser.newContext();
    const page = await ctx.newPage();
    page.on("pageerror", (e) => console.log("[pageerror]", e.message));
    await page.goto(origin + "/");
    const out = await page.evaluate((o) => window.runGatewayContract(o), origin);
    await ctx.close();
    return out;
  },
});

console.log("\n=== assertions ===");
let exitCode = 0;
for (const { name, ok, ms, error } of results) {
  console.log(`${ok ? "PASS" : "FAIL"}  ${name}${ms === undefined ? "" : `  (${ms}ms)`}`);
  if (!ok) {
    console.log(`      ${error}`);
    exitCode = 1;
  }
}

// Anti-vacuity: the page reports how many checks the contract holds as well as how many it ran, so a binding that
// returned early — or a stale testkit build carrying a shorter list — is a failure rather than a shorter green run.
// A tier that reports "n/n pass" cannot tell you that n went down.
const MINIMUM = 28;
if (results.length !== expected) {
  console.log(`\nFAILED: the contract holds ${expected} checks but ${results.length} ran`);
  exitCode = 1;
} else if (expected < MINIMUM) {
  console.log(
    `\nFAILED: only ${expected} checks in GATEWAY_CONTRACT (expected at least ${MINIMUM}) — this is almost`
      + " certainly a stale ../../vellum-testkit-web/dist; rebuild it with `npm --prefix ../../vellum-testkit-web run build`",
  );
  exitCode = 1;
}

console.log(
  exitCode === 0
    ? `\ngateway contract (live server): ${results.length}/${expected} checks pass — the same list the in-memory\n`
        + "vellumServerFetch double is held to in vellum-testkit-web, so a route the double answers with a fixture\n"
        + "rather than with state now fails ✓"
    : "\nFAILED",
);
// The map publishes this tier's count; this is where the number that was published gets compared with the
// number that ran. The floor above is a different claim -- it catches checks vanishing, never the document
// overstating them, and those two failures look nothing alike.
assertDeclaredCount(results.length);
process.exit(exitCode);
