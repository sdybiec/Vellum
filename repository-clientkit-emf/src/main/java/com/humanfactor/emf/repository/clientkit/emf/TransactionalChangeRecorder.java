package com.humanfactor.emf.repository.clientkit.emf;

import com.humanfactor.emf.repository.client.ChangeRecorder;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.Canonization;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.FeatureOperation;

import org.eclipse.emf.common.notify.Notification;
import org.eclipse.emf.ecore.xmi.XMIResource;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Transaction-boundary {@link ChangeRecorder} (spec §5.4): records the <b>net</b> change of a committed EMF
 * transaction as a single operation batch. It completes the trio of notification-observing recorders, differing
 * in where the boundary falls and how much intra-boundary churn it collapses:
 *
 * <ul>
 *   <li>{@link NotificationChangeRecorder} — one operation per notification, as each fires;</li>
 *   <li>{@link CommandStackChangeRecorder} — one composite per command-stack command;</li>
 *   <li>this — the net change of a whole <em>transaction</em>, as one composite.</li>
 * </ul>
 *
 * <p>The transaction is the natural batch boundary for high-volume or programmatic editing: however many
 * fine-grained changes a transaction makes, it becomes one composite → one pending append → <b>one durable
 * write</b> (spec §14.2), instead of one durable write per notification. Because the batch is translated at the
 * boundary against the transaction's committed state, an element created within the transaction is captured
 * with its <em>final</em> state and the redundant intra-transaction edits to it are dropped — so a value set
 * five times, or a child added then removed, costs only what survives. All three recorders replay to the same
 * state; this one records the fewest operations.
 *
 * <p><b>EMF Transaction wiring.</b> This class is pure over EMF core; the transaction binding is a one-line
 * post-commit listener the caller registers on a {@code TransactionalEditingDomain}:
 *
 * <pre>{@code
 *   domain.addResourceSetListener(new ResourceSetListenerImpl() {
 *       @Override public void resourceSetChanged(ResourceSetChangeEvent event) {
 *           recorder.recordTransaction(event.getNotifications());
 *       }
 *   });
 * }</pre>
 *
 * {@code resourceSetChanged} fires only on <em>commit</em>, carrying the transaction's net notifications, so
 * rolled-back work is never recorded. {@code org.eclipse.emf.transaction} is not bundled — it is a
 * provided/opt-in dependency like the rest of the EMF layer — so that four-line listener lives in the consumer
 * that has EMF Transaction on its classpath; everything below the boundary is EMF-core only.
 *
 * <p>Enable {@link #coalescing()} to additionally canonize each batch (spec §5.3): the net change also merges
 * repeated edits to <em>pre-existing</em> elements (three sets to the same feature → one), the finest-grained
 * high-arrival-rate optimization. Off by default; the commit-time canonization both recorders share already
 * collapses the rest.
 */
public final class TransactionalChangeRecorder implements ChangeRecorder {

    private final XMIResource resource;
    private final NotificationTranslator translator;
    private Supplier<ProjectSpace> projectSpace;
    /** Nesting depth, not a flag — see {@link com.humanfactor.emf.repository.client.ChangeRecorder#suspend()}. */
    private int suspendDepth;
    private long droppedWhileSuspended;
    private java.util.function.Consumer<AbstractOperation> droppedSink;
    private boolean coalesce;

    public TransactionalChangeRecorder(XMIResource resource) {
        this.resource = resource;
        this.translator = new NotificationTranslator(EmfElementIds.forResource(resource), resource);
    }

    /**
     * Additionally canonize each transaction's batch (spec §5.3) before it lands, merging repeated edits to
     * pre-existing elements into their net effect. Returns {@code this} for chaining.
     */
    public TransactionalChangeRecorder coalescing() {
        this.coalesce = true;
        return this;
    }

    @Override
    public void install(Supplier<ProjectSpace> projectSpace) {
        this.projectSpace = projectSpace;
        translator.startFrom(resource);
    }

    @Override
    public void uninstall() {
        // No live adapter to detach — recording is driven by recordTransaction, not by observing the model.
        // The caller removes its ResourceSetListener from the editing domain.
    }

    /**
     * Records a committed transaction's notifications as one net operation batch. Touch notifications are
     * skipped; a transaction that nets no change records nothing. More than one operation is grouped into a
     * {@link CompositeOperation}; a lone operation is recorded as-is (no singleton composite).
     */
    public void recordTransaction(Collection<? extends Notification> notifications) {
        if (isSuspended()) {
            // Applying an incoming remote update — don't echo it back as new local edits. Translated first so
            // the count is in operations: a transaction is an arbitrary batch, and "three transactions dropped"
            // says nothing a reader could compare against the size of the span being applied.
            for (Notification n : notifications) {
                if (!n.isTouch()) {
                    translator.translate(n, op -> {
                        droppedWhileSuspended++;
                        if (droppedSink != null) {
                            droppedSink.accept(op);
                        }
                    });
                }
            }
            return;
        }
        List<AbstractOperation> raw = new ArrayList<>();
        for (Notification n : notifications) {
            if (!n.isTouch()) {
                translator.translate(n, raw::add);
            }
        }
        List<AbstractOperation> net = netChange(raw);
        if (coalesce) {
            net = Canonization.canonize(net);
        }
        if (net.isEmpty()) {
            return;
        }
        AbstractOperation grouped = net.size() == 1 ? net.get(0) : new CompositeOperation(List.copyOf(net));
        ProjectSpace space = projectSpace.get();
        if (space.isInModelWork() && EmfProject.writesThrough(space, resource)) {
            return; // the space's own work on a live model, not an edit: see ProjectSpace#isInModelWork
        }
        if (!EmfProject.writesThrough(space, resource)) {
            // A copy of the space's project: the transaction changed only the copy, so the space needs it too. The
            // same rule as the other two recorders; see NotificationChangeRecorder#recordsOverACopy. A stale copy's
            // batch is refused, not applied: thrown to the caller's listener, with nothing applied or recorded.
            StaleEditException stale = StaleEdits.check(grouped, space.project(), StaleEdits.of(resource));
            if (stale != null) {
                throw stale;
            }
            grouped.apply(space.project());
        } else {
            EmfProject.observeWriteThrough(space, grouped); // see NotificationChangeRecorder#record
        }
        space.record(grouped);
    }

    /**
     * Drops operations made redundant by a create in the same transaction. An element created in this batch is
     * captured with its <em>final</em> state (attributes and references), so a later attribute/reference edit to
     * it is already reflected — replaying it again would, for example, add a multi-reference target twice. Edits
     * to elements that pre-date the transaction are kept as-is (their history is real); creates and deletes are
     * kept (a create/delete pair from the same transaction annihilates in canonization).
     */
    private static List<AbstractOperation> netChange(List<AbstractOperation> ops) {
        Set<ModelElementId> createdHere = new HashSet<>();
        List<AbstractOperation> kept = new ArrayList<>();
        for (AbstractOperation op : ops) {
            if (op instanceof CreateDeleteOperation cd && !cd.isDelete()) {
                createdHere.add(cd.modelElementId());
                kept.add(op);
            } else if (op instanceof FeatureOperation fo && createdHere.contains(fo.modelElementId())) {
                continue; // effect already captured in the element's create snapshot
            } else {
                kept.add(op);
            }
        }
        return kept;
    }

    /**
     * Stops recording transactions until {@link #resume()} — how a synchronizing client applies an incoming
     * remote update (which runs in its own transaction, firing notifications) without echoing it back as local
     * edits. Idempotent.
     */
    @Override
    public void suspend() {
        suspendDepth++;
    }

    /** Resumes recording after {@link #suspend()}. */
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

    /**
     * Counted per <em>operation</em> the dropped transactions would have produced, not per transaction, so the
     * number means the same thing here as on the notification recorder and the two can be compared.
     */
    @Override
    public long droppedWhileSuspended() {
        return droppedWhileSuspended;
    }

    @Override
    public void onDropped(java.util.function.Consumer<AbstractOperation> sink) {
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
}
