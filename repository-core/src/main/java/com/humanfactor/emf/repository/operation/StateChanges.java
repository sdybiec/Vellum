package com.humanfactor.emf.repository.operation;

import com.humanfactor.emf.repository.model.ContainmentFacts;
import com.humanfactor.emf.repository.model.FeatureMapEntry;
import com.humanfactor.emf.repository.model.MapValue;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.OverlayProject;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.model.StateDifference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The operations that turn one state of a project into another, for the one place no recorded ones exist: a merge of two
 * branches that have merged before (design note {@code branching-and-tagging.md}, §3). What each branch did since they
 * last met is then not a run of its commits, because the state they met in is on only one of the two chains.
 *
 * <p>The operations are the net change, so an edit made and undone is not among them. Applied in order to {@code from}
 * they reproduce {@code to} exactly, map order included; {@link #between} checks that and throws if it does not hold.
 */
public final class StateChanges {

    /** What the neutral state cannot say of itself: which references contain, and which hold one target at most. */
    public interface Shape extends ContainmentFacts {

        /**
         * Whether {@code feature} of an element of class {@code type} holds at most one target. A change of such a
         * reference replaces its target; a change of any other adds and removes targets, which two users can both do.
         */
        boolean holdsOne(String type, String feature);
    }

    private final Project to;
    private final Shape shape;
    private final OverlayProject work;
    private final List<AbstractOperation> out = new ArrayList<>();

    private StateChanges(Project from, Project to, Shape shape) {
        this.to = to;
        this.shape = shape;
        this.work = new OverlayProject(from);
    }

    /**
     * The operations that turn {@code from} into {@code to}; neither is written.
     *
     * @throws IllegalStateException when they do not, naming the elements that differ: a defect here, never a state to
     *                               carry on from
     */
    public static List<AbstractOperation> between(Project from, Project to, Shape shape) {
        StateChanges changes = new StateChanges(from, to, shape);
        changes.derive(StateDifference.between(from, to));
        Set<ModelElementId> left = StateDifference.between(changes.work, to);
        if (!left.isEmpty()) {
            throw new IllegalStateException("the changes between two states do not reproduce the second: " + left.size()
                    + " element(s) differ, first " + left.iterator().next().value());
        }
        return List.copyOf(changes.out);
    }

    private void derive(Set<ModelElementId> changed) {
        List<ModelElementId> created = new ArrayList<>();
        List<ModelElementId> common = new ArrayList<>();
        List<ModelElementId> deleted = new ArrayList<>();
        for (ModelElementId id : changed) {
            if (!to.contains(id)) {
                deleted.add(id);
            } else if (!work.contains(id)) {
                created.add(id);
            } else if (work.elementForReading(id).type().equals(to.elementForReading(id).type())) {
                common.add(id);
            } else {
                emit(new CreateDeleteOperation(work.elementForReading(id).deepCopy(), true)); // another class: another element
                created.add(id);
            }
        }
        Map<ModelElementId, Place> before = places(work, changed);
        Map<ModelElementId, Place> after = places(to, changed);
        Map<ModelElementId, Place> moved = new LinkedHashMap<>();
        for (Map.Entry<ModelElementId, Place> place : after.entrySet()) {
            Place old = before.get(place.getKey());
            if (old != null && !old.sameList(place.getValue()) && work.contains(place.getKey())) {
                moved.put(place.getKey(), old);
            }
        }
        for (ModelElementId id : created) {
            ModelElement element = to.elementForReading(id).deepCopy();
            for (List<ModelElementId> targets : element.allReferences().values()) {
                targets.removeIf(moved::containsKey); // arrives by its move, below
            }
            emit(new CreateDeleteOperation(element, false));
        }
        for (Map.Entry<ModelElementId, Place> move : moved.entrySet()) {
            Place old = move.getValue();
            Place place = after.get(move.getKey());
            ModelElement holder = work.elementForReading(old.owner());
            int at = holder == null ? -1
                    : holder.allReferences().getOrDefault(old.feature(), List.of()).indexOf(move.getKey());
            if (at < 0) {
                continue; // its holder was replaced, so there is nothing to move it from: it is added below
            }
            emit(new ReparentOperation(move.getKey(), old.owner(), old.feature(), at, place.owner(), place.feature(),
                    place.index()));
        }
        common.addAll(created); // a created element can still lack the order its moved children take
        for (ModelElementId id : common) {
            element(id);
        }
        if (!deleted.isEmpty()) {
            List<ModelElement> gone = new ArrayList<>();
            for (ModelElementId id : deleted) {
                gone.add(work.elementForReading(id).deepCopy());
            }
            emit(new CreateDeleteOperation(gone, true));
        }
    }

    private void emit(AbstractOperation op) {
        op.apply(work);
        out.add(op);
    }

    /** Where a containment reference holds an element. */
    private record Place(ModelElementId owner, String feature, int index) {
        boolean sameList(Place other) {
            return owner.equals(other.owner) && feature.equals(other.feature);
        }
    }

    /** The containment places the elements of {@code owners} give; only a changed element can hold a moved one. */
    private Map<ModelElementId, Place> places(Project state, Set<ModelElementId> owners) {
        Map<ModelElementId, Place> places = new LinkedHashMap<>();
        for (ModelElementId owner : owners) {
            ModelElement element = state.elementForReading(owner);
            if (element == null) {
                continue;
            }
            for (Map.Entry<String, List<ModelElementId>> reference : element.allReferences().entrySet()) {
                if (shape.containsThrough(element.type(), reference.getKey())) {
                    int index = 0;
                    for (ModelElementId child : reference.getValue()) {
                        places.put(child, new Place(owner, reference.getKey(), index++));
                    }
                }
            }
        }
        return places;
    }

    private void element(ModelElementId id) {
        ModelElement want = to.elementForReading(id).deepCopy();
        ModelElement have = work.elementForReading(id).deepCopy();
        for (String f : union(have.attributes(), want.attributes())) {
            Object old = have.attributes().get(f);
            Object value = want.attributes().get(f);
            if (value == null ? old != null : old == null || !value.equals(old)) {
                emit(new AttributeOperation(id, f, old, value));
            }
        }
        for (String f : union(have.allMultiAttributes(), want.allMultiAttributes())) {
            List<Object> old = have.allMultiAttributes().getOrDefault(f, List.of());
            List<Object> values = want.allMultiAttributes().getOrDefault(f, List.of());
            if (!old.equals(values)) {
                if (!old.isEmpty()) {
                    emit(new MultiAttributeOperation(id, f, false, 0, new ArrayList<>(old)));
                }
                if (!values.isEmpty()) {
                    emit(new MultiAttributeOperation(id, f, true, 0, new ArrayList<>(values)));
                }
            }
        }
        for (String f : union(have.allReferences(), want.allReferences())) {
            references(id, f, have.allReferences().getOrDefault(f, List.of()),
                    want.allReferences().getOrDefault(f, List.of()), shape.holdsOne(want.type(), f));
        }
        for (String f : union(have.allFeatureMaps(), want.allFeatureMaps())) {
            featureMap(id, f, new ArrayList<>(have.allFeatureMaps().getOrDefault(f, List.of())),
                    want.allFeatureMaps().getOrDefault(f, List.of()));
        }
        for (String f : union(have.allMaps(), want.allMaps())) {
            map(id, f, have.allMaps().getOrDefault(f, Map.of()), want.allMaps().getOrDefault(f, Map.of()));
        }
    }

    private void references(ModelElementId id, String f, List<ModelElementId> have, List<ModelElementId> want,
                            boolean holdsOne) {
        if (have.equals(want)) {
            return;
        }
        if (holdsOne && have.size() < 2 && want.size() < 2) {
            emit(new SingleReferenceOperation(id, f, have.isEmpty() ? null : have.get(0),
                    want.isEmpty() ? null : want.get(0)));
            return;
        }
        List<ModelElementId> now = new ArrayList<>(have);
        for (int i : surplus(now, want)) {
            emit(new MultiReferenceOperation(id, f, false, i, List.of(now.remove(i))));
        }
        for (int i : missing(now, want)) {
            now.add(i, want.get(i));
            emit(new MultiReferenceOperation(id, f, true, i, List.of(want.get(i))));
        }
        for (int i = 0; i < want.size(); i++) {
            int from = indexFrom(now, want.get(i), i);
            if (from != i) {
                now.add(i, now.remove(from));
                emit(new MReferenceMoveOperation(id, f, want.get(i), from, i));
            }
        }
    }

    private void featureMap(ModelElementId id, String f, List<FeatureMapEntry> now, List<FeatureMapEntry> want) {
        for (int i : surplus(now, want)) {
            emit(new FeatureMapOperation(id, f, false, i, now.remove(i)));
        }
        for (int i : missing(now, want)) {
            now.add(i, want.get(i));
            emit(new FeatureMapOperation(id, f, true, i, want.get(i)));
        }
        for (int i = 0; i < want.size(); i++) {
            int from = indexFrom(now, want.get(i), i);
            if (from != i) {
                now.add(i, now.remove(from));
                emit(new FeatureMapMoveOperation(id, f, want.get(i), from, i));
            }
        }
    }

    /** The entries that differ; and, where the order does, every entry from the first out of place, put again. */
    private void map(ModelElementId id, String f, Map<Object, MapValue> have, Map<Object, MapValue> want) {
        for (Map.Entry<Object, MapValue> entry : have.entrySet()) {
            if (!want.containsKey(entry.getKey())) {
                emit(new MapOperation(id, f, entry.getKey(), entry.getValue(), null));
            }
        }
        List<Object> order = new ArrayList<>(have.keySet());
        order.retainAll(want.keySet());
        int at = 0;
        boolean inOrder = true;
        for (Map.Entry<Object, MapValue> entry : want.entrySet()) {
            Object key = entry.getKey();
            MapValue old = have.get(key);
            inOrder = inOrder && (at >= order.size() || order.get(at).equals(key));
            at++;
            if (old != null && !inOrder) {
                emit(new MapOperation(id, f, key, old, null));
                old = null;
            }
            if (!entry.getValue().equals(old)) {
                emit(new MapOperation(id, f, key, old, entry.getValue()));
            }
        }
    }

    /** The indices to remove from {@code have}, last first, so that it holds nothing {@code want} does not. */
    private static <T> List<Integer> surplus(List<T> have, List<T> want) {
        Map<T, Integer> wanted = counts(want);
        List<Integer> indices = new ArrayList<>();
        for (int i = 0; i < have.size(); i++) {
            int left = wanted.getOrDefault(have.get(i), 0);
            if (left > 0) {
                wanted.put(have.get(i), left - 1);
            } else {
                indices.add(0, i);
            }
        }
        return indices;
    }

    /** The indices of {@code want} whose values {@code have} lacks, first first. */
    private static <T> List<Integer> missing(List<T> have, List<T> want) {
        Map<T, Integer> had = counts(have);
        List<Integer> indices = new ArrayList<>();
        for (int i = 0; i < want.size(); i++) {
            int left = had.getOrDefault(want.get(i), 0);
            if (left > 0) {
                had.put(want.get(i), left - 1);
            } else {
                indices.add(i);
            }
        }
        return indices;
    }

    private static <T> int indexFrom(List<T> list, T value, int start) {
        for (int i = start; i < list.size(); i++) {
            if (list.get(i).equals(value)) {
                return i;
            }
        }
        throw new IllegalStateException("a list lost a value it was given");
    }

    private static <T> Map<T, Integer> counts(List<T> values) {
        Map<T, Integer> counts = new HashMap<>();
        for (T value : values) {
            counts.put(value, counts.getOrDefault(value, 0) + 1);
        }
        return counts;
    }

    private static Set<String> union(Map<String, ?> a, Map<String, ?> b) {
        Set<String> all = new LinkedHashSet<>(a.keySet());
        all.addAll(b.keySet());
        return all;
    }
}
