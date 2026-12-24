package com.humanfactor.emf.repository.it.client.workspace;

import com.humanfactor.emf.repository.client.ApiChangeRecorder;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.client.SyncResults.CommitResult;
import com.humanfactor.emf.repository.merge.AbortOnHardConflictPolicy;
import com.humanfactor.emf.repository.merge.MergeResult;
import com.humanfactor.emf.repository.model.InMemoryModelElement;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.security.SessionId;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.cli.InProcessServerConnection;
import com.humanfactor.emf.repository.client.workspace.ConnectionProvider;
import com.humanfactor.emf.repository.client.workspace.Protocol;
import com.humanfactor.emf.repository.client.workspace.ServerRef;
import com.humanfactor.emf.repository.client.workspace.UserSession;
import com.humanfactor.emf.repository.client.workspace.Workspace;
import com.humanfactor.emf.repository.client.workspace.WorkspaceLocator;
import com.humanfactor.emf.repository.client.workspace.WorkspaceSdk;
import com.humanfactor.emf.repository.conflict.Reservation;
import com.humanfactor.emf.repository.conflict.ReservationContributor;
import com.humanfactor.emf.repository.conflict.Severity;
import com.humanfactor.emf.repository.version.VersionId;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The later-phase {@link WorkspaceSdk} lifecycle beyond share/checkout/commit/update
 * (spec §8, §11, §13.8): edit-recorder, resolve, version checkout, forget, server removal,
 * logout, and self-contained bundle import.
 */
class WorkspaceSdkLifecycleTest {

    private static final ModelElementId BOOK = ModelElementId.fromString("book-1");

    private final Map<String, RepositoryService> servers = new HashMap<>();
    private final ConnectionProvider provider =
            (server, session) -> InProcessServerConnection.of(servers.get(server.id()));

    private RepositoryService newServer(String id) {
        RepositoryService s = new RepositoryService(new InMemoryPersistenceProvider());
        servers.put(id, s);
        return s;
    }

    private static InMemoryProject project(String title) {
        return book(title, "anon");
    }

    private static InMemoryProject book(String title, String author) {
        InMemoryProject p = new InMemoryProject();
        InMemoryModelElement b = new InMemoryModelElement(BOOK, "Book");
        b.setAttribute("title", title);
        b.setAttribute("author", author);
        p.addElement(b);
        return p;
    }

    private static String titleOf(ProjectSpace ps) {
        return (String) ps.project().element(BOOK).getAttribute("title");
    }

    private static String authorOf(ProjectSpace ps) {
        return (String) ps.project().element(BOOK).getAttribute("author");
    }

    private static void editTitle(ProjectSpace ps, String from, String to) {
        AttributeOperation op = new AttributeOperation(BOOK, "title", from, to);
        op.apply(ps.project());
        ps.record(op);
    }

    @Test void editRecorderMutatesAndRecordsForCommit(@TempDir Path root) {
        newServer("s1");
        WorkspaceSdk sdk = WorkspaceSdk.open(root, provider);
        sdk.addServer("s1", "h", 1, Protocol.IN_PROCESS, "");
        sdk.share("s1", "proj", "a", project("A"));

        ApiChangeRecorder recorder = sdk.edit("a");
        recorder.setAttribute(BOOK, "title", "Z");

        assertEquals("Z", titleOf(sdk.use("a")));               // mutated the live model
        assertEquals(CommitResult.Status.COMMITTED, sdk.commit("a", "edit").status()); // recorded → committed
        sdk.close();
    }

    /** The application's own rules reach the spaces opened before they were added and the ones opened after. */
    @Test void addedConflictRulesReachEverySpaceItsInboxAndItsMerge(@TempDir Path rootA, @TempDir Path rootB) {
        newServer("s1");
        WorkspaceSdk alice = WorkspaceSdk.open(rootA, provider);
        alice.addServer("s1", "h", 1, Protocol.IN_PROCESS, "");
        alice.share("s1", "proj", "a", book("A", "x"));
        ReservationContributor anyEdit = (operations, claims) -> claims.add(new Reservation() {
            @Override public Severity conflictsWith(Reservation other) {
                return other.getClass() == getClass() ? Severity.HARD : Severity.NONE;
            }

            @Override public List<Object> keys() {
                return List.of("any edit");
            }
        });
        WorkspaceSdk bob = WorkspaceSdk.open(rootB, provider);
        bob.addServer("s1", "h", 1, Protocol.IN_PROCESS, "");
        bob.checkout("s1", "proj", "before");
        bob.withReservations(anyEdit);
        bob.checkout("s1", "proj", "after");

        editTitle(alice.use("a"), "A", "B");
        alice.commit("a", "title");

        for (String space : List.of("before", "after")) {
            bob.edit(space).setAttribute(BOOK, "author", "y"); // a different feature: no conflict without the rule
            assertEquals(1, bob.conflicts(space).decisions().size(), space);
            assertFalse(bob.resolve(space, new AbortOnHardConflictPolicy()).isMerged(), space);
        }
        alice.close();
        bob.close();
    }

    @Test void resolveMergesIncomingWithLocalPending(@TempDir Path rootA, @TempDir Path rootB) {
        newServer("s1");
        WorkspaceSdk alice = WorkspaceSdk.open(rootA, provider);
        alice.addServer("s1", "h", 1, Protocol.IN_PROCESS, "");
        alice.share("s1", "proj", "a", book("A", "x"));

        WorkspaceSdk bob = WorkspaceSdk.open(rootB, provider);
        bob.addServer("s1", "h", 1, Protocol.IN_PROCESS, "");
        bob.checkout("s1", "proj", "b");

        editTitle(alice.use("a"), "A", "B");                    // alice commits a title change
        alice.commit("a", "title");

        bob.edit("b").setAttribute(BOOK, "author", "y");        // bob's local, non-conflicting edit

        MergeResult result = bob.resolve("b", new AbortOnHardConflictPolicy());
        assertTrue(result.isMerged());
        assertEquals("B", titleOf(bob.use("b")));               // incoming applied
        assertEquals("y", authorOf(bob.use("b")));              // local kept
        assertEquals(CommitResult.Status.COMMITTED, bob.commit("b", "author").status()); // rebased pending commits
        alice.close();
        bob.close();
    }

    @Test void checkoutVersionResetsToAHistoricalVersion(@TempDir Path root) {
        newServer("s1");
        WorkspaceSdk sdk = WorkspaceSdk.open(root, provider);
        sdk.addServer("s1", "h", 1, Protocol.IN_PROCESS, "");
        sdk.share("s1", "proj", "a", project("A"));
        VersionId root0 = sdk.list().get(0).baseVersion();

        editTitle(sdk.use("a"), "A", "B");
        sdk.commit("a", "A->B");
        assertEquals("B", titleOf(sdk.use("a")));

        ProjectSpace reverted = sdk.checkoutVersion("a", root0);
        assertEquals("A", titleOf(reverted));
        assertEquals("A", titleOf(sdk.use("a")));               // working copy reset under the same name
        sdk.close();
        reverted.close();
    }

    @Test void forgetDropsTheHandleAndOptionallyPurgesState(@TempDir Path root) {
        newServer("s1");
        WorkspaceSdk sdk = WorkspaceSdk.open(root, provider);
        sdk.addServer("s1", "h", 1, Protocol.IN_PROCESS, "");
        sdk.share("s1", "projA", "a", project("A"));
        sdk.share("s1", "projB", "b", project("B"));
        assertEquals(2, sdk.list().size());

        // Read the slots from the handles rather than recomputing a path. A slot is allocated by the store and
        // opaque to everyone else; a test that spells out the directory is asserting the store's private layout,
        // and it went red when that layout was fixed rather than when anything about forget() changed.
        Path slotA = Path.of(sdk.list().stream().filter(h -> h.localName().equals("a"))
                .findFirst().orElseThrow().stateKey());
        Path slotB = Path.of(sdk.list().stream().filter(h -> h.localName().equals("b"))
                .findFirst().orElseThrow().stateKey());

        sdk.forget("a", true);                                  // purge
        assertEquals(1, sdk.list().size());
        assertEquals("projB", sdk.list().get(0).projectId());
        assertFalse(Files.exists(slotA), "purged state removed");
        assertTrue(Files.exists(slotB), "the other replica is untouched");
        sdk.close();
    }

    @Test void removeServerRejectsWhileHandlesRemainThenSucceeds(@TempDir Path root) {
        newServer("s1");
        newServer("s2");
        WorkspaceSdk sdk = WorkspaceSdk.open(root, provider);
        sdk.addServer("s1", "h", 1, Protocol.IN_PROCESS, "");
        sdk.addServer("s2", "h", 2, Protocol.IN_PROCESS, "");
        sdk.share("s1", "proj", "a", project("A"));

        assertThrows(IllegalStateException.class, () -> sdk.removeServer("s1")); // in use
        sdk.removeServer("s2");                                  // unused → removed
        assertEquals(1, sdk.servers().size());
        assertEquals("s1", sdk.servers().get(0).id());
        sdk.close();
    }

    @Test void logoutClearsSessionsButKeepsTheServer(@TempDir Path root) {
        WorkspaceLocator locator = WorkspaceLocator.atRoot(root);
        Workspace ws = locator.locate();
        WorkspaceSdk sdk = new WorkspaceSdk(locator, ws, provider);
        sdk.addServer("s1", "h", 1, Protocol.IN_PROCESS, "");
        ws.addSession(new UserSession(new ServerRef("s1"), "scott",
                new SessionId("TOKEN"), Instant.now().plusSeconds(600)));
        assertEquals(1, ws.sessions().size());

        sdk.logout("s1");
        assertEquals(0, ws.sessions().size());
        assertEquals(1, sdk.servers().size());                  // server registration kept
        sdk.close();
    }

    @Test void importBundleReconstitutesAWorkspace(@TempDir Path source, @TempDir Path dest) {
        newServer("s1");
        WorkspaceSdk src = WorkspaceSdk.open(source, provider);
        src.addServer("s1", "h", 1, Protocol.IN_PROCESS, "");
        src.share("s1", "proj", "a", project("A"));
        Path bundle = source.resolve("workspace.bundle");
        src.export(bundle);

        WorkspaceSdk imported = WorkspaceSdk.importBundle(bundle, dest, null, provider);
        assertEquals(1, imported.list().size());
        assertEquals("A", titleOf(imported.use("a")));
        src.close();
        imported.close();
    }
}
