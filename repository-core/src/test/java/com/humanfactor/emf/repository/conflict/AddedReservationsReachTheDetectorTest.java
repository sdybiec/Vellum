package com.humanfactor.emf.repository.conflict;

import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ConflictDetector#withReservations}: an application's own rules, on the detector a sync uses. They raise what
 * the strategy says and never lower it, whichever way the detector finds its candidates, and stay when a project's
 * settings overlay the per-feature policy.
 */
class AddedReservationsReachTheDetectorTest {

    private static final ModelElementId DOC = ModelElementId.fromString("doc");
    private static final ModelElementId OTHER = ModelElementId.fromString("other");
    private static final ModelElementId A = ModelElementId.fromString("a");
    private static final ModelElementId B = ModelElementId.fromString("b");

    /** Any two edits of one document's status conflict, even to the same value. */
    private record StatusEdit(ModelElementId document) implements Reservation {
        @Override public Severity conflictsWith(Reservation other) {
            return equals(other) ? Severity.HARD : Severity.NONE;
        }

        @Override public List<Object> keys() {
            return List.of(this);
        }
    }

    /** Conflicts with whatever else touches the element, the built-in claims included. */
    private record Frozen(ModelElementId element) implements Reservation {
        @Override public Severity conflictsWith(Reservation other) {
            return other.keys().contains(element) ? Severity.HARD : Severity.NONE;
        }

        @Override public List<Object> keys() {
            return List.of(element);
        }
    }

    private static final ReservationContributor STATUS = (operations, claims) -> {
        for (AbstractOperation op : operations) {
            if (op instanceof AttributeOperation a && a.featureName().equals("status")) {
                claims.add(new StatusEdit(a.modelElementId()));
            }
        }
    };

    private static final ReservationContributor FREEZE = (operations, claims) -> {
        for (AbstractOperation op : operations) {
            if (op instanceof AttributeOperation a && a.featureName().equals("frozen")) {
                claims.add(new Frozen(a.modelElementId()));
            }
        }
    };

    /** Pairs edits of different elements, which share no built-in key: only the claim's own key makes them meet. */
    private static final ReservationContributor ANY_TITLE = (operations, claims) -> {
        for (AbstractOperation op : operations) {
            if (op instanceof AttributeOperation a && a.featureName().equals("title")) {
                claims.add(new AnyTitle());
            }
        }
    };

    private record AnyTitle() implements Reservation {
        @Override public Severity conflictsWith(Reservation other) {
            return equals(other) ? Severity.SOFT : Severity.NONE;
        }

        @Override public List<Object> keys() {
            return List.of("any title");
        }
    }

    private static AttributeOperation set(ModelElementId id, String feature, Object value) {
        return new AttributeOperation(id, feature, null, value);
    }

    private static MultiReferenceOperation add(ModelElementId owner, ModelElementId target) {
        return new MultiReferenceOperation(owner, "tags", true, 0, List.of(target));
    }

    private static List<ConflictDetector> detectors() {
        return List.of(new ConflictDetector(new FineGrainedConflictStrategy()),
                ConflictDetector.reservationBacked(FeatureConflictPolicy.defaults()));
    }

    @Test void aRuleRaisesAConflictTheStrategyDoesNotSee() {
        for (ConflictDetector plain : detectors()) {
            List<AbstractOperation> mine = List.of(set(DOC, "status", "published"));
            List<AbstractOperation> theirs = List.of(set(DOC, "status", "published"));
            assertTrue(plain.detect(theirs, mine).conflicts().isEmpty(), "the same value is no conflict by default");

            ConflictDetector ruled = plain.withReservations(STATUS);
            assertEquals(1, ruled.detect(theirs, mine).conflicts().size());
            assertTrue(ruled.detect(theirs, mine).hasHardConflict());
            assertTrue(ruled.detect(List.of(set(OTHER, "status", "published")), mine).conflicts().isEmpty());
            assertTrue(plain.detect(theirs, mine).conflicts().isEmpty(), "the receiver is unchanged");
        }
    }

    @Test void aRuleSeesInsideACompositeOperation() {
        for (ConflictDetector plain : detectors()) {
            AbstractOperation composite = new CompositeOperation(List.of(
                    set(DOC, "title", "T"), set(DOC, "status", "published")));
            assertTrue(plain.withReservations(STATUS)
                    .detect(List.of(set(DOC, "status", "published")), List.of(composite)).hasHardConflict());
        }
    }

    @Test void aRuleThatFindsNothingLeavesTheStrategysVerdict() {
        ReservationContributor silent = (operations, claims) -> { };
        for (ConflictDetector plain : detectors()) {
            assertEquals(Severity.HARD,
                    plain.withReservations(silent).conflicts(set(DOC, "title", "A"), set(DOC, "title", "B")));
        }
    }

    @Test void rulesAddUpAndSurviveAProjectsSettings() {
        for (ConflictDetector plain : detectors()) {
            ConflictDetector ruled = plain.withReservations(STATUS).withReservations(FREEZE)
                    .withFeaturePolicy(base -> FeatureConflictPolicy.builder().unordered("tags").build());
            assertEquals(Severity.HARD, ruled.conflicts(set(DOC, "status", 1), set(DOC, "status", 1)));
            assertEquals(Severity.HARD, ruled.conflicts(set(DOC, "frozen", true), set(DOC, "title", "T")));
            assertTrue(plain.conflicts(add(DOC, A), add(DOC, B)) != Severity.NONE, "an ordering conflict by default");
            assertEquals(Severity.NONE, ruled.conflicts(add(DOC, A), add(DOC, B)), "the settings' order rule applies");
        }
    }

    /** The detector a sync uses gives the verdicts of the standalone reservation detector, for every pair. */
    @Test void itAgreesWithTheReservationDetectorUnderTheSameRules() {
        List<AbstractOperation> operations = new ArrayList<>();
        for (ModelElementId id : List.of(DOC, OTHER)) {
            for (String feature : List.of("status", "title", "frozen")) {
                operations.add(set(id, feature, "x"));
                operations.add(set(id, feature, "y"));
            }
            operations.add(add(id, A));
            operations.add(add(id, B));
            operations.add(new CompositeOperation(List.of(set(id, "status", "x"), add(id, A))));
        }
        ReservationConflictDetector oracle =
                new ReservationConflictDetector().withContributor(STATUS).withContributor(FREEZE)
                        .withContributor(ANY_TITLE);
        for (ConflictDetector plain : detectors()) {
            ConflictDetector ruled = plain.withReservations(STATUS, FREEZE, ANY_TITLE);
            for (AbstractOperation a : operations) {
                for (AbstractOperation b : operations) {
                    Severity expected = Severity.max(oracle.severity(a, b), oracle.severity(b, a));
                    assertEquals(expected, ruled.conflicts(a, b), () -> a + " against " + b);
                    assertEquals(expected == Severity.NONE ? 0 : 1, ruled.detect(List.of(b), List.of(a)).conflicts().size(),
                            () -> "detect: " + a + " against " + b);
                }
            }
        }
    }
}
