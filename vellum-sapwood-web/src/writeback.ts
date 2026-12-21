import {
  Decimal,
  EAttribute,
  EDataType,
  EEnum,
  EReference,
  create,
  type EClass,
  type EList,
  type EObject,
  type EPackage,
  type EStructuralFeature,
  type FeatureMap,
  type Resource,
} from "@emf-sapwood/core";
import { doubleFromBits, factoryOf, idOf, isMapEntry, isMapFeature, projectOf, stored, travelsAsFactoryString, type WireElement } from "./model.js";

/**
 * ADR 0022 phase 3, write-back: makes a Sapwood resource hold exactly the Vellum project it is given, so that after
 * the workspace merges, rebases or reloads, the app's live model is what the workspace says it is.
 *
 * <p>It works from the state, not from a list of what an update applied: the target is the workspace's own
 * `project()`, the model is read through the same mapper the recorder writes with, and only what differs is touched.
 * That makes it the same function for an update, a reload and a first open (an empty resource), and it needs nothing of
 * the engine. Its cost is a read of the whole project on each call, which phase 4 measures; an update that names what
 * it applied would let it touch only those elements.
 *
 * <p>Order matters, because Sapwood keeps both ends of a two-way reference and moves an object out of its old
 * container when it is added to a new one, exactly as Java EMF does:
 * <ol>
 *   <li>create the elements the target has and the model does not, giving each its Vellum id;</li>
 *   <li>place every element in its container, roots first, so containment holds before anything points across it;</li>
 *   <li>check that what the target no longer has has left (placing every list leaves it out);</li>
 *   <li>set attributes, multi-valued attributes, maps and feature maps;</li>
 *   <li>set every reference's membership; setting one end of a pair sets the other, and since the target is a
 *       well-formed project the other end then holds what the target says;</li>
 *   <li>order every many-valued reference by moves only, which do not touch the opposite end, so setting one list's
 *       order cannot disturb another's — the way the desktop's ordering defects with opposites were avoided.</li>
 * </ol>
 *
 * <p>The caller suspends its recorder around the call: nothing written back is the user's edit.
 */

/** What a write-back changed, for a test to see that it did real work. */
export interface WriteBackReport {
  created: number;
  detached: number;
  changedFeatures: number;
}

type Project = { elements: WireElement[] };

/**
 * The id prefix of a project's File nodes, which name the blobs attachments use (`EmfProjectWithFiles.FILE_ID_PREFIX`
 * on the desktop). They sit beside the domain model, belong to no class of its metamodel, and so are never written into
 * the Sapwood resource. Known by id, not by type, because a domain metamodel may define a class named File.
 */
export const FILE_ID_PREFIX = "file:";

/** Whether `id` names a File node rather than a domain element. */
export function isFileNode(id: string): boolean {
  return id.startsWith(FILE_ID_PREFIX);
}

function domainOnly(target: Project): Project {
  return target.elements.some((e) => isFileNode(e.id)) ? { elements: target.elements.filter((e) => !isFileNode(e.id)) } : target;
}

export function writeBack(resource: Resource, pkg: EPackage, project: Project): WriteBackReport {
  const target = domainOnly(project);
  const report: WriteBackReport = { created: 0, detached: 0, changedFeatures: 0 };
  const wanted = new Map(target.elements.map((e) => [e.id, e] as const));

  // Everything the model holds now, by Vellum id; map entries are cells, not elements.
  const objects = new Map<string, EObject>();
  for (const root of resource.contents.toArray()) {
    for (const object of [root, ...root.eAllContents()]) if (!isMapEntry(object)) objects.set(idOf(object), object);
  }

  // 1. Create what is missing, with the id Vellum knows it by.
  for (const element of target.elements) {
    if (objects.has(element.id)) continue;
    const made = create(classOf(pkg, element.type));
    resource.setID(made, element.id);
    objects.set(element.id, made);
    report.created++;
  }
  // A reference may name an element the project does not hold: a plain delete leaves references to what it removed
  // until the commit removes them, in Vellum's working state as in a live EMF model. Such a reference points at a
  // detached object, as a cut leaves it: the one the model already points at, or, in a model rebuilt from nothing, a
  // stand-in of the reference's type with the id the project names.
  const strays = new Map<string, EObject>();
  for (const object of objects.values()) {
    for (const feature of object.eClass().eAllStructuralFeatures) {
      if (!(feature instanceof EReference) || feature.containment || !object.eIsSet(feature)) continue;
      const value = object.eGet(feature);
      for (const t of feature.many ? (value as EList<EObject>).toArray() : [value as EObject]) {
        if (t && t.eResource() !== resource) strays.set(idOf(t), t);
      }
    }
  }
  const obj = (id: string, through?: EStructuralFeature): EObject => {
    const found = objects.get(id) ?? strays.get(id);
    if (found) return found;
    if (!wanted.has(id) && through instanceof EReference && !through.containment && through.eReferenceType) {
      const standIn = create(through.eReferenceType);
      resource.setID(standIn, id);
      strays.set(id, standIn);
      return standIn;
    }
    throw new Error(`write-back: the project names ${id}, which it does not hold`);
  };

  // 2. Containment. The target's containment parent of each element, and its roots (contained by nothing).
  const contained = new Set<string>();
  for (const element of target.elements) {
    const cls = classOf(pkg, element.type);
    for (const [name, ids] of Object.entries(element.references)) {
      const feature = cls.getEStructuralFeature(name);
      if (feature instanceof EReference && feature.containment) for (const id of ids) contained.add(id);
    }
  }
  const roots = target.elements.filter((e) => !contained.has(e.id)).map((e) => obj(e.id));
  report.changedFeatures += placeList(resource.contents, roots, true);
  for (const element of target.elements) {
    const owner = obj(element.id);
    for (const feature of owner.eClass().eAllStructuralFeatures) {
      if (!(feature instanceof EReference) || !feature.containment || isMapFeature(feature) || !stored(owner, feature)) continue;
      const targets = (element.references[(feature as EStructuralFeature).name as string] ?? []).map((id) => obj(id));
      report.changedFeatures += setReference(owner, feature, targets, true);
    }
  }

  // 3. What the target no longer has is already out: step 2 removed it from every list that held it, and with it
  //    everything it contained. Counted here, and checked, since a stray left in the resource would be a silent fork.
  for (const [id, object] of objects) {
    if (wanted.has(id)) continue;
    if (object.eResource() === resource) throw new Error(`write-back: ${id} is gone from the project but still in the model`);
    report.detached++;
  }

  // 4 and 5. Values, then reference membership.
  for (const element of target.elements) {
    const owner = obj(element.id);
    for (const feature of owner.eClass().eAllStructuralFeatures) {
      if (!stored(owner, feature)) continue;
      const name = feature.name as string;
      if (isMapFeature(feature)) report.changedFeatures += setMap(owner, feature, element.maps[name] as MapCell[] | undefined);
      else if (feature.isFeatureMap) report.changedFeatures += setFeatureMap(owner, feature, element.featureMaps[name] ?? [], obj);
      else if (feature instanceof EAttribute) report.changedFeatures += setAttribute(owner, feature, element);
      else if (feature instanceof EReference && !feature.containment) {
        report.changedFeatures += setReference(owner, feature, (element.references[name] ?? []).map((id) => obj(id, feature)), false);
      }
    }
  }

  // 6. Order, by moves only: a move does not touch the opposite end, so no list can disturb another here.
  for (const element of target.elements) {
    const owner = obj(element.id);
    for (const feature of owner.eClass().eAllStructuralFeatures) {
      if (!(feature instanceof EReference) || !feature.many || isMapFeature(feature) || !stored(owner, feature)) continue;
      report.changedFeatures += order(owner.eGet(feature) as EList<EObject>, (element.references[(feature as EStructuralFeature).name as string] ?? []).map((id) => obj(id, feature)));
    }
  }
  return report;
}

/** Whether `resource` holds exactly `target`, element for element; null when it does, else the first difference. */
export function differsFrom(resource: Resource, target: Project): string | null {
  const key = (e: unknown) => JSON.stringify(canonical(e));
  const mine = new Map(projectOf(resource).elements.map((e) => [e.id, key(e)] as const));
  const theirs = new Map(domainOnly(target).elements.map((e) => [e.id, key(e)] as const));
  for (const id of new Set([...mine.keys(), ...theirs.keys()])) {
    if (mine.get(id) !== theirs.get(id)) return `${id}: model has ${mine.get(id) ?? "nothing"}, workspace has ${theirs.get(id) ?? "nothing"}`;
  }
  return null;
}

function canonical(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(canonical);
  if (value && typeof value === "object") {
    const source = value as Record<string, unknown>;
    return Object.fromEntries(Object.keys(source).sort().map((k) => [k, canonical(source[k])]));
  }
  return value;
}

function classOf(pkg: EPackage, name: string): EClass {
  const cls = pkg.getEClassifier(name);
  if (!cls) throw new Error(`write-back: the metamodel has no class ${name}`);
  return cls as EClass;
}

/** Makes `list` hold `targets` in that order; returns 1 when it changed anything. Removing extras last. */
function placeList(list: EList<EObject>, targets: EObject[], _containment: boolean): number {
  let changed = 0;
  targets.forEach((object, i) => {
    if (i < list.size && list.get(i) === object) return;
    const at = list.indexOf(object);
    if (at >= 0) list.move(i, at);
    else list.addAt(Math.min(i, list.size), object);
    changed = 1;
  });
  while (list.size > targets.length) {
    list.removeAt(list.size - 1);
    changed = 1;
  }
  return changed;
}

/** Sets a reference's membership (and, for containment, its order); returns 1 when it changed anything. */
function setReference(owner: EObject, feature: EReference, targets: EObject[], containment: boolean): number {
  if (feature.many) {
    const list = owner.eGet(feature) as EList<EObject>;
    if (containment) return placeList(list, targets, true);
    let changed = 0;
    for (const extra of list.toArray().filter((o) => !targets.includes(o))) {
      list.remove(extra);
      changed = 1;
    }
    for (const object of targets) {
      if (!list.contains(object)) {
        list.add(object);
        changed = 1;
      }
    }
    return changed;
  }
  const value = targets[0] ?? null;
  if (owner.eGet(feature) === value && owner.eIsSet(feature) === (value !== null)) return 0;
  if (value === null) owner.eUnset(feature);
  else owner.eSet(feature, value);
  return 1;
}

/** Orders `list`, which already holds exactly `targets`, by moves alone; returns 1 when it moved anything. */
function order(list: EList<EObject>, targets: EObject[]): number {
  let changed = 0;
  targets.forEach((object, i) => {
    if (list.get(i) === object) return;
    list.move(i, list.indexOf(object));
    changed = 1;
  });
  return changed;
}

/**
 * A value of `feature` from its wire form, the inverse of `wireValue`: an enum by its literal's name; a scalar by its
 * kind, a long and a big integer as a `bigint` and a big decimal as a `Decimal`, as Sapwood holds them; and any other
 * data type, Ecore's `EDate` included, by its factory string.
 */
function valueOf(feature: EStructuralFeature, wire: unknown): unknown {
  const { k, v } = wire as { k?: string; v: unknown };
  if (feature.eType instanceof EEnum) {
    const literal = feature.eType.getEEnumLiteral(v as string);
    if (!literal) throw new Error(`write-back: ${feature.eType.name} has no literal ${String(v)}`);
    return literal;
  }
  switch (k) {
    case "l":
    case "bi":
      return BigInt(v as string | number);
    case "d":
      return doubleFromBits(v as string | number);
    case "f":
      return Math.fround(doubleFromBits(v as string | number));
    case "i":
    case "sh":
    case "by":
      return Number(v);
    case "bd":
      return Decimal.parse(String(v));
  }
  if (travelsAsFactoryString(feature) && typeof v === "string") {
    const dataType = feature.eType as EDataType;
    return factoryOf(dataType).createFromString(dataType, v);
  }
  return v;
}

/** Whether two attribute values are the same value: by value for a date or a big decimal, which are objects. */
function sameValue(a: unknown, b: unknown): boolean {
  if (a === b) return true;
  if (a instanceof Date && b instanceof Date) return a.getTime() === b.getTime();
  if (a instanceof Decimal) return a.equals(b);
  return false;
}

function setAttribute(owner: EObject, feature: EAttribute, element: WireElement): number {
  const name = feature.name as string;
  if (feature.many) {
    const wanted = (element.multiAttributes[name] ?? []).map((w) => valueOf(feature, w));
    const list = owner.eGet(feature) as EList<unknown>;
    const now = list.toArray();
    if (now.length === wanted.length && now.every((v, i) => sameValue(v, wanted[i]))) return 0;
    list.clear();
    for (const value of wanted) list.add(value);
    return 1;
  }
  const wire = element.attributes[name];
  if (wire === undefined || wire === null) {
    if (!owner.eIsSet(feature)) return 0;
    owner.eUnset(feature);
    return 1;
  }
  const value = valueOf(feature, wire);
  if (owner.eIsSet(feature) && sameValue(owner.eGet(feature), value)) return 0;
  owner.eSet(feature, value);
  return 1;
}

type MapCell = { key: { v: unknown }; value: { dat: { v: unknown } } | null };

/** A string-to-string map, rebuilt when it differs: its entries are cells with no identity of their own. */
function setMap(owner: EObject, feature: EReference, cells: MapCell[] | undefined): number {
  const list = owner.eGet(feature) as EList<EObject>;
  const entryClass = feature.eReferenceType!;
  const keyF = entryClass.getEStructuralFeature("key")!;
  const valueF = entryClass.getEStructuralFeature("value")!;
  const wanted = (cells ?? []).map((c) => [c.key.v, c.value === null ? null : c.value.dat.v] as const);
  const now = list.toArray().map((e) => [e.eGet(keyF), e.eGet(valueF) ?? null] as const);
  if (now.length === wanted.length && now.every(([k, v], i) => k === wanted[i]![0] && v === wanted[i]![1])) return 0;
  list.clear();
  for (const [key, value] of wanted) {
    const entry = create(entryClass);
    entry.eSet(keyF, key);
    if (value !== null) entry.eSet(valueF, value);
    list.add(entry);
  }
  return 1;
}

/** A feature map of references, rebuilt through its member lists when it differs. */
function setFeatureMap(
  owner: EObject,
  feature: EStructuralFeature,
  entries: Array<{ feature: string; value: unknown }>,
  obj: (id: string, through?: EStructuralFeature) => EObject,
): number {
  const map = owner.eGet(feature) as FeatureMap;
  const now = map.toArray().map((e) => `${e.eStructuralFeature.name}=${idOf(e.value as EObject)}`);
  const wanted = entries.map((e) => `${e.feature}=${(e.value as { ref: string }).ref}`);
  if (now.length === wanted.length && now.every((v, i) => v === wanted[i])) return 0;
  map.clear();
  for (const entry of entries) {
    const member = owner.eClass().getEStructuralFeature(entry.feature)!;
    map.list<EObject>(member).add(obj((entry.value as { ref: string }).ref, member));
  }
  return 1;
}

/** What an update changed, as `update(policy, { withChanges: true })` reports it (`ElementChanges` in @emf-vellum/client). */
export interface Changes {
  elements: WireElement[];
  absent: string[];
}

/**
 * Write-back by the elements an update changed, not the whole project (ADR 0022 §11f: from the state, one remote edit at
 * 100,000 elements cost 6.4 s to read and 1.5 s to write back). The same steps as {@link writeBack}, over the changed
 * elements only:
 *
 * <ol>
 *   <li>find or create each changed element — by the resource's id lookup, so a known one costs a map read;</li>
 *   <li>place its containment lists; a child that moved is in the changes, and so are both its parents;</li>
 *   <li>detach what is absent and still attached;</li>
 *   <li>put a changed element that nothing now contains at the top of the resource;</li>
 *   <li>set values and reference membership, then order every many-valued reference by moves alone.</li>
 * </ol>
 *
 * <p>An id the model has never held makes the resource search every object; the first such miss in a call builds one
 * index of the model instead, so a call walks the model at most once, and only when the changes create something.
 */
export function writeBackChanges(resource: Resource, pkg: EPackage, update: Changes): WriteBackReport {
  const changes: Changes = {
    elements: update.elements.filter((e) => !isFileNode(e.id)),
    absent: update.absent.filter((id) => !isFileNode(id)),
  };
  const report: WriteBackReport = { created: 0, detached: 0, changedFeatures: 0 };
  let index: Map<string, EObject> | null = null;
  const find = (id: string): EObject | null => {
    if (index) return index.get(id) ?? null;
    const found = resource.getEObject(id);
    if (found) return found;
    index = new Map();
    for (const root of resource.contents.toArray()) {
      for (const object of [root, ...root.eAllContents()]) if (!isMapEntry(object)) index.set(idOf(object), object);
    }
    return null;
  };

  // 1. Find or create.
  const touched = new Map<string, EObject>();
  for (const element of changes.elements) {
    let object = find(element.id);
    if (!object) {
      object = create(classOf(pkg, element.type));
      resource.setID(object, element.id);
      (index as Map<string, EObject> | null)?.set(element.id, object);
      report.created++;
    }
    touched.set(element.id, object);
  }
  const absent = new Set(changes.absent);
  const strays = new Map<string, EObject>();
  const obj = (id: string, through?: EStructuralFeature): EObject => {
    const found = touched.get(id) ?? strays.get(id) ?? find(id);
    if (found) return found;
    if (through instanceof EReference && !through.containment && through.eReferenceType) {
      // A reference to an element neither the model nor the changes hold: a pending delete left it, as in writeBack.
      const standIn = create(through.eReferenceType);
      resource.setID(standIn, id);
      strays.set(id, standIn);
      return standIn;
    }
    throw new Error(`write-back: the changes name ${id}, which neither they nor the model hold`);
  };

  // 2. Containment, for the changed elements.
  for (const element of changes.elements) {
    const owner = touched.get(element.id)!;
    for (const feature of owner.eClass().eAllStructuralFeatures) {
      if (!(feature instanceof EReference) || !feature.containment || isMapFeature(feature) || !stored(owner, feature)) continue;
      report.changedFeatures += setReference(owner, feature, (element.references[(feature as EStructuralFeature).name as string] ?? []).map((id) => obj(id)), true);
    }
  }

  // 3. What is absent and still attached leaves; usually its parent's list in step 2 has already taken it out.
  for (const id of absent) {
    const object = find(id);
    if (!object || object.eResource() !== resource) continue;
    const container = object.eContainer();
    if (container) {
      const feature = object.eContainmentFeature()!;
      if (feature.many) (container.eGet(feature) as EList<EObject>).remove(object);
      else container.eUnset(feature);
    } else {
      resource.contents.remove(object);
    }
    report.detached++;
  }

  // 4. A changed element no longer in the resource is a root: nothing in the changes contains it. Either its old
  //    parent was changed and let it go, or its old parent is absent and took it along when it left — a child another
  //    user's delete of its parent left behind, which the merge keeps at the top (ADR 0022 §11a).
  for (const object of touched.values()) {
    if (object.eResource() === resource) continue;
    const container = object.eContainer();
    if (container) {
      const feature = object.eContainmentFeature()!;
      if (feature.many) (container.eGet(feature) as EList<EObject>).remove(object);
      else container.eUnset(feature);
    }
    resource.contents.add(object);
    report.changedFeatures++;
  }

  // 5. Values and membership, then order by moves.
  for (const element of changes.elements) {
    const owner = touched.get(element.id)!;
    for (const feature of owner.eClass().eAllStructuralFeatures) {
      if (!stored(owner, feature)) continue;
      const name = feature.name as string;
      if (isMapFeature(feature)) report.changedFeatures += setMap(owner, feature, element.maps[name] as MapCell[] | undefined);
      else if (feature.isFeatureMap) report.changedFeatures += setFeatureMap(owner, feature, element.featureMaps[name] ?? [], obj);
      else if (feature instanceof EAttribute) report.changedFeatures += setAttribute(owner, feature, element);
      else if (feature instanceof EReference && !feature.containment) {
        report.changedFeatures += setReference(owner, feature, (element.references[name] ?? []).map((id) => obj(id, feature)), false);
      }
    }
  }
  for (const element of changes.elements) {
    const owner = touched.get(element.id)!;
    for (const feature of owner.eClass().eAllStructuralFeatures) {
      if (!(feature instanceof EReference) || !feature.many || isMapFeature(feature) || !stored(owner, feature)) continue;
      report.changedFeatures += order(owner.eGet(feature) as EList<EObject>, (element.references[(feature as EStructuralFeature).name as string] ?? []).map((id) => obj(id, feature)));
    }
  }
  return report;
}
