package com.humanfactor.emf.repository.emf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.clientkit.emf.EmfMetamodels;
import com.humanfactor.emf.repository.clientkit.emf.EmfModelMapper;
import com.humanfactor.emf.repository.clientkit.emf.EmfProject;
import com.humanfactor.emf.repository.model.StructureFacts;
import com.humanfactor.emf.repository.model.StructureFacts.Role;

import java.util.HashMap;
import java.util.Map;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.xmi.XMIResource;
import org.junit.jupiter.api.Test;

/** The desktop asks the live model and the browser the schema: a pair must lead from the same end in both. */
class ALiveModelAndItsSchemaSayTheSameOfReferencesTest {

    private final EPackage metamodel = EcoreFactory.eINSTANCE.createEPackage();
    private final EClass shelf = eClass("Shelf");
    private final EClass book = eClass("Book");
    private final Map<String, Role> expected = new HashMap<>();

    @Test
    void everyKindOfReference() {
        metamodel.setName("shelves");
        metamodel.setNsPrefix("shelves");
        metamodel.setNsURI("http://example.org/shelves");
        reference(shelf, "books", book, -1, Role.CONTAINS_MANY).setContainment(true);
        reference(shelf, "sign", book, 1, Role.CONTAINS_ONE).setContainment(true);
        reference(shelf, "seen", book, -1, Role.MANY);
        reference(shelf, "next", shelf, 1, Role.ONE);
        pair(reference(book, "cites", book, -1, Role.FOLLOWS), reference(book, "citedBy", book, -1, Role.MANY));
        pair(reference(shelf, "favorites", book, -1, Role.FOLLOWS), reference(book, "favoriteOf", shelf, 1, Role.ONE));
        pair(reference(shelf, "keeper", book, 1, Role.FOLLOWS), reference(book, "kept", shelf, 1, Role.ONE_EXCLUSIVE));
        EReference self = reference(book, "twin", book, 1, Role.UNSUPPORTED);
        self.setEOpposite(self);

        StructureFacts live = new EmfProject((XMIResource) new EmfModelMapper()
                .newResourceSet(metamodel).createResource(URI.createURI("shelves.xmi")), metamodel).structureFacts();
        StructureFacts schema = new EcoreConformance()
                .validatorFor("shelves", EmfMetamodels.toEcoreBundle(metamodel)).conformanceSchema();
        expected.forEach((name, role) -> {
            String type = name.substring(0, name.indexOf('.'));
            String feature = name.substring(name.indexOf('.') + 1);
            assertEquals(role, live.role(type, feature), "live " + name);
            assertEquals(role, schema.role(type, feature), "schema " + name);
            assertEquals(live.opposite(type, feature), schema.opposite(type, feature), name);
            assertEquals(live.followsAlone(type, feature), schema.followsAlone(type, feature), name);
        });
        assertTrue(expected.size() > 10);
    }

    private EClass eClass(String name) {
        EClass eClass = EcoreFactory.eINSTANCE.createEClass();
        eClass.setName(name);
        metamodel.getEClassifiers().add(eClass);
        return eClass;
    }

    private EReference reference(EClass owner, String name, EClass type, int upper, Role role) {
        EReference reference = EcoreFactory.eINSTANCE.createEReference();
        reference.setName(name);
        reference.setEType(type);
        reference.setUpperBound(upper);
        owner.getEStructuralFeatures().add(reference);
        expected.put(owner.getName() + "." + name, role);
        return reference;
    }

    private static void pair(EReference one, EReference other) {
        one.setEOpposite(other);
        other.setEOpposite(one);
    }
}
