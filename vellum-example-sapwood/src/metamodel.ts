import { EPackage, MemoryURIHandler, ResourceSet, URI, type Resource } from "@emf-sapwood/core";
import { ecoreFormat } from "@emf-sapwood/xmi";

/**
 * A project's metamodel, read from the `.ecore` bytes the server keeps for it (`GET /projects/{id}/metamodelContent`).
 *
 * The app ships no metamodel of its own: it edits whatever the project is governed by, which is the point of a live
 * Ecore model in the browser. Sapwood reads the bytes through an in-memory URI handler, as its own tests do, so nothing
 * is fetched twice and nothing touches a file system.
 */
export async function loadMetamodel(ecore: Uint8Array): Promise<EPackage> {
  const store = new MemoryURIHandler();
  const uri = URI.createURI("mem:/project.ecore");
  await store.write(uri, ecore);
  const set = new ResourceSet();
  set.uriConverter.handlers.push(store);
  set.resourceFormats.register("ecore", ecoreFormat);
  const resource = set.createResource(uri);
  await resource.load();
  await set.resolveAll();
  const pkg = resource.contents.get(0);
  if (!(pkg instanceof EPackage)) throw new Error("the project's metamodel holds no EPackage");
  return pkg;
}

/** An empty resource of `pkg`, with UUIDs, for a binding to fill from the workspace. */
export function emptyResource(pkg: EPackage): Resource {
  const set = new ResourceSet();
  set.packageRegistry.register(pkg);
  return set.createResource("mem:/model.xmi", { useUUIDs: true });
}
