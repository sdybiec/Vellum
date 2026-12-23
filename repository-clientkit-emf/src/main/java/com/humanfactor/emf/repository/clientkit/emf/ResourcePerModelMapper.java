package com.humanfactor.emf.repository.clientkit.emf;

import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.model.settings.Settings;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.eclipse.emf.ecore.xmi.XMIResource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Structure-aware, <b>resource-per-model</b> EMF binding (design note
 * {@code docs/design/reserved-structure-metamodel.md}; spec §6.1, §14.4). Where {@link EmfModelMapper}
 * maps one {@link Project} to one {@link Resource}, this maps a project that holds <em>several</em> models —
 * organized by the reserved {@code structure} metamodel ({@code ProjectStructure} / {@code Folder} /
 * {@code Model}) — to <em>many</em> resources in one {@link ResourceSet}:
 *
 * <ul>
 *   <li>one <b>structure resource</b> ({@code project.structure}) holding the folder/model tree;</li>
 *   <li>one <b>domain resource per {@link Model}</b>, at a URI whose path is the model's folder chain and
 *       whose file name is the model name — its contents are the domain subtree reachable from
 *       {@code Model.root};</li>
 *   <li>and, when the project carries the reserved settings model, one <b>settings resource</b>
 *       ({@code project.settings}) holding {@code settings:root} and its rules. Its package is registered by this
 *       class, from the copy {@link EmfSettings} ships, rather than assumed.</li>
 * </ul>
 *
 * <p>Because every object lives in the same {@code ResourceSet}, EMF serializes the links that cross a
 * resource boundary — a {@code Model.root} pointing into a domain resource, and a domain reference from one
 * model to another — as cross-resource {@code href}s, and resolves them on the way back. The whole layout
 * round-trips to a single unified {@code Project}, so the operation algebra keeps running over one flat graph
 * while storage is split per model.
 *
 * <p>Assumptions: element ids are the EObjects' XMI ids (as in {@link EmfModelMapper}); the reserved
 * {@code structure} package and every domain package are registered in the {@code ResourceSet}; each
 * {@code Model} has one {@code root} and its domain subtree is reachable from that root by containment.
 */
public final class ResourcePerModelMapper {

    public static final String STRUCTURE_NS_URI = "http://www.humanfactor.com/ProjectStructure/1.0.0";
    public static final String STRUCTURE_RESOURCE = "project.structure";

    private static final String TYPE_PROJECT_STRUCTURE = "ProjectStructure";
    private static final String TYPE_MODEL = "Model";
    private static final String TYPE_FOLDER = "Folder";
    private static final String FEATURE_NAME = "name";
    private static final String FEATURE_CONTAINER = "container";
    private static final String FEATURE_ROOT = "root";

    /**
     * The physical layout produced by {@link #write}: the instance resources and which model each is, and the
     * settings resource when the project carries the reserved settings model ({@code null} when it does not).
     */
    public record ProjectLayout(URI structureUri, Map<ModelElementId, URI> modelUris, URI settingsUri) {
        public ProjectLayout {
            modelUris = Map.copyOf(modelUris);
        }

        /** A layout with no settings resource — every layout written before the settings model existed. */
        public ProjectLayout(URI structureUri, Map<ModelElementId, URI> modelUris) {
            this(structureUri, modelUris, null);
        }

        /** Every instance-resource URI (structure first, then the models, then any settings), for serialization/reload. */
        public List<URI> instanceUris() {
            List<URI> uris = new ArrayList<>();
            uris.add(structureUri);
            uris.addAll(modelUris.values());
            if (settingsUri != null) {
                uris.add(settingsUri);
            }
            return uris;
        }
    }

    // ---- Project -> many resources --------------------------------------------

    /**
     * Materializes {@code project} into a structure resource plus one resource per {@link Model}, all under
     * {@code baseUri} in {@code resourceSet}. Returns the layout (resource URIs).
     */
    public ProjectLayout write(Project project, ResourceSet resourceSet, EPackage structurePkg, URI baseUri) {
        Map<ModelElementId, EObject> objects = new LinkedHashMap<>();

        // Pass 1: create every EObject (structure + domain) and set its attributes.
        //
        // elementForReading throughout this method, for the reason EmfModelMapper.toResource gives at length: this is
        // a whole-project walk, element() promotes into a lazy project's overlay, and a walk through it would make
        // the whole project resident in server form while the EMF form is being built beside it. Every read here is
        // a read -- fresh EObjects, values copied out, no ModelElement retained or mutated.
        // The settings package is registered here, not assumed: a project's settings are the project's, so a caller
        // that never heard of them must still be able to write the project (docs/design/reserved-settings-model.md).
        EPackage settingsPkg = project.contains(Settings.SETTINGS_ROOT) ? EmfSettings.register(resourceSet) : null;
        for (ModelElementId id : project.elementIds()) {
            ModelElement element = project.elementForReading(id);
            // A settings element's class is the settings package's, found by its namespace and never by its simple
            // name -- which a domain metamodel might also declare, and EmfTypes would then refuse as ambiguous.
            EClass eClass = Settings.isSettingsId(id) && settingsPkg != null
                    ? (EClass) settingsPkg.getEClassifier(element.type())
                    : EmfTypes.resolve(resourceSet, structurePkg, element.type());
            if (eClass == null) {
                throw new IllegalArgumentException("no EClass '" + element.type() + "' reachable while writing "
                        + id);
            }
            EObject eo = EcoreUtil.create(eClass);
            objects.put(id, eo);
            for (Map.Entry<String, Object> attr : element.attributes().entrySet()) {
                EStructuralFeature feature = eClass.getEStructuralFeature(attr.getKey());
                if (feature instanceof EAttribute && !feature.isMany()) {
                    eo.eSet(feature, EmfEnums.toEmf(feature, attr.getValue()));
                }
            }
        }

        // Pass 2: wire references. Setting the `container` edge maintains `contents` via its eOpposite, so the
        // structure tree becomes real containment; domain containment nests the domain subtrees.
        TwoWayReferenceOrder order = new TwoWayReferenceOrder();
        for (ModelElementId id : project.elementIds()) {
            EObject eo = objects.get(id);
            for (Map.Entry<String, List<ModelElementId>> ref :
                    project.elementForReading(id).allReferences().entrySet()) {
                EStructuralFeature feature = eo.eClass().getEStructuralFeature(ref.getKey());
                if (!(feature instanceof EReference reference)) {
                    continue;
                }
                Collection<EObject> recorded = order.follow(eo, reference, ref.getValue());
                for (ModelElementId targetId : ref.getValue()) {
                    EObject target = objects.get(targetId);
                    if (target == null) {
                        continue;
                    }
                    if (reference.isMany()) {
                        @SuppressWarnings("unchecked")
                        List<EObject> list = (List<EObject>) eo.eGet(reference);
                        list.add(target);
                    } else {
                        eo.eSet(reference, target);
                    }
                    if (recorded != null) {
                        recorded.add(target);
                    }
                }
            }
        }

        order.restore();

        // Placement: the structure root anchors the structure resource; each model's root anchors its own.
        URI structureUri = baseUri.appendSegment(STRUCTURE_RESOURCE);
        XMIResource structureResource = (XMIResource) resourceSet.createResource(structureUri);
        structureResource.getContents().add(objects.get(projectStructureRoot(project)));

        Map<ModelElementId, URI> modelUris = new LinkedHashMap<>();
        for (ModelElementId id : project.elementIds()) {
            ModelElement element = project.elementForReading(id);
            if (!TYPE_MODEL.equals(element.type())) {
                continue;
            }
            URI uri = modelUri(project, id, baseUri);
            XMIResource modelResource = (XMIResource) resourceSet.createResource(uri);
            modelResource.getContents().add(objects.get(domainRoot(element)));
            modelUris.put(id, uri);
        }

        // The settings root anchors its own resource, beside the structure; its rules are contained under it.
        URI settingsUri = null;
        if (settingsPkg != null) {
            settingsUri = baseUri.appendSegment(EmfSettings.SETTINGS_RESOURCE);
            XMIResource settingsResource = (XMIResource) resourceSet.createResource(settingsUri);
            settingsResource.getContents().add(objects.get(Settings.SETTINGS_ROOT));
        }

        // Now everything is contained under a placed root: stamp each EObject's XMI id in its owning resource.
        for (Map.Entry<ModelElementId, EObject> entry : objects.entrySet()) {
            Resource owner = entry.getValue().eResource();
            if (!(owner instanceof XMIResource xmi)) {
                throw new IllegalArgumentException("element not reachable from any model/structure root: "
                        + entry.getKey());
            }
            xmi.setID(entry.getValue(), entry.getKey().value());
        }

        return new ProjectLayout(structureUri, modelUris, settingsUri);
    }

    // ---- many resources -> Project --------------------------------------------

    /**
     * Reads the instance resources named by {@code layout} (already loaded into {@code resourceSet}) back into
     * one unified {@link Project}, resolving cross-resource references first.
     */
    public Project read(ResourceSet resourceSet, ProjectLayout layout) {
        List<Resource> resources = new ArrayList<>();
        for (URI uri : layout.instanceUris()) {
            resources.add(resourceSet.getResource(uri, false));
        }
        return readResources(resourceSet, resources);
    }

    /**
     * Reads a structured workspace whose entry point is the structure resource at {@code structureUri} —
     * discovering each model's resource by following its {@code Model.root} — back into one unified
     * {@link Project}. This is the share path: a client hands over its structure resource and the models it
     * points at are pulled in without a pre-built layout.
     */
    public Project read(ResourceSet resourceSet, URI structureUri) {
        Resource structure = resourceSet.getResource(structureUri, true);
        EcoreUtil.resolveAll(resourceSet);
        LinkedHashSet<Resource> resources = new LinkedHashSet<>();
        resources.add(structure);
        structure.getAllContents().forEachRemaining(content -> {
            EObject eo = (EObject) content;
            if (TYPE_MODEL.equals(eo.eClass().getName())) {
                Object root = eo.eGet(eo.eClass().getEStructuralFeature(FEATURE_ROOT));
                if (root instanceof EObject rootObject && rootObject.eResource() != null) {
                    resources.add(rootObject.eResource());
                }
            }
        });
        // The settings resource, when the project has one, sits beside the structure under a fixed name; nothing
        // in the structure points at it, so it is found by that name rather than by a reference.
        URI settingsUri = structureUri.trimSegments(1).appendSegment(EmfSettings.SETTINGS_RESOURCE);
        if (resourceSet.getResource(settingsUri, false) != null
                || resourceSet.getURIConverter().exists(settingsUri, null)) {
            EmfSettings.register(resourceSet);
            resources.add(resourceSet.getResource(settingsUri, true));
        }
        return readResources(resourceSet, new ArrayList<>(resources));
    }

    private Project readResources(ResourceSet resourceSet, List<Resource> resources) {
        EcoreUtil.resolveAll(resourceSet); // resolve cross-resource hrefs before we walk them
        InMemoryProject project = new InMemoryProject();
        for (Resource resource : resources) {
            resource.getAllContents().forEachRemaining(eo ->
                    project.addElement(EmfModelMapper.toModelElement((EObject) eo, ResourcePerModelMapper::idOf)));
        }
        return project;
    }

    /**
     * Maps every element to the instance-resource URI that owns it, for the resources named by {@code layout}
     * (already loaded in {@code resourceSet}). This is what lets an incremental checkout translate a set of
     * changed element ids into the set of files that actually have to be rewritten.
     */
    public Map<ModelElementId, URI> ownership(ResourceSet resourceSet, ProjectLayout layout) {
        Map<ModelElementId, URI> owners = new LinkedHashMap<>();
        for (URI uri : layout.instanceUris()) {
            Resource resource = resourceSet.getResource(uri, false);
            if (resource == null) {
                continue;
            }
            resource.getAllContents().forEachRemaining(content -> owners.put(idOf((EObject) content), uri));
        }
        return owners;
    }

    // ---- serialization convenience --------------------------------------------

    /** Serializes each instance resource in {@code layout} to XMI, keyed by URI (for storage/inspection). */
    public Map<URI, String> serialize(ResourceSet resourceSet, ProjectLayout layout) {
        Map<URI, String> xmi = new LinkedHashMap<>();
        for (URI uri : layout.instanceUris()) {
            xmi.put(uri, toXmi((XMIResource) resourceSet.getResource(uri, false)));
        }
        return xmi;
    }

    // ---- helpers ---------------------------------------------------------------

    private ModelElementId projectStructureRoot(Project project) {
        for (ModelElementId id : project.elementIds()) {
            if (TYPE_PROJECT_STRUCTURE.equals(project.elementForReading(id).type())) {
                return id;
            }
        }
        throw new IllegalArgumentException("project has no ProjectStructure root");
    }

    private ModelElementId domainRoot(ModelElement model) {
        List<ModelElementId> root = model.references(FEATURE_ROOT);
        if (root.isEmpty()) {
            throw new IllegalArgumentException("Model '" + model.getAttribute(FEATURE_NAME) + "' has no root");
        }
        return root.get(0);
    }

    /** {@code baseUri / folder / … / ModelName.xmi} — the model's folder chain plus its (file-safe) name. */
    private URI modelUri(Project project, ModelElementId modelId, URI baseUri) {
        URI uri = baseUri;
        for (String folder : folderPath(project, modelId)) {
            uri = uri.appendSegment(fileSafe(folder));
        }
        String name = String.valueOf(project.elementForReading(modelId).getAttribute(FEATURE_NAME));
        return uri.appendSegment(fileSafe(name) + ".xmi");
    }

    /** The folder names from the root down to the model's parent, top-first. */
    private List<String> folderPath(Project project, ModelElementId modelId) {
        List<String> segments = new ArrayList<>();
        ModelElementId current = parentOf(project, modelId);
        while (current != null && TYPE_FOLDER.equals(project.elementForReading(current).type())) {
            segments.add(0, String.valueOf(project.elementForReading(current).getAttribute(FEATURE_NAME)));
            current = parentOf(project, current);
        }
        return segments;
    }

    private ModelElementId parentOf(Project project, ModelElementId id) {
        List<ModelElementId> container = project.elementForReading(id).references(FEATURE_CONTAINER);
        return container.isEmpty() ? null : container.get(0);
    }

    private static String fileSafe(String name) {
        return name.replaceAll("[^A-Za-z0-9._-]", "-");
    }

    private static ModelElementId idOf(EObject eo) {
        if (eo.eResource() instanceof XMIResource xmi && xmi.getID(eo) != null) {
            return ModelElementId.fromString(xmi.getID(eo));
        }
        // Fallback for an object without an assigned XMI id (should not happen for our instances).
        return ModelElementId.fromString(EcoreUtil.getURI(eo).toString());
    }

    private static String toXmi(XMIResource resource) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            resource.save(out, Map.of());
            return out.toString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot serialize XMI", e);
        }
    }
}
