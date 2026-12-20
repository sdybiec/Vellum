import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { EClass, EPackage, MemoryURIHandler, ResourceSet, URI, create, type EList, type EObject, type Resource } from "@emf-sapwood/core";
import { ecoreFormat } from "@emf-sapwood/xmi";
import { MemoryVellumServer, openTestWorkspace, type EngineBundle, type TestWorkspace } from "@emf-vellum/testkit";
import { loadEngineBundle } from "@emf-vellum/testkit/engine";
// @ts-expect-error - plain .mjs guard shared by every harness; no types are published for it, on purpose.
import { BUNDLE_DIR, requireFreshEngineBundle } from "../../vellum-engine-mergecore/parity/freshness.mjs";
import { SapwoodBinding, projectOf } from "../src/index.js";

const FIXTURE = (name: string) => fileURLToPath(new URL(`./fixtures/${name}`, import.meta.url));

/** The schema Vellum's server derives from `fixtures/plain.ecore` (projected in the spike by `model/ProjectSchema.java`). */
export const SCHEMA: unknown = JSON.parse(readFileSync(FIXTURE("plain.schema.json"), "utf8"));

let loaded: EngineBundle | null = null;
/** The transpiled engine, refused if it is older than its sources. */
export function engine(): EngineBundle {
  if (!loaded) {
    requireFreshEngineBundle();
    loaded = loadEngineBundle(BUNDLE_DIR) as EngineBundle;
  }
  return loaded;
}

/** `fixtures/plain.ecore`, read by Sapwood's XMI reader. */
export async function metamodel(): Promise<EPackage> {
  const store = new MemoryURIHandler();
  await store.write(URI.createURI("mem:/plain.ecore"), readFileSync(FIXTURE("plain.ecore")));
  const set = new ResourceSet();
  set.uriConverter.handlers.push(store);
  set.resourceFormats.register("ecore", ecoreFormat);
  const resource = set.createResource("mem:/plain.ecore");
  await resource.load();
  await set.resolveAll();
  return resource.contents.get(0) as unknown as EPackage;
}

/** An empty resource of `pkg`, as an app makes one to open a binding over. */
export function emptyResource(pkg: EPackage): Resource {
  const set = new ResourceSet();
  set.packageRegistry.register(pkg);
  return set.createResource("mem:/library.xmi", { useUUIDs: true });
}

/** A library holding i0, i1, i2, in Vellum's wire form: what a project is shared as. */
export function seedProject(pkg: EPackage): unknown {
  const resource = emptyResource(pkg);
  const cls = (name: string) => pkg.getEClassifier(name) as EClass;
  const lib = create(cls("Library"));
  resource.contents.add(lib);
  resource.setID(lib, "lib");
  for (const id of ["i0", "i1", "i2"]) {
    const item = create(cls("Item"));
    (lib.eGet(cls("Library").getEStructuralFeature("items")!) as EList<EObject>).add(item);
    resource.setID(item, id);
  }
  return projectOf(resource);
}

/** A server seeded with `project`: at its strictest unless `conformance` says "record", the real server's default. */
export function server(project: unknown, conformance: "record" | "refuse" = "refuse"): MemoryVellumServer {
  const backend = new MemoryVellumServer({ engine: engine(), conformance });
  backend.seedProject("library", project as never, { schema: SCHEMA });
  return backend;
}

/** A user: a workspace on the real engine, and a binding over a fresh resource. */
export async function librarian(pkg: EPackage, backend: MemoryVellumServer): Promise<{ ws: TestWorkspace; binding: SapwoodBinding }> {
  const ws = await openTestWorkspace({ projectId: "library", server: backend, engine: engine() });
  const binding = await SapwoodBinding.open(emptyResource(pkg), pkg, ws.facade);
  return { ws, binding };
}

/** The object `id` names in a binding's resource. */
export function find(binding: SapwoodBinding, id: string): EObject {
  const object = binding.resource.getEObject(id);
  if (!object) throw new Error(`the model holds no ${id}`);
  return object;
}
