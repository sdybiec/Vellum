package com.humanfactor.emf.repository.merge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.humanfactor.emf.repository.model.InMemoryModelElement;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import com.humanfactor.emf.repository.operation.ReparentOperation;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** My commit reached the server and its answer did not reach me, so what I made is in theirs too, and I went on. */
class BothSidesHaveANewElementTest {

    private static final String BOOKS = "books";

    private final Project base = new InMemoryProject();

    /**
     * I made a shelf with a room in it, and then put the shelf in the room. Theirs still has the room in the shelf. Only the
     * room's place is asked about, and theirs with my place for the shelf would be a loop, which another question settles.
     */
    @ParameterizedTest
    @EnumSource(names = {"ACCEPT_LOCAL", "ACCEPT_INCOMING"})
    void whatITurnedInsideOut(MergeChoice choice) {
        base.addElement(new InMemoryModelElement(id("house"), "House"));
        List<AbstractOperation> landed = List.of(create("shelf"), create("room"), into("shelf", 0, "room"));
        List<AbstractOperation> mine = new ArrayList<>(landed);
        mine.add(new ReparentOperation(id("room"), id("shelf"), BOOKS, 0, id("house"), BOOKS, 0));
        mine.add(into("room", 0, "shelf"));
        Project merged = merge(mine, landed, choice);
        boolean isMine = choice == MergeChoice.ACCEPT_LOCAL;
        assertEquals(isMine ? List.of(id("room")) : List.of(), merged.element(id("house")).references(BOOKS));
        assertEquals(isMine ? List.of(id("shelf")) : List.of(), merged.element(id("room")).references(BOOKS));
        assertEquals(isMine ? List.of() : List.of(id("room")), merged.element(id("shelf")).references(BOOKS));
    }

    @Test
    void whatIAddedSinceStays() {
        base.addElement(new InMemoryModelElement(id("house"), "House"));
        List<AbstractOperation> landed = List.of(create("room"), into("house", 0, "room"));
        List<AbstractOperation> mine = new ArrayList<>(landed);
        mine.add(create("shelf"));
        mine.add(into("room", 0, "shelf"));
        Project merged = merge(mine, landed, MergeChoice.ACCEPT_INCOMING);
        assertEquals(List.of(id("shelf")), merged.element(id("room")).references(BOOKS));
        assertEquals(List.of(id("room")), merged.element(id("house")).references(BOOKS));
    }

    private Project merge(List<AbstractOperation> mine, List<AbstractOperation> theirs, MergeChoice choice) {
        Project workspace = base.copy();
        mine.forEach(op -> op.apply(workspace));
        MergeResult result = assertTimeoutPreemptively(Duration.ofSeconds(20), () -> new Merger()
                .withStructure(EveryMergeOfASmallModelTest.FACTS).merge(workspace, mine, theirs, decision -> choice));
        Project server = base.copy();
        theirs.forEach(op -> op.apply(server));
        result.mergedPending().forEach(op -> op.apply(server));
        for (ModelElementId id : workspace.elementIds()) {
            assertEquals(workspace.element(id).references(BOOKS), server.element(id).references(BOOKS), id.value());
        }
        return workspace;
    }

    private static AbstractOperation create(String id) {
        return new CreateDeleteOperation(List.of(new InMemoryModelElement(id(id), "Any")), false);
    }

    private static AbstractOperation into(String holder, int index, String child) {
        return new MultiReferenceOperation(id(holder), BOOKS, true, index, List.of(id(child)));
    }

    private static ModelElementId id(String id) {
        return ModelElementId.fromString(id);
    }
}
