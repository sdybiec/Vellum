package com.humanfactor.emf.repository.clientkit.emf.workspace;

import com.humanfactor.emf.repository.client.ChangeRecorder;
import com.humanfactor.emf.repository.client.progress.Cancellation;
import com.humanfactor.emf.repository.client.progress.ProgressSink;
import com.humanfactor.emf.repository.client.workspace.ServerConnection;
import com.humanfactor.emf.repository.clientkit.emf.EmfProjectWithFiles;
import com.humanfactor.emf.repository.clientkit.emf.NotificationChangeRecorder;
import com.humanfactor.emf.repository.conflict.ReservationContributor;
import com.humanfactor.emf.repository.merge.HeadlessMergePolicy;
import com.humanfactor.emf.repository.model.Project;

import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.xmi.XMIResource;

import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * The EMF-flavored entry point (golden-paths design note §Option 2): binds one {@link ServerConnection} and hands
 * back EMF-backed {@link EmfWorkspaceProject} handles — the same shape as the neutral façade, one binding down.
 *
 * <pre>{@code
 * // over an authenticated HTTP client:
 * EmfWorkspaceProject p = EmfWorkspace.of(ServerConnection.http(httpClient)).checkout("library", extlibPackage);
 * // or in-process, straight onto a RepositoryService (e.g. a LocalServer):
 * EmfWorkspaceProject p = EmfWorkspace.of(InProcessServerConnection.of(server.service())).checkout("library", pkg);
 * }</pre>
 *
 * <p>A {@link ServerConnection} is deliberately the input rather than the neutral {@code WorkspaceSdk}: the EMF
 * binding builds its own write-through {@code EmfProject}-backed project space (not the SDK's neutral one), so it
 * layers onto the connection seam without reaching into the SDK's registry. Both the HTTP
 * ({@code ServerConnection.http(...)}) and in-process ({@code InProcessServerConnection.of(...)}) bindings work.
 */
public final class EmfWorkspace {

    /** The default client id stamped into commit log messages. */
    public static final String DEFAULT_CLIENT_ID = "vellum-emf";

    /**
     * How a handle from this workspace records its edits. Flat notification recording by default, which is what
     * {@link EmfWorkspaceProject} has always wired and what a caller with no command stack should keep.
     */
    public static final Function<XMIResource, ChangeRecorder> NOTIFICATION_RECORDING =
            NotificationChangeRecorder::new;

    private final ServerConnection connection;
    private final String clientId;
    private final Clock clock;
    private final Function<XMIResource, ChangeRecorder> recording;
    private final String declaredMetamodelId; // null = handles from this workspace declare nothing

    /** Where a checkout says how far it has got, or {@code ProgressSink.NONE}. See {@link #reportingTo}. */
    private final ProgressSink progress;

    /** Whether the user has asked a share to stop, or {@code Cancellation.NONE}. See {@link #stoppableBy}. */
    private final Cancellation stop;

    /** The application's own conflict rules, given to every handle. See {@link #reserving}. */
    private final List<ReservationContributor> reservations;

    /** Which lists with {@code eKeys} a merge asks about. See {@link #askingAboutDuplicatesIn}. */
    private final Predicate<EReference> askedAbout;

    private EmfWorkspace(ServerConnection connection, String clientId, Clock clock,
                         Function<XMIResource, ChangeRecorder> recording, String declaredMetamodelId) {
        this(connection, clientId, clock, recording, declaredMetamodelId, ProgressSink.NONE);
    }

    private EmfWorkspace(ServerConnection connection, String clientId, Clock clock,
                         Function<XMIResource, ChangeRecorder> recording, String declaredMetamodelId,
                         ProgressSink progress) {
        this(connection, clientId, clock, recording, declaredMetamodelId, progress, Cancellation.NONE, List.of(), list -> true);
    }

    private EmfWorkspace(ServerConnection connection, String clientId, Clock clock,
                         Function<XMIResource, ChangeRecorder> recording, String declaredMetamodelId,
                         ProgressSink progress, Cancellation stop, List<ReservationContributor> reservations,
                         Predicate<EReference> askedAbout) {
        this.connection = connection;
        this.clientId = clientId;
        this.clock = clock;
        this.recording = recording;
        this.declaredMetamodelId = declaredMetamodelId;
        this.progress = progress == null ? ProgressSink.NONE : progress;
        this.stop = stop == null ? Cancellation.NONE : stop;
        this.reservations = reservations;
        this.askedAbout = askedAbout;
    }

    /**
     * This workspace, reporting a checkout's progress to {@code sink} (S-09, T-14.45).
     *
     * <p>Additive on the fluent builder, like {@link #declaring}: a new instance rather than a setter, because
     * this class is a value several handles may be taken from and a caller that reports one checkout must not
     * silently start reporting somebody else's.
     *
     * <p><b>Two tasks, not one</b>, because S-09 measured two different costs and a single bar over both would
     * stall at the handover. The decode is the server's — 53–72% of a large checkout — and the materialisation
     * is EMF's, 26–45%; each gets its own {@code begin}, so a binding renders a bar that reaches the end of one
     * phase and starts the next rather than one that appears to freeze at three quarters.
     *
     * <p>What the decode can report depends on the binding underneath: the in-process one carries the counter to
     * the codec, and the HTTP one reports nothing because the decode is in another process. Both are honest, and
     * {@code ServerConnection.checkout(String, WorkCounter)} says why the second is not a gap.
     */
    public EmfWorkspace reportingTo(ProgressSink sink) {
        return new EmfWorkspace(connection, clientId, clock, recording, declaredMetamodelId, sink, stop,
                reservations, askedAbout);
    }

    /**
     * This workspace, with {@code cancellation} able to stop a share at its one declared safe point.
     *
     * <p>Additive like {@link #reportingTo}, and for the same reason: a new instance rather than a setter,
     * because a caller who can stop their own publish must not silently gain the power to stop somebody else's.
     *
     * <p><b>It stops a share and nothing else today.</b> A checkout offers no safe point — its cost is the
     * server's decode, and there is no instant on this side where abandoning leaves nothing behind — so passing
     * a cancellation here does not make one stoppable. {@code SafePoint} is the closed set, and what it does not
     * list it does not offer; the workbench's own binding implements {@code ProgressSink} and
     * {@code Cancellation} together, so the seam being wired for one operation and not the other is visible
     * there rather than hidden.
     */
    public EmfWorkspace stoppableBy(Cancellation cancellation) {
        return new EmfWorkspace(connection, clientId, clock, recording, declaredMetamodelId, progress,
                cancellation, reservations, askedAbout);
    }

    /**
     * The same workspace, whose handles also apply the application's own <b>conflict rules</b>: each contributor maps
     * an operation to the {@link com.humanfactor.emf.repository.conflict.Reservation}s it claims, and an edit here
     * conflicts with an edit there where their claims do. {@link EmfWorkspaceProject#conflicts()}, {@code update},
     * {@code resolve}, {@code push} and {@code sync} all apply them. Rules already added are kept.
     *
     * <pre>{@code
     * // Any two concurrent edits of one document's status conflict, even to the same value.
     * record StatusEdit(ModelElementId document) implements Reservation {
     *     public Severity conflictsWith(Reservation other) {
     *         return equals(other) ? Severity.HARD : Severity.NONE;
     *     }
     *     public List<Object> keys() { return List.of(document); }
     * }
     *
     * EmfWorkspace.of(conn).reserving((operations, claims) -> {
     *     for (AbstractOperation op : operations)
     *         if (op instanceof AttributeOperation a && a.featureName().equals("status"))
     *             claims.add(new StatusEdit(a.modelElementId()));
     * });
     * }</pre>
     *
     * <p>A rule can raise a conflict and never hide one, and the project's own settings still apply. Rules are code, so
     * they hold only for the clients that install them: see
     * {@link com.humanfactor.emf.repository.client.SynchronizationController#withReservations}.
     */
    public EmfWorkspace reserving(ReservationContributor... rules) {
        List<ReservationContributor> all = new ArrayList<>(reservations);
        all.addAll(List.of(rules));
        return new EmfWorkspace(connection, clientId, clock, recording, declaredMetamodelId, progress, stop,
                List.copyOf(all), askedAbout);
    }

    /**
     * The same workspace, whose handles ask about a duplicate key only in {@code lists}, instead of in every list whose
     * reference declares {@code eKeys}.
     *
     * <p>A merge that would leave two elements of such a list with the same key, when neither user had them so, is a
     * conflict to decide. An application that has a check of its own, or whose policy is only to warn, leaves those lists
     * out: both users' edits then merge, duplicate and all, and the merge says nothing about it.
     *
     * <pre>{@code
     * // This application reports a duplicate itself; only a badge number is worth stopping a merge for.
     * EmfWorkspace.of(conn).askingAboutDuplicatesIn(list -> list == StaffPackage.Literals.DEPT__BADGES);
     * }</pre>
     *
     * <p>{@code lists} is given each reference that has keys, and is asked again at every merge, preview and
     * {@link EmfWorkspaceProject#conflicts()}, so its answer may depend on something that changes, such as a setting. The
     * last call on this builder wins.
     *
     * <p>It is about this client's questions and nothing else. A server that refuses metamodel violations still refuses a
     * commit that introduces a duplicate, so on such a project a list left out here lets a user merge into a commit that
     * is refused until one of the two is changed. A key declared by a {@code FeatureConflictPolicy} or in the project's
     * settings is a separate rule, and this does not turn it off.
     */
    public EmfWorkspace askingAboutDuplicatesIn(Predicate<EReference> lists) {
        return new EmfWorkspace(connection, clientId, clock, recording, declaredMetamodelId, progress, stop,
                reservations, Objects.requireNonNull(lists, "lists"));
    }

    /** {@code handle}, with this workspace's conflict rules installed before anything syncs through it. */
    private EmfWorkspaceProject ruled(EmfWorkspaceProject handle) {
        handle.sync().controller().withReservations(reservations.toArray(new ReservationContributor[0]));
        ((EmfProjectWithFiles) handle.space().project()).askAboutDuplicatesIn(askedAbout);
        return handle;
    }

    /**
     * The same workspace on another branch of its projects: checkout, resume, commits and updates are then of that
     * branch. A handle stays on the branch it was opened on, so switching is opening a second one; a kept copy of each
     * ({@link EmfWorkspaceProject#keepWithPending}, in a file of its own) holds that branch's uncommitted edits.
     *
     * <pre>{@code
     * workspace.createBranch("library", "draft", project.baseVersion());
     * EmfWorkspaceProject draft = workspace.onBranch("draft").checkout("library", extlibPackage);
     * }</pre>
     *
     * <p>A project is always created on the default branch, so {@code share} and {@code createLocal} are refused on any
     * other. A branch the server does not have shows when a project is opened.
     */
    public EmfWorkspace onBranch(String branch) {
        return new EmfWorkspace(connection.onBranch(branch), clientId, clock, recording, declaredMetamodelId, progress,
                stop, reservations, askedAbout);
    }

    /** The branch handles from this workspace are on. */
    public String branch() {
        return connection.branch();
    }

    /** The names of a project's branches, the default one first and the others by name. Asks the server. */
    public List<String> branches(String projectId) {
        return connection.branches(projectId);
    }

    /**
     * Makes a branch of a project on the server, starting at {@code from}. No handle moves to it: open one with
     * {@link #onBranch}.
     *
     * @throws RuntimeException if the project has a branch of that name, or no such version
     */
    public void createBranch(String projectId, String name, VersionId from) {
        connection.createBranch(projectId, name, from);
    }

    private void requireDefaultBranch() {
        if (!Branch.DEFAULT.equals(connection.branch())) {
            throw new IllegalStateException("a project is created on " + Branch.DEFAULT + ", not on "
                    + connection.branch());
        }
    }

    /** Bind a connection with default identity ({@link #DEFAULT_CLIENT_ID}) and the system clock. */
    public static EmfWorkspace of(ServerConnection connection) {
        return new EmfWorkspace(connection, DEFAULT_CLIENT_ID, Clock.systemUTC(), NOTIFICATION_RECORDING, null);
    }

    /** Bind a connection with an explicit client id (stamped into commit log messages) and clock. */
    public static EmfWorkspace of(ServerConnection connection, String clientId, Clock clock) {
        return new EmfWorkspace(connection, clientId, clock, NOTIFICATION_RECORDING, null);
    }

    /**
     * The same workspace, whose handles record through {@code recording} instead of a flat
     * {@link NotificationChangeRecorder}.
     *
     * <h2>What this is for</h2>
     * {@link com.humanfactor.emf.repository.clientkit.emf.CommandStackChangeRecorder} groups the operations a
     * command fires into one composite, which is the unit conflict detection and merge reason about. It was
     * reachable only by building a {@link com.humanfactor.emf.repository.clientkit.emf.workspace}-free spine by
     * hand ({@code VellumEmfEditingSession}) — and a caller who did that gave up everything this handle manages:
     * the push-with-rebase loop, and the suspend-around-apply that stops an incoming span echoing back as local
     * edits. Recording strategy and sync lifecycle are independent, and {@link RecorderManagedController} already
     * took the {@link ChangeRecorder} interface; only this factory was hardcoded.
     *
     * <h2>The ordering this preserves</h2>
     * The function is applied where {@code new NotificationChangeRecorder(resource)} was: after the checkout has
     * been mapped into the write-through resource and before the recorder is installed, so the initial load is not
     * mistaken for local edits. A caller must not install the recorder it returns — the managed controller does
     * that, and doing it twice records everything twice.
     *
     * <pre>{@code
     * VellumCommandStack stack = new VellumCommandStack();
     * EmfWorkspaceProject p = EmfWorkspace.of(conn)
     *         .recordedBy(resource -> new CommandStackChangeRecorder(resource, stack))
     *         .checkout("library", metamodel);
     * }</pre>
     *
     * @param recording builds the recorder for a handle's resource; called once per handle
     */
    public EmfWorkspace recordedBy(Function<XMIResource, ChangeRecorder> recording) {
        // With progress and stop carried over: this used to drop both, so reportingTo(sink).recordedBy(r)
        // reported nothing, which the fluent shape gives a caller no reason to expect.
        Objects.requireNonNull(recording, "recording");
        return new EmfWorkspace(connection, clientId, clock,
                opensSeveralModels() ? new EmfWorkspaceProject.RecordingEachModel(recording, furtherMetamodels()) : recording,
                declaredMetamodelId, progress, stop,
                reservations, askedAbout);
    }

    /**
     * The same workspace, whose handles open a project as <b>several models</b>, each {@code Model} node of its folders
     * in a live resource of its own: {@link EmfWorkspaceProject#models}. Applies to {@code checkout}, {@code share},
     * {@code createLocal}, {@code resume} and {@code openKept}.
     *
     * <p>What is separate is a model's resource, its recorder and so its undo: {@link #recordedBy}'s function is called
     * once for each resource, and should give each a command stack of its own. What is shared is everything else.
     * There is one list of pending operations, so commit, update, conflicts, revert and a kept copy are the whole
     * project's, and one set of ids, so an element of one model can refer to one of another.
     *
     * <p>{@link EmfWorkspaceProject#resource()} then holds what no listed model contains: everything, in a project
     * without folders. An element put at the top of a model's resource beside its root is moved there too, because
     * nothing in the project says which model it belongs to.
     *
     * <p>Undoing an edit another model's edit followed adds the opposite edit instead of removing the first, as
     * {@link com.humanfactor.emf.repository.clientkit.emf.CommandStackChangeRecorder.UndoAfterDivergence#KEEP_COMPENSATING}
     * describes. An update that changes the project discards undo in every model, as it does with one.
     *
     * <p>All the models conform to the one metamodel the handle is opened with; {@link #withSeveralModels(EPackage...)}
     * adds others. A handle without this cannot open a project that has folders.
     */
    public EmfWorkspace withSeveralModels() {
        return opensSeveralModels() ? this : withSeveralModels(new EPackage[0]);
    }

    /**
     * {@link #withSeveralModels()}, where a model may also be of one of {@code further}: metamodels the application knows
     * beside the one it opens a project with, which is the one the project records.
     *
     * <p>Give every one the application can edit. The metamodels may have classes of one name, because the project
     * stores a further one's classes under qualified names
     * ({@link com.humanfactor.emf.repository.model.TypeNames}). A class that the first metamodel's references reach is
     * not further, whichever package declares it. A project with a model of a metamodel that is not given is refused
     * when it is opened.
     */
    public EmfWorkspace withSeveralModels(EPackage... further) {
        Function<XMIResource, ChangeRecorder> each =
                recording instanceof EmfWorkspaceProject.RecordingEachModel several ? several.each() : recording;
        return new EmfWorkspace(connection, clientId, clock,
                new EmfWorkspaceProject.RecordingEachModel(each, List.of(further)), declaredMetamodelId, progress, stop,
                reservations, askedAbout);
    }

    private List<EPackage> furtherMetamodels() {
        return recording instanceof EmfWorkspaceProject.RecordingEachModel several ? several.further() : List.of();
    }

    private boolean opensSeveralModels() {
        return recording instanceof EmfWorkspaceProject.RecordingEachModel;
    }

    /**
     * The same workspace, whose handles <b>declare {@code metamodelId}</b> on every commit, so a server that
     * recorded a metamodel id for the project refuses a build of the wrong vintage (spec §14.1). The default
     * declares nothing, which is what every caller written before this method does.
     *
     * <p>A project this workspace {@linkplain #share shares} is recorded under {@code metamodelId}, so its later
     * commits are checked against the id it was published with, and a reader can ask the server which metamodel
     * the project holds. Over a connection that cannot record one, a declared share throws rather than publishing
     * the project unrecorded.
     *
     * <pre>{@code
     * EmfWorkspaceProject p = EmfWorkspace.of(conn)
     *         .declaring("http://example.org/library/2")   // this build's metamodel line
     *         .checkout("library", metamodel);
     * }</pre>
     *
     * <p>A string the caller chooses rather than {@code metamodel.getNsURI()} of the package passed to
     * {@link #checkout(String, EPackage)}, and the reason is on
     * {@link com.humanfactor.emf.repository.client.SynchronizationController#withDeclaredMetamodel}: what
     * identity a mismatch is worth refusing over is the embedder's compatibility rule, and an nsURI would impose
     * exact-version equality on embedders whose own rule is looser. A multi-package metamodel has no single
     * nsURI to take, either — this method's caller knows which of the eight is the identity, and this class
     * does not.
     */
    public EmfWorkspace declaring(String metamodelId) {
        return new EmfWorkspace(connection, clientId, clock, recording, metamodelId, progress, stop,
                reservations, askedAbout);
    }

    /**
     * Check out {@code projectId}'s head as an EMF-backed handle over a live resource named for the project. The
     * {@code metamodel} is the {@link EPackage} the checked-out model conforms to.
     */
    public EmfWorkspaceProject checkout(String projectId, EPackage metamodel) {
        return checkout(projectId, metamodel, projectId + ".xmi");
    }

    /** {@link #checkout(String, EPackage)} with an explicit resource URI name. */
    public EmfWorkspaceProject checkout(String projectId, EPackage metamodel, String resourceName) {
        return ruled(EmfWorkspaceProject.checkout(connection, projectId, metamodel, resourceName, clientId, clock,
                recording, declaredMetamodelId, progress));
    }

    /**
     * Open {@code projectId} from a copy an earlier session {@linkplain EmfWorkspaceProject#keep kept}, catching it
     * up to the server's head, rather than checking it out whole.
     *
     * <p>Configured as {@link #checkout} is — the same recorder, declared metamodel and progress sink — so the
     * handle is as safe to commit from as a checked-out one. What differs is the cost: reading the copy back and
     * the commits since its version, instead of the whole project from the server. When the copy cannot be used
     * — another project's, unreadable, or at a version this server cannot continue from — the project is checked
     * out whole and {@link Resumed#fullCheckoutBecause} says why; the handle is at head either way.
     *
     * <p>A copy {@linkplain EmfWorkspaceProject#keepWithPending kept with uncommitted operations} resumes with them
     * pending, at the copy's version rather than head: catching up would merge the server's changes into the user's
     * uncommitted work before anyone had seen it, so that is left to {@link EmfWorkspaceProject#update()} or
     * {@link EmfWorkspaceProject#push(String)}, as for any handle with pending work.
     *
     * <p>When the server cannot be reached, a copy that records its history opens from the file alone, at its own
     * version, with any operations kept with it pending: what an offline client's Open is. The check that the
     * server's history at that version is the copy's is then made by the handle's first sync verb, before anything
     * is sent, and {@link EmfWorkspaceProject#historyUnconfirmed()} says it is still to be made. A copy that records
     * no history cannot be told from another history's, so it still needs the server, and the checkout's failure
     * is thrown.
     */
    public Resumed resume(String projectId, EPackage metamodel, KeptCopy kept) {
        return resume(projectId, metamodel, kept, projectId + ".xmi");
    }

    /** {@link #resume(String, EPackage, KeptCopy)} with an explicit resource URI name. */
    public Resumed resume(String projectId, EPackage metamodel, KeptCopy kept, String resourceName) {
        Resumed resumed = EmfWorkspaceProject.resume(connection, projectId, metamodel, kept, resourceName, clientId,
                clock, recording, declaredMetamodelId, progress);
        ruled(resumed.project());
        return resumed;
    }

    /**
     * Open {@code projectId} from a kept copy alone, asking the server nothing: at the copy's own version, with any
     * operations kept with it pending, exactly as {@link #resume(String, EPackage, KeptCopy) resume} opens it when
     * the server cannot be reached.
     *
     * <p>For a caller that knows {@code resume} cannot use the copy, such as when the project was deleted from the
     * server, and whose user still has uncommitted work in it: {@code resume} would check out instead, which fails
     * when there is no project. The handle's history is {@linkplain EmfWorkspaceProject#historyUnconfirmed()
     * unconfirmed}, so its first sync verb asks the server and throws {@link KeptHistoryDiffersException}, sending
     * nothing, unless the server holds the copy's history after all. The copy's files are not changed.
     *
     * <p>There is no checkout to fall back to, so a copy that cannot be used fails.
     *
     * @throws IllegalArgumentException when the copy was kept for another project, or records no history, so that
     *                                  the server could never confirm it
     * @throws java.io.UncheckedIOException when the copy cannot be read
     * @throws IllegalStateException    when the operations kept with the copy are not for it
     */
    public EmfWorkspaceProject openKept(String projectId, EPackage metamodel, KeptCopy kept) {
        return openKept(projectId, metamodel, kept, projectId + ".xmi");
    }

    /** {@link #openKept(String, EPackage, KeptCopy)} with an explicit resource URI name. */
    public EmfWorkspaceProject openKept(String projectId, EPackage metamodel, KeptCopy kept, String resourceName) {
        return ruled(EmfWorkspaceProject.openKept(connection, projectId, metamodel, kept, resourceName, clientId,
                clock, recording, declaredMetamodelId, progress));
    }

    /**
     * Open an upgraded project with the uncommitted edits of a copy kept before the upgrade (design note
     * {@code clients-across-a-model-upgrade.md}, §4). {@link #resume} cannot: no changes lead from the copy's version to
     * the upgraded project, and the edits name features of the old model.
     *
     * <p>The copy is first brought to the last version before the upgrade, which merges the edits with other users' under
     * {@code policy}. Then two states are upgraded with {@code upgrade}, that version as it was and with the edits, and
     * their difference becomes the pending edits. So an edit arrives as the difference it made: one that was undone is
     * gone, two to one value are one, and one to something the new model dropped is lost and reported
     * ({@link CarriedAcross#withoutEffect}). Attachments and project settings are carried as they are.
     *
     * <p>Reads two whole versions from the server and upgrades two states: for the first open after an upgrade, not for
     * every open. The copy's files are not changed. Once the caller has kept the returned project
     * ({@link EmfWorkspaceProject#keepWithPending}), that copy resumes like any other.
     *
     * @param oldMetamodel the metamodel the copy was kept under
     * @param metamodel    the metamodel the project was upgraded to; this workspace should
     *                     {@linkplain #declaring declare} it
     * @param upgrade      makes a state of the new model from one of the old: the same upgrade the server ran, keeping
     *                     element ids. It is given the model alone, and must not change what it is given
     * @param policy       decides conflicts between the edits and changes committed before the upgrade;
     *                     {@code AbortOnHardConflictPolicy} to carry nothing when there are any
     * @throws UpgradeNotCarriedException when the edits could not be carried, saying why; nothing has changed
     */
    public CarriedAcross carryAcrossUpgrade(String projectId, EPackage oldMetamodel, EPackage metamodel, KeptCopy kept,
                                            UnaryOperator<Project> upgrade, HeadlessMergePolicy policy) {
        if (opensSeveralModels()) {
            throw new UnsupportedOperationException("Uncommitted edits cannot be carried across an upgrade of a project "
                    + "opened as several models yet: commit them before the project is upgraded");
        }
        CarriedAcross carried = AcrossAnUpgrade.carry(connection, projectId, oldMetamodel, metamodel, kept, upgrade,
                policy, projectId + ".xmi", clientId, clock, recording, declaredMetamodelId, progress, this::ruled);
        ruled(carried.project());
        return carried;
    }

    /**
     * A local project: {@code seed} as a model only this client holds, which it can edit, keep and resume without
     * the server, until {@link EmfWorkspaceProject#share(String)} publishes it under {@code projectId}. Nothing is
     * sent until then, so the id is not checked against the server here.
     */
    public EmfWorkspaceProject createLocal(String projectId, Project seed, EPackage metamodel) {
        return createLocal(projectId, seed, metamodel, projectId + ".xmi");
    }

    /** {@link #createLocal(String, Project, EPackage)} with an explicit resource URI name. */
    public EmfWorkspaceProject createLocal(String projectId, Project seed, EPackage metamodel, String resourceName) {
        requireDefaultBranch();
        return ruled(EmfWorkspaceProject.local(connection, projectId, seed, metamodel, resourceName, clientId, clock,
                recording, declaredMetamodelId));
    }

    /** Publish {@code seed} as a new project and return an EMF-backed handle over it. */
    public EmfWorkspaceProject share(String projectId, Project seed, EPackage metamodel, String message) {
        return share(projectId, seed, metamodel, message, projectId + ".xmi");
    }

    /** {@link #share(String, Project, EPackage, String)} with an explicit resource URI name. */
    public EmfWorkspaceProject share(String projectId, Project seed, EPackage metamodel, String message,
                                     String resourceName) {
        requireDefaultBranch();
        return ruled(EmfWorkspaceProject.share(connection, projectId, seed, metamodel, message, resourceName, clientId,
                clock, recording, declaredMetamodelId, progress, stop));
    }
}
