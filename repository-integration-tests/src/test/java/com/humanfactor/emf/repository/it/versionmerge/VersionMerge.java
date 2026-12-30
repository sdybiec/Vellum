package com.humanfactor.emf.repository.it.versionmerge;

import com.humanfactor.emf.repository.model.FeatureMapEntry;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.MapValue;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.FeatureMapOperation;
import com.humanfactor.emf.repository.operation.FeatureOperation;
import com.humanfactor.emf.repository.operation.MReferenceMoveOperation;
import com.humanfactor.emf.repository.operation.MapOperation;
import com.humanfactor.emf.repository.operation.MultiAttributeOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import com.humanfactor.emf.repository.operation.ReparentOperation;
import com.humanfactor.emf.repository.operation.SingleReferenceOperation;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Merges three versions of a project (the base both users started from, mine and theirs) into a fourth, for the
 * comparison that {@code docs/design/merging-states-instead-of-edits.md} proposes. Test code: nothing uses it.
 *
 * <p>It lists what each side changed, slot by slot; joins the changes that have to be decided together; lets one side
 * win every joined set that holds a conflict; and puts the result together from what is left. Edits come in only as groups
 * of slots, when {@link Rules#WHOLE_EDITS} asks that an edit wins or loses as one.
 */
public final class VersionMerge {

    /** What a reference is, which a version alone does not say. */
    public enum Kind { CONTAINS, OPPOSITE, SINGLE, MANY }

    /** The metamodel facts the merge needs. */
    public interface Facts {
        Kind kind(String type, String feature);

        /** For an {@link Kind#OPPOSITE}, the reference at the other end, which it follows. */
        String primary(String type, String feature);
    }

    public enum Rules {
        /** Each slot on its own, as EMFStore's merge has it. A reference to something deleted meanwhile is left out. */
        BY_PROPERTY,
        /**
         * As Vellum's {@code Merger}: a command wins or loses as one, a new reference to a deleted element conflicts, and
         * the result is their version with my winning edits on top. So what they deleted stays deleted, whoever wins.
         */
        WHOLE_EDITS
    }

    enum What { EXISTS, PLACE, ATTRIBUTE, SINGLE, ENTRY, VALUES, VALUE, MEMBER, ORDER }

    record Slot(What what, ModelElementId element, String feature, Object member) { }

    record Change(boolean mine, Slot slot) { }

    record Place(ModelElementId container, String feature) { }

    /** The merged version; how many sets of changes held a conflict; and each side's changes that no conflict touched. */
    public record Result(InMemoryProject project, int conflicts, Set<Change> uncontested) { }

    private final Facts facts;
    private final Rules rules;
    private final boolean mineWins;
    private final Version base;
    private final Version mine;
    private final Version theirs;
    private final Map<Change, Change> joined = new LinkedHashMap<>();
    private final Set<Change> conflicting = new LinkedHashSet<>();
    private final Set<Change> lostToALoop = new HashSet<>();

    private VersionMerge(Project base, Project mine, Project theirs, Facts facts, Rules rules, boolean mineWins) {
        this.facts = facts;
        this.rules = rules;
        this.mineWins = mineWins;
        this.base = new Version(base);
        this.mine = new Version(mine);
        this.theirs = new Version(theirs);
    }

    public static Result merge(Project base, Project mine, Project theirs, Collection<AbstractOperation> myEdits,
                               Collection<AbstractOperation> theirEdits, Facts facts, Rules rules, boolean mineWins) {
        VersionMerge merge = new VersionMerge(base, mine, theirs, facts, rules, mineWins);
        merge.list(true);
        merge.list(false);
        if (rules == Rules.WHOLE_EDITS) {
            merge.group(true, myEdits);
            merge.group(false, theirEdits);
        }
        merge.findConflicts();
        InMemoryProject merged = merge.assemble();
        Set<Change> uncontested = new LinkedHashSet<>();
        for (Change change : merge.joined.keySet()) {
            if (!merge.conflicts(change)) {
                uncontested.add(change);
            }
        }
        return new Result(merged, (int) merge.conflicting.stream().map(merge::find).distinct().count(), uncontested);
    }

    // --- a version --------------------------------------------------------------

    /** One version, without references to what it does not hold, and with each element's place. */
    final class Version {
        final Map<ModelElementId, ModelElement> elements = new LinkedHashMap<>();
        final Map<ModelElementId, Place> places = new HashMap<>();

        Version(Project project) {
            for (ModelElementId id : project.elementIds()) {
                elements.put(id, project.elementForReading(id).deepCopy());
            }
            for (ModelElement each : elements.values()) {
                for (Map.Entry<String, List<ModelElementId>> reference : each.allReferences().entrySet()) {
                    reference.getValue().removeIf(target -> !has(target));
                    if (facts.kind(each.type(), reference.getKey()) == Kind.CONTAINS) {
                        reference.getValue().forEach(child -> places.put(child, new Place(each.id(), reference.getKey())));
                    }
                }
                for (Map<Object, MapValue> map : each.allMaps().values()) {
                    map.entrySet().removeIf(e -> e.getKey() instanceof ModelElementId key && !has(key)
                            || e.getValue().isReference() && !has(e.getValue().reference()));
                }
                for (List<FeatureMapEntry> entries : each.allFeatureMaps().values()) {
                    entries.removeIf(e -> e.isReference() && !has(e.value().reference()));
                }
            }
        }

        boolean has(ModelElementId id) {
            return elements.containsKey(id);
        }

        Place place(ModelElementId id) {
            return places.get(id);
        }

        List<ModelElementId> references(ModelElementId id, String feature) {
            ModelElement element = elements.get(id);
            return element == null ? List.of() : element.allReferences().getOrDefault(feature, List.of());
        }

        List<Object> values(ModelElementId id, String feature) {
            ModelElement element = elements.get(id);
            if (element == null) {
                return List.of();
            }
            List<FeatureMapEntry> entries = element.allFeatureMaps().get(feature);
            return entries != null ? new ArrayList<>(entries)
                    : element.allMultiAttributes().getOrDefault(feature, List.of());
        }

        /** What a slot with one value holds, or null. */
        Object value(Slot slot) {
            ModelElement element = elements.get(slot.element());
            if (element == null) {
                return null;
            }
            return switch (slot.what()) {
                case ATTRIBUTE -> element.getAttribute(slot.feature());
                case SINGLE -> references(slot.element(), slot.feature()).stream().findFirst().orElse(null);
                case ENTRY -> element.allMaps().getOrDefault(slot.feature(), Map.of()).get(slot.member());
                case VALUES -> values(slot.element(), slot.feature());
                case VALUE -> values(slot.element(), slot.feature()).contains(slot.member());
                case MEMBER -> references(slot.element(), slot.feature()).contains(slot.member());
                case PLACE -> place(slot.element());
                default -> throw new IllegalArgumentException(slot.toString());
            };
        }
    }

    // --- changes ----------------------------------------------------------------

    private Version side(boolean ofMine) {
        return ofMine ? mine : theirs;
    }

    private void list(boolean ofMine) {
        Version side = side(ofMine);
        for (ModelElementId id : base.elements.keySet()) {
            if (!side.has(id)) {
                add(ofMine, new Slot(What.EXISTS, id, null, null));
            }
        }
        for (ModelElementId id : side.elements.keySet()) {
            if (!base.has(id) && !side(!ofMine).has(id)) {
                add(ofMine, new Slot(What.PLACE, id, null, null));
                continue;
            }
            for (Slot slot : slots(id)) {
                if (slot.what() == What.ORDER ? reordered(side, slot)
                        : !Objects.equals(base.value(slot), side.value(slot)) && !lostWithItsTarget(side, slot)) {
                    add(ofMine, slot);
                }
            }
        }
    }

    private void add(boolean ofMine, Slot slot) {
        Change change = new Change(ofMine, slot);
        joined.put(change, change);
    }

    /** Every slot of {@code id} that any version has something in. */
    private Set<Slot> slots(ModelElementId id) {
        Set<Slot> slots = new LinkedHashSet<>();
        slots.add(new Slot(What.PLACE, id, null, null));
        for (Version version : List.of(base, mine, theirs)) {
            ModelElement element = version.elements.get(id);
            if (element == null) {
                continue;
            }
            element.attributes().keySet().forEach(f -> slots.add(new Slot(What.ATTRIBUTE, id, f, null)));
            element.allReferences().forEach((f, targets) -> {
                Kind kind = facts.kind(element.type(), f);
                if (kind == Kind.SINGLE) {
                    slots.add(new Slot(What.SINGLE, id, f, null));
                    return;
                }
                if (kind == Kind.MANY) {
                    targets.forEach(target -> slots.add(new Slot(What.MEMBER, id, f, target)));
                }
                slots.add(new Slot(What.ORDER, id, f, null));
            });
            element.allMaps().forEach((f, map) -> map.keySet().forEach(k -> slots.add(new Slot(What.ENTRY, id, f, k))));
            Set<String> lists = new LinkedHashSet<>(element.allMultiAttributes().keySet());
            lists.addAll(element.allFeatureMaps().keySet());
            for (String f : lists) {
                if (repeats(id, f)) {
                    slots.add(new Slot(What.VALUES, id, f, null));
                } else {
                    version.values(id, f).forEach(value -> slots.add(new Slot(What.VALUE, id, f, value)));
                    slots.add(new Slot(What.ORDER, id, f, null));
                }
            }
        }
        return slots;
    }

    /** Whether any version holds one value twice in this list, which then has no members to merge one by one. */
    private boolean repeats(ModelElementId id, String feature) {
        for (Version version : List.of(base, mine, theirs)) {
            List<Object> values = version.values(id, feature);
            if (new HashSet<>(values).size() < values.size()) {
                return true;
            }
        }
        return false;
    }

    private List<?> list(Version version, Slot order) {
        List<?> references = version.references(order.element(), order.feature());
        return references.isEmpty() ? version.values(order.element(), order.feature()) : references;
    }

    private boolean reordered(Version side, Slot order) {
        List<Object> before = new ArrayList<>(list(base, order));
        List<Object> after = new ArrayList<>(list(side, order));
        Set<Object> were = new HashSet<>(before);
        before.retainAll(new HashSet<>(after));
        after.retainAll(were);
        return !before.equals(after);
    }

    /** A reference that went because the same side deleted what it names is part of that deletion. */
    private boolean lostWithItsTarget(Version side, Slot slot) {
        if (slot.what() == What.MEMBER) {
            return base.has((ModelElementId) slot.member()) && !side.has((ModelElementId) slot.member());
        }
        if (slot.what() == What.SINGLE && side.value(slot) == null) {
            return !side.has((ModelElementId) base.value(slot));
        }
        if (slot.what() == What.PLACE && side.place(slot.element()) == null) {
            return !side.has(base.place(slot.element()).container());
        }
        return false;
    }

    // --- decided together -------------------------------------------------------

    private void group(boolean ofMine, Collection<AbstractOperation> edits) {
        for (AbstractOperation edit : edits) {
            Change first = null;
            for (Slot slot : touched(edit, new LinkedHashSet<>())) {
                Change change = new Change(ofMine, slot);
                if (!joined.containsKey(change)) {
                    continue; // another edit took it back
                }
                if (first == null) {
                    first = change;
                } else {
                    join(first, change);
                }
            }
        }
    }

    private String type(ModelElementId id) {
        for (Version version : List.of(base, mine, theirs)) {
            if (version.has(id)) {
                return version.elements.get(id).type();
            }
        }
        return null;
    }

    private Set<Slot> touched(AbstractOperation edit, Set<Slot> slots) {
        if (edit instanceof CompositeOperation composite) {
            composite.subOperations().forEach(sub -> touched(sub, slots));
        } else if (edit instanceof CreateDeleteOperation cd) {
            for (ModelElement element : cd.elements()) {
                slots.add(new Slot(cd.isDelete() ? What.EXISTS : What.PLACE, element.id(), null, null));
            }
        } else if (edit instanceof ReparentOperation reparent) {
            slots.add(new Slot(What.PLACE, reparent.child(), null, null));
        } else if (edit instanceof FeatureOperation op && type(op.modelElementId()) != null) {
            ModelElementId id = op.modelElementId();
            String f = op.featureName();
            if (op instanceof AttributeOperation) {
                slots.add(new Slot(What.ATTRIBUTE, id, f, null));
            } else if (op instanceof MapOperation map) {
                slots.add(new Slot(What.ENTRY, id, f, map.key()));
            } else if (op instanceof FeatureMapOperation entry) {
                slots.add(new Slot(What.VALUES, id, f, null));
                slots.add(new Slot(What.VALUE, id, f, entry.entry()));
            } else if (op instanceof MultiAttributeOperation values) {
                slots.add(new Slot(What.VALUES, id, f, null));
                values.values().forEach(value -> slots.add(new Slot(What.VALUE, id, f, value)));
            } else if (op instanceof SingleReferenceOperation) {
                slots.add(new Slot(What.SINGLE, id, f, null));
            } else if (op instanceof MReferenceMoveOperation) {
                slots.add(new Slot(What.ORDER, id, f, null));
            } else if (op instanceof MultiReferenceOperation many) {
                for (ModelElementId value : many.values()) {
                    slots.add(switch (facts.kind(type(id), f)) {
                        case CONTAINS -> new Slot(What.PLACE, value, null, null);
                        case OPPOSITE -> new Slot(What.MEMBER, value, facts.primary(type(id), f), id);
                        default -> new Slot(What.MEMBER, id, f, value);
                    });
                }
            }
        }
        return slots;
    }

    private Change find(Change change) {
        Change at = change;
        while (!joined.get(at).equals(at)) {
            at = joined.get(at);
        }
        joined.put(change, at);
        return at;
    }

    private void join(Change one, Change other) {
        joined.put(find(other), find(one));
    }

    private boolean conflicts(Change change) {
        Change set = find(change);
        return conflicting.stream().anyMatch(c -> find(c).equals(set));
    }

    private void findConflicts() {
        for (Change change : List.copyOf(joined.keySet())) {
            Slot slot = change.slot();
            if (slot.what() == What.EXISTS) {
                continue; // found from the changes inside what it deleted
            }
            Change opposing = new Change(!change.mine(), slot);
            if (slot.what() != What.ORDER && joined.containsKey(opposing)
                    && !Objects.equals(mine.value(slot), theirs.value(slot))) {
                join(change, opposing);
                conflicting.add(change);
            }
            Version side = side(change.mine());
            if (slot.what() != What.ORDER || rules == Rules.WHOLE_EDITS && !isOpposite(slot)) {
                needs(change, slot.element());
            }
            if (slot.what() == What.PLACE && side.place(slot.element()) != null) {
                needs(change, side.place(slot.element()).container());
            }
            if (rules == Rules.WHOLE_EDITS) {
                for (ModelElementId target : newTargets(side, slot)) {
                    needs(change, target);
                }
            }
        }
    }

    private boolean isOpposite(Slot order) {
        String type = type(order.element());
        return !list(side(true), order).isEmpty() && list(side(true), order).get(0) instanceof ModelElementId
                && facts.kind(type, order.feature()) == Kind.OPPOSITE;
    }

    /** What a change makes something refer to. A created element brings its references with it. */
    private Set<ModelElementId> newTargets(Version side, Slot slot) {
        Set<ModelElementId> targets = new LinkedHashSet<>();
        if (slot.what() == What.MEMBER && Boolean.TRUE.equals(side.value(slot))) {
            targets.add((ModelElementId) slot.member());
        } else if (slot.what() == What.SINGLE && side.value(slot) != null) {
            targets.add((ModelElementId) side.value(slot));
        } else if (slot.what() == What.ENTRY && side.value(slot) != null) {
            if (slot.member() instanceof ModelElementId key) {
                targets.add(key);
            }
            if (((MapValue) side.value(slot)).isReference()) {
                targets.add(((MapValue) side.value(slot)).reference());
            }
        } else if (slot.what() == What.PLACE && !base.has(slot.element())) {
            ModelElement created = side.elements.get(slot.element());
            created.allReferences().forEach((f, all) -> {
                if (facts.kind(created.type(), f) != Kind.OPPOSITE) {
                    targets.addAll(all);
                }
            });
        }
        return targets;
    }

    /** Joins a change with the other side's deletion of {@code id}, and of what holds it, if that side deleted them. */
    private void needs(Change change, ModelElementId id) {
        Version other = side(!change.mine());
        ModelElementId at = id;
        while (at != null && base.has(at) && !other.has(at)) {
            join(change, new Change(!change.mine(), new Slot(What.EXISTS, at, null, null)));
            conflicting.add(change);
            Place place = side(change.mine()).has(at) ? side(change.mine()).place(at) : null;
            at = place == null ? null : place.container();
        }
    }

    // --- the result -------------------------------------------------------------

    private boolean holds(boolean ofMine, Slot slot) {
        Change change = new Change(ofMine, slot);
        if (!joined.containsKey(change)) {
            return false;
        }
        return !conflicts(change) || (ofMine ? mineWins && !lostToALoop.contains(find(change))
                : !mineWins || rules == Rules.WHOLE_EDITS);
    }

    /** The version whose value {@code slot} takes. */
    private Version source(Slot slot) {
        if (holds(true, slot)) {
            return mine;
        }
        if (holds(false, slot)) {
            return theirs;
        }
        return base.has(slot.element()) ? base : theirs.has(slot.element()) ? theirs : mine;
    }

    private boolean exists(ModelElementId id) {
        boolean inMine = mine.has(id);
        if (inMine && theirs.has(id)) {
            return true;
        }
        if (!inMine && !theirs.has(id)) {
            return false;
        }
        return base.has(id) ? !holds(!inMine, new Slot(What.EXISTS, id, null, null))
                : holds(inMine, new Slot(What.PLACE, id, null, null));
    }

    private InMemoryProject assemble() {
        while (true) {
            Set<ModelElementId> all = new LinkedHashSet<>(theirs.elements.keySet());
            all.addAll(mine.elements.keySet());
            all.removeIf(id -> !exists(id));
            Map<ModelElementId, Place> places = new HashMap<>();
            for (ModelElementId id : all) {
                Place place = source(new Slot(What.PLACE, id, null, null)).place(id);
                if (place != null && !all.contains(place.container()) && rules == Rules.WHOLE_EDITS) {
                    place = theirs.has(id) ? theirs.place(id) : base.place(id); // the move is dropped, not the element
                }
                if (place != null && all.contains(place.container())) {
                    places.put(id, place);
                }
            }
            if (!breaksALoop(places)) {
                return build(all, places);
            }
        }
    }

    /** Finds an element inside itself, and makes the moves of both sides that led to it one conflict. */
    private boolean breaksALoop(Map<ModelElementId, Place> places) {
        for (ModelElementId start : places.keySet()) {
            Set<ModelElementId> path = new LinkedHashSet<>();
            ModelElementId at = start;
            while (at != null && path.add(at)) {
                at = places.get(at) == null ? null : places.get(at).container();
            }
            if (at == null) {
                continue;
            }
            Change first = null;
            boolean both = false;
            for (ModelElementId id : path) {
                for (boolean ofMine : new boolean[] {true, false}) {
                    Slot slot = new Slot(What.PLACE, id, null, null);
                    if (holds(ofMine, slot)) {
                        Change change = new Change(ofMine, slot);
                        both |= first != null && first.mine() != ofMine;
                        if (first != null) {
                            join(first, change);
                        }
                        first = change;
                    }
                }
            }
            if (!both) {
                throw new IllegalStateException("a loop that one side made: " + path);
            }
            conflicting.add(first);
            if (rules == Rules.WHOLE_EDITS) {
                lostToALoop.add(find(first)); // their move is in their version, so mine is the one to go
            }
            return true;
        }
        return false;
    }

    private InMemoryProject build(Set<ModelElementId> all, Map<ModelElementId, Place> places) {
        InMemoryProject merged = new InMemoryProject();
        for (ModelElementId id : all) {
            ModelElement element = ModelElement.create(id, type(id));
            merged.addElement(element);
            for (Slot slot : slots(id)) {
                Object value = slot.what() == What.ORDER ? null : source(slot).value(slot);
                switch (slot.what()) {
                    case ATTRIBUTE -> element.setAttribute(slot.feature(), value);
                    case SINGLE -> {
                        if (value != null && !all.contains(value) && theirs.has(id)) {
                            value = theirs.value(slot); // my change cannot land, so theirs stands
                        }
                        if (value != null && all.contains(value)) {
                            element.references(slot.feature()).add((ModelElementId) value);
                        }
                    }
                    case ENTRY -> {
                        if (value != null && !(slot.member() instanceof ModelElementId key && !all.contains(key))
                                && !(((MapValue) value).isReference() && !all.contains(((MapValue) value).reference()))) {
                            element.mapValues(slot.feature()).put(slot.member(), (MapValue) value);
                        }
                    }
                    case VALUES -> ((List<?>) value).forEach(each -> addValue(element, slot.feature(), each, all));
                    case MEMBER -> {
                        if (Boolean.TRUE.equals(value) && all.contains(slot.member())) {
                            element.references(slot.feature()).add((ModelElementId) slot.member());
                        }
                    }
                    case VALUE -> {
                        if (Boolean.TRUE.equals(value)) {
                            addValue(element, slot.feature(), slot.member(), all);
                        }
                    }
                    default -> { }
                }
            }
        }
        for (Map.Entry<ModelElementId, Place> each : places.entrySet()) {
            merged.element(each.getValue().container()).references(each.getValue().feature()).add(each.getKey());
        }
        for (ModelElementId id : all) {
            for (Slot slot : slots(id)) {
                if (slot.what() == What.ORDER && facts.kind(type(id), slot.feature()) == Kind.OPPOSITE) {
                    String primary = facts.primary(type(id), slot.feature());
                    for (ModelElementId other : all) {
                        if (merged.element(other).allReferences().getOrDefault(primary, List.of()).contains(id)) {
                            merged.element(id).references(slot.feature()).add(other);
                        }
                    }
                }
            }
        }
        for (ModelElementId id : all) {
            for (Slot slot : slots(id)) {
                if (slot.what() == What.ORDER) {
                    order(slot, merged.element(id));
                }
            }
        }
        return merged;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void addValue(ModelElement element, String feature, Object value, Set<ModelElementId> all) {
        if (!(value instanceof FeatureMapEntry entry)) {
            element.attributeValues(feature).add(value);
        } else if (!entry.isReference() || all.contains(entry.value().reference())) {
            element.featureMap(feature).add(entry);
        }
    }

    /** Their order, or mine if only I changed it; a member that version lacks goes after the one it follows in its own. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void order(Slot slot, ModelElement element) {
        List members = element.allFeatureMaps().containsKey(slot.feature()) ? (List) element.featureMap(slot.feature())
                : element.allMultiAttributes().containsKey(slot.feature()) ? (List) element.attributeValues(slot.feature())
                : (List) element.references(slot.feature());
        if (members.size() < 2) {
            return;
        }
        boolean mineFirst = holds(true, slot) && !holds(false, slot) || !theirs.has(slot.element());
        Version first = mineFirst ? mine : theirs;
        Version second = mineFirst ? theirs : mine;
        Set<Object> left = new LinkedHashSet<>(members);
        List<Object> ordered = new ArrayList<>();
        for (Object member : list(first, slot)) {
            if (left.remove(member)) {
                ordered.add(member);
            }
        }
        for (Version version : List.of(second, base)) {
            Object before = null;
            for (Object member : list(version, slot)) {
                if (left.remove(member)) {
                    ordered.add(before == null ? 0 : ordered.indexOf(before) + 1, member);
                }
                if (ordered.contains(member)) {
                    before = member;
                }
            }
        }
        ordered.addAll(left);
        members.clear();
        members.addAll(ordered);
    }
}
