package com.humanfactor.emf.repository.it.client.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.humanfactor.emf.repository.cli.InProcessServerConnection;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspace;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspaceProject;
import com.humanfactor.emf.repository.drift.ProjectDigest;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;

import java.util.List;
import java.util.function.Consumer;

import org.eclipse.emf.common.util.EList;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.eclipse.emf.ecore.xmi.XMIResource;
import org.junit.jupiter.api.Test;

/**
 * An element at the top of a resource, moved into a container, is in the project already: the recorder must record where
 * it went and not create it a second time. It did, and the server refuses a create of an existing element, so the user's
 * commit was refused, and every one after it.
 */
class ARootMovedIntoAContainerIsNotCreatedAgainTest {

    private static final String P = "nodes";
    private static final EPackage NODES = metamodel();

    @Test
    void intoAList() {
        moveAndCommit(r -> children(node(r, "a")).add(node(r, "b")));
    }

    @Test
    void intoASingleValuedContainment() {
        moveAndCommit(r -> node(r, "a").eSet(feature("only"), node(r, "b")));
    }

    @Test
    void severalAtOnce() {
        moveAndCommit(r -> children(node(r, "a")).addAll(List.of(node(r, "b"), node(r, "c"))));
    }

    @Test
    void oneCreatedAtTheTopAndThenMovedIn() {
        moveAndCommit(r -> {
            EObject n = EcoreUtil.create((EClass) NODES.getEClassifier("Node"));
            r.getContents().add(n);
            children(node(r, "a")).add(n);
        });
    }

    @Test
    void outToTheTopAndBackIn() {
        moveAndCommit(r -> {
            EObject d = node(r, "d");
            r.getContents().add(d);
            children(node(r, "a")).add(d);
        });
    }

    @Test
    void insideANewElement() {
        moveAndCommit(r -> {
            EObject n = EcoreUtil.create((EClass) NODES.getEClassifier("Node"));
            children(n).add(node(r, "c")); // with d in it
            children(node(r, "a")).add(n);
        });
    }

    /** Two new elements at the top in one call, and two removed: a many-valued notification each. */
    @Test
    void severalAddedAndRemovedAtTheTopAtOnce() {
        moveAndCommit(r -> r.getContents().addAll(List.of(EcoreUtil.create((EClass) NODES.getEClassifier("Node")),
                EcoreUtil.create((EClass) NODES.getEClassifier("Node")))));
        moveAndCommit(r -> r.getContents().removeAll(List.of(node(r, "a"), node(r, "b"))));
    }

    /** Makes the edit, commits it, and compares what the server then holds with what the user sees. */
    private static void moveAndCommit(Consumer<XMIResource> edit) {
        RepositoryService service = new RepositoryService(new InMemoryPersistenceProvider());
        EmfWorkspace workspace = EmfWorkspace.of(InProcessServerConnection.of(service));
        EmfWorkspaceProject mine = workspace.share(P, seed(), NODES, "seed");
        mine.edit(edit);
        mine.push("moved");
        assertEquals(ProjectDigest.of(mine.model()), ProjectDigest.of(workspace.checkout(P, NODES).model()));
        mine.edit(r -> children(node(r, "c")).add(EcoreUtil.create((EClass) NODES.getEClassifier("Node"))));
        mine.push("and the next commit");
    }

    /** Three nodes at the top, and {@code d} in {@code c}. */
    private static Project seed() {
        InMemoryProject p = new InMemoryProject();
        for (String id : List.of("a", "b", "c", "d")) {
            p.addElement(ModelElement.create(ModelElementId.fromString(id), "Node"));
        }
        p.element(ModelElementId.fromString("c")).references("children").add(ModelElementId.fromString("d"));
        return p;
    }

    private static EPackage metamodel() {
        EcoreFactory f = EcoreFactory.eINSTANCE;
        EPackage pkg = f.createEPackage();
        pkg.setName("nodes");
        pkg.setNsPrefix("n");
        pkg.setNsURI("http://example.org/nodes");
        EClass node = f.createEClass();
        node.setName("Node");
        pkg.getEClassifiers().add(node);
        for (String name : List.of("children", "only")) {
            EReference r = f.createEReference();
            r.setName(name);
            r.setEType(node);
            r.setContainment(true);
            r.setUpperBound(name.equals("children") ? -1 : 1);
            node.getEStructuralFeatures().add(r);
        }
        return pkg;
    }

    private static EReference feature(String name) {
        return (EReference) ((EClass) NODES.getEClassifier("Node")).getEStructuralFeature(name);
    }

    @SuppressWarnings("unchecked")
    private static EList<EObject> children(EObject node) {
        return (EList<EObject>) node.eGet(feature("children"));
    }

    private static EObject node(XMIResource r, String id) {
        return r.getEObject(id);
    }
}
