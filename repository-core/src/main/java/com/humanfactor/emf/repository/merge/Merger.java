package com.humanfactor.emf.repository.merge;

import com.humanfactor.emf.repository.conflict.Conflict;
import com.humanfactor.emf.repository.conflict.ConflictDetector;
import com.humanfactor.emf.repository.conflict.ConflictResult;
import com.humanfactor.emf.repository.conflict.FineGrainedConflictStrategy;
import com.humanfactor.emf.repository.conflict.Severity;
import com.humanfactor.emf.repository.model.ContainmentFacts;
import com.humanfactor.emf.repository.model.KeyFacts;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.MapValue;
import com.humanfactor.emf.repository.model.FeatureMapEntry;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.ReservedIds;
import com.humanfactor.emf.repository.model.OverlayDiff;
import com.humanfactor.emf.repository.model.OverlayProject;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.model.settings.ProjectSettings;
import com.humanfactor.emf.repository.model.settings.Settings;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.FeatureMapMoveOperation;
import com.humanfactor.emf.repository.operation.FeatureMapOperation;
import com.humanfactor.emf.repository.operation.FeatureOperation;
import com.humanfactor.emf.repository.operation.MapOperation;
import com.humanfactor.emf.repository.operation.MReferenceMoveOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import com.humanfactor.emf.repository.operation.ReferenceOperation;
import com.humanfactor.emf.repository.operation.SingleReferenceOperation;
import com.humanfactor.emf.repository.operation.ReparentOperation;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Operation-based two-phase merge (spec §9).
 *
 * <p><b>Phase 1 — decisions.</b> Hard conflicts between the local pending and incoming
 * operations are grouped into {@link Decision}s (connected components of the
 * conflict graph). Soft conflicts are auto-merged.
 *
 * <p><b>Phase 2 — rerecording.</b> After the caller's {@link HeadlessMergePolicy}
 * resolves each decision, the workspace is rewound (local pending reversed), the
 * incoming operations are applied, and the kept local operations are re-applied on top
 * (spec §9.2). Rejected operations — and, transitively, any local operation that
 * requires a rejected one — are dropped. The kept operations become the new pending
 * list.
 *
 * <p><b>Phase 2b — integrity reconciliation.</b> A delete is authoritative across elements. After rerecording, any
 * reference left naming an element the merge deleted is scrubbed (delete-vs-reference); a kept local delete the
 * incoming span already applied is dropped from the new pending list (concurrent double-delete); and a kept local
 * <b>edit of an element the merge deleted</b> is dropped too (delete-vs-edit, where a policy kept the local side).
 * All three keep the merged pending a <b>server-valid, dangling-free</b> change package, so the rebased commit is
 * accepted and every replica converges to the same referentially-consistent state — without them the commit
 * validator refuses the whole batch and strands every other edit in it.
 *
 * <p><b>A project's settings.</b> When the project carries a reserved settings model (design note
 * {@code docs/design/reserved-settings-model.md}), each merge reads it as committed at the incoming head, never from
 * the local pending edits. Its order and key rules are laid over this merger's detector for that merge, its joins
 * settle the value conflicts they name ahead of the caller's policy, and a decision that touches the settings
 * themselves is settled by none of that: a person answers it ({@link HeadlessMergePolicy#asksAPerson}) or the merge
 * aborts. The rules are keyed by feature name, as every per-feature policy here is, so a rule naming one of the
 * settings model's own features ({@code rules}, say) governs detection on that feature too; joins cannot reach a
 * settings decision, and the only detection rules that could are an order relaxation on a list whose order means
 * nothing and a key, which only raises. A project without settings merges exactly as before.
 *
 * <p>On abort the workspace is left untouched.
 */
public final class Merger {

    private final ConflictDetector detector;
    /** Which features contain, for a workspace that cannot say itself; see {@link #withContainment}. */
    private final ContainmentFacts containment;
    private final KeyFacts keys;

    public Merger() {
        this(new ConflictDetector(new FineGrainedConflictStrategy()));
    }

    public Merger(ConflictDetector detector) {
        this(detector, ContainmentFacts.NONE, KeyFacts.NONE);
    }

    private Merger(ConflictDetector detector, ContainmentFacts containment, KeyFacts keys) {
        this.detector = detector;
        this.containment = containment;
        this.keys = keys;
    }

    /**
     * This merger, told which features contain. A merge on a plain project then drops a kept local move that would
     * close a containment loop, as it already did on a live EMF model, which knows its own containment: two users'
     * moves, X under Y and Y under X, are each legal, and composing them is what makes the loop. The incoming move
     * is already head, so the local one gives way. Pass the project's conformance schema.
     */
    public Merger withContainment(ContainmentFacts facts) {
        return new Merger(detector, facts == null ? ContainmentFacts.NONE : facts, keys);
    }

    /**
     * This merger, told which lists have keys. A merge that would leave two elements of one list with the same key, when
     * neither side had them so, then asks about it as a conflict ({@link DuplicatesOfTheMerge}). A live EMF model says
     * so itself and needs no telling; pass the project's conformance schema for a plain one.
     */
    public Merger withKeys(KeyFacts facts) {
        return new Merger(detector, containment, facts == null ? KeyFacts.NONE : facts);
    }

    public MergeResult merge(Project workspace, List<AbstractOperation> local,
                             List<AbstractOperation> incoming, HeadlessMergePolicy policy) {
        return merge(workspace, local, incoming, policy, null, null);
    }

    /**
     * As {@link #merge(Project, List, List, HeadlessMergePolicy)}, stamping every decision with the two sides' commit
     * times — when the local edits and the incoming version were authored — so a {@link TimeBasedLwwPolicy} (ADR 0009
     * Tier B) can keep the later writer. The two times apply to the whole local/incoming batch (per-operation commit
     * metadata is a future refinement); pass {@code null} for either to leave that side's metadata unset.
     */
    public MergeResult merge(Project workspace, List<AbstractOperation> local,
                             List<AbstractOperation> incoming, HeadlessMergePolicy policy,
                             Instant localCommitTime, Instant incomingCommitTime) {
        return merge(workspace, local, incoming, incoming, policy, localCommitTime, incomingCommitTime);
    }

    /**
     * As {@link #merge(Project, List, List, HeadlessMergePolicy, Instant, Instant)}, but with the incoming span split
     * into two roles. {@code incoming} is the view used for conflict <b>detection</b> — canonize it to shed spurious
     * conflicts (spec §8.2 keeps that conservative). {@code incomingApply} is the span applied <b>verbatim</b> in the
     * Phase 2 rerecord: it must be the server's exact base→head operation sequence, because replaying it on the
     * rewound workspace (which is at {@code base}) has to reproduce {@code head} by construction. These differ when a
     * rebased commit carries an index-bearing op whose recorded index no longer matches the state it lands on: the
     * canonized detection view may safely collapse it, but a canonized <i>apply</i> would be non-semantics-preserving
     * and diverge the replica (the ordered-list convergence defect the torture harness surfaced). Pass the same list
     * for both when there is no such distinction.
     */
    public MergeResult merge(Project workspace, List<AbstractOperation> local,
                             List<AbstractOperation> incoming, List<AbstractOperation> incomingApply,
                             HeadlessMergePolicy policy, Instant localCommitTime, Instant incomingCommitTime) {
        // Every merge runs on a neutral overlay of the workspace and is written into it only once it has finished
        // (design note metamodel-aware-merging.md, step 2). So an abort or a failure leaves the workspace exactly as
        // it was, and a live EMF model never sees the merge's intermediate states — which is what let the merge drop
        // its live-model compensations.
        OverlayProject overlay = new OverlayProject(workspace, containment, keys);
        MergeResult result = mergeOn(overlay, local, incoming, incomingApply, policy, localCommitTime,
                incomingCommitTime);
        if (!result.isAborted()) {
            OverlayDiff.apply(overlay);
        }
        return result;
    }

    private MergeResult mergeOn(OverlayProject workspace, List<AbstractOperation> local,
                                List<AbstractOperation> incoming, List<AbstractOperation> incomingApply,
                                HeadlessMergePolicy policy, Instant localCommitTime, Instant incomingCommitTime) {
        // The project's settings, as committed at the head being merged in -- never the local pending edits, so an
        // unpushed loosening cannot decide how its own sync resolves. A plain read when neither side touches them.
        Optional<ProjectSettings> settings = ProjectSettings.atIncomingHead(workspace, local, incomingApply);
        ConflictDetector detector = settings.filter(ProjectSettings::declaresDetectionRules)
                .map(s -> this.detector.withFeaturePolicy(s::overlay))
                .orElse(this.detector);
        HeadlessMergePolicy domainPolicy = settings.map(ProjectSettings::joinKinds).filter(j -> !j.isEmpty())
                .<HeadlessMergePolicy>map(j -> new JoinMergePolicy(featureJoins(j), policy))
                .orElse(policy);

        SupersededEdits superseded = new SupersededEdits(local, incoming, detector.detect(incoming, local).conflicts(),
                duplicatesOfTheMerge(workspace, local, incoming, incomingApply), detector);
        List<Decision> decisions = buildDecisions(new ConflictResult(superseded.conflicts()), local, localCommitTime,
                incomingCommitTime);

        // Phase 1: resolve decisions (may abort without touching the workspace).
        Set<AbstractOperation> rejected = identitySet();
        List<AbstractOperation> synthesized = new ArrayList<>();
        try {
            for (Decision decision : decisions) {
                MergeResolution resolution;
                if (touchesSettings(decision)) {
                    // A project's settings never decide how a merge of the settings resolves: no rule settles one of
                    // these, the caller's included, and the project's own joins do not apply to it. A person answers,
                    // or the merge aborts here, in phase 1, with the workspace untouched.
                    if (!policy.asksAPerson()) {
                        return MergeResult.aborted(decisions);
                    }
                    resolution = policy.resolve(decision);
                } else {
                    resolution = domainPolicy.resolve(decision);
                }
                if (resolution.choice() == MergeChoice.ACCEPT_INCOMING) {
                    rejected.addAll(decision.localOperations());
                }
                synthesized.addAll(resolution.synthesizedOperations()); // Tier C: applied on top of the incoming base
            }
        } catch (MergeAbortedException aborted) {
            return MergeResult.aborted(decisions);
        }
        ContainersToKeep containers = new ContainersToKeep(workspace::containsThrough,
                reparentsByChild(incomingApply).keySet());
        do {
            closeRejectionUnderRequires(detector, rejected, local);
        } while (rejectWhatNoLongerStands(rejected, local, superseded, containers));
        closeRejectionOverPairs(rejected, local);

        List<AbstractOperation> kept = new ArrayList<>();
        for (AbstractOperation op : local) {
            if (!rejected.contains(op)) {
                kept.add(op);
            }
        }

        // Phase 2: rerecord — rewind local, apply the raw incoming span (reproduces head), re-apply kept local, then
        // any synthesized (Tier C) ops. The applied span is incomingApply, not the canonized detection view.
        //
        // Which elements exist before and after the incoming span is read from the overlay, which knows what it has
        // changed, rather than by listing every element twice: on a large model those two lists were a third of the
        // merge's own time and did not depend on the size of the edit (design ledger, 2026-12-10).
        Replay replay = replay(workspace, local, kept, incomingApply);
        OverlayProject.Presence afterIncoming = replay.afterIncoming();
        Set<ModelElementId> deletedByIncoming = replay.deletedByIncoming();
        List<AbstractOperation> rerecorded = replay.rerecorded();
        for (AbstractOperation op : synthesized) {
            op.apply(workspace);
        }

        // Phase 2b: reconcile cross-element integrity so the merged pending is a server-valid, dangling-free package
        // (spec §9.3) — a delete is authoritative. Scrub any reference left naming an element the merge deleted
        // (delete-vs-reference: otherwise a dangling id replicates to every replica), and drop a kept local delete the
        // incoming span already applied (concurrent double-delete: otherwise the server's commit validator rejects the
        // whole package with "delete of unknown element"). Both keep workspace == head-after-mergedPending: a dropped
        // redundant delete is a no-op on head too, and each scrub is applied to the workspace and carried in pending.
        //
        // Only an element this merge removed can be the target of an edge it left dangling, and the overlay has
        // logged every one, so the scrub looks only at what referred to those (on a live model, an index lookup).
        // An edge already dangling before the merge began, to an element neither side removed, is not this merge's
        // to resolve, as it is not a commit's (DanglingEdges.scrubEdgesTo).
        List<AbstractOperation> reconciliation = DanglingEdges.scrubEdgesTo(workspace, workspace.everRemovedIds());
        List<AbstractOperation> mergedPending =
                new ArrayList<>(rerecorded.size() + synthesized.size() + reconciliation.size());
        // "Is this operation's owner still there?" has to be asked about the state the operation REPLAYS ONTO, not
        // about the state the whole package leaves behind. Those differ whenever the package deletes an element it
        // also edits earlier, and the difference is not cosmetic: an edit made while its owner was alive is not a
        // no-op, so dropping it removes an effect the workspace actually has.
        //
        // It stayed invisible until a reparent existed, because until then the later delete erased the earlier
        // edit either way — the child went down with its parent. A reparent breaks that, by carrying the edit's
        // effect to a container the delete does not touch. Found by the torture harness: an actor put a child in a
        // parent, moved it out, then deleted the parent; the add was dropped as "an edit of a deleted element", the
        // reparent it fed was kept, and on replay the reparent had nothing to move.
        Live live = new Live(afterIncoming);
        for (AbstractOperation op : rerecorded) {
            AbstractOperation stripped = stripRedundantDeletes(op, deletedByIncoming);
            if (stripped != null) {
                stripped = dropEditsOfAbsentOwners(stripped, live);
            }
            if (stripped != null) {
                mergedPending.add(stripped);
            }
        }
        mergedPending.addAll(synthesized);
        mergedPending.addAll(reconciliation);
        return MergeResult.merged(decisions, mergedPending);
    }

    /**
     * What replaying the kept edits over the incoming span produced: the edits as re-recorded, which elements were present
     * when they were replayed, and which the incoming span had deleted, net of any it re-created.
     */
    private record Replay(List<AbstractOperation> rerecorded, OverlayProject.Presence afterIncoming,
                          Set<ModelElementId> deletedByIncoming) {}

    /** Rewinds {@code local} on {@code workspace}, applies the raw incoming span and re-applies {@code kept} over it. */
    private static Replay replay(OverlayProject workspace, List<AbstractOperation> local, List<AbstractOperation> kept,
                                 List<AbstractOperation> incomingApply) {
        rewind(local, workspace);
        OverlayProject.Presence beforeIncoming = workspace.presence();
        for (AbstractOperation op : incomingApply) {
            op.apply(workspace);
        }
        OverlayProject.Presence afterIncoming = workspace.presence(); // the state the kept local ops replay onto
        // Re-record the kept local ops well-formed against the rebased state (spec §9.3): the same forward effect,
        // but with old values / indices corrected to what the workspace now holds, so the committed merge package is
        // cleanly invertible (design note finding #3). Uncontended ops rebuild to themselves.
        Map<ModelElementId, ReparentOperation> movedByIncoming = reparentsByChild(incomingApply);
        Set<ModelElementId> deletedByIncoming = beforeIncoming.goneBy(afterIncoming);
        kept = withoutReservedElementsAlreadyThere(kept, workspace);
        // Not a child the incoming side put somewhere with a plain add: it has a container, and would get a second.
        MergeRerecord.MovesAcrossADelete moves = new MergeRerecord.MovesAcrossADelete(
                move -> deletedByIncoming.contains(move.oldParent()) && !addsToAList(incomingApply, move.child()));
        List<AbstractOperation> rerecorded = new ArrayList<>(kept.size());
        MergeRerecord.CreatesToCome toCome = new MergeRerecord.CreatesToCome(kept);
        for (AbstractOperation op : kept) {
            AbstractOperation rebased = rebaseOntoIncomingReparent(op, movedByIncoming);
            AbstractOperation applied = MergeRerecord.normalizeAndApply(rebased, workspace, toCome, moves);
            rerecorded.add(applied);
            AbstractOperation release = releaseOfAnOverwrittenPartner(rebased, applied, workspace, incomingApply, local);
            if (release != null) {
                rerecorded.add(MergeRerecord.normalizeAndApply(release, workspace));
            }
        }
        return new Replay(rerecorded, afterIncoming, deletedByIncoming);
    }

    /**
     * The conflicts that only the merged state shows: two elements of one list left with the same key.
     * They have to be known before anything is decided, because a person is asked once and about everything, so the
     * merge is tried on overlays of the workspace first; {@code workspace} itself is not written.
     */
    private static List<Conflict> duplicatesOfTheMerge(OverlayProject workspace, List<AbstractOperation> local,
                                                       List<AbstractOperation> incoming,
                                                       List<AbstractOperation> incomingApply) {
        return DuplicatesOfTheMerge.between(local, incoming, workspace.keyFacts(), workspace, () -> {
            OverlayProject merged = new OverlayProject(workspace);
            replay(merged, local, local, incomingApply);
            return merged;
        }, () -> {
            OverlayProject head = new OverlayProject(workspace);
            replay(head, local, List.of(), incomingApply);
            return head;
        });
    }

    /**
     * Rebases a kept local {@link ReparentOperation} onto the container the <b>incoming</b> span left its child in,
     * descending into composites.
     *
     * <h2>Why this is needed, and why nothing else needed it</h2>
     * Every other kept operation overwrites the incoming side where they contend: a single-reference set writes its
     * target whatever the incoming set wrote, a multi-valued add adds. A reparent cannot, because <em>it names the
     * container it is leaving</em>. After the incoming span moved the child to a third parent, a kept local reparent
     * still says "take it out of {@code old}" — and the child is no longer there. Applying it is a no-op, so the
     * accepted local side silently loses and the child stays where the rejected side put it. That is a graded
     * decision whose resolution does not happen: strictly worse than the ungraded gap it replaced, because a human
     * was asked and their answer was dropped.
     *
     * <h2>Why the incoming span, and not a scan of the workspace</h2>
     * "Where is the child now" is answerable by scanning every reference list for it, and that answer would be
     * wrong: a plain, non-containment reference to the child is indistinguishable from the list that holds it, and
     * this class has no {@code ContainmentPolicy} to tell them apart. The incoming span is <b>exact</b> — an
     * incoming {@link ReparentOperation} says precisely where it put the child, by construction. When the incoming
     * span contains no reparent of this child, nothing is rewritten and the operation keeps the tolerance every
     * other operation has for landing on a state that moved on.
     *
     * <p>The rewritten operation is the merged package's record of the move, so the committed version reads
     * {@code theirs → mine} rather than {@code old → mine}: well formed against head, and cleanly invertible, which
     * is the same property {@link MergeRerecord} exists to keep. Only the old end is rewritten; where the local
     * side wanted the child to go is the decision, and is never touched.
     *
     * <p>An incoming reparent that {@link ReparentOperation#agreesWith agrees} with the local one is left alone: the
     * two sides chose the same destination, the detector graded no conflict, and rebasing would rewrite a
     * rerecord-to-no-op into an operation that moves the child out of the place both sides just agreed on.
     */
    private static AbstractOperation rebaseOntoIncomingReparent(AbstractOperation op,
                                                                Map<ModelElementId, ReparentOperation> moved) {
        if (moved.isEmpty()) {
            return op;
        }
        if (op instanceof CompositeOperation composite) {
            List<AbstractOperation> subs = new ArrayList<>(composite.subOperations().size());
            for (AbstractOperation sub : composite.subOperations()) {
                subs.add(rebaseOntoIncomingReparent(sub, moved));
            }
            return new CompositeOperation(subs);
        }
        if (!(op instanceof ReparentOperation local)) {
            return op;
        }
        ReparentOperation incoming = moved.get(local.child());
        if (incoming == null || incoming.agreesWith(local)) {
            return op;
        }
        return new ReparentOperation(local.child(), incoming.newParent(), incoming.newFeature(), incoming.newIndex(),
                local.newParent(), local.newFeature(), local.newIndex());
    }

    private static boolean addsToAList(List<AbstractOperation> span, ModelElementId child) {
        for (AbstractOperation op : span) {
            if (op instanceof CompositeOperation composite ? addsToAList(composite.subOperations(), child)
                    : op instanceof MultiReferenceOperation many && many.isAdd() && many.values().contains(child)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Every child an incoming {@link ReparentOperation} moved, mapped to the last operation that moved it —
     * "last" because a span may move one child more than once and only the final destination is where it ended up.
     */
    private static Map<ModelElementId, ReparentOperation> reparentsByChild(List<AbstractOperation> span) {
        Map<ModelElementId, ReparentOperation> moved = new LinkedHashMap<>();
        collectReparents(span, moved);
        return moved;
    }

    /** In document order, so a child moved twice maps to the second move rather than whichever nesting won. */
    private static void collectReparents(List<AbstractOperation> span, Map<ModelElementId, ReparentOperation> into) {
        for (AbstractOperation op : span) {
            if (op instanceof CompositeOperation composite) {
                collectReparents(composite.subOperations(), into);
            } else if (op instanceof ReparentOperation r) {
                into.put(r.child(), r);
            }
        }
    }

    /**
     * Drops a kept local operation that edits an element the merge deleted, descending into composites.
     *
     * <p><b>The shape.</b> One actor edits an element; another deletes it. The detector raises a decision, and a
     * policy that keeps the local side leaves an operation whose <em>owner</em> no longer exists. Applying it is
     * already a no-op — there is nothing to apply it to — but carrying it in the package is not: the server's
     * commit validator refuses the whole batch with "operation on unknown element (use before create)", stranding
     * every other edit in it. Dropping the operation is the only sayable outcome; the alternative would be to
     * resurrect an element the merge decided was deleted.
     *
     * <p>This is the same rule as the sibling reconciliations above, applied one step further out: a delete is
     * authoritative across elements, so it is authoritative over edits <em>to</em> the element as well as over
     * references <em>to</em> it. Because the operation was a no-op on the workspace, dropping it preserves
     * {@code workspace == head-after-mergedPending}.
     *
     * <p><b>Only feature operations.</b> A {@link CreateDeleteOperation} brings its own elements, so a create
     * inside the same composite is kept and the element it makes is present for anything that follows it — which
     * is exactly the create-into-a-deleted-parent case: the creation survives as a root and only the link into
     * the vanished parent is dropped.
     *
     * <p>This was reachable long before containment existed, and was masked: the torture generator only ever
     * edits <em>stable seed</em> elements, which are never deleted, so no run ever produced an edit whose owner a
     * concurrent actor could remove. Giving a deletable element children was the first workload that did.
     */
    private static AbstractOperation dropEditsOfAbsentOwners(AbstractOperation op, Live live) {
        if (op instanceof CompositeOperation composite) {
            List<AbstractOperation> kept = new ArrayList<>();
            for (AbstractOperation sub : composite.subOperations()) {
                AbstractOperation keptSub = dropEditsOfAbsentOwners(sub, live); // in order: a create here is
                if (keptSub != null) {                                          // visible to the sub-ops after it
                    kept.add(keptSub);
                }
            }
            return kept.isEmpty() ? null : new CompositeOperation(kept);
        }
        if (op instanceof CreateDeleteOperation cd) {
            List<ModelElement> there = new ArrayList<>();
            for (ModelElement element : cd.elements()) {
                if (!cd.isDelete()) {
                    live.add(element.id());
                } else if (live.contains(element.id())) {
                    live.remove(element.id());
                    there.add(element);
                }
            }
            if (!cd.isDelete() || there.size() == cd.elements().size()) {
                return op;
            }
            // A delete of what is not there: the edit that created it was rejected and this one was not. It removed
            // nothing here, and the server refuses a delete that names an element it does not have.
            return there.isEmpty() ? null : new CreateDeleteOperation(there, true);
        }
        if (op instanceof FeatureOperation feature && !live.contains(feature.modelElementId())) {
            return null;
        }
        return op;
    }

    /**
     * The elements present as the kept local operations replay: the state after the incoming span, then each create
     * and delete in the order the replay meets it. Held as the changes on top of that state, not as a list of it.
     */
    private static final class Live {
        private final OverlayProject.Presence start;
        private final Set<ModelElementId> added = new LinkedHashSet<>();
        private final Set<ModelElementId> removed = new LinkedHashSet<>();

        Live(OverlayProject.Presence start) {
            this.start = start;
        }

        void add(ModelElementId id) {
            removed.remove(id);
            added.add(id);
        }

        void remove(ModelElementId id) {
            added.remove(id);
            removed.add(id);
        }

        boolean contains(ModelElementId id) {
            return added.contains(id) || (!removed.contains(id) && start.contains(id));
        }
    }

    /**
     * {@code kept} without the creates of a reserved element the rebased state already holds.
     *
     * <p>Most ids are random, so two actors never create one element. The reserved ones are fixed on purpose
     * ({@link ReservedIds}): the first folder anybody adds to a project creates its structure root, and the first
     * setting its settings root. Two actors who each do that before syncing both create it. Replaying the local
     * create would put a bare root over the incoming one, dropping what it holds, and leave a create in the pending
     * package that the server refuses as a create of an existing element, on every retry. What the local side then
     * did to the element stays: those operations name it, and it is there.
     */
    private static List<AbstractOperation> withoutReservedElementsAlreadyThere(List<AbstractOperation> kept,
                                                                               Project rebased) {
        List<AbstractOperation> out = new ArrayList<>(kept.size());
        for (AbstractOperation op : kept) {
            AbstractOperation stripped = withoutReservedElementsAlreadyThere(op, rebased);
            if (stripped != null) {
                out.add(stripped);
            }
        }
        return out;
    }

    private static AbstractOperation withoutReservedElementsAlreadyThere(AbstractOperation op, Project rebased) {
        if (op instanceof CreateDeleteOperation cd && !cd.isDelete()) {
            List<ModelElement> missing = new ArrayList<>();
            for (ModelElement element : cd.elements()) {
                if (!ReservedIds.isReserved(element.id()) || !rebased.contains(element.id())) {
                    missing.add(element);
                }
            }
            if (missing.isEmpty()) {
                return null;
            }
            return missing.size() == cd.elements().size() ? op : new CreateDeleteOperation(missing, false);
        }
        if (op instanceof CompositeOperation composite) {
            List<AbstractOperation> subs = new ArrayList<>(composite.subOperations().size());
            boolean changed = false;
            for (AbstractOperation sub : composite.subOperations()) {
                AbstractOperation stripped = withoutReservedElementsAlreadyThere(sub, rebased);
                changed |= stripped != sub;
                if (stripped != null) {
                    subs.add(stripped);
                }
            }
            if (!changed) {
                return op;
            }
            return subs.isEmpty() ? null : new CompositeOperation(subs);
        }
        return op;
    }

    /**
     * Drops any delete of an element the incoming span already deleted, descending into composites (a well-behaved
     * delete is recorded as a composite of inbound-reference scrubs plus the delete, so the redundant delete can be
     * nested). Returns the operation unchanged, a composite with the redundant deletes removed, or {@code null} to
     * drop it entirely. The delete already applied as a no-op on the merged workspace (the element was gone), so
     * dropping it from pending keeps workspace == head-after-mergedPending while making the package server-valid.
     */
    private static AbstractOperation stripRedundantDeletes(AbstractOperation op, Set<ModelElementId> deletedByIncoming) {
        if (op instanceof CreateDeleteOperation cd && cd.isDelete()) {
            // Per ELEMENT, not per operation. This tested deletedByIncoming.contains(cd.modelElementId()) — the
            // head — so a delete was dropped only when its FIRST element had already gone. Two actors deleting
            // exactly the same thing were fine; one deleting a subtree while the other deleted a member of it was
            // not: the head survived the test, the whole operation was kept, and the re-commit named a child the
            // incoming span had already removed. `delete of unknown element: child`, and per Canonization's own
            // javadoc that refusal strands every other edit in the batch.
            //
            // Narrowing is sound for the same reason dropping was: every element removed here is one head has
            // already lost, so deleting it again is a no-op there. workspace == head-after-mergedPending holds.
            List<ModelElement> stillPresent = new ArrayList<>();
            for (ModelElement element : cd.elements()) {
                if (!deletedByIncoming.contains(element.id())) {
                    stillPresent.add(element);
                }
            }
            if (stillPresent.isEmpty()) {
                return null;
            }
            return stillPresent.size() == cd.elements().size() ? op : new CreateDeleteOperation(stillPresent, true);
        }
        if (op instanceof CompositeOperation composite) {
            List<AbstractOperation> kept = new ArrayList<>();
            for (AbstractOperation sub : composite.subOperations()) {
                AbstractOperation stripped = stripRedundantDeletes(sub, deletedByIncoming);
                if (stripped != null) {
                    kept.add(stripped);
                }
            }
            return kept.isEmpty() ? null : new CompositeOperation(kept);
        }
        return op;
    }


    /** Groups hard conflicts into decisions (connected components of the conflict graph), stamped with commit times. */
    private List<Decision> buildDecisions(ConflictResult conflicts, List<AbstractOperation> local,
                                          Instant localCommitTime, Instant incomingCommitTime) {
        Set<AbstractOperation> localSet = identitySet();
        localSet.addAll(local);

        Map<AbstractOperation, List<AbstractOperation>> adjacency = new IdentityHashMap<>();
        List<Conflict> hard = conflicts.conflicts().stream()
                .filter(c -> c.severity() == Severity.HARD).collect(java.util.stream.Collectors.toList());
        for (Conflict c : hard) {
            adjacency.computeIfAbsent(c.local(), k -> new ArrayList<>()).add(c.incoming());
            adjacency.computeIfAbsent(c.incoming(), k -> new ArrayList<>()).add(c.local());
        }

        Set<AbstractOperation> visited = identitySet();
        List<Decision> decisions = new ArrayList<>();
        for (Conflict c : hard) {
            for (AbstractOperation seed : List.of(c.local(), c.incoming())) {
                if (!visited.add(seed)) {
                    continue;
                }
                List<AbstractOperation> localOps = new ArrayList<>();
                List<AbstractOperation> incomingOps = new ArrayList<>();
                Deque<AbstractOperation> queue = new ArrayDeque<>();
                queue.add(seed);
                while (!queue.isEmpty()) {
                    AbstractOperation op = queue.poll();
                    (localSet.contains(op) ? localOps : incomingOps).add(op);
                    for (AbstractOperation n : adjacency.getOrDefault(op, List.of())) {
                        if (visited.add(n)) {
                            queue.add(n);
                        }
                    }
                }
                decisions.add(new Decision(localOps, incomingOps, localCommitTime, incomingCommitTime));
            }
        }
        return decisions;
    }

    /**
     * Undoes the local batch on the workspace, last operation first. Exact, because the workspace is always the
     * merge's neutral overlay, which stores an edge as an id whether or not its target is there. On a live model it
     * was not: an edge to an element the batch had deleted came back as nothing, and the merge carried a neutral
     * shadow of those features to restore them afterwards (design ledger, 2026-12-09). The overlay made that
     * unnecessary, and it went with the in-place merge.
     */
    private static void rewind(List<AbstractOperation> local, Project workspace) {
        for (int i = local.size() - 1; i >= 0; i--) {
            local.get(i).reverse().apply(workspace);
        }
    }

    /**
     * <b>A rejected end of a bidirectional edit takes the other ends of that edit with it</b>, so head never keeps half
     * a pair.
     *
     * <p>The recorder writes one edit to an {@code eOpposite} pair as an operation per end that moved, and the detector
     * grades each on its own slot. When the incoming side wins one of them, the others used to stay: the replica set
     * {@code p0.left = p3}, the other user had made {@code p3.right = p4}, prefer-incoming rejected the local
     * {@code p3.right = p0} and kept the local {@code p0.left = p3}, and head held {@code p0.left = p3} against
     * {@code p3.right = p4} (design ledger, 2026-12-09). Two local operations are ends of one edit when each names the
     * other's element as a value and one writes the other's opposite feature; the closure runs to a fixpoint because an
     * edit that takes a target from a previous partner has three ends, joined in a chain.
     *
     * <p>Only top-level reference operations are joined. A composite or a move is left to the rules it had: a move
     * changes no opposite end, and a composite is the recorder's undo, which carries its own pairs.
     */
    private static void closeRejectionOverPairs(Set<AbstractOperation> rejected, List<AbstractOperation> local) {
        boolean changed = true;
        while (changed) {
            changed = false;
            for (AbstractOperation op : local) {
                if (rejected.contains(op) || !isPairEnd(op)) {
                    continue;
                }
                for (AbstractOperation r : new ArrayList<>(rejected)) {
                    if (isPairEnd(r) && endsOfOneEdit((ReferenceOperation) op, (ReferenceOperation) r)) {
                        rejected.add(op);
                        changed = true;
                        break;
                    }
                }
            }
        }
    }

    private static boolean isPairEnd(AbstractOperation op) {
        return op instanceof ReferenceOperation ref && ref.bidirectional() && ref.oppositeFeature() != null
                && !(op instanceof MReferenceMoveOperation);
    }

    private static boolean endsOfOneEdit(ReferenceOperation a, ReferenceOperation b) {
        boolean opposite = b.featureName().equals(a.oppositeFeature()) || a.featureName().equals(b.oppositeFeature());
        return opposite && valuesOf(a).contains(b.modelElementId()) && valuesOf(b).contains(a.modelElementId());
    }

    /** The elements a reference operation names as values: both sides of a set, or the values a list edit moves. */
    private static Set<ModelElementId> valuesOf(ReferenceOperation op) {
        Set<ModelElementId> values = new LinkedHashSet<>();
        if (op instanceof SingleReferenceOperation s) {
            if (s.oldValue() != null) {
                values.add(s.oldValue());
            }
            if (s.newValue() != null) {
                values.add(s.newValue());
            }
        } else if (op instanceof MultiReferenceOperation m) {
            values.addAll(m.values());
        }
        return values;
    }

    /**
     * <b>When a kept local set overwrites what the incoming side put in a bidirectional single slot, the incoming
     * partner is released from its end too</b>; {@code null} when there is nothing to release.
     *
     * <p>The local side wins {@code p3.right}, which the incoming side had set to {@code p4} along with
     * {@code p4.left = p3}. The value need not be the incoming side's: when an earlier local edit that took this slot's
     * partner away is rejected, a later edit recorded against its result finds the base's partner still there
     * (design ledger, 2026-12-09: {@code p5.left} recorded as {@code null → p2} after a rejected take, re-applied as
     * {@code p0 → p2}). Re-applying {@code p3.right = p0} on the neutral model writes that slot only, so head used
     * to keep {@code p4.left = p3} with {@code p3.right = p0}: half a pair, and a live replica, whose model writes both
     * ends, disagreed with it (design ledger, 2026-12-09). The local batch cannot carry that release, because the
     * partner did not exist when the user made the edit; the merge adds it.
     *
     * <p>Asked of the re-recorded set, whose old value is what head holds in the slot: a value the user never saw
     * there and the set does not write. Not of the slot itself, because on a live model an earlier operation of the
     * same edit may already have written it — {@code p0.mentees.add(p1)} sets {@code p1.mentor} as it goes, and the
     * overwritten mentor survives only as that operation's echo. Whether the partner's end is single or a list is read
     * off any operation on that feature in either side's batch; if none writes it, nothing is released, because
     * nothing says which it is.
     * The release goes through the same re-apply as everything else, so on a live model, which has already cleared the
     * end itself, it is kept as an echo with the value head still holds, and dropped if nothing explains it.
     */
    private static AbstractOperation releaseOfAnOverwrittenPartner(AbstractOperation recorded,
                                                                   AbstractOperation applied, Project ws,
                                                                   List<AbstractOperation> incomingApply,
                                                                   List<AbstractOperation> local) {
        if (!(recorded instanceof SingleReferenceOperation s) || !(applied instanceof SingleReferenceOperation r)
                || !r.bidirectional() || r.oppositeFeature() == null) {
            return null;
        }
        ModelElementId held = r.oldValue();
        if (held == null || held.equals(s.oldValue()) || held.equals(r.newValue())) {
            return null;
        }
        ModelElement partner = ws.element(held);
        ReferenceOperation writer = writerOf(incomingApply, r.oppositeFeature());
        if (writer == null) {
            writer = writerOf(local, r.oppositeFeature());
        }
        if (partner == null || writer == null) {
            return null;
        }
        List<ModelElementId> far = partner.references(r.oppositeFeature());
        if (writer instanceof SingleReferenceOperation) {
            if (!far.isEmpty() && !far.get(0).equals(r.modelElementId())) {
                return null; // the partner has moved on already; its end is not ours to clear
            }
            return new SingleReferenceOperation(held, r.oppositeFeature(), true, r.featureName(),
                    r.modelElementId(), null);
        }
        return new MultiReferenceOperation(held, r.oppositeFeature(), true, r.featureName(), false,
                Math.max(far.indexOf(r.modelElementId()), 0), List.of(r.modelElementId()));
    }

    /**
     * A reference operation in {@code span}, composites included, that writes {@code feature} of any element — enough to
     * say whether that feature is single or a list, which is all the release needs and the neutral model cannot say.
     */
    private static ReferenceOperation writerOf(List<AbstractOperation> span, String feature) {
        for (AbstractOperation op : span) {
            ReferenceOperation found = op instanceof CompositeOperation c ? writerOf(c.subOperations(), feature)
                    : op instanceof ReferenceOperation r && r.featureName().equals(feature)
                            && !(op instanceof MReferenceMoveOperation) ? r : null;
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /**
     * A rejected operation drags with it any local operation that requires it (spec §8.4), and any later one that creates
     * again what it deleted: a cut that did not happen has nothing to paste, and the element is where it was.
     */
    private static void closeRejectionUnderRequires(ConflictDetector detector, Set<AbstractOperation> rejected,
                                                    List<AbstractOperation> local) {
        boolean changed = true;
        while (changed) {
            changed = false;
            Set<ModelElementId> stillThere = new LinkedHashSet<>(); // deleted by a rejected operation before this one
            for (AbstractOperation op : local) {
                if (rejected.contains(op)) {
                    stillThere.addAll(DanglingEdges.deletedBy(List.of(op)));
                    continue;
                }
                boolean goes = !stillThere.isEmpty() && createsAny(op, stillThere);
                for (AbstractOperation r : goes ? List.<AbstractOperation>of() : new ArrayList<>(rejected)) {
                    if (op != r && detector.requires(op, r)) {
                        goes = true;
                        break;
                    }
                }
                if (goes) {
                    rejected.add(op);
                    changed = true;
                }
            }
        }
    }

    /**
     * Rejects what a rejected edit had made possible: a later delete of the container it took something out of, and an
     * edit that it had undone, whose own conflict was left out for that. Returns whether there was any.
     */
    private static boolean rejectWhatNoLongerStands(Set<AbstractOperation> rejected, List<AbstractOperation> local,
                                                    SupersededEdits superseded, ContainersToKeep containers) {
        boolean grew = false;
        containers.clear();
        for (AbstractOperation op : local) {
            if (!rejected.contains(op) && (containers.deletedBy(op) || superseded.goesWith(op, rejected))) {
                rejected.add(op);
                grew = true;
            }
            if (rejected.contains(op)) {
                containers.rejected(op);
            }
        }
        return grew;
    }

    /**
     * The containers that rejected edits had emptied. I delete a book, then its shelf, and the book is kept because the
     * other user refers to it: a shelf deleted all the same would leave the book at the top of the model.
     *
     * <p>Only where the model says which features contain. Not for a child that the incoming side moved: that one is
     * where they put it.
     */
    private static final class ContainersToKeep {
        private final ContainmentFacts containment;
        private final Set<ModelElementId> movedByIncoming;
        private final Map<ModelElementId, Set<String>> featuresTakenFrom = new LinkedHashMap<>();

        ContainersToKeep(ContainmentFacts containment, Set<ModelElementId> movedByIncoming) {
            this.containment = containment;
            this.movedByIncoming = movedByIncoming;
        }

        void clear() {
            featuresTakenFrom.clear();
        }

        void rejected(AbstractOperation op) {
            if (op instanceof CompositeOperation composite) {
                composite.subOperations().forEach(this::rejected);
            } else if (op instanceof ReparentOperation move) {
                taken(move.oldParent(), move.oldFeature(), List.of(move.child()));
            } else if (op instanceof MultiReferenceOperation many && !many.isAdd()
                    && !(op instanceof MReferenceMoveOperation)) {
                taken(many.modelElementId(), many.featureName(), many.values());
            } else if (op instanceof SingleReferenceOperation single && single.oldValue() != null) {
                taken(single.modelElementId(), single.featureName(), List.of(single.oldValue()));
            }
        }

        private void taken(ModelElementId container, String feature, List<ModelElementId> children) {
            if (!movedByIncoming.containsAll(children)) {
                featuresTakenFrom.computeIfAbsent(container, k -> new LinkedHashSet<>()).add(feature);
            }
        }

        boolean deletedBy(AbstractOperation op) {
            if (op instanceof CompositeOperation composite) {
                for (AbstractOperation sub : composite.subOperations()) {
                    if (deletedBy(sub)) {
                        return true;
                    }
                }
            } else if (op instanceof CreateDeleteOperation cd && cd.isDelete()) {
                for (ModelElement element : cd.elements()) {
                    for (String feature : featuresTakenFrom.getOrDefault(element.id(), Set.of())) {
                        if (containment.containsThrough(element.type(), feature)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }
    }

    private static boolean createsAny(AbstractOperation op, Set<ModelElementId> ids) {
        if (op instanceof CompositeOperation composite) {
            for (AbstractOperation sub : composite.subOperations()) {
                if (createsAny(sub, ids)) {
                    return true;
                }
            }
        } else if (op instanceof CreateDeleteOperation cd && !cd.isDelete()) {
            for (ModelElement element : cd.elements()) {
                if (ids.contains(element.id())) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether any operation on either side of {@code decision} touches the settings subtree. */
    private static boolean touchesSettings(Decision decision) {
        return Settings.touchesAny(decision.localOperations()) || Settings.touchesAny(decision.incomingOperations());
    }

    /**
     * The project's declared joins as a {@link FeatureJoins}. The four kinds are the client kit's
     * {@code RegisterJoin} values one for one, with the same semantics: the kit is not on the core's classpath, so
     * they are restated here from the core's own {@link JoinSemilattices}, and {@code RegisterJoinTest} and this
     * class's tests pin both to the same behaviour.
     */
    private static FeatureJoins featureJoins(Map<String, String> kinds) {
        FeatureJoins.Builder builder = FeatureJoins.builder();
        kinds.forEach((feature, kind) -> {
            switch (kind) {
                case "MAX" -> builder.join(feature, (Object a, Object b) -> compare(a, b) >= 0 ? a : b);
                case "MIN" -> builder.join(feature, (Object a, Object b) -> compare(a, b) <= 0 ? a : b);
                case "OR" -> builder.join(feature, JoinSemilattices.booleanOr());
                case "AND" -> builder.join(feature, JoinSemilattices.booleanAnd());
                default -> { } // an unknown kind is refused at commit; a reader skips it
            }
        });
        return builder.build();
    }

    @SuppressWarnings("unchecked")
    private static int compare(Object a, Object b) {
        return ((Comparable<Object>) a).compareTo(b); // a MAX/MIN declarer asserts comparable values, as RegisterJoin
    }

    private static Set<AbstractOperation> identitySet() {
        return Collections.newSetFromMap(new IdentityHashMap<>());
    }
}
