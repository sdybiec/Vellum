package com.humanfactor.emf.repository.conflict;

import com.humanfactor.emf.repository.operation.AbstractOperation;

import java.util.List;

/**
 * The extension point of the reservation vocabulary (spec §8.3): maps an operation's primitives to the
 * {@link Reservation}s they claim. A developer adds a whole new <em>kind</em> of conflict rule — beyond the
 * built-ins (existence, slot, multi-reference, keyed uniqueness, opposite, container) — by implementing this and
 * a {@link Reservation}, then adding it to a sync with {@code EmfWorkspace.reserving},
 * {@code SynchronizationController.withReservations} or {@link ConflictDetector#withReservations}. No change to the
 * detector or any central resolver: conflicts emerge from the new reservations' {@code conflictsWith}.
 */
@FunctionalInterface
public interface ReservationContributor {

    /** Appends to {@code sink} the reservations the given (already-flattened) operation primitives claim. */
    void contribute(List<AbstractOperation> primitives, List<Reservation> sink);
}
