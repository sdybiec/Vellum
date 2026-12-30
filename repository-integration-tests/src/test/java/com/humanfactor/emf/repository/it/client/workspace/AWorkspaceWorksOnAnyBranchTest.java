package com.humanfactor.emf.repository.it.client.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.cli.InProcessServerConnection;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.client.workspace.ServerConnection;
import com.humanfactor.emf.repository.clientkit.emf.EmfConflict;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspace;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspaceProject;
import com.humanfactor.emf.repository.clientkit.emf.workspace.KeptCopies;
import com.humanfactor.emf.repository.clientkit.emf.workspace.KeptCopy;
import com.humanfactor.emf.repository.clientkit.emf.workspace.Resumed;
import com.humanfactor.emf.repository.merge.AbortOnHardConflictPolicy;
import com.humanfactor.emf.repository.merge.HeadlessMergePolicy;
import com.humanfactor.emf.repository.merge.MergeChoice;
import com.humanfactor.emf.repository.merge.MergeResult;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.security.AclAuthorizationStrategy;
import com.humanfactor.emf.repository.security.InMemoryAuthenticationStrategy;
import com.humanfactor.emf.repository.security.SessionManager;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.SecuredRepositoryService;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.transport.VersionSummary;
import com.humanfactor.emf.repository.transport.http.client.RepositoryHttpClient;
import com.humanfactor.emf.repository.transport.http.server.RepositoryHttpServer;
import com.humanfactor.emf.repository.version.VersionId;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link EmfWorkspace#onBranch} and {@link EmfWorkspaceProject#mergeBranch}: a handle on any branch, and a merge that is
 * looked at before it is committed.
 */
class AWorkspaceWorksOnAnyBranchTest {

    private static final String PROJECT = "staff";
    private static final EPackage PKG = metamodel();
    private static final HeadlessMergePolicy MINE = decision -> MergeChoice.ACCEPT_LOCAL;
    private static final HeadlessMergePolicy THEIRS = decision -> MergeChoice.ACCEPT_INCOMING;
    private static final HeadlessMergePolicy ASK = new AbortOnHardConflictPolicy();

    private RepositoryService service;
    private ServerConnection connection;
    private EmfWorkspace workspace;
    private EmfWorkspaceProject trunk;
    private EmfWorkspaceProject draft;

    @BeforeEach void setUp() {
        service = new RepositoryService(new InMemoryPersistenceProvider());
        use(InProcessServerConnection.of(service));
    }

    private void use(ServerConnection connection) {
        this.connection = connection;
        workspace = EmfWorkspace.of(connection, "ada", Clock.systemUTC()).declaring(PKG.getNsURI());
        trunk = workspace.share(PROJECT, seed(), PKG, "seed");
        workspace.createBranch(PROJECT, "draft", trunk.baseVersion());
        draft = workspace.onBranch("draft").checkout(PROJECT, PKG);
    }

    // ---- branches --------------------------------------------------------------------------------------------------------

    @Test void eachBranchHasItsOwnCommitsAndUpdates() {
        assertEquals(List.of("trunk", "draft"), workspace.branches(PROJECT));
        assertEquals("draft", draft.branch());
        assertEquals("trunk", trunk.branch());
        name(draft, "p0", "Eve");
        draft.push("draft only");
        trunk.sync("nothing");
        assertEquals("p0", nameOf(trunk, "p0"));
        EmfWorkspaceProject other = workspace.onBranch("draft").checkout(PROJECT, PKG);
        assertEquals("Eve", nameOf(other, "p0"));
        name(draft, "p1", "Eva");
        draft.push("more");
        other.update();
        assertEquals("Eva", nameOf(other, "p1"));
    }

    @Test void aProjectIsCreatedOnTheDefaultBranchOnly() {
        EmfWorkspace onDraft = workspace.onBranch("draft");
        assertThrows(IllegalStateException.class, () -> onDraft.share("p2", seed(), PKG, "seed"));
        assertThrows(IllegalStateException.class, () -> onDraft.createLocal("p3", seed(), PKG));
    }

    @Test void aBranchThatDoesNotExistCannotBeOpenedOrMerged() {
        assertThrows(RuntimeException.class, () -> workspace.onBranch("none").checkout(PROJECT, PKG));
        assertThrows(RuntimeException.class, () -> trunk.mergeBranch("none", MINE));
        assertThrows(IllegalArgumentException.class, () -> trunk.mergeBranch("trunk", MINE));
        assertFalse(trunk.dirty());
    }

    // ---- merging ---------------------------------------------------------------------------------------------------------

    @Test void aMergeIsLookedAtBeforeItIsCommitted() {
        aMergeIsLookedAt();
    }

    @Test void andOverHttp() {
        overHttp(this::aMergeIsLookedAt);
    }

    private void overHttp(Runnable test) {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy().addUser("ada", "pw");
        SessionManager sessions = new SessionManager(users);
        RepositoryHttpServer server = new RepositoryHttpServer(new SecuredRepositoryService(
                new RepositoryService(new InMemoryPersistenceProvider()), sessions, new AclAuthorizationStrategy()),
                sessions, 0).start();
        try {
            RepositoryHttpClient client = new RepositoryHttpClient(URI.create("http://localhost:" + server.port()),
                    HttpClient.newHttpClient());
            client.login("ada", "pw");
            use(ServerConnection.http(client));
            test.run();
        } finally {
            server.stop();
        }
    }

    private void aMergeIsLookedAt() {
        name(draft, "p0", "Eve");
        hire(draft, "p2", "Hal");
        VersionId merged = draft.push("draft");
        name(trunk, "p1", "Tom");
        VersionId before = trunk.push("trunk");

        MergeResult result = trunk.mergeBranch("draft", ASK).orElseThrow();
        assertTrue(result.isMerged());
        assertEquals("Eve", nameOf(trunk, "p0"));
        assertEquals("Tom", nameOf(trunk, "p1"));
        assertEquals("Hal", nameOf(trunk, "p2"));
        assertEquals(before, trunk.baseVersion(), "nothing is committed");
        assertEquals(before, last("trunk").id());
        assertEquals(merged, trunk.mergedFrom());
        assertTrue(trunk.dirty());

        name(trunk, "p2", "Hans");
        trunk.push("merge draft");
        assertEquals(merged, last("trunk").mergedFrom());
        assertNull(trunk.mergedFrom());
        assertFalse(trunk.dirty());
        EmfWorkspaceProject fresh = workspace.checkout(PROJECT, PKG);
        assertEquals(List.of("Eve", "Tom", "Hans"), names(fresh));
        assertEquals(names(fresh), names(trunk));
    }

    @Test void aMergeCanBeDiscarded() {
        name(draft, "p0", "Eve");
        draft.push("draft");
        trunk.mergeBranch("draft", ASK);
        trunk.revert();
        assertEquals("p0", nameOf(trunk, "p0"));
        assertNull(trunk.mergedFrom());
        assertFalse(trunk.dirty());
        name(trunk, "p1", "Tom");
        trunk.push("no merge");
        assertNull(last("trunk").mergedFrom());
        assertTrue(trunk.mergeBranch("draft", ASK).isPresent(), "it can be merged later");
        assertEquals("Eve", nameOf(trunk, "p0"));
    }

    /** The second merge starts after the first, so what was settled then is not asked again. */
    @Test void mergingAgainBringsOnlyWhatIsNew() {
        name(draft, "p0", "Eve");
        draft.push("draft");
        name(trunk, "p0", "Tom");
        trunk.push("trunk");
        assertTrue(trunk.mergeBranch("draft", ASK).orElseThrow().isAborted());
        assertEquals("Tom", nameOf(trunk, "p0"));
        assertFalse(trunk.dirty(), "a declined merge leaves nothing");
        trunk.mergeBranch("draft", MINE);
        trunk.push("merge, keeping Tom");
        assertEquals(Optional.empty(), trunk.mergeBranch("draft", ASK), "nothing newer");

        name(draft, "p1", "Eva");
        draft.push("more");
        MergeResult again = trunk.mergeBranch("draft", ASK).orElseThrow();
        assertTrue(again.isMerged());
        assertEquals(1, again.mergedPending().size());
        assertEquals(List.of("Tom", "Eva"), names(trunk));
        trunk.push("merge again");
    }

    /** And in the other direction, where the version they met in is on the other branch's chain of merges only. */
    @Test void mergingBackBringsOnlyWhatIsNew() {
        name(draft, "p0", "Eve");
        draft.push("draft");
        name(trunk, "p0", "Tom");
        hire(trunk, "p2", "Hal");
        trunk.push("trunk");
        trunk.mergeBranch("draft", MINE);
        trunk.push("merge, keeping Tom");

        MergeResult back = draft.mergeBranch("trunk", ASK).orElseThrow();
        assertTrue(back.isMerged(), "Tom was chosen over Eve already: " + back.decisions());
        assertEquals(List.of("Tom", "p1", "Hal"), names(draft));
        draft.push("merge trunk");
        assertEquals(names(trunk), names(draft));
        assertEquals(Optional.empty(), draft.mergeBranch("trunk", ASK));

        name(trunk, "p1", "Tim");
        trunk.push("after");
        name(draft, "p2", "Hans");
        draft.push("after");
        assertTrue(trunk.mergeBranch("draft", ASK).orElseThrow().isMerged());
        assertEquals(List.of("Tom", "Tim", "Hans"), names(trunk));
        trunk.push("and again");
        assertEquals(names(trunk), names(workspace.checkout(PROJECT, PKG)));
    }

    @Test void aConflictNamesThisBranchAsMine() {
        name(draft, "p0", "Eve");
        name(draft, "p1", "Eva");
        draft.push("draft");
        name(trunk, "p0", "Tom");
        trunk.push("trunk");
        name(trunk, "p1", "Tim"); // not committed

        List<EmfConflict> conflicts = trunk.conflictsWith("draft");
        assertEquals(2, conflicts.size());
        EmfConflict first = conflicts.stream().filter(c -> c.element() == person(trunk, "p0")).findFirst().orElseThrow();
        assertEquals("Tom", first.features().get(0).mine());
        assertEquals("Eve", first.features().get(0).theirs());
        assertNull(trunk.mergedFrom(), "asking merges nothing");

        trunk.mergeBranchKeepingTheirs("draft", Set.of(person(trunk, "p1")));
        assertEquals(List.of("Tom", "Eva"), names(trunk));
        trunk.push("merge");
        assertEquals(List.of("Tom", "Eva"), names(workspace.checkout(PROJECT, PKG)));
    }

    @Test void theirSideCanWinEveryConflict() {
        name(draft, "p0", "Eve");
        draft.push("draft");
        name(trunk, "p0", "Tom");
        trunk.push("trunk");
        assertTrue(trunk.mergeBranch("draft", THEIRS).orElseThrow().isMerged());
        assertEquals("Eve", nameOf(trunk, "p0"));
        trunk.push("merge");
        assertEquals("Eve", nameOf(workspace.checkout(PROJECT, PKG), "p0"));
    }

    @Test void twoBranchesThatGiveTheSameKeyAreAskedAbout() {
        name(draft, "p0", "Eve");
        draft.push("draft");
        name(trunk, "p1", "Eve");
        trunk.push("trunk");
        assertEquals(1, trunk.conflictsWith("draft").size());
        assertTrue(trunk.mergeBranch("draft", ASK).orElseThrow().isAborted());
    }

    /** A merge that brings nothing is still committed: the next one is to start after it. */
    @Test void aMergeThatBringsNothingIsRecorded() {
        aMergeBringsNothing();
    }

    @Test void overHttpToo() {
        overHttp(this::aMergeBringsNothing);
    }

    private void aMergeBringsNothing() {
        name(draft, "p0", "Eve");
        draft.push("draft");
        name(trunk, "p0", "Tom");
        trunk.push("trunk");
        MergeResult result = trunk.mergeBranch("draft", MINE).orElseThrow();
        assertTrue(result.mergedPending().isEmpty());
        assertTrue(trunk.dirty());
        trunk.push("declined");
        assertEquals(last("draft").id(), last("trunk").mergedFrom());
        assertEquals("Tom", nameOf(trunk, "p0"));
        assertEquals(Optional.empty(), trunk.mergeBranch("draft", ASK));
    }

    @Test void aMergeSurvivesAnUpdateBeforeItsCommit() {
        name(draft, "p0", "Eve");
        draft.push("draft");
        trunk.mergeBranch("draft", ASK);
        EmfWorkspaceProject bob = workspace.checkout(PROJECT, PKG);
        name(bob, "p1", "Bob");
        bob.push("bob");
        trunk.sync("merge draft", ASK);
        assertEquals(last("draft").id(), last("trunk").mergedFrom());
        assertEquals(List.of("Eve", "Bob"), names(trunk));
        assertEquals(names(trunk), names(workspace.checkout(PROJECT, PKG)));
    }

    /** A version names one merge, so a second branch waits; the same one again brings what is newer. */
    @Test void oneMergeWaitsAtATime() {
        workspace.createBranch(PROJECT, "other", trunk.baseVersion());
        EmfWorkspaceProject other = workspace.onBranch("other").checkout(PROJECT, PKG);
        name(other, "p1", "Oto");
        other.push("other");
        name(draft, "p0", "Eve");
        draft.push("draft");
        trunk.mergeBranch("draft", ASK);
        assertThrows(IllegalStateException.class, () -> trunk.mergeBranch("other", ASK));
        assertEquals("p1", nameOf(trunk, "p1"));

        name(draft, "p0", "Eva");
        VersionId newer = draft.push("more");
        assertTrue(trunk.mergeBranch("draft", ASK).orElseThrow().isMerged());
        assertEquals("Eva", nameOf(trunk, "p0"));
        trunk.push("merge draft");
        assertEquals(newer, last("trunk").mergedFrom());
        trunk.mergeBranch("other", ASK);
        assertEquals("Oto", nameOf(trunk, "p1"));
    }

    // ---- kept copies -----------------------------------------------------------------------------------------------------

    @Test void eachBranchKeepsItsOwnCopy(@TempDir Path dir) {
        KeptCopies copies = KeptCopies.in(dir.resolve("kept"));
        name(trunk, "p0", "Tom");
        trunk.keepWithPending(dir.resolve("trunk.xmi"));
        name(draft, "p0", "Eve");
        KeptCopy kept = draft.keepWithPending(dir.resolve("draft.xmi"));
        assertEquals("draft", kept.branch());
        assertEquals("Eve", nameOf(workspace.onBranch("draft").openKept(PROJECT, PKG, kept), "p0"));
        assertThrows(IllegalArgumentException.class, () -> workspace.openKept(PROJECT, PKG, kept));
        assertFalse(workspace.resume(PROJECT, PKG, kept).fromTheKeptCopy(), "another branch's copy is not this one's");
        assertEquals("p0", nameOf(workspace.resume(PROJECT, PKG, kept).project(), "p0"));

        assertTrue(copies.keep(trunk).isPresent(), "it has uncommitted edits");
        trunk.push("Tom");
        draft.push("Eve");
        assertEquals(Optional.empty(), copies.keep(trunk));
        assertEquals(Optional.empty(), copies.keep(draft));
        assertEquals("trunk", copies.take(PROJECT).orElseThrow().branch());
        assertEquals("draft", copies.take(PROJECT, "draft").orElseThrow().branch());
        assertTrue(copies.take(PROJECT, "Draft").isEmpty());
    }

    /** A merge not committed is work not committed: closing the application must not lose it, or what it merged. */
    @Test void aWaitingMergeIsKeptWithTheCopy(@TempDir Path dir) {
        name(draft, "p0", "Eve");
        VersionId merged = draft.push("draft");
        trunk.mergeBranch("draft", ASK);
        KeptCopy kept = trunk.keepWithPending(dir.resolve("staff.xmi"));
        EmfWorkspaceProject reopened = workspace.openKept(PROJECT, PKG, kept);
        assertEquals("Eve", nameOf(reopened, "p0"));
        assertEquals(merged, reopened.mergedFrom());
        reopened.push("merge draft");
        assertEquals(merged, last("trunk").mergedFrom());
    }

    @Test void soIsOneThatBroughtNothing(@TempDir Path dir) {
        name(draft, "p0", "Eve");
        VersionId merged = draft.push("draft");
        name(trunk, "p0", "Tom");
        trunk.push("trunk");
        trunk.mergeBranch("draft", MINE);
        KeptCopy kept = trunk.keepWithPending(dir.resolve("staff.xmi"));
        Resumed resumed = workspace.resume(PROJECT, PKG, kept);
        assertTrue(resumed.fromTheKeptCopy());
        assertTrue(resumed.project().dirty());
        resumed.project().push("declined");
        assertEquals(merged, last("trunk").mergedFrom());
    }

    /** The log on disk is what a crash leaves: it names the merge in the instant it holds the merge's changes. */
    @Test void aCrashLosesNeitherTheMergeNorItsName(@TempDir Path dir) {
        name(draft, "p0", "Eve");
        VersionId merged = draft.push("draft");
        trunk.space().enableDurability(dir);
        trunk.mergeBranch("draft", ASK);
        trunk.close();
        ProjectSpace recovered = ProjectSpace.recover(dir, seed());
        assertEquals(merged, recovered.mergedFrom());
        assertEquals(1, recovered.pendingOperations().size());
        recovered.revert();
        recovered.close();
        ProjectSpace discarded = ProjectSpace.recover(dir, seed());
        assertNull(discarded.mergedFrom(), "and a discarded one stays discarded");
        discarded.close();
    }

    // ---- harness ---------------------------------------------------------------------------------------------------------

    private VersionSummary last(String branch) {
        List<VersionSummary> history = connection.history(PROJECT, branch);
        return history.get(history.size() - 1);
    }

    private static void name(EmfWorkspaceProject project, String id, String name) {
        project.edit(res -> {
            EObject person = person(project, id);
            person.eSet(person.eClass().getEStructuralFeature("name"), name);
        });
    }

    private static void hire(EmfWorkspaceProject project, String id, String name) {
        project.edit(res -> {
            EObject person = EcoreUtil.create((EClass) PKG.getEClassifier("Person"));
            person.eSet(person.eClass().getEStructuralFeature("name"), name);
            staff(res).add(person);
        });
    }

    @SuppressWarnings("unchecked")
    private static List<EObject> staff(Resource res) {
        EObject dept = res.getEObject("d");
        return (List<EObject>) dept.eGet(dept.eClass().getEStructuralFeature("staff"));
    }

    private static EObject person(EmfWorkspaceProject project, String id) {
        return id.equals("p2") ? staff(project.resource()).get(2) : project.resource().getEObject(id);
    }

    private static Object nameOf(EmfWorkspaceProject project, String id) {
        EObject person = person(project, id);
        return person.eGet(person.eClass().getEStructuralFeature("name"));
    }

    private static List<Object> names(EmfWorkspaceProject project) {
        return staff(project.resource()).stream()
                .map(p -> p.eGet(p.eClass().getEStructuralFeature("name"))).toList();
    }

    private static InMemoryProject seed() {
        InMemoryProject p = new InMemoryProject();
        ModelElementId dept = ModelElementId.fromString("d");
        p.addElement(ModelElement.create(dept, "Dept"));
        for (String id : List.of("p0", "p1")) {
            ModelElement element = ModelElement.create(ModelElementId.fromString(id), "Person");
            element.setAttribute("name", id);
            p.addElement(element);
            p.element(dept).references("staff").add(element.id());
        }
        return p;
    }

    private static EPackage metamodel() {
        EcoreFactory f = EcoreFactory.eINSTANCE;
        EPackage pkg = f.createEPackage();
        pkg.setName("staff");
        pkg.setNsURI("http://example.org/staff-on-branches");
        pkg.setNsPrefix("staff");
        EClass person = f.createEClass();
        person.setName("Person");
        EAttribute name = f.createEAttribute();
        name.setName("name");
        name.setEType(EcorePackage.Literals.ESTRING);
        person.getEStructuralFeatures().add(name);
        EClass dept = f.createEClass();
        dept.setName("Dept");
        EReference staff = f.createEReference();
        staff.setName("staff");
        staff.setEType(person);
        staff.setContainment(true);
        staff.setUpperBound(-1);
        staff.getEKeys().add(name);
        dept.getEStructuralFeatures().add(staff);
        pkg.getEClassifiers().addAll(List.of(dept, person));
        return pkg;
    }
}
