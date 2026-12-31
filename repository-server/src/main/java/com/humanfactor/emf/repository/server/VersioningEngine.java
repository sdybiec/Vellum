package com.humanfactor.emf.repository.server;

import com.humanfactor.emf.repository.api.AlreadyExistsException;
import com.humanfactor.emf.repository.api.PartitionRead;
import com.humanfactor.emf.repository.partition.PartitionScopedReads;
import com.humanfactor.emf.repository.server.persistence.LazySnapshotReads;
import com.humanfactor.emf.repository.server.persistence.PersistenceProvider;
import com.humanfactor.emf.repository.server.persistence.ProjectIncarnations;
import com.humanfactor.emf.repository.drift.HistoryChain;
import com.humanfactor.emf.repository.drift.ProjectDigest;
import com.humanfactor.emf.repository.server.snapshot.ConfigurableSnapshotPolicy;
import com.humanfactor.emf.repository.server.snapshot.SnapshotPolicy;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.drift.ProjectDigest;
import com.humanfactor.emf.repository.model.MetamodelsInUse;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.model.TypeNames;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Snapshot;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionHeader;
import com.humanfactor.emf.repository.version.VersionId;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

/**
 * Owns the version tree (spec §6.2): appends change packages, creates branches, and
 * materializes any version from the nearest ancestor snapshot plus replayed change
 * packages. Snapshot spacing (v0, every N versions, and at branch points) bounds
 * resolve cost.
 *
 * <p>This is the low-level engine. The optimistic {@code commit}/{@code update}/
 * {@code sync} protocols (spec §7) are layered on top in Phase 3.
 *
 * <p><b>Concurrency.</b> A <b>per-project</b> {@link ReentrantReadWriteLock} gives concurrent clients <b>snapshot-isolated</b>
 * reads: a mutation of project&nbsp;P ({@code commit}/{@code share}/…) holds P's write lock while it appends, and a read
 * of P ({@code resolve}/{@code getChanges}/{@code history}/…) holds P's read lock for its whole ancestor-chain walk, so
 * a reader never observes a half-applied append. Without this, a client's rebase reads (its {@code getChanges} chasing
 * {@code previous} links across several provider calls) could interleave a concurrent commit and see a torn snapshot —
 * the in-process cause of the torture harness's finding&nbsp;#5. The lock is <b>per project</b> so work on different
 * projects runs fully in parallel (only same-project read-vs-write is ordered); the shared project registry the
 * per-project locks don't cover is made safe in {@code InMemoryPersistenceProvider} (a synchronized, still-ordered
 * map). Many readers share a project's read lock; each lock is reentrant and every internal cross-call is same-project
 * read-within-read or read-within-write (a mutation's snapshot materialization calls {@code resolve}), never a
 * read-to-write upgrade, and no method spans two projects, so it cannot deadlock. Commits are also serialized per
 * project by the {@code CommitCoordinator} above this engine; this lock is orthogonal — it orders reads against writes.
 */
public final class VersioningEngine {

    private static final Logger LOG = LoggerFactory.getLogger(VersioningEngine.class);

    /**
     * The {@code limit} that means "the whole ancestry" — what {@link #history(String, String)} passes and what
     * every caller got before a listing could be bounded.
     *
     * <p>Zero rather than {@code Integer.MAX_VALUE}, so that a caller which computes a limit and arrives at
     * nothing gets the old behaviour instead of an empty list. "No limit" and "a limit of none" are the same
     * word in a caller's arithmetic and very different answers, and the safe one is the one that cannot silently
     * report an empty history.
     */
    public static final int NO_LIMIT = 0;

    private final PersistenceProvider provider;
    private final SnapshotPolicy snapshotPolicy;
    private final ProjectIncarnations incarnations = new ProjectIncarnations();
    private final ConcurrentHashMap<String, ReentrantReadWriteLock> projectLocks = new ConcurrentHashMap<>();
    private final AtomicLong preparedSnapshotFallbacks = new AtomicLong();

    /** One element-id set per project, at the version the commits are landing on. See {@link #elementIdsAt}. */
    private final Map<String, IdIndex> idIndex = new ConcurrentHashMap<>();

    private final AtomicLong elementIdIndexMisses = new AtomicLong();
    private com.humanfactor.emf.repository.observability.PerformanceMetrics metrics; // optional (spec §13.3)
    private Clock clock = Clock.systemUTC();

    public VersioningEngine(PersistenceProvider provider) {
        this(provider, 5);
    }

    /** Attaches the performance-metrics collector so {@code resolve} records replay depth (spec §13.3). */
    public VersioningEngine withMetrics(com.humanfactor.emf.repository.observability.PerformanceMetrics metrics) {
        this.metrics = metrics;
        return this;
    }

    public VersioningEngine(PersistenceProvider provider, int snapshotInterval) {
        this(provider, SnapshotPolicy.fixed(snapshotInterval));
    }

    /**
     * Uses a {@link SnapshotPolicy} to decide the snapshot interval per project (spec §6.2). Supply a
     * {@link ConfigurableSnapshotPolicy} to allow per-project overrides an operator can change at runtime;
     * the default is one fixed interval for every project.
     */
    public VersioningEngine(PersistenceProvider provider, SnapshotPolicy snapshotPolicy) {
        this.provider = provider;
        this.snapshotPolicy = snapshotPolicy;
    }

    /** The backing store — used by the service to persist per-project metadata (e.g. the metamodel id, ADR 0008). */
    public PersistenceProvider provider() {
        return provider;
    }

    /** This project's read/write lock, created on first use. */
    private ReentrantReadWriteLock lockFor(String projectId) {
        return projectLocks.computeIfAbsent(projectId, k -> new ReentrantReadWriteLock());
    }

    /** Substitutes the clock {@link #stamped} reads, for a test. */
    VersioningEngine withClock(Clock clock) {
        this.clock = clock;
        return this;
    }

    /**
     * {@code log} with this server's time if it carries none. A client with a clock of its own records when its user
     * committed, and that is kept as sent. The browser client leaves the time out for the server to record, and
     * until this did, a version it committed had none for any history to show.
     */
    private LogMessage stamped(LogMessage log) {
        return log == null || log.timestamp() != null ? log
                : new LogMessage(log.author(), clock.instant().truncatedTo(ChronoUnit.MILLIS), log.message());
    }

    /** Runs a read of {@code projectId} under its read lock (shared with other readers, excluded by a mutation of it). */
    private <T> T read(String projectId, Supplier<T> body) {
        ReentrantReadWriteLock lock = lockFor(projectId);
        boolean outermost = lock.getReadHoldCount() == 0 && !lock.isWriteLockedByCurrentThread();
        lock.readLock().lock();
        try {
            if (outermost) {
                forgetIfAnother(projectId);
            }
            return body.get();
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Runs a mutation of {@code projectId} under its write lock (exclusive of that project's readers and mutations). */
    private <T> T write(String projectId, Supplier<T> body) {
        ReentrantReadWriteLock lock = lockFor(projectId);
        boolean outermost = !lock.isWriteLockedByCurrentThread();
        lock.writeLock().lock();
        try {
            if (outermost) {
                forgetIfAnother(projectId);
            }
            return body.get();
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Drops what this node remembers of {@code projectId} if that is another project now: another node may have deleted the
     * one it knew and shared a new one, whose version ids are the same. Asked once per operation, at its start, and the
     * provider drops its cached versions on the same question.
     */
    private void forgetIfAnother(String projectId) {
        incarnations.check(projectId, () -> provider.incarnationOf(projectId), () -> {
            idIndex.remove(projectId);
            operationsSinceSnapshot.remove(projectId);
        });
    }

    /** The {@link PersistenceProvider#incarnationOf incarnation} that this node's last operation on the project found. */
    String incarnation(String projectId) {
        return incarnations.known(projectId);
    }

    /** Shares a project: creates its history with a first version (always snapshotted), v0 unless the id was used before. */
    public Version share(String projectId, Project initial, LogMessage log) {
        // v0's state is the caller's argument, so there is nothing to resolve and nothing to race: digest it
        // before taking the lock.
        //
        // The copy pins the state the digest describes, so a caller still holding `initial` cannot change the
        // thing being described between the digest and the snapshot that stores it. NOT COVERED BY A TEST, and
        // said plainly because the attempt is instructive: a test was written that mutated `initial` from a
        // provider hook and asserted the digest still matched the stored state, and it passed with the copy
        // removed as well. The hook fires at `createProject`, by which point `Snapshot.of` has already
        // deep-copied — the window this guards is between two statements with no seam in it, so nothing can
        // observe it from outside. Keeping the copy is a judgement, not a verified claim; it costs one deep
        // copy per project, once.
        Project stable = initial.copy();
        String digest = ProjectDigest.of(stable);
        return write(projectId, () -> {
            if (provider.hasProject(projectId)) {
                throw AlreadyExistsException.project(projectId);
            }
            // 0, unless the id has been used before: a client that still has a deleted project open must not find its
            // version in this one.
            int seq = provider.nextVersionNumber(projectId);
            VersionId id = VersionId.of("v" + seq);
            // The root's chain is EMPTY folded with an empty package — i.e. EMPTY itself. Stated rather than
            // left implicit: a client checking out the root and folding nothing must reach the same value, and
            // that only holds if the root is seeded from the named constant rather than from null.
            Version root = new Version(id, Branch.DEFAULT, seq, null, null,
                    new ChangePackage(List.of(), stamped(log)), Snapshot.of(stable, digest),
                    HistoryChain.EMPTY);
            provider.createProject(projectId, root);
            return root;
        });
    }

    /** Commits a change package to the head of the default branch. */
    public Version commit(String projectId, ChangePackage changePackage, LogMessage log) {
        return commit(projectId, Branch.DEFAULT, changePackage, log);
    }

    /**
     * Commits a change package to the head of the named branch, advancing it — preparing the snapshot outside
     * the write lock on the caller's behalf.
     *
     * <p>Callers that have already materialised the base (the optimistic path in {@code RepositoryService} does,
     * for validation) should call {@link #prepareSnapshot} themselves and pass the result to the overload below,
     * which reuses that state instead of resolving a second time. Callers that have not get this: the engine
     * resolves it, once, under the <em>shared</em> read lock rather than the exclusive one.
     *
     * <p>To capture in-lock as this engine originally did, pass {@code null} to the overload below. That is not
     * a deprecated path — {@code CommitLockHoldBenchmarkTest} needs it to have something to compare against.
     */
    public Version commit(String projectId, String branchName, ChangePackage changePackage, LogMessage log) {
        return commit(projectId, branchName, changePackage, log, prepareForHead(projectId, branchName,
                changePackage));
    }

    /**
     * Commits, optionally consuming a {@link PreparedSnapshot} captured outside this project's write lock.
     *
     * <p>See {@link #prepareSnapshot}. A {@code null} prepared value, or one that no longer describes the commit
     * being appended, is simply not used — the snapshot is then captured in-lock as it always was.
     */
    public Version commit(String projectId, String branchName, ChangePackage changePackage, LogMessage log,
                          PreparedSnapshot prepared) {
        return write(projectId, () -> {
            Branch branch = requireBranch(projectId, branchName);
            // The header and not the version (D-207). append() reads the base's branch, id and history chain
            // and nothing else; asking for the version decoded the whole project it carries, which measured
            // 652 MB on a 2,663-album import and is what exhausted that heap. D-230 made the same correction
            // for prepareSnapshot's one field; this is the commit path itself.
            VersionHeader base = provider.headerOf(projectId, branch.head());
            return append(projectId, branch, base, null, changePackage, log, prepared);
        });
    }

    /**
     * A snapshot captured — and digested — <b>outside</b> a project's write lock, together with the commit it was
     * captured for.
     *
     * <h2>Why the identity is carried, rather than the snapshot alone</h2>
     * A snapshot is only the right snapshot for one commit: the one appending sequence {@code seq} onto
     * {@code base} of {@code branch} in {@code projectId}. Anything that appends in between invalidates it, so
     * {@link #append} checks all four before using it and recaptures in-lock when they do not match. Passing a
     * bare {@code Snapshot} would make that check impossible and turn a race into stored state that disagrees
     * with the version it sits on.
     *
     * <h2>Only the engine can make one</h2>
     * The constructor is private and {@link #prepareSnapshot} is the only producer, which is what keeps
     * "<em>the digest describes the state stored beside it</em>" a property of one call site rather than a hope
     * about every caller. A caller that could assemble this itself could pair any state with any digest, and
     * a digest that lies is worse than no digest at all — it would make a corrupt version <em>certify</em>
     * itself to every client that verifies against it.
     */
    public static final class PreparedSnapshot {

        private final String projectId;
        private final String branch;
        private final VersionId base;
        private final int seq;
        private final Snapshot snapshot;

        private PreparedSnapshot(String projectId, String branch, VersionId base, int seq, Snapshot snapshot) {
            this.projectId = projectId;
            this.branch = branch;
            this.base = base;
            this.seq = seq;
            this.snapshot = snapshot;
        }

        private Snapshot snapshot() {
            return snapshot;
        }

        private boolean describes(String projectId, String branch, VersionId base, int seq) {
            boolean sameCommit = this.seq == seq && this.base.equals(base);
            return sameCommit && this.branch.equals(branch) && this.projectId.equals(projectId);
        }

        private String describe() {
            return base.value() + "@" + seq;
        }

        /** Whether a snapshot is actually carried — false when the policy said no snapshot was due here. */
        public boolean hasSnapshot() {
            return snapshot != null;
        }
    }

    /**
     * Captures the snapshot a commit is about to store, and digests it, <b>before</b> the caller takes this
     * project's write lock — then hand the result to {@code commit}/{@code commitMerge}.
     *
     * <h2>What this moves, and why it is sound to move it</h2>
     * A snapshot's state is a pure function of ({@code baseState}, {@code changePackage}) and its digest a pure
     * function of that state. Neither reads anything a concurrent commit could change, so neither needs mutual
     * exclusion; holding the write lock across them excludes this project's readers for the duration and buys
     * nothing in return. On the 30,292-element dataset that duration is around 239&nbsp;ms, against a 43.7&nbsp;ms
     * commit critical section — so the exclusion was several times longer than the work it was protecting.
     *
     * <p>The cost is not conjured away, it is <b>relocated</b>: the calling thread still pays it, and callers
     * inside a per-project commit coordinator still serialise their own writes behind it. What stops paying is
     * every <em>reader</em> of the project — the checkouts, updates and history walks that take the read lock.
     * That is the availability quantity, and {@code CommitLockHoldBenchmarkTest} measures it on both paths
     * rather than asserting it here.
     *
     * <h2>Returns a decision, never null</h2>
     * When the policy says no snapshot is due, the result carries no snapshot ({@link
     * PreparedSnapshot#hasSnapshot()} is false) and is still worth passing: it tells {@code append} that the
     * caller's view of the sequence matched, and costs nothing either way. A caller that skipped preparation
     * for non-snapshot commits would have to duplicate the interval arithmetic to know which those are, and two
     * copies of that decision is how the stored digest and the stored state come to disagree.
     *
     * @param baseState the state at {@code base} — read, never mutated; the caller's copy is untouched
     */
    public PreparedSnapshot prepareSnapshot(String projectId, String branchName, VersionId base,
                                            Project baseState, ChangePackage changePackage) {
        Objects.requireNonNull(baseState, "baseState");
        // The read lock covers reading the three facts and nothing else. Holding it across the canonicalisation
        // would merely move the stall from this project's readers to its writers — the same exclusion for the
        // same duration, relabelled. Anything that appends after this releases invalidates the result, and
        // `append` catches exactly that, so the short window is safe rather than merely acceptable.
        Pending pending = pendingFor(projectId, branchName, base);
        if (!pending.due()) {
            return new PreparedSnapshot(projectId, pending.branch(), base, pending.seq(), null);
        }
        Project state = baseState.copy();
        changePackage.apply(state);
        return new PreparedSnapshot(projectId, pending.branch(), base, pending.seq(),
                Snapshot.capturing(state, ProjectDigest.of(state)));
    }

    /**
     * The three facts the prepare paths need, read under the shared lock and nothing else.
     *
     * <p>{@code branchOf}, not {@code version}: the only thing wanted is the base's branch name, and a base
     * that carries a snapshot carries the whole project with it. Decoding that on every commit made the cost
     * of committing proportional to the size of the repository, and a 44,400-file first import died of
     * {@code OutOfMemoryError} inside {@code readProject} on its ninth commit — megabytes read for a string
     * the blob stores in its first few bytes.
     *
     * <p>The read lock covers reading the three facts and nothing else. Holding it across the canonicalisation
     * would merely move the stall from this project's readers to its writers — the same exclusion for the same
     * duration, relabelled. Anything that appends after this releases invalidates the result, and
     * {@code append} catches exactly that, so the short window is safe rather than merely acceptable.
     */
    private Pending pendingFor(String projectId, String branchName, VersionId base) {
        return read(projectId, () -> {
            Branch branch = requireBranch(projectId, branchName);
            String baseBranch = provider.branchOf(projectId, base);
            int seq = provider.nextVersionNumber(projectId);
            boolean branchPoint = !baseBranch.equals(branch.name());
            return new Pending(branch.name(), seq, snapshotDue(projectId, seq, branchPoint));
        });
    }

    /**
     * {@link #prepareSnapshot}, for a caller that will not look at {@code baseState} again — it is
     * <b>advanced in place</b> rather than copied.
     *
     * <p>A separate method and not a flag, because the difference is a promise about an argument and the
     * caller is the only one who can make it. {@link #prepareSnapshot} owes its caller an untouched object
     * and pays a full copy of the project for it; a commit that has finished validating and is on its way to
     * {@code append} owes nothing, and that copy is the whole project again in memory for the duration.
     *
     * <p>It is the same relocation argument as the one above, applied to space instead of time. On a large
     * project the copy is not a detail: a reported 44,400-file first import ran out of heap during a commit,
     * and each one was holding several whole copies of a library that grows with every album. This removes
     * one of them on every commit that stores a snapshot.
     *
     * @param baseState the state at {@code base}, <b>mutated</b> to the state this commit will store. The
     *     caller must not read it afterwards
     */
    public PreparedSnapshot prepareSnapshotAdvancing(String projectId, String branchName, VersionId base,
                                                     Project baseState, ChangePackage changePackage) {
        Objects.requireNonNull(baseState, "baseState");
        Pending pending = pendingFor(projectId, branchName, base);
        if (!pending.due()) {
            return new PreparedSnapshot(projectId, pending.branch(), base, pending.seq(), null);
        }
        changePackage.apply(baseState);
        return new PreparedSnapshot(projectId, pending.branch(), base, pending.seq(),
                Snapshot.capturing(baseState, ProjectDigest.of(baseState)));
    }

    /**
     * {@link #prepareSnapshot} for a caller that has <b>already</b> computed the state this commit will
     * store.
     *
     * <p>The third and last whole-project copy in the commit path. {@code RepositoryService} enforces the
     * project metamodel by applying the change package to a copy of the base and validating the result — and
     * then the prepare computed the same state, from the same base, with the same change package, all over
     * again. Two full copies of a growing library per governed commit, for one state.
     *
     * <p>So the caller that has it hands it over. Nothing is applied here and nothing is copied; the state is
     * digested and stored as given.
     *
     * <p><b>The caller owns the correctness of what it passes.</b> This cannot check that {@code resulting} is
     * the base advanced by this commit's change package, and a state that is not would be stored with a digest
     * that describes it perfectly and describes the wrong thing — the feature certifying itself to every
     * client that verifies against it. {@code commit} is the one caller, it computes the state immediately
     * above, and the test asserts the object stored is the object validated.
     *
     * @param resulting the state at {@code base} with this commit's change package already applied
     */
    public PreparedSnapshot prepareSnapshotOf(String projectId, String branchName, VersionId base,
                                              Project resulting) {
        Objects.requireNonNull(resulting, "resulting");
        Pending pending = pendingFor(projectId, branchName, base);
        if (!pending.due()) {
            return new PreparedSnapshot(projectId, pending.branch(), base, pending.seq(), null);
        }
        return new PreparedSnapshot(projectId, pending.branch(), base, pending.seq(),
                Snapshot.capturing(resulting, ProjectDigest.of(resulting)));
    }

    /**
     * {@link #prepareSnapshot} for a caller that has <b>no base state at all</b> — the engine resolves one, and
     * only if a snapshot is actually due.
     *
     * <h2>Why this exists: the laziness was claimed and then defeated</h2>
     * {@link #prepareSnapshotAdvancing}'s javadoc says a commit that stores no snapshot "needs no state at all",
     * and that was true of the engine and false of the system, because {@code RepositoryService} resolved the
     * base unconditionally anyway — for §14.1's validation, which wants an id set and nothing else. So on four
     * commits in five the whole project was decoded and deep-copied to produce a set of ids and then handed to a
     * method that was documented not to look at it.
     *
     * <p>With {@link #elementIdsAt} answering the validator, nothing upstream needs the state, and the decision
     * about whether to materialise one belongs here — beside {@code due()}, which is the only thing that knows.
     *
     * @param changePackage applied to the resolved state when a snapshot is due; untouched otherwise
     */
    public PreparedSnapshot prepareSnapshotResolving(String projectId, String branchName, VersionId base,
                                                     ChangePackage changePackage) {
        Pending pending = pendingFor(projectId, branchName, base);
        if (!pending.due()) {
            return new PreparedSnapshot(projectId, pending.branch(), base, pending.seq(), null);
        }
        Project state = resolve(projectId, base);
        changePackage.apply(state);
        return new PreparedSnapshot(projectId, pending.branch(), base, pending.seq(),
                Snapshot.capturing(state, ProjectDigest.of(state)));
    }

    /**
     * Every element id in the state at {@code version} — §14.1's structural validation, without the state.
     *
     * <h2>What this replaces, and what it costs</h2>
     * {@code CommitValidator} reads one thing from the base it is given: which ids are in it. Producing that by
     * {@link #resolve} costs a blob decode and a deep copy, measured at <b>2,303 bytes per element</b> against
     * the 54 the set itself needs — on a half-million-element library, about 1.2 GB of transient heap per commit
     * for a question about ids. This answers it from an index instead.
     *
     * <h2>Why an index can be exact here, which is the whole reason this is safe</h2>
     * <b>{@code CreateDeleteOperation} is the only operation in the tree that adds or removes an element</b> —
     * the only caller of {@code Project.addElement} or {@code removeElement} outside the codecs and the client's
     * own mappers — and it does not cascade: {@code apply} adds or removes exactly the ids it lists. So the ids
     * a change package changes are a <em>pure function of the package</em>, independent of the state it is
     * applied to, and advancing the index after a commit is arithmetic rather than inference. Had delete
     * cascaded over containment, an index advanced from the package alone would have under-deleted, left stale
     * ids in the set, and weakened a trust boundary — which is why that was checked before this was written
     * rather than after.
     *
     * <h2>A miss is correct, counted, and expensive</h2>
     * One entry per project, at one version: the branch head the commits are landing on. Anything else — a
     * restart, a second branch, a resolve of an older version — misses and pays the full resolve, which is the
     * behaviour that was there before. {@link #elementIdIndexMisses()} counts them, because an index that
     * silently stops hitting is a 1.2-GB-per-commit regression with no symptom but a latency, and D-212 is this
     * project's entry about an instrument nobody read.
     *
     * <p><b>Not a cache of convenience: it is sized by the model.</b> One set of ids for the largest project a
     * node serves, which at half a million elements is tens of megabytes resident. That is a deliberate trade of
     * steady resident memory against gigabytes of per-commit garbage, and it is the opposite trade from the one
     * {@code SnapshotCache} makes, so it is stated here rather than discovered from a heap dump.
     */
    public Set<ModelElementId> elementIdsAt(String projectId, VersionId version) {
        return indexAt(projectId, version).types.keySet();
    }

    /**
     * Each element's type at {@code version}, from the same index as {@link #elementIdsAt} and at the same cost:
     * what a commit needs to judge an operation by the class of the element it writes, without materialising the
     * project. A {@code HashSet} is a {@code HashMap} underneath, so carrying the type in the value costs a reference
     * per element, and the type names themselves are shared, one string per class. Read-only.
     */
    public Map<ModelElementId, String> elementTypesAt(String projectId, VersionId version) {
        return Collections.unmodifiableMap(indexAt(projectId, version).types);
    }

    /**
     * The metamodels the project mentions at {@code version} ({@link MetamodelsInUse#mentionedIn(Project)}), from the
     * same index as {@link #elementIdsAt}. It may still hold one whose last element is gone, until the index is built
     * anew.
     */
    public Set<String> metamodelsMentionedAt(String projectId, VersionId version) {
        return read(projectId, () -> {
            IdIndex index = indexAt(projectId, version);
            Set<String> mentioned = new TreeSet<>(index.named.values());
            for (String type : index.names.keySet()) {
                String qualifiedBy = TypeNames.metamodelOf(type);
                if (qualifiedBy != null) {
                    mentioned.add(qualifiedBy);
                }
            }
            return mentioned;
        });
    }

    private IdIndex indexAt(String projectId, VersionId version) {
        String incarnation = read(projectId, () -> incarnations.known(projectId));
        IdIndex entry = idIndex.get(projectId);
        if (entry != null && version.equals(entry.at) && Objects.equals(incarnation, entry.incarnation)) {
            return entry;
        }
        elementIdIndexMisses.incrementAndGet();
        Project resolved = resolve(projectId, version);
        IdIndex built = new IdIndex(version, incarnation);
        for (ModelElementId id : resolved.elementIds()) {
            built.put(resolved.elementForReading(id));
        }
        idIndex.put(projectId, built);
        return built;
    }

    /**
     * One partition's members at {@code version}, read without decoding the rest — step 2 of
     * {@code docs/design/partition-scoped-reads.md}.
     *
     * <h2>Empty means "ask for the whole project", and this method will not do that for you</h2>
     *
     * A probe, like {@link #baseStateOf}'s: empty when the store cannot serve a scoped read, which covers a
     * provider without the capability, a project that declared no cut, a pre-FORMAT_5 blob, a partitioning
     * computed under a declaration that has since moved, and a member the snapshot does not hold. All five get
     * one answer because a caller's response to all five is the same.
     *
     * <p>{@code member} is <b>any</b> element of the wanted partition; the returned {@link PartitionRead#root()}
     * names the partition and is often not what was asked for.
     *
     * <p><b>It deliberately does not fall back.</b> Returning the whole project here would make the feature
     * unobservable — every call would succeed and nothing would say whether the read had been scoped, which is
     * how a performance feature comes to be believed without ever having worked. The fallback belongs at the
     * caller, which is step 3's wire verb, where it can also be counted.
     *
     * <h2>What a caller gets is a fragment, not a project</h2>
     *
     * {@link PartitionRead} is not a {@code Project} and its javadoc says why at length: a fragment used as a
     * commit base states that everything outside the partition was deleted, which would commit cleanly and
     * destroy the project. Until step 4's proxies land, a client holding one partition also cannot navigate out
     * of it.
     */
    public java.util.Optional<PartitionRead> readPartition(
            String projectId, VersionId version, ModelElementId member) {
        return provider instanceof PartitionScopedReads scoped
                ? scoped.readPartition(projectId, version, member)
                : java.util.Optional.empty();
    }

    /**
     * How many times {@link #elementIdsAt} had to resolve a whole project to answer a question about ids.
     *
     * <p>Expect one per project per process — the first commit after a start. A number that climbs with the
     * commit count means the index is not being hit and every commit is paying a blob decode and a deep copy
     * again; see {@link #elementIdsAt} for the two ways that happens.
     */
    public long elementIdIndexMisses() {
        return elementIdIndexMisses.get();
    }

    /**
     * Moves the index to {@code to}, by the ids {@code changePackage} creates and deletes.
     *
     * <p>Called from {@link #append} under the write lock, once the version is stored and the branch head moved,
     * so the index advances exactly when the head it tracks does. An entry that was not at this commit's base is
     * <b>dropped rather than advanced</b>: it describes some other version, and a wrong id set here is a wrong
     * trust boundary, so the only safe thing to do with one is to make the next read a miss.
     */
    private void advanceIdIndex(String projectId, VersionId from, VersionId to, ChangePackage changePackage) {
        IdIndex entry = idIndex.get(projectId);
        if (entry == null) {
            return;
        }
        if (!from.equals(entry.at) || !Objects.equals(incarnations.known(projectId), entry.incarnation)) {
            idIndex.remove(projectId);
            return;
        }
        applyIdDelta(changePackage.operations(), entry);
        entry.at = to;
    }

    /**
     * Adds every id the operations create and removes every id they delete.
     *
     * <p>The one place this engine decides what a package does to a set of ids, and it is the same decision
     * {@code CreateDeleteOperation.apply} makes, reached by the same type test. If another operation ever gains
     * the ability to add or remove an element, this is wrong and {@code TheIdIndexAgreesWithAResolveTest} is
     * what says so — it compares the index against a full resolve after every commit of a long run rather than
     * trusting this method to have kept up.
     */
    private static void applyIdDelta(List<AbstractOperation> ops, IdIndex index) {
        for (AbstractOperation op : ops) {
            if (op instanceof CompositeOperation composite) {
                applyIdDelta(composite.subOperations(), index);
            } else if (op instanceof CreateDeleteOperation cd) {
                for (ModelElement element : cd.elements()) {
                    if (cd.isDelete()) {
                        index.types.remove(element.id());
                        index.named.remove(element.id());
                    } else {
                        index.put(element);
                    }
                }
            } else if (op instanceof AttributeOperation set && MetamodelsInUse.NAMED_BY.equals(set.featureName())
                    && MetamodelsInUse.MODEL_NODE.equals(index.types.get(set.modelElementId()))) {
                index.name(set.modelElementId(), set.newValue() instanceof String named ? named : null);
            }
        }
    }

    /**
     * The ids at one version and each one's type, mutated in place as the head advances. See {@link #elementIdsAt}
     * and {@link #elementTypesAt}.
     */
    private static final class IdIndex {
        private VersionId at;
        private final String incarnation; // of the project it was built from; an id can come to mean another
        private final Map<ModelElementId, String> types = new HashMap<>();
        /** One string per type name, so the map's values cost a reference each rather than a string each. */
        private final Map<String, String> names = new HashMap<>();

        IdIndex(VersionId at, String incarnation) {
            this.at = at;
            this.incarnation = incarnation;
        }

        /** The metamodel each model's node names. */
        private final Map<ModelElementId, String> named = new HashMap<>();

        void put(ModelElement element) {
            String type = element.type();
            types.put(element.id(), type == null ? null : names.computeIfAbsent(type, t -> t));
            name(element.id(), MetamodelsInUse.namedBy(element));
        }

        void name(ModelElementId node, String metamodel) {
            if (metamodel == null) {
                named.remove(node);
            } else {
                named.put(node, metamodel);
            }
        }
    }

    /** What the lock-held half of {@link #prepareSnapshot} reads, so the expensive half can run unlocked. */
    private record Pending(String branch, int seq, boolean due) {
    }

    /** As {@link Pending}, plus the head itself — {@link #prepareForHead} must not go back for it separately. */
    private record Head(String branch, VersionId head, int seq, boolean due) {
    }

    /**
     * Prepares for a commit onto the current head, resolving the base itself — for callers that do not already
     * hold it.
     *
     * <p><b>It asks whether a snapshot is due before resolving anything, and that order is the whole point.</b>
     * {@code append} only resolves when a snapshot lands, so a version of this that resolved unconditionally
     * would add a full materialisation to the four commits in five that store no snapshot at the default
     * interval — paying a large new cost on the common path to remove an old one from the rare path, which is
     * not an improvement but a different regression.
     *
     * <p>Where it does resolve, the resolve moves from the exclusive write lock to the <em>shared</em> read
     * lock, so concurrent readers proceed through it rather than queueing behind it. And the resolved state is
     * ours — {@code resolve} materialises a fresh project — so the change package applies to it directly, with
     * none of the defensive copy {@link #prepareSnapshot} owes a caller's object.
     */
    private PreparedSnapshot prepareForHead(String projectId, String branchName, ChangePackage changePackage) {
        // Head and sequence are read in ONE acquisition. Reading the head again afterwards would pair a
        // sequence from one instant with a head from another, and the identity check would then be comparing
        // against a base this prepare never actually looked at — a stale value that passes.
        Head at = read(projectId, () -> {
            Branch branch = requireBranch(projectId, branchName);
            // branchOf rather than version, for the reason given in prepareSnapshot: the head may carry a
            // snapshot of the whole project and all that is wanted is its branch name.
            String baseBranch = provider.branchOf(projectId, branch.head());
            int seq = provider.nextVersionNumber(projectId);
            boolean branchPoint = !baseBranch.equals(branch.name());
            return new Head(branch.name(), branch.head(), seq, snapshotDue(projectId, seq, branchPoint));
        });
        if (!at.due()) {
            return new PreparedSnapshot(projectId, at.branch(), at.head(), at.seq(), null);
        }
        Project state = resolve(projectId, at.head());
        changePackage.apply(state);
        return new PreparedSnapshot(projectId, at.branch(), at.head(), at.seq(),
                Snapshot.capturing(state, ProjectDigest.of(state)));
    }

    /**
     * How many times a prepared snapshot was discarded as stale and recaptured in-lock. Zero on an uncontended
     * path; a rising count means the fast path is not being taken and the reader stalls are back.
     */
    public long preparedSnapshotFallbacks() {
        return preparedSnapshotFallbacks.get();
    }

    /**
     * Whether sequence {@code seq} snapshots — the one copy of the arithmetic, consulted by both the in-lock path
     * and {@link #prepareSnapshot}. Two copies would eventually disagree, and the way that shows up is a version
     * whose stored digest belongs to a different state.
     *
     * <h2>The operation bound, and why it arms the <em>next</em> commit (ADR 0017 §5.4)</h2>
     *
     * <p>The third clause is the cost bound: once a project has accumulated more than
     * {@code SnapshotPolicy.operationBoundFor} operations since its last snapshot, the next commit takes one. An
     * interval counts commits and so says nothing about how much work is between them — a measured import makes
     * commits of 42,226 operations where an edit makes two — and what a snapshot costs is the work in its window,
     * not the number of commits in it.
     *
     * <p><b>It deliberately does not include the committing package.</b> The counter changes only inside
     * {@code append}, after this decision, which is what lets {@link #prepareSnapshot} outside the lock and
     * {@code append} inside it reach the same answer. Including the pending package would need its size threaded
     * through every prepare overload, and a prepare that guessed differently from the append would be resolved by
     * the loud fallback below — paying the resolve and the digest <em>inside</em> the write lock, which is the one
     * thing that arrangement exists to avoid.
     *
     * <p>So the rule is: a commit that crosses the bound does not snapshot itself, it arms the one after it. A
     * window therefore holds at most the bound plus one commit's worth of operations, which is a bound and not a
     * guess — and for the import that means a snapshot every second commit instead of none at all until version
     * 100.
     */
    private boolean snapshotDue(String projectId, int seq, boolean branchPoint) {
        if (branchPoint || seq % snapshotPolicy.intervalFor(projectId) == 0) {
            return true;
        }
        long since = operationsSinceSnapshot.getOrDefault(projectId, 0L);
        return since >= snapshotPolicy.operationBoundFor(projectId);
    }

    /**
     * Operations committed since each project's last stored snapshot — the quantity the operation bound reads.
     *
     * <p>In memory, so a restart re-arms it from zero and the first snapshot after a restart can fall later than
     * it otherwise would. {@code SnapshotPolicy} says in so many words that cadence is never a correctness
     * setting, and the interval remains the backstop. The alternative — deriving the count from storage — means
     * walking back to the last snapshot, which is the walk this whole design exists not to pay.
     */
    private final java.util.Map<String, Long> operationsSinceSnapshot = new java.util.concurrent.ConcurrentHashMap<>();

    /** Operations including nested ones, which is how the commit cap and the bound both count them. */
    private static long operationCount(java.util.List<AbstractOperation> operations) {
        long total = 0;
        for (AbstractOperation operation : operations) {
            total += 1 + operationCount(operation.subOperations());
        }
        return total;
    }

    /**
     * What this project has accumulated since its last snapshot, for the operator surface and for tests that
     * would otherwise have to infer the bound's state from where snapshots landed.
     */
    public long operationsSinceSnapshot(String projectId) {
        return operationsSinceSnapshot.getOrDefault(projectId, 0L);
    }

    /** Creates a new branch whose head starts at an existing version (the branch point). */
    public Branch createBranch(String projectId, VersionId fromVersion, String newBranchName) {
        return write(projectId, () -> {
            // That it exists, which headerOf refuses as version() does, without decoding the snapshot a branch
            // point may carry (Sonoteca D-1028).
            provider.headerOf(projectId, fromVersion);
            if (provider.branch(projectId, newBranchName) != null) {
                throw AlreadyExistsException.branch(projectId, newBranchName);
            }
            Branch branch = new Branch(newBranchName, fromVersion);
            provider.addBranch(projectId, branch);
            return branch;
        });
    }

    /**
     * Records a <b>merge commit</b> onto {@code branchName}: a new version whose {@code previous} is the branch head
     * and whose {@code mergedFrom} is {@code mergedFromVersion} (the tip of the branch being merged in). This is the
     * only path that mints a version with a second parent, so it is what puts a cross-branch merge edge into the
     * version graph. The change package is the merge result applied to the target branch.
     */
    public Version commitMerge(String projectId, String branchName, VersionId mergedFromVersion,
                               ChangePackage changePackage, LogMessage log) {
        return commitMerge(projectId, branchName, mergedFromVersion, changePackage, log,
                prepareForHead(projectId, branchName, changePackage));
    }

    /** As {@link #commitMerge(String, String, VersionId, ChangePackage, LogMessage)}, consuming a prepared snapshot. */
    public Version commitMerge(String projectId, String branchName, VersionId mergedFromVersion,
                               ChangePackage changePackage, LogMessage log, PreparedSnapshot prepared) {
        return write(projectId, () -> {
            Branch branch = requireBranch(projectId, branchName);
            // Both headers, for commit()'s reason (D-207) — and the second one was the worse of the two: it
            // decoded an entire project and threw the result away, because the only question was whether the
            // row exists. headerOf answers that identically (it throws for an absent version) out of six
            // scalars.
            VersionHeader base = provider.headerOf(projectId, branch.head());
            provider.headerOf(projectId, mergedFromVersion); // validate the merged-in version exists
            return append(projectId, branch, base, mergedFromVersion, changePackage, log, prepared);
        });
    }

    private Version append(String projectId, Branch branch, VersionHeader base, VersionId mergedFrom,
                           ChangePackage changePackage, LogMessage log, PreparedSnapshot prepared) {
        int seq = provider.nextVersionNumber(projectId);
        VersionId id = VersionId.of("v" + seq);

        // Snapshot at spaced intervals and at branch points (first commit onto a branch). The interval is
        // per-project (a runtime override or the global default), consulted here on the commit path.
        boolean branchPoint = !base.branch().equals(branch.name());
        boolean snapshotHere = snapshotDue(projectId, seq, branchPoint);

        // The counter the bound reads, updated after the decision above and before the row is written: a commit
        // that stores a snapshot resets it, because the snapshot it stores is the state after this commit.
        if (snapshotHere) {
            operationsSinceSnapshot.put(projectId, 0L);
        } else {
            operationsSinceSnapshot.merge(projectId, operationCount(changePackage.operations()), Long::sum);
        }

        Snapshot snapshot = null;
        if (snapshotHere) {
            // Take the snapshot the caller captured before it entered this lock, when it is still the snapshot
            // this commit would produce. Everything expensive about option B — the resolve, the canonical form
            // and the hash — was then paid outside the exclusive section, which is the whole point of the
            // arrangement: a digest is a pure function of an immutable state, so mutual exclusion buys it nothing.
            // `hasSnapshot` and not just `describes`, and the difference is a defect this condition used to
            // have (D-212). `describes` compares the project, branch, base and sequence — not whether a
            // snapshot is carried. So a prepared value built when the policy said no snapshot was due here,
            // reaching an `append` whose own `snapshotDue` says one is, satisfied `describes` perfectly and
            // handed over `null`: a version that was due a snapshot silently got none, with no warning and
            // nothing counted. The only symptom is every later resolve replaying further, which nothing
            // measures and no test asserted. `append` holds the write lock and its answer is the authoritative
            // one, so a disagreement is resolved its way — by falling back, out loud, and counted.
            if (prepared != null && prepared.describes(projectId, branch.name(), base.id(), seq)
                    && prepared.hasSnapshot()) {
                snapshot = prepared.snapshot();
            } else {
                if (prepared != null) {
                    // A prepared value that no longer fits is dropped rather than trusted, and said out loud. The
                    // fast path is an optimisation; a silent fallback would let it stop working while every test
                    // still passed, and the only symptom would be a latency somebody eventually profiles.
                    preparedSnapshotFallbacks.incrementAndGet();
                    String reason = prepared.describes(projectId, branch.name(), base.id(), seq)
                            ? "carried-none" : "stale";
                    LOG.warn("prepared snapshot discarded project={} branch={} reason={} prepared={} actual={}",
                            projectId, branch.name(), reason, prepared.describe(),
                            base.id().value() + "@" + seq);
                }
                Project state = resolve(projectId, base.id());
                changePackage.apply(state);
                // The in-lock path, still here because a prepared snapshot is never guaranteed to arrive. Measured
                // (CommitPathDigestBenchmarkTest), this is ~239 ms on the 30,292-element dataset against a 43.7 ms
                // commit critical section, and having the state in hand pays for only one of its three phases —
                // ~170 ms is building the canonical form *from* that state. Which is why the preferred path is the
                // branch above.
                snapshot = Snapshot.capturing(state, ProjectDigest.of(state));
            }
        }

        // Option D: fold this package's operations onto the chain the parent carried. O(the package) — no
        // resolve, no materialisation — which is why this can sit on the commit path where a state digest
        // could not. The chain follows `previous`, the ancestry a client replays; a merge's second parent is
        // reached through this version's own package, which is what the client receives and folds.
        String historyChain = HistoryChain.fold(base.historyChain(), changePackage.operations());

        LogMessage recorded = stamped(changePackage.logMessage());
        Version version = new Version(id, branch.name(), seq, base.id(), mergedFrom,
                recorded == changePackage.logMessage() ? changePackage
                        : new ChangePackage(changePackage.operations(), recorded),
                snapshot, historyChain);
        provider.append(projectId, version);
        recordStoredUnder(projectId, id, provider.metamodel(projectId).orElse(null));
        provider.setBranchHead(projectId, branch.name(), id);
        advanceIdIndex(projectId, base.id(), id, changePackage);
        return version;
    }

    /**
     * Re-materializes a full project history <b>verbatim</b> from an export bundle (spec §13.4; history import): the
     * versions keep their original ids, sequences, {@code previous}/{@code mergedFrom} links, change packages, and
     * snapshots. Unlike {@code commit}/{@code share}, nothing is re-minted or re-snapshotted. The project must not
     * already exist. Versions are inserted in sequence order so each one's parent is present before it is appended
     * (the store rebuilds the {@code next} links); the branch heads and metamodel id are then restored.
     */
    public void importHistory(String projectId, List<Version> versions, List<Branch> branches, String metamodelId) {
        importHistory(projectId, versions, branches, metamodelId, Map.of());
    }

    /**
     * As {@link #importHistory(String, List, List, String)}, also restoring the metamodel each version was stored
     * under ({@code version id → metamodel id}). Versions the map does not name stay unrecorded, as they were in
     * the history the bundle came from.
     */
    public void importHistory(String projectId, List<Version> versions, List<Branch> branches, String metamodelId,
                              Map<String, String> versionMetamodels) {
        importHistory(projectId, versions, branches, metamodelId, versionMetamodels, Map.of());
    }

    /**
     * As {@link #importHistory(String, List, List, String, Map)}, also restoring who committed each version
     * ({@code version id → authenticated username}, as the exporting server recorded them). The importer is
     * <em>not</em> recorded as the committer of the imported versions: it committed none of them, and a version the
     * map does not name stays unknown, as it was where it came from.
     */
    public void importHistory(String projectId, List<Version> versions, List<Branch> branches, String metamodelId,
                              Map<String, String> versionMetamodels, Map<String, String> versionCommitters) {
        write(projectId, () -> {
            if (provider.hasProject(projectId)) {
                throw AlreadyExistsException.project(projectId);
            }
            if (versions.isEmpty()) {
                throw new IllegalArgumentException("cannot import an empty history into " + projectId);
            }
            List<Version> ordered = new ArrayList<>(versions);
            ordered.sort(java.util.Comparator.comparingInt(Version::sequence));
            Version root = ordered.stream().filter(v -> v.previous() == null).findFirst().orElseThrow(
                    () -> new IllegalArgumentException("history for " + projectId + " has no root version (previous=null)"));

            int unused = provider.nextVersionNumber(projectId);
            provider.createProject(projectId, root); // seeds the store with the root and the default branch at it
            for (Version version : ordered) {
                if (!version.id().equals(root.id())) {
                    provider.append(projectId, version);
                }
            }
            // Its versions keep their numbers, and the next one gets a number that neither they nor a deleted project had.
            provider.numberFrom(projectId, Math.max(unused, ordered.get(ordered.size() - 1).sequence() + 1));
            for (Branch branch : branches) {
                if (provider.branch(projectId, branch.name()) == null) {
                    provider.addBranch(projectId, new Branch(branch.name(), branch.head()));
                } else {
                    provider.setBranchHead(projectId, branch.name(), branch.head());
                }
            }
            if (metamodelId != null) {
                provider.setMetamodel(projectId, metamodelId);
            }
            for (Map.Entry<String, String> stored : versionMetamodels.entrySet()) {
                recordStoredUnder(projectId, VersionId.of(stored.getKey()), stored.getValue());
            }
            for (Map.Entry<String, String> committer : versionCommitters.entrySet()) {
                provider.recordVersionCommitter(projectId, VersionId.of(committer.getKey()), committer.getValue());
            }
            return null;
        });
    }

    /**
     * Materializes the project state at a version: starts from the nearest ancestor
     * snapshot and replays the intervening change packages forward (spec §6.2).
     *
     * <h2>The walk asks a column, not a blob (ADR 0017 phase 8)</h2>
     *
     * <p>The loop below asks {@code carriesSnapshot} <b>before</b> fetching a version, and so never fetches
     * the one it stops on. That ordering is the whole of phase 8, and without it phase 6 bought much less than
     * it looked like it did: the predecessor of this loop held a {@code Version cursor} and tested
     * {@code cursor.hasSnapshot()}, which means the cursor it stopped on had already been decoded — and a
     * version that carries a snapshot carries the whole project. So a resolve materialised the project to
     * discover that it need not, threw it away, and then read the same bytes lazily. The lazy read was real
     * and the peak was unchanged.
     *
     * <p>Every version that <em>is</em> fetched here is fetched because its change package is about to be
     * replayed, which is the irreducible cost of a resolve. Nothing is decoded that is not used.
     *
     * <h2>And the blob stays the authority</h2>
     *
     * <p>{@code carriesSnapshot} is a <b>shortcut, not a source of truth</b>: the second test in the loop reads
     * {@code hasSnapshot()} off the version that was fetched anyway, so a column that disagrees with its blob
     * costs one fetch and never a wrong answer. That is not defensiveness for its own sake. The first version
     * of this loop trusted the column alone, and a provider double whose {@code carriesSnapshot} answered
     * {@code false} for a snapshot-bearing root sent it walking off the end of history, appending the same
     * version to {@code replay} until the heap gave out. The guard that caught it was
     * {@code WhoTheResolvedBaseIsCopiedForTest}, which is about something else entirely.
     *
     * <p>The other half of that lesson is the explicit refusal below. A history that reaches a parentless
     * version without finding a snapshot is corrupt — {@code share} always snapshots the root — and the useful
     * behaviour is to say so with the version's id in the message, not to loop.
     */
    public Project resolve(String projectId, VersionId versionId) {
        return read(projectId, () -> {
            List<Version> replay = new ArrayList<>();
            VersionId cursor = versionId;
            while (!provider.carriesSnapshot(projectId, cursor)) {
                Version v = provider.version(projectId, cursor); // its package is replayed below, so this is used
                if (v.hasSnapshot()) {
                    break; // the column said otherwise and the blob wins; v is the base, not part of the replay
                }
                replay.add(v);
                if (v.previous() == null) {
                    throw new IllegalStateException("cannot resolve " + versionId + " of project " + projectId
                            + ": the history reaches " + v.id() + ", which has no parent and no snapshot");
                }
                cursor = v.previous();
            }
            Project state = baseStateOf(projectId, cursor);
            if (metrics != null) {
                metrics.recordResolveReplayDepth(replay.size()); // replay cost for snapshot-interval tuning (§13.3)
            }
            Collections.reverse(replay); // from just-after-snapshot ... target
            for (Version v : replay) {
                v.changePackage().apply(state);
            }
            return state;
        });
    }

    /**
     * The state a resolve replays onto: read from the snapshot's stored bytes where the provider can, and
     * deep-copied out of a decoded snapshot where it cannot (ADR 0017 phase 6).
     *
     * <p>Takes an id rather than a {@code Version}, which is phase 8's doing. While the walk above tested
     * {@code cursor.hasSnapshot()} it had to hold a decoded version to get here, so the blob was fetched and
     * the project materialised before this method could decide anything; now the walk stops on an id and the
     * first and only read of that row is the one made here. On the lazy path that read is a blob fetch and a
     * byte walk instead of <b>materialising the whole project</b> — 743 MB of it on the library that started
     * this work — and on the eager path it is the single decode that build always did.
     *
     * <p>The copy is kept on the eager path. {@code Snapshot.state()} copies because a snapshot may be shared —
     * a cached version is — and a resolve hands its state to a caller that will mutate it. On the lazy path there
     * is nothing to copy: the project is created for this resolve and the bytes under it are immutable.
     */
    private Project baseStateOf(String projectId, VersionId cursor) {
        if (provider instanceof LazySnapshotReads) {
            java.util.Optional<Snapshot> lazily =
                    ((LazySnapshotReads) provider).lazySnapshotAt(projectId, cursor);
            if (lazily.isPresent()) {
                return lazily.get().stateOwned();
            }
        }
        return provider.version(projectId, cursor).snapshot().state();
    }

    /**
     * The operations transforming {@code from} into {@code to} — the diff (spec §6.3).
     *
     * <p>{@code from} must be an ancestor of {@code to}, and is <b>exclusive</b>: the result is what happened after
     * it, up to and including {@code to}.
     *
     * <h2>A null {@code from} means "from the beginning"</h2>
     * The root version has no ancestor, so the operations it introduced cannot be asked for as a range with a
     * lower bound — and they are exactly what "every commit that touched this element" needs for the first commit.
     * Passing {@code null} asks for everything from the start of history through {@code to}, root included.
     *
     * <p>This was not expressible, and the gap was invisible because it was implicit. {@code HistoryModel.touches}
     * asks {@code changesBetween(parentOf(v), v)} for each row, {@code parentOf} is documented to return null for
     * the root, and {@code InMemoryHistoryGateway} happened to walk to the beginning when handed null — so the
     * behaviour worked against the in-memory double and threw against a real server. Element-scoped history had
     * never worked over HTTP; the exception was raised on the UI thread, where the workbench logged it and no test
     * could see it. {@code HistoryGatewayContract} now holds every binding to this.
     */
    public List<AbstractOperation> getChanges(String projectId, VersionId from, VersionId to) {
        return read(projectId, () -> {
            if (from != null && !has(projectId, from)) {
                throw new IllegalArgumentException(from + " is not an ancestor of " + to + ": " + projectId
                        + " has no version " + from + ". If the project was deleted and shared again, a copy from before that "
                        + "cannot be updated; check the project out again");
            }
            List<Version> chain = new ArrayList<>();
            Version cursor = provider.version(projectId, to);
            while (cursor != null && !cursor.id().equals(from)) {
                chain.add(cursor);
                cursor = cursor.previous() == null ? null : provider.version(projectId, cursor.previous());
            }
            if (cursor == null && from != null) {
                throw new IllegalArgumentException(from + " is not an ancestor of " + to);
            }
            Collections.reverse(chain);
            List<AbstractOperation> ops = new ArrayList<>();
            for (Version v : chain) {
                ops.addAll(v.changePackage().operations());
            }
            return ops;
        });
    }

    /**
     * One stored version by id, or {@code null} if this project has no such version.
     *
     * <p>Read-locked like every other read here, so a caller cannot observe a version mid-commit. It avoids the
     * replay {@link #resolve} performs to materialise state — but <b>it does decode whatever snapshot that
     * version stored</b>, so on a project with large commits it is not cheap.
     *
     * <p>That sentence used to say this existed "for callers that want a version's metadata without paying for
     * the replay", which read as though it were a metadata read. It is not, and {@link #history} believed it —
     * which is how a History page came to decode a whole library per version. It no longer calls this.
     */
    public Version version(String projectId, VersionId versionId) {
        return read(projectId, () -> provider.version(projectId, versionId));
    }

    /** A version's header, read-locked, without its change package or snapshot (D-207). */
    public VersionHeader headerOf(String projectId, VersionId versionId) {
        return read(projectId, () -> provider.headerOf(projectId, versionId));
    }

    private boolean has(String projectId, VersionId version) {
        try {
            provider.headerOf(projectId, version);
            return true;
        } catch (IllegalArgumentException none) {
            return false;
        }
    }

    /**
     * {@code version}; or if that is v0 and the project has none, its first version. Clients ask for v0 to learn how a
     * project's history began, and it begins later when the id was used before.
     */
    VersionId orFirst(String projectId, VersionId version) {
        return read(projectId, () -> {
            if (!version.value().equals("v0") || has(projectId, version)) {
                return version;
            }
            VersionId first = provider.firstVersion(projectId);
            return first == null ? version : first;
        });
    }

    /** The digest stored on a version, or null where none is, read-locked and without decoding it (D-1027). */
    public String stateDigestOf(String projectId, VersionId versionId) {
        return read(projectId, () -> provider.stateDigestOf(projectId, versionId));
    }

    /**
     * The ancestry of a branch head, oldest first, <b>without any version's snapshot</b> (spec §6.3).
     *
     * <p>This is what {@code getHistory} serves and the only sound way to serve it. It used to walk the chain
     * through {@link #version}, so every snapshot-bearing version in a project's whole history was decoded into
     * a graph and the lot accumulated in one list: on a 44,000-track library, one import commit's blob is 285 MB
     * and its project is 855,734 elements, and the thread doing this retained 1.4 GB before the heap gave out.
     * Opening a Release Editor's History page was enough to do it.
     *
     * <p>A history row is a log message, an author, a time and a set of operations. None of that is the project,
     * and every caller of this already projects to a summary or an entry — so nothing wanted what it was paying
     * for. {@code provider.versionMetadata} reads the part a listing reads and stops before the snapshot.
     *
     * <p><b>D-290 was half of it.</b> It fixed what a listing <em>returned</em> and left what it <em>read</em>:
     * {@code versionMetadata} still fetched the whole column and, because the binary format puts the history
     * chain behind the snapshot, still walked every element to reach it. Both are gone — see
     * {@code JdbcPersistenceProvider.metadataFromPrefix} — and the listing itself can now be bounded
     * ({@link #history(String, String, int)}) or filtered server-side ({@link #historyTouching}), which is the
     * part no row-level fix could reach: this method's cost is the chain's length, and a caller drawing a page
     * or a drill-down never wanted the chain.
     */
    public List<Version> history(String projectId, String branchName) {
        return history(projectId, branchName, NO_LIMIT);
    }

    /**
     * The newest {@code limit} versions of a branch's ancestry, oldest first (spec §6.3).
     *
     * <p><b>The listing is bounded at the walk and not at the result</b>, which is the difference that matters:
     * it reads {@code limit} rows and stops, rather than reading the whole chain and handing back a prefix of it.
     * D-290 made each row cheap; this makes the number of rows the caller's to choose. A page of twenty is twenty
     * reads on a project with 2,663 commits.
     *
     * <p>{@code limit} of {@link #NO_LIMIT} — or any non-positive number — is the whole ancestry, which is what
     * {@link #history(String, String)} asks for and what every caller got before this existed.
     *
     * <p><b>Bounded is not the same as filtered, and a caller has to know which it wants.</b> This answers "the
     * last twenty things that happened". It cannot answer "every change to this release", because the change
     * being looked for may be the two-thousandth row back — {@link #historyTouching} is that question, and it
     * walks the whole chain to answer it honestly.
     */
    public List<Version> history(String projectId, String branchName, int limit) {
        return read(projectId, () -> walkBack(projectId, branchName, null, limit));
    }

    /**
     * The versions of a branch's ancestry whose operations involve one of {@code elements} — "every commit that
     * touched E" — newest first up to {@code limit} matches, returned oldest first.
     *
     * <p>The server-side half of a question that had only a client-side answer. {@code HistoryModel.rowsInvolving}
     * fetched every version's change set across the wire and filtered them in the client, and said so: <i>"O(history)
     * fetches; the scale path is the CQRS projection behind the same view."</i> This is the cheaper of the two
     * paths that sentence was waiting for, and it needs no projection: {@link AbstractOperation#involvedModelElements()}
     * is the predicate, it has been on the operation taxonomy since the beginning for exactly this purpose, and
     * nothing on the server had ever used it.
     *
     * <p><b>It holds one version at a time.</b> A version that does not match is tested and dropped, so what the
     * walk retains is the matches and not the history. That is the whole reason this belongs on the server:
     * filtering in the client means every version crossing the boundary first, and a release touched by three of
     * 2,663 commits had 2,663 change packages fetched to find them.
     *
     * <p>{@code limit} bounds the <b>matches</b>, not the rows read, and the chain is walked to its root unless
     * the limit is reached first. A filter that stopped after {@code limit} rows would report "this release has
     * never been edited" about a release edited last year, which is worse than slow.
     *
     * <p><b>What it cannot see.</b> An operation only matches if it names the element, and not every operation
     * names one: a creation records its work on generated keys with the new element inside the created payload.
     * So this finds the commits that <em>edited</em> an element, and the commit that <em>made</em> it is not
     * among them. {@code involvedModelElements}'s own javadoc scopes it the same way; a caller needing the
     * complete set of elements a span of history touched cannot be built on either.
     */
    public List<Version> historyTouching(
            String projectId, String branchName, Set<ModelElementId> elements, int limit) {
        Objects.requireNonNull(elements, "elements");
        if (elements.isEmpty()) {
            return List.of();
        }
        Set<ModelElementId> wanted = Set.copyOf(elements);
        return read(projectId, () -> walkBack(projectId, branchName, version -> touches(version, wanted), limit));
    }

    /**
     * One stored version without its snapshot, for a caller that wants that version and not the project it
     * carried.
     *
     * <p>Beside {@link #version}, whose javadoc says plainly that it decodes whatever snapshot the version
     * stored. A caller that wants one version's log message and operations — to show a change, or to invert it —
     * was choosing between that and reading the whole history to find one row in it. Neither is this question.
     */
    public Version versionMetadata(String projectId, VersionId versionId) {
        return read(projectId, () -> provider.versionMetadata(projectId, versionId));
    }

    /** Whether any of this version's operations, or their sub-operations, involves one of {@code wanted}. */
    private static boolean touches(Version version, Set<ModelElementId> wanted) {
        ChangePackage changes = version.changePackage();
        if (changes == null) {
            return false;
        }
        for (AbstractOperation operation : changes.operations()) {
            if (operation == null) {
                continue;
            }
            for (ModelElementId involved : operation.involvedModelElements()) {
                if (wanted.contains(involved)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The shared chain walk: from a branch's head back along {@code previous}, keeping what {@code keep} accepts
     * (everything, when it is null) until {@code limit} have been kept, then reversed to oldest first.
     *
     * <p>Caller holds the read lock. Every version is read through {@code versionMetadata}, which is what D-290
     * is about; the reference to a version that is tested and rejected is not held, which is what
     * {@link #historyTouching} is about.
     */
    private List<Version> walkBack(
            String projectId, String branchName, java.util.function.Predicate<Version> keep, int limit) {
        Branch branch = requireBranch(projectId, branchName);
        int wanted = limit <= 0 ? Integer.MAX_VALUE : limit;
        List<Version> kept = new ArrayList<>();
        VersionId cursor = branch.head();
        while (cursor != null && kept.size() < wanted) {
            Version version = provider.versionMetadata(projectId, cursor);
            if (version == null) {
                break;
            }
            if (keep == null || keep.test(version)) {
                kept.add(version);
            }
            cursor = version.previous();
        }
        Collections.reverse(kept);
        return kept;
    }

    public List<Branch> branches(String projectId) {
        return read(projectId, () -> provider.branches(projectId));
    }

    public List<String> projects() {
        return provider.projectIds(); // cross-project listing; the registry is self-synchronized in the provider
    }

    /** Removes an entire project — its version log, branches, and registration (the project-delete op). */
    public void deleteProject(String projectId) {
        write(projectId, () -> {
            provider.deleteProject(projectId);
            // What this engine knows of it by its id, which another project may have next.
            idIndex.remove(projectId);
            operationsSinceSnapshot.remove(projectId);
            if (snapshotPolicy instanceof ConfigurableSnapshotPolicy configured) {
                configured.clear(projectId);
            }
            return null;
        });
    }

    public int versionCount(String projectId) {
        return read(projectId, () -> provider.versionCount(projectId));
    }

    /**
     * Appends a new version carrying an externally-supplied snapshot and an empty change
     * package — the re-baseline used by metamodel migration (spec §13.4). Older versions
     * remain as read-only history.
     */
    public Version reBaseline(String projectId, String branchName, Project migratedState, LogMessage log) {
        return reBaseline(projectId, branchName, null, migratedState, log);
    }

    /**
     * As {@link #reBaseline(String, String, Project, LogMessage)}, but refuses when the branch head is no longer
     * {@code migratedFrom}, the version the migrated state was computed from. Without this check a commit that
     * lands while a migration runs is silently dropped: the migrated copy of the older head is appended on top of
     * it. This engine knows nothing of maintenance mode, so this is its own check. {@code null} skips it.
     *
     * @throws IllegalStateException when the branch moved after {@code migratedFrom}; nothing is written
     */
    public Version reBaseline(String projectId, String branchName, VersionId migratedFrom, Project migratedState,
                              LogMessage log) {
        return reBaseline(projectId, branchName, migratedFrom, migratedState, log, null);
    }

    /**
     * As {@link #reBaseline(String, String, VersionId, Project, LogMessage)}, recording which metamodel each side
     * of the cut was stored under, so a client opening a version from before the migration can know it needs the
     * older metamodel.
     *
     * <p>Inside the write lock, before the append, every version of the project with no recorded metamodel is
     * recorded under the project's current one — the metamodel being migrated <em>from</em>. Those are versions
     * written before per-version metamodels existed, and this is the last moment the server can say which
     * metamodel they were written under; after it the project records the target. Recorded ones are left alone.
     * The re-baseline itself is then recorded under {@code targetMetamodelId}, or under the current metamodel
     * when that is null (a migration that names no target does not change the project's metamodel).
     *
     * <p>The one claim this can get wrong: a project migrated <em>before</em> this existed and migrated again
     * after. Its versions from before the first migration were written under an older metamodel than the one it
     * records now, and nothing kept which, so they are recorded under the one it records now.
     */
    public Version reBaseline(String projectId, String branchName, VersionId migratedFrom, Project migratedState,
                              LogMessage log, String targetMetamodelId) {
        // As `share`: the state is the caller's, so the digest needs neither a resolve nor the write lock.
        Project stable = migratedState.copy();
        String digest = ProjectDigest.of(stable);
        return write(projectId, () -> {
            Branch branch = requireBranch(projectId, branchName);
            if (migratedFrom != null && !migratedFrom.equals(branch.head())) {
                throw new IllegalStateException("branch " + branchName + " of " + projectId + " moved from "
                        + migratedFrom + " to " + branch.head() + " while it was being migrated; nothing was written");
            }
            Version base = provider.version(projectId, branch.head());
            int seq = provider.nextVersionNumber(projectId);
            VersionId id = VersionId.of("v" + seq);
            // A migration appends no operations, so the chain carries forward unchanged — the history a client
            // replays did not gain anything to replay.
            Version version = new Version(id, branch.name(), seq, base.id(), null,
                    new ChangePackage(List.of(), stamped(log)), Snapshot.of(stable, digest),
                    HistoryChain.fold(base.historyChain(), List.of()));
            String migratingFrom = provider.metamodel(projectId).orElse(null);
            provider.recordUnrecordedVersionMetamodels(projectId, migratingFrom);
            provider.append(projectId, version);
            recordStoredUnder(projectId, id, targetMetamodelId != null ? targetMetamodelId : migratingFrom);
            provider.setBranchHead(projectId, branch.name(), id);
            return version;
        });
    }

    /** Records the metamodel a version was stored under, when there is one to record. */
    private void recordStoredUnder(String projectId, VersionId id, String metamodelId) {
        if (metamodelId != null) {
            provider.setVersionMetamodel(projectId, id, metamodelId);
        }
    }

    /**
     * The metamodel each version of the project was stored under, {@code version id → metamodel id}, for the
     * versions that have one recorded; see {@link PersistenceProvider#setVersionMetamodel}.
     */
    public java.util.Map<String, String> versionMetamodels(String projectId) {
        return read(projectId, () -> provider.versionMetamodels(projectId));
    }

    /**
     * Records the authenticated principal that committed {@code id} — first record wins; see
     * {@link PersistenceProvider#recordVersionCommitter}. Taken under the project's write lock so it cannot
     * interleave with an import or delete of the same project.
     */
    public void recordCommitter(String projectId, VersionId id, String username) {
        if (username == null) {
            return;
        }
        write(projectId, () -> {
            provider.recordVersionCommitter(projectId, id, username);
            return null;
        });
    }

    /** Who committed each version, {@code version id → username}, for the versions that have one recorded. */
    public java.util.Map<String, String> versionCommitters(String projectId) {
        return read(projectId, () -> provider.versionCommitters(projectId));
    }

    public Branch requireBranch(String projectId, String branchName) {
        return read(projectId, () -> {
            Branch branch = provider.branch(projectId, branchName);
            if (branch == null) {
                throw new IllegalArgumentException("no such branch: " + branchName + " in " + projectId);
            }
            return branch;
        });
    }
}
