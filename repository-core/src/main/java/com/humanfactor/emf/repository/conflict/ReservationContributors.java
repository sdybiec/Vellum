package com.humanfactor.emf.repository.conflict;

import com.humanfactor.emf.repository.model.MapValue;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.FeatureOperation;
import com.humanfactor.emf.repository.operation.FeatureMapOperation;
import com.humanfactor.emf.repository.operation.MAttributeMoveOperation;
import com.humanfactor.emf.repository.operation.MapOperation;
import com.humanfactor.emf.repository.operation.MReferenceMoveOperation;
import com.humanfactor.emf.repository.operation.MultiAttributeOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import com.humanfactor.emf.repository.operation.ReparentOperation;
import com.humanfactor.emf.repository.operation.SingleReferenceOperation;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The built-in {@link ReservationContributor}s — the existing conflict dimensions expressed as the open
 * vocabulary. {@link #standard} is the set that reproduces the pairwise {@link FineGrainedConflictStrategy}
 * exactly (verified by {@link ReservationConflictDetector}'s oracle); {@link #opposites} and {@link #containers}
 * are opt-in extras added through {@code withOpposites}/{@code withContainers}.
 */
final class ReservationContributors {

    private ReservationContributors() {
    }

    /** The default vocabulary: existence, single slots, multi-references/attributes, keyed uniqueness, map entries. */
    static List<ReservationContributor> standard(FeatureConflictPolicy policy) {
        return List.of(existence(), slots(), multiReferences(policy), keyedUniqueness(policy), mapKeys(),
                multiAttributes(policy));
    }

    /** Many-valued attribute edits (spec §8.5): the datatype analogue of {@link #multiReferences}. */
    static ReservationContributor multiAttributes(FeatureConflictPolicy policy) {
        return (primitives, sink) -> {
            for (AbstractOperation p : primitives) {
                if (p instanceof MultiAttributeOperation m) {
                    sink.add(new Reservations.MultiAttribute(m.modelElementId(), m.featureName(),
                            attrKind(m), attrValues(m), policy.isOrdered(m.featureName())));
                }
            }
        };
    }

    private static Reservations.RefKind attrKind(MultiAttributeOperation m) {
        if (m instanceof MAttributeMoveOperation) {
            return Reservations.RefKind.MOVE;
        }
        return m.isAdd() ? Reservations.RefKind.ADD : Reservations.RefKind.REMOVE;
    }

    private static Set<Object> attrValues(MultiAttributeOperation m) {
        return m instanceof MAttributeMoveOperation mv
                ? java.util.Collections.singleton(mv.value())
                : new HashSet<>(m.values());
    }

    /** Map-entry slots (spec §8.4, EMap): a put/remove reserves its {@code (element, feature, key)}. */
    static ReservationContributor mapKeys() {
        return (primitives, sink) -> {
            for (AbstractOperation p : primitives) {
                if (p instanceof MapOperation mp) {
                    sink.add(new Reservations.MapKey(mp.modelElementId(), mp.featureName(), mp.key(), mp.newValue()));
                }
            }
        };
    }

    /** Delete-vs-use (spec §8.4): a delete reserves the element's existence; every op reserves what it uses. */
    static ReservationContributor existence() {
        return (primitives, sink) -> {
            for (AbstractOperation p : primitives) {
                if (p instanceof CreateDeleteOperation cd && cd.isDelete()) {
                    // One reservation per element the delete removes, not one for cd.modelElementId(). The
                    // accessor answers with elements.get(0), so a subtree delete used to reserve existence for
                    // its head and leave every child unreserved — the same head-only defect the fine-grained
                    // strategy had, in the other vocabulary, so the two engines agreed by being wrong together.
                    for (ModelElement removed : cd.elements()) {
                        sink.add(new Reservations.Existence(removed.id(), Reservations.ExistenceRole.DELETE));
                    }
                }
                for (ModelElementId used : uses(p)) {
                    sink.add(new Reservations.Existence(used, Reservations.ExistenceRole.USE));
                }
            }
        };
    }

    /**
     * Single-valued attribute/reference slots (spec §8.4), and a reparent's destination.
     *
     * <h2>Why a reparent is a slot</h2>
     * A child has exactly one container, so "where this child is going" is a single-valued cell keyed on the
     * child — which is precisely the pairing {@link ReparentOperation} narrows {@code modelElementId()} to.
     * {@link Reservations.Slot} then reproduces {@link FineGrainedConflictStrategy}'s rule for two reparents
     * without restating it: same key and equal value is {@code NONE}, same key and different value is
     * {@code HARD}, which is exactly {@code agreesWith} and its negation.
     *
     * <p>The value is the <b>pair</b> {@code (newParent, newFeature)}, not the parent alone: two reparents that
     * send one child to the same element but into different containment features disagree just as much as two
     * that send it to different elements, and {@code agreesWith} compares both.
     *
     * <p>Without this the vocabulary was silent on reparents while the pairwise strategy graded them, so the two
     * detectors disagreed and this class's own claim — that {@link #standard} reproduces the pairwise strategy
     * exactly — was false. {@code ConvergenceOracle.assertDetectorSelfAgreement} compares them on every accepted
     * pair and never caught it, because the torture generator only ever reparents an actor's own creations
     * between its own parents: two actors cannot move the same child, so the disagreeing pair is unreachable
     * from that workload. Pinned directly instead, by {@code ReparentGradingAgreesAcrossDetectorsTest}.
     */
    static ReservationContributor slots() {
        return (primitives, sink) -> {
            for (AbstractOperation p : primitives) {
                if (p instanceof ReparentOperation r) { // before FeatureOperation kin — it is none of the others
                    sink.add(new Reservations.Slot(r.child(), r.oldFeature(), ReparentOperation.class,
                            List.of(r.newParent(), r.newFeature())));
                } else if (p instanceof AttributeOperation a) {
                    sink.add(new Reservations.Slot(a.modelElementId(), a.featureName(),
                            AttributeOperation.class, a.newValue()));
                } else if (p instanceof SingleReferenceOperation s) {
                    sink.add(new Reservations.Slot(s.modelElementId(), s.featureName(),
                            SingleReferenceOperation.class, s.newValue()));
                }
            }
        };
    }

    /** Multi-valued reference edits (spec §8.5), carrying the feature's orderedness for the order-relax rule. */
    static ReservationContributor multiReferences(FeatureConflictPolicy policy) {
        return (primitives, sink) -> {
            for (AbstractOperation p : primitives) {
                if (p instanceof MultiReferenceOperation m) {
                    sink.add(new Reservations.MultiReference(m.modelElementId(), m.featureName(),
                            kind(m), targets(m), policy.isOrdered(m.featureName())));
                }
            }
        };
    }

    /** Keyed uniqueness (spec §8.5): the key is read from the added element's create in the same operation. */
    static ReservationContributor keyedUniqueness(FeatureConflictPolicy policy) {
        return (primitives, sink) -> {
            Map<ModelElementId, ModelElement> createdHere = new HashMap<>();
            for (AbstractOperation p : primitives) {
                if (p instanceof CreateDeleteOperation cd && !cd.isDelete()) {
                    for (ModelElement e : cd.elements()) {
                        createdHere.put(e.id(), e);
                    }
                }
            }
            for (AbstractOperation p : primitives) {
                if (!(p instanceof MultiReferenceOperation m) || !m.isAdd() || p instanceof MReferenceMoveOperation) {
                    continue;
                }
                Optional<String> keyAttribute = policy.uniqueKey(m.featureName());
                if (keyAttribute.isEmpty()) {
                    continue;
                }
                for (ModelElementId value : m.values()) {
                    ModelElement created = createdHere.get(value);
                    Object key = created == null ? null : created.getAttribute(keyAttribute.get());
                    if (key != null) { // an unset key is a missing key, not a shared one
                        sink.add(new Reservations.KeyUniqueness(m.featureName(), key, value));
                    }
                }
            }
        };
    }

    /** Bidirectional opposite endpoints (spec §8.5), opt-in, for the reference names declared single-valued. */
    static ReservationContributor opposites(Set<String> singleValuedOpposites) {
        return (primitives, sink) -> {
            for (OppositeReservations.Claim c : OppositeReservations.claims(primitives, singleValuedOpposites)) {
                sink.add(new Reservations.Opposite(c.target(), c.feature(), c.owner()));
            }
        };
    }

    /**
     * Containment slots (spec §8.5), opt-in: attaching a child to a containment feature claims its container.
     *
     * <p>A {@link ReparentOperation} is an attach and claims {@code newParent}. It used to claim nothing, because
     * this matched only {@code MultiReferenceOperation} — so with containment enabled, a reparent and a
     * contained-create of the same child raised no container claim against one another, which is the exact
     * dimension this contributor exists for. The old parent is deliberately not claimed: a container reservation
     * says where a child <em>ends up</em>, and the detach is not a competing answer to that question.
     */
    static ReservationContributor containers(Set<String> containmentFeatures) {
        return (primitives, sink) -> {
            for (AbstractOperation p : primitives) {
                if (p instanceof ReparentOperation r) {
                    if (containmentFeatures.contains(r.newFeature())) {
                        sink.add(new Reservations.Container(r.child(), r.newParent()));
                    }
                    continue;
                }
                if (!(p instanceof MultiReferenceOperation m) || p instanceof MReferenceMoveOperation
                        || !containmentFeatures.contains(m.featureName())) {
                    continue;
                }
                ModelElementId container = m.isAdd() ? m.modelElementId() : null; // add attaches; remove detaches
                for (ModelElementId child : m.values()) {
                    sink.add(new Reservations.Container(child, container));
                }
            }
        };
    }

    // ---- helpers ---------------------------------------------------------------

    private static Reservations.RefKind kind(MultiReferenceOperation m) {
        if (m instanceof MReferenceMoveOperation) {
            return Reservations.RefKind.MOVE;
        }
        return m.isAdd() ? Reservations.RefKind.ADD : Reservations.RefKind.REMOVE;
    }

    private static Set<ModelElementId> targets(MultiReferenceOperation m) {
        return m instanceof MReferenceMoveOperation mv ? Set.of(mv.value()) : Set.copyOf(m.values());
    }

    /**
     * The elements an operation touches or names — its own element (if a feature op) plus any referenced ids.
     *
     * <p><b>A reparent names three.</b> {@code modelElementId()} answers with the child, because that is the
     * operation's pairing key rather than the element it writes; the elements it actually writes are the two
     * parents. Reading the key alone left a delete of either parent unreserved against the move, so the
     * delete-vs-use dimension did not grade a pair the pairwise strategy grades. Third independent copy of
     * "what ids does this operation name" to need teaching about this operation, after
     * {@code FineGrainedConflictStrategy.referencedIds} and {@code involvedModelElements()}.
     */
    private static Set<ModelElementId> uses(AbstractOperation op) {
        Set<ModelElementId> ids = new HashSet<>();
        if (op instanceof FeatureOperation fo) {
            ids.add(fo.modelElementId());
        }
        if (op instanceof ReparentOperation r) {
            ids.add(r.oldParent());
            ids.add(r.newParent());
        }
        if (op instanceof MReferenceMoveOperation mv) {
            ids.add(mv.value());
        } else if (op instanceof MultiReferenceOperation m) {
            ids.addAll(m.values());
        } else if (op instanceof SingleReferenceOperation s) {
            if (s.oldValue() != null) {
                ids.add(s.oldValue());
            }
            if (s.newValue() != null) {
                ids.add(s.newValue());
            }
        } else if (op instanceof MapOperation mp) {
            addReferencedId(ids, mp.oldValue());
            addReferencedId(ids, mp.newValue());
            if (mp.key() instanceof ModelElementId keyId) {
                ids.add(keyId); // an EObject key names the element it is keyed by
            }
        } else if (op instanceof FeatureMapOperation fm) {
            addReferencedId(ids, fm.entry().value()); // a reference-valued entry names its element
        }
        return ids;
    }

    /** Adds a map value cell's referenced element id (if it is a reference cell) to the used set. */
    private static void addReferencedId(Set<ModelElementId> ids, MapValue cell) {
        if (cell != null && cell.isReference()) {
            ids.add(cell.reference());
        }
    }
}
