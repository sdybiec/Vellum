package com.humanfactor.emf.repository.conflict;

import com.humanfactor.emf.repository.merge.AbortOnHardConflictPolicy;
import com.humanfactor.emf.repository.merge.MergeResult;
import com.humanfactor.emf.repository.merge.Merger;
import com.humanfactor.emf.repository.merge.PreferLocalPolicy;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.ReparentOperation;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A reparent <b>names both its parents</b> to the conflict strategy, and uses the one it moves into: a concurrent delete
 * of that one is graded rather than ignored. A delete of the one it moves out of takes nothing away from it.
 *
 * <h2>The defect this was written for</h2>
 * {@link ReparentOperation} carefully overrides {@code involvedModelElements()} to name the child and both
 * containers, and its javadoc says why: everything that asks what an operation <em>reaches</em> has to see the
 * parents. {@link FineGrainedConflictStrategy} asks exactly that question — and asks it through its own private
 * {@code referencedIds}, a second, independent reader of "what ids does this operation name" that knew nothing
 * about the new operation.
 *
 * <p>So {@code refersTo(reparent, id)} matched only the child, via {@code modelElementId()}. The delete-vs-reference
 * rule is written in terms of {@code refersToAny}, which meant <b>a delete of a reparent's parent did not conflict
 * with the reparent</b>. The merge graded nothing, kept the reparent, and applied it to a state whose old parent had
 * gone — where it is a no-op, because a reparent that cannot find its child declines to half-move it. The client had
 * already applied the move at record time, so the client kept an edge the committed package never carried.
 *
 * <p>Found by the torture harness, not by reasoning: a reparent-emitting generator diverged one seed in fifty, with
 * a child left present and contained by nothing. It is the same defect class this branch has now hit five times —
 * a new edge or operation, and a reader that was never taught about it — and the previous four were all walkers
 * over the four edge-bearing structures. This one is a walker over <em>operations</em>.
 */
class AReparentNamesBothParentsTest {

    private static final ModelElementId OLD_PARENT = ModelElementId.fromString("old");
    private static final ModelElementId NEW_PARENT = ModelElementId.fromString("new");
    private static final ModelElementId CHILD = ModelElementId.fromString("child");

    private final FineGrainedConflictStrategy strategy = new FineGrainedConflictStrategy();

    private static InMemoryProject seeded() {
        InMemoryProject project = new InMemoryProject();
        ModelElement old = ModelElement.create(OLD_PARENT, "Node");
        old.references("parts").add(CHILD);
        project.addElement(old);
        project.addElement(ModelElement.create(NEW_PARENT, "Node"));
        project.addElement(ModelElement.create(CHILD, "Node"));
        return project;
    }

    private static ReparentOperation move() {
        return new ReparentOperation(CHILD, OLD_PARENT, "parts", 0, NEW_PARENT, "parts", 0);
    }

    private static CreateDeleteOperation deleteOf(ModelElementId id) {
        return new CreateDeleteOperation(ModelElement.create(id, "Node"), true);
    }

    @Test
    void deletingTheContainerAReparentMovesIntoIsAConflict() {
        assertNotEquals(Severity.NONE, strategy.conflicts(deleteOf(NEW_PARENT), move()),
                "the reparent writes the new parent's containment feature, so a delete of it is delete-vs-edit");
    }

    @Test
    void deletingTheContainerAReparentMovesOutOfIsNoConflict() {
        assertEquals(Severity.NONE, strategy.conflicts(deleteOf(OLD_PARENT), move()),
                "the child is leaving it, and a delete that meant the child too names the child");
    }

    /** It was one, because the kept move found no old parent and did nothing. Now the child arrives. */
    @Test
    void aMoveOutOfADeletedContainerStillArrives() {
        Project workspace = seeded();
        move().apply(workspace);

        MergeResult result = new Merger().merge(workspace, List.of(move()), List.of(deleteOf(OLD_PARENT)),
                new AbortOnHardConflictPolicy());

        assertTrue(result.isMerged());
        assertEquals(List.of(CHILD), workspace.element(NEW_PARENT).references("parts"));
        Project head = seeded();
        deleteOf(OLD_PARENT).apply(head);
        result.mergedPending().forEach(op -> op.apply(head));
        assertEquals(head, workspace);
    }

    @Test
    void deletingTheMovedChildIsAConflict() {
        assertNotEquals(Severity.NONE, strategy.conflicts(deleteOf(CHILD), move()),
                "this one always worked, because the child is the operation's modelElementId()");
    }

    /**
     * The property the grading exists to protect: after a merge, the workspace equals the merged pending replayed
     * on the state the incoming span produced. That is the Merger's own contract, and it is what divergence
     * actually means — the client keeping an effect its committed package does not carry.
     */
    @Test
    void theWorkspaceEqualsItsOwnCommittedPackage() {
        Project base = seeded();
        Project workspace = base.copy();
        List<AbstractOperation> local = new ArrayList<>(List.of(move()));
        local.get(0).apply(workspace); // the recorder mutates at record time, as ApiChangeRecorder does

        List<AbstractOperation> incoming = List.of(deleteOf(NEW_PARENT));
        MergeResult result = new Merger().merge(workspace, local, incoming, new PreferLocalPolicy());

        Project replayed = base.copy();
        for (AbstractOperation op : incoming) {
            op.apply(replayed);
        }
        for (AbstractOperation op : result.mergedPending()) {
            op.apply(replayed);
        }
        assertEquals(replayed, workspace,
                "the workspace must be reproducible from the package it is about to commit; when it is not, every "
                        + "other replica ends up somewhere the author never sees");
    }
}
