package com.humanfactor.emf.repository.emf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.clientkit.emf.EmfModelMapper;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.validate.ConformanceSchema;
import com.humanfactor.emf.repository.validate.DuplicateKeys;
import com.humanfactor.emf.repository.validate.SchemaModelValidator;
import com.humanfactor.emf.repository.validate.Violation;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;
import java.util.Set;
import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EClassifier;
import org.eclipse.emf.ecore.EEnum;
import org.eclipse.emf.ecore.EEnumLiteral;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.eclipse.emf.ecore.xmi.XMIResource;
import org.eclipse.emf.ecore.util.EObjectValidator;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.junit.jupiter.api.Test;

/**
 * <b>{@code eKeys} mean here what they mean in EMF</b> (design note {@code ekeys-support.md}, step 1): random models go
 * through the real mapper and projection, and the lists our rule reports are the lists
 * {@code EObjectValidator.validate_EveryKeyUnique} reports.
 *
 * <p>The keys are chosen for what mapping does to them: a string; an int, which is absent from the neutral model when it
 * holds its default; an enum, which travels as its literal's name; and a many-valued one. Values are drawn from so few
 * that both verdicts are common, and the test counts them.
 */
class EKeysAgreeWithEmfTest {

    private static final EcoreFactory F = EcoreFactory.eINSTANCE;
    private static final EcorePackage E = EcorePackage.eINSTANCE;

    private final EPackage pkg = F.createEPackage();
    private final EEnum grade = F.createEEnum();
    private final EClass person = type("Person");
    private final EClass dept = type("Dept");
    private final EAttribute first = attribute("first", E.getEString(), 1);
    private final EAttribute rank = attribute("rank", E.getEInt(), 1);
    private final EAttribute level = attribute("level", grade, 1);
    private final EAttribute tags = attribute("tags", E.getEString(), -1);

    EKeysAgreeWithEmfTest() {
        pkg.setName("keys");
        pkg.setNsURI("http://example.org/keys");
        pkg.setNsPrefix("keys");
        grade.setName("Grade");
        for (String name : List.of("LOW", "HIGH")) {
            EEnumLiteral literal = F.createEEnumLiteral();
            literal.setName(name);
            literal.setValue(grade.getELiterals().size());
            grade.getELiterals().add(literal);
        }
        pkg.getEClassifiers().add(grade);
        person.getEStructuralFeatures().addAll(List.of(first, rank, level, tags));
    }

    @Test
    void onRandomModelsTheSameListsAreReported() {
        dept.getEStructuralFeatures().addAll(List.of(
                keyed("byName", first), keyed("byRankAndLevel", rank, level), keyed("byTags", tags), keyed("free")));
        int duplicated = 0;
        int clean = 0;
        for (long seed = 0; seed < 300; seed++) {
            Random random = new Random(seed);
            List<EObject> depts = new ArrayList<>();
            for (int d = 0; d < 2; d++) {
                EObject owner = EcoreUtil.create(dept);
                EcoreUtil.setID(owner, "d" + d);
                for (EReference list : dept.getEAllReferences()) {
                    for (int i = random.nextInt(4); i > 0; i--) {
                        listOf(owner, list).add(randomPerson(random));
                    }
                }
                depts.add(owner);
            }
            EmfModelMapper mapper = new EmfModelMapper();
            XMIResource resource = (XMIResource) mapper.newResourceSet(pkg)
                    .createResource(URI.createURI("keys.xmi"));
            resource.getContents().addAll(depts);
            Project project = mapper.toProject(resource);

            Set<String> emf = new TreeSet<>();
            for (EObject owner : depts) {
                for (EReference list : dept.getEAllReferences()) {
                    if (!new Emf().unique(owner, list)) {
                        emf.add(EcoreUtil.getID(owner) + "." + list.getName());
                    }
                }
            }
            Set<String> ours = new TreeSet<>();
            for (Violation v : new SchemaModelValidator(schema()).validate(project)) {
                assertEquals(DuplicateKeys.CODE, v.code(), v::toString);
                ours.add(project.element(com.humanfactor.emf.repository.model.ModelElementId.fromString(v.elementId()))
                        .getAttribute("code") + "." + v.feature());
            }
            assertEquals(emf, ours, "seed " + seed);
            duplicated += emf.size();
            clean += depts.size() * dept.getEAllReferences().size() - emf.size();
        }
        assertTrue(duplicated > 300 && clean > 300, duplicated + " lists with a duplicate, " + clean + " without");
    }

    @Test
    void theProjectionCarriesTheKeysInOrder() {
        dept.getEStructuralFeatures().add(keyed("staff", rank, first));
        assertEquals(List.of("rank", "first"), keysOf("staff"));
    }

    @Test
    void aKeyThatCannotBeComparedLeavesTheWholeListUnchecked() {
        EAttribute derived = attribute("shown", E.getEString(), 1);
        derived.setTransient(true);
        derived.setVolatile(true);
        derived.setDerived(true);
        EAttribute bytes = attribute("photo", E.getEByteArray(), 1);
        person.getEStructuralFeatures().addAll(List.of(derived, bytes));
        dept.getEStructuralFeatures().addAll(List.of(keyed("a", first, derived), keyed("b", first, bytes)));
        assertEquals(List.of(), keysOf("a"), "a derived attribute is not stored, so half the key would be judged");
        assertEquals(List.of(), keysOf("b"), "EMF compares an array by identity, so no two are ever equal there");
    }

    /** The one rule of EMF's validator this compares with, asked of one list: it is protected there. */
    private static final class Emf extends EObjectValidator {
        boolean unique(EObject owner, EReference list) {
            return list.getEKeys().isEmpty() || !owner.eIsSet(list)
                    || validate_KeyUnique(owner, list, null, new HashMap<>());
        }
    }

    // ---- harness ---------------------------------------------------------------------------------------------------------

    private EObject randomPerson(Random random) {
        EObject p = EcoreUtil.create(person);
        if (random.nextBoolean()) {
            p.eSet(first, random.nextBoolean() ? "Ada" : "Bob");
        }
        if (random.nextBoolean()) {
            p.eSet(rank, random.nextInt(2)); // 0 is the default, so half of these set nothing
        }
        if (random.nextBoolean()) {
            p.eSet(level, grade.getELiterals().get(random.nextInt(2)).getInstance());
        }
        for (int i = random.nextInt(3); i > 0; i--) {
            @SuppressWarnings("unchecked")
            Collection<Object> held = (Collection<Object>) p.eGet(tags);
            held.add(i == 1 ? "x" : "y");
        }
        return p;
    }

    private List<String> keysOf(String feature) {
        return schema().classNamed("Dept").checkedFeatures().stream()
                .filter(f -> f.name().equals(feature)).findFirst().orElseThrow().eKeys();
    }

    private ConformanceSchema schema() {
        return EcoreSchemas.of("keys", List.of(pkg));
    }

    private EClass type(String name) {
        EClass c = F.createEClass();
        c.setName(name);
        if (name.equals("Dept")) {
            EAttribute code = attribute("code", E.getEString(), 1);
            code.setID(true);
            c.getEStructuralFeatures().add(code);
        }
        pkg.getEClassifiers().add(c);
        return c;
    }

    private EReference keyed(String name, EAttribute... keys) {
        EReference r = F.createEReference();
        r.setName(name);
        r.setEType(person);
        r.setUpperBound(-1);
        r.setContainment(true);
        r.getEKeys().addAll(List.of(keys));
        return r;
    }

    private static EAttribute attribute(String name, EClassifier type, int upper) {
        EAttribute a = F.createEAttribute();
        a.setName(name);
        a.setEType(type);
        a.setUpperBound(upper);
        return a;
    }

    @SuppressWarnings("unchecked")
    private static List<EObject> listOf(EObject owner, EStructuralFeature list) {
        return (List<EObject>) owner.eGet(list);
    }
}
