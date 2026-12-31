package com.humanfactor.emf.repository.merge;

import com.humanfactor.emf.repository.model.FeatureMapEntry;
import com.humanfactor.emf.repository.model.MapValue;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.OverlayProject;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.model.StructureFacts;
import com.humanfactor.emf.repository.model.StructureFacts.Role;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.FeatureMapMoveOperation;
import com.humanfactor.emf.repository.operation.FeatureMapOperation;
import com.humanfactor.emf.repository.operation.MAttributeMoveOperation;
import com.humanfactor.emf.repository.operation.MReferenceMoveOperation;
import com.humanfactor.emf.repository.operation.MapOperation;
import com.humanfactor.emf.repository.operation.MultiAttributeOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import com.humanfactor.emf.repository.operation.ReparentOperation;
import com.humanfactor.emf.repository.operation.SingleReferenceOperation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The operations that turn one version into another, for the elements given. They become the pending edits after a merge of
 * versions, so another user's live EMF model replays them, and their order is one it can: new elements first, bare; then every
 * element into its place, containers before contents, so that none is ever inside itself; then links that go; then deletions;
 * and values, new links and order last. Each operation is made for the state it lands on, and applied to it.
 */
final class VersionDifference {

    private final OverlayProject now;
    private final Project wanted;
    private final StructureFacts facts;
    private final List<AbstractOperation> operations = new ArrayList<>();
    /** While elements are put in place: what of the wanted is in each list, and where each element is to be in it. */
    private final Map<At, Set<ModelElementId>> present = new HashMap<>();
    private final Map<At, Map<ModelElementId, Integer>> positions = new HashMap<>();

    private VersionDifference(Project from, Project wanted, StructureFacts facts) {
        this.now = new OverlayProject(from);
        this.wanted = wanted;
        this.facts = facts;
    }

    /**
     * What turns {@code from} into {@code to}, looking only at {@code ids}; all else has to be the same in both. The elements
     * that hold one of {@code ids} have to be among them.
     */
    static List<AbstractOperation> between(Project from, Project to, Set<ModelElementId> ids, StructureFacts facts) {
        VersionDifference difference = new VersionDifference(from, to, facts);
        difference.write(ids);
        return difference.operations;
    }

    private void write(Set<ModelElementId> ids) {
        List<ModelElementId> kept = new ArrayList<>();
        List<ModelElementId> gone = new ArrayList<>();
        for (ModelElementId id : ids) {
            if (wanted.contains(id)) {
                kept.add(id);
                if (!now.contains(id)) {
                    add(new CreateDeleteOperation(bare(wanted.elementForReading(id)), false));
                }
            } else if (now.contains(id)) {
                gone.add(id);
            }
        }
        place(kept, gone);
        for (ModelElementId id : kept) {
            dropLinks(id);
        }
        delete(gone);
        for (ModelElementId id : kept) {
            values(id);
        }
        for (ModelElementId id : kept) {
            links(id);
        }
        for (ModelElementId id : kept) {
            order(id);
        }
    }

    private void add(AbstractOperation op) {
        op.apply(now);
        operations.add(op);
    }

    /** An element with its values and none of its links, which may name what is not there yet. */
    private static ModelElement bare(ModelElement element) {
        ModelElement bare = ModelElement.create(element.id(), element.type());
        element.attributes().forEach(bare::setAttribute);
        element.allMultiAttributes().forEach((f, values) -> {
            if (!values.isEmpty()) {
                bare.attributeValues(f).addAll(values);
            }
        });
        return bare;
    }

    // --- places -----------------------------------------------------------------

    private record At(ModelElementId container, String feature) { }

    private boolean contains(Role role) {
        return role == Role.CONTAINS_ONE || role == Role.CONTAINS_MANY;
    }

    private Map<ModelElementId, At> placesIn(Project project, List<ModelElementId> holders) {
        Map<ModelElementId, At> places = new LinkedHashMap<>();
        for (ModelElementId id : holders) {
            if (project.contains(id)) {
                ModelElement holder = project.elementForReading(id);
                holder.allReferences().forEach((f, children) -> {
                    if (contains(facts.role(holder.type(), f))) {
                        children.forEach(child -> places.put(child, new At(id, f)));
                    }
                });
            }
        }
        return places;
    }

    private void place(List<ModelElementId> kept, List<ModelElementId> gone) {
        List<ModelElementId> holders = new ArrayList<>(kept);
        holders.addAll(gone);
        Map<ModelElementId, At> have = placesIn(now, holders);
        Map<ModelElementId, At> want = placesIn(wanted, kept);
        // A place for one has to be empty before another element comes in.
        Map<At, ModelElementId> occupied = new HashMap<>();
        have.forEach((child, at) -> {
            if (now.contains(child) && facts.role(type(now, at.container()), at.feature()) == Role.CONTAINS_ONE) {
                occupied.put(at, child);
            }
        });
        for (ModelElementId id : topDown(want, kept)) {
            At to = want.get(id);
            At from = have.get(id);
            if (to == null ? from == null : to.equals(from)) {
                continue;
            }
            if (to == null) {
                takeOut(id, from);
                continue;
            }
            ModelElementId occupant = occupied.get(to);
            if (occupant != null && to.equals(have.get(occupant))) {
                takeOut(occupant, to);
                have.remove(occupant);
            }
            int index = indexIn(to, id);
            if (from != null) {
                List<ModelElementId> old = now.elementForReading(from.container()).allReferences().get(from.feature());
                add(new ReparentOperation(id, from.container(), from.feature(), old.indexOf(id), to.container(),
                        to.feature(), index));
            } else if (facts.role(type(now, to.container()), to.feature()) == Role.CONTAINS_ONE) {
                add(new SingleReferenceOperation(to.container(), to.feature(), null, id));
            } else {
                add(new MultiReferenceOperation(to.container(), to.feature(), true, index, List.of(id)));
            }
            present.get(to).add(id);
            have.put(id, to);
        }
    }

    private static String type(Project project, ModelElementId id) {
        return project.elementForReading(id).type();
    }

    private void takeOut(ModelElementId id, At from) {
        List<ModelElementId> list = now.elementForReading(from.container()).allReferences().get(from.feature());
        if (facts.role(type(now, from.container()), from.feature()) == Role.CONTAINS_ONE) {
            add(new SingleReferenceOperation(from.container(), from.feature(), id, null));
        } else {
            add(new MultiReferenceOperation(from.container(), from.feature(), false, list.indexOf(id), List.of(id)));
        }
    }

    /** Containers before their contents, by where things are to be. */
    private static List<ModelElementId> topDown(Map<ModelElementId, At> want, List<ModelElementId> kept) {
        Set<ModelElementId> ordered = new LinkedHashSet<>();
        for (ModelElementId id : kept) {
            List<ModelElementId> path = new ArrayList<>();
            Set<ModelElementId> onPath = new HashSet<>(); // a model that was unsound before may hold a loop
            ModelElementId at = id;
            while (at != null && !ordered.contains(at) && onPath.add(at)) {
                path.add(at);
                at = want.get(at) == null ? null : want.get(at).container();
            }
            for (int i = path.size() - 1; i >= 0; i--) {
                ordered.add(path.get(i));
            }
        }
        List<ModelElementId> out = new ArrayList<>(ordered);
        out.retainAll(new HashSet<>(kept));
        return out;
    }

    /** After the nearest element before it that is there already. */
    private int indexIn(At to, ModelElementId id) {
        List<ModelElementId> have = referencesNow(to.container(), to.feature());
        List<ModelElementId> want = wanted.elementForReading(to.container()).allReferences().get(to.feature());
        Set<ModelElementId> there = present.computeIfAbsent(to, list -> new HashSet<>(have));
        for (int i = positions.computeIfAbsent(to, list -> firstIndexes(want)).get(id) - 1; i >= 0; i--) {
            if (there.contains(want.get(i))) {
                return have.indexOf(want.get(i)) + 1;
            }
        }
        return 0;
    }

    private static <T> Map<T, Integer> firstIndexes(List<T> values) {
        Map<T, Integer> indexes = new HashMap<>();
        for (int i = values.size() - 1; i >= 0; i--) {
            indexes.put(values.get(i), i);
        }
        return indexes;
    }

    private static <T> Map<T, Integer> counts(List<T> values) {
        Map<T, Integer> counts = new HashMap<>();
        values.forEach(value -> counts.merge(value, 1, Integer::sum));
        return counts;
    }

    /** Takes one of these values out of {@code counts}; false if none is left. */
    private static <T> boolean takeOne(Map<T, Integer> counts, T value) {
        int left = counts.getOrDefault(value, 0);
        if (left > 0) {
            counts.put(value, left - 1);
        }
        return left > 0;
    }

    // --- links and deletions ----------------------------------------------------

    private static <T> Set<String> features(Map<String, List<T>> one, Map<String, List<T>> other) {
        Set<String> features = new LinkedHashSet<>(one.keySet());
        features.addAll(other.keySet());
        return features;
    }

    private void dropLinks(ModelElementId id) {
        ModelElement want = wanted.elementForReading(id);
        ModelElement have = now.elementForReading(id).deepCopy();
        for (String f : features(have.allReferences(), want.allReferences())) {
            Role role = facts.role(have.type(), f);
            if (contains(role)) {
                continue;
            }
            List<ModelElementId> targets = want.allReferences().getOrDefault(f, List.of());
            List<ModelElementId> held = have.allReferences().getOrDefault(f, List.of());
            if (isSingle(have.type(), f, role)) {
                if (!held.isEmpty() && targets.isEmpty()) {
                    add(new SingleReferenceOperation(id, f, isPair(have, f), facts.opposite(have.type(), f), held.get(0),
                            null));
                }
                continue;
            }
            Map<ModelElementId, Integer> left = counts(targets);
            for (int i = 0, at = 0; i < held.size(); i++) {
                if (takeOne(left, held.get(i))) {
                    at++;
                } else {
                    add(new MultiReferenceOperation(id, f, isPair(have, f), facts.opposite(have.type(), f), false, at,
                            List.of(held.get(i))));
                }
            }
        }
        have.allMaps().forEach((f, map) -> map.forEach((key, cell) -> {
            if (!want.allMaps().getOrDefault(f, Map.of()).containsKey(key)) {
                add(new MapOperation(id, f, key, cell, null));
            }
        }));
        have.allFeatureMaps().forEach((f, held) -> {
            Map<FeatureMapEntry, Integer> left = counts(want.allFeatureMaps().getOrDefault(f, List.of()));
            for (int i = 0, at = 0; i < held.size(); i++) {
                if (takeOne(left, held.get(i))) {
                    at++;
                } else {
                    add(new FeatureMapOperation(id, f, false, at, held.get(i)));
                }
            }
        });
    }

    private boolean isPair(ModelElement element, String feature) {
        return facts.opposite(element.type(), feature) != null;
    }

    private boolean isSingle(String type, String feature, Role role) {
        if (role != Role.FOLLOWS) {
            return role == Role.ONE || role == Role.ONE_EXCLUSIVE;
        }
        return facts.followsAlone(type, feature);
    }

    /** Each deleted element that was in something is taken out of it, and goes with what is inside it as one command. */
    private void delete(List<ModelElementId> gone) {
        Set<ModelElementId> left = new LinkedHashSet<>(gone);
        Map<ModelElementId, At> places = placesIn(now, new ArrayList<>(gone));
        for (ModelElementId owner : now.referrersOf(left)) {
            if (!left.contains(owner)) {
                placesIn(now, List.of(owner)).forEach(places::put);
            }
        }
        for (ModelElementId id : gone) {
            At at = places.get(id);
            if (at != null && left.contains(at.container())) {
                continue; // it goes with that one
            }
            List<ModelElement> subtree = new ArrayList<>();
            collect(id, left, subtree);
            int from = operations.size();
            if (at != null) {
                takeOut(id, at);
            }
            add(new CreateDeleteOperation(subtree, true));
            if (operations.size() - from > 1) {
                List<AbstractOperation> both = new ArrayList<>(operations.subList(from, operations.size()));
                operations.subList(from, operations.size()).clear();
                operations.add(new CompositeOperation(both, id));
            }
        }
    }

    private void collect(ModelElementId id, Set<ModelElementId> gone, List<ModelElement> into) {
        ModelElement element = now.elementForReading(id).deepCopy();
        into.add(element);
        element.allReferences().forEach((f, children) -> {
            if (contains(facts.role(element.type(), f))) {
                for (ModelElementId child : children) {
                    if (gone.contains(child)) {
                        collect(child, gone, into);
                    }
                }
            }
        });
    }

    // --- values, new links, order -----------------------------------------------

    private static boolean same(Object a, Object b) {
        return a == b || a != null && b != null && a.equals(b);
    }

    private void values(ModelElementId id) {
        ModelElement want = wanted.elementForReading(id);
        ModelElement have = now.elementForReading(id).deepCopy();
        Set<String> single = new LinkedHashSet<>(have.attributes().keySet());
        single.addAll(want.attributes().keySet());
        for (String f : single) {
            if (!same(have.attributes().get(f), want.attributes().get(f))) {
                add(new AttributeOperation(id, f, have.attributes().get(f), want.attributes().get(f)));
            }
        }
        for (String f : features(have.allMultiAttributes(), want.allMultiAttributes())) {
            Map<Object, Integer> left = counts(want.allMultiAttributes().getOrDefault(f, List.of()));
            List<Object> held = have.allMultiAttributes().getOrDefault(f, List.of());
            for (int i = 0, at = 0; i < held.size(); i++) {
                if (takeOne(left, held.get(i))) {
                    at++;
                } else {
                    add(new MultiAttributeOperation(id, f, false, at, list(held.get(i))));
                }
            }
            insert(want.allMultiAttributes().getOrDefault(f, List.of()), attributesNow(id, f),
                    (i, value) -> new MultiAttributeOperation(id, f, true, i, list(value)));
        }
    }

    private static List<Object> list(Object value) {
        List<Object> one = new ArrayList<>(1); // may be null
        one.add(value);
        return one;
    }

    private interface Insertion<T> {
        AbstractOperation of(int index, T value);
    }

    /** Adds what is missing, each after the last value before it that was there. */
    private <T> void insert(List<T> want, List<T> have, Insertion<T> insertion) {
        Map<T, Integer> indexes = firstIndexes(have);
        Map<T, Integer> unmatched = counts(have);
        int passed = 0;
        int added = 0;
        for (T value : want) {
            if (takeOne(unmatched, value)) {
                passed = Math.max(passed, indexes.get(value) + 1);
            } else {
                add(insertion.of(passed + added, value));
                added++;
            }
        }
    }

    private List<Object> attributesNow(ModelElementId id, String feature) {
        return now.elementForReading(id).allMultiAttributes().getOrDefault(feature, List.of());
    }

    private List<ModelElementId> referencesNow(ModelElementId id, String feature) {
        return now.elementForReading(id).allReferences().getOrDefault(feature, List.of());
    }

    private void links(ModelElementId id) {
        ModelElement want = wanted.elementForReading(id);
        want.allReferences().forEach((f, targets) -> {
            Role role = facts.role(want.type(), f);
            boolean pair = isPair(want, f);
            String opposite = facts.opposite(want.type(), f);
            if (contains(role) || targets.equals(referencesNow(id, f))) {
                return;
            }
            if (isSingle(want.type(), f, role)) {
                List<ModelElementId> held = referencesNow(id, f);
                add(new SingleReferenceOperation(id, f, pair, opposite, held.isEmpty() ? null : held.get(0),
                        targets.isEmpty() ? null : targets.get(0)));
                return;
            }
            insert(targets, referencesNow(id, f),
                    (i, to) -> new MultiReferenceOperation(id, f, pair, opposite, true, i, List.of(to)));
        });
        want.allMaps().forEach((f, map) -> map.forEach((key, cell) -> {
            MapValue held = now.elementForReading(id).allMaps().getOrDefault(f, Map.of()).get(key);
            if (!same(held, cell)) {
                add(new MapOperation(id, f, key, held, cell));
            }
        }));
        want.allFeatureMaps().forEach((f, entries) -> insert(entries,
                now.elementForReading(id).allFeatureMaps().getOrDefault(f, List.of()),
                (i, entry) -> new FeatureMapOperation(id, f, true, i, entry)));
    }

    private void order(ModelElementId id) {
        ModelElement want = wanted.elementForReading(id);
        want.allReferences().forEach((f, targets) -> move(targets, referencesNow(id, f),
                (value, from, to) -> new MReferenceMoveOperation(id, f, value, from, to)));
        want.allMultiAttributes().forEach((f, values) -> move(values, attributesNow(id, f),
                (value, from, to) -> new MAttributeMoveOperation(id, f, value, from, to)));
        want.allFeatureMaps().forEach((f, entries) -> move(entries,
                now.elementForReading(id).allFeatureMaps().getOrDefault(f, List.of()),
                (value, from, to) -> new FeatureMapMoveOperation(id, f, value, from, to)));
        want.allMaps().forEach((f, map) -> {
            List<Object> keys = new ArrayList<>(map.keySet());
            List<Object> held = new ArrayList<>(now.elementForReading(id).allMaps().getOrDefault(f, Map.of()).keySet());
            for (int i = 0; i < keys.size() && !held.equals(keys); i++) {
                if (!held.get(i).equals(keys.get(i))) { // a map has no move: out, and in again at the end
                    List<Object> rest = keys.subList(i, keys.size());
                    // All out before the first is in: one entry's out and in together would be taken for no edit.
                    rest.forEach(key -> add(new MapOperation(id, f, key, map.get(key), null)));
                    rest.forEach(key -> add(new MapOperation(id, f, key, null, map.get(key))));
                    break;
                }
            }
        });
    }

    private interface Move<T> {
        AbstractOperation of(T value, int from, int to);
    }

    private <T> void move(List<T> want, List<T> have, Move<T> move) {
        List<T> held = new ArrayList<>(have);
        for (int i = 0; i < want.size(); i++) {
            while (!same(held.get(i), want.get(i))) {
                int from = i;
                int to = i;
                if (i + 1 < held.size() && same(held.get(i + 1), want.get(i))) {
                    to = Math.max(i + 1, want.subList(i, want.size()).indexOf(held.get(i)) + i); // one went down
                } else {
                    from = held.subList(i, held.size()).indexOf(want.get(i)) + i;
                }
                T value = held.remove(from);
                held.add(to, value);
                add(move.of(value, from, to));
            }
        }
    }
}
