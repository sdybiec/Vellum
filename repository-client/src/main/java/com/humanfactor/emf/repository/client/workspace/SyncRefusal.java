package com.humanfactor.emf.repository.client.workspace;

import com.humanfactor.emf.repository.api.CommitRejectedException;
import com.humanfactor.emf.repository.api.LockUnavailableException;
import com.humanfactor.emf.repository.api.ModelUpgradedException;
import com.humanfactor.emf.repository.api.ProjectInMaintenanceException;
import com.humanfactor.emf.repository.client.SyncLeaseExpiredException;
import com.humanfactor.emf.repository.client.SyncResults.CommitResult;
import com.humanfactor.emf.repository.validate.Violation;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * One shape for "the server would not take this", however it arrived.
 *
 * <h2>The inconsistency this exists to absorb</h2>
 * The same logical condition reaches a caller two different ways, and which one depends on the verb rather than on
 * anything the caller did:
 *
 * <ul>
 *   <li>{@code acquireLock} <b>throws</b> {@link LockUnavailableException} when someone else holds the project.</li>
 *   <li>{@code commit} <b>returns</b> a {@link CommitResult} whose status is {@code REJECTED} and whose reason is
 *       {@code LOCKED} — for the same project held by the same client.</li>
 * </ul>
 *
 * <p>So an application that wants to say "someone else is saving, try again shortly" writes a {@code catch} for one
 * path and a status check for the other, and has to know which verb produces which. This folds both into one value
 * a caller can {@code switch} on once. It is deliberately <em>additive</em>: nothing is rerouted or rethrown, both
 * original shapes are unchanged, and this is a lens rather than a replacement.
 *
 * <h2>What it does not do</h2>
 * It does not decide. A refusal's remedy is application policy — whether to retry, how long to wait, what to tell
 * the user — and the golden-path verbs ({@code push}, {@code syncWhenFree}) already make those decisions for the
 * callers who want them made. This is for the caller that needs to <em>explain</em> the refusal, or to route it,
 * and does not want to learn two vocabularies to do so.
 *
 * @param kind       what the server refused for
 * @param detail     a human-readable summary, already assembled from whichever shape it arrived in
 * @param retryAfter the longest a caller could usefully wait before the condition can clear on its own, when the
 *                   refusal carried one — a lock's remaining lease. A <b>ceiling, not a delay</b>: a lock is held
 *                   for a measured p95 of 1&nbsp;ms against a 30&nbsp;s lease, so sleeping this out would be about
 *                   30,000&times; worse than backing off. Empty when unknown or not applicable.
 * @param violations what to fix, for {@link Kind#INVALID}; empty otherwise
 */
public record SyncRefusal(Kind kind, String detail, Optional<Duration> retryAfter, List<Violation> violations) {

    /** Why the server refused, and therefore what could possibly change it. */
    public enum Kind {
        /**
         * The local project is behind the server. <b>Update, then retry</b> — this is the one case an update
         * fixes, and retrying without one is refused again for the same reason, forever. EMFStore's
         * {@code ESUpdateRequiredException} names this case and only this one.
         */
        STALE_BASE,

        /**
         * Another client holds the sync lock. <b>Wait, then retry</b> — updating cannot release someone else's
         * lock, and if you are already at head it is a round trip that changes nothing.
         */
        LOCKED,

        /**
         * This client's own lock lease expired mid-sync and another client took the project. <b>Retry the whole
         * sync</b>: the merge was computed against a project this client no longer owned, so it must be redone,
         * not resent. Recurrence is a sizing problem — see {@link SyncLeaseExpiredException}.
         */
        LEASE_EXPIRED,

        /**
         * The pre-commit conformance gate refused the workspace (ADR&nbsp;0013). <b>Not contention</b>: nothing
         * was sent, no retry helps, and {@link #violations()} says what to repair.
         */
        INVALID,

        /**
         * This client declared a metamodel the project is not under. <b>Not contention, and not staleness</b>:
         * no update and no wait can change it, because the disagreement is about which model the two sides are
         * speaking at all. Either this build is older or newer than the project it is pointed at, or the project
         * belongs to a different application. The remedy is out of the sync path: install the matching build, or
         * migrate the project's metamodel.
         */
        METAMODEL_SKEW,

        /**
         * The project's metamodel was upgraded after the version this workspace is based on, so there are no changes to
         * bring it forward with. <b>Check the project out again.</b> The workspace and its pending edits are untouched.
         */
        MODEL_UPGRADED,

        /**
         * An operator has closed the project for maintenance. <b>Wait, and say so</b>: it can be minutes, so a retry loop
         * is the wrong wait. The workspace and its pending edits are untouched.
         */
        MAINTENANCE,

        /** The refusal crossed a transport that did not carry its reason. Update, and if still refused, wait. */
        UNKNOWN
    }

    /** Normalizes the optional fields, so a caller never has to null-check what it reads. */
    public SyncRefusal {
        retryAfter = retryAfter == null ? Optional.empty() : retryAfter;
        violations = violations == null ? List.of() : List.copyOf(violations);
    }

    /**
     * The refusal a {@link CommitResult} carries, or empty when it is not a refusal at all.
     *
     * <p>{@code COMMITTED} and {@code NOTHING_TO_COMMIT} are both empty: the second is not a failure, it is the
     * server agreeing there was nothing to do.
     */
    public static Optional<SyncRefusal> of(CommitResult result) {
        return switch (result.status()) {
            case COMMITTED, NOTHING_TO_COMMIT -> Optional.empty();
            case INVALID -> Optional.of(new SyncRefusal(Kind.INVALID,
                    "the change does not conform: " + result.violations(), Optional.empty(), result.violations()));
            case REJECTED -> Optional.of(switch (result.rejectionReason()) {
                case STALE_BASE -> new SyncRefusal(Kind.STALE_BASE,
                        "the project moved on; merge the latest changes and save again", Optional.empty(), List.of());
                case LOCKED -> new SyncRefusal(Kind.LOCKED,
                        "another client is saving right now", Optional.empty(), List.of());
                case METAMODEL_SKEW -> new SyncRefusal(Kind.METAMODEL_SKEW,
                        "this build does not speak the project's model; update the application or migrate the"
                                + " project", Optional.empty(), List.of());
                case UNKNOWN -> new SyncRefusal(Kind.UNKNOWN,
                        "the server refused it and did not say why", Optional.empty(), List.of());
            });
        };
    }

    /**
     * The refusal a thrown failure carries, or empty when the failure is not one.
     *
     * <p>Empty means <em>not yours to interpret</em> — a transport fault, an outage, a bug — and such a failure
     * should propagate rather than be folded into a contention story. That distinction is the point: a datastore
     * that has stopped answering must not be reported to a user as "someone else is saving".
     */
    public static Optional<SyncRefusal> of(Throwable failure) {
        if (failure instanceof SyncLeaseExpiredException lost) {
            return Optional.of(new SyncRefusal(Kind.LEASE_EXPIRED,
                    "this save took longer than its turn (" + lost.heldFor().toMillis()
                            + " ms) and another client took over; starting again",
                    Optional.empty(), List.of()));
        }
        if (failure instanceof LockUnavailableException busy) {
            return Optional.of(new SyncRefusal(Kind.LOCKED, "another client is saving right now",
                    busy.hasRemainingLease()
                            ? Optional.of(Duration.ofMillis(busy.remainingLeaseMillis()))
                            : Optional.empty(),
                    List.of()));
        }
        if (failure instanceof ProjectInMaintenanceException closed) {
            return Optional.of(new SyncRefusal(Kind.MAINTENANCE, closed.getMessage(), Optional.empty(), List.of()));
        }
        if (failure instanceof ModelUpgradedException) {
            return Optional.of(new SyncRefusal(Kind.MODEL_UPGRADED,
                    "the project was upgraded to a new version of its model; check it out again",
                    Optional.empty(), List.of()));
        }
        if (failure instanceof CommitRejectedException refused) {
            return Optional.of(switch (refused.reason()) {
                case STALE_BASE -> new SyncRefusal(Kind.STALE_BASE,
                        "the project moved on; merge the latest changes and save again", Optional.empty(), List.of());
                case LOCKED -> new SyncRefusal(Kind.LOCKED,
                        "another client is saving right now", Optional.empty(), List.of());
                case METAMODEL_SKEW -> new SyncRefusal(Kind.METAMODEL_SKEW,
                        "this build does not speak the project's model; update the application or migrate the"
                                + " project", Optional.empty(), List.of());
                case UNKNOWN -> new SyncRefusal(Kind.UNKNOWN,
                        "the server refused it and did not say why", Optional.empty(), List.of());
            });
        }
        return Optional.empty();
    }

    /**
     * Whether a short wait alone could clear this — true for a held lock, false for everything such a wait cannot fix,
     * {@link Kind#MAINTENANCE} included.
     */
    public boolean clearsOnItsOwn() {
        return kind == Kind.LOCKED;
    }
}
