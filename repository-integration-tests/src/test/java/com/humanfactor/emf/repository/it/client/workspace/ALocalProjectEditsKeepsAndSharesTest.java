package com.humanfactor.emf.repository.it.client.workspace;

import com.humanfactor.emf.repository.api.RepositoryEndpoint;
import com.humanfactor.emf.repository.cli.InProcessServerConnection;
import com.humanfactor.emf.repository.client.SyncResults.UpdateResult;
import com.humanfactor.emf.repository.client.workspace.ServerConnection;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspace;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspaceProject;
import com.humanfactor.emf.repository.clientkit.emf.workspace.KeptCopy;
import com.humanfactor.emf.repository.clientkit.emf.workspace.Resumed;
import com.humanfactor.emf.repository.model.InMemoryModelElement;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.version.VersionId;

import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A local project ({@link EmfWorkspace#createLocal}): a model a client holds before the server does, which it edits,
 * keeps and resumes without the server, and then shares as the project's first version
 * ({@link EmfWorkspaceProject#share(String)}), keeping the same EMF objects, so a host can create a document offline
 * and publish it later.
 */
class ALocalProjectEditsKeepsAndSharesTest {

    private static final String PROJECT = "library";

    @TempDir Path dir;
    private EPackage metamodel;
    private RepositoryService service;

    @BeforeEach void setUp() {
        metamodel = buildMetamodel();
        service = new RepositoryService(new InMemoryPersistenceProvider());
    }

    @Test void aLocalProjectEditsKeepsAndResumesWithoutTheServer() {
        EmfWorkspace offline = EmfWorkspace.of(unreachable(), "ada", Clock.systemUTC());
        EmfWorkspaceProject local = offline.createLocal(PROJECT, seed(), metamodel);
        assertFalse(local.isShared());
        assertNull(local.baseVersion());
        set(local, "b0", "Ada's");

        KeptCopy kept = local.keepWithPending(dir.resolve("library.xmi"));

        assertNull(kept.version(), "a local copy has no version");
        assertNull(kept.lineage());
        Resumed resumed = offline.resume(PROJECT, metamodel, kept);
        assertTrue(resumed.fromTheKeptCopy());
        EmfWorkspaceProject again = resumed.project();
        assertFalse(again.isShared());
        assertEquals("Ada's", again.eObject("b0").eGet(feature("title")));
        assertFalse(again.dirty(), "nothing is pending: the copy is the whole project");
    }

    @Test void aLocalProjectRefusesWhatNeedsTheServer() {
        EmfWorkspaceProject local = EmfWorkspace.of(unreachable(), "ada", Clock.systemUTC())
                .createLocal(PROJECT, seed(), metamodel);
        set(local, "b0", "Ada's");

        assertThrows(IllegalStateException.class, () -> local.push("ada"));
        assertThrows(IllegalStateException.class, local::update);
        assertThrows(IllegalStateException.class, () -> local.sync("ada"));
        assertThrows(IllegalStateException.class, local::conflicts);
    }

    @Test void sharingPublishesTheModelAsItStandsAndKeepsItsObjects() {
        EmfWorkspaceProject local = workspace("ada").createLocal(PROJECT, seed(), metamodel);
        EObject b0 = local.eObject("b0");
        set(local, "b0", "Ada's");
        local.keepWithPending(dir.resolve("library.xmi"));
        set(local, "b1", "Ada's B");

        VersionId first = local.share("first");

        assertNotNull(first);
        assertTrue(local.isShared());
        assertEquals(first, local.baseVersion());
        assertFalse(local.dirty(), "what was shared is the first version, not a pending change");
        assertSame(b0, local.eObject("b0"), "editors showing the model go on with the same objects");
        EmfWorkspaceProject bob = workspace("bob").checkout(PROJECT, metamodel);
        assertEquals("Ada's", bob.eObject("b0").eGet(feature("title")));
        assertEquals("Ada's B", bob.eObject("b1").eGet(feature("title")), "edits since the last keep are shared too");

        set(local, "b0", "Ada's again");
        local.push("ada");
        assertEquals(UpdateResult.Status.UPDATED, bob.update().status());
        assertEquals("Ada's again", bob.eObject("b0").eGet(feature("title")));
        assertThrows(IllegalStateException.class, () -> local.share("twice"));
    }

    @Test void aSharedProjectKeepsAndResumesAsACheckedOutOneDoes() {
        EmfWorkspace ada = workspace("ada");
        EmfWorkspaceProject local = ada.createLocal(PROJECT, seed(), metamodel);
        local.share("first");
        set(local, "b0", "Pending");

        KeptCopy kept = local.keepWithPending(dir.resolve("library.xmi"));

        assertNotNull(kept.version());
        assertNotNull(kept.lineage(), "the history is asked for once the server holds the project");
        EmfWorkspaceProject again = ada.resume(PROJECT, metamodel, kept).project();
        assertTrue(again.isShared());
        assertTrue(again.dirty(), "the saved edit is pending again");
        again.push("ada");
        assertEquals("Pending", workspace("bob").checkout(PROJECT, metamodel).eObject("b0").eGet(feature("title")));
    }

    private EmfWorkspace workspace(String clientId) {
        return EmfWorkspace.of(InProcessServerConnection.of(service), clientId, Clock.systemUTC());
    }

    /** A server that cannot be reached: every call fails, so a test passes only if nothing asks it. */
    private static ServerConnection unreachable() {
        RepositoryEndpoint endpoint = (RepositoryEndpoint) Proxy.newProxyInstance(
                ALocalProjectEditsKeepsAndSharesTest.class.getClassLoader(), new Class<?>[] {RepositoryEndpoint.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "toString" -> "unreachable";
                    case "hashCode" -> 0;
                    case "equals" -> proxy == args[0];
                    default -> throw new AssertionError("The server was asked: " + method.getName());
                });
        return (ServerConnection) Proxy.newProxyInstance(ALocalProjectEditsKeepsAndSharesTest.class.getClassLoader(),
                new Class<?>[] {ServerConnection.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "endpoint" -> endpoint;
                    case "branch" -> "trunk"; // which branch the connection is for, known without the server
                    case "toString" -> "unreachable";
                    case "hashCode" -> 0;
                    case "equals" -> proxy == args[0];
                    default -> throw new AssertionError("The server was asked: " + method.getName());
                });
    }

    private void set(EmfWorkspaceProject p, String id, String value) {
        p.edit(res -> res.getEObject(id).eSet(feature("title"), value));
    }

    private EStructuralFeature feature(String name) {
        return ((EClass) metamodel.getEClassifier("Book")).getEStructuralFeature(name);
    }

    private static EPackage buildMetamodel() {
        EcoreFactory f = EcoreFactory.eINSTANCE;
        EPackage lib = f.createEPackage();
        lib.setName("library");
        lib.setNsURI("http://example.org/local");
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

    private static InMemoryProject seed() {
        InMemoryProject p = new InMemoryProject();
        for (String[] book : List.of(new String[] {"b0", "A"}, new String[] {"b1", "B"})) {
            InMemoryModelElement element = new InMemoryModelElement(ModelElementId.fromString(book[0]), "Book");
            element.setAttribute("title", book[1]);
            p.addElement(element);
        }
        return p;
    }
}
