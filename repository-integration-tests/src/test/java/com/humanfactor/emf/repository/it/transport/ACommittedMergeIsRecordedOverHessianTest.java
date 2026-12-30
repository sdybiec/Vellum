package com.humanfactor.emf.repository.it.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.humanfactor.emf.repository.api.RepositoryEndpoint;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.transport.hessian.client.HessianRpcClient;
import com.humanfactor.emf.repository.transport.hessian.client.HybridRepositoryClient;
import com.humanfactor.emf.repository.transport.hessian.client.RemoteRepositoryService;
import com.humanfactor.emf.repository.transport.hessian.server.HessianRepositoryServer;
import com.humanfactor.emf.repository.transport.hessian.server.HessianRpcServer;
import com.humanfactor.emf.repository.transport.hessian.server.HybridRepositoryServer;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;

import java.net.URI;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * The version a commit merges reaches the server over each of the three Hessian clients, also for a merge that brought
 * no operations. A client that dropped it would commit an ordinary version, and nothing would fail until the next merge
 * asked about the same conflicts again. {@code AWorkspaceWorksOnAnyBranchTest} covers HTTP.
 */
class ACommittedMergeIsRecordedOverHessianTest {

    private static final LogMessage LOG = new LogMessage("alice", Instant.EPOCH, "merge");

    private final RepositoryService service = new RepositoryService(new InMemoryPersistenceProvider());

    @Test
    void overTheMapWire() {
        HessianRepositoryServer server = new HessianRepositoryServer(service, 0).start();
        try {
            assertRecorded(RemoteRepositoryService.of(at(server.port())));
        } finally {
            server.stop();
        }
    }

    @Test
    void overRpc() {
        HessianRpcServer server = new HessianRpcServer(service, 0).start();
        try {
            assertRecorded(new HessianRpcClient(at(server.port())));
        } finally {
            server.stop();
        }
    }

    @Test
    void overTheHybridTransport() {
        HybridRepositoryServer server = new HybridRepositoryServer(service, 0).start();
        try {
            assertRecorded(new HybridRepositoryClient(at(server.port())));
        } finally {
            server.stop();
        }
    }

    private static URI at(int port) {
        return URI.create("http://localhost:" + port);
    }

    private void assertRecorded(RepositoryEndpoint client) {
        VersionId base = service.share("p", new InMemoryProject(), LOG).id();
        service.createBranch("p", base, "draft");
        ChangePackage nothing = new ChangePackage(List.of(), LOG);
        VersionId other = service.commit("p", "draft", nothing, LOG).id();

        Version merged = client.commitMergeDeclaring("p", Branch.DEFAULT, base, other, nothing, LOG, "alice", null, null);
        Version plain = client.commitMergeDeclaring("p", "draft", other, null, nothing, LOG, "alice", null, null);

        assertEquals(other, recordedOn(Branch.DEFAULT, merged.id()));
        assertEquals(null, recordedOn("draft", plain.id()));
    }

    private VersionId recordedOn(String branch, VersionId version) {
        return service.getHistory("p", branch).stream().filter(v -> v.id().equals(version)).findFirst().orElseThrow()
                .mergedFrom();
    }
}
