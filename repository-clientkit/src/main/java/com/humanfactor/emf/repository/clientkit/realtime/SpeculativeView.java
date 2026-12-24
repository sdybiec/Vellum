package com.humanfactor.emf.repository.clientkit.realtime;

import com.humanfactor.emf.repository.clientkit.sync.OperationRenderer;
import com.humanfactor.emf.repository.merge.AbortOnHardConflictPolicy;
import com.humanfactor.emf.repository.merge.Decision;
import com.humanfactor.emf.repository.merge.MergeResult;
import com.humanfactor.emf.repository.merge.Merger;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.OverlayProject;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * What a host may show about one peer's uncommitted edit — offline-client spec §10.6's <b>rebase for display</b>,
 * and the display half of ADR 0006 phase 5.
 *
 * <p>§10.6: <i>"Local pending edits are rebased over the shadow for display via {@code Merger}, exactly as an
 * {@code update} would, but nothing is committed or persisted."</i> That is this class, and the rebase runs on
 * {@link Project#copy() a copy}, so the caller's project is never touched — the same discipline
 * {@code ConflictSurface.preview} uses for §8.5.
 *
 * <h2>An abort is the finding, not the failure</h2>
 * The merge runs under {@link AbortOnHardConflictPolicy}, and the inversion is the point. On the update path an abort
 * means <i>stop, a human must resolve this</i>. Here nothing is being applied, so an abort means <b>this peer's edit
 * is going to collide with yours, and you can know before they commit</b> — which is the one thing speculation can
 * tell a user that presence cannot. Presence says ana is on this element; this says ana's change and yours cannot
 * both stand.
 *
 * <p>That is why the policy is abort rather than one of the resolving policies. A resolving policy would quietly
 * pick a winner and produce a clean-looking preview of a decision nobody made, which is the worst of the available
 * outputs: it would hide exactly the collision the user needs.
 *
 * <h2>What a tree editor can do with this</h2>
 * {@link #touchedElements()} are the rows to decorate and {@link #summary(OperationRenderer)} is the text to put on
 * them, so a tree/form editor — which is what the workbench has — can show <i>who</i> is mid-edit, <i>what</i> they
 * are changing, and <i>whether it collides</i>, without rendering a foreign model state at all.
 *
 * <p>{@link #preview()} is the rebased state itself, and it is deliberately an {@link Optional}: a renderer that can
 * paint a speculative model has it on {@link Outcome#CLEAN}, and on {@link Outcome#COLLIDES} there is nothing to
 * hand it — {@code Merger} leaves the workspace untouched on abort, so no rebased state exists. Saying so with an
 * empty {@code Optional} is better than handing back the un-rebased project, which would render as a preview in
 * which the peer's edit had silently vanished.
 */
public record SpeculativeView(String origin, Outcome outcome, Optional<Project> preview,
                              List<AbstractOperation> speculation, List<ModelElementId> touchedElements,
                              List<Decision> collisions) {

    /** What the rebase found. */
    public enum Outcome {

        /** This peer has no live speculation — nothing to show. */
        NONE,

        /** The peer's edit rebases cleanly over the local pending edits; {@link #preview()} holds the result. */
        CLEAN,

        /**
         * The peer's edit and the local pending edits cannot both stand. {@link #collisions()} says which operations
         * are at odds. Advisory: nothing has happened yet, and the peer may still abandon.
         */
        COLLIDES
    }

    public SpeculativeView(String origin, Outcome outcome, Optional<Project> preview,
                           List<AbstractOperation> speculation, List<ModelElementId> touchedElements,
                           List<Decision> collisions) {
        this.origin = Objects.requireNonNull(origin, "origin");
        this.outcome = Objects.requireNonNull(outcome, "outcome");
        this.preview = Objects.requireNonNull(preview, "preview");
        this.speculation = List.copyOf(speculation);
        this.touchedElements = List.copyOf(touchedElements);
        this.collisions = List.copyOf(collisions);
    }

    /** The view when a peer has nothing in flight. */
    public static SpeculativeView none(String origin) {
        return new SpeculativeView(origin, Outcome.NONE, Optional.empty(), List.of(), List.of(), List.of());
    }

    /**
     * Rebase {@code localPending} over {@code origin}'s {@code speculation} for display.
     *
     * @param current       the project as it stands locally — copied, never mutated
     * @param localPending  this user's own uncommitted operations, the local side of the merge
     * @param speculation   the peer's uncommitted operations, the incoming side — as an {@code update} would see them
     */
    public static SpeculativeView of(String origin, Project current, List<AbstractOperation> localPending,
                                     List<AbstractOperation> speculation) {
        Objects.requireNonNull(origin, "origin");
        Objects.requireNonNull(current, "current");
        Objects.requireNonNull(localPending, "localPending");
        Objects.requireNonNull(speculation, "speculation");
        if (speculation.isEmpty()) {
            return none(origin);
        }
        List<ModelElementId> touched = touchedBy(speculation);
        // The overlay is the whole safety story: Merger rewinds the workspace by the local ops, applies the incoming
        // span, and re-records the local ones. Run on `current` that would be an edit; run over it, it is a preview. An
        // overlay and not a copy, because a live model's copy is neutral and no longer knows its metamodel's facts.
        OverlayProject view = new OverlayProject(current);
        MergeResult result = new Merger().merge(view, localPending, speculation, new AbortOnHardConflictPolicy());
        if (result.isAborted()) {
            return new SpeculativeView(origin, Outcome.COLLIDES, Optional.empty(), speculation, touched,
                    result.decisions());
        }
        return new SpeculativeView(origin, Outcome.CLEAN, Optional.of(view.copy()), speculation, touched, List.of());
    }

    /** Whether there is anything to show at all. */
    public boolean isEmpty() {
        return outcome == Outcome.NONE;
    }

    /** Whether this peer's in-flight edit collides with the local pending edits. */
    public boolean collides() {
        return outcome == Outcome.COLLIDES;
    }

    /** Whether {@code element} is one of the elements this peer's edit touches — the per-row decoration test. */
    public boolean touches(ModelElementId element) {
        return touchedElements.contains(Objects.requireNonNull(element, "element"));
    }

    /** Each speculative operation as a human label, in the order the peer recorded them. */
    public List<String> describe(OperationRenderer renderer) {
        Objects.requireNonNull(renderer, "renderer");
        List<String> labels = new ArrayList<>();
        for (AbstractOperation op : speculation) {
            labels.add(renderer.label(op));
        }
        return List.copyOf(labels);
    }

    /**
     * One line for a tree row or a tooltip: who, what, and whether it collides.
     *
     * <p>Phrased in the present progressive on purpose — "ana is editing", not "ana edited". Nothing here has
     * happened: the peer may abandon, and the words a user reads should not imply a change they could go and look
     * for. The collision is marked in the same line rather than relegated to a tooltip, because it is the part that
     * changes what the user does next.
     */
    public String summary(OperationRenderer renderer) {
        if (isEmpty()) {
            return "";
        }
        String what = String.join("; ", describe(renderer));
        return collides()
                ? origin + " is editing (collides with your changes): " + what
                : origin + " is editing: " + what;
    }

    /** The distinct elements a span of operations involves, in first-seen order. */
    private static List<ModelElementId> touchedBy(List<AbstractOperation> ops) {
        Set<ModelElementId> touched = new LinkedHashSet<>();
        for (AbstractOperation op : ops) {
            // involvedModelElements covers an operation's whole footprint -- a CreateDeleteOperation's created
            // elements, a reference op's other end -- where modelElementId() alone names only the operation's
            // subject. A row that is affected and undecorated is the failure a decoration exists to avoid.
            touched.addAll(op.involvedModelElements());
        }
        return List.copyOf(touched);
    }
}
