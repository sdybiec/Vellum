package com.humanfactor.emf.repository.merge;

import com.humanfactor.emf.repository.model.FeatureMapEntry;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.KeyFacts;
import com.humanfactor.emf.repository.model.MapValue;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.model.StructureFacts;
import com.humanfactor.emf.repository.model.StructureFacts.Role;
import com.humanfactor.emf.repository.validate.DuplicateKeys;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Merges two versions of a project that started from one base (design note
 * {@code docs/design/merging-states-instead-of-edits.md}).
 *
 * <p>A pure function of versions: it sees no operations and changes nothing it is given. So how a user got to a version, by
 * undoing, or deleting and adding again, cannot matter, and a small model can be checked in every combination
 * ({@code EveryMergeOfASmallModelTest}).
 *
 * <h2>How it works</h2>
 * <ol>
 * <li>A version is a set of slots: whether an element exists, its place, a value, one member of a list, a list's order.
 * List what each side changed. A link that went because the same side deleted its target is part of that deletion.
 * <li>Join changes that have to be decided together: two different values for one slot, a deletion and the other side's
 * changes inside what it deleted, and the changes of one command. Each joined set that holds a conflict is decided once.
 * <li>A change that lost leaves the slot as the base had it. Put the result together from what is left. Where that is not a
 * model (two elements in a place for one, an element inside itself, a partner with two holders, two equal keys), the
 * changes that led there are a conflict too. Decide it, and start this step again.
 * </ol>
 *
 * <p>Two rules are not about slots. An element whose deletion lost gets the values its deleter last gave it, where the other
 * side did not change them. An element whose place no longer exists and that no change put there goes to the top level,
 * and {@link Result#movedToTop} names it.
 */
final class VersionMerge {

    /** Who made a change. */
    enum Side {
        MINE, THEIRS;

        Side other() {
            return this == MINE ? THEIRS : MINE;
        }
    }

    /** The kinds of slots. */
    enum What { EXISTS, PLACE, ATTRIBUTE, ONE, ENTRY, VALUE, MEMBER, ORDER }

    /**
     * One thing about an element that is decided on its own.
     *
     * @param feature the feature, or {@code null} for whether the element exists and for its place
     * @param member the map key or the list member, or {@code null} for the other kinds
     */
    record Slot(What what, ModelElementId element, String feature, Object member) {
        /** Without the number that tells equal values of one list apart. */
        Slot plain() {
            return member instanceof Nth nth ? new Slot(what, element, feature, nth.value()) : this;
        }
    }

    /** The second and later of equal values in one list, so that each counts. */
    record Nth(Object value, int n) { }

    /** Where an element is. */
    record Place(ModelElementId container, String feature) { }

    private record Change(Side side, Slot slot) { }

    /** Changes that contradict each other, with all that has to be decided with them. */
    record Clash(Set<Slot> mine, Set<Slot> theirs) { }

    /** Decides a clash. */
    @FunctionalInterface
    interface Resolver {
        Side winner(Clash clash);
    }

    /**
     * The merged version.
     *
     * @param project the elements of the versions, as merged
     * @param clashes each clash with its winner, in the order they were found
     * @param movedToTop elements that are at the top level because what held them is gone
     * @param droppedLinks links a side set that the result cannot have, because their target is gone
     * @param undone changes in no clash that a decision about another left no room for; empty without one
     */
    record Result(InMemoryProject project, Map<Clash, Side> clashes, Set<ModelElementId> movedToTop,
                         Set<Slot> droppedLinks, Set<Slot> undone) { }

    private final StructureFacts facts;
    private final KeyFacts keys;
    private final Resolver resolver;
    /** Elements the versions leave out because neither side touched them; a link to one is kept as it is. */
    private final Predicate<ModelElementId> untouched;
    private final Version base;
    private final Version mine;
    private final Version theirs;
    /** Each side's deleted elements as they were when it deleted them. */
    private final Map<Side, Map<ModelElementId, ModelElement>> lastSeen;
    private final Map<Place, Set<Object>> lastSeenMembers = new HashMap<>();

    private final Map<Change, Change> joined = new LinkedHashMap<>();
    /** The changes of each joined set, under the one that stands for it, in any order. */
    private final Map<Change, List<Change>> groups = new HashMap<>();
    /** Where each change is in {@link #joined}. */
    private final Map<Change, Integer> listed = new HashMap<>();
    private final Map<Change, Side> decided = new HashMap<>();
    /** Changes that hold for no side: undoing them was the only way left to a sound result. */
    private final Set<Change> revoked = new HashSet<>();
    private final Set<Set<ModelElementId>> knownDuplicates = new HashSet<>();
    private final Map<Clash, Side> clashes = new LinkedHashMap<>();
    private final Map<ModelElementId, Set<Slot>> slotsOf = new HashMap<>();
    private Set<Slot> dropped = new LinkedHashSet<>();

    private VersionMerge(Inputs in, StructureFacts facts, KeyFacts keys, Resolver resolver) {
        this.facts = facts;
        this.keys = keys;
        this.resolver = resolver;
        this.untouched = id -> !in.base().contains(id) && !in.mine().contains(id) && !in.theirs().contains(id);
        this.base = new Version(in.base());
        this.mine = new Version(in.mine());
        this.theirs = new Version(in.theirs());
        this.lastSeen = Map.of(Side.MINE, in.deletedByMe(), Side.THEIRS, in.deletedByThem());
    }

    /**
     * What is merged. The three projects hold the same part of a model: every element that either side touched, and what
     * holds each one. An element that all three leave out has to be the same in all of them.
     *
     * @param deletedByMe elements I deleted, as they were when I did; may lack some, which then come back as in the base
     * @param myCommands sets of slots I changed that win or lose together
     */
    record Inputs(Project base, Project mine, Project theirs, Map<ModelElementId, ModelElement> deletedByMe,
                         Map<ModelElementId, ModelElement> deletedByThem, Collection<Set<Slot>> myCommands,
                         Collection<Set<Slot>> theirCommands) {

        Inputs(Project base, Project mine, Project theirs) {
            this(base, mine, theirs, Map.of(), Map.of(), List.of(), List.of());
        }
    }

    static Result merge(Inputs in, StructureFacts facts, KeyFacts keys, Resolver resolver) {
        VersionMerge merge = new VersionMerge(in, facts, keys, resolver);
        merge.list(Side.MINE);
        merge.list(Side.THEIRS);
        merge.joinCommands(Side.MINE, in.myCommands());
        merge.joinCommands(Side.THEIRS, in.theirCommands());
        merge.findClashes();
        return merge.assemble();
    }

    // --- a version --------------------------------------------------------------

    /** One version, without links to what it does not hold, and with each element's place. */
    private final class Version {
        final Map<ModelElementId, ModelElement> elements = new LinkedHashMap<>();
        final Map<ModelElementId, Place> places = new HashMap<>();
        final Map<Place, Set<Object>> memberSets = new HashMap<>();

        Version(Project project) {
            for (ModelElementId id : project.elementIds()) {
                elements.put(id, project.elementForReading(id).deepCopy());
            }
            for (ModelElement each : elements.values()) {
                for (Map.Entry<String, List<ModelElementId>> reference : each.allReferences().entrySet()) {
                    reference.getValue().removeIf(target -> !mayName(target));
                    if (contains(each.type(), reference.getKey())) {
                        reference.getValue().forEach(child -> places.put(child, new Place(each.id(), reference.getKey())));
                    }
                }
                for (Map<Object, MapValue> map : each.allMaps().values()) {
                    for (Object key : new ArrayList<>(map.keySet())) {
                        if (!canStand(key, this::mayName) || !canStand(map.get(key), this::mayName)) {
                            map.remove(key);
                        }
                    }
                }
                for (List<FeatureMapEntry> entries : each.allFeatureMaps().values()) {
                    entries.removeIf(entry -> !canStand(entry, this::mayName));
                }
            }
        }

        boolean has(ModelElementId id) {
            return elements.containsKey(id);
        }

        boolean mayName(ModelElementId id) {
            return has(id) || untouched.test(id);
        }

        Place place(ModelElementId id) {
            return places.get(id);
        }

        /** The members of a list, the keys of a map; equal values are told apart as {@link Nth}. */
        List<Object> members(ModelElementId id, String feature) {
            return has(id) ? membersOf(elements.get(id), feature) : List.of();
        }

        /** What a slot holds, or null for nothing. */
        Object value(Slot slot) {
            return switch (slot.what()) {
                case EXISTS -> has(slot.element());
                case PLACE -> place(slot.element());
                default -> has(slot.element()) ? valueIn(elements.get(slot.element()), slot, memberSets) : null;
            };
        }
    }

    /** What a slot holds in {@code element}; {@code known} keeps the members of its lists, asked for one at a time. */
    private static Object valueIn(ModelElement element, Slot slot, Map<Place, Set<Object>> known) {
        return switch (slot.what()) {
            case ATTRIBUTE -> element.attributes().get(slot.feature());
            case ONE -> first(element.allReferences().get(slot.feature()));
            case ENTRY -> element.allMaps().getOrDefault(slot.feature(), Map.of()).get(slot.member());
            case VALUE, MEMBER -> known.computeIfAbsent(new Place(slot.element(), slot.feature()),
                    list -> new HashSet<>(membersOf(element, slot.feature()))).contains(slot.member()) ? Boolean.TRUE : null;
            default -> throw new IllegalArgumentException(slot.toString());
        };
    }

    private static List<Object> membersOf(ModelElement element, String feature) {
        List<?> held = element.allReferences().get(feature);
        if (held == null) {
            held = element.allMultiAttributes().get(feature);
        }
        if (held == null) {
            held = element.allFeatureMaps().get(feature);
        }
        if (held == null) {
            Map<Object, MapValue> map = element.allMaps().get(feature);
            held = map == null ? List.of() : new ArrayList<>(map.keySet());
        }
        Map<Object, Integer> seen = new HashMap<>();
        List<Object> members = new ArrayList<>(held.size());
        for (Object value : held) {
            int n = seen.merge(value, 1, Integer::sum) - 1;
            members.add(n == 0 ? value : new Nth(value, n));
        }
        return members;
    }

    static Object withoutNumber(Object member) {
        return member instanceof Nth nth ? nth.value() : member;
    }

    private static <T> T first(List<T> values) {
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    private boolean contains(String type, String feature) {
        Role role = facts.role(type, feature);
        return role == Role.CONTAINS_ONE || role == Role.CONTAINS_MANY;
    }

    /** Whether the elements a value names are there. */
    private static boolean canStand(Object value, Predicate<ModelElementId> there) {
        Object plain = withoutNumber(value);
        if (plain instanceof FeatureMapEntry entry) {
            plain = entry.value();
        }
        if (plain instanceof MapValue cell) {
            plain = cell.isReference() ? cell.reference() : null;
        }
        return !(plain instanceof ModelElementId id) || there.test(id);
    }

    /** {@code Objects.equals} that never asks a value whether it equals null; see {@code OverlayDiff.same}. */
    private static boolean same(Object a, Object b) {
        return a == b || a != null && b != null && a.equals(b);
    }

    // --- changes ----------------------------------------------------------------

    private Version version(Side side) {
        return side == Side.MINE ? mine : theirs;
    }

    private boolean createdBy(Side side, ModelElementId id) {
        return !base.has(id) && version(side).has(id) && !version(side.other()).has(id);
    }

    private boolean deletedBy(Side side, ModelElementId id) {
        return base.has(id) && !version(side).has(id);
    }

    private void list(Side side) {
        Version version = version(side);
        for (ModelElementId id : base.elements.keySet()) {
            if (!version.has(id)) {
                add(side, new Slot(What.EXISTS, id, null, null));
            }
        }
        for (ModelElementId id : version.elements.keySet()) {
            if (createdBy(side, id)) {
                // Nobody else knows it, so only where it is, and whom it takes from another, can clash.
                add(side, new Slot(What.PLACE, id, null, null));
                for (Slot slot : slots(id)) {
                    if (slot.what() == What.ONE && isExclusive(slot) && version.value(slot) != null) {
                        add(side, slot);
                    }
                }
                continue;
            }
            for (Slot slot : slots(id)) {
                if (slot.what() == What.ORDER ? reordered(version, slot)
                        : !same(base.value(slot), version.value(slot)) && !wentWithItsTarget(version, slot)) {
                    add(side, slot);
                }
            }
        }
    }

    private void add(Side side, Slot slot) {
        Change change = new Change(side, slot);
        joined.put(change, change);
        groups.put(change, new ArrayList<>(List.of(change)));
        listed.put(change, listed.size());
    }

    private boolean isExclusive(Slot slot) {
        return facts.role(type(slot.element()), slot.feature()) == Role.ONE_EXCLUSIVE;
    }

    private String type(ModelElementId id) {
        for (Version version : List.of(base, theirs, mine)) {
            if (version.has(id)) {
                return version.elements.get(id).type();
            }
        }
        throw new IllegalArgumentException("in no version: " + id);
    }

    /** Every slot of {@code id} that any version has something in. */
    private Set<Slot> slots(ModelElementId id) {
        return slotsOf.computeIfAbsent(id, i -> {
            Set<Slot> slots = new LinkedHashSet<>();
            slots.add(new Slot(What.PLACE, id, null, null));
            for (Version version : List.of(theirs, mine, base)) {
                if (version.has(id)) {
                    collectSlots(version.elements.get(id), slots);
                }
            }
            for (Side side : Side.values()) {
                ModelElement last = deletedBy(side, id) ? lastSeen.get(side).get(id) : null;
                if (last != null) {
                    collectSlots(last, slots);
                }
            }
            return slots;
        });
    }

    private void collectSlots(ModelElement element, Set<Slot> slots) {
        ModelElementId id = element.id();
        element.attributes().keySet().forEach(f -> slots.add(new Slot(What.ATTRIBUTE, id, f, null)));
        for (String f : element.allReferences().keySet()) {
            Role role = facts.role(element.type(), f);
            if (role == Role.ONE || role == Role.ONE_EXCLUSIVE) {
                slots.add(new Slot(What.ONE, id, f, null));
                continue;
            }
            if (role == Role.MANY) {
                membersOf(element, f).forEach(member -> slots.add(new Slot(What.MEMBER, id, f, member)));
            }
            slots.add(new Slot(What.ORDER, id, f, null));
        }
        for (String f : element.allMaps().keySet()) {
            membersOf(element, f).forEach(key -> slots.add(new Slot(What.ENTRY, id, f, key)));
            slots.add(new Slot(What.ORDER, id, f, null));
        }
        Set<String> lists = new LinkedHashSet<>(element.allMultiAttributes().keySet());
        lists.addAll(element.allFeatureMaps().keySet());
        for (String f : lists) {
            membersOf(element, f).forEach(member -> slots.add(new Slot(What.VALUE, id, f, member)));
            slots.add(new Slot(What.ORDER, id, f, null));
        }
    }

    private boolean reordered(Version version, Slot order) {
        List<Object> before = new ArrayList<>(base.members(order.element(), order.feature()));
        List<Object> after = new ArrayList<>(version.members(order.element(), order.feature()));
        if (before.equals(after)) {
            return false;
        }
        Set<Object> were = new HashSet<>(before);
        before.retainAll(new HashSet<>(after));
        after.retainAll(were);
        return !before.equals(after);
    }

    /** Whether a link went, or an element left its place, only because the same side deleted the other end. */
    private boolean wentWithItsTarget(Version version, Slot slot) {
        Object was = base.value(slot);
        if (was == null || version.value(slot) != null) {
            return false;
        }
        if (was instanceof Place place) {
            return !version.has(place.container());
        }
        return !canStand(slot.what() == What.ONE || slot.what() == What.ENTRY ? was : slot.member(), version::mayName)
                || slot.what() == What.ENTRY && !canStand(slot.member(), version::mayName);
    }

    // --- decided together -------------------------------------------------------

    private void joinCommands(Side side, Collection<Set<Slot>> commands) {
        if (commands.isEmpty()) {
            return;
        }
        Map<Slot, List<Change>> bySlot = new HashMap<>();
        for (Change change : joined.keySet()) {
            // What a command made is no part of the choice: losing the rest is no reason to lose that.
            if (change.side() == side && !createdBy(side, change.slot().element())) {
                bySlot.computeIfAbsent(change.slot().plain(), s -> new ArrayList<>()).add(change);
            }
        }
        for (Set<Slot> command : commands) {
            Change first = null;
            for (Slot slot : command) {
                for (Change change : bySlot.getOrDefault(slot, List.of())) {
                    if (first == null) {
                        first = change;
                    } else {
                        join(first, change);
                    }
                }
            }
        }
    }

    private Change find(Change change) {
        Change at = change;
        while (!joined.get(at).equals(at)) {
            at = joined.get(at);
        }
        joined.put(change, at);
        return at;
    }

    /** Joins two sets, of which at most one is decided, or both alike. */
    private void join(Change one, Change other) {
        Change first = find(one);
        Change second = find(other);
        if (!first.equals(second)) {
            joined.put(second, first);
            List<Change> larger = groups.get(first);
            List<Change> smaller = groups.remove(second);
            if (larger.size() < smaller.size()) {
                List<Change> swapped = larger;
                larger = smaller;
                smaller = swapped;
            }
            larger.addAll(smaller);
            groups.put(first, larger);
            Side winner = decided.remove(second);
            if (winner != null) {
                decided.put(first, winner);
            }
        }
    }

    private Side winner(Change change) {
        return decided.get(find(change));
    }

    private void decide(Change change) {
        Change set = find(change);
        if (!decided.containsKey(set)) {
            ask(set, Set.of());
        }
    }

    /** Asks about a set of joined changes; {@code against} are changes already decided that it cannot stand with. */
    private Side ask(Change set, Set<Change> against) {
        Set<Slot> my = new LinkedHashSet<>();
        Set<Slot> their = new LinkedHashSet<>();
        List<Change> group = groups.get(set);
        group.sort((a, b) -> listed.get(a) - listed.get(b));
        for (Change each : group) {
            (each.side() == Side.MINE ? my : their).add(each.slot());
        }
        for (Change each : against) {
            (each.side() == Side.MINE ? my : their).add(each.slot());
        }
        Clash clash = new Clash(Collections.unmodifiableSet(my), Collections.unmodifiableSet(their));
        Side winner = Objects.requireNonNull(resolver.winner(clash), "winner");
        decided.put(set, winner);
        clashes.put(clash, winner);
        return winner;
    }

    private void findClashes() {
        Set<Change> clashing = new LinkedHashSet<>();
        for (Change change : new ArrayList<>(joined.keySet())) {
            Slot slot = change.slot();
            if (slot.what() == What.EXISTS) {
                continue; // found from the changes inside what it deleted
            }
            Change opposing = new Change(change.side().other(), slot);
            if (slot.what() != What.ORDER && joined.containsKey(opposing)
                    && !same(mine.value(slot), theirs.value(slot))) {
                join(change, opposing);
                clashing.add(change);
            }
            if (needsWhatTheyDeleted(change)) {
                clashing.add(change);
            }
        }
        for (Change change : clashing) {
            decide(change);
        }
    }

    /**
     * Joins a change with the other side's deletion of the element it changes, and of all that held it, if that side
     * deleted them. An element put into a deleted one, or into something new inside one, needs that too, and so does a new
     * link to a deleted one: dropping it would lose an edit nobody was asked about.
     */
    private boolean needsWhatTheyDeleted(Change change) {
        Slot slot = change.slot();
        Version version = version(change.side());
        ModelElementId at = slot.element();
        if (slot.what() == What.ORDER && follows(slot)) {
            return false; // it changes with other elements' links, which is no reason to keep this one
        }
        boolean found = false;
        boolean isLink = slot.what() != What.ORDER && slot.what() != What.PLACE;
        Object value = isLink ? version.value(slot) : null;
        for (ModelElementId target : targets(slot, value)) {
            found |= needsWithWhatHeldIt(change, target);
        }
        if (isLink && value == null && facts.opposite(type(at), slot.feature()) != null) {
            return found; // a removed link of a pair is gone either way
        }
        if (!deletedBy(change.side().other(), at)) {
            if (slot.what() != What.PLACE || version.place(at) == null) {
                return found;
            }
            at = version.place(at).container();
            Set<ModelElementId> seen = new HashSet<>();
            while (at != null && createdBy(change.side(), at) && seen.add(at)) {
                at = version.place(at) == null ? null : version.place(at).container();
            }
        }
        return found | needsWithWhatHeldIt(change, at);
    }

    /** What a link leads to, or a map entry: its value, and its key. */
    private static List<ModelElementId> targets(Slot slot, Object value) {
        List<ModelElementId> targets = new ArrayList<>();
        if (value == null) {
            return targets;
        }
        for (Object each : List.of(value, slot.member() == null ? "" : withoutNumber(slot.member()))) {
            if (each instanceof ModelElementId id) {
                targets.add(id);
            } else if (each instanceof MapValue cell && cell.isReference()) {
                targets.add(cell.reference());
            } else if (each instanceof FeatureMapEntry entry && entry.isReference()) {
                targets.add(entry.value().reference());
            }
        }
        return targets;
    }

    private boolean needsWithWhatHeldIt(Change change, ModelElementId needed) {
        Version version = version(change.side());
        ModelElementId at = needed;
        boolean found = false;
        while (at != null && deletedBy(change.side().other(), at)) {
            join(change, new Change(change.side().other(), new Slot(What.EXISTS, at, null, null)));
            found = true;
            at = version.place(at) == null ? null : version.place(at).container();
        }
        return found;
    }

    private boolean follows(Slot order) {
        return facts.role(type(order.element()), order.feature()) == Role.FOLLOWS;
    }

    // --- what is left -----------------------------------------------------------

    private boolean holds(Side side, Slot slot) {
        Change change = new Change(side, slot);
        return joined.containsKey(change) && !revoked.contains(change) && winner(change) != side.other();
    }

    private boolean lost(Side side, Slot slot) {
        Change change = new Change(side, slot);
        return joined.containsKey(change) && !revoked.contains(change) && winner(change) == side.other();
    }

    private boolean exists(ModelElementId id) {
        boolean inMine = mine.has(id);
        if (inMine && theirs.has(id)) {
            return true;
        }
        if (!inMine && !theirs.has(id)) {
            return false;
        }
        Side only = inMine ? Side.MINE : Side.THEIRS;
        return base.has(id) ? !holds(only.other(), new Slot(What.EXISTS, id, null, null))
                : !lost(only, new Slot(What.PLACE, id, null, null)); // new, and in something the other side deleted
    }

    /** What a slot of an element in the result holds. */
    private Object value(Slot slot) {
        for (Side side : List.of(Side.MINE, Side.THEIRS)) {
            if (createdBy(side, slot.element())) {
                Change change = new Change(side, slot);
                return joined.containsKey(change) && !holds(side, slot) ? null : version(side).value(slot);
            }
        }
        if (holds(Side.MINE, slot)) {
            return mine.value(slot);
        }
        if (holds(Side.THEIRS, slot)) {
            return theirs.value(slot);
        }
        if (!base.has(slot.element())) {
            // Both have it, as after a commit whose answer was lost.
            return revoked.contains(new Change(Side.THEIRS, slot)) ? null : theirs.value(slot);
        }
        ModelElement last = lastSeen(slot);
        return last != null ? valueIn(last, slot, lastSeenMembers) : base.value(slot);
    }

    /**
     * The element as its deleter last had it, if that deletion lost. Its place, its partner and the order of its lists are
     * the base's all the same: those can clash with the rest of the result, and the question is already answered.
     */
    private ModelElement lastSeen(Slot slot) {
        if (slot.what() == What.PLACE || slot.what() == What.ORDER || slot.what() == What.ONE && isExclusive(slot)) {
            return null;
        }
        for (Side side : Side.values()) {
            if (deletedBy(side, slot.element())) {
                return lastSeen.get(side).get(slot.element());
            }
        }
        return null;
    }

    // --- the result -------------------------------------------------------------

    private Result assemble() {
        while (true) {
            Set<ModelElementId> all = new LinkedHashSet<>();
            for (Version version : List.of(theirs, mine)) {
                for (ModelElementId id : version.elements.keySet()) {
                    if (exists(id)) {
                        all.add(id);
                    }
                }
            }
            Map<ModelElementId, Place> places = new LinkedHashMap<>();
            Set<ModelElementId> moved = new LinkedHashSet<>();
            for (ModelElementId id : all) {
                Place place = (Place) value(new Slot(What.PLACE, id, null, null));
                if (place != null && all.contains(place.container())) {
                    places.put(id, place);
                } else if (place != null || base.has(id) && base.place(id) != null && !putAtTheTop(id)
                        || !base.has(id) && isRevoked(id)) {
                    moved.add(id);
                }
            }
            if (settlePlaces(places) || settleLoops(places) || settlePartners(all)) {
                continue;
            }
            dropped = new LinkedHashSet<>();
            InMemoryProject project = build(all, places);
            if (settleKeys(project)) {
                continue;
            }
            Set<Slot> undone = new LinkedHashSet<>();
            revoked.forEach(change -> undone.add(change.slot()));
            return new Result(project, Collections.unmodifiableMap(clashes), Collections.unmodifiableSet(moved),
                    Collections.unmodifiableSet(dropped), Collections.unmodifiableSet(undone));
        }
    }

    private boolean putAtTheTop(ModelElementId id) {
        Slot slot = new Slot(What.PLACE, id, null, null);
        return holds(Side.MINE, slot) || holds(Side.THEIRS, slot);
    }

    private boolean isRevoked(ModelElementId id) {
        Slot slot = new Slot(What.PLACE, id, null, null);
        return revoked.contains(new Change(Side.MINE, slot)) || revoked.contains(new Change(Side.THEIRS, slot));
    }

    /** Two elements in a place for one. */
    private boolean settlePlaces(Map<ModelElementId, Place> places) {
        Map<Place, ModelElementId> taken = new HashMap<>();
        for (Map.Entry<ModelElementId, Place> each : places.entrySet()) {
            Place place = each.getValue();
            if (facts.role(type(place.container()), place.feature()) == Role.CONTAINS_ONE) {
                ModelElementId other = taken.put(place, each.getKey());
                if (other != null) {
                    if (settle(standing(new Slot(What.PLACE, other, null, null)),
                            standing(new Slot(What.PLACE, each.getKey(), null, null)))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Two elements with the same partner, in a pair that is single at both ends. */
    private boolean settlePartners(Set<ModelElementId> all) {
        Map<List<Object>, Slot> taken = new HashMap<>();
        for (ModelElementId id : all) {
            for (Slot slot : slots(id)) {
                Object partner = slot.what() == What.ONE && isExclusive(slot) ? value(slot) : null;
                if (partner != null && (all.contains(partner) || untouched.test((ModelElementId) partner))) {
                    Slot other = taken.put(List.of(slot.feature(), partner), slot);
                    if (other != null) {
                        if (settle(standing(other), standing(slot))) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    /** The changes that gave a slot its value in the result; none if it is the base's. */
    private List<Change> standing(Slot slot) {
        List<Change> changes = new ArrayList<>();
        for (Side side : Side.values()) {
            if (holds(side, slot)) {
                changes.add(new Change(side, slot));
            }
        }
        return changes;
    }

    /**
     * Settles that two slots want one thing: a clash if each side led to one of them, or else one change is undone.
     * False if no change led there: a base that is no sound model stays as it is.
     */
    private boolean settle(List<Change> one, List<Change> other) {
        if (one.size() == 1 && other.size() == 1 && decideBetween(one.get(0), other.get(0))) {
            return true;
        }
        List<Change> candidates = new ArrayList<>(one);
        if (candidates.isEmpty() || !other.isEmpty() && winner(other.get(0)) == null) {
            candidates = new ArrayList<>(other);
        }
        if (candidates.isEmpty()) {
            return false;
        }
        revoked.addAll(candidates);
        return true;
    }

    /**
     * Asks which of two changes stands, if both cannot. One that won its own clash is not taken back by joining the two,
     * nor does its answer speak for the other: the other is asked about by itself, and if it wins, the first is undone.
     */
    private boolean decideBetween(Change first, Change second) {
        boolean firstDecided = winner(first) != null;
        if (first.side() == second.side() || firstDecided && winner(second) != null) {
            return false;
        }
        if (!firstDecided && winner(second) == null) {
            join(first, second);
            decide(first);
            return true;
        }
        Change open = firstDecided ? second : first;
        Change won = firstDecided ? first : second;
        if (ask(find(open), Set.of(won)) == open.side()) {
            revoked.add(won);
        }
        return true;
    }

    /** An element inside itself: each side's moves are fine alone, and the two together are not. */
    private boolean settleLoops(Map<ModelElementId, Place> places) {
        Set<ModelElementId> fine = new HashSet<>();
        for (ModelElementId start : places.keySet()) {
            List<ModelElementId> path = new ArrayList<>();
            Set<ModelElementId> onPath = new HashSet<>();
            ModelElementId at = start;
            while (at != null && !fine.contains(at) && onPath.add(at)) {
                path.add(at);
                at = places.get(at) == null ? null : places.get(at).container();
            }
            if (at == null || fine.contains(at)) {
                fine.addAll(path);
                continue;
            }
            if (breakLoop(path.subList(path.indexOf(at), path.size()))) {
                return true;
            }
            fine.addAll(path); // the base had it
        }
        return false;
    }

    private boolean breakLoop(List<ModelElementId> loop) {
        List<ModelElementId> sorted = new ArrayList<>(loop);
        sorted.sort((a, b) -> a.value().compareTo(b.value())); // whatever order the versions list their elements in
        List<Change> moves = new ArrayList<>();
        for (ModelElementId id : sorted) {
            if (!createdBy(Side.MINE, id) && !createdBy(Side.THEIRS, id)) {
                moves.addAll(standing(new Slot(What.PLACE, id, null, null)));
            }
        }
        for (Change first : moves) {
            for (Change second : moves) {
                if (first.side() == Side.MINE && !first.slot().equals(second.slot())
                        && standing(first.slot()).size() == 1 && standing(second.slot()).size() == 1
                        && decideBetween(first, second)) {
                    return true;
                }
            }
        }
        if (moves.isEmpty()) {
            return false;
        }
        Change out = moves.get(0);
        for (Change move : moves) {
            if (winner(out) != null && winner(move) == null) {
                out = move;
            }
        }
        revoked.addAll(standing(out.slot()));
        return true;
    }

    /** Two elements of one list with the same {@code eKeys}, which neither side's version had together. */
    private boolean settleKeys(InMemoryProject merged) {
        if (keys.keyAttributes().isEmpty()) {
            return false;
        }
        for (ModelElementId id : merged.elementIds()) {
            ModelElement owner = merged.elementForReading(id);
            for (String feature : new ArrayList<>(owner.allReferences().keySet())) {
                List<String> eKeys = keys.eKeysOf(owner.type(), feature);
                if (eKeys.isEmpty()) {
                    continue;
                }
                for (Map.Entry<List<Object>, List<ModelElementId>> held
                        : DuplicateKeys.byKey(merged, owner, feature, eKeys).entrySet()) {
                    if (held.getValue().size() > 1 && held.getKey().stream().anyMatch(Objects::nonNull)
                            && settleKeys(id, feature, eKeys, held.getValue())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private boolean settleKeys(ModelElementId owner, String feature, List<String> eKeys, List<ModelElementId> alike) {
        for (int i = 0; i < alike.size(); i++) {
            for (int j = i + 1; j < alike.size(); j++) {
                ModelElementId a = alike.get(i);
                ModelElementId b = alike.get(j);
                if (!knownDuplicates.add(Set.of(a, b)) || alike(mine, owner, feature, eKeys, a, b)
                        || alike(theirs, owner, feature, eKeys, a, b)) {
                    continue;
                }
                List<Change> behind = new ArrayList<>();
                for (ModelElementId id : List.of(a, b)) {
                    behind.addAll(standing(new Slot(What.PLACE, id, null, null)));
                    behind.addAll(standing(new Slot(What.MEMBER, owner, feature, id)));
                    for (String key : eKeys) {
                        behind.addAll(standing(new Slot(What.ATTRIBUTE, id, key, null)));
                    }
                }
                behind.removeIf(change -> winner(change) != null);
                Change first = null;
                boolean both = false;
                for (Change change : behind) {
                    both |= first != null && first.side() != change.side();
                    first = first == null ? change : first;
                }
                if (both && settleKeys(behind)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Asks about the changes that gave two elements one key. If mine are chosen, both elements stay and theirs loses
     * nothing: two equal keys are a model still, and taking out an element the other side added would lose all it holds.
     */
    private boolean settleKeys(List<Change> behind) {
        Set<Slot> my = new LinkedHashSet<>();
        Set<Slot> their = new LinkedHashSet<>();
        behind.forEach(change -> (change.side() == Side.MINE ? my : their).add(change.slot()));
        Clash clash = new Clash(Collections.unmodifiableSet(my), Collections.unmodifiableSet(their));
        Side winner = Objects.requireNonNull(resolver.winner(clash), "winner");
        clashes.put(clash, winner);
        if (winner == Side.MINE) {
            return false;
        }
        for (Change change : behind) {
            join(behind.get(0), change);
        }
        decided.put(find(behind.get(0)), winner);
        return true;
    }

    private static boolean alike(Version version, ModelElementId owner, String feature, List<String> eKeys,
                                 ModelElementId a, ModelElementId b) {
        List<Object> members = version.members(owner, feature);
        if (!members.contains(a) || !members.contains(b) || !version.has(a) || !version.has(b)) {
            return false;
        }
        for (String key : eKeys) {
            if (!same(version.elements.get(a).attributes().get(key), version.elements.get(b).attributes().get(key))) {
                return false;
            }
        }
        return true;
    }

    // --- building it ------------------------------------------------------------

    private InMemoryProject build(Set<ModelElementId> all, Map<ModelElementId, Place> places) {
        InMemoryProject merged = new InMemoryProject();
        Predicate<ModelElementId> there = id -> all.contains(id) || untouched.test(id);
        for (ModelElementId id : all) {
            merged.addElement(ModelElement.create(id, type(id)));
        }
        for (ModelElementId id : all) {
            ModelElement element = merged.element(id);
            for (Slot slot : slots(id)) {
                if (slot.what() == What.ORDER) {
                    keepUntouched(slot, element);
                    continue;
                }
                Object value = slot.what() == What.PLACE ? null : value(slot);
                if (value == null) {
                    continue;
                }
                if (!canStand(slot.member(), there) || !canStand(value, there)) {
                    if (holds(Side.MINE, slot) || holds(Side.THEIRS, slot) || !base.has(id)) {
                        dropped.add(slot);
                    }
                    continue;
                }
                switch (slot.what()) {
                    case ATTRIBUTE -> element.setAttribute(slot.feature(), value);
                    case ENTRY -> element.mapValues(slot.feature()).put(slot.member(), (MapValue) value);
                    case VALUE -> addValue(element, slot.feature(), withoutNumber(slot.member()));
                    case ONE -> link(merged, element, slot.feature(), (ModelElementId) value);
                    case MEMBER -> link(merged, element, slot.feature(), (ModelElementId) withoutNumber(slot.member()));
                    default -> throw new IllegalStateException(slot.toString());
                }
            }
        }
        places.forEach((id, place) -> merged.element(place.container()).references(place.feature()).add(id));
        for (ModelElementId id : all) {
            ModelElement element = merged.element(id);
            Set<String> lists = new LinkedHashSet<>(element.allReferences().keySet());
            lists.addAll(element.allMultiAttributes().keySet());
            lists.addAll(element.allFeatureMaps().keySet());
            lists.addAll(element.allMaps().keySet());
            for (String feature : lists) {
                order(new Slot(What.ORDER, id, feature, null), element);
            }
        }
        return merged;
    }

    /** Contents and followers that no version holds as an element: the same in every version that has this one. */
    private void keepUntouched(Slot order, ModelElement element) {
        Role role = facts.role(element.type(), order.feature());
        if (role != Role.FOLLOWS && role != Role.CONTAINS_ONE && role != Role.CONTAINS_MANY) {
            return;
        }
        for (Version version : List.of(theirs, mine, base)) {
            if (version.has(order.element())) {
                for (Object member : version.members(order.element(), order.feature())) {
                    if (withoutNumber(member) instanceof ModelElementId id && untouched.test(id)) {
                        element.references(order.feature()).add(id);
                    }
                }
                return;
            }
        }
    }

    private void link(InMemoryProject merged, ModelElement from, String feature, ModelElementId to) {
        from.references(feature).add(to);
        String opposite = facts.opposite(from.type(), feature);
        if (opposite != null && merged.contains(to)) {
            List<ModelElementId> back = merged.element(to).references(opposite);
            if (!back.contains(from.id())) {
                back.add(from.id());
            }
        }
    }

    private void addValue(ModelElement element, String feature, Object value) {
        if (value instanceof FeatureMapEntry entry) {
            element.featureMap(feature).add(entry);
        } else {
            element.attributeValues(feature).add(value);
        }
    }

    /**
     * Their order, or mine if only I changed it. A member that version lacks goes after the one it follows in another.
     * Both having reordered a list is no conflict: no member is lost by it.
     */
    private void order(Slot slot, ModelElement element) {
        List<Object> members = membersOf(element, slot.feature());
        if (members.size() < 2) {
            return;
        }
        if (element.allMaps().containsKey(slot.feature())) {
            // An edit cannot say where an entry goes, so theirs stay where they are and the others follow.
            Set<Object> ordered = new LinkedHashSet<>();
            for (Version version : List.of(theirs, mine, base)) {
                ordered.addAll(version.members(slot.element(), slot.feature()));
            }
            ordered.retainAll(new HashSet<>(members));
            write(element, slot.feature(), new ArrayList<>(ordered));
            return;
        }
        boolean mineFirst = holds(Side.MINE, slot) && !holds(Side.THEIRS, slot) || !theirs.has(slot.element());
        Set<Object> left = new LinkedHashSet<>(members);
        List<Object> ordered = new ArrayList<>();
        for (Version version : List.of(mineFirst ? mine : theirs, mineFirst ? theirs : mine, base)) {
            Map<Object, List<Object>> after = new HashMap<>();
            List<Object> start = new ArrayList<>();
            List<Object> gap = start;
            Set<Object> known = new HashSet<>(ordered);
            for (Object member : version.members(slot.element(), slot.feature())) {
                if (known.contains(member)) {
                    gap = after.computeIfAbsent(member, m -> new ArrayList<>());
                } else if (left.remove(member)) {
                    gap.add(member);
                }
            }
            List<Object> next = new ArrayList<>(start);
            for (Object member : ordered) {
                next.add(member);
                next.addAll(after.getOrDefault(member, List.of()));
            }
            ordered = next;
        }
        List<Object> rest = new ArrayList<>(left); // brought here by the merge: in no version's list
        rest.sort((a, b) -> String.valueOf(a).compareTo(String.valueOf(b)));
        ordered.addAll(rest);
        write(element, slot.feature(), ordered);
    }

    private static void write(ModelElement element, String feature, List<Object> ordered) {
        if (element.allReferences().containsKey(feature)) {
            element.references(feature).clear();
            ordered.forEach(member -> element.references(feature).add((ModelElementId) withoutNumber(member)));
        } else if (element.allMultiAttributes().containsKey(feature)) {
            element.attributeValues(feature).clear();
            ordered.forEach(member -> element.attributeValues(feature).add(withoutNumber(member)));
        } else if (element.allFeatureMaps().containsKey(feature)) {
            element.featureMap(feature).clear();
            ordered.forEach(member -> element.featureMap(feature).add((FeatureMapEntry) withoutNumber(member)));
        } else {
            Map<Object, MapValue> map = element.mapValues(feature);
            for (Object key : ordered) {
                MapValue cell = map.remove(key);
                map.put(key, cell);
            }
        }
    }
}
