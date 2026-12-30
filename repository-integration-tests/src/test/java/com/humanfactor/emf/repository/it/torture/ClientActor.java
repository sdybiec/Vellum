package com.humanfactor.emf.repository.it.torture;

import com.humanfactor.emf.repository.model.StructureFacts;
import com.humanfactor.emf.repository.api.CheckoutResult;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.client.ApiChangeRecorder;
import com.humanfactor.emf.repository.client.PowerLossLog;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.client.SynchronizationController;
import com.humanfactor.emf.repository.client.SyncResults.CommitResult;
import com.humanfactor.emf.repository.client.SyncResults.UpdateResult;
import com.humanfactor.emf.repository.it.torture.EditGenerator.OpKind;
import com.humanfactor.emf.repository.merge.HeadlessMergePolicy;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.merge.PreferLocalPolicy;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.version.VersionId;

import com.humanfactor.emf.repository.client.workspace.SyncRetry;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Random;

/**
 * One simulated user (design note §"Recommended shape", item 2). Wraps the trio — a
 * {@link ProjectSpace} holding the local model + pending ops, an {@link ApiChangeRecorder} that turns edits into
 * operations, and a {@link SynchronizationController} over a pluggable {@link Backend} (an in-process service in
 * Tier&nbsp;A, an HTTP client over Jetty in Tier&nbsp;C). Edits are neutral
 * (metamodel-agnostic) here; the EMF driver ({@code NotificationChangeRecorder}/{@code CommandStackChangeRecorder})
 * is the other realization of the same edit intents and is deferred to a later increment.
 *
 * <p>{@link #sync} is the standard optimistic-commit-with-rebase loop: commit; if the base moved under us
 * ({@code REJECTED}), rebase pending onto the new head via {@link PreferLocalPolicy} and retry. This is what drives
 * divergent actors back to a single history and is exactly where a merge is exercised on every collision.
 *
 * <p>When a {@code durabilityDir} is set (the crash/restart axis), the pending log is mirrored to disk, and
 * {@link #crashAndRecover} models a process crash + restart: the live {@link ProjectSpace} is discarded and rebuilt
 * from the durable log via {@link ProjectSpace#recover}, replaying the recovered pending onto the base version's
 * snapshot. The recovered actor keeps editing and must still converge — the offline crash-recovery path (spec §14.2)
 * exercised end to end. {@link #powerCut} is the harder half of the same axis: the machine stops <em>during</em> a
 * durable write sequence rather than between logical steps.
 */
final class ClientActor {

    /**
     * Prefer-local, plus a tally of the decisions that exist <b>only</b> because of the opposite overlay.
     *
     * <h2>Why the tally, and why it is this narrow</h2>
     * Installing the overlay and watching a run stay green proves nothing about the overlay: a workload that
     * never contends an opposite endpoint is green either way, which is the §2.3 shape this repository catalogues
     * — a control reached by nothing, passing. So a run has to be able to say the overlay <em>fired</em>.
     *
     * <p>Counting every decision would not say it: deletes, same-feature writes and reparents all produce
     * decisions of their own. This counts only decisions where some operation on either side carries the
     * bidirectional opposite the generator mints, which is a shape no other kind in the catalog produces.
     */
    private static final class OppositeCountingPolicy implements HeadlessMergePolicy {
        private final HeadlessMergePolicy delegate = new PreferLocalPolicy();
        private final java.util.concurrent.atomic.AtomicInteger graded =
                new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public com.humanfactor.emf.repository.merge.MergeChoice decide(
                com.humanfactor.emf.repository.merge.Decision decision) {
            if (namesTheOpposite(decision.localOperations()) || namesTheOpposite(decision.incomingOperations())) {
                graded.incrementAndGet();
            }
            return delegate.decide(decision);
        }

        private static boolean namesTheOpposite(java.util.List<AbstractOperation> ops) {
            for (AbstractOperation op : ops) {
                if (op instanceof com.humanfactor.emf.repository.operation.ReferenceOperation ref
                        && ref.bidirectional()
                        && EditGenerator.BIDI_OPPOSITE.equals(ref.oppositeFeature())) {
                    return true;
                }
            }
            return false;
        }
    }

    private static final OppositeCountingPolicy REBASE_POLICY = new OppositeCountingPolicy();

    /** Decisions this JVM's merges graded because of the opposite overlay; see {@link OppositeCountingPolicy}. */
    static int oppositeDecisions() {
        return REBASE_POLICY.graded.get();
    }

    /** Zeroes the tally so one scenario's count cannot be read as another's. */
    static void resetOppositeDecisions() {
        REBASE_POLICY.graded.set(0);
    }
    private static final int MAX_ATTEMPTS = 16;

    /**
     * The waiting policy for {@link #trySync}, which is the only sync on this actor that races anyone.
     *
     * <p>{@link #sync} deliberately does not use it. Both of that method's callers — {@code TortureHarness}, which
     * is single-threaded throughout, and {@code BarrierRunner}'s final drain, which runs after the pool is joined —
     * are uncontended by construction, so head cannot move underneath the loop and a rejection is answered by one
     * rebase. A backoff there would buy nothing and cost a real delay on every scheduled seed.
     *
     * <p>{@code trySync} is the opposite case: {@code BarrierRunner} lines every actor up on a barrier expressly so
     * their commits collide, which is the shape measured leaving 98 of 100 contenders landing nothing when the
     * retry does not wait. The bounds are tighter than {@link SyncRetry#defaults} because this is a best-effort
     * round — losing it is contention, not failure, and the pending carries forward to the next round or the final
     * drain. What the wait buys is that a round produces commits rather than only rebase churn.
     */
    private static final SyncRetry CONTENDED_ROUND = SyncRetry.defaults()
            .withDeadline(Duration.ofSeconds(5))
            .withBackoff(Duration.ofMillis(1), Duration.ofMillis(25));

    /**
     * The arming window for a power cut, in durable writes into the sync.
     *
     * <p>The step drives {@link #trySync}, not a bare commit, so the window has to span both of its halves. A
     * commit that lands makes about four durable writes — the header that records the in-flight commit token, then
     * the trim, the base-version update and the token clear once the server confirms. A commit that is rejected
     * instead rebases, and a rebase replaces the whole log with the merged batch and moves the base. Ten reaches
     * comfortably into a second attempt; a draw past the end of the sequence simply means the cut never fires,
     * which the step handles and the run's tally records.
     *
     * <p>Driving the rebase path matters and is not incidental. The commit path deliberately canonizes a
     * <em>copy</em> and leaves the durable log untouched until the server confirms, so the only log rewrite it
     * makes is one the server has already accepted the batch for. The rebase is where the log is replaced with
     * work the server does <b>not</b> have — the most exposed instant in a client's life, and the one this axis
     * reached first ({@code PowerLossDuringRebaseTest}).
     */
    private static final int COMMIT_WRITE_WINDOW = 10;

    /**
     * The arming window for a node death, in database statements into the sync.
     *
     * <p>Measured rather than guessed: a fleet commit is ten statements, of which the ninth inserts the version
     * row and the tenth moves the branch head ({@code NodeDeathDuringCommitTest} walks them). Twelve reaches past
     * the end of that sequence so the window covers the reads before the writes, the torn middle, and the point
     * after the commit is complete but before its token is recorded — three quite different things for a client to
     * retry into. A draw past the end simply means the node survives, which the tally records.
     */
    private static final int NODE_DEATH_WINDOW = 12;

    private final String name;
    private final int index;
    private final int count;
    private final boolean adversarial;
    private final Backend backend;
    private final String projectId;
    private final Path durabilityDir; // null unless the crash/restart axis is on
    private final boolean fineGrainedGate; // ScenarioSpec#withFineGrainedGate: the gate and merger a live workbench uses

    private final ProjectSpace space;
    private final PowerLossLog log; // null unless durability is on; disarmed except during a power-cut step
    private final SynchronizationController controller;
    private final ApiChangeRecorder recorder;
    private final EditGenerator generator;

    private int commits;
    private int rebases;
    private int recoveries;
    private int powerCuts;
    private int nodeDeaths;
    private int lostAnswers;

    private ClientActor(String name, int index, int count, boolean adversarial, Backend backend,
                        String projectId, Path durabilityDir, boolean fineGrainedGate, ProjectSpace space,
                        PowerLossLog log, SynchronizationController controller, ApiChangeRecorder recorder,
                        EditGenerator generator) {
        this.name = name;
        this.fineGrainedGate = fineGrainedGate;
        this.index = index;
        this.count = count;
        this.adversarial = adversarial;
        this.backend = backend;
        this.projectId = projectId;
        this.durabilityDir = durabilityDir;
        this.space = space;
        this.log = log;
        this.controller = controller;
        this.recorder = recorder;
        this.generator = generator;
    }

    /** Checks the project out into a fresh local {@link ProjectSpace} and installs a neutral recorder + generator. */
    static ClientActor checkout(String name, String projectId, Backend backend, int index, int count,
                                boolean adversarial, Path durabilityDir, boolean fineGrainedGate) {
        CheckoutResult co = backend.checkout(projectId);
        ProjectSpace space = new ProjectSpace(projectId, co.project(), co.version());
        PowerLossLog log = null;
        if (durabilityDir != null) {
            // SYNC_EACH: each recorded op is durable before it is used. Wrapped but DISARMED — a disarmed decorator
            // forwards every call unchanged, so a run without power cuts behaves exactly as it did without it.
            log = PowerLossLog.overFilesystem(durabilityDir, true);
            space.enableDurability(log);
        }
        SynchronizationController controller = controllerFor(backend, space, name, index, fineGrainedGate);
        // The same containment declaration the generator edits under, so a delete cascades exactly as far as
        // the model says it owns. EditGenerator.CONTAINMENT is the single definition both sides read.
        ApiChangeRecorder recorder = new ApiChangeRecorder(EditGenerator.CONTAINMENT);
        recorder.install(space);
        EditGenerator generator = new EditGenerator(space, recorder, name, index, count, adversarial);
        return new ClientActor(name, index, count, adversarial, backend, projectId, durabilityDir, fineGrainedGate,
                space, log, controller, recorder, generator);
    }

    /**
     * Models a crash + restart: discard the live {@link ProjectSpace} and rebuild it from the durable pending log.
     * The recovered space replays its pending onto the base version's snapshot (fetched fresh from the server), so
     * the actor resumes with exactly the work it had recorded before the crash. Coverage and the commit/rebase tallies
     * carry over. A no-op when durability is off.
     */
    ClientActor crashAndRecover() {
        if (durabilityDir == null) {
            return this;
        }
        space.close(); // release the log handle — the OS would reclaim it on a real crash
        return restart(recoveries + 1, powerCuts);
    }

    /**
     * Releases this actor's durable log handle at the end of a run — not housekeeping, a portability fix.
     *
     * <p>{@code TortureHarness.run} deletes the scenario's durability tree in a {@code finally}, and a delete of a
     * file this JVM still holds open succeeds on Linux and is refused on Windows with {@code AccessDeniedException}.
     * Every scenario with {@code crashProbability > 0} leaves a live space holding {@code pending.log}, so without
     * this the whole crash axis fails at cleanup on Windows while being invisible here. See
     * {@code OpenHandleHygieneTest} for the detector, and note that this one was found by looking rather than by a
     * report — the reported failure was in an earlier module, so the build never reached this to fail on it.
     */
    void close() {
        space.close();
    }

    /**
     * Models a <b>power cut</b>: the machine stops partway through a durable write sequence, not between steps.
     *
     * <h2>Why this is a different fault from {@link #crashAndRecover}</h2>
     * A crash step is {@code ProjectSpace.close()} called from the scheduler, so it can only land where the harness
     * already is — between logical operations, with every write sequence run to completion. The durable state it
     * leaves behind is therefore always one the code meant to leave behind, and the recovery it exercises is the easy
     * one. The interesting states are the ones no line of code names: a canonize that replaced the log but has not
     * updated the header, a confirmed commit that trimmed the batch but has not advanced the base, a burst of edits
     * of which some are on disk and some are not. Only a fault scheduled from <em>inside</em> the log reaches those,
     * which is what {@code PowerLossLog} is for.
     *
     * <h2>Why the edit burst is recorded before the log is armed</h2>
     * The burst could be cut into, and at first it was. But an edit burst is N independent appends with no invariant
     * between them: losing a suffix of it is by definition a correct outcome, and a fault that lands there is
     * indistinguishable from one that lands anywhere else in it. The multi-write sequences — the ones where the
     * durable state is momentarily something no line of code names — are all in the sync: the confirmed-commit
     * transition that trims the batch and advances the base, and the rebase that swaps the batch for its merged
     * re-expression. So the burst is recorded unarmed and the fault is spent on the sync.
     *
     * <h2>What this axis can and cannot see</h2>
     * It asserts convergence, and convergence catches a recovered client that comes back <em>wrong</em> — the
     * confirmed-commit ordering defect ({@code PowerLossBetweenHeaderAndLogTest}) fails this file's scenarios when
     * reintroduced. It cannot catch a client that comes back merely <em>poorer</em>: a client that lost work simply
     * commits less, every replica still agrees, and the head is still the serial replay of what the server accepted.
     * <b>Silent data loss is invisible to a convergence oracle by construction</b> — measured, not assumed, by
     * reverting the atomic {@code PendingLog.rewrite} and watching every scenario here stay green.
     *
     * <p>That is why the loss windows have their own direct tests rather than being left to this axis, and why
     * finding a new one is still an investigation rather than a run: this step is what put a fault inside a rebase
     * for the first time, and the loss it exposed there needed {@code PowerLossDuringRebaseTest} written to state it.
     *
     * <p>What it deliberately does <em>not</em> model is a torn individual write: the fault fires after the delegate
     * call returns, so every file on disk is a file some write finished. A half-written record is a different fault
     * with its own coverage ({@code DurablePendingLog}'s torn-tail discard); mixing the two here would make a failure
     * ambiguous about which of them produced it.
     *
     * <p>A no-op when durability is off.
     */
    ClientActor powerCut(long seed, int edits, LogMessage message) {
        if (durabilityDir == null || log == null) {
            return this;
        }
        generator.emit(edits, seed); // unarmed: everything pending below is durably acknowledged work

        log.arm(1 + new Random(seed).nextInt(COMMIT_WRITE_WINDOW));
        try {
            trySync(message); // the real commit path, rebase loop included — see COMMIT_WRITE_WINDOW
        } catch (PowerLossLog.PowerLoss cut) {
            // The point of the step. Anything else propagates: a power cut must not be a licence to swallow.
        }
        boolean fired = log.lost();
        space.close(); // the handle is this JVM's; a real power cut needs no close, a test pretending to be one does

        return restart(recoveries + 1, powerCuts + (fired ? 1 : 0));
    }

    /**
     * Models the actor's <b>server</b> stopping mid-request and being restarted underneath it.
     *
     * <h2>Why this is not another client fault</h2>
     * Every other fault the harness injects is the actor's own: it closes its space, or its own durable log stops
     * existing. Those are faithful and they all share a blind spot — the server is never the thing that breaks. A
     * fleet exists precisely so one machine can go down while the others carry on, and the interesting question is
     * what a client sees when its node stops halfway through writing something: whether the work landed, whether
     * it can tell, and whether retrying repeats it.
     *
     * <p>So the step arms the node for a seeded number of database statements and then makes the actor sync
     * through it. The node stops wherever that lands — before the version row, between the version row and the
     * branch head, after both and before the idempotency token — and the actor is left in exactly the ignorance a
     * real client has: an error that says nothing about whether the commit was taken.
     *
     * <h2>The restart, and why the retry is the assertion</h2>
     * A replacement node starts on the same shared database, carrying none of the dead one's memory, and the actor
     * simply syncs again — the ordinary retry, with the same pending batch and the same commit token. That retry
     * is where the fleet's exactly-once claim is actually tested: it either commits, or is refused for a stale base
     * because the first attempt landed, or is deduplicated by its token. What it must not do is put the work in
     * history twice or lose it, and the {@link ConvergenceOracle} at the end of the run is what says which happened.
     *
     * <p>A no-op on a substrate with no node to kill, which is every tier but the JDBC fleet. That is deliberate
     * and visible: the tally counts deaths that actually happened, so a test that asks for them on the wrong tier
     * fails rather than passing on a fault that was never injected.
     */
    ClientActor nodeDeath(long seed, LogMessage message) {
        if (!backend.canKillNode()) {
            return this;
        }
        backend.armNodeDeath(1 + new Random(seed).nextInt(NODE_DEATH_WINDOW));
        try {
            trySync(message);
        } catch (RuntimeException died) {
            // The node stopped. Whether the commit was taken first is exactly what the actor cannot know.
        }
        boolean fired = backend.nodeDied();
        backend.restartNode();
        if (fired) {
            nodeDeaths++;
            // The ordinary retry a client makes when a request failed for reasons it cannot interpret. It carries
            // the same pending batch and the same commit token, which is the whole exactly-once mechanism.
            try {
                trySync(message);
            } catch (RuntimeException stillFailing) {
                // A restarted node that still refuses is a real failure; let the final drain surface it, where a
                // non-converging actor is reported against the oracle rather than as a bare exception here.
            }
        }
        return this;
    }

    /**
     * Rebuilds this actor from whatever is durably on disk — the shared body of both fault steps.
     *
     * <p>The base version comes from the <b>durable header</b>, not from the discarded space's memory. For a clean
     * close those agree; after a power cut they need not, and reading the header is the only honest choice, because a
     * restarted process has no memory to consult. The fresh log is wrapped again so a later step can arm it.
     */
    private ClientActor restart(int newRecoveries, int newPowerCuts) {
        PowerLossLog freshLog = PowerLossLog.overFilesystem(durabilityDir, true);
        VersionId base = freshLog.readHeader().baseVersion();
        Project baseState = backend.checkoutVersion(projectId, base).project();
        ProjectSpace recovered = ProjectSpace.recover(freshLog, baseState);
        ApiChangeRecorder newRecorder = new ApiChangeRecorder(EditGenerator.CONTAINMENT);
        newRecorder.install(recovered);
        // Through the one factory, which a restart used to bypass: it built a bare controller, so an actor that had
        // crashed merged without the opposite overlay its checkout installed, for the rest of the run.
        SynchronizationController newController = controllerFor(backend, recovered, name, index, fineGrainedGate);
        EditGenerator newGenerator = new EditGenerator(recovered, newRecorder, name, index, count, adversarial);
        newGenerator.counts().putAll(generator.counts()); // preserve catalog coverage across the restart
        newGenerator.resumeCreatedIdsFrom(generator);    // …and the created-id mark, which the checkout understates
        ClientActor resumed = new ClientActor(name, index, count, adversarial, backend, projectId, durabilityDir,
                fineGrainedGate, recovered, freshLog, newController, newRecorder, newGenerator);
        resumed.commits = commits;
        resumed.rebases = rebases;
        resumed.recoveries = newRecoveries;
        resumed.powerCuts = newPowerCuts;
        return resumed;
    }

    /** Records a seeded burst of edits across the full operation catalog into the local pending list. */
    void edit(int count, long seed) {
        generator.emit(count, seed);
    }

    /** Per-kind coverage of the operations this actor has generated (for the catalog-coverage assertion). */
    Map<OpKind, Integer> coverage() {
        return generator.counts();
    }

    /**
     * Optimistic commit with rebase-on-reject; returns the terminal commit status.
     *
     * <p>A commit whose answer goes missing ({@code LyingEndpoint.LostAnswer}) is retried rather than propagated,
     * because that is what a real client does and because the retry is the whole point of the fault. The pending
     * batch and its idempotency token both survive the throw — {@code doCommit} only clears them once the server
     * confirms — so the retry either commits fresh or is de-duplicated against the version the lost answer was
     * announcing. Treating it as a failure here would test nothing except that an exception propagates.
     *
     * <p><b>This loop does not back off, and that is deliberate.</b> Every caller is uncontended: {@code
     * TortureHarness} is single-threaded end to end, and {@code BarrierRunner} calls this only in its final drain,
     * after the thread pool has been joined. Head therefore cannot move underneath the loop, so a rejection is
     * answered by exactly one rebase and the next attempt lands. See {@link #CONTENDED_ROUND} for the loop on this
     * class that does race, and {@link #trySync}, which uses it.
     */
    CommitResult.Status sync(LogMessage log) {
        // RETRY-POLICY: none, because this loop cannot race. TortureHarness is single-threaded end to end and
        // BarrierRunner calls this only in its final drain, after the pool is joined — so head cannot move under
        // the loop and one rebase settles a rejection. The cap is a stuck-detector; trySync is the contended twin.
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            CommitResult result;
            try {
                result = controller.commit(log);
            } catch (LyingEndpoint.LostAnswer lost) {
                lostAnswers++;
                continue; // the token makes the retry safe; whether the commit landed is exactly what is untestable
            }
            switch (result.status()) {
                case COMMITTED -> {
                    commits++;
                    return CommitResult.Status.COMMITTED;
                }
                case NOTHING_TO_COMMIT -> {
                    return CommitResult.Status.NOTHING_TO_COMMIT;
                }
                case REJECTED -> {
                    controller.update(REBASE_POLICY); // base moved: rebase pending onto head, then retry the commit
                    rebases++;
                }
            }
        }
        throw new IllegalStateException(name + " did not converge its commit within " + MAX_ATTEMPTS + " attempts");
    }

    /**
     * Best-effort optimistic commit for a <b>contended</b> round (real-thread {@link BarrierRunner}): the same
     * commit-then-rebase loop as {@link #sync}, but bounded by {@link #CONTENDED_ROUND} and it does <em>not</em>
     * throw when the budget is spent — under many actors racing the same base, losing every attempt this round is
     * contention, not a bug. The pending simply carries forward and lands in a later round or the single-threaded
     * final drain (which uses {@link #sync}, where convergence <em>is</em> required). Confined to this actor's own
     * thread, so the {@code commits}/{@code rebases} tallies stay single-writer.
     *
     * <p>This is the one loop on this actor that waits, and it waits because it is the one that races. It spun for
     * a long time: a fixed sixteen immediate attempts against N actors released from a barrier together, which is
     * the shape that produced the 98-in-100 measurement. Nothing failed as a result — the final drain converges
     * everything regardless — which is exactly why it survived so long. What it cost was the meaning of the tally:
     * a contended round reported mostly rebases and few commits, so the harness under-exercised the commit path it
     * exists to contend on.
     */
    CommitResult.Status trySync(LogMessage log) {
        SyncRetry.Budget budget = CONTENDED_ROUND.begin();
        while (budget.mayAttempt()) {
            budget.attempted();
            CommitResult result;
            try {
                result = controller.commit(log);
            } catch (LyingEndpoint.LostAnswer lost) {
                lostAnswers++;
                continue; // see sync(): retrying is the client behaviour the token exists to make safe
            }
            if (result.status() == CommitResult.Status.COMMITTED) {
                commits++;
                return CommitResult.Status.COMMITTED;
            }
            if (result.status() == CommitResult.Status.NOTHING_TO_COMMIT) {
                return CommitResult.Status.NOTHING_TO_COMMIT;
            }
            controller.update(REBASE_POLICY); // base moved: rebase pending onto head, then wait and retry
            rebases++;
            if (!budget.pause()) {
                break; // interrupted: let the shutdown stand rather than turning it into another attempt
            }
        }
        return CommitResult.Status.REJECTED; // lost the race this round — carry pending forward, no failure
    }

    /**
     * The controller an actor syncs through, built in one place for a checkout and a restart alike.
     *
     * <p><b>Default: {@code AlwaysConflictDetection}</b>, the conservative torture choice: every concurrent commit
     * forces the rebase/merge path. The opposite dimension goes on the merger only, which that gate allows because
     * it blocks on any contention at all and so can never wave through what the merger would stop — the
     * precondition {@code withMergeOpposites} enforces. {@code EditGenerator.SINGLE_VALUED_OPPOSITES} is the
     * declaration the generator mints its claims under.
     *
     * <p><b>With the fine-grained gate</b> (the gate a live workbench uses): one reservation-backed detector, over the
     * same opposites, drives both the gate and the merger, through the unified-wiring constructor, so the two cannot
     * disagree about what is a conflict.
     */
    private static SynchronizationController controllerFor(Backend backend, ProjectSpace space, String name, int index,
                                                           boolean fineGrainedGate) {
        if (!fineGrainedGate) {
            return new SynchronizationController(backend.endpoint(), space)
                    .withMergeOpposites(EditGenerator.SINGLE_VALUED_OPPOSITES)
                    .withStructure(structureFor(index));
        }
        return new SynchronizationController(backend.endpoint(), space,
                com.humanfactor.emf.repository.version.Branch.DEFAULT,
                com.humanfactor.emf.repository.conflict.ConflictDetector.reservationBacked(
                        com.humanfactor.emf.repository.conflict.FeatureConflictPolicy.defaults(),
                        EditGenerator.SINGLE_VALUED_OPPOSITES),
                "torture-" + name).withStructure(structureFor(index));
    }

    /**
     * What an actor's merges know of the model. Every other actor knows its structure and merges versions; the rest merge
     * operations, as a client with rules of its own does, or one of an older release. All of them have to agree with the
     * server. {@code -Dvellum.torture.merge=versions} or {@code operations} makes them all alike.
     */
    private static StructureFacts structureFor(int index) {
        String merge = System.getProperty("vellum.torture.merge", index % 2 == 0 ? "versions" : "operations");
        return merge.equals("versions") ? EditGenerator.STRUCTURE : null;
    }

    private static final java.util.concurrent.atomic.AtomicInteger APPLIED_UNDER_PENDING =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger GATED_TO_MERGE =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * What a workbench's auto-update does when a version lands: a plain update, which the gate lets through when
     * nothing incoming touches what this actor has pending, so the span is applied <em>under</em> its pending edits;
     * and the merge only when the gate reports a conflict, as the Merge Wizard would. The first of those is the path
     * the fine-grained gate exists for, and the one no other step of this harness takes: every other update here
     * either merges or runs with nothing pending.
     */
    void autoUpdate() {
        boolean dirty = space.hasPendingOperations();
        UpdateResult result = controller.update();
        if ((result.status() == UpdateResult.Status.UPDATED || result.status() == UpdateResult.Status.MERGED) && dirty) {
            APPLIED_UNDER_PENDING.incrementAndGet();
        } else if (result.status() == UpdateResult.Status.CONFLICT) {
            GATED_TO_MERGE.incrementAndGet();
            controller.update(REBASE_POLICY);
            rebases++;
        }
    }

    /** Updates this JVM's actors applied under pending edits, since the last reset; see {@link #autoUpdate}. */
    static int appliedUnderPending() {
        return APPLIED_UNDER_PENDING.get();
    }

    /** Auto-updates the gate sent to a merge, since the last reset. */
    static int gatedToMerge() {
        return GATED_TO_MERGE.get();
    }

    /** Zeroes the auto-update tallies, with {@link #resetOppositeDecisions}, so one scenario's are not another's. */
    static void resetAutoUpdateTallies() {
        APPLIED_UNDER_PENDING.set(0);
        GATED_TO_MERGE.set(0);
    }

    /** Pulls forward to the current head; used in the final drain, where pending is already empty. */
    void drainToHead() {
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            if (controller.update().status() == UpdateResult.Status.UP_TO_DATE) {
                return;
            }
        }
        throw new IllegalStateException(name + " did not reach head within " + MAX_ATTEMPTS + " updates");
    }

    String name() {
        return name;
    }

    Project project() {
        return space.project();
    }

    boolean dirty() {
        return space.hasPendingOperations();
    }

    int commits() {
        return commits;
    }

    int rebases() {
        return rebases;
    }

    int recoveries() {
        return recoveries;
    }

    /**
     * How many power cuts actually <em>fired</em> on this actor — not how many were scheduled.
     *
     * <p>The distinction is the anti-vacuity check for the whole axis. A cut armed for more durable writes than the
     * step goes on to make never trips, and the step then degenerates into an ordinary restart; a run where that
     * happened every time would pass while testing nothing new. The tally counts trips, so a test can insist the fault
     * was reached.
     */
    int powerCuts() {
        return powerCuts;
    }

    /**
     * How many of this actor's node deaths actually <em>fired</em> — not how many were scheduled.
     *
     * <p>The anti-vacuity witness for the axis, and it does double duty: a scenario that asks for node deaths on a
     * substrate with no nodes to kill scores zero here rather than silently running an ordinary sync, so the
     * mistake shows up as a failing tally instead of a green run that tested nothing.
     */
    int nodeDeaths() {
        return nodeDeaths;
    }

    /**
     * Commits whose answer went missing and were retried — the anti-vacuity witness for the lost-answer axis.
     *
     * <p>Counts both flavours, because a client cannot tell them apart and neither can this. What separates them
     * is whether the server had already committed, and {@code LyingEndpoint} keeps that tally on its own side.
     */
    int lostAnswers() {
        return lostAnswers;
    }
}
