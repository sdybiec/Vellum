package com.humanfactor.emf.repository.cli;

import com.humanfactor.emf.repository.api.CheckoutResult;
import com.humanfactor.emf.repository.api.RepositoryEndpoint;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.client.progress.Cancellation;
import com.humanfactor.emf.repository.client.workspace.ServerConnection;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.progress.CurrentWork;
import com.humanfactor.emf.repository.progress.WorkCounter;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.transport.VersionSummaries;
import com.humanfactor.emf.repository.transport.VersionSummary;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;

import java.util.List;

/**
 * The in-process {@link ServerConnection} binding — wires a client-side {@code ServerConnection} straight onto
 * an in-JVM {@link RepositoryService} for tests and the embedded / demo CLI. It lives here, in {@code cli},
 * rather than in the client SDK so {@code client.workspace} never imports {@code server}: this is the one place
 * the client-facing SDK is joined to a concrete server (ADR 0001, extraction #1 — the residual that kept the
 * client depending on the server, relocated out). The HTTP binding stays a factory on {@code ServerConnection}
 * itself, since the JSON transport client is already server-free.
 */
public final class InProcessServerConnection {

    private InProcessServerConnection() {
    }

    /** A {@link ServerConnection} backed directly by an in-JVM {@link RepositoryService}. */
    public static ServerConnection of(RepositoryService service) {
        return of(service, Branch.DEFAULT);
    }

    private static ServerConnection of(RepositoryService service, String branch) {
        return new ServerConnection() {
            @Override public String branch() {
                return branch;
            }

            @Override public ServerConnection onBranch(String other) {
                return of(service, other);
            }

            @Override public List<String> branches(String projectId) {
                return ServerConnection.inOrder(service.getBranches(projectId).stream().map(Branch::name).toList());
            }

            @Override public void createBranch(String projectId, String name, VersionId from) {
                service.createBranch(projectId, from, name);
            }

            @Override public RepositoryEndpoint endpoint() {
                return service;
            }

            @Override public CheckoutResult checkout(String projectId) {
                return service.checkout(projectId, branch);
            }

            /**
             * {@inheritDoc}
             *
             * <p>The binding that can report, and the only one: the decode runs on this thread, inside this
             * call, so {@code CurrentWork} carries the counter to {@code BinaryVersionCodec.readProject}
             * without {@code RepositoryService}, {@code VersioningEngine} or the provider interfaces taking a
             * progress argument. The HTTP binding leaves the default in place and reports nothing, which is
             * correct rather than unfinished — see {@code ServerConnection.checkout(String, WorkCounter)}.
             */
            @Override public CheckoutResult checkout(String projectId, WorkCounter counter) {
                try (CurrentWork.Scope scope = CurrentWork.enter(counter)) {
                    return service.checkout(projectId, branch);
                }
            }

            @Override public CheckoutResult checkoutVersion(String projectId, VersionId version) {
                return service.checkoutVersion(projectId, version);
            }

            @Override public List<VersionSummary> history(String projectId) {
                return VersionSummaries.from(service.getHistory(projectId, branch), service.tags(projectId),
                        service.versionMetamodels(projectId));
            }

            @Override public VersionId share(String projectId, Project initial, LogMessage log) {
                return service.share(projectId, initial, log).id();
            }

            /**
             * {@inheritDoc}
             *
             * <p>The same ambient route as {@link ServerConnection#checkout(String, WorkCounter)} above, in the
             * other direction: a share's cost is the <em>encode</em>, which over this binding runs on this
             * thread past the call, so {@code CurrentWork} carries the counter to
             * {@code BinaryVersionCodec.writeProject} without {@code RepositoryService},
             * {@code VersioningEngine} or the codec interfaces taking a progress argument.
             *
             * <p><b>Both bindings can report a share, for different work.</b> Over HTTP the client encodes to
             * JSON before the request, so {@code WireCodec.encodeProject} is the loop; in process the client
             * hands the {@code Project} over and the binary encode behind the store is the loop. Two encodes,
             * two bindings, one counter interface — the arrangement {@code WorkCounter}'s own note argues for.
             * A checkout has no such pair: its cost is only ever the server's decode.
             */
            @Override public VersionId share(String projectId, Project initial, LogMessage log,
                                             WorkCounter counter) {
                try (CurrentWork.Scope scope = CurrentWork.enter(counter)) {
                    return service.share(projectId, initial, log).id();
                }
            }

            /** {@inheritDoc} The id goes to the service's own share, which records it on the project. */
            @Override public VersionId share(String projectId, Project initial, LogMessage log, String metamodelId,
                                             WorkCounter counter, Cancellation stop) {
                try (CurrentWork.Scope scope = CurrentWork.enter(counter)) {
                    return service.share(projectId, initial, log, metamodelId).id();
                }
            }
        };
    }
}
