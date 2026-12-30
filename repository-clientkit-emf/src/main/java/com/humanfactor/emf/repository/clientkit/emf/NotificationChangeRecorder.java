package com.humanfactor.emf.repository.clientkit.emf;

import com.humanfactor.emf.repository.client.ChangeRecorder;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.operation.AbstractOperation;

import org.eclipse.emf.common.notify.Notification;
import org.eclipse.emf.ecore.util.EContentAdapter;
import org.eclipse.emf.ecore.xmi.XMIResource;

import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * EMF-notification-driven {@link ChangeRecorder} (spec §5.2, §5.4). Instead of an
 * explicit editing API, it observes a live EMF model through an {@link EContentAdapter}
 * and translates each EMF {@link Notification} into the corresponding operation —
 * producing the <b>same</b> operations that {@code ApiChangeRecorder} produces by hand.
 *
 * <p>Command boundaries for composites can be opened/closed manually via
 * {@link #beginComposite()} / {@link #endComposite()}; {@link CommandStackChangeRecorder}
 * wires them automatically from an EMF command stack so each command becomes one composite.
 */
public final class NotificationChangeRecorder implements ChangeRecorder {

    private final XMIResource resource;
    private final NotificationTranslator translator;
    private Supplier<ProjectSpace> projectSpace;
    private EContentAdapter adapter;
    private Consumer<AbstractOperation> sink; // null ⇒ append straight to the pending list
    /** Nesting depth, not a flag: an inner resume must not un-suspend an outer apply. */
    private int suspendDepth;
    private long droppedWhileSuspended;
    private Consumer<AbstractOperation> droppedSink; // null ⇒ dropped operations are counted and not kept

    public NotificationChangeRecorder(XMIResource resource) {
        this.resource = resource;
        this.translator = new NotificationTranslator(EmfElementIds.forResource(resource), resource);
    }

    /** Told when the space moved its base under the pending edits; see {@link ProjectSpace#addBaseMovedListener}. */
    private final Runnable baseMoved = () -> {
        if (this.ownWorkDropped != null && !isSuspended()) {
            this.ownWorkDropped.run(); // the same discard a dropped notification of the space's own work triggers
        }
    };
    private ProjectSpace listeningTo;

    @Override
    public void install(Supplier<ProjectSpace> projectSpace) {
        this.projectSpace = projectSpace;
        translator.startFrom(resource);
        ProjectSpace space = projectSpace.get();
        if (space != null) {
            space.addBaseMovedListener(baseMoved);
            listeningTo = space;
        }
        this.adapter = new EContentAdapter() {
            @Override
            public void notifyChanged(Notification notification) {
                super.notifyChanged(notification); // keep the content adapter attached to new content
                // A transient feature, such as a derived value, isn't stored, so a change to it is no operation.
                if (!notification.isTouch() && !(notification.getFeature() instanceof org.eclipse.emf.ecore.EStructuralFeature f
                        && f.isTransient())) {
                    translator.translate(notification, NotificationChangeRecorder.this::record);
                }
            }
        };
        resource.eAdapters().add(adapter);
    }

    @Override
    public void uninstall() {
        if (listeningTo != null) {
            listeningTo.removeBaseMovedListener(baseMoved);
            listeningTo = null;
        }
        if (adapter != null) {
            resource.eAdapters().remove(adapter);
            adapter = null;
        }
    }

    /**
     * Redirects translated operations to a custom {@code sink} instead of the pending list.
     * Used by {@link CommandStackChangeRecorder} to buffer one command's operations before
     * grouping them; pass {@code null} to restore the default (append to the pending list).
     */
    void setSink(Consumer<AbstractOperation> sink) {
        this.sink = sink;
    }

    /** Told that an undo of {@code edit} got the model back and recorded nothing. */
    void undone(AbstractOperation edit) {
        translator.putBack(edit.involvedModelElements(), resource);
    }

    /**
     * Stops recording the operations this recorder translates until {@link #resume()}. This is how a
     * synchronizing client applies <em>incoming remote</em> changes to its live EMF model without
     * echoing them straight back as new local edits: the {@code SynchronizationController.update()}
     * mutates the model (firing EMF notifications), but while suspended those notifications are
     * dropped instead of appended to the pending change set.
     *
     * <p>Counted rather than flagged. It was a boolean, and the javadoc claimed that made it safe to nest —
     * which is exactly backwards: a boolean is safe to set <em>twice</em>, and a nested bracket's inner
     * {@code finally} would clear it while the outer apply was still running, silently re-enabling the echo
     * the bracket exists to prevent.
     */
    @Override
    public void suspend() {
        suspendDepth++;
    }

    /** Ends one {@link #suspend()}; recording resumes when the outermost is ended. Never goes below zero. */
    @Override
    public void resume() {
        if (suspendDepth > 0) {
            suspendDepth--;
        }
    }

    @Override
    public boolean isSuspended() {
        return suspendDepth > 0;
    }

    @Override
    public long droppedWhileSuspended() {
        return droppedWhileSuspended;
    }

    /**
     * Receives every operation dropped while suspended, for a caller that wants to look at them rather than
     * only count them; null clears it.
     *
     * <p>The sink runs inside the apply, so it must not mutate the model — that would be the very hazard this
     * exists to measure, committed by the instrument measuring it.
     */
    @Override
    public void onDropped(Consumer<AbstractOperation> sink) {
        this.droppedSink = sink;
    }

    @Override
    public void beginComposite() {
        projectSpace.get().beginComposite();
    }

    @Override
    public void endComposite() {
        projectSpace.get().endComposite();
    }

    // ---- recording -------------------------------------------------------------

    /** Told each time the space's own work is dropped; package-private, for the command recorder's undo history. */
    private Runnable ownWorkDropped;

    void onOwnWorkDropped(Runnable hook) {
        this.ownWorkDropped = hook;
    }

    private void record(AbstractOperation operation) {
        boolean ownWork = !isSuspended() && isTheSpacesOwnWork();
        if (ownWork && ownWorkDropped != null) {
            ownWorkDropped.run();
        }
        if (isSuspended() || ownWork) {
            // Applying an incoming remote update — don't re-record it as a local edit. Counted on the way out,
            // because "dropped" and "was never going to be recorded" are different facts and only one of them
            // used to be observable.
            droppedWhileSuspended++;
            if (droppedSink != null) {
                droppedSink.accept(operation);
            }
            return;
        }
        if (sink != null) {
            sink.accept(operation);
        } else {
            ProjectSpace space = projectSpace.get();
            if (recordsOverACopy(space)) {
                // A copy may be stale: refuse an edit that does not fit the project rather than overwrite what it
                // holds. Thrown to whoever made the edit; nothing is applied or recorded. See StaleEditException.
                StaleEditException stale = StaleEdits.check(operation, space.project(), StaleEdits.of(resource));
                if (stale != null) {
                    throw stale;
                }
                operation.apply(space.project());
            } else {
                EmfProject.observeWriteThrough(space, operation); // the model already holds it; the index may not
            }
            space.record(operation);
        }
    }

    /**
     * Whether this recorder's model is a <b>copy</b> of {@code space}'s project, so that each recorded edit must also
     * be applied to that project. Decided from the space, never configured.
     *
     * <h2>Why recording alone is wrong for a copy</h2>
     * {@link ProjectSpace#record} appends to the pending list and, by its contract, expects the caller to have
     * applied the operation to the space's project already, so that the project stays "base plus pending". That
     * contract is what {@link EmfModelMapper#addEmptyModel} follows: apply, then record. A write-through
     * {@link EmfProject} satisfies it for free, because there the EMF model <em>is</em> the project. Anything else
     * the recorder watches is a copy: an editor that materialized the project into a resource of its own. Recording
     * alone left that space's project at its old content while the pending list carried the edit. A commit then
     * advanced the space to the new version with the old content, and anything rebuilt from it showed the edit
     * undone. Reported as a drag-and-drop reorder of the Gutenberg Library's writers: committed correctly, checked
     * out correctly elsewhere, and reverted in the author's own editor.
     *
     * <h2>Why it is decided here and not by the caller</h2>
     * It was first an opt-in, {@code appliesToTheSpace()}, set by the workbench's two editors. A third place that
     * records over a copy, the SDK's {@code VellumEmfEditingSession}, did not set it and had the same defect, and
     * nothing failed: the opt-in compiled and ran either way. Whether the model is the project is a fact about the
     * two objects, answerable by identity ({@link EmfProject#isBackedBy}), so no integrator is asked to know it.
     * Asked at each record rather than at install, because the supplier may hand back a different space later
     * (a checkout replaces it) and the answer belongs to the space the edit lands in.
     */
    boolean recordsOverACopy(ProjectSpace space) {
        return !EmfProject.writesThrough(space, resource);
    }

    /**
     * Whether this change is the space's own model work (an applied update, a merge, a revert) arriving on a live
     * model this recorder watches: dropped as if suspended. See {@link ProjectSpace#isInModelWork}, and why a
     * recorder over a copy never asks.
     */
    private boolean isTheSpacesOwnWork() {
        if (projectSpace == null) {
            return false; // a recorder with a sink and no space: nothing to ask
        }
        ProjectSpace space = projectSpace.get();
        return space != null && space.isInModelWork() && !recordsOverACopy(space);
    }
}
