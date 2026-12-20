import { writeFileSync } from "node:fs";
import { it } from "vitest";
import { ResourceSet, create, type EClass, type EList, type EObject, type EPackage, type FeatureMap } from "@emf-sapwood/core";
import { MemoryVellumServer, openTestWorkspace } from "@emf-vellum/testkit";
import { projectOf } from "../../vellum-sapwood-web/src/model.js";
import { VellumRecorder } from "../../vellum-sapwood-web/src/recorder.js";
import { writeBack, writeBackChanges, type Changes } from "../../vellum-sapwood-web/src/writeback.js";
import { SCHEMA, engine, metamodel } from "../test/support.js";

/**
 * ADR 0022 phase 4: what the second copy of the model costs. For each size, three repeats, each in a fresh workspace:
 * the heap the engine's copy takes when a workspace opens, the heap the Sapwood copy adds, how long each takes to
 * build, and what one update costs end to end when write-back works from the workspace's whole state (§11e).
 *
 * Heap figures are `heapUsed` after `gc()` on both sides of a step, so they are what the step left reachable. The
 * in-memory server holds its own copy; it is seeded before the first reading and is not counted. Timings are
 * wall-clock in one process on one container, so they are comparable to each other and not to another machine.
 *
 * <p>Run each repeat in its own process (`SIZES=<n> REPEATS=1`): within one process the engine-copy reading of a
 * second repeat came out negative, because something the first repeat left was released while the next workspace
 * opened. The other figures agreed either way.
 */

type Project = { elements: Array<{ id: string }> };
const SIZES = (process.env.SIZES ?? "10000,100000").split(",").map(Number);
const REPEATS = Number(process.env.REPEATS ?? 3);
const OUT = process.env.OUT ?? "measure-results.json";

const gc = (globalThis as { gc?: () => void }).gc;
function heap(): number {
  if (!gc) throw new Error("run with --expose-gc (vitest.measure.config.mjs does)");
  for (let i = 0; i < 3; i++) gc();
  return process.memoryUsage().heapUsed;
}
const mb = (bytes: number) => Math.round((bytes / 1048576) * 10) / 10;
const ms = (t0: number) => Math.round((performance.now() - t0) * 10) / 10;
const median = (xs: number[]) => [...xs].sort((a, b) => a - b)[Math.floor(xs.length / 2)]!;

/**
 * A library of `n` elements shaped like the spike's metamodel in use: most items directly in the library, a tenth
 * nested a level down, every item titled, a third tagged, a tenth with a note, a fifth with a mentor, a tenth held in
 * the feature map. Built in Sapwood and read with the spike's mapper, so the project is exactly what an app would share.
 */
function library(pkg: EPackage, n: number): Project {
  const set = new ResourceSet();
  set.packageRegistry.register(pkg);
  const resource = set.createResource("mem:/big.xmi", { useUUIDs: true });
  const cls = (name: string) => pkg.getEClassifier(name) as EClass;
  const f = (o: EObject, name: string) => o.eClass().getEStructuralFeature(name)!;
  const list = <T = EObject>(o: EObject, name: string) => o.eGet(f(o, name)) as EList<T>;
  const lib = create(cls("Library"));
  resource.contents.add(lib);
  resource.setID(lib, "lib");
  lib.eSet(f(lib, "name"), "Central");
  const items: EObject[] = [];
  for (let i = 1; i < n; i++) {
    const item = create(cls("Item"));
    resource.setID(item, `i${i}`);
    item.eSet(f(item, "title"), `Title ${i}`);
    if (i % 3 === 0) list<string>(item, "tags").add(`t${i % 7}`);
    if (i % 10 === 0) {
      const note = create((f(item, "notes") as { eReferenceType: EClass }).eReferenceType);
      note.eSet(f(note, "key"), "shelf");
      note.eSet(f(note, "value"), `S${i % 50}`);
      list(item, "notes").add(note);
    }
    const parent = i % 10 === 5 && items.length > 0 ? items[(i * 7) % items.length]! : null;
    if (parent && parent.eContainer() === lib) list(parent, "children").add(item);
    else list(lib, "items").add(item);
    if (i % 5 === 0 && items.length > 0) item.eSet(f(item, "mentor"), items[(i * 13) % items.length]!);
    items.push(item);
  }
  const held = (lib.eGet(f(lib, "mixed")) as FeatureMap).list<EObject>(f(lib, "held"));
  for (let i = 0; i < items.length; i += 10) held.add(items[i]!);
  return projectOf(resource) as Project;
}

interface Row {
  elements: number;
  engineCopyMB: number;
  sapwoodCopyMB: number;
  openWorkspaceMs: number;
  readProjectMs: number;
  rebuildSapwoodMs: number;
  updateMs: number;
  updateReadProjectMs: number;
  updateWriteBackMs: number;
  updateWriteBackChanged: number;
  /** The same remote edit taken by changes: the update asked for them, then only those elements written back. */
  updateWithChangesMs: number;
  writeBackChangesMs: number;
  changedElements: number;
  /** Two heap readings with nothing released between them: the noise floor of the copy figures. */
  controlMB: number;
}

it("measures the two copies at each size", async () => {
  const pkg = await metamodel();
  const eng = engine();
  const results: Array<{ elements: number; runs: Row[]; median: Row }> = [];
  for (const n of SIZES) {
    const project = library(pkg, n);
    const runs: Row[] = [];
    for (let r = 0; r < REPEATS; r++) {
      const server = new MemoryVellumServer({ engine: eng, conformance: "record" });
      server.seedProject("big", structuredClone(project) as never, { schema: SCHEMA });
      const writer = await openTestWorkspace({ projectId: "big", server, engine: eng });

      const h0 = heap();
      let t = performance.now();
      const ws = await openTestWorkspace({ projectId: "big", server, engine: eng });
      const openWorkspaceMs = ms(t);
      const h1 = heap();

      t = performance.now();
      const read = (await ws.facade.project()) as Project;
      const readProjectMs = ms(t);
      const set = new ResourceSet();
      set.packageRegistry.register(pkg);
      const resource = set.createResource("mem:/live.xmi", { useUUIDs: true });
      const recorder = VellumRecorder.on(resource);
      t = performance.now();
      recorder.suspended(() => writeBack(resource, pkg, read as never));
      const rebuildSapwoodMs = ms(t);

      // One small edit by another user, then this user's update and write-back, end to end.
      await writer.facade.edit([{ op: "attribute", element: `i${Math.floor(n / 2)}`, feature: "title", oldValue: { k: "s", v: `Title ${Math.floor(n / 2)}` }, newValue: { k: "s", v: "Changed" } }]);
      await writer.facade.commitWithRebase("one edit", "PreferLocal");
      t = performance.now();
      await ws.facade.update("PreferLocal");
      const updateMs = ms(t);
      t = performance.now();
      const after = (await ws.facade.project()) as Project;
      const updateReadProjectMs = ms(t);
      t = performance.now();
      const report = recorder.suspended(() => writeBack(resource, pkg, after as never));
      const updateWriteBackMs = ms(t);

      // A second remote edit, taken the incremental way.
      await writer.facade.edit([{ op: "attribute", element: `i${Math.floor(n / 3)}`, feature: "title", oldValue: { k: "s", v: `Title ${Math.floor(n / 3)}` }, newValue: { k: "s", v: "Changed again" } }]);
      await writer.facade.commitWithRebase("another edit", "PreferLocal");
      t = performance.now();
      const incremental = await ws.facade.update("PreferLocal", { withChanges: true });
      const updateWithChangesMs = ms(t);
      const changes = incremental.changes as Changes;
      t = performance.now();
      recorder.suspended(() => writeBackChanges(resource, pkg, changes));
      const writeBackChangesMs = ms(t);

      const engineCopyMB = mb(h1 - h0);
      // The Sapwood copy, by difference: heap with the model, minus heap once the model is released.
      const control = heap();
      const withModel = heap();
      // Released without recording: a clear the recorder saw would hold every element as a pending delete.
      recorder.suspended(() => resource.contents.clear());
      resource.eAdapters().remove(recorder);
      const withoutModel = heap();
      runs.push({
        elements: n,
        engineCopyMB,
        sapwoodCopyMB: mb(withModel - withoutModel),
        openWorkspaceMs,
        readProjectMs,
        rebuildSapwoodMs,
        updateMs,
        updateReadProjectMs,
        updateWriteBackMs,
        updateWriteBackChanged: report.changedFeatures + report.created + report.detached,
        updateWithChangesMs,
        writeBackChangesMs,
        changedElements: changes.elements.length + changes.absent.length,
        controlMB: mb(withModel - control),
      });
      ws.dispose();
      writer.dispose();
      console.log("RUN", JSON.stringify(runs.at(-1)));
    }
    const keys = Object.keys(runs[0]!) as Array<keyof Row>;
    const med = Object.fromEntries(keys.map((k) => [k, median(runs.map((x) => x[k]))])) as unknown as Row;
    results.push({ elements: n, runs, median: med });
    console.log("MEDIAN", JSON.stringify(med));
  }
  writeFileSync(OUT, JSON.stringify({ node: process.version, at: new Date().toISOString(), results }, null, 2));
});
