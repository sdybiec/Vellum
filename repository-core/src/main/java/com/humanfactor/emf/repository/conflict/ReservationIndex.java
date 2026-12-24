package com.humanfactor.emf.repository.conflict;

import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * An inverted index over reservation keys — the O(n) candidate finder for {@link ConflictDetector#reservationBacked}
 * (the strategy-graded fast path). Each incoming op is indexed by the keys of its footprint under the
 * {@linkplain ReservationContributors#standard standard} vocabulary, and under any rules added with
 * {@link ConflictDetector#withReservations}; a local op's candidates are the incoming ops
 * that share at least one key.
 *
 * <p>The keying is a <b>sound over-approximation</b> (spec §8.2): every reservation exposes candidacy keys such
 * that two operations whose reservations share no key cannot conflict — so non-candidate pairs are skipped safely.
 * The same standard vocabulary the generalized {@link ReservationConflictDetector} grades with supplies these
 * keys, so there is one source of truth. (Opposite conflicts are still found here even though the standard set has
 * no opposite contributor: the two ops share the target element, which the existence/multi-reference reservations
 * already key.)
 */
final class ReservationIndex {

    private final Map<Object, List<AbstractOperation>> buckets = new HashMap<>();
    private final Map<AbstractOperation, Integer> position = new IdentityHashMap<>();
    private final List<ReservationContributor> contributors;

    ReservationIndex(List<AbstractOperation> incoming, FeatureConflictPolicy policy,
                     List<ReservationContributor> added) {
        this.contributors = new ArrayList<>(ReservationContributors.standard(policy));
        this.contributors.addAll(added);
        for (int idx = 0; idx < incoming.size(); idx++) {
            AbstractOperation op = incoming.get(idx);
            position.put(op, idx);
            for (Object key : keysOf(op, contributors)) {
                buckets.computeIfAbsent(key, k -> new ArrayList<>()).add(op);
            }
        }
    }

    /** The indexed incoming ops that share a reservation key with {@code local}, in incoming order. */
    List<AbstractOperation> candidatesFor(AbstractOperation local) {
        Set<AbstractOperation> candidates = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Object key : keysOf(local, contributors)) {
            List<AbstractOperation> bucket = buckets.get(key);
            if (bucket != null) {
                candidates.addAll(bucket);
            }
        }
        List<AbstractOperation> ordered = new ArrayList<>(candidates);
        ordered.sort(Comparator.comparingInt(position::get)); // restore incoming order for an identical result list
        return ordered;
    }

    static List<AbstractOperation> flatten(AbstractOperation op) {
        return op instanceof CompositeOperation c ? c.subOperationsStar() : List.of(op);
    }

    /** The candidacy keys of an op under the standard vocabulary — the sound over-approximation (spec §8.2). */
    static Set<Object> keys(AbstractOperation op, FeatureConflictPolicy policy) {
        return keysOf(op, ReservationContributors.standard(policy));
    }

    private static Set<Object> keysOf(AbstractOperation op, List<ReservationContributor> contributors) {
        Set<Object> keys = new HashSet<>();
        for (Reservation reservation : claimsOf(op, contributors)) {
            keys.addAll(reservation.keys());
        }
        return keys;
    }

    /** Everything {@code op} claims under {@code contributors}. */
    static List<Reservation> claimsOf(AbstractOperation op, List<ReservationContributor> contributors) {
        List<AbstractOperation> primitives = flatten(op);
        List<Reservation> reservations = new ArrayList<>();
        for (ReservationContributor contributor : contributors) {
            contributor.contribute(primitives, reservations);
        }
        return reservations;
    }
}
