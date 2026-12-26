package com.vellum.workbench.tests;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.humanfactor.emf.repository.clientkit.ProjectSpaceView;
import com.humanfactor.emf.repository.clientkit.WorkspaceView;
import com.humanfactor.emf.repository.clientkit.emf.EmfModelMapper;
import com.humanfactor.emf.repository.clientkit.repo.RemoteProjectEntry;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.security.AclAuthorizationStrategy;
import com.humanfactor.emf.repository.security.InMemoryAuthenticationStrategy;
import com.humanfactor.emf.repository.security.SessionManager;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.SecuredRepositoryService;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.transport.http.server.RepositoryHttpServer;
import com.vellum.workbench.ui.ModelRepositoriesView;
import com.vellum.workbench.ui.actions.Checkouts;
import com.vellum.workbench.ui.actions.ShareActions;
import com.vellum.workbench.ui.session.RepositoryConnector;
import com.vellum.workbench.ui.session.RepositorySession;
import com.vellum.workbench.ui.session.SavedServer;
import com.vellum.workbench.ui.session.SavedServerRegistry;
import com.vellum.workbench.ui.session.WorkbenchSession;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.emf.ecore.xmi.XMIResource;
import org.eclipse.emf.examples.extlibrary.EXTLibraryFactory;
import org.eclipse.emf.examples.extlibrary.EXTLibraryPackage;
import org.eclipse.emf.examples.extlibrary.Library;
import org.eclipse.swtbot.eclipse.finder.widgets.SWTBotView;
import org.eclipse.swtbot.swt.finder.results.VoidResult;
import org.eclipse.swtbot.swt.finder.utils.SWTUtils;
import org.eclipse.swtbot.swt.finder.waits.DefaultCondition;
import org.eclipse.swtbot.swt.finder.widgets.SWTBotTree;
import org.eclipse.swtbot.swt.finder.widgets.SWTBotTreeItem;
import org.junit.After;
import org.junit.Assume;
import org.junit.Test;

/**
 * The P1 multi-server prototype: the Model Repositories view renders <b>one root per connected server</b>. Boots two
 * independent in-process servers, connects a session to each, shares a distinct project on each, and registers both
 * via {@link WorkbenchSession#addRepositorySession}. The view then shows two server roots — {@code localhost:<portA>}
 * and {@code localhost:<portB>} — each with its own project beneath it. Requires a display ({@code xvfb-run}).
 */
public class MultiServerRootsLiveTest extends WorkbenchBotTest {

    private static final String REPOSITORIES_VIEW_ID = "com.vellum.workbench.ui.modelRepositories";
    private static final String MODEL_NAME = "Extended Library";

    private RepositoryHttpServer serverA;
    private RepositoryHttpServer serverB;

    @After
    public void tearDown() {
        onUiThread((VoidResult) () -> {
            WorkbenchSession.setRepositorySession(null); // clears the live-session registry
            // Clear the persisted saved-servers so this test's servers do not leak into later tests' views.
            if (serverA != null) {
                SavedServerRegistry.remove("localhost", serverA.port());
            }
            if (serverB != null) {
                SavedServerRegistry.remove("localhost", serverB.port());
            }
            org.eclipse.ui.IWorkbenchWindow window = org.eclipse.ui.PlatformUI.getWorkbench()
                    .getActiveWorkbenchWindow();
            if (window != null) {
                window.getShell().forceActive();
            }
        });
        if (serverA != null) {
            serverA.stop();
        }
        if (serverB != null) {
            serverB.stop();
        }
    }

    @Test
    public void theViewShowsOneRootPerConnectedServer() {
        WorkspaceView workspace = WorkbenchSession.workspaceView();
        Assume.assumeTrue("the workspace must be loaded", workspace != null && workspace.isLoaded());

        // 1. Two independent in-process servers, each with its own session, connected over localhost.
        serverA = bootServer();
        serverB = bootServer();
        RepositorySession sessionA = RepositoryConnector.connect("localhost", serverA.port(), false, "alice", "pw");
        RepositorySession sessionB = RepositoryConnector.connect("localhost", serverB.port(), false, "alice", "pw");
        assertNotNull(sessionA);
        assertNotNull(sessionB);

        // 2. Share a distinct project on each server so the two roots have visibly different contents.
        String projectA = uniqueProjectId(workspace, "server-a-project");
        String projectB = uniqueProjectId(workspace, "server-b-project");
        shareTo(sessionA, workspace, projectA);
        shareTo(sessionB, workspace, projectB);

        // 3. Register both servers the way ConnectHandler does: save the definition (P3) and publish the session (P1).
        onUiThread((VoidResult) () -> {
            SavedServerRegistry.upsert(new SavedServer("localhost", serverA.port(), false, "alice"));
            SavedServerRegistry.upsert(new SavedServer("localhost", serverB.port(), false, "alice"));
            WorkbenchSession.addRepositorySession(sessionA);
            WorkbenchSession.addRepositorySession(sessionB);
        });
        assertTrue("both sessions are registered", WorkbenchSession.repositorySessions().size() == 2);

        // 4. The Model Repositories tree shows two server roots, one per connection, each carrying its project.
        SWTBotView repositories = bot.viewById(REPOSITORIES_VIEW_ID);
        repositories.show();
        SWTBotTree tree = showViewTree("com.vellum.workbench.ui.modelRepositories");
        String labelA = "localhost:" + serverA.port();
        String labelB = "localhost:" + serverB.port();
        // Waited for by name, not by count: a count cannot say which roots it counted.
        bot.waitUntil(condition(() -> hasRoot(tree, labelA) && hasRoot(tree, labelB),
                "the two server roots did not both appear in the Model Repositories view"));

        assertTrue("a root for server A (" + labelA + ")", hasRoot(tree, labelA));
        assertTrue("a root for server B (" + labelB + ")", hasRoot(tree, labelB));
        // Waited for rather than asserted outright: the view renders its roots from the saved-server registry at
        // once and lists each server's projects in the background (ViewRefresh), so the children arrive one round
        // trip later. The assertion is unchanged — if the project never appears, this still fails, with the same
        // message — and the wait is the same idiom the two roots above already needed.
        bot.waitUntil(condition(() -> rootHasChild(tree, labelA, projectA),
                "server A's root carries its project"));
        bot.waitUntil(condition(() -> rootHasChild(tree, labelB, projectB),
                "server B's root carries its project"));

        SWTUtils.captureScreenshot("target/screenshots/model-repositories-multi-server.png");

        // 5. Session-aware handlers (P2): the owning session resolves per selected project — server A's project maps to
        //    session A and server B's to session B, so a Checkout/Delete acts on the right server, not just the active
        //    one. Select each project row and check the view's resolver maps the selected entry to its own server.
        selectChild(tree, labelA, projectA);
        assertTrue("server A's project resolves to session A",
                ModelRepositoriesView.sessionFor(selectedEntry()) == sessionA);
        selectChild(tree, labelB, projectB);
        assertTrue("server B's project resolves to session B",
                ModelRepositoriesView.sessionFor(selectedEntry()) == sessionB);

        // 6. Per-node Disconnect (P2/P3): disconnecting server A drops its session but KEEPS its saved root — the root
        //    stays, now labelled "(not connected)". Exercises the real DisconnectServerHandler via the command service.
        selectRow(() -> rootItem(tree, labelA));
        repositories.setFocus();
        onUiThread((VoidResult) () -> executeCommand("com.vellum.workbench.ui.disconnectServer"));
        bot.waitUntil(condition(() -> hasRoot(tree, labelA + "  (not connected)"),
                "server A's root did not become a disconnected saved root"));
        assertTrue("both roots still show (A disconnected, B connected)", tree.getAllItems().length == 2);
        assertTrue("only server B's session remains", WorkbenchSession.repositorySessions().size() == 1);
        assertTrue("server B is the surviving session",
                WorkbenchSession.repositorySessions().get(0) == sessionB);
        assertNotNull("server A's definition persists across disconnect (P3)",
                SavedServerRegistry.find("localhost", serverA.port()));
        SWTUtils.captureScreenshot("target/screenshots/model-repositories-saved-servers.png");

        // 7. Remove-server guard (P3): a checked-out project from localhost blocks removal until the checkout is gone.
        assertTrue("a local checkout blocks removing the server",
                Checkouts.checkedOutFrom(workspace, "localhost"));

        // 8. Removing a saved server drops its root; the registry no longer lists it.
        onUiThread((VoidResult) () -> SavedServerRegistry.remove("localhost", serverA.port()));
        bot.waitUntil(condition(() -> !hasRoot(tree, labelA), "the removed server's root did not disappear"));
        assertTrue("only server B's saved root remains", tree.getAllItems().length == 1);
    }

    /** The RemoteProjectEntry currently selected in the Model Repositories view, read off its selection provider. */
    private static RemoteProjectEntry selectedEntry() {
        RemoteProjectEntry[] holder = new RemoteProjectEntry[1];
        onUiThread((VoidResult) () -> {
            org.eclipse.jface.viewers.ISelection sel = org.eclipse.ui.PlatformUI.getWorkbench()
                    .getActiveWorkbenchWindow().getSelectionService().getSelection(REPOSITORIES_VIEW_ID);
            if (sel instanceof org.eclipse.jface.viewers.IStructuredSelection s
                    && s.getFirstElement() instanceof RemoteProjectEntry entry) {
                holder[0] = entry;
            }
        });
        assertNotNull("a project row is selected", holder[0]);
        return holder[0];
    }

    private void selectChild(SWTBotTree tree, String rootLabel, String childId) {
        selectRow(() -> {
            SWTBotTreeItem root = rootItem(tree, rootLabel);
            root.expand();
            for (SWTBotTreeItem child : root.getItems()) {
                if (child.getText().contains(childId)) {
                    return child;
                }
            }
            throw new AssertionError("no child " + childId + " under " + rootLabel);
        });
    }

    /** Finds a row and selects it, again if the view repainted in between: see {@link #rows}. */
    private void selectRow(java.util.function.Supplier<SWTBotTreeItem> row) {
        bot.waitUntil(new DefaultCondition() {
            private Throwable last;

            @Override
            public boolean test() {
                try {
                    row.get().select();
                    return true;
                } catch (AssertionError | RuntimeException repaintedUnderneath) {
                    last = repaintedUnderneath;
                    return false;
                }
            }

            @Override
            public String getFailureMessage() {
                return "the row could not be selected: " + last;
            }
        });
    }

    private static void executeCommand(String commandId) {
        try {
            org.eclipse.ui.PlatformUI.getWorkbench().getService(org.eclipse.ui.handlers.IHandlerService.class)
                    .executeCommand(commandId, null);
        } catch (Exception failed) {
            throw new AssertionError("could not execute " + commandId, failed);
        }
    }

    private static SWTBotTreeItem rootItem(SWTBotTree tree, String label) {
        for (SWTBotTreeItem root : tree.getAllItems()) {
            if (root.getText().contains(label)) {
                return root;
            }
        }
        throw new AssertionError("no root labelled " + label);
    }

    // ---- helpers -------------------------------------------------------------------------------------------------

    private static RepositoryHttpServer bootServer() {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy().addUser("alice", "pw");
        SessionManager sessions = new SessionManager(users);
        SecuredRepositoryService secured = new SecuredRepositoryService(
                new RepositoryService(new InMemoryPersistenceProvider()), sessions, new AclAuthorizationStrategy());
        return new RepositoryHttpServer(secured, sessions, 0).withWorkerThreads(16).start();
    }

    private static void shareTo(RepositorySession session, WorkspaceView workspace, String projectId) {
        provisionLocalModel(workspace, projectId);
        ProjectSpaceView node = workspace.project(projectId).orElseThrow();
        onUiThread((VoidResult) () ->
                ShareActions.shareLocal(session, workspace, node, projectId, "Initial share"));
        assertTrue("the project is shared", workspace.project(projectId).orElseThrow().state().isOnServer());
    }

    /**
     * The tree's roots, each with its children's texts, read in <b>one</b> visit to the display thread.
     *
     * <p>Through SWTBot it is a visit for the items and another for each text. The view repaints when the listing it runs
     * in the background arrives, which disposes every item, and the text of a disposed item is the empty string, not an
     * error. A repaint in between therefore read as a root that was not there. It failed this test twice, each time an
     * instant after the wait above it had seen both roots.
     */
    private static java.util.Map<String, List<String>> rows(SWTBotTree tree) {
        java.util.Map<String, List<String>> rows = new java.util.LinkedHashMap<>();
        onUiThread((VoidResult) () -> {
            for (org.eclipse.swt.widgets.TreeItem root : tree.widget.getItems()) {
                List<String> children = new java.util.ArrayList<>();
                for (org.eclipse.swt.widgets.TreeItem child : root.getItems()) {
                    children.add(child.getText());
                }
                rows.put(root.getText(), children);
            }
        });
        return rows;
    }

    private static boolean hasRoot(SWTBotTree tree, String label) {
        return rows(tree).keySet().stream().anyMatch(root -> root.contains(label));
    }

    private static boolean rootHasChild(SWTBotTree tree, String rootLabel, String childId) {
        return rows(tree).entrySet().stream().anyMatch(root -> root.getKey().contains(rootLabel)
                && root.getValue().stream().anyMatch(child -> child.contains(childId)));
    }

    private static DefaultCondition condition(BooleanSupplier test, String failure) {
        return new DefaultCondition() {
            @Override
            public boolean test() {
                return test.getAsBoolean();
            }

            @Override
            public String getFailureMessage() {
                return failure;
            }
        };
    }

    private static void provisionLocalModel(WorkspaceView workspace, String projectId) {
        EmfModelMapper mapper = new EmfModelMapper();
        ResourceSet resourceSet = mapper.newResourceSet(EXTLibraryPackage.eINSTANCE);
        XMIResource resource = (XMIResource) resourceSet.createResource(URI.createURI(projectId + ".xmi"));
        EXTLibraryFactory factory = EXTLibraryFactory.eINSTANCE;

        Library library = factory.createLibrary();
        library.setName(projectId + " Library");
        resource.getContents().add(library);

        Project project = mapper.toStructuredProject(resource, MODEL_NAME, EXTLibraryPackage.eNS_URI);
        workspace.createLocal(projectId, projectId, project);
    }

    private static String uniqueProjectId(WorkspaceView workspace, String base) {
        if (workspace.project(base).isEmpty()) {
            return base;
        }
        for (int n = 2; ; n++) {
            if (workspace.project(base + "-" + n).isEmpty()) {
                return base + "-" + n;
            }
        }
    }
}
