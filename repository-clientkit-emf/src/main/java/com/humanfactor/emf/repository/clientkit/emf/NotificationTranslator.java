package com.humanfactor.emf.repository.clientkit.emf;

import com.humanfactor.emf.repository.model.FeatureMapEntry;
import com.humanfactor.emf.repository.model.MapValue;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.FeatureMapMoveOperation;
import com.humanfactor.emf.repository.operation.FeatureMapOperation;
import com.humanfactor.emf.repository.operation.MAttributeMoveOperation;
import com.humanfactor.emf.repository.operation.MapOperation;
import com.humanfactor.emf.repository.operation.MReferenceMoveOperation;
import com.humanfactor.emf.repository.operation.MultiAttributeOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import com.humanfactor.emf.repository.operation.ReparentOperation;
import com.humanfactor.emf.repository.operation.SingleReferenceOperation;

import org.eclipse.emf.common.notify.Notification;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.util.FeatureMap;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Set;
import java.util.IdentityHashMap;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Translates a single EMF {@link Notification} into the corresponding repository operations, emitting each to a
 * sink. Pure over EMF core — no editing-domain or transaction dependency — so the notification-observing
 * recorders share one translation instead of copying it:
 *
 * <ul>
 *   <li>{@link NotificationChangeRecorder} feeds one notification at a time off an {@code EContentAdapter};</li>
 *   <li>{@link TransactionalChangeRecorder} feeds a committed transaction's whole notification batch.</li>
 * </ul>
 *
 * Callers filter {@link Notification#isTouch() touch} notifications; this only handles real changes.
 */
final class NotificationTranslator {

    private final EmfElementIds ids;

    /**
     * Children a containment REMOVE has just recorded as a {@link ReparentOperation}, keyed by id, each mapped to
     * the destination that operation names. The matching ADD is swallowed rather than recorded a second time.
     *
     * <h2>Why any state at all, when the REMOVE knows everything</h2>
     * It does, and that is measured: at the moment a containment REMOVE is <em>delivered</em>, EMF has already
     * re-parented the object, so {@code eContainer()} and {@code eContainmentFeature()} name the destination and
     * {@code eContainer()} is {@code null} for a plain removal. So the reparent is emitted from the REMOVE with no
     * look-ahead, and it is correct whether or not the ADD ever arrives — it was read off the model's real state,
     * not inferred from a notification that had not happened yet.
     *
     * <p>What needs remembering is only the other half: an ADD is <b>indistinguishable</b> from a genuine create
     * — {@code eContainer()} is the new owner either way — so without this, the reparent would be followed by an
     * add of the child it already moved.
     *
     * <p>Entries live for exactly one notification: {@link #translate} clears them unless the notification is a
     * containment ADD, which is the only thing that can match. Measured adjacency is what licenses that — a
     * cross-parent move fires REMOVE then ADD back to back, and a two-element move fires REMOVE_MANY then
     * ADD_MANY — and a marker that outlived its notification could swallow a later, genuine re-add of the same
     * child into the same feature.
     */
    private final Map<ModelElementId, Destination> justReparented;

    /** Where a reparent put a child: the owner and the containment feature on it. */
    private record Destination(ModelElementId parent, String feature) {
    }

    /**
     * The elements at the top of the resource, by identity. Moving one of them into a container is an ADD like any other,
     * and nothing in the notification says the element was in the project already; created a second time, it made the
     * server refuse the user's commit and every one after it. An element leaves the set when the add that placed it is
     * translated and not when the resource reports it gone, because EMF may send the two in either order.
     */
    private final Set<EObject> roots;

    /**
     * What a translator remembers between notifications. The translators over one
     * project's several models share one: moving an element from one model to another, or setting a two-way reference
     * between them, notifies in both resources, and is one edit.
     */
    static final class Moves {
        private final Map<ModelElementId, Destination> justReparented = new HashMap<>();
        private final Set<EObject> roots = Collections.newSetFromMap(new IdentityHashMap<>());
        /**
         * What the command stacks' recorders have not grouped yet, whichever model it is in: a command on one model's
         * stack may change another model too, and it is the other's recorder that is told.
         */
        private final List<AbstractOperation> buffer = new ArrayList<>();

        List<AbstractOperation> buffer() {
            return buffer;
        }
    }

    NotificationTranslator(EmfElementIds ids, Resource resource) {
        this.ids = ids;
        Moves moves = ids.sharedMoves() != null ? ids.sharedMoves() : new Moves();
        this.justReparented = moves.justReparented;
        this.roots = moves.roots;
        startFrom(resource);
    }

    /** Takes what is at the top of {@code resource} now as there already; for a recorder built before its model was. */
    void startFrom(Resource resource) {
        // This resource's only: the set may be shared with other models of the project.
        roots.removeIf(root -> root.eResource() == null || root.eResource() == resource);
        roots.addAll(resource.getContents());
    }

    /**
     * Takes which of {@code moved} are at the top of {@code resource} as there already, after an undo that put them
     * back. EMF puts one at the top before it takes it out of its container, so it was not seen to arrive.
     */
    void putBack(java.util.Set<ModelElementId> moved, Resource resource) {
        for (EObject top : resource.getContents()) {
            if (top.eContainer() == null && moved.contains(ids.known(top))) {
                roots.add(top);
            }
        }
    }

    /**
     * Records that {@code added} was put in a container: its creation, with its contents, or nothing if it was at the top of
     * the resource. One that is new and brings a former top element with it takes that one's place, content and all.
     */
    private void placed(EObject added, Consumer<AbstractOperation> sink) {
        if (roots.remove(added)) {
            return;
        }
        if (!roots.isEmpty()) {
            for (java.util.Iterator<EObject> contents = added.eAllContents(); contents.hasNext();) {
                EObject brought = contents.next();
                if (roots.remove(brought)) {
                    sink.accept(new CreateDeleteOperation(subtreeOf(brought), true));
                }
            }
        }
        sink.accept(new CreateDeleteOperation(subtreeOf(added), false));
    }

    void translate(Notification n, Consumer<AbstractOperation> sink) {
        if (!justReparented.isEmpty() && !movesContents(n)) {
            justReparented.clear();
        }
        Object notifier = n.getNotifier();
        if (notifier instanceof Resource) {
            translateResource(n, sink);
            return;
        }
        if (!(notifier instanceof EObject owner) || !(n.getFeature() instanceof EStructuralFeature feature)) {
            return;
        }
        if (EmfMaps.isMapEntry(owner)) {
            translateMapEntryChange(owner, feature, n, sink); // a value change on an existing map entry
            return;
        }
        if (feature instanceof EReference r && EmfMaps.isMapFeature(r)) {
            translateMapFeature(owner, r, n, sink);            // a put (new key) or remove on a map feature
            return;
        }
        if (EmfFeatureMaps.isFeatureMapMember(feature)) {
            return; // a derived member view — the group feature's own notification is authoritative
        }
        if (feature instanceof EAttribute fmGroup && EmfFeatureMaps.isFeatureMapFeature(fmGroup)) {
            translateFeatureMapFeature(owner, fmGroup, n, sink); // an add/remove on a feature-map group
            return;
        }
        if (feature instanceof EAttribute attribute) {
            translateAttribute(owner, attribute, n, sink);
        } else if (feature instanceof EReference reference) {
            translateReference(owner, reference, n, sink);
        }
    }

    // ---- FeatureMap (spec §4.1) ------------------------------------------------

    /** An add (ADD/ADD_MANY) or remove (REMOVE/REMOVE_MANY) of entries on a feature-map group feature. */
    private void translateFeatureMapFeature(EObject owner, EAttribute fmFeature, Notification n,
                                            Consumer<AbstractOperation> sink) {
        switch (n.getEventType()) {
            case Notification.ADD -> addEntry(owner, fmFeature, (FeatureMap.Entry) n.getNewValue(), n.getPosition(), sink);
            case Notification.ADD_MANY -> {
                int index = n.getPosition();
                for (Object entry : (List<?>) n.getNewValue()) {
                    addEntry(owner, fmFeature, (FeatureMap.Entry) entry, index++, sink);
                }
            }
            case Notification.REMOVE ->
                    removeEntry(owner, fmFeature, (FeatureMap.Entry) n.getOldValue(), n.getPosition(), sink);
            case Notification.REMOVE_MANY -> {
                // A contiguous range removed from getPosition(); each removal shifts the tail down, so the
                // same start index addresses the next entry in turn (mirrors the ordered entry list).
                int index = Math.max(n.getPosition(), 0);
                for (Object entry : (List<?>) n.getOldValue()) {
                    removeEntry(owner, fmFeature, (FeatureMap.Entry) entry, index, sink);
                }
            }
            // A reorder within the group — e.g. dragging a derived member (writers over people) in the editor,
            // which moves the backing entry inside the group. Indices are in the group's own coordinate space.
            case Notification.MOVE ->
                    moveEntry(owner, fmFeature, (FeatureMap.Entry) n.getNewValue(), (Integer) n.getOldValue(),
                            n.getPosition(), sink);
            default -> { /* SET/UNSET of a whole feature map: out of scope */ }
        }
    }

    /** A reorder of one group entry from {@code oldIndex} to {@code newIndex}; the contained element is preserved. */
    private void moveEntry(EObject owner, EAttribute fmFeature, FeatureMap.Entry raw, int oldIndex, int newIndex,
                           Consumer<AbstractOperation> sink) {
        FeatureMapEntry entry = EmfFeatureMaps.entryOf(raw, ids::of);
        sink.accept(new FeatureMapMoveOperation(ids.of(owner), fmFeature.getName(), entry, oldIndex, newIndex));
    }

    private void addEntry(EObject owner, EAttribute fmFeature, FeatureMap.Entry raw, int index,
                          Consumer<AbstractOperation> sink) {
        EStructuralFeature member = raw.getEStructuralFeature();
        FeatureMapEntry entry = EmfFeatureMaps.entryOf(raw, ids::of);
        // A contained member's value element is created before the entry op that references it by id.
        if (entry.isReference() && EmfFeatureMaps.isContainmentMember(member) && raw.getValue() instanceof EObject value) {
            placed(value, sink);
        }
        sink.accept(new FeatureMapOperation(ids.of(owner), fmFeature.getName(), true, index, entry, member.isUnique()));
    }

    private void removeEntry(EObject owner, EAttribute fmFeature, FeatureMap.Entry raw, int index,
                             Consumer<AbstractOperation> sink) {
        EStructuralFeature member = raw.getEStructuralFeature();
        FeatureMapEntry entry = EmfFeatureMaps.entryOf(raw, ids::of);
        sink.accept(new FeatureMapOperation(ids.of(owner), fmFeature.getName(), false, index, entry, member.isUnique()));
        // A contained member's value element is deleted after the entry op that released it.
        if (entry.isReference() && EmfFeatureMaps.isContainmentMember(member) && raw.getValue() instanceof EObject value) {
            sink.accept(new CreateDeleteOperation(subtreeOf(value), true));
        }
    }

    // ---- EMap (spec §4.1) ------------------------------------------------------

    /** A put of a new key (ADD) or a remove (REMOVE) on a map-valued feature. */
    private void translateMapFeature(EObject owner, EReference mapRef, Notification n,
                                     Consumer<AbstractOperation> sink) {
        switch (n.getEventType()) {
            case Notification.ADD -> putEntry(owner, mapRef, (EObject) n.getNewValue(), sink);
            case Notification.ADD_MANY -> {
                for (Object entry : (List<?>) n.getNewValue()) {
                    putEntry(owner, mapRef, (EObject) entry, sink);
                }
            }
            case Notification.REMOVE -> removeEntry(owner, mapRef, (EObject) n.getOldValue(), sink);
            case Notification.REMOVE_MANY -> {
                for (Object entry : (List<?>) n.getOldValue()) {
                    removeEntry(owner, mapRef, (EObject) entry, sink);
                }
            }
            default -> { /* SET/UNSET of a whole map, MOVE (maps are unordered): out of scope */ }
        }
    }

    private void putEntry(EObject owner, EReference mapRef, EObject entry, Consumer<AbstractOperation> sink) {
        Object key = EmfMaps.keyOf(mapRef, entry, ids::of);
        Object rawKey = entry.eGet(EmfMaps.keyFeature(mapRef));
        Object rawValue = entry.eGet(EmfMaps.valueFeature(mapRef));
        MapValue cell = EmfMaps.cellOf(mapRef, rawValue, ids::of);
        // A contained key or value element is created before the entry op that references it by id.
        if (EmfMaps.hasContainmentKey(mapRef) && rawKey instanceof EObject keyElement) {
            placed(keyElement, sink);
        }
        if (cell.isReference() && EmfMaps.hasContainmentValue(mapRef) && rawValue instanceof EObject value) {
            placed(value, sink);
        }
        sink.accept(new MapOperation(ids.of(owner), mapRef.getName(), key, null, cell));
    }

    private void removeEntry(EObject owner, EReference mapRef, EObject entry, Consumer<AbstractOperation> sink) {
        Object key = EmfMaps.keyOf(mapRef, entry, ids::of);
        Object rawKey = entry.eGet(EmfMaps.keyFeature(mapRef));
        Object rawValue = entry.eGet(EmfMaps.valueFeature(mapRef));
        MapValue cell = EmfMaps.cellOf(mapRef, rawValue, ids::of);
        sink.accept(new MapOperation(ids.of(owner), mapRef.getName(), key, cell, null));
        // A contained key or value element is deleted after the entry op that released it.
        if (cell.isReference() && EmfMaps.hasContainmentValue(mapRef) && rawValue instanceof EObject value) {
            sink.accept(new CreateDeleteOperation(subtreeOf(value), true));
        }
        if (EmfMaps.hasContainmentKey(mapRef) && rawKey instanceof EObject keyElement) {
            sink.accept(new CreateDeleteOperation(subtreeOf(keyElement), true));
        }
    }

    /** A value change on an existing map entry (notifier is the entry EObject). */
    private void translateMapEntryChange(EObject entry, EStructuralFeature feature, Notification n,
                                         Consumer<AbstractOperation> sink) {
        EObject owner = entry.eContainer();
        EReference mapRef = entry.eContainmentFeature();
        if (owner == null || mapRef == null
                || !EmfMaps.isMapFeature(mapRef) || !feature.equals(EmfMaps.valueFeature(mapRef))) {
            return; // only value changes on a real map entry (key mutation is unsupported)
        }
        if (n.getEventType() != Notification.SET && n.getEventType() != Notification.UNSET) {
            return;
        }
        Object key = EmfMaps.keyOf(mapRef, entry, ids::of);
        sink.accept(new MapOperation(ids.of(owner), mapRef.getName(), key,
                EmfMaps.cellOf(mapRef, n.getOldValue(), ids::of), EmfMaps.cellOf(mapRef, n.getNewValue(), ids::of)));
    }

    private void translateAttribute(EObject owner, EAttribute attribute, Notification n,
                                    Consumer<AbstractOperation> sink) {
        if (attribute.isMany()) {
            translateManyAttribute(owner, attribute, n, sink);
            return;
        }
        switch (n.getEventType()) {
            // An attribute that is not set, in EMF's sense, is absent from the element the mapper writes, so it is
            // recorded as absent here too, whatever value EMF reports for it: a non-unsettable attribute at its
            // default, or any attribute just unset. Recording the default instead left head holding a value the
            // author's own replica does not (ADR 0022's recorder parity gate found it on an unset enum).
            case Notification.SET, Notification.UNSET -> sink.accept(new AttributeOperation(
                    ids.of(owner), attribute.getName(),
                    n.wasSet() ? EmfEnums.toStorable(attribute, n.getOldValue()) : null,
                    isSetAfter(attribute, n) ? EmfEnums.toStorable(attribute, n.getNewValue()) : null));
            default -> { /* ignore */ }
        }
    }

    /**
     * Whether {@code attribute} is set once {@code n} has happened. An unsettable attribute is set by any SET, even to
     * its default, and unset only by an UNSET; {@link Notification#isReset()} answers true for a SET to the default
     * whatever the feature, so it is consulted only for an attribute that is not unsettable.
     */
    private static boolean isSetAfter(EAttribute attribute, Notification n) {
        if (n.getEventType() == Notification.UNSET) {
            return false;
        }
        return attribute.isUnsettable() || !n.isReset();
    }

    /** An add/remove/move on a many-valued attribute — the datatype analogue of a multi-reference edit. */
    private void translateManyAttribute(EObject owner, EAttribute attribute, Notification n,
                                        Consumer<AbstractOperation> sink) {
        String feature = attribute.getName();
        boolean unique = attribute.isUnique(); // a set (EDataTypeUniqueEList) vs a bag; carried so the merge set-unions
        switch (n.getEventType()) {
            case Notification.ADD -> sink.accept(new MultiAttributeOperation(ids.of(owner), feature, true, position(n),
                    java.util.Collections.singletonList(EmfEnums.toStorable(attribute, n.getNewValue())), unique));
            case Notification.ADD_MANY -> sink.accept(new MultiAttributeOperation(ids.of(owner), feature,
                    true, position(n), storableList(attribute, n.getNewValue()), unique));
            case Notification.REMOVE -> sink.accept(new MultiAttributeOperation(ids.of(owner), feature, false, position(n),
                    java.util.Collections.singletonList(EmfEnums.toStorable(attribute, n.getOldValue())), unique));
            case Notification.REMOVE_MANY -> sink.accept(new MultiAttributeOperation(ids.of(owner), feature,
                    false, position(n), storableList(attribute, n.getOldValue()), unique));
            case Notification.MOVE -> sink.accept(new MAttributeMoveOperation(ids.of(owner), feature,
                    EmfEnums.toStorable(attribute, n.getNewValue()), (Integer) n.getOldValue(), position(n)));
            default -> { /* SET/UNSET of a whole list: out of scope */ }
        }
    }

    private static List<Object> storableList(EAttribute attribute, Object rawList) {
        List<Object> out = new java.util.ArrayList<>();
        for (Object value : (List<?>) rawList) {
            out.add(EmfEnums.toStorable(attribute, value));
        }
        return out;
    }

    private void translateReference(EObject owner, EReference reference, Notification n,
                                    Consumer<AbstractOperation> sink) {
        String feature = reference.getName();
        String opposite = EmfModelMapper.oppositeFeatureName(reference);
        switch (n.getEventType()) {
            case Notification.SET, Notification.UNSET -> set(owner, reference, feature, opposite, n, sink);
            case Notification.ADD -> add(owner, reference, feature, (EObject) n.getNewValue(), position(n), sink);
            case Notification.ADD_MANY -> {
                int pos = position(n);
                for (Object added : (List<?>) n.getNewValue()) {
                    add(owner, reference, feature, (EObject) added, pos++, sink);
                }
            }
            case Notification.REMOVE -> remove(owner, reference, feature, (EObject) n.getOldValue(), position(n), sink);
            case Notification.REMOVE_MANY -> {
                for (Object removed : (List<?>) n.getOldValue()) {
                    remove(owner, reference, feature, (EObject) removed, position(n), sink);
                }
            }
            case Notification.MOVE -> sink.accept(new MReferenceMoveOperation(
                    ids.of(owner), feature, ids.of((EObject) n.getNewValue()),
                    (Integer) n.getOldValue(), position(n)));
            default -> { /* ignore */ }
        }
    }

    private void translateResource(Notification n, Consumer<AbstractOperation> sink) {
        if (n.getFeatureID(Resource.class) != Resource.RESOURCE__CONTENTS) {
            return;
        }
        switch (n.getEventType()) {
            case Notification.ADD -> atTheTop((EObject) n.getNewValue(), sink);
            case Notification.ADD_MANY -> ((List<?>) n.getNewValue()).forEach(o -> atTheTop((EObject) o, sink));
            case Notification.REMOVE -> offTheTop((EObject) n.getOldValue(), sink);
            case Notification.REMOVE_MANY -> ((List<?>) n.getOldValue()).forEach(o -> offTheTop((EObject) o, sink));
            case Notification.SET -> {
                offTheTop((EObject) n.getOldValue(), sink);
                atTheTop((EObject) n.getNewValue(), sink);
            }
            default -> { /* MOVE: the order of the top elements is not part of the model */ }
        }
    }

    private void atTheTop(EObject added, Consumer<AbstractOperation> sink) {
        EObject container = added.eContainer();
        if (container != null && container.eResource() == added.eResource()) {
            // Put at the top and still in its container, which a containment that resolves proxies allows: it would be
            // written in a file of its own. In the project nothing has moved.
            return;
        }
        placed(added, sink);
        roots.add(added);
    }

    private void offTheTop(EObject removed, Consumer<AbstractOperation> sink) {
        if (removed.eContainer() == null) {
            roots.remove(removed);
            sink.accept(new CreateDeleteOperation(subtreeOf(removed), true));
        }
        // else: it left the roots for a container, so it is still in the model; the containment's own ADD
        // says where (placed). EMF sends this for a containment that does not resolve proxies, and EmfProject
        // sends it for one that does (EmfProject#settle). Recorded as a delete, the replay lost the element.
    }

    /**
     * Whether {@code n} can be part of a move: a containment that something leaves or joins. A reparent's marker is kept
     * through these and cleared by anything else, since one kept past its own move could hide a later add.
     *
     * <p>Something leaving counts as well as something joining. {@code addAll} on children of two parents sends a
     * {@code REMOVE} from each and only then the {@code ADD_MANY}; when a remove cleared the marker of the one before it,
     * every child but the last parent's was recorded as moved and then created again.
     *
     * <p>{@code SET} and {@code UNSET} count because a single-valued containment is left and joined by them, not by
     * {@code REMOVE} and {@code ADD}.
     */
    private static boolean movesContents(Notification n) {
        if (!(n.getFeature() instanceof EReference r) || !r.isContainment()) {
            return false;
        }
        return switch (n.getEventType()) {
            case Notification.ADD, Notification.ADD_MANY, Notification.REMOVE, Notification.REMOVE_MANY,
                    Notification.SET, Notification.UNSET -> true;
            default -> false;
        };
    }

    /**
     * The element and everything it contains, root first.
     *
     * <p>{@link CreateDeleteOperation}'s contract has always been the element "together with its contents", and it
     * takes a list to carry them; every caller here passed one element. So a subtree attached in one go — the shape
     * a builder produces, where the children are added while the parent is still detached and no notification is
     * fired for them — was created on the server as its root alone, with the root's own containment links pointing
     * at elements that did not exist.
     *
     * <p>The links themselves were never the problem: {@link EmfModelMapper#toModelElement} already writes a
     * containment reference as the child's id, so once the child element exists the edge is there. What was missing
     * was the child.
     *
     * <p>Map entries are skipped and not pruned: an {@code EMap} entry is folded into its owner's map cell rather
     * than being an element of its own, but a containment key or value <em>under</em> that entry is an element, and
     * the walk has to reach it.
     */
    /**
     * {@code root} and everything it contains, each once. Walked with a visited set rather than {@code eAllContents},
     * because EMF does not refuse a containment cycle and {@code eAllContents} goes round one for ever: a merged head
     * can hold one (design ledger, 2026-09-17), applying it to a live model made one, and this walk — which runs on
     * every notification, recorded or not — filled the heap in under a second (design ledger, 2026-12-09). The merge
     * no longer composes one on a live model; a head another client merged can still carry one, and this is what
     * keeps it from hanging the workbench.
     */
    private List<ModelElement> subtreeOf(EObject root) {
        List<ModelElement> elements = new ArrayList<>();
        java.util.Set<EObject> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        java.util.ArrayDeque<EObject> stack = new java.util.ArrayDeque<>();
        seen.add(root);
        elements.add(EmfModelMapper.toModelElement(root, ids::of, ids.typeNames()));
        pushContents(root, stack);
        while (!stack.isEmpty()) {
            EObject child = stack.pop();
            if (!seen.add(child)) {
                continue;
            }
            if (!EmfMaps.isMapEntry(child)) {
                elements.add(EmfModelMapper.toModelElement(child, ids::of, ids.typeNames()));
            }
            pushContents(child, stack);
        }
        return elements;
    }

    /** {@code parent}'s contents onto {@code stack} so that they pop in document order, as {@code eAllContents} visits. */
    private static void pushContents(EObject parent, java.util.ArrayDeque<EObject> stack) {
        List<EObject> contents = parent.eContents();
        for (int i = contents.size() - 1; i >= 0; i--) {
            stack.push(contents.get(i));
        }
    }

    /**
     * A SET on a containment reference creates what it links and deletes what it displaces; on a cross-reference
     * it only re-points the link.
     *
     * <h2>What it did before, and what that cost</h2>
     * It emitted the {@link SingleReferenceOperation} alone, whatever the reference was. A {@code SET} is the only
     * shape a single-valued reference ever takes, so a child put into a single-valued containment was <b>linked on
     * the server and never created there</b>, and one cleared out of it was unlinked and left behind as an orphan.
     * The many-valued path had emitted the create and the delete since the beginning; this one had never been given
     * them, and nothing paired the two paths to notice.
     *
     * <p>Not a corner. A downstream model found it on {@code AudioFile.binding} — a single-valued containment
     * holding the path a file lives at — where every file one client imported reached every other client with no
     * binding at all, and a fresh checkout agreed, because the element had never existed. What a project is shared
     * with survived, because sharing sends a whole model rather than a change; it was everything created afterwards
     * that was lost.
     *
     * <h2>The order is create, link, delete</h2>
     * The create comes first because the link names the child by id and an operation stream is replayed in order.
     * The delete comes last for the same reason from the other side: the displaced child is still referenced by the
     * owner until the link moves off it.
     *
     * <p>The displaced child may have gone to another parent rather than out of the tree, which is a reparent and
     * not a delete — the same question {@link #remove} asks, asked the same way and answered from the same state.
     */
    private void set(EObject owner, EReference reference, String feature, String opposite, Notification n,
                     Consumer<AbstractOperation> sink) {
        EObject added = n.getNewValue() instanceof EObject eo ? eo : null;
        EObject removed = n.getOldValue() instanceof EObject eo ? eo : null;

        ReparentOperation move = null;
        if (reference.isContainment() && removed != null) {
            move = reparentOf(owner, reference, feature, removed, position(n));
            if (move != null) {
                justReparented.put(move.child(), new Destination(move.newParent(), move.newFeature()));
                sink.accept(move);
            }
        }
        if (reference.isContainment() && added != null
                && !new Destination(ids.of(owner), feature).equals(justReparented.remove(ids.of(added)))) {
            placed(added, sink);
        }
        sink.accept(new SingleReferenceOperation(
                ids.of(owner), feature, opposite != null, opposite, refId(removed), refId(added)));
        if (reference.isContainment() && removed != null && move == null) {
            sink.accept(new CreateDeleteOperation(subtreeOf(removed), true));
        }
    }

    /**
     * A containment add both creates the element and links it; a cross-ref add only links.
     *
     * <p>Unless the preceding REMOVE already recorded this exact move as a {@link ReparentOperation}, in which
     * case the add is the second half of one operation and is dropped.
     */
    private void add(EObject owner, EReference reference, String feature, EObject added, int index,
                     Consumer<AbstractOperation> sink) {
        ModelElementId addedId = ids.of(added);
        if (reference.isContainment()
                && new Destination(ids.of(owner), feature).equals(justReparented.remove(addedId))) {
            return; // already recorded, as one operation, by the remove that started the move
        }
        if (reference.isContainment()) {
            placed(added, sink);
        }
        String opposite = EmfModelMapper.oppositeFeatureName(reference);
        sink.accept(new MultiReferenceOperation(
                ids.of(owner), feature, opposite != null, opposite, true, index, List.of(addedId)));
    }

    /**
     * A containment remove both unlinks the element and deletes it; a cross-ref remove only unlinks.
     *
     * <p><b>Unless the element has landed in another container</b>, which makes this half of a reparent rather
     * than a delete — see {@link #reparentOf}.
     */
    private void remove(EObject owner, EReference reference, String feature, EObject removed, int index,
                        Consumer<AbstractOperation> sink) {
        if (reference.isContainment()) {
            ReparentOperation move = reparentOf(owner, reference, feature, removed, index);
            if (move != null) {
                justReparented.put(move.child(), new Destination(move.newParent(), move.newFeature()));
                sink.accept(move);
                return;
            }
        }
        String opposite = EmfModelMapper.oppositeFeatureName(reference);
        sink.accept(new MultiReferenceOperation(
                ids.of(owner), feature, opposite != null, opposite, false, index, List.of(ids.of(removed))));
        if (reference.isContainment()) {
            sink.accept(new CreateDeleteOperation(subtreeOf(removed), true));
        }
    }

    /**
     * The move this containment remove is really half of, or {@code null} when it is a genuine removal.
     *
     * <h2>The state is EMF's, not ours</h2>
     * By the time a containment REMOVE is delivered, EMF has already attached the object to its new parent. So
     * {@code eContainer()} answers the question directly: non-null means the object went somewhere, null means it
     * left the tree. Measured, not assumed, and measured across the shapes that matter — a cross-parent move, a
     * move to a different containment feature on the <em>same</em> parent, a two-element {@code addAll}, and a
     * plain {@code EcoreUtil.remove}.
     *
     * <h2>What it used to record instead</h2>
     * Four operations: unlink from the old parent, <b>delete</b> the child, <b>re-create</b> it, link to the new
     * parent. That replays to the right state — but the delete/create pair means a move was indistinguishable
     * from destroying an element and making a new one with the same id, and the two multi-reference ops sat on
     * two different owners, which is precisely the shape {@link ReparentOperation} exists because the conflict
     * detector cannot pair. An EMF user dragging a node between parents now produces an operation two actors can
     * be asked about.
     *
     * <p>Returns {@code null} when the destination is the feature this remove is on — nothing moved, and EMF
     * reports a genuine reorder as MOVE rather than as a remove/add pair — and when the new containment feature
     * is somehow absent.
     */
    private ReparentOperation reparentOf(EObject owner, EReference reference, String feature, EObject removed,
                                         int oldIndex) {
        EObject newParent = removed.eContainer();
        EReference newReference = removed.eContainmentFeature();
        if (newParent == null || newReference == null) {
            return null; // left the tree: a real delete
        }
        if (newParent == owner && newReference == reference) {
            return null; // still here, by this feature — not a move this operation can describe
        }
        Object destination = newParent.eGet(newReference);
        int newIndex = destination instanceof List<?> many ? many.indexOf(removed) : 0;
        return new ReparentOperation(ids.of(removed), ids.of(owner), feature, oldIndex,
                ids.of(newParent), newReference.getName(), Math.max(newIndex, 0));
    }

    private ModelElementId refId(Object value) {
        return value instanceof EObject eo ? ids.of(eo) : null;
    }

    private static int position(Notification n) {
        return Math.max(n.getPosition(), 0);
    }
}
