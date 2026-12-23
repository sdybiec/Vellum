package com.humanfactor.emf.repository.it.example;

import com.humanfactor.emf.repository.clientkit.emf.EmfModelMapper;
import com.humanfactor.emf.repository.clientkit.emf.ResourcePerModelMapper;
import com.humanfactor.emf.repository.clientkit.emf.ResourcePerModelMapper.ProjectLayout;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.resource.ResourceSet;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Past-the-spike integration for the reserved structure metamodel
 * ({@code docs/design/reserved-structure-metamodel.md}): {@link ResourcePerModelMapper} serializes a project
 * that holds <b>several</b> models — organized by {@code structure} folders — into <b>one resource per
 * model</b>, at a URI whose path is the model's folder chain, plus a structure resource for the folder/model
 * tree. Links that cross a resource boundary — a {@code Model.root} into a domain resource, and a
 * <b>cross-model</b> domain reference (a book in one model whose author lives in another) — are written as
 * EMF {@code href}s and resolved on the way back, so the whole layout round-trips to one unified
 * {@link Project} while storage is split per model.
 *
 * <p>Two catalog models sit in a nested folder tree: {@code Grimm} under {@code Fiction}, {@code Andersen}
 * under {@code Fiction/Classics}. A Grimm book is co-authored by Andersen's writer — the cross-model edge.
 */
class ResourcePerModelSerializationTest {

    private static final String CATALOG_NS = "http://www.humanfactor.com/Catalog/1.0.0";
    private static final URI BASE = URI.createURI("vellum:/library");

    // structure
    private static final String ROOT = "structure-root";
    private static final String FICTION = "folder-fiction";
    private static final String CLASSICS = "folder-classics";
    private static final String GRIMM = "model-grimm";
    private static final String ANDERSEN = "model-andersen";
    // grimm domain
    private static final String GRIMM_LIB = "grimm-lib";
    private static final String JACOB = "grimm-jacob";
    private static final String TALES = "grimm-tales";
    private static final String COLLAB = "grimm-collab";
    // andersen domain
    private static final String ANDERSEN_LIB = "andersen-lib";
    private static final String HANS = "andersen-hans";
    private static final String MERMAID = "andersen-mermaid";

    private EmfModelMapper mapper;
    private ResourceSet rs;
    private EPackage structurePkg;
    private final ResourcePerModelMapper perModel = new ResourcePerModelMapper();

    @BeforeEach
    void metamodels() throws Exception {
        mapper = new EmfModelMapper();
        rs = mapper.newResourceSet();
        structurePkg = mapper.loadMetamodel(rs, ecore("structure.ecore")).get(0);
        mapper.loadMetamodel(rs, ecore("catalog.ecore")); // register the domain package
    }

    @Test
    void modelsSerializeToSeparateResourcesAtTheirFolderPaths() {
        Project project = library();

        ProjectLayout layout = perModel.write(project, rs, structurePkg, BASE);

        assertEquals(URI.createURI("vellum:/library/project.structure"), layout.structureUri());
        assertEquals(URI.createURI("vellum:/library/Fiction/Grimm.xmi"), layout.modelUris().get(id(GRIMM)));
        assertEquals(URI.createURI("vellum:/library/Fiction/Classics/Andersen.xmi"),
                layout.modelUris().get(id(ANDERSEN)));
    }

    @Test
    void eachModelsDomainContentLandsInItsOwnResource() {
        Project project = library();
        ProjectLayout layout = perModel.write(project, rs, structurePkg, BASE);
        Map<URI, String> xmi = perModel.serialize(rs, layout);

        String grimm = xmi.get(layout.modelUris().get(id(GRIMM)));
        String andersen = xmi.get(layout.modelUris().get(id(ANDERSEN)));
        String structure = xmi.get(layout.structureUri());

        // Grimm's books live in Grimm.xmi; Andersen's live in Andersen.xmi — never crossed.
        assertTrue(grimm.contains("Fairy Tales") && grimm.contains("A Collaboration") && grimm.contains("Jacob Grimm"));
        assertFalse(grimm.contains("The Little Mermaid"));
        assertTrue(andersen.contains("The Little Mermaid") && andersen.contains("Hans Andersen"));
        assertFalse(andersen.contains("Fairy Tales"));

        // The structure resource holds the folder/model tree and points into the domain resources by href.
        assertTrue(structure.contains("Fiction") && structure.contains("Classics"));
        assertTrue(structure.contains("Grimm.xmi#" + GRIMM_LIB));
    }

    @Test
    void aCrossModelReferenceIsWrittenAsACrossResourceHref() {
        Project project = library();
        ProjectLayout layout = perModel.write(project, rs, structurePkg, BASE);
        String grimm = perModel.serialize(rs, layout).get(layout.modelUris().get(id(GRIMM)));

        // The Grimm book co-authored by Andersen's Hans references across the resource boundary as an href
        // into Andersen.xmi — relative to Grimm.xmi (which sits one folder up).
        assertTrue(grimm.contains("Classics/Andersen.xmi#" + HANS), grimm);
    }

    @Test
    void theWholeLayoutRoundTripsToOneUnifiedProject() throws Exception {
        Project project = library();
        ProjectLayout layout = perModel.write(project, rs, structurePkg, BASE);
        Map<URI, String> xmi = perModel.serialize(rs, layout);

        // Reload the split resources into a fresh resource set and read them back as one project.
        ResourceSet reload = mapper.newResourceSet();
        mapper.loadMetamodel(reload, ecore("structure.ecore"));
        mapper.loadMetamodel(reload, ecore("catalog.ecore"));
        xmi.forEach((uri, content) -> mapper.loadXmi(reload, uri, content));
        Project restored = perModel.read(reload, layout);

        // Every element came back — one flat graph spanning both models plus the structure.
        for (ModelElementId id : project.elementIds()) {
            assertTrue(restored.contains(id), "missing after round trip: " + id);
        }

        // Structure links survive: the model's folder placement and its domain root.
        assertEquals(List.of(id(FICTION)), restored.element(id(GRIMM)).references("container"));
        assertEquals(List.of(id(CLASSICS)), restored.element(id(ANDERSEN)).references("container"));
        assertEquals(List.of(id(GRIMM_LIB)), restored.element(id(GRIMM)).references("root"));

        // Domain content and the cross-model author edge survive.
        assertEquals("The Little Mermaid", restored.element(id(MERMAID)).getAttribute("title"));
        assertEquals("Book", restored.element(id(COLLAB)).type());
        assertEquals(List.of(id(JACOB)), restored.element(id(TALES)).references("author"));   // intra-model
        assertEquals(List.of(id(HANS)), restored.element(id(COLLAB)).references("author"));    // cross-model
    }

    /** {@code container} and {@code contents} are one two-way reference, and EMF fills either end from the other. */
    @Test
    void aFoldersContentsKeepTheirOrder() {
        for (List<ModelElementId> order : List.of(List.of(id(GRIMM), id(CLASSICS)), List.of(id(CLASSICS), id(GRIMM)))) {
            // The folder comes after its contents, so EMF has filled its list before its own order is read.
            Project library = library();
            Project project = new InMemoryProject();
            List<ModelElementId> ids = new ArrayList<>();
            library.elementIds().forEach(ids::add);
            Collections.reverse(ids);
            ids.forEach(id -> project.addElement(library.element(id)));
            project.element(id(FICTION)).references("contents").addAll(order);
            ResourceSet written = mapper.newResourceSet();
            written.getPackageRegistry().putAll(rs.getPackageRegistry());

            ProjectLayout layout = perModel.write(project, written, structurePkg, BASE);

            assertEquals(order, perModel.read(written, layout).element(id(FICTION)).references("contents"));
        }
    }

    // ---- fixture ---------------------------------------------------------------

    /** A project holding two catalog models in a nested folder tree, with one cross-model author edge. */
    private Project library() {
        InMemoryProject p = new InMemoryProject();
        projectStructure(p, ROOT, "/");
        folder(p, FICTION, "Fiction", ROOT);
        folder(p, CLASSICS, "Classics", FICTION);
        model(p, GRIMM, "Grimm", FICTION, GRIMM_LIB);
        model(p, ANDERSEN, "Andersen", CLASSICS, ANDERSEN_LIB);

        library(p, GRIMM_LIB, "Grimm Library", List.of(JACOB), List.of(TALES, COLLAB));
        writer(p, JACOB, "Jacob Grimm");
        book(p, TALES, "Fairy Tales", JACOB);   // authored within the Grimm model
        book(p, COLLAB, "A Collaboration", HANS); // authored by Andersen's writer — cross-model

        library(p, ANDERSEN_LIB, "Andersen Library", List.of(HANS), List.of(MERMAID));
        writer(p, HANS, "Hans Andersen");
        book(p, MERMAID, "The Little Mermaid", HANS);
        return p;
    }

    private void projectStructure(Project p, String id, String name) {
        ModelElement e = ModelElement.create(id(id), "ProjectStructure");
        e.setAttribute("name", name);
        e.setAttribute("schemaVersion", "1.0.0");
        p.addElement(e);
    }

    private void folder(Project p, String id, String name, String parent) {
        ModelElement e = ModelElement.create(id(id), "Folder");
        e.setAttribute("name", name);
        e.references("container").add(id(parent));
        p.addElement(e);
    }

    private void model(Project p, String id, String name, String parent, String root) {
        ModelElement e = ModelElement.create(id(id), "Model");
        e.setAttribute("name", name);
        e.setAttribute("metamodelNsUri", CATALOG_NS);
        e.references("container").add(id(parent));
        e.references("root").add(id(root));
        p.addElement(e);
    }

    private void library(Project p, String id, String name, List<String> writers, List<String> books) {
        ModelElement e = ModelElement.create(id(id), "Library");
        e.setAttribute("name", name);
        writers.forEach(w -> e.references("writers").add(id(w)));
        books.forEach(b -> e.references("books").add(id(b)));
        p.addElement(e);
    }

    private void writer(Project p, String id, String name) {
        ModelElement e = ModelElement.create(id(id), "Writer");
        e.setAttribute("name", name);
        p.addElement(e);
    }

    private void book(Project p, String id, String title, String author) {
        ModelElement e = ModelElement.create(id(id), "Book");
        e.setAttribute("title", title);
        e.references("author").add(id(author));
        p.addElement(e);
    }

    private static ModelElementId id(String value) {
        return ModelElementId.fromString(value);
    }

    private static URI ecore(String name) throws Exception {
        return URI.createFileURI(Path.of(ResourcePerModelSerializationTest.class.getResource("/models/" + name)
                .toURI()).toAbsolutePath().toString());
    }
}
