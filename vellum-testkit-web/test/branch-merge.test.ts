import { DEFAULT_BRANCH } from "@emf-vellum/client";
import { describe, expect, it } from "vitest";
import { openTestWorkspace } from "../src/workspace.js";
import { MemoryVellumServer } from "../src/memory-server.js";
import { attribute, edit, project } from "../src/model.js";

/**
 * Branch and merge through the testkit (spec §6; the Java tour's scene 13).
 *
 * What an app developer needs to be able to test here is not "does merging work" — the merge algebra is proven by the
 * parity corpus and the torture tiers — but the two things their own code gets wrong: **that the merge carries only
 * work done since the fork**, and **that it lands as a merge commit with a second parent**, so the history view they
 * built draws the real graph rather than a straight line with edits appearing from nowhere.
 */

async function twoBranches() {
  const server = new MemoryVellumServer();
  const trunk = await openTestWorkspace({
    server,
    initial: project({ book: { title: "Foundation", subtitle: "" } }),
  });
  const fork = await trunk.facade.baseVersion();
  server.seedBranch(trunk.projectId, "second-edition", fork);
  return { server, trunk, fork };
}

describe("branches in a test workspace", () => {
  it("creates a branch at the workspace's current base and lists it", async () => {
    const server = new MemoryVellumServer();
    const ws = await openTestWorkspace({ server, initial: project({ book: { title: "Foundation" } }) });

    const created = await ws.facade.createBranch("second-edition");

    expect(created.head).toBe(await ws.facade.baseVersion()); // a new branch starts at the fork point
    expect((await ws.facade.branches()).map((b) => b.name).sort()).toEqual(
      [DEFAULT_BRANCH, "second-edition"].sort(),
    );
  });

  it("a branch's commits do not move the branch it forked from", async () => {
    const { server, trunk, fork } = await twoBranches();

    server.commitAs(trunk.projectId, [edit(server.state(trunk.projectId), "book", "subtitle", "the second edition")],
      "branch work", "editor", "second-edition");

    expect(server.head(trunk.projectId, DEFAULT_BRANCH)).toBe(fork); // trunk is where it was
    expect(server.head(trunk.projectId, "second-edition")).not.toBe(fork);
    expect(attribute(server.stateOf(trunk.projectId, DEFAULT_BRANCH), "book", "subtitle")).toBe("");
  });

  it("merges the branch's work into trunk as one merge commit with a second parent", async () => {
    const { server, trunk } = await twoBranches();
    // Diverge: trunk retitles, the branch subtitles.
    server.commitAs(trunk.projectId, [edit(server.state(trunk.projectId), "book", "title", "Foundation (trunk ed.)")],
      "trunk work", "ada", DEFAULT_BRANCH);
    const theirHead = server.commitAs(
      trunk.projectId,
      [edit(server.stateOf(trunk.projectId, "second-edition"), "book", "subtitle", "the second edition")],
      "branch work",
      "editor",
      "second-edition",
    );
    await trunk.facade.update(); // catch this workspace up to its own branch head

    const outcome = await trunk.facade.mergeFrom("second-edition");

    expect(outcome.status).toBe("MERGED");
    // The graph is the assertion that matters: the landed version names the branch tip as its second parent.
    const landed = server.version(trunk.projectId, server.head(trunk.projectId, DEFAULT_BRANCH));
    expect(landed.mergedFrom).toBe(theirHead);
    expect(landed.branch).toBe(DEFAULT_BRANCH);
    // The state moved too — merging that recorded only an edge would satisfy every graph assertion above.
    expect(attribute(server.stateOf(trunk.projectId, DEFAULT_BRANCH), "book", "subtitle")).toBe("the second edition");
    expect(attribute(server.stateOf(trunk.projectId, DEFAULT_BRANCH), "book", "title")).toBe("Foundation (trunk ed.)");
    // …and the branch that was merged in is untouched.
    expect(server.head(trunk.projectId, "second-edition")).toBe(theirHead);
    expect(attribute(server.stateOf(trunk.projectId, "second-edition"), "book", "title")).toBe("Foundation");
  });

  it("an ordinary commit has no second parent", async () => {
    // The negative half: without this, a history view cannot tell a merge from a commit, and every commit would draw
    // as a merge the moment the field was set unconditionally.
    const server = new MemoryVellumServer();
    const ws = await openTestWorkspace({ server, initial: project({ book: { title: "Foundation" } }) });
    await ws.facade.edit([edit(await ws.facade.project(), "book", "title", "Foundation II")]);
    await ws.facade.commitWithRebase("an ordinary edit");

    expect(server.version(ws.projectId, server.head(ws.projectId)).mergedFrom).toBeNull();
  });

  it("refuses to merge over uncommitted work, and leaves it intact", async () => {
    const { server, trunk } = await twoBranches();
    server.commitAs(trunk.projectId, [edit(server.stateOf(trunk.projectId, "second-edition"), "book", "subtitle", "theirs")],
      "branch work", "editor", "second-edition");
    await trunk.facade.edit([edit(await trunk.facade.project(), "book", "title", "not yet pushed")]);

    await expect(trunk.facade.mergeFrom("second-edition")).rejects.toThrow(/uncommitted local edits/);

    expect(await trunk.facade.hasPending()).toBe(true);
    expect(attribute(await trunk.facade.project(), "book", "title")).toBe("not yet pushed");
  });

  it("survives a reload mid-branch: the workspace reopens on its own branch", async () => {
    const { server, trunk } = await twoBranches();
    server.commitAs(trunk.projectId, [edit(server.state(trunk.projectId), "book", "title", "trunk moved")],
      "trunk work", "ada", DEFAULT_BRANCH);

    const reloaded = await trunk.reopen();
    await reloaded.facade.update();

    expect(attribute(await reloaded.facade.project(), "book", "title")).toBe("trunk moved");
    expect((await reloaded.facade.branches()).map((b) => b.name)).toContain("second-edition");
  });
});
