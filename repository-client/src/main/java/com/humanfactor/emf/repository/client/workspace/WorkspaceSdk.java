package com.humanfactor.emf.repository.client.workspace;

import com.humanfactor.emf.repository.client.ApiChangeRecorder;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.client.SynchronizationController;
import com.humanfactor.emf.repository.client.SyncResults.CommitResult;
import com.humanfactor.emf.repository.client.SyncResults.SyncResult;
import com.humanfactor.emf.repository.client.SyncResults.UpdateResult;
import com.humanfactor.emf.repository.client.workspace.directory.DirectoryFacade;
import com.humanfactor.emf.repository.client.workspace.exchange.WorkspaceExport;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.merge.HeadlessMergePolicy;
import com.humanfactor.emf.repository.merge.MergeResult;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.security.Credentials;
import com.humanfactor.emf.repository.api.RepositoryEndpoint;
import com.humanfactor.emf.repository.api.CheckoutResult;
import com.humanfactor.emf.repository.conflict.ReservationContributor;
import com.humanfactor.emf.repository.transport.http.client.RepositoryHttpClient;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The single façade over the registries, locator, and Core SDK (spec §11). It constructs a
 * {@code SynchronizationController} per project space from its origin {@link ServerInfo} + active
 * {@link UserSession}, routes commit/update/sync through it, and persists the registry on every
 * mutation. The full lifecycle is wired: add/remove servers, login/logout, share/checkout,
 * edit/commit/update/resolve, version checkout, and self-contained bundle export/import.
 */
public final class WorkspaceSdk implements AutoCloseable {

    private final WorkspaceLocator locator;
    private final Workspace workspace;
    private final ConnectionProvider connections;
    private final String clientId;
    private final Clock clock;

    private static final String BRANCH = Branch.DEFAULT;

    private final Map<String, ProjectSpace> openSpaces = new HashMap<>();
    private final Map<String, SynchronizationController> controllers = new HashMap<>();
    private ReservationContributor[] reservations = {};

    public WorkspaceSdk(WorkspaceLocator locator, Workspace workspace, ConnectionProvider connections) {
        this(locator, workspace, connections, "vellum-client", Clock.systemUTC());
    }

    public WorkspaceSdk(WorkspaceLocator locator, Workspace workspace, ConnectionProvider connections,
                        String clientId, Clock clock) {
        this.locator = locator;
        this.workspace = workspace;
        this.connections = connections;
        this.clientId = clientId;
        this.clock = clock;
    }

    /** Locate the workspace at {@code root} with a given connection provider (spec §11). */
    public static WorkspaceSdk open(Path root, ConnectionProvider connections) {
        WorkspaceLocator locator = WorkspaceLocator.atRoot(root);
        return new WorkspaceSdk(locator, locator.locate(), connections);
    }

    /** Locate the workspace at {@code root} with the default HTTPS connection provider (spec §11). */
    public static WorkspaceSdk open(Path root) {
        return open(root, ConnectionProvider.httpDefault());
    }

    /**
     * Adds an application's own conflict rules to every project space opened through this SDK, already open ones
     * included. Returns {@code this} for chaining; rules already added are kept. See
     * {@link SynchronizationController#withReservations} for what a rule can do and which clients it holds for.
     */
    public WorkspaceSdk withReservations(ReservationContributor... rules) {
        controllers.values().forEach(controller -> controller.withReservations(rules));
        List<ReservationContributor> all = new ArrayList<>(List.of(reservations));
        all.addAll(List.of(rules));
        reservations = all.toArray(new ReservationContributor[0]);
        return this;
    }

    // --- servers & sessions ---

    public ServerInfo addServer(String id, String host, int port, Protocol protocol, String repo) {
        ServerInfo server = new ServerInfo(id, host, port, protocol, repo);
        workspace.addServer(server);
        persist();
        return server;
    }

    public UserSession login(String serverId, String username, String password, boolean remember) {
        ServerInfo server = server(serverId);
        RepositoryEndpoint endpoint = server.endpoint();
        if (!(endpoint instanceof RepositoryHttpClient http)) {
            throw new UnsupportedOperationException("login requires an HTTPS server");
        }
        UserSession session = UserSession.login(server, new Credentials(username, password),
                SessionAuthenticator.http(http));
        workspace.addSession(session);
        persist(); // registry stores session metadata only — never the token (spec §13.2)
        return session;
    }

    // --- projects ---

    /** Publish a new project to a server and register it locally (spec §11). */
    public ProjectSpace share(String serverId, String projectId, String localName, Project initial) {
        ServerConnection conn = connect(serverId);
        VersionId root = conn.share(projectId, initial, log("share " + projectId));
        return register(serverId, projectId, localName, initial, root, conn);
    }

    /** Fetch a project's head and register it locally (spec §11). */
    public ProjectSpace checkout(String serverId, String projectId, String localName) {
        ServerConnection conn = connect(serverId);
        CheckoutResult r = conn.checkout(projectId);
        return register(serverId, projectId, localName, r.project(), r.version(), conn);
    }

    /**
     * Publish a new project and return a task-shaped {@link WorkspaceProject} handle over it (design note
     * golden-paths §Option&nbsp;1) — the same as {@link #share(String, String, String, Project)} but returning the
     * handle whose verbs hide the collaborators, rather than the bare {@link ProjectSpace}.
     */
    public WorkspaceProject shareProject(String serverId, String projectId, String localName, Project initial) {
        share(serverId, projectId, localName, initial);
        return new WorkspaceProject(this, localName);
    }

    /** Fetch a project's head and return a task-shaped {@link WorkspaceProject} handle over it (design note §Option&nbsp;1). */
    public WorkspaceProject checkoutProject(String serverId, String projectId, String localName) {
        checkout(serverId, projectId, localName);
        return new WorkspaceProject(this, localName);
    }

    /** A task-shaped {@link WorkspaceProject} handle over an already-registered project space (design note §Option&nbsp;1). */
    public WorkspaceProject project(String localName) {
        return new WorkspaceProject(this, localName);
    }

    public List<ProjectSpaceHandle> list() { return workspace.projectSpaces(); }

    public List<ServerInfo> servers() { return workspace.servers(); }

    /**
     * Records a retry budget running out for one project, on that project's controller.
     *
     * <p>Here rather than on the handle because the controllers live here; a handle owning its own health would
     * split one project's counters across two objects. Silent for an unregistered name — a counter is not the
     * place to discover a typo.
     */
    public void recordRetriesExhausted(String localName) {
        SynchronizationController exhausted = controllers.get(localName);
        if (exhausted != null) {
            exhausted.recordRetriesExhausted();
        }
    }

    /** Materialize a project space (lazily, offline) and wire its controller (spec §11, §5.3). */
    public ProjectSpace use(String localName) {
        ProjectSpace cached = openSpaces.get(localName);
        if (cached != null) return cached;
        ProjectSpaceHandle handle = workspace.handle(localName).orElseThrow(
                () -> new IllegalArgumentException("no project space named " + localName));
        ProjectSpace ps = locator.open(handle);              // base snapshot + replayed pending
        ServerConnection conn = connect(handle.origin().serverId());
        openSpaces.put(localName, ps);
        controllers.put(localName, new SynchronizationController(conn.endpoint(), ps)
                .withReservations(reservations));
        return ps;
    }

    // --- editing & sync ---

    public CommitResult commit(String localName, String message) {
        use(localName);
        CommitResult result = controllers.get(localName).commit(log(message));
        if (result.status() == CommitResult.Status.COMMITTED) advance(localName);
        return result;
    }

    public UpdateResult update(String localName, HeadlessMergePolicy policy) {
        use(localName);
        UpdateResult result = controllers.get(localName).update(policy);
        if (result.status() == UpdateResult.Status.UPDATED || result.status() == UpdateResult.Status.MERGED) {
            advance(localName);
        }
        return result;
    }

    public SyncResult sync(String localName, String message) {
        use(localName);
        SyncResult result = controllers.get(localName).sync(log(message));
        if (result.isCommitted()) advance(localName);
        return result;
    }

    /**
     * {@link #sync(String, String)}, waiting and retrying while the project is locked by someone else.
     *
     * <h2>Why the façade owns this and not the caller</h2>
     * The sync lock never blocks: {@code LockManager.acquire} refuses a contender immediately and throws, and
     * there is no queue and no fairness guarantee behind it, so a client that does not wait simply loses to
     * whoever asks next. Every adopter of the locked path therefore writes the same loop, and the benchmark suite
     * measured what the plausible wrong versions cost — see {@link SyncRetry}.
     *
     * <p>Two shapes of "someone else holds it" are retried, and they are different types for the same condition:
     * {@link com.humanfactor.emf.repository.api.LockUnavailableException} when the <em>acquisition</em> is refused,
     * and a {@code CommitRejectedException} whose reason is {@code LOCKED} when the lock is taken between our
     * acquiring it and our commit — a narrow race, but one that used to be indistinguishable from a stale base and
     * so could not be retried on purpose. A {@code CONFLICT} result is returned untouched: it means the merge
     * policy declined the merge, which retrying cannot change and which only the caller can decide about.
     *
     * @throws SyncNotConvergedException if the project stayed locked for the whole deadline. The local work is
     *         untouched and the next call carries it.
     */
    public SyncResult syncWhenFree(String localName, String message, SyncRetry retry) {
        SyncRetry.Budget budget = retry.begin();
        com.humanfactor.emf.repository.api.LockUnavailableException lastRefusal = null;
        while (budget.mayAttempt()) {
            budget.attempted();
            try {
                return sync(localName, message);
            } catch (com.humanfactor.emf.repository.api.LockUnavailableException heldByAnother) {
                lastRefusal = heldByAnother;
                // Capped by the holder's remaining lease, so a retry never sleeps past the moment the lock is
                // certainly free. NOT slept out: the lease is ~30,000x a measured hold, so waiting for it would
                // turn a millisecond into thirty seconds on almost every refusal. See LockUnavailableException.
                if (!budget.pauseAtMost(remainingLease(heldByAnother), SyncWait.Cause.lockHeld(
                        "sync", localName, heldByAnother.holder(), remainingLease(heldByAnother)))) {
                    break; // interrupted — let the interrupt stand rather than retrying through it
                }
            } catch (com.humanfactor.emf.repository.api.CommitRejectedException refused) {
                if (!refused.isLocked()) {
                    throw refused; // a stale base is the caller's to handle: it needs an update, not a wait
                }
                // The narrow race: the lock was taken between our acquiring it and our commit. Same reason to
                // wait as above, and the refusal that carries the holder is a different type, so it is reported
                // with what this one knows rather than with a guess.
                if (!budget.pause(SyncWait.Cause.lockHeld("sync", localName, null, null))) {
                    break;
                }
            }
        }
        recordRetriesExhausted(localName);
        throw new SyncNotConvergedException("sync", localName, budget.attempts(), budget.elapsed(),
                describe(lastRefusal));
    }

    /** The holder's remaining lease as a cap, or {@code null} when the refusal did not carry one. */
    private static Duration remainingLease(com.humanfactor.emf.repository.api.LockUnavailableException refused) {
        return refused.hasRemainingLease() ? Duration.ofMillis(refused.remainingLeaseMillis()) : null;
    }

    /**
     * What the last refusal said, for the give-up report.
     *
     * <p>"held by bob, whose lease had 28s left" is diagnosable; "did not converge" is a shrug. This is the other
     * half of what carrying the lease buys — most of its value is in what a client can <em>say</em> when it stops,
     * not in how it sleeps.
     */
    private static String describe(com.humanfactor.emf.repository.api.LockUnavailableException refused) {
        if (refused == null) {
            return null;
        }
        return "last refused by " + SyncWait.describeHolder(refused.holder(), remainingLease(refused));
    }

    /** Locked update-then-commit under {@code policy} (spec §7.3) — see {@link SynchronizationController#sync}. */
    public SyncResult sync(String localName, String message, HeadlessMergePolicy policy) {
        use(localName);
        SyncResult result = controllers.get(localName).sync(log(message), policy);
        if (result.isCommitted()) advance(localName);
        return result;
    }

    /** The unified conflict inbox for a project space against the server head (spec §8.2). */
    public ConflictInbox conflicts(String localName) {
        ProjectSpace ps = use(localName);
        List<AbstractOperation> incoming = fetchIncoming(localName, ps); // the round trip, before the hop
        return ps.onModelThread(() -> new ConflictSurface().withReservations(reservations)
                .inbox(ps.project(), ps.pendingOperations(), incoming));
    }

    /** A speculative merge preview — mutates nothing (spec §8.5). */
    public MergePreview previewUpdate(String localName, HeadlessMergePolicy policy) {
        ProjectSpace ps = use(localName);
        return new ConflictSurface().withReservations(reservations)
                .preview(ps.project(), ps.pendingOperations(), fetchIncoming(localName, ps), policy);
    }

    private List<AbstractOperation> fetchIncoming(String localName, ProjectSpace ps) {
        ProjectSpaceHandle handle = workspace.handle(localName).orElseThrow();
        RepositoryEndpoint endpoint = connect(handle.origin().serverId()).endpoint();
        if (ps.baseVersion() == null) return List.of();
        return endpoint.update(handle.projectId(), BRANCH, ps.baseVersion()).operations();
    }

    // --- internals ---

    private ProjectSpace register(String serverId, String projectId, String localName,
                                  Project base, VersionId version, ServerConnection conn) {
        ServerInfo server = server(serverId);
        String stateKey = locator.projectSlot(projectId, localName);
        ProjectSpace ps = new ProjectSpace(projectId, base, version);
        ProjectSpaceHandle handle = new ProjectSpaceHandle(projectId, localName, server.ref(), version, stateKey);
        locator.checkpoint(handle, ps);   // enable durability (header + pending.log) + state.snap
        workspace.addHandle(handle);
        persist();
        openSpaces.put(localName, ps);
        controllers.put(localName, new SynchronizationController(conn.endpoint(), ps)
                .withReservations(reservations));
        return ps;
    }

    /** After a successful sync: refresh the base snapshot and the handle's base version, then persist. */
    private void advance(String localName) {
        ProjectSpace ps = openSpaces.get(localName);
        ProjectSpaceHandle old = workspace.handle(localName).orElseThrow();
        ProjectSpaceHandle updated = new ProjectSpaceHandle(
                old.projectId(), old.localName(), old.origin(), ps.baseVersion(), old.stateKey());
        workspace.addHandle(updated);
        locator.snapshot(updated, ps);
        persist();
    }

    private ServerConnection connect(String serverId) {
        ServerConnection connection = connections.connect(server(serverId), activeSession(serverId));
        if (!BRANCH.equals(connection.branch())) {
            // Its registry keeps one working copy a project, which two branches would overwrite in turn.
            throw new IllegalStateException("a WorkspaceSdk works on " + BRANCH + "; open " + connection.branch()
                    + " with an EmfWorkspace on that branch");
        }
        return connection;
    }

    private ServerInfo server(String serverId) {
        return workspace.servers().stream().filter(s -> s.id().equals(serverId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no server " + serverId));
    }

    private UserSession activeSession(String serverId) {
        Instant now = clock.instant();
        return workspace.sessions().stream()
                .filter(u -> u.server().serverId().equals(serverId) && u.isActive(now))
                .findFirst().orElse(null);
    }

    private LogMessage log(String message) { return new LogMessage(clientId, clock.instant(), message); }

    private void persist() { locator.persist(workspace); }

    // --- lifecycle, removal & version checkout ---

    /**
     * Releases open project spaces (their durable pending-log handles); the registry is persisted on every mutation.
     *
     * <p>{@link AutoCloseable} so callers can write {@code try (WorkspaceSdk sdk = ...)}, which is the form the
     * cookbook recipes now show. The method predates the interface, and every recipe and most tests reached it by
     * remembering to call it — which is to say, mostly did not. A held pending-log handle costs nothing on Linux
     * and refuses the next rebase's rename on Windows, so "remember to close it" was documentation where a
     * language feature was available.
     */
    @Override
    public void close() {
        openSpaces.values().forEach(ProjectSpace::close);
        openSpaces.clear();
        controllers.clear();
    }

    /**
     * Drop a registered server and every session held against it (offline-client spec §13.8). Project spaces checked out from
     * it must be {@link #forget forgotten} first — a server with live handles cannot be removed (their origin
     * would dangle).
     */
    public void removeServer(String id) {
        boolean inUse = workspace.projectSpaces().stream()
                .anyMatch(h -> h.origin().serverId().equals(id));
        if (inUse) {
            throw new IllegalStateException(
                    "server " + id + " still has checked-out project spaces — forget them first");
        }
        workspace.removeSessionsFor(id);
        workspace.removeServer(id);
        persist();
    }

    /** Clear the local session(s) held against a server (offline-client spec §13.8); the server registration itself is kept. */
    public void logout(String serverId) {
        workspace.removeSessionsFor(serverId);
        persist(); // the in-memory token is discarded with the UserSession; nothing secret was ever persisted (spec §13.2)
    }

    /**
     * Remove a project space from the workspace (spec §11): close it if open and drop its handle. When
     * {@code purge} is set, its durable on-disk state (snapshot + pending log) is deleted too; otherwise the
     * files are left in place and only the registry entry is removed.
     */
    public void forget(String localName, boolean purge) {
        ProjectSpaceHandle handle = workspace.handle(localName).orElseThrow(
                () -> new IllegalArgumentException("no project space named " + localName));
        closeSpace(localName);
        workspace.removeHandle(localName);
        if (purge) {
            locator.deleteProject(handle.stateKey());
        }
        persist();
    }

    /**
     * A metamodel-agnostic change recorder installed on a project space (spec §7.3): edits made through it
     * mutate the model and append the matching operations to the durable pending log in one step. An EMF or
     * JSON-LD binding records the same operations automatically from framework notifications.
     */
    public ApiChangeRecorder edit(String localName) {
        ApiChangeRecorder recorder = new ApiChangeRecorder();
        recorder.install(use(localName));
        return recorder;
    }

    /**
     * Resolve the divergence against the server head through an operation-based merge (offline-client spec §8.6), returning
     * the raw {@link MergeResult} (its decision record and the rebased pending). On {@code MERGED} the base
     * snapshot and handle are advanced; {@code ABORTED} leaves the workspace untouched.
     */
    public MergeResult resolve(String localName, HeadlessMergePolicy policy) {
        use(localName);
        MergeResult result = controllers.get(localName).resolve(policy);
        if (result.isMerged()) {
            advance(localName);
        }
        return result;
    }

    public DirectoryFacade dir(String localName) { return new DirectoryFacade(use(localName)); }

    /**
     * Re-checkout an existing project space at a specific historical version (spec §8.1). Any local pending
     * edits are discarded: the working copy is reset to that version's committed state under the same local
     * name. The origin server must support version-addressed checkout (HTTP and in-process bindings do).
     */
    public ProjectSpace checkoutVersion(String localName, VersionId version) {
        ProjectSpaceHandle handle = workspace.handle(localName).orElseThrow(
                () -> new IllegalArgumentException("no project space named " + localName));
        String serverId = handle.origin().serverId();
        ServerConnection conn = connect(serverId);
        CheckoutResult r = conn.checkoutVersion(handle.projectId(), version);
        closeSpace(localName);
        return register(serverId, handle.projectId(), localName, r.project(), r.version(), conn);
    }

    // --- bundle exchange ---

    public WorkspaceExport export(Path target) {
        WorkspaceExport export = new com.humanfactor.emf.repository.client.workspace.exchange.WorkspaceExporter().export(workspace);
        try {
            java.nio.file.Files.write(target, new com.humanfactor.emf.repository.client.workspace.exchange.BundleCodec().encode(export));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException("cannot write export bundle", e);
        }
        return export;
    }

    /** Import a self-contained workspace bundle into {@code into} and open it with the default HTTPS provider (offline-client spec §9.6). */
    public static WorkspaceSdk importBundle(Path bundle, Path into, byte[] expectedDigest) {
        return importBundle(bundle, into, expectedDigest, ConnectionProvider.httpDefault());
    }

    /**
     * Import a self-contained workspace bundle (offline-client spec §9.6): the bytes pass the full import trust boundary
     * (seal + digest verify, format gate, structural validation) before anything is written under {@code into},
     * then the reconstituted workspace is opened with the given connection provider. A bad bundle yields no
     * live workspace.
     */
    public static WorkspaceSdk importBundle(Path bundle, Path into, byte[] expectedDigest, ConnectionProvider connections) {
        byte[] bytes;
        try {
            bytes = java.nio.file.Files.readAllBytes(bundle);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException("cannot read import bundle " + bundle, e);
        }
        new com.humanfactor.emf.repository.client.workspace.exchange.WorkspaceImporter()
                .importInto(bytes, into, expectedDigest);
        return open(into, connections);
    }

    // --- internals ---

    /** Release an open project space and forget its controller, without touching the registry or disk. */
    private void closeSpace(String localName) {
        ProjectSpace ps = openSpaces.remove(localName);
        if (ps != null) {
            ps.close();
        }
        controllers.remove(localName);
    }
}
