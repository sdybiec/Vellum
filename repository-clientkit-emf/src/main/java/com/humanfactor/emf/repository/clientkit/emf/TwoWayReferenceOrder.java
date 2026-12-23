package com.humanfactor.emf.repository.clientkit.emf;

import com.humanfactor.emf.repository.model.ModelElementId;
import org.eclipse.emf.common.util.BasicEList;
import org.eclipse.emf.common.util.ECollections;
import org.eclipse.emf.common.util.EList;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.util.InternalEList;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * Gives the lists at both ends of a two-way reference the order the project has, in a model being built from it.
 *
 * <p>A {@link com.humanfactor.emf.repository.model.Project} records both ends, each list in its own order. EMF
 * maintains the other end as each link is added, so when a list's own turn comes, the elements visited before it
 * have already put themselves into it, in the order the project happens to hold <em>them</em>, and adding them again
 * moves nothing. A fresh checkout then disagreed with the copy that made the change. So the recorded order is kept
 * while the links are set and restored once all of them exist.
 *
 * <p>A reference whose metamodel says its order means nothing ({@code EReference.isOrdered()}, or the
 * {@code order=ignore} detail of {@link EmfModelMapper#CONFLICT_ANNOTATION_SOURCE}) is left as EMF built it.
 */
final class TwoWayReferenceOrder {

    /** A list EMF may have filled from its other end, and what the project records there. */
    private record Recorded(EList<EObject> list, List<EObject> targets) {
    }

    private final List<Recorded> lists = new ArrayList<>();

    /**
     * Starts following {@code owner}'s {@code reference}, which the project records as {@code ids}.
     *
     * @return where to add each target, in the recorded order, or null if this list has no order to lose
     */
    Collection<EObject> follow(EObject owner, EReference reference, List<ModelElementId> ids) {
        if (ids.size() < 2 || !reference.isMany() || reference.getEOpposite() == null
                || !EmfModelMapper.isOrdered(reference)) {
            return null;
        }
        @SuppressWarnings("unchecked")
        EList<EObject> list = (EList<EObject>) owner.eGet(reference);
        List<EObject> targets = new ArrayList<>(ids.size());
        lists.add(new Recorded(list, targets));
        return targets;
    }

    /** Restores the order of every list followed. Call it once all references are set. */
    void restore() {
        for (Recorded recorded : lists) {
            restore(recorded.list(), recorded.targets());
        }
        lists.clear();
    }

    /**
     * The same members in another order: a link only the other end records follows those recorded here, and a
     * target recorded here that the metamodel has moved elsewhere stays out.
     */
    private static void restore(EList<EObject> list, List<EObject> targets) {
        // Read without resolving: a partition's stand-ins are proxies, and resolving one fetches its partition.
        List<EObject> held = list instanceof InternalEList<EObject> internal ? internal.basicList() : list;
        if (held.equals(targets)) {
            return;
        }
        Set<EObject> remaining = Collections.newSetFromMap(new IdentityHashMap<>(held.size()));
        remaining.addAll(held);
        List<EObject> ordered = new ArrayList<>(held.size());
        for (EObject target : targets) {
            if (remaining.remove(target)) {
                ordered.add(target);
            }
        }
        for (EObject target : held) {
            if (remaining.contains(target)) {
                ordered.add(target);
            }
        }
        if (list instanceof BasicEList<EObject> basic) {
            // In one step, because a move per element is quadratic in the length of the list. No link changes, and
            // nothing observes a model that is still being built.
            basic.setData(ordered.size(), ordered.toArray());
        } else {
            ECollections.setEList(list, ordered);
        }
    }
}
