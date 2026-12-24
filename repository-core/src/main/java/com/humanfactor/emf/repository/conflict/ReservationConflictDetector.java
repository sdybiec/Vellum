package com.humanfactor.emf.repository.conflict;

import com.humanfactor.emf.repository.operation.AbstractOperation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A reservation-based conflict detector (spec §8; EMFStore's reservation-map approach) over an <b>open</b>
 * vocabulary: each operation's footprint is a list of {@link Reservation}s produced by a set of
 * {@link ReservationContributor}s, and two operations conflict at the worst {@link Reservation#conflictsWith} of
 * their footprints. New conflict rules are added by registering a contributor ({@link #withContributor}) — no
 * change here or to a central resolver.
 *
 * <p>With the {@linkplain ReservationContributors#standard standard} contributors it is a <b>drop-in</b> for
 * {@link ConflictDetector#detect}: it produces the same {@link Conflict}/{@link Severity} results as
 * {@link FineGrainedConflictStrategy} under the same {@link FeatureConflictPolicy}, with the two customizable
 * rules as reservation granularity (unordered features drop their ordering collisions; keyed uniqueness is a key
 * reservation). {@link #withOpposites} and {@link #withContainers} add the opt-in bidirectional-opposite and
 * containment dimensions; both catch conflicts the pairwise strategy structurally cannot, so they are opt-in.
 *
 * <p>{@link #detect} finds candidates through an inverted index over {@link Reservation#keys()} (O(n)); each op's
 * footprint is compiled once and cached.
 */
public final class ReservationConflictDetector {

    private final List<ReservationContributor> contributors;
    private final Map<AbstractOperation, List<Reservation>> footprints = new IdentityHashMap<>();

    public ReservationConflictDetector() {
        this(ReservationContributors.standard(FeatureConflictPolicy.defaults()));
    }

    public ReservationConflictDetector(FeatureConflictPolicy policy) {
        this(ReservationContributors.standard(policy));
    }

    private ReservationConflictDetector(List<ReservationContributor> contributors) {
        this.contributors = List.copyOf(contributors);
    }

    /** Registers another contributor — the open extension point. Returns a new detector; the receiver is unchanged. */
    public ReservationConflictDetector withContributor(ReservationContributor contributor) {
        List<ReservationContributor> next = new ArrayList<>(contributors);
        next.add(contributor);
        return new ReservationConflictDetector(next);
    }

    /** Adds the opt-in opposite-endpoint dimension for the reference names declared single-valued. */
    public ReservationConflictDetector withOpposites(Set<String> singleValuedOpposites) {
        return withContributor(ReservationContributors.opposites(Set.copyOf(singleValuedOpposites)));
    }

    /** Adds the opt-in containment dimension for the given containment feature names (concurrent-reparent). */
    public ReservationConflictDetector withContainers(Set<String> containmentFeatures) {
        return withContributor(ReservationContributors.containers(Set.copyOf(containmentFeatures)));
    }

    /**
     * All conflicts between the incoming and local operation sets — same shape as {@link ConflictDetector#detect},
     * found through an inverted index over reservation keys: each local op is graded only against the incoming ops
     * that share a key, in incoming order, so the result list is identical to the brute force one.
     */
    public ConflictResult detect(List<AbstractOperation> incoming, List<AbstractOperation> local) {
        Map<Object, List<AbstractOperation>> index = new HashMap<>();
        Map<AbstractOperation, Integer> position = new IdentityHashMap<>();
        for (int idx = 0; idx < incoming.size(); idx++) {
            AbstractOperation op = incoming.get(idx);
            position.put(op, idx);
            for (Reservation r : footprint(op)) {
                for (Object key : r.keys()) {
                    index.computeIfAbsent(key, k -> new ArrayList<>()).add(op);
                }
            }
        }

        List<Conflict> conflicts = new ArrayList<>();
        for (AbstractOperation l : local) {
            Set<AbstractOperation> candidates = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Reservation r : footprint(l)) {
                for (Object key : r.keys()) {
                    List<AbstractOperation> bucket = index.get(key);
                    if (bucket != null) {
                        candidates.addAll(bucket);
                    }
                }
            }
            List<AbstractOperation> ordered = new ArrayList<>(candidates);
            ordered.sort(Comparator.comparingInt(position::get));
            for (AbstractOperation i : ordered) {
                Severity s = severity(l, i);
                if (s.isConflict()) {
                    conflicts.add(new Conflict(l, i, s));
                }
            }
        }
        return new ConflictResult(conflicts);
    }

    /** The reference brute-force path (every pair) — the oracle the inverted index is verified against. */
    ConflictResult detectBruteForce(List<AbstractOperation> incoming, List<AbstractOperation> local) {
        List<Conflict> conflicts = new ArrayList<>();
        for (AbstractOperation l : local) {
            for (AbstractOperation i : incoming) {
                Severity s = severity(l, i);
                if (s.isConflict()) {
                    conflicts.add(new Conflict(l, i, s));
                }
            }
        }
        return new ConflictResult(conflicts);
    }

    /** The severity at which two operations conflict — the worst over their footprints' pairwise reservations. */
    public Severity severity(AbstractOperation local, AbstractOperation incoming) {
        Severity worst = Severity.NONE;
        for (Reservation a : footprint(local)) {
            for (Reservation b : footprint(incoming)) {
                worst = Severity.max(worst, a.conflictsWith(b));
                if (worst == Severity.HARD) {
                    return Severity.HARD;
                }
            }
        }
        return worst;
    }

    /** The reservations an operation claims — its footprint, compiled once by the contributors and cached. */
    private List<Reservation> footprint(AbstractOperation op) {
        List<Reservation> cached = footprints.get(op);
        if (cached != null) {
            return cached;
        }
        List<Reservation> reservations = ReservationIndex.claimsOf(op, contributors);
        footprints.put(op, reservations);
        return reservations;
    }
}
