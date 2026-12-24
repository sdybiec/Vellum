package com.humanfactor.emf.repository.it.client.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.cli.InProcessServerConnection;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.clientkit.emf.EmfConflict;
import com.humanfactor.emf.repository.clientkit.emf.EmfMetamodels;
import com.humanfactor.emf.repository.clientkit.emf.EmfModelMapper;
import com.humanfactor.emf.repository.clientkit.emf.EmfProject;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfPushConflictException;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspace;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspaceProject;
import com.humanfactor.emf.repository.clientkit.sync.ControllerSyncGateway;
import com.humanfactor.emf.repository.conflict.Reservation;
import com.humanfactor.emf.repository.conflict.ReservationContributor;
import com.humanfactor.emf.repository.conflict.Severity;
import com.humanfactor.emf.repository.emf.EcoreConformance;
import com.humanfactor.emf.repository.merge.PreferIncomingPolicy;
import com.humanfactor.emf.repository.merge.PreferLocalPolicy;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.validation.ConformancePolicy;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.eclipse.emf.ecore.xmi.XMIResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Two desktop users of a project whose metamodel declares {@code eKeys}, on a server that refuses violations (design
 * note {@code ekeys-support.md}, step 2). Each names someone Eve; each edit is legal alone. Before the merge knew about
 * keys the second user's push was refused by the server, with no question asked. Now the update stops on a conflict, the
 * wizard shows it, and taking the other's edit leaves something the server accepts. Nothing hands these clients a
 * schema: the live model says what its keys are.
 */
class TwoUsersAreAskedAboutADuplicateKeyTest {

    private static final String PROJECT = "staff";
    private static final EPackage PKG = metamodel();

    private RepositoryService service;
    private EmfWorkspaceProject ada;

    @BeforeEach void setUp() {
        service = new RepositoryService(new InMemoryPersistenceProvider())
                .withConformanceFactory(new EcoreConformance())
                .withConformancePolicy(ConformancePolicy.REJECT_EVERY_WRITER);
        ada = workspace("ada").share(PROJECT, seed(), PKG, "seed");
        service.uploadMetamodel(PROJECT, EmfMetamodels.toEcoreBundle(PKG));
    }

    @Test void thePushStopsOnAConflictAndNothingIsApplied() {
        EmfWorkspaceProject bob = adaPushesAndBobEdits();
        assertEquals(1, bob.conflicts().size());
        assertThrows(EmfPushConflictException.class, () -> bob.push("bob"));
        assertTrue(bob.dirty());
        assertEquals("P0", name(bob, "p0"), "nothing of the update was applied");
    }

    @Test void takingTheirsLeavesWhatTheServerAccepts() {
        EmfWorkspaceProject bob = adaPushesAndBobEdits();
        bob.edit(res -> res.getEObject("p2").eSet(feature("note"), "kept"));
        assertTrue(bob.resolve(new PreferIncomingPolicy()).isMerged());
        assertEquals("P1", name(bob, "p1"), "my rename gave way");
        assertEquals("Eve", name(bob, "p0"));
        bob.push("bob's other edit");
        assertEquals("kept", service.checkout(PROJECT).project()
                .element(ModelElementId.fromString("p2")).getAttribute("note"));
    }

    @Test void keepingMineIsRefusedByNameAndARenameMendsIt() {
        EmfWorkspaceProject bob = adaPushesAndBobEdits();
        assertTrue(bob.resolve(new PreferLocalPolicy()).isMerged());
        RuntimeException refused = assertThrows(RuntimeException.class, () -> bob.push("two Eves"));
        assertTrue(String.valueOf(refused.getMessage()).contains("'p0', 'p1' with the same key (name 'Eve')"),
                refused::toString);
        bob.edit(res -> res.getEObject("p1").eSet(feature("name"), "Evelyn"));
        bob.push("one Eve");
        assertEquals("Evelyn", service.checkout(PROJECT).project()
                .element(ModelElementId.fromString("p1")).getAttribute("name"));
    }

    /**
     * The workbench's inbox and its sync, over one live model. The inbox used to merge a copy, and a live model's copy is
     * neutral: it would have said there was nothing to decide while the sync refused to go on.
     */
    @Test void theWizardShowsTheDecisionTheSyncStopsFor() {
        XMIResource resource = (XMIResource) new EmfModelMapper().newResourceSet(PKG)
                .createResource(URI.createURI("staff.xmi"));
        EmfProject live = new EmfProject(resource, PKG);
        InMemoryProject seed = seed();
        seed.elementIds().forEach(id -> live.addElement(seed.element(id)));
        ProjectSpace space = new ProjectSpace(PROJECT, live, ada.baseVersion());
        ControllerSyncGateway gateway = new ControllerSyncGateway(InProcessServerConnection.of(service).endpoint(),
                space, (project, branch) -> List.of());
        rename(ada, "p0");
        ada.push("ada");
        AttributeOperation mine = new AttributeOperation(ModelElementId.fromString("p1"), "name", "P1", "Eve");
        mine.apply(space.project());
        space.record(mine);

        assertFalse(gateway.sync(new LogMessage("c", Instant.EPOCH, "mine")).isCommitted());
        assertEquals(1, gateway.conflicts().decisions().size());
        assertEquals(List.of(mine), gateway.conflicts().decisions().get(0).localOperations());
        assertEquals("P0", live.element(ModelElementId.fromString("p0")).getAttribute("name"), "the preview wrote");
    }

    /**
     * An element I added is not one the other user deleted, though head holds neither. A host offers no "keep mine" for a
     * deleted element, so calling mine deleted took the choice away and dropped it.
     */
    @Test void anElementIAddedIsNotReportedAsDeletedByThem() {
        EmfWorkspaceProject bob = workspace("bob").checkout(PROJECT, PKG);
        ada.edit(res -> hire(res, "Eve"));
        ada.push("ada hires Eve");
        bob.edit(res -> hire(res, "Eve"));
        List<EObject> staff = staff(bob);
        EObject mine = staff.get(staff.size() - 1);

        List<EmfConflict> conflicts = bob.conflicts();
        EmfConflict onMine = conflicts.stream().filter(c -> c.element() == mine).findFirst().orElseThrow();
        assertFalse(onMine.deletedByThem(), "nobody deleted the person I added");
        assertEquals(List.of(), onMine.features());
        assertEquals(java.util.Set.of(bob.eObject("d")), onMine.linked(), "decided with the list it was added to");
        assertTrue(bob.resolveKeepingTheirs(java.util.Set.of()).isMerged());
        assertTrue(staff(bob).contains(mine));
        assertEquals(5, staff(bob).size(), "keeping mine keeps both");
    }

    /** Created in one operation and named in another: the conflict's own operations do not say who made it. */
    @Test void norIsOneCreatedByAnEarlierEditThanTheConflictingOne() {
        ReservationContributor oneNote = (operations, claims) -> operations.forEach(op -> {
            if (op instanceof AttributeOperation a && a.featureName().equals("note")) {
                claims.add(new Note(a.modelElementId()));
            }
        });
        EmfWorkspaceProject bob = workspace("bob").reserving(oneNote).checkout(PROJECT, PKG);
        ada.edit(res -> res.getEObject("p0").eSet(feature("note"), "ada's"));
        ada.push("ada");
        bob.edit(res -> hire(res, "Fay"));
        List<EObject> staff = staff(bob);
        EObject mine = staff.get(staff.size() - 1);
        bob.edit(res -> mine.eSet(feature("note"), "bob's"));

        List<EmfConflict> conflicts = bob.conflicts();
        assertEquals(1, conflicts.size(), conflicts::toString);
        assertEquals(mine, conflicts.get(0).element());
        assertFalse(conflicts.get(0).deletedByThem());
    }

    private record Note(ModelElementId on) implements Reservation {
        @Override public Severity conflictsWith(Reservation other) {
            return other instanceof Note n && !n.on.equals(on) ? Severity.HARD : Severity.NONE;
        }

        @Override public List<Object> keys() {
            return List.of("note");
        }
    }

    private static void hire(XMIResource res, String name) {
        EObject person = EcoreUtil.create((EClass) PKG.getEClassifier("Person"));
        person.eSet(feature("name"), name);
        staffOf(res.getEObject("d")).add(person);
    }

    private static List<EObject> staff(EmfWorkspaceProject p) {
        return staffOf(p.eObject("d"));
    }

    @SuppressWarnings("unchecked")
    private static List<EObject> staffOf(EObject dept) {
        return (List<EObject>) dept.eGet(dept.eClass().getEStructuralFeature("staff"));
    }

    // ---- harness ---------------------------------------------------------------------------------------------------------

    private EmfWorkspaceProject adaPushesAndBobEdits() {
        EmfWorkspaceProject bob = workspace("bob").checkout(PROJECT, PKG);
        rename(ada, "p0");
        ada.push("ada");
        rename(bob, "p1");
        return bob;
    }

    private static void rename(EmfWorkspaceProject p, String id) {
        p.edit(res -> res.getEObject(id).eSet(feature("name"), "Eve"));
    }

    private static Object name(EmfWorkspaceProject p, String id) {
        return p.eObject(id).eGet(feature("name"));
    }

    private static EStructuralFeature feature(String name) {
        return ((EClass) PKG.getEClassifier("Person")).getEStructuralFeature(name);
    }

    private EmfWorkspace workspace(String clientId) {
        // Declared, so the server records which metamodel governs the project; without it nothing would be refused.
        return EmfWorkspace.of(InProcessServerConnection.of(service), clientId, Clock.systemUTC())
                .declaring(PKG.getNsURI());
    }

    private static InMemoryProject seed() {
        InMemoryProject p = new InMemoryProject();
        p.addElement(ModelElement.create(ModelElementId.fromString("d"), "Dept"));
        for (String id : List.of("p0", "p1", "p2")) {
            ModelElement person = ModelElement.create(ModelElementId.fromString(id), "Person");
            person.setAttribute("name", id.toUpperCase(java.util.Locale.ROOT));
            p.addElement(person);
            p.element(ModelElementId.fromString("d")).references("staff").add(person.id());
        }
        return p;
    }

    private static EPackage metamodel() {
        EcoreFactory f = EcoreFactory.eINSTANCE;
        EPackage pkg = f.createEPackage();
        pkg.setName("staff");
        pkg.setNsURI("http://example.org/staff-keys");
        pkg.setNsPrefix("staff");
        EClass person = f.createEClass();
        person.setName("Person");
        for (String name : List.of("name", "note")) {
            EAttribute a = f.createEAttribute();
            a.setName(name);
            a.setEType(EcorePackage.Literals.ESTRING);
            person.getEStructuralFeatures().add(a);
        }
        EClass dept = f.createEClass();
        dept.setName("Dept");
        EReference staff = f.createEReference();
        staff.setName("staff");
        staff.setEType(person);
        staff.setContainment(true);
        staff.setUpperBound(-1);
        staff.getEKeys().add((EAttribute) person.getEStructuralFeature("name"));
        dept.getEStructuralFeatures().add(staff);
        pkg.getEClassifiers().addAll(List.of(person, dept));
        return pkg;
    }
}
