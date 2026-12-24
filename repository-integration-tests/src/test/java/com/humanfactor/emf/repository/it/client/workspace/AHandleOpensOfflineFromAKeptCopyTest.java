package com.humanfactor.emf.repository.it.client.workspace;

import com.humanfactor.emf.repository.api.RepositoryEndpoint;
import com.humanfactor.emf.repository.cli.InProcessServerConnection;
import com.humanfactor.emf.repository.client.workspace.ServerConnection;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspace;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspaceProject;
import com.humanfactor.emf.repository.clientkit.emf.workspace.KeptCopy;
import com.humanfactor.emf.repository.clientkit.emf.workspace.KeptHistoryDiffersException;
import com.humanfactor.emf.repository.client.health.TransportFailures;
import com.humanfactor.emf.repository.clientkit.emf.workspace.Resumed;
import com.humanfactor.emf.repository.model.InMemoryModelElement;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;

import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A handle opened from a kept copy while the server cannot be reached ({@link EmfWorkspace#resume}), and what its
 * first sync does once the server answers ({@link EmfWorkspaceProject#historyUnconfirmed}).
 *
 * <p>Asked for by an embedder (Bindery's Vellum engine): an offline client opens a document it saved earlier, edits
 * it, saves it, and sends the edits when the server is back. The copy's version alone does not say it is this
 * server's version, and resume checks that with the server before it uses a copy. Offline that check waits for the
 * first sync, and these tests hold that it is made then, before anything is sent: a copy from another history is
 * refused with nothing changed on either side.
 */
class AHandleOpensOfflineFromAKeptCopyTest {

    private static final String PROJECT = "library";

    @TempDir
    Path dir;

    private EPackage metamodel;
    private RepositoryService service;
    private final boolean[] down = {false};

    @BeforeEach void setUp() {
        metamodel = buildMetamodel();
        service = new RepositoryService(new InMemoryPersistenceProvider());
    }

    @Test void aCopyWithUncommittedEditsOpensWhileTheServerIsDown() {
        KeptCopy kept = keptWithADraft();
        down[0] = true;

        Resumed resumed = offline("ada").resume(PROJECT, metamodel, kept);

        assertTrue(resumed.fromTheKeptCopy(), () -> "fell back: " + resumed.fullCheckoutBecause());
        EmfWorkspaceProject again = resumed.project();
        assertTrue(again.historyUnconfirmed(), "the server has not confirmed the copy's history");
        assertEquals("draft", titleOf(again, "b0"));
        assertTrue(again.dirty(), "the draft is still uncommitted");
        assertEquals(kept.version(), again.baseVersion());
    }

    @Test void aCleanCopyOpensAtItsOwnVersionWhileTheServerIsDown() {
        EmfWorkspaceProject ada = offline("ada").share(PROJECT, seed(), metamodel, "seed");
        KeptCopy kept = ada.keep(dir.resolve("library.xmi"));
        ada.close();
        down[0] = true;

        EmfWorkspaceProject again = offline("ada").resume(PROJECT, metamodel, kept).project();

        assertTrue(again.historyUnconfirmed());
        assertFalse(again.dirty());
        assertEquals(kept.version(), again.baseVersion(), "not caught up: nothing could be asked");
    }

    @Test void editsMadeOfflineAreKeptAndOpenAgainOffline() {
        KeptCopy kept = keptWithADraft();
        down[0] = true;
        EmfWorkspaceProject again = offline("ada").resume(PROJECT, metamodel, kept).project();
        retitle(again, "b1", "also offline");

        KeptCopy keptAgain = again.keepWithPending(dir.resolve("library.xmi"));
        again.close();
        EmfWorkspaceProject third = offline("ada").resume(PROJECT, metamodel, keptAgain).project();

        assertEquals("draft", titleOf(third, "b0"));
        assertEquals("also offline", titleOf(third, "b1"));
        assertTrue(third.historyUnconfirmed());
    }

    @Test void theFirstPushOnceTheServerAnswersConfirmsAndSends() {
        KeptCopy kept = keptWithADraft();
        down[0] = true;
        EmfWorkspaceProject again = offline("ada").resume(PROJECT, metamodel, kept).project();
        retitle(again, "b1", "also offline");
        down[0] = false;

        again.push("ada's offline work");

        assertFalse(again.historyUnconfirmed());
        assertFalse(again.dirty());
        EmfWorkspaceProject bob = workspace("bob").checkout(PROJECT, metamodel);
        assertEquals("draft", titleOf(bob, "b0"));
        assertEquals("also offline", titleOf(bob, "b1"));
    }

    @Test void aSyncWhileTheServerIsStillDownFailsAsUnreachableAndChangesNothing() {
        KeptCopy kept = keptWithADraft();
        down[0] = true;
        EmfWorkspaceProject again = offline("ada").resume(PROJECT, metamodel, kept).project();

        RuntimeException failed = assertThrows(RuntimeException.class, () -> again.push("too soon"));

        assertTrue(TransportFailures.isUnreachable(failed), () -> "not reported as unreachable: " + failed);
        assertTrue(again.historyUnconfirmed());
        assertTrue(again.dirty());
        assertEquals("draft", titleOf(again, "b0"));
    }

    @Test void aCopyFromAnotherHistoryIsRefusedAtTheFirstSyncWithNothingSent() {
        // The copy is of this server's library; the server it is reopened against holds another library, started
        // from another state, at the same version. Online, resume would check it out whole instead; offline it
        // cannot tell until it is asked.
        KeptCopy kept = keptWithADraft();
        RepositoryService other = new RepositoryService(new InMemoryPersistenceProvider());
        EmfWorkspaceProject eve = EmfWorkspace.of(InProcessServerConnection.of(other), "eve", Clock.systemUTC())
                .share(PROJECT, seed("Z"), metamodel, "another seed");
        service = other;
        down[0] = true;
        EmfWorkspaceProject again = offline("ada").resume(PROJECT, metamodel, kept).project();
        down[0] = false;

        assertThrows(KeptHistoryDiffersException.class, () -> again.push("ada's draft"));
        assertThrows(KeptHistoryDiffersException.class, () -> again.update(), "asked again, refused again");

        assertTrue(again.historyUnconfirmed());
        assertTrue(again.dirty(), "the draft is still the user's, uncommitted");
        assertEquals("draft", titleOf(again, "b0"));
        EmfWorkspaceProject onTheOther = EmfWorkspace.of(InProcessServerConnection.of(other), "bob", Clock.systemUTC())
                .checkout(PROJECT, metamodel);
        assertEquals("Z", titleOf(onTheOther, "b0"), "nothing of the copy reached the other server");
    }

    @Test void onlineAResumeStillChecksTheHistoryFirst() {
        KeptCopy kept = keptWithADraft();

        EmfWorkspaceProject again = offline("ada").resume(PROJECT, metamodel, kept).project();

        assertFalse(again.historyUnconfirmed(), "confirmed when the copy was opened");
    }

    @Test void aCopyOfADeletedProjectOpensFromItsFilesWithItsDraftAndSendsNothing() throws Exception {
        KeptCopy kept = keptWithADraft();
        service.deleteProject(PROJECT);
        java.util.Map<String, String> before = files();
        assertThrows(RuntimeException.class, () -> offline("ada").resume(PROJECT, metamodel, kept),
                "resume has only a checkout to fall back to, and there is no project");

        EmfWorkspaceProject again = offline("ada").openKept(PROJECT, metamodel, kept);

        assertEquals("draft", titleOf(again, "b0"));
        assertTrue(again.dirty());
        assertTrue(again.historyUnconfirmed());
        assertEquals(kept.version(), again.baseVersion());
        assertThrows(KeptHistoryDiffersException.class, () -> again.push("to nowhere"));
        assertThrows(KeptHistoryDiffersException.class, again::update);
        assertEquals("draft", titleOf(again, "b0"));
        assertTrue(again.dirty());
        assertFalse(service.projects().contains(PROJECT), "nothing recreated the project");
        assertEquals(before, files(), "the copy is as it was");

        retitle(again, "b1", "still mine");
        KeptCopy keptAgain = again.keepWithPending(dir.resolve("library.xmi"));
        again.close();
        EmfWorkspaceProject third = offline("ada").openKept(PROJECT, metamodel, keptAgain);
        assertEquals("draft", titleOf(third, "b0"));
        assertEquals("still mine", titleOf(third, "b1"));
    }

    @Test void openKeptAsksTheServerNothingAndItsFirstPushConfirmsAndSends() {
        KeptCopy kept = keptWithADraft();
        down[0] = true;
        EmfWorkspaceProject again = offline("ada").openKept(PROJECT, metamodel, kept);
        assertTrue(again.historyUnconfirmed());
        down[0] = false;

        again.push("ada's draft");

        assertFalse(again.historyUnconfirmed());
        assertEquals("draft", titleOf(workspace("bob").checkout(PROJECT, metamodel), "b0"));
    }

    @Test void openKeptFailsForACopyItCannotUse() throws Exception {
        KeptCopy kept = keptWithADraft();
        assertThrows(IllegalArgumentException.class, () -> offline("ada").openKept("other", metamodel, kept));
        assertThrows(IllegalArgumentException.class, () -> offline("ada").openKept(PROJECT, metamodel,
                new KeptCopy(PROJECT, kept.version(), kept.file(), null)));
        java.nio.file.Files.writeString(kept.file(), "not XMI");
        assertThrows(java.io.UncheckedIOException.class, () -> offline("ada").openKept(PROJECT, metamodel, kept));
    }

    /** Every file under {@link #dir} and its content. */
    private java.util.Map<String, String> files() throws java.io.IOException {
        java.util.Map<String, String> content = new java.util.TreeMap<>();
        try (var all = java.nio.file.Files.walk(dir)) {
            for (Path file : all.filter(java.nio.file.Files::isRegularFile).toList()) {
                content.put(file.toString(), java.util.HexFormat.of().formatHex(java.nio.file.Files.readAllBytes(file)));
            }
        }
        return content;
    }

    // ---- fixtures ----------------------------------------------------------------------------------------

    /** Ada shares the library, retitles b0 to "draft" without committing, and keeps the copy with it. */
    private KeptCopy keptWithADraft() {
        EmfWorkspaceProject ada = offline("ada").share(PROJECT, seed(), metamodel, "seed");
        retitle(ada, "b0", "draft");
        KeptCopy kept = ada.keepWithPending(dir.resolve("library.xmi"));
        ada.close();
        return kept;
    }

    /** A workspace on {@link #service}, as it is when a call is made, that cannot reach it while {@code down[0]}. */
    private EmfWorkspace offline(String clientId) {
        return EmfWorkspace.of(unlessDown(), clientId, Clock.systemUTC());
    }

    private ServerConnection unlessDown() {
        RepositoryEndpoint endpoint = (RepositoryEndpoint) Proxy.newProxyInstance(
                RepositoryEndpoint.class.getClassLoader(), new Class<?>[] {RepositoryEndpoint.class},
                (proxy, method, args) -> {
                    refuseWhileDown();
                    try {
                        return method.invoke(InProcessServerConnection.of(service).endpoint(), args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        return new ServerConnection() {
            @Override public RepositoryEndpoint endpoint() {
                return endpoint;
            }

            @Override public com.humanfactor.emf.repository.api.CheckoutResult checkout(String projectId) {
                refuseWhileDown();
                return InProcessServerConnection.of(service).checkout(projectId);
            }

            @Override public com.humanfactor.emf.repository.version.VersionId share(String projectId,
                    com.humanfactor.emf.repository.model.Project initial,
                    com.humanfactor.emf.repository.change.LogMessage log) {
                refuseWhileDown();
                return InProcessServerConnection.of(service).share(projectId, initial, log);
            }
        };
    }

    private void refuseWhileDown() {
        if (down[0]) {
            throw new java.io.UncheckedIOException(new java.net.ConnectException("server unreachable"));
        }
    }

    private EmfWorkspace workspace(String clientId) {
        return EmfWorkspace.of(InProcessServerConnection.of(service), clientId, Clock.systemUTC());
    }

    private static EPackage buildMetamodel() {
        EcoreFactory f = EcoreFactory.eINSTANCE;
        EPackage lib = f.createEPackage();
        lib.setName("library");
        lib.setNsURI("http://example.org/resume-pending");
        lib.setNsPrefix("lib");
        EClass book = f.createEClass();
        book.setName("Book");
        EAttribute title = f.createEAttribute();
        title.setName("title");
        title.setEType(EcorePackage.Literals.ESTRING);
        book.getEStructuralFeatures().add(title);
        lib.getEClassifiers().add(book);
        return lib;
    }

    /** Two books, so two users can each retitle one without a conflict. */
    private static InMemoryProject seed() {
        return seed("A");
    }

    /** {@link #seed()} with b0 titled {@code first}: another starting state, so another history. */
    private static InMemoryProject seed(String first) {
        InMemoryProject p = new InMemoryProject();
        for (String[] book : List.of(new String[] {"b0", first}, new String[] {"b1", "B"})) {
            InMemoryModelElement element = new InMemoryModelElement(ModelElementId.fromString(book[0]), "Book");
            element.setAttribute("title", book[1]);
            p.addElement(element);
        }
        return p;
    }

    private static void retitle(EmfWorkspaceProject p, String id, String to) {
        p.edit(res -> {
            EObject book = res.getEObject(id);
            book.eSet(book.eClass().getEStructuralFeature("title"), to);
        });
    }

    private static String titleOf(EmfWorkspaceProject p, String id) {
        EObject book = p.eObject(id);
        return (String) book.eGet(book.eClass().getEStructuralFeature("title"));
    }
}
