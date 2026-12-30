package com.humanfactor.emf.repository.model;

/**
 * The attributed containment graph that a set of operations transforms (spec §4.1) —
 * the algebra's set {@code M}. Operations act on a {@code Project} by resolving an
 * element by {@link ModelElementId} and mutating it.
 *
 * <p>This is the seam between the metamodel-agnostic operation algebra and any
 * concrete backing store: {@link InMemoryProject} is the reference implementation;
 * an EMF-resource-backed implementation binds the same interface later.
 */
public interface Project {

    /** Whether an element with the given id is present. */
    boolean contains(ModelElementId id);

    /** The element for an id, or {@code null} if absent. */
    ModelElement element(ModelElementId id);

    /** Adds (or replaces) an element. */
    void addElement(ModelElement element);

    /** Removes an element if present; a no-op otherwise. */
    void removeElement(ModelElementId id);

    /** A snapshot of the current element ids (safe to iterate while mutating). */
    Iterable<ModelElementId> elementIds();

    /**
     * A monotonic counter that changes whenever the set of element ids changes — i.e. an element is added or
     * removed (a pure attribute or reference edit leaves it untouched). Cheap ({@code O(1)}): it exists so a
     * consumer that indexes the id set (e.g. the reserved-structure overlay) can cheaply tell whether its index
     * is still valid, regardless of <em>which</em> code path mutated the project — a local edit, a replayed
     * server update, or a merge all move it. The value itself is opaque; only equality across two reads is
     * meaningful.
     */
    long structuralVersion();

    /**
     * The element for an id <b>for reading</b>: the caller must not retain it or mutate it.
     *
     * <p>Exists for the consumers that walk a whole project without editing it — the state digest, and the
     * encoder's generic path — and for one implementation that cannot serve them through {@link #element}
     * without undoing itself. A project backed by a stored snapshot's bytes decodes an element on demand and has
     * to <em>keep</em> the one it hands out, because an operation mutates the element it is given in place; so a
     * whole-project walk through {@code element} would make the whole project resident, which is the cost such a
     * project exists to avoid (ADR 0017 §4.4).
     *
     * <p><b>By id, and not a visitor over all of them</b>, because the one order that matters here is canonical
     * (by id) order and only the caller knows it wants that: {@code ProjectDigest} sorts the ids and then asks for
     * each in turn. A {@code forEachElement(Consumer)} was built first, in unspecified order, and turned out to
     * have no caller — the digest could not use it and the encoder did not want it — which is the
     * mechanism-with-no-production-caller shape this codebase has a standing sweep for.
     *
     * <p>The default is {@link #element} and is correct for every eager implementation, where handing out the
     * live element costs nothing. An implementation that decodes on demand overrides it so that a read stays a
     * read.
     */
    default ModelElement elementForReading(ModelElementId id) {
        return element(id);
    }

    /** A deep, independent copy of the whole project state (for snapshots, §4.3). */
    Project copy();

    /**
     * Whether an element of {@code type} holds what {@code feature} names as its contents. A neutral project carries
     * no metamodel and answers no for everything; a live model answers from its EClass. Asked by an
     * {@link OverlayProject}, which must answer {@link #closesContainmentCycle} on its own state as its base would.
     */
    default boolean containsThrough(String type, String feature) {
        return false;
    }

    /**
     * Which of this model's lists have keys, by its own metamodel. {@link KeyFacts#NONE} for a neutral project, which
     * carries none; its merge is told by the project's schema instead.
     */
    default KeyFacts keyFacts() {
        return KeyFacts.NONE;
    }

    /**
     * What this model's references are, by its own metamodel; {@link StructureFacts#NONE} for a neutral project, whose
     * merge is told by the project's schema instead.
     */
    default StructureFacts structureFacts() {
        return StructureFacts.NONE;
    }

    /**
     * Whether moving {@code child} under {@code newParent} would put it inside itself — the parent is the child or
     * lies in its subtree — in a model that <b>cannot hold a containment cycle</b>.
     *
     * <p>The default answers {@code false}, and that is a statement about this model, not a guess: a project that
     * stores ids holds a cycle as readily as anything else, and the design accepts one at a merged head, reported by
     * the server rather than refused (design ledger, 2026-09-17). It also has no way to know which features contain.
     * A live EMF model knows both, and cannot hold one — so it overrides this, and the merge asks before re-applying
     * a kept local move. Two users moving X under Y and Y under X each act legally; composing them on a live model
     * made a cycle EMF does not refuse and the client could not survive (design ledger, 2026-12-09).
     */
    default boolean closesContainmentCycle(ModelElementId child, ModelElementId newParent) {
        return false;
    }

    /**
     * The ids of the elements holding an edge — a reference, a feature-map entry, a map key or value — to any of
     * {@code targets}, whether or not the targets are still in this project.
     *
     * <p>The default walks every element ({@link Referrers#byWalking}), which is all a project without an index can do.
     * A live EMF model keeps an inverse-reference index and answers from it, which is what lets a commit that deletes
     * something look only at what referred to it instead of at the whole model (design ledger, 2026-12-09). An
     * implementation may answer with more ids than hold such an edge, never fewer.
     */
    default java.util.Set<ModelElementId> referrersOf(java.util.Set<ModelElementId> targets) {
        return Referrers.byWalking(this, targets);
    }

    /**
     * The ids of the elements holding any of {@code contents} through a containment reference. An entry of a map or a
     * feature map does not count.
     *
     * <p>The default picks them out of {@link #referrersOf} by {@code containment}. A live EMF model is asked by the
     * merge too, and knows the container of each object, so it answers at once and by its own metamodel.
     */
    default java.util.Set<ModelElementId> containersOf(java.util.Set<ModelElementId> contents,
                                                       ContainmentFacts containment) {
        java.util.Set<ModelElementId> containers = new java.util.LinkedHashSet<>();
        for (ModelElementId id : contents.isEmpty() ? java.util.Set.<ModelElementId>of() : referrersOf(contents)) {
            ModelElement holder = elementForReading(id);
            if (holder != null && Referrers.contains(holder, contents, containment)) {
                containers.add(id);
            }
        }
        return containers;
    }
}
