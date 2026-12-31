package com.humanfactor.emf.repository.merge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.merge.VersionMerge.Inputs;
import com.humanfactor.emf.repository.merge.VersionMerge.Side;
import com.humanfactor.emf.repository.merge.VersionMerge.Slot;
import com.humanfactor.emf.repository.merge.VersionMerge.What;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.FeatureMapEntry;
import com.humanfactor.emf.repository.model.KeyFacts;
import com.humanfactor.emf.repository.model.MapValue;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.model.StructureFacts;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

/**
 * Merges every pair of versions of a small model over every base, each side winning in turn, and holds each result to rules
 * that are true of any merge. A merge of versions depends on nothing else, so for these models this is not a sample.
 *
 * <p>An ordinary run takes some of the bases; {@code -Dvellum.merges.every=true} takes all.
 */
class EveryMergeOfASmallModelTest {

    private static final String BOOKS = "books";
    private static final String COVER = "cover";
    private static final String CITES = "cites";
    private static final String CITED_BY = "citedBy";
    private static final String PARTNER = "partner";
    private static final String PARTNER_OF = "partnerOf";
    private static final String TITLE = "title";
    private static final String TAGS = "tags";
    private static final String SEE = "see";

    static final StructureFacts FACTS = new StructureFacts() {
        @Override
        public Role role(String type, String feature) {
            return switch (feature) {
                case BOOKS -> Role.CONTAINS_MANY;
                case COVER -> Role.CONTAINS_ONE;
                case CITES, SEE -> Role.MANY;
                case PARTNER -> Role.ONE_EXCLUSIVE;
                case CITED_BY, PARTNER_OF -> Role.FOLLOWS;
                default -> Role.UNSUPPORTED;
            };
        }

        @Override
        public String opposite(String type, String feature) {
            return switch (feature) {
                case CITES -> CITED_BY;
                case CITED_BY -> CITES;
                case PARTNER -> PARTNER_OF;
                case PARTNER_OF -> PARTNER;
                default -> null;
            };
        }

        @Override
        public boolean followsAlone(String type, String feature) {
            return feature.equals(PARTNER_OF);
        }

        @Override
        public boolean containsInMap(String type, String feature) {
            return false;
        }
    };

    /** Two shelves; a book with a title that cites another; either book on a shelf or at the top, one in the other. */
    @Test
    void shelvesAndBooks() {
        List<InMemoryProject> versions = new ArrayList<>();
        String[] ids = {"s1", "s2", "a", "b"};
        for (String[] at : product(options(null, ""), options(null, ""), options(null, "", "s1", "s2", "b"),
                options(null, "", "s1", "s2", "a"))) {
            if (!fits(ids, at)) {
                continue;
            }
            for (String title : at[2] == null ? options((String) null) : options("x", "y", "z")) {
                for (boolean cites : at[2] != null && at[3] != null ? new boolean[] {false, true} : new boolean[] {false}) {
                    versions.add(version(ids, at, BOOKS, p -> {
                        set(p, "a", TITLE, title);
                        if (cites) {
                            link(p, "a", CITES, "b", CITED_BY);
                        }
                    }));
                }
            }
        }
        everyMerge(versions, 40);
    }

    /** Two owners with a place for one picture each, and at most one partner each, whom they do not share. */
    @Test
    void placesAndPartnersForOne() {
        List<InMemoryProject> versions = new ArrayList<>();
        String[] ids = {"o1", "o2", "p", "q"};
        for (String[] at : product(options(null, ""), options(""), options(null, "", "o1", "o2"),
                options(null, "", "o1", "o2"))) {
            if (!fits(ids, at) || at[2] != null && !at[2].isEmpty() && at[2].equals(at[3])) {
                continue;
            }
            for (String[] partners : product(options("", "p", "q"), options("", "p", "q"))) {
                if (partners[0].equals(partners[1]) && !partners[0].isEmpty()
                        || !partners[0].isEmpty() && at[0] == null
                        || Arrays.asList(partners).contains("p") && at[2] == null
                        || Arrays.asList(partners).contains("q") && at[3] == null) {
                    continue;
                }
                versions.add(version(ids, at, COVER, p -> {
                    for (int i = 0; i < 2; i++) {
                        if (!partners[i].isEmpty()) {
                            link(p, ids[i], PARTNER, partners[i], PARTNER_OF);
                        }
                    }
                }));
            }
        }
        everyMerge(versions, 12);
    }

    /** Lists: of values that may repeat, and of links in any order to books that may go. */
    @Test
    void listsInAnyOrder() {
        List<InMemoryProject> versions = new ArrayList<>();
        for (List<String> tags : List.of(List.<String>of(), List.of("t"), List.of("t", "t"), List.of("t", "u"),
                List.of("u", "t"), List.of("t", "u", "t"), List.of("t", "t", "u"))) {
            for (List<String> see : List.of(List.<String>of(), List.of("a"), List.of("a", "b"), List.of("b", "a"),
                    List.of("c", "a", "b"), List.of("a", "b", "c"), List.of("b", "c"))) {
                for (boolean all : new boolean[] {true, false}) {
                    Set<String> there = new LinkedHashSet<>(all ? List.of("o", "a", "b", "c") : List.of("o"));
                    there.addAll(see);
                    InMemoryProject p = new InMemoryProject();
                    there.forEach(x -> p.addElement(ModelElement.create(id(x), "Any")));
                    if (!tags.isEmpty()) {
                        p.element(id("o")).attributeValues(TAGS).addAll(tags);
                    }
                    see.forEach(x -> p.element(id("o")).references(SEE).add(id(x)));
                    versions.add(p);
                }
            }
        }
        everyMerge(versions, 12);
    }

    /** A map and a feature map, whose entries hold values or lead to elements that may go. */
    @Test
    void mapsAndGroups() {
        List<InMemoryProject> versions = new ArrayList<>();
        MapValue[] cells = {null, MapValue.datatype("1"), MapValue.ref(id("a")), MapValue.ref(id("b"))};
        FeatureMapEntry text = new FeatureMapEntry("text", MapValue.datatype("x"));
        FeatureMapEntry toA = new FeatureMapEntry("to", MapValue.ref(id("a")));
        for (List<FeatureMapEntry> entries : List.of(List.<FeatureMapEntry>of(), List.of(text), List.of(text, text),
                List.of(text, toA), List.of(toA, text))) {
            for (MapValue one : cells) {
                for (MapValue two : cells) {
                    for (boolean a : new boolean[] {true, false}) {
                        InMemoryProject p = new InMemoryProject();
                        List.of("o", "a", "b").forEach(x -> p.addElement(ModelElement.create(id(x), "Any")));
                        if (!entries.isEmpty()) {
                            p.element(id("o")).featureMap("group").addAll(entries);
                        }
                        if (one != null) {
                            p.element(id("o")).mapValues("map").put("k", one);
                        }
                        if (two != null) {
                            p.element(id("o")).mapValues("map").put(id("a"), two);
                        }
                        if (!a) {
                            if (two != null || cells[2].equals(one) || entries.contains(toA)) {
                                continue;
                            }
                            p.removeElement(id("a"));
                        }
                        versions.add(p);
                    }
                }
            }
        }
        everyMerge(versions, 6);
    }

    // --- every merge ------------------------------------------------------------

    private static void everyMerge(List<InMemoryProject> versions, int step) {
        int every = Boolean.getBoolean("vellum.merges.every") ? 1 : step;
        List<Map<Slot, Object>> facts = new ArrayList<>();
        versions.forEach(version -> facts.add(factsOf(version)));
        Map<String, String> broken = Collections.synchronizedMap(new TreeMap<>());
        Map<String, Integer> count = Collections.synchronizedMap(new TreeMap<>());
        IntStream.range(0, versions.size()).filter(i -> i % every == every / 2).parallel().forEach(b -> {
            for (int m = 0; m < versions.size(); m++) {
                for (int t = 0; t < versions.size(); t++) {
                    boolean bothMadeOne = bothMadeOne(versions.get(b), versions.get(m), versions.get(t));
                    for (Side winner : Side.values()) {
                        String problem;
                        try {
                            problem = bothMadeOne
                                    ? checkBothMadeOne(versions.get(b), versions.get(m), versions.get(t), winner)
                                    : check(versions.get(b), versions.get(m), versions.get(t), winner, facts.get(b),
                                            facts.get(m), facts.get(t));
                        } catch (RuntimeException e) {
                            problem = "threw " + e;
                        }
                        count.merge(bothMadeOne ? "merges where both made one element" : "merges", 1, Integer::sum);
                        if (problem != null) {
                            count.merge(problem, 1, Integer::sum);
                            String example = "\n   base   " + show(versions.get(b)) + "\n   mine   " + show(versions.get(m))
                                    + "\n   theirs " + show(versions.get(t)) + "\n   winner " + winner;
                            broken.merge(problem, example, (x, y) -> x.length() <= y.length() ? x : y);
                        }
                    }
                }
            }
        });
        System.out.println(count);
        assertTrue(count.getOrDefault("merges", 0) > 10_000, count.toString());
        assertEquals(Map.of(), broken);
    }

    private static String check(InMemoryProject base, InMemoryProject mine, InMemoryProject theirs, Side winner,
                                Map<Slot, Object> was, Map<Slot, Object> my, Map<Slot, Object> their) {
        VersionMerge.Result result = VersionMerge.merge(new Inputs(base, mine, theirs), FACTS, KeyFacts.NONE,
                clash -> winner);
        InMemoryProject merged = result.project();
        String unsound = unsound(merged);
        if (unsound != null) {
            return "unsound: " + unsound;
        }
        for (InMemoryProject only : my.equals(was) && same(mine, base) ? List.of(theirs)
                : their.equals(was) && same(theirs, base) ? List.of(mine)
                : same(mine, theirs) ? List.of(mine) : List.<InMemoryProject>of()) {
            if (!sameButForMapOrder(only, merged) || !result.clashes().isEmpty()) {
                return "only one side changed anything, and the result is another";
            }
        }
        Map<Slot, Object> now = factsOf(merged);
        VersionMerge.Result swapped = VersionMerge.merge(new Inputs(base, theirs, mine), FACTS, KeyFacts.NONE,
                clash -> winner.other());
        if (!factsOf(swapped.project()).equals(now) && result.undone().isEmpty()) {
            return "another result with the sides swapped";
        }
        if (result.clashes().isEmpty() && !result.undone().isEmpty()) {
            return "something undone without a question";
        }
        String lost = lost(result, was, my, their, now, merged);
        if (lost != null) {
            return lost;
        }
        String edits = edits(theirs, merged);
        return edits != null ? edits : throughTheMerger(base, mine, theirs, winner, merged);
    }

    /**
     * An id is given once, so both made an element only if theirs has my commit whose answer was lost, and one side has gone
     * on from there. What was made and what was changed since cannot be told apart, so the rules on lost changes do not
     * apply: the result has to be a sound model, and the edits have to lead to it.
     */
    private static String checkBothMadeOne(InMemoryProject base, InMemoryProject mine, InMemoryProject theirs, Side winner) {
        VersionMerge.Result result = VersionMerge.merge(new Inputs(base, mine, theirs), FACTS, KeyFacts.NONE,
                clash -> winner);
        String unsound = unsound(result.project());
        if (unsound != null) {
            return "both made one, unsound: " + unsound;
        }
        if (same(mine, theirs) && (!sameButForMapOrder(mine, result.project()) || !result.clashes().isEmpty())) {
            return "both made one: both have the same, and the result is another";
        }
        for (ModelElementId id : mine.elementIds()) {
            if (theirs.contains(id) && !result.project().contains(id)) {
                return "both made one: both have an element, and the result does not";
            }
        }
        return edits(theirs, result.project());
    }

    /** {@link Merger}, given the same versions as operations on a larger model, comes to the same result. */
    private static String throughTheMerger(InMemoryProject base, InMemoryProject mine, InMemoryProject theirs, Side winner,
                                           InMemoryProject merged) {
        Project workspace = withMore(mine);
        MergeResult result = new Merger().withStructure(FACTS).merge(workspace, single(base, mine), single(base, theirs),
                decision -> winner == Side.MINE ? MergeChoice.ACCEPT_LOCAL : MergeChoice.ACCEPT_INCOMING);
        if (!sameButForMapOrder(workspace, withMore(merged))) {
            return "the merger comes to another result";
        }
        Project landed = withMore(theirs);
        result.mergedPending().forEach(edit -> edit.apply(landed));
        return same(landed, workspace) ? null : "the merger's edits lead elsewhere";
    }

    /** With a shelf and books that no edit touches. */
    private static Project withMore(InMemoryProject project) {
        InMemoryProject more = (InMemoryProject) project.copy();
        for (String each : List.of("far", "far1", "far2")) {
            more.addElement(ModelElement.create(id(each), "Any"));
        }
        more.element(id("far")).references(BOOKS).addAll(List.of(id("far1"), id("far2")));
        link(more, "far1", CITES, "far2", CITED_BY);
        return more;
    }

    /** The edits that lead from one version to another, none of them a command, whose parts would stand or fall together. */
    private static List<AbstractOperation> single(Project from, Project to) {
        Set<ModelElementId> all = new LinkedHashSet<>();
        from.elementIds().forEach(all::add);
        to.elementIds().forEach(all::add);
        List<AbstractOperation> edits = new ArrayList<>();
        for (AbstractOperation edit : VersionDifference.between(from, to, all, FACTS)) {
            edits.addAll(edit instanceof CompositeOperation command ? command.subOperationsStar() : List.of(edit));
        }
        return edits;
    }

    /** A change that only one side made, or both alike, is in the result, unless a question took it or it cannot be. */
    private static String lost(VersionMerge.Result result, Map<Slot, Object> was, Map<Slot, Object> my,
                               Map<Slot, Object> their, Map<Slot, Object> now, Project merged) {
        Set<Slot> asked = new HashSet<>(result.undone());
        result.clashes().forEach((clash, won) -> asked.addAll(won == Side.MINE ? clash.theirs() : clash.mine()));
        Set<ModelElementId> back = new HashSet<>();
        asked.forEach(slot -> {
            if (slot.what() == What.EXISTS) {
                back.add(slot.element());
            }
        });
        Set<Slot> all = new LinkedHashSet<>(was.keySet());
        all.addAll(my.keySet());
        all.addAll(their.keySet());
        for (Slot slot : all) {
            if (slot.what() == What.VALUE) { // each side's additions and removals, of as many as there are
                int counted = 0;
                for (int i = 0; i < 3; i++) {
                    boolean had = (int) was.getOrDefault(slot, 0) > i;
                    boolean inMine = (int) my.getOrDefault(slot, 0) > i;
                    boolean inTheirs = (int) their.getOrDefault(slot, 0) > i;
                    counted += (had ? inMine && inTheirs : inMine || inTheirs) ? 1 : 0;
                }
                boolean wentWithAnother = slot.member() instanceof FeatureMapEntry entry && entry.isReference()
                        && (back.contains(entry.value().reference()) || !merged.contains(entry.value().reference()));
                if (counted != (int) now.getOrDefault(slot, 0) && !wentWithAnother && merged.contains(slot.element())) {
                    return "a value counted wrong";
                }
                continue;
            }
            Object before = was.get(slot);
            Object mine = my.get(slot);
            Object theirs = their.get(slot);
            boolean byMe = !Objects.equals(before, mine);
            boolean byThem = !Objects.equals(before, theirs);
            Object want = byMe ? mine : theirs;
            if (!byMe && !byThem || byMe && byThem && !Objects.equals(mine, theirs)
                    || Objects.equals(now.get(slot), want) || asked.contains(slot)) {
                continue;
            }
            if (back.contains(slot.element()) || slot.what() != What.EXISTS && !merged.contains(slot.element())) {
                continue; // its deletion lost, or it is gone, which its own slot answers for
            }
            if (want == null && slot.member() instanceof ModelElementId target && back.contains(target)
                    || want == null && before instanceof ModelElementId partner && back.contains(partner)
                    || want == null && before instanceof MapValue cell && cell.isReference() && back.contains(cell.reference())
                    || want == null && before instanceof String holder && back.contains(id(holder))) {
                continue; // it went with something that is back
            }
            if (result.droppedLinks().contains(slot) || result.movedToTop().contains(slot.element())) {
                continue;
            }
            if (slot.what() == What.EXISTS && lostWithWhatHeldIt(slot, asked)) {
                continue;
            }
            return "lost " + slot.what();
        }
        for (Slot link : result.droppedLinks()) {
            List<Object> targets = link.what() == What.ONE ? Arrays.asList(my.get(link), their.get(link))
                    : List.of(link.member());
            if (targets.stream().allMatch(to -> to == null || merged.contains((ModelElementId) to))) {
                return "dropped a link to something that is there";
            }
        }
        for (ModelElementId id : result.movedToTop()) {
            Object held = was.get(new Slot(What.PLACE, id, null, null));
            if (held != null && merged.contains(id((String) held)) && result.undone().isEmpty()) {
                return "moved to the top although its old place is there";
            }
        }
        return null;
    }

    /** A new element whose place lost. */
    private static boolean lostWithWhatHeldIt(Slot slot, Set<Slot> asked) {
        return asked.contains(new Slot(What.PLACE, slot.element(), null, null));
    }

    /** The edits turn their version into the result, and none is one the server refuses. */
    private static String edits(InMemoryProject theirs, InMemoryProject merged) {
        Set<ModelElementId> all = new LinkedHashSet<>();
        theirs.elementIds().forEach(all::add);
        merged.elementIds().forEach(all::add);
        List<AbstractOperation> edits = VersionDifference.between(theirs, merged, all, FACTS);
        InMemoryProject landed = (InMemoryProject) theirs.copy();
        for (AbstractOperation edit : edits) {
            for (AbstractOperation each : edit instanceof CompositeOperation c ? c.subOperationsStar() : List.of(edit)) {
                if (each instanceof CreateDeleteOperation cd) {
                    for (ModelElement element : cd.elements()) {
                        if (cd.isDelete() != landed.contains(element.id())) {
                            return "an edit deletes what is absent, or creates what is there";
                        }
                    }
                }
                each.apply(landed);
                if (inTwoPlacesOrItself(landed)) {
                    return "an edit puts an element in two places, or inside itself";
                }
            }
        }
        if (!same(landed, merged)) {
            return "the edits lead elsewhere";
        }
        for (int i = edits.size() - 1; i >= 0; i--) {
            edits.get(i).reverse().apply(landed);
        }
        return sameButForMapOrder(landed, theirs) ? null : "the edits do not undo";
    }

    // --- versions ---------------------------------------------------------------

    private static boolean bothMadeOne(Project base, Project mine, Project theirs) {
        for (ModelElementId id : mine.elementIds()) {
            if (!base.contains(id) && theirs.contains(id)) {
                return true; // one id is one creation
            }
        }
        return false;
    }

    static boolean same(Project one, Project other) {
        return show(one).equals(show(other));
    }

    private static String unsound(InMemoryProject project) {
        Map<List<Object>, ModelElementId> partners = new HashMap<>();
        if (inTwoPlacesOrItself(project)) {
            return "in two places, or inside itself";
        }
        for (ModelElementId id : project.elementIds()) {
            for (Map<Object, MapValue> map : project.element(id).allMaps().values()) {
                if (map.entrySet().stream().anyMatch(e -> e.getKey() instanceof ModelElementId key && !project.contains(key)
                        || e.getValue().isReference() && !project.contains(e.getValue().reference()))) {
                    return "a dangling map entry";
                }
            }
            for (List<FeatureMapEntry> entries : project.element(id).allFeatureMaps().values()) {
                if (entries.stream().anyMatch(e -> e.isReference() && !project.contains(e.value().reference()))) {
                    return "a dangling group entry";
                }
            }
            for (Map.Entry<String, List<ModelElementId>> each : project.element(id).allReferences().entrySet()) {
                String f = each.getKey();
                for (ModelElementId target : each.getValue()) {
                    if (!project.contains(target)) {
                        return "dangling " + f;
                    }
                    String opposite = FACTS.opposite("Any", f);
                    if (opposite != null && !project.element(target).allReferences().getOrDefault(opposite, List.of())
                            .contains(id)) {
                        return "one end of " + f;
                    }
                    if (f.equals(PARTNER) && partners.put(List.of(f, target), id) != null) {
                        return "a shared partner";
                    }
                }
                if ((f.equals(COVER) || f.equals(PARTNER) || f.equals(PARTNER_OF)) && each.getValue().size() > 1
                        || new HashSet<>(each.getValue()).size() < each.getValue().size()) {
                    return "too many in " + f;
                }
            }
        }
        return null;
    }

    private static boolean inTwoPlacesOrItself(Project project) {
        Map<ModelElementId, ModelElementId> holders = new HashMap<>();
        for (ModelElementId id : project.elementIds()) {
            for (String f : List.of(BOOKS, COVER)) {
                for (ModelElementId child : project.element(id).allReferences().getOrDefault(f, List.of())) {
                    if (holders.put(child, id) != null) {
                        return true;
                    }
                }
            }
        }
        for (ModelElementId start : holders.keySet()) {
            ModelElementId at = start;
            for (int i = 0; at != null; i++) {
                if (i > holders.size()) {
                    return true;
                }
                at = holders.get(at);
            }
        }
        return false;
    }

    /** What a version says, but for order. */
    private static Map<Slot, Object> factsOf(Project project) {
        Map<Slot, Object> facts = new HashMap<>();
        for (ModelElementId id : project.elementIds()) {
            ModelElement element = project.element(id);
            facts.put(new Slot(What.EXISTS, id, null, null), true);
            element.attributes().forEach((f, v) -> facts.put(new Slot(What.ATTRIBUTE, id, f, null), v));
            element.allMultiAttributes().forEach((f, values) ->
                    values.forEach(v -> facts.merge(new Slot(What.VALUE, id, f, v), 1, (x, y) -> (int) x + (int) y)));
            element.allMaps().forEach((f, map) -> map.forEach((key, cell) ->
                    facts.put(new Slot(What.ENTRY, id, f, key), cell)));
            element.allFeatureMaps().forEach((f, values) ->
                    values.forEach(v -> facts.merge(new Slot(What.VALUE, id, f, v), 1, (x, y) -> (int) x + (int) y)));
            element.allReferences().forEach((f, targets) -> targets.forEach(target -> {
                switch (FACTS.role("Any", f)) {
                    case CONTAINS_ONE, CONTAINS_MANY -> facts.put(new Slot(What.PLACE, target, null, null), id.value());
                    case ONE_EXCLUSIVE -> facts.put(new Slot(What.ONE, id, f, null), target);
                    case MANY -> facts.put(new Slot(What.MEMBER, id, f, target), true);
                    default -> { }
                }
            }));
        }
        return facts;
    }

    static ModelElementId id(String id) {
        return ModelElementId.fromString(id);
    }

    /** An edit puts a map's entry at the end and cannot say otherwise, so a merge does not keep where I had one. */
    private static boolean sameButForMapOrder(Project one, Project other) {
        return show(one, true).equals(show(other, true));
    }

    static String show(Project project) {
        return show(project, false);
    }

    private static String show(Project project, boolean sorted) {
        Map<String, String> elements = new TreeMap<>();
        for (ModelElementId id : project.elementIds()) {
            ModelElement e = project.elementForReading(id);
            Map<String, Object> holds = new TreeMap<>(e.attributes());
            holds.putAll(e.allMultiAttributes());
            holds.putAll(e.allReferences());
            holds.putAll(e.allFeatureMaps());
            e.allMaps().forEach((f, map) -> holds.put(f, map.isEmpty() ? List.of()
                    : sorted ? map.entrySet().stream().map(String::valueOf).sorted().toList().toString() : map.toString()));
            holds.values().removeIf(v -> v instanceof List<?> list && list.isEmpty());
            elements.put(id.value(), holds.toString());
        }
        return elements.toString();
    }

    private static boolean fits(String[] ids, String[] at) {
        List<String> all = Arrays.asList(ids);
        for (String container : at) {
            if (container != null && !container.isEmpty() && at[all.indexOf(container)] == null) {
                return false;
            }
        }
        return !("b".equals(at[2]) && "a".equals(at[3]));
    }

    private interface Filling {
        void of(InMemoryProject project);
    }

    private static InMemoryProject version(String[] ids, String[] at, String feature, Filling filling) {
        InMemoryProject project = new InMemoryProject();
        for (int i = 0; i < ids.length; i++) {
            if (at[i] != null) {
                project.addElement(ModelElement.create(id(ids[i]), "Any"));
            }
        }
        for (int i = 0; i < ids.length; i++) {
            if (at[i] != null && !at[i].isEmpty()) {
                project.element(id(at[i])).references(feature).add(id(ids[i]));
            }
        }
        filling.of(project);
        return project;
    }

    private static void set(Project project, String id, String feature, Object value) {
        if (value != null) {
            project.element(id(id)).setAttribute(feature, value);
        }
    }

    private static void link(Project project, String from, String feature, String to, String opposite) {
        project.element(id(from)).references(feature).add(id(to));
        project.element(id(to)).references(opposite).add(id(from));
    }

    private static String[] options(String... options) {
        return options;
    }

    private static List<String[]> product(String[]... options) {
        List<String[]> rows = new ArrayList<>(List.<String[]>of(new String[0]));
        for (String[] column : options) {
            List<String[]> next = new ArrayList<>();
            for (String[] row : rows) {
                for (String value : column) {
                    String[] longer = Arrays.copyOf(row, row.length + 1);
                    longer[row.length] = value;
                    next.add(longer);
                }
            }
            rows = next;
        }
        return rows;
    }
}
