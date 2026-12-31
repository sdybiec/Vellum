package com.humanfactor.emf.repository.it.emf;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.clientkit.emf.EmfMetamodels;
import com.humanfactor.emf.repository.emf.EcoreConformance;
import com.humanfactor.emf.repository.admin.health.MaintenanceMode;
import com.humanfactor.emf.repository.migration.MigrationService;
import com.humanfactor.emf.repository.migration.MigrationStrategy;
import com.humanfactor.emf.repository.migration.ProjectUpgrader;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.MetamodelsInUse;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.VersioningEngine;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.validate.ConformanceSchema;
import com.humanfactor.emf.repository.validation.ConformancePolicy;
import com.humanfactor.emf.repository.api.ValidationException;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.version.VersionId;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EDataType;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.junit.jupiter.api.Test;

/**
 * A server judges the elements of each metamodel a project uses by that metamodel: the recorded one from what the project
 * stores, a further one from the server's catalogue (several-models-in-a-live-workspace.md, section 4).
 */
class AServerChecksEveryMetamodelOfAProjectTest {

    private static final String PROJECT = "library";
    private static final String BOOKS = "http://example.org/books";
    private static final String FILMS = "http://example.org/films";
    private static final LogMessage LOG = new LogMessage("ada", Instant.EPOCH, "edit");

    private final EPackage books = metamodel("books", "pages", EcorePackage.Literals.EINT);
    private final EPackage films = metamodel("films", "minutes", EcorePackage.Literals.EINT);
    private final VersioningEngine engine = new VersioningEngine(new InMemoryPersistenceProvider(), 5);
    private final RepositoryService service = new RepositoryService(engine)
            .withConformanceFactory(new EcoreConformance()).withConformancePolicy(ConformancePolicy.REJECT_EVERY_WRITER);

    @Test
    void anElementIsJudgedByItsOwnMetamodel() {
        shared();
        service.putCatalogMetamodel(FILMS, EmfMetamodels.toEcoreBundle(films));
        commit(aFilmModel(), item("f1", FILMS + "#Item", "minutes", 90));
        commit(item("b2", "Item", "pages", 7));

        refused("undeclared-feature", item("f2", FILMS + "#Item", "pages", 7));
        refused("undeclared-feature", item("b3", "Item", "minutes", 90));
        refused("minutes", new AttributeOperation(id("f1"), "minutes", 90, "long"));
        commit(new AttributeOperation(id("f1"), "minutes", 90, 91));
    }

    @Test
    void aWriteTheClassDoesNotStoreIsRefusedInAFurtherMetamodelToo() {
        service.withConformancePolicy(ConformancePolicy.FLAG_EVERY_WRITER); // which refuses nothing else
        shared();
        service.putCatalogMetamodel(FILMS, EmfMetamodels.toEcoreBundle(films));
        commit(aFilmModel(), item("f1", FILMS + "#Item", "minutes", 90));
        refused("unstored", new AttributeOperation(id("f1"), "derived", null, 1));
    }

    @Test
    void aMetamodelTheCatalogueLacksIsNamedInTheRefusalAndTakenOncePublished() {
        shared();
        String refusal = refused("catalogue", aFilmModel(), item("f1", FILMS + "#Item", "minutes", 90));
        assertTrue(refusal.contains(FILMS), refusal);
        service.putCatalogMetamodel(FILMS, EmfMetamodels.toEcoreBundle(films));
        commit(aFilmModel(), item("f1", FILMS + "#Item", "minutes", 90));
    }

    @Test
    void theSchemaAClientIsGivenHasTheClassesOfBoth() {
        shared();
        service.putCatalogMetamodel(FILMS, EmfMetamodels.toEcoreBundle(films));
        assertEquals(Set.of("Item"), service.conformanceSchemaOf(PROJECT).orElseThrow().classNames());
        commit(aFilmModel(), item("f1", FILMS + "#Item", "minutes", 90));
        ConformanceSchema both = service.conformanceSchemaOf(PROJECT).orElseThrow();
        assertEquals(Set.of("Item", FILMS + "#Item"), both.classNames());
        assertTrue(both.ambiguousNames().isEmpty());
        assertNotNull(both.classNamed(FILMS + "#Item"));
    }

    /** The engine's index agrees with a full read, through renames of a model's metamodel and the node's deletion. */
    @Test
    void theIndexKnowsWhichMetamodelsAreMentioned() {
        shared();
        mentioned(Set.of());
        commit(aFilmModel());
        mentioned(Set.of(FILMS));
        commit(new AttributeOperation(id("node"), "metamodelNsUri", FILMS, "http://example.org/plays"));
        mentioned(Set.of("http://example.org/plays"));
        commit(new CreateDeleteOperation(service.checkout(PROJECT).project().element(id("node")), true));
        mentioned(Set.of());
    }

    @Test
    void aProjectOfSeveralMetamodelsIsNotUpgraded() {
        shared();
        service.putCatalogMetamodel(FILMS, EmfMetamodels.toEcoreBundle(films));
        MigrationStrategy strategy = new MigrationStrategy() {
            @Override public Project migrate(Project source) {
                return source;
            }

            @Override public Optional<String> sourceMetamodelId() {
                return Optional.of(BOOKS);
            }

            @Override public Optional<String> targetMetamodelId() {
                return Optional.of(BOOKS + "/2");
            }
        };
        ProjectUpgrader upgrader = new ProjectUpgrader(engine, (id, ecore) -> Optional.empty());
        commit(aFilmModel(), item("f1", FILMS + "#Item", "minutes", 90));
        VersionId head = service.headOf(PROJECT, "trunk");

        assertTrue(upgrader.preview(PROJECT, strategy).toString().contains(FILMS));
        assertThrows(IllegalArgumentException.class, () -> upgrader.upgrade(PROJECT, strategy, LOG, "ada"));
        MaintenanceMode maintenance = new MaintenanceMode();
        maintenance.enter(PROJECT);
        assertThrows(IllegalArgumentException.class,
                () -> new MigrationService(engine, maintenance).migrate(PROJECT, "trunk", strategy, LOG));
        assertEquals(head, service.headOf(PROJECT, "trunk"));

        commit(new CreateDeleteOperation(service.checkout(PROJECT).project().element(id("f1")), true));
        assertDoesNotThrow(() -> upgrader.upgrade(PROJECT, strategy, LOG, "ada"), "its last film is gone");
    }

    /** JSON-LD types are IRIs, which often have a {@code #}: that alone makes no second metamodel. */
    @Test
    void aTypeNameWithAHashIsNotAFurtherMetamodelByItself() {
        InMemoryProject project = new InMemoryProject();
        project.addElement(ModelElement.create(id("p"), "http://xmlns.com/terms#Person"));
        assertTrue(MetamodelsInUse.further(project).isEmpty());
    }

    // --- fixture ----------------------------------------------------------------

    private void shared() {
        InMemoryProject seed = new InMemoryProject();
        ModelElement book = ModelElement.create(id("b1"), "Item");
        book.setAttribute("pages", 5);
        seed.addElement(book);
        seed.addElement(ModelElement.create(id("structure:root"), "ProjectStructure"));
        service.share(PROJECT, seed, LOG, BOOKS);
        service.uploadMetamodel(PROJECT, EmfMetamodels.toEcoreBundle(books));
    }

    private void commit(AbstractOperation... operations) {
        service.commit(PROJECT, "trunk", service.headOf(PROJECT, "trunk"), new ChangePackage(List.of(operations), LOG), LOG);
    }

    private String refused(String why, AbstractOperation... operations) {
        VersionId head = service.headOf(PROJECT, "trunk");
        ChangePackage change = new ChangePackage(List.of(operations), LOG);
        assertFalse(service.dryRunConformance(PROJECT, "trunk", head, change, "ada").violations().isEmpty());
        String message = assertThrows(ValidationException.class, () -> commit(operations)).getMessage();
        assertTrue(message.contains(why), message);
        assertEquals(head, service.headOf(PROJECT, "trunk"));
        return message;
    }

    private void mentioned(Set<String> metamodels) {
        VersionId head = service.headOf(PROJECT, "trunk");
        assertEquals(metamodels, engine.metamodelsMentionedAt(PROJECT, head));
        assertEquals(metamodels, MetamodelsInUse.mentionedIn(engine.resolve(PROJECT, head)));
    }

    private static CreateDeleteOperation aFilmModel() {
        ModelElement node = ModelElement.create(id("node"), "Model");
        node.setAttribute("name", "film");
        node.setAttribute("metamodelNsUri", FILMS);
        node.references("container").add(id("structure:root"));
        return new CreateDeleteOperation(node, false);
    }

    private static CreateDeleteOperation item(String id, String type, String feature, int value) {
        ModelElement item = ModelElement.create(id(id), type);
        item.setAttribute(feature, value);
        return new CreateDeleteOperation(item, false);
    }

    private static ModelElementId id(String value) {
        return ModelElementId.fromString(value);
    }

    private static EPackage metamodel(String name, String feature, EDataType type) {
        EcoreFactory f = EcoreFactory.eINSTANCE;
        EPackage pkg = f.createEPackage();
        pkg.setName(name);
        pkg.setNsPrefix(name);
        pkg.setNsURI("http://example.org/" + name);
        EClass item = f.createEClass();
        item.setName("Item");
        item.getEStructuralFeatures().add(attribute(feature, type));
        EAttribute derived = attribute("derived", EcorePackage.Literals.EINT);
        derived.setTransient(true);
        derived.setDerived(true);
        item.getEStructuralFeatures().add(derived);
        pkg.getEClassifiers().add(item);
        return pkg;
    }

    private static EAttribute attribute(String name, EDataType type) {
        EAttribute attribute = EcoreFactory.eINSTANCE.createEAttribute();
        attribute.setName(name);
        attribute.setEType(type);
        return attribute;
    }
}
