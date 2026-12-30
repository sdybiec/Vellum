package com.humanfactor.emf.repository.merge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import com.humanfactor.emf.repository.operation.SingleReferenceOperation;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Phase 2b of the {@link Merger} — cross-element integrity reconciliation (spec §9.3). A delete is authoritative:
 * a reference left naming a merge-deleted element is scrubbed (delete-vs-reference), and a kept local delete the
 * incoming span already applied is dropped (concurrent double-delete), so the merged pending is a server-valid,
 * dangling-free change package and every replica converges to the same referentially-consistent state.
 *
 * <p>Each test also checks the load-bearing invariant that the returned {@code mergedPending}, replayed on the
 * post-incoming server state, reproduces the merged workspace — i.e. what the client would re-commit matches what
 * it holds locally.
 */
class MergeIntegrityReconciliationTest {

    private final ModelElementId book = ModelElementId.fromString("book");
    private final ModelElementId author = ModelElementId.fromString("author");
    private final Merger merger = new Merger();

    private InMemoryProject base() {
        InMemoryProject p = new InMemoryProject();
        ModelElement b = ModelElement.create(book, "Book");
        b.setAttribute("title", "orig");
        p.addElement(b);
        p.addElement(ModelElement.create(author, "Author"));
        return p;
    }

    /** Applies local ops onto a fresh base to build the workspace the merge starts from. */
    private InMemoryProject workspaceWith(List<AbstractOperation> local) {
        InMemoryProject ws = base();
        for (AbstractOperation op : local) {
            op.apply(ws);
        }
        return ws;
    }

    /** The server state a replica at head would hold: base + the incoming span. */
    private InMemoryProject headWith(List<AbstractOperation> incoming) {
        InMemoryProject head = base();
        for (AbstractOperation op : incoming) {
            op.apply(head);
        }
        return head;
    }

    /** Replaying mergedPending on the post-incoming head must reproduce the merged workspace. */
    private void assertPendingReproducesWorkspace(List<AbstractOperation> incoming,
                                                  List<AbstractOperation> mergedPending, InMemoryProject workspace) {
        InMemoryProject replay = headWith(incoming);
        for (AbstractOperation op : mergedPending) {
            op.apply(replay);
        }
        assertEquals(workspace, replay, "committing mergedPending onto head must reproduce the local workspace");
    }

    /** The edit that created it also names the author, so it conflicts and is rejected; the later delete is kept. */
    @Test
    void aKeptDeleteDoesNotNameAnElementWhoseCreateWasRejected() {
        ModelElementId note = ModelElementId.fromString("note");
        ModelElement held = ModelElement.create(note, "Note");
        List<AbstractOperation> local = new ArrayList<>(List.of(
                new CompositeOperation(List.of(new CreateDeleteOperation(held, false),
                        new MultiReferenceOperation(book, "notes", true, 0, List.of(note)),
                        new AttributeOperation(author, "name", null, "mine"))),
                new CompositeOperation(List.of(new CreateDeleteOperation(
                        List.of(ModelElement.create(book, "Book"), held), true)))));
        List<AbstractOperation> incoming = List.of(new CreateDeleteOperation(ModelElement.create(book, "Book"), true),
                new AttributeOperation(author, "name", null, "theirs"));
        InMemoryProject ws = workspaceWith(local);

        MergeResult r = merger.merge(ws, local, incoming, new PreferIncomingPolicy());

        assertTrue(r.isMerged());
        assertEquals(List.of(), r.mergedPending(), "nothing is left to delete");
        assertPendingReproducesWorkspace(incoming, r.mergedPending(), ws);
    }

    @Test
    void deleteVsMultiReferenceScrubsTheDanglingValueUnderPreferLocal() {
        AbstractOperation addRef = new MultiReferenceOperation(book, "tags", true, 0, List.of(author));
        List<AbstractOperation> local = new ArrayList<>(List.of(addRef));
        List<AbstractOperation> incoming = List.of(new CreateDeleteOperation(ModelElement.create(author, "Author"), true));
        InMemoryProject ws = workspaceWith(local);

        MergeResult r = merger.merge(ws, local, incoming, new PreferLocalPolicy());

        assertTrue(r.isMerged());
        assertFalse(ws.contains(author), "the incoming delete wins existence");
        assertTrue(ws.element(book).references("tags").isEmpty(), "the dangling reference is scrubbed");
        assertPendingReproducesWorkspace(incoming, r.mergedPending(), ws);
    }

    @Test
    void deleteVsSingleReferenceScrubsTheDanglingValueUnderPreferLocal() {
        AbstractOperation setRef = new SingleReferenceOperation(book, "writtenBy", null, author);
        List<AbstractOperation> local = new ArrayList<>(List.of(setRef));
        List<AbstractOperation> incoming = List.of(new CreateDeleteOperation(ModelElement.create(author, "Author"), true));
        InMemoryProject ws = workspaceWith(local);

        MergeResult r = merger.merge(ws, local, incoming, new PreferLocalPolicy());

        assertTrue(r.isMerged());
        assertFalse(ws.contains(author));
        assertTrue(ws.element(book).references("writtenBy").isEmpty(), "the dangling single reference is scrubbed");
        assertPendingReproducesWorkspace(incoming, r.mergedPending(), ws);
    }

    @Test
    void concurrentDoubleDeleteDropsTheRedundantLocalDelete() {
        // Two actors delete 'author' concurrently: this is not even flagged as a conflict, so the local delete is
        // never rejected. Phase 2b must drop it, or the server rejects the re-commit as "delete of unknown element".
        AbstractOperation deleteLocal = new CreateDeleteOperation(ModelElement.create(author, "Author"), true);
        List<AbstractOperation> local = new ArrayList<>(List.of(deleteLocal));
        List<AbstractOperation> incoming = List.of(new CreateDeleteOperation(ModelElement.create(author, "Author"), true));
        InMemoryProject ws = workspaceWith(local);

        MergeResult r = merger.merge(ws, local, incoming, new PreferLocalPolicy());

        assertTrue(r.isMerged());
        assertFalse(ws.contains(author));
        assertTrue(r.mergedPending().isEmpty(), "the redundant local delete is dropped from pending");
        assertPendingReproducesWorkspace(incoming, r.mergedPending(), ws);
    }

    @Test
    void aRedundantDeleteNestedInaCompositeIsStripped() {
        // A well-behaved delete of a referenced element is recorded as a composite (scrub inbound refs, then delete),
        // so a concurrent double-delete leaves the redundant delete NESTED. The reconciliation must descend into the
        // composite and strip it, or the server rejects the re-commit with "delete of unknown element".
        AbstractOperation edit = new AttributeOperation(book, "note", null, "touched");
        AbstractOperation deleteAuthor = new CreateDeleteOperation(ModelElement.create(author, "Author"), true);
        AbstractOperation composite = new CompositeOperation(List.of(edit, deleteAuthor));
        List<AbstractOperation> local = new ArrayList<>(List.of(composite));
        List<AbstractOperation> incoming = List.of(new CreateDeleteOperation(ModelElement.create(author, "Author"), true));
        InMemoryProject ws = workspaceWith(local);

        MergeResult r = merger.merge(ws, local, incoming, new PreferLocalPolicy());

        assertTrue(r.isMerged());
        assertFalse(ws.contains(author));
        assertEquals("touched", ws.element(book).getAttribute("note"), "the composite's non-delete work survives");
        assertFalse(containsDelete(r.mergedPending(), author), "no delete of author survives — nested or not");
        assertPendingReproducesWorkspace(incoming, r.mergedPending(), ws);
    }

    private static boolean containsDelete(List<AbstractOperation> ops, ModelElementId id) {
        for (AbstractOperation op : ops) {
            if (op instanceof CreateDeleteOperation cd && cd.isDelete() && cd.modelElementId().equals(id)) {
                return true;
            }
            if (op instanceof CompositeOperation c && containsDelete(c.subOperations(), id)) {
                return true;
            }
        }
        return false;
    }

    @Test
    void aSoloLocalDeleteSurvivesWhenTheIncomingSpanDidNotDeleteIt() {
        // Guard against over-eager filtering: incoming does NOT delete 'author', so the local delete is legitimate.
        AbstractOperation deleteLocal = new CreateDeleteOperation(ModelElement.create(author, "Author"), true);
        List<AbstractOperation> local = new ArrayList<>(List.of(deleteLocal));
        List<AbstractOperation> incoming = List.of(new AttributeOperation(book, "title", "orig", "incoming"));
        InMemoryProject ws = workspaceWith(local);

        MergeResult r = merger.merge(ws, local, incoming, new PreferLocalPolicy());

        assertTrue(r.isMerged());
        assertFalse(ws.contains(author), "the solo local delete still applies");
        assertEquals(1, r.mergedPending().size(), "a legitimate delete is kept in pending");
        assertPendingReproducesWorkspace(incoming, r.mergedPending(), ws);
    }

    @Test
    void aLocalCreateThenDeleteOfaFreshElementIsPreserved() {
        // The redundant-delete filter keys on what the incoming span deleted, so a local create+delete pair (whose id
        // the incoming span never saw) is left intact — dropping only its delete would leak the created element.
        ModelElementId fresh = ModelElementId.fromString("fresh");
        AbstractOperation create = new CreateDeleteOperation(ModelElement.create(fresh, "Note"), false);
        AbstractOperation delete = new CreateDeleteOperation(ModelElement.create(fresh, "Note"), true);
        List<AbstractOperation> local = new ArrayList<>(List.of(create, delete));
        List<AbstractOperation> incoming = List.of(new AttributeOperation(book, "title", "orig", "incoming"));
        InMemoryProject ws = workspaceWith(local);

        MergeResult r = merger.merge(ws, local, incoming, new PreferLocalPolicy());

        assertTrue(r.isMerged());
        assertFalse(ws.contains(fresh), "created then deleted locally — absent");
        assertEquals(2, r.mergedPending().size(), "both the create and its delete are kept");
        assertPendingReproducesWorkspace(incoming, r.mergedPending(), ws);
    }
}
