package com.humanfactor.emf.repository.it.client.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.api.ValidationException;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.clientkit.emf.EmfMetamodels;
import com.humanfactor.emf.repository.emf.EcoreConformance;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.validate.ConformanceDryRun;
import com.humanfactor.emf.repository.validate.DuplicateKeys;
import com.humanfactor.emf.repository.validation.ConformancePolicy;
import com.humanfactor.emf.repository.version.VersionId;
import java.time.Instant;
import java.util.List;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.junit.jupiter.api.Test;

/**
 * A project whose metamodel declares {@code eKeys}, on a server that checks them (design note {@code ekeys-support.md},
 * step 1; decided 2026-12-24): under the refusing policy a commit is refused for a duplicate key it introduces and not
 * for one it found, and what it found is recorded. The project here already holds a duplicate when it comes to be
 * checked, as one does whose server was upgraded.
 */
class ARefusingServerRefusesOnlyNewDuplicateKeysTest {

    private static final String PROJECT = "keys";
    private static final LogMessage LOG = new LogMessage("test", Instant.EPOCH, "edit");
    private static final EPackage PKG = metamodel();

    @Test
    void workThatHasNothingToDoWithAnOldDuplicateLandsAndTheDuplicateIsRecorded() {
        RepositoryService server = server(ConformancePolicy.REJECT_EVERY_WRITER, "Ada", "Ada", "Cy");
        for (String note : List.of("one", "two")) { // twice: the first must not have proven the state conformant
            ConformanceDryRun dryRun = dryRun(server, set("p2", "note", null, note));
            assertTrue(dryRun.enforced() && dryRun.wouldBeAccepted(), dryRun::toString);
            commit(server, set("p2", "note", null, note));
        }
        assertEquals(2, server.conformanceReport().total(PROJECT), "each accepted version is recorded as it is");
        assertEquals(DuplicateKeys.CODE,
                server.conformanceReport().of(PROJECT).get(0).violations().get(0).code());
    }

    @Test
    void aRenameOntoAKeyInUseIsRefusedAndTheDryRunSaysSo() {
        RepositoryService server = server(ConformancePolicy.REJECT_EVERY_WRITER, "Ada", "Ada", "Cy", "Di");
        VersionId before = server.checkout(PROJECT).version();
        AbstractOperation rename = set("p3", "name", "Di", "Cy");

        ConformanceDryRun dryRun = dryRun(server, rename);
        assertFalse(dryRun.wouldBeAccepted(), dryRun::toString);
        assertEquals(1, dryRun.violations().size(), "the new duplicate, and not the old one: " + dryRun);

        ValidationException refusal = assertThrows(ValidationException.class, () -> commit(server, rename));
        assertTrue(refusal.getMessage().contains("'p2', 'p3' with the same key (name 'Cy')"), refusal::getMessage);
        assertFalse(refusal.getMessage().contains("'p0'"), refusal::getMessage);
        assertEquals(before, server.checkout(PROJECT).version(), "a refused commit moved head");
    }

    @Test
    void aStateThatWasProvenIsCheckedForARenameToo() {
        RepositoryService server = server(ConformancePolicy.REJECT_EVERY_WRITER, "Ada", "Bob");
        commit(server, set("p0", "note", null, "x")); // proves head, so the next commit is judged incrementally
        assertThrows(ValidationException.class, () -> commit(server, set("p1", "name", "Bob", "Ada")));
    }

    @Test
    void mendingTheOldDuplicateLeavesNothingToRecord() {
        RepositoryService server = server(ConformancePolicy.REJECT_EVERY_WRITER, "Ada", "Ada");
        commit(server, set("p1", "name", "Ada", "Bob"));
        assertEquals(0, server.conformanceReport().total(PROJECT));
    }

    @Test
    void underTheDefaultPolicyADuplicateLandsAndIsRecorded() {
        RepositoryService server = server(null, "Ada", "Bob");
        assertTrue(dryRun(server, set("p1", "name", "Bob", "Ada")).wouldBeFlagged());
        commit(server, set("p1", "name", "Bob", "Ada"));
        assertEquals(1, server.conformanceReport().total(PROJECT));
    }

    // ---- harness ---------------------------------------------------------------------------------------------------------

    /** A server whose project was shared, holding people of {@code names}, before anything governed it. */
    private static RepositoryService server(ConformancePolicy policy, String... names) {
        RepositoryService unconfigured = new RepositoryService(new InMemoryPersistenceProvider())
                .withConformanceFactory(new EcoreConformance());
        RepositoryService server = policy == null ? unconfigured : unconfigured.withConformancePolicy(policy);
        InMemoryProject p = new InMemoryProject();
        p.addElement(ModelElement.create(id("d"), "Dept"));
        for (int i = 0; i < names.length; i++) {
            ModelElement person = ModelElement.create(id("p" + i), "Person");
            person.setAttribute("name", names[i]);
            p.addElement(person);
            p.element(id("d")).references("staff").add(person.id());
        }
        server.share(PROJECT, p, LOG, PKG.getNsURI());
        server.uploadMetamodel(PROJECT, EmfMetamodels.toEcoreBundle(PKG));
        return server;
    }

    private static void commit(RepositoryService server, AbstractOperation op) {
        server.commit(PROJECT, "trunk", server.checkout(PROJECT).version(), new ChangePackage(List.of(op), LOG), LOG);
    }

    private static ConformanceDryRun dryRun(RepositoryService server, AbstractOperation op) {
        return server.dryRunConformance(PROJECT, "trunk", server.checkout(PROJECT).version(),
                new ChangePackage(List.of(op), LOG), "client");
    }

    private static AbstractOperation set(String who, String feature, String from, String to) {
        return new AttributeOperation(id(who), feature, from, to);
    }

    private static ModelElementId id(String s) {
        return ModelElementId.fromString(s);
    }

    private static EPackage metamodel() {
        EcoreFactory f = EcoreFactory.eINSTANCE;
        EPackage pkg = f.createEPackage();
        pkg.setName("keys");
        pkg.setNsURI("http://example.org/duplicate-keys");
        pkg.setNsPrefix("keys");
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
