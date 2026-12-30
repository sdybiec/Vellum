package com.humanfactor.emf.repository.clientkit.emf;

import com.humanfactor.emf.repository.client.ChangeRecorder;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;

import com.humanfactor.emf.repository.clientkit.emf.CommandObserver.Kind;

import org.eclipse.emf.common.command.Command;
import org.eclipse.emf.common.command.CommandStack;
import org.eclipse.emf.common.command.CommandStackListener;
import org.eclipse.emf.ecore.xmi.XMIResource;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EventObject;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Automatic composite grouping driven by the EMF command stack (spec §5.2, §5.4).
 *
 * <p>Wraps a {@link NotificationChangeRecorder} and registers as a {@link CommandStackListener}
 * on an EMF {@link CommandStack}. The operations translated from the notifications a command
 * fires while it executes are buffered; when the command stack signals a boundary —
 * {@link #commandStackChanged}, raised after each execute/undo/redo — the buffered operations
 * are flushed to the project space as a single {@link CompositeOperation}. One user command
 * therefore becomes one atomic operation for conflict detection and merging, with no manual
 * {@code beginComposite}/{@code endComposite} bookkeeping. A command that produced exactly one
 * operation is recorded as-is, so trivial edits are not wrapped in a singleton composite.
 *
 * <p>This is the notification recorder's intended production wiring: editors that mutate the
 * model through {@code EditingDomain} commands get correctly-scoped composites for free. Edits
 * made outside a command (direct {@code eSet}) are still recorded, and flush at the next
 * command boundary or on {@link #uninstall()}.
 *
 * <h2>Why the constructor demands a VellumCommandStack</h2>
 * It used to take any {@link CommandStack} and quietly do less with a plain one, and "less" was not a smaller
 * guarantee — it was a wrong change package, in three ways that no listener can detect from the after-state:
 *
 * <ul>
 *   <li>A command that runs another command through the stack announces a boundary in the middle of the user's
 *       action, so the outer command's first edits are filed under the inner one and the rest are orphaned.</li>
 *   <li>With no start signal, an edit made outside any command is swept into the next command's composite and
 *       labelled with that command's name — a group asserting a command did something it never touched.</li>
 *   <li>A failed command and a flushed stack arrive identically, so a command that failed without changing
 *       anything silently costs the user the undo of the command before it.</li>
 * </ul>
 *
 * <p>The pending change package is not a UI convenience: it is the durable, offline-first artifact that a commit
 * sends, and a composite is the atomic unit conflict detection and merge reason about. A mis-grouped one is a wrong
 * unit of work, recorded silently and synced. Nothing at runtime can tell "this editor only ever runs flat,
 * non-nested, failure-free commands" from "this editor is mis-grouping right now", so the degradation is not merely
 * partial, it is unbounded and undetectable — which is why it is refused rather than accepted.
 *
 * <p>Adopting the stack is what an editor's author does to use Vellum, and it is a small thing where the editing
 * domain is built: {@code ReflectiveModelEditor} constructs one, and a generated EMF editor takes an
 * {@code @generated NOT} on {@code initializeEditingDomain} (the Extended Library sample shows it). An editor that
 * has not is refused at the point it would be bound, with a message saying so — see {@code ModelEditorOpener}.
 * {@link NotificationChangeRecorder} remains available for a caller that has no command stack at all and wants a
 * flat, honestly ungrouped record.
 */
public final class CommandStackChangeRecorder implements ChangeRecorder, CommandStackListener {

    private final NotificationChangeRecorder inner;
    /** The copy (or model) recorded over; its metamodel supplies the defaults the stale-edit check needs. */
    private final XMIResource resource;
    private final VellumCommandStack commandStack;
    private final List<AbstractOperation> commandBuffer; // one for all the models of a project; see Moves
    /**
     * What each undoable command put in the pending log, newest last — the ledger an undo pops from.
     *
     * <p>It mirrors the command stack rather than indexing the log, because undo here is restricted to the top of
     * the stack: a command that is not on top cannot be undone, so a ledger that can only be pushed and popped is
     * the exact shape of what is undoable. An entry's operation is null when its command recorded nothing.
     */
    private final Deque<Entry> undoable = new ArrayDeque<>();
    private final Deque<Entry> redoable = new ArrayDeque<>();
    private Supplier<ProjectSpace> projectSpace;

    /**
     * One command, the single pending entry it produced (null when it recorded nothing), and whether that entry
     * may still be <em>popped</em>.
     *
     * <h2>Why an entry stops being poppable</h2>
     * A pop asks {@link ProjectSpace#dropLastRecorded}, which removes the top of the log only if it {@code equals}
     * the operation handed in. Equality is by value, and while the stack still describes the log that is exactly
     * as strong as identity: the entry's operation <em>is</em> the object on top. Once the log has diverged, it
     * stops being that strong, and {@link UndoAfterDivergence#KEEP_COMPENSATING} is the mode that keeps such
     * entries around — so the flag says which ones came from before the divergence and must never be offered to
     * {@code dropLastRecorded} again.
     *
     * <p>The hazard is not theoretical, and it is not a refused pop — it is an <em>accepted</em> one that removes
     * the wrong operation. Compensating an undo appends the inverse of what it undid, and an inverse is a very
     * likely value-match for an earlier entry: undo a "set subtitle to s" and the log gains "subtitle: s → null",
     * which equals whatever earlier command set subtitle back to null. The next undo would hand its own operation
     * to {@code dropLastRecorded}, match that inverse, and delete the compensation for a different command while
     * leaving its own operation in place — corrupting the log in both directions at once, which is precisely the
     * failure {@code dropLastRecorded}'s guard exists to prevent and cannot detect here.
     */
    private record Entry(Command command, AbstractOperation recorded, boolean poppable) {

        Entry(Command command, AbstractOperation recorded) {
            this(command, recorded, true);
        }

        /** The same entry, no longer eligible for a pop. */
        Entry compensating() {
            return poppable ? new Entry(command, recorded, false) : this;
        }
    }

    public CommandStackChangeRecorder(XMIResource resource, VellumCommandStack commandStack) {
        this.resource = resource;
        this.inner = new NotificationChangeRecorder(resource);
        NotificationTranslator.Moves moves = EmfElementIds.forResource(resource).sharedMoves();
        this.commandBuffer = moves == null ? new ArrayList<>() : moves.buffer();
        this.commandStack = Objects.requireNonNull(commandStack, "commandStack");
        inner.onOwnWorkDropped(this::theSpaceChangedTheModelUnderTheStack);
    }

    // Whether the undo history has been discarded since the last user command began; see the method below.
    private boolean undoDiscardedSinceLastCommand;

    /**
     * The space's own work (an applied update, a merge, a revert) changed the live model this recorder watches, and
     * was dropped rather than recorded (see {@code ProjectSpace#isInModelWork}). It is the case {@link #resume}
     * discards the undo history for, arriving without a suspension, so the history is discarded here too: once per
     * run of such work, not once per operation it applied, which for a large update would flush the stack thousands
     * of times. The next user command re-arms it.
     */
    private void theSpaceChangedTheModelUnderTheStack() {
        if (!undoDiscardedSinceLastCommand) {
            undoDiscardedSinceLastCommand = true;
            discardUndoHistory();
        }
    }

    @Override
    public void install(Supplier<ProjectSpace> projectSpace) {
        this.projectSpace = projectSpace;
        inner.install(projectSpace);
        inner.setSink(commandBuffer::add); // buffer per command instead of appending directly
        commandStack.addCommandStackListener(this);
        commandStack.addCommandObserver(boundary);
    }

    /**
     * Closes the buffer before a command opens it, so edits that no command made are not filed under one.
     *
     * <h2>What the start signal buys, which is the one thing listening cannot</h2>
     * A {@code CommandStackListener} fires only after the fact, so everything sitting in the buffer when a command
     * ends is attributed to it — including edits made before it began. An {@code eSet} typed straight at the model,
     * followed by any command, was recorded as part of that command:
     *
     * <pre>
     *   Composite(Set Subtitle)[title := typed-outside-any-command, subtitle := from the command]
     * </pre>
     *
     * <p>That was a silent mis-grouping until composites carried a label; now it is a composite that states a
     * command did something the command never touched. Flushing here makes the stray edit its own unlabelled entry,
     * which is what it is.
     *
     * <p>This is the signal that cannot be inferred, and the reason the recorder requires a stack that announces
     * it rather than making do with one that does not.
     */
    private final Boundary boundary = new Boundary();

    private final class Boundary implements CommandObserver {

        @Override
        public void commandStarted(Command command, Kind kind) {
            undoDiscardedSinceLastCommand = false; // a user command: the next change made under the stack discards again
            guarded(() -> flush(null)); // whatever is buffered predates this command and belongs to no command
        }

        @Override
        public void commandCompleted(Command command, Kind kind) {
            guarded(() -> completed(command, kind));
        }

        @Override
        public void commandFailed(Command command, Kind kind, Exception failure) {
            guarded(() -> failed(command, kind));
        }

        /** The recorder this boundary belongs to. */
        private CommandStackChangeRecorder recorder() {
            return CommandStackChangeRecorder.this;
        }
    }

    /**
     * The recorder installed on {@code stack}, if one is.
     *
     * <h2>Why the stack is the seam, and not the resource</h2>
     * UI that wants to say what an undo will do — {@code undoOutcome()} — needs the recorder, and what UI holds is
     * an {@code EditingDomain}. Everything else differs between editors: {@code ReflectiveModelEditor} builds its
     * resource through {@code EmfModelMapper} while the generated editor loads a {@code VellumLiveResource}, so a
     * lookup that went via the resource answered for one editor and silently returned "no answer" for the other.
     * The command stack is the one thing both have, both must have (it is mandatory), and it is exactly the object
     * the recorder attached itself to.
     *
     * <p>Empty when nothing is recording, which is a different fact from {@link UndoOutcome#NONE} and must not be
     * read as it: {@code NONE} means "nothing to undo", empty means "no answer available". A UI that conflated
     * them would qualify a label on no evidence.
     */
    public static Optional<CommandStackChangeRecorder> installedOn(VellumCommandStack stack) {
        if (stack == null) {
            return Optional.empty();
        }
        for (CommandObserver observer : stack.commandObservers()) {
            if (observer instanceof Boundary boundary) {
                return Optional.of(boundary.recorder());
            }
        }
        return Optional.empty();
    }

    /**
     * Set by a failure, consumed by the notification that follows it — see {@link #commandStackChanged}.
     *
     * <p>A failed command and a flushed stack reach the listener identically, as
     * {@code getMostRecentCommand() == null}. The bracket has already handled the failure by the time the
     * notification arrives, so this is what stops the listener handling it a second time as a flush.
     */
    private boolean failureEcho;

    /**
     * Delegates to the wrapped notification recorder, which is what makes this recorder bracketable at all.
     *
     * <p>It was not, and the gap was invisible: this class calls itself "the notification recorder's intended
     * production wiring", exposed no suspend, and held its inner recorder privately — so
     * {@code RecorderManagedController}, whose whole purpose is to bracket the apply, could not accept the
     * recorder an EMF editor would actually deploy.
     */
    @Override
    public void suspend() {
        inner.suspend();
    }

    /**
     * Ends one suspension — and when the outermost ends, <b>discards the undo history</b>.
     *
     * <p>A suspension on this recorder means a span was applied to the model from outside: an update, a resolve, a
     * revert. Afterwards the command stack still offers to undo commands recorded before it, and those commands'
     * operations are no longer the last thing in the pending log — an incoming span is. Undo is a pop here, and a
     * pop is only meaningful at the top, so an update that lands under the stack is exactly the case where undo
     * must stop being offered rather than quietly pop the wrong entry.
     *
     * <p>Clearing rather than reconciling is the decision: an editor that lets a user undo across an update is
     * offering to unwind an edit whose base has moved, which is a merge dressed up as an undo.
     */
    @Override
    public void resume() {
        inner.resume();
        if (!inner.isSuspended()) {
            discardUndoHistory();
        }
    }

    /**
     * Forgets every recorded command and empties the stack, so nothing can be undone across the boundary.
     *
     * <p>{@code CommandStack.flush()} is what makes it visible to the user: the workbench's Undo action greys out
     * because the stack says there is nothing to undo, rather than staying enabled and failing later.
     */
    public void discardUndoHistory() {
        undoable.clear();
        redoable.clear();
        commandStack.flush();
    }

    @Override
    public boolean isSuspended() {
        return inner.isSuspended();
    }

    @Override
    public long droppedWhileSuspended() {
        return inner.droppedWhileSuspended();
    }

    @Override
    public void onDropped(java.util.function.Consumer<AbstractOperation> sink) {
        inner.onDropped(sink);
    }

    @Override
    public void uninstall() {
        commandStack.removeCommandStackListener(this);
        commandStack.removeCommandObserver(boundary);
        flush(null); // emit any trailing non-command edits
        inner.setSink(null);
        inner.uninstall();
    }

    /**
     * The one stack event that is not a command: the stack being flushed.
     *
     * <h2>Why recording moved off this seam</h2>
     * This used to do all of it — decode {@code getMostRecentCommand()} and the stack's pointers into "execute",
     * "undo", "redo" or "flushed", then record accordingly. The stack now announces each of those directly, so the
     * decode was inference standing in for a fact that was available. Two seams described the same event and had
     * to agree; now each owns what only it can see. {@code flush()} opens no bracket and announces nothing, so it
     * stays here, and it is all that stays.
     *
     * <p>EMFStore reached the same division: {@code AutoOperationWrapper} listens to {@code ESCommandObserver} and
     * not to {@code CommandStackListener} at all. Its {@code EMFStoreBasicCommandStack} brackets the super call
     * exactly as {@link VellumCommandStack} does — start before, completed after — which means its completion also
     * lands after EMF's own {@code notifyListeners}. That ordering was the objection to moving; it only bites while
     * the listener is still deciding something, and once it is not, it does not bite at all.
     *
     * <h2>Two places this deliberately does not copy EMFStore</h2>
     * Its {@code undo()} and {@code redo()} announce the start with {@code mostRecentCommand}, which is the
     * <em>previously</em> executed or undone command rather than the one about to run — right after an execute,
     * wrong for a second consecutive undo. {@link VellumCommandStack} announces {@code getUndoCommand()}, captured
     * before the call. And its {@code execute()} announces a start for a command whose {@code canExecute()} is
     * false and then withholds the completion, leaving the bracket open; ours declines to open one at all.
     *
     * <h2>Undo is a pop, not a compensating transaction</h2>
     * Every boundary used to flush the buffer into the log, so an undo appended the inverse operations of the
     * command it was undoing and the log grew {@code [op, inverse]}. That is correct only because the commit path
     * canonizes, and canonization's inverse-annihilation assumes each operation applied exactly as recorded — the
     * assumption that fails for a rebased index-bearing operation.
     *
     * <p>An undo now removes what the command recorded instead. It compares nothing for cancellation; it asks
     * whether the top of the log is the entry that command produced, and drops exactly that. The inverse
     * operations the undo fired are discarded rather than recorded, because they are how the model got back, not
     * something the user did. When the pop cannot be trusted, undo stops being offered — see {@link #undone}.
     */    @Override
    public void commandStackChanged(EventObject event) {
        boolean afterFailure = failureEcho;
        failureEcho = false;
        if (afterFailure || commandStack.getMostRecentCommand() != null) {
            // Inside an execute, undo or redo, or the echo of a failure the bracket has already dealt with. The
            // bracket is authoritative for all of those; this seam is left with the one event that is not a
            // command at all.
            return;
        }
        guarded(this::stackFlushed);
    }

    /**
     * The stack was emptied outright: by {@link #discardUndoHistory}, by a client discarding history, or by EMF
     * itself, which calls {@code flush()} on a failed undo. Nothing is undoable any more.
     *
     * <p>This is the whole of what the listener still does, and it is here rather than on the bracket because it
     * is not a command boundary — no bracket opens or closes for it, so nothing announces it.
     */
    private void stackFlushed() {
        undoable.clear();
        redoable.clear();
        flush(null); // no command produced whatever is still buffered — a direct edit, most likely
    }

    /** Runs a recording step so that a failure is reported rather than thrown at whoever called us. */
    private void guarded(Runnable step) {
        try {
            step.run();
        } catch (RuntimeException failure) {
            recordingFailed(failure);
        }
    }

    /**
     * Reports a failure to record, and keeps it from becoming something worse on its way out.
     *
     * <h2>What escaping from the listener actually does, measured</h2>
     * {@code BasicCommandStack.execute} calls {@code notifyListeners()} from <em>inside</em> the region its own
     * {@code RuntimeException} handler covers — the notify is at bytecode offset 113 and the handler's range is
     * [13, 116). So an exception thrown here does not reach the caller. EMF catches it, logs it through
     * {@code handleError}, sets {@code mostRecentCommand} to null, <b>disposes a command that succeeded</b>, and
     * notifies a second time — and that second notification is indistinguishable from a flushed stack, so this
     * recorder would clear its own undo ledger on the way out. A failure to make an edit durable would be turned
     * into a corrupted history and a disposed command, with the original cause buried in a platform log.
     *
     * <p>So it never escapes. What can realistically fail here is the durable write — a closed project space, a
     * pending log that cannot be appended to — which is precisely the failure an offline-first client must not
     * lose. It is counted and handed to {@link #onRecordingFailure a sink}, mirroring how the notification
     * recorder already reports operations dropped while suspended.
     *
     * <p><b>An unobserved sink is still a silent loss</b>, and that is a real limit rather than a solved problem:
     * counting is the floor, not the answer. A host that can tell the user — the workbench, which owns a
     * diagnostics channel — should install one, and {@link #recordingFailures()} is there so that a host which has
     * not can at least be asked.
     */
    private void recordingFailed(RuntimeException failure) {
        recordingFailures++;
        Consumer<RuntimeException> sink = recordingFailureSink;
        if (sink != null) {
            try {
                sink.accept(failure);
            } catch (RuntimeException reportingFailed) {
                // A sink that throws must not become the thing that escapes, for the reason above.
            }
        }
    }

    /** How many times recording an edit has failed since install; see {@link #onRecordingFailure}. */
    public long recordingFailures() {
        return recordingFailures;
    }

    /**
     * Receives every failure to record an edit, for a host that can surface one; null clears it.
     *
     * <p>The recorder cannot show a dialog and must not throw, so this is the only way a failed durable write
     * becomes visible to anyone. A host that leaves it unset is choosing to lose that news.
     */
    public void onRecordingFailure(Consumer<RuntimeException> sink) {
        this.recordingFailureSink = sink;
    }

    private long recordingFailures;
    private Consumer<RuntimeException> recordingFailureSink; // null ⇒ failures are counted and not reported

    /** A user action finished: one action, one entry, whichever of the three it was. */
    private void completed(Command command, Kind kind) {
        switch (kind) {
            case UNDO -> undone(command);
            case REDO -> {
                if (!redoable.isEmpty() && redoable.peek().command() == command) {
                    redoable.pop();
                }
                undoable.push(new Entry(command, flush(command)));
            }
            case EXECUTE -> {
                redoable.clear(); // a new command makes anything that could have been redone unreachable
                undoable.push(new Entry(command, flush(command)));
            }
            default -> throw new IllegalStateException("unknown command kind: " + kind);
        }
    }

    /**
     * A user action failed. Whatever it changed before throwing is kept, and the ledgers are left alone.
     *
     * <p>EMF does not roll back, so the edits the command managed to make are really in the model and have to be
     * in the log too — a recorder that discarded them would leave the log describing a model that no longer
     * exists. They are recorded on their own, with no label: they are not what the command meant to do, and a
     * composite naming it would assert that they were.
     *
     * <p>The ledgers survive because a failed <em>execute</em> is never pushed — the stack's history is exactly
     * what it was, and the commands undoable before it still are. Clearing here is what used to withdraw an undo
     * the user was entitled to whenever a command failed before changing anything. A failed <em>undo</em> or
     * <em>redo</em> is different: EMF calls {@code flush()} itself on those paths, and the notification that
     * follows lands in {@link #stackFlushed}, which clears them for the right reason.
     */
    private void failed(Command command, Kind kind) {
        failureEcho = true; // the notification that follows is this, not a flush
        flush(null);
    }

    /**
     * What an undo would do to the pending log, decided <em>before</em> it runs.
     *
     * <h2>Why the answer is worth having in advance</h2>
     * An undo has three outcomes and, until now, the user learned which one only afterwards and only by its
     * effects. The workbench's Undo action is enabled by {@code CommandStack.canUndo()}, which knows the stack and
     * nothing about the pending log — so the same click sometimes unwinds an edit, sometimes appends a reversing
     * one, and sometimes additionally throws away every remaining undo. Three different things behind one label is
     * the shape of quiet substitution this codebase declines everywhere else.
     *
     * <p>It is answerable now because {@link VellumCommandStack} announces the start of an undo <em>before</em>
     * {@code super.undo()} runs, carrying the command that is about to be undone. Nothing about the log has moved
     * at that point, so the same facts {@link #undone} will act on are all readable. The stack being mandatory is
     * what makes that dependable rather than best-effort.
     */
    public enum UndoOutcome {

        /** Nothing to undo: the stack is empty, or offers a command this recorder has no entry for. */
        NONE,

        /**
         * The command's entry is on top of the pending log and will be removed — a true undo. The inverse
         * operations the undo fires are discarded, because they are how the model got back rather than an edit.
         */
        POP,

        /**
         * The entry is gone from the log, so it was almost certainly committed, and the undo will record the
         * inverses as a <b>new forward edit</b>. Sound, and not a divergence: redo stays available. This is the
         * ordinary edit-commit-undo cycle.
         */
        COMPENSATE,

        /**
         * The entry is still in the log but no longer on top — something recorded after it — so the stack has
         * stopped describing the log. The undo compensates <em>and</em> the undo history is discarded, because the
         * next pop could not land. The costly outcome, and the one worth warning about before the click.
         */
        COMPENSATE_AND_DISCARD_HISTORY
    }

    /**
     * What happens to the rest of the undo history when the stack stops describing the log.
     *
     * <h2>The situation both modes are answering</h2>
     * An undo finds the command's entry still in the pending log but no longer on top: something was recorded
     * after it, which in practice means an edit that went around the command stack. Compensating <em>this</em>
     * undo is sound either way — the inverse operations are recorded as a new forward edit, and the log still
     * describes the model. The question is only what to do with the entries underneath.
     *
     * <h2>Why the default throws them away</h2>
     * Because the alternative is not free, and the cost lands in the artifact that syncs. Every later undo would
     * also compensate, so a user who undoes five times after a divergence produces five operations and their five
     * inverses in the pending change set. What is supposed to clean that up is canonization at commit, whose
     * inverse-annihilation assumes each operation applied exactly as recorded — the assumption the torture
     * harness already found failing for a rebased index-bearing operation. Discarding keeps that pile from being
     * built: undo stops being offered the moment it can no longer be honoured properly.
     *
     * <h2>Why it is nevertheless a choice</h2>
     * The default is silent about how expensive it is for the user. One stray {@code eSet} from a view, a
     * drag-and-drop handler, a wizard — code the editor's author may not own — and every undo the user had is
     * gone at the next undo. For an application whose edits are small and whose commits are frequent, keeping the
     * history is plainly the better trade, and it is not the recorder's place to decide that for every consumer.
     * So both modes exist, the safe-for-the-history one is the default, and the choice is one call.
     *
     * <p>Neither mode covers the <em>other</em> reason a pop can be refused: the ledger disagreeing with the
     * stack about which command is being undone. That is not a diverged log, it is not knowing what one is
     * looking at, and it discards under both modes.
     */
    public enum UndoAfterDivergence {

        /** Compensate this undo and drop the remaining history. The default; see the enum's javadoc for why. */
        DISCARD_HISTORY,

        /**
         * Keep the history and compensate from here on. Entries that predate the divergence are never popped
         * again — see {@link Entry} for the mis-removal that would otherwise be possible — so undo stays
         * available at the price of a noisier pending change set.
         */
        KEEP_COMPENSATING
    }

    private UndoAfterDivergence undoAfterDivergence; // null until chosen; see undoAfterDivergence()

    /** The mode in force; {@link UndoAfterDivergence#DISCARD_HISTORY} unless a consumer has said otherwise. */
    public UndoAfterDivergence undoAfterDivergence() {
        if (undoAfterDivergence != null) {
            return undoAfterDivergence;
        }
        // Several models share the pending list, so an edit in one always buries the last edit of another. Discarding
        // there would leave each model one step of undo.
        return EmfElementIds.forResource(resource).sharedMoves() != null
                ? UndoAfterDivergence.KEEP_COMPENSATING : UndoAfterDivergence.DISCARD_HISTORY;
    }

    /**
     * Chooses what a divergence costs. Takes effect from the next undo; it does not resurrect a history that an
     * earlier undo already discarded, and it does not make entries already marked non-poppable poppable again.
     *
     * <p>A host that did not construct the recorder — the workbench builds one inside the editor — reaches it
     * from the editing domain's command stack through {@link #installedOn}, so the choice is available to an
     * application without a hook of its own.
     */
    public void undoAfterDivergence(UndoAfterDivergence policy) {
        this.undoAfterDivergence = Objects.requireNonNull(policy, "policy");
    }

    /** What {@link CommandStack#undo()} would do to the pending log if it were called now. */
    public UndoOutcome undoOutcome() {
        return commandStack.canUndo() ? outcomeFor(commandStack.getUndoCommand()) : UndoOutcome.NONE;
    }

    /**
     * The outcome for undoing {@code command}, computed from the ledger and the log without touching either.
     *
     * <p>Ordered so the ordinary answer costs nothing: the two {@link UndoOutcome#POP} tests are {@code O(1)} —
     * hence {@link ProjectSpace#lastPending} — and the {@code O(n)} scan that separates "committed away" from
     * "buried" runs only once it is already known not to be a pop, which is the rare path.
     *
     * <p><b>This predicts; it does not decide.</b> {@link #undone} still branches on what
     * {@link ProjectSpace#dropLastRecorded} actually returns, so a disagreement between the two could only mean
     * the log moved between the prediction and the undo — which nothing can do, since both run on the UI thread
     * inside one bracket. They are two readings of the same facts rather than one implementation, and what binds
     * them is a test that drives every outcome and checks the prediction against what the undo then did.
     */
    private UndoOutcome outcomeFor(Command command) {
        Entry entry = undoable.peek();
        if (entry == null || entry.command() != command) {
            // Ledger desync rather than a diverged log: no mode keeps a history it cannot read.
            return entry == null ? UndoOutcome.NONE : UndoOutcome.COMPENSATE_AND_DISCARD_HISTORY;
        }
        AbstractOperation recorded = entry.recorded();
        if (entry.poppable()) {
            if (recorded == null) {
                return UndoOutcome.POP; // the command recorded nothing, so there is nothing to fail to remove
            }
            if (recorded.equals(projectSpace.get().lastPending())) {
                return UndoOutcome.POP;
            }
        }
        if (recorded == null || !projectSpace.get().pendingOperations().contains(recorded)) {
            return UndoOutcome.COMPENSATE; // committed away, or already compensating after an earlier divergence
        }
        return undoAfterDivergence() == UndoAfterDivergence.DISCARD_HISTORY
                ? UndoOutcome.COMPENSATE_AND_DISCARD_HISTORY
                : UndoOutcome.COMPENSATE;
    }

    /**
     * Pops the command's recorded entry out of the log, or compensates — and the two failures differ.
     *
     * <h2>Why a refused pop is not one situation but two</h2>
     * <b>The entry is gone from the log entirely.</b> Overwhelmingly that means it was <em>committed</em>: the
     * commit cleared the pending list, and the edit now lives in a version on the server. Undoing it cannot be a
     * pop, because there is nothing local left to remove — it has to be a new forward edit that reverses it, which
     * is what recording the inverses produces. That is not a divergence and undo keeps working: the command is
     * still on the stack, so redo re-executes it and records it fresh. This is the ordinary
     * edit-commit-undo-commit cycle, and it must not disable anything.
     *
     * <p><b>The entry is still in the log, just not on top.</b> Something recorded after it — a direct edit that
     * bypassed the command stack — so the stack has stopped describing the log. Compensating is still sound;
     * what to do with the entries underneath is {@link UndoAfterDivergence}, and it is the consumer's call.
     * {@code DISCARD_HISTORY}, the default, stops offering a pop that cannot land. {@code KEEP_COMPENSATING}
     * keeps them and demotes them to compensate-only, which is what makes keeping them safe rather than merely
     * generous — {@link #keepHistoryCompensating}.
     *
     * <p>Collapsing the two, which the first version of this did, breaks the common case to defend against the rare
     * one: an undo after a commit discarded the redo history, and a redo the user was entitled to silently did
     * nothing.
     *
     * <p><b>And a third case that is neither.</b> The ledger's top entry may belong to a different command than
     * the one the stack says it is undoing. That is not a diverged log but a desync between the two structures,
     * and it discards under both modes: a history that cannot be read is not a history to keep.
     */
    private void undone(Command command) {
        Entry entry = undoable.isEmpty() ? null : undoable.pop();
        boolean ours = entry != null && entry.command() == command;
        if (ours && entry.poppable() && !staleUndo(entry)
                && (entry.recorded() == null || projectSpace.get().dropLastRecorded(entry.recorded()))) {
            ProjectSpace space = projectSpace.get();
            if (entry.recorded() != null && inner.recordsOverACopy(space)) {
                // The EMF undo reverted the copy; the space's project still holds the edit until it is reversed here.
                // Over a write-through model the EMF undo already reverted the project, and that is all there is.
                entry.recorded().reverse().apply(space.project());
            } else if (entry.recorded() != null) {
                // Over a write-through model the EMF undo already reverted it; an undone create or delete still
                // has to reach the project's index (EmfProject#observeWriteThrough).
                EmfProject.observeWriteThrough(space, entry.recorded().reverse());
            }
            commandBuffer.clear(); // the inverses got the model back; they are not an edit to record
            if (entry.recorded() != null) {
                inner.undone(entry.recorded());
            }
            redoable.push(entry);
            return;
        }
        boolean buried = ours && entry.recorded() != null
                && projectSpace.get().pendingOperations().contains(entry.recorded());
        flush(command); // the inverses become a compensating edit — always sound, merely noisier than a pop
        if (!ours) {
            // Not a diverged log: the ledger and the stack disagree about which command is being undone, so
            // nothing here can be trusted and no mode pretends otherwise.
            discardUndoHistory();
            return;
        }
        if (buried && undoAfterDivergence() == UndoAfterDivergence.DISCARD_HISTORY) {
            discardUndoHistory(); // the stack no longer describes the log; stop offering a pop that cannot land
            return;
        }
        if (buried) {
            keepHistoryCompensating();
        }
        redoable.push(entry); // committed away, or kept by choice: redo is still the user's to take
    }

    /**
     * Whether popping {@code entry} would apply a reversal that no longer fits a copy's project: the project changed
     * under the recorded edit after it was recorded. Then the pop is not taken. The undo's inverse notifications go
     * the compensating way instead, through {@link #flush}, whose own check refuses them and reports it, so the
     * project keeps what it holds rather than having it overwritten by an undo of a view that has gone stale.
     */
    private boolean staleUndo(Entry entry) {
        ProjectSpace space = projectSpace.get();
        return entry.recorded() != null && inner.recordsOverACopy(space)
                && StaleEdits.check(entry.recorded().reverse(), space.project(), StaleEdits.of(resource)) != null;
    }

    /**
     * Keeps the remaining undo history after a divergence, with every entry in it demoted to compensate-only.
     *
     * <p>Demoting is not caution, it is the whole safety argument — {@link Entry} carries the mis-removal it
     * prevents. Popping is offered again only for commands executed <em>after</em> this point, whose operations
     * genuinely are on top of the log; those push ordinary entries and are unaffected.
     *
     * <p>The redo side needs nothing: a redo re-executes its command and records what that fires as a fresh
     * entry on top of the log, so it arrives poppable on its own merits.
     */
    private void keepHistoryCompensating() {
        List<Entry> demoted = new ArrayList<>(undoable.size());
        for (Entry remaining : undoable) {
            demoted.add(remaining.compensating());
        }
        undoable.clear();
        undoable.addAll(demoted); // ArrayDeque iterates head-first and addAll appends at the tail: order is kept
    }

    /**
     * Groups the buffer into one pending entry and records it; returns what was recorded, or null.
     *
     * <h2>When a single operation stays bare, which is not the obvious rule</h2>
     * A one-edit command could always be wrapped, and then every command would map to exactly one composite. EMFStore
     * does not do that, and the reason is worth copying rather than the shape: its {@code AutoOperationWrapper}
     * returns the operation unchanged when there is one of them <em>and the command is an
     * {@code AbstractOverrideableCommand}</em> — which is every standard EMF editing command, {@code SetCommand},
     * {@code AddCommand}, {@code RemoveCommand}, {@code DeleteCommand} and the rest.
     *
     * <p>The distinction is about whether the wrapper would carry information. A {@code SetCommand} that sets one
     * attribute has a label ("Set Title") that says no more than the {@code AttributeOperation} already does, so the
     * composite is packaging and nothing else. A <em>custom</em> command that makes one edit is different: its label
     * is the only place its intent is written down, and collapsing it throws that away — "Retire Book" becomes an
     * anonymous attribute change that happens to set a flag.
     *
     * <p>{@code command} is null for edits that arrived outside any command at all. Those stay bare when there is one
     * of them: there is no intent to preserve, and wrapping would claim a grouping nobody asked for. (EMFStore wraps
     * that case, because its condition tests the command's type and null is not that type; keeping it bare is the
     * deliberate difference.)
     */
    private AbstractOperation flush(Command command) {
        if (commandBuffer.isEmpty()) {
            return null;
        }
        AbstractOperation grouped = commandBuffer.size() == 1 && collapses(command)
                ? commandBuffer.get(0)
                : new CompositeOperation(List.copyOf(commandBuffer), null, command == null ? null : command.getLabel());
        commandBuffer.clear();
        ProjectSpace space = projectSpace.get();
        if (inner.recordsOverACopy(space)) {
            // A copy; see NotificationChangeRecorder#recordsOverACopy. And a copy may be stale: an edit that does not
            // fit the project is refused rather than allowed to overwrite what the project holds (StaleEditException).
            // Reported, never thrown, for the reason recordingFailed gives; and null, as for a command that recorded
            // nothing, so the command still gets its undo entry and Undo reverts the copy with no log to unwind.
            StaleEditException stale = StaleEdits.check(grouped, space.project(), StaleEdits.of(resource));
            if (stale != null) {
                recordingFailed(stale);
                return null;
            }
            grouped.apply(space.project());
        } else {
            EmfProject.observeWriteThrough(space, grouped); // see NotificationChangeRecorder#record
        }
        space.record(grouped);
        return grouped;
    }

    /** The EMF.Edit base class every standard editing command extends — see {@link #collapses}. */
    private static final String OVERRIDEABLE = "org.eclipse.emf.edit.command.AbstractOverrideableCommand";

    /**
     * Whether a lone operation from {@code command} says everything the command would have — see {@link #flush}.
     *
     * <h2>Why this asks by name instead of with instanceof</h2>
     * {@code AbstractOverrideableCommand} lives in {@code org.eclipse.emf.edit}, which this module depends on only
     * <b>optionally</b>, deliberately: the recorder itself needs nothing beyond {@code org.eclipse.emf.common}, and a
     * consumer that records without an EMF.Edit editor need not have EMF.Edit at all. (It was test-scoped when this was
     * written; it became optional for {@code VellumReflectiveItemProviderAdapterFactory}, the one class that needs it.)
     * An {@code instanceof} here would load the class on every recorded command, and fail with
     * {@code NoClassDefFoundError} for exactly that consumer — a real cost for a refinement to how one-operation
     * commands are grouped.
     *
     * <p>The trade is a check that a rename would silently defeat, and the honest mitigation is that it fails in the
     * harmless direction: an unrecognised name means "do not collapse", so a standard command would be wrapped in a
     * composite it does not need rather than a custom command losing its label. {@code CommandStackChangeRecorderTest}
     * drives a real {@code SetCommand} through this, so the name is checked against EMF rather than against memory.
     *
     * <p>The blank-label test in front of it is a guard, not the mechanism, and the difference is worth recording
     * because the obvious refinement does not work. "Wrap only when the command contributes a name" sounds like the
     * property the type test approximates — but {@code AbstractCommand.getLabel()} defaults to EMF's own
     * {@code "Do Command"}, so every command has a non-blank label and the test never fires. Recognising that
     * default would mean matching a localized string from EMF's plugin properties, which is worse than the type
     * test in every way. The type is the only durable signal, which is presumably how EMFStore arrived at it.
     */
    private static boolean collapses(Command command) {
        if (command == null) {
            return true;
        }
        String label = command.getLabel();
        if (label == null || label.isBlank()) {
            return true; // nothing to preserve; only reachable for a Command that is not an AbstractCommand
        }
        for (Class<?> type = command.getClass(); type != null; type = type.getSuperclass()) {
            if (OVERRIDEABLE.equals(type.getName())) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void beginComposite() {
        projectSpace.get().beginComposite();
    }

    @Override
    public void endComposite() {
        projectSpace.get().endComposite();
    }
}
