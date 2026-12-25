package com.humanfactor.emf.repository.it.conflict;

import com.humanfactor.emf.repository.client.FineGrainedConflictDetection;
import com.humanfactor.emf.repository.merge.AbortOnHardConflictPolicy;
import com.humanfactor.emf.repository.merge.Merger;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import com.humanfactor.emf.repository.conflict.ConflictDetector;
import com.humanfactor.emf.repository.conflict.FeatureConflictPolicy;
import com.humanfactor.emf.repository.conflict.FineGrainedConflictStrategy;
import com.humanfactor.emf.repository.conflict.Severity;

import org.junit.jupiter.api.Test;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Customizing conflict detection for domain rules via a {@link FeatureConflictPolicy} consulted by
 * {@link FineGrainedConflictStrategy} (spec §8.3, §8.5) — the two motivating cases plus the unified wiring:
 *
 * <ul>
 *   <li><b>Order-relax</b> — an unordered feature's index-only (soft) conflict becomes {@code NONE}, while a
 *       real add-vs-remove stays {@code HARD}.</li>
 *   <li><b>Keyed uniqueness</b> — concurrently adding two different elements sharing a key is raised to
 *       {@code HARD}, a conflict the metamodel-agnostic default cannot see.</li>
 *   <li><b>Unified wiring</b> — one {@link ConflictDetector} drives both the update-time gate and the merger.</li>
 * </ul>
 */
class FeatureConflictPolicyTest {

    private final ModelElementId parent = ModelElementId.fromString("parent");

    // ---- order-relax -----------------------------------------------------------

    @Test
    void orderedListReportsIndexDifferenceAsSoftByDefault() {
        FineGrainedConflictStrategy strategy = new FineGrainedConflictStrategy(); // default policy: everything ordered
        MultiReferenceOperation local = add("chapters", 0, ModelElementId.fromString("a"));
        MultiReferenceOperation incoming = add("chapters", 1, ModelElementId.fromString("b"));
        assertEquals(Severity.SOFT, strategy.conflicts(local, incoming),
                "ordered list: concurrent inserts differ in resulting order → soft (auto-merged with a warning)");
    }

    @Test
    void unorderedFeatureRelaxesTheIndexConflictToNone() {
        FeatureConflictPolicy policy = FeatureConflictPolicy.builder().unordered("tags").build();
        FineGrainedConflictStrategy strategy = new FineGrainedConflictStrategy(policy);
        MultiReferenceOperation local = add("tags", 0, ModelElementId.fromString("a"));
        MultiReferenceOperation incoming = add("tags", 1, ModelElementId.fromString("b"));
        assertEquals(Severity.NONE, strategy.conflicts(local, incoming),
                "unordered feature: resulting order carries no meaning → no conflict at all");
    }

    @Test
    void relaxingOrderStillKeepsARealPresenceConflict() {
        FeatureConflictPolicy policy = FeatureConflictPolicy.builder().unordered("tags").build();
        FineGrainedConflictStrategy strategy = new FineGrainedConflictStrategy(policy);
        ModelElementId x = ModelElementId.fromString("x");
        MultiReferenceOperation local = add("tags", 0, x);
        MultiReferenceOperation incoming = remove("tags", x);
        assertEquals(Severity.HARD, strategy.conflicts(local, incoming),
                "add x vs remove x is presence, not ordering — relaxing order must not drop it (spec §8.2)");
    }

    // ---- keyed uniqueness ------------------------------------------------------

    @Test
    void concurrentAddsOfDifferentElementsSharingAKeyAreHard() {
        FeatureConflictPolicy policy = FeatureConflictPolicy.builder().keyedBy("books", "isbn").build();
        FineGrainedConflictStrategy strategy = new FineGrainedConflictStrategy(policy);
        AbstractOperation local = addBook("b1", "978-0-16-148410-0");
        AbstractOperation incoming = addBook("b2", "978-0-16-148410-0"); // same ISBN, different element
        assertEquals(Severity.HARD, strategy.conflicts(local, incoming),
                "two different books added under the same key must not silently coexist");
    }

    @Test
    void concurrentAddsWithDistinctKeysDoNotEscalate() {
        FeatureConflictPolicy policy = FeatureConflictPolicy.builder().keyedBy("books", "isbn").build();
        FineGrainedConflictStrategy strategy = new FineGrainedConflictStrategy(policy);
        AbstractOperation local = addBook("b1", "978-0-16-148410-0");
        AbstractOperation incoming = addBook("b2", "978-1-23-456789-7");
        assertNotEquals(Severity.HARD, strategy.conflicts(local, incoming),
                "distinct keys are no uniqueness violation — only the structural (soft) verdict remains");
    }

    @Test
    void twoElementsWithNoKeyYetAreNotADuplicate() {
        FeatureConflictPolicy policy = FeatureConflictPolicy.builder().keyedBy("books", "isbn").build();
        List<AbstractOperation> local = List.of(addBook("b1", null));
        List<AbstractOperation> incoming = List.of(addBook("b2", null)); // two blank rows, no ISBN typed in either
        for (ConflictDetector detector : List.of(
                new ConflictDetector(new FineGrainedConflictStrategy(policy)),
                ConflictDetector.reservationBacked(policy))) {
            assertFalse(new FineGrainedConflictDetection(detector).hasConflict(incoming, local),
                    "nobody has chosen a key yet, so nobody has chosen the same one");
            assertFalse(new Merger(detector)
                            .merge(new InMemoryProject(), local, incoming, new AbortOnHardConflictPolicy()).isAborted(),
                    "the merge keeps both without asking");
        }
    }

    @Test
    void anUnsetKeyDoesNotMatchASetOne() {
        FeatureConflictPolicy policy = FeatureConflictPolicy.builder().keyedBy("books", "isbn").build();
        assertNotEquals(Severity.HARD, new FineGrainedConflictStrategy(policy)
                .conflicts(addBook("b1", null), addBook("b2", "978-0-16-148410-0")));
    }

    @Test
    void theMetamodelAgnosticDefaultCannotSeeTheDuplicate() {
        FineGrainedConflictStrategy defaultStrategy = new FineGrainedConflictStrategy(); // no keyed features
        AbstractOperation local = addBook("b1", "978-0-16-148410-0");
        AbstractOperation incoming = addBook("b2", "978-0-16-148410-0");
        assertNotEquals(Severity.HARD, defaultStrategy.conflicts(local, incoming),
                "the default sees only element ids + index, not the domain key — the whole reason the policy exists");
    }

    // ---- unified wiring: one detector drives both the gate and the merger ------

    @Test
    void oneDetectorDrivesBothTheUpdateGateAndTheMerger() {
        FeatureConflictPolicy policy = FeatureConflictPolicy.builder().keyedBy("books", "isbn").build();
        ConflictDetector detector = new ConflictDetector(new FineGrainedConflictStrategy(policy));

        List<AbstractOperation> local = List.of(addBook("b1", "978-0-16-148410-0"));
        List<AbstractOperation> incoming = List.of(addBook("b2", "978-0-16-148410-0"));

        // The update-time gate blocks on the (now hard) uniqueness conflict...
        assertTrue(new FineGrainedConflictDetection(detector).hasConflict(incoming, local),
                "update gate must block: this is now a hard conflict");
        // ...and the merger, driven by the SAME detector, turns it into an interactive decision (headless → abort).
        Merger merger = new Merger(detector);
        assertTrue(
                merger.merge(new InMemoryProject(), local, incoming, new AbortOnHardConflictPolicy()).isAborted(),
                "merger must see the same hard conflict — gate and merge decisions cannot disagree");
    }

    // ---- builders --------------------------------------------------------------

    private MultiReferenceOperation add(String feature, int index, ModelElementId value) {
        return new MultiReferenceOperation(parent, feature, true, index, List.of(value));
    }

    private MultiReferenceOperation remove(String feature, ModelElementId value) {
        return new MultiReferenceOperation(parent, feature, false, 0, List.of(value));
    }

    /** A containment add as recorded: the child's create + the reference add, grouped in one composite. */
    private AbstractOperation addBook(String id, String isbn) {
        ModelElementId bookId = ModelElementId.fromString(id);
        ModelElement book = ModelElement.create(bookId, "Book");
        book.setAttribute("isbn", isbn);
        return new CompositeOperation(List.of(
                new CreateDeleteOperation(book, false),
                new MultiReferenceOperation(parent, "books", true, 0, List.of(bookId))));
    }
}
