import { beforeAll, describe, expect, it } from "vitest";
import { MemoryURIHandler, ResourceSet, URI, create, type EClass, type EList, type EObject, type EPackage } from "@emf-sapwood/core";
import { ecoreFormat } from "@emf-sapwood/xmi";
import { VellumRecorder, differsFrom } from "../src/index.js";
import { emptyResource, find, librarian, metamodel, seedProject, server } from "./support.js";

/**
 * Several objects put in or taken out of a reference list at once, which Sapwood reports as one ADD_MANY or REMOVE_MANY:
 * each must reach the workspace and the other librarian as the same change made one object at a time does. A move is
 * one reparent for each object, and never a delete and a create.
 */

let pkg: EPackage;
beforeAll(async () => {
  pkg = await metamodel();
});

const list = (o: EObject, name: string) => o.eGet(o.eClass().getEStructuralFeature(name)!) as EList<EObject>;
const item = () => create(pkg.getEClassifier("Item") as EClass);
type Project = Parameters<typeof differsFrom>[1];
type Op = { op: string; child?: string; oldIndex?: number; newIndex?: number; isDelete?: boolean };

/** Two librarians of one library; `finish` records and syncs Ana's edits, and checks that both hold the server's head. */
async function library() {
  const backend = server(seedProject(pkg));
  const ana = await librarian(pkg, backend);
  const bob = await librarian(pkg, backend);
  const at = (id: string) => find(ana.binding, id);
  const ids = (o: EObject, name: string) => [...list(o, name)].map((each) => ana.binding.resource.getID(each));
  const finish = async () => {
    const ops = (await ana.binding.record()) as Op[];
    expect(differsFrom(ana.binding.resource, (await ana.ws.facade.project()) as Project)).toBeNull();
    expect((await ana.binding.sync("Ana's edits")).commit).toBe("COMMITTED");
    await bob.binding.update();
    const head = backend.state("library") as Project;
    expect(differsFrom(ana.binding.resource, head)).toBeNull();
    expect(differsFrom(bob.binding.resource, head)).toBeNull();
    return ops;
  };
  return { ana, at, ids, finish };
}

describe("bulk changes of reference lists", () => {
  it("moves several contained objects at once, as one reparent each", async () => {
    const { at, ids, finish } = await library();
    list(at("i1"), "children").addAll([at("i0"), at("i2")]);
    const ops = await finish();
    expect(ops.map(({ op, child, oldIndex, newIndex }) => [op, child, oldIndex, newIndex]))
      .toEqual([["reparent", "i0", 0, 0], ["reparent", "i2", 1, 1]]);
    expect(ids(at("lib"), "items")).toEqual(["i1"]);
  });

  it("moves objects that come from different lists, and creates the new one among them", async () => {
    const { at, ids, finish } = await library();
    list(at("i0"), "children").add(at("i1"));
    await finish();
    const [i1, i2, fresh] = [at("i1"), at("i2"), item()];
    list(i2, "children").add(item());
    await finish();
    const target = item();
    list(at("lib"), "items").add(target);
    await finish();
    list(target, "children").addAll([i1, fresh, i2]);
    const ops = await finish();
    expect(ops.filter(({ op }) => op === "reparent").map(({ child }) => child).sort()).toEqual(["i1", "i2"]);
    expect(ops.filter(({ op }) => op === "createDelete")).toHaveLength(1);
    expect(ids(target, "children")).toEqual(["i1", expect.any(String), "i2"]);
  });

  it("adds several new objects that refer to each other, and removes them again", async () => {
    const { at, finish } = await library();
    const [a, b, c] = [item(), item(), item()];
    list(a, "children").add(item());
    a.eSet("mentor", b);
    list(at("lib"), "items").addAllAt(1, [a, b, c]);
    await finish();
    // The first and the last of the list, so where one was depends on whether the other has gone.
    list(at("lib"), "items").removeAll([at("i0"), a, c]);
    const ops = await finish();
    expect(ops.filter(({ isDelete }) => isDelete)).toHaveLength(3);
    list(at("lib"), "items").clear();
    await finish();
  });

  it("adds, removes and clears references to several objects", async () => {
    const { at, ids, finish } = await library();
    list(at("i0"), "mentees").addAll([at("i0"), at("i1"), at("i2")]);
    await finish();
    expect(at("i2").eGet("mentor")).toBe(at("i0"));
    list(at("i0"), "mentees").removeAll([at("i0"), at("i2")]);
    await finish();
    expect(ids(at("i0"), "mentees")).toEqual(["i1"]);
    list(at("i0"), "mentees").addAll([at("i0"), at("i2")]);
    await finish();
    list(at("i0"), "mentees").clear();
    await finish();
    expect(at("i1").eIsSet("mentor")).toBe(false);
  });

  it("creates an object again that is moved out and in by separate changes", async () => {
    const { at, ids, finish } = await library();
    const [i0, i1] = [at("i0"), at("i1")];
    list(at("i2"), "children").addAll([i0, i1]);
    list(at("i2"), "children").clear();
    list(at("i2"), "children").addAll([i1, i0]);
    await finish();
    expect(ids(at("i2"), "children")).toEqual(["i1", "i0"]);
  });
});

/** A folder and the folder it is in: the child refers to its container, and that reference changes as it moves. */
const FOLDERS = `<?xml version="1.0" encoding="UTF-8"?>
<ecore:EPackage xmi:version="2.0" xmlns:xmi="http://www.omg.org/XMI" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
    xmlns:ecore="http://www.eclipse.org/emf/2002/Ecore" name="folders" nsURI="http://example.org/folders" nsPrefix="folders">
  <eClassifiers xsi:type="ecore:EClass" name="Folder">
    <eStructuralFeatures xsi:type="ecore:EReference" name="folders" upperBound="-1" eType="#//Folder"
        containment="true" eOpposite="#//Folder/in"/>
    <eStructuralFeatures xsi:type="ecore:EReference" name="in" eType="#//Folder" eOpposite="#//Folder/folders"/>
  </eClassifiers>
</ecore:EPackage>`;

describe("moves of objects that refer to their container", () => {
  it("never create them again, one at a time or several at once", async () => {
    const store = new MemoryURIHandler();
    await store.write(URI.createURI("mem:/folders.ecore"), new TextEncoder().encode(FOLDERS));
    const set = new ResourceSet();
    set.uriConverter.handlers.push(store);
    set.resourceFormats.register("ecore", ecoreFormat);
    const ecore = set.createResource("mem:/folders.ecore");
    await ecore.load();
    await set.resolveAll();
    const folders = ecore.contents.get(0) as unknown as EPackage;
    const folder = () => create(folders.getEClassifier("Folder") as EClass);
    const [root, from, to, a, b, c] = [folder(), folder(), folder(), folder(), folder(), folder()];
    list(root, "folders").addAll([from, to]);
    list(from, "folders").addAll([a, b, c]);
    const resource = emptyResource(folders);
    resource.contents.add(root);
    const recorder = VellumRecorder.on(resource);

    list(to, "folders").add(a);
    list(to, "folders").addAll([b, c]);

    const ops = recorder.take() as Op[];
    expect(recorder.unhandled).toEqual([]);
    expect(ops.filter(({ op }) => op === "reparent").map(({ child, newIndex }) => [child, newIndex]))
      .toEqual([a, b, c].map((each, i) => [resource.getID(each), i]));
    expect(ops.filter(({ op }) => op === "createDelete" || op === "multiRef")).toEqual([]);
  });
});
