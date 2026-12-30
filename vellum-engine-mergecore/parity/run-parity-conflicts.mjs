/**
 * Conflict-inbox parity harness (ADR 0015 phase 4): proves the transpiled engine's **conflict / resolve** verbs
 * (`WorkspaceSession.conflicts` / `resolve`) against the *real* J2CL bundle. It drives a genuine hard conflict — a
 * local and an incoming edit to the same attribute — through the offline sync loop:
 *
 *   record(local: title→"local") → applyIncoming(incoming: title→"server", AbortOnHardConflict)  ⇒ ABORTED
 *   conflicts()  ⇒ one decision, { local:[title→local], incoming:[title→server] }
 *   resolve("PreferIncoming")  ⇒ MERGED, base advances, workspace title = "server", inbox cleared
 *
 * This is the surface the browser `WorkspaceHost` / `WorkspaceFacade` `conflicts` / `resolve` verbs expose; here we
 * assert the engine behind them, byte-for-byte, with no TS build.
 *
 * It then replays the merges that `VersionMergeParityFixturesTest` wrote. With a schema a session compares versions
 * (`VersionMerge`) and not operations, which no other corpus reaches; the merged project and the new pending edits have
 * to be the JVM's to the byte.
 *
 *   node vellum-engine-mergecore/parity/run-parity-conflicts.mjs
 */
import { readFileSync } from "node:fs";
import { loadMergeCoreBundle } from "./load-bundle.mjs";

const BASE = {
  elements: [
    {
      id: "book",
      type: "Book",
      attributes: { title: { k: "s", v: "orig" } },
      references: {},
      maps: {},
      featureMaps: {},
      multiAttributes: {},
    },
  ],
};
const titleOp = (from, to) => ({
  op: "attribute",
  element: "book",
  feature: "title",
  oldValue: { k: "s", v: from },
  newValue: { k: "s", v: to },
});

const bundle = loadMergeCoreBundle();
const session = bundle.openSession(JSON.stringify(BASE), "conflicts", "v0");

const checks = [];
const check = (name, ok) => checks.push([name, ok]);
const titleOf = (proj) => proj.elements[0].attributes.title.v;

// 1. Local edit, then an incoming edit to the SAME attribute, reconciled with AbortOnHardConflict → hard conflict.
session.recordAll(JSON.stringify([titleOp("orig", "local")]));
const aborted = JSON.parse(session.applyIncoming(JSON.stringify([titleOp("orig", "server")]), "AbortOnHardConflict", "v1"));
check("reconcile aborts on the hard conflict", aborted.status === "ABORTED");
check("one conflict decision reported", aborted.decisionCount === 1);
check("base did not advance on abort", session.baseVersion() === "v0");
check("workspace still holds the local edit after abort", titleOf(JSON.parse(session.project())) === "local");

// 1b. previewUpdate is a DRY RUN: it reports the same would-be conflict without touching the live session.
const preview = JSON.parse(session.previewIncoming(JSON.stringify([titleOp("orig", "server")]), "AbortOnHardConflict"));
check("preview reports the would-be abort", preview.status === "ABORTED");
check("preview surfaces the conflict cluster", preview.conflicts?.[0]?.incoming?.[0]?.newValue?.v === "server");
check("preview did not mutate the session (base unchanged)", session.baseVersion() === "v0");
check("preview did not mutate the session (workspace still local)", titleOf(JSON.parse(session.project())) === "local");
const cleanPreview = JSON.parse(session.previewIncoming(JSON.stringify([titleOp("orig", "server")]), "PreferIncoming"));
check("preview under a resolving policy would merge", cleanPreview.status === "MERGED");
check("preview merge is still a dry run (base unchanged)", session.baseVersion() === "v0");

// 2. The conflict inbox surfaces the clustered local vs incoming operations.
const inbox = JSON.parse(session.conflicts());
check("inbox has one decision", Array.isArray(inbox) && inbox.length === 1);
check("decision carries the local op (title→local)", inbox[0]?.local?.[0]?.newValue?.v === "local");
check("decision carries the incoming op (title→server)", inbox[0]?.incoming?.[0]?.newValue?.v === "server");

// 3. Resolve by keeping the incoming side → clean merge, rebased onto head, inbox cleared.
const resolved = JSON.parse(session.resolve("PreferIncoming"));
check("resolve merges cleanly", resolved.status === "MERGED");
check("base advances to head after resolve", session.baseVersion() === "v1");
check("workspace now holds the incoming value", titleOf(JSON.parse(session.project())) === "server");
check("inbox cleared after resolve", JSON.parse(session.conflicts()).length === 0);

// 4. resolve with nothing pending is a clean no-op.
const noop = JSON.parse(session.resolve("PreferLocal"));
check("resolve with an empty inbox is UP_TO_DATE", noop.status === "UP_TO_DATE");

// 5. The merge of versions agrees with the JVM on every merge of its corpus.
const corpus = JSON.parse(
  readFileSync(new URL("../../vellum-client-web/parity/versions/merges.json", import.meta.url), "utf8"),
);
check("the corpus of version merges asks in some and not in others",
  corpus.merges.some((m) => m.decisions > 0) && corpus.merges.some((m) => m.decisions === 0));
const differing = corpus.merges.flatMap((m, i) => {
  const s = bundle.openSession(JSON.stringify(m.base), "versions", "v0");
  s.useSchema(JSON.stringify(corpus.schema));
  s.recordAll(JSON.stringify(m.local));
  const got = JSON.parse(s.applyIncoming(JSON.stringify(m.incoming), m.policy, "v1"));
  const same =
    got.status === "MERGED" &&
    got.decisionCount === m.decisions &&
    JSON.stringify(got.mergedProject) === JSON.stringify(m.project) &&
    JSON.stringify(got.mergedPending) === JSON.stringify(m.pending);
  return same ? [] : [i];
});
check(`${corpus.merges.length} merges of versions agree with the JVM (differing: ${differing.join(", ") || "none"})`,
  differing.length === 0);

console.log("=== conflict/resolve parity ===");
let failed = 0;
for (const [name, ok] of checks) {
  console.log(`${ok ? "PASS" : "FAIL"}  ${name}`);
  if (!ok) failed++;
}
console.log(
  failed === 0
    ? `\nconflict/resolve parity: ${checks.length}/${checks.length} pass — the transpiled engine surfaced the hard\n` +
        "conflict, reported the decision inbox, and resolved it under a policy ✓"
    : `\nFAILED (${failed}/${checks.length})`,
);
process.exit(failed === 0 ? 0 : 1);
