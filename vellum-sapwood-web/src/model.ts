import {
  ECORE_NS_URI,
  EAttribute,
  EDataType,
  EEnum,
  EEnumLiteral,
  type EFactory,
  EReference,
  isFeatureMapEntry,
  type EObject,
  type EStructuralFeature,
  type FeatureMapEntry,
  type Resource,
} from "@emf-sapwood/core";

/**
 * A Sapwood model as Vellum's flat element list: the spike's counterpart of `EmfModelMapper` on the desktop, kept to
 * what the spike's metamodel uses. Containment is a reference list on the parent, as Vellum stores it; a feature map
 * is a list of entries under the map's own name; a feature the metamodel marks transient is not stored at all, and a
 * feature-map member is stored only through its map.
 */

/** An element in Vellum's wire form. */
export interface WireElement {
  id: string;
  type: string;
  attributes: Record<string, unknown>;
  references: Record<string, string[]>;
  maps: Record<string, unknown>;
  featureMaps: Record<string, Array<{ feature: string; value: unknown }>>;
  multiAttributes: Record<string, unknown[]>;
}

/**
 * IDs already read, so an object that has left its resource can still be named. Since Sapwood's fix for issue #41 a
 * deleted object has no container, and so no resource, by the time its container's REMOVE is delivered; the delete
 * still has to name it. The desktop's `EmfElementIds` keeps the same kind of cache, for the same reason.
 */
const known = new WeakMap<EObject, string>();

/** The resource the recorder watches: where an object that has not joined it yet is given its ID. */
let home: Resource | null = null;

/** Tells {@link idOf} which resource names objects that are not in one yet. */
export function nameIn(resource: Resource): void {
  home = resource;
}

/**
 * The element id Vellum knows `object` by: the ID its resource holds for it, or held for it last. An object that is in
 * no resource yet and has no ID is given one, in the watched resource, the first time it has to be named, which is what
 * the desktop's `EmfElementIds.of` does: an app that points a new item at an existing one before adding it makes the
 * existing item's opposite end name the new item first. Sapwood keeps an ID set for an object before it joins.
 */
export function idOf(object: EObject): string {
  let id = object.eResource()?.getID(object) ?? home?.getID(object) ?? known.get(object);
  if (!id && home && object.eResource() === null) {
    id = crypto.randomUUID();
    home.setID(object, id);
  }
  if (!id) throw new Error(`an object of ${object.eClass().name} has no ID in its resource: Vellum names every element`);
  known.set(object, id);
  return id;
}

/** Reads the ID of `root` and of everything it contains, while they are in a resource, so {@link idOf} keeps them. */
export function remember(root: EObject): void {
  for (const object of [root, ...root.eAllContents()]) if (!isMapEntry(object)) idOf(object);
}

/** Whether `object` is an entry of a map-valued feature: stored as a cell on its owner, never as an element. */
export function isMapEntry(object: EObject): boolean {
  return object.eClass().instanceClassName === "java.util.Map$Entry";
}

/** Whether `feature` is a map-valued feature: a many-valued containment of `java.util.Map$Entry` entries. */
export function isMapFeature(feature: EStructuralFeature): feature is EReference {
  return feature instanceof EReference && feature.many && feature.containment
    && feature.eReferenceType?.instanceClassName === "java.util.Map$Entry";
}

/** A map entry's key and value cell in Vellum's wire form. The spike's maps have data keys and data values. */
export function wireMapEntry(entry: EObject): { key: unknown; value: unknown } {
  const key = entry.eClass().getEStructuralFeature("key")!;
  const value = entry.eClass().getEStructuralFeature("value")!;
  return { key: wireValue(key, entry.eGet(key)), value: wireCell(value, entry.eGet(value)) };
}

/** A map cell: a data value, or null for an absent one. */
export function wireCell(feature: EStructuralFeature, value: unknown): unknown {
  return value === null || value === undefined ? null : { dat: wireValue(feature, value) };
}

/** Whether Vellum stores this feature on the element: not transient, and not a member viewed through a feature map. */
export function stored(owner: EObject, feature: EStructuralFeature): boolean {
  return !feature.transient && owner.eClass().eGroupOf(feature) === null;
}

/** A single attribute value in Vellum's typed wire form: the data types the spike's metamodel uses, and custom data types. */
export function wireValue(feature: EStructuralFeature, value: unknown): unknown {
  if (value === null || value === undefined) return null;
  const type = feature.eType?.name;
  switch (type) {
    case "EString":
      return { k: "s", v: value };
    case "EInt":
    case "EIntegerObject":
      return { k: "i", v: value };
    case "EBoolean":
    case "EBooleanObject":
      return { k: "b", v: value };
    default:
      // An enum is stored by its literal's name, as the desktop's EmfEnums.toStorable stores it.
      if (value instanceof EEnumLiteral) return { k: "s", v: value.name };
      // A data type of the app's own metamodel travels as its factory string, the text XMI stores, as the desktop's
      // EmfEnums.toStorable sends it.
      if (isCustomDataType(feature)) {
        const dataType = feature.eType as EDataType;
        return { k: "s", v: factoryOf(dataType).convertToString(dataType, value) };
      }
      throw new Error(`the spike has no wire form for a value of ${type}`);
  }
}

/**
 * Whether `feature` holds values of a data type the app's metamodel declares, not an enum and not one of Ecore's own:
 * such a value travels as its factory string (`EFactory.convertToString`) and comes back through `createFromString`.
 */
export function isCustomDataType(feature: EStructuralFeature): boolean {
  const type = feature.eType;
  return type instanceof EDataType && !(type instanceof EEnum) && type.ePackage?.nsURI !== ECORE_NS_URI;
}

/** The factory of a data type's package, which converts its values to and from text. */
export function factoryOf(dataType: EDataType): EFactory {
  return dataType.ePackage!.eGet("eFactoryInstance") as EFactory;
}

/** A feature-map entry in Vellum's wire form: a reference by id, or a value. */
export function wireEntry(entry: FeatureMapEntry): { feature: string; value: unknown } {
  const member = entry.eStructuralFeature;
  const name = member.name as string;
  if (member instanceof EReference) return { feature: name, value: { ref: idOf(entry.value as EObject) } };
  return { feature: name, value: { dat: wireValue(member, entry.value) } };
}

/** One object as a Vellum element. */
export function elementOf(object: EObject): WireElement {
  const element: WireElement = {
    id: idOf(object),
    type: object.eClass().name as string,
    attributes: {},
    references: {},
    maps: {},
    featureMaps: {},
    multiAttributes: {},
  };
  for (const feature of object.eClass().eAllStructuralFeatures) {
    if (!stored(object, feature) || !object.eIsSet(feature)) continue;
    const name = feature.name as string;
    const value = object.eGet(feature);
    if (isMapFeature(feature)) {
      const entries = [...(value as Iterable<EObject>)];
      if (entries.length > 0) element.maps[name] = entries.map(wireMapEntry);
    } else if (feature.isFeatureMap) {
      const entries = [...(value as Iterable<unknown>)].filter(isFeatureMapEntry) as FeatureMapEntry[];
      if (entries.length > 0) element.featureMaps[name] = entries.map(wireEntry);
    } else if (feature instanceof EReference) {
      const targets = feature.many ? [...(value as Iterable<EObject>)] : value ? [value as EObject] : [];
      if (targets.length > 0) element.references[name] = targets.map(idOf);
    } else if (feature instanceof EAttribute) {
      if (feature.many) element.multiAttributes[name] = [...(value as Iterable<unknown>)].map((v) => wireValue(feature, v));
      else element.attributes[name] = wireValue(feature, value);
    }
  }
  return element;
}

/** An object and everything it contains, parents first: what a create or delete carries. */
export function subtreeOf(root: EObject): WireElement[] {
  return [elementOf(root), ...[...root.eAllContents()].filter((o) => !isMapEntry(o)).map(elementOf)];
}

/** A whole resource as a Vellum project. */
export function projectOf(resource: Resource): { elements: WireElement[] } {
  const elements: WireElement[] = [];
  for (const root of resource.contents) elements.push(...subtreeOf(root as EObject));
  return { elements };
}
