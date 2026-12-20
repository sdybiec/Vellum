import { beforeAll, describe, expect, it } from "vitest";
import type { EObject, EPackage } from "@emf-sapwood/core";
import { conformanceProblems, structuralProblems } from "@emf-vellum/testkit";
import { PROJECT, SCHEMA, containmentLoops, engine, metamodel, server, sync, user } from "./support.js";

/**
 * ADR 0022, phase 1. The browser equivalents of `PlainModelClientsNeedTheSchemaTest`'s three gated cases, plus the
 * write to a derived feature. Each user edits a Sapwood model through Sapwood's API, the recorder turns what Sapwood
 * reports into Vellum operations, and a testkit workspace on the real engine syncs them with a server that refuses any
 * commit its metamodel rejects. **No operation in this file is written by hand** except in the controls, which write
 * the same edit as an app does today, to show each case would fail without the model.
 *
 * The gate, from the ADR: a whole pair from one `eSet`, one entry from two users' same add, no loop, and no operation
 * for a write to a derived feature. If they do not pass, the record is withdrawn rather than patched.
 */

let pkg: EPackage;
beforeAll(async () => {
  pkg = await metamodel();
});

/** Everything wrong with `project` by the testkit's structural rules and the server's own validator. */
const problems = (project: unknown) => [
  ...structuralProblems(project, { singleValued: ["mentor"], uniqueFeatureMapMembers: ["held"] }),
  ...conformanceProblems(engine(), project, SCHEMA),
];

describe("ADR 0022 phase 1: what a Sapwood model records", () => {
  // Failed when the spike first ran, and was kept as `it.fails` until it passed: the loop is made by the merge, in the
  // engine, on the plain model, which never asks the Sapwood model anything, so no recorder could prevent it (ADR
  // 0022, As run). It passes since the workspace hands its merges the project's schema, which says which features
  // contain: B's move would close the loop, so the merge drops it, as the desktop's merge on a live model does.
  it("1. two users move one item under the other: head holds no containment loop", async () => {
    const backend = await server(pkg);
    const a = await user(pkg, backend);
    const b = await user(pkg, backend);
    a.model.list(a.model.items.i2!, "children").add(a.model.items.i1!); // i1 into i2, as an editor's drag does
    b.model.list(b.model.items.i1!, "children").add(b.model.items.i2!); // i2 into i1, offline at the same time
    const aOps = await a.record();
    const bOps = await b.record();
    expect(aOps.map((op) => (op as { op: string }).op)).toEqual(["reparent"]);
    expect(bOps.map((op) => (op as { op: string }).op)).toEqual(["reparent"]);
    expect([a.model.recorder.unhandled, b.model.recorder.unhandled]).toEqual([[], []]);

    expect(await sync(a.ws)).toBe("COMMITTED");
    const second = await sync(b.ws);
    const head = backend.state(PROJECT);
    expect(second).toBe("NOTHING_TO_COMMIT"); // B's only edit was the move, and the merge dropped it
    expect(containmentLoops(head)).toEqual([]);
  });

  it("2. two users hold the same item in a unique feature-map member: it is held once, and both syncs land", async () => {
    const backend = await server(pkg);
    const a = await user(pkg, backend);
    const b = await user(pkg, backend);
    a.model.member(a.model.lib, "mixed", "held").add(a.model.items.i0!);
    b.model.member(b.model.lib, "mixed", "held").add(b.model.items.i0!);
    const aOps = await a.record();
    await b.record();
    // The member's own notification is not recorded; the map's is, with the mark read from the member's declaration.
    expect(aOps).toEqual([
      { op: "featureMap", element: "lib", feature: "mixed", isAdd: true, index: 0, entryFeature: "held", entryValue: { ref: "i0" }, unique: true },
    ]);

    expect(await sync(a.ws)).toBe("COMMITTED");
    expect(["COMMITTED", "NOTHING_TO_COMMIT"]).toContain(await sync(b.ws));
    const head = backend.state(PROJECT) as { elements: Array<{ id: string; featureMaps?: Record<string, unknown[]> }> };
    expect(head.elements.find((e) => e.id === "lib")!.featureMaps!.mixed).toHaveLength(1);
    expect(problems(head)).toEqual([]);
  });

  it("3. one eSet of one end of a two-way reference lands as a whole pair", async () => {
    const backend = await server(pkg);
    const a = await user(pkg, backend);
    a.model.items.i0!.eSet(a.model.feature(a.model.items.i0!, "mentor"), a.model.items.i1!);
    const ops = await a.record();
    // Sapwood reports both ends, the far end first, as Java EMF does; both are recorded, and the plain model applies
    // each end it is given.
    expect(ops).toEqual([
      { op: "multiRef", element: "i1", feature: "mentees", bidirectional: true, opposite: "mentor", isAdd: true, index: 0, values: ["i0"], unique: true },
      { op: "singleRef", element: "i0", feature: "mentor", bidirectional: true, opposite: "mentees", oldValue: null, newValue: "i1" },
    ]);

    expect(await sync(a.ws)).toBe("COMMITTED");
    const head = backend.state(PROJECT) as { elements: Array<{ id: string; references?: Record<string, string[]> }> };
    expect(head.elements.find((e) => e.id === "i0")!.references!.mentor).toEqual(["i1"]);
    expect(head.elements.find((e) => e.id === "i1")!.references!.mentees).toEqual(["i0"]);
    expect(problems(head)).toEqual([]);
  });

  it("3b. moving one end to a new partner releases the old partner's end too", async () => {
    // EMF's inverse handling: setting i0.mentor from i1 to i2 removes i0 from i1.mentees. The plain model cannot.
    const backend = await server(pkg);
    const a = await user(pkg, backend);
    const mentor = a.model.feature(a.model.items.i0!, "mentor");
    a.model.items.i0!.eSet(mentor, a.model.items.i1!);
    await a.record();
    expect(await sync(a.ws)).toBe("COMMITTED");
    a.model.items.i0!.eSet(mentor, a.model.items.i2!);
    await a.record();
    expect(await sync(a.ws)).toBe("COMMITTED");
    const head = backend.state(PROJECT) as { elements: Array<{ id: string; references?: Record<string, string[]> }> };
    expect(head.elements.find((e) => e.id === "i1")!.references?.mentees ?? []).toEqual([]);
    expect(head.elements.find((e) => e.id === "i2")!.references!.mentees).toEqual(["i0"]);
    expect(problems(head)).toEqual([]);
  });

  it("4. a write to a derived feature produces no operation at all", async () => {
    const backend = await server(pkg);
    const a = await user(pkg, backend);
    const lib = a.model.lib as EObject;
    lib.eSet(a.model.feature(lib, "count"), 3); // Sapwood stores an uncomputed derived feature and notifies
    expect(lib.eGet(a.model.feature(lib, "count"))).toBe(3);
    expect(await a.record()).toEqual([]);
    expect(a.model.recorder.skipped).toEqual(["Library.count"]);
    expect(await sync(a.ws)).toBe("NOTHING_TO_COMMIT");
  });
});

describe("the controls: the same edits written as an app writes them today", () => {
  it("2. without the unique mark, the second user's sync is refused", async () => {
    const backend = await server(pkg);
    const a = await user(pkg, backend);
    const b = await user(pkg, backend);
    const add = { op: "featureMap", element: "lib", feature: "mixed", isAdd: true, index: 0, entryFeature: "held", entryValue: { ref: "i0" } };
    await a.ws.facade.edit([add]);
    await b.ws.facade.edit([add]);
    expect(await sync(a.ws)).toBe("COMMITTED");
    expect(await sync(b.ws)).toMatch(/^refused: /);
  });

  it("3. one end only is refused as half a pair", async () => {
    const backend = await server(pkg);
    const a = await user(pkg, backend);
    await a.ws.facade.edit([
      { op: "singleRef", element: "i0", feature: "mentor", bidirectional: true, opposite: "mentees", oldValue: null, newValue: "i1" },
    ]);
    expect(await sync(a.ws)).toMatch(/^refused: .*mentees/);
  });

  it("4. the derived feature written by hand is refused", async () => {
    const backend = await server(pkg);
    const a = await user(pkg, backend);
    await a.ws.facade.edit([{ op: "attribute", element: "lib", feature: "count", oldValue: null, newValue: { k: "i", v: 3 } }]);
    expect(await sync(a.ws)).toMatch(/^refused: .*count/);
  });
});
