package com.humanfactor.emf.repository.client;

import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.Canonization;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.protocol.CommitToken;
import com.humanfactor.emf.repository.version.VersionId;
import com.humanfactor.emf.repository.editsession.EditSessionSpace;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Client-side handle for one shared/checked-out project (spec §3.1): the local model
 * state, the base version, and the list of pending (uncommitted) operations.
 *
 * <p>Composite grouping is supported via {@link #beginComposite()} /
 * {@link #endComposite()}: operations recorded between the two are wrapped into one
 * {@link CompositeOperation}; nesting is allowed.
 *
 * <p>When durability is enabled (spec §14.2) the pending list is mirrored to a
 * crash-recoverable {@link PendingLog} — {@link FilePendingLog} on the desktop, an IndexedDB/OPFS log in the browser —
 * so offline work survives a restart.
 *
 * @apiNote Power / SPI layer. Most callers reach a project space through the {@code client.workspace} façade —
 *          {@link com.humanfactor.emf.repository.client.workspace.WorkspaceProject} owns one and exposes its verbs —
 *          rather than constructing and driving one directly. This type stays public for the kit, the RCP workbench,
 *          and custom orchestration.
 */
public final class ProjectSpace implements EditSessionSpace {

    private final String projectId;
    private final Project project;
    private VersionId baseVersion; // null until shared/checked out

    private final List<AbstractOperation> pending = new ArrayList<>();
    private final Deque<List<AbstractOperation>> compositeStack = new ArrayDeque<>();

    // The option D history chain this space has folded to, or null until it is seeded from the server. Tracked
    // beside baseVersion because it advances with it: a span that moves the base also extends the chain.
    private String historyChain;

    /**
     * The chain at each version this space has actually landed on, oldest first — what makes a divergence
     * searchable rather than merely detectable.
     *
     * <p><b>Necessarily sparse.</b> A client folds forward to the heads it lands on, so an update spanning
     * v10 → v15 records v10 and v15 and nothing between: a span arrives as a flat operation list with no version
     * boundaries in it. This record therefore bounds a divergence to the update that carried it, not to a commit.
     *
     * <p><b>Bounded, because an offline-first client's history is not.</b> Past {@link #CHAIN_RECORD_LIMIT} the
     * oldest entry is evicted, which means a search can only reach as far back as the window — a limit worth
     * stating rather than discovering during an incident, and the reason
     * {@code HistoryDivergence.isBounded()} exists to say when the answer ran out of record rather than out of
     * history.
     */
    private final java.util.LinkedHashMap<VersionId, String> chainByVersion = new java.util.LinkedHashMap<>();

    /** How many (version, chain) pairs to keep. ~71 bytes each, so this is a small, bounded cost. */
    public static final int CHAIN_RECORD_LIMIT = 256;
    private PendingLog log; // null unless durability enabled (a filesystem or, in the browser, an IndexedDB impl)
    private BaseSnapshotStaging staging; // null unless the workspace store pairs its snapshot with the log
    private boolean closed; // set by close(); a closed space refuses changes rather than making them nowhere
    private CommitToken commitToken; // idempotency token for the current pending batch; null = none in flight
    private VersionId mergedFrom; // the version a merge waiting to be committed brought in; null = none
    // Change notification (a Tier B "model changed" view hint, fired after each recorded top-level operation). Two
    // seams: a single legacy "primary" slot ({@link #onChange}) the dev Change-Package inspector claims by replacement,
    // and an observer list ({@link #addChangeListener}) for any number of additional views (e.g. the Model Explorer's
    // dirty badge). Both fire on every record; they are independent, so neither clobbers the other.
    private volatile Runnable primaryChangeListener = () -> { };
    private final List<Runnable> changeListeners = new java.util.concurrent.CopyOnWriteArrayList<>();

    public ProjectSpace(String projectId, Project project) {
        this(projectId, project, null);
    }

    public ProjectSpace(String projectId, Project project, VersionId baseVersion) {
        this.projectId = projectId;
        this.project = project;
        this.baseVersion = baseVersion;
    }

    public String projectId() {
        return projectId;
    }

    public Project project() {
        return project;
    }

    // Where model work on this space runs; see onModelThread. Inline unless a host says otherwise.
    private volatile java.util.function.Consumer<Runnable> modelThread = Runnable::run;
    // How deep in onModelThread work this space is: read by a recorder over a live model; see isInModelWork.
    private int modelWork;
    // Whether the editors showing this space show its project itself; see showsLive.
    private volatile boolean showsLive;

    /**
     * Says that the editors showing this space show its project itself, not a copy: an update applied to the project is
     * applied to what they show. Set by a host that opens spaces as live models (the shared-model work's slices 3 and
     * 4), and read by whoever chooses an update gate (F2): an editor that sees an update as it lands can take one under
     * its own pending edits, so a gate that lets non-conflicting updates through is worth having; an editor of a copy
     * would not see it, and is better served by the coarse gate that sends every such update to a merge it can see.
     */
    public void markShownLive() {
        this.showsLive = true;
    }

    /** Whether {@link #markShownLive} has been called. False by default. */
    public boolean showsLive() {
        return showsLive;
    }

    /**
     * Sets where this space's model work runs: {@code runner} is handed each piece of it and must run it before
     * returning, on whichever thread the host's model belongs to. Null restores running it inline, the default.
     *
     * <h2>Why a space needs to be told</h2>
     * A host whose model is not thread-safe, and whose editors show it, confines it to one thread: a GUI's display
     * thread, which is where an editor's viewers hear the model's notifications. The sync code does not know that
     * thread, and it runs wherever its caller put it, which in a GUI is a worker, so the wait for the server does not
     * freeze the window. So the sync code marks its model work with {@link #onModelThread} and the host says where
     * that goes: the network stays on the worker, and only the model work hops. That is the split
     * {@code SynchronizationController#fetchUpdate}/{@code applyUpdate} already made for one call, applied to all of
     * them, and it is the shared-model work's slice 2b.
     */
    public void useModelThread(java.util.function.Consumer<Runnable> runner) {
        this.modelThread = runner == null ? Runnable::run : runner;
    }

    /**
     * Runs {@code work} where this space's model work runs (see {@link #useModelThread}) and returns its result. What
     * {@code work} throws is rethrown here, on the caller's thread, as itself: a runner that wraps a failure in its own
     * exception type, as a GUI toolkit's synchronous hop does, would otherwise turn a {@code PushConflictException}
     * into something no caller catches.
     *
     * <p>Mark only model work with this, never a server call: the point is that the wait stays where the caller put it.
     */
    public <T> T onModelThread(java.util.function.Supplier<T> work) {
        Object[] result = new Object[1];
        Throwable[] failed = new Throwable[1];
        modelThread.accept(() -> {
            modelWork++;
            try {
                result[0] = work.get();
            } catch (RuntimeException | Error thrown) {
                failed[0] = thrown;
            } finally {
                modelWork--;
            }
        });
        if (failed[0] instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (failed[0] instanceof Error error) {
            throw error;
        }
        @SuppressWarnings("unchecked")
        T typed = (T) result[0];
        return typed;
    }

    /**
     * Whether {@link #onModelThread} work is running on this space now. Such work is the sync code's own (an applied
     * update, a merge, a revert) or an edit that records itself, never a user's edit, so a recorder over a <b>live</b>
     * model, which sees the work as changes to the model it watches, must not record it: that is the echo
     * {@code suspend} exists for, and every caller that applies to a live model would otherwise have to remember it.
     *
     * <p>Only meaningful on the model's thread, and only for a live model: there, model work and the user's edits
     * share that one thread and cannot overlap. With the default inline runner, work runs on its caller's thread and
     * may overlap an edit to a <em>copy</em> on another one, which is why a recorder over a copy does not ask.
     */
    public boolean isInModelWork() {
        return modelWork > 0;
    }

    private final List<Runnable> baseMovedListeners = new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * Registers {@code listener} to be told, on the model's thread, each time the space's own work has moved the
     * base its pending edits sit on — a merge. A recorder keeping an undo history needs it: an edit whose base moved
     * cannot be undone by popping it. It used to learn this only from seeing the merge write the model, which a
     * merge that nets to no change on a live model — keeping one's own side of a conflict, on an overlay — does not.
     */
    public void addBaseMovedListener(Runnable listener) {
        if (listener != null) {
            baseMovedListeners.add(listener);
        }
    }

    /** Removes a listener added with {@link #addBaseMovedListener} (no-op if it was never added). */
    public void removeBaseMovedListener(Runnable listener) {
        baseMovedListeners.remove(listener);
    }

    /** Tells the base-moved listeners; called by the controller, on the model's thread, after a merge that finished. */
    public void announceBaseMoved() {
        for (Runnable listener : baseMovedListeners) {
            listener.run();
        }
    }

    /** {@link #onModelThread} for work with no result; a name of its own so no lambda is ambiguous between the two. */
    public void runOnModelThread(Runnable work) {
        onModelThread(() -> {
            work.run();
            return null;
        });
    }

    public VersionId baseVersion() {
        return baseVersion;
    }

    /** The history chain this space has folded to (option D), or null until seeded. */
    public String historyChain() {
        return historyChain;
    }

    /**
     * Records the chain this space has folded to.
     *
     * <p>Set by the sync controller as it folds applied spans, and seeded once from the server for the version a
     * space was checked out at. Null means <b>not verifying from here</b> — a space that has never been seeded
     * cannot compare, and must not treat its own absence of a value as agreement with the server's.
     */
    public void setHistoryChain(String historyChain) {
        this.historyChain = historyChain;
    }

    /**
     * Records the chain this space folded to at {@code version}, and makes it the current value.
     *
     * <p>Insertion-ordered and bounded: the oldest pair is evicted past {@link #CHAIN_RECORD_LIMIT}. Re-recording
     * a version already present overwrites it and keeps its original position, which is correct — a client that
     * lands on the same version twice folded the same operations to get there, and moving it would corrupt the
     * ordering a search depends on.
     */
    public void recordHistoryChain(VersionId version, String chain) {
        this.historyChain = chain;
        if (version == null || chain == null) {
            return;
        }
        chainByVersion.put(version, chain);
        while (chainByVersion.size() > CHAIN_RECORD_LIMIT) {
            java.util.Iterator<VersionId> oldest = chainByVersion.keySet().iterator();
            oldest.next();
            oldest.remove();
        }
    }

    /** The chain this space folded to at {@code version}, or null if it never landed there (or it was evicted). */
    public String chainAt(VersionId version) {
        return chainByVersion.get(version);
    }

    /** Every version this space has a recorded chain for, oldest first — the search space for a divergence. */
    public List<VersionId> recordedChainVersions() {
        return List.copyOf(chainByVersion.keySet());
    }

    public void setBaseVersion(VersionId baseVersion) {
        setBaseVersion(baseVersion, null);
    }

    /**
     * Moves the base to {@code baseVersion}, which {@code baseDelta} took the old base to — the span a fast-forward
     * update just applied. Passing the delta lets a journaling store stage the move as what changed rather than as
     * a copy of the whole base (see {@link BaseSnapshotStaging#stageDelta}); {@code null} stages the whole base.
     */
    public void setBaseVersion(VersionId baseVersion, List<AbstractOperation> baseDelta) {
        requireOpen("set the base version");
        VersionId from = this.baseVersion;
        this.baseVersion = baseVersion;
        if (log != null) {
            stageBase(from, baseVersion, baseDelta, List.copyOf(pending),
                    commitToken == null ? null : commitToken.value());
            writeHeader();
            promoteBase(baseVersion);
        }
    }

    // ---- the base snapshot, paired with the log (see BaseSnapshotStaging) ------

    /**
     * Installs where this space stages its base snapshot before each move of its log to a new base version, or
     * {@code null} for none. The filesystem workspace store installs one on every space it makes durable or opens.
     * Without one the space behaves exactly as before: whoever owns the snapshot writes it, and the pairing of
     * snapshot and log is that owner's problem.
     */
    public void stageBaseSnapshotsThrough(BaseSnapshotStaging staging) {
        this.staging = staging;
    }

    /**
     * Stages the base at {@code version} — before the log's commit point, so a reboot can always find it.
     *
     * <p>The base is taken on the model thread ({@link #onModelThread}) and written from the caller's. A live model
     * may be touched only on its own thread, and a sync's commit and update run on a worker: copying the project from
     * there was refused by the workbench's live models the first time this ran under them. The copy is the model
     * work; writing it out is not, so the disk wait stays where the caller put it.
     */
    private void stageBase(VersionId from, VersionId version, List<AbstractOperation> baseDelta,
                           List<AbstractOperation> batch, String token) {
        if (staging == null) {
            return;
        }
        // The delta first: what the sync changed, which costs what it changed. Only a store that cannot journal it,
        // or a caller that did not say what changed, pays for a copy of the whole base on the model thread.
        if (baseDelta != null && from != null
                && staging.stageDelta(from, version, List.copyOf(baseDelta), batch, token)) {
            return;
        }
        Project base = onModelThread(this::baseState);
        staging.stage(version, base, batch, token);
    }

    /** The log names {@code version} now; its staged base becomes the snapshot. */
    private void promoteBase(VersionId version) {
        if (staging != null) {
            staging.promote(version);
        }
    }

    /**
     * The committed base state: the working project with the pending batch unwound, newest first. The project is
     * always base plus pending, so this is exact whether pending is empty or was just rebased by a merge — the same
     * reconstruction the SDK's snapshot has always used.
     */
    private Project baseState() {
        Project base = project.copy();
        for (int i = pending.size() - 1; i >= 0; i--) {
            pending.get(i).reverse().apply(base);
        }
        return base;
    }

    // ---- recording -------------------------------------------------------------

    /**
     * Records one operation, respecting any open composite boundary — <b>atomically</b> with its durable write.
     *
     * <h2>Why the durable write is not simply attempted and left</h2>
     * The caller has already applied the operation to the model by the time this is called, so a refused append
     * used to leave the edit visible in the model and present in {@link #pendingOperations()} while it existed in
     * no durable record at all. That is the one failure an offline-first client must not have: the user sees their
     * work, {@code hasPendingOperations()} agrees it is there, and a later restart recovers a batch without it.
     * They are told once, by an exception thrown up through whatever command stack invoked this, and the edit stays
     * on screen contradicting it.
     *
     * <p>So a refused write is unwound: the operation leaves the pending list and is reversed out of the model, and
     * the failure is then true when it reaches the caller — nothing happened. That is the same trade
     * {@code NodeDeathDuringCommitTest} records on the server side and for the same reason: a visibly-undone edit
     * costs the user a retype, and a silently-dropped one costs them the work without telling them.
     *
     * <p><b>A crash is not a refusal.</b> A machine that stops mid-write may well have landed the bytes, and
     * unwinding memory would then contradict the disk. It cannot: a process that stopped does not run this
     * handler, and one that runs it is a process whose write was declined and which is still alive to be told so.
     * The distinction is the reason this reaches only the survivable half of the fault space, and the reason
     * {@code FullDiskDuringRecordTest} is a separate axis from the power-cut tests rather than another case in them.
     */
    public void record(AbstractOperation operation) {
        requireOpen("record an operation");
        List<AbstractOperation> open = compositeStack.peek();
        if (open != null) {
            open.add(operation);
        } else {
            pending.add(operation);
            if (log != null) {
                try {
                    log.append(operation);
                } catch (RuntimeException durableWriteRefused) {
                    unrecord(operation, durableWriteRefused);
                    throw durableWriteRefused;
                }
            }
            fireChanged(); // one top-level record = one "model changed" hint
        }
    }

    /**
     * Backs {@code operation} out of the pending list and the model after its durable write was refused.
     *
     * <p>No {@link #fireChanged()}: listeners were never told the operation happened — the hint fires after the
     * durable write, not before it — so the apply and its reversal are jointly invisible, which is what makes them
     * one step rather than two. A reversal that itself fails is attached to the original failure rather than
     * replacing it, because the refused write is the diagnosis and this is a detail of the cleanup.
     */
    private void unrecord(AbstractOperation operation, RuntimeException cause) {
        pending.remove(pending.size() - 1);
        try {
            runOnModelThread(() -> operation.reverse().apply(project)); // model work: not a user's edit to record
        } catch (RuntimeException reversalFailed) {
            cause.addSuppressed(reversalFailed);
        }
    }

    /**
     * Registers the single <em>primary</em> callback fired after each <em>top-level</em> operation is recorded into the
     * pending list — the "model advanced" hint a server-hosted Tier B session pushes to its view (spec §3.2).
     * Sub-operations of an open composite fire once, when the composite closes. Tier A leaves this unset (a no-op).
     * Setting a new listener replaces any prior one. Additional observers should use {@link #addChangeListener} instead,
     * which does not replace this slot.
     */
    public void onChange(Runnable listener) {
        this.primaryChangeListener = listener == null ? () -> { } : listener;
    }

    /**
     * Adds an observer fired after each recorded top-level operation (the same "model changed" hint as {@link #onChange},
     * but any number may register). Independent of the {@link #onChange} primary slot. Use {@link #removeChangeListener}
     * to detach — e.g. a view removing its refresh callback on dispose.
     */
    public void addChangeListener(Runnable listener) {
        if (listener != null) {
            changeListeners.add(listener);
        }
    }

    /** Removes a listener previously registered with {@link #addChangeListener} (no-op if it was never added). */
    public void removeChangeListener(Runnable listener) {
        changeListeners.remove(listener);
    }

    private void fireChanged() {
        primaryChangeListener.run();
        for (Runnable listener : changeListeners) {
            listener.run();
        }
    }

    public void beginComposite() {
        requireOpen("open a composite"); // refuse here, not at the record inside it, which would leave it unbalanced
        compositeStack.push(new ArrayList<>());
    }

    /** Closes the innermost composite; a no-op if nothing was recorded within it. */
    public void endComposite() {
        List<AbstractOperation> ops = compositeStack.pop();
        if (!ops.isEmpty()) {
            record(new CompositeOperation(ops));
        }
    }

    // ---- pending list ----------------------------------------------------------

    public List<AbstractOperation> pendingOperations() {
        return List.copyOf(pending);
    }

    public boolean hasPendingOperations() {
        return !pending.isEmpty();
    }

    /**
     * The most recently recorded pending operation, or null when nothing is pending.
     *
     * <h2>Why this exists next to pendingOperations()</h2>
     * {@link #pendingOperations()} returns {@code List.copyOf(pending)} — a defensive copy, and {@code O(n)} every
     * time it is asked. That is the right shape for a caller that wants the batch and the wrong one for a caller
     * that only wants to know what is on top, which is the question {@link #dropLastRecorded} turns on and the one
     * a UI asks whenever it re-evaluates whether Undo will pop or compensate. Enablement runs on every selection
     * change, so an {@code O(n)} copy per keystroke-adjacent event is a real cost for a one-element answer.
     */
    public AbstractOperation lastPending() {
        return pending.isEmpty() ? null : pending.get(pending.size() - 1);
    }

    /**
     * Canonizes the pending operations in place (spec §5.3): normalizes each operation and reduces the
     * sequence, so inverse-adjacent pairs (e.g. an edit then its undo) annihilate and sequential attribute
     * sets merge. May leave the pending list empty. Rewrites the durable log to match when durability is on.
     */
    public void canonizePending() {
        requireOpen("canonize the pending operations");
        List<AbstractOperation> canonized = Canonization.canonize(pending);
        pending.clear();
        pending.addAll(canonized);
        if (log != null) {
            rewriteLog();
        }
    }

    /**
     * Removes the last recorded operation if it is {@code expected}, and reports whether it did (spec §5.2).
     *
     * <h2>Undo as a pop rather than as a compensating transaction</h2>
     * An undo through an EMF command stack fires the inverse notifications, which a live recorder observes and
     * appends — so the pending log grows {@code [op, inverse]} and the commit path relies on canonization to
     * annihilate the pair. That works, and it rests on {@code reverse()} equality holding for every operation
     * shape; the ordered-list divergence the torture harness found is what it looks like when that assumption is
     * wrong for an index-bearing operation.
     *
     * <p>Removing what was recorded asks a smaller question. It never compares two operations for cancellation —
     * it asks whether the top of the log <em>is</em> the entry a command produced, and removes exactly that.
     *
     * <p><b>The guard is the whole point.</b> If the top is something else, the caller did not have a stack, and
     * an unguarded pop would silently delete a different edit — which is what removing the equality check does:
     * it drops the foreign entry and leaves the command's own operation behind, corrupting the log in both
     * directions at once. Refusing hands the decision back to the caller, whose correct response is to record the
     * inverse as before and stop offering an undo it cannot honour.
     *
     * <p><b>Durable, in the same order a commit uses.</b> The log is rewritten to match, because a pending list
     * that disagrees with its log is a crash away from resurrecting the undone edit.
     *
     * @return true when the last pending operation was {@code expected} and has been removed; false when the
     *     pending list is empty or ends in something else, in which case nothing is changed
     */
    public boolean dropLastRecorded(AbstractOperation expected) {
        requireOpen("drop the last recorded operation");
        if (pending.isEmpty() || !pending.get(pending.size() - 1).equals(expected)) {
            return false;
        }
        pending.remove(pending.size() - 1);
        if (log != null) {
            if (pending.isEmpty()) {
                log.clear();
            } else {
                rewriteLog();
            }
        }
        return true;
    }

    /**
     * Replaces the whole pending batch with {@code operations}, durably, in one all-or-nothing step (offline-client spec §8.6).
     *
     * <h2>Why a rebase needs this and cannot use clear-then-record</h2>
     * A rebase swaps the local batch for its merged re-expression. Written as {@link #clearPending()} followed by a
     * {@link #record} per merged operation, the durable log passes through <em>empty</em> — and that is the single
     * worst instant in a client's life to lose power, because a pending batch is by definition uncommitted, so the
     * server has no copy and nothing can restore it. Measured, not argued: a power loss immediately after the clear
     * recovered a client with none of its offline work, in {@code PowerLossDuringRebaseTest}. It is the same
     * truncate-then-rebuild shape {@link PendingLog#rewrite} exists to eliminate, reintroduced by expressing it as
     * two calls on this class instead of one, where the atomic seam could never see it.
     *
     * <p>One {@code rewrite} on the log is therefore the whole method, and callers that swap a batch use this
     * rather than assembling the swap themselves.
     *
     * <h2>What it deliberately does not do</h2>
     * It bypasses {@link #record}'s composite bracketing, because a batch being installed wholesale is not being
     * <em>recorded</em> — its operations already exist and their composite structure, if any, is already in them.
     * Change listeners fire once, for the swap, rather than once per operation: a rebase is one event to a view,
     * and N refreshes for it were an artifact of the loop this replaces.
     */
    public void replacePending(List<AbstractOperation> operations) {
        requireOpen("replace the pending operations");
        pending.clear();
        pending.addAll(operations);
        if (log != null) {
            rewriteLog();
        }
        fireChanged();
    }

    /**
     * Installs a pending batch that a kept copy of the model already holds, with the commit token it was kept with:
     * what a handle resumed from a copy kept with its uncommitted operations
     * ({@code EmfWorkspaceProject.keepWithPending}) needs, so those operations are still pending, and still sent by
     * the next commit, in the session that resumes them.
     *
     * <h2>Why the operations are not applied</h2>
     * The copy was written from the model with the batch already in it, so applying it again would apply every
     * operation twice. That is the difference from {@link #recover}, which starts from the base state and replays.
     *
     * <h2>Why the token comes with them</h2>
     * A token is in flight when a commit was sent and its acknowledgement never came. Dropping it here would let the
     * next commit send the same batch under a fresh token, and a server that had applied the first would apply it
     * again. Carried over, the retry is de-duplicated as it is after a crash ({@link #currentCommitToken()}).
     *
     * @param operations  the batch, in the order it was recorded
     * @param commitToken the token in flight when the copy was kept, or null when none was
     * @throws IllegalStateException when this space already has pending operations: a batch is installed into a
     *                               space that has just been built over the copy, never merged into another
     */
    public void restorePending(List<AbstractOperation> operations, CommitToken commitToken) {
        restorePending(operations, commitToken, null);
    }

    /** {@link #restorePending(List, CommitToken)} of a batch that holds a merge of another branch, or null for none. */
    public void restorePending(List<AbstractOperation> operations, CommitToken commitToken, VersionId mergedFrom) {
        requireOpen("restore the pending operations");
        if (!pending.isEmpty()) {
            throw new IllegalStateException("cannot restore a kept batch into " + projectId + ", which already has "
                    + pending.size() + " pending operation(s): it would be merged into them rather than restored");
        }
        pending.addAll(operations);
        this.commitToken = operations.isEmpty() && mergedFrom == null ? null : commitToken;
        this.mergedFrom = mergedFrom;
        if (log != null) {
            writeHeader();
            rewriteLog();
        }
        fireChanged();
    }

    /**
     * Lands a rebase: the merged batch and the base version it was re-recorded against, as one durable step.
     *
     * <p>Distinct from {@link #replacePending} because the two facts are one fact here. A batch the merger
     * re-expressed against {@code head} is only meaningful at {@code head}; pairing it with the base the client
     * was on before is a state no line of code intends and one a power loss used to be able to leave behind. See
     * {@link PendingLog#rebase} for what that cost when the two were written separately.
     */
    public void rebaseTo(VersionId head, List<AbstractOperation> operations) {
        rebaseTo(head, operations, null);
    }

    /**
     * {@link #rebaseTo(VersionId, List)}, saying what took the base to {@code head}: the incoming span the merge
     * applied. A journaling store stages that rather than a copy of the whole base; {@code null} stages the copy.
     */
    public void rebaseTo(VersionId head, List<AbstractOperation> operations, List<AbstractOperation> baseDelta) {
        requireOpen("rebase");
        pending.clear();
        pending.addAll(operations);
        VersionId from = this.baseVersion;
        this.baseVersion = head;
        if (log != null) {
            String token = commitToken == null ? null : commitToken.value();
            stageBase(from, head, baseDelta, List.copyOf(pending), token);
            log.rebase(pending, projectId, head, token, mergedFrom);
            promoteBase(head);
        }
        fireChanged();
    }

    /** Clears the pending list, and with it a merge waiting to be committed. */
    public void clearPending() {
        requireOpen("clear the pending operations");
        pending.clear();
        boolean merging = mergedFrom != null;
        mergedFrom = null;
        if (log != null) {
            if (merging) {
                // One step: an empty log beside the merge's name would commit as a merge that brought nothing.
                log.rebase(List.of(), projectId, baseVersion, commitToken == null ? null : commitToken.value(), null);
            } else {
                log.clear();
            }
        }
    }

    // ---- a merge of another branch, waiting to be committed ---------------------

    /**
     * Adds a merge of another branch to the pending operations: {@code operations}, whose effects the project already
     * holds, and the version they bring in, which the next commit records as its second parent. One durable step.
     *
     * <p>{@code operations} may be empty, when everything the other branch did is already here or was declined. The merge
     * is still to be committed, so that the next one starts after it.
     *
     * @throws IllegalStateException when a commit was sent and not confirmed: the server may hold it, and a retry under
     *                               its token would then confirm the merge without having received it
     */
    public void addMerge(List<AbstractOperation> operations, VersionId mergedFrom) {
        requireOpen("merge a branch");
        java.util.Objects.requireNonNull(mergedFrom, "mergedFrom");
        if (commitToken != null) {
            throw new IllegalStateException("a commit of " + projectId + " was sent and not confirmed; commit again before "
                    + "merging a branch");
        }
        List<AbstractOperation> all = new ArrayList<>(pending);
        all.addAll(operations);
        if (log != null) {
            log.rebase(all, projectId, baseVersion, null, mergedFrom); // first: a refused write leaves memory as it was
        }
        pending.addAll(operations);
        this.mergedFrom = mergedFrom;
        fireChanged();
    }

    /** The version of another branch the pending operations merge, or {@code null} when none waits to be committed. */
    public VersionId mergedFrom() {
        return mergedFrom;
    }

    /** Whether there is anything to commit: pending operations, or a merge, which can bring none. */
    public boolean hasSomethingToCommit() {
        return mergedFrom != null || hasPendingOperations();
    }

    /**
     * Drops the first {@code committed} pending operations and the commit token, keeping anything recorded after
     * them — what a confirmed commit should actually clear.
     *
     * <h2>Why a prefix and not the whole list</h2>
     * A commit snapshots the pending log, sends it, and clears on success. {@link #clearPending()} clears
     * <em>everything</em>, so an operation recorded between the snapshot and the clear is committed by nobody and
     * discarded by this — silently, and with no way to notice: the edit was recorded exactly as intended and the
     * log it went into was thrown away a few statements later.
     *
     * <p>That window is not theoretical. {@code RecorderManagedController} deliberately leaves the change recorder
     * <b>live across a commit</b>, for the stated reason that "a commit reads the pending log and sends it upward,
     * applying nothing locally, so the recorder must stay live to capture any concurrent edit". It captured them
     * and this threw them away. The two halves of that intention were never joined.
     *
     * <p>Recording only ever appends, and canonization for the wire operates on a copy, so the first
     * {@code committed} entries at this point are exactly the entries that existed at the snapshot. A prefix is
     * therefore the precise answer rather than an approximation.
     *
     * <h2>The order inside, which is a crash-safety trade</h2>
     * The token goes first. A surviving tail must never carry a token the server has already seen: a retry would
     * be de-duplicated against the commit that just succeeded, the client would take that as confirmation, and the
     * tail would be dropped — silent loss, which is what this method exists to stop. Clearing the token first
     * means a crash mid-method leaves the whole log pending with no token, so a retry re-commits the prefix and
     * duplicates it. <b>Visible duplication rather than silent loss</b> is the direction to fail in.
     *
     * <p>When nothing was recorded during the commit — overwhelmingly the common case — {@code committed} equals
     * the whole list and this is exactly {@link #clearPending()} plus the token clear the caller did anyway.
     */
    /**
     * Drops the first {@code committed} pending operations, and the commit token with them.
     *
     * <h2>OPEN DEFECT: this order and its opposite are both wrong, and that is measured</h2>
     * The token clear and the log clear are two durable writes to two files with no atomicity between them, so
     * the order decides which half-done state a power loss can leave. <b>Neither order is safe</b>, and the two
     * fail in opposite directions:
     *
     * <ul>
     *   <li><b>Token first (this code).</b> A cut between the two leaves the batch still in the pending log with
     *       its token gone. The recovered client finds work to do, mints a <em>fresh</em> token, and re-sends a
     *       batch the server already committed — which the server cannot recognise, because de-duplication is
     *       keyed on the token it was told the first time. <b>The batch lands twice.</b></li>
     *   <li><b>Token last.</b> A cut after the log is rewritten leaves a <em>stale</em> token paired with a
     *       <em>different</em> batch — the operations recorded while the commit was in flight, which this class
     *       deliberately keeps recording. The retry presents that token, the server says "already committed" and
     *       returns the old version, and the client clears the new batch as though it had landed.
     *       <b>Work is silently lost.</b></li>
     * </ul>
     *
     * <p>Measured rather than reasoned: with this order {@code LostAnswerTortureTest} fails with
     * "create of existing element"; with the token cleared last it fails with a replica that did not converge to
     * the head, missing edits. Swapping the two statements swaps the symptom.
     *
     * <p><b>This order is the deliberate choice of the two</b>, because a duplicated commit is detectable — the
     * commit validator refuses it by name, which is how this was found at all — while the other is silent data
     * loss. That is a preference between two defects, not a fix.
     *
     * <h2>What an actual fix requires</h2>
     * The token must be bound to the batch it was minted for, so a recovered client reuses it only when the
     * pending log still holds that same batch and mints a fresh one otherwise. Ordering cannot express that:
     * both states above are reachable precisely because the token and the batch are separate durable facts that
     * can disagree. Carrying the token <em>inside</em> the pending log, or recording alongside it what it
     * covers, is the shape of the repair; it changes the {@link PendingLog} surface, which has five
     * implementations including the browser bridge, so it is a design change rather than a patch.
     */
    public void clearCommitted(int committed) {
        requireOpen("clear the committed operations");
        clearCommitToken();
        int drop = Math.min(Math.max(committed, 0), pending.size());
        pending.subList(0, drop).clear();
        if (log != null) {
            if (pending.isEmpty()) {
                log.clear();
            } else {
                rewriteLog();
            }
        }
    }

    /**
     * Records a confirmed commit: drop what the new version now contains, and advance to it — in that order.
     *
     * <h2>Why the order is here and not at the call site</h2>
     * This is two durable writes to two files, and there is no atomicity between them, so one of the two
     * intermediate states is what a power loss leaves behind. Which one it is decides whether the client comes
     * back merely <em>behind</em> or comes back <em>wrong</em>, and that is a durability question rather than a
     * synchronization one — so it is decided once, here, instead of depending on a caller writing two statements
     * in the right sequence.
     *
     * <p><b>Advancing the base first is the wrong one, measured.</b> It leaves a header naming a version that
     * already contains the batch and a log that still holds the operations which produced it, and recovery
     * replays the log onto that version's snapshot. A multi-valued add comes back applied twice — a reference
     * list of {@code [alice, alice]} where the server has {@code [alice]} — and nothing repairs it, because the
     * pending log is correct and only the materialized model is wrong. It survives to the next full checkout.
     * ({@code PowerLossBetweenHeaderAndLogTest}.)
     *
     * <p><b>Trimming first leaves a state the protocol already handles.</b> The header still names the old
     * version and the log holds only what was not committed, so recovery rebuilds exactly the old base plus the
     * uncommitted tail — internally consistent, just out of date. The next commit is rejected as stale, the
     * update that follows pulls the version this commit created, and the edits reappear from the server. Being
     * behind is the ordinary offline condition; being wrong is not.
     *
     * <p>The token argument for the previous order still holds and is not weakened: it protects the window
     * <em>before</em> either write, where the batch and its token are both still on disk and a retry deduplicates
     * server-side. That window is untouched. What changes is only which of the two half-done states is reachable.
     */
    public void confirmCommitted(VersionId committedVersion, int committed) {
        confirmCommitted(committedVersion, committed, null);
    }

    /**
     * {@link #confirmCommitted(VersionId, int)}, saying what took the base to {@code committedVersion}: the
     * operations the server applied, which are the canonized batch that was sent. A journaling store stages those
     * rather than a copy of the whole base; {@code null} stages the copy.
     */
    public void confirmCommitted(VersionId committedVersion, int committed, List<AbstractOperation> committedOperations) {
        requireOpen("confirm a commit");
        VersionId from = this.baseVersion;
        int drop = Math.min(Math.max(committed, 0), pending.size());
        pending.subList(0, drop).clear();
        this.baseVersion = committedVersion;
        this.commitToken = null;
        this.mergedFrom = null; // the commit named it
        if (log != null) {
            // ONE durable write for all three facts. rebase stamps the base inside the file its rename swaps, so
            // the batch and the base change at a single instant; passing a null token clears it in the same
            // header. Doing them separately is what opened the window below.
            List<AbstractOperation> remaining = List.copyOf(pending);
            stageBase(from, committedVersion, committedOperations, remaining, null);
            log.rebase(remaining, projectId, committedVersion, null);
            promoteBase(committedVersion);
        }
    }

    /**
     * Reverts the working copy to its committed base version (spec §5.3): unwinds every pending operation (applies
     * their reverses, newest-first) so {@link #project()} returns to the base state, then clears the pending list, the
     * durable log, and the commit token. A no-op when nothing is pending. Discards uncommitted work — there is no undo.
     */
    public void revert() {
        requireOpen("revert");
        // Model work (see isInModelWork): a recorder over a live model must not record the undoing as new edits.
        runOnModelThread(() -> {
            for (int i = pending.size() - 1; i >= 0; i--) {
                pending.get(i).reverse().apply(project);
            }
        });
        clearPending();
        clearCommitToken();
    }

    // ---- idempotency token (spec §14.3) ---------------------------------------

    /**
     * The durable idempotency token for the current pending batch, creating and persisting one on first use
     * (write-ahead: the token is durable before the commit is attempted). Reused across commit retries —
     * including after a restart — so a commit whose acknowledgement was lost is de-duplicated by the server
     * rather than appended twice. {@link #clearCommitToken()} drops it once the commit confirms; a fresh batch
     * then gets a new token.
     */
    public CommitToken currentCommitToken() {
        requireOpen("create a commit token");
        if (commitToken == null) {
            commitToken = CommitToken.create();
            if (log != null) {
                writeHeader();
            }
        }
        return commitToken;
    }

    /** The current commit token without creating one, or {@code null} if none is in flight. */
    public CommitToken commitToken() {
        return commitToken;
    }

    /** Drops the current commit token (after a confirmed commit, or when the batch nets to nothing). */
    public void clearCommitToken() {
        requireOpen("clear the commit token");
        if (commitToken != null) {
            commitToken = null;
            if (log != null) {
                writeHeader();
            }
        }
    }

    // ---- durability (spec §14.2) ----------------------------------------------

    /** How the durable pending log fsyncs (spec §14.2). */
    public enum DurabilityMode {
        /** fsync after every recorded operation — survives a power loss, but fsync-bound. */
        SYNC_EACH,
        /**
         * Write each operation (durable across a process restart) but batch the fsync into
         * {@link #flush()} — one fsync amortized over many records. Far higher offline-edit
         * throughput; a power loss can drop records written since the last {@code flush}.
         */
        GROUP_COMMIT
    }

    /**
     * Enables crash-recoverable persistence onto an injected {@link PendingLog} — the portable durability entry
     * (ADR 0015 phase 2): the browser passes an IndexedDB/OPFS log, the desktop a {@link FilePendingLog}. Writes the
     * header and persists anything already pending, so the space is durable from this point on.
     */
    public void enableDurability(PendingLog pendingLog) {
        // Release the previous log first. Replacing the field alone leaks its handle, and on Windows a leaked
        // handle is not a leak — it is an AccessDeniedException the next time anything renames over that file.
        // Free on Linux, which is exactly why it survived to be found on somebody else's machine.
        if (this.log != null && this.log != pendingLog) {
            this.log.close();
        }
        this.log = pendingLog;
        this.closed = false; // a space handed a fresh log is durable again, so it is open again
        writeHeader();
        rewriteLog(); // persist anything already pending
    }

    /**
     * Filesystem convenience for {@link #enableDurability(PendingLog)}: enables crash-recoverable persistence under
     * {@code dir} with a per-record fsync (spec §14.2). Host-only — a browser uses the {@link PendingLog} overload.
     */
    @com.humanfactor.emf.repository.GwtIncompatible
    public void enableDurability(Path dir) {
        enableDurability(dir, DurabilityMode.SYNC_EACH);
    }

    /**
     * Filesystem convenience for {@link #enableDurability(PendingLog)}: enables crash-recoverable persistence of the
     * pending list under {@code dir} with the given fsync policy. Under {@link DurabilityMode#GROUP_COMMIT} call
     * {@link #flush()} at save points (idle, app close, before a sync) to bound what a power loss could drop.
     * Host-only — a browser uses the {@link PendingLog} overload.
     */
    @com.humanfactor.emf.repository.GwtIncompatible
    public void enableDurability(Path dir, DurabilityMode mode) {
        enableDurability(new FilePendingLog(dir, mode == DurabilityMode.SYNC_EACH));
    }

    /** Forces any group-committed pending records to disk (a power-loss sync point; else a no-op). */
    public void flush() {
        if (log != null) {
            log.flush();
        }
    }

    /**
     * Releases the durability resources: closes the {@code pending.log} file so the OS drops its handle (spec §14.2),
     * and makes the space <b>read-only</b>. Call it when the space is being discarded (a checkpoint-only space, or a
     * project being removed), never on a space that keeps recording — a change attempted afterwards is refused with
     * an {@link IllegalStateException} rather than made somewhere nothing reads (see {@link #requireOpen}).
     * {@link #enableDurability(PendingLog)} reopens it, because a space handed a fresh log is durable again.
     *
     * <p>Why this matters: an open pending-log handle keeps the file locked on Windows, which both defeats a
     * best-effort delete of the project's state directory (the file cannot be removed) and blocks re-materializing a
     * new project into the same directory (the leftover {@code pending.log} cannot be truncated). Closing the handle
     * first lets the delete succeed and the directory be reused. Idempotent and best-effort — a close failure is
     * swallowed (the OS reclaims the descriptor on process exit regardless); a space without durability is a no-op.
     */
    public void close() {
        PendingLog toClose = this.log;
        this.log = null;
        this.closed = true; // idempotent; from here the space is read-only (see requireOpen)
        if (toClose != null) {
            toClose.close(); // best-effort; the impl swallows a close failure (descriptor reclaimed at process exit)
        }
    }

    /**
     * Refuses a change to a closed space.
     *
     * <h2>Why this throws rather than doing what it can</h2>
     * It used to do what it could, which was nothing anyone could see. Every mutator here guards its durable half
     * with {@code if (log != null)}, and {@link #close()} sets that to null — so a {@code record} on a closed space
     * appended to this object's pending list, fired its change listeners, returned normally, and wrote nothing. The
     * operation existed, in one object that nothing else reads. Measured in {@code SpaceRecycleMeasurementTest}: the
     * pending log did not grow by a byte, and re-opening the project replayed the edits that had gone through the
     * live space and none of the one that had gone here.
     *
     * <p>The shape is worth naming because it is not specific to {@code record}: {@code canonizePending},
     * {@code dropLastRecorded}, {@code clearPending}, {@code clearCommitted} and the commit-token methods all keep
     * their in-memory and durable state in step under the same guard, and all of them silently stop doing so at
     * close. A closed space that accepts a change does not half-apply it — it applies it somewhere that is about to
     * be garbage.
     *
     * <p>A caller that hits this is holding a space across a close, which is the bug. {@code ProjectSpace} is a
     * materialization, not an identity: {@code ProjectSpaceView.open()} builds one and {@code close()} discards it,
     * so the space to record into is the one the node hands out <em>now</em>. Failing loudly here is what makes that
     * mistake findable; the alternative is an edit the user made, saw applied, and will not find again.
     *
     * <p>Reads stay open deliberately. A discarded space is still a perfectly good value to inspect — what is
     * pending, what version it was on — and refusing that would break teardown paths that only ask questions.
     */
    private void requireOpen(String change) {
        if (closed) {
            throw new IllegalStateException("cannot " + change + " on a closed project space (" + projectId
                    + "): its durable pending log has been released, so the change would exist in this object's "
                    + "memory and nowhere else. Resolve the space through its ProjectSpaceView at each use rather "
                    + "than holding one across a close.");
        }
    }

    /**
     * Recovers a project space from a durable {@link PendingLog} (spec §14.2) — the portable recovery entry
     * (ADR 0015 phase 2): reads the header and pending log, replays the pending operations onto {@code baseState} to
     * reconstruct the pre-crash local state, and re-attaches the log. The browser passes an IndexedDB/OPFS log.
     */
    public static ProjectSpace recover(PendingLog pendingLog, Project baseState) {
        PendingLogHeader header = pendingLog.readHeader();
        ProjectSpace ps = new ProjectSpace(header.projectId(), baseState, header.baseVersion());
        List<AbstractOperation> recovered = pendingLog.readAll();
        for (AbstractOperation op : recovered) {
            ps.pending.add(op);
            op.apply(baseState); // rebuild local state = base + pending
        }
        ps.log = pendingLog;
        // A commit token is meaningful only while a pending batch is uncommitted. Empty pending with a
        // lingering token means a crash between clearing the pending log and clearing the token on a
        // confirmed commit — normalize it away so the next batch cannot reuse (and be deduped to) it.
        ps.mergedFrom = header.mergedFrom();
        ps.commitToken = recovered.isEmpty() && header.mergedFrom() == null || header.commitToken() == null
                ? null : new CommitToken(header.commitToken());
        return ps;
    }

    /**
     * Filesystem convenience for {@link #recover(PendingLog, Project)}: recovers from the durability directory
     * {@code dir}. Host-only — a browser uses the {@link PendingLog} overload.
     */
    @com.humanfactor.emf.repository.GwtIncompatible
    public static ProjectSpace recover(Path dir, Project baseState) {
        return recover(new FilePendingLog(dir, true), baseState);
    }

    private void writeHeader() {
        log.writeHeader(projectId, baseVersion, commitToken == null ? null : commitToken.value(), mergedFrom);
    }

    /**
     * Makes the durable log match the pending batch, as one all-or-nothing step.
     *
     * <p>This was {@code clear()} then an {@code append()} per operation, and the gap between them was a window in
     * which the log was durably empty while the batch existed only in memory. A power loss there recovered zero
     * operations from a three-edit batch — measured on all three callers, not reasoned about, in
     * {@code PowerLossDuringRewriteTest}. {@link PendingLog#rewrite} is the seam that can close it, because only
     * the store knows how to swap its own contents atomically.
     */
    private void rewriteLog() {
        log.rewrite(pending);
    }
}
