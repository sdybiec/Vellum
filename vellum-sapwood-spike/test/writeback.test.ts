import { beforeAll, describe, expect, it } from "vitest";
import {
  EReference,
  ResourceSet,
  create,
  type EClass,
  type EEnum,
  type EList,
  type EObject,
  type EPackage,
  type FeatureMap,
  type Resource,
} from "@emf-sapwood/core";
import { expectConvergence, type ConvergenceEditContext } from "@emf-vellum/testkit";
import { idOf, isMapEntry, projectOf, type WireElement } from "../../vellum-sapwood-web/src/model.js";
import { VellumRecorder } from "../../vellum-sapwood-web/src/recorder.js";
import { differsFrom, writeBack, writeBackChanges, type Changes } from "../../vellum-sapwood-web/src/writeback.js";
import { MemoryVellumServer, openTestWorkspace } from "@emf-vellum/testkit";
import { Model, SCHEMA, engine, metamodel, server, user, sync } from "./support.js";

/**
 * ADR 0022 phase 3, write-back. The gate (§8): the convergence harness, with a Sapwood-backed app as its edit function,
 * over the seeds the testkit already runs — every user holds the head, every version is well-formed and passes the
 * server's validator — with each user's Sapwood model written back from the workspace before every edit, rebuilt from
 * nothing now and then as a reload would, and every edit made through Sapwood's own API and recorded by the spike.
 */

type Project = { elements: WireElement[] };
let pkg: EPackage;
beforeAll(async () => {
  pkg = await metamodel();
});

/** A user's app: a Sapwood resource, empty until written back, with the recorder on it. */
class App {
  readonly resource: Resource;
  readonly recorder: VellumRecorder;
  constructor(readonly pkg: EPackage) {
    const set = new ResourceSet();
    set.packageRegistry.register(pkg);
    this.resource = set.createResource("mem:/library.xmi", { useUUIDs: true });
    this.recorder = VellumRecorder.on(this.resource);
  }
  /** Brings the model to what the workspace holds; nothing it writes is recorded. */
  follow(project: Project) {
    const leftover = this.recorder.take();
    if (leftover.length > 0) throw new Error(`the recorder held operations nobody took: ${JSON.stringify(leftover)}`);
    const report = this.recorder.suspended(() => writeBack(this.resource, this.pkg, project));
    const differs = differsFrom(this.resource, project);
    if (differs) throw new Error(`write-back left the model unlike the workspace: ${differs}`);
    const recorded = this.recorder.take();
    if (recorded.length > 0) throw new Error(`write-back was recorded as an edit: ${JSON.stringify(recorded)}`);
    return report;
  }
}

describe("ADR 0022 phase 3: write-back", () => {
  it("rebuilds a model from nothing, and a second write-back of the same project changes nothing", async () => {
    const seeded = projectOf(new Model(pkg).resource) as Project;
    const app = new App(pkg);
    const first = app.follow(seeded);
    expect(first.created).toBe(seeded.elements.length);
    expect(app.follow(seeded)).toEqual({ created: 0, detached: 0, changedFeatures: 0 });
  });

  it("brings one user's model to what another user committed, without recording any of it", async () => {
    const backend = await server(pkg);
    const ana = await user(pkg, backend);
    const bob = await user(pkg, backend);
    const m = ana.model;
    const [i0, i1, i2] = ["i0", "i1", "i2"].map((id) => m.items[id]!);
    // A spread of Ana's edits: values of every kind, a pair, a move, a create under a move, a map, the feature map.
    i0.eSet(m.feature(i0, "title"), "Dune");
    i0.eSet(m.feature(i0, "copies"), 3);
    i0.eSet(m.feature(i0, "condition"), (m.feature(i0, "condition").eType as EEnum).getEEnumLiteral("worn"));
    m.list<string>(i0, "tags").add("sf");
    m.list<string>(i0, "tags").add("classic");
    // The pair is set from the mentee's end and then reordered at the mentor's, and the mentor comes last in the
    // project: written back in project order, the mentor's list fills in the order its mentees are visited and only a
    // move puts it right — the order pass, which a membership write alone cannot do.
    i0.eSet(m.feature(i0, "mentor"), i2);
    i1.eSet(m.feature(i1, "mentor"), i2);
    m.list(i2, "mentees").move(0, 1);
    m.list(i0, "children").add(i2);
    const fresh = create(m.cls("Item"));
    m.resource.setID(fresh, "n0");
    m.list(i2, "children").add(fresh);
    const note = create((m.feature(i1, "notes") as EReference).eReferenceType!);
    note.eSet(note.eClass().getEStructuralFeature("key")!, "shelf");
    note.eSet(note.eClass().getEStructuralFeature("value")!, "B4");
    m.list(i1, "notes").add(note);
    m.member(m.lib, "mixed", "held").add(i1);
    await ana.record();
    expect(await sync(ana.ws)).toBe("COMMITTED");

    await bob.ws.facade.update("PreferLocal");
    const project = (await bob.ws.facade.project()) as Project;
    expect(differsFrom(bob.model.resource, project)).not.toBeNull();
    const report = bob.model.recorder.suspended(() => writeBack(bob.model.resource, pkg, project));
    expect(differsFrom(bob.model.resource, project)).toBeNull();
    expect(bob.model.recorder.take()).toEqual([]);
    expect(report.created).toBe(1);
    // And it is a live model: an edit Bob makes on the written-back state records and commits.
    bob.model.list(bob.model.items.i2!, "mentees").move(0, 1);
    expect(await bob.record()).toHaveLength(1);
    expect(await sync(bob.ws)).toBe("COMMITTED");
  });

  it("converges: Sapwood-backed users, written back before every edit, over the testkit's seeds", { timeout: 300_000 }, async () => {
    const apps = new Map<number, App>();
    let rebuilds = 0;
    let writes = 0;
    const edit = (context: ConvergenceEditContext): unknown[] => {
      const project = context.project as Project;
      let app = apps.get(context.user);
      // Now and then a user's model is rebuilt from nothing, as an app does when it reloads.
      // Drawn every time, so the edit that follows draws the same numbers whatever this user held before.
      const rebuild = context.random() < 0.15;
      if (!app || rebuild) {
        app = new App(pkg);
        apps.set(context.user, app);
        rebuilds++;
      }
      const report = app.follow(project);
      writes += report.created + report.detached + report.changedFeatures;
      randomEdit(app, context);
      expect(app.recorder.unhandled).toEqual([]);
      return app.recorder.take();
    };
    const runs = await expectConvergence({
      seeds: [1, 2, 3, 4, 5, 6, 7, 8],
      initial: projectOf(new Model(pkg).resource),
      edit,
      engine: engine(),
      schema: SCHEMA,
      conformance: "refuse",
    });
    // It really ran: versions, operations, rebuilds, and write-backs that changed something.
    expect(runs.reduce((n, r) => n + r.versions, 0)).toBeGreaterThan(40);
    expect(runs.reduce((n, r) => n + r.operations, 0)).toBeGreaterThan(150);
    expect(rebuilds).toBeGreaterThan(24);
    expect(writes).toBeGreaterThan(100);
  });
});

describe("ADR 0022 phase 3: write-back by changes", () => {
  for (const seed of [1, 2, 3, 4, 5, 6]) {
    it(`keeps each user's model equal to its workspace from an update's changes alone (seed ${seed})`, { timeout: 120_000 }, async () => {
      let a = seed >>> 0;
      const random = () => {
        a = (a + 0x6d2b79f5) | 0;
        let t = Math.imul(a ^ (a >>> 15), 1 | a);
        t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
        return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
      };
      const pick = <T,>(items: readonly T[]) => (items.length === 0 ? undefined : items[Math.floor(random() * items.length)]);
      const backend = new MemoryVellumServer({ engine: engine(), conformance: "refuse" });
      const seeded = projectOf(new Model(pkg).resource) as Project;
      backend.seedProject("big", seeded as never, { schema: SCHEMA });
      const users = await Promise.all([0, 1, 2].map(async () => {
        const app = new App(pkg);
        app.follow(seeded); // the first open is a whole write-back; every later one is by changes
        return { app, ws: await openTestWorkspace({ projectId: "big", server: backend, engine: engine() }) };
      }));
      let byChanges = 0;
      let named = 0;
      for (let step = 0; step < 60; step++) {
        const u = users[Math.floor(random() * users.length)]!;
        const project = (await u.ws.facade.project()) as Project;
        randomEdit(u.app, { project, user: 0, random, pick });
        expect(u.app.recorder.unhandled).toEqual([]);
        const ops = u.app.recorder.take();
        if (ops.length > 0) await u.ws.facade.edit(ops);
        { const d = differsFrom(u.app.resource, (await u.ws.facade.project()) as Project); if (d) throw new Error(`step ${step}: an edit the workspace recorded differently: ${d} OPS ${JSON.stringify(ops)}`); }
        if (random() < 0.6) {
          const syncer = users[Math.floor(random() * users.length)]!;
          // RETRY-POLICY: none needed. One test thread drives every user in turn, so nothing else commits between
          // this user's update and its commit; the loop only takes a second pass after a commit that left edits.
          for (let attempt = 0; attempt < 3; attempt++) {
            const out = await syncer.ws.facade.update("PreferLocal", { withChanges: true });
            const changes = out.changes as Changes;
            named += changes.elements.length + changes.absent.length;
            syncer.app.recorder.suspended(() => writeBackChanges(syncer.app.resource, pkg, changes));
            expect(syncer.app.recorder.take(), `step ${step}: write-back was recorded`).toEqual([]);
            const now = (await syncer.ws.facade.project()) as Project;
            { const d = differsFrom(syncer.app.resource, now); if (d) throw new Error(`step ${step}: after applying only the changes: ${d} CHANGES ${JSON.stringify(changes)}`); }
            if (out.status !== "UP_TO_DATE") byChanges++;
            if (!(await syncer.ws.facade.hasPending())) break;
            const committed = await syncer.ws.facade.commit("edit", { withChanges: true });
            // A commit removes references to elements its batch deletes, and says which elements that touched.
            syncer.app.recorder.suspended(() => writeBackChanges(syncer.app.resource, pkg, committed.changes as Changes));
            { const d = differsFrom(syncer.app.resource, (await syncer.ws.facade.project()) as Project); if (d) throw new Error(`step ${step}: after a commit's changes: ${d}`); }
            if (committed.status === "COMMITTED") break;
          }
        }
      }
      expect(byChanges).toBeGreaterThan(10);
      expect(named).toBeLessThan(byChanges * seeded.elements.length * 4);
    });
  }
});

/** One user action, made through Sapwood's API on the written-back model, chosen by the run's seeded numbers. */
function randomEdit(app: App, { random, pick }: ConvergenceEditContext): void {
  const pkg = app.pkg;
  const cls = (name: string) => pkg.getEClassifier(name) as EClass;
  const lib = app.resource.contents.get(0)!;
  const items: EObject[] = [...lib.eAllContents()].filter((o) => !isMapEntry(o) && o.eClass().name === "Item");
  const f = (o: EObject, name: string) => o.eClass().getEStructuralFeature(name)!;
  const list = <T = EObject>(o: EObject, name: string) => o.eGet(f(o, name)) as EList<T>;
  const item: EObject | undefined = pick(items);
  const other: EObject | undefined = pick(items);
  const inside = (outer: EObject, inner: EObject) => outer === inner || [...outer.eAllContents()].includes(inner);
  const n = Math.floor(random() * 15);
  if (!item && n !== 7) return;
  switch (n) {
    case 0: item!.eSet(f(item!, "title"), `t${Math.floor(random() * 100)}`); break;
    case 1: item!.eUnset(f(item!, "title")); break;
    case 2: item!.eSet(f(item!, "copies"), Math.floor(random() * 3)); break;
    case 3: item!.eSet(f(item!, "available"), random() < 0.5); break;
    case 4: {
      const condition = f(item!, "condition");
      if (random() < 0.3) item!.eUnset(condition);
      else item!.eSet(condition, pick((condition.eType as EEnum).eLiterals.toArray()));
      break;
    }
    case 5: {
      const tags = list<string>(item!, "tags");
      const tag = pick(["a", "b", "c"])!;
      if (tags.contains(tag)) tags.remove(tag);
      else tags.add(tag);
      if (tags.size > 1 && random() < 0.5) tags.move(0, tags.size - 1);
      break;
    }
    case 6: {
      const notes = list(item!, "notes");
      const key = pick(["shelf", "room"])!;
      const existing = notes.toArray().find((e) => e.eGet(f(e, "key")) === key);
      if (existing) notes.remove(existing);
      else {
        const entry = create((f(item!, "notes") as EReference).eReferenceType!);
        entry.eSet(f(entry, "key"), key);
        entry.eSet(f(entry, "value"), `v${Math.floor(random() * 10)}`);
        notes.add(entry);
      }
      break;
    }
    case 7: {
      // A new item, under an item or in the library.
      const made = create(cls("Item"));
      made.eSet(f(made, "title"), "new");
      if (item && random() < 0.5) list(item, "children").add(made);
      else list(lib, "items").add(made);
      break;
    }
    case 8: {
      // A move: under another item, never into its own subtree, or back to the library.
      if (other && !inside(item!, other) && random() < 0.6) list(other, "children").add(item!);
      else list(lib, "items").add(item!);
      break;
    }
    case 9: {
      // A delete: out of its container, with everything it holds.
      const container = item!.eContainer()!;
      list(container, item!.eContainmentFeature()!.name as string).remove(item!);
      break;
    }
    case 10: {
      if (other && other !== item && random() < 0.7) item!.eSet(f(item!, "mentor"), other);
      else item!.eUnset(f(item!, "mentor"));
      break;
    }
    case 11: {
      const mentees = list(item!, "mentees");
      if (other && other !== item && !mentees.contains(other)) mentees.add(other);
      else if (mentees.size > 0) mentees.removeAt(Math.floor(random() * mentees.size));
      break;
    }
    case 12: {
      const mentees = list(item!, "mentees");
      if (mentees.size > 1) mentees.move(0, mentees.size - 1);
      break;
    }
    case 13: {
      const held = (lib.eGet(f(lib, "mixed")) as FeatureMap).list<EObject>(f(lib, "held"));
      if (held.contains(item!)) held.remove(item!);
      else held.add(item!);
      break;
    }
    case 14: {
      const siblings = list(item!.eContainer()!, item!.eContainmentFeature()!.name as string);
      if (siblings.size > 1) siblings.move(0, siblings.indexOf(item!));
      break;
    }
  }
  void idOf; // the recorder names new objects itself
}
