package com.humanfactor.emf.repository.merge;

import com.humanfactor.emf.repository.conflict.Conflict;
import com.humanfactor.emf.repository.conflict.Severity;
import com.humanfactor.emf.repository.model.KeyFacts;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.FeatureOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import com.humanfactor.emf.repository.operation.ReferenceOperation;
import com.humanfactor.emf.repository.operation.ReparentOperation;
import com.humanfactor.emf.repository.validate.DuplicateKeys;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The conflicts no pair of operations shows: two elements of one list that have the same {@code eKeys} only once both
 * sides' edits are in (design note {@code docs/design/ekeys-support.md}, step 2).
 *
 * <h2>Why the state and not the operations</h2>
 * One user adds an Ada to a department while another renames its Bob to Ada. Neither operation names the other's
 * element, the list, or the whole key, so nothing that compares the two finds it. The merged state does: the list holds
 * two Adas, my copy held one, and head holds one. That is the test, and it is the one the server applies to a commit:
 * a duplicate either side already had is not this merge's to ask about.
 *
 * <h2>What it costs</h2>
 * Nothing where no list has keys. Where one does, still nothing unless <em>both</em> sides added to such a list or set
 * an attribute that is a key, since one side alone cannot make a duplicate that the other's state lacked. Only then is
 * the merge replayed once on a scratch overlay, and only a duplicate found there asks for head's state as well.
 *
 * <p>Two elements with no key set at all are not a conflict, though the validator reports them as EMF does: two users
 * who each add a blank row have not disagreed about anything.
 */
final class DuplicatesOfTheMerge {

    private final KeyFacts keys;
    private final Project mine;
    private final Edits local;
    private final Edits incoming;

    private DuplicatesOfTheMerge(KeyFacts keys, Project mine, List<AbstractOperation> local,
                                 List<AbstractOperation> incoming) {
        this.keys = keys;
        this.mine = mine;
        this.local = new Edits(local);
        this.incoming = new Edits(incoming);
    }

    /**
     * The hard conflicts between {@code local} and {@code incoming} that a duplicate key makes.
     *
     * @param mine   my working copy, before the merge
     * @param merged the state with every local edit kept; asked for only when both sides touched keys
     * @param head   the state with none of them; asked for only when {@code merged} holds a duplicate mine did not
     */
    static List<Conflict> between(List<AbstractOperation> local, List<AbstractOperation> incoming, KeyFacts keys,
                                  Project mine, Supplier<Project> merged, Supplier<Project> head) {
        if (local.isEmpty() || incoming.isEmpty() || keys.keyAttributes().isEmpty()) {
            return List.of();
        }
        DuplicatesOfTheMerge check = new DuplicatesOfTheMerge(keys, mine, local, incoming);
        return check.local.touchKeys() && check.incoming.touchKeys() ? check.in(merged.get(), head) : List.of();
    }

    private List<Conflict> in(Project merged, Supplier<Project> head) {
        Map<ModelElementId, Set<String>> lists = new LinkedHashMap<>();
        for (Edits side : List.of(local, incoming)) {
            for (Added added : side.added.keySet()) {
                lists.computeIfAbsent(added.owner(), o -> new LinkedHashSet<>()).add(added.feature());
            }
        }
        Set<ModelElementId> rekeyed = new HashSet<>(local.rekeyed.keySet());
        rekeyed.addAll(incoming.rekeyed.keySet());
        if (!rekeyed.isEmpty()) {
            for (ModelElementId holder : merged.referrersOf(rekeyed)) {
                lists.computeIfAbsent(holder, o -> new LinkedHashSet<>())
                        .addAll(merged.elementForReading(holder).allReferences().keySet());
            }
        }

        Project theirs = null;
        Map<AbstractOperation, Set<AbstractOperation>> seen = new IdentityHashMap<>();
        List<Conflict> found = new ArrayList<>();
        for (Map.Entry<ModelElementId, Set<String>> list : lists.entrySet()) {
            ModelElement owner = merged.elementForReading(list.getKey());
            for (String feature : owner == null ? Set.<String>of() : list.getValue()) {
                List<String> eKeys = keys.eKeysOf(owner.type(), feature);
                if (eKeys.isEmpty()) {
                    continue;
                }
                for (Map.Entry<List<Object>, List<ModelElementId>> held
                        : DuplicateKeys.byKey(merged, owner, feature, eKeys).entrySet()) {
                    if (held.getValue().size() < 2 || isUnset(held.getKey())) {
                        continue;
                    }
                    if (theirs == null) {
                        theirs = head.get();
                    }
                    pair(owner.id(), feature, eKeys, held.getValue(), theirs, seen, found);
                }
            }
        }
        return found;
    }

    /** Sets each side's part in every two of {@code same} that neither side's own state had together. */
    private void pair(ModelElementId owner, String feature, List<String> eKeys, List<ModelElementId> same,
                      Project theirs, Map<AbstractOperation, Set<AbstractOperation>> seen, List<Conflict> found) {
        Map<ModelElementId, List<Object>> inMine = keyIn(mine, owner, feature, eKeys);
        Map<ModelElementId, List<Object>> inTheirs = keyIn(theirs, owner, feature, eKeys);
        for (int i = 0; i < same.size(); i++) {
            for (int j = i + 1; j < same.size(); j++) {
                ModelElementId a = same.get(i);
                ModelElementId b = same.get(j);
                if (shared(inMine, a, b) || shared(inTheirs, a, b)) {
                    continue;
                }
                for (AbstractOperation l : local.behind(owner, feature, eKeys, a, b)) {
                    for (AbstractOperation r : incoming.behind(owner, feature, eKeys, a, b)) {
                        if (seen.computeIfAbsent(l, k -> Collections.newSetFromMap(new IdentityHashMap<>())).add(r)) {
                            found.add(new Conflict(l, r, Severity.HARD));
                        }
                    }
                }
            }
        }
    }

    private static boolean shared(Map<ModelElementId, List<Object>> keyOf, ModelElementId a, ModelElementId b) {
        List<Object> key = keyOf.get(a);
        return key != null && key.equals(keyOf.get(b));
    }

    private static Map<ModelElementId, List<Object>> keyIn(Project state, ModelElementId ownerId, String feature,
                                                           List<String> eKeys) {
        ModelElement owner = state.contains(ownerId) ? state.elementForReading(ownerId) : null;
        Map<ModelElementId, List<Object>> keyOf = new HashMap<>();
        if (owner != null) {
            DuplicateKeys.byKey(state, owner, feature, eKeys).forEach((key, elements) -> {
                for (ModelElementId element : elements) {
                    keyOf.put(element, key);
                }
            });
        }
        return keyOf;
    }

    private static boolean isUnset(List<Object> key) {
        for (Object part : key) {
            if (part != null) {
                return false;
            }
        }
        return true;
    }

    private record Added(ModelElementId owner, String feature, ModelElementId element) {}

    /** One side's edits that can decide who shares a key: by what they did, the operations of the batch that did it. */
    private final class Edits {

        private final Map<Added, List<AbstractOperation>> added = new LinkedHashMap<>();
        /** By element, then by key attribute. */
        private final Map<ModelElementId, Map<String, List<AbstractOperation>>> rekeyed = new LinkedHashMap<>();
        private final Map<ModelElementId, List<AbstractOperation>> created = new HashMap<>();

        Edits(List<AbstractOperation> batch) {
            for (AbstractOperation op : batch) {
                collect(op, op);
            }
        }

        private void collect(AbstractOperation op, AbstractOperation whole) {
            if (op instanceof CompositeOperation composite) {
                for (AbstractOperation sub : composite.subOperations()) {
                    collect(sub, whole);
                }
            } else if (op instanceof CreateDeleteOperation cd) {
                for (ModelElement element : cd.isDelete() ? List.<ModelElement>of() : cd.elements()) {
                    put(created, element.id(), whole);
                }
            } else if (op instanceof ReparentOperation move) {
                add(move.newParent(), move.newFeature(), move.child(), whole);
            } else if (op instanceof MultiReferenceOperation m) {
                for (ModelElementId value : m.isAdd() ? m.values() : List.<ModelElementId>of()) {
                    add(m.modelElementId(), m.featureName(), value, whole);
                }
            } else if (op instanceof FeatureOperation f && !(op instanceof ReferenceOperation)
                    && keys.keyAttributes().contains(f.featureName())) {
                put(rekeyed.computeIfAbsent(f.modelElementId(), e -> new HashMap<>()), f.featureName(), whole);
            }
        }

        /**
         * Notes an addition to a list that has keys. An owner my copy lacks was made by the other side, or removed by
         * mine, so the two sides cannot both have added to it.
         */
        private void add(ModelElementId owner, String feature, ModelElementId element, AbstractOperation whole) {
            ModelElement holder = mine.contains(owner) ? mine.elementForReading(owner) : null;
            if (holder != null && !keys.eKeysOf(holder.type(), feature).isEmpty()) {
                put(added, new Added(owner, feature, element), whole);
            }
        }

        private <T> void put(Map<T, List<AbstractOperation>> by, T what, AbstractOperation whole) {
            by.computeIfAbsent(what, w -> new ArrayList<>(1)).add(whole);
        }

        boolean touchKeys() {
            return !added.isEmpty() || !rekeyed.isEmpty();
        }

        /** The operations that put {@code a} or {@code b} in the list, gave either its key, or made either. */
        Set<AbstractOperation> behind(ModelElementId owner, String feature, List<String> eKeys, ModelElementId a,
                                      ModelElementId b) {
            Set<AbstractOperation> ops = new LinkedHashSet<>();
            for (ModelElementId element : List.of(a, b)) {
                ops.addAll(added.getOrDefault(new Added(owner, feature, element), List.of()));
                ops.addAll(created.getOrDefault(element, List.of()));
                Map<String, List<AbstractOperation>> set = rekeyed.getOrDefault(element, Map.of());
                for (String key : eKeys) {
                    ops.addAll(set.getOrDefault(key, List.of()));
                }
            }
            return ops;
        }
    }
}
