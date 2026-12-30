package com.humanfactor.emf.repository.clientkit.emf.workspace;

import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.client.ConflictPreview;
import com.humanfactor.emf.repository.client.SynchronizationController;
import com.humanfactor.emf.repository.client.SyncResults.CommitResult;
import com.humanfactor.emf.repository.client.SyncResults.SyncResult;
import com.humanfactor.emf.repository.client.SyncResults.UpdateResult;
import com.humanfactor.emf.repository.client.ChangeRecorder;
import com.humanfactor.emf.repository.merge.HeadlessMergePolicy;
import com.humanfactor.emf.repository.merge.MergeResult;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.FeatureTouch;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.Supplier;

/**
 * A {@link SynchronizationController} whose incoming-applying operations are bracketed by a
 * {@link NotificationChangeRecorder}'s {@code suspend}/{@code resume} — the fix for the single most dangerous
 * manual step in the EMF binding (golden-paths design note §Option 2).
 *
 * <p><b>The footgun.</b> With a live write-through {@code EmfProject}, an {@code update()} / {@code resolve()} /
 * {@code sync()} <em>applies</em> an incoming operation span straight onto the EMF model. Every such mutation fires
 * an EMF notification — and if the notification recorder is still listening, it re-records those applied ops as
 * fresh local edits, so the incoming span echoes back into the pending log and the next commit re-sends it. The
 * recorder must therefore be suspended for the duration of any apply. It is invisible in the type system, and it is
 * the first thing every EMF integrator hits.
 *
 * <p>This wrapper makes the discipline structural: it installs the recorder on construction and routes every
 * incoming-applying verb through {@link #suspended(Supplier)}, so a caller cannot forget. {@link #commit(LogMessage)}
 * is <em>not</em> bracketed — a commit reads the pending log and sends it upward, applying nothing locally, so the
 * recorder must stay live to capture any concurrent edit. Reusable on its own for any write-through EMF consumer;
 * {@link EmfWorkspaceProject} composes it.
 *
 * <h2>Why {@code sync} suspends across its own commit, which looks like a contradiction and is not</h2>
 * It was read as one: {@code commit} keeps the recorder live to catch a concurrent edit, and {@code sync}
 * contains a commit and suspends across it. The resolution is that <b>neither path actually keeps such an
 * edit</b>. {@code SynchronizationController.doCommit} snapshots the pending log, sends it, and then calls
 * {@code clearPending()}, which clears the whole log rather than only what was committed — so an edit recorded
 * during a commit is recorded and then wiped a few lines later. Suspending across sync's commit loses exactly
 * the same edit; it does not lose a different or larger one.
 *
 * <p>So this asymmetry is left standing rather than "fixed". Making sync's commit live would have converted a
 * drop that is now counted ({@link #droppedDuringApplies()}) into one that is not, and called it an improvement.
 * The real defect is the scope of {@code clearPending}, and it is not in this class.
 *
 * <h2>What suspension still costs, now that it is measurable</h2>
 * Suspension is blanket: everything the recorder would have recorded in the window is discarded, not only the
 * span being applied. A mutation from anywhere else during an apply — an {@code ItemProvider} maintaining a
 * derived feature from {@code notifyChanged}, the failure EMFStore is known for — is lost with it, silently.
 * {@link #droppedDuringApplies()} and {@link #onApplyWindow(LongConsumer)} do not fix that; they make it
 * visible, which is the prerequisite for deciding whether it is worth fixing and how.
 *
 * <h2>Attribution: telling the applied span apart from a reaction to it</h2>
 * A window's drop count on its own cannot say whether anything <em>extra</em> happened, because the span itself is
 * most of what is dropped. So each window is reconciled: the controller
 * {@linkplain SynchronizationController#onApplying announces} the span it is about to apply, the recorder
 * {@linkplain ChangeRecorder#onDropped hands over} every operation it discards, and at the window's end any dropped
 * operation touching <b>no element the span announced</b> is reported through {@link #onUnattributed(Consumer)}.
 * That is a reaction — something mutated the model in response to the apply's notifications — and it is exactly the
 * edit that suspension loses.
 *
 * <p><b>The matching is by feature.</b> Each operation reports every place it writes through
 * {@link AbstractOperation#involvedFeatures()}, as an element together with a feature name where it can name one,
 * and a window is clean when the span accounts for every place its drops wrote. This used to be element-level, and
 * the gap that closed is the obvious one: a reaction writing a <em>different feature of an element the span did
 * touch</em> — retitling in response to a rename — was indistinguishable from the span's own echo and went
 * unreported.
 *
 * <p>What remains coarse is coarse because the model is. An operation that writes an element wholesale — a create, a
 * delete, the far end of a containment link — cannot name a feature, and reports the whole element. A span holding
 * such a write accounts for any later write to that element in the same window, because it genuinely did write all
 * of it. That is a real remaining blind spot and an honest one: the alternative is to invent a feature name, and a
 * precise-looking answer that is wrong costs more than a wildcard that admits what it does not know.
 *
 * <p><b>Nothing throws.</b> The reaction is discovered mid-apply, and {@code applyRaw} has no rollback: raising from
 * the sink would tear the workspace halfway through an incoming span to report a problem in someone else's listener.
 * The window completes and the report follows it.
 *
 * <p><b>An unannounced window opts out.</b> {@link #suspended(Supplier)} is public and does not require that its
 * operation apply a span — a caller may suspend by hand for something the controller never announces. Such a window
 * has no expectation to reconcile against, so it is not reported (flagging everything would be loud and wrong) and
 * is instead counted by {@link #unannouncedWindows()}, so a silent detector can be told apart from an idle one.
 */
public final class RecorderManagedController {

    private final ChangeRecorder recorder;
    private final SynchronizationController controller;
    private volatile LongConsumer applyWindowObserver; // null ⇒ drops are counted and not reported
    private volatile Consumer<List<AbstractOperation>> unattributedObserver;

    // ---- per-window reconciliation state ----------------------------------------------------------------------
    // Not synchronized, and deliberately so: a window is opened, filled and closed on the thread that called the
    // verb, and the recorder's sink fires inside the apply on that same thread. A ProjectSpace is a single-threaded
    // working copy; concurrent verbs on one space are already unsupported below this class.
    private final Set<FeatureTouch> announced = new LinkedHashSet<>();
    private final List<AbstractOperation> droppedInWindow = new ArrayList<>();
    private int windowDepth; // only the outermost window resets and reconciles — suspend() nests, so must this
    private boolean announcedInWindow;
    private long unattributed;
    private long unannouncedWindows;

    /**
     * Installs {@code recorder} on the controller's {@link ProjectSpace} and takes ownership of bracketing its
     * lifecycle. Construct this <em>after</em> the write-through resource is populated from the checkout, so the
     * initial population is not mistaken for local edits.
     */
    public RecorderManagedController(ChangeRecorder recorder, SynchronizationController controller) {
        this.recorder = recorder;
        this.controller = controller;
        recorder.install(controller.projectSpace());
        // The announcement is a hook, not a bracket. Bracketing the applying phase would put this class back inside
        // sync's commit — the shape rejected above — whereas an announcement only tells an already-open window what
        // it is expecting, and changes no suspension timing at all.
        controller.onApplying(this::announce);
        recorder.onDropped(this::dropped);
    }

    /** Records what an about-to-be-applied span touches, as the window's expectation. */
    private void announce(List<AbstractOperation> span) {
        if (windowDepth == 0) {
            return; // applied outside any bracket: not this class's window, and nothing is being dropped
        }
        announcedInWindow = true;
        for (AbstractOperation op : span) {
            announced.addAll(op.involvedFeatures());
        }
    }

    /** Collects one discarded operation for the open window; outside a window there is nothing to reconcile to. */
    private void dropped(AbstractOperation op) {
        if (windowDepth > 0) {
            droppedInWindow.add(op);
        }
    }

    /** The wrapped controller — the SPI seam for callers that need the raw sync engine. */
    public SynchronizationController controller() {
        return controller;
    }

    /** The recorder whose lifecycle this wrapper manages. */
    public ChangeRecorder recorder() {
        return recorder;
    }

    /**
     * Operations this wrapper's recorder has discarded while suspended, over its lifetime.
     *
     * <p>Not a defect count — most of it is the applied span being correctly ignored, which is the point of
     * suspending. It is the measurement that says whether anything is being dropped <em>beyond</em> the span.
     */
    public long droppedDuringApplies() {
        return recorder.droppedWhileSuspended();
    }

    /**
     * Called at the end of each apply window with the number of operations dropped in it; null clears it.
     *
     * <p>Per window rather than cumulative because that is the granularity a reader can act on: a window whose
     * drop count exceeds the span it applied is the shape worth investigating, and a lifetime total cannot show
     * which one it was. Deciding soundly whether a given drop was the span or a reaction to it needs
     * operation-level attribution, which this deliberately does not attempt.
     */
    public RecorderManagedController onApplyWindow(LongConsumer observer) {
        this.applyWindowObserver = observer;
        return this;
    }

    /**
     * Called at the end of each apply window that dropped operations the applied span cannot account for; null
     * clears it. The list is never empty, and a window that reconciles cleanly does not call it at all.
     *
     * <p>These are edits made <em>in reaction to</em> the apply — the classic case being an {@code ItemProvider}
     * that mutates the model from {@code notifyChanged} — and they are lost: the recorder was suspended when they
     * arrived, so they are in the model and not in the pending log, and the next commit will not carry them. The
     * report is a developer-facing diagnostic; a caller that wants a hard failure can throw from the observer,
     * which runs after the window has closed and the model is whole.
     *
     * <p>Reported per window rather than accumulated because the span is what gives them meaning: which operations
     * were unattributed is only answerable against the announcement they were reconciled to.
     */
    public RecorderManagedController onUnattributed(Consumer<List<AbstractOperation>> observer) {
        this.unattributedObserver = observer;
        return this;
    }

    /**
     * Operations dropped over this wrapper's lifetime that no applied span accounted for — the count behind
     * {@link #onUnattributed(Consumer)}, for a caller that wants the number without the listener.
     */
    public long unattributedDrops() {
        return unattributed;
    }

    /**
     * Windows that closed without any span being announced, and so were not reconciled.
     *
     * <p>Zero on a wrapper used only through its named verbs. A non-zero count means somebody suspended by hand
     * around work the controller did not announce, and that whatever was dropped in those windows was neither
     * attributed nor reported — the difference between a detector that found nothing and one that never looked.
     */
    public long unannouncedWindows() {
        return unannouncedWindows;
    }

    /** Optimistic commit — <em>not</em> suspended: it applies nothing locally, so the recorder stays live. */
    public CommitResult commit(LogMessage log) {
        return controller.commit(log);
    }

    /** Update under a policy, recorder suspended around the apply. */
    public UpdateResult update(HeadlessMergePolicy policy) {
        return suspended(() -> controller.update(policy));
    }

    /** Update against a fast-forwardable head, recorder suspended around the apply. */
    public UpdateResult update() {
        return suspended(controller::update);
    }

    /** Resolve the divergence under a policy, recorder suspended around the apply. */
    public MergeResult resolve(HeadlessMergePolicy policy) {
        return suspended(() -> controller.resolve(policy));
    }

    /** What an update would conflict over, and the head's state, without applying anything. */
    public ConflictPreview previewConflicts() {
        return suspended(controller::previewConflicts);
    }

    /** Locked update-then-commit (abort on hard conflict), recorder suspended around the update's apply. */
    public SyncResult sync(LogMessage log) {
        return suspended(() -> controller.sync(log));
    }

    /** Locked update-then-commit under a merge policy, recorder suspended around the merge's apply. */
    public SyncResult sync(LogMessage log, HeadlessMergePolicy policy) {
        return suspended(() -> controller.sync(log, policy));
    }

    /**
     * Discards every pending operation and returns the working copy to its base version, recorder suspended.
     *
     * <p>Bracketed for the same reason the incoming-applying verbs are, and it was the one verb of that shape not
     * on this wrapper: {@link ProjectSpace#revert()} applies the <em>reverses</em> of the pending log straight onto
     * the write-through model, so an unbracketed revert has the recorder record every undo as a fresh local edit.
     *
     * <p>The damage is not where it first appears to be. The recordings do <em>not</em> survive as a pending log
     * describing the undo — revert clears the log after unwinding, so they are wiped with the originals and the log
     * ends empty either way. What an unbracketed revert produces is everything that happens on the way there: each
     * recorded reverse fires the space's change listeners, telling every observer the user just made a local edit
     * during the one verb that exists to leave them with none, and each is appended to the durable pending log
     * before the clear — so a crash mid-revert recovers a log holding an operation together with its own reverse.
     *
     * <p>What the window expects is therefore the pending log itself, announced before the unwind begins. The
     * reverses touch exactly the elements their originals did, so the same element-level reconciliation applies,
     * and a listener reacting to the undo notifications is reported like any other reaction.
     */
    public void revert() {
        ProjectSpace space = controller.projectSpace();
        List<AbstractOperation> pending = List.copyOf(space.pendingOperations());
        suspended(() -> {
            announce(pending); // announced inside the window, before the reverses start firing notifications
            space.revert();
            return null;
        });
    }

    private Runnable windowClosing; // null ⇒ nothing to do before recording resumes

    /** Runs {@code step} at the end of the outermost window, applied or failed, while recording is still suspended. */
    void onWindowClosing(Runnable step) {
        this.windowClosing = step;
    }

    private <T> Supplier<T> thenClosing(Supplier<T> op) {
        return () -> {
            try {
                return op.get();
            } finally {
                if (windowDepth == 1 && windowClosing != null) {
                    windowClosing.run();
                }
            }
        };
    }

    boolean isInWindow() {
        return windowDepth > 0;
    }

    /**
     * Run {@code work} with the recorder suspended, resuming it even if {@code work} throws. Exposed for callers that
     * apply an incoming span through a path this wrapper does not name.
     *
     * <p>Nesting is honoured: an inner call joins the outer window rather than closing it, so reconciliation
     * happens once, against everything the whole bracket announced. The alternative — an inner {@code finally}
     * reporting on a fraction of the window — is the same defect that made {@code suspend()} a counter.
     */
    public <T> T suspended(Supplier<T> work) {
        Supplier<T> op = thenClosing(work);
        long before = recorder.droppedWhileSuspended();
        if (windowDepth == 0) {
            announced.clear();
            droppedInWindow.clear();
            announcedInWindow = false;
        }
        windowDepth++;
        recorder.suspend();
        try {
            return op.get();
        } finally {
            recorder.resume();
            windowDepth--;
            if (windowDepth == 0) {
                reconcile();
            }
            LongConsumer observer = applyWindowObserver;
            if (observer != null) {
                observer.accept(recorder.droppedWhileSuspended() - before);
            }
        }
    }

    /** Closes the outermost window: reports whatever the announced span cannot account for. */
    private void reconcile() {
        if (!announcedInWindow) {
            unannouncedWindows++;
            return;
        }
        List<AbstractOperation> orphans = new ArrayList<>();
        for (AbstractOperation op : droppedInWindow) {
            Set<FeatureTouch> observed = op.involvedFeatures();
            // An operation writing nowhere it can name is unattributable in either direction, so it is not claimed
            // as a reaction: this detector reports only what it can show the span did not write.
            if (!observed.isEmpty() && !accountedFor(observed)) {
                orphans.add(op);
            }
        }
        if (orphans.isEmpty()) {
            return;
        }
        unattributed += orphans.size();
        Consumer<List<AbstractOperation>> observer = unattributedObserver;
        if (observer != null) {
            observer.accept(List.copyOf(orphans));
        }
    }

    /**
     * Whether the announced span accounts for every place {@code observed} wrote.
     *
     * <p>Every place, not merely one: an operation is a reaction unless the span explains all of it. The direction
     * of {@link FeatureTouch#covers} is the load-bearing detail — the <em>expectation</em> covers the
     * <em>observation</em>, so a span that writes an element wholesale (a create) accounts for a later write to any
     * feature of it, while a span that writes one named feature does not account for a write to the whole element.
     */
    private boolean accountedFor(Set<FeatureTouch> observed) {
        for (FeatureTouch wrote : observed) {
            boolean explained = false;
            for (FeatureTouch expected : announced) {
                if (expected.covers(wrote)) {
                    explained = true;
                    break;
                }
            }
            if (!explained) {
                return false;
            }
        }
        return true;
    }
}
