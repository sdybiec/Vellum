import { describe, expect, it } from "vitest";
import { MemoryVellumServer, openTestWorkspace } from "../src/index.js";
import { LIBRARY_SCHEMA, engine, library, setAttr } from "./support.js";

/**
 * Two users each give an item the same title, on a project whose metamodel says a library's items are told apart by title
 * (`eKeys`). Each edit is legal alone, and the two are on different items, so only the merged state shows the duplicate.
 * The workspace hands its merges the project's schema, so Bob is asked, as a desktop user is; without the schema nothing
 * in the browser knows about keys and both edits land.
 */
describe("a merge told which lists have keys", () => {
  const KEYED = structuredClone(LIBRARY_SCHEMA);
  (KEYED.c[0]!.f[1] as Record<string, unknown>).ek = ["title"];

  const bobAfterAda = async (schema: unknown) => {
    const server = new MemoryVellumServer({ engine: engine(), conformance: "refuse" });
    server.seedProject("proj", library(), { schema });
    const ada = await openTestWorkspace({ engine: engine(), server });
    const bob = await openTestWorkspace({ engine: engine(), server });
    await ada.facade.edit([setAttr("i0", "title", "Emma", "zero")]);
    await ada.facade.commit("ada");
    await bob.facade.edit([setAttr("i1", "title", "Emma", "one")]);
    return { server, bob };
  };
  const titles = (project: unknown) => (project as { elements: Array<{ id: string; attributes: Record<string, { v: string }> }> })
    .elements.filter((e) => e.id.startsWith("i")).map((e) => e.attributes.title!.v);

  it("asks the second user, and changes nothing until they answer", async () => {
    const { bob } = await bobAfterAda(KEYED);
    const update = await bob.facade.update("AbortOnHardConflict");
    expect(update.status).toBe("ABORTED");
    expect(titles(await bob.facade.project())).toEqual(["zero", "Emma", "two"]);
    expect(await bob.facade.hasPending()).toBe(true);
  });

  it("leaves one Emma when they take the other user's edit", async () => {
    const { server, bob } = await bobAfterAda(KEYED);
    await bob.facade.update("PreferIncoming");
    expect(titles(await bob.facade.project())).toEqual(["Emma", "one", "two"]);
    expect(await bob.facade.hasPending()).toBe(false);
    expect(server.flagged).toEqual([]);
  });

  it("lands both, as before, where the metamodel declares no keys", async () => {
    const { server, bob } = await bobAfterAda(LIBRARY_SCHEMA);
    expect((await bob.facade.commitWithRebase("bob")).phase).toBe("commit");
    expect(titles(server.state("proj"))).toEqual(["Emma", "Emma", "two"]);
  });
});
