package com.humanfactor.emf.repository.merge;

import com.humanfactor.emf.repository.conflict.Conflict;
import com.humanfactor.emf.repository.conflict.ConflictDetector;
import com.humanfactor.emf.repository.conflict.Severity;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.FeatureOperation;
import com.humanfactor.emf.repository.operation.MReferenceMoveOperation;
import com.humanfactor.emf.repository.operation.MultiAttributeOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import com.humanfactor.emf.repository.operation.ReparentOperation;
import com.humanfactor.emf.repository.operation.SingleReferenceOperation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Leaves out the conflicts over a value, a link or a place that the user who made it has given up again since.
 *
 * <p>I link my book to another one, then delete my book; the other user deletes the other one. The link is a use of what
 * they deleted, but there is no link any more, and nothing to ask about. The same goes for a book that I made on one shelf and
 * then moved to the next, when they delete the first shelf.
 *
 * <p>The edit stays in the batch. Replayed, it finds its target gone and drops the link, and the later edit follows. It
 * depends on that later edit, though: if that one is in conflict, so is this one again, and if it is rejected, this one is too.
 *
 * <p>The other user's edits are read the same way: a book they put on a shelf and took off again does not use the shelf,
 * and a title they gave a book before deleting it does not stop my deleting it too.
 */
final class SupersededEdits {

    private record LeftOut(Conflict conflict, Set<AbstractOperation> supersededBy) { }

    private final List<LeftOut> leftOut = new ArrayList<>();
    private final List<Conflict> conflicts = new ArrayList<>();

    /**
     * @param detected   what the detector found between {@code local} and {@code incoming}
     * @param duplicates conflicts that only the merged state shows, which stand whatever the steps were
     */
    SupersededEdits(List<AbstractOperation> local, List<AbstractOperation> incoming, List<Conflict> detected,
                    List<Conflict> duplicates, ConflictDetector detector) {
        conflicts.addAll(duplicates);
        Set<AbstractOperation> contested = identitySet();
        for (Conflict duplicate : duplicates) {
            contested.add(duplicate.local());
        }
        Batch mine = new Batch(local);
        Batch theirs = new Batch(incoming);
        for (Conflict conflict : detected) {
            if (conflict.severity() == Severity.HARD) {
                Standing ofMine = mine.standing(conflict.local());
                Standing ofTheirs = theirs.standing(conflict.incoming());
                if (ofMine.changed() || ofTheirs.changed()) {
                    Severity still = ofMine.rest() == null || ofTheirs.rest() == null ? Severity.NONE
                            : detector.conflicts(ofMine.rest(), ofTheirs.rest());
                    if (still != Severity.HARD) {
                        // Only my own later edit can still be rejected. Theirs is in the version I merge with.
                        leftOut.add(new LeftOut(conflict, ofMine.supersededBy()));
                        continue;
                    }
                }
                contested.add(conflict.local());
            }
            conflicts.add(conflict);
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            for (LeftOut each : new ArrayList<>(leftOut)) {
                if (anyIn(each.supersededBy(), contested)) {
                    leftOut.remove(each);
                    conflicts.add(each.conflict());
                    contested.add(each.conflict().local());
                    changed = true;
                }
            }
        }
    }

    /** What is left to decide. */
    List<Conflict> conflicts() {
        return conflicts;
    }

    /** Whether {@code edit} had a conflict left out because of an edit that is now rejected. */
    boolean goesWith(AbstractOperation edit, Set<AbstractOperation> rejected) {
        for (LeftOut each : leftOut) {
            if (each.conflict().local() == edit && anyIn(each.supersededBy(), rejected)) {
                return true;
            }
        }
        return false;
    }

    /** What is left of an edit without the steps that were undone later: {@code null} if nothing is. */
    private record Standing(AbstractOperation rest, boolean changed, Set<AbstractOperation> supersededBy) { }

    /** One primitive of a side's edits, and the edit it belongs to. */
    private record Step(AbstractOperation primitive, AbstractOperation edit) { }

    /** One side's edits in order, looked at only when an edit of it is in conflict. */
    private static final class Batch {
        private final List<AbstractOperation> edits;
        private final List<Step> steps = new ArrayList<>();
        private final Map<AbstractOperation, Standing> standing = new IdentityHashMap<>();

        Batch(List<AbstractOperation> edits) {
            this.edits = edits;
        }

        Standing standing(AbstractOperation edit) {
            if (steps.isEmpty()) {
                for (AbstractOperation each : edits) {
                    for (AbstractOperation primitive : primitives(each)) {
                        steps.add(new Step(primitive, each));
                    }
                }
            }
            Standing known = standing.get(edit);
            if (known == null) {
                known = withoutSuperseded(edit);
                standing.put(edit, known);
            }
            return known;
        }

        private Standing withoutSuperseded(AbstractOperation edit) {
            Set<AbstractOperation> by = identitySet();
            List<AbstractOperation> rest = new ArrayList<>();
            boolean dropped = false;
            for (int i = 0; i < steps.size(); i++) {
                if (steps.get(i).edit() != edit) {
                    continue;
                }
                Set<AbstractOperation> later = undoneBy(i);
                if (later == null) {
                    rest.add(steps.get(i).primitive());
                } else {
                    dropped = true;
                    later.remove(edit);
                    by.addAll(later);
                }
            }
            if (!dropped) {
                return new Standing(edit, false, by);
            }
            return new Standing(rest.isEmpty() ? null : new CompositeOperation(rest), true, by);
        }

        /** The edits that together undid what step {@code i} set or put somewhere; {@code null} if any of it stands. */
        private Set<AbstractOperation> undoneBy(int i) {
            AbstractOperation op = steps.get(i).primitive();
            Set<AbstractOperation> by = identitySet();
            if (op instanceof MultiReferenceOperation add && add.isAdd() && !(op instanceof MReferenceMoveOperation)) {
                for (ModelElementId value : add.values()) {
                    AbstractOperation later = after(i, add.modelElementId(), add.featureName(), value);
                    if (later == null) {
                        return null;
                    }
                    by.add(later);
                }
                return by;
            }
            if (op instanceof MultiReferenceOperation remove && !remove.isAdd()
                    && !(op instanceof MReferenceMoveOperation)) {
                for (ModelElementId value : remove.values()) {
                    AbstractOperation deletion = deletionThatStands(value);
                    if (deletion == null) {
                        return null; // taken out and still in the model: that is what the edit was for
                    }
                    by.add(deletion);
                }
                return by;
            }
            AbstractOperation later = null;
            if (op instanceof AttributeOperation || op instanceof MultiAttributeOperation
                    || op instanceof MReferenceMoveOperation) {
                later = deletionAfter(i, ((FeatureOperation) op).modelElementId());
            } else if (op instanceof ReparentOperation move) {
                later = after(i, move.newParent(), move.newFeature(), move.child());
            } else if (op instanceof SingleReferenceOperation set && set.newValue() != null) {
                later = after(i, set.modelElementId(), set.featureName(), set.newValue());
            }
            if (later == null) {
                return null;
            }
            by.add(later);
            return by;
        }

        /** The edit that deletes {@code element} for good, before or after the step that dropped a reference to it. */
        private AbstractOperation deletionThatStands(ModelElementId element) {
            AbstractOperation deletion = null;
            for (Step step : steps) {
                if (step.primitive() instanceof CreateDeleteOperation cd) {
                    for (ModelElement each : cd.elements()) {
                        if (each.id().equals(element)) {
                            deletion = cd.isDelete() ? step.edit() : null;
                        }
                    }
                }
            }
            return deletion;
        }

        private AbstractOperation deletionAfter(int i, ModelElementId element) {
            for (int k = i + 1; k < steps.size(); k++) {
                if (steps.get(k).primitive() instanceof CreateDeleteOperation cd && cd.isDelete()) {
                    for (ModelElement deleted : cd.elements()) {
                        if (deleted.id().equals(element)) {
                            return steps.get(k).edit();
                        }
                    }
                }
            }
            return null;
        }

        /** The first edit after step {@code i} that takes {@code value} out of the feature, or deletes either of the two. */
        private AbstractOperation after(int i, ModelElementId owner, String feature, ModelElementId value) {
            for (int k = i + 1; k < steps.size(); k++) {
                AbstractOperation op = steps.get(k).primitive();
                boolean undoes = false;
                if (op instanceof MultiReferenceOperation many) {
                    undoes = !(op instanceof MReferenceMoveOperation) && !many.isAdd() && many.modelElementId().equals(owner)
                            && many.featureName().equals(feature) && many.values().contains(value);
                } else if (op instanceof SingleReferenceOperation single) {
                    undoes = single.modelElementId().equals(owner) && single.featureName().equals(feature)
                            && !value.equals(single.newValue());
                } else if (op instanceof ReparentOperation move) {
                    undoes = move.child().equals(value) && move.oldParent().equals(owner)
                            && move.oldFeature().equals(feature);
                } else if (op instanceof CreateDeleteOperation cd && cd.isDelete()) {
                    for (ModelElement element : cd.elements()) {
                        undoes |= element.id().equals(owner) || element.id().equals(value);
                    }
                }
                if (undoes) {
                    return steps.get(k).edit();
                }
            }
            return null;
        }
    }

    private static List<AbstractOperation> primitives(AbstractOperation op) {
        return op instanceof CompositeOperation composite ? composite.subOperationsStar() : List.of(op);
    }

    private static boolean anyIn(Set<AbstractOperation> some, Set<AbstractOperation> all) {
        for (AbstractOperation each : some) {
            if (all.contains(each)) {
                return true;
            }
        }
        return false;
    }

    private static Set<AbstractOperation> identitySet() {
        return Collections.newSetFromMap(new IdentityHashMap<>());
    }
}
