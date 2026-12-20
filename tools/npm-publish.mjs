// Publishes the @emf-vellum npm packages, dependencies first.
//
//   node tools/npm-publish.mjs --dry-run      # pack them and ask npm what it would publish; changes nothing
//   node tools/npm-publish.mjs                 # publish (only from the npm workflow on a release tag)
//
// Packs with tools/npm-pack.mjs, so what is published is what tools/npm-rehearsal.mjs installed and checked. A version
// already on the registry is skipped rather than refused, so a run that stopped half way (a network failure between
// two packages) is finished by running it again: npm versions, like Central's, can never be replaced, and a second
// attempt at one only fails.
//
// Authentication is npm's, not this script's: in the workflow it is trusted publishing (an OIDC token from GitHub
// Actions, nothing stored) or, for a package npm does not yet trust this workflow for, NODE_AUTH_TOKEN. Under GitHub
// Actions every publish carries a provenance statement linking the tarball to the workflow run that built it.
import { execFileSync } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { packAll } from "./npm-pack.mjs";

const dryRun = process.argv.includes("--dry-run");
const inActions = process.env.GITHUB_ACTIONS === "true";

/** Whether the registry already has `name@version`. Any other failure to ask is a failure, not a "no". */
function published(name, version) {
  try {
    return execFileSync("npm", ["view", `${name}@${version}`, "version"], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }).trim() === version;
  } catch (e) {
    if (/E404|404 Not Found|is not in this registry/.test(`${e.stderr ?? ""}${e.stdout ?? ""}`)) return false;
    throw new Error(`could not ask the registry about ${name}@${version}:\n${e.stderr ?? e.message}`);
  }
}

const packed = packAll(mkdtempSync(join(tmpdir(), "vellum-npm-publish-")));
console.log(`${dryRun ? "dry run: " : ""}publishing ${packed.length} packages at ${packed[0].version}, dependencies first`);
let done = 0;
let skipped = 0;
for (const p of packed) {
  if (published(p.name, p.version)) {
    console.log(`skip     ${p.name}@${p.version}  already on the registry`);
    skipped++;
    continue;
  }
  const args = ["publish", p.tarball, "--access", "public"];
  if (inActions) args.push("--provenance");
  if (dryRun) args.push("--dry-run");
  execFileSync("npm", args, { stdio: "inherit" });
  console.log(`${dryRun ? "would publish" : "published"}  ${p.name}@${p.version}`);
  done++;
}
console.log(`\n${dryRun ? "dry run: " : ""}${done} ${dryRun ? "would be " : ""}published, ${skipped} already on the registry`);
