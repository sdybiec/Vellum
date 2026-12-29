import {
  EAttribute,
  EContentAdapter,
  EReference,
  EventType,
  Resource,
  eventTypeName,
  isFeatureMapEntry,
  type EObject,
  type EStructuralFeature,
  type FeatureMapEntry,
  type Notification,
} from "@emf-sapwood/core";
import { idOf, isMapEntry, isMapFeature, nameIn, remember, stored, subtreeOf, wireCell, wireEntry, wireMapEntry, wireValue } from "./model.js";

/**
 * Records a Sapwood model's notifications as Vellum operations: the spike's counterpart of the desktop's
 * `NotificationTranslator`, kept to the shapes the spike's metamodel has.
 *
 * Every rule below is one the desktop translator states, except the first. On the desktop a derived, transient
 * feature has no storage in generated code and so sends nothing; in Sapwood a derived feature the class does not
 * compute is stored in its slot and notifies like any other (Sapwood specification, *EObject contract*). So this
 * recorder does what the desktop never had to: it drops a notification on a feature Vellum does not store.
 *
 * What it does not handle it does not guess at: the notification is kept in {@link unhandled}, and a test asserts
 * that list is empty.
 */
export class VellumRecorder extends EContentAdapter {
  /** Operations recorded since the last {@link take}, in Vellum's wire form. */
  private pending: unknown[] = [];
  /** Notifications dropped because Vellum does not store their feature, for a test to look at. */
  readonly skipped: string[] = [];
  /** Notifications this recorder has no rule for. */
  readonly unhandled: string[] = [];
  /** Children a containment REMOVE has recorded as a reparent, so the ADD that is its second half is not recorded. */
  private readonly reparented = new Map<string, Move>();

  /** Watches `resource` and everything it contains. */
  static on(resource: Resource): VellumRecorder {
    const recorder = new VellumRecorder();
    resource.eAdapters().add(recorder);
    nameIn(resource);
    for (const root of resource.contents) remember(root as EObject);
    return recorder;
  }

  /** While true, notifications are followed (so new children are watched) but nothing is recorded. */
  private quiet = false;

  /**
   * Runs `write` without recording it: what ADR 0022's write-back applies is the workspace's state arriving in the
   * model, not an edit of the user's, so recording it would send it back as one.
   */
  suspended<T>(write: () => T): T {
    const was = this.quiet;
    this.quiet = true;
    try {
      return write();
    } finally {
      this.quiet = was;
      this.reparented.clear();
      // What the write placed in the resource has its IDs now: read them while it is there, so a later delete of it
      // names the element the workspace holds, not a new ID made for it once it has left the resource.
      const placed = this.placed.splice(0);
      if (!was) for (const object of placed) if (object.eResource() !== null) remember(object);
    }
  }

  /** Objects a suspended write placed in the resource, to be remembered once it is done. */
  private readonly placed: EObject[] = [];

  /**
   * The operations recorded since the last {@link take}, without forgetting them: for an app that shows what is not
   * handed to the workspace yet, such as which elements unsaved edits touched. A copy; changing it changes nothing.
   */
  peek(): readonly unknown[] {
    return [...this.pending];
  }

  /** The operations recorded since the last call, and forgets them. */
  take(): unknown[] {
    const out = this.pending;
    this.pending = [];
    return out;
  }

  override notifyChanged(n: Notification): void {
    super.notifyChanged(n); // follow containment, so new children are watched too
    if (this.quiet) {
      this.notePlaced(n);
      return;
    }
    if (n.isTouch || n.eventType === EventType.REMOVING_ADAPTER || n.eventType === EventType.RESOLVE) return;
    const { notifier, feature } = n;
    if (notifier instanceof Resource || feature === null) {
      this.unhandled.push(`${eventTypeName(n.eventType)} on a resource`);
      return;
    }
    const owner = notifier as EObject;
    if (isMapEntry(owner)) {
      this.mapEntry(owner, n);
      return;
    }
    if (!stored(owner, feature)) {
      // A member viewed through a feature map is recorded from the map's own notification, which follows it; any
      // other transient feature is not stored by Vellum, so a write to it changes nothing Vellum holds.
      if (owner.eClass().eGroupOf(feature) === null) this.skipped.push(`${owner.eClass().name}.${feature.name}`);
      return;
    }
    if (this.reparented.size > 0 && !movesContents(feature, n.eventType)) this.reparented.clear();
    if (isMapFeature(feature)) this.map(owner, feature, n);
    else if (feature.isFeatureMap) this.featureMap(owner, n);
    else if (feature instanceof EReference) this.reference(owner, feature, n);
    else if (feature instanceof EAttribute) this.attribute(owner, feature, n);
    else this.unhandled.push(`${eventTypeName(n.eventType)} on ${owner.eClass().name}.${feature.name}`);
  }

  /** While quiet: notes what a containment or resource ADD, ADD_MANY or SET placed, for {@link suspended}. */
  private notePlaced(n: Notification): void {
    const containing = n.notifier instanceof Resource || (n.feature instanceof EReference && n.feature.containment);
    if (!containing) return;
    const values = n.eventType === EventType.ADD_MANY ? (n.newValue as Iterable<unknown>)
      : n.eventType === EventType.ADD || n.eventType === EventType.SET ? [n.newValue] : [];
    for (const value of values ?? []) if (value && typeof value === "object" && "eClass" in value) this.placed.push(value as EObject);
  }

  private attribute(owner: EObject, attribute: EAttribute, n: Notification): void {
    const element = idOf(owner);
    const feature = attribute.name;
    if (!attribute.many) {
      if (n.eventType === EventType.SET || n.eventType === EventType.UNSET) {
        // Recorded as absent whenever the model no longer counts the attribute as set: an unset, and a set to the
        // default of a feature that is not unsettable. Vellum stores only what is set, as the mapper reads it
        // (eIsSet), so writing the default would leave head holding a value the model does not. Found by this spike's
        // eUnset of an enum, which Sapwood reports as a SET to the first literal.
        const newValue = n.eventType === EventType.UNSET || !owner.eIsSet(attribute) ? null : wireValue(attribute, n.newValue);
        // The old value likewise: absent when the model did not count it as set (Sapwood's wasSet follows eIsSet),
        // as the base element the mapper wrote holds nothing for it.
        const oldValue = n.wasSet ? wireValue(attribute, n.oldValue) : null;
        this.emit({ op: "attribute", element, feature, oldValue, newValue });
      } else this.unhandled.push(`${eventTypeName(n.eventType)} on the attribute ${owner.eClass().name}.${feature}`);
      return;
    }
    const values = (v: unknown) => (Array.isArray(v) ? v : [v]).map((x) => wireValue(attribute, x));
    switch (n.eventType) {
      case EventType.ADD:
      case EventType.ADD_MANY:
        this.emit({ op: "multiAttr", element, feature, isAdd: true, index: Math.max(n.position, 0), values: values(n.newValue), unique: attribute.unique });
        return;
      case EventType.REMOVE:
      case EventType.REMOVE_MANY:
        this.emit({ op: "multiAttr", element, feature, isAdd: false, index: Math.max(n.position, 0), values: values(n.oldValue), unique: attribute.unique });
        return;
      case EventType.MOVE:
        this.emit({ op: "moveAttr", element, feature, value: wireValue(attribute, n.newValue), oldIndex: n.oldValue as number, newIndex: n.position });
        return;
      default:
        this.unhandled.push(`${eventTypeName(n.eventType)} on the attribute list ${owner.eClass().name}.${feature}`);
    }
  }

  /** A put (an entry added) or a removal on a map-valued feature. The entry carries its key and value already. */
  private map(owner: EObject, feature: EReference, n: Notification): void {
    const element = idOf(owner);
    const entries = (v: unknown) => (Array.isArray(v) ? v : [v]) as EObject[];
    switch (n.eventType) {
      case EventType.ADD:
      case EventType.ADD_MANY:
        for (const entry of entries(n.newValue)) {
          const { key, value } = wireMapEntry(entry);
          this.emit({ op: "map", element, feature: feature.name, key, oldValue: null, newValue: value });
        }
        return;
      case EventType.REMOVE:
      case EventType.REMOVE_MANY:
        for (const entry of entries(n.oldValue)) {
          const { key, value } = wireMapEntry(entry);
          this.emit({ op: "map", element, feature: feature.name, key, oldValue: value, newValue: null });
        }
        return;
      case EventType.MOVE:
        return; // a map is unordered in Vellum, as on the desktop: moving an entry changes nothing it holds
      default:
        this.unhandled.push(`${eventTypeName(n.eventType)} on the map ${owner.eClass().name}.${feature.name}`);
    }
  }

  /** A change on an entry that is in a map: its value, as the desktop records it. Its key is not handled. */
  private mapEntry(entry: EObject, n: Notification): void {
    const owner = entry.eContainer();
    const via = entry.eContainmentFeature();
    if (owner === null || via === null || !isMapFeature(via)) return; // an entry not yet in a map: its put records it
    const valueFeature = entry.eClass().getEStructuralFeature("value")!;
    if (n.feature !== valueFeature || (n.eventType !== EventType.SET && n.eventType !== EventType.UNSET)) {
      this.unhandled.push(`${eventTypeName(n.eventType)} on a map entry's ${n.feature?.name}: only its value can change`);
      return;
    }
    const { key } = wireMapEntry(entry);
    this.emit({
      op: "map", element: idOf(owner), feature: via.name, key,
      oldValue: wireCell(valueFeature, n.oldValue), newValue: wireCell(valueFeature, n.newValue),
    });
  }

  private featureMap(owner: EObject, n: Notification): void {
    const entries = (values: unknown): FeatureMapEntry[] =>
      (Array.isArray(values) ? values : [values]).filter(isFeatureMapEntry) as FeatureMapEntry[];
    const entryOp = (entry: FeatureMapEntry, isAdd: boolean, index: number) => {
      const { feature, value } = wireEntry(entry);
      const op: Record<string, unknown> = {
        op: "featureMap", element: idOf(owner), feature: n.feature!.name, isAdd, index, entryFeature: feature, entryValue: value,
      };
      // The mark the merge reads to treat two users' same add as one. An app writing operations by hand must
      // remember it; here it is read from the member's declaration.
      if (entry.eStructuralFeature.unique) op.unique = true;
      this.emit(op);
    };
    switch (n.eventType) {
      case EventType.ADD:
      case EventType.ADD_MANY:
        entries(n.newValue).forEach((entry, i) => entryOp(entry, true, Math.max(n.position, 0) + i));
        return;
      case EventType.REMOVE:
      case EventType.REMOVE_MANY:
        for (const entry of entries(n.oldValue)) entryOp(entry, false, Math.max(n.position, 0));
        return;
      default:
        this.unhandled.push(`${eventTypeName(n.eventType)} on the feature map ${owner.eClass().name}.${n.feature!.name}`);
    }
  }

  private reference(owner: EObject, reference: EReference, n: Notification): void {
    const element = idOf(owner);
    const feature = reference.name as string;
    const opposite = reference.eOpposite?.name ?? null;
    const position = Math.max(n.position, 0);
    switch (n.eventType) {
      case EventType.SET:
      case EventType.UNSET: {
        if (reference.containment) {
          this.unhandled.push(`a single-valued containment ${feature}: not in the spike's metamodel`);
          return;
        }
        const id = (v: unknown) => (v ? idOf(v as EObject) : null);
        this.emit({ op: "singleRef", element, feature, bidirectional: opposite !== null, opposite, oldValue: id(n.oldValue), newValue: id(n.newValue) });
        return;
      }
      case EventType.ADD:
      case EventType.ADD_MANY: {
        const added = (n.eventType === EventType.ADD ? [n.newValue] : [...(n.newValue as Iterable<unknown>)]) as EObject[];
        // New objects: read the IDs of all of them while they are in the resource, since one can refer to the next.
        if (reference.containment) added.forEach((each) => remember(each));
        added.forEach((each, i) => this.added(owner, reference, each, position + i));
        return;
      }
      case EventType.REMOVE:
        this.removed(owner, reference, n.oldValue as EObject, position);
        return;
      case EventType.REMOVE_MANY: {
        // Where each was before any of them left, or null after a clear, which takes them all. Those before it have
        // gone by the time its own operation applies.
        const indices = n.newValue as readonly number[] | null;
        [...(n.oldValue as Iterable<unknown>)].forEach((each, i) =>
          this.removed(owner, reference, each as EObject, indices === null ? 0 : indices[i] - i));
        return;
      }
      case EventType.MOVE:
        this.emit({ op: "moveRef", element, feature, value: idOf(n.newValue as EObject), oldIndex: n.oldValue as number, newIndex: n.position });
        return;
      default:
        this.unhandled.push(`${eventTypeName(n.eventType)} on ${owner.eClass().name}.${feature}`);
    }
  }

  /** One object put in a reference list: its creation too, if it is contained and new. */
  private added(owner: EObject, reference: EReference, added: EObject, index: number): void {
    const element = idOf(owner);
    const addedId = idOf(added);
    const move = this.reparented.get(addedId);
    if (reference.containment && move?.to === `${element}.${reference.name}`) {
      this.reparented.delete(addedId); // the second half of a move the REMOVE already recorded
      move.operation.newIndex = index;
      if (move.doubt !== null) this.unhandled.splice(this.unhandled.indexOf(move.doubt), 1);
      return;
    }
    if (reference.containment) this.emit({ op: "createDelete", isDelete: false, elements: subtreeOf(added) });
    this.link(owner, reference, true, index, addedId);
  }

  /** One object taken out of a reference list: a move if it was contained and has a new container, or else a delete. */
  private removed(owner: EObject, reference: EReference, removed: EObject, index: number): void {
    const removedId = idOf(removed);
    if (reference.containment) {
      // By the time the remove is reported the object has its new container, if it has one: a move, not a delete.
      // Sapwood has done so since the fix for its issue #41, as Java EMF does; before it, this recorder held the
      // REMOVE until the next notification said which it was.
      const parent = removed.eContainer();
      const via = removed.eContainmentFeature();
      if (parent && via && !(parent === owner && via === reference)) {
        const there = parent.eGet(via);
        // The object is already in its new list when it moves alone, as on Java EMF: Sapwood has done so since the fix
        // for its issue #74. When several move at once the list does not hold them yet, and the add that follows says
        // where they went. Until it has, the index is in doubt, and is reported rather than guessed.
        const newIndex = via.many ? [...(there as Iterable<EObject>)].indexOf(removed) : 0;
        const doubt = newIndex < 0 ? `a move of ${removedId} whose new index the model does not know` : null;
        if (doubt !== null) this.unhandled.push(doubt);
        const operation = {
          op: "reparent", child: removedId, oldParent: idOf(owner), oldFeature: reference.name, oldIndex: index,
          newParent: idOf(parent), newFeature: via.name, newIndex: Math.max(newIndex, 0),
        };
        this.reparented.set(removedId, { to: `${idOf(parent)}.${via.name}`, operation, doubt });
        this.emit(operation);
        return;
      }
    }
    this.link(owner, reference, false, index, removedId);
    // No new container: a delete, with everything it contains. References other objects hold to it are left as they
    // are, as a plain removal leaves them in EMF; the workspace removes them when it commits.
    if (reference.containment) this.emit({ op: "createDelete", isDelete: true, elements: subtreeOf(removed) });
  }

  private link(owner: EObject, reference: EReference, isAdd: boolean, index: number, value: string): void {
    const opposite = reference.eOpposite?.name ?? null;
    this.emit({
      op: "multiRef", element: idOf(owner), feature: reference.name, bidirectional: opposite !== null, opposite,
      isAdd, index, values: [value], unique: reference.unique,
    });
  }

  private emit(op: unknown): void {
    this.pending.push(op);
  }
}

/** A move recorded from its REMOVE, until its ADD arrives. */
interface Move {
  /** The parent and feature the child went to. */
  readonly to: string;
  readonly operation: { newIndex: number };
  /** What {@link VellumRecorder.unhandled} says while the new index is not known, or null. */
  readonly doubt: string | null;
}

/**
 * Whether a notification can be one of those a single bulk move sends: a remove for each list that objects leave, then
 * the add for the list they join. What a remove recorded as moved is kept until that add, and no longer: kept past it,
 * it could hide a later add of the same object to the same list.
 */
function movesContents(feature: EStructuralFeature, type: EventType): boolean {
  return feature instanceof EReference && feature.containment && (type === EventType.ADD || type === EventType.ADD_MANY ||
    type === EventType.REMOVE || type === EventType.REMOVE_MANY);
}
