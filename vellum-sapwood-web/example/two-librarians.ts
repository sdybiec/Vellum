import { create, type EClass, type EList, type EObject, type EPackage, type Resource } from "@emf-sapwood/core";
import { MemoryVellumServer, openTestWorkspace, type EngineBundle } from "@emf-vellum/testkit";
import { SapwoodBinding } from "../src/index.js";

/**
 * Two librarians, one library: an app whose model is a Sapwood resource, synced through Vellum.
 *
 * It is written as an app would be. The only stand-ins are where the workspaces come from — an in-memory server and
 * testkit workspaces here, where an app opens a `WorkspaceFacade` from `@emf-vellum/client` against its Vellum server — and
 * the metamodel, which an app loads from its `.ecore` (or gets from generated classes) and passes in.
 *
 * Returns what happened, one line a step, so `two-librarians.test.ts` can check the story and print it.
 */
export async function twoLibrarians(options: {
  pkg: EPackage;
  engine: EngineBundle;
  schema: unknown;
  newResource: () => Resource;
  seed: unknown;
}): Promise<string[]> {
  const { pkg, engine, schema, newResource, seed } = options;
  const story: string[] = [];
  const server = new MemoryVellumServer({ engine, conformance: "refuse" });
  server.seedProject("library", seed as never, { schema });

  // Each librarian: a workspace, and a binding that fills an empty Sapwood resource from it.
  const open = async () => {
    const workspace = await openTestWorkspace({ projectId: "library", server, engine });
    return SapwoodBinding.open(newResource(), pkg, workspace.facade);
  };
  const ana = await open();
  const bob = await open();

  // Plain Sapwood from here on: the app's own code, with no Vellum in it.
  const Item = pkg.getEClassifier("Item") as EClass;
  const f = (o: EObject, name: string) => o.eClass().getEStructuralFeature(name)!;
  const items = (lib: EObject) => lib.eGet(f(lib, "items")) as EList<EObject>;
  const title = (o: EObject) => o.eGet(f(o, "title")) as string | null;
  const library = (b: SapwoodBinding) => b.resource.contents.get(0)!;

  const dune = create(Item);
  dune.eSet(f(dune, "title"), "Dune");
  items(library(ana)).add(dune);
  const out = await ana.sync("Ana catalogues Dune");
  story.push(`Ana adds "Dune": update ${out.update}, commit ${out.commit}`);

  // Bob was offline: he retitles an item Ana also touches next, and makes one of his own.
  const bobsFirst = items(library(bob)).get(0);
  bobsFirst.eSet(f(bobsFirst, "title"), "Neuromancer");
  const anasFirst = items(library(ana)).get(0);
  anasFirst.eSet(f(anasFirst, "title"), "Hyperion");
  await ana.sync("Ana retitles the first item");
  story.push(`Ana retitles the first item "Hyperion" and syncs`);

  const bobOut = await bob.sync("Bob retitles the first item");
  story.push(`Bob retitles it "Neuromancer" offline, then syncs: update ${bobOut.update}, commit ${bobOut.commit}`);
  story.push(`Bob's library now has ${items(library(bob)).size} items, "Dune" among them: ${items(library(bob)).toArray().some((o) => title(o) === "Dune")}`);

  await ana.sync("Ana catches up");
  story.push(`Both read the first item as "${title(items(library(ana)).get(0))}" and "${title(items(library(bob)).get(0))}"`);
  return story;
}
