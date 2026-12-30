package com.humanfactor.emf.repository.merge;

import com.humanfactor.emf.repository.model.FeatureMapEntry;
import com.humanfactor.emf.repository.model.MapValue;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Re-records a merge's rerecorded operations as <b>well-formed</b> operations against the state they actually land on
 * (spec §9.3). The {@link Merger}'s Phase-2 rerecord re-applies the kept local operations onto a <i>different</i>
 * incoming base than they were recorded against, so an op can carry a stale {@code oldValue} (an attribute/single-ref
 * set recorded against a value the incoming side changed) or a stale index (a multi-valued add/remove/move whose
 * recorded position no longer lines up). Such an op is still <b>forward</b>-faithful — it reproduces head — but its
 * {@code reverse()} is not: it would restore the stale old value, or remove/re-insert at the wrong position. The
 * merge history is then convergent but not cleanly invertible (was design-note finding #3).
 *
 * <p>{@link #normalizeAndApply} rebuilds each operation so its recorded old value / index equals what the current
 * workspace actually holds, applies it (the rebuilt op has the identical forward effect), and returns it. The
 * committed merge package is then well-formed — every op recorded against the state that precedes it — so reversing
 * the accepted history restores the base exactly, and single-version revert/undo across a merge is precise. When an
 * op was already well-formed (the common, non-contended case) the rebuilt op equals the original, so uncontended
 * merges record an identical package.
 */
final class MergeRerecord {

    private MergeRerecord() {
    }

    /**
     * Rebuilds {@code op} well-formed against {@code ws}, applies it, and returns the rebuilt op — or {@code null} when
     * the op rerecords to a <b>no-op</b> on this state and must be dropped from the merged package. Two shapes drop:
     * <ul>
     *   <li>a <i>multi-valued</i> no-op whose reverse would <b>not</b> be a no-op — a remove of an already-absent value
     *       (forward does nothing, but its reverse re-introduces the value), or a unique add of an already-present value;
     *       dropping these keeps reversing the history faithful. The multi-valued analogue of the redundant-delete drop;
     *   <li>a <i>single-valued</i> no-op (an attribute/single-reference/map set whose new value already equals the
     *       current one) — whose reverse is also a no-op, so dropping is trivially convergence-safe. This makes an
     *       interrupted commit's recovery <b>idempotent</b>: reconciling one's own already-committed change rerecords its
     *       ops to no-ops that drop, instead of leaving them to re-commit as a redundant empty version.
     * </ul>
     */
    /**
     * {@code op} with its old values and indices corrected to what {@code ws} holds, applied; {@code null} for a remove
     * of something absent, which changes nothing and is neither applied nor returned. Unlike
     * {@link #normalizeAndApply} it keeps an edge to an absent element: at record time that is the caller's operation as
     * written, and refusing it is the server's call, not the recorder's. {@link RecordedOperations} is the public face.
     */
    static AbstractOperation correctAndApply(AbstractOperation op, Project ws) {
        if (op instanceof CompositeOperation composite) {
            List<AbstractOperation> subs = new ArrayList<>(composite.subOperations().size());
            for (AbstractOperation sub : composite.subOperations()) {
                AbstractOperation corrected = correctAndApply(sub, ws);
                if (corrected != null) {
                    subs.add(corrected);
                }
            }
            return subs.isEmpty() ? null : new CompositeOperation(subs);
        }
        AbstractOperation wellFormed = wellFormed(op, ws);
        if (wellFormed != null) {
            wellFormed.apply(ws);
        }
        return wellFormed;
    }

    static AbstractOperation normalizeAndApply(AbstractOperation op, Project ws) {
        return normalizeAndApply(op, ws, new CreatesToCome(List.of()));
    }

    /** As {@link #normalizeAndApply(AbstractOperation, Project)}, for one of a batch whose later creates are {@code toCome}. */
    static AbstractOperation normalizeAndApply(AbstractOperation op, Project ws, CreatesToCome toCome) {
        return normalizeAndApply(op, ws, toCome, new MovesAcrossADelete(move -> false));
    }

    /** As {@link #normalizeAndApply(AbstractOperation, Project, CreatesToCome)}, with the batch's {@code moves} mended. */
    static AbstractOperation normalizeAndApply(AbstractOperation op, Project ws, CreatesToCome toCome,
                                               MovesAcrossADelete moves) {
        if (op instanceof CompositeOperation composite) {
            // Each sub-op is normalized against the state the previous sub-ops leave, so the whole composite stays
            // well-formed and its reverse (sub-ops reversed, in reverse order) is faithful. A composite that reduces
            // to no live sub-ops is itself dropped.
            List<AbstractOperation> subs = new ArrayList<>(composite.subOperations().size());
            for (AbstractOperation sub : composite.subOperations()) {
                AbstractOperation rebuilt = normalizeAndApply(sub, ws, toCome, moves);
                if (rebuilt != null) {
                    subs.add(rebuilt);
                }
            }
            return subs.isEmpty() ? null : new CompositeOperation(subs);
        }
        if (op instanceof ReparentOperation move) {
            op = moves.mended(move, ws);
        }
        AbstractOperation wellFormed = wellFormed(op, ws);
        if (wellFormed == null) {
            return null; // a no-op remove of an absent value: drop it (do not apply)
        }
        toCome.passed(wellFormed);
        if (edgeToAnAbsentElement(wellFormed, ws, toCome)) {
            wellFormed = withoutAbsentTargets(wellFormed, ws, toCome);
            if (wellFormed == null) {
                return null; // it named nothing the workspace holds: dropped, not applied
            }
        }
        wellFormed.apply(ws);
        return wellFormed;
    }

    /**
     * The kept moves of one replay into or out of a container that is gone, where the recorded move would change nothing.
     *
     * <p>Decided as each one is replayed and not before, because it depends on where the child is by then: an earlier
     * edit may have brought its container back, or a move of it may have been held back.
     */
    static final class MovesAcrossADelete {
        private final Predicate<ReparentOperation> leftWithoutAContainer;
        private final Map<ModelElementId, ReparentOperation> heldBack = new HashMap<>();

        /** @param leftWithoutAContainer whether the child of a move out of a deleted container has no other container */
        MovesAcrossADelete(Predicate<ReparentOperation> leftWithoutAContainer) {
            this.leftWithoutAContainer = leftWithoutAContainer;
        }

        /** {@code move}, or what it comes to here: from where the child still is, or an add if it is nowhere. */
        private AbstractOperation mended(ReparentOperation move, Project ws) {
            ReparentOperation mended = move;
            if (ws.element(move.oldParent()) == null) {
                ReparentOperation held = heldBack.get(move.child());
                if (held != null && isAtItsOldPlace(held, ws)) {
                    mended = new ReparentOperation(move.child(), held.oldParent(), held.oldFeature(), held.oldIndex(),
                            move.newParent(), move.newFeature(), move.newIndex());
                } else if (ws.contains(move.child()) && leftWithoutAContainer.test(move)
                        && !ws.closesContainmentCycle(move.child(), move.newParent())) {
                    return new MultiReferenceOperation(move.newParent(), move.newFeature(), false, null, true,
                            move.newIndex(), List.of(move.child()), true);
                }
            }
            if (ws.element(mended.newParent()) == null && isAtItsOldPlace(mended, ws)) {
                heldBack.put(mended.child(), mended);
            }
            return mended;
        }

        private static boolean isAtItsOldPlace(ReparentOperation move, Project ws) {
            ModelElement parent = ws.element(move.oldParent());
            return parent != null && parent.references(move.oldFeature()).contains(move.child());
        }
    }

    /**
     * The elements the rest of a batch still creates, counted, because a batch may create, delete and re-create one.
     *
     * <p>An edge to such an element is not dangling, only early. EMF records one whenever a new object is linked to an
     * existing one by a two-way reference and put in the model afterwards: the existing object's end is written first, and
     * the object is created by the add that follows. Dropping that edge as one to an absent element left the new
     * object pointing at the old one and not the reverse, which a live EMF model cannot hold, so the merge failed as not
     * having landed, on every attempt.
     */
    static final class CreatesToCome {
        private final Map<ModelElementId, Integer> counts = new HashMap<>();

        CreatesToCome(List<AbstractOperation> batch) {
            for (AbstractOperation op : batch) {
                count(op, 1);
            }
        }

        private void count(AbstractOperation op, int by) {
            if (op instanceof CompositeOperation composite) {
                for (AbstractOperation sub : composite.subOperations()) {
                    count(sub, by);
                }
            } else if (op instanceof CreateDeleteOperation cd && !cd.isDelete()) {
                for (ModelElement element : cd.elements()) {
                    counts.merge(element.id(), by, Integer::sum);
                }
            }
        }

        /** {@code op}, not a composite, is applied now: what it creates is no longer to come. */
        void passed(AbstractOperation op) {
            count(op, -1);
        }

        boolean contains(ModelElementId id) {
            return counts.getOrDefault(id, 0) > 0;
        }
    }

    /**
     * An add of an edge to an element this workspace does not hold, taken back to what it can mean here: a list add
     * keeps the values the workspace holds, and anything else that names an absent element is dropped.
     *
     * <h2>Why before applying, on every model</h2>
     * The incoming span can delete an element a kept local operation adds an edge to. This used to be decided by what
     * applying the add did, which depended on the model. A <b>live EMF model</b> stores pointers, had no object to
     * point to, changed nothing, and the add was dropped. The <b>neutral</b> model stores ids and took the dangling
     * edge, relying on the merge's dangling scrub to pair it with a removal at the end of the package — which the
     * server accepts, since its commit validator excuses an added edge the same package removes. That held only while
     * something still dangled at the end. When the same batch later deletes the edge's <em>owner</em>, nothing does:
     * the scrub finds nothing, the add goes unpaired, and the server refuses it as a reference to an unknown element,
     * on every commit after, stranding the batch. A merge on a neutral overlay over a live model (design note
     * {@code metamodel-aware-merging.md}, step 2) found it; any neutral client, the browser included, could reach it.
     * So the live model's outcome is now every model's, decided without applying anything: a single-valued set keeps
     * the value it would have replaced, as it did live.
     *
     * <p>Decided here, as each operation applies, and not by a pass over the finished package: the first version of
     * the live fix did the latter, and dropped an add the same batch later removed, keeping the remove — which
     * reversed into an edge head never had, and broke the torture harnesses' reverse-cancellation oracle. Judged in
     * order, the later remove finds no edge and is dropped as the no-op it is.
     */
    private static AbstractOperation withoutAbsentTargets(AbstractOperation op, Project ws, CreatesToCome toCome) {
        if (op instanceof MultiReferenceOperation m) {
            List<ModelElementId> held = new ArrayList<>();
            for (ModelElementId value : m.values()) {
                if (ws.contains(value) || toCome.contains(value)) {
                    held.add(value);
                }
            }
            return held.isEmpty() ? null : new MultiReferenceOperation(m.modelElementId(), m.featureName(),
                    m.bidirectional(), m.oppositeFeature(), true, m.index(), held, m.unique());
        }
        return null;
    }

    /** Whether {@code op} adds an edge, from an element the workspace holds, to one it does not and the batch won't create. */
    private static boolean edgeToAnAbsentElement(AbstractOperation op, Project ws, CreatesToCome toCome) {
        ModelElementId owner;
        List<ModelElementId> targets = new ArrayList<>();
        if (op instanceof MultiReferenceOperation m && m.isAdd()) {
            owner = m.modelElementId();
            targets.addAll(m.values());
        } else if (op instanceof SingleReferenceOperation sr && sr.newValue() != null) {
            owner = sr.modelElementId();
            targets.add(sr.newValue());
        } else if (op instanceof FeatureMapOperation fm && (fm.isAdd() || fm instanceof FeatureMapMoveOperation)
                && fm.entry().isReference()) {
            owner = fm.modelElementId();
            targets.add(fm.entry().value().reference());
        } else if (op instanceof MapOperation mp && mp.newValue() != null) {
            owner = mp.modelElementId();
            if (mp.key() instanceof ModelElementId key) {
                targets.add(key);
            }
            if (mp.newValue().isReference()) {
                targets.add(mp.newValue().reference());
            }
        } else {
            return false;
        }
        if (ws.elementForReading(owner) == null) {
            return false; // an edit of an absent owner: the merge's absent-owner pass deals with it
        }
        for (ModelElementId target : targets) {
            if (!ws.contains(target) && !toCome.contains(target)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The well-formed equivalent of {@code op} against {@code ws} (not yet applied): {@code op} unchanged when it is
     * already well-formed, a rebuilt op with corrected old value / index, or {@code null} to drop a no-op remove of an
     * absent value.
     */
    private static AbstractOperation wellFormed(AbstractOperation op, Project ws) {
        if (op instanceof CreateDeleteOperation cd && cd.isDelete()) {
            return recapturedDelete(cd, ws);
        }
        if (!(op instanceof com.humanfactor.emf.repository.operation.FeatureOperation feature)) {
            return op; // a create brings the element it makes, so there is no older state for it to be stale about
        }
        ModelElement element = ws.element(feature.modelElementId());
        if (element == null) {
            return op; // targets a missing element — a no-op on this state; leave as recorded
        }
        String f = feature.featureName();
        if (op instanceof ReparentOperation r) {
            // Both ends are on OTHER elements than modelElementId() (which is the child — the pairing key), so this
            // branch reads the parents directly rather than `element`. The old end has already been rebased onto the
            // incoming span by the Merger, which knows where an incoming reparent put the child; what is left for
            // here is the same index correction every other multi-valued op gets.
            // A reparent that will do NOTHING is dropped, not kept. Both shapes below are no-ops on this state —
            // an end that is gone, or a child that is not where the operation says it was — and a reparent's
            // forward no-op has a reverse that is emphatically not one: it would move the child back out of the
            // container it is actually in. That is precisely the case this class already drops for a multi-valued
            // remove of an absent value, and the reason is the same.
            //
            // Keeping it was the torture harness's one-seed-in-fifty divergence. An actor moved a child out of a
            // parent and then deleted that parent; the client applied the move at record time, while the parent
            // still existed. On every later replay the operation found no old parent and did nothing, so the
            // committed package could not reproduce the edge the client was holding. Dropping it is safe for the
            // usual reason — the operation contributed nothing to this workspace — and honest for the deeper one:
            // a package should not carry an operation that has stopped meaning anything.
            ModelElement from = ws.element(r.oldParent());
            ModelElement to = ws.element(r.newParent());
            if (from == null || to == null) {
                return null;
            }
            int oldIndex = from.references(r.oldFeature()).indexOf(r.child());
            if (oldIndex < 0) {
                return null;
            }
            // A move that would put the child inside itself is dropped when the workspace's model cannot hold the
            // cycle. Each user's move was legal; the merge composed them — one moved X under Y, the other Y under X —
            // and a live EMF model cannot hold the result. The incoming move is already head, so the kept local one is
            // the one that cannot stand. The merge's workspace is always its overlay, which answers from its own state
            // with the base's knowledge of containment (OverlayProject#closesContainmentCycle): yes over a live model
            // for such a move, and over a plain one when the merger was given the schema's containment
            // (Merger#withContainment); no over a plain one without, which then holds the loop.
            if (ws.closesContainmentCycle(r.child(), r.newParent())) {
                return null;
            }
            // Mirror apply()'s arithmetic exactly: the detach happens first, so when both ends are the same list the
            // insertion point is clamped against a list one shorter.
            boolean sameList = r.oldParent().equals(r.newParent()) && r.oldFeature().equals(r.newFeature());
            int room = to.references(r.newFeature()).size() - (sameList ? 1 : 0);
            int newIndex = Math.min(Math.max(r.newIndex(), 0), room);
            if (oldIndex == r.oldIndex() && newIndex == r.newIndex()) {
                return op;
            }
            return new ReparentOperation(r.child(), r.oldParent(), r.oldFeature(), oldIndex,
                    r.newParent(), r.newFeature(), newIndex);
        }
        if (op instanceof AttributeOperation a) {
            Object currentOld = element.getAttribute(f);
            if (Objects.equals(currentOld, a.newValue())) {
                return null; // rerecords to a no-op — the value already equals what this op would set (e.g. an
                // identical concurrent edit, or a lost-ack recommit of one's own change). Drop it, so an interrupted
                // commit's recovery is idempotent rather than a redundant empty version. A single-valued no-op's
                // reverse is a no-op too, so dropping is trivially convergence-safe.
            }
            return new AttributeOperation(a.modelElementId(), f, currentOld, a.newValue());
        }
        if (op instanceof SingleReferenceOperation s) {
            List<ModelElementId> ref = element.references(f);
            ModelElementId currentOld = ref.isEmpty() ? null : ref.get(0);
            if (Objects.equals(currentOld, s.newValue())) {
                return null; // rerecords to a no-op — the single reference already points at the target. Drop it (as
                // for the attribute no-op above): idempotent recovery of an already-applied identical set.
            }
            return new SingleReferenceOperation(s.modelElementId(), f, s.bidirectional(), s.oppositeFeature(),
                    currentOld, s.newValue());
        }
        if (op instanceof MReferenceMoveOperation m) { // before MultiReferenceOperation — a move is a subclass
            int[] ix = moveIndices(element.references(f), m.value(), m.oldIndex(), m.newIndex());
            return ix == null ? op : new MReferenceMoveOperation(m.modelElementId(), f, m.value(), ix[0], ix[1]);
        }
        if (op instanceof MultiReferenceOperation mr) {
            List<ModelElementId> ref = element.references(f);
            if (mr.isAdd()) {
                List<ModelElementId> values = mr.values();
                if (mr.unique()) {
                    // A unique reference (every EMF EReference) cannot hold a target twice, so a synthesized add of a
                    // value the reference already holds is a no-op whose reverse would remove the existing occurrence.
                    // Already-present values are trimmed; if none remain the whole add is dropped — the add-analogue
                    // of the double-remove drop below. This is how concurrent identical adds converge to one occurrence
                    // (set-union) rather than a merge-synthesized duplicate the write-through EMF model would reject.
                    // A non-unique reference (mixed/ordered content) keeps every value, as multi-attributes do.
                    List<ModelElementId> absent = new ArrayList<>(values.size());
                    for (ModelElementId v : values) {
                        if (!ref.contains(v) && !absent.contains(v)) {
                            absent.add(v);
                        }
                    }
                    if (absent.isEmpty()) {
                        return null;
                    }
                    values = absent;
                }
                int[] ixAdd = listIndex(ref, true, mr.index(), values);
                return new MultiReferenceOperation(mr.modelElementId(), f, mr.bidirectional(),
                        mr.oppositeFeature(), true, ixAdd[0], values, mr.unique());
            }
            if (removesNothing(ref, mr.index(), mr.values())) {
                return null; // double-remove: the value is already gone; drop it
            }
            int[] ix = listIndex(ref, false, mr.index(), mr.values());
            return ix == null ? op : new MultiReferenceOperation(mr.modelElementId(), f, mr.bidirectional(),
                    mr.oppositeFeature(), false, ix[0], mr.values(), mr.unique());
        }
        if (op instanceof MAttributeMoveOperation m) { // before MultiAttributeOperation
            int[] ix = moveIndices(element.attributeValues(f), m.value(), m.oldIndex(), m.newIndex());
            return ix == null ? op : new MAttributeMoveOperation(m.modelElementId(), f, m.value(), ix[0], ix[1]);
        }
        if (op instanceof MultiAttributeOperation ma) {
            List<Object> list = element.attributeValues(f);
            if (ma.isAdd()) {
                List<Object> values = ma.values();
                if (ma.unique()) {
                    // A unique attribute (an EAttribute with isUnique, or a Rubric attribute declared unique) is a set,
                    // so a synthesized add of a value the attribute already holds is a no-op whose reverse would remove
                    // the existing occurrence. Already-present values are trimmed; if none remain the whole add is
                    // dropped — the add-analogue of the double-remove drop, and the mirror of MultiReferenceOperation's
                    // set-union. A non-unique attribute (the default, a bag) keeps every value.
                    List<Object> absent = new ArrayList<>(values.size());
                    for (Object v : values) {
                        if (!list.contains(v) && !absent.contains(v)) {
                            absent.add(v);
                        }
                    }
                    if (absent.isEmpty()) {
                        return null;
                    }
                    values = absent;
                }
                int[] ixAdd = listIndex(list, true, ma.index(), values);
                return new MultiAttributeOperation(ma.modelElementId(), f, true, ixAdd[0], values, ma.unique());
            }
            if (removesNothing(list, ma.index(), ma.values())) {
                return null;
            }
            int[] ix = listIndex(list, false, ma.index(), ma.values());
            return ix == null ? op
                    : new MultiAttributeOperation(ma.modelElementId(), f, false, ix[0], ma.values(), ma.unique());
        }
        if (op instanceof MapOperation mp) {
            MapValue currentOld = element.mapValues(f).get(mp.key());
            if (Objects.equals(currentOld, mp.newValue())) {
                return null; // rerecords to a no-op map put — the key already holds this value. Drop it (as above).
            }
            return new MapOperation(mp.modelElementId(), f, mp.key(), currentOld, mp.newValue());
        }
        if (op instanceof FeatureMapMoveOperation m) { // before FeatureMapOperation
            int[] ix = moveIndices(element.featureMap(f), m.entry(), m.oldIndex(), m.newIndex());
            return ix == null ? op : new FeatureMapMoveOperation(m.modelElementId(), f, m.entry(), ix[0], ix[1]);
        }
        if (op instanceof FeatureMapOperation fm) {
            List<FeatureMapEntry> list = element.featureMap(f);
            List<FeatureMapEntry> one = List.of(fm.entry());
            if (!fm.isAdd() && removesNothing(list, fm.index(), one)) {
                return null;
            }
            if (fm.isAdd() && fm.unique() && list.contains(fm.entry())) {
                // The feature-map twin of the unique multi-valued add above: a member that holds a value at most once
                // already holds this one, so the add is a no-op whose reverse would remove the existing entry. Two users
                // citing the same item, or adding the same note, at once converge on one entry (set-union). Kept, it
                // re-applied onto a live EMF feature map that refused it — "The 'no duplicates' constraint is violated"
                // — and failed the update (design ledger, 2026-12-09).
                return null;
            }
            int[] ix = listIndex(list, fm.isAdd(), fm.index(), one);
            return ix == null ? op
                    : new FeatureMapOperation(fm.modelElementId(), f, fm.isAdd(), ix[0], fm.entry(), fm.unique());
        }
        return op;
    }

    /**
     * A kept delete re-recorded against what it actually removes. Each element the delete names is snapshotted from
     * {@code ws} as it stands now, so the delete's reverse re-creates the merged element rather than the one the local
     * side saw when it recorded the delete.
     *
     * <p><b>A delete's elements are its old value.</b> {@code reverse()} re-creates exactly what the operation carries,
     * so a snapshot taken before a rebase is stale in the same way a feature operation's recorded old value is. That
     * has two consequences, and only the second was ever visible:
     * <ul>
     *   <li>whatever the incoming span did to the element is lost from the reverse — reversing the package restores
     *       the local version, not the head it was committed onto. Reversing the <em>whole</em> history then hides
     *       it, because the incoming span's own reverse runs next and overwrites the stale state;</li>
     *   <li>whatever the local side did to the element <em>and the merge then dropped</em> is resurrected by the
     *       reverse. That one reaches the base. The torture harness found it as an edge from a shared element to a
     *       child whose create had already been reversed: the snapshot held {@code parts=[child]}, and no remaining
     *       operation removed it (design ledger, 2026-09-15, "Defect 2"; fixed 2026-12-08).</li>
     * </ul>
     *
     * <p>An element the workspace no longer holds keeps its recorded snapshot. Removing it is a no-op here, and
     * {@link Merger}'s redundant-delete drop takes it out of the package when the incoming span deleted it. When every
     * snapshot already matches, the delete is returned as the same instance, so an uncontended merge records an
     * identical package — this class's standing promise.
     */
    private static AbstractOperation recapturedDelete(CreateDeleteOperation delete, Project ws) {
        List<ModelElement> recorded = delete.elements();
        List<ModelElement> current = new ArrayList<>(recorded.size());
        boolean stale = false;
        for (ModelElement element : recorded) {
            ModelElement now = ws.element(element.id());
            if (now == null || now.equals(element)) {
                current.add(element);
            } else {
                current.add(now.deepCopy());
                stale = true;
            }
        }
        return stale ? new CreateDeleteOperation(current, true) : delete;
    }

    /**
     * The corrected {@code [index]} for a multi-valued add/remove against {@code list}, or {@code null} to keep the op
     * unchanged. An add clamps its insertion index to the list bounds. A remove is made positional: if the recorded
     * block already matches it is kept, else a single value is relocated to its actual position; a non-contiguous
     * multi-remove (which the well-behaved recorders never emit) is left as recorded.
     */
    /** Whether removing {@code values} from {@code list} (at {@code index} or by value) would change nothing. */
    private static boolean removesNothing(List<?> list, int index, List<?> values) {
        int size = list.size();
        int clamped = Math.min(Math.max(index, 0), size);
        int end = Math.min(clamped + values.size(), size);
        if (list.subList(clamped, end).equals(values)) {
            return false; // the recorded block is present at its position
        }
        for (Object v : values) {
            if (list.contains(v)) {
                return false; // at least one value is present, so the remove does something
            }
        }
        return true;
    }

    private static int[] listIndex(List<?> list, boolean isAdd, int index, List<?> values) {
        int size = list.size();
        if (isAdd) {
            return new int[] {Math.min(Math.max(index, 0), size)};
        }
        int clamped = Math.min(Math.max(index, 0), size);
        int end = Math.min(clamped + values.size(), size);
        if (list.subList(clamped, end).equals(values)) {
            return new int[] {clamped}; // recorded block already lines up — positional
        }
        if (values.size() == 1) {
            int actual = list.indexOf(values.get(0));
            return actual < 0 ? null : new int[] {actual};
        }
        return null; // non-contiguous multi-remove: leave as recorded (not produced by the recorders)
    }

    /**
     * The corrected {@code [oldIndex, newIndex]} for a move of {@code value} against {@code list}, or {@code null} to
     * keep the op unchanged (the value is absent). {@code oldIndex} is where the value actually sits; {@code newIndex}
     * is clamped to the post-removal bounds, matching how the move applies.
     */
    private static int[] moveIndices(List<?> list, Object value, int oldIndex, int newIndex) {
        int size = list.size();
        int actualOld = oldIndex >= 0 && oldIndex < size && Objects.equals(list.get(oldIndex), value)
                ? oldIndex : list.indexOf(value);
        if (actualOld < 0) {
            return null;
        }
        int actualNew = Math.min(Math.max(newIndex, 0), size - 1);
        return new int[] {actualOld, actualNew};
    }
}
