package com.humanfactor.emf.repository.merge;

import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.conflict.ConflictDetector;
import com.humanfactor.emf.repository.conflict.FeatureConflictPolicy;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import com.humanfactor.emf.repository.operation.ReparentOperation;
import com.humanfactor.emf.repository.operation.SingleReferenceOperation;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Four merges that lost an edit nobody contested, or left an element without its container. The clients agreed in all of
 * them, so no convergence test saw it; running a merge of versions beside this one did (design note
 * {@code merging-states-instead-of-edits.md} §7). Two shelves; {@code book} is on the first, {@code other} on the second.
 */
class ADeleteIsContestedOnlyByWhatItWouldTakeAwayTest {

    private static final ModelElementId SHELF = ModelElementId.fromString("shelf");
    private static final ModelElementId NEXT = ModelElementId.fromString("next");
    private static final ModelElementId BOOK = ModelElementId.fromString("book");
    private static final ModelElementId OTHER = ModelElementId.fromString("other");
    private static final ModelElementId MADE = ModelElementId.fromString("made");

    private int asked;

    // --- taking something out of an element is no use of it ---

    @Test
    void deletingAShelfAndABookOnItIsNoConflict() {
        InMemoryProject merged = merge(List.of(delete(SHELF, BOOK)), List.of(cut(SHELF, BOOK)), MergeChoice.ACCEPT_INCOMING);

        assertEquals(0, asked);
        assertNull(merged.element(SHELF));
        assertNull(merged.element(BOOK));
    }

    @Test
    void deletingABookAndAnotherThatItCitesIsNoConflict() {
        InMemoryProject merged = merge(List.of(cut(SHELF, BOOK)),
                List.of(edit(remove(BOOK, "cites", OTHER), remove(NEXT, "books", OTHER), delete(OTHER))),
                MergeChoice.ACCEPT_INCOMING);

        assertEquals(0, asked);
        assertNull(merged.element(BOOK));
        assertNull(merged.element(OTHER));
    }

    @Test
    void clearingASingleReferenceOfADeletedElementIsNoConflict() {
        merge(List.of(cut(SHELF, BOOK)), List.of(new SingleReferenceOperation(BOOK, "sequel", OTHER, null)),
                MergeChoice.ACCEPT_INCOMING);

        assertEquals(0, asked);
    }

    /** Taken off its shelf and deleted nowhere, the book is still in the model. Whoever does that keeps it. */
    @Test
    void deletingWhatTheOtherSideOnlyTookOutIsAConflict() {
        InMemoryProject merged = merge(List.of(delete(SHELF, BOOK)), List.of(remove(SHELF, "books", BOOK)),
                MergeChoice.ACCEPT_INCOMING);

        assertEquals(1, asked);
        assertTrue(merged.contains(BOOK));
    }

    @Test
    void movingABookOffAShelfThatIsDeletedWithItIsAConflict() {
        merge(List.of(delete(SHELF, BOOK)), List.of(move(BOOK, SHELF, NEXT)), MergeChoice.ACCEPT_INCOMING);

        assertEquals(1, asked);
    }

    // --- a link or a place given up again since ---

    @Test
    void aLinkOfABookDeletedSinceIsNoConflict() {
        InMemoryProject merged = merge(List.of(add(OTHER, "cites", BOOK), cut(SHELF, BOOK)), List.of(cut(NEXT, OTHER)),
                MergeChoice.ACCEPT_INCOMING);

        assertEquals(0, asked);
        assertNull(merged.element(BOOK));
    }

    @Test
    void theirPlaceForABookThatTheyTookAwayAgainIsNoConflict() {
        InMemoryProject merged = merge(List.of(delete(NEXT, OTHER)), List.of(move(BOOK, SHELF, NEXT), move(BOOK, NEXT, SHELF)),
                MergeChoice.ACCEPT_INCOMING);

        assertEquals(0, asked);
        assertNull(merged.element(NEXT));
        assertEquals(List.of(BOOK), merged.element(SHELF).references("books"));
    }

    @Test
    void theirTitleForABookTheyDeletedSinceIsNoConflict() {
        InMemoryProject merged = merge(List.of(delete(SHELF, BOOK)),
                List.of(new AttributeOperation(BOOK, "title", null, "theirs"), cut(SHELF, BOOK)),
                MergeChoice.ACCEPT_INCOMING);

        assertEquals(0, asked);
        assertNull(merged.element(SHELF));
    }

    /** A delete's clean-up of the links to it can be a separate edit. It names the book only to forget it. */
    @Test
    void theirCleanUpAfterDeletingTheBookIsNoConflict() {
        InMemoryProject merged = merge(List.of(delete(SHELF, BOOK)),
                List.of(cut(SHELF, BOOK), remove(OTHER, "citedBy", BOOK)), MergeChoice.ACCEPT_INCOMING);

        assertEquals(0, asked);
        assertNull(merged.element(SHELF));
    }

    /** The later delete is contested, so the link is as well: with the delete rejected, it stands. */
    @Test
    void aLinkIsAskedAboutWhenTheEditThatRemovedItIs() {
        merge(List.of(add(OTHER, "cites", BOOK), cut(SHELF, BOOK)),
                List.of(cut(NEXT, OTHER), new AttributeOperation(BOOK, "title", null, "theirs")),
                MergeChoice.ACCEPT_INCOMING);

        assertEquals(2, asked);
    }

    // --- a book that comes back has its shelf ---

    @Test
    void anEmptiedShelfComesBackWithItsBook() {
        InMemoryProject merged = merge(List.of(cut(SHELF, BOOK), delete(SHELF)),
                List.of(new AttributeOperation(BOOK, "title", null, "theirs")), MergeChoice.ACCEPT_INCOMING);

        assertEquals(1, asked);
        assertEquals(List.of(BOOK), merged.element(SHELF).references("books"));
    }

    @Test
    void anEmptiedShelfStaysDeletedWhenTheyMovedTheBook() {
        InMemoryProject merged = merge(List.of(cut(SHELF, BOOK), delete(SHELF)), List.of(move(BOOK, SHELF, NEXT)),
                MergeChoice.ACCEPT_INCOMING);

        assertNull(merged.element(SHELF));
        assertEquals(List.of(OTHER, BOOK), merged.element(NEXT).references("books"));
    }

    // --- a move survives the place it left ---

    @Test
    void aNewBookMovedOffADeletedShelfArrives() {
        InMemoryProject merged = merge(List.of(edit(create(MADE), add(SHELF, "books", MADE)), move(MADE, SHELF, NEXT)),
                List.of(delete(SHELF, BOOK)), MergeChoice.ACCEPT_INCOMING);

        assertEquals(0, asked);
        assertEquals(List.of(MADE, OTHER), merged.element(NEXT).references("books"));
    }

    /** The move onto the deleted shelf cannot happen, so the book goes to the last shelf from where it still is. */
    @Test
    void aBookMovedAcrossADeletedShelfIsInOnePlace() {
        InMemoryProject merged = merge(
                List.of(edit(create(MADE), add(BOOK, "books", MADE)), move(MADE, BOOK, SHELF), move(MADE, SHELF, NEXT)),
                List.of(edit(remove(SHELF, "books", BOOK), add(NEXT, "books", BOOK)), delete(SHELF)),
                MergeChoice.ACCEPT_INCOMING);

        assertEquals(0, asked);
        assertEquals(List.of(), merged.element(BOOK).references("books"));
        assertTrue(merged.element(NEXT).references("books").contains(MADE));
    }

    /** A cut and paste of the shelf, which the replay carries out too: the book is on the shelf again when it moves. */
    @Test
    void aBookMovedOffAShelfThatIsBackIsInOnePlace() {
        List<AbstractOperation> mine = List.of(
                edit(delete(SHELF), new CreateDeleteOperation(ModelElement.create(SHELF, "Shelf"), false)),
                edit(create(MADE), add(SHELF, "books", MADE)), move(MADE, SHELF, NEXT));
        InMemoryProject merged = merge(mine, List.of(delete(SHELF, BOOK)), MergeChoice.ACCEPT_LOCAL);

        assertEquals(List.of(), merged.element(SHELF).references("books"));
        assertEquals(List.of(MADE, OTHER), merged.element(NEXT).references("books"));
    }

    /** Both users' edits on two shelves with a book each, merged; the result is also what the server gets. */
    private InMemoryProject merge(List<AbstractOperation> mine, List<AbstractOperation> theirs, MergeChoice choice) {
        InMemoryProject workspace = library();
        mine.forEach(op -> op.apply(workspace));
        InMemoryProject head = library();
        theirs.forEach(op -> op.apply(head));
        HeadlessMergePolicy policy = decision -> {
            asked++;
            return choice;
        };
        for (ConflictDetector detector : List.of(ConflictDetector.reservationBacked(FeatureConflictPolicy.defaults()))) {
            assertEquals(new Merger().merge(copy(workspace), mine, theirs, decision -> choice).decisions().size(),
                    new Merger(detector).merge(copy(workspace), mine, theirs, decision -> choice).decisions().size(),
                    "both detectors ask the same");
        }

        MergeResult result = new Merger().withContainment((type, feature) -> feature.equals("books"))
                .merge(workspace, mine, theirs, policy);

        assertFalse(result.isAborted());
        ChangePackage pending = new ChangePackage(result.mergedPending(), new LogMessage("u", Instant.EPOCH, "m"));
        pending.apply(head);
        assertEquals(head, workspace, "the workspace is what the server will hold");
        return workspace;
    }

    private static InMemoryProject copy(InMemoryProject project) {
        return (InMemoryProject) project.copy();
    }

    private static InMemoryProject library() {
        InMemoryProject project = new InMemoryProject();
        shelf(project, SHELF, BOOK);
        shelf(project, NEXT, OTHER);
        project.element(BOOK).references("cites").add(OTHER);
        project.element(BOOK).references("sequel").add(OTHER);
        project.element(OTHER).references("citedBy").add(BOOK);
        return project;
    }

    private static void shelf(InMemoryProject project, ModelElementId shelf, ModelElementId book) {
        project.addElement(ModelElement.create(shelf, "Shelf"));
        project.addElement(ModelElement.create(book, "Book"));
        project.element(shelf).references("books").add(book);
    }

    private static AbstractOperation edit(AbstractOperation... parts) {
        return new CompositeOperation(List.of(parts));
    }

    private static AbstractOperation cut(ModelElementId shelf, ModelElementId book) {
        return edit(remove(shelf, "books", book), delete(book));
    }

    private static AbstractOperation create(ModelElementId id) {
        return new CreateDeleteOperation(ModelElement.create(id, "Book"), false);
    }

    private static AbstractOperation delete(ModelElementId... ids) {
        InMemoryProject held = library();
        for (ModelElementId id : ids) {
            held.element(id).references("books").retainAll(List.of(ids)); // one taken off before isn't on it any more
        }
        return new CreateDeleteOperation(List.of(ids).stream().map(held::element).toList(), true);
    }

    private static AbstractOperation move(ModelElementId book, ModelElementId from, ModelElementId to) {
        return new ReparentOperation(book, from, "books", 0, to, "books", to.equals(NEXT) && book.equals(BOOK) ? 1 : 0);
    }

    private static AbstractOperation add(ModelElementId owner, String feature, ModelElementId value) {
        return new MultiReferenceOperation(owner, feature, true, 0, List.of(value));
    }

    private static AbstractOperation remove(ModelElementId owner, String feature, ModelElementId value) {
        return new MultiReferenceOperation(owner, feature, false, 0, List.of(value));
    }
}
