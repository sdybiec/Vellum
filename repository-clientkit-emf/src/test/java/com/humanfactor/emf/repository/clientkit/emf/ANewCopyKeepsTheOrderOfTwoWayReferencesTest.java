package com.humanfactor.emf.repository.clientkit.emf;

import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.version.VersionId;
import org.eclipse.emf.common.util.EList;
import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EAnnotation;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.util.InternalEList;
import org.eclipse.emf.ecore.xmi.XMIResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * {@link EmfModelMapper#toResource} must return the lists at both ends of a two-way reference in the order the
 * project records them.
 *
 * <p>EMF fills the other end of each link as it is set, so a list whose members come earlier in the project was
 * already full, in the project's element order, when its own recorded order was read; adding the members again moved
 * nothing. The project was right and the model built from it was not, and the next write-back would have recorded
 * nothing, so two users could look at different orders indefinitely.
 */
class ANewCopyKeepsTheOrderOfTwoWayReferencesTest {

    private EPackage metamodel;
    private EReference blocks;
    private EReference children;
    private InMemoryProject project;

    @BeforeEach
    void setUp() {
        EcoreFactory f = EcoreFactory.eINSTANCE;
        metamodel = f.createEPackage();
        metamodel.setName("tracker");
        metamodel.setNsURI("https://example.org/metamodels/tracker/1");
        metamodel.setNsPrefix("tracker");
        EClass issue = f.createEClass();
        issue.setName("Issue");
        metamodel.getEClassifiers().add(issue);
        blocks = twoWay(issue, "blocks", -1, "blockedBy", -1);
        children = twoWay(issue, "children", -1, "parent", 1);
        children.setContainment(true);
        project = new InMemoryProject();
        for (String id : List.of("a", "b", "c", "d")) {
            project.addElement(ModelElement.create(ModelElementId.fromString(id), "Issue"));
        }
    }

    @Test
    void bothEndsHaveTheRecordedOrder() {
        // Neither list is in the order the project holds the elements, whichever end is visited first.
        record("a", "blockedBy", "d", "b", "c");
        record("b", "blocks", "a");
        record("c", "blocks", "a");
        record("d", "blocks", "c", "b", "a");
        record("b", "blockedBy", "d");
        record("c", "blockedBy", "d");

        XMIResource resource = materialize();

        assertEquals(List.of("d", "b", "c"), ids(resource, "a", "blockedBy"));
        assertEquals(List.of("c", "b", "a"), ids(resource, "d", "blocks"));
        assertEquals(List.of("d"), ids(resource, "b", "blockedBy"));
        assertEquals(List.of("d"), ids(resource, "c", "blockedBy"));
    }

    @Test
    void contentsHaveTheRecordedOrderWhenTheirContainerComesLast() {
        record("a", "parent", "d");
        record("b", "parent", "d");
        record("c", "parent", "d");
        record("d", "children", "c", "a", "b");

        XMIResource resource = materialize();

        assertEquals(List.of("c", "a", "b"), ids(resource, "d", "children"));
        assertEquals(1, resource.getContents().size());
        for (EObject child : list(resource, "d", "children")) {
            assertSame(resource.getEObject("d"), child.eContainer());
        }
    }

    @Test
    void aLinkOnlyOneEndRecordsIsKeptAfterTheOthers() {
        record("a", "blocks", "d");
        record("d", "blockedBy", "c", "b");

        XMIResource resource = materialize();

        assertEquals(List.of("c", "b", "a"), ids(resource, "d", "blockedBy"));
        assertEquals(List.of("d"), ids(resource, "c", "blocks"));
    }

    /** Each end can opt out, by the switches that already say an order means nothing. */
    @Test
    void anUnorderedReferenceIsLeftAsEmfBuildsIt() {
        record("a", "blocks", "d");
        record("b", "blocks", "d");
        record("d", "blockedBy", "b", "a");
        assertEquals(List.of("b", "a"), ids(materialize(), "d", "blockedBy"));

        blocks.getEOpposite().setOrdered(false);
        assertEquals(List.of("a", "b"), ids(materialize(), "d", "blockedBy"));

        EAnnotation override = EcoreFactory.eINSTANCE.createEAnnotation();
        override.setSource(EmfModelMapper.CONFLICT_ANNOTATION_SOURCE);
        override.getDetails().put("order", "significant");
        blocks.getEOpposite().getEAnnotations().add(override);
        assertEquals(List.of("b", "a"), ids(materialize(), "d", "blockedBy"));

        override.getDetails().put("order", "ignore");
        blocks.getEOpposite().setOrdered(true);
        assertEquals(List.of("a", "b"), ids(materialize(), "d", "blockedBy"));
    }

    @Test
    void aFragmentsStandInsKeepTheirPlace() {
        record("a", "blocks", "d");
        record("b", "blocks", "d");
        record("d", "blockedBy", "b", "elsewhere", "a");
        XMIResource resource = resource();

        new EmfModelMapper().toResourceWithProxies(project, metamodel, resource, "p", VersionId.of("v1"));

        List<EObject> held = ((InternalEList<EObject>) list(resource, "d", "blockedBy")).basicList();
        assertEquals(3, held.size());
        assertSame(resource.getEObject("b"), held.get(0));
        assertEquals(true, held.get(1).eIsProxy());
        assertSame(resource.getEObject("a"), held.get(2));
    }

    private static EReference twoWay(EClass owner, String name, int upper, String opposite, int oppositeUpper) {
        EReference there = reference(owner, name, upper);
        EReference back = reference(owner, opposite, oppositeUpper);
        there.setEOpposite(back);
        back.setEOpposite(there);
        return there;
    }

    private static EReference reference(EClass owner, String name, int upper) {
        EReference reference = EcoreFactory.eINSTANCE.createEReference();
        reference.setName(name);
        reference.setEType(owner);
        reference.setUpperBound(upper);
        owner.getEStructuralFeatures().add(reference);
        return reference;
    }

    private void record(String owner, String feature, String... targets) {
        for (String target : targets) {
            project.element(ModelElementId.fromString(owner)).references(feature)
                    .add(ModelElementId.fromString(target));
        }
    }

    private XMIResource resource() {
        return (XMIResource) new EmfModelMapper().newResourceSet(metamodel)
                .createResource(URI.createURI("tracker.xmi"));
    }

    private XMIResource materialize() {
        return new EmfModelMapper().toResource(project, metamodel, resource());
    }

    @SuppressWarnings("unchecked")
    private static EList<EObject> list(XMIResource resource, String owner, String feature) {
        EObject eo = resource.getEObject(owner);
        return (EList<EObject>) eo.eGet(eo.eClass().getEStructuralFeature(feature));
    }

    private static List<String> ids(XMIResource resource, String owner, String feature) {
        List<String> ids = new ArrayList<>();
        for (EObject target : list(resource, owner, feature)) {
            ids.add(resource.getID(target));
        }
        return ids;
    }
}
