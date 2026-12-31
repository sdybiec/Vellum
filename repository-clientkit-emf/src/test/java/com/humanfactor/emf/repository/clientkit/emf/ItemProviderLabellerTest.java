package com.humanfactor.emf.repository.clientkit.emf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.humanfactor.emf.repository.clientkit.sync.ElementAwareOperationRenderer;
import com.humanfactor.emf.repository.clientkit.sync.ElementLabellers;
import com.humanfactor.emf.repository.clientkit.sync.NameResolver;
import com.humanfactor.emf.repository.model.FeatureMapEntry;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.FeatureMapOperation;
import com.humanfactor.emf.repository.operation.MReferenceMoveOperation;
import java.nio.file.Path;
import java.util.List;
import org.eclipse.emf.common.util.EList;
import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EEnum;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.eclipse.emf.ecore.xmi.XMIResource;
import org.eclipse.emf.edit.provider.ComposedAdapterFactory;
import org.eclipse.emf.edit.provider.resource.ResourceItemProviderAdapterFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * <b>The change trees label a model the way its editor does.</b>
 *
 * <p>Asked for from the Commit dialog, whose sentences read "Set author in Book b0 to Writer w0" for the Gutenberg
 * library: Vellum's own resolver names an element by a {@code name} attribute, which a Book and a Writer do not have, and
 * shows features by their Ecore names. {@link ItemProviderLabeller} asks the EMF.Edit item providers instead. The
 * metamodel here is loaded from an {@code .ecore} and has no generated code, so these are EMF's reflective providers:
 * the case that matters most, since a generated model at least had its icons before.
 */
class ItemProviderLabellerTest {

    private final EmfModelMapper mapper = new EmfModelMapper();
    private final ComposedAdapterFactory factory = new ComposedAdapterFactory();
    private EPackage pkg;
    private ItemProviderLabeller labeller;

    @BeforeEach
    void setUp() throws Exception {
        URI ecore = URI.createFileURI(Path.of(getClass().getResource("/models/library230.ecore").toURI())
                .toAbsolutePath().toString());
        pkg = mapper.loadMetamodel(mapper.newResourceSet(), ecore).get(0);
        factory.addAdapterFactory(new ResourceItemProviderAdapterFactory());
        factory.addAdapterFactory(new VellumReflectiveItemProviderAdapterFactory());
        labeller = new ItemProviderLabeller(factory, List.of(pkg));
    }

    @AfterEach
    void tearDown() {
        ElementLabellers.install(null);
        factory.dispose();
    }

    private static ModelElement writer(String id, String firstName) {
        ModelElement writer = ModelElement.create(ModelElementId.fromString(id), "Writer");
        writer.setAttribute("firstName", firstName);
        return writer;
    }

    @Test
    void anElementIsNamedByItsItemProvider() {
        ModelElement book = ModelElement.create(ModelElementId.fromString("b"), "Book");
        book.setAttribute("name", "Dune");

        assertEquals("Writer Laura", labeller.text(writer("w", "Laura")),
                "a Writer has no name attribute; its provider labels it by its first string attribute");
        assertEquals("Book Dune", labeller.text(book));
        assertNotNull(labeller.image(book), "the provider's image for the class");
    }

    @Test
    void anElementOfAClassNoMetamodelDeclaresHasNoAnswer() {
        assertNull(labeller.text(ModelElement.create(ModelElementId.fromString("x"), "Nope")));
        assertNull(labeller.featureName("Nope", "name"));
    }

    /** A class of a further metamodel is labelled by that one, though the first metamodel has a class of its name. */
    @Test
    void aQualifiedTypeIsOfTheMetamodelItNames() {
        EPackage films = EcoreFactory.eINSTANCE.createEPackage();
        films.setName("films");
        films.setNsPrefix("films");
        films.setNsURI("http://example.org/films");
        EClass film = EcoreFactory.eINSTANCE.createEClass();
        film.setName("Book");
        EAttribute runningTime = EcoreFactory.eINSTANCE.createEAttribute();
        runningTime.setName("runningTime");
        runningTime.setEType(EcorePackage.Literals.ESTRING);
        film.getEStructuralFeatures().add(runningTime);
        films.getEClassifiers().add(film);
        ItemProviderLabeller both = new ItemProviderLabeller(factory, List.of(pkg, films));

        assertEquals("Running Time", both.featureName("http://example.org/films#Book", "runningTime"));
        assertNull(both.featureName("http://example.org/films#Book", "pages"));
        assertNull(both.featureName("Book", "runningTime"));
        assertEquals("Pages", both.featureName("Book", "pages"));
        ModelElement remake = ModelElement.create(ModelElementId.fromString("f"), "http://example.org/films#Book");
        remake.setAttribute("runningTime", "90 min");
        assertEquals("Book 90 min", both.text(remake));
        remake.setAttribute("name", "Remake");
        assertEquals("Book Remake", NameResolver.forProject(projectOf(remake)).nameOf(remake.id()),
                "and without item providers");
    }

    private static Project projectOf(ModelElement element) {
        com.humanfactor.emf.repository.model.InMemoryProject project =
                new com.humanfactor.emf.repository.model.InMemoryProject();
        project.addElement(element);
        return project;
    }

    /**
     * A containment has no property descriptor, so its name comes from the provider's strings or, for a dynamic model,
     * from the feature's name split at its capitals, which is how EMF's reflective providers show it.
     */
    @Test
    void featuresHaveTheirDisplayNames() {
        assertEquals("Birth Year", labeller.featureName("Writer", "birthYear"), "a descriptor's display name");
        assertEquals("Category", labeller.featureName("Book", "category"));
        assertEquals("Borrowed Books", labeller.featureName("Library", "borrowedBooks"), "a containment");
        assertEquals("Writers", labeller.featureName("Library", "writers"));
        assertNull(labeller.featureName("Book", "noSuchFeature"));
    }

    /** An enumeration is stored as its literal's name, a string; it is a literal, not a quotation. */
    @Test
    void anEnumerationValueIsItsLiteralAndAStringIsLeftToTheRenderer() {
        assertEquals("ScienceFiction", labeller.valueText("Book", "category", "ScienceFiction"));
        assertNull(labeller.valueText("Book", "name", "Dune"), "the renderer quotes a string");
        assertEquals("7", labeller.valueText("Book", "pages", 7));
    }

    @Test
    void wordsSplitAFeatureNameAtItsCapitals() {
        assertEquals("Borrowed Books", ItemProviderLabeller.words("borrowedBooks"));
        assertEquals("Isbn", ItemProviderLabeller.words("isbn"));
        assertEquals("Birth Year", ItemProviderLabeller.words("birthYear"));
    }

    /**
     * The whole path the Commit dialog takes: a project resolver built with the labeller installed, a capture overlay,
     * and the shared renderer. Before, these read "Moved a value in writers of Library Gutenberg", "Added a value to
     * books in Library Gutenberg" and "Set category in Book Dune to 'ScienceFiction'".
     */
    @SuppressWarnings("unchecked")
    @Test
    void theCommitDialogsSentencesReadAsTheEditorDoes() {
        XMIResource resource = (XMIResource) mapper.newResourceSet(pkg).createResource(URI.createURI("lib.xmi"));
        EClass libraryClass = (EClass) pkg.getEClassifier("Library");
        EObject library = EcoreUtil.create(libraryClass);
        resource.setID(library, "lib");
        library.eSet(libraryClass.getEStructuralFeature("name"), "Gutenberg");
        resource.getContents().add(library);
        for (String[] w : new String[][] {{"w1", "Laura"}, {"w2", "Mark"}}) {
            EObject writer = EcoreUtil.create((EClass) pkg.getEClassifier("Writer"));
            resource.setID(writer, w[0]);
            writer.eSet(writer.eClass().getEStructuralFeature("firstName"), w[1]);
            ((EList<EObject>) library.eGet(libraryClass.getEStructuralFeature("writers"))).add(writer);
        }
        EObject book = EcoreUtil.create((EClass) pkg.getEClassifier("Book"));
        resource.setID(book, "b1");
        book.eSet(book.eClass().getEStructuralFeature("name"), "Dune");
        ((EList<EObject>) library.eGet(libraryClass.getEStructuralFeature("borrowedBooks"))).add(book);
        Project project = mapper.toProject(resource);
        ModelElementId lib = ModelElementId.fromString("lib");
        ModelElementId b1 = ModelElementId.fromString("b1");
        ModelElement deleted = writer("w9", "Selma");
        String science = ((EEnum) pkg.getEClassifier("BookCategory")).getEEnumLiteral(1).getName();

        ElementLabellers.install(labeller);
        NameResolver names = NameResolver.withCapturedElements(NameResolver.forProject(project),
                List.of(new CreateDeleteOperation(List.of(deleted), true)));
        ElementAwareOperationRenderer renderer = new ElementAwareOperationRenderer(names);

        assertEquals("Drag and Drop: Moved Writer Laura in Writers of Library Gutenberg from position 1 to 2",
                renderer.label(new CompositeOperation(List.of(new MReferenceMoveOperation(lib, "writers",
                        ModelElementId.fromString("w1"), 0, 1)), null, "Drag and Drop")));
        assertEquals("Added Book Dune to Borrowed Books in Library Gutenberg", renderer.label(new FeatureMapOperation(
                lib, "books", true, 0, FeatureMapEntry.ref("borrowedBooks", b1))));
        assertEquals("Set Category in Book Dune to " + science,
                renderer.label(new AttributeOperation(b1, "category", null, science)));
        assertEquals("Deleted Writer Selma", renderer.label(new CreateDeleteOperation(List.of(deleted), true)),
                "a deleted element is labelled from its capture");
        assertNotNull(names.imageOf(b1), "and the tree can show the book's own image");
    }
}
