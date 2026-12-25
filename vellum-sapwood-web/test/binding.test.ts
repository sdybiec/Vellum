import { beforeAll, describe, expect, it } from "vitest";
import { create, type EClass, type EEnum, type EList, type EObject, type EPackage } from "@emf-sapwood/core";
import { MetamodelUpgradedError, SapwoodBinding, differsFrom, projectOf } from "../src/index.js";
import { emptyResource, find, librarian, metamodel, seedProject, server } from "./support.js";

/**
 * SapwoodBinding against the real engine and a server that refuses anything its metamodel rejects: every edit made
 * through Sapwood's own API, every sync through the binding, and after each one the model must be what the workspace
 * holds and the two librarians must end up holding the same library.
 */

let pkg: EPackage;
beforeAll(async () => {
  pkg = await metamodel();
});

const f = (o: EObject, name: string) => o.eClass().getEStructuralFeature(name)!;
const list = (o: EObject, name: string) => o.eGet(f(o, name)) as EList<EObject>;
type Project = Parameters<typeof differsFrom>[1];

describe("SapwoodBinding", () => {
  it("opens over an empty resource and fills it with what the workspace holds", async () => {
    const seeded = seedProject(pkg) as Project;
    const { binding } = await librarian(pkg, server(seeded));
    expect(differsFrom(binding.resource, seeded)).toBeNull();
    expect(await binding.record()).toEqual([]); // filling it was not an edit
  });

  it("carries one librarian's edits to the other, and their concurrent edits to both", async () => {
    const backend = server(seedProject(pkg));
    const ana = await librarian(pkg, backend);
    const bob = await librarian(pkg, backend);

    // Ana: a title, a condition, and a two-way pair set from one end.
    const a0 = find(ana.binding, "i0");
    a0.eSet(f(a0, "title"), "Dune");
    a0.eSet(f(a0, "condition"), (f(a0, "condition").eType as EEnum).getEEnumLiteral("worn"));
    find(ana.binding, "i1").eSet(f(a0, "mentor"), a0);
    expect(await ana.binding.sync("Ana's edits")).toEqual({ update: "UP_TO_DATE", commit: "COMMITTED" });

    // Bob, offline meanwhile: a new item under i2, and i1 moved under i0.
    const b2 = find(bob.binding, "i2");
    const fresh = create(pkg.getEClassifier("Item") as EClass);
    fresh.eSet(f(b2, "title"), "Foundation");
    list(b2, "children").add(fresh);
    list(find(bob.binding, "i0"), "children").add(find(bob.binding, "i1"));
    expect(await bob.binding.sync("Bob's edits")).toEqual({ update: "MERGED", commit: "COMMITTED" });

    // Bob's model holds Ana's edits as well as his own, and is exactly what his workspace holds.
    expect(find(bob.binding, "i0").eGet(f(a0, "title"))).toBe("Dune");
    expect(find(bob.binding, "i1").eGet(f(a0, "mentor"))).toBe(find(bob.binding, "i0"));
    expect(differsFrom(bob.binding.resource, (await bob.ws.facade.project()) as Project)).toBeNull();

    // Ana catches up; both now hold the server's head.
    expect((await ana.binding.sync("nothing")).update).toBe("MERGED");
    const head = backend.state("library") as Project;
    expect(differsFrom(ana.binding.resource, head)).toBeNull();
    expect(differsFrom(bob.binding.resource, head)).toBeNull();
  });

  it("follows a commit that removes references to what its batch deletes", async () => {
    const backend = server(seedProject(pkg));
    const ana = await librarian(pkg, backend);
    const i0 = find(ana.binding, "i0");
    const i1 = find(ana.binding, "i1");
    i1.eSet(f(i1, "mentor"), i0);
    await ana.binding.sync("a pair");
    // A plain remove, as an app's Cut does: i1 still names i0 as its mentor until the commit removes it.
    list(find(ana.binding, "lib"), "items").remove(i0);
    expect(await ana.binding.sync("delete i0")).toEqual({ update: "UP_TO_DATE", commit: "COMMITTED" });
    expect(i1.eIsSet(f(i1, "mentor"))).toBe(false);
    expect(differsFrom(ana.binding.resource, backend.state("library") as Project)).toBeNull();
  });

  it("deletes an element it loaded and never touched, by the ID the workspace holds", async () => {
    const backend = server(seedProject(pkg));
    const ana = await librarian(pkg, backend);
    // Nothing reads i2's ID before the remove: only what the binding loaded can name it once it has left the resource.
    list(find(ana.binding, "lib"), "items").remove(find(ana.binding, "i2"));
    const ops = await ana.binding.record();
    expect(JSON.stringify(ops)).toContain('"i2"');
    await ana.binding.commit("delete i2");
    const ids = (backend.state("library") as Project).elements.map((e) => e.id);
    expect(ids).not.toContain("i2");
    expect(differsFrom(ana.binding.resource, backend.state("library") as Project)).toBeNull();
  });

  it("deletes an element an update brought in, by the ID the workspace holds", async () => {
    const backend = server(seedProject(pkg));
    const ana = await librarian(pkg, backend);
    const bob = await librarian(pkg, backend);
    const fresh = create(pkg.getEClassifier("Item") as EClass);
    list(find(bob.binding, "lib"), "items").add(fresh);
    await bob.binding.commit("Bob adds an item");
    const freshId = bob.binding.resource.getID(fresh)!;
    expect(await ana.binding.update()).toBe("MERGED");
    list(find(ana.binding, "lib"), "items").remove(ana.binding.resource.getEObject(freshId)!);
    await ana.binding.commit("Ana deletes it");
    expect((backend.state("library") as Project).elements.map((e) => e.id)).not.toContain(freshId);
  });

  it("rebuilds from the workspace when it reopens", async () => {
    const backend = server(seedProject(pkg));
    const ana = await librarian(pkg, backend);
    const i2 = find(ana.binding, "i2");
    i2.eSet(f(i2, "title"), "pending, not committed");
    await ana.binding.record();
    ana.ws.dispose();
    const reopened = await ana.ws.reopen();
    const binding = await SapwoodBinding.open(emptyResource(pkg), pkg, reopened.facade);
    expect(find(binding, "i2").eGet(f(i2, "title"))).toBe("pending, not committed");
    expect(differsFrom(binding.resource, projectOf(ana.binding.resource) as Project)).toBeNull();
  });

  /** Old metamodel, new project: writing it in would drop what the old one has no name for, so nothing is written. */
  it("stops, with the resource untouched, when the project is upgraded to another metamodel", async () => {
    const backend = server(seedProject(pkg));
    const ana = await librarian(pkg, backend);
    const before = projectOf(ana.binding.resource) as Project;
    const upgraded = backend.state("library");
    for (const e of upgraded.elements) {
      if (e.attributes["title"]) e.attributes["heading"] = e.attributes["title"];
      delete e.attributes["title"];
    }
    backend.upgrade("library", "http://example.org/library/2.0", upgraded);

    await expect(ana.binding.sync("after the upgrade")).rejects.toBeInstanceOf(MetamodelUpgradedError);

    expect(await ana.ws.facade.project()).toEqual(upgraded); // the workspace itself reloaded
    expect(differsFrom(ana.binding.resource, before)).toBeNull();
    // an edit in the old model must not reach the upgraded project, however it is sent
    find(ana.binding, "i0").eSet(f(find(ana.binding, "i0"), "title"), "old model");
    for (const attempt of [() => ana.binding.record(), () => ana.binding.commit("x"), () => ana.binding.sync("x"), () => ana.binding.reload()]) {
      await expect(attempt()).rejects.toBeInstanceOf(MetamodelUpgradedError);
    }
    expect(await ana.ws.facade.hasPending()).toBe(false);
  });
});
