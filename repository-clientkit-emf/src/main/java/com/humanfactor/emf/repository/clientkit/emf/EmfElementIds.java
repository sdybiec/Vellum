package com.humanfactor.emf.repository.clientkit.emf;

import com.humanfactor.emf.repository.model.ModelElementId;

import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.xmi.XMIResource;

import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

/**
 * Resolves an {@link EObject} to its stable {@link ModelElementId} using the XMI id of
 * the resource it belongs to, assigning a fresh id on first sight (spec §4.1). Shared by
 * {@link EmfModelMapper} and {@link NotificationChangeRecorder} so identity is consistent.
 *
 * <p>Ids are remembered per instance so identity survives a <em>detach</em>: an {@link XMIResource}
 * clears an object's xmi:id when it is removed from its container, but the
 * {@link NotificationChangeRecorder} sees a containment {@code REMOVE} notification only <em>after</em>
 * the detach — so without this memo it would mint a brand-new id for the very element it is recording a
 * <em>delete</em> of, and the delete would name an id the server never saw. Remembering the id (and
 * restoring it onto the object if the resource has since cleared it) keeps create/delete of the same
 * element on one identity through an undo/redo cycle.
 *
 * <p>The memo is <b>seeded from the resource's existing content at construction</b>, so this protection
 * also covers an element that is deleted <em>without ever having been edited first</em>: when the recorder
 * is installed on a materialized model, every element already carries its checked-out xmi:id, and capturing
 * those ids now means a later delete of a never-touched element still resolves to the id the server knows —
 * rather than minting a fresh one (which the server rejects as a "delete of unknown element").
 */
public final class EmfElementIds {

    private final XMIResource resource;
    private final Map<EObject, ModelElementId> remembered = new IdentityHashMap<>();

    /** The other resources of a project with several models, whose objects this memo also names. Usually empty. */
    private final java.util.Set<XMIResource> others = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private NotificationTranslator.Moves sharedMoves; // null unless this memo is one project's several models'

    /**
     * The one memo for {@code resource}: the one already attached to it, or a new one, attached.
     *
     * <p>A project and the recorder over it each built their own, and each construction walks the whole resource
     * asking it for every id: on a 628,146-element checkout the two walks were a fifth of the EMF build
     * (Sonoteca D-1025). One memo per resource also makes the shared identity the class note promises literal,
     * instead of two memos that agree because they were seeded from the same content.
     *
     * <p>Held by an adapter on the resource and not in a static map, because the memo references its resource and
     * a map keyed by the resource would keep both alive for ever; the adapter goes when the resource does.
     */
    public static EmfElementIds forResource(XMIResource resource) {
        Shared existing = (Shared) org.eclipse.emf.ecore.util.EcoreUtil.getExistingAdapter(
                resource, EmfElementIds.class);
        if (existing != null) {
            return existing.ids;
        }
        EmfElementIds ids = new EmfElementIds(resource);
        resource.eAdapters().add(new Shared(ids));
        return ids;
    }

    /** What carries a resource's memo; see {@link #forResource}. */
    private static final class Shared extends org.eclipse.emf.common.notify.impl.AdapterImpl {
        private final EmfElementIds ids;

        Shared(EmfElementIds ids) {
            this.ids = ids;
        }

        @Override
        public boolean isAdapterForType(Object type) {
            return type == EmfElementIds.class;
        }
    }

    public EmfElementIds(XMIResource resource) {
        this.resource = resource;
        for (Iterator<EObject> all = resource.getAllContents(); all.hasNext(); ) {
            EObject eo = all.next();
            String id = resource.getID(eo);
            if (id != null) {
                remembered.put(eo, ModelElementId.fromString(id)); // capture ids before any detach clears them
            }
        }
    }

    /** What the project calls the classes of the objects this memo names. */
    EmfTypeNames typeNames() {
        return EmfTypeNames.in(resource);
    }

    /** One memo for several models: every recorder over them shares what it has seen move. */
    void nameSeveralModels() {
        if (sharedMoves == null) {
            sharedMoves = new NotificationTranslator.Moves();
        }
    }

    /** What the recorders of a project's several models share, or {@code null} when there is one resource. */
    NotificationTranslator.Moves sharedMoves() {
        return sharedMoves;
    }

    /** Names the objects of {@code other} too, which holds none yet. */
    void alsoIn(XMIResource other) {
        if (others.add(other)) {
            other.eAdapters().add(new Shared(this));
        }
    }

    void noLongerIn(XMIResource other) {
        if (others.remove(other)) {
            other.eAdapters().removeIf(adapter -> adapter instanceof Shared shared && shared.ids == this);
        }
    }

    /** Gives a new object the id it has in the project, before anything holds it. */
    void give(EObject eo, ModelElementId id) {
        remembered.put(eo, id);
        XMIResource keeper = keeperOf(eo);
        if (keeper != null) {
            keeper.setID(eo, id.value());
        }
    }

    /** The resource that keeps {@code eo}'s id: its own, or with several models none while it is detached. */
    private XMIResource keeperOf(EObject eo) {
        if (sharedMoves == null) {
            return resource;
        }
        org.eclipse.emf.ecore.resource.Resource now = eo.eResource();
        return now == resource || now instanceof XMIResource xmi && others.contains(xmi) ? (XMIResource) now : null;
    }

    public ModelElementId of(EObject eo) {
        ModelElementId known = remembered.get(eo);
        if (known != null) {
            restore(eo, known); // the resource cleared it on detach
            return known;
        }
        XMIResource keeper = keeperOf(eo);
        String id = keeper == null ? null : keeper.getID(eo);
        if (id == null) {
            id = UUID.randomUUID().toString();
            if (keeper != null) {
                keeper.setID(eo, id);
            }
        }
        ModelElementId elementId = ModelElementId.fromString(id);
        remembered.put(eo, elementId);
        return elementId;
    }

    /**
     * The id {@code eo} is known by, put back on the resource if a detach cleared it, or {@code null} for an object
     * this memo has never seen. Unlike {@link #of} it mints nothing, so it can be asked of anything an EMF walk turns
     * up, such as a map entry, without giving that object an id it never had.
     */
    ModelElementId known(EObject eo) {
        ModelElementId known = remembered.get(eo);
        if (known != null) {
            restore(eo, known);
        }
        return known;
    }

    private void restore(EObject eo, ModelElementId known) {
        XMIResource keeper = keeperOf(eo);
        if (keeper != null && keeper.getID(eo) == null) {
            keeper.setID(eo, known.value());
        }
    }
}
