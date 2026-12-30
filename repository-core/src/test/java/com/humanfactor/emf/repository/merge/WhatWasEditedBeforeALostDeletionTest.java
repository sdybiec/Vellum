package com.humanfactor.emf.repository.merge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import com.humanfactor.emf.repository.operation.ReparentOperation;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/** What a comparison of versions alone would lose or get wrong, because only the edits tell it. */
class WhatWasEditedBeforeALostDeletionTest {

    private final InMemoryProject base = new InMemoryProject();

    WhatWasEditedBeforeALostDeletionTest() {
        for (String each : List.of("s1", "s2", "a")) {
            base.addElement(ModelElement.create(id(each), "Any"));
        }
        base.element(id("s1")).references("books").add(id("a"));
        base.element(id("a")).setAttribute("title", "old");
        base.element(id("a")).setAttribute("pages", 1);
    }

    @Test
    void aRenameBeforeADeletionThatLosesIsKept() {
        List<AbstractOperation> mine = List.of(set("title", "old", "new"), set("pages", 1, 2), delete("s1", "new", 2));
        Project merged = merge(mine, List.of(set("pages", 1, 3)), MergeChoice.ACCEPT_INCOMING);
        assertEquals("new", merged.element(id("a")).getAttribute("title"));
        assertEquals(3, merged.element(id("a")).getAttribute("pages"), "they changed it too, and won");
        assertEquals(List.of(id("a")), merged.element(id("s1")).allReferences().get("books"));
    }

    @Test
    void aValueFirstSetBeforeADeletionThatLosesIsKept() {
        ModelElement gone = ModelElement.create(id("a"), "Any");
        base.element(id("a")).attributes().forEach(gone::setAttribute);
        gone.setAttribute("subtitle", "first");
        AbstractOperation out = ((CompositeOperation) delete("s1", "old", 1)).subOperations().get(0);
        List<AbstractOperation> mine = List.of(set("subtitle", null, "first"),
                new CompositeOperation(List.of(out, new CreateDeleteOperation(gone, true)), id("a")));
        Project merged = merge(mine, List.of(set("pages", 1, 3)), MergeChoice.ACCEPT_INCOMING);
        assertEquals("first", merged.element(id("a")).getAttribute("subtitle"), "in none of the three versions");
    }

    @Test
    void anEditThatWasUndoneAsksNothing() {
        List<AbstractOperation> mine = List.of(set("title", "old", "x"), set("title", "x", "old"));
        Project merged = merge(mine, List.of(set("title", "old", "theirs")), null);
        assertEquals("theirs", merged.element(id("a")).getAttribute("title"));
    }

    @Test
    void aMoveOutOfAShelfTheyDeleteIsKeptWithoutAsking() {
        AbstractOperation move = new ReparentOperation(id("a"), id("s1"), "books", 0, id("s2"), "books", 0);
        Project theirs = base.copy();
        AbstractOperation out = new ReparentOperation(id("a"), id("s1"), "books", 0, id("s2"), "books", 0);
        out.apply(theirs);
        AbstractOperation gone = new CreateDeleteOperation(theirs.element(id("s1")).deepCopy(), true);
        Project merged = merge(List.of(move), List.of(out, gone), null);
        assertFalse(merged.contains(id("s1")));
        assertEquals(List.of(id("a")), merged.element(id("s2")).allReferences().get("books"));
    }

    @Test
    void theEditsOfACommandStandOrFallTogether() {
        List<AbstractOperation> mine = List.of(new CompositeOperation(
                List.of(set("title", "old", "mine"), set("pages", 1, 9)), id("a")));
        Project merged = merge(mine, List.of(set("title", "old", "theirs")), MergeChoice.ACCEPT_INCOMING);
        assertEquals("theirs", merged.element(id("a")).getAttribute("title"));
        assertEquals(1, merged.element(id("a")).getAttribute("pages"));
    }

    /** An application's mistake that must not cost it the edit: the model never had it, but it is what a commit sends. */
    @Test
    void anEditRecordedButNeverAppliedIsStillAskedAboutAndKept() {
        for (MergeChoice choice : MergeChoice.values()) {
            Project workspace = base.copy();
            List<Decision> asked = new ArrayList<>();
            MergeResult result = new Merger().withStructure(EveryMergeOfASmallModelTest.FACTS).merge(workspace,
                    new ArrayList<>(List.of(set("title", "old", "mine"))), List.of(set("title", "old", "theirs")), d -> {
                asked.add(d);
                return choice;
            });
            assertTrue(result.isMerged());
            assertEquals(1, asked.size());
            assertEquals(choice == MergeChoice.ACCEPT_LOCAL ? "mine" : "theirs",
                    workspace.element(id("a")).getAttribute("title"));
        }
    }

    /** @param choice the answer to any question; null if there must be none */
    private Project merge(List<AbstractOperation> mine, List<AbstractOperation> theirs, MergeChoice choice) {
        Project workspace = base.copy();
        mine.forEach(edit -> edit.apply(workspace));
        MergeResult result = new Merger().withStructure(EveryMergeOfASmallModelTest.FACTS).merge(workspace,
                new ArrayList<>(mine), theirs, decision -> {
            assertTrue(choice != null, "asked about " + decision);
            return choice;
        });
        assertTrue(result.isMerged());
        Project head = base.copy();
        theirs.forEach(edit -> edit.apply(head));
        result.mergedPending().forEach(edit -> edit.apply(head));
        assertTrue(EveryMergeOfASmallModelTest.same(head, workspace));
        return workspace;
    }

    private static AbstractOperation set(String feature, Object from, Object to) {
        return new AttributeOperation(id("a"), feature, from, to);
    }

    private static AbstractOperation delete(String shelf, String title, int pages) {
        ModelElement gone = ModelElement.create(id("a"), "Any");
        gone.setAttribute("title", title);
        gone.setAttribute("pages", pages);
        return new CompositeOperation(List.of(new MultiReferenceOperation(id(shelf), "books", false, 0, List.of(id("a"))),
                new CreateDeleteOperation(gone, true)), id("a"));
    }

    private static ModelElementId id(String id) {
        return EveryMergeOfASmallModelTest.id(id);
    }
}
