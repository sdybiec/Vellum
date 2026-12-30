package com.humanfactor.emf.repository.merge;

import com.humanfactor.emf.repository.conflict.FeatureConflictPolicy;
import com.humanfactor.emf.repository.merge.VersionMerge.Clash;
import com.humanfactor.emf.repository.merge.VersionMerge.Inputs;
import com.humanfactor.emf.repository.merge.VersionMerge.Side;
import com.humanfactor.emf.repository.merge.VersionMerge.Slot;
import com.humanfactor.emf.repository.merge.VersionMerge.What;
import com.humanfactor.emf.repository.model.ContainmentFacts;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.KeyFacts;
import com.humanfactor.emf.repository.model.MapValue;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.OverlayDiff;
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
import com.humanfactor.emf.repository.operation.FeatureOperation;
import com.humanfactor.emf.repository.operation.MAttributeMoveOperation;
import com.humanfactor.emf.repository.operation.MReferenceMoveOperation;
import com.humanfactor.emf.repository.operation.MapOperation;
import com.humanfactor.emf.repository.operation.MultiAttributeOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import com.humanfactor.emf.repository.operation.ReparentOperation;
import com.humanfactor.emf.repository.operation.SingleReferenceOperation;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Puts a {@link VersionMerge} between what {@link Merger} is given, a workspace and two lists of operations, and what it
 * returns. It works out the three versions, asks about each clash in terms of the operations behind it, and says how the
 * merged version is reached from theirs.
 *
 * <p>Only the elements that either side touched are read, with what holds them and what refers to a deleted one. All others
 * are the same in the three versions.
 */
final class MergeOfVersions {

    /** Answers a decision; throws {@link MergeAbortedException} to stop. */
    interface Answers {
        MergeResolution resolve(Decision decision);
    }

    private final OverlayProject workspace;
    private final Project mine;
    private final OverlayProject base;
    private final OverlayProject theirs;
    private final StructureFacts facts;
    private final KeyFacts keys;
    private final Map<ModelElementId, ModelElement> deletedByMe = new HashMap<>();
    private final Map<ModelElementId, ModelElement> deletedByThem = new HashMap<>();
    private final Set<ModelElementId> touched = new LinkedHashSet<>();
    /** Whether an element that is there in two versions is not in the same place in both. */
    private boolean moved;

    /** @param workspace an untouched overlay of my working copy, which the merged version is written to */
    MergeOfVersions(OverlayProject workspace, StructureFacts facts, List<AbstractOperation> local,
                    List<AbstractOperation> incomingApply) {
        this.workspace = workspace;
        this.mine = workspace.base();
        this.facts = facts;
        this.keys = workspace.keyFacts();
        this.base = new OverlayProject(mine);
        for (int i = local.size() - 1; i >= 0; i--) {
            local.get(i).reverse().apply(base);
            for (ModelElementId id : deletedBy(local.get(i), new LinkedHashSet<>())) {
                if (!mine.contains(id) && !deletedByMe.containsKey(id) && base.contains(id)) {
                    deletedByMe.put(id, base.elementForReading(id).deepCopy());
                }
            }
        }
        this.theirs = new OverlayProject(base);
        for (AbstractOperation op : incomingApply) {
            for (ModelElementId id : deletedBy(op, new LinkedHashSet<>())) {
                if (theirs.contains(id)) {
                    deletedByThem.put(id, theirs.elementForReading(id).deepCopy());
                }
            }
            op.apply(theirs);
        }
        for (OverlayProject version : List.of(base, theirs)) {
            touched.addAll(version.writtenIds());
            touched.addAll(version.everRemovedIds());
        }
        addWhatTheyHoldDifferently();
        addWhatRefersToTheDeleted();
        addContainers();
    }

    private static Set<ModelElementId> deletedBy(AbstractOperation op, Set<ModelElementId> into) {
        if (op instanceof CompositeOperation composite) {
            composite.subOperations().forEach(sub -> deletedBy(sub, into));
        } else if (op instanceof CreateDeleteOperation cd && cd.isDelete()) {
            cd.elements().forEach(element -> into.add(element.id()));
        }
        return into;
    }

    /**
     * Whether {@code local} leads from the base to my version. If not, an edit was recorded that the model does not have, or
     * the model was edited without a record. My version then is not what I would commit, and comparing it would lose the edit
     * without a word; the merge of operations goes by the record. The order of a map's entries may differ, as no edit says it.
     */
    boolean isWhereMyEditsLead(List<AbstractOperation> local) {
        OverlayProject replayed = new OverlayProject(base);
        try {
            local.forEach(op -> op.apply(replayed));
        } catch (RuntimeException cannot) {
            return false;
        }
        Set<ModelElementId> written = new LinkedHashSet<>(base.writtenIds());
        written.addAll(base.everRemovedIds());
        written.addAll(replayed.writtenIds());
        written.addAll(replayed.everRemovedIds());
        for (ModelElementId id : written) {
            boolean there = mine.contains(id);
            if (there != replayed.contains(id) || there
                    && !mine.elementForReading(id).deepCopy().equals(replayed.elementForReading(id).deepCopy())) {
                return false;
            }
        }
        return true;
    }

    private List<Project> versions() {
        return List.of(base, mine, theirs);
    }

    /**
     * What the touched elements hold or name in one version and not in another. An operation on a list writes only its
     * owner, but the element it moves has another place; and two equal keys may be on an element nobody touched.
     */
    private void addWhatTheyHoldDifferently() {
        Set<ModelElementId> next = new LinkedHashSet<>(touched);
        while (!next.isEmpty()) {
            Set<ModelElementId> found = new LinkedHashSet<>();
            for (ModelElementId id : next) {
                Map<String, List<Set<ModelElementId>>> held = new HashMap<>();
                List<Project> versions = versions();
                for (int i = 0; i < versions.size(); i++) {
                    ModelElement element = versions.get(i).contains(id) ? versions.get(i).elementForReading(id) : null;
                    if (element == null) {
                        continue;
                    }
                    for (Map.Entry<String, List<ModelElementId>> each : element.allReferences().entrySet()) {
                        String f = each.getKey();
                        held.computeIfAbsent(f, x -> List.of(new HashSet<>(), new HashSet<>(), new HashSet<>())).get(i)
                                .addAll(each.getValue());
                        if (!keys.eKeysOf(element.type(), f).isEmpty()) {
                            found.addAll(each.getValue());
                        }
                    }
                }
                for (Map.Entry<String, List<Set<ModelElementId>>> feature : held.entrySet()) {
                    List<Set<ModelElementId>> each = feature.getValue();
                    Set<ModelElementId> inSome = new LinkedHashSet<>();
                    each.forEach(inSome::addAll);
                    inSome.removeIf(target -> each.stream().allMatch(targets -> targets.contains(target)));
                    found.addAll(inSome);
                    if (!moved && contains(id, feature.getKey())) {
                        for (int i = 0; i < versions.size(); i++) {
                            Set<ModelElementId> here = each.get(i);
                            Project version = versions.get(i);
                            moved |= inSome.stream().anyMatch(child -> !here.contains(child) && version.contains(child));
                        }
                    }
                }
            }
            found.removeIf(id -> !touched.add(id));
            next = found;
        }
    }

    private boolean contains(ModelElementId id, String feature) {
        for (Project version : versions()) {
            if (version.contains(id)) {
                return isContainment(facts.role(version.elementForReading(id).type(), feature));
            }
        }
        return false;
    }

    private void addWhatRefersToTheDeleted() {
        Set<ModelElementId> deleted = new LinkedHashSet<>();
        for (ModelElementId id : touched) {
            if (versions().stream().anyMatch(version -> !version.contains(id))) {
                deleted.add(id);
            }
        }
        if (!deleted.isEmpty()) {
            versions().forEach(version -> touched.addAll(version.referrersOf(deleted)));
        }
    }

    /**
     * What contains the touched elements, where the merge can depend on it. Whoever deletes an element names everything
     * inside it, so only a move can end up below something deleted or inside itself; then it is all of them, up to the
     * top. And two elements given the same key collide in the list that holds them, so there it is that one. Otherwise
     * a container nobody touched is the same in all three versions, and reading it can mean reading most of the model.
     *
     * <p>What held an element in one version and not in another is touched already, so asking my version is enough.
     */
    private void addContainers() {
        ContainmentFacts contains = (type, feature) -> isContainment(facts.role(type, feature));
        if (!moved) {
            touched.addAll(mine.containersOf(rekeyed(), contains));
            return;
        }
        Set<ModelElementId> next = new LinkedHashSet<>(touched);
        while (!next.isEmpty()) {
            next = new LinkedHashSet<>(mine.containersOf(next, contains));
            next.removeIf(id -> !touched.add(id));
        }
    }

    /** The touched elements that have another value of an attribute that some list is keyed by. */
    private Set<ModelElementId> rekeyed() {
        Set<ModelElementId> out = new LinkedHashSet<>();
        Set<String> attributes = keys.keyAttributes();
        for (ModelElementId id : attributes.isEmpty() ? Set.<ModelElementId>of() : touched) {
            for (String attribute : attributes) {
                Set<Object> values = new HashSet<>();
                for (Project version : versions()) {
                    if (version.contains(id)) {
                        values.add(version.elementForReading(id).getAttribute(attribute));
                    }
                }
                if (values.size() > 1) {
                    out.add(id);
                }
            }
        }
        return out;
    }

    private static boolean isContainment(Role role) {
        return role == Role.CONTAINS_ONE || role == Role.CONTAINS_MANY;
    }

    /** Whether there is a rule for all that was touched; if not, the merge of operations has to do it. */
    boolean isSupported(FeatureConflictPolicy policy) {
        for (ModelElementId id : touched) {
            for (Project version : versions()) {
                ModelElement element = version.contains(id) ? version.elementForReading(id).deepCopy() : null;
                if (element == null) {
                    continue;
                }
                for (Map.Entry<String, List<ModelElementId>> each : element.allReferences().entrySet()) {
                    if (!each.getValue().isEmpty() && facts.role(element.type(), each.getKey()) == Role.UNSUPPORTED
                            || policy.uniqueKey(each.getKey()).isPresent()) {
                        return false;
                    }
                }
                Set<String> maps = new HashSet<>(element.allMaps().keySet());
                maps.addAll(element.allFeatureMaps().keySet());
                for (String f : maps) {
                    if (facts.containsInMap(element.type(), f)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private InMemoryProject touchedOf(Project version) {
        InMemoryProject part = new InMemoryProject();
        for (ModelElementId id : touched) {
            if (version.contains(id)) {
                part.addElement(withoutDangling(version.elementForReading(id).deepCopy(), version));
            }
        }
        return part;
    }

    /** A paste may bring a link to what is gone, which the next commit would drop. */
    private static ModelElement withoutDangling(ModelElement element, Project version) {
        for (Map.Entry<String, List<ModelElementId>> each : element.allReferences().entrySet()) {
            if (each.getValue().stream().anyMatch(target -> !version.contains(target))) {
                element.references(each.getKey()).removeIf(target -> !version.contains(target));
            }
        }
        element.allFeatureMaps().forEach((f, entries) -> {
            if (entries.stream().anyMatch(e -> e.isReference() && !version.contains(e.value().reference()))) {
                element.featureMap(f).removeIf(e -> e.isReference() && !version.contains(e.value().reference()));
            }
        });
        element.allMaps().forEach((f, map) -> {
            for (Map.Entry<Object, MapValue> e : new ArrayList<>(map.entrySet())) {
                if (e.getKey() instanceof ModelElementId key && !version.contains(key)
                        || e.getValue() != null && e.getValue().isReference() && !version.contains(e.getValue().reference())) {
                    element.mapValues(f).remove(e.getKey());
                }
            }
        });
        return element;
    }

    // --- the merge --------------------------------------------------------------

    MergeResult merge(List<AbstractOperation> local, List<AbstractOperation> incoming,
                      List<AbstractOperation> incomingApply, Instant localTime,
                      Instant incomingTime, Answers answers) {
        List<Decision> decisions = new ArrayList<>();
        List<AbstractOperation> synthesized = new ArrayList<>();
        boolean[] aborted = {false};
        Behind behindMine = new Behind(local);
        Behind behindTheirs = new Behind(incoming);
        VersionMerge.Result result = VersionMerge.merge(new Inputs(touchedOf(base), touchedOf(mine), touchedOf(theirs),
                deletedByMe, deletedByThem, commands(local), commands(incomingApply)), facts, keys, clash -> {
            List<AbstractOperation> my = behindMine.of(clash.mine());
            List<AbstractOperation> their = behindTheirs.of(clash.theirs());
            if (my.isEmpty() || their.isEmpty()) {
                return their.isEmpty() ? Side.MINE : Side.THEIRS; // nothing to show, so nothing to ask
            }
            Decision decision = new Decision(my, their, localTime, incomingTime);
            decisions.add(decision);
            if (aborted[0]) {
                return Side.MINE; // only to find the other decisions, for whoever is shown them
            }
            try {
                MergeResolution resolution = answers.resolve(decision);
                synthesized.addAll(resolution.synthesizedOperations());
                return resolution.choice() == MergeChoice.ACCEPT_INCOMING ? Side.THEIRS : Side.MINE;
            } catch (MergeAbortedException stop) {
                aborted[0] = true;
                return Side.MINE;
            }
        });
        if (aborted[0]) {
            return MergeResult.aborted(decisions);
        }
        List<AbstractOperation> toTheEnd = new ArrayList<>();
        Map<Slot, Set<Object>> removed = new LinkedHashMap<>();
        local.forEach(op -> removedEntries(op, removed));
        removed.forEach((map, keys) -> putAtTheEnd(map, keys, result.project(), toTheEnd));
        for (ModelElementId id : touched) {
            ModelElement merged = result.project().contains(id) ? result.project().elementForReading(id) : null;
            ModelElement now = mine.contains(id) ? mine.elementForReading(id) : null;
            if (merged == null) {
                workspace.removeElement(id);
            } else if (now == null || !OverlayDiff.sameContent(merged, now)) {
                workspace.removeElement(id);
                workspace.addElement(merged.deepCopy());
            }
        }
        List<AbstractOperation> pending = new ArrayList<>(local);
        if (!toTheEnd.isEmpty() || !leadThere(local, result.project())) {
            pending = VersionDifference.between(theirs, result.project(), touched, facts);
            pending.addAll(toTheEnd);
        }
        for (AbstractOperation op : synthesized) {
            op.apply(workspace);
            pending.add(op);
        }
        return MergeResult.merged(decisions, pending);
    }

    private static void removedEntries(AbstractOperation op, Map<Slot, Set<Object>> into) {
        if (op instanceof CompositeOperation composite) {
            composite.subOperations().forEach(sub -> removedEntries(sub, into));
        } else if (op instanceof MapOperation map && map.newValue() == null) {
            into.computeIfAbsent(new Slot(What.ORDER, map.modelElementId(), map.featureName(), null),
                    m -> new LinkedHashSet<>()).add(map.key());
        }
    }

    /**
     * Puts the entries I removed that are there after all at the end of their map, here and with edits for the server. An
     * operation on a map does not say where the entry was, so its place in the base and in theirs is not known, and a
     * client that guesses has another model than the server.
     */
    private void putAtTheEnd(Slot map, Set<Object> keys, Project merged, List<AbstractOperation> edits) {
        ModelElementId id = map.element();
        String f = map.feature();
        List<Object> back = new ArrayList<>();
        for (Object key : keys) {
            if (holdsEntry(merged, id, f, key) && holdsEntry(theirs, id, f, key)) {
                back.add(key);
            }
        }
        if (back.isEmpty() || merged.elementForReading(id).allMaps().get(f).size() < 2) {
            return;
        }
        Map<Object, MapValue> entries = merged.element(id).mapValues(f);
        Object last = null;
        for (Object key : entries.keySet()) {
            last = back.contains(key) ? last : key;
        }
        if (last != null) {
            back.add(0, last); // out and in again of one entry alone would be taken for no edit (Canonization)
        }
        List<AbstractOperation> in = new ArrayList<>();
        for (Object key : back) {
            MapValue cell = entries.remove(key);
            entries.put(key, cell);
            edits.add(new MapOperation(id, f, key, cell, null));
            in.add(new MapOperation(id, f, key, null, cell));
        }
        edits.addAll(in);
    }

    private static boolean holdsEntry(Project project, ModelElementId id, String feature, Object key) {
        return project.contains(id) && project.elementForReading(id).allMaps().getOrDefault(feature, Map.of())
                .containsKey(key);
    }

    /**
     * Whether my own operations, as they are, turn their version into the merged one and back. Then they stay the pending
     * edits, and with them the commands I can undo and what the history will say.
     */
    private boolean leadThere(List<AbstractOperation> local, Project merged) {
        OverlayProject trial = new OverlayProject(theirs);
        for (AbstractOperation op : local) {
            if (!applies(op, trial)) {
                return false;
            }
        }
        if (!sameAs(merged, trial)) {
            return false;
        }
        for (int i = local.size() - 1; i >= 0; i--) {
            local.get(i).reverse().apply(trial);
        }
        return sameAs(theirs, trial);
    }

    private boolean sameAs(Project want, OverlayProject trial) {
        Set<ModelElementId> all = new LinkedHashSet<>(touched);
        all.addAll(trial.writtenIds());
        all.addAll(trial.removedIds());
        for (ModelElementId id : all) {
            if (!touched.contains(id) || want.contains(id) != trial.contains(id) || want.contains(id)
                    && !OverlayDiff.sameContent(want.elementForReading(id), trial.elementForReading(id))) {
                return false;
            }
        }
        return true;
    }

    /** Applies an operation if it is one the server takes: everything it names is there, and nothing it creates is. */
    private static boolean applies(AbstractOperation op, Project project) {
        if (op instanceof CompositeOperation composite) {
            for (AbstractOperation sub : composite.subOperations()) {
                if (!applies(sub, project)) {
                    return false;
                }
            }
            return true;
        }
        if (op instanceof CreateDeleteOperation cd) {
            for (ModelElement element : cd.elements()) {
                if (project.contains(element.id()) != cd.isDelete()) {
                    return false;
                }
            }
        } else if (op instanceof ReparentOperation move) {
            if (!project.contains(move.child()) || !project.contains(move.oldParent())
                    || !project.contains(move.newParent())
                    || project.closesContainmentCycle(move.child(), move.newParent())) {
                return false;
            }
        } else if (!project.contains(op.modelElementId())) {
            return false;
        }
        op.apply(project);
        return true;
    }

    // --- operations as slots ----------------------------------------------------

    private List<Set<Slot>> commands(List<AbstractOperation> operations) {
        List<Set<Slot>> commands = new ArrayList<>();
        for (AbstractOperation op : operations) {
            if (op instanceof CompositeOperation) {
                commands.add(slotsOf(op, new LinkedHashSet<>()));
            }
        }
        return commands;
    }

    /** The operations that made changes to slots: the last to touch each, for that one's value stands. */
    private final class Behind {
        private final List<AbstractOperation> operations;
        private final Map<Slot, Integer> last = new HashMap<>();
        private final Map<ModelElementId, Integer> made = new HashMap<>();

        Behind(List<AbstractOperation> operations) {
            this.operations = operations;
            for (int i = 0; i < operations.size(); i++) {
                int at = i;
                slotsOf(operations.get(i), new LinkedHashSet<>()).forEach(slot -> last.put(slot, at));
                note(operations.get(i), at);
            }
        }

        private void note(AbstractOperation op, int at) {
            if (op instanceof CompositeOperation composite) {
                composite.subOperations().forEach(sub -> note(sub, at));
            } else if (op instanceof CreateDeleteOperation cd) {
                cd.elements().forEach(element -> made.put(element.id(), at));
            }
        }

        List<AbstractOperation> of(Collection<Slot> slots) {
            Set<Integer> found = new java.util.TreeSet<>();
            for (Slot slot : slots) {
                Integer at = last.get(slot.plain());
                at = at == null ? made.get(slot.element()) : at;
                if (at != null) {
                    found.add(at);
                }
            }
            List<AbstractOperation> behind = new ArrayList<>();
            found.forEach(at -> behind.add(operations.get(at)));
            return behind;
        }
    }

    private String type(ModelElementId id) {
        for (Project version : versions()) {
            if (version.contains(id)) {
                return version.elementForReading(id).type();
            }
        }
        return null;
    }

    private Set<Slot> slotsOf(AbstractOperation op, Set<Slot> into) {
        if (op instanceof CompositeOperation composite) {
            composite.subOperations().forEach(sub -> slotsOf(sub, into));
            return into;
        }
        if (op instanceof CreateDeleteOperation cd) {
            for (ModelElement element : cd.elements()) {
                into.add(new Slot(What.EXISTS, element.id(), null, null));
                into.add(new Slot(What.PLACE, element.id(), null, null));
            }
            return into;
        }
        if (op instanceof ReparentOperation move) {
            into.add(new Slot(What.PLACE, move.child(), null, null));
            into.add(new Slot(What.ORDER, move.newParent(), move.newFeature(), null));
            return into;
        }
        if (!(op instanceof FeatureOperation feature)) {
            return into;
        }
        ModelElementId id = op.modelElementId();
        String f = feature.featureName();
        if (op instanceof AttributeOperation) {
            into.add(new Slot(What.ATTRIBUTE, id, f, null));
            return into;
        }
        into.add(new Slot(What.ORDER, id, f, null));
        if (op instanceof MReferenceMoveOperation || op instanceof MAttributeMoveOperation
                || op instanceof FeatureMapMoveOperation) {
            return into;
        }
        if (op instanceof MapOperation map) {
            into.add(new Slot(What.ENTRY, id, f, map.key()));
        } else if (op instanceof FeatureMapOperation entry) {
            into.add(new Slot(What.VALUE, id, f, entry.entry()));
        } else if (op instanceof MultiAttributeOperation values) {
            values.values().forEach(value -> into.add(new Slot(What.VALUE, id, f, value)));
        } else if (op instanceof SingleReferenceOperation one) {
            link(id, f, one.oldValue(), into);
            link(id, f, one.newValue(), into);
        } else if (op instanceof MultiReferenceOperation many) {
            many.values().forEach(value -> link(id, f, value, into));
        }
        return into;
    }

    private void link(ModelElementId from, String feature, ModelElementId to, Set<Slot> into) {
        String type = type(from);
        if (to == null || type == null) {
            return;
        }
        switch (facts.role(type, feature)) {
            case CONTAINS_ONE, CONTAINS_MANY -> into.add(new Slot(What.PLACE, to, null, null));
            case ONE, ONE_EXCLUSIVE -> into.add(new Slot(What.ONE, from, feature, null));
            case MANY -> into.add(new Slot(What.MEMBER, from, feature, to));
            case FOLLOWS -> {
                String leading = facts.opposite(type, feature);
                String other = type(to);
                Role role = other == null ? Role.UNSUPPORTED : facts.role(other, leading);
                into.add(role == Role.MANY ? new Slot(What.MEMBER, to, leading, from)
                        : new Slot(What.ONE, to, leading, null));
            }
            default -> { }
        }
    }
}
