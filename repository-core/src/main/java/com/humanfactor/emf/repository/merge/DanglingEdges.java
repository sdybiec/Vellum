package com.humanfactor.emf.repository.merge;

import com.humanfactor.emf.repository.model.FeatureMapEntry;
import com.humanfactor.emf.repository.model.MapValue;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.FeatureMapOperation;
import com.humanfactor.emf.repository.operation.MapOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Edges that name an element the project no longer holds, and the operations that remove them.
 *
 * <p>Two callers, one rule — <i>a delete is authoritative over references to what it deleted</i>:
 * <ul>
 *   <li>the <b>merge</b>, after it applies an incoming delete under a local reference (spec §9.3), where this began as
 *       {@code Merger.scrubDanglingReferences};</li>
 *   <li>a <b>commit</b> whose batch deletes something. A live EMF model's plain remove — what EMF's Cut does, so the item
 *       can be pasted back with its references whole — leaves other references pointing at the removed object. The
 *       recorder writes the remove and nothing for those references, and the server, which validates what operations
 *       name rather than the state they leave, accepted the batch: head then held a dangling edge, which a live model
 *       built fresh from disk cannot hold and one updated step by step does, so two replicas of one head differed
 *       (design ledger, 2026-12-09). A commit is where EMF itself insists on resolution — it will not save a resource
 *       with a dangling reference — so that is where the scrub runs. Cutting, committing and only then pasting loses
 *       the references to the pasted item; that was the decision, recorded with it.</li>
 * </ul>
 */
public final class DanglingEdges {

    private DanglingEdges() {
    }

    /** Whether any operation in {@code ops}, at any depth, deletes an element. */
    public static boolean deletesSomething(List<AbstractOperation> ops) {
        for (AbstractOperation op : ops) {
            if (op instanceof CreateDeleteOperation cd && cd.isDelete()) {
                return true;
            }
            if (op instanceof CompositeOperation composite && deletesSomething(composite.subOperations())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Removes every edge that names an element no longer present in {@code workspace}, applying each removal and
     * returning the removal operations so the commit carries the same scrub. Single- and multi-valued references
     * alike are stored as ordered id lists, so one uniform positional remove ({@link MultiReferenceOperation}) cleans
     * both; duplicate dangling values are removed one at a time. Removing an edge never deletes an element, so a
     * single pass over the present elements reaches a fixpoint.
     *
     * <p><b>"Every edge" is four structures, not one.</b> This walked {@code allReferences()} only, so a
     * delete-vs-reference merge left a feature-map entry or a keyed-map entry pointing at the element the merge had
     * just deleted — and reported {@code isMerged() == true} while doing it. The merged workspace was
     * referentially inconsistent and {@code mergedPending} carried no scrub for the edge, so the re-commit did not
     * repair it either. This is the merge-time twin of the same omission in the client's delete scrub and in the
     * integrity constraint that was supposed to catch both.
     */
    public static List<AbstractOperation> scrub(Project workspace) {
        Set<ModelElementId> present = new LinkedHashSet<>();
        for (ModelElementId id : workspace.elementIds()) {
            present.add(id);
        }
        List<AbstractOperation> scrubs = new ArrayList<>();
        Predicate<ModelElementId> dangling = target -> !present.contains(target);
        for (ModelElementId id : new ArrayList<>(present)) {
            // Read first, and ask for the element to write only when it holds something to remove: an overlay copies
            // what it is asked for, and a walk that asked for everything would copy the whole model into it.
            if (namesAny(workspace.elementForReading(id), dangling)) {
                scrubElement(workspace, id, dangling, scrubs);
            }
        }
        return scrubs;
    }

    /**
     * Removes the edges naming {@code gone} — elements a commit's batch deleted — from the elements that hold them, and
     * nothing else; returns the removals, each applied.
     *
     * <p>The commit's form of {@link #scrub}, narrowed. {@link #scrub} walks every element, which on a 628,146-element
     * live model held the display thread for 0.7–0.9 s on every commit that deleted something (design ledger,
     * 2026-12-09). This asks the project which elements hold an edge to what was deleted ({@link Project#referrersOf})
     * and looks only there. A live EMF model answers from an inverse-reference index; any other project answers by
     * walking, which costs what {@link #scrub} did. An id in {@code gone} that the project holds again — cut and pasted
     * inside one batch — names nothing dangling and is left alone. Edges to other absent elements, which the batch did
     * not delete, are not this commit's to resolve.
     */
    public static List<AbstractOperation> scrubEdgesTo(Project workspace, Set<ModelElementId> gone) {
        Set<ModelElementId> absent = new LinkedHashSet<>();
        for (ModelElementId id : gone) {
            if (!workspace.contains(id)) {
                absent.add(id);
            }
        }
        List<AbstractOperation> scrubs = new ArrayList<>();
        if (absent.isEmpty()) {
            return scrubs;
        }
        // Sorted, so the batch's removals come out in one order whichever order an index happens to answer in.
        List<ModelElementId> referrers = new ArrayList<>(workspace.referrersOf(absent));
        referrers.sort(java.util.Comparator.comparing(ModelElementId::value));
        for (ModelElementId id : referrers) {
            if (workspace.contains(id)) {
                scrubElement(workspace, id, absent::contains, scrubs);
            }
        }
        return scrubs;
    }

    /** Whether any operation in {@code ops}, at any depth, creates or deletes an element: else nothing to scrub. */
    public static boolean createsOrDeletes(List<AbstractOperation> ops) {
        for (AbstractOperation op : ops) {
            if (op instanceof CreateDeleteOperation
                    || op instanceof CompositeOperation composite && createsOrDeletes(composite.subOperations())) {
                return true;
            }
        }
        return false;
    }

    /**
     * What a commit of {@code ops} removes before it sends them: every edge to an element they delete, and every edge an
     * element they create brought to one the project does not hold. The second is a pasted item. It was cut with its
     * references whole, and what one of them names has been deleted since, by this user or another; the server refuses
     * a create that names it, on every retry.
     */
    public static List<AbstractOperation> scrubForCommit(Project workspace, List<AbstractOperation> ops) {
        List<AbstractOperation> scrubs = new ArrayList<>(scrubEdgesTo(workspace, deletedBy(ops)));
        Predicate<ModelElementId> dangling = target -> !workspace.contains(target);
        Set<ModelElementId> created = new LinkedHashSet<>();
        collectCreatedNaming(ops, dangling, created);
        for (ModelElementId id : created) {
            if (workspace.contains(id)) {
                scrubElement(workspace, id, dangling, scrubs);
            }
        }
        return scrubs;
    }

    /** The elements {@code ops} create, at any depth, whose create itself names a {@code dangling} one. */
    private static void collectCreatedNaming(List<AbstractOperation> ops, Predicate<ModelElementId> dangling,
                                             Set<ModelElementId> into) {
        for (AbstractOperation op : ops) {
            if (op instanceof CreateDeleteOperation cd && !cd.isDelete()) {
                for (ModelElement element : cd.elements()) {
                    if (namesAny(element, dangling)) {
                        into.add(element.id());
                    }
                }
            } else if (op instanceof CompositeOperation composite) {
                collectCreatedNaming(composite.subOperations(), dangling, into);
            }
        }
    }

    private static boolean namesAny(ModelElement element, Predicate<ModelElementId> dangling) {
        if (element == null) {
            return false;
        }
        for (List<ModelElementId> refs : element.allReferences().values()) {
            for (ModelElementId ref : refs) {
                if (dangling.test(ref)) {
                    return true;
                }
            }
        }
        for (List<FeatureMapEntry> entries : element.allFeatureMaps().values()) {
            for (FeatureMapEntry entry : entries) {
                if (entry.isReference() && dangling.test(entry.value().reference())) {
                    return true;
                }
            }
        }
        for (Map<Object, MapValue> map : element.allMaps().values()) {
            for (Map.Entry<Object, MapValue> e : map.entrySet()) {
                if (e.getKey() instanceof ModelElementId key && dangling.test(key)) {
                    return true;
                }
                if (e.getValue() != null && e.getValue().isReference() && dangling.test(e.getValue().reference())) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Every element id that a batch's deletes name, at any depth: what a commit that carries it deletes. */
    public static Set<ModelElementId> deletedBy(List<AbstractOperation> ops) {
        Set<ModelElementId> ids = new LinkedHashSet<>();
        collectDeleted(ops, ids);
        return ids;
    }

    private static void collectDeleted(List<AbstractOperation> ops, Set<ModelElementId> into) {
        for (AbstractOperation op : ops) {
            if (op instanceof CreateDeleteOperation cd && cd.isDelete()) {
                for (ModelElement element : cd.elements()) {
                    into.add(element.id());
                }
            } else if (op instanceof CompositeOperation composite) {
                collectDeleted(composite.subOperations(), into);
            }
        }
    }

    /** Removes {@code id}'s edges whose target is {@code dangling}, in all four structures, applying each removal. */
    private static void scrubElement(Project workspace, ModelElementId id, Predicate<ModelElementId> dangling,
                                     List<AbstractOperation> scrubs) {
        ModelElement element = workspace.element(id);
        for (String feature : new ArrayList<>(element.allReferences().keySet())) {
            int idx;
            while ((idx = firstDangling(element.references(feature), dangling)) >= 0) {
                ModelElementId target = element.references(feature).get(idx);
                AbstractOperation scrub = new MultiReferenceOperation(id, feature, false, idx, List.of(target));
                scrub.apply(workspace);
                scrubs.add(scrub);
            }
        }
        scrubDanglingFeatureMapEntries(workspace, element, id, dangling, scrubs);
        scrubDanglingMapEntries(workspace, element, id, dangling, scrubs);
    }

    /**
     * Feature-map entries whose value references an absent element. Removed highest index first: a
     * {@link FeatureMapOperation} records the index it removed at, and taking a lower index first would shift every
     * entry after it, invalidating the indices the later operations carry.
     */
    private static void scrubDanglingFeatureMapEntries(Project workspace, ModelElement element, ModelElementId id,
                                                       Predicate<ModelElementId> dangling,
                                                       List<AbstractOperation> scrubs) {
        for (String feature : new ArrayList<>(element.allFeatureMaps().keySet())) {
            List<FeatureMapEntry> entries = element.featureMap(feature);
            for (int i = entries.size() - 1; i >= 0; i--) {
                FeatureMapEntry entry = entries.get(i);
                if (entry.isReference() && dangling.test(entry.value().reference())) {
                    AbstractOperation scrub = new FeatureMapOperation(id, feature, false, i, entry);
                    scrub.apply(workspace);
                    scrubs.add(scrub);
                }
            }
        }
    }

    /**
     * Keyed-map entries whose value <i>or key</i> references an absent element — this model permits
     * {@code ModelElementId} keys, so the key is an edge too, and it is the one that does not look like one.
     */
    private static void scrubDanglingMapEntries(Project workspace, ModelElement element, ModelElementId id,
                                                Predicate<ModelElementId> dangling, List<AbstractOperation> scrubs) {
        for (String feature : new ArrayList<>(element.allMaps().keySet())) {
            for (Map.Entry<Object, MapValue> e : new ArrayList<>(element.mapValues(feature).entrySet())) {
                MapValue value = e.getValue();
                boolean danglingKey = e.getKey() instanceof ModelElementId k && dangling.test(k);
                boolean danglingValue = value != null && value.isReference() && dangling.test(value.reference());
                if (danglingKey || danglingValue) {
                    AbstractOperation scrub = new MapOperation(id, feature, e.getKey(), value, null);
                    scrub.apply(workspace);
                    scrubs.add(scrub);
                }
            }
        }
    }

    /** The index of the first value that is {@code dangling}, or {@code -1} if none is. */
    private static int firstDangling(List<ModelElementId> refs, Predicate<ModelElementId> dangling) {
        for (int i = 0; i < refs.size(); i++) {
            if (dangling.test(refs.get(i))) {
                return i;
            }
        }
        return -1;
    }
}
