package com.humanfactor.emf.repository.it.client.workspace;

import com.humanfactor.emf.repository.cli.InProcessServerConnection;
import com.humanfactor.emf.repository.client.SyncResults.UpdateResult;
import com.humanfactor.emf.repository.clientkit.emf.EmfConflict;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspace;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspaceProject;
import com.humanfactor.emf.repository.merge.MergeResult;
import com.humanfactor.emf.repository.model.InMemoryModelElement;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.version.VersionId;

import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A whole-project EMF handle ({@link EmfWorkspaceProject}) lists what an update would conflict over, in EMF terms and
 * without applying anything ({@link EmfWorkspaceProject#conflicts()}), and merges the server head in under a choice
 * per element ({@link EmfWorkspaceProject#resolveKeepingTheirs(Set)}): a host can show a person both values and let
 * them choose before the model changes.
 */
class AWholeProjectHandleListsAndResolvesConflictsTest {

    private static final String PROJECT = "library";

    private EPackage metamodel;
    private RepositoryService service;
    private EmfWorkspaceProject ada;
    private EmfWorkspaceProject bob;

    @BeforeEach void setUp() {
        metamodel = buildMetamodel();
        service = new RepositoryService(new InMemoryPersistenceProvider());
        ada = workspace("ada").share(PROJECT, seed(), metamodel, "seed");
        bob = workspace("bob").checkout(PROJECT, metamodel);
    }

    @Test void conflictsGiveBothValuesAndLeaveTheModelAsItWas() {
        set(ada, "b0", "title", "Ada's");
        ada.edit(res -> res.getEObject("b0").eSet(feature("sequel"), res.getEObject("b1")));
        ada.push("ada");
        set(bob, "b0", "title", "Bob's");
        bob.edit(res -> res.getEObject("b0").eSet(feature("sequel"), res.getEObject("b0")));
        VersionId base = bob.space().baseVersion();

        List<EmfConflict> conflicts = bob.conflicts();

        assertEquals(1, conflicts.size(), conflicts::toString);
        EmfConflict conflict = conflicts.get(0);
        EObject b0 = bob.eObject("b0");
        assertSame(b0, conflict.element());
        assertFalse(conflict.deletedByThem());
        assertEquals(2, conflict.features().size(), conflict::toString);
        EmfConflict.Feature title = conflict.features().get(0);
        assertEquals("title", title.feature().getName());
        assertEquals("Bob's", title.mine());
        assertEquals("Ada's", title.theirs());
        EmfConflict.Feature sequel = conflict.features().get(1);
        assertSame(b0, sequel.mine());
        assertSame(bob.eObject("b1"), sequel.theirs(), "a reference comes back as this model's object");

        assertEquals("Bob's", b0.eGet(feature("title")), "nothing was applied");
        assertEquals(base, bob.space().baseVersion(), "the base did not move");
        assertTrue(bob.dirty());
        assertTrue(bob.update().isConflict(), "an update still meets the conflict");
    }

    @Test void editsToDifferentFeaturesAreNoConflict() {
        set(ada, "b0", "title", "Ada's");
        ada.push("ada");
        set(bob, "b0", "pages", 300);
        VersionId base = bob.space().baseVersion();

        assertEquals(List.of(), bob.conflicts());
        assertEquals("A", bob.eObject("b0").eGet(feature("title")), "a merge that would succeed is not applied");
        assertEquals(base, bob.space().baseVersion());
    }

    @Test void keepingTheirsDropsMyConflictingEditAndKeepsTheRest() {
        set(ada, "b0", "title", "Ada's");
        ada.push("ada");
        set(bob, "b0", "title", "Bob's");
        set(bob, "b1", "title", "Bob's B");

        MergeResult merged = bob.resolveKeepingTheirs(Set.of(bob.eObject("b0")));

        assertTrue(merged.isMerged());
        assertEquals("Ada's", bob.eObject("b0").eGet(feature("title")));
        assertEquals("Bob's B", bob.eObject("b1").eGet(feature("title")), "an edit in no conflict is kept");
        assertEquals(List.of(), bob.conflicts());
        bob.push("bob");
        assertEquals(UpdateResult.Status.UPDATED, ada.update().status());
        assertEquals("Ada's", ada.eObject("b0").eGet(feature("title")));
        assertEquals("Bob's B", ada.eObject("b1").eGet(feature("title")));
    }

    @Test void keepingMineTakesTheirOtherChangesAndPutsMineOnTop() {
        set(ada, "b0", "title", "Ada's");
        set(ada, "b1", "title", "Ada's B");
        ada.push("ada");
        set(bob, "b0", "title", "Bob's");

        MergeResult merged = bob.resolveKeepingTheirs(Set.of());

        assertTrue(merged.isMerged());
        assertEquals("Bob's", bob.eObject("b0").eGet(feature("title")));
        assertEquals("Ada's B", bob.eObject("b1").eGet(feature("title")), "their change in no conflict arrives");
        assertTrue(bob.dirty(), "the merged edit waits for a push");
        bob.push("bob");
        ada.update();
        assertEquals("Bob's", ada.eObject("b0").eGet(feature("title")));
    }

    @Test void anElementTheyDeletedIsListedAndKeepingMineBringsItBack() {
        ada.edit(res -> EcoreUtil.delete(res.getEObject("b0")));
        ada.push("ada");
        set(bob, "b0", "title", "Bob's");

        List<EmfConflict> conflicts = bob.conflicts();

        assertEquals(1, conflicts.size(), conflicts::toString);
        assertTrue(conflicts.get(0).deletedByThem());
        assertEquals(List.of(), conflicts.get(0).features());

        assertTrue(bob.resolveKeepingTheirs(Set.of()).isMerged());
        assertEquals("Bob's", bob.eObject("b0").eGet(feature("title")));
        assertEquals(2, bob.resource().getContents().size());
        bob.push("kept");
        ada.update();
        assertEquals("Bob's", ada.eObject("b0").eGet(feature("title")));
    }

    @Test void conflictsDecidedApartAreNotLinked() {
        set(ada, "b0", "title", "Ada's");
        set(ada, "b1", "title", "Ada's B");
        ada.push("ada");
        set(bob, "b0", "title", "Bob's");
        set(bob, "b1", "title", "Bob's B");

        List<EmfConflict> conflicts = bob.conflicts();

        assertEquals(2, conflicts.size(), conflicts::toString);
        assertEquals(Set.of(), conflicts.get(0).linked());
        assertEquals(Set.of(), conflicts.get(1).linked());
    }

    @Test void editsOneIncomingChangeConflictsWithAreLinked() {
        ada.edit(res -> EcoreUtil.delete(res.getEObject("b0")));
        ada.push("ada");
        set(bob, "b0", "title", "Bob's");
        bob.edit(res -> res.getEObject("b1").eSet(feature("sequel"), res.getEObject("b0")));
        EObject b0 = bob.eObject("b0");
        EObject b1 = bob.eObject("b1");

        List<EmfConflict> conflicts = bob.conflicts();

        assertEquals(2, conflicts.size(), conflicts::toString);
        EmfConflict onB0 = conflicts.stream().filter(c -> c.element() == b0).findFirst().orElseThrow();
        EmfConflict onB1 = conflicts.stream().filter(c -> c.element() == b1).findFirst().orElseThrow();
        assertEquals(Set.of(b1), onB0.linked(), "their deletion conflicts with both edits: one decision");
        assertEquals(Set.of(b0), onB1.linked());

        assertTrue(bob.resolveKeepingTheirs(Set.of(b1)).isMerged());
        assertEquals(null, bob.eObject("b1").eGet(feature("sequel")),
                "keeping theirs for b1 kept theirs for the whole decision, b0 included");
    }

    private EmfWorkspace workspace(String clientId) {
        return EmfWorkspace.of(InProcessServerConnection.of(service), clientId, Clock.systemUTC());
    }

    private void set(EmfWorkspaceProject p, String id, String name, Object value) {
        p.edit(res -> res.getEObject(id).eSet(feature(name), value));
    }

    private org.eclipse.emf.ecore.EStructuralFeature feature(String name) {
        return ((EClass) metamodel.getEClassifier("Book")).getEStructuralFeature(name);
    }

    private static EPackage buildMetamodel() {
        EcoreFactory f = EcoreFactory.eINSTANCE;
        EPackage lib = f.createEPackage();
        lib.setName("library");
        lib.setNsURI("http://example.org/conflicts");
        lib.setNsPrefix("lib");
        EClass book = f.createEClass();
        book.setName("Book");
        EAttribute title = f.createEAttribute();
        title.setName("title");
        title.setEType(EcorePackage.Literals.ESTRING);
        EAttribute pages = f.createEAttribute();
        pages.setName("pages");
        pages.setEType(EcorePackage.Literals.EINT);
        EReference sequel = f.createEReference();
        sequel.setName("sequel");
        sequel.setEType(book);
        book.getEStructuralFeatures().addAll(List.of(title, pages, sequel));
        lib.getEClassifiers().add(book);
        return lib;
    }

    private static InMemoryProject seed() {
        InMemoryProject p = new InMemoryProject();
        for (String[] book : List.of(new String[] {"b0", "A"}, new String[] {"b1", "B"})) {
            InMemoryModelElement element = new InMemoryModelElement(ModelElementId.fromString(book[0]), "Book");
            element.setAttribute("title", book[1]);
            p.addElement(element);
        }
        return p;
    }
}
