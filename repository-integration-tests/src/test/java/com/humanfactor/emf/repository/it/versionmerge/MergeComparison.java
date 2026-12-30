package com.humanfactor.emf.repository.it.versionmerge;

import com.humanfactor.emf.repository.model.FeatureMapEntry;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.MapValue;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.model.StateDifference;
import com.humanfactor.emf.repository.operation.AbstractOperation;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * Runs {@link VersionMerge} beside the merge a client really made, and counts how they differ. Both are also held to
 * rules that neither merge is asked for: a merged project is sound, and an edit that nobody contested is in it.
 */
public final class MergeComparison {

    /** One merge as a client made it, from copies taken before and after. */
    public record Merge(String at, Project base, Project mine, Project theirs, List<AbstractOperation> myEdits,
                        List<AbstractOperation> theirEdits, boolean mineWins, Project merged, int asked) { }

    private final VersionMerge.Facts facts;
    private final Map<String, Integer> counts = new TreeMap<>();
    private final Map<String, String> smallest = new TreeMap<>();
    private final Map<String, Integer> sizes = new TreeMap<>();
    private final List<String> broken = new ArrayList<>();
    private List<String> ofWholeEdits = List.of();

    public MergeComparison(VersionMerge.Facts facts) {
        this.facts = facts;
    }

    public void add(Merge merge) {
        count("merges");
        counts.merge("today: questions", merge.asked(), Integer::sum);
        VersionMerge.Result whole = compare(merge, VersionMerge.Rules.WHOLE_EDITS);
        compare(merge, VersionMerge.Rules.BY_PROPERTY);
        List<String> before = unsound(merge.mine()); // a paste may refer to what is gone, until its commit
        for (String unsound : unsound(merge.merged())) {
            if (!before.contains(unsound)) {
                note(merge, "today's merge: " + unsound.split(":")[0], unsound);
            }
        }
        for (ModelElementId id : homeless(merge)) {
            note(merge, "today's merge left an element without a container", id.toString());
        }
        for (String lost : lost(merge, whole, merge.merged())) {
            note(merge, "today's merge lost an uncontested " + lost.split(" ")[0], lost);
        }
    }

    private VersionMerge.Result compare(Merge merge, VersionMerge.Rules rules) {
        VersionMerge.Result result = VersionMerge.merge(merge.base(), merge.mine(), merge.theirs(), merge.myEdits(),
                merge.theirEdits(), facts, rules, merge.mineWins());
        for (String unsound : unsound(result.project())) {
            broken.add(merge.at() + " " + rules + " " + unsound);
        }
        for (String lost : lost(merge, result, result.project())) {
            broken.add(merge.at() + " " + rules + " lost " + lost);
        }
        for (boolean mine : new boolean[] {true, false}) {
            Project only = mine ? merge.mine() : merge.theirs();
            Project same = VersionMerge.merge(merge.base(), mine ? only : merge.base(), mine ? merge.base() : only,
                    List.of(), List.of(), facts, rules, merge.mineWins()).project();
            List<String> moved = differences(cleaned(only, rules), same);
            if (!moved.isEmpty()) {
                broken.add(merge.at() + " " + rules + (mine ? " mine" : " theirs") + " alone became " + moved);
            }
        }
        Project landed = copyOf(merge.theirs());
        StateDifference.apply(merge.theirs(), result.project(), landed);
        List<String> unlanded = differences(result.project(), landed);
        if (!unlanded.isEmpty()) {
            broken.add(merge.at() + " " + rules + " did not land on theirs: " + unlanded);
        }
        List<String> differences = differences(cleaned(merge.merged(), rules), result.project());
        String kind = differences.isEmpty() ? "same" : differences.stream().allMatch(d -> d.startsWith("order"))
                ? "another order" : "another result";
        if (kind.equals("another result")) {
            kind += ", " + reason(merge, rules, result, differences);
        }
        if (rules == VersionMerge.Rules.WHOLE_EDITS) {
            ofWholeEdits = differences;
        }
        note(merge, rules + ": " + kind, String.join("; ", differences));
        counts.merge(rules + ": questions", result.conflicts(), Integer::sum);
        return result;
    }

    /** Without references to what is gone. Today's merge may keep one that a paste brought, until the commit drops it. */
    private Project cleaned(Project project, VersionMerge.Rules rules) {
        return VersionMerge.merge(project, project, project, List.of(), List.of(), facts, rules, true).project();
    }

    /** Why the two results differ, as far as a rule of one of them says so. */
    private String reason(Merge merge, VersionMerge.Rules rules, VersionMerge.Result result, List<String> differences) {
        if (rules == VersionMerge.Rules.BY_PROPERTY && differences.equals(ofWholeEdits)) {
            return "as with whole edits";
        }
        for (ModelElementId id : result.project().elementIds()) {
            if (merge.mineWins() && merge.base().contains(id) && !merge.theirs().contains(id)) {
                return "my edit wins over their deletion";
            }
        }
        if (rules == VersionMerge.Rules.BY_PROPERTY && !lost(merge, result, merge.merged()).isEmpty()) {
            return "a new reference does not stop a deletion";
        }
        if (!lost(merge, result, merge.merged()).isEmpty()) {
            return "today's merge lost an uncontested edit";
        }
        if (!homeless(merge).isEmpty()) {
            return "today's merge left an element without a container";
        }
        if (differences.stream().allMatch(d -> d.startsWith("order") || d.startsWith("values"))) {
            return "equal values in one list, which the version merge takes for one value";
        }
        for (ModelElementId id : merge.merged().elementIds()) {
            boolean deletedByMe = merge.base().contains(id) && !merge.mine().contains(id);
            boolean madeByMe = !merge.base().contains(id) && !result.project().contains(id);
            VersionMerge.Place mine = merge.mine().contains(id) ? place(merge.mine(), id) : null;
            boolean movedByMe = mine != null && !merge.merged().contains(mine.container())
                    && place(merge.merged(), id) != null;
            if ((deletedByMe || madeByMe || movedByMe) && differences.stream().anyMatch(d -> d.contains(id.toString()))) {
                return "the version merge forgot an earlier edit of mine, before one that lost";
            }
        }
        return "other";
    }

    /** What had a container in every version that holds it, and has none after today's merge. */
    private List<ModelElementId> homeless(Merge merge) {
        List<ModelElementId> homeless = new ArrayList<>();
        for (ModelElementId id : merge.merged().elementIds()) {
            if (place(merge.merged(), id) == null && merge.base().contains(id) && place(merge.base(), id) != null
                    && (!merge.mine().contains(id) || place(merge.mine(), id) != null)
                    && (!merge.theirs().contains(id) || place(merge.theirs(), id) != null)) {
                homeless.add(id);
            }
        }
        return homeless;
    }

    // --- rules that hold for any merge ------------------------------------------

    private List<String> unsound(Project project) {
        List<String> found = new ArrayList<>();
        Set<ModelElementId> contained = new HashSet<>();
        for (ModelElementId id : project.elementIds()) {
            ModelElement element = project.elementForReading(id);
            element.allReferences().forEach((f, targets) -> {
                VersionMerge.Kind kind = facts.kind(element.type(), f);
                for (ModelElementId target : targets) {
                    if (!project.contains(target)) {
                        found.add("dangling reference: " + id + "." + f + " -> " + target);
                    } else if (kind == VersionMerge.Kind.CONTAINS && !contained.add(target)) {
                        found.add("contained twice: " + target);
                    } else if (kind == VersionMerge.Kind.OPPOSITE && !project.elementForReading(target).allReferences()
                            .getOrDefault(facts.primary(element.type(), f), List.of()).contains(id)) {
                        found.add("half a pair: " + id + "." + f + " -> " + target);
                    }
                }
                if (kind != VersionMerge.Kind.SINGLE && new HashSet<>(targets).size() < targets.size()) {
                    found.add("listed twice: " + id + "." + f);
                }
            });
            for (Map<Object, MapValue> map : element.allMaps().values()) {
                map.forEach((key, value) -> {
                    if (key instanceof ModelElementId k && !project.contains(k)
                            || value.isReference() && !project.contains(value.reference())) {
                        found.add("dangling map entry: " + id);
                    }
                });
            }
            for (List<FeatureMapEntry> entries : element.allFeatureMaps().values()) {
                if (entries.stream().anyMatch(e -> e.isReference() && !project.contains(e.value().reference()))) {
                    found.add("dangling feature-map entry: " + id);
                }
            }
        }
        return found;
    }

    /** The changes of either side that were in no conflict and are not in {@code merged}. */
    private List<String> lost(Merge merge, VersionMerge.Result result, Project merged) {
        List<String> lost = new ArrayList<>();
        for (VersionMerge.Change change : result.uncontested()) {
            VersionMerge.Slot slot = change.slot();
            Project side = change.mine() ? merge.mine() : merge.theirs();
            if (slot.what() == VersionMerge.What.ORDER) {
                continue;
            }
            boolean there = merged.contains(slot.element());
            boolean kept = switch (slot.what()) {
                case EXISTS -> !there;
                case PLACE -> there && (place(side, slot.element()) == null || !merged.contains(place(side,
                        slot.element()).container()) || Objects.equals(place(side, slot.element()), place(merged, slot.element())));
                case ATTRIBUTE -> !there || Objects.equals(side.elementForReading(slot.element()).getAttribute(slot.feature()),
                        merged.elementForReading(slot.element()).getAttribute(slot.feature()));
                case MEMBER -> !there || !merged.contains((ModelElementId) slot.member())
                        || references(side, slot).contains(slot.member()) == references(merged, slot).contains(slot.member());
                case SINGLE -> !there || references(side, slot).stream().anyMatch(t -> !merged.contains(t))
                        || references(side, slot).equals(references(merged, slot));
                case VALUE -> !there || side.elementForReading(slot.element()).allMultiAttributes()
                        .getOrDefault(slot.feature(), List.of()).contains(slot.member()) == merged.elementForReading(
                        slot.element()).allMultiAttributes().getOrDefault(slot.feature(), List.of()).contains(slot.member());
                default -> true;
            };
            if (!kept) {
                lost.add(slot.what() + " " + (change.mine() ? "of mine " : "of theirs ") + slot);
            }
        }
        return lost;
    }

    private static List<ModelElementId> references(Project project, VersionMerge.Slot slot) {
        return project.elementForReading(slot.element()).allReferences().getOrDefault(slot.feature(), List.of());
    }

    private VersionMerge.Place place(Project project, ModelElementId child) {
        for (ModelElementId id : project.elementIds()) {
            ModelElement element = project.elementForReading(id);
            for (Map.Entry<String, List<ModelElementId>> each : element.allReferences().entrySet()) {
                if (each.getValue().contains(child)
                        && facts.kind(element.type(), each.getKey()) == VersionMerge.Kind.CONTAINS) {
                    return new VersionMerge.Place(id, each.getKey());
                }
            }
        }
        return null;
    }

    // --- differences ------------------------------------------------------------

    private static List<String> differences(Project today, Project other) {
        List<String> differences = new ArrayList<>();
        Set<ModelElementId> all = new LinkedHashSet<>();
        today.elementIds().forEach(all::add);
        other.elementIds().forEach(all::add);
        for (ModelElementId id : all) {
            if (!today.contains(id) || !other.contains(id)) {
                differences.add("exists only " + (today.contains(id) ? "today" : "in the version merge") + " " + id);
                continue;
            }
            ModelElement one = today.elementForReading(id);
            ModelElement two = other.elementForReading(id);
            lists("list ", id, one.allReferences(), two.allReferences(), differences);
            lists("values ", id, one.allMultiAttributes(), two.allMultiAttributes(), differences);
            lists("values ", id, one.allFeatureMaps(), two.allFeatureMaps(), differences);
            if (!one.attributes().equals(two.attributes())) {
                differences.add("attributes " + id + " " + one.attributes() + " / " + two.attributes());
            }
            if (!withoutEmpty(one.allMaps()).equals(withoutEmpty(two.allMaps()))) {
                differences.add("map " + id + " " + one.allMaps() + " / " + two.allMaps());
            }
        }
        return differences;
    }

    private static Map<String, Map<Object, MapValue>> withoutEmpty(Map<String, Map<Object, MapValue>> maps) {
        Map<String, Map<Object, MapValue>> filled = new TreeMap<>(maps);
        filled.values().removeIf(Map::isEmpty);
        return filled;
    }

    private static <T> void lists(String what, ModelElementId id, Map<String, List<T>> one,
                                  Map<String, List<T>> two, List<String> differences) {
        Set<String> features = new LinkedHashSet<>(one.keySet());
        features.addAll(two.keySet());
        for (String f : features) {
            List<T> a = one.getOrDefault(f, List.of());
            List<T> b = two.getOrDefault(f, List.of());
            if (!a.equals(b)) {
                boolean same = a.size() == b.size() && new HashSet<>(a).equals(new HashSet<>(b));
                differences.add((same ? "order " : what) + id + "." + f + " " + a + " / " + b);
            }
        }
    }

    // --- the count --------------------------------------------------------------

    private void count(String what) {
        counts.merge(what, 1, Integer::sum);
    }

    /** Counts, and keeps the smallest example of each kind. */
    private void note(Merge merge, String what, String detail) {
        count(what);
        int size = merge.myEdits().toString().length() + merge.theirEdits().toString().length();
        if (!detail.isEmpty() && size < sizes.getOrDefault(what, Integer.MAX_VALUE)) {
            sizes.put(what, size);
            smallest.put(what, merge.at() + " " + (merge.mineWins() ? "mine" : "theirs") + " wins\n      mine   "
                    + merge.myEdits() + "\n      theirs " + merge.theirEdits() + "\n      " + detail);
        }
    }

    /** Where the version merge broke a rule that holds for any merge. */
    public List<String> broken() {
        return broken;
    }

    public int count(String what, int otherwise) {
        return counts.getOrDefault(what, otherwise);
    }

    /** The counts, and the smallest example of each kind. */
    public String report() {
        StringBuilder text = new StringBuilder();
        counts.forEach((what, n) -> text.append("  ").append(n).append("  ").append(what).append('\n'));
        smallest.forEach((what, example) -> text.append("  -- ").append(what).append(": ").append(example).append('\n'));
        return text.toString();
    }

    /** A project's elements as they are now, apart from any live model. */
    public static InMemoryProject copyOf(Project project) {
        InMemoryProject copy = new InMemoryProject();
        for (ModelElementId id : project.elementIds()) {
            copy.addElement(project.elementForReading(id).deepCopy());
        }
        return copy;
    }
}
