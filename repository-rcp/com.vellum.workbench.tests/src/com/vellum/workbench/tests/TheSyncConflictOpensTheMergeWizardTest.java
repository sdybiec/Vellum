package com.vellum.workbench.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.humanfactor.emf.repository.api.CheckoutResult;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.clientkit.ProjectSpaceView;
import com.humanfactor.emf.repository.clientkit.WorkspaceView;
import com.humanfactor.emf.repository.clientkit.net.ProjectSyncStatus;
import com.humanfactor.emf.repository.clientkit.sync.ControllerSyncGateway;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.security.AclAuthorizationStrategy;
import com.humanfactor.emf.repository.security.InMemoryAuthenticationStrategy;
import com.humanfactor.emf.repository.security.SessionManager;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.SecuredRepositoryService;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.transport.http.client.RepositoryHttpClient;
import com.humanfactor.emf.repository.transport.http.server.RepositoryHttpServer;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;
import com.vellum.workbench.ui.actions.ShareActions;
import com.vellum.workbench.ui.services.AutoUpdateService;
import com.vellum.workbench.ui.services.SyncEngineService;
import com.vellum.workbench.ui.session.RepositoryConnector;
import com.vellum.workbench.ui.session.RepositorySession;
import com.vellum.workbench.ui.session.WorkbenchSession;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.CLabel;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;
import org.eclipse.swtbot.eclipse.finder.widgets.SWTBotView;
import org.eclipse.swtbot.swt.finder.finders.UIThreadRunnable;
import org.eclipse.swtbot.swt.finder.results.Result;
import org.eclipse.swtbot.swt.finder.results.VoidResult;
import org.eclipse.swtbot.swt.finder.utils.SWTUtils;
import org.eclipse.swtbot.swt.finder.waits.DefaultCondition;
import org.eclipse.swtbot.swt.finder.widgets.SWTBotShell;
import org.eclipse.swtbot.swt.finder.widgets.SWTBotTable;
import org.eclipse.swtbot.swt.finder.widgets.SWTBotTree;
import org.eclipse.swtbot.swt.finder.widgets.SWTBotTreeItem;
import org.eclipse.ui.PlatformUI;
import org.junit.After;
import org.junit.Assume;
import org.junit.Test;

/**
 * The workbench's <b>Sync</b> action, driven against a real server with a moved head: it opens the
 * {@link com.vellum.rcp.ui.dialogs.MergeWizard} over the conflict the push was refused for, rather than
 * printing a warning that names two other menu items.
 *
 * <h2>Why this test exists, and what it is the second attempt at</h2>
 * The commit that moved Sync onto the optimistic loop was verified by unit tests over a scripted gateway, the
 * bytecode inventory guard and this SWTBot suite — none of which ran a server, and the integration test written
 * afterwards <em>contradicted that commit's own message</em> (see §9a of
 * {@code docs/design/the-workbench-sync-lock.md}). What it found is why this test is about a wizard at all:
 * through a default {@code ControllerSyncGateway} the conflict detection is {@code AlwaysConflictDetection}
 * (spec §8.3's coarse Phase-3 default — <em>any</em> incoming change against <em>any</em> local pending change),
 * so inside a push loop <b>every moved head converts to a conflict</b>. That makes this the ordinary outcome of
 * syncing a project a colleague is also working on, not an edge case, which is the whole argument for the wizard
 * opening here.
 *
 * <p>So the peer below deliberately edits a <b>different element</b>. There is no semantic collision anywhere in
 * this test: the only thing wrong is that the head moved. If a finer-grained detection ever becomes the default,
 * this push will simply land and this test will fail at the wizard that never opens — which is the failure a
 * reader wants, because the handler's conflict branch would then be dead code for the common case.
 *
 * <h2>Realtime is turned off, and that is not tidying</h2>
 * Auto-update is on by default with {@code applyImmediately} admission, so the peer's commit would be pushed to
 * this workbench over the realtime subscription and applied <em>before</em> Sync is ever invoked — and with local
 * pending changes present that apply would itself conflict and open this very wizard through
 * {@code WorkbenchAutoUpdateReactions}. The test would then pass while proving nothing about {@code SyncHandler}:
 * a wizard it did not cause, asserted as its own. {@link AutoUpdateService#setEnabled} off for the duration is
 * what makes the wizard attributable, and it is restored in {@code tearDown}.
 *
 * <h2>Two cases, and why Finish is the second one</h2>
 * This class asserts the two halves separately because they leave the workspace in different states and a reader
 * needs to know which is claimed. Dismissing the wizard must commit nothing and leave the changes pending;
 * finishing it must land the message the user already typed, without asking for it again. The second is the part
 * that makes the change worth making — a resolution that still sent the user back to Sync would have relocated
 * the papercut rather than removed it.
 *
 * <p>Skipped (not failed) when the workspace is not loaded; requires a display ({@code xvfb-run}).
 */
public final class TheSyncConflictOpensTheMergeWizardTest extends WorkbenchBotTest {

    private static final String MODEL_EXPLORER_ID = "com.vellum.workbench.ui.modelExplorer";
    private static final String SYNC_COMMAND = "com.vellum.workbench.ui.sync";
    private static final String MY_VALUE = "mine";
    private static final String THEIR_VALUE = "theirs";
    /** The page's own column headings, so a rename breaks the test rather than the reading of it. */
    private static final int RESOLUTION_COLUMN = 1;

    private RepositoryHttpServer server;
    private boolean realtimeWasEnabled;
    private String badgedProjectId;

    @After
    public void tearDown() {
        if (realtimeWasEnabled) {
            AutoUpdateService.get().setEnabled(true);
        }
        // The conflicted badge is global per project id and outlives this test. One of the cases below ends with
        // the project legitimately badged, which is the assertion -- but leaving it set would decorate a row in
        // every later test's Model Explorer. Cleared here rather than at the end of that case, so a case that
        // fails mid-way does not leak it either.
        if (badgedProjectId != null) {
            SyncEngineService.get().clearConflicted(badgedProjectId);
            badgedProjectId = null;
        }
        onUiThread((VoidResult) () -> {
            WorkbenchSession.setRepositorySession(null);
            org.eclipse.ui.IWorkbenchWindow window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
            Shell workbench = window == null ? null : window.getShell();
            // CLOSE ANY SHELL THIS CASE STRANDED, and this is not tidiness -- it is the difference between a
            // red tier and a hung one. A case that fails while its modal wizard is open leaves that wizard up;
            // surefire writes the report correctly and then the Equinox test JVM never exits, because
            // osgi.noShutdown=false cannot close a workbench with a modal child. Measured while falsifying the
            // multi-row assertion: the report said "7 run, 1 failure, 2 errors" in 21.5 s and the process then
            // sat alive for ten minutes. In CI that turns a clean failure into a timeout, where the diagnosis
            // reads "the tier hung" and nobody opens the surefire .txt that had the answer in it all along.
            for (Shell stranded : PlatformUI.getWorkbench().getDisplay().getShells()) {
                if (stranded != workbench && !stranded.isDisposed()) {
                    stranded.close();
                }
            }
            if (window != null) {
                if (window.getActivePage() != null) {
                    window.getActivePage().closeAllEditors(false);
                }
                window.getShell().forceActive();
            }
        });
        if (server != null) {
            server.stop();
        }
    }

    /**
     * The claim: a moved head opens the Merge Wizard. Dismissed, nothing is committed and the changes stay
     * pending — the badge outlives the dialog because the conflict does.
     */
    @Test
    public void aMovedHeadOpensTheWizardAndDismissingItCommitsNothing() {
        Fixture fixture = sharedProjectWithAPendingChangeAndAMovedHead("sync-conflict-dismissed");

        openTheSyncDialogAndAccept(fixture, "dismissed before it could land");

        SWTBotShell wizard = bot.shell("Merge — " + fixture.projectId);
        wizard.activate();
        SWTUtils.captureScreenshot("target/screenshots/sync-conflict-merge-wizard.png");
        wizard.bot().button("Cancel").click();

        SWTBotShell reported = bot.shell("Sync — not merged");
        reported.activate();
        reported.bot().button("OK").click();

        assertTrue("a dismissed merge must commit nothing, so the change is still pending",
                fixture.workspace.project(fixture.projectId).orElseThrow().open().hasPendingOperations());
    }

    /**
     * F2's claim through Sync, with live spaces on: a head moved by a commit that touches nothing pending is not a
     * conflict, so the sync rebases onto it and lands, with no wizard. In the default mode the coarse gate sends
     * exactly this to the wizard, which {@link #aMovedHeadOpensTheWizardAndDismissingItCommitsNothing} asserts.
     */
    @Test
    public void aMovedHeadWithNothingContendedSyncsWithoutAWizardOnALiveSpace() {
        Assume.assumeTrue("live models are off", LIVE_SPACES);
        Fixture fixture = sharedProject("sync-moved-head-live", 0);

        openTheSyncDialogAndAccept(fixture, "landed over a moved head");

        SWTBotShell done = bot.shell("Sync");
        done.activate();
        done.bot().button("OK").click();
        bot.waitUntil(until(() -> !fixture.workspace.project(fixture.projectId).orElseThrow().open()
                        .hasPendingOperations(),
                "the sync over a moved head with nothing contended did not land"));
        assertTrue("a Merge Wizard opened for a moved head with nothing contended",
                java.util.Arrays.stream(bot.shells()).noneMatch(shell -> shell.getText().startsWith("Merge — ")));
        assertEquals("my edit did not land", MY_VALUE, onTheServer(fixture, fixture.targets.get(0)));
    }

    /**
     * The other half: finishing the merge lands the message the user typed in the Sync dialog, with no second
     * Sync and no second prompt for a message.
     */
    @Test
    public void finishingTheWizardLandsTheMessageTheUserAlreadyTyped() {
        Fixture fixture = sharedProjectWithAPendingChangeAndAMovedHead("sync-conflict-resolved");

        openTheSyncDialogAndAccept(fixture, "landed after an interactive merge");

        SWTBotShell wizard = bot.shell("Merge — " + fixture.projectId);
        wizard.activate();
        resolveTheRowsALiveSpaceHas(wizard);
        wizard.bot().button("Finish").click();

        // SyncHandler's success dialog, which is the point: the same invocation that hit the conflict reports a
        // landed version. Before this change the user got a warning here and had to Update, merge, and Sync again.
        SWTBotShell done = bot.shell("Sync");
        done.activate();
        SWTUtils.captureScreenshot("target/screenshots/sync-conflict-landed.png");
        done.bot().button("OK").click();

        bot.waitUntil(until(() -> !fixture.workspace.project(fixture.projectId).orElseThrow().open()
                        .hasPendingOperations(),
                "the resolved merge did not land the pending change — the re-attempt after the wizard is the half "
                        + "that stops this being a relocated papercut"));
    }

    /**
     * A head that moves again <b>while the wizard is open</b> is absorbed by the merge, not turned into a second
     * conflict — so the Sync still lands and the project ends unbadged.
     *
     * <h2>This test was written to assert the opposite, and was wrong</h2>
     * It was written expecting the re-attempt to be refused a second time, and it failed looking for a
     * {@code "Sync — conflict"} dialog that never appeared. The reason is one line of
     * {@code ControllerSyncGateway}: {@code resolveWith} is {@code controller.update(new
     * InteractiveMergePolicy(prompt))} — a <b>fresh</b> update against whatever the head is when Finish is
     * clicked, not a replay of the inbox the refusal carried. So a version that lands between the wizard opening
     * and Finish is merged in along with the first one, and the re-commit goes onto a head that already includes
     * it.
     *
     * <p>That is a better property than the one expected and it is worth pinning precisely because nobody
     * designed it: the interactive merge is against the head at <em>apply</em> time. A reader who assumes the
     * wizard works from a frozen snapshot would conclude this window is a lost update, and it is not.
     *
     * <p>The window where the re-attempt really is refused is narrower than this harness can reach — a peer has
     * to land <em>after</em> the apply and <em>before</em> the re-commit. That branch is still live code and
     * {@code land} is declared to throw into it; what it does not have is a test, which the class note and the
     * design note both say rather than implying otherwise.
     *
     * <h2>What it does assert about the badge</h2>
     * That the badge is <b>cleared</b> on this path. The handler marks conflicted when the wizard opens, and a
     * Sync that goes on to land must not leave an error decoration on a project that is fully synced.
     */
    @Test
    public void aHeadThatMovesWhileTheMergeIsOpenIsAbsorbedByItRatherThanRefusingAgain() {
        Fixture fixture = sharedProjectWithAPendingChangeAndAMovedHead("sync-conflict-twice");

        openTheSyncDialogAndAccept(fixture, "overtaken while merging");

        SWTBotShell wizard = bot.shell("Merge — " + fixture.projectId);
        wizard.activate();

        // The wizard is modal on the DISPLAY thread; this is the JUnit thread, so the window is as wide as we
        // like. A third version lands before the merge is applied and before the re-attempt commits.
        landAnotherPeerVersion(fixture);

        resolveTheRowsALiveSpaceHas(wizard);
        wizard.bot().button("Finish").click();

        SWTBotShell done = bot.shell("Sync");
        done.activate();
        done.bot().button("OK").click();

        bot.waitUntil(until(() -> !fixture.workspace.project(fixture.projectId).orElseThrow().open()
                        .hasPendingOperations(),
                "the sync did not land, so the merge did not absorb the version that arrived while it was open"));
        assertEquals("a project that synced cleanly must not keep an error badge from the conflict it passed "
                        + "through on the way",
                ProjectSyncStatus.SYNCED, SyncEngineService.get().status(fixture.projectId, false));
    }

    /**
     * A <b>genuine collision</b> through Sync, resolved by <b>clicking the page's own widgets</b>: the row starts
     * unresolved with Finish disabled, "Keep Mine" resolves it, and the landed version carries my value.
     *
     * <h2>Why this case is here at all</h2>
     * §10.3 of the design note originally said choosing sides "is {@code MergeWizard}'s own business and has its
     * own tests". Checked afterwards, that was true of the machinery and false of the page:
     * {@code MergeSessionTest} covers the four choice outcomes and
     * {@code MergeWizardAppliesOffTheDisplayThreadTest} drives a non-empty {@code Decision} through the prompt by
     * calling {@code keepAllLocal()} directly — <b>nothing drove the table and the buttons</b>, on this path or
     * any other. This does, and it does it through Sync, which is where a user now meets them.
     *
     * <p>It also exercises a composition that could have failed and does not: the inbox is computed when the push
     * is refused, and {@code resolveWith} recomputes the incoming span, so the {@code Decision} the prompt is
     * asked about is a <em>different object</em> from the one the row was built from. {@code MergeSession.prompt}
     * matches by {@code equals} and aborts on an unknown decision, so this works only because {@code Decision} is
     * a record over operations with real value equality. Had either been identity-based the merge would abort
     * with the wizard left open — which is why the assertion below is about the landed value and not merely about
     * the dialog closing.
     */
    @Test
    public void aCollisionIsResolvedByClickingTheRowAndKeepMineLandsMyValue() {
        Fixture fixture = sharedProjectWithACollidingPeerEdit("sync-collision-keep-mine");
        assertEquals("the peer's value is on the head before the merge", THEIR_VALUE, onTheServer(fixture));

        openTheSyncDialogAndAccept(fixture, "resolved by hand, keeping mine");

        SWTBotShell wizard = bot.shell("Merge — " + fixture.projectId);
        wizard.activate();
        SWTBotTable rows = wizard.bot().table();

        assertEquals("a same-element, same-attribute collision must surface as exactly one row to resolve; the "
                        + "rows come from the gateway's ConflictSurface, not from AlwaysConflictDetection's "
                        + "boolean", 1, rows.rowCount());
        assertEquals("a fresh row is unresolved", "unresolved", rows.cell(0, RESOLUTION_COLUMN));
        assertFalse("Finish must be disabled while a conflict is unresolved — the page is complete exactly when "
                        + "MergeSession.isComplete(), and an unresolved session aborts the merge",
                wizard.bot().button("Finish").isEnabled());

        rows.select(0);
        wizard.bot().button("Keep Mine").click();

        assertEquals("the page must re-read the row after resolving it", "keep mine",
                rows.cell(0, RESOLUTION_COLUMN));
        assertTrue("every row is resolved, so Finish must be enabled",
                wizard.bot().button("Finish").isEnabled());

        wizard.bot().button("Finish").click();

        SWTBotShell done = bot.shell("Sync");
        done.activate();
        done.bot().button("OK").click();

        bot.waitUntil(until(() -> MY_VALUE.equals(onTheServer(fixture)),
                "the merge was resolved to MINE and the sync reported success, but the server does not hold my "
                        + "value — the choice made in the page did not survive the round trip"));
        assertFalse("my change landed, so nothing is pending",
                fixture.workspace.project(fixture.projectId).orElseThrow().open().hasPendingOperations());
    }

    /**
     * The same collision resolved the other way: <b>"Keep Theirs" discards my change</b>, so Sync reports a
     * success in which nothing of mine landed.
     *
     * <h2>What this is really testing</h2>
     * The {@code NOTHING_TO_COMMIT} arm of {@code RebasingPush}, reached through the workbench for the first
     * time. Accepting the incoming side drops my pending operation, so the re-attempt has nothing to commit and
     * the loop answers with the base it was given rather than a new version. Nothing else in this tree takes that
     * arm through a UI.
     *
     * <p>The assertions are deliberately about the <em>workspace and the server</em> rather than the dialog's
     * wording: their value is on the head, and nothing is left pending. What the dialog <em>says</em> in this
     * case is a wording question recorded in the ledger instead — pinning a sentence here would make this test
     * fail for an improvement to it.
     */
    @Test
    public void keepTheirsDiscardsMyChangeAndLeavesNothingPending() {
        Fixture fixture = sharedProjectWithACollidingPeerEdit("sync-collision-keep-theirs");

        openTheSyncDialogAndAccept(fixture, "resolved by hand, keeping theirs");

        SWTBotShell wizard = bot.shell("Merge — " + fixture.projectId);
        wizard.activate();
        SWTBotTable rows = wizard.bot().table();
        rows.select(0);
        wizard.bot().button("Keep Theirs").click();
        assertEquals("keep theirs", rows.cell(0, RESOLUTION_COLUMN));
        wizard.bot().button("Finish").click();

        SWTBotShell done = bot.shell("Sync");
        done.activate();
        done.bot().button("OK").click();

        bot.waitUntil(until(() -> !fixture.workspace.project(fixture.projectId).orElseThrow().open()
                        .hasPendingOperations(),
                "accepting the incoming side must leave nothing pending — my operation was dropped by the merge, "
                        + "so the re-attempt has nothing to commit"));
        assertEquals("their value stays on the head: accepting incoming must not quietly re-land mine",
                THEIR_VALUE, onTheServer(fixture));
        // NOT redundant with the line above, which could pass vacuously -- their value was already on the head
        // before any of this, so a merge that did nothing at all would satisfy it. This reads MY WORKSPACE, which
        // held my value until the merge overwrote it, so it is the assertion that distinguishes "accepted
        // incoming" from "did nothing".
        assertEquals("the merge must have applied their value into my workspace, not merely left the head alone",
                THEIR_VALUE, inMyWorkspace(fixture, fixture.targets.get(0)));
    }

    /**
     * <b>Two</b> collisions: the page counts what is outstanding, keeps Finish disabled through a partial
     * resolution, and "Keep All Theirs" <b>overrides</b> a per-row choice already made.
     *
     * <h2>What only a multi-row fixture can say</h2>
     * Every earlier case produces exactly one row, and a one-row session cannot distinguish "Finish is enabled
     * when every row is resolved" from "Finish is enabled when any row is resolved" — resolving the only row
     * satisfies both. The partial-resolution step below is the first thing in this tree that tells them apart,
     * and it is the assertion a careless {@code setPageComplete(true)} in {@code resolveSelection} would break.
     *
     * <p>It also pins something the page does that nothing documented: {@code keepAllIncoming()} walks
     * <em>every</em> row, so clicking "Keep All Theirs" after setting a row to "keep mine" silently replaces that
     * choice. That is defensible as a bulk override and it is not obvious from the button's label, so a user who
     * resolves carefully and then reaches for a bulk button loses the careful part. Asserted rather than
     * complained about, because changing it is a UI decision and this test's job is to make the current
     * behaviour visible.
     */
    @Test
    public void twoCollisionsCountDownAndABulkChoiceOverridesAPerRowOne() {
        Fixture fixture = sharedProjectWithTwoCollidingPeerEdits("sync-collision-two-rows");
        Target first = fixture.targets.get(0);
        Target second = fixture.targets.get(1);

        openTheSyncDialogAndAccept(fixture, "two rows, resolved in bulk");

        SWTBotShell wizard = bot.shell("Merge — " + fixture.projectId);
        wizard.activate();
        SWTBotTable rows = wizard.bot().table();

        assertEquals("two colliding targets must surface as two rows", 2, rows.rowCount());
        assertEquals("unresolved", rows.cell(0, RESOLUTION_COLUMN));
        assertEquals("unresolved", rows.cell(1, RESOLUTION_COLUMN));
        assertTrue("the page must say how many conflicts are outstanding, and it is two: " + pageMessage(wizard),
                pageMessage(wizard).contains("2 conflict(s) still unresolved"));

        // PARTIAL resolution -- the step a one-row fixture cannot express.
        rows.select(0);
        wizard.bot().button("Keep Mine").click();
        assertEquals("keep mine", rows.cell(0, RESOLUTION_COLUMN));
        assertEquals("the other row is untouched by a selection-scoped choice", "unresolved",
                rows.cell(1, RESOLUTION_COLUMN));
        assertTrue("the count must come down to one: " + pageMessage(wizard),
                pageMessage(wizard).contains("1 conflict(s) still unresolved"));
        assertFalse("Finish must stay DISABLED while one row is unresolved. This is the assertion no single-row "
                        + "case can make: resolving the only row satisfies both 'every row' and 'any row', so "
                        + "until now nothing distinguished MergeSession.isComplete() from 'something was chosen'",
                wizard.bot().button("Finish").isEnabled());

        // And now the bulk button, over a row that already has a different choice.
        wizard.bot().button("Keep All Theirs").click();
        assertEquals("Keep All Theirs walks every row, so it REPLACES the per-row 'keep mine' above", "keep theirs",
                rows.cell(0, RESOLUTION_COLUMN));
        assertEquals("keep theirs", rows.cell(1, RESOLUTION_COLUMN));
        assertTrue("every row is resolved, so the page is complete",
                pageMessage(wizard).contains("All conflicts resolved"));
        assertTrue(wizard.bot().button("Finish").isEnabled());

        wizard.bot().button("Finish").click();

        SWTBotShell done = bot.shell("Sync");
        done.activate();
        done.bot().button("OK").click();

        bot.waitUntil(until(() -> !fixture.workspace.project(fixture.projectId).orElseThrow().open()
                        .hasPendingOperations(),
                "accepting the incoming side for both rows must leave nothing pending"));
        assertEquals("their value on the first target, in my workspace", THEIR_VALUE, inMyWorkspace(fixture, first));
        assertEquals("their value on the second target, in my workspace", THEIR_VALUE,
                inMyWorkspace(fixture, second));
    }

    /**
     * The other bulk button, and the only case here whose resolution <b>lands two operations</b>: "Keep All Mine"
     * over two rows, then one commit carrying both.
     *
     * <h2>Why this is not the previous case with a different button</h2>
     * Keeping both of my sides is the only variant where the re-attempt after the merge has more than one
     * operation to land, so it is the only one that would catch a merge that applied my choice row-by-row and
     * dropped all but the last. The assertions are therefore on <b>both</b> targets on the server, not on the
     * dialog and not on a count.
     */
    @Test
    public void keepAllMineLandsBothOfMyValuesInOneCommit() {
        Fixture fixture = sharedProjectWithTwoCollidingPeerEdits("sync-collision-keep-all-mine");
        Target first = fixture.targets.get(0);
        Target second = fixture.targets.get(1);
        assertEquals("the peer's value is on the head beforehand", THEIR_VALUE, onTheServer(fixture, first));
        assertEquals(THEIR_VALUE, onTheServer(fixture, second));

        openTheSyncDialogAndAccept(fixture, "two rows, all mine");

        SWTBotShell wizard = bot.shell("Merge — " + fixture.projectId);
        wizard.activate();
        SWTBotTable rows = wizard.bot().table();
        assertEquals(2, rows.rowCount());

        wizard.bot().button("Keep All Mine").click();
        assertEquals("keep mine", rows.cell(0, RESOLUTION_COLUMN));
        assertEquals("keep mine", rows.cell(1, RESOLUTION_COLUMN));

        wizard.bot().button("Finish").click();

        SWTBotShell done = bot.shell("Sync");
        done.activate();
        done.bot().button("OK").click();

        bot.waitUntil(until(() -> MY_VALUE.equals(onTheServer(fixture, first))
                        && MY_VALUE.equals(onTheServer(fixture, second)),
                "both of my values must reach the server in the commit after the merge; one of them arriving "
                        + "would mean the resolution landed row-by-row and dropped the rest"));
        assertFalse("both landed, so nothing is pending",
                fixture.workspace.project(fixture.projectId).orElseThrow().open().hasPendingOperations());
    }

    // -------------------------------------------------------------------------------------------------------------

    private record Fixture(WorkspaceView workspace, String projectId, RepositorySession session,
            List<Target> targets) {
    }

    /** One more peer version, on a third element, landed from a fresh checkout of the current head. */
    private void landAnotherPeerVersion(Fixture fixture) {
        RepositoryHttpClient client = fixture.session.client();
        CheckoutResult checkout = client.checkout(fixture.projectId, Branch.DEFAULT);
        ProjectSpace peer = new ProjectSpace(fixture.projectId, checkout.project(), checkout.version());
        List<Target> targets = stringAttributes(peer.project(), 2);
        // The SECOND of the two, which is the element the first peer already touched — a fresh checkout, so this
        // is not a stale-base edit, and its oldValue is whatever that first peer left.
        applyAndRecord(peer, targets.get(1).toOperation("theirs, again"));
        new ControllerSyncGateway(client, peer)
                .commit(new LogMessage("alice", Instant.now(), "the peer landed again"));
    }

    /**
     * A moved head and nothing else: the peer edits a different element, so there is no semantic collision.
     *
     * <p><b>With live spaces on, one genuine collision instead.</b> Their gateways use the fine-grained gate (F2), under
     * which a moved head with nothing contended is not a conflict at all: the sync rebases and lands, with no wizard
     * ({@link #aMovedHeadWithNothingContendedSyncsWithoutAWizardOnALiveSpace}). The tests that use this fixture are about
     * the wizard (dismissing it, finishing it, a head moving while it is open), so in that mode they reach it the only
     * way it can now be reached, and resolve the row before Finish ({@link #resolveTheRowsALiveSpaceHas}).
     */
    private Fixture sharedProjectWithAPendingChangeAndAMovedHead(String baseName) {
        return sharedProject(baseName, LIVE_SPACES ? 1 : 0);
    }

    /** Whether project spaces open as live models in this run: the default, off with -Dvellum.structuredSpaces=false. */
    private static final boolean LIVE_SPACES = com.vellum.workbench.ui.session.WorkspaceProjections.liveSpaces();

    /** With live spaces on, the moved-head fixture has a row; resolving it keeps Finish's claim the same. */
    private static void resolveTheRowsALiveSpaceHas(SWTBotShell wizard) {
        if (LIVE_SPACES) {
            wizard.bot().button("Keep All Mine").click();
        }
    }

    /** One genuine collision: the peer edits the <em>same</em> element and the <em>same</em> attribute. */
    private Fixture sharedProjectWithACollidingPeerEdit(String baseName) {
        return sharedProject(baseName, 1);
    }

    /** Two genuine collisions on two different elements — the fixture the bulk buttons need. */
    private Fixture sharedProjectWithTwoCollidingPeerEdits(String baseName) {
        return sharedProject(baseName, 2);
    }

    /**
     * A project shared to a fresh in-process server, with one local pending change and a peer version already
     * landed — on the same target when {@code collide}, on a different element otherwise.
     *
     * <p>Every variant is refused by the push, because {@code AlwaysConflictDetection} makes any incoming change
     * against any local pending one a conflict. What differs is the <b>inbox</b>: the conflict rows come from the
     * gateway's {@code ConflictSurface}, which pairs by element and feature and is independent of that coarse
     * boolean. So {@code collisions == 0} opens a wizard with <em>no</em> rows, and {@code n} collisions open it
     * with {@code n} rows — which is the whole reason these are separate fixtures rather than one.
     *
     * @param collisions how many targets both sides edit; {@code 0} means the peer edits a different element, so
     *                   the head moves with nothing to resolve
     */
    private Fixture sharedProject(String baseName, int collisions) {
        WorkspaceView workspace = WorkbenchSession.workspaceView();
        Assume.assumeTrue("the workspace must be loaded", workspace != null && workspace.isLoaded());

        realtimeWasEnabled = AutoUpdateService.get().isEnabled();
        AutoUpdateService.get().setEnabled(false); // see the class note: otherwise the wizard is not attributable

        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy().addUser("alice", "pw");
        SessionManager sessions = new SessionManager(users);
        SecuredRepositoryService secured = new SecuredRepositoryService(
                new RepositoryService(new InMemoryPersistenceProvider()), sessions, new AclAuthorizationStrategy());
        // Worker threads for the same reason ServerCommitScenarioTest needs them: a UI-thread listProjects and a
        // long-polling subscription serialize and deadlock on the JDK HttpServer's single dispatcher.
        server = new RepositoryHttpServer(secured, sessions, 0).withWorkerThreads(16).start();
        RepositorySession session = RepositoryConnector.connect("localhost", server.port(), false, "alice", "pw");
        onUiThread((VoidResult) () -> WorkbenchSession.setRepositorySession(session));
        assertNotNull("connected to the in-process server", WorkbenchSession.repositorySession());

        String projectId = GeneratedEditorOpenTest.uniqueProjectId(workspace, baseName);
        badgedProjectId = projectId; // every case here can end badged; tearDown clears it either way
        GeneratedEditorOpenTest.provisionLocalModel(workspace, projectId);
        ProjectSpaceView node = workspace.project(projectId).orElseThrow();
        onUiThread((VoidResult) () -> ShareActions.shareLocal(session, workspace, node, projectId, "Initial share"));
        assertTrue("the project is on the server after Share",
                workspace.project(projectId).orElseThrow().state().isOnServer());

        ProjectSpace mine = workspace.project(projectId).orElseThrow().open();
        List<Target> available = onItsModelThread(mine, project -> stringAttributes(project, Math.max(2, collisions)));
        List<Target> local = collisions == 0 ? available.subList(0, 1) : available.subList(0, collisions);
        List<Target> theirs = collisions == 0 ? available.subList(1, 2) : local;
        for (Target target : local) {
            applyAndRecord(mine, target.toOperation(MY_VALUE));
        }
        assertTrue("there is something to sync", mine.hasPendingOperations());

        // The peer: a second checkout over the same authenticated client, landing first. Same shape as the
        // integration test's peer, which is where this was first measured.
        RepositoryHttpClient client = session.client();
        CheckoutResult peerCheckout = client.checkout(projectId, Branch.DEFAULT);
        ProjectSpace peer = new ProjectSpace(projectId, peerCheckout.project(), peerCheckout.version());
        for (Target target : theirs) {
            applyAndRecord(peer, target.toOperation(THEIR_VALUE));
        }
        VersionId peerVersion = new ControllerSyncGateway(client, peer)
                .commit(new LogMessage("alice", Instant.now(), "the peer landed first")).newVersion();
        assertNotEquals("the head really did move, which is the only thing wrong in a non-colliding fixture",
                mine.baseVersion(), peerVersion);

        return new Fixture(workspace, projectId, session, List.copyOf(local));
    }

    /** As a recorder leaves it: in the model, and then in the pending edits. */
    private static void applyAndRecord(ProjectSpace space, AttributeOperation op) {
        space.runOnModelThread(() -> op.apply(space.project()));
        space.record(op);
    }

    /** The value the fixture's first target currently holds on the server's head. */
    private static String onTheServer(Fixture fixture) {
        return onTheServer(fixture, fixture.targets.get(0));
    }

    /** The value {@code target} currently holds on the server's head. */
    private static String onTheServer(Fixture fixture, Target target) {
        return String.valueOf(fixture.session.client().checkout(fixture.projectId, Branch.DEFAULT).project()
                .element(target.id()).getAttribute(target.attribute()));
    }

    /** The value {@code target} holds in the workbench's own open copy. */
    private static String inMyWorkspace(Fixture fixture, Target target) {
        return onItsModelThread(fixture.workspace.project(fixture.projectId).orElseThrow().open(),
                project -> String.valueOf(project.element(target.id()).getAttribute(target.attribute())));
    }

    /** Select the project, fire Sync async (it is modal), and accept the Sync dialog with {@code message}. */
    private void openTheSyncDialogAndAccept(Fixture fixture, String message) {
        SWTBotView explorer = bot.viewById(MODEL_EXPLORER_ID);
        SWTBotTree tree = showViewTree(MODEL_EXPLORER_ID);
        explorer.show();
        projectRow(tree, fixture.projectId).select();
        // Async, because the handler opens a modal dialog and does not return until it closes — a synchronous
        // execute would park the thread that has to click it.
        UIThreadRunnable.asyncExec((VoidResult) () -> executeCommand(SYNC_COMMAND));

        SWTBotShell dialog = bot.shell("Sync Changes");
        dialog.activate();
        onUiThread((VoidResult) () -> setMultiLineText(Display.getCurrent().getActiveShell(), message));
        dialog.bot().button("OK").click();
    }

    /** An element id with a string attribute, and the value it currently holds (an operation's {@code oldValue}). */
    private record Target(ModelElementId id, String attribute, Object current) {
        AttributeOperation toOperation(String value) {
            return new AttributeOperation(id, attribute, current, value);
        }
    }

    /**
     * {@code wanted} targets on {@code wanted} <b>different</b> elements, read from the project rather than
     * hard-coded.
     *
     * <p>The provisioned model's XMI ids ({@code lib}, {@code w1}, {@code bk1}) and its feature names are the
     * mapper's business, not this test's: naming them here would make this test fail for a change in
     * {@code EmfModelMapper} while reporting a Sync defect. One target per element, never two attributes of the
     * same one, because the {@code ConflictSurface} pairs by element <em>and</em> feature and two features of one
     * element would be two rows for reasons this test is not trying to assert.
     */
    private static List<Target> stringAttributes(Project project, int wanted) {
        List<Target> found = new ArrayList<>();
        for (ModelElementId id : project.elementIds()) {
            for (Map.Entry<String, Object> attribute : project.element(id).attributes().entrySet()) {
                if (attribute.getValue() instanceof String) {
                    found.add(new Target(id, attribute.getKey(), attribute.getValue()));
                    break;
                }
            }
            if (found.size() == wanted) {
                return found;
            }
        }
        throw new AssertionError("the provisioned model needs " + wanted + " elements with a string attribute; "
                + "found " + found.size());
    }

    /**
     * The wizard page's own message line, read off the shell rather than through a finder.
     *
     * <p>{@code WizardPage.setMessage} lands in the dialog's title area, whose widget type has changed between
     * JFace versions ({@code CLabel} then {@code Text}), so a finder keyed to one of them would break on a
     * platform bump and look like a page defect. Walking the shell and collecting every text-bearing widget is
     * version-proof and costs a few microseconds on a dialog this small.
     */
    private static String pageMessage(SWTBotShell wizard) {
        return onUiThread((Result<String>) () -> {
            StringBuilder all = new StringBuilder();
            collectText(wizard.widget, all);
            return all.toString();
        });
    }

    private static void collectText(Control control, StringBuilder into) {
        if (control instanceof Label label) {
            into.append(label.getText()).append('\n');
        } else if (control instanceof CLabel cLabel) {
            into.append(cLabel.getText() == null ? "" : cLabel.getText()).append('\n');
        } else if (control instanceof Text text) {
            into.append(text.getText()).append('\n');
        }
        if (control instanceof Composite composite) {
            for (Control child : composite.getChildren()) {
                collectText(child, into);
            }
        }
    }

    private static void executeCommand(String commandId) {
        try {
            PlatformUI.getWorkbench().getService(org.eclipse.ui.handlers.IHandlerService.class)
                    .executeCommand(commandId, null);
        } catch (Exception failed) {
            throw new RuntimeException("could not execute " + commandId, failed);
        }
    }

    private SWTBotTreeItem projectRow(SWTBotTree tree, String projectId) {
        for (SWTBotTreeItem project : tree.getAllItems()) {
            if (project.getText().contains(projectId)) {
                return project;
            }
        }
        throw new AssertionError("project row for " + projectId + " not found in the Model Explorer");
    }

    /** The message field is the multi-line one; the dialog also carries a single-line filter box. */
    private static boolean setMultiLineText(Control control, String value) {
        if (control instanceof Text text && (text.getStyle() & SWT.MULTI) != 0) {
            text.setText(value);
            return true;
        }
        if (control instanceof Composite composite) {
            for (Control child : composite.getChildren()) {
                if (setMultiLineText(child, value)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static DefaultCondition until(java.util.function.BooleanSupplier test, String failure) {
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
}
