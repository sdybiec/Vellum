package com.humanfactor.emf.repository.clientkit.emf;

import com.humanfactor.emf.repository.model.FeatureMapEntry;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.MapValue;
import com.humanfactor.emf.repository.model.KeyFacts;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;

import org.eclipse.emf.common.util.EList;
import org.eclipse.emf.common.util.TreeIterator;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.InternalEObject;
import org.eclipse.emf.ecore.util.ECrossReferenceAdapter;
import org.eclipse.emf.ecore.util.InternalEList;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.eclipse.emf.ecore.xmi.XMIResource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * A write-through EMF-backed {@link Project} (spec §4.1, §6.1): the model lives in a real
 * EMF {@link XMIResource}, and operations apply directly to {@link EObject}s. There is no
 * in-memory mirror — {@link #element} returns an {@link EmfModelElement} whose mutators
 * (attribute set, reference add/remove/move) modify the EMF model in place.
 *
 * <p>{@link #copy()} returns a detached, serializable {@link InMemoryProject} snapshot, so
 * server-side version snapshots of EMF-backed projects remain serializable.
 */
public final class EmfProject implements Project {

    private final XMIResource resource;
    private final EPackage metamodel;
    private final EmfElementIds ids;
    private final Map<ModelElementId, EObject> byId = new LinkedHashMap<>();
    /**
     * Objects removed from this model by id: something may still point at them ({@link #referrersOf}), and one whose
     * element comes back is that element again ({@link #reserve}). {@link EmfElementIds} remembers them all anyway.
     * A plain remove (EMF's Cut) leaves other references on the detached object, and {@link #byId} forgets the id, so
     * without this a commit could not find the object its referrers still name.
     */
    private final Map<ModelElementId, EObject> removed = new java.util.HashMap<>();
    /** Who refers to what, kept current by EMF once installed; null until first needed. See {@link #referrersOf}. */
    private ECrossReferenceAdapter inverse;
    /**
     * Links whose target had not arrived yet, keyed by the id each is waiting for.
     *
     * <p>{@link #addElement} writes an element's own references as it adds it, and a reference can name an
     * element this project does not hold yet — inside one {@code CreateDeleteOperation} carrying a subtree, the
     * parent is added before the children it contains. That link used to be DROPPED, silently: the child arrived
     * a moment later as a resource root with nothing pointing at it, and the model was quietly missing an edge
     * that the operation had recorded correctly.
     *
     * <p>Only this implementation had the problem, which is why it went unseen. {@link InMemoryProject} stores
     * reference ids verbatim and does not care what order elements arrive in; this one resolves each id to a live
     * {@link EObject} at the moment it is written, so for this one arrival order is everything.
     */
    private final Map<ModelElementId, List<PendingLink>> waitingFor = new LinkedHashMap<>();
    // Bumped only when byId's key set changes (see Project.structuralVersion). elementIds() derives from byId,
    // so this tracks exactly the mutations that would change a consumer's index of the id set.
    private long structuralVersion;

    /**
     * A link recorded on {@code owner}'s {@code feature} that is waiting for its target to be added, with the whole
     * list the feature is meant to hold, so the target goes where that order puts it and not at the end.
     */
    private record PendingLink(ModelElementId owner, String feature, List<ModelElementId> intended) {
    }

    /**
     * A feature map or keyed map on {@code owner} whose entries name an element not added yet, with the whole content
     * it is meant to hold.
     *
     * <p>A keyed map is rewritten in full when a target arrives. A feature map is not: each arriving target's entries
     * are inserted where the intended order puts them among those already {@code written}, because a feature map
     * interleaves its members and appending each late arrival would not keep that order. It used to be rewritten in
     * full too, and that made a subtree create cubic: each of a parent-first subtree's children re-added every entry
     * of the parent's map, each add checking the whole map for a duplicate, so 2,000 books took 10.6 s against the
     * neutral project's 1.2 ms (slice 2's measurement).
     */
    private record PendingFacet(ModelElementId owner, String feature, List<FeatureMapEntry> entries,
                                Map<Object, MapValue> map, java.util.BitSet written) {
    }

    /** Facets waiting for the id they are keyed by; see {@link PendingFacet}. */
    private final Map<ModelElementId, List<PendingFacet>> facetsWaitingFor = new LinkedHashMap<>();

    /** Whether {@link #reserve} leaves new objects out of the resource for now; see {@link #deferRoots}. */
    private boolean rootsDeferred;

    // Empty unless the project holds several models; see addModel.
    private final java.util.Set<XMIResource> models =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private final Map<ModelElementId, XMIResource> homes = new java.util.HashMap<>();

    /** Which lists that have keys a merge asks about; see {@link #askAboutDuplicatesIn}. */
    private Predicate<EReference> askedAbout = list -> true;

    public EmfProject(XMIResource resource, EPackage metamodel) {
        this.resource = resource;
        this.metamodel = metamodel;
        this.ids = EmfElementIds.forResource(resource);
        resource.getAllContents().forEachRemaining(eo -> byId.put(ids.of((EObject) eo), (EObject) eo));
    }

    /**
     * Whether {@code candidate} is the resource this project writes through to, by identity. The recorders ask it
     * to tell a write-through model, whose edits already are the project, from a copy, whose edits must also be
     * applied to the project; see {@link NotificationChangeRecorder#recordsOverACopy}.
     */
    boolean isBackedBy(org.eclipse.emf.ecore.resource.Resource candidate) {
        return resource == candidate || models.contains(candidate);
    }

    /** What this project calls the classes of its objects. Kept, because {@code type()} asks for every element. */
    EmfTypeNames typeNames() {
        if (typeNames == null) {
            typeNames = EmfTypeNames.in(resource);
        }
        return typeNames;
    }

    private EmfTypeNames typeNames;

    // ---- several models, each in a resource of its own ---------------------------

    /** Lets this project hold models in further resources ({@link #addModel}). Before any recorder is made. */
    void holdSeveralModels() {
        ids.nameSeveralModels();
    }

    /** Adds an empty resource for one model. An element is in the resource of the root that contains it. */
    void addModel(XMIResource model) {
        if (models.add(model)) {
            ids.alsoIn(model);
            if (inverse != null) {
                model.eAdapters().add(inverse);
            }
        }
    }

    /** Takes {@code model} out of the project; what it still holds goes to the first resource. */
    void removeModel(XMIResource model) {
        homes.values().removeIf(home -> home == model);
        for (EObject left : new ArrayList<>(model.getContents())) {
            moveRoot(left, resource);
        }
        if (models.remove(model)) {
            ids.noLongerIn(model);
            if (inverse != null) {
                model.eAdapters().remove(inverse);
            }
        }
    }

    /** Which resource each model's root belongs in; every other root belongs in the first one. */
    void homes(Map<ModelElementId, XMIResource> roots) {
        homes.clear();
        homes.putAll(roots);
    }

    /** The roots that are not where {@link #homes} puts them. */
    List<EObject> misplacedRoots() {
        List<EObject> misplaced = new ArrayList<>();
        for (Map.Entry<ModelElementId, XMIResource> home : homes.entrySet()) {
            EObject root = byId.get(home.getKey());
            if (root != null && root.eContainer() == null && root.eResource() != home.getValue()) {
                misplaced.add(root);
            }
        }
        for (XMIResource model : models) {
            for (EObject root : model.getContents()) {
                if (root.eContainer() == null && homeOf(root) != model && !misplaced.contains(root)) {
                    misplaced.add(root);
                }
            }
        }
        return misplaced;
    }

    void bringHome(EObject root) {
        moveRoot(root, homeOf(root));
    }

    private XMIResource homeOf(EObject root) {
        return homes.isEmpty() ? resource : homes.getOrDefault(ids.known(root), resource);
    }

    private void moveRoot(EObject root, XMIResource to) {
        ids.known(root);
        if (root.eResource() != null) {
            root.eResource().getContents().remove(root);
        }
        contentsOf(to).addUnique(root);
        restoreIds(root);
    }

    ModelElementId known(EObject eo) {
        ModelElementId id = ids.known(eo);
        return id != null && byId.get(id) == eo ? id : null;
    }

    private EObject withId(String id) {
        EObject found = resource.getEObject(id);
        for (XMIResource model : models) {
            if (found != null) {
                break;
            }
            // The map and not getEObject, which walks the whole resource for an id it does not have.
            found = ((org.eclipse.emf.ecore.xmi.impl.XMLResourceImpl) model).getIDToEObjectMap().get(id);
        }
        return found;
    }

    /**
     * Whether {@code space}'s project is the write-through project over {@code watched}, the one rule all three EMF
     * recorders use to decide whether a recorded edit must also be applied to the space. True: the edit already is
     * the project, so recording is all. False: {@code watched} is a copy, and the space's project needs the edit too.
     * See {@link NotificationChangeRecorder#recordsOverACopy} for why it is decided and not configured.
     */
    static boolean writesThrough(com.humanfactor.emf.repository.client.ProjectSpace space,
                                 org.eclipse.emf.ecore.resource.Resource watched) {
        Project project = space.project();
        return project instanceof EmfProject emf && emf.isBackedBy(watched)
                || project instanceof EmfProjectWithFiles withFiles && withFiles.isBackedBy(watched)
                || project instanceof StructuredEmfProject structured && structured.isBackedBy(watched);
    }

    /**
     * Brings this project's index up to date with a create or delete that was made on the model itself and
     * recorded, not applied. See {@link #observeWriteThrough}.
     */
    void observeRecorded(com.humanfactor.emf.repository.operation.AbstractOperation recorded) {
        if (recorded instanceof com.humanfactor.emf.repository.operation.CreateDeleteOperation createDelete) {
            for (ModelElement carried : createDelete.elements()) {
                ModelElementId id = carried.id();
                if (createDelete.isDelete()) {
                    EObject gone = byId.remove(id);
                    if (gone != null) {
                        removed.put(id, gone);
                        structuralVersion++; // EMF already removed the object; only the index still had it
                    }
                } else if (!byId.containsKey(id)) {
                    EObject eo = withId(id.value());
                    if (eo != null) {
                        byId.put(id, eo);
                        removed.remove(id);
                        structuralVersion++;
                    }
                }
            }
        }
        if (!models.isEmpty() && recorded instanceof com.humanfactor.emf.repository.operation.ReparentOperation moved
                && byId.get(moved.child()) != null) {
            restoreIds(byId.get(moved.child())); // moved to another model, whose resource knows none of its ids
        }
        for (com.humanfactor.emf.repository.operation.AbstractOperation sub : recorded.subOperations()) {
            observeRecorded(sub);
        }
    }

    /**
     * Tells a write-through project about an edit a recorder recorded without applying, because the model it watches
     * already is the project.
     *
     * <h2>Why recording alone left the project behind</h2>
     * For an attribute or a reference, the model's change is the project's change and nothing more is owed. A
     * create or a delete is different: this project keeps an index from id to object, built when it is constructed
     * and maintained by its own {@link #addElement} and {@link #removeElement}. An object a user created in the
     * model was therefore in the resource and not in the project, and one a user deleted stayed in the project. A
     * remote edit to the new object then found nothing and was dropped without a trace. Found by slice 1 of the
     * shared-model work; {@code AWriteThroughProjectSeesWhatTheModelGainsAndLosesTest} pins it.
     *
     * <p>Fixed here, from what the recorder recorded, and not by watching the resource: whether an object leaving
     * its container was deleted or is about to be attached elsewhere is exactly the decision the recorder makes, and
     * a second copy of that decision in an adapter could disagree with it.
     */
    static void observeWriteThrough(com.humanfactor.emf.repository.client.ProjectSpace space,
                                    com.humanfactor.emf.repository.operation.AbstractOperation recorded) {
        Project project = space.project();
        if (project instanceof EmfProject emf) {
            emf.observeRecorded(recorded);
        } else if (project instanceof EmfProjectWithFiles withFiles) {
            withFiles.observeRecorded(recorded);
        } else if (project instanceof StructuredEmfProject structured) {
            structured.observeRecorded(recorded);
        }
    }

    @Override
    public boolean contains(ModelElementId id) {
        return byId.containsKey(id);
    }

    @Override
    public ModelElement element(ModelElementId id) {
        EObject eo = byId.get(id);
        return eo == null ? null : new EmfModelElement(eo, this);
    }

    /**
     * Whether {@code cut}, an object this project removed, is still only that: in no resource, so not in another
     * document it was moved to, and under nothing but objects this project removed too, or a command's undo record.
     *
     * <p>Such an object comes back itself when its element does, as when a merge rejects the delete. A new object
     * would be a second one with the same id: a plain remove leaves references to the first, so a list held the id
     * twice, and the user who cut the first could still paste it.
     */
    private boolean isNowhere(EObject cut) {
        for (EObject up = cut; up != null && !isUndoRecord(up); up = up.eContainer()) {
            ModelElementId id = ids.known(up);
            if (id == null || byId.get(id) == up || up != cut && removed.get(id) != up) {
                return false;
            }
        }
        return cut.eResource() == null;
    }

    /** An EMF {@code ChangeDescription}, which contains what its command removed; by name, as this kit does not need that bundle. */
    private static boolean isUndoRecord(EObject eo) {
        return "http://www.eclipse.org/emf/2003/Change".equals(eo.eClass().getEPackage().getNsURI());
    }

    /** {@code cut} as a new object of its class would be, out of what contains it; what refers to it one way still does. */
    private static EObject emptied(EObject cut) {
        EcoreUtil.remove(cut);
        for (EStructuralFeature f : cut.eClass().getEAllStructuralFeatures()) {
            boolean container = f instanceof EReference r && r.isContainer();
            if (f.isChangeable() && !f.isDerived() && !container && cut.eIsSet(f)) {
                cut.eUnset(f);
            }
        }
        return cut;
    }

    /** Points this project's references to {@code cut}, which another document holds now, at {@code back}. */
    private void takeThePlaceOf(EObject cut, EObject back) {
        for (EStructuralFeature.Setting setting : List.copyOf(index().getInverseReferences(cut, false))) {
            ModelElementId owner = ids.known(setting.getEObject());
            if (owner != null && byId.get(owner) == setting.getEObject() && setting.getEStructuralFeature().isChangeable()) {
                EcoreUtil.replace(setting, cut, back);
            }
        }
    }

    /**
     * Creates {@code element}'s object, featureless, if this project does not hold it yet; a root until a containment
     * reference re-parents it, unless {@link #deferRoots} has been called. {@link #addElement} then writes its features.
     *
     * <p>Separate so a bulk build can create every object before writing any feature ({@link StructuredEmfProject#of}).
     * Element by element, an owner written before its targets waits for each of them, and a waiting feature map is
     * rewritten in full as each arrives: opening a library whose feature map held 20,000 books had not finished
     * after twelve minutes, every rewrite re-adding every entry through a list that checks each add for a duplicate.
     * With every target present first, nothing waits and each feature is written once.
     */
    EObject reserve(ModelElement element) {
        EObject eo = byId.get(element.id());
        if (eo == null) {
            EClass eClass = EmfTypes.resolve(resource.getResourceSet(), metamodel, element.type());
            if (eClass == null) {
                throw EmfTypes.unknown(element.type(), metamodel);
            }
            EObject cut = removed.remove(element.id());
            boolean same = cut != null && cut.eClass() == eClass && isNowhere(cut);
            eo = same ? emptied(cut) : EcoreUtil.create(eClass);
            ids.give(eo, element.id()); // remembered, so a detach that clears it can be undone; see settle
            byId.put(element.id(), eo);
            if (cut != null && !same) {
                takeThePlaceOf(cut, eo);
            }
            structuralVersion++; // a new id joined the project
            if (!rootsDeferred) {
                contentsOf(homeOf(eo)).addUnique(eo); // a root until a containment reference re-parents it; see settle
                ids.known(eo); // with several models, its id goes on the resource it is now in
            }
        }
        return eo;
    }

    /**
     * Stops {@link #reserve} making each new object a root, for a bulk build that writes every containment before
     * anything needs to be in the resource; {@link #rootTheUncontained} ends it. Rooting each object and taking it out
     * again when its container adopts it would cost a search of the resource's contents per object, and a library has
     * tens of thousands of them.
     */
    void deferRoots() {
        rootsDeferred = true;
    }

    /** Makes a root of every object nothing contains, in the order they were added, and ends {@link #deferRoots}. */
    void rootTheUncontained() {
        rootsDeferred = false;
        List<EObject> roots = new ArrayList<>();
        for (EObject eo : byId.values()) {
            InternalEObject internal = (InternalEObject) eo;
            if (internal.eInternalContainer() == null && internal.eDirectResource() == null) {
                roots.add(eo);
            }
        }
        contentsOf(resource).addAllUnique(roots);
        if (ids.sharedMoves() != null) {
            roots.forEach(this::restoreIds);
        }
    }

    /**
     * Makes {@code o} a root of the resource exactly when nothing contains it, after a write that may have adopted or
     * orphaned it.
     *
     * <p>EMF does this itself only for a containment that does not resolve proxies. One that does, which is every
     * containment of a metamodel loaded from an {@code .ecore} unless it says otherwise, may hold a child that is the
     * root of another resource, so EMF leaves an adopted object in its resource's contents and an orphaned one
     * attached to nothing. A workbench user's Gutenberg library showed every writer, book and patron twice, inside the
     * library and beside it (ALiveModelsRootsAreOnlyWhatNothingContainsTest).
     *
     * <p>Moving an object in or out of the contents detaches it, and an XMI resource clears the id of everything it
     * detaches, so the ids of the object and of everything under it are put back afterwards.
     */
    void settle(EObject o) {
        if (o == null) {
            return;
        }
        InternalEObject internal = (InternalEObject) o;
        if (internal.eInternalContainer() != null) {
            if (internal.eDirectResource() != null && isBackedBy(internal.eDirectResource())) {
                internal.eDirectResource().getContents().remove(o);
                restoreIds(o);
            } else if (!models.isEmpty()) {
                restoreIds(o); // its container may be in another model
            }
        } else if (!rootsDeferred && internal.eDirectResource() == null) {
            ModelElementId id = ids.known(o);
            if (id != null && byId.get(id) == o) {
                contentsOf(homeOf(o)).addUnique(o);
                restoreIds(o);
            }
        }
    }

    private void restoreIds(EObject top) {
        ids.known(top);
        for (TreeIterator<EObject> all = top.eAllContents(); all.hasNext(); ) {
            ids.known(all.next());
        }
    }

    @SuppressWarnings("unchecked")
    private static InternalEList<EObject> contentsOf(XMIResource holder) {
        return (InternalEList<EObject>) holder.getContents();
    }

    @Override
    public void addElement(ModelElement element) {
        EObject eo = reserve(element);
        for (Map.Entry<String, Object> attr : element.attributes().entrySet()) {
            EStructuralFeature f = eo.eClass().getEStructuralFeature(attr.getKey());
            if (f instanceof EAttribute && !f.isMany()) {
                eo.eSet(f, EmfEnums.toEmf(f, attr.getValue()));
            }
        }
        for (Map.Entry<String, List<ModelElementId>> ref : element.allReferences().entrySet()) {
            List<ModelElementId> live = new EmfModelElement(eo, this).references(ref.getKey());
            List<ModelElementId> intended = List.copyOf(ref.getValue());
            for (ModelElementId target : intended) {
                if (byId.containsKey(target)) {
                    live.add(target);
                } else {
                    waitingFor.computeIfAbsent(target, waiting -> new ArrayList<>())
                            .add(new PendingLink(element.id(), ref.getKey(), intended));
                }
            }
        }
        // The facets addElement used to drop. A feature map, a keyed map and a multi-valued attribute were simply
        // not written, so a live model built or extended element by element lost them: the generated EXTLibrary
        // editor showed a library with no writers, which live in its feature map (ALiveModelHoldsEveryKindOfFeatureTest).
        for (Map.Entry<String, List<FeatureMapEntry>> map : element.allFeatureMaps().entrySet()) {
            writeFacet(new PendingFacet(element.id(), map.getKey(), List.copyOf(map.getValue()), null,
                    new java.util.BitSet()));
        }
        for (Map.Entry<String, Map<Object, MapValue>> map : element.allMaps().entrySet()) {
            writeFacet(new PendingFacet(element.id(), map.getKey(), null, new LinkedHashMap<>(map.getValue()), null));
        }
        for (Map.Entry<String, List<Object>> values : element.allMultiAttributes().entrySet()) {
            List<Object> live = new EmfModelElement(eo, this).attributeValues(values.getKey());
            for (int i = live.size() - 1; i >= 0; i--) {
                live.remove(i);
            }
            live.addAll(values.getValue());
        }
        wireWhatWasWaitingFor(element.id());
    }

    /**
     * Writes {@code facet}'s whole intended content onto its owner: every entry whose target is here, in order, and a
     * wait registered for each target that is not, so the facet is written again when it arrives.
     */
    private void writeFacet(PendingFacet facet) {
        EObject owner = byId.get(facet.owner());
        if (owner == null) {
            return; // the owner has since been removed; its facets went with it
        }
        EmfModelElement view = new EmfModelElement(owner, this);
        if (facet.entries() != null) {
            List<FeatureMapEntry> live = view.featureMap(facet.feature());
            for (int i = live.size() - 1; i >= 0; i--) {
                live.remove(i);
            }
            facet.written().clear();
            for (int i = 0; i < facet.entries().size(); i++) {
                FeatureMapEntry entry = facet.entries().get(i);
                if (entry.isReference() && !byId.containsKey(entry.value().reference())) {
                    waitFor(entry.value().reference(), facet);
                } else {
                    live.add(entry);
                    facet.written().set(i);
                }
            }
        } else {
            Map<Object, MapValue> live = view.mapValues(facet.feature());
            for (Object key : new ArrayList<>(live.keySet())) {
                if (!facet.map().containsKey(key)) {
                    live.remove(key);
                }
            }
            for (Map.Entry<Object, MapValue> entry : facet.map().entrySet()) {
                MapValue value = entry.getValue();
                if (value.reference() != null && !byId.containsKey(value.reference())) {
                    waitFor(value.reference(), facet);
                } else {
                    live.put(entry.getKey(), value);
                }
            }
        }
    }

    /**
     * Inserts the entries of {@code facet} that name {@code arrived}, each where the intended order puts it among the
     * entries already written. Clamped to the live map's end, in case something else has edited it since.
     */
    private void insertArrived(PendingFacet facet, ModelElementId arrived) {
        EObject owner = byId.get(facet.owner());
        if (owner == null) {
            return; // the owner has since been removed; its facets went with it
        }
        List<FeatureMapEntry> live = new EmfModelElement(owner, this).featureMap(facet.feature());
        int before = 0; // how many intended entries ahead of i are already written
        for (int i = 0; i < facet.entries().size(); i++) {
            FeatureMapEntry entry = facet.entries().get(i);
            if (!facet.written().get(i) && entry.isReference() && arrived.equals(entry.value().reference())) {
                live.add(Math.min(before, live.size()), entry);
                facet.written().set(i);
            }
            if (facet.written().get(i)) {
                before++;
            }
        }
    }

    private void waitFor(ModelElementId target, PendingFacet facet) {
        List<PendingFacet> waiting = facetsWaitingFor.computeIfAbsent(target, id -> new ArrayList<>());
        for (PendingFacet already : waiting) {
            if (already == facet) {
                return; // by identity: a record's equals compares the whole entry list, once per entry per wait
            }
        }
        waiting.add(facet);
    }

    /**
     * Writes the links that were waiting for {@code arrived}, now that it is here.
     *
     * <p>Last, and after the new element's own references: an element can be both the thing somebody was waiting
     * for and the thing waiting for something else, and a subtree added parent-first is exactly that case.
     *
     * <p>A link is written through the same live view an ordinary one goes through, so a containment link
     * re-parents the element out of the resource roots it was parked in, and a duplicate — a later operation
     * having wired the same edge in the meantime — is the no-op it is anywhere else.
     */
    private void wireWhatWasWaitingFor(ModelElementId arrived) {
        List<PendingFacet> facets = facetsWaitingFor.remove(arrived);
        if (facets != null) {
            for (PendingFacet facet : facets) {
                if (facet.entries() != null) {
                    insertArrived(facet, arrived);
                } else {
                    writeFacet(facet); // a keyed map: the whole intended content again, now with this target in it
                }
            }
        }
        List<PendingLink> waiting = waitingFor.remove(arrived);
        if (waiting == null) {
            return;
        }
        for (PendingLink link : waiting) {
            EObject owner = byId.get(link.owner());
            if (owner == null) {
                continue; // the owner has since been removed; the link went with it
            }
            List<ModelElementId> live = new EmfModelElement(owner, this).references(link.feature());
            if (!live.contains(arrived)) {
                live.add(arrived);
            }
            placeArrived(owner, link, arrived);
        }
    }

    /**
     * Moves {@code arrived} to where {@code link}'s intended order puts it among the targets already present.
     *
     * <p>Appending is not enough, and nor is inserting at the right place, because the arrival may already have
     * written this list: a target whose own reference has this one as its {@code eOpposite} (a book's author, the
     * writer's books) is added to it by EMF the moment its own side is written, at the end, before this link is
     * looked at. So a writer whose books arrived last to first held them last to first, while the neutral project
     * held them in order. A move puts it right whichever way it got there. A single-valued reference has no order.
     */
    @SuppressWarnings("unchecked")
    private void placeArrived(EObject owner, PendingLink link, ModelElementId arrived) {
        EStructuralFeature f = owner.eClass().getEStructuralFeature(link.feature());
        if (!(f instanceof EReference reference) || !reference.isMany()) {
            return;
        }
        EList<EObject> list = (EList<EObject>) owner.eGet(reference);
        int at = list.indexOf(byId.get(arrived));
        if (at < 0) {
            return;
        }
        int before = 0;
        for (ModelElementId id : link.intended()) {
            if (id.equals(arrived)) {
                break;
            }
            if (byId.containsKey(id)) {
                before++;
            }
        }
        int to = Math.min(before, list.size() - 1);
        if (to != at) {
            list.move(to, at);
        }
    }

    @Override
    public void removeElement(ModelElementId id) {
        // Anything still waiting for this id is waiting for something that is not coming. Dropping the wait with
        // the element keeps a removed-then-re-added id from wiring links the operations between them undid.
        waitingFor.remove(id);
        facetsWaitingFor.remove(id);
        EObject eo = byId.remove(id);
        if (eo != null) {
            removed.put(id, eo); // a replayed cut leaves its referrers pointing here too
            structuralVersion++;
            // A child this removal does not name stays in the project, where nothing contains it now, so it is a root.
            // A delete names a subtree parent first, so its children are rooted here and removed a moment later; that
            // is the cost of a removal that cannot see the rest of its operation.
            List<EObject> staying = new ArrayList<>();
            for (EObject child : eo.eContents()) {
                ModelElementId childId = ids.known(child);
                if (childId != null && byId.get(childId) == child) {
                    staying.add(child);
                }
            }
            EcoreUtil.remove(eo);
            for (EObject child : staying) {
                EcoreUtil.remove(child);
                settle(child);
            }
        }
    }

    @Override
    public Iterable<ModelElementId> elementIds() {
        return new ArrayList<>(byId.keySet());
    }

    @Override
    public long structuralVersion() {
        return structuralVersion;
    }

    @Override
    public Project copy() {
        InMemoryProject snapshot = new InMemoryProject();
        for (ModelElementId id : new ArrayList<>(byId.keySet())) {
            snapshot.addElement(element(id).deepCopy());
        }
        return snapshot;
    }

    // ---- used by EmfModelElement / adapters ------------------------------------

    ModelElementId idOf(EObject eo) {
        return ids.of(eo);
    }

    /**
     * Answered from an inverse-reference index rather than a walk, so a commit that deletes something costs what the
     * deleted items' referrers cost, not what the model costs. The walk it replaces held the display thread for
     * 0.7–0.9 s per such commit on a 628,146-element model (design ledger, 2026-12-09).
     *
     * <p>The index is EMF's {@link ECrossReferenceAdapter}, which EMF keeps current through every change once it is
     * installed, with one addition: feature-map members, which EMF declares derived and its adapter skips, so a
     * citation was invisible to it. References with an {@code eOpposite} are not indexed — the adapter leaves them out,
     * because the target holds the way back — and {@code getInverseReferences} reads them off the target itself. This
     * class once read them off the target as well; a falsification showed the second reading added nothing, and it was
     * removed (design ledger, 2026-12-09). A map entry that refers is reported as the element owning the map.
     * Targets this model no longer holds are found through {@link #removed}.
     */
    @Override
    public java.util.Set<ModelElementId> referrersOf(java.util.Set<ModelElementId> targets) {
        java.util.Set<ModelElementId> referrers = new java.util.LinkedHashSet<>();
        if (targets.isEmpty()) {
            return referrers;
        }
        ECrossReferenceAdapter index = index();
        for (ModelElementId id : targets) {
            EObject target = byId.get(id);
            if (target == null) {
                target = removed.get(id);
            }
            if (target == null) {
                continue;
            }
            for (EStructuralFeature.Setting setting : index.getInverseReferences(target, false)) {
                addOwner(setting.getEObject(), referrers);
            }
        }
        return referrers;
    }

    /** Each object knows its container, so this needs neither the index nor {@code containment}. */
    @Override
    public java.util.Set<ModelElementId> containersOf(java.util.Set<ModelElementId> contents,
                                                      com.humanfactor.emf.repository.model.ContainmentFacts containment) {
        java.util.Set<ModelElementId> containers = new java.util.LinkedHashSet<>();
        for (ModelElementId id : contents) {
            EObject held = byId.get(id);
            EObject container = held == null ? null : held.eContainer();
            if (container != null && !EmfMaps.isMapEntry(container)
                    && !EmfFeatureMaps.isFeatureMapMember(held.eContainmentFeature())) {
                addOwner(container, containers);
            }
        }
        return containers;
    }

    /** Builds the inverse-reference index now rather than on the first commit that needs it. */
    void indexReferrers() {
        index();
    }

    private ECrossReferenceAdapter index() {
        if (inverse == null) {
            inverse = new ECrossReferenceAdapter() {
                @Override
                protected boolean isIncluded(EReference reference) {
                    // EMF's own rule skips derived references, and every feature-map member is declared derived.
                    return reference.getEOpposite() == null
                            && (!reference.isDerived() || EmfFeatureMaps.isFeatureMapMember(reference));
                }
            };
            resource.eAdapters().add(inverse);
            for (XMIResource model : models) {
                model.eAdapters().add(inverse);
            }
        }
        return inverse;
    }

    /** {@code o}'s element id into {@code into}: a map entry is reported as the element whose map holds it. */
    private void addOwner(EObject o, java.util.Set<ModelElementId> into) {
        EObject owner = EmfMaps.isMapEntry(o) ? o.eContainer() : o;
        if (owner != null) {
            ModelElementId id = ids.known(owner);
            if (id != null) {
                into.add(id);
            }
        }
    }

    /** EMF containment is real here, so the answer is: is the new parent the child, or inside it. */
    @Override
    public boolean containsThrough(String type, String feature) {
        return feature(type, feature) instanceof EReference reference && reference.isContainment();
    }

    /** Whether {@code feature} of class {@code type} is a reference to one target at most. */
    public boolean holdsOne(String type, String feature) {
        return feature(type, feature) instanceof EReference reference && !reference.isMany();
    }

    private EStructuralFeature feature(String type, String feature) {
        EClass eClass;
        try {
            eClass = EmfTypes.resolve(resource.getResourceSet(), metamodel, type);
        } catch (IllegalArgumentException ambiguous) {
            return null; // a name two packages declare cannot be an element of this model; reserve refuses it too
        }
        return eClass == null ? null : eClass.getEStructuralFeature(feature);
    }

    @Override
    public com.humanfactor.emf.repository.model.StructureFacts structureFacts() {
        return new EmfStructure(type -> EmfTypes.resolve(resource.getResourceSet(), metamodel, type), typeNames());
    }

    /** The lists whose {@code eKeys} a merge asks about: every one, unless {@link #askAboutDuplicatesIn} chose. */
    @Override
    public KeyFacts keyFacts() {
        return EmfKeys.of(List.of(metamodel), resource.getResourceSet(), typeNames(), askedAbout);
    }

    /**
     * Chooses which lists a merge asks about when it would leave two of their elements with the same {@code eKeys}.
     * {@code EmfWorkspace.askingAboutDuplicatesIn} says what that means; it calls this for each handle.
     */
    public void askAboutDuplicatesIn(Predicate<EReference> lists) {
        askedAbout = Objects.requireNonNull(lists, "lists");
    }


    /**
     * Whether making {@code child} a content of {@code container} would put it inside itself: the container is the
     * child, or lies in its subtree.
     *
     * <p>Every containment write through this model asks this first and does nothing when the answer is yes, because
     * EMF does not: it makes the cycle, and then every walk over contents goes round it for ever. Two of them did — the
     * notification recorder's subtree walk and {@link #settle}'s id restore — each filling the heap in under a second,
     * when a head two other clients had merged carried one user's item under another's and the other's under the first
     * (design ledger, 2026-12-09). The neutral model holds such a head as it is; a live model cannot, so it keeps the
     * child where the move left it — out of its old container and, by {@link #settle}, a root — which is the closest
     * state it can hold. The merge asks the same question earlier, on its overlay, using {@link #containsThrough}, so a
     * live client never composes one itself.
     */
    static boolean nests(EObject container, EObject child) {
        return container != null && child != null && EcoreUtil.isAncestor(child, container);
    }

    EObject resolve(ModelElementId id) {
        return byId.get(id);
    }

    @SuppressWarnings("unchecked")
    static EList<EObject> eList(EObject eo, EReference reference) {
        return (EList<EObject>) eo.eGet(reference);
    }
}
