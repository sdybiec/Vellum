package com.humanfactor.emf.repository.model;

import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * Brings to a project what turned one state into another: the elements that differ between {@code from} and {@code to}
 * are written into a third project that reads as {@code from} does (design note
 * {@code clients-across-a-model-upgrade.md}, §4).
 *
 * <p>The writes are {@link OverlayDiff}'s, so a live EMF model keeps its objects, sees a reorder as moves, and has a
 * recorder on it record what a user making those changes would have.
 */
public final class StateDifference {

    private StateDifference() {
    }

    /**
     * Writes the difference into {@code target}, and returns the ids of the elements it wrote, created or removed.
     *
     * @throws IllegalStateException when the difference did not land; see {@link OverlayDiff}
     */
    public static Set<ModelElementId> apply(Project from, Project to, Project target) {
        Objects.requireNonNull(target, "target");
        Set<ModelElementId> changed = between(from, to);
        OverlayProject overlay = new OverlayProject(target);
        for (ModelElementId id : changed) {
            if (overlay.contains(id)) {
                overlay.removeElement(id);
            }
        }
        for (ModelElementId id : to.elementIds()) {
            if (changed.contains(id)) {
                overlay.addElement(to.elementForReading(id).deepCopy());
            }
        }
        OverlayDiff.apply(overlay);
        return changed;
    }

    /** The elements only one of the two states has, or that differ between them, map order included. */
    public static Set<ModelElementId> between(Project from, Project to) {
        Set<ModelElementId> changed = new LinkedHashSet<>();
        for (ModelElementId id : from.elementIds()) {
            if (!to.contains(id) || !OverlayDiff.sameContent(to.elementForReading(id), from.elementForReading(id))) {
                changed.add(id);
            }
        }
        for (ModelElementId id : to.elementIds()) {
            if (!from.contains(id)) {
                changed.add(id);
            }
        }
        return changed;
    }
}
