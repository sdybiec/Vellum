package com.humanfactor.emf.repository.client.workspace;

import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.api.RepositoryEndpoint;
import com.humanfactor.emf.repository.api.CheckoutResult;
import com.humanfactor.emf.repository.transport.VersionSummary;
import com.humanfactor.emf.repository.transport.http.client.RepositoryHttpClient;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * The client-side capability to reach one server (spec §4.3): the {@link RepositoryEndpoint} the
 * {@code SynchronizationController} drives for sync, plus the checkout/share operations that live
 * outside that interface. The HTTP binding is a factory here (the JSON transport client is server-free); the
 * in-process binding onto a concrete {@code RepositoryService} lives in {@code cli.InProcessServerConnection}
 * so this client SDK type never imports {@code server} (ADR 0001).
 */
public interface ServerConnection {

    /** The sync endpoint (commit/update/sync) driven by the SynchronizationController. */
    RepositoryEndpoint endpoint();

    /** Fetch a project's head into a local base state (spec §7). */
    CheckoutResult checkout(String projectId);

    /**
     * {@link #checkout}, counting the elements decoded on the way (S-09, T-14.45).
     *
     * <p>A large checkout is a wait with nothing on screen: S-09 measured 25 seconds on a 503,497-element
     * project, 53–72% of it inside the server's decode. This is how that wait reaches a bar.
     *
     * <p><b>The default ignores the counter</b>, which is the honest answer for a binding that cannot report
     * rather than a gap to be filled later. The in-process binding overrides it — the decode is on this side of
     * the call, so the counter reaches {@code BinaryVersionCodec} directly. <b>The HTTP binding does not</b>:
     * the decode happens on the server, the result arrives as one response, and there is no progress to observe
     * without a protocol that streams it. Reporting nothing is then correct and a caller sees an indeterminate
     * bar; inventing units from the bytes received would measure the 1.4–2.0% that S-09 identified as H2 and
     * produce a bar that finishes in half a second — the alternative that measurement exists to refute.
     */
    default CheckoutResult checkout(String projectId,
                                    com.humanfactor.emf.repository.progress.WorkCounter counter) {
        return checkout(projectId);
    }

    /**
     * Fetch a specific historical version into a local base state (spec §8.1). Optional: a binding that
     * cannot address versions directly throws {@link UnsupportedOperationException}. The HTTP and in-process
     * bindings both support it.
     */
    default CheckoutResult checkoutVersion(String projectId, VersionId version) {
        throw new UnsupportedOperationException("checkoutVersion is not supported by this connection");
    }

    /**
     * The versions of the project's default branch, oldest first, each with the metamodel it was stored under: how a
     * client finds the version a model upgrade made ({@code EmfWorkspace.carryAcrossUpgrade}).
     */
    default List<VersionSummary> history(String projectId) {
        throw new UnsupportedOperationException("history is not supported by this connection");
    }

    /**
     * The branch {@link #checkout} fetches and {@link #history(String)} lists: the default branch, unless this connection
     * is one {@link #onBranch} returned.
     */
    default String branch() {
        return Branch.DEFAULT;
    }

    /**
     * This connection on another branch of its projects (spec §6): what a workspace on that branch is opened through.
     * Nothing is asked of the server, so a branch it does not have shows only when the connection is used.
     *
     * @throws UnsupportedOperationException if this connection works on one branch only
     */
    default ServerConnection onBranch(String branch) {
        if (branch.equals(branch())) {
            return this;
        }
        throw new UnsupportedOperationException("this connection cannot work on another branch than " + branch());
    }

    /** The versions of {@code branch}, oldest first, back to the project's first, as {@link #history(String)} lists them. */
    default List<VersionSummary> history(String projectId, String branch) {
        return onBranch(branch).history(projectId);
    }

    /** The names of the project's branches: {@link Branch#DEFAULT} first, then by name. */
    default List<String> branches(String projectId) {
        throw new UnsupportedOperationException("branches are not supported by this connection");
    }

    /**
     * Makes a branch of the project, starting at {@code from}. This connection stays on its own.
     *
     * @throws RuntimeException if the project has a branch of that name, or no such version
     */
    default void createBranch(String projectId, String name, VersionId from) {
        throw new UnsupportedOperationException("branches are not supported by this connection");
    }

    /** {@code names} with {@link Branch#DEFAULT} first and the others by name, for {@link #branches}. */
    static List<String> inOrder(List<String> names) {
        List<String> ordered = new ArrayList<>(names);
        ordered.sort(Comparator.comparing((String name) -> !name.equals(Branch.DEFAULT)).thenComparing(name -> name));
        return List.copyOf(ordered);
    }

    /** Publish a new project, returning its root version (spec §6.1). */
    VersionId share(String projectId, Project initial, LogMessage log);

    /**
     * {@link #share}, counting the elements encoded on the way — and <b>the mirror image of
     * {@link #checkout(String, WorkCounter)} in which binding can answer.</b>
     *
     * <p>A checkout's cost is the server's decode, so the in-process binding counts it and the HTTP binding
     * reports nothing: one response arrives and there is no progress to observe. A share's cost is the encode of
     * the whole project graph, and over HTTP <em>that runs in the client</em> — so here it is the HTTP binding
     * that overrides and the in-process one that cannot, because in-process hands the {@code Project} straight
     * to the service and the encode happens past the call, in {@code BinaryVersionCodec}, where only
     * {@code CurrentWork} reaches and only on the decode side.
     *
     * <p>So the default ignores the counter, which is the honest answer for a binding that cannot report rather
     * than a gap to be filled later — the same sentence the checkout overload uses, pointing the other way.
     * Counting the in-process encode is a separate change to the server codec and is not pretended at here.
     */
    default VersionId share(String projectId, Project initial, LogMessage log,
                            com.humanfactor.emf.repository.progress.WorkCounter counter) {
        return share(projectId, initial, log);
    }

    /**
     * {@link #share(String, Project, LogMessage, WorkCounter)}, stoppable where stopping is free.
     *
     * <p>The default ignores the request, which is the honest answer and not a stub: a binding offers a stop
     * only where it has a point at which stopping leaves nothing behind, and
     * {@code SafePoint.BEFORE_THE_PROJECT_IS_SENT} is one the HTTP binding has and the in-process binding does
     * not. Over HTTP the encode finishes in this client and the request has not gone; in process the encode
     * <em>is</em> the write behind the store, so by the time the call returns the moment has passed.
     *
     * <p>That asymmetry is the opposite way round from the counting, where both bindings report. Neither is an
     * oversight: one is about where the work happens, this is about where abandoning it costs nothing.
     */
    default VersionId share(String projectId, Project initial, LogMessage log,
                            com.humanfactor.emf.repository.progress.WorkCounter counter,
                            com.humanfactor.emf.repository.client.progress.Cancellation stop) {
        return share(projectId, initial, log, counter);
    }

    /** Binding over a session-carrying {@link RepositoryHttpClient} (spec §13.6). */
    /**
     * {@link #share(String, Project, LogMessage, com.humanfactor.emf.repository.progress.WorkCounter,
     * com.humanfactor.emf.repository.client.progress.Cancellation)}, recording {@code metamodelId} with the new
     * project, so that commits {@linkplain com.humanfactor.emf.repository.client.SynchronizationController#withDeclaredMetamodel
     * declaring} another id are refused with {@code METAMODEL_SKEW}. {@code null} records nothing and is exactly
     * the share without it.
     *
     * <p>A connection that cannot carry the id throws rather than sharing the project unrecorded: the default does,
     * for a non-null id, so a declaration is never dropped silently, as a declared commit over such a connection is
     * not either. Both bindings in this repository carry it.
     */
    default VersionId share(String projectId, Project initial, LogMessage log, String metamodelId,
                            com.humanfactor.emf.repository.progress.WorkCounter counter,
                            com.humanfactor.emf.repository.client.progress.Cancellation stop) {
        if (metamodelId != null) {
            throw new UnsupportedOperationException(
                    "this connection cannot record a project's metamodel id; share without declaring one");
        }
        return share(projectId, initial, log, counter, stop);
    }

    static ServerConnection http(RepositoryHttpClient client) {
        return http(client, Branch.DEFAULT);
    }

    private static ServerConnection http(RepositoryHttpClient client, String branch) {
        return new ServerConnection() {
            @Override public String branch() { return branch; }
            @Override public ServerConnection onBranch(String other) { return http(client, other); }
            @Override public List<String> branches(String projectId) { return inOrder(client.branches(projectId)); }
            @Override public void createBranch(String projectId, String name, VersionId from) {
                client.createBranch(projectId, name, from);
            }
            @Override public RepositoryEndpoint endpoint() { return client; }
            @Override public CheckoutResult checkout(String projectId) { return client.checkout(projectId, branch); }
            @Override public CheckoutResult checkoutVersion(String projectId, VersionId version) { return client.checkoutVersion(projectId, version); }
            @Override public List<VersionSummary> history(String projectId) { return client.history(projectId, branch); }
            @Override public VersionId share(String projectId, Project initial, LogMessage log) {
                return client.share(projectId, initial, log);
            }

            @Override public VersionId share(String projectId, Project initial, LogMessage log,
                                             com.humanfactor.emf.repository.progress.WorkCounter counter) {
                return client.share(projectId, initial, log, null, null, null, counter);
            }

            @Override public VersionId share(String projectId, Project initial, LogMessage log,
                                             com.humanfactor.emf.repository.progress.WorkCounter counter,
                                             com.humanfactor.emf.repository.client.progress.Cancellation stop) {
                return client.share(projectId, initial, log, null, null, null, counter, stop);
            }

            @Override public VersionId share(String projectId, Project initial, LogMessage log, String metamodelId,
                                             com.humanfactor.emf.repository.progress.WorkCounter counter,
                                             com.humanfactor.emf.repository.client.progress.Cancellation stop) {
                return client.share(projectId, initial, log, metamodelId, null, null, counter, stop);
            }
        };
    }
}
