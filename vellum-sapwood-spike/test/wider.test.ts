import { beforeAll, describe, expect, it } from "vitest";
import { create, type EObject, type EPackage } from "@emf-sapwood/core";
import { conformanceProblems, structuralProblems } from "@emf-vellum/testkit";
import { projectOf } from "../../vellum-sapwood-web/src/model.js";
import { PROJECT, SCHEMA, engine, metamodel, server, sync, user, type Model } from "./support.js";

/**
 * ADR 0022's phase-1 spike, widened past the gate's shapes: creates, deletes, attributes of every kind the metamodel
 * has (integer, boolean, enum, unset, a multi-valued string), a string map, and a create that meets a delete under a
 * merge. As in the gate, **no operation is written by hand**: each user edits a Sapwood model through Sapwood's API.
 *
 * The check the gate did not make is the strongest one here: **the author's Sapwood model, mapped as the desktop maps
 * an EMF model, equals what the server holds** after the author's own commit. A recorder that drops, invents or
 * misorders an operation fails it, whatever the operations look like.
 */

let pkg: EPackage;
beforeAll(async () => {
  pkg = await metamodel();
});

const problems = (project: unknown) => [
  ...structuralProblems(project, { singleValued: ["mentor"], uniqueFeatureMapMembers: ["held"] }),
  ...conformanceProblems(engine(), project, SCHEMA),
];

type Element = { id: string; type: string; [part: string]: unknown };

/** A project with empty parts dropped and maps in key order, so two spellings of one state compare equal. */
function normal(project: unknown): Record<string, unknown> {
  const out: Record<string, unknown> = {};
  for (const element of (project as { elements: Element[] }).elements) {
    const kept: Record<string, unknown> = { type: element.type };
    for (const part of ["attributes", "references", "maps", "featureMaps", "multiAttributes"]) {
      const value = element[part] as Record<string, unknown> | undefined;
      if (!value) continue;
      const entries = Object.entries(value).filter(([, v]) => !(Array.isArray(v) && v.length === 0) && v !== null);
      if (entries.length === 0) continue;
      kept[part] = Object.fromEntries(
        entries
          .map(([k, v]): [string, unknown] => [k, part === "maps" ? [...(v as Array<{ key: { v: string } }>)].sort((a, b) => a.key.v.localeCompare(b.key.v)) : v])
          .sort(([a], [b]) => a.localeCompare(b)),
      );
    }
    out[element.id] = kept;
  }
  return Object.fromEntries(Object.entries(out).sort(([a], [b]) => a.localeCompare(b)));
}

const head = (backend: { state(p: string): unknown }) => backend.state(PROJECT);
const element = (project: unknown, id: string) => (project as { elements: Element[] }).elements.find((e) => e.id === id);
const opNames = (ops: unknown[]) => ops.map((op) => (op as { op: string }).op);

/** Elements no containment feature holds, by the schema's containment features: the project's roots. */
function roots(project: unknown): string[] {
  const schema = SCHEMA as { c: Array<{ n: string; f: Array<{ n: string; cn?: boolean }> }> };
  const containment = new Map(schema.c.map((c) => [c.n, c.f.filter((f) => f.cn).map((f) => f.n)]));
  const elements = (project as { elements: Array<Element & { references?: Record<string, string[]> }> }).elements;
  const held = new Set(elements.flatMap((e) => (containment.get(e.type) ?? []).flatMap((f) => e.references?.[f] ?? [])));
  return elements.map((e) => e.id).filter((id) => !held.has(id));
}

/** A new item, built whole before it joins the model, as an app builds one. */
function newItem(model: Model, title: string): EObject {
  const item = create(model.cls("Item"));
  item.eSet(model.feature(item, "title"), title);
  return item;
}

/** A string-to-string map entry with its key and value already set, as `EMap.put` makes one. */
function entry(model: Model, key: string, value: string): EObject {
  const notes = model.feature(model.items.i0!, "notes") as unknown as { eReferenceType: Parameters<typeof create>[0] };
  const made = create(notes.eReferenceType);
  made.eSet(made.eClass().getEStructuralFeature("key")!, key);
  made.eSet(made.eClass().getEStructuralFeature("value")!, value);
  return made;
}

describe("one user: the author's model, mapped, is what the server holds", () => {
  it("creates an item with attributes, tags, notes and a child, then cites an existing item from it", async () => {
    const backend = await server(pkg);
    const a = await user(pkg, backend);
    const m = a.model;
    const item = newItem(m, "new");
    item.eSet(m.feature(item, "copies"), 3);
    item.eSet(m.feature(item, "available"), true);
    const condition = m.cls("Item").getEStructuralFeature("condition")!;
    item.eSet(condition, (condition.eType as unknown as { getEEnumLiteral(n: string): unknown }).getEEnumLiteral("worn"));
    m.list<string>(item, "tags").add("first");
    m.list<string>(item, "tags").add("second");
    m.list(item, "notes").add(entry(m, "shelf", "B3"));
    m.list(item, "children").add(newItem(m, "inner"));
    m.list(m.lib, "items").add(item);
    item.eSet(m.feature(item, "mentor"), m.items.i0!);

    const ops = await a.record();
    expect(m.recorder.unhandled).toEqual([]);
    expect(opNames(ops)).toEqual(["createDelete", "multiRef", "multiRef", "singleRef"]);
    expect(await sync(a.ws)).toBe("COMMITTED");
    expect(problems(head(backend))).toEqual([]);
    expect(normal(head(backend))).toEqual(normal(projectOf(m.resource)));
  });

  it("sets, changes and unsets attributes of every kind, and adds, moves and removes tags", async () => {
    const backend = await server(pkg);
    const a = await user(pkg, backend);
    const m = a.model;
    const i0 = m.items.i0!;
    const condition = m.feature(i0, "condition");
    const literal = (name: string) => (condition.eType as unknown as { getEEnumLiteral(n: string): unknown }).getEEnumLiteral(name);
    i0.eSet(m.feature(i0, "copies"), 2);
    i0.eSet(m.feature(i0, "available"), false);
    i0.eSet(condition, literal("good"));
    i0.eSet(condition, literal("damaged"));
    for (const tag of ["a", "b", "c"]) m.list<string>(i0, "tags").add(tag);
    m.list<string>(i0, "tags").move(0, 2); // c, a, b
    m.list<string>(i0, "tags").remove("a");
    await a.record();
    expect(await sync(a.ws)).toBe("COMMITTED");
    expect(normal(head(backend))).toEqual(normal(projectOf(m.resource)));

    i0.eUnset(condition);
    i0.eSet(m.feature(i0, "copies"), 5);
    await a.record();
    expect(m.recorder.unhandled).toEqual([]);
    expect(await sync(a.ws)).toBe("COMMITTED");
    expect(problems(head(backend))).toEqual([]);
    expect(normal(head(backend))).toEqual(normal(projectOf(m.resource)));
  });

  it("puts, changes and removes map entries", async () => {
    const backend = await server(pkg);
    const a = await user(pkg, backend);
    const m = a.model;
    const notes = m.list(m.items.i1!, "notes");
    notes.add(entry(m, "x", "1"));
    notes.add(entry(m, "y", "2"));
    await a.record();
    expect(await sync(a.ws)).toBe("COMMITTED");
    expect(normal(head(backend))).toEqual(normal(projectOf(m.resource)));

    const y = notes.toArray().find((e) => e.eGet(e.eClass().getEStructuralFeature("key")!) === "y")!;
    y.eSet(y.eClass().getEStructuralFeature("value")!, "22");
    notes.remove(notes.toArray().find((e) => e.eGet(e.eClass().getEStructuralFeature("key")!) === "x")!);
    const ops = await a.record();
    expect(m.recorder.unhandled).toEqual([]);
    expect(ops).toEqual([
      { op: "map", element: "i1", feature: "notes", key: { k: "s", v: "y" }, oldValue: { dat: { k: "s", v: "2" } }, newValue: { dat: { k: "s", v: "22" } } },
      { op: "map", element: "i1", feature: "notes", key: { k: "s", v: "x" }, oldValue: { dat: { k: "s", v: "1" } }, newValue: null },
    ]);
    expect(await sync(a.ws)).toBe("COMMITTED");
    expect(problems(head(backend))).toEqual([]);
    expect(normal(head(backend))).toEqual(normal(projectOf(m.resource)));
  });

  it("deletes an item that holds a child and is cited by another item", async () => {
    const backend = await server(pkg);
    const a = await user(pkg, backend);
    const m = a.model;
    m.list(m.items.i2!, "children").add(newItem(m, "inner"));
    m.items.i0!.eSet(m.feature(m.items.i0!, "mentor"), m.items.i2!);
    await a.record();
    expect(await sync(a.ws)).toBe("COMMITTED");

    m.list(m.lib, "items").remove(m.items.i2!);
    const ops = await a.record();
    expect(m.recorder.unhandled).toEqual([]);
    expect(opNames(ops)).toEqual(["multiRef", "createDelete"]);
    expect((ops[1] as { elements: Element[] }).elements.map((e) => e.type)).toEqual(["Item", "Item"]);
    expect(await sync(a.ws)).toBe("COMMITTED");
    const at = head(backend);
    expect(problems(at)).toEqual([]);
    expect(element(at, "i2")).toBeUndefined();
    // The workspace removed i0's citation of i2 when it committed. The author's model still holds it, because a plain
    // remove leaves references to the removed object, in Sapwood as in EMF, and Sapwood has no EcoreUtil.delete.
    expect((element(at, "i0")!.references as Record<string, unknown> | undefined)?.mentor).toBeUndefined();
    expect(m.items.i0!.eGet(m.feature(m.items.i0!, "mentor"))).toBe(m.items.i2);
  });
});

describe("the control: the same create under a delete, written by hand", () => {
  it("lands the same way, so the uncontained child comes from the merge", async () => {
    const backend = await server(pkg);
    const a = await user(pkg, backend);
    const b = await user(pkg, backend);
    const i0 = element(backend.state(PROJECT), "i0")!;
    await a.ws.facade.edit([
      { op: "multiRef", element: "lib", feature: "items", bidirectional: false, opposite: null, isAdd: false, index: 0, values: ["i0"], unique: true },
      { op: "createDelete", isDelete: true, elements: [i0] },
    ]);
    await b.ws.facade.edit([
      { op: "createDelete", isDelete: false, elements: [{ id: "made", type: "Item", attributes: { title: { k: "s", v: "under i0" } }, references: {}, maps: {}, featureMaps: {}, multiAttributes: {} }] },
      { op: "multiRef", element: "i0", feature: "children", bidirectional: false, opposite: null, isAdd: true, index: 0, values: ["made"], unique: true },
    ]);
    expect(await sync(a.ws)).toBe("COMMITTED");
    expect(await sync(b.ws)).toBe("COMMITTED");
    expect(roots(backend.state(PROJECT))).toEqual(["lib", "made"]);
  });
});

describe("an item built whole before it joins the model", () => {
  // The first version of the recorder threw out of the app's own eSet here: i0.mentees notifies while the item has no
  // ID. The second kept the change until the create. Phase 2's parity gate showed the desktop does neither: it gives
  // the item an ID the moment it is first named and records the change there, and the server takes that order. So
  // does this recorder now.
  it("cites an existing item before it is added: the item is named at once, as on the desktop, and lands as a whole pair", async () => {
    const backend = await server(pkg);
    const a = await user(pkg, backend);
    const m = a.model;
    const item = newItem(m, "built first");
    item.eSet(m.feature(item, "mentor"), m.items.i0!); // i0.mentees notifies now, while the item is in no resource
    m.list(m.lib, "items").add(item);
    const ops = await a.record();
    expect(m.recorder.unhandled).toEqual([]);
    expect(opNames(ops)).toEqual(["multiRef", "createDelete", "multiRef"]);
    expect(ops[0]).toMatchObject({ op: "multiRef", element: "i0", feature: "mentees", isAdd: true });
    expect(await sync(a.ws)).toBe("COMMITTED");
    expect(problems(head(backend))).toEqual([]);
    expect(normal(head(backend))).toEqual(normal(projectOf(m.resource)));
  });
});

describe("two users: merges of what the recorder produced", () => {
  it("both create items: both land, and the second user's workspace holds head", async () => {
    const backend = await server(pkg);
    const a = await user(pkg, backend);
    const b = await user(pkg, backend);
    a.model.list(a.model.lib, "items").add(newItem(a.model, "from a"));
    b.model.list(b.model.lib, "items").add(newItem(b.model, "from b"));
    await a.record();
    await b.record();
    expect(await sync(a.ws)).toBe("COMMITTED");
    expect(await sync(b.ws)).toBe("COMMITTED");
    const at = head(backend);
    expect(problems(at)).toEqual([]);
    expect((element(at, "lib")!.references as Record<string, string[]>).items).toHaveLength(5);
    // B landed last, so its workspace is at head with nothing pending: it holds what the server holds.
    expect(await b.ws.facade.baseVersion()).toBe(backend.head(PROJECT));
    expect(await b.ws.facade.hasPending()).toBe(false);
    // And A, which landed first, takes B's item in an update that returns what it holds.
    const pulled = await a.ws.facade.update("PreferLocal", { withProject: true });
    expect(normal(pulled.mergedProject)).toEqual(normal(at));
  });

  it("both add the same tag to a unique list: it is held once", async () => {
    const backend = await server(pkg);
    const a = await user(pkg, backend);
    const b = await user(pkg, backend);
    a.model.list<string>(a.model.items.i0!, "tags").add("shared");
    b.model.list<string>(b.model.items.i0!, "tags").add("shared");
    await a.record();
    await b.record();
    expect(await sync(a.ws)).toBe("COMMITTED");
    expect(["COMMITTED", "NOTHING_TO_COMMIT"]).toContain(await sync(b.ws));
    const at = head(backend);
    expect(problems(at)).toEqual([]);
    expect((element(at, "i0")!.multiAttributes as Record<string, unknown[]>).tags).toEqual([{ k: "s", v: "shared" }]);
  });

  it("both put map entries: different keys both land, and the same key keeps one value", async () => {
    const backend = await server(pkg);
    const a = await user(pkg, backend);
    const b = await user(pkg, backend);
    a.model.list(a.model.items.i0!, "notes").add(entry(a.model, "a", "from a"));
    a.model.list(a.model.items.i0!, "notes").add(entry(a.model, "same", "a's"));
    b.model.list(b.model.items.i0!, "notes").add(entry(b.model, "b", "from b"));
    b.model.list(b.model.items.i0!, "notes").add(entry(b.model, "same", "b's"));
    await a.record();
    await b.record();
    expect(await sync(a.ws)).toBe("COMMITTED");
    const second = await sync(b.ws);
    const at = head(backend);
    const notes = (element(at, "i0")!.maps as Record<string, Array<{ key: { v: string }; value: { dat: { v: string } } }>>).notes;
    console.log(`maps: B's sync ${second}; head holds ${JSON.stringify(notes.map((e) => [e.key.v, e.value.dat.v]))}`);
    expect(problems(at)).toEqual([]);
    expect(notes.map((e) => e.key.v).sort()).toEqual(["a", "b", "same"]);
  });

  it("one deletes an item the other cites offline: head cites nothing missing", async () => {
    const backend = await server(pkg);
    const a = await user(pkg, backend);
    const b = await user(pkg, backend);
    a.model.list(a.model.lib, "items").remove(a.model.items.i2!);
    b.model.items.i1!.eSet(b.model.feature(b.model.items.i1!, "mentor"), b.model.items.i2!);
    await a.record();
    await b.record();
    expect(await sync(a.ws)).toBe("COMMITTED");
    const second = await sync(b.ws);
    const at = head(backend);
    console.log(`delete vs cite: B's sync ${second}; i1 at head ${JSON.stringify(element(at, "i1"))}`);
    expect(problems(at)).toEqual([]);
    expect(element(at, "i2")).toBeUndefined();
  });

  // NOT A RECORDER FINDING. The merge keeps the create and drops the add to the deleted parent, so head holds an item
  // nothing contains: a second root next to the library, which nobody made. The control below writes the same
  // operations by hand and gets the same head, so it is the plain-model merge's outcome whatever writes the operations.
  it("one creates a child under an item the other deletes: the child lands with no container", async () => {
    const backend = await server(pkg);
    const a = await user(pkg, backend);
    const b = await user(pkg, backend);
    a.model.list(a.model.lib, "items").remove(a.model.items.i0!);
    b.model.list(b.model.items.i0!, "children").add(newItem(b.model, "under i0"));
    await a.record();
    await b.record();
    expect(await sync(a.ws)).toBe("COMMITTED");
    const second = await sync(b.ws);
    const at = head(backend);
    expect(second).toBe("COMMITTED");
    expect(problems(at)).toEqual([]);
    expect(element(at, "i0")).toBeUndefined();
    const created = (at as { elements: Element[] }).elements.find((e) => (e.attributes as { title?: { v: string } }).title?.v === "under i0")!;
    expect(roots(at)).toEqual(["lib", created.id]);
  });
});
