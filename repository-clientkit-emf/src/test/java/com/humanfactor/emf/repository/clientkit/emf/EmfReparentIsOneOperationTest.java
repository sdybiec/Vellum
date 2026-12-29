package com.humanfactor.emf.repository.clientkit.emf;

import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import com.humanfactor.emf.repository.operation.ReparentOperation;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.eclipse.emf.ecore.xmi.XMIResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Dragging a node from one parent to another in a live EMF model records <b>one</b> {@link ReparentOperation}.
 *
 * <h2>What it recorded before</h2>
 * Four operations, and the middle two are the interesting part: unlink from the old parent, <b>delete</b> the
 * child, <b>re-create</b> it, link to the new parent. It replays to the right state, so nothing was failing — but
 * a move was indistinguishable in the history from destroying an element and making a new one with the same id,
 * and the two multi-reference ops sat on two different owners, which is exactly the shape the conflict detector
 * cannot pair. Two EMF users dragging one node to two different parents produced eight operations and zero
 * decisions.
 *
 * <h2>How the translation knows</h2>
 * It asks EMF. By the time a containment REMOVE is <em>delivered</em>, the object is already attached to its new
 * parent, so {@code eContainer()} names the destination — and is {@code null} for a genuine removal. The negative
 * controls below are the other half of that claim: a plain delete and a plain create still record what they did.
 */
class EmfReparentIsOneOperationTest {

    private EPackage pkg;
    private EClass node;
    private EReference parts;
    private EReference annex;
    private EReference seeAlso; // a cross-reference, not containment

    private XMIResource resource;
    private ProjectSpace ps;
    private EmfElementIds ids;

    @BeforeEach
    void setUp() {
        EcoreFactory f = EcoreFactory.eINSTANCE;
        pkg = f.createEPackage();
        pkg.setName("lib");
        pkg.setNsURI("http://example.org/reparent");
        pkg.setNsPrefix("lib");
        node = f.createEClass();
        node.setName("Node");
        pkg.getEClassifiers().add(node);
        parts = containment(f, "parts");
        annex = containment(f, "annex");
        seeAlso = f.createEReference();
        seeAlso.setName("seeAlso");
        seeAlso.setEType(node);
        seeAlso.setUpperBound(-1);
        node.getEStructuralFeatures().add(seeAlso);

        ResourceSet rs = new EmfModelMapper().newResourceSet(pkg);
        resource = (XMIResource) rs.createResource(URI.createURI("live.xmi"));
        ids = new EmfElementIds(resource);
        ps = new ProjectSpace("p", new InMemoryProject());
        new NotificationChangeRecorder(resource).install(ps);
    }

    private EReference containment(EcoreFactory f, String name) {
        EReference r = f.createEReference();
        r.setName(name);
        r.setEType(node);
        r.setContainment(true);
        r.setUpperBound(-1);
        node.getEStructuralFeatures().add(r);
        return r;
    }

    @SuppressWarnings("unchecked")
    private static List<EObject> listOf(EObject owner, EReference reference) {
        return (List<EObject>) owner.eGet(reference);
    }

    /** Operations recorded since {@code from}, so a test asserts on its own edit rather than on the fixture. */
    private List<AbstractOperation> since(int from) {
        List<AbstractOperation> all = ps.pendingOperations();
        return List.copyOf(all.subList(from, all.size()));
    }

    private int mark() {
        return ps.pendingOperations().size();
    }

    @Test
    void movingAChildBetweenParentsIsOneOperation() {
        EObject oldParent = EcoreUtil.create(node);
        EObject newParent = EcoreUtil.create(node);
        EObject child = EcoreUtil.create(node);
        resource.getContents().add(oldParent);
        resource.getContents().add(newParent);
        listOf(oldParent, parts).add(EcoreUtil.create(node)); // a sibling, so the child is not at index 0
        listOf(oldParent, parts).add(child);
        int mark = mark();

        listOf(newParent, parts).add(child);

        List<AbstractOperation> ops = since(mark);
        assertEquals(1, ops.size(), "one operation, not unlink + delete + create + link: " + ops);
        ReparentOperation move = assertInstanceOf(ReparentOperation.class, ops.get(0));
        assertEquals(ids.of(child), move.child());
        assertEquals(ids.of(oldParent), move.oldParent());
        assertEquals("parts", move.oldFeature());
        assertEquals(1, move.oldIndex(), "the index it actually left from");
        assertEquals(ids.of(newParent), move.newParent());
        assertEquals("parts", move.newFeature());
        assertEquals(0, move.newIndex());
    }

    @Test
    void movingAChildToAnotherFeatureOnTheSameParentIsAlsoOneOperation() {
        EObject parent = EcoreUtil.create(node);
        EObject child = EcoreUtil.create(node);
        resource.getContents().add(parent);
        listOf(parent, parts).add(child);
        int mark = mark();

        listOf(parent, annex).add(child);

        List<AbstractOperation> ops = since(mark);
        assertEquals(1, ops.size(), ops.toString());
        ReparentOperation move = assertInstanceOf(ReparentOperation.class, ops.get(0));
        assertEquals(ids.of(parent), move.oldParent());
        assertEquals(ids.of(parent), move.newParent(), "same owner, and still a containment change");
        assertEquals("parts", move.oldFeature());
        assertEquals("annex", move.newFeature());
    }

    @Test
    void movingTwoChildrenAtOnceIsTwoOperations() {
        EObject oldParent = EcoreUtil.create(node);
        EObject newParent = EcoreUtil.create(node);
        EObject a = EcoreUtil.create(node);
        EObject b = EcoreUtil.create(node);
        resource.getContents().add(oldParent);
        resource.getContents().add(newParent);
        listOf(oldParent, parts).addAll(List.of(a, b));
        int mark = mark();

        listOf(newParent, parts).addAll(List.of(a, b)); // one REMOVE_MANY, one ADD_MANY

        List<AbstractOperation> ops = since(mark);
        assertEquals(2, ops.size(), "one per child moved, and no adds left over: " + ops);
        assertEquals(List.of(ids.of(a), ids.of(b)),
                ops.stream().map(op -> ((ReparentOperation) op).child()).toList());
        assertEquals(List.of(0, 1),
                ops.stream().map(op -> ((ReparentOperation) op).newIndex()).toList(),
                "each lands where it actually landed");
    }

    @Test
    void movingChildrenOfTwoParentsAtOnceIsOneOperationEach() {
        EObject oneParent = EcoreUtil.create(node);
        EObject otherParent = EcoreUtil.create(node);
        EObject newParent = EcoreUtil.create(node);
        EObject a = EcoreUtil.create(node);
        EObject b = EcoreUtil.create(node);
        resource.getContents().addAll(List.of(oneParent, otherParent, newParent));
        listOf(oneParent, parts).add(a);
        listOf(otherParent, parts).add(b);
        int mark = mark();

        listOf(newParent, parts).addAll(List.of(a, b)); // a REMOVE from each parent, then one ADD_MANY

        List<AbstractOperation> ops = since(mark);
        assertEquals(2, ops.size(), "one per child moved, and none created again: " + ops);
        assertEquals(List.of(ids.of(a), ids.of(b)),
                ops.stream().map(op -> ((ReparentOperation) op).child()).toList());
    }

    /** The same out of single-valued containments, which children leave by SET rather than by REMOVE. */
    @Test
    void movingTheOnlyChildrenOfTwoParentsAtOnceIsOneOperationEach() {
        EReference only = containment(EcoreFactory.eINSTANCE, "only");
        only.setUpperBound(1);
        EObject oneParent = EcoreUtil.create(node);
        EObject otherParent = EcoreUtil.create(node);
        EObject newParent = EcoreUtil.create(node);
        EObject a = EcoreUtil.create(node);
        EObject b = EcoreUtil.create(node);
        resource.getContents().addAll(List.of(oneParent, otherParent, newParent));
        oneParent.eSet(only, a);
        otherParent.eSet(only, b);
        int mark = mark();

        listOf(newParent, parts).addAll(List.of(a, b));

        List<AbstractOperation> ops = since(mark);
        assertEquals(List.of(ids.of(a), ids.of(b)), ops.stream()
                .filter(ReparentOperation.class::isInstance).map(op -> ((ReparentOperation) op).child()).toList());
        assertTrue(ops.stream().noneMatch(op -> op instanceof CreateDeleteOperation || op instanceof MultiReferenceOperation),
                "a move, and nothing created or linked a second time: " + ops);
    }

    /** A child that refers to its container changes that reference between the REMOVE and the ADD of its move. */
    @Test
    void movingChildrenThatReferToTheirContainerNeverCreatesThemAgain() {
        EcoreFactory f = EcoreFactory.eINSTANCE;
        EReference owned = containment(f, "owned");
        EReference owner = f.createEReference();
        owner.setName("owner");
        owner.setEType(node);
        node.getEStructuralFeatures().add(owner);
        owned.setEOpposite(owner);
        owner.setEOpposite(owned);
        EObject oldParent = EcoreUtil.create(node);
        EObject newParent = EcoreUtil.create(node);
        EObject a = EcoreUtil.create(node);
        EObject b = EcoreUtil.create(node);
        EObject c = EcoreUtil.create(node);
        resource.getContents().addAll(List.of(oldParent, newParent));
        listOf(oldParent, owned).addAll(List.of(a, b, c));
        int mark = mark();

        listOf(newParent, owned).add(a);
        listOf(newParent, owned).addAll(List.of(b, c));

        List<AbstractOperation> ops = since(mark);
        assertEquals(List.of(ids.of(a), ids.of(b), ids.of(c)), ops.stream()
                .filter(ReparentOperation.class::isInstance).map(op -> ((ReparentOperation) op).child()).toList());
        assertTrue(ops.stream().noneMatch(op -> op instanceof CreateDeleteOperation || op instanceof MultiReferenceOperation),
                "a move, and nothing created or linked a second time: " + ops);
    }

    @Test
    void replayingTheRecordedMoveReachesTheSameContainment() {
        EObject oldParent = EcoreUtil.create(node);
        EObject newParent = EcoreUtil.create(node);
        EObject child = EcoreUtil.create(node);
        resource.getContents().add(oldParent);
        resource.getContents().add(newParent);
        listOf(oldParent, parts).add(child);
        listOf(newParent, parts).add(child);

        InMemoryProject replayed = new InMemoryProject();
        for (AbstractOperation op : ps.pendingOperations()) {
            op.apply(replayed);
        }

        ModelElementId childId = ids.of(child);
        assertEquals(List.of(), replayed.element(ids.of(oldParent)).references("parts"));
        assertEquals(List.of(childId), replayed.element(ids.of(newParent)).references("parts"));
        assertTrue(replayed.contains(childId),
                "the child survives the move — the old recording deleted and re-created it, which replays to the "
                        + "same state and says something quite different about what happened");
    }

    // ---- the negative controls, which are what make the claim above mean anything ----------------------------

    @Test
    void aPlainRemovalStillDeletes() {
        EObject parent = EcoreUtil.create(node);
        EObject child = EcoreUtil.create(node);
        resource.getContents().add(parent);
        listOf(parent, parts).add(child);
        int mark = mark();

        EcoreUtil.remove(child); // leaves the tree entirely: eContainer() becomes null

        List<AbstractOperation> ops = since(mark);
        assertEquals(2, ops.size(), ops.toString());
        assertInstanceOf(MultiReferenceOperation.class, ops.get(0));
        assertTrue(assertInstanceOf(CreateDeleteOperation.class, ops.get(1)).isDelete(),
                "a removal that is not a move is still a delete");
    }

    @Test
    void aPlainCreateStillCreates() {
        EObject parent = EcoreUtil.create(node);
        resource.getContents().add(parent);
        int mark = mark();

        listOf(parent, parts).add(EcoreUtil.create(node));

        List<AbstractOperation> ops = since(mark);
        assertEquals(2, ops.size(), ops.toString());
        assertTrue(!assertInstanceOf(CreateDeleteOperation.class, ops.get(0)).isDelete());
        assertInstanceOf(MultiReferenceOperation.class, ops.get(1));
    }

    @Test
    void aCrossReferenceMoveIsNotAReparent() {
        EObject a = EcoreUtil.create(node);
        EObject b = EcoreUtil.create(node);
        EObject target = EcoreUtil.create(node);
        resource.getContents().add(a);
        resource.getContents().add(b);
        resource.getContents().add(target);
        listOf(a, seeAlso).add(target);
        int mark = mark();

        listOf(a, seeAlso).remove(target);
        listOf(b, seeAlso).add(target);

        List<AbstractOperation> ops = since(mark);
        assertEquals(2, ops.size(), "two plain link edits — containment is what a reparent is about: " + ops);
        for (AbstractOperation op : ops) {
            assertInstanceOf(MultiReferenceOperation.class, op);
        }
    }

    @Test
    void reorderingWithinOneFeatureIsStillAMoveNotAReparent() {
        EObject parent = EcoreUtil.create(node);
        EObject a = EcoreUtil.create(node);
        EObject b = EcoreUtil.create(node);
        resource.getContents().add(parent);
        listOf(parent, parts).addAll(List.of(a, b));
        int mark = mark();

        ((org.eclipse.emf.common.util.EList<EObject>) listOf(parent, parts)).move(0, 1);

        List<AbstractOperation> ops = since(mark);
        assertEquals(1, ops.size(), ops.toString());
        assertInstanceOf(com.humanfactor.emf.repository.operation.MReferenceMoveOperation.class, ops.get(0),
                "EMF reports a reorder as MOVE, so it never reaches the remove/add path at all — a reorder is not "
                        + "a containment change and does not need the pairing key a reparent buys");
    }
}
