package com.humanfactor.emf.repository.client.workspace;

import com.humanfactor.emf.repository.conflict.Conflict;
import com.humanfactor.emf.repository.conflict.ConflictDetector;
import com.humanfactor.emf.repository.conflict.FeatureConflictPolicy;
import com.humanfactor.emf.repository.conflict.FineGrainedConflictStrategy;
import com.humanfactor.emf.repository.conflict.ReservationContributor;
import com.humanfactor.emf.repository.integrity.ContainmentAcyclicConstraint;
import com.humanfactor.emf.repository.integrity.IntegrityChecker;
import com.humanfactor.emf.repository.integrity.IntegrityViolation;
import com.humanfactor.emf.repository.integrity.ReferentialIntegrityConstraint;
import com.humanfactor.emf.repository.integrity.SiblingUniquenessConstraint;
import com.humanfactor.emf.repository.integrity.SingleContainerConstraint;
import com.humanfactor.emf.repository.merge.Decision;
import com.humanfactor.emf.repository.merge.HeadlessMergePolicy;
import com.humanfactor.emf.repository.merge.MergeResult;
import com.humanfactor.emf.repository.merge.Merger;
import com.humanfactor.emf.repository.merge.PreferLocalPolicy;
import com.humanfactor.emf.repository.model.ContainmentPolicy;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.OverlayProject;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Surfaces incoming-vs-local conflicts for a project space (spec §8.2–8.5). Pure over
 * {@code (current, local, incoming)}: it builds the unified inbox, renders a Decision semantically,
 * discloses the requires-cascade blast radius, and previews a merge on a copy — never mutating the
 * caller's project.
 *
 * <h2>The containment invariants, and why they are opt-in rather than default</h2>
 * {@code single-container} and {@code containment-acyclic} are exactly the soft-warning shape this class exists
 * for: two actors reparenting one element into two parents each record a well-formed operation on a
 * <em>different</em> owner, so the pairwise detector never pairs them and the merge grades zero decisions. Nothing
 * in the hard-conflict path can see it; a check over the merged state can. They are installed by
 * {@link #withContainment(ContainmentPolicy)} and are absent from the no-arg surface.
 *
 * <p>That split is deliberate and predates this method. A {@link ContainmentPolicy} says which feature <b>names</b>
 * hold containment, and it has to come from the metamodel — under {@link ContainmentPolicy#defaults()} no feature
 * is containment, so both constraints walk no edges and can report nothing. Adding them to the no-arg checker
 * would put two controls on the default path that are reached on every inbox and check nothing, which is the
 * §2.3 shape from this repository's own readiness audit and the reason {@code KeyedUniquenessConstraint} is
 * likewise absent here. So the seam takes a policy rather than a flag: a caller that has a metamodel installs
 * live constraints, and a caller that does not gets no theatre.
 */
public final class ConflictSurface {

    private final ConflictDetector detector;
    private final ContainmentPolicy containment;
    private final Set<String> opposites;
    private final IntegrityChecker integrity;
    private final List<ReservationContributor> reservations;

    public ConflictSurface() {
        this(null, Set.of(), List.of());
    }

    private ConflictSurface(ContainmentPolicy containment, Set<String> opposites,
                            List<ReservationContributor> reservations) {
        this.containment = containment;
        this.opposites = Set.copyOf(opposites);
        this.detector = new ConflictDetector(
                new FineGrainedConflictStrategy(FeatureConflictPolicy.defaults(), this.opposites))
                .withReservations(reservations.toArray(new ReservationContributor[0]));
        this.reservations = reservations;
        this.integrity = new IntegrityChecker(new SiblingUniquenessConstraint(), new ReferentialIntegrityConstraint());
        if (containment != null) {
            // Built here rather than by mutating a shared checker: IntegrityChecker.add mutates in place, so a
            // `with`-copy that reused one would retrofit the containment constraints onto the surface it copied.
            integrity.add(new SingleContainerConstraint(containment))
                    .add(new ContainmentAcyclicConstraint(containment));
        }
    }

    /**
     * A copy of this surface whose inbox also reports {@code single-container} and {@code containment-acyclic}
     * over the merged state, against {@code containment}.
     *
     * <p>Copying rather than mutating, so a surface handed to one caller cannot acquire constraints from another.
     * Passing {@link ContainmentPolicy#defaults()} is legal and inert — the constraints are installed and walk no
     * edges — which is a caller's explicit choice rather than a default nobody asked for.
     *
     * @param containment which feature names hold containment; from the metamodel, e.g.
     *                    {@code EcoreContainmentPolicy.of(ePackages)}
     */
    public ConflictSurface withContainment(ContainmentPolicy containment) {
        return new ConflictSurface(Objects.requireNonNull(containment, "containment"), opposites, reservations);
    }

    /**
     * A copy of this surface whose inbox also raises the <b>bidirectional opposite-endpoint</b> conflict for the
     * reference features named in {@code singleValuedOpposites} (spec §8.5).
     *
     * <p>{@code A.ref = B} implies {@code B.opposite = A}. When that opposite is single-valued, two actors
     * forcing it to different owners contradict — and <b>neither operation names the contradiction</b>, so no
     * amount of looking at the two operations' own subjects finds it. That is the same shape as the containment
     * invariants above and is installed the same way, for the same reason: the set has to come from a metamodel,
     * so a default would be a control on every path that checks nothing.
     *
     * <p>Composes with {@link #withContainment}: each copy carries the other's configuration, so the order they
     * are applied in does not matter.
     *
     * @param singleValuedOpposites reference feature names that are single-valued across the metamodel; for EMF,
     *                              {@code EmfModelMapper.singleValuedReferenceFeatures(ePackages)} — or, through
     *                              the kit, {@code MetamodelBinding.singleValuedOpposites()}
     */
    public ConflictSurface withOpposites(Set<String> singleValuedOpposites) {
        return new ConflictSurface(containment,
                Objects.requireNonNull(singleValuedOpposites, "singleValuedOpposites"), reservations);
    }

    /**
     * A copy of this surface whose inbox and previews also grade by an application's own conflict rules
     * ({@link ConflictDetector#withReservations}). Pass the rules the sync was given with
     * {@code SynchronizationController.withReservations}, or the inbox and the merge disagree. Rules already added are
     * kept.
     */
    public ConflictSurface withReservations(ReservationContributor... rules) {
        List<ReservationContributor> next = new ArrayList<>(reservations);
        next.addAll(List.of(rules));
        return new ConflictSurface(containment, opposites, List.copyOf(next));
    }

    /** The single-valued opposite feature names installed on this surface; empty when the overlay is off. */
    public Set<String> opposites() {
        return opposites;
    }

    /** The containment policy installed on this surface, or empty when the invariants are not being checked. */
    public Optional<ContainmentPolicy> containment() {
        return Optional.ofNullable(containment);
    }

    /** The unified inbox (§8.2): blocking hard Decisions + non-blocking soft warnings (op + integrity). */
    public ConflictInbox inbox(Project current, List<AbstractOperation> local, List<AbstractOperation> incoming) {
        // On an overlay and not a copy: a live model's copy is neutral, so a merge of it no longer knows which features
        // contain or have keys, and the inbox would come back without the decision the sync has just stopped for.
        Project merged = new OverlayProject(current);
        MergeResult speculative = new Merger(detector).merge(merged, local, incoming, new PreferLocalPolicy());

        List<String> soft = new ArrayList<>();
        for (Conflict c : detector.detect(incoming, local).softConflicts()) {
            soft.add("op-conflict (soft): " + describe(c.local(), current) + " vs " + describe(c.incoming(), current));
        }
        for (IntegrityViolation v : integrity.check(merged)) {
            soft.add("integrity: " + v.message());
        }
        return new ConflictInbox(speculative.decisions(), soft);
    }

    /** Semantic rendering of a Decision (§8.3): element ids resolved to names/values. */
    public String render(Decision decision, Project project) {
        return "yours [" + join(decision.localOperations(), project)
                + "] vs incoming [" + join(decision.incomingOperations(), project) + "]";
    }

    /**
     * The requires-cascade blast radius (§8.4): the local operations that would <em>also</em> be
     * dropped if this Decision's local side is rejected (i.e. the incoming side is taken).
     */
    public Set<AbstractOperation> localBlastRadius(Decision decision, List<AbstractOperation> local) {
        Set<AbstractOperation> rejected = Collections.newSetFromMap(new IdentityHashMap<>());
        rejected.addAll(decision.localOperations());
        Set<AbstractOperation> dropped = new LinkedHashSet<>();
        for (AbstractOperation op : local) {
            // a local op is dropped if it IS rejected, or if it (transitively) requires a rejected op
            if (rejected.contains(op) || detector.requiresClosure(op, local).stream().anyMatch(rejected::contains)) {
                dropped.add(op);
            }
        }
        return dropped;
    }

    /** Speculative merge preview (§8.5): runs on an overlay, so nothing in {@code current} changes. */
    public MergePreview preview(Project current, List<AbstractOperation> local,
                                List<AbstractOperation> incoming, HeadlessMergePolicy policy) {
        Project scratch = new OverlayProject(current); // as in inbox: a copy would forget the metamodel
        MergeResult result = new Merger(detector).merge(scratch, local, incoming, policy);
        return new MergePreview(result.status(), result.decisions(), result.mergedPending());
    }

    // ---- rendering ----

    private String join(List<AbstractOperation> ops, Project project) {
        return ops.stream().map(o -> describe(o, project)).collect(Collectors.joining("; "));
    }

    private String describe(AbstractOperation op, Project project) {
        ModelElementId id = op.modelElementId();
        String label = id != null && project.contains(id) && project.element(id).getAttribute("name") != null
                ? project.element(id).getAttribute("name").toString()
                : (id == null ? "?" : id.value());
        if (op instanceof AttributeOperation a) {
            return label + "." + a.featureName() + "=" + a.newValue();
        }
        return op.getClass().getSimpleName() + "(" + label + ")";
    }
}
