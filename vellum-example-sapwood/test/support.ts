import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { create, type EClass, type EList, type EObject, type EPackage, type Resource } from "@emf-sapwood/core";
import { emptyResource, loadMetamodel } from "../src/metamodel";

/** The `.ecore` the binding's own tests use: a Library of Items, with a derived feature and a two-way reference. */
// Read from the package root (vitest runs there): under jsdom, import.meta.url is not a file: URL.
export const ECORE = new Uint8Array(readFileSync(resolve("test/library.ecore")));

/** A library `lib` holding items i0 and i1, titled "zero" and "one". */
export async function library(): Promise<{ pkg: EPackage; resource: Resource; cls: (name: string) => EClass }> {
  const pkg = await loadMetamodel(ECORE);
  const cls = (name: string) => pkg.getEClassifier(name) as EClass;
  const resource = emptyResource(pkg);
  const lib = create(cls("Library"));
  resource.contents.add(lib);
  resource.setID(lib, "lib");
  for (const [id, title] of [["i0", "zero"], ["i1", "one"]] as const) {
    const item = create(cls("Item"));
    item.eSet(cls("Item").getEStructuralFeature("title")!, title);
    (lib.eGet(cls("Library").getEStructuralFeature("items")!) as EList<EObject>).add(item);
    resource.setID(item, id);
  }
  return { pkg, resource, cls };
}
