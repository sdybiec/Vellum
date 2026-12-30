package com.humanfactor.emf.repository.validation;

import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.FeatureOperation;
import com.humanfactor.emf.repository.operation.IntroducedEdges;
import com.humanfactor.emf.repository.operation.ReparentOperation;
import com.humanfactor.emf.repository.api.ValidationException;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Trust-boundary validation of a client change package before it is appended (spec §14.1).
 * The server never trusts client operations blindly; a package that fails is rejected
 * without any state change.
 *
 * <p>Checks performed against the base state:
 * <ul>
 *   <li><b>Bounded</b> — primitive-operation count within the configured maximum (§14.7).</li>
 *   <li><b>Referential / create-before-use</b> — every operated element exists in the base
 *       state or is created by an earlier operation in the package; a delete targets an
 *       existing element; a create targets an element that does <em>not</em> yet exist.</li>
 *   <li><b>Reference targets</b> — a package may not <em>leave</em> an edge naming an element that neither exists
 *       in the base state nor is created anywhere in the package, through any of the four structures that carry
 *       one. An add whose target is absent is legitimate when the same package also removes that same edge.</li>
 * </ul>
 *
 * <p><b>The target rule was absent until 2026-09-18</b>, and its absence was a design note before it was a fix:
 * this class checked the ids an operation <em>operates on</em> and never the ids it <em>points at</em>, so a
 * create carrying a reference to an id that does not exist was accepted and surfaced afterwards as a soft
 * conflict. That was a coherent position — a dangling reference is a condition of a state, like a containment
 * cycle — and it was changed deliberately rather than discovered. See
 * <a href="../../../../../../../../docs/design/dangling-references.md">the design note</a>.
 *
 * <p><b>"Anywhere in the package" is the correction the first version of this rule needed</b>, and it is not a
 * softening. Written as a forward walk it refused the sample tour's own share: the EMF notification recorder
 * emits a containment add <em>before</em> the create for the element added, and that is well-formed, because
 * {@code MultiReferenceOperation.apply} puts an id into a list and asks nothing about it. A forward walk over
 * targets would not have been a stricter trust boundary — it would have been a new ordering contract, invented
 * here and imposed on every recorder at once.
 *
 * <p><b>What it does not catch, said plainly.</b> It refuses a package that <em>introduces</em> an edge to an
 * element that will not exist; it does not refuse one that <em>creates</em> a dangling edge by deleting
 * something another element still points at. Catching that needs a check over the resulting state — the shape
 * {@code enforceConformance} uses, on a throwaway copy — and putting it on every commit is a cost decision
 * nobody has taken. It is also the case already repaired elsewhere: the client's delete scrubs inbound edges
 * first, and {@code Merger} scrubs what a merge orphans.
 *
 * <p>The three existence rules are one rule stated three times, and the create half was missing until
 * 2026-09-16 — the branch was an unconditional registration, so a create of an element already in the base
 * state passed. What that admitted is a package the server cannot represent: two creates for one id, each
 * carrying its own containment, both surviving into the accepted history. It is the kind of gap a reader
 * skips over because the neighbouring rule reads as complete.</p>
 * (Metamodel-type validity is checked by the EMF-bound validator in production.)
 */
public final class CommitValidator {

    private final int maxOperations;

    public CommitValidator() {
        this(100_000);
    }

    public CommitValidator(int maxOperations) {
        this.maxOperations = maxOperations;
    }

    /**
     * The structural trust boundary of §14.1, for a caller that holds the base state.
     *
     * <p><b>A convenience over {@link #validate(Set, ChangePackage)}, and the expensive one.</b> This method
     * reads exactly one thing from the project it is given — the set of ids in it — and every other byte of that
     * project was paid for by whoever materialised it. On the commit path that was a blob decode and a deep copy
     * at a measured 2,303 bytes per element, against the 54 this needs, which is why {@code RepositoryService}
     * no longer calls this one. It stays because a test or a tool that already has a project in hand should not
     * have to build a set to ask this question, and because "ids are all it wants" is easier to believe when
     * both forms sit next to each other.
     */
    public void validate(Project baseState, ChangePackage changePackage) {
        Set<ModelElementId> baseIds = new HashSet<>();
        for (ModelElementId id : baseState.elementIds()) {
            baseIds.add(id);
        }
        validate(baseIds, changePackage);
    }

    /**
     * The structural trust boundary of §14.1, over the ids present in the base.
     *
     * <p>{@code baseIds} is <b>read, never mutated</b> — the walk below needs a working set it can add creates
     * to and remove deletes from, and it gets a copy. That copy is the whole of this method's cost in the base's
     * size (54 bytes per element, measured), and it is deliberately not optimised away: the walk's mutation of
     * its working set is how the three existence rules are expressed, and rewriting it to track a delta instead
     * would be restructuring a trust boundary to save a pass over a hash set.
     *
     * @param baseIds every element id in the state this package is to be applied to. The caller keeps ownership
     */
    public void validate(Set<ModelElementId> baseIds, ChangePackage changePackage) {
        Set<ModelElementId> present = new HashSet<>(baseIds);
        int[] count = {0};
        walk(changePackage.operations(), present, createdAnywhereIn(changePackage.operations()),
                removedAnywhereIn(changePackage.operations()), count);
        if (count[0] > maxOperations) {
            throw new ValidationException("change package too large: "
                    + count[0] + " operations (max " + maxOperations + ")");
        }
    }

    /**
     * Every id the package creates, wherever it creates it.
     *
     * <h2>Why the target rule is not a forward walk, when the subject rule is</h2>
     * A recorder may emit the link before the element it links to. The EMF notification recorder does exactly
     * that for a containment add — {@code lib.books} gains the id, and the create for the book follows — and
     * it is well-formed, because {@code MultiReferenceOperation.apply} puts an id into a list and asks nothing
     * about it. Nothing in this system ever required creates to come first, so a forward walk over targets
     * would not be a stricter trust boundary; it would be a new ordering contract, imposed on every recorder
     * at once, and the first thing it refused was the sample tour's own share.
     *
     * <p>The subject rule stays a forward walk because it is a different claim: an operation that writes an
     * element the package has not created yet is one whose effect depends on order, and that one really does
     * have to be sequenced.
     */
    private static Set<ModelElementId> createdAnywhereIn(List<AbstractOperation> ops) {
        Set<ModelElementId> created = new HashSet<>();
        collectCreates(ops, created);
        return created;
    }

    private static void collectCreates(List<AbstractOperation> ops, Set<ModelElementId> created) {
        for (AbstractOperation op : ops) {
            if (op instanceof CompositeOperation c) {
                collectCreates(c.subOperations(), created);
            } else if (op instanceof CreateDeleteOperation cd && !cd.isDelete()) {
                for (ModelElement element : cd.elements()) {
                    created.add(element.id());
                }
            }
        }
    }

    /**
     * Every edge the package <b>removes</b>, as owner-feature-target triples.
     *
     * <h2>Why an add of a dead target can still be legitimate</h2>
     * A merge does not repair a dangling edge by dropping the operation that made it. It keeps the operation
     * and appends a compensating removal — {@code Merger}'s phase 2b says so in as many words, that the merged
     * pending is a "server-valid, dangling-free package". So a rebased package legitimately contains
     * {@code add b19.editor -> victim} followed by {@code remove b19.editor -> victim}, where {@code victim}
     * was deleted by the commit this package rebased onto.
     *
     * <p>The contract is therefore about the package's <b>net</b> effect, not about each operation read alone,
     * and a rule that reads operations alone contradicts an invariant the merge already maintains. Found by the
     * contention torture harness, which is the only thing here that produces a real concurrent delete against a
     * pending add.
     */
    private static Set<String> removedAnywhereIn(List<AbstractOperation> ops) {
        Set<String> removed = new HashSet<>();
        collectRemovedEdges(ops, removed);
        return removed;
    }

    private static void collectRemovedEdges(List<AbstractOperation> ops, Set<String> removed) {
        for (AbstractOperation op : ops) {
            if (op instanceof CompositeOperation c) {
                collectRemovedEdges(c.subOperations(), removed);
            } else if (op instanceof FeatureOperation fo) {
                for (IntroducedEdges.Edge edge : IntroducedEdges.removedBy(op)) {
                    removed.add(edgeKey(fo.modelElementId(), edge));
                }
            } else if (op instanceof CreateDeleteOperation cd && cd.isDelete()) {
                // Pasted and deleted again in one package: its edges go with it.
                for (ModelElement element : cd.elements()) {
                    for (IntroducedEdges.Edge edge : IntroducedEdges.of(element)) {
                        removed.add(edgeKey(element.id(), edge));
                    }
                }
            }
        }
    }

    private static String edgeKey(ModelElementId owner, IntroducedEdges.Edge edge) {
        return owner + "\u0000" + edge.feature() + "\u0000" + edge.target();
    }

    private void walk(List<AbstractOperation> ops, Set<ModelElementId> present,
                      Set<ModelElementId> createdAnywhere, Set<String> removedAnywhere, int[] count) {
        for (AbstractOperation op : ops) {
            if (op instanceof CompositeOperation c) {
                walk(c.subOperations(), present, createdAnywhere, removedAnywhere, count);
                continue;
            }
            count[0]++;
            if (op instanceof CreateDeleteOperation cd) {
                // EVERY element, not cd.modelElementId(). That accessor answers with elements.get(0) — the right
                // contract for a method returning one id, and wrong here, because `apply` adds or removes the
                // whole list. Reading the head alone made this trust boundary wrong in both directions: a
                // subtree delete left its children in `present`, so a later operation on one of them was
                // ACCEPTED after the element was gone; and a subtree create registered only the head, so a
                // legitimate edit of a freshly created child was REJECTED as use-before-create.
                //
                // Not hypothetical: JsonLdEditor builds both shapes from collectOwnedSubtree, and WireCodec and
                // BinaryVersionCodec both decode element lists, so one also arrives from any client that sends
                // one. Guarded by SubtreeOpsThroughEveryReaderTest, which found this and three siblings.
                for (ModelElement element : cd.elements()) {
                    ModelElementId id = element.id();
                    if (cd.isDelete()) {
                        if (!present.contains(id)) {
                            throw new ValidationException("delete of unknown element: " + id);
                        }
                        present.remove(id);
                    } else if (!present.add(id)) {
                        // The mirror of the rule above, and it was missing: this branch was an unconditional
                        // add, so a create naming an element the base state already holds was ACCEPTED. The
                        // asymmetry is easy to miss precisely because the delete side reads as thorough.
                        //
                        // What it costs is not an error the client sees; it is a second element that is
                        // supposed to be one. The accepted history then contains two creates for one id, and
                        // whatever containment each carried both survive — a power-cut soak reached exactly
                        // this and the head came out holding one element in two containers, which reads as a
                        // merge defect and is not one. Rejecting here turns an unrepresentable state into a
                        // refused commit, which is what a trust boundary is for.
                        //
                        // Set.add answers the question and performs the registration in one step, so the
                        // check cannot drift out of step with what it guards.
                        throw new ValidationException("create of existing element: " + id);
                    }
                }
                if (!cd.isDelete()) {
                    // A second pass, after every element of this operation is registered, so a subtree whose
                    // members reference one another is not refused for naming a sibling the first pass had not
                    // reached yet.
                    for (ModelElement element : cd.elements()) {
                        requireTargetsPresent(present, createdAnywhere, removedAnywhere, element.id(),
                                IntroducedEdges.of(element));
                    }
                }
            } else if (op instanceof FeatureOperation fo) {
                requirePresent(present, fo.modelElementId());
                requireTargetsPresent(present, createdAnywhere, removedAnywhere, fo.modelElementId(),
                        IntroducedEdges.of(op));
                if (op instanceof ReparentOperation r) {
                    // modelElementId() is the CHILD for this operation — its pairing key, not the element it
                    // writes. The elements it writes are the two parents, and reading the key alone let a
                    // reparent naming a parent that does not exist through the boundary. Fourth independent copy
                    // of "what ids does this operation name" to need teaching about it, after
                    // FineGrainedConflictStrategy.referencedIds, ReservationContributors.uses and
                    // involvedModelElements().
                    //
                    // The old parent as well as the new one: a reparent out of an element that is not there is
                    // as much a use-before-create as one into it, and ReparentOperation.apply reads both.
                    requirePresent(present, r.oldParent());
                    requirePresent(present, r.newParent());
                }
            }
        }
    }

    /** One message for the one rule; the id it names says which element was missing. */
    private static void requirePresent(Set<ModelElementId> present, ModelElementId id) {
        if (!present.contains(id)) {
            throw new ValidationException("operation on unknown element (use before create): " + id);
        }
    }

    /**
     * The same existence rule, applied to the ids a change makes the model <b>point at</b> rather than the ids it
     * operates on.
     *
     * <p>Only edges being <em>added</em> reach here — {@link IntroducedEdges} drops removals and reorders — and
     * that is the property the whole rule rests on. A merge repairs a dangling edge by removing it, and the
     * removal names an element that is already gone; counting it would refuse the repair and leave the only
     * mechanism that fixes this condition unable to commit its fix.
     */
    private static void requireTargetsPresent(Set<ModelElementId> present, Set<ModelElementId> createdAnywhere,
                                              Set<String> removedAnywhere, ModelElementId owner,
                                              List<IntroducedEdges.Edge> edges) {
        for (IntroducedEdges.Edge edge : edges) {
            if (edge.target() != null
                    && !present.contains(edge.target()) && !createdAnywhere.contains(edge.target())
                    && !removedAnywhere.contains(edgeKey(owner, edge))) {
                throw new ValidationException("reference to unknown element: " + owner + "." + edge.feature()
                        + " -> " + edge.target() + " (" + edge.via() + ")");
            }
        }
    }
}
