package com.humanfactor.emf.repository.clientkit.emf;

import java.util.Map;
import org.eclipse.emf.ecore.xmi.XMIResource;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EObject;
import com.humanfactor.emf.repository.model.settings.Settings;
import com.humanfactor.emf.repository.model.ReservedIds;
import com.humanfactor.emf.repository.model.FileNodes;
import com.humanfactor.emf.repository.client.workspace.directory.Structure;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.KeyFacts;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;

import org.eclipse.emf.ecore.EReference;

/**
 * The project a whole-project EMF handle ({@code EmfWorkspaceProject}) holds: its EMF model, write-through in an {@link EmfProject}, and beside
 * it the {@code File} nodes that name the blobs the project's attachments use ({@code EmfWorkspaceProject.files()}).
 *
 * <h2>Why beside the model</h2>
 * A whole-project EMF handle maps every element onto an {@code EObject} of its one metamodel, and no metamodel
 * defines {@code File}. But the server keeps a blob only while a {@code File} node in some version of some project
 * names its digest ({@code RepositoryReachableBlobs}). So the nodes live here, in a neutral store the resource never
 * sees, and travel with the project like any element: committed, updated, reverted and kept with it.
 *
 * <h2>Which elements are File nodes</h2>
 * By identifier: an element whose id starts with {@link #FILE_ID_PREFIX}, which only {@code files()} creates.
 * Not by type, because a domain metamodel may define a class named {@code File}, and then its elements belong in the
 * model. A {@code File} node another client made, under another id, still goes to the model, as it did before this
 * class: such projects are the workbench's structured ones, which a whole-project handle does not open.
 *
 * <p>The recorders treat it as they treat the {@link EmfProject} inside it ({@link EmfProject#writesThrough}): an
 * edit to the resource is the project's edit. Not synchronized, like {@link EmfProject}: it is read and written on
 * the model's thread.
 */
public final class EmfProjectWithFiles implements Project {

    /** The prefix of every File node's id in a whole-project EMF handle. */
    public static final String FILE_ID_PREFIX = "file:";

    private static final java.util.Set<String> TREE_TYPES =
            java.util.Set.of("ProjectStructure", "Folder", "Model", FileNodes.TYPE);

    private final EmfProject model;
    private final InMemoryProject files;

    private final EPackage metamodel; // null ⇒ one model, and only File nodes beside it
    private final XMIResource first;

    public EmfProjectWithFiles(EmfProject model, InMemoryProject files) {
        this(model, files, null, null);
    }

    private EmfProjectWithFiles(EmfProject model, InMemoryProject beside, EPackage metamodel, XMIResource first) {
        this.model = Objects.requireNonNull(model, "model");
        this.files = Objects.requireNonNull(beside, "files");
        this.metamodel = metamodel;
        this.first = first;
    }

    // ---- several models ----------------------------------------------------------

    /**
     * A project whose models can each be in a resource of their own, with the project's folder tree and settings
     * beside them. {@code first} holds every element until {@link #arrange} is told where the models are, and after
     * that the ones no model contains.
     *
     * @param beside what {@link #takeBeside} took out of the project {@code first} was built from
     */
    public static EmfProjectWithFiles ofSeveralModels(XMIResource first, EPackage metamodel, InMemoryProject beside) {
        EmfProject model = new EmfProject(first, metamodel);
        model.holdSeveralModels();
        return new EmfProjectWithFiles(model, beside, Objects.requireNonNull(metamodel, "metamodel"), first);
    }

    /** Takes the folder tree, the File nodes and the settings out of {@code project}, and returns them. */
    public static InMemoryProject takeBeside(Project project, EPackage metamodel, ResourceSet resourceSet) {
        List<ModelElementId> ids = new ArrayList<>();
        for (ModelElementId id : project.elementIds()) {
            ModelElement element = project.elementForReading(id);
            if (isBeside(element, metamodel, resourceSet) || isInTheTree(project, element)) {
                ids.add(id);
            }
        }
        InMemoryProject beside = new InMemoryProject();
        for (ModelElementId id : ids) {
            beside.addElement(project.elementForReading(id).deepCopy());
            project.removeElement(id);
        }
        return beside;
    }

    /**
     * Whether {@code element} belongs beside the models: by its id, which a tree node made since 1.11 states
     * ({@link ReservedIds}), or by a type of the tree that the application's metamodel does not itself declare.
     */
    private static boolean isBeside(ModelElement element, EPackage metamodel, ResourceSet resourceSet) {
        ModelElementId id = element.id();
        if (isFileId(id) || Settings.isSettingsId(id) || ReservedIds.isReserved(id)) {
            return true;
        }
        if (!TREE_TYPES.contains(element.type())) {
            return false;
        }
        try {
            return EmfTypes.resolve(resourceSet, metamodel, element.type()) == null;
        } catch (IllegalArgumentException declaredTwice) {
            return false;
        }
    }

    /** For a tree node with an id of its own and a type the metamodel declares too: its containers reach the root. */
    private static boolean isInTheTree(Project project, ModelElement element) {
        if (!TREE_TYPES.contains(element.type())) {
            return false;
        }
        java.util.Set<ModelElementId> seen = new java.util.HashSet<>();
        ModelElement at = element;
        while (at != null && seen.add(at.id())) {
            List<ModelElementId> container = at.allReferences().get(Structure.CONTAINER);
            if (container == null || container.isEmpty()) {
                return false;
            }
            if (Structure.STRUCTURE_ROOT.equals(container.get(0))) {
                return true;
            }
            at = project.contains(container.get(0)) ? project.elementForReading(container.get(0)) : null;
        }
        return false;
    }

    /** Adds an empty resource for one model. Tell {@link #arrange} what goes in it. */
    public void addModel(XMIResource resource) {
        model.addModel(resource);
    }

    /** Takes a model's resource out of the project. What it still holds goes to the first resource. */
    public void removeModel(XMIResource resource) {
        model.removeModel(resource);
    }

    /** Says which resource each model's root belongs in, and returns the roots that have to move to get there. */
    public List<EObject> arrange(Map<ModelElementId, XMIResource> roots) {
        model.homes(roots);
        return model.misplacedRoots();
    }

    /** Moves {@code root} to the resource {@link #arrange} gave it. The project's content does not change. */
    public void bringHome(EObject root) {
        model.bringHome(root);
    }

    /** Whether {@code id} names an element of a model, and not one beside them or one the project does not hold. */
    public boolean isInAModel(ModelElementId id) {
        return partFor(id) == model && model.contains(id);
    }

    /** The object with {@code id}, in whichever model it is, or {@code null}. */
    public EObject eObject(ModelElementId id) {
        return model.resolve(id);
    }

    /** The id of an object of this project's models, or {@code null} for any other object. */
    public ModelElementId idOf(EObject eo) {
        return model.known(eo);
    }

    public static boolean isFileId(ModelElementId id) {
        return id != null && id.value().startsWith(FILE_ID_PREFIX);
    }

    /** The File nodes, live: the store {@code EmfWorkspaceProject.files()} and a kept copy read and write. */
    public InMemoryProject files() {
        return files;
    }

    boolean isBackedBy(org.eclipse.emf.ecore.resource.Resource candidate) {
        return model.isBackedBy(candidate);
    }

    /** A recorder records edits to the resource only, so they are the model's. */
    void observeRecorded(com.humanfactor.emf.repository.operation.AbstractOperation recorded) {
        model.observeRecorded(recorded);
    }

    private Project partFor(ModelElementId id) {
        return isFileId(id) || metamodel != null && files.contains(id) ? files : model;
    }

    @Override
    public boolean contains(ModelElementId id) {
        return partFor(id).contains(id);
    }

    @Override
    public ModelElement element(ModelElementId id) {
        return partFor(id).element(id);
    }

    @Override
    public ModelElement elementForReading(ModelElementId id) {
        return partFor(id).elementForReading(id);
    }

    @Override
    public void addElement(ModelElement element) {
        if (metamodel != null && isBeside(element, metamodel, first.getResourceSet())) {
            files.addElement(element);
        } else {
            partFor(element.id()).addElement(element);
        }
    }

    @Override
    public void removeElement(ModelElementId id) {
        partFor(id).removeElement(id);
    }

    @Override
    public Iterable<ModelElementId> elementIds() {
        List<ModelElementId> ids = new ArrayList<>();
        model.elementIds().forEach(ids::add);
        files.elementIds().forEach(ids::add);
        return ids;
    }

    @Override
    public long structuralVersion() {
        return model.structuralVersion() + files.structuralVersion();
    }

    @Override
    public Project copy() {
        InMemoryProject snapshot = new InMemoryProject();
        for (ModelElementId id : elementIds()) {
            snapshot.addElement(elementForReading(id).deepCopy());
        }
        return snapshot;
    }

    /** The model's metamodel decides containment; a File node contains nothing. */
    @Override
    public boolean containsThrough(String type, String feature) {
        return model.containsThrough(type, feature);
    }

    /** Whether {@code feature} of class {@code type} is a reference to one target at most. */
    public boolean holdsOne(String type, String feature) {
        return model.holdsOne(type, feature);
    }

    @Override
    public com.humanfactor.emf.repository.model.StructureFacts structureFacts() {
        return model.structureFacts();
    }

    @Override
    public KeyFacts keyFacts() {
        return model.keyFacts();
    }

    /** {@link EmfProject#askAboutDuplicatesIn}, on the model: a File node is in no list with keys. */
    public void askAboutDuplicatesIn(Predicate<EReference> lists) {
        model.askAboutDuplicatesIn(lists);
    }

    @Override
    public boolean closesContainmentCycle(ModelElementId child, ModelElementId newParent) {
        return partFor(child) == model && partFor(newParent) == model
                && model.closesContainmentCycle(child, newParent);
    }

    /** A File node refers to nothing and nothing in the model refers to one, so each part answers for its own. */
    @Override
    public Set<ModelElementId> referrersOf(Set<ModelElementId> targets) {
        Set<ModelElementId> referrers = new java.util.LinkedHashSet<>(model.referrersOf(targets));
        referrers.addAll(files.referrersOf(targets));
        return referrers;
    }

    @Override
    public Set<ModelElementId> containersOf(Set<ModelElementId> contents,
                                            com.humanfactor.emf.repository.model.ContainmentFacts containment) {
        Set<ModelElementId> containers = new java.util.LinkedHashSet<>(model.containersOf(contents, containment));
        containers.addAll(files.containersOf(contents, containment));
        return containers;
    }
}
