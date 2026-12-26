package com.humanfactor.emf.repository.it.client.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.cli.InProcessServerConnection;
import com.humanfactor.emf.repository.clientkit.emf.EmfMetamodels;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfPushConflictException;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspace;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspaceProject;
import com.humanfactor.emf.repository.clientkit.emf.workspace.KeptCopy;
import com.humanfactor.emf.repository.emf.EcoreConformance;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.validation.ConformancePolicy;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link EmfWorkspace#askingAboutDuplicatesIn}: the application says which of the metamodel's keyed lists a merge stops
 * for. The model has two, a department's {@code staff} keyed by name and its {@code rooms} keyed by number, so that every
 * case can tell a choice about one list from a switch for all of them.
 */
class AWorkspaceChoosesWhichDuplicateKeysAMergeAsksAboutTest {

    private static final String PROJECT = "staff";
    private static final EPackage PKG = metamodel();
    private static final EReference STAFF = list("staff");
    private static final EReference ROOMS = list("rooms");

    private RepositoryService service;
    private EmfWorkspaceProject ada;

    @BeforeEach void setUp() {
        service = new RepositoryService(new InMemoryPersistenceProvider());
        ada = workspace("ada").share(PROJECT, seed(), PKG, "seed");
    }

    @Test void aListLeftOutMergesDuplicateAndAll() {
        EmfWorkspaceProject bob = workspace("bob").askingAboutDuplicatesIn(list -> list != STAFF)
                .checkout(PROJECT, PKG);
        bothNameSomeoneEve(bob);
        assertTrue(bob.conflicts().isEmpty(), "the inbox asks what the sync asks");
        bob.push("bob");
        assertEquals(List.of("Eve", "Eve"), onServer("p0", "p1", "name"));
    }

    @Test void theOtherListIsStillAskedAbout() {
        EmfWorkspaceProject bob = workspace("bob").askingAboutDuplicatesIn(list -> list != STAFF)
                .checkout(PROJECT, PKG);
        set(ada, "r0", "number", "101");
        ada.push("ada");
        set(bob, "r1", "number", "101");
        assertEquals(1, bob.conflicts().size());
        assertThrows(EmfPushConflictException.class, () -> bob.push("bob"));
        assertTrue(bob.dirty());
    }

    @Test void theAnswerIsAskedForAgainAtEveryMergeAndOnlyAboutListsWithKeys() {
        Set<EReference> asked = new HashSet<>();
        List<EReference> offered = new ArrayList<>();
        EmfWorkspaceProject bob = workspace("bob").askingAboutDuplicatesIn(list -> {
            offered.add(list);
            return asked.contains(list);
        }).checkout(PROJECT, PKG);
        bothNameSomeoneEve(bob);
        assertTrue(bob.conflicts().isEmpty());
        assertEquals(Set.of(STAFF, ROOMS), Set.copyOf(offered), "never `guests`, which has no keys");
        asked.add(STAFF);
        assertEquals(1, bob.conflicts().size(), "a setting that changes between merges is followed");
        asked.clear();
        bob.push("bob");
    }

    @Test void conflictsThatAreNotAboutKeysAreUntouched() {
        EmfWorkspaceProject bob = workspace("bob").askingAboutDuplicatesIn(list -> false).checkout(PROJECT, PKG);
        set(ada, "p0", "name", "Eve");
        ada.push("ada");
        set(bob, "p0", "name", "Eva");
        assertEquals(1, bob.conflicts().size());
        assertThrows(EmfPushConflictException.class, () -> bob.push("bob"));
    }

    /** The choice is about this client's questions: what a refusing project accepts is the server's to say. */
    @Test void aRefusingServerStillRefusesTheDuplicate() {
        service = new RepositoryService(new InMemoryPersistenceProvider())
                .withConformanceFactory(new EcoreConformance())
                .withConformancePolicy(ConformancePolicy.REJECT_EVERY_WRITER);
        ada = workspace("ada").share(PROJECT, seed(), PKG, "seed");
        service.uploadMetamodel(PROJECT, EmfMetamodels.toEcoreBundle(PKG));
        EmfWorkspaceProject bob = workspace("bob").askingAboutDuplicatesIn(list -> false).checkout(PROJECT, PKG);
        bothNameSomeoneEve(bob);
        RuntimeException refused = assertThrows(RuntimeException.class, () -> bob.push("two Eves"));
        assertFalse(refused instanceof EmfPushConflictException, "refused, not asked");
        assertTrue(String.valueOf(refused.getMessage()).contains("with the same key (name 'Eve')"), refused::toString);
        set(bob, "p1", "name", "Evelyn");
        bob.push("one Eve");
        assertEquals(List.of("Eve", "Evelyn"), onServer("p0", "p1", "name"));
    }

    /** The other builder steps keep the choice, in either order, and every way to a handle has it. */
    @Test void everyWayToAHandleCarriesTheChoice(@TempDir Path dir) {
        KeptCopy kept = workspace("k").checkout(PROJECT, PKG).keep(dir.resolve("staff.xmi"));
        EmfWorkspace choosing = workspace("c").askingAboutDuplicatesIn(list -> false);
        List<EmfWorkspaceProject> handles = List.of(
                choosing.reserving().reportingTo(null).stoppableBy(null).declaring(PKG.getNsURI())
                        .recordedBy(EmfWorkspace.NOTIFICATION_RECORDING).checkout(PROJECT, PKG),
                choosing.resume(PROJECT, PKG, kept).project(),
                choosing.openKept(PROJECT, PKG, kept));
        EmfWorkspaceProject asks = workspace("d").checkout(PROJECT, PKG);
        set(ada, "p0", "name", "Eve");
        ada.push("ada");
        for (EmfWorkspaceProject handle : handles) {
            set(handle, "p1", "name", "Eve");
            assertTrue(handle.conflicts().isEmpty());
        }
        set(asks, "p1", "name", "Eve");
        assertEquals(1, asks.conflicts().size(), "without the choice, every keyed list is asked about");

        assertMergesWithAPeer(choosing.share("p2", seed(), PKG, "seed"), "p2");
        EmfWorkspaceProject local = choosing.createLocal("p3", seed(), PKG);
        local.share("publish");
        assertMergesWithAPeer(local, "p3");
    }

    // ---- harness ---------------------------------------------------------------------------------------------------------

    private void assertMergesWithAPeer(EmfWorkspaceProject mine, String project) {
        EmfWorkspaceProject peer = workspace("peer").checkout(project, PKG);
        set(peer, "p0", "name", "Eve");
        peer.push("peer");
        set(mine, "p1", "name", "Eve");
        assertTrue(mine.conflicts().isEmpty());
        mine.push("mine");
    }

    private void bothNameSomeoneEve(EmfWorkspaceProject bob) {
        set(ada, "p0", "name", "Eve");
        ada.push("ada");
        set(bob, "p1", "name", "Eve");
    }

    private static void set(EmfWorkspaceProject project, String id, String feature, Object value) {
        project.edit(res -> {
            EStructuralFeature f = res.getEObject(id).eClass().getEStructuralFeature(feature);
            res.getEObject(id).eSet(f, value);
        });
    }

    private List<Object> onServer(String a, String b, String feature) {
        var head = service.checkout(PROJECT).project();
        return List.of(head.element(ModelElementId.fromString(a)).getAttribute(feature),
                head.element(ModelElementId.fromString(b)).getAttribute(feature));
    }

    private EmfWorkspace workspace(String clientId) {
        return EmfWorkspace.of(InProcessServerConnection.of(service), clientId, Clock.systemUTC())
                .declaring(PKG.getNsURI());
    }

    private static InMemoryProject seed() {
        InMemoryProject p = new InMemoryProject();
        ModelElementId dept = ModelElementId.fromString("d");
        p.addElement(ModelElement.create(dept, "Dept"));
        for (String id : List.of("p0", "p1", "r0", "r1")) {
            boolean person = id.startsWith("p");
            ModelElement element = ModelElement.create(ModelElementId.fromString(id), person ? "Person" : "Room");
            element.setAttribute(person ? "name" : "number", id);
            p.addElement(element);
            p.element(dept).references(person ? "staff" : "rooms").add(element.id());
        }
        return p;
    }

    private static EReference list(String name) {
        return (EReference) ((EClass) PKG.getEClassifier("Dept")).getEStructuralFeature(name);
    }

    private static EPackage metamodel() {
        EcoreFactory f = EcoreFactory.eINSTANCE;
        EPackage pkg = f.createEPackage();
        pkg.setName("staff");
        pkg.setNsURI("http://example.org/staff-chosen-keys");
        pkg.setNsPrefix("staff");
        EClass dept = f.createEClass();
        dept.setName("Dept");
        pkg.getEClassifiers().add(dept);
        EClass person = keyedClass(pkg, "Person", "name");
        contains(dept, "staff", person, true);
        contains(dept, "rooms", keyedClass(pkg, "Room", "number"), true);
        contains(dept, "guests", person, false);
        return pkg;
    }

    private static EClass keyedClass(EPackage pkg, String name, String key) {
        EClass type = EcoreFactory.eINSTANCE.createEClass();
        type.setName(name);
        EAttribute attribute = EcoreFactory.eINSTANCE.createEAttribute();
        attribute.setName(key);
        attribute.setEType(EcorePackage.Literals.ESTRING);
        type.getEStructuralFeatures().add(attribute);
        pkg.getEClassifiers().add(type);
        return type;
    }

    private static void contains(EClass owner, String name, EClass type, boolean keyed) {
        EReference list = EcoreFactory.eINSTANCE.createEReference();
        list.setName(name);
        list.setEType(type);
        list.setContainment(true);
        list.setUpperBound(-1);
        if (keyed) {
            list.getEKeys().add((EAttribute) type.getEStructuralFeatures().get(0));
        }
        owner.getEStructuralFeatures().add(list);
    }
}
