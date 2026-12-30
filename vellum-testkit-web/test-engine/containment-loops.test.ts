import { describe, expect, it } from "vitest";
import { MemoryVellumServer, openTestWorkspace } from "../src/index.js";
import { LIBRARY_SCHEMA, engine, library, reparent } from "./support.js";

/**
 * Two users each move one item under the other: Ada puts i1 under i2, Bob, offline, i2 under i1. Each move is legal in
 * its author's workspace; the merge is what composes the loop, and a plain project knows no containment to stop it.
 * The workspace hands its merges the project's conformance schema, which says `Item.children` contains, so Bob's merge
 * decides between the two moves, as the desktop's does. His default policy prefers his own, and Ada's item goes back.
 */
describe("a merge told the project's schema", () => {
  /** Which items sit inside themselves, following `children` and `items` from each element up. */
  const loops = (project: unknown): string[] => {
    const elements = (project as { elements: Array<{ id: string; references?: Record<string, string[]> }> }).elements;
    const parent = new Map<string, string>();
    for (const e of elements) for (const f of ["items", "children"]) for (const c of e.references?.[f] ?? []) parent.set(c, e.id);
    return elements.filter((e) => {
      const seen = new Set<string>();
      for (let at: string | undefined = parent.get(e.id); at !== undefined; at = parent.get(at)) {
        if (at === e.id) return true;
        if (seen.has(at)) return false;
        seen.add(at);
      }
      return false;
    }).map((e) => e.id);
  };

  const run = async (schema: unknown | undefined) => {
    const server = new MemoryVellumServer({ engine: engine() });
    server.seedProject("proj", library(), schema === undefined ? {} : { schema });
    const ada = await openTestWorkspace({ engine: engine(), server });
    const bob = await openTestWorkspace({ engine: engine(), server });
    await ada.facade.edit([reparent("i1", "lib", "items", 1, "i2", "children")]);
    await bob.facade.edit([reparent("i2", "lib", "items", 2, "i1", "children")]);
    expect((await ada.facade.commitWithRebase("ada")).phase).toBe("commit");
    const second = await bob.facade.commitWithRebase("bob");
    return { server, bob, second };
  };

  it("keeps one of two moves that would close a loop: here the second user's, as the policy says", async () => {
    const { server, bob, second } = await run(LIBRARY_SCHEMA);
    expect(second.phase === "commit" ? second.commit.status : second.phase).toBe("COMMITTED");
    const head = server.state("proj") as { elements: Array<{ id: string; references?: Record<string, string[]> }> };
    expect(loops(head)).toEqual([]);
    expect(head.elements.find((e) => e.id === "i1")!.references!.children).toEqual(["i2"]);
    expect(head.elements.find((e) => e.id === "lib")!.references!.items).toContain("i1");
    expect(await bob.facade.hasPending()).toBe(false);
  });

  it("is backed by the server: a loop written by hand is refused under either conformance mode", async () => {
    for (const conformance of ["record", "refuse"] as const) {
      const server = new MemoryVellumServer({ engine: engine(), conformance });
      server.seedProject("proj", library(), { schema: LIBRARY_SCHEMA });
      const ws = await openTestWorkspace({ engine: engine(), server });
      await ws.facade.edit([
        reparent("i1", "lib", "items", 1, "i2", "children"),
        reparent("i2", "lib", "items", 1, "i1", "children"),
      ]);
      await expect(ws.facade.commit("a loop in one batch"), conformance).rejects.toThrow(/containment loop/);
      expect(loops(server.state("proj"))).toEqual([]);
    }
  });

  it("composes the loop, as before, for a project shared without a schema", async () => {
    const { server } = await run(undefined);
    expect(loops(server.state("proj")).sort()).toEqual(["i1", "i2"]);
  });
});
