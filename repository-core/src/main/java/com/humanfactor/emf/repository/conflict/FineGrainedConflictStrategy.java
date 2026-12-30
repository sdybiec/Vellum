package com.humanfactor.emf.repository.conflict;

import com.humanfactor.emf.repository.model.MapValue;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The default, fine-grained conflict-detection strategy (spec §8.4, §8.5). Detects conflicts at the
 * attribute and reference level of model elements, with hard/soft severity per the reference-index tables
 * of §8.5.
 *
 * <p><b>Domain customization (spec §8.3).</b> The structural tables are metamodel-agnostic — they assume
 * every multi-valued reference is ordered and impose no uniqueness. A {@link FeatureConflictPolicy} supplies
 * the per-feature semantics the operation algebra otherwise erases:
 *
 * <ul>
 *   <li><b>Order-relax</b> — for a feature the policy declares <em>unordered</em>, a conflict that is purely
 *       about resulting order (soft) is downgraded to {@link Severity#NONE}. A hard add-vs-remove is a real
 *       presence conflict and is kept.</li>
 *   <li><b>Keyed uniqueness</b> — for a feature the policy declares <em>keyed</em>, concurrently adding two
 *       different elements that share a key value is raised to {@link Severity#HARD} (an overlay on the
 *       structural verdict).</li>
 * </ul>
 *
 * <p>With {@link FeatureConflictPolicy#defaults()} both hooks are inert and the strategy behaves exactly as the
 * shipped default. Raising severity (keyed uniqueness) is always contract-safe (spec §8.2); lowering it
 * (order-relax) is safe only for genuinely order-insensitive features, which the policy asserts.
 */
public final class FineGrainedConflictStrategy implements ConflictDetectionStrategy {

    private enum Kind { ADD, REMOVE, MOVE }

    private final FeatureConflictPolicy policy;
    private final Set<String> singleValuedOpposites; // opposite features to treat as 1:1; empty ⇒ overlay off

    public FineGrainedConflictStrategy() {
        this(FeatureConflictPolicy.defaults(), Set.of());
    }

    public FineGrainedConflictStrategy(FeatureConflictPolicy policy) {
        this(policy, Set.of());
    }

    /**
     * Additionally raises the bidirectional opposite-endpoint conflict (spec §8.5) for the reference features
     * named single-valued in {@code singleValuedOpposites}: {@code A.ref = B} versus {@code C.ref = B} both force
     * {@code B}'s single-valued opposite, a hard conflict neither operation names. Opt-in (an empty set is inert),
     * so the shipped strategy is unchanged; supplying the set (from
     * {@code EmfModelMapper.singleValuedReferenceFeatures}) surfaces opposite conflicts everywhere this strategy
     * grades — including the sync gate and the {@code Merger}.
     */
    public FineGrainedConflictStrategy(FeatureConflictPolicy policy, Set<String> singleValuedOpposites) {
        this.policy = policy;
        this.singleValuedOpposites = singleValuedOpposites;
    }

    /** The per-feature policy this strategy grades under. */
    public FeatureConflictPolicy policy() {
        return policy;
    }

    /**
     * This strategy under a different per-feature policy, keeping its opposite overlay. How a project's settings
     * rules reach detection for one merge (design note {@code docs/design/reserved-settings-model.md}): the
     * {@code Merger} lays them over whatever policy it was built with, for that merge only.
     */
    public FineGrainedConflictStrategy withPolicy(FeatureConflictPolicy replacement) {
        return new FineGrainedConflictStrategy(replacement, singleValuedOpposites);
    }

    @Override
    public Severity conflicts(AbstractOperation a, AbstractOperation b) {
        // The structural verdict, then the keyed-uniqueness and opposite overlays folded in by max: an overlay
        // can only raise severity, so it never violates the conservative-approximation contract (spec §8.2).
        List<AbstractOperation> ofA = flatten(a);
        List<AbstractOperation> ofB = flatten(b);
        // Delete vs any edit that uses an element the delete removes → hard (§8.4). Asked of each side as a whole,
        // because what an edit uses depends on what else it deletes.
        if (intersects(ElementUses.deletedBy(ofA), ElementUses.of(ofB))
                || intersects(ElementUses.deletedBy(ofB), ElementUses.of(ofA))) {
            return Severity.HARD;
        }
        Severity worst = Severity.max(baseConflicts(a, b), keyedUniquenessSeverity(a, b));
        return Severity.max(worst, OppositeReservations.conflict(a, b, singleValuedOpposites));
    }

    /** The structural (metamodel-agnostic) verdict of §8.4, with per-feature order-relaxation in §8.5. */
    private Severity baseConflicts(AbstractOperation a, AbstractOperation b) {
        // Composition (§8.4): a composite conflicts if any contained op does.
        if (a instanceof CompositeOperation c) {
            return maxConflict(c.subOperationsStar(), b, true);
        }
        if (b instanceof CompositeOperation c) {
            return maxConflict(c.subOperationsStar(), a, false);
        }

        if (!(a instanceof FeatureOperation fa) || !(b instanceof FeatureOperation fb)) {
            return Severity.NONE;
        }
        if (!fa.modelElementId().equals(fb.modelElementId())
                || !fa.featureName().equals(fb.featureName())) {
            return Severity.NONE;
        }

        // Same element + feature.
        //
        // A reparent pairs here because its element is the CHILD rather than either parent — which is the whole
        // reason the operation exists. Two sides diverging from one base agree about where the child was, so the
        // (child, old feature) key is shared, and what they can disagree about is where it is going. Same
        // destination is the two of them doing the same thing; different destinations is the move-vs-move class,
        // and it is HARD because no merge can honour both: a child has one container, so keeping both adds is the
        // corruption SingleContainerConstraint used to report after the fact.
        if (a instanceof ReparentOperation ra && b instanceof ReparentOperation rb) {
            return ra.agreesWith(rb) ? Severity.NONE : Severity.HARD;
        }
        if (isSingleValued(a) && isSingleValued(b)) {
            if (a.getClass() != b.getClass()) {
                return Severity.NONE; // incompatible ops on one feature — should not occur
            }
            return Objects.equals(singleNewValue(a), singleNewValue(b)) ? Severity.NONE : Severity.HARD;
        }
        if (a instanceof MultiReferenceOperation && b instanceof MultiReferenceOperation) {
            return referenceIndexSeverity((MultiReferenceOperation) a, (MultiReferenceOperation) b);
        }
        if (a instanceof MapOperation ma && b instanceof MapOperation mb) {
            // Same element + feature already established: a keyed slot — same key, different resulting value → hard.
            return Objects.equals(ma.key(), mb.key()) && !Objects.equals(ma.newValue(), mb.newValue())
                    ? Severity.HARD : Severity.NONE;
        }
        if (a instanceof MultiAttributeOperation && b instanceof MultiAttributeOperation) {
            return attributeIndexSeverity((MultiAttributeOperation) a, (MultiAttributeOperation) b);
        }
        return Severity.NONE;
    }

    /** The datatype analogue of {@link #referenceIndexSeverity}: the §8.5 index tables over attribute values. */
    private Severity attributeIndexSeverity(MultiAttributeOperation a, MultiAttributeOperation b) {
        Kind ka = attrKind(a);
        Kind kb = attrKind(b);
        Severity structural;
        if (!java.util.Collections.disjoint(attrValues(a), attrValues(b))) { // Table 1 — same value both sides
            if (isPair(ka, kb, Kind.ADD, Kind.REMOVE)) {
                structural = Severity.HARD;
            } else if (ka != Kind.REMOVE && kb != Kind.REMOVE) {
                structural = Severity.SOFT; // add/add, add/move, move/move — an ordering conflict
            } else {
                structural = Severity.NONE; // remove/remove, remove/move
            }
        } else { // Table 2 — different values: only remove/remove is order-independent
            structural = (ka == Kind.REMOVE && kb == Kind.REMOVE) ? Severity.NONE : Severity.SOFT;
        }
        // Order-relax: an unordered many-valued attribute (a set) has no ordering conflict.
        return structural == Severity.SOFT && !policy.isOrdered(a.featureName()) ? Severity.NONE : structural;
    }

    private static Kind attrKind(MultiAttributeOperation op) {
        if (op instanceof MAttributeMoveOperation) {
            return Kind.MOVE;
        }
        return op.isAdd() ? Kind.ADD : Kind.REMOVE;
    }

    private static Set<Object> attrValues(MultiAttributeOperation op) {
        if (op instanceof MAttributeMoveOperation mv) {
            return java.util.Collections.singleton(mv.value());
        }
        return new HashSet<>(op.values());
    }

    @Override
    public boolean requires(AbstractOperation a, AbstractOperation b) {
        if (a instanceof CompositeOperation c) {
            return c.subOperationsStar().stream().anyMatch(sub -> requires(sub, b));
        }
        if (b instanceof CompositeOperation c) {
            return c.subOperationsStar().stream().anyMatch(sub -> requires(a, sub));
        }
        // Create requirement (§8.4): any op referring to an element requires its create.
        if (b instanceof CreateDeleteOperation cd && !cd.isDelete()
                && ElementUses.named(a).contains(cd.modelElementId())) {
            return true;
        }
        // remove(x) requires a prior add(x) to the same list, with overlapping values (§8.4).
        if (isPlainMulti(a) && !((MultiReferenceOperation) a).isAdd()
                && isPlainMulti(b) && ((MultiReferenceOperation) b).isAdd()
                && ((MultiReferenceOperation) a).modelElementId().equals(((MultiReferenceOperation) b).modelElementId())
                && ((MultiReferenceOperation) a).featureName().equals(((MultiReferenceOperation) b).featureName())
                && intersects(((MultiReferenceOperation) a).values(),
                              ((MultiReferenceOperation) b).values())) {
            return true;
        }
        return false;
    }

    // ---- reference-index severity tables (spec §8.5), with per-feature order relaxation ----

    private Severity referenceIndexSeverity(MultiReferenceOperation a, MultiReferenceOperation b) {
        Severity structural = indexTables(a, b);
        // Order-relax: a feature whose order is not significant has no ordering conflict — the soft (index)
        // verdict becomes NONE. The hard add-vs-remove verdict is a presence conflict, not ordering, and stays.
        if (structural == Severity.SOFT && !policy.isOrdered(a.featureName())) {
            return Severity.NONE;
        }
        return structural;
    }

    private Severity indexTables(MultiReferenceOperation a, MultiReferenceOperation b) {
        Kind ka = kind(a);
        Kind kb = kind(b);
        boolean sameX = intersects(values(a), values(b));
        if (sameX) {
            // Table 1 — same referenced element on both sides.
            if (ka == Kind.ADD && kb == Kind.ADD) return Severity.SOFT;   // index conflict
            if (isPair(ka, kb, Kind.ADD, Kind.REMOVE)) return Severity.HARD;
            if (isPair(ka, kb, Kind.ADD, Kind.MOVE)) return Severity.SOFT;
            if (ka == Kind.REMOVE && kb == Kind.REMOVE) return Severity.NONE;
            if (isPair(ka, kb, Kind.REMOVE, Kind.MOVE)) return Severity.NONE;
            if (ka == Kind.MOVE && kb == Kind.MOVE) return Severity.SOFT;
            return Severity.NONE;
        }
        // Table 2 — different referenced elements: only remove/remove is order-independent.
        if (ka == Kind.REMOVE && kb == Kind.REMOVE) {
            return Severity.NONE;
        }
        return Severity.SOFT;
    }

    private static boolean isPair(Kind ka, Kind kb, Kind x, Kind y) {
        return (ka == x && kb == y) || (ka == y && kb == x);
    }

    private static Kind kind(MultiReferenceOperation op) {
        if (op instanceof MReferenceMoveOperation) {
            return Kind.MOVE;
        }
        return op.isAdd() ? Kind.ADD : Kind.REMOVE;
    }

    private static Set<ModelElementId> values(MultiReferenceOperation op) {
        if (op instanceof MReferenceMoveOperation mv) {
            return Set.of(mv.value());
        }
        return new HashSet<>(op.values());
    }

    // ---- keyed-uniqueness overlay (spec §8.5) ----------------------------------

    /**
     * A hard conflict when the two operations add <em>different</em> elements sharing a key value into the
     * same keyed feature — the domain constraint the structural tables (which only see element ids and index)
     * cannot express. Returns {@link Severity#NONE} when no feature is keyed.
     */
    private Severity keyedUniquenessSeverity(AbstractOperation a, AbstractOperation b) {
        List<KeyedAdd> localAdds = keyedAdditions(a);
        if (localAdds.isEmpty()) {
            return Severity.NONE;
        }
        List<KeyedAdd> incomingAdds = keyedAdditions(b);
        for (KeyedAdd la : localAdds) {
            for (KeyedAdd ia : incomingAdds) {
                if (la.feature().equals(ia.feature())
                        && Objects.equals(la.key(), ia.key())
                        && !la.element().equals(ia.element())) {
                    return Severity.HARD;
                }
            }
        }
        return Severity.NONE;
    }

    /**
     * The keyed additions an operation performs: for each add into a keyed feature, the (feature, key, element)
     * it introduces. The key is read from the element's own create in the same operation — the realistic
     * recording shape, since a containment add groups the child's {@link CreateDeleteOperation} and the
     * reference add in one composite. An element added but not created here has no resolvable key and is left
     * to the server-side integrity check (spec §8.5): a per-operation-pair rule can only see concurrent adds.
     */
    private List<KeyedAdd> keyedAdditions(AbstractOperation op) {
        List<AbstractOperation> primitives = flatten(op);
        Map<ModelElementId, ModelElement> createdHere = new HashMap<>();
        for (AbstractOperation p : primitives) {
            if (p instanceof CreateDeleteOperation cd && !cd.isDelete()) {
                for (ModelElement e : cd.elements()) {
                    createdHere.put(e.id(), e);
                }
            }
        }
        List<KeyedAdd> adds = new ArrayList<>();
        for (AbstractOperation p : primitives) {
            if (!(p instanceof MultiReferenceOperation m) || !m.isAdd()
                    || p instanceof MReferenceMoveOperation) {
                continue;
            }
            Optional<String> keyAttribute = policy.uniqueKey(m.featureName());
            if (keyAttribute.isEmpty()) {
                continue;
            }
            for (ModelElementId value : m.values()) {
                ModelElement created = createdHere.get(value);
                if (created == null) {
                    continue; // pre-existing element — its key is not in this op; integrity check covers it
                }
                Object key = created.getAttribute(keyAttribute.get());
                if (key != null) { // an unset key is a missing key, not a shared one
                    adds.add(new KeyedAdd(m.featureName(), key, value));
                }
            }
        }
        return adds;
    }

    private static List<AbstractOperation> flatten(AbstractOperation op) {
        return op instanceof CompositeOperation c ? c.subOperationsStar() : List.of(op);
    }

    private record KeyedAdd(String feature, Object key, ModelElementId element) {}

    // ---- helpers ---------------------------------------------------------------

    private Severity maxConflict(List<AbstractOperation> subs, AbstractOperation other, boolean subsAreLeft) {
        Severity worst = Severity.NONE;
        for (AbstractOperation sub : subs) {
            Severity s = subsAreLeft ? baseConflicts(sub, other) : baseConflicts(other, sub);
            worst = Severity.max(worst, s);
            if (worst == Severity.HARD) {
                return worst;
            }
        }
        return worst;
    }

    private static boolean isSingleValued(AbstractOperation op) {
        return op instanceof AttributeOperation || op instanceof SingleReferenceOperation;
    }

    private static boolean isPlainMulti(AbstractOperation op) {
        return op instanceof MultiReferenceOperation && !(op instanceof MReferenceMoveOperation);
    }

    private static Object singleNewValue(AbstractOperation op) {
        if (op instanceof AttributeOperation a) {
            return a.newValue();
        }
        return ((SingleReferenceOperation) op).newValue();
    }

    private static boolean intersects(java.util.Collection<ModelElementId> a,
                                      java.util.Collection<ModelElementId> b) {
        for (ModelElementId id : a) {
            if (b.contains(id)) {
                return true;
            }
        }
        return false;
    }
}
