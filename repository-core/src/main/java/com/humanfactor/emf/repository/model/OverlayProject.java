package com.humanfactor.emf.repository.model;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A copy-on-write neutral {@link Project} over another project, which it never writes.
 *
 * <p>An element is copied into the overlay, as a neutral {@link ModelElement#deepCopy() deep copy}, the first time it
 * is asked for {@link #element(ModelElementId) for writing}; everything else is read through to the base. So what an
 * overlay costs follows the elements written to it, not the size of the base, and every operation applied to it has
 * neutral semantics whatever the base is — a live EMF model included. This is what the merge runs on when it must not
 * touch the user's model until it knows its result (design note {@code metamodel-aware-merging.md}, §4.2):
 * {@link OverlayDiff#apply} then writes that result into the base.
 *
 * <p>Two questions a live base answers differently from a neutral one are carried across rather than dropped. Which
 * elements reference a set of targets is the base's answer corrected for what the overlay changed. Whether a move
 * closes a containment cycle is answered on the overlay's own state, using the base's knowledge of which features
 * are containment ({@link Project#containsThrough}) together with any {@link ContainmentFacts} it was given. A neutral
 * base knows none of its own; given the project's schema, the overlay knows what a live model would.
 */
public final class OverlayProject implements Project {

    private final Project base;
    /** Containment the base cannot state itself: the schema's, for a plain base; none otherwise. */
    private final ContainmentFacts containment;
    /** Likewise the lists that have keys. */
    private final KeyFacts keys;
    /** Elements written or created here, in first-touch order: the diff's subjects. */
    private final Map<ModelElementId, ModelElement> written = new LinkedHashMap<>();
    /** Base elements removed here. */
    private final Set<ModelElementId> removed = new LinkedHashSet<>();
    /** Every id removed here while present, base or created, in first-removal order; never shrinks. */
    private final Set<ModelElementId> everRemoved = new LinkedHashSet<>();
    private long structuralVersion;

    public OverlayProject(Project base) {
        this(base, ContainmentFacts.NONE);
    }

    /** An overlay that also knows {@code containment}: which features contain, for a base that cannot say. */
    public OverlayProject(Project base, ContainmentFacts containment) {
        this(base, containment, KeyFacts.NONE);
    }

    /** As {@link #OverlayProject(Project, ContainmentFacts)}, for a base that cannot say which lists have keys either. */
    public OverlayProject(Project base, ContainmentFacts containment, KeyFacts keys) {
        this.base = base;
        this.containment = containment == null ? ContainmentFacts.NONE : containment;
        this.keys = keys == null ? KeyFacts.NONE : keys;
    }

    /** The project this overlays, which it has not written. */
    public Project base() {
        return base;
    }

    /** Ids written or created in the overlay, in first-touch order (not including removals). */
    public Set<ModelElementId> writtenIds() {
        return new LinkedHashSet<>(written.keySet());
    }

    /** Base ids the overlay removed. */
    public Set<ModelElementId> removedIds() {
        return new LinkedHashSet<>(removed);
    }

    /**
     * Every id this overlay has removed while it was present, whether it came from the base or was created here, and
     * whether or not it has been added back since. An edge the overlay's operations left dangling points at one of
     * these, so a scrub of what they broke can start here instead of at every element; the merge's does.
     */
    public Set<ModelElementId> everRemovedIds() {
        return new LinkedHashSet<>(everRemoved);
    }

    /**
     * Which ids are present, frozen now, without listing them: what the overlay has changed is copied and the base,
     * which it never writes, is read through. Costs what the overlay has touched, not the size of the base.
     */
    public Presence presence() {
        Set<ModelElementId> created = new LinkedHashSet<>();
        for (ModelElementId id : written.keySet()) {
            if (!base.contains(id)) {
                created.add(id);
            }
        }
        return new Presence(base, created, new LinkedHashSet<>(removed));
    }

    /**
     * The ids an overlay held at one moment: its base's, less those it had removed, plus those it had created. The
     * two sets are disjoint, as the overlay keeps them.
     */
    public static final class Presence {
        private final Project base;
        private final Set<ModelElementId> created;
        private final Set<ModelElementId> removed;

        private Presence(Project base, Set<ModelElementId> created, Set<ModelElementId> removed) {
            this.base = base;
            this.created = created;
            this.removed = removed;
        }

        public boolean contains(ModelElementId id) {
            return !removed.contains(id) && (created.contains(id) || base.contains(id));
        }

        /**
         * The ids present in {@code this} and absent from {@code later}: only those either moment had changed can
         * differ, so only they are looked at.
         */
        public Set<ModelElementId> goneBy(Presence later) {
            Set<ModelElementId> candidates = new LinkedHashSet<>(created);
            candidates.addAll(later.removed);
            Set<ModelElementId> gone = new LinkedHashSet<>();
            for (ModelElementId id : candidates) {
                if (contains(id) && !later.contains(id)) {
                    gone.add(id);
                }
            }
            return gone;
        }
    }

    /** Whether the overlay changed nothing, so applying it would write nothing. */
    public boolean isUntouched() {
        return written.isEmpty() && removed.isEmpty();
    }

    @Override
    public boolean contains(ModelElementId id) {
        if (removed.contains(id)) {
            return false;
        }
        return written.containsKey(id) || base.contains(id);
    }

    @Override
    public ModelElement element(ModelElementId id) {
        if (removed.contains(id)) {
            return null;
        }
        ModelElement own = written.get(id);
        if (own != null) {
            return own;
        }
        ModelElement read = base.elementForReading(id);
        if (read == null) {
            return null;
        }
        ModelElement copy = read.deepCopy();
        written.put(id, copy);
        return copy;
    }

    @Override
    public ModelElement elementForReading(ModelElementId id) {
        if (removed.contains(id)) {
            return null;
        }
        ModelElement own = written.get(id);
        return own != null ? own : base.elementForReading(id);
    }

    @Override
    public void addElement(ModelElement element) {
        ModelElementId id = element.id();
        if (!contains(id)) {
            structuralVersion++;
        }
        removed.remove(id);
        written.put(id, element);
    }

    @Override
    public void removeElement(ModelElementId id) {
        if (contains(id)) {
            structuralVersion++;
            everRemoved.add(id);
        }
        written.remove(id);
        if (base.contains(id)) {
            removed.add(id);
        }
    }

    @Override
    public Iterable<ModelElementId> elementIds() {
        List<ModelElementId> ids = new ArrayList<>();
        for (ModelElementId id : base.elementIds()) {
            if (!removed.contains(id)) {
                ids.add(id);
            }
        }
        for (ModelElementId id : written.keySet()) {
            if (!base.contains(id)) {
                ids.add(id);
            }
        }
        return ids;
    }

    /** The base does not change while it is overlaid, so its counter plus the overlay's own is monotonic. */
    @Override
    public long structuralVersion() {
        return base.structuralVersion() + structuralVersion;
    }

    @Override
    public Project copy() {
        InMemoryProject snapshot = new InMemoryProject();
        for (ModelElementId id : elementIds()) {
            snapshot.addElement(elementForReading(id).deepCopy());
        }
        return snapshot;
    }

    /** The base's referrers, less those the overlay rewrote or removed, plus the overlay's own that name a target. */
    @Override
    public Set<ModelElementId> referrersOf(Set<ModelElementId> targets) {
        Set<ModelElementId> referrers = new LinkedHashSet<>();
        for (ModelElementId id : base.referrersOf(targets)) {
            if (!written.containsKey(id) && !removed.contains(id)) {
                referrers.add(id);
            }
        }
        for (ModelElement element : written.values()) {
            if (Referrers.names(element, targets)) {
                referrers.add(element.id());
            }
        }
        return referrers;
    }

    /** The base's answer, corrected as {@link #referrersOf} is. */
    @Override
    public Set<ModelElementId> containersOf(Set<ModelElementId> contents, ContainmentFacts through) {
        Set<ModelElementId> containers = new LinkedHashSet<>();
        for (ModelElementId id : base.containersOf(contents, through)) {
            if (!written.containsKey(id) && !removed.contains(id)) {
                containers.add(id);
            }
        }
        for (ModelElement element : written.values()) {
            if (Referrers.contains(element, contents, through)) {
                containers.add(element.id());
            }
        }
        return containers;
    }

    @Override
    public boolean containsThrough(String type, String feature) {
        return base.containsThrough(type, feature) || containment.containsThrough(type, feature);
    }

    /** What this overlay was told, or what its base knows of itself. */
    @Override
    public KeyFacts keyFacts() {
        return keys == KeyFacts.NONE ? base.keyFacts() : keys;
    }

    @Override
    public StructureFacts structureFacts() {
        return base.structureFacts();
    }

    /**
     * Whether making {@code child} a content of {@code newParent} would put it inside itself, on the overlay's state:
     * walks up from the new parent through the elements that hold each one through a containment feature.
     */
    @Override
    public boolean closesContainmentCycle(ModelElementId child, ModelElementId newParent) {
        Set<ModelElementId> seen = new HashSet<>();
        ModelElementId at = newParent;
        while (at != null && seen.add(at)) {
            if (at.equals(child)) {
                return true;
            }
            at = containerOf(at);
        }
        return false;
    }

    private ModelElementId containerOf(ModelElementId id) {
        for (ModelElementId container : containersOf(Set.of(id), this::containsThrough)) {
            return container;
        }
        return null;
    }
}
