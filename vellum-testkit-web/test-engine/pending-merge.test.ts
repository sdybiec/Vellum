import { describe, expect, it } from "vitest";
import { MemoryVellumServer, expectWellFormed, openTestWorkspace } from "../src/index.js";
import { pendingMergeScenarios } from "../test/pending-merge-scenarios.js";
import { LIBRARY_SCHEMA, addRef, engine, library, reparent, setAttr } from "./support.js";

pendingMergeScenarios("a merge before its commit, on the real engine", engine);

/** What the stand-in does not model: structure, brought in by a second merge from two states and not from commits. */
describe("merging back after a merge, on the real engine", () => {
  it("brings a move as a move, beside another user's edit of what moved", async () => {
    const server = new MemoryVellumServer({ engine: engine() });
    const trunk = await openTestWorkspace({ engine: engine(), server, initial: library(), schema: LIBRARY_SCHEMA });
    await trunk.facade.createBranch("draft");
    const draft = await openTestWorkspace({ engine: engine(), server, branch: "draft" });

    await draft.facade.edit([setAttr("i2", "title", "draft two", "two")]);
    await draft.facade.commit("draft");
    await trunk.facade.edit([reparent("i1", "lib", "items", 1, "i0", "children"), addRef("i0", "tags", "i2")]);
    await trunk.facade.commit("trunk");
    await trunk.facade.mergeBranch("draft");
    await trunk.facade.commit("merge draft");

    // The two last met in draft's version, which is not on trunk's own chain: trunk's work is found from the states.
    await draft.facade.edit([setAttr("i1", "title", "edited where it was", "one")]);
    expect(await draft.facade.mergeBranch("trunk")).toMatchObject({ status: "MERGED" });
    await draft.facade.commit("merge trunk");

    const head = server.stateOf(draft.projectId, "draft") as {
      elements: Array<{ id: string; attributes: { title?: { v: string } }; references?: Record<string, string[]> }>;
    };
    const at = (id: string) => head.elements.find((e) => e.id === id)!;
    expect(at("lib").references!.items).toEqual(["i0", "i2"]);
    expect(at("i0").references!.children).toEqual(["i1"]);
    expect(at("i0").references!.tags).toEqual(["i2"]);
    expect(at("i1").attributes.title!.v).toBe("edited where it was");
    expectWellFormed(head, { what: "draft" });
    expect(await draft.facade.project()).toEqual(head);
  });
});
