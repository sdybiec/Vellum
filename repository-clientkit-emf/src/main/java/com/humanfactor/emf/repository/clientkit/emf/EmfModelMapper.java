package com.humanfactor.emf.repository.clientkit.emf;

import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.client.workspace.directory.DirectoryFacade;
import com.humanfactor.emf.repository.client.workspace.directory.Structure;
import com.humanfactor.emf.repository.conflict.FeatureConflictPolicy;
import com.humanfactor.emf.repository.clientkit.mapping.ContentType;
import com.humanfactor.emf.repository.clientkit.mapping.ProjectMetamodel;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.model.FeatureMapEntry;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.MapValue;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.model.settings.Settings;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EAnnotation;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EClassifier;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.emf.ecore.resource.impl.ResourceSetImpl;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.eclipse.emf.ecore.xmi.XMIResource;
import org.eclipse.emf.ecore.xmi.impl.EcoreResourceFactoryImpl;
import org.eclipse.emf.ecore.xmi.impl.XMIResourceFactoryImpl;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * The foundational EMF binding (spec §4.1, §6.1): bridges a real EMF {@link Resource}
 * (EObjects, XMI) and the repository's metamodel-agnostic {@link Project} graph.
 *
 * <p>This is the share/checkout boundary — an EMF model is mapped <b>into</b> a
 * {@code Project} to be versioned/operated on, and a {@code Project} state is mapped
 * <b>back</b> to EMF for the client. Each {@code EObject}'s XMI id is used as its stable
 * {@link ModelElementId}, so identity survives the round trip. Operations continue to run
 * on the metamodel-agnostic {@code Project}; only this class touches EMF.
 */
public final class EmfModelMapper {

    /** A ResourceSet configured for XMI instances, {@code .ecore} metamodels, and the given metamodels. */
    public ResourceSet newResourceSet(EPackage... metamodels) {
        ResourceSet rs = new ResourceSetImpl();
        Map<String, Object> factories = rs.getResourceFactoryRegistry().getExtensionToFactoryMap();
        factories.put(Resource.Factory.Registry.DEFAULT_EXTENSION, new XMIResourceFactoryImpl());
        factories.put("ecore", new EcoreResourceFactoryImpl()); // so an .ecore metamodel can be loaded too
        for (EPackage metamodel : metamodels) {
            rs.getPackageRegistry().put(metamodel.getNsURI(), metamodel);
        }
        return rs;
    }

    /**
     * Loads an {@code .ecore} metamodel, registers every {@link EPackage} it defines by nsURI in the
     * resource set (so instances loaded into the same set resolve their types), and returns the roots.
     * The share/checkout methods still take an {@code EPackage}; this is the file-based way to obtain one.
     */
    public List<EPackage> loadMetamodel(ResourceSet resourceSet, URI ecoreUri) {
        Resource resource = resourceSet.getResource(ecoreUri, true);
        List<EPackage> packages = new ArrayList<>();
        for (EObject root : resource.getContents()) {
            if (root instanceof EPackage ePackage) {
                // Register this package and every metamodel it references (e.g. the external Person
                // package a Library reaches through `patrons`), so instances resolve their types.
                for (EPackage reachable : EmfTypes.reachable(ePackage)) {
                    resourceSet.getPackageRegistry().put(reachable.getNsURI(), reachable);
                }
                packages.add(ePackage);
            }
        }
        if (packages.isEmpty()) {
            throw new IllegalArgumentException("no EPackage found in " + ecoreUri);
        }
        return packages;
    }

    // ---- metamodel-derived conflict policy (spec §8.3, §8.5) -------------------

    /**
     * EAnnotation source for explicit per-feature conflict-policy overrides on an {@code EReference}. Details:
     * {@code order} = {@code "ignore"} | {@code "significant"} (overrides {@code isOrdered()}), and
     * {@code key} = {@code "<attributeName>"} (declares a keyed containment feature). An override always wins
     * over the structural derivation below.
     */
    public static final String CONFLICT_ANNOTATION_SOURCE = "http://humanfactor.com/emf/conflict";

    /**
     * Derives a {@link FeatureConflictPolicy} from the metamodel(s), so the conflict detector learns the
     * per-feature semantics the operation algebra erases at this boundary (the motivation in §8.5). For every
     * many-valued reference reachable from the given roots:
     *
     * <ul>
     *   <li><b>Order</b> — a feature is <em>unordered</em> (its ordering conflicts relax to none) iff
     *       {@code EReference.isOrdered()} is false, or an override annotation says {@code order=ignore}.</li>
     *   <li><b>Keyed uniqueness</b> — a <em>containment</em> feature is keyed by an attribute when its target
     *       {@code EClass} has an {@code isID()} attribute, or an override annotation names one via {@code key}.</li>
     * </ul>
     *
     * <p>The {@link FeatureConflictPolicy} is keyed by feature <em>name</em> (all an operation carries), so
     * homonyms across classes are merged <b>conservatively</b>: a name is declared unordered only when
     * <em>every</em> many-reference with that name is unordered (never silently relax an ordering conflict —
     * §8.2), and a key is registered only when all keyed homonyms agree on it (an ambiguous key is dropped
     * rather than guessed). Features not covered keep the safe defaults (ordered, unkeyed).
     */
    public FeatureConflictPolicy conflictPolicy(EPackage... metamodels) {
        Map<String, Boolean> unorderedByName = new HashMap<>();      // name -> every homonym is unordered
        Map<String, Set<String>> keysByName = new HashMap<>();       // name -> distinct derived key attributes

        for (EPackage root : metamodels) {
            for (EPackage pkg : EmfTypes.reachable(root)) {
                for (EClassifier classifier : pkg.getEClassifiers()) {
                    if (!(classifier instanceof EClass eClass)) {
                        continue;
                    }
                    for (EReference reference : eClass.getEAllReferences()) {
                        if (!reference.isMany() || EmfMaps.isMapFeature(reference)) {
                            continue; // map features carry intrinsic key conflicts, not name-keyed list policy
                        }
                        String name = reference.getName();
                        unorderedByName.merge(name, !isOrdered(reference), (x, y) -> x && y);
                        if (reference.isContainment()) {
                            String key = keyAttribute(reference);
                            if (key != null) {
                                keysByName.computeIfAbsent(name, n -> new HashSet<>()).add(key);
                            }
                        }
                    }
                    // Many-valued attributes carry the same order policy: an unordered attribute (a set) relaxes
                    // its ordering conflicts, exactly as an unordered reference does.
                    for (EAttribute attribute : eClass.getEAllAttributes()) {
                        if (attribute.isMany() && !EmfFeatureMaps.isFeatureMapFeature(attribute)
                                && !EmfFeatureMaps.isFeatureMapMember(attribute)) {
                            unorderedByName.merge(attribute.getName(), !attribute.isOrdered(), (x, y) -> x && y);
                        }
                    }
                }
            }
        }

        FeatureConflictPolicy.Builder builder = FeatureConflictPolicy.builder();
        unorderedByName.forEach((name, unordered) -> {
            if (Boolean.TRUE.equals(unordered)) {
                builder.unordered(name);
            }
        });
        keysByName.forEach((name, keys) -> {
            if (keys.size() == 1) { // unambiguous across homonyms; otherwise don't guess
                builder.keyedBy(name, keys.iterator().next());
            }
        });
        return builder.build();
    }

    /** Whether {@code reference}'s order means something, by the metamodel or its override annotation. */
    static boolean isOrdered(EReference reference) {
        String override = conflictDetail(reference, "order");
        if ("ignore".equalsIgnoreCase(override)) {
            return false;
        }
        if ("significant".equalsIgnoreCase(override)) {
            return true;
        }
        return reference.isOrdered();
    }

    private static String keyAttribute(EReference reference) {
        String override = conflictDetail(reference, "key");
        if (override != null && !override.isBlank()) {
            return override;
        }
        EClass target = reference.getEReferenceType();
        if (target == null) {
            return null;
        }
        for (EAttribute attribute : target.getEAllAttributes()) {
            if (attribute.isID()) {
                return attribute.getName();
            }
        }
        return null;
    }

    private static String conflictDetail(EReference reference, String detail) {
        EAnnotation annotation = reference.getEAnnotation(CONFLICT_ANNOTATION_SOURCE);
        return annotation == null ? null : annotation.getDetails().get(detail);
    }

    /**
     * The name of {@code reference}'s opposite feature, or {@code null} if the reference is not bidirectional.
     * This is the metamodel fact ({@code EReference.getEOpposite()}) that the notification translator stamps onto
     * the reference operations it mints ({@code bidirectional}/{@code oppositeFeature}), so an operation carries
     * which feature on the other end an edit also touches — the input a reservation-based detector needs to
     * reserve both ends of a bidirectional edit (spec §8.5). Previously left unpopulated (erased at this
     * boundary); reading it here keeps every EMF-metadata lookup in one class.
     */
    public static String oppositeFeatureName(EReference reference) {
        EReference opposite = reference.getEOpposite();
        return opposite == null ? null : opposite.getName();
    }

    /**
     * The names of reference features that are <b>single-valued</b> across the metamodel(s) — the lookup a
     * reservation detector uses to treat an operation's opposite endpoint as 1:1 (a contradiction slot) via
     * {@code ReservationConflictDetector.withOpposites}. Because operations are keyed by feature <em>name</em>, a
     * name is included only when <em>every</em> reference with that name is single-valued (a many-valued homonym
     * excludes it) — conservative for a hard-conflict-<em>raising</em> rule, so a many-valued opposite is never
     * mistaken for a 1:1 endpoint.
     */
    public Set<String> singleValuedReferenceFeatures(EPackage... metamodels) {
        Map<String, Boolean> allSingleValued = new HashMap<>();
        for (EPackage root : metamodels) {
            for (EPackage pkg : EmfTypes.reachable(root)) {
                for (EClassifier classifier : pkg.getEClassifiers()) {
                    if (classifier instanceof EClass eClass) {
                        for (EReference reference : eClass.getEAllReferences()) {
                            if (EmfMaps.isMapFeature(reference)) {
                                continue;
                            }
                            allSingleValued.merge(reference.getName(), !reference.isMany(), (x, y) -> x && y);
                        }
                    }
                }
            }
        }
        Set<String> singleValued = new HashSet<>();
        allSingleValued.forEach((name, single) -> {
            if (Boolean.TRUE.equals(single)) {
                singleValued.add(name);
            }
        });
        return singleValued;
    }

    /**
     * The names of <b>containment</b> reference features across the metamodel(s) — the lookup a reservation
     * detector uses to reserve the container slot (so a concurrent reparent is a conflict) via
     * {@code ReservationConflictDetector.withContainers}. Any reference with a containment homonym is included:
     * over-including only makes an extra candidate, never a missed conflict.
     */
    public Set<String> containmentFeatures(EPackage... metamodels) {
        Set<String> containment = new HashSet<>();
        for (EPackage root : metamodels) {
            for (EPackage pkg : EmfTypes.reachable(root)) {
                for (EClassifier classifier : pkg.getEClassifiers()) {
                    if (classifier instanceof EClass eClass) {
                        for (EReference reference : eClass.getEAllReferences()) {
                            if (reference.isContainment() && !EmfMaps.isMapFeature(reference)) {
                                containment.add(reference.getName());
                            }
                        }
                    }
                }
            }
        }
        return containment;
    }

    // ---- EMF Resource -> Project ----------------------------------------------

    /** Reads an EMF resource into a fresh {@link Project} (elements keyed by XMI id). */
    public Project toProject(XMIResource resource) {
        EmfElementIds ids = new EmfElementIds(resource);
        InMemoryProject project = new InMemoryProject();
        EmfTypeNames names = EmfTypeNames.in(resource);
        resource.getAllContents().forEachRemaining(o -> {
            EObject eo = (EObject) o;
            if (EmfMaps.isMapEntry(eo)) {
                return; // a map entry is carried as a cell on its owner, not as a standalone element
            }
            project.addElement(toModelElement(eo, ids::of, names));
        });
        return project;
    }

    /**
     * Maps one {@link EObject} to a {@link ModelElement} (attributes + references by id),
     * resolving element ids through {@code idFn}. Shared by {@link #toProject} and the
     * notification recorder.
     *
     * <p>The type is named as the object's resource set names it. An object that is in no resource has lost what says
     * so: give the names yourself for one of a project with several metamodels.
     */
    public static ModelElement toModelElement(EObject eo, Function<EObject, ModelElementId> idFn) {
        return toModelElement(eo, idFn, EmfTypeNames.in(eo.eResource()));
    }

    /** {@link #toModelElement(EObject, Function)}, with the type named by {@code names}. */
    public static ModelElement toModelElement(EObject eo, Function<EObject, ModelElementId> idFn, EmfTypeNames names) {
        ModelElement element = ModelElement.create(idFn.apply(eo), names.nameOf(eo.eClass()));
        for (EAttribute attribute : eo.eClass().getEAllAttributes()) {
            if (attribute.isTransient()) {
                // Transient features are not part of the persistent state (XMI does not serialize them); they are
                // computed views. Skipping them also avoids calling a derived/volatile getter that a generated model
                // may leave unimplemented (an @generated stub that throws UnsupportedOperationException).
                continue;
            }
            if (EmfFeatureMaps.isFeatureMapMember(attribute)) {
                continue; // a derived view into a feature-map group — the group feature carries the data
            }
            if (EmfFeatureMaps.isFeatureMapFeature(attribute)) {
                element.featureMap(attribute.getName()).addAll(EmfFeatureMaps.read(eo, attribute, idFn));
                continue;
            }
            if (attribute.isMany()) {
                for (Object value : (List<?>) eo.eGet(attribute)) {
                    element.attributeValues(attribute.getName()).add(EmfEnums.toStorable(attribute, value));
                }
                continue;
            }
            if (eo.eIsSet(attribute)) {
                element.setAttribute(attribute.getName(), EmfEnums.toStorable(attribute, eo.eGet(attribute)));
            }
        }
        for (EReference reference : eo.eClass().getEAllReferences()) {
            if (reference.isTransient()) {
                continue; // transient/derived references are computed, not persisted (see the attribute loop above)
            }
            if (EmfFeatureMaps.isFeatureMapMember(reference)) {
                continue; // a derived view into a feature-map group — the group feature carries the data
            }
            if (EmfMaps.isMapFeature(reference)) {
                element.mapValues(reference.getName()).putAll(EmfMaps.read(eo, reference, idFn));
                continue;
            }
            Object value = eo.eGet(reference);
            if (reference.isMany()) {
                for (Object target : (List<?>) value) {
                    element.references(reference.getName()).add(idFn.apply((EObject) target));
                }
            } else if (value != null) {
                element.references(reference.getName()).add(idFn.apply((EObject) value));
            }
        }
        return element;
    }

    // ---- Project -> EMF Resource ----------------------------------------------

    /**
     * The domain-only view of {@code project}: the same elements with the reserved project structure (spec §6 —
     * the {@code ProjectStructure} root and the {@code Folder}/{@code Model} nodes under it) and the reserved
     * settings model (every element in the {@code settings:} namespace) removed, so
     * {@link #toResource} can map it under a single domain metamodel that does not define those reserved types.
     * A no-op (returns {@code project} unchanged) when the project carries no reserved structure — so callers that
     * map plain domain projects pay nothing. The reserved nodes are found by their {@code container} chain to the
     * well-known structure root, not by type name, so a domain type happening to be called {@code Model} is safe.
     */
    public static Project domainOnly(Project project) {
        boolean structured = project.contains(Structure.STRUCTURE_ROOT);
        boolean settled = project.contains(Settings.SETTINGS_ROOT);
        if (!structured && !settled) {
            return project;
        }
        // The reserved settings model goes too (docs/design/reserved-settings-model.md): its ProjectSettings and
        // FeatureRule types are in no domain metamodel, so leaving them in would fail toResource for every project
        // that adopts settings -- the editor, the export, the history view. Found by namespace, not by type name,
        // for the reason the structure walk gives: a domain class may be called FeatureRule.
        Set<ModelElementId> reserved = structured ? reservedStructure(project) : Set.of();
        InMemoryProject domain = new InMemoryProject();
        for (ModelElementId id : project.elementIds()) {
            if (!reserved.contains(id) && !Settings.isSettingsId(id)) {
                // For reading, as in toResource: this is a whole-project walk, and element() would promote every
                // element of a lazy project into its overlay on the way past. The copy the domain view keeps is the
                // domain view's, and it is released with it; an overlay entry is the source project's and is not.
                domain.addElement(project.elementForReading(id));
            }
        }
        return domain;
    }

    /** The reserved-structure node ids: the structure root and every element whose container chain reaches it. */
    private static Set<ModelElementId> reservedStructure(Project project) {
        Set<ModelElementId> reserved = new HashSet<>();
        reserved.add(Structure.STRUCTURE_ROOT);
        for (ModelElementId id : project.elementIds()) {
            Set<ModelElementId> chain = new HashSet<>();
            for (ModelElementId cur = id; cur != null && chain.add(cur); ) {
                if (cur.equals(Structure.STRUCTURE_ROOT)) {
                    reserved.add(id);
                    break;
                }
                // For reading: a container chain per element is the same whole-project walk, read more than once.
                // And read through allReferences(), not references(CONTAINER): the per-feature accessor is
                // get-or-create, so asking the question wrote an empty `container` entry onto every element it
                // asked about. On a lazy project the decoded element is discarded and the write vanished; on an
                // InMemoryProject, elementForReading is a default delegating to element, so it was the
                // project's own element -- a read that quietly added a reserved feature to every domain element
                // of the model it was about to strip. (ADR 0019 slice 3 found the same shape in RubricValidator.)
                ModelElement owner = project.elementForReading(cur);
                List<ModelElementId> container = owner == null
                        ? List.of() : owner.allReferences().getOrDefault(Structure.CONTAINER, List.of());
                cur = container.isEmpty() ? null : container.get(0);
            }
        }
        return reserved;
    }

    /**
     * Reads an EMF resource into a {@link Project} that carries the reserved structure (spec §6): the domain graph
     * from {@link #toProject}, plus a {@code ProjectStructure} root and a single {@code Model} node (named
     * {@code modelName}, {@code metamodelNsUri = nsUri}) linked to the resource's root object. The result is what the
     * Model Explorer browses and the reflective editor opens — the counterpart {@link #domainOnly} strips back off for
     * mapping. Built through the authoritative {@link DirectoryFacade#createModel}. The resource's first content is the
     * model root (the common single-root case).
     */
    public Project toStructuredProject(XMIResource resource, String modelName, String nsUri) {
        Project domain = toProject(resource);
        if (resource.getContents().isEmpty()) {
            return domain; // nothing to anchor a model node to
        }
        ModelElementId domainRoot = new EmfElementIds(resource).of(resource.getContents().get(0));
        ProjectSpace space = new ProjectSpace("structured", domain);
        DirectoryFacade directory = new DirectoryFacade(space);
        ModelElementId modelNode = directory.createModel("", modelName, domainRoot);
        if (nsUri != null && !nsUri.isBlank()) {
            // One primitive writes both the ADR 0014 content-type and the ADR 0008 nsURI a legacy reader uses.
            ProjectMetamodel.stamp(space.project().element(modelNode),
                    ContentType.of(ContentType.SCHEME_EMF, nsUri));
        }
        return space.project();
    }

    /**
     * Adds a new, empty model of {@code rootClass} to {@code space}'s reserved structure (the New-Model action; drill-
     * down {@code vellum-rcp-emf-onboarding.md} §6). Creates a default root {@link EObject}, records it as a pending
     * {@code create} operation, then links a {@code Model} node named {@code name} under {@code folderPath} to it
     * through {@link DirectoryFacade#createModel} (which materializes the structure root on demand). The edits are
     * ordinary pending operations — a commit publishes the new model. Returns the new {@code Model} node id.
     */
    public static ModelElementId addEmptyModel(ProjectSpace space, EPackage metamodel, EClass rootClass,
                                               String folderPath, String name) {
        EObject rootObject = EcoreUtil.create(rootClass);
        ModelElementId rootId = ModelElementId.create();
        ModelElement rootElement = toModelElement(rootObject, eo -> rootId);
        CreateDeleteOperation create = new CreateDeleteOperation(rootElement, false);
        // Applied and recorded explicitly, so marked as model work: a recorder over a live model would otherwise
        // record the create a second time (ProjectSpace#isInModelWork).
        space.runOnModelThread(() -> create.apply(space.project()));
        space.record(create);
        DirectoryFacade directory = new DirectoryFacade(space);
        ModelElementId modelNode = directory.createModel(folderPath, name, rootId);
        // Recorded as operations (not direct mutations) so the stamp commits — and reverts — with the node. Same two
        // attributes ProjectMetamodel.stamp writes; spelled out here because they have to travel as change operations.
        ContentType contentType = ContentType.of(ContentType.SCHEME_EMF, metamodel.getNsURI());
        for (AttributeOperation stamp : List.of(
                new AttributeOperation(modelNode, Structure.METAMODEL_NS_URI, null, contentType.identifier()),
                new AttributeOperation(modelNode, Structure.CONTENT_TYPE, null, contentType.format()))) {
            space.runOnModelThread(() -> stamp.apply(space.project()));
            space.record(stamp);
        }
        return modelNode;
    }

    /** Materializes a {@link Project} state as an EMF resource under the given metamodel. */
    public XMIResource toResource(Project project, EPackage metamodel, ResourceSet resourceSet, URI uri) {
        return toResource(project, metamodel, (XMIResource) resourceSet.createResource(uri));
    }

    /**
     * Materializes a {@link Project} state into an existing (empty) {@link XMIResource} under the given metamodel —
     * the fill-in-place variant of {@link #toResource(Project, EPackage, ResourceSet, URI)}. It is for callers that
     * must populate a resource they were handed rather than create their own: e.g. a {@code Resource.Factory} that
     * materializes a checked-out model inside another editor's resource set when that editor loads it by URI. The
     * resource's own {@link ResourceSet} resolves the metamodel's types.
     *
     * <p><b>What becomes a resource root is decided by the materialized graph, not by the source project.</b> An
     * element nothing contains once the references are wired is a root; everything else is reached through its
     * container. The distinction matters when {@code metamodel} is not the one the project was written against — a
     * migration — because a reference that is an ordinary one in the source can be the <em>container</em> end of a
     * containment here, and wiring it re-parents the object. Deciding from the source's containment features instead
     * would call such an object a root as well and leave it in two places at once.
     */
    /**
     * What to do with a reference whose target the project does not hold.
     *
     * <p>{@link #DROPPED} is what this mapper has always done and remains the default, because on a
     * whole-project checkout an absent target is an anomaly the validator refuses rather than a shape to
     * represent. On a <b>partition fragment</b> it is the ordinary case, and dropping loses the edge — see
     * {@link PartitionProxies}.
     */
    public interface AbsentTargets {

        /** The historical behaviour: the reference is not wired and nothing is recorded. */
        AbsentTargets DROPPED = (reference, target) -> java.util.Optional.empty();

        /** A stand-in for {@code target}, or empty to drop as {@link #DROPPED} does. */
        java.util.Optional<EObject> standInFor(EReference reference, ModelElementId target);

        /**
         * Proxies into {@code projectId} at {@code version} — the partition-fragment policy. A reference whose
         * declared type cannot be instantiated still drops; {@link #toResourceWithProxies} counts those.
         */
        static AbsentTargets proxiedInto(String projectId,
                                         com.humanfactor.emf.repository.version.VersionId version) {
            return (reference, target) -> PartitionProxies.proxyFor(reference, projectId, version, target);
        }
    }

    /** What a fragment's materialisation did with the edges leaving it. */
    public record FragmentResult(XMIResource resource, int proxied, int unproxyable) {

        /**
         * Edges that left the fragment and could not be represented, because their declared reference type is
         * abstract. Non-zero means the model is missing edges it knows about — which is still strictly better
         * than the silent drop, and is the number to look at before trusting a fragment.
         */
        public boolean complete() {
            return unproxyable == 0;
        }
    }

    /**
     * Materializes a <b>partition fragment</b>, turning every reference that leaves it into an EMF proxy that
     * resolves by fetching the partition holding its target — step 4 of
     * {@code docs/design/partition-scoped-reads.md}.
     *
     * <p>A separate entry point rather than a flag on {@link #toResource(Project, EPackage, XMIResource)},
     * because the two callers want opposite things from the same situation and the note's rule for step 3
     * applies here too: the whole-project path must not change. An absent target in a full checkout is an
     * anomaly; in a fragment it is the point.
     *
     * @param projectId the project to resolve proxies against
     * @param version   the version to resolve them at — carried in each proxy URI, never taken from the head
     *                  later, because a resolve is a second call and resolving against "now" would tear the read
     */
    public FragmentResult toResourceWithProxies(Project fragment, EPackage metamodel, XMIResource resource,
                                                String projectId,
                                                com.humanfactor.emf.repository.version.VersionId version) {
        int[] counts = new int[2]; // [proxied, unproxyable]
        AbsentTargets proxies = AbsentTargets.proxiedInto(projectId, version);
        XMIResource filled = toResource(fragment, metamodel, resource, (reference, target) -> {
            java.util.Optional<EObject> proxy = proxies.standInFor(reference, target);
            counts[proxy.isPresent() ? 0 : 1]++;
            return proxy;
        });
        return new FragmentResult(filled, counts[0], counts[1]);
    }

    public XMIResource toResource(Project project, EPackage metamodel, XMIResource resource) {
        return toResource(project, metamodel, resource, AbsentTargets.DROPPED);
    }

    private XMIResource toResource(Project project, EPackage metamodel, XMIResource resource,
                                   AbsentTargets absent) {
        ResourceSet resourceSet = resource.getResourceSet();
        // Sized up front, and each element type resolved once per call rather than once per element: measured on a
        // 628,146-element checkout (Sonoteca D-1025) the map's growth and the per-element type walk were about a
        // tenth and a twelfth of the build, and these two took the whole checkout from 14-15 s to 11 s. A Project
        // has no size, so the ids are counted, which is a walk of ids and not of elements.
        int count = 0;
        for (ModelElementId ignored : project.elementIds()) {
            count++;
        }
        Map<ModelElementId, EObject> objects = new LinkedHashMap<>(count * 4 / 3 + 16);
        Map<String, EClass> classes = new java.util.HashMap<>();

        // Pass 1: create EObjects + set attributes.
        //
        // elementForReading, not element, and that choice is the difference between a checkout that fits in a heap and
        // one that does not. On a lazy project -- BlobBackedProject -- element() PROMOTES the decoded element into an
        // overlay so that an in-place apply is not lost, and its own class note says what that costs: "a whole-project
        // walk through element would promote the whole project -- which is what elementForReading exists to avoid".
        // This method is exactly that walk, and it is a pure read: it builds fresh EObjects with EcoreUtil.create and
        // copies values out, never retaining or mutating a ModelElement. Reading through the editing accessor held the
        // entire project in memory in server form while the EMF form was still being built beside it, which is an
        // OutOfMemoryError on a large one rather than a slowdown. No state distinguishes the two accessors, so only
        // TheResourceIsBuiltByReadingTest, which counts the calls, can keep this honest.
        for (ModelElementId id : project.elementIds()) {
            ModelElement element = project.elementForReading(id);
            EClass eClass = classes.computeIfAbsent(element.type(),
                    type -> EmfTypes.resolve(resourceSet, metamodel, type));
            if (eClass == null) {
                throw EmfTypes.unknown(element.type(), metamodel);
            }
            EObject eo = EcoreUtil.create(eClass);
            resource.setID(eo, id.value());
            objects.put(id, eo);
            for (Map.Entry<String, Object> attr : element.attributes().entrySet()) {
                EStructuralFeature feature = eClass.getEStructuralFeature(attr.getKey());
                if (feature instanceof EAttribute && !feature.isMany()) {
                    eo.eSet(feature, EmfEnums.toEmf(feature, attr.getValue()));
                }
            }
            // Many-valued attributes: append each datatype value to the feature's list, in order.
            for (Map.Entry<String, List<Object>> ma : element.allMultiAttributes().entrySet()) {
                EStructuralFeature feature = eClass.getEStructuralFeature(ma.getKey());
                if (!(feature instanceof EAttribute) || !feature.isMany()
                        || EmfFeatureMaps.isFeatureMapFeature(feature)) {
                    continue;
                }
                @SuppressWarnings("unchecked")
                List<Object> list = (List<Object>) eo.eGet(feature);
                for (Object value : ma.getValue()) {
                    list.add(EmfEnums.toEmf(feature, value));
                }
            }
        }

        // Pass 2: wire references. Nothing records "is this contained" on the side any more -- the
        // graph itself is asked in pass 3, and the reason is in the comment there.
        TwoWayReferenceOrder order = new TwoWayReferenceOrder();
        for (ModelElementId id : project.elementIds()) {
            EObject eo = objects.get(id);
            // One read per element rather than three. Same reason as pass 1, and on a lazy project this also decodes
            // once instead of three times for the same element.
            ModelElement element = project.elementForReading(id);
            for (Map.Entry<String, List<ModelElementId>> ref : element.allReferences().entrySet()) {
                EStructuralFeature feature = eo.eClass().getEStructuralFeature(ref.getKey());
                if (!(feature instanceof EReference reference)) {
                    continue;
                }
                Collection<EObject> recorded = order.follow(eo, reference, ref.getValue());
                for (ModelElementId targetId : ref.getValue()) {
                    EObject target = objects.get(targetId);
                    if (target == null) {
                        // The fragment does not hold the target. Historically this dropped the edge in silence;
                        // a partition fragment asks for a proxy instead. See AbsentTargets.
                        target = absent.standInFor(reference, targetId).orElse(null);
                    }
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
            // Map-valued features (EMap): rebuild each entry through the EMap; a containment-keyed or
            // containment-valued entry contains that element, so it is not also a resource root.
            for (Map.Entry<String, Map<Object, MapValue>> mf : element.allMaps().entrySet()) {
                EStructuralFeature feature = eo.eClass().getEStructuralFeature(mf.getKey());
                if (!EmfMaps.isMapFeature(feature)) {
                    continue;
                }
                EReference mapRef = (EReference) feature;
                for (Map.Entry<Object, MapValue> entry : mf.getValue().entrySet()) {
                    EmfMaps.put(eo, mapRef, entry.getKey(), entry.getValue(), objects::get);
                }
            }
            // Feature-map-valued features (FeatureMap): rebuild each group in order; a containment member
            // contains its value element, so that element is not also a resource root.
            for (Map.Entry<String, List<FeatureMapEntry>> fm : element.allFeatureMaps().entrySet()) {
                EStructuralFeature feature = eo.eClass().getEStructuralFeature(fm.getKey());
                if (!EmfFeatureMaps.isFeatureMapFeature(feature)) {
                    continue;
                }
                EAttribute fmFeature = (EAttribute) feature;
                int index = 0;
                for (FeatureMapEntry entry : fm.getValue()) {
                    EmfFeatureMaps.add(eo, fmFeature, index++, entry, objects::get);
                }
            }
        }

        order.restore();

        // Pass 3: whatever nothing contains becomes a resource root.
        //
        // Asked of the materialized graph -- eContainer() -- and not of the source project's
        // containment features. Those two can disagree, and the case where they do is a metamodel
        // migration: when the target metamodel makes the opposite of a source reference a CONTAINER
        // reference, pass 2's eSet re-parents the object as a side effect of wiring it, while the
        // source feature it came from is not a containment at all. A tally built from the source
        // then calls that object a root, and adding it to getContents() when it already has an
        // eContainer leaves it in two places: getAllContents() visits it twice and getID() returns
        // null for it, so a write-back would give it a fresh key. eContainer() is the authority on
        // what contains what and cannot disagree with itself, so it is what decides.
        for (EObject eo : objects.values()) {
            if (eo.eContainer() == null) {
                resource.getContents().add(eo);
            }
        }
        return resource;
    }

    // ---- XMI serialization -----------------------------------------------------

    /** Serializes a resource to an XMI string. */
    public String toXmi(XMIResource resource) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            resource.save(out, Map.of());
            return out.toString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot serialize XMI", e);
        }
    }

    /** Loads an XMI string into a new resource in the given resource set. */
    public XMIResource loadXmi(ResourceSet resourceSet, URI uri, String xmi) {
        XMIResource resource = (XMIResource) resourceSet.createResource(uri);
        try {
            resource.load(new ByteArrayInputStream(xmi.getBytes(StandardCharsets.UTF_8)), Map.of());
            return resource;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot load XMI", e);
        }
    }

    /**
     * Loads an XMI instance from a file, streamed rather than buffered as a {@link String} — the path to
     * take for a large model (a big {@code .xmi} should not be read into a heap {@code String} first).
     */
    public XMIResource loadXmi(ResourceSet resourceSet, URI uri, Path xmiFile) {
        XMIResource resource = (XMIResource) resourceSet.createResource(uri);
        try (InputStream in = Files.newInputStream(xmiFile)) {
            resource.load(in, Map.of());
            return resource;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot load XMI from " + xmiFile, e);
        }
    }
}
