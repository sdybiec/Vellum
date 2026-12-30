package com.humanfactor.emf.repository.it.torture;

import com.humanfactor.emf.repository.client.ApiChangeRecorder;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.model.ContainmentPolicy;
import com.humanfactor.emf.repository.model.FeatureMapEntry;
import com.humanfactor.emf.repository.model.MapValue;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.FeatureMapMoveOperation;
import com.humanfactor.emf.repository.operation.FeatureMapOperation;
import com.humanfactor.emf.repository.operation.MAttributeMoveOperation;
import com.humanfactor.emf.repository.operation.MapOperation;
import com.humanfactor.emf.repository.operation.MultiAttributeOperation;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * A seeded workload generator across the <b>full</b> operation catalog (design note §"Option 2", coverage table) —
 * the increment past attribute-only editing. It drives one actor's {@link ApiChangeRecorder} for the kinds the
 * neutral recorder exposes (attribute, single/multi reference + move, create/delete, composite) and constructs the
 * remaining kinds directly (multi-attribute + move, map, feature-map + move), applying them to the local model and
 * recording them onto the same {@link ProjectSpace} — the exact apply-then-record contract the recorder itself uses.
 *
 * <p>Features are plain strings on the metamodel-agnostic neutral model, drawn from deliberately <b>small</b> pools so
 * concurrent actors collide on the same {@code (element, feature)} and the merge engine's index tables, keyed slots,
 * and ordering rules are genuinely exercised. Every emission is a pure function of the per-step seed, and a per-kind
 * {@link #counts() histogram} lets a test assert the whole catalog was hit.
 *
 * <p><b>Referential integrity is kept valid on purpose.</b> The server validates each committed change package and
 * rejects a package that references or deletes an element it does not know (use-before-create, delete-of-unknown). To
 * stay within what a well-behaved client would ever commit, edits use only <b>stable seed elements</b> as the element
 * being changed, and every reference target is present in the actor's own model (so a locally-recorded reference never
 * dangles).
 *
 * <p><b>Adversarial cross-element integrity</b> (opt-in via {@link ScenarioSpec#adversarial()}). The harness also
 * seeds a small shared pool of deletable {@code victim-*} elements. In adversarial mode actors <b>reference</b> those
 * victims and <b>delete</b> them, so concurrent runs produce delete-vs-reference (one actor deletes a victim another
 * references) and concurrent double-delete (two actors delete the same victim). A delete is a well-behaved
 * {@code EcoreUtil.delete} (the recorder scrubs the actor's own inbound references), and the merge reconciles the
 * concurrent cases — so every replica converges to the same referentially-consistent, dangling-free head. Off by
 * default, so the base convergence runs stay within provably valid change packages.
 *
 * <p><b>Multi-valued features draw from small shared pools, so actors collide.</b> Multi-reference <em>targets</em>,
 * multi-attribute values, and feature-map values all come from <b>small shared pools</b> (every actor from the same
 * pool), so two actors routinely edit the same {@code (element, feature, value)} and the merge must reconcile them.
 * The two feature kinds diverge on duplicates by design: multi-valued <b>attributes</b> and feature-maps are bags, so
 * a single list <em>accumulates</em> repeated values (the ordered-with-duplicates convergence of design-note finding
 * #2b, pinned directly by {@link OrderedListConvergenceTest}); <b>references</b> are unique (every EMF
 * {@code EReference} is {@code isUnique()}), so concurrent same-target adds converge by <b>set-union</b> to one
 * occurrence — the recorder skips a duplicate add and the merge trims a synthesized redundant one. Both outcomes are
 * asserted by the harness's {@link ConvergenceOracle} on every run (which also checks no reference holds a duplicate).
 */
final class EditGenerator {

    /** The catalog coverage buckets — one per operation class/variant the generator can emit. */
    enum OpKind {
        ATTRIBUTE, SINGLE_REF, MULTI_REF_ADD, MULTI_REF_REMOVE, MULTI_REF_MOVE,
        MULTI_ATTR_ADD, MULTI_ATTR_REMOVE, MULTI_ATTR_MOVE, MAP,
        FEATUREMAP_ADD, FEATUREMAP_REMOVE, FEATUREMAP_MOVE, CREATE, DELETE, COMPOSITE,
        /** A create parented into an existing element, so the model grows a real containment subtree. */
        CONTAINED_CREATE,
        /** A delete of an element that owns children, so the recorder's cascade has something to cascade. */
        SUBTREE_DELETE,
        /** A move of an already-parented child from one containment parent to another — one ReparentOperation. */
        REPARENT,
        /**
         * A move of a <b>shared</b> sprig between shared groves, so two actors can move the same child and the
         * merge has a move-vs-move pair to grade. Counted separately from {@link #REPARENT} precisely because
         * the two are not interchangeable: an own-creation reparent can never collide with another actor's, so a
         * histogram that lumped them would report the catalog as covered while the colliding shape stayed at
         * zero — which is the vacuity this whole band exists to end.
         */
        SHARED_REPARENT,
        /**
         * A <b>bidirectional</b> add of a shared target into this actor's <em>own</em> owner element, carrying the
         * opposite feature the way {@code NotificationTranslator} stamps a recorded EMF edit.
         *
         * <p>The point is the shape it makes between actors: each claims the same target into a different owner,
         * so the two adds write to different elements, no pairwise grading pairs them, and the contradiction
         * lives only at the target's single-valued opposite endpoint. Until this existed the generator minted
         * <b>no reference operation carrying an opposite at all</b>, so the opposite dimension was unreachable
         * from the torture tiers by construction — the same vacuity {@link #SHARED_REPARENT} was added to end
         * for move-vs-move.
         */
        BIDI_CLAIM,
        /**
         * A {@link #CONTAINED_CREATE} whose parent is a shared {@code victim-*} — an element other actors may delete,
         * cascade or reference while this one fills it. Adversarial-only, and ticked <b>in addition to</b>
         * {@code CONTAINED_CREATE}, so this histogram is not a count of operations: it is a set of shapes, and this
         * kind and the next exist because the coarser kind cannot tell a create under one's own element from one
         * under a shared delete target. That is the shape of the second containment defect (design ledger,
         * 2026-09-15 and 2026-12-08), held off the workload until it was fixed; a run that quietly stopped
         * producing it would still report {@code CONTAINED_CREATE} as covered.
         */
        VICTIM_CONTAINED_CREATE,
        /** A {@link #SUBTREE_DELETE} of a shared victim — the other half of that shape, ticked in addition to it. */
        VICTIM_CASCADE
    }

    /**
     * The one feature the generator treats as containment, and the policy every actor's recorder is built with.
     *
     * <p>Kept here rather than in the harness because the generator is what gives the feature meaning: nothing
     * else writes {@code parts}, so a containment edge exists only where this class put one. {@link
     * ConvergenceOracle} reads the same constant, so the invariants are checked against the same declaration the
     * edits were made under — two definitions of "what is containment" is precisely the drift this repository
     * spends its guards on.
     */
    static final String CONTAINMENT_FEATURE = "parts";
    static final ContainmentPolicy CONTAINMENT = ContainmentPolicy.of(java.util.Set.of(CONTAINMENT_FEATURE));

    private static final String[] ATTRS = {"title", "category", "pages", "note"};
    private static final String[] SINGLE_REFS = {"author", "editor"};
    /** The many end of the one bidirectional pair this workload declares. */
    static final String BIDI_MULTI = "works";
    /**
     * The <b>single-valued</b> opposite of {@link #BIDI_MULTI} — the 1:1 endpoint two actors contend for.
     *
     * <p>Never written by any edit, and that is correct rather than an omission: {@code apply} does not maintain
     * inverses in this model, so the opposite exists as <em>metadata on the operation</em>, which is exactly what
     * the conflict layer reads. A workload that also wrote the back-reference would be testing a mechanism this
     * system does not have.
     */
    static final String BIDI_OPPOSITE = "createdBy";
    /**
     * What the harness installs on each actor's merger, and the single declaration both sides read — the same
     * arrangement as {@link #CONTAINMENT}, for the same reason: two definitions of which features are 1:1 is the
     * drift this repository spends its guards on.
     */
    static final java.util.Set<String> SINGLE_VALUED_OPPOSITES = java.util.Set.of(BIDI_OPPOSITE);

    /** What the references are. The two-way one is given as two of one way: a neutral edit writes only one end. */
    static final com.humanfactor.emf.repository.model.StructureFacts STRUCTURE =
            new com.humanfactor.emf.repository.model.StructureFacts() {
        @Override public Role role(String type, String feature) {
            return switch (feature) {
                case CONTAINMENT_FEATURE -> Role.CONTAINS_MANY;
                case "author", "editor", BIDI_OPPOSITE -> Role.ONE;
                default -> Role.MANY;
            };
        }

        @Override public String opposite(String type, String feature) {
            return null;
        }

        @Override public boolean followsAlone(String type, String feature) {
            return false;
        }

        @Override public boolean containsInMap(String type, String feature) {
            return false;
        }
    };
    private static final String[] MULTI_REFS = {"tags", "related"};
    private static final String MULTI_ATTR = "keywords";
    private static final String MAP = "props";
    private static final String FEATURE_MAP = "content";
    private static final String[] FM_MEMBERS = {"text", "note"};
    // Small shared value pools (not per-actor-unique): concurrent adds collide, so multi-valued lists gain duplicates.
    private static final String[] KEYWORD_POOL = {"kw-a", "kw-b", "kw-c"};
    private static final String[] FM_VALUE_POOL = {"fv-a", "fv-b", "fv-c"};
    private static final int MULTI_REF_POOL = 4; // seed elements shared as multi-reference targets across all actors
    private static final int MAX_CREATED = 24;

    /** In adversarial mode the harness seeds this many dedicated deletable elements, named {@code victim-0..N}. */
    static final String VICTIM_PREFIX = "victim-";
    static final int VICTIM_COUNT = 4;

    /**
     * The shared movable forest, seeded in adversarial mode: {@code grove-*} containers and the {@code sprig-*}
     * children every actor may move between them.
     *
     * <h2>What this exists for</h2>
     * Every containment edge this generator built lived inside <b>one actor's own creations</b>, so two actors
     * could never move the same child and <b>move-vs-move was unreachable by construction</b> — the shape
     * {@code ReparentOperation} was built for was the shape the workload could not produce. The consequence was
     * not a missing test but a misleading one: {@code ConvergenceOracle.assertDetectorSelfAgreement} compares the
     * pairwise strategy against the reservation engine on every run and stayed green while they disagreed about
     * exactly this, because the disagreeing pair was never put in front of it.
     *
     * <p><b>Neither groves nor sprigs are ever deleted or edited as owners</b>, so this fixture is about moving
     * shared elements and nothing else. Its other half — a shared element that is also a delete target owning a
     * containment write — was held back while an engine defect lived in that shape, and is now the victim pool's
     * job (see {@code containmentParent}). Keeping the two pools apart keeps each one's failures attributable.
     */
    static final String GROVE_PREFIX = "grove-";
    static final int GROVE_COUNT = 3;
    static final String SPRIG_PREFIX = "sprig-";
    static final int SPRIG_COUNT = 3;
    /** Prefix of elements this generator creates ({@code gen-<tag>-<n>}) — create/delete fodder, never edited. */
    private static final String GEN_PREFIX = "gen-";

    private final ProjectSpace space;
    private final ApiChangeRecorder recorder;
    private final String tag;
    private final int actorIndex;
    private final boolean adversarial;
    private final List<ModelElementId> stableSeeds;   // safe edit owners — never deleted, so require() never fails
    private final List<ModelElementId> victims;       // adversarial: the small shared deletable pool (ref + delete targets)
    private final List<ModelElementId> groves;        // adversarial: shared containment parents, never deleted
    private final List<ModelElementId> sprigs;        // adversarial: shared movable children, never deleted
    private final List<ModelElementId> refTargets;    // non-adversarial multi-ref target pool (shared, allows duplicates)
    private final List<ModelElementId> ownCreated = new ArrayList<>(); // this actor's creations, always safe to delete
    private final EnumMap<OpKind, Integer> counts = new EnumMap<>(OpKind.class);

    private int createdCounter;

    /**
     * @param actorIndex this actor's index in {@code [0, actorCount)} — retained for actor-scoped ids, no longer used
     *     to partition multi-reference targets (those are now a shared pool, so actors collide and lists gain duplicates)
     * @param actorCount total actors
     * @param adversarial when true, deletes and references target a small shared pool of {@code victim-*} elements, so
     *     concurrent runs produce delete-vs-reference and double-delete collisions for the merge to reconcile
     */
    EditGenerator(ProjectSpace space, ApiChangeRecorder recorder, String tag, int actorIndex, int actorCount,
                  boolean adversarial) {
        this.space = space;
        this.recorder = recorder;
        this.tag = tag;
        this.actorIndex = actorIndex;
        this.adversarial = adversarial;
        List<ModelElementId> seedIds = new ArrayList<>();
        for (ModelElementId id : space.project().elementIds()) {
            seedIds.add(id); // snapshotted at checkout: the model before any edit
        }
        this.victims = new ArrayList<>();
        this.groves = new ArrayList<>();
        this.sprigs = new ArrayList<>();
        this.stableSeeds = new ArrayList<>();
        // Partition the present elements. victim-* are the adversarial deletable pool; gen-* are create/delete fodder
        // (they can appear here after a crash-recovery replays a create from the durable log) and are never edited as
        // owners or used as reference targets — matching the pre-crash snapshot, where they did not yet exist. The
        // remaining stable seeds are the safe edit owners. The created-id counter resumes past any of its own gen-*
        // ids found HERE, which is a floor and not the guarantee: this checkout can be behind the head after a power
        // cut, and an id already created-then-deleted is absent from it by construction. ClientActor.restart hands
        // the real high-water mark across — see resumeCreatedIdsFrom, which carries what this scan cannot see.
        String ownGenPrefix = GEN_PREFIX + tag + "-";
        int maxOwnGen = -1;
        for (ModelElementId id : seedIds) {
            String value = id.value();
            if (value.startsWith(VICTIM_PREFIX)) {
                victims.add(id);
            } else if (value.startsWith(GROVE_PREFIX)) {
                groves.add(id);
            } else if (value.startsWith(SPRIG_PREFIX)) {
                // Kept out of stableSeeds deliberately, so the shared forest is moved and nothing else: a sprig
                // that was also an edit owner or a reference target would mix move-vs-move with edit-vs-move in
                // the same run, and a failure would not say which shape produced it.
                sprigs.add(id);
            } else if (value.startsWith(GEN_PREFIX)) {
                if (value.startsWith(ownGenPrefix)) {
                    maxOwnGen = Math.max(maxOwnGen, parseIndex(value.substring(ownGenPrefix.length())));
                }
            } else {
                stableSeeds.add(id);
            }
        }
        this.createdCounter = maxOwnGen + 1;
        // A small pool shared by every actor, so two actors routinely add the same multi-reference target and a
        // single list accumulates duplicate entries (design note #2b — now convergent).
        this.refTargets = new ArrayList<>(stableSeeds.subList(0, Math.min(MULTI_REF_POOL, stableSeeds.size())));
    }

    /**
     * Carries the created-id high-water mark across a restart, so a recovered actor never re-mints an id.
     *
     * <h2>The defect this exists for</h2>
     * The constructor resumes the counter past its own {@code gen-*} ids <b>found in its checkout</b>, and called
     * that "never re-creates an id that already exists". That is true of a clean restart and false after a power
     * cut, because the checkout is then <em>behind the head</em> in two ways at once: an id this actor created and
     * deleted is absent by construction, and an id it committed after its durable base has not been checked out
     * yet. Both read as "never used".
     *
     * <p>Measured, not reasoned about: power-cut soak seed 17 committed {@code Create(gen-c3-1)} at operation 166
     * and {@code Create(gen-c3-2)} at 167 — ids already created at 57 and 64 — and the second {@code gen-c3-2}
     * arrived parented under a different element than the first. The head then held one element in two containers
     * and {@code SingleContainerConstraint} reported it, which looks exactly like a merge defect and is not one.
     *
     * <p>A real client does not have this problem because real ids are UUIDs; the sequential ids here are the
     * artificial part, and minting a random one instead would trade this defect for a generator that is no longer
     * a pure function of its seed. So the mark is handed across the restart the same way {@link #counts()} is, and
     * for the same reason: it is scaffolding, not something the product is being asked to guarantee.
     */
    void resumeCreatedIdsFrom(EditGenerator previous) {
        this.createdCounter = Math.max(this.createdCounter, previous.createdCounter);
    }

    /** The trailing integer of a {@code gen-<tag>-<n>} id, or {@code -1} if it is not a plain integer. */
    private static int parseIndex(String suffix) {
        try {
            return Integer.parseInt(suffix);
        } catch (NumberFormatException notAnIndex) {
            return -1;
        }
    }

    /** Emits {@code count} operations, deterministically from {@code seed}. */
    void emit(int count, long seed) {
        Random rnd = new Random(seed);
        for (int i = 0; i < count; i++) {
            op(rnd, true);
        }
    }

    Map<OpKind, Integer> counts() {
        return counts;
    }

    /** Dispatches one weighted operation. {@code allowComposite} is false inside a composite (no nesting here). */
    private void op(Random rnd, boolean allowComposite) {
        int roll = rnd.nextInt(allowComposite ? 100 : 94); // exclude the composite band when already inside one
        if (roll < 28) {
            attribute(rnd);
        } else if (roll < 38) {
            singleRef(rnd);
        } else if (roll < 50) {
            multiRef(rnd);
        } else if (roll < 52) {
            // Carved out of the multi-reference band rather than added beside it, so every other band keeps its
            // exact boundaries and a recorded seed's plan changes only where a multi-ref was already going to be.
            bidiClaim(rnd);
        } else if (roll < 66) {
            multiAttribute(rnd);
        } else if (roll < 74) {
            map(rnd);
        } else if (roll < 88) {
            featureMap(rnd);
        } else if (roll < 91) {
            createOrDelete(rnd);
        } else if (roll < 93) {
            reparent(rnd);
        } else if (roll < 94) {
            // Carved out of the reparent band rather than added beside it, so every other band keeps its exact
            // boundaries and a recorded seed's plan changes only where a reparent was already going to happen.
            sharedReparent(rnd);
        } else {
            composite(rnd);
        }
    }

    /**
     * Moves an already-parented own creation from the parent holding it into a different own creation.
     *
     * <p>Taken out of {@code createOrDelete}'s band rather than added beside it, so the plan for an existing seed
     * changes in exactly one place. The band is narrow because a reparent needs a forest to already exist: the
     * candidate set is empty until enough contained creates have landed, and an empty draw falls through to a
     * create so the roll is never wasted.
     *
     * <p><b>Shared victims are destinations too</b>, in an adversarial run, from the same pool as
     * {@link #containmentParent} — and so they are sources as well, since a child created under a victim is a
     * parented own creation like any other. The child itself is always an own creation: moving a shared element is
     * {@link #sharedReparent}'s job, with a fixture built so two actors agree on where it starts.
     *
     * <p><b>Descendants are excluded from the destination.</b> Moving a parent into its own subtree is a cycle, and
     * {@code ContainmentAcyclicConstraint} would report it — correctly, as a defect in this generator rather than in
     * the engine. A workload that manufactures illegal input tests nothing except the constraint.
     */
    private void reparent(Random rnd) {
        List<ModelElementId> movable = parentedOwnCreated();
        if (movable.isEmpty()) {
            growForest(rnd); // no parented child yet — spend the roll building the precondition, not a random op
            return;
        }
        ModelElementId child = movable.get(rnd.nextInt(movable.size()));
        ModelElementId oldParent = containerOf(child);
        List<ModelElementId> destinations = new ArrayList<>();
        for (ModelElementId candidate : containmentParents()) {
            if (!candidate.equals(child) && !candidate.equals(oldParent) && !isDescendantOf(candidate, child)) {
                destinations.add(candidate);
            }
        }
        if (destinations.isEmpty()) {
            growForest(rnd); // only one tree, or every candidate is inside the child — grow a second destination
            return;
        }
        ModelElementId newParent = destinations.get(rnd.nextInt(destinations.size()));
        int index = space.project().element(newParent).references(CONTAINMENT_FEATURE).size();
        recorder.reparent(child, oldParent, CONTAINMENT_FEATURE, newParent, CONTAINMENT_FEATURE, index);
        tick(OpKind.REPARENT);
    }

    /**
     * Moves a <b>shared</b> sprig into a different shared grove — the move-vs-move producer.
     *
     * <h2>Why this is the pair that matters</h2>
     * {@code ReparentOperation} narrows {@code modelElementId()} to the <em>child</em>, which is the pairing key.
     * Two actors moving one sprig therefore record two operations with the same key and different values, which
     * the pairwise strategy grades {@code HARD} and the reservation engine must grade the same way. Until this
     * band existed the workload could not produce that pair at all, so
     * {@code ConvergenceOracle.assertDetectorSelfAgreement} — which compares the two on every run — was green on
     * a question it was never asked.
     *
     * <p><b>The source is read locally, not assumed.</b> An actor that has already moved this sprig sees it in
     * whichever grove it put it, and a merged remote move can have relocated it too; recording a stale
     * {@code oldParent} would manufacture an operation describing a move that never happened, which is a defect
     * in the generator that would surface as a convergence failure in the engine.
     *
     * <p><b>No cycles are possible here by construction</b>, since a sprig never contains anything and a grove is
     * never a sprig's destination-by-descent. That is why this band needs none of {@link #reparent}'s descendant
     * guard, and stating it is the point: the guard's absence is a consequence of the fixture's shape rather than
     * an oversight to be copied into a band where it would matter.
     */
    private void sharedReparent(Random rnd) {
        if (sprigs.isEmpty() || groves.size() < 2) {
            reparent(rnd); // not the adversarial fixture (no shared forest seeded) — spend the roll as before
            return;
        }
        List<ModelElementId> movable = new ArrayList<>();
        for (ModelElementId sprig : sprigs) {
            if (space.project().contains(sprig) && containerOf(sprig) != null) {
                movable.add(sprig);
            }
        }
        if (movable.isEmpty()) {
            reparent(rnd);
            return;
        }
        ModelElementId child = movable.get(rnd.nextInt(movable.size()));
        ModelElementId oldParent = containerOf(child);
        List<ModelElementId> destinations = new ArrayList<>();
        for (ModelElementId grove : groves) {
            if (space.project().contains(grove) && !grove.equals(oldParent)) {
                destinations.add(grove);
            }
        }
        if (destinations.isEmpty()) {
            reparent(rnd);
            return;
        }
        ModelElementId newParent = destinations.get(rnd.nextInt(destinations.size()));
        int index = space.project().element(newParent).references(CONTAINMENT_FEATURE).size();
        recorder.reparent(child, oldParent, CONTAINMENT_FEATURE, newParent, CONTAINMENT_FEATURE, index);
        tick(OpKind.SHARED_REPARENT);
    }

    /** Own creations that are currently held in some element's containment feature — the movable ones. */
    private List<ModelElementId> parentedOwnCreated() {
        List<ModelElementId> movable = new ArrayList<>();
        for (ModelElementId id : presentOwnCreated()) {
            if (containerOf(id) != null) {
                movable.add(id);
            }
        }
        return movable;
    }

    /** The element whose containment feature holds {@code child}, or {@code null} when it is a root. */
    private ModelElementId containerOf(ModelElementId child) {
        for (ModelElementId id : space.project().elementIds()) {
            ModelElement element = space.project().element(id);
            if (element != null && element.references(CONTAINMENT_FEATURE).contains(child)) {
                return id;
            }
        }
        return null;
    }

    /** Whether {@code candidate} sits anywhere inside {@code root}'s containment subtree (root itself excluded). */
    private boolean isDescendantOf(ModelElementId candidate, ModelElementId root) {
        ModelElement element = space.project().element(root);
        if (element == null) {
            return false;
        }
        for (ModelElementId child : element.references(CONTAINMENT_FEATURE)) {
            if (child.equals(candidate) || isDescendantOf(candidate, child)) {
                return true;
            }
        }
        return false;
    }

    // ---- recorder-backed kinds -------------------------------------------------------------------------------

    private void attribute(Random rnd) {
        recorder.setAttribute(seed(rnd), pick(ATTRS, rnd), "v-" + rnd.nextInt(1000));
        tick(OpKind.ATTRIBUTE);
    }

    private void singleRef(Random rnd) {
        ModelElementId owner = seed(rnd);
        String feature = pick(SINGLE_REFS, rnd);
        ModelElementId target = adversarial ? presentReferenceTarget(rnd) : seed(rnd);
        recorder.setSingleReference(owner, feature, target);
        tick(OpKind.SINGLE_REF);
    }

    private void multiRef(Random rnd) {
        ModelElementId id = seed(rnd);
        String feature = pick(MULTI_REFS, rnd);
        List<ModelElementId> ref = space.project().element(id).references(feature);
        int size = ref.size();
        int choice = rnd.nextInt(3);
        if (size == 0 || choice == 0) {
            // Draw from the shared pool without excluding present values, so a value may repeat in the list. In
            // adversarial mode the target is a present victim, so a concurrent delete of it strands this reference.
            int index = rnd.nextInt(size + 1);
            ModelElementId target = adversarial
                    ? presentReferenceTarget(rnd)
                    : refTargets.get(rnd.nextInt(refTargets.size()));
            recorder.addToReference(id, feature, index, List.of(target));
            tick(OpKind.MULTI_REF_ADD);
        } else if (choice == 1 && size >= 2) {
            recorder.moveReference(id, feature, ref.get(rnd.nextInt(size)), rnd.nextInt(size));
            tick(OpKind.MULTI_REF_MOVE);
        } else {
            recorder.removeFromReference(id, feature, ref.get(rnd.nextInt(size)));
            tick(OpKind.MULTI_REF_REMOVE);
        }
    }

    private void createOrDelete(Random rnd) {
        if (adversarial && rnd.nextBoolean()) {
            // Delete a shared victim: this is what collides across actors — two actors deleting the same element
            // (double-delete) and a delete stranding another actor's reference (delete-vs-reference). The recorder
            // scrubs this actor's own inbound refs; the merge reconciles the concurrent ones. A victim that has
            // been given children is a shared SUBTREE delete, so two actors cascade overlapping subtrees.
            List<ModelElementId> present = presentVictims();
            if (!present.isEmpty()) {
                deleteAndTick(present.get(rnd.nextInt(present.size())));
                return;
            }
        }
        boolean create = ownCreated.isEmpty() || (createdCounter < MAX_CREATED && rnd.nextBoolean());
        if (create) {
            createElement(containmentParent(rnd));
        } else {
            deleteAndTick(ownCreated.remove(rnd.nextInt(ownCreated.size()))); // only ever our own creations
            pruneOwnCreated(); // a cascade may have taken descendants we still had listed
        }
    }

    /**
     * Creates one element, at the top level when {@code parent} is null and inside it otherwise.
     *
     * <p>Extracted so {@link #growForest} and {@code createOrDelete} share one implementation. Two copies of
     * "create into a parent" is how the composite framing on one of them silently stops matching the other.
     *
     * @return the id created
     */
    private ModelElementId createElement(ModelElementId parent) {
        ModelElementId id = ModelElementId.fromString(GEN_PREFIX + tag + "-" + createdCounter++);
        ModelElement element = ModelElement.create(id, "Gen");
        element.setAttribute("title", "created-" + tag);
        if (parent == null) {
            recorder.create(element);
            tick(OpKind.CREATE);
        } else {
            // Create INTO a parent, as one composite: the element exists and is owned in the same breath, so
            // a later delete of the parent has a subtree to take with it. Recorded as one operation because
            // that is what a client doing `new Chapter()` inside a book actually produces.
            space.beginComposite();
            recorder.create(element);
            recorder.addToReference(parent, CONTAINMENT_FEATURE,
                    space.project().element(parent).references(CONTAINMENT_FEATURE).size(), List.of(id));
            space.endComposite();
            tick(OpKind.CONTAINED_CREATE);
            if (victims.contains(parent)) {
                tick(OpKind.VICTIM_CONTAINED_CREATE);
            }
        }
        ownCreated.add(id);
        return id;
    }

    /**
     * Builds the precondition a reparent needs: a child held by a parent, with a second parent to move it to.
     *
     * <p>A reparent cannot be produced by rolling dice harder — it needs a forest that the ordinary create/delete
     * band produces only incidentally (one contained create in a whole Tier A run, measured). So the reparent band
     * spends its roll on the missing structure rather than falling through to a random operation, which is what
     * left {@code REPARENT} at zero while every test stayed green.
     */
    private void growForest(Random rnd) {
        if (createdCounter >= MAX_CREATED - 1) {
            attribute(rnd); // out of create budget; spend the roll on something harmless rather than nothing
            return;
        }
        List<ModelElementId> ours = presentOwnCreated();
        ModelElementId parent = ours.isEmpty() ? createElement(null) : ours.get(rnd.nextInt(ours.size()));
        createElement(parent);
    }

    /**
     * Where a newly created element is parented, or {@code null} for a top-level create.
     *
     * <p>Under this actor's own creations and, in an adversarial run, under a shared {@code victim-*} — a delete
     * target every other actor can also fill, cascade or reference. That makes a deletable element the
     * <em>owner</em> of a containment write, and two engine defects lived in exactly that shape, which is why this
     * was restricted to own creations from 2026-09-15 until both were closed:
     * <ul>
     *   <li>a kept local edit of an element the incoming span deleted, which the server then refused — fixed by
     *       {@code Merger.dropEditsOfAbsentOwners};</li>
     *   <li>a kept cascade delete carrying the element as the local side recorded it, so its reverse re-created an
     *       edge the merge had dropped and reversing the accepted history no longer restored the base — fixed by
     *       {@code MergeRerecord}'s re-recording of deletes, 2026-12-08. On the generator as it stood before this
     *       widening, seeds 32 and 36 of {@code TierATortureTest#adversarialSoak} reproduce it.</li>
     * </ul>
     */
    private ModelElementId containmentParent(Random rnd) {
        List<ModelElementId> parents = containmentParents();
        if (parents.isEmpty() || rnd.nextBoolean()) {
            return null; // a root create, so the forest has more than one tree
        }
        return parents.get(rnd.nextInt(parents.size()));
    }

    /**
     * Every element this actor may put a child into: its own creations, and in an adversarial run the shared
     * {@code victim-*} pool as well — elements another actor may delete, cascade, or reference while this one fills
     * them. Shared by {@link #containmentParent} and {@link #reparent}'s destinations so the two cannot disagree
     * about which elements are containers.
     */
    private List<ModelElementId> containmentParents() {
        List<ModelElementId> parents = new ArrayList<>(presentOwnCreated());
        if (adversarial) {
            parents.addAll(presentVictims());
        }
        return parents;
    }

    /** Deletes {@code id}, recording it as a subtree delete when the element owns anything. */
    private void deleteAndTick(ModelElementId id) {
        ModelElement element = space.project().element(id);
        boolean ownsChildren = element != null && !element.references(CONTAINMENT_FEATURE).isEmpty();
        recorder.delete(id);
        tick(ownsChildren ? OpKind.SUBTREE_DELETE : OpKind.DELETE);
        if (ownsChildren && victims.contains(id)) {
            tick(OpKind.VICTIM_CASCADE);
        }
    }

    /** Own creations still present locally — a cascade or a merged remote delete may have removed some. */
    private List<ModelElementId> presentOwnCreated() {
        List<ModelElementId> present = new ArrayList<>();
        for (ModelElementId id : ownCreated) {
            if (space.project().contains(id)) {
                present.add(id);
            }
        }
        return present;
    }

    /** Drops ids a cascade removed, so the created list keeps describing elements that exist. */
    private void pruneOwnCreated() {
        ownCreated.removeIf(id -> !space.project().contains(id));
    }

    private void composite(Random rnd) {
        space.beginComposite();
        int n = 2 + rnd.nextInt(3);
        for (int i = 0; i < n; i++) {
            op(rnd, false);
        }
        space.endComposite();
        tick(OpKind.COMPOSITE);
    }

    // ---- directly-constructed kinds (not on the recorder API): apply to the model, then record ---------------

    private void multiAttribute(Random rnd) {
        ModelElementId id = seed(rnd);
        List<Object> values = space.project().element(id).attributeValues(MULTI_ATTR);
        int size = values.size();
        int choice = rnd.nextInt(3);
        if (size == 0 || choice == 0) {
            applyAndRecord(new MultiAttributeOperation(id, MULTI_ATTR, true,
                    rnd.nextInt(size + 1), List.of(pick(KEYWORD_POOL, rnd))));
            tick(OpKind.MULTI_ATTR_ADD);
        } else if (choice == 1 || size < 2) {
            int idx = rnd.nextInt(size);
            applyAndRecord(new MultiAttributeOperation(id, MULTI_ATTR, false, idx, List.of(values.get(idx))));
            tick(OpKind.MULTI_ATTR_REMOVE);
        } else {
            int from = rnd.nextInt(size);
            int to = (from + 1 + rnd.nextInt(size - 1)) % size; // a real reordering; safe because size >= 2 here
            applyAndRecord(new MAttributeMoveOperation(id, MULTI_ATTR, values.get(from), from, to));
            tick(OpKind.MULTI_ATTR_MOVE);
        }
    }

    private void map(Random rnd) {
        ModelElementId id = seed(rnd);
        Object key = "k-" + rnd.nextInt(8); // small key space so concurrent puts overwrite the same slot
        MapValue oldValue = space.project().element(id).mapValues(MAP).get(key);
        applyAndRecord(new MapOperation(id, MAP, key, oldValue, MapValue.datatype("mv-" + rnd.nextInt(1000))));
        tick(OpKind.MAP);
    }

    private void featureMap(Random rnd) {
        ModelElementId id = seed(rnd);
        List<FeatureMapEntry> entries = space.project().element(id).featureMap(FEATURE_MAP);
        int size = entries.size();
        int choice = rnd.nextInt(3);
        if (size == 0 || choice == 0) {
            FeatureMapEntry entry = FeatureMapEntry.datatype(pick(FM_MEMBERS, rnd), pick(FM_VALUE_POOL, rnd));
            applyAndRecord(new FeatureMapOperation(id, FEATURE_MAP, true, rnd.nextInt(size + 1), entry));
            tick(OpKind.FEATUREMAP_ADD);
        } else if (choice == 1 || size < 2) {
            int idx = rnd.nextInt(size);
            applyAndRecord(new FeatureMapOperation(id, FEATURE_MAP, false, idx, entries.get(idx)));
            tick(OpKind.FEATUREMAP_REMOVE);
        } else {
            int from = rnd.nextInt(size);
            int to = (from + 1 + rnd.nextInt(size - 1)) % size;
            applyAndRecord(new FeatureMapMoveOperation(id, FEATURE_MAP, entries.get(from), from, to));
            tick(OpKind.FEATUREMAP_MOVE);
        }
    }

    /** Applies a directly-built operation to the local model and records it — the recorder's apply-then-record contract. */
    /**
     * This actor claims a shared target into its own owner, bidirectionally.
     *
     * <p><b>The owner is keyed to the actor and the target is shared</b>, which is the whole construction: two
     * actors claiming the same target write to different owners, so nothing pairs their operations and the only
     * thing that can grade them is the opposite endpoint they both force. An owner drawn at random from the
     * shared seeds would sometimes collide directly, which is an ordinary same-feature conflict and not this one.
     *
     * <p>A duplicate add is skipped rather than emitted: references are unique, so the recorder would drop it and
     * the histogram would count an operation that never existed.
     */
    private void bidiClaim(Random rnd) {
        if (refTargets.isEmpty() || stableSeeds.isEmpty()) {
            multiRef(rnd); // no pool yet — spend the roll on the neighbouring kind rather than on nothing
            return;
        }
        ModelElementId owner = stableSeeds.get(actorIndex % stableSeeds.size());
        ModelElementId target = refTargets.get(rnd.nextInt(refTargets.size()));
        List<ModelElementId> held = space.project().element(owner).references(BIDI_MULTI);
        if (held.contains(target)) {
            return;
        }
        applyAndRecord(new com.humanfactor.emf.repository.operation.MultiReferenceOperation(
                owner, BIDI_MULTI, true, BIDI_OPPOSITE, true, held.size(), List.of(target)));
        tick(OpKind.BIDI_CLAIM);
    }

    private void applyAndRecord(AbstractOperation op) {
        op.apply(space.project());
        space.record(op);
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    /** A stable seed element — the shared, never-deleted population that concurrent actors collide on and safely edit. */
    private ModelElementId seed(Random rnd) {
        return stableSeeds.get(rnd.nextInt(stableSeeds.size()));
    }

    /**
     * A present {@code victim-*} element to reference — so a concurrent delete of it strands this reference for the
     * merge to scrub — or a stable element once every victim has been deleted. Present-filtered, so an actor never
     * records a reference to an element already absent from its own model (that would dangle without a merge).
     */
    private ModelElementId presentReferenceTarget(Random rnd) {
        List<ModelElementId> present = presentVictims();
        return present.isEmpty() ? seed(rnd) : present.get(rnd.nextInt(present.size()));
    }

    /** The victims still present in this actor's local model — the only ones it may reference or delete. */
    private List<ModelElementId> presentVictims() {
        List<ModelElementId> present = new ArrayList<>();
        for (ModelElementId v : victims) {
            if (space.project().contains(v)) {
                present.add(v);
            }
        }
        return present;
    }

    private static String pick(String[] pool, Random rnd) {
        return pool[rnd.nextInt(pool.length)];
    }

    private void tick(OpKind kind) {
        counts.merge(kind, 1, Integer::sum);
    }
}
