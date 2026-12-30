package com.humanfactor.emf.repository.clientkit.emf;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.humanfactor.emf.repository.model.ContainmentFacts;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.model.StructureFacts;
import com.humanfactor.emf.repository.model.StructureFacts.Role;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.eclipse.emf.common.util.EList;
import org.eclipse.emf.common.util.EMap;
import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.eclipse.emf.ecore.util.ExtendedMetaData;
import org.eclipse.emf.ecore.xmi.XMIResource;
import org.junit.jupiter.api.Test;

/** {@link Project#containersOf} of a live model, asked of the objects, says what a search of the same project says. */
class ALiveModelKnowsWhatContainsAnElementTest {

    private final EPackage metamodel = EcoreFactory.eINSTANCE.createEPackage();
    private final EClass shelf = eClass("Shelf");

    @Test
    @SuppressWarnings("unchecked")
    void asASearchDoes() {
        metamodel.setName("shelves");
        metamodel.setNsPrefix("shelves");
        metamodel.setNsURI("http://example.org/shelves/containers");
        EReference books = contains(shelf, "books", -1);
        EReference sign = contains(shelf, "sign", 1);
        EReference see = contains(shelf, "see", -1);
        see.setContainment(false);
        EClass entry = eClass("Labeled");
        entry.setInstanceClassName("java.util.Map$Entry");
        EAttribute key = EcoreFactory.eINSTANCE.createEAttribute();
        key.setName("key");
        key.setEType(EcorePackage.Literals.ESTRING);
        entry.getEStructuralFeatures().add(key);
        contains(entry, "value", 1);
        EReference labeled = contains(shelf, "labeled", -1);
        labeled.setEType(entry);
        EAttribute group = EcoreFactory.eINSTANCE.createEAttribute();
        group.setName("group");
        group.setEType(EcorePackage.Literals.EFEATURE_MAP_ENTRY);
        group.setUpperBound(-1);
        shelf.getEStructuralFeatures().add(group);
        ExtendedMetaData.INSTANCE.setFeatureKind(group, ExtendedMetaData.GROUP_FEATURE);
        EReference member = contains(shelf, "member", -1);
        member.setDerived(true);
        member.setTransient(true);
        member.setVolatile(true);
        ExtendedMetaData.INSTANCE.setGroup(member, group);

        EmfModelMapper mapper = new EmfModelMapper();
        XMIResource resource = (XMIResource) mapper.newResourceSet(metamodel).createResource(URI.createURI("s.xmi"));
        Map<String, EObject> made = new LinkedHashMap<>();
        for (String id : List.of("top", "inList", "inPlace", "inMap", "inGroup", "below")) {
            made.put(id, EcoreUtil.create(shelf));
        }
        EObject top = made.get("top");
        resource.getContents().add(top);
        ((EList<EObject>) top.eGet(books)).add(made.get("inList"));
        top.eSet(sign, made.get("inPlace"));
        ((EMap<String, EObject>) top.eGet(labeled)).put("k", made.get("inMap"));
        ((EList<EObject>) top.eGet(member)).add(made.get("inGroup"));
        ((EList<EObject>) made.get("inList").eGet(books)).add(made.get("below"));
        ((EList<EObject>) made.get("below").eGet(see)).add(made.get("inPlace"));
        made.forEach((id, object) -> resource.setID(object, id));

        EmfProject live = new EmfProject(resource, metamodel);
        Project searched = mapper.toProject(resource);
        StructureFacts facts = live.structureFacts();
        ContainmentFacts contains = (type, feature) -> {
            Role role = facts.role(type, feature);
            return role == Role.CONTAINS_ONE || role == Role.CONTAINS_MANY;
        };
        Map<String, Set<ModelElementId>> expected = Map.of("top", Set.of(), "inList", ids("top"), "inPlace", ids("top"),
                "inMap", Set.of(), "inGroup", Set.of(), "below", ids("inList"));
        expected.forEach((id, containers) -> {
            assertEquals(containers, searched.containersOf(ids(id), contains), "searched: " + id);
            assertEquals(containers, live.containersOf(ids(id), contains), "live: " + id);
        });
    }

    private static Set<ModelElementId> ids(String id) {
        return Set.of(ModelElementId.fromString(id));
    }

    private EClass eClass(String name) {
        EClass eClass = EcoreFactory.eINSTANCE.createEClass();
        eClass.setName(name);
        metamodel.getEClassifiers().add(eClass);
        return eClass;
    }

    private EReference contains(EClass owner, String name, int upper) {
        EReference reference = EcoreFactory.eINSTANCE.createEReference();
        reference.setName(name);
        reference.setEType(shelf);
        reference.setUpperBound(upper);
        reference.setContainment(true);
        owner.getEStructuralFeatures().add(reference);
        return reference;
    }
}
