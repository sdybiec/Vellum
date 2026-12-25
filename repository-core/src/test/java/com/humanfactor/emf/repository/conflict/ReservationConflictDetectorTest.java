package com.humanfactor.emf.repository.conflict;

import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.MReferenceMoveOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import com.humanfactor.emf.repository.operation.SingleReferenceOperation;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The reservation-based detector is a drop-in for the pairwise strategy: for any inputs it produces the same
 * {@link Conflict}/{@link Severity} results as {@link FineGrainedConflictStrategy} under the same
 * {@link FeatureConflictPolicy} — verified by an exhaustive oracle over the reference-index matrix and the other
 * operation shapes — while the two customizable rules are expressed as reservation granularity.
 */
class ReservationConflictDetectorTest {

    private enum K { ADD, REMOVE, MOVE }

    private final ModelElementId owner = ModelElementId.fromString("owner");
    private final ModelElementId x = ModelElementId.fromString("x");
    private final ModelElementId y = ModelElementId.fromString("y");

    // ---- the exhaustive oracle: every reference-index case, ordered and unordered ----

    @Test
    void footprintMatchesTheStrategyAcrossTheWholeReferenceIndexMatrix() {
        for (K ka : K.values()) {
            for (K kb : K.values()) {
                for (boolean sameTarget : new boolean[] {true, false}) {
                    for (boolean ordered : new boolean[] {true, false}) {
                        FeatureConflictPolicy policy = ordered
                                ? FeatureConflictPolicy.defaults()
                                : FeatureConflictPolicy.builder().unordered("f").build();
                        assertSame(policy, multi(ka, x), multi(kb, sameTarget ? x : y));
                    }
                }
            }
        }
    }

    @Test
    void footprintMatchesTheStrategyForAttributesReferencesAndDeletes() {
        FeatureConflictPolicy p = FeatureConflictPolicy.defaults();
        ModelElementId other = ModelElementId.fromString("other");

        // attributes
        assertSame(p, attr(owner, "name", "a"), attr(owner, "name", "b"));   // diff value → hard
        assertSame(p, attr(owner, "name", "a"), attr(owner, "name", "a"));   // same value → none
        assertSame(p, attr(owner, "name", "a"), attr(other, "name", "b"));   // diff element → none
        assertSame(p, attr(owner, "name", "a"), attr(owner, "title", "b"));  // diff feature → none

        // single references, and attribute-vs-reference on the same feature name (type mismatch → none)
        assertSame(p, singleRef(owner, "parent", x), singleRef(owner, "parent", y));
        assertSame(p, attr(owner, "parent", "a"), singleRef(owner, "parent", y));

        // deletes: vs an edit of the element, vs a reference naming it, vs unrelated, vs another delete
        assertSame(p, delete(owner), attr(owner, "name", "a"));
        assertSame(p, delete(x), new MultiReferenceOperation(owner, "kids", true, 0, List.of(x)));
        assertSame(p, delete(owner), attr(other, "name", "a"));
        assertSame(p, delete(owner), delete(owner));
        assertSame(p, delete(owner), create(other));
    }

    @Test
    void footprintMatchesTheStrategyForCompositesAndKeyedAdds() {
        assertSame(FeatureConflictPolicy.defaults(), addBook("b1", "978-X"), addBook("b2", "978-X"));
        assertSame(FeatureConflictPolicy.builder().keyedBy("books", "isbn").build(),
                addBook("b1", "978-X"), addBook("b2", "978-X"));
        assertSame(FeatureConflictPolicy.builder().keyedBy("books", "isbn").build(),
                addBook("b1", "978-X"), addBook("b2", "978-Y"));
        // Neither has a key yet, so neither shares one: what is left is the ordering of two inserts.
        FeatureConflictPolicy keyed = FeatureConflictPolicy.builder().keyedBy("books", "isbn").build();
        assertSame(keyed, addBook("b1", null), addBook("b2", null));
        assertEquals(Severity.SOFT,
                new ReservationConflictDetector(keyed).severity(addBook("b1", null), addBook("b2", null)));
    }

    // ---- detect() produces the identical ConflictResult ----

    @Test
    void detectProducesTheSameConflictsAsThePairwiseDetector() {
        FeatureConflictPolicy policy = FeatureConflictPolicy.builder().keyedBy("books", "isbn").build();
        List<AbstractOperation> local = List.of(
                attr(owner, "name", "local"), multi(K.ADD, x), addBook("b1", "978-X"));
        List<AbstractOperation> incoming = List.of(
                attr(owner, "name", "incoming"), delete(owner), addBook("b2", "978-X"));

        ConflictResult pairwise = new ConflictDetector(new FineGrainedConflictStrategy(policy)).detect(incoming, local);
        ConflictResult footprint = new ReservationConflictDetector(policy).detect(incoming, local);

        assertEquals(Set.copyOf(pairwise.conflicts()), Set.copyOf(footprint.conflicts()),
                "the reservation detector is a drop-in — identical conflicts");
    }

    @Test
    void invertedIndexMatchesBruteForceAndSkipsDisjointOps() {
        FeatureConflictPolicy policy = FeatureConflictPolicy.builder().keyedBy("books", "isbn").build();
        ModelElementId far = ModelElementId.fromString("unrelated");
        // A mix of colliding and wholly disjoint ops on both sides.
        List<AbstractOperation> local = List.of(
                attr(owner, "name", "local"),                    // collides with the incoming name edit + delete
                multi(K.ADD, x),                                 // collides with incoming remove of x
                addBook("b1", "978-X"),                          // keyed collision with incoming b2
                attr(far, "note", "n1"));                        // disjoint — touches nothing incoming
        List<AbstractOperation> incoming = List.of(
                attr(owner, "name", "incoming"),
                delete(owner),
                multi(K.REMOVE, x),
                addBook("b2", "978-X"),
                attr(ModelElementId.fromString("elsewhere"), "note", "n2")); // disjoint

        ConflictResult indexed = new ReservationConflictDetector(policy).detect(incoming, local);
        ConflictResult brute = new ReservationConflictDetector(policy).detectBruteForce(incoming, local);
        ConflictResult pairwise = new ConflictDetector(new FineGrainedConflictStrategy(policy)).detect(incoming, local);

        // Identical list (not merely an equal set) — candidates are visited in incoming order.
        assertEquals(brute.conflicts(), indexed.conflicts(), "inverted index must equal brute force exactly");
        assertEquals(Set.copyOf(pairwise.conflicts()), Set.copyOf(indexed.conflicts()),
                "and equal the pairwise detector");
        // The disjoint local op never appears in a conflict.
        assertTrue(indexed.conflicts().stream().noneMatch(c -> c.local().equals(attr(far, "note", "n1"))),
                "a footprint-disjoint op is never a candidate");
    }

    // ---- the two rules, expressed as reservation granularity ----

    @Test
    void orderRelaxIsAReservationGranularity() {
        // Ordered feature: two inserts of different elements differ in resulting order → soft.
        assertEquals(Severity.SOFT,
                new ReservationConflictDetector().severity(multi(K.ADD, x), multi(K.ADD, y)));
        // Unordered feature: the ordering dimension is not reserved → the footprints are disjoint → none.
        assertEquals(Severity.NONE,
                new ReservationConflictDetector(FeatureConflictPolicy.builder().unordered("f").build())
                        .severity(multi(K.ADD, x), multi(K.ADD, y)));
    }

    @Test
    void keyedUniquenessIsAReservationGranularity() {
        // Keyed feature: both sides reserve the same key with a different element → hard.
        assertEquals(Severity.HARD,
                new ReservationConflictDetector(FeatureConflictPolicy.builder().keyedBy("books", "isbn").build())
                        .severity(addBook("b1", "978-X"), addBook("b2", "978-X")));
        // No key declared: only the structural (index) collision remains → soft.
        assertEquals(Severity.SOFT,
                new ReservationConflictDetector().severity(addBook("b1", "978-X"), addBook("b2", "978-X")));
    }

    // ---- helpers ---------------------------------------------------------------

    private void assertSame(FeatureConflictPolicy policy, AbstractOperation a, AbstractOperation b) {
        Severity expected = new FineGrainedConflictStrategy(policy).conflicts(a, b);
        assertEquals(expected, new ReservationConflictDetector(policy).severity(a, b),
                () -> "footprint verdict must match the pairwise strategy: " + a + " vs " + b);
        // conflicts is symmetric; the footprint intersection must be too.
        assertEquals(new FineGrainedConflictStrategy(policy).conflicts(b, a),
                new ReservationConflictDetector(policy).severity(b, a),
                () -> "and symmetrically: " + b + " vs " + a);
    }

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

    private SingleReferenceOperation singleRef(ModelElementId element, String feature, ModelElementId target) {
        return new SingleReferenceOperation(element, feature, null, target);
    }

    private CreateDeleteOperation delete(ModelElementId element) {
        return new CreateDeleteOperation(ModelElement.create(element, "T"), true);
    }

    private CreateDeleteOperation create(ModelElementId element) {
        return new CreateDeleteOperation(ModelElement.create(element, "T"), false);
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
