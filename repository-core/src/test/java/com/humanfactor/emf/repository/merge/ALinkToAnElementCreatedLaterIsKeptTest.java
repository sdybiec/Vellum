package com.humanfactor.emf.repository.merge;

import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import com.humanfactor.emf.repository.operation.SingleReferenceOperation;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A kept edit may name an element that a later edit of the same batch creates. EMF records that order when a new object
 * is linked to an existing one, by a two-way reference, before it is put in the model.
 */
class ALinkToAnElementCreatedLaterIsKeptTest {

    private static final ModelElementId DAY = ModelElementId.fromString("day");
    private static final ModelElementId RACE = ModelElementId.fromString("race");
    private static final ModelElementId SLOT = ModelElementId.fromString("slot");
    private static final ModelElementId GONE = ModelElementId.fromString("gone");

    private static final List<AbstractOperation> INCOMING = List.of(
            new CreateDeleteOperation(ModelElement.create(ModelElementId.fromString("theirs"), "Slot"), false),
            new MultiReferenceOperation(DAY, "slots", false, null, true, 0,
                    List.of(ModelElementId.fromString("theirs"))));

    private static InMemoryProject base() {
        InMemoryProject project = new InMemoryProject();
        project.addElement(ModelElement.create(DAY, "Day"));
        project.addElement(ModelElement.create(RACE, "Race"));
        return project;
    }

    private static AbstractOperation createSlot() {
        ModelElement slot = ModelElement.create(SLOT, "Slot");
        slot.references("race").add(RACE);
        return new CreateDeleteOperation(slot, false);
    }

    private static AbstractOperation putInTheDay() {
        return new MultiReferenceOperation(DAY, "slots", false, null, true, 0, List.of(SLOT));
    }

    /** Merges {@code local} over the incoming span, and checks that the package it commits reproduces the workspace. */
    private static InMemoryProject merged(List<AbstractOperation> local) {
        InMemoryProject workspace = base();
        local.forEach(op -> op.apply(workspace));
        MergeResult result = new Merger().merge(workspace, local, INCOMING, new PreferLocalPolicy());
        InMemoryProject head = base();
        INCOMING.forEach(op -> op.apply(head));
        result.mergedPending().forEach(op -> op.apply(head));
        assertEquals(head, workspace);
        return workspace;
    }

    @Test
    void aSingleValuedEnd() {
        InMemoryProject workspace = merged(List.of(
                new SingleReferenceOperation(RACE, "slot", true, "race", null, SLOT), createSlot(), putInTheDay()));
        assertEquals(List.of(SLOT), workspace.element(RACE).references("slot"), "both ends of the pair");
        assertEquals(List.of(RACE), workspace.element(SLOT).references("race"));
    }

    @Test
    void aManyValuedEndInOneComposite() {
        InMemoryProject workspace = merged(List.of(new CompositeOperation(List.of(
                new MultiReferenceOperation(RACE, "slot", true, "race", true, 0, List.of(SLOT)), createSlot(),
                putInTheDay()))));
        assertEquals(List.of(SLOT), workspace.element(RACE).references("slot"));
    }

    /** Created before the link and deleted since: nothing brings it back, so the link is still one to an absent element. */
    @Test
    void aLinkToAnElementAlreadyDeletedAgainIsDropped() {
        ModelElement gone = ModelElement.create(GONE, "Slot");
        InMemoryProject workspace = merged(List.of(new CreateDeleteOperation(gone, false),
                new CreateDeleteOperation(gone, true),
                new SingleReferenceOperation(RACE, "slot", true, "race", null, GONE)));
        assertEquals(List.of(), workspace.element(RACE).references("slot"));
    }
}
