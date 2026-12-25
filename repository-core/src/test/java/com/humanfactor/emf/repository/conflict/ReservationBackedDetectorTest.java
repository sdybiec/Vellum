package com.humanfactor.emf.repository.conflict;

import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.MReferenceMoveOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Wiring the reservation engine into the sync path as the hybrid candidate finder:
 * {@link ConflictDetector#reservationBacked} indexes with {@link ReservationIndex} and grades with the
 * fine-grained strategy, so it is a transparent drop-in for the plain {@link ConflictDetector} everywhere the
 * sync path uses one — the update gate ({@code FineGrainedConflictDetection}) and the {@code Merger}.
 */
class ReservationBackedDetectorTest {

    private enum K { ADD, REMOVE, MOVE }

    private final ModelElementId owner = ModelElementId.fromString("owner");
    private final ModelElementId x = ModelElementId.fromString("x");
    private final ModelElementId y = ModelElementId.fromString("y");

    @Test
    void reservationBackedDetectIsADropInForThePairwiseDetector() {
        for (FeatureConflictPolicy policy : List.of(
                FeatureConflictPolicy.defaults(),
                FeatureConflictPolicy.builder().unordered("f").build(),
                FeatureConflictPolicy.builder().keyedBy("books", "isbn").build())) {

            List<AbstractOperation> local = List.of(
                    attr(owner, "name", "local"), multi(K.ADD, x), addBook("b1", "978-X"),
                    attr(ModelElementId.fromString("far"), "note", "n"));
            List<AbstractOperation> incoming = List.of(
                    attr(owner, "name", "incoming"), delete(owner), multi(K.REMOVE, x), addBook("b2", "978-X"),
                    attr(ModelElementId.fromString("elsewhere"), "note", "n"));

            ConflictResult pairwise = new ConflictDetector(new FineGrainedConflictStrategy(policy))
                    .detect(incoming, local);
            ConflictResult reservationBacked = ConflictDetector.reservationBacked(policy).detect(incoming, local);

            assertEquals(Set.copyOf(pairwise.conflicts()), Set.copyOf(reservationBacked.conflicts()),
                    () -> "reservation-backed detect must equal the pairwise detector for policy " + policy);
        }
    }

    @Test
    void bothDetectorsLeaveUnsetKeysAlone() {
        FeatureConflictPolicy policy = FeatureConflictPolicy.builder().keyedBy("books", "isbn").build();
        List<AbstractOperation> local = List.of(addBook("b1", null));
        List<AbstractOperation> incoming = List.of(addBook("b2", null));

        ConflictResult pairwise = new ConflictDetector(new FineGrainedConflictStrategy(policy)).detect(incoming, local);
        ConflictResult indexed = ConflictDetector.reservationBacked(policy).detect(incoming, local);

        assertEquals(Set.copyOf(pairwise.conflicts()), Set.copyOf(indexed.conflicts()));
        assertFalse(pairwise.hasHardConflict(), "an unset key is a missing key, not a shared one");
    }

    @Test
    void theIndexKeyingIsSoundAcrossTheWholeMatrix() {
        // If two ops conflict under the strategy, their reservation key sets MUST overlap — else the candidate
        // finder would skip a real conflict. Checked exhaustively over the reference-index matrix.
        for (K ka : K.values()) {
            for (K kb : K.values()) {
                for (boolean sameTarget : new boolean[] {true, false}) {
                    for (FeatureConflictPolicy policy : List.of(
                            FeatureConflictPolicy.defaults(),
                            FeatureConflictPolicy.builder().unordered("f").build())) {
                        AbstractOperation a = multi(ka, x);
                        AbstractOperation b = multi(kb, sameTarget ? x : y);
                        if (new FineGrainedConflictStrategy(policy).conflicts(a, b).isConflict()) {
                            assertFalse(
                                    Collections.disjoint(ReservationIndex.keys(a, policy),
                                            ReservationIndex.keys(b, policy)),
                                    () -> "a real conflict must share a reservation key: " + a + " vs " + b);
                        }
                    }
                }
            }
        }
        // And the keyed-uniqueness conflict shares a key too (the (feature, key) partition).
        FeatureConflictPolicy keyed = FeatureConflictPolicy.builder().keyedBy("books", "isbn").build();
        assertFalse(Collections.disjoint(
                ReservationIndex.keys(addBook("b1", "978-X"), keyed),
                ReservationIndex.keys(addBook("b2", "978-X"), keyed)));
    }

    @Test
    void requiresIsUnchanged() {
        ModelElementId bookId = ModelElementId.fromString("b");
        AbstractOperation create = new CreateDeleteOperation(ModelElement.create(bookId, "Book"), false);
        AbstractOperation add = new MultiReferenceOperation(owner, "books", true, 0, List.of(bookId));
        FeatureConflictPolicy policy = FeatureConflictPolicy.defaults();

        assertEquals(
                new ConflictDetector(new FineGrainedConflictStrategy(policy)).requires(add, create),
                ConflictDetector.reservationBacked(policy).requires(add, create));
        assertTrue(ConflictDetector.reservationBacked(policy).requires(add, create),
                "the add still requires the create (delegated to the strategy)");
    }

    // ---- helpers ---------------------------------------------------------------

    private AbstractOperation multi(K kind, ModelElementId target) {
        return switch (kind) {
            case ADD -> new MultiReferenceOperation(owner, "f", true, 0, List.of(target));
            case REMOVE -> new MultiReferenceOperation(owner, "f", false, 0, List.of(target));
            case MOVE -> new MReferenceMoveOperation(owner, "f", target, 0, 1);
        };
    }

    private AttributeOperation attr(ModelElementId element, String feature, String value) {
        return new AttributeOperation(element, feature, null, value);
    }

    private CreateDeleteOperation delete(ModelElementId element) {
        return new CreateDeleteOperation(ModelElement.create(element, "T"), true);
    }

    private AbstractOperation addBook(String id, String isbn) {
        ModelElementId bookId = ModelElementId.fromString(id);
        ModelElement book = ModelElement.create(bookId, "Book");
        book.setAttribute("isbn", isbn);
        return new CompositeOperation(List.of(
                new CreateDeleteOperation(book, false),
                new MultiReferenceOperation(owner, "books", true, 0, List.of(bookId))));
    }
}
