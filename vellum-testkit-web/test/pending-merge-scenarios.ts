import { describe, expect, it } from "vitest";
import { MemoryVellumServer } from "../src/memory-server.js";
import { attribute, edit, project } from "../src/model.js";
import { openTestWorkspace, type TestWorkspace } from "../src/workspace.js";
import type { EngineBundle } from "../src/index.js";

/**
 * A merge that is looked at before it is committed (`WorkspaceFacade.mergeBranch`), on whichever engine it is given: the
 * stand-in, which an app's tests use, and the real one, must answer these alike. The Java workspace is held to the same
 * cases by `AWorkspaceWorksOnAnyBranchTest`.
 */
export function pendingMergeScenarios(name: string, engine?: () => EngineBundle): void {
  const open = async () => {
    const server = engine ? new MemoryVellumServer({ engine: engine() }) : new MemoryVellumServer();
    const options = engine ? { engine: engine(), server } : { server };
    const trunk = await openTestWorkspace({ ...options, initial: project({ a: { name: "Ann" }, b: { name: "Bob" } }) });
    await trunk.facade.createBranch("draft");
    const draft = await openTestWorkspace({ ...options, branch: "draft" });
    return { server, trunk, draft };
  };
  const rename = async (ws: TestWorkspace, id: string, to: string) =>
    ws.facade.edit([edit(await ws.facade.project(), id, "name", to)]);
  const commit = async (ws: TestWorkspace, message = "edit") => {
    const done = await ws.facade.commitWithRebase(message, "AbortOnHardConflict");
    if (done.phase !== "commit") throw new Error("not committed");
    return done.commit.version;
  };
  const names = async (ws: TestWorkspace) => {
    const state = await ws.facade.project();
    return [attribute(state, "a", "name"), attribute(state, "b", "name")];
  };

  describe(name, () => {
    it("leaves the merge pending, and the commit records it", async () => {
      const { server, trunk, draft } = await open();
      await rename(draft, "a", "Eve");
      const merged = await commit(draft);
      await rename(trunk, "b", "Tom");
      const before = await commit(trunk);

      expect(await trunk.facade.conflictsWithBranch("draft")).toMatchObject({ status: "MERGED" });
      expect(await names(trunk)).toEqual(["Ann", "Tom"]); // asking changes nothing
      expect(await trunk.facade.mergedFrom()).toBeNull();

      const outcome = await trunk.facade.mergeBranch("draft", { withChanges: true });
      expect(outcome).toMatchObject({ status: "MERGED", from: "draft", mergedFrom: merged });
      expect((outcome.changes!.elements as Array<{ id: string }>).map((e) => e.id)).toEqual(["a"]);
      expect(await names(trunk)).toEqual(["Eve", "Tom"]);
      expect(server.head(trunk.projectId)).toBe(before); // nothing is committed
      expect(await trunk.facade.mergedFrom()).toBe(merged);

      await rename(trunk, "a", "Eva"); // and it can be edited first
      await commit(trunk, "merge draft");
      expect(server.version(trunk.projectId, server.head(trunk.projectId)).mergedFrom).toBe(merged);
      expect(await trunk.facade.mergedFrom()).toBeNull();
      expect(await trunk.facade.hasPending()).toBe(false);
      expect(attribute(server.state(trunk.projectId), "a", "name")).toBe("Eva");
    });

    it("merges beside uncommitted edits, and a revert discards both", async () => {
      const { trunk, draft } = await open();
      await rename(draft, "a", "Eve");
      await commit(draft);
      await rename(trunk, "b", "Tom");
      await trunk.facade.mergeBranch("draft");
      expect(await names(trunk)).toEqual(["Eve", "Tom"]);
      await trunk.facade.revert();
      expect(await names(trunk)).toEqual(["Ann", "Bob"]);
      expect(await trunk.facade.mergedFrom()).toBeNull();
      expect(await trunk.facade.mergeBranch("draft")).toMatchObject({ status: "MERGED" }); // it can be merged later
    });

    it("keeps a waiting merge across a reload, with the version it merges", async () => {
      const { server, trunk, draft } = await open();
      await rename(draft, "a", "Eve");
      const merged = await commit(draft);
      await trunk.facade.mergeBranch("draft");
      const reloaded = await trunk.reopen();
      expect(await names(reloaded)).toEqual(["Eve", "Bob"]);
      expect(await reloaded.facade.mergedFrom()).toBe(merged);
      await commit(reloaded, "merge draft");
      expect(server.version(trunk.projectId, server.head(trunk.projectId)).mergedFrom).toBe(merged);
    });

    it("stops at a conflict, where local is this branch, and takes a person's answers", async () => {
      const { trunk, draft } = await open();
      await rename(draft, "a", "Eve");
      await rename(draft, "b", "Eva");
      await commit(draft);
      await rename(trunk, "a", "Tom");
      await commit(trunk);
      await rename(trunk, "b", "Tim"); // not committed

      const stopped = await trunk.facade.mergeBranch("draft");
      if (stopped.status !== "ABORTED") throw new Error(stopped.status);
      const values = (side: unknown[]) => side.map((op) => (op as { newValue: { v: string } }).newValue.v);
      expect(stopped.conflicts.flatMap((c) => values(c.local)).sort()).toEqual(["Tim", "Tom"]);
      expect(stopped.conflicts.flatMap((c) => values(c.incoming)).sort()).toEqual(["Eva", "Eve"]);
      expect(await names(trunk)).toEqual(["Tom", "Tim"]);
      expect(await trunk.facade.mergedFrom()).toBeNull();

      await trunk.facade.mergeBranch("draft", { keepingTheirs: ["b"] });
      expect(await names(trunk)).toEqual(["Tom", "Eva"]);
    });

    it("merges again, either way, only what is new", async () => {
      const { server, trunk, draft } = await open();
      await rename(draft, "a", "Eve");
      await commit(draft);
      await rename(trunk, "a", "Tom");
      await commit(trunk);
      await trunk.facade.mergeBranch("draft", { policy: "PreferLocal" }); // brings nothing, and is recorded all the same
      expect(await trunk.facade.hasPending()).toBe(true);
      await commit(trunk, "keep Tom");
      expect(server.version(trunk.projectId, server.head(trunk.projectId)).mergedFrom).not.toBeNull();
      expect(await trunk.facade.mergeBranch("draft")).toMatchObject({ status: "UP_TO_DATE" });

      // Back into draft: Tom was chosen over Eve already, so this is no conflict.
      expect(await draft.facade.mergeBranch("trunk")).toMatchObject({ status: "MERGED" });
      expect(await names(draft)).toEqual(["Tom", "Bob"]);
      await rename(draft, "b", "Eva");
      await commit(draft, "merge trunk");
      expect(await trunk.facade.mergeBranch("draft")).toMatchObject({ status: "MERGED" });
      expect(await names(trunk)).toEqual(["Tom", "Eva"]);
    });

    it("waits with one merge at a time, and refuses its own branch", async () => {
      const { trunk, draft, server } = await open();
      await trunk.facade.createBranch("other");
      server.commitAs(trunk.projectId, [edit(server.stateOf(trunk.projectId, "other"), "b", "name", "Oto")], "other", "o", "other");
      await rename(draft, "a", "Eve");
      await commit(draft);
      await trunk.facade.mergeBranch("draft");
      await expect(trunk.facade.mergeBranch("other")).rejects.toThrow(/waits to be committed/);
      await expect(trunk.facade.mergeBranch("trunk")).rejects.toThrow(/is on trunk already/);
      await commit(trunk);
      await trunk.facade.mergeBranch("other");
      expect(await names(trunk)).toEqual(["Eve", "Oto"]);
    });
  });
}
