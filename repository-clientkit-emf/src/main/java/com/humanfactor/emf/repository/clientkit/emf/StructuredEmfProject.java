package com.humanfactor.emf.repository.clientkit.emf;

import com.humanfactor.emf.repository.client.workspace.directory.Structure;
import com.humanfactor.emf.repository.model.FileNodes;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.KeyFacts;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.model.settings.Settings;
import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.emf.ecore.xmi.XMIResource;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * <b>A whole workbench project as a write-through model</b>: the reserved project structure in a neutral store, and
 * each metamodel's domain elements in a live {@link EmfProject} of their own (slice 1 of the shared-model work,
 * where the editor and the project space share one model).
 *
 * <h2>Why a composite</h2>
 * {@link EmfProject} holds a model in a real EMF resource, so applying an operation edits the {@code EObject}s an
 * editor displays. But a workbench project is not one EMF model. It carries Vellum's own structure (spec section 6):
 * a {@code ProjectStructure} root and the {@code Folder}, {@code Model} and {@code File} nodes under it, types no
 * domain metamodel defines; and it can hold several models, each with its own metamodel. Today an editor strips the
 * structure off a copy ({@link EmfModelMapper#domainOnly}) and edits that copy. This holds the structure where it
 * belongs and the domain where an editor can show it, in one {@link Project} whose state equals the neutral
 * project's element for element.
 *
 * <h2>Where an element lives, and why by type</h2>
 * Decided once, when the element is added, and kept until it is removed:
 * <ul>
 *   <li>the structure root, and every element whose type is one of the reserved structure types, live in the
 *       neutral store;</li>
 *   <li>an element whose type a registered metamodel declares lives in that metamodel's {@link EmfProject};</li>
 *   <li>anything else (a type no registered metamodel knows) lives in the neutral store, intact.</li>
 * </ul>
 *
 * <p>By type, not by containment, because containment is not known when the element arrives. {@code
 * DirectoryFacade.createModel} adds a {@code Model} node and only then links it to its folder, and
 * {@code EmfModelMapper.addEmptyModel} creates a model's domain root before the {@code Model} node that points at it
 * exists. {@code domainOnly} identifies structure by its container chain precisely so that a domain class named
 * {@code Model} is not mistaken for it; here that chain does not exist yet at the moment of the decision. So the
 * reserved names win: a domain element whose class is named {@code ProjectStructure}, {@code Folder}, {@code Model} or
 * {@code File} lives in the neutral store. The project stays exact (nothing is lost and its digest is unchanged), but
 * that element is not in the resource an editor shows. {@link #notInTheirModel()} names such elements rather than
 * hiding them.
 *
 * <h2>One resource per metamodel, not per {@code Model} node</h2>
 * Every model of one metamodel shares that metamodel's resource, each model's root a root of the resource. That is
 * what the reflective editor shows today, which maps the whole project's domain under one metamodel. A reference
 * from one metamodel's element to another's is not supported: each {@link EmfProject} resolves references only among
 * its own elements, so such an edge would wait for a target that never arrives there.
 *
 * <h2>Threading, and how it is enforced</h2>
 * Not synchronized, like {@link EmfProject}: an EMF model is read and written on one thread, the host's writer loop.
 * A neutral project never had that rule stated, and a host's background work reads spaces freely: a commit job, a
 * snapshot write, a drift digest. Each of those is a race once the project is a live model the writer loop edits.
 * So after {@link #confine}, every access from another thread is reported to the host as a breach. Building a
 * project and replaying a pending log onto it happen before that, often on a background opener, and are not checked.
 */
public final class StructuredEmfProject implements Project {

    /** The types the reserved structure uses (spec section 6); an element of one always lives in the neutral store. */
    private static final Set<String> RESERVED_TYPES = Set.of("ProjectStructure", "Folder", "Model", FileNodes.TYPE);

    private final List<EPackage> metamodels;
    private final InMemoryProject structure = new InMemoryProject();
    private final Map<EPackage, EmfProject> models = new LinkedHashMap<>();
    private final Map<EPackage, XMIResource> resources = new LinkedHashMap<>();
    /** Which part each element was put in when it was added. */
    private final Map<ModelElementId, Project> where = new HashMap<>();
    /** Bumped when this composite creates a part, so a new part's own counter starting at zero cannot go unnoticed. */
    private long parts;
    /** The one thread allowed to read or write this project once {@link #confine confined}; null until then. */
    private volatile Thread owner;
    private volatile java.util.function.Consumer<IllegalStateException> onBreach;

    /**
     * An empty structured project whose domain elements are routed among {@code metamodels}, first match first.
     * Each metamodel's resource is created on its first element, in a resource set of its own.
     *
     * <p><b>Why a resource set each.</b> The first version shared one, holding every metamodel. The workbench
     * registers two that both declare a class named {@code Library}, and {@link EmfTypes#resolve} looks through the
     * resource set's registry and rightly refuses to choose between two packages declaring one simple name. So every
     * project opened with both registered failed: the threading audit for slice 2 found it in 39 workbench tests.
     * With a resource set each, a model sees only its own metamodel and what that reaches, which is all a model may
     * reference here anyway.
     */
    public StructuredEmfProject(List<EPackage> metamodels) {
        this.metamodels = List.copyOf(metamodels);
    }

    /**
     * {@code project}'s state, as a structured project over {@code metamodels}. {@code project} is only read.
     *
     * <p>Two passes: every domain object is created first, then every element's features are written, so no feature
     * waits for a target that has not been built yet (see {@link EmfProject#reserve} for what waiting cost).
     */
    public static StructuredEmfProject of(Project project, List<EPackage> metamodels) {
        StructuredEmfProject structured = new StructuredEmfProject(metamodels);
        List<ModelElement> elements = new ArrayList<>();
        for (ModelElementId id : project.elementIds()) {
            ModelElement element = project.elementForReading(id).deepCopy();
            elements.add(element);
            Project part = structured.partFor(element);
            structured.where.put(element.id(), part);
            if (part instanceof EmfProject model) {
                model.deferRoots(); // every containment is written below, so only then is a root known
                model.reserve(element);
            }
        }
        for (ModelElement element : elements) {
            structured.addElement(element);
        }
        for (EmfProject model : structured.models.values()) {
            model.rootTheUncontained();
            // Built at open, not on the first commit that deletes something. Measured at 628,146 elements: 56-96 ms
            // on a 2.9-3.5 s reopen (1.9-2.8%) and 43 MB of heap, against 148-184 ms on whichever commit got there
            // first; every lookup after it read 0 ms (design ledger, 2026-12-09). A model this project creates later,
            // on its first element, builds its index when first asked.
            model.indexReferrers();
        }
        return structured;
    }

    /**
     * From now on, only {@code owner} may read or write this project; any other thread's access is handed to
     * {@code onBreach}, which may log it, record it or throw it. Called by a host once the space is complete and
     * about to be published (see {@code ProjectProjection#opened}). The access still proceeds after a handler that
     * returns: what to do about a breach is the host's decision, not this class's.
     */
    public void confine(Thread owner, java.util.function.Consumer<IllegalStateException> onBreach) {
        this.onBreach = Objects.requireNonNull(onBreach, "onBreach");
        this.owner = Objects.requireNonNull(owner, "owner");
    }

    /** Reports an access from a thread other than the owner, once confined. */
    private void owned(String access) {
        Thread confinedTo = owner;
        if (confinedTo != null && Thread.currentThread() != confinedTo) {
            onBreach.accept(new IllegalStateException(access + " of a live model on thread '"
                    + Thread.currentThread().getName() + "', not on '" + confinedTo.getName()
                    + "', the one thread allowed to touch it"));
        }
    }

    // --- what an editor needs -----------------------------------------------------------------------------------

    /** The live resource holding {@code metamodel}'s domain elements, or null when the project has none yet. */
    public XMIResource resourceFor(EPackage metamodel) {
        owned("resourceFor");
        return resources.get(metamodel);
    }

    /**
     * The live resource holding the domain elements of the metamodel whose namespace is {@code metamodelNsUri}, or
     * null when the project has none. By namespace rather than by package, because an editor resolves its metamodel
     * on its own and need not hold the very {@link EPackage} instance this project was built over: a dynamic
     * metamodel registered twice is two instances of one namespace.
     */
    public XMIResource resourceFor(String metamodelNsUri) {
        owned("resourceFor");
        for (Map.Entry<EPackage, XMIResource> entry : resources.entrySet()) {
            if (entry.getKey().getNsURI().equals(metamodelNsUri)) {
                return entry.getValue();
            }
        }
        return null;
    }

    /** Every live model resource, one per metamodel that has elements. */
    public Collection<XMIResource> resources() {
        owned("resources");
        return List.copyOf(resources.values());
    }

    /**
     * Whether {@code candidate} is one of this project's live resources, by identity. A recorder over one of them
     * records into a project that already holds its edits, so it must not apply them again (see
     * {@link EmfProject#writesThrough}).
     */
    boolean isBackedBy(Resource candidate) {
        return resources.containsValue(candidate);
    }

    /**
     * Domain elements living outside their model's resource: neutral-stored, but of a type a registered metamodel
     * declares. Empty unless a domain class shares a reserved structure type name (see the class note), and
     * reported so that an editor showing the resource can say what it cannot show.
     */
    public List<ModelElementId> notInTheirModel() {
        owned("notInTheirModel");
        List<ModelElementId> outside = new ArrayList<>();
        for (ModelElementId id : structure.elementIds()) {
            ModelElement element = structure.elementForReading(id);
            if (RESERVED_TYPES.contains(element.type()) && !isStructure(id, element) && metamodelOf(element.type()) != null) {
                outside.add(id);
            }
        }
        return outside;
    }

    /**
     * A create or delete made on one of the live models and recorded, not applied: each model brings its index up to
     * date, and the routing follows. See {@link EmfProject#observeWriteThrough}.
     */
    void observeRecorded(com.humanfactor.emf.repository.operation.AbstractOperation recorded) {
        owned("a recorded edit");
        for (EmfProject model : models.values()) {
            model.observeRecorded(recorded);
        }
        route(recorded);
    }

    private void route(com.humanfactor.emf.repository.operation.AbstractOperation recorded) {
        if (recorded instanceof com.humanfactor.emf.repository.operation.CreateDeleteOperation createDelete) {
            for (ModelElement carried : createDelete.elements()) {
                ModelElementId id = carried.id();
                where.remove(id);
                for (EmfProject model : models.values()) {
                    if (model.contains(id)) {
                        where.put(id, model);
                    }
                }
            }
        }
        for (com.humanfactor.emf.repository.operation.AbstractOperation sub : recorded.subOperations()) {
            route(sub);
        }
    }

    // --- Project ------------------------------------------------------------------------------------------------

    @Override
    public boolean contains(ModelElementId id) {
        owned("contains");
        Project part = where.get(id);
        return part != null && part.contains(id);
    }

    @Override
    public ModelElement element(ModelElementId id) {
        owned("element");
        Project part = where.get(id);
        return part == null ? null : part.element(id);
    }

    /** Asked of every part: the structure walks (it is small), each live model answers from its index. */
    @Override
    public java.util.Set<ModelElementId> referrersOf(java.util.Set<ModelElementId> targets) {
        owned("referrersOf");
        java.util.Set<ModelElementId> referrers = new java.util.LinkedHashSet<>(structure.referrersOf(targets));
        for (EmfProject model : models.values()) {
            referrers.addAll(model.referrersOf(targets));
        }
        return referrers;
    }

    /** Asked of every part, as {@link #referrersOf} is. */
    @Override
    public java.util.Set<ModelElementId> containersOf(java.util.Set<ModelElementId> contents,
                                                      com.humanfactor.emf.repository.model.ContainmentFacts containment) {
        owned("containersOf");
        java.util.Set<ModelElementId> containers =
                new java.util.LinkedHashSet<>(structure.containersOf(contents, containment));
        for (EmfProject model : models.values()) {
            containers.addAll(model.containersOf(contents, containment));
        }
        return containers;
    }

    /** Whether any part's metamodel contains through it: a type name is one part's, so at most one answers yes. */
    @Override
    public boolean containsThrough(String type, String feature) {
        owned("containsThrough");
        for (EmfProject model : models.values()) {
            if (model.containsThrough(type, feature)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Every registered metamodel's. The project's folders and what is kept neutral have no class, so a merge that touches
     * their references compares operations.
     */
    @Override
    public com.humanfactor.emf.repository.model.StructureFacts structureFacts() {
        owned("structureFacts");
        return new EmfStructure(type -> {
            EPackage metamodel = metamodelOf(type);
            return metamodel == null ? null : EmfTypes.resolve(null, metamodel, type);
        }, EmfTypeNames.PLAIN);
    }

    /** Every registered metamodel's: an element's type is one of theirs, or it is kept neutral and has no keys. */
    @Override
    public KeyFacts keyFacts() {
        owned("keyFacts");
        return EmfKeys.of(metamodels, null, EmfTypeNames.PLAIN, list -> true);
    }


    @Override
    public ModelElement elementForReading(ModelElementId id) {
        owned("elementForReading");
        Project part = where.get(id);
        return part == null ? null : part.elementForReading(id);
    }

    @Override
    public void addElement(ModelElement element) {
        owned("addElement");
        Project part = where.get(element.id());
        if (part == null || !part.contains(element.id())) {
            part = partFor(element);
            where.put(element.id(), part);
        }
        part.addElement(element);
    }

    @Override
    public void removeElement(ModelElementId id) {
        owned("removeElement");
        Project part = where.remove(id);
        if (part != null) {
            part.removeElement(id);
        }
    }

    @Override
    public Iterable<ModelElementId> elementIds() {
        owned("elementIds");
        List<ModelElementId> ids = new ArrayList<>();
        structure.elementIds().forEach(ids::add);
        for (EmfProject model : models.values()) {
            model.elementIds().forEach(ids::add);
        }
        return ids;
    }

    /** The parts' counters summed, plus one for each part created: monotonic, since every term is. */
    @Override
    public long structuralVersion() {
        owned("structuralVersion");
        long version = structure.structuralVersion() + parts;
        for (EmfProject model : models.values()) {
            version += model.structuralVersion();
        }
        return version;
    }

    @Override
    public Project copy() {
        owned("copy");
        InMemoryProject snapshot = new InMemoryProject();
        for (ModelElementId id : elementIds()) {
            snapshot.addElement(elementForReading(id).deepCopy());
        }
        return snapshot;
    }

    // --- routing ------------------------------------------------------------------------------------------------

    private Project partFor(ModelElement element) {
        if (RESERVED_TYPES.contains(element.type()) || element.id().equals(Structure.STRUCTURE_ROOT)
                || Settings.isSettingsId(element.id())) {
            // The settings model by namespace, not type: a domain metamodel declaring a FeatureRule would otherwise
            // claim the project's rules (docs/design/reserved-settings-model.md).
            return structure;
        }
        EPackage metamodel = metamodelOf(element.type());
        return metamodel == null ? structure : modelOf(metamodel);
    }

    /**
     * The first registered metamodel whose own packages declare {@code type}: the metamodel itself, or a package
     * reachable from it (an external type a reference leads to). Null when none does.
     *
     * <p>Asked without any registry, so each metamodel answers only for itself. Two earlier versions did otherwise.
     * One took the first metamodel that answered through a shared registry, which claimed every type for the first
     * metamodel asked; the next let the registry make two metamodels declaring one name an error. A name two
     * packages declare <em>within</em> one metamodel's reach is genuinely ambiguous, and that metamodel is skipped,
     * so the element stays in the neutral store, exact, rather than failing the open.
     */
    private EPackage metamodelOf(String type) {
        for (EPackage metamodel : metamodels) {
            try {
                if (EmfTypes.resolve(null, metamodel, type) != null) {
                    return metamodel;
                }
            } catch (IllegalArgumentException ambiguousWithinThisMetamodel) {
                // skipped: see above
            }
        }
        return null;
    }

    private EmfProject modelOf(EPackage metamodel) {
        EmfProject model = models.get(metamodel);
        if (model == null) {
            ResourceSet ownSet = new EmfModelMapper().newResourceSet(metamodel);
            XMIResource resource = (XMIResource) ownSet.createResource(
                    URI.createURI("vellum-structured:/" + Objects.requireNonNull(metamodel.getNsURI(), "nsURI")));
            model = new EmfProject(resource, metamodel);
            models.put(metamodel, model);
            resources.put(metamodel, resource);
            parts++;
        }
        return model;
    }

    /** Whether {@code element} is reserved structure: the root, or reaches it through its {@code container} chain. */
    private boolean isStructure(ModelElementId id, ModelElement element) {
        java.util.Set<ModelElementId> seen = new java.util.HashSet<>();
        ModelElementId current = id;
        ModelElement at = element;
        while (current != null && seen.add(current)) {
            if (current.equals(Structure.STRUCTURE_ROOT)) {
                return true;
            }
            List<ModelElementId> container = at == null ? List.of() : at.allReferences().getOrDefault(Structure.CONTAINER, List.of());
            current = container.isEmpty() ? null : container.get(0);
            at = current == null ? null : elementForReading(current);
        }
        return false;
    }
}
