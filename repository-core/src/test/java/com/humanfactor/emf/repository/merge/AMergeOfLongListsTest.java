package com.humanfactor.emf.repository.merge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.humanfactor.emf.repository.model.InMemoryModelElement;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.MReferenceMoveOperation;
import com.humanfactor.emf.repository.operation.MultiAttributeOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A few edits near the end of a list of 100,000, and a question, so that the pending edits are written anew. Each takes
 * about a second. A search of the list for each of its members takes minutes, so the limit is no matter of a fast machine.
 * The move is the exception: it is here for its result.
 */
class AMergeOfLongListsTest {

    private static final int BOOKS = 100_000;
    private static final Duration LIMIT = Duration.ofSeconds(60);
    private static final ModelElementId SHELF = id("shelf");

    @Test
    void manyBooksAddedAtTheEnd() {
        List<AbstractOperation> mine = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            ModelElement book = book("new" + i);
            mine.add(new CompositeOperation(List.of(new CreateDeleteOperation(List.of(book), false),
                    new MultiReferenceOperation(SHELF, "books", true, BOOKS + i, List.of(book.id()))), book.id()));
        }
        Project merged = merge(shelf("books"), mine, List.of());
        assertEquals(id("new29"), merged.element(SHELF).references("books").get(BOOKS + 29));
    }

    @Test
    void aMoveNearTheEnd() {
        Project merged = merge(shelf("books"), List.of(new MReferenceMoveOperation(SHELF, "books", id("b" + (BOOKS - 10)),
                BOOKS - 10, BOOKS - 5)), List.of());
        assertEquals(id("b" + (BOOKS - 10)), merged.element(SHELF).references("books").get(BOOKS - 5));
    }

    @Test
    void linksAddedAndRemovedNearTheEnd() {
        Project merged = merge(shelf("see"),
                List.of(new MultiReferenceOperation(SHELF, "see", false, BOOKS - 10, List.of(id("b" + (BOOKS - 10))))),
                List.of(new MultiReferenceOperation(SHELF, "see", true, BOOKS, List.of(SHELF))));
        assertEquals(BOOKS, merged.element(SHELF).references("see").size());
        assertEquals(SHELF, merged.element(SHELF).references("see").get(BOOKS - 1));
    }

    @Test
    void valuesAddedAndRemovedNearTheEnd() {
        Project base = shelf("books");
        for (int i = 0; i < BOOKS; i++) {
            base.element(SHELF).attributeValues("tags").add("t" + i);
        }
        Project merged = merge(base, List.of(new MultiAttributeOperation(SHELF, "tags", false, BOOKS - 10, List.of("t" + (BOOKS - 10)))),
                List.of(new MultiAttributeOperation(SHELF, "tags", true, BOOKS, List.of("last"))));
        assertEquals(BOOKS, merged.element(SHELF).attributeValues("tags").size());
        assertEquals("last", merged.element(SHELF).attributeValues("tags").get(BOOKS - 1));
    }

    @Test
    void manyQuestions() {
        List<AbstractOperation> mine = new ArrayList<>();
        List<AbstractOperation> theirs = new ArrayList<>();
        for (int i = 1; i <= 30_000; i++) {
            mine.add(new AttributeOperation(id("b" + i), "title", "b" + i, "mine"));
            theirs.add(new AttributeOperation(id("b" + i), "title", "b" + i, "theirs"));
        }
        Project merged = merge(shelf("books"), mine, theirs);
        assertEquals("mine", merged.element(id("b30000")).getAttribute("title"));
    }

    /** Merges these edits and another title each for the first book, mine being chosen, and checks what the server gets. */
    private static Project merge(Project base, List<AbstractOperation> mine, List<AbstractOperation> theirs) {
        List<AbstractOperation> my = new ArrayList<>(List.of(new AttributeOperation(id("b0"), "title", "b0", "mine")));
        my.addAll(mine);
        List<AbstractOperation> their = new ArrayList<>(List.of(new AttributeOperation(id("b0"), "title", "b0", "theirs")));
        their.addAll(theirs);
        Project workspace = base.copy();
        my.forEach(op -> op.apply(workspace));
        MergeResult result = assertTimeoutPreemptively(LIMIT, () -> new Merger().withStructure(EveryMergeOfASmallModelTest.FACTS)
                .merge(workspace, my, their, decision -> MergeChoice.ACCEPT_LOCAL));
        assertEquals("mine", workspace.element(id("b0")).getAttribute("title"));
        Project server = base.copy();
        their.forEach(op -> op.apply(server));
        result.mergedPending().forEach(op -> op.apply(server));
        for (String list : List.of("books", "see")) {
            assertEquals(server.element(SHELF).references(list), workspace.element(SHELF).references(list));
        }
        assertEquals(server.element(SHELF).attributeValues("tags"), workspace.element(SHELF).attributeValues("tags"));
        return workspace;
    }

    private static Project shelf(String list) {
        Project project = new InMemoryProject();
        project.addElement(new InMemoryModelElement(SHELF, "Shelf"));
        for (int i = 0; i < BOOKS; i++) {
            project.addElement(book("b" + i));
            project.element(SHELF).references(list).add(id("b" + i));
        }
        return project;
    }

    private static ModelElement book(String id) {
        ModelElement book = new InMemoryModelElement(id(id), "Book");
        book.setAttribute("title", id);
        return book;
    }

    private static ModelElementId id(String id) {
        return ModelElementId.fromString(id);
    }
}
