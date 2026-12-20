import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import {
  EClass,
  EPackage,
  EReference,
  MemoryURIHandler,
  ResourceSet,
  URI,
  create,
  type EList,
  type EObject,
  type FeatureMap,
  type Resource,
} from "@emf-sapwood/core";
import { ecoreFormat } from "@emf-sapwood/xmi";
import { MemoryVellumServer, openTestWorkspace, type EngineBundle, type TestWorkspace } from "@emf-vellum/testkit";
import { loadEngineBundle } from "@emf-vellum/testkit/engine";
// @ts-expect-error - plain .mjs guard shared by every harness; no types are published for it, on purpose.
import { BUNDLE_DIR, requireFreshEngineBundle } from "../../vellum-engine-mergecore/parity/freshness.mjs";
import { projectOf } from "../../vellum-sapwood-web/src/model.js";
import { VellumRecorder } from "../../vellum-sapwood-web/src/recorder.js";

export const PROJECT = "plain";
const MODEL = (name: string) => fileURLToPath(new URL(`../model/${name}`, import.meta.url));

/** The schema Vellum's server derives from `model/plain.ecore` — projected by `model/ProjectSchema.java`. */
export const SCHEMA: unknown = JSON.parse(readFileSync(MODEL("plain.schema.json"), "utf8"));

let loaded: EngineBundle | null = null;
/** The transpiled engine, refused if it is older than its sources. */
export function engine(): EngineBundle {
  if (!loaded) {
    requireFreshEngineBundle();
    loaded = loadEngineBundle(BUNDLE_DIR) as EngineBundle;
  }
  return loaded;
}

/** `model/plain.ecore`, read by Sapwood's XMI reader: the same file the Java projection read. */
export async function metamodel(): Promise<EPackage> {
  const store = new MemoryURIHandler();
  await store.write(URI.createURI("mem:/plain.ecore"), readFileSync(MODEL("plain.ecore")));
  const set = new ResourceSet();
  set.uriConverter.handlers.push(store);
  set.resourceFormats.register("ecore", ecoreFormat);
  const resource = set.createResource("mem:/plain.ecore");
  await resource.load();
  if (resource.errors.length > 0) throw new Error(`plain.ecore did not load: ${JSON.stringify(resource.errors)}`);
  // Resolves the metamodel's references to Ecore's own types through the package registry. Until Sapwood's fix for
  // issue #40 nothing resolved them, and this file bound them by hand.
  await set.resolveAll();
  return resource.contents.get(0) as unknown as EPackage;
}

/** One user's Sapwood model: a library holding i0, i1, i2, with the IDs Vellum knows them by. */
export class Model {
  readonly resource: Resource;
  readonly lib: EObject;
  readonly items: Record<string, EObject> = {};
  readonly recorder: VellumRecorder;

  constructor(readonly pkg: EPackage) {
    const set = new ResourceSet();
    set.packageRegistry.register(pkg);
    this.resource = set.createResource("mem:/library.xmi", { useUUIDs: true });
    this.lib = create(this.cls("Library"));
    this.resource.contents.add(this.lib);
    this.resource.setID(this.lib, "lib");
    for (const id of ["i0", "i1", "i2"]) {
      const item = create(this.cls("Item"));
      this.list(this.lib, "items").add(item);
      this.resource.setID(item, id);
      this.items[id] = item;
    }
    // Attached after the seed is built: the seed is shared, not recorded.
    this.recorder = VellumRecorder.on(this.resource);
  }

  cls(name: string): EClass {
    return this.pkg.getEClassifier(name) as EClass;
  }

  feature(owner: EObject, name: string) {
    const feature = owner.eClass().getEStructuralFeature(name);
    if (!feature) throw new Error(`${owner.eClass().name} has no feature ${name}`);
    return feature;
  }

  list<T = EObject>(owner: EObject, name: string): EList<T> {
    return owner.eGet(this.feature(owner, name)) as EList<T>;
  }

  /** The feature map's member list, as an app writes through it. */
  member(owner: EObject, map: string, member: string): EList<EObject> {
    return (owner.eGet(this.feature(owner, map)) as FeatureMap).list<EObject>(this.feature(owner, member));
  }

  isOpposite(name: string): boolean {
    return (this.feature(this.items.i0!, name) as EReference).eOpposite !== null;
  }
}

/** A server at its strictest, seeded with the library as Sapwood maps it. */
export async function server(pkg: EPackage): Promise<MemoryVellumServer> {
  const backend = new MemoryVellumServer({ engine: engine(), conformance: "refuse" });
  backend.seedProject(PROJECT, projectOf(new Model(pkg).resource) as never, { schema: SCHEMA });
  return backend;
}

/** A user: a Sapwood model with the recorder on it, and a workspace on the real engine over `backend`. */
export async function user(pkg: EPackage, backend: MemoryVellumServer): Promise<{ model: Model; ws: TestWorkspace; record(): Promise<unknown[]> }> {
  const model = new Model(pkg);
  const ws = await openTestWorkspace({ projectId: PROJECT, server: backend, engine: engine() });
  return {
    model,
    ws,
    /** Hands what the recorder has to the workspace, as one edit. Returns the operations, for the test to read. */
    async record() {
      const ops = model.recorder.take();
      if (ops.length > 0) await ws.facade.edit(ops);
      return ops;
    },
  };
}

/** Commits, merging first if the server moved; anything but a landed commit is returned for the test to read. */
export async function sync(ws: TestWorkspace): Promise<string> {
  try {
    const out = await ws.facade.commitWithRebase("edit", "PreferLocal");
    if (out.phase === "update") return `stopped on a conflict: ${out.update.status}`;
    return out.commit.status;
  } catch (error) {
    return `refused: ${(error as Error).message}`;
  }
}

/** Every element that contains itself through its containment chain, by the schema's containment features. */
export function containmentLoops(project: unknown): string[] {
  const schema = SCHEMA as { c: Array<{ n: string; f: Array<{ n: string; cn?: boolean }> }> };
  const containment = new Map(schema.c.map((c) => [c.n, c.f.filter((f) => f.cn).map((f) => f.n)]));
  const elements = (project as { elements: Array<{ id: string; type: string; references?: Record<string, string[]> }> }).elements;
  const parent = new Map<string, string>();
  for (const element of elements) {
    for (const feature of containment.get(element.type) ?? []) {
      for (const child of element.references?.[feature] ?? []) parent.set(child, element.id);
    }
  }
  const loops: string[] = [];
  for (const element of elements) {
    const seen = new Set<string>();
    for (let at: string | undefined = element.id; at !== undefined; at = parent.get(at)) {
      if (seen.has(at)) {
        loops.push(`${element.id} is inside a containment loop through ${at}`);
        break;
      }
      seen.add(at);
    }
  }
  return loops;
}
