package com.humanfactor.emf.repository.conflict;

import com.humanfactor.emf.repository.operation.AbstractOperation;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Conflict-detection context (spec §8.3): applies a {@link ConflictDetectionStrategy} to
 * detect conflicts between a set of incoming and local operations, and to compute the
 * transitive closure of the {@code requires} relation used by merging (spec §8.4).
 *
 * <p>The strategy is swappable at runtime via {@link ConflictDetectionConfig}.
 *
 * <p>{@link #detect} can optionally be accelerated by a reservation {@link ReservationIndex} — see
 * {@link #reservationBacked}: candidate pairs are found in O(n) by footprint intersection and only those are
 * graded by the strategy. {@code conflicts}/{@code requires} are unchanged, so a reservation-backed detector is
 * a transparent drop-in wherever a {@code ConflictDetector} is used (the sync gate and the {@code Merger}).
 *
 * <p>{@link #withReservations} adds an application's own conflict rules to whatever the strategy finds.
 */
public final class ConflictDetector {

    private final ConflictDetectionConfig config;
    private final FeatureConflictPolicy candidatePolicy; // non-null → detect() uses the reservation index
    private final List<ReservationContributor> reservations; // the application's own rules, on top of the strategy

    public ConflictDetector(ConflictDetectionStrategy strategy) {
        this(new ConflictDetectionConfig(strategy));
    }

    public ConflictDetector(ConflictDetectionConfig config) {
        this(config, null, List.of());
    }

    private ConflictDetector(ConflictDetectionConfig config, FeatureConflictPolicy candidatePolicy,
                             List<ReservationContributor> reservations) {
        this.config = config;
        this.candidatePolicy = candidatePolicy;
        this.reservations = reservations;
    }

    /**
     * A detector whose {@link #detect} finds candidate pairs through the reservation inverted index
     * ({@link ReservationIndex}, O(n)) and grades them with the fine-grained strategy under {@code policy}. It
     * produces the same conflicts as {@code new ConflictDetector(new FineGrainedConflictStrategy(policy))} — the
     * index keying is a sound over-approximation, so only non-conflicting pairs are skipped — with fewer
     * comparisons. {@code requires} and the merge decision building are unchanged; this is the hybrid landing for
     * the reservation engine (spec §8.3).
     */
    public static ConflictDetector reservationBacked(FeatureConflictPolicy policy) {
        return reservationBacked(policy, java.util.Set.of());
    }

    /**
     * As {@link #reservationBacked(FeatureConflictPolicy)}, additionally surfacing the bidirectional
     * opposite-endpoint conflict (spec §8.5) for the reference features named single-valued in
     * {@code singleValuedOpposites} — the grading strategy carries the opposite overlay, and the reservation
     * index already makes the candidate (opposite operations share the target element). So the sync gate and the
     * {@code Merger} surface opposite conflicts too. Source the set from
     * {@code EmfModelMapper.singleValuedReferenceFeatures}.
     */
    public static ConflictDetector reservationBacked(FeatureConflictPolicy policy,
                                                     java.util.Set<String> singleValuedOpposites) {
        return new ConflictDetector(
                new ConflictDetectionConfig(new FineGrainedConflictStrategy(policy, singleValuedOpposites)), policy,
                List.of());
    }

    /**
     * This detector with an application's own conflict rules added: each contributor maps an operation to the
     * {@link Reservation}s it claims, and two operations conflict where a claim of one conflicts with a claim of the
     * other. Rules already added are kept, and the receiver is unchanged.
     *
     * <p>A rule can only <b>raise</b> a verdict. The result is the worse of what the strategy says and what the
     * reservations say, so a rule cannot hide a conflict the strategy found (spec §8.2). To relax ordering for a
     * feature, use a {@link FeatureConflictPolicy} or the project's settings.
     *
     * <p>Two operations are compared only when their reservations share a {@linkplain Reservation#keys() key}, so a
     * rule whose claims conflict must give them one. {@link Reservation#conflictsWith} must be symmetric. It is asked
     * about claims of every kind, the built-in ones included, and answers {@link Severity#NONE} for a kind it does not
     * know.
     */
    public ConflictDetector withReservations(ReservationContributor... rules) {
        List<ReservationContributor> next = new ArrayList<>(reservations);
        next.addAll(List.of(rules));
        return new ConflictDetector(config, candidatePolicy, List.copyOf(next));
    }

    public ConflictDetectionConfig config() {
        return config;
    }

    /**
     * This detector with {@code overlay} applied to the per-feature policy it grades under — and to its reservation
     * index's policy, when it is {@link #reservationBacked}, so candidate finding and grading stay in step.
     *
     * <p>Only a {@link FineGrainedConflictStrategy} has a per-feature policy. Any other strategy is returned as it
     * is, and that is the safe direction: the one that ships besides it, {@link AlwaysTrueConflictStrategy}, already
     * conflicts on everything, which no rule could raise and no relaxation should lower. Rules added with
     * {@link #withReservations} are kept either way.
     */
    public ConflictDetector withFeaturePolicy(java.util.function.UnaryOperator<FeatureConflictPolicy> overlay) {
        if (!(config.strategy() instanceof FineGrainedConflictStrategy fineGrained)) {
            return this;
        }
        FineGrainedConflictStrategy overlaid = fineGrained.withPolicy(overlay.apply(fineGrained.policy()));
        return new ConflictDetector(new ConflictDetectionConfig(overlaid),
                candidatePolicy == null ? null : overlay.apply(candidatePolicy), reservations);
    }

    public Severity conflicts(AbstractOperation a, AbstractOperation b) {
        return grade(a, b, new Footprints());
    }

    /** The strategy's verdict, raised to the added reservations' where theirs is worse. */
    private Severity grade(AbstractOperation a, AbstractOperation b, Footprints footprints) {
        Severity worst = config.strategy().conflicts(a, b);
        return reservations.isEmpty() || worst == Severity.HARD ? worst : Severity.max(worst, footprints.severity(a, b));
    }

    /** The per-feature policy the built-in claims are made under, so that they agree with the strategy's grading. */
    /**
     * Whether this detector's rules are only those that a merge of versions has too. An application's own strategy or
     * reservations look at operations, which such a merge does not see.
     */
    public boolean looksOnlyAtProperties() {
        return reservations.isEmpty() && config.strategy() instanceof FineGrainedConflictStrategy;
    }

    /** What it was told about features. */
    public FeatureConflictPolicy policy() {
        if (candidatePolicy != null) {
            return candidatePolicy;
        }
        return config.strategy() instanceof FineGrainedConflictStrategy fineGrained
                ? fineGrained.policy() : FeatureConflictPolicy.defaults();
    }

    /**
     * The claims of the operations one comparison run looks at, compiled once each. Held by the run rather than by the
     * detector, which outlives it: a detector lives as long as its controller, and must not keep every operation.
     */
    private final class Footprints {

        private final List<ReservationContributor> standard =
                reservations.isEmpty() ? List.of() : ReservationContributors.standard(policy());
        private final Map<AbstractOperation, List<Reservation>> own = new IdentityHashMap<>();
        private final Map<AbstractOperation, List<Reservation>> builtIn = new IdentityHashMap<>();

        /** The worst verdict of a comparison with an added claim on at least one side. */
        Severity severity(AbstractOperation a, AbstractOperation b) {
            List<Reservation> ownA = claims(a, own, reservations);
            List<Reservation> ownB = claims(b, own, reservations);
            Severity worst = worst(ownA, ownB);
            if (!ownA.isEmpty() && worst != Severity.HARD) {
                worst = Severity.max(worst, worst(ownA, claims(b, builtIn, standard)));
            }
            if (!ownB.isEmpty() && worst != Severity.HARD) {
                worst = Severity.max(worst, worst(ownB, claims(a, builtIn, standard)));
            }
            return worst;
        }

        private Severity worst(List<Reservation> asked, List<Reservation> others) {
            Severity worst = Severity.NONE;
            for (Reservation reservation : asked) {
                for (Reservation other : others) {
                    worst = Severity.max(worst, reservation.conflictsWith(other));
                }
            }
            return worst;
        }

        private List<Reservation> claims(AbstractOperation op, Map<AbstractOperation, List<Reservation>> compiled,
                                         List<ReservationContributor> contributors) {
            List<Reservation> claims = compiled.get(op);
            if (claims == null) {
                claims = ReservationIndex.claimsOf(op, contributors);
                compiled.put(op, claims);
            }
            return claims;
        }
    }

    public boolean requires(AbstractOperation a, AbstractOperation b) {
        return config.strategy().requires(a, b);
    }

    /**
     * All conflicts between the incoming and local operation sets. When this detector is
     * {@link #reservationBacked}, each local op is graded only against its reservation candidates (in incoming
     * order, so the result is identical); otherwise every pair is graded.
     */
    public ConflictResult detect(List<AbstractOperation> incoming, List<AbstractOperation> local) {
        List<Conflict> conflicts = new ArrayList<>();
        Footprints footprints = new Footprints();
        if (candidatePolicy != null) {
            ReservationIndex index = new ReservationIndex(incoming, candidatePolicy, reservations);
            for (AbstractOperation l : local) {
                for (AbstractOperation i : index.candidatesFor(l)) {
                    Severity s = grade(l, i, footprints);
                    if (s.isConflict()) {
                        conflicts.add(new Conflict(l, i, s));
                    }
                }
            }
            return new ConflictResult(conflicts);
        }
        for (AbstractOperation l : local) {
            for (AbstractOperation i : incoming) {
                Severity s = grade(l, i, footprints);
                if (s.isConflict()) {
                    conflicts.add(new Conflict(l, i, s));
                }
            }
        }
        return new ConflictResult(conflicts);
    }

    /**
     * The transitive closure of operations from {@code universe} that {@code op}
     * requires — directly or through intermediate requirements (spec §8.4). Uses object
     * identity, so equal-but-distinct operations are treated separately.
     */
    public Set<AbstractOperation> requiresClosure(AbstractOperation op, List<AbstractOperation> universe) {
        Set<AbstractOperation> required = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<AbstractOperation> work = new ArrayDeque<>();
        work.add(op);
        while (!work.isEmpty()) {
            AbstractOperation current = work.poll();
            for (AbstractOperation candidate : universe) {
                if (candidate == current) {
                    continue;
                }
                if (requires(current, candidate) && required.add(candidate)) {
                    work.add(candidate);
                }
            }
        }
        return required;
    }
}
