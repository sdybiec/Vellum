import { describe, expect, it } from "vitest";
import { ValidationError } from "@emf-vellum/client";
import { MemoryVellumServer, conformanceProblems, expectWellFormed, openTestWorkspace } from "../src/index.js";
import { LIBRARY_SCHEMA, addRef, engine, library, setAttr, setRef } from "./support.js";

/**
 * A governed in-memory server refuses what a governed real server refuses, by running the server's own rules through
 * the real engine — so an app's test fails where production would, and for the same stated reason.
 */
describe("a governed MemoryVellumServer", () => {
  const governed = (conformance: "record" | "refuse") =>
    openTestWorkspace({ engine: engine(), initial: library(), schema: LIBRARY_SCHEMA, conformance });

  it("refuses half of a two-way reference when set to refuse, and leaves head and the pending edit as they were", async () => {
    const ws = await governed("refuse");
    const headBefore = ws.server.head(ws.projectId);
    await ws.facade.edit([setRef("i0", "mentor", "i1")]); // i1.mentees never hears of it
    await expect(ws.facade.commit("half a pair")).rejects.toThrow(ValidationError);
    await expect(ws.facade.commit("half a pair")).rejects.toThrow(/half-pair.*i0\.mentor/s);
    expect(ws.server.head(ws.projectId)).toBe(headBefore);
    expect(await ws.facade.hasPending()).toBe(true);
  });

  it("accepts and records the same commit under the default policy, as the real server does", async () => {
    const ws = await governed("record");
    await ws.facade.edit([setRef("i0", "mentor", "i1")]);
    await ws.facade.commit("half a pair");
    expect(ws.server.flagged).toHaveLength(1);
    expect(ws.server.flagged[0]!.violations.map((v) => v.code)).toEqual(["half-pair"]);
  });

  it("accepts both ends written together, and records nothing", async () => {
    const ws = await governed("refuse");
    await ws.facade.edit([setRef("i0", "mentor", "i1"), addRef("i1", "mentees", "i0")]);
    await ws.facade.commit("a whole pair");
    expect(ws.server.flagged).toEqual([]);
    expectWellFormed(ws.server.state(ws.projectId), { what: "head", engine: engine(), schema: LIBRARY_SCHEMA });
  });

  it("refuses a write to a derived feature under either policy", async () => {
    for (const policy of ["record", "refuse"] as const) {
      const ws = await governed(policy);
      await ws.facade.edit([setAttr("lib", "count", "3")]);
      await expect(ws.facade.commit("write a derived feature")).rejects.toThrow(/unstored-feature.*lib\.count/s);
      expect(ws.server.flagged).toEqual([]);
    }
  });

  it("judges the other user's commit too: commitAs cannot plant what a real server would refuse", async () => {
    const ws = await governed("refuse");
    expect(() => ws.server.commitAs(ws.projectId, [setRef("i0", "mentor", "i1")])).toThrow(ValidationError);
  });

  it("refuses a duplicate key the commit introduces, and records one it found", async () => {
    const schema = structuredClone(LIBRARY_SCHEMA) as typeof LIBRARY_SCHEMA;
    (schema.c[0]!.f[1] as Record<string, unknown>).ek = ["title"]; // a library's items are told apart by title
    const initial = library();
    initial.elements[2]!.attributes = { title: { k: "s", v: "zero" } }; // i1 shares i0's title before anyone commits
    const ws = await openTestWorkspace({ engine: engine(), initial, schema, conformance: "refuse" });

    await ws.facade.edit([setAttr("i0", "title", "zero", "zero"), setAttr("i2", "title", "deux", "two")]);
    await ws.facade.commit("work beside an old duplicate");
    expect(ws.server.flagged.map((f) => f.violations.map((v) => v.code))).toEqual([["duplicate-key"]]);

    await ws.facade.edit([setAttr("i2", "title", "zero", "deux")]);
    await expect(ws.facade.commit("a third of the same title")).rejects.toThrow(/duplicate-key.*'i0', 'i1', 'i2'/s);
  });

  it("needs the real engine to govern a project", () => {
    const server = new MemoryVellumServer();
    server.seedProject("proj", library());
    expect(() => server.govern("proj", LIBRARY_SCHEMA)).toThrow(/needs the real engine/);
  });

  it("reports a broken model through the server's own validator", () => {
    const broken = library();
    broken.elements[1]!.references = { mentor: ["i1"] };
    expect(conformanceProblems(engine(), broken, LIBRARY_SCHEMA)).toEqual([
      expect.stringMatching(/^\[half-pair\] i0\.mentor: /),
    ]);
    expect(() => expectWellFormed(broken, { what: "head", engine: engine(), schema: LIBRARY_SCHEMA }))
      .toThrow(/head is not well-formed \(1 problem\(s\)\)/);
  });
});
