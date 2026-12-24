package com.humanfactor.emf.repository.it.client.workspace;

import com.humanfactor.emf.repository.client.AlwaysConflictDetection;
import com.humanfactor.emf.repository.client.ConflictDetection;
import com.humanfactor.emf.repository.client.FineGrainedConflictDetection;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.client.SynchronizationController;
import com.humanfactor.emf.repository.client.SyncResults.UpdateResult;
import com.humanfactor.emf.repository.cli.InProcessServerConnection;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.clientkit.emf.EmfConflict;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspace;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspaceProject;
import com.humanfactor.emf.repository.clientkit.emf.workspace.KeptCopy;
import com.humanfactor.emf.repository.clientkit.emf.workspace.Resumed;
import com.humanfactor.emf.repository.clientkit.sync.ControllerSyncGateway;
import com.humanfactor.emf.repository.conflict.Reservation;
import com.humanfactor.emf.repository.conflict.ReservationContributor;
import com.humanfactor.emf.repository.conflict.Severity;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfPushConflictException;
import com.humanfactor.emf.repository.merge.AbortOnHardConflictPolicy;
import com.humanfactor.emf.repository.merge.PreferIncomingPolicy;
import com.humanfactor.emf.repository.merge.PreferLocalPolicy;
import com.humanfactor.emf.repository.model.InMemoryModelElement;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link EmfWorkspace#reserving}: an application's own conflict rules, through every sync verb of a handle against a
 * real server. The rule here pairs edits the built-in detection never would, because they touch different elements:
 * only one of the documents may be published at a time.
 */
class AWorkspacesOwnConflictRulesReachEverySyncTest {

    private static final String PROJECT = "docs";

    // docs:start reserving
    /** One slot for the whole project: publishing any document claims it. */
    private record Publishing(ModelElementId document) implements Reservation {
        @Override public Severity conflictsWith(Reservation other) {
            return other instanceof Publishing p && !p.document.equals(document) ? Severity.HARD : Severity.NONE;
        }

        @Override public List<Object> keys() {
            return List.of("publishing");
        }
    }

    private static final ReservationContributor ONE_PUBLISHED = (operations, claims) -> {
        for (AbstractOperation op : operations) {
            if (op instanceof AttributeOperation a && a.featureName().equals("status")
                    && "published".equals(a.newValue())) {
                claims.add(new Publishing(a.modelElementId()));
            }
        }
    };
    // docs:end reserving

    private EPackage metamodel;
    private RepositoryService service;
    private EmfWorkspaceProject ada;

    @BeforeEach void setUp() {
        metamodel = metamodel();
        service = new RepositoryService(new InMemoryPersistenceProvider());
        ada = workspace("ada").share(PROJECT, seed(), metamodel, "seed");
    }

    @Test void withoutTheRuleBothPublish() {
        EmfWorkspaceProject bob = workspace("bob").checkout(PROJECT, metamodel);
        publish(ada, "d0");
        ada.push("ada publishes d0");
        publish(bob, "d1");
        bob.push("bob publishes d1");
        assertEquals("published", status(bob, "d0"));
        assertEquals("published", status(bob, "d1"));
    }

    @Test void theRuleStopsAPushAndIsListedWithoutChangingAnything() {
        EmfWorkspaceProject bob = workspace("bob").reserving(ONE_PUBLISHED).checkout(PROJECT, metamodel);
        publish(ada, "d0");
        ada.push("ada publishes d0");
        publish(bob, "d1");

        List<EmfConflict> conflicts = bob.conflicts();
        assertEquals(1, conflicts.size(), conflicts::toString);
        assertEquals(bob.eObject("d1"), conflicts.get(0).element());
        assertTrue(conflicts.get(0).features().isEmpty(), "the two sides wrote no feature in common");

        assertEquals(UpdateResult.Status.CONFLICT, bob.update().status());
        assertThrows(EmfPushConflictException.class, () -> bob.push("bob publishes d1"));
        assertTrue(bob.dirty(), "bob's edit is still his to decide about");
        assertEquals("draft", status(bob, "d0"), "nothing was applied");
    }

    @Test void theChoiceDecidesWhichPublishStands() {
        EmfWorkspaceProject bob = workspace("bob").reserving(ONE_PUBLISHED).checkout(PROJECT, metamodel);
        EmfWorkspaceProject eve = workspace("eve").reserving(ONE_PUBLISHED).checkout(PROJECT, metamodel);
        publish(ada, "d0");
        ada.push("ada publishes d0");

        publish(bob, "d1");
        assertTrue(bob.resolve(new PreferIncomingPolicy()).isMerged());
        assertFalse(bob.dirty(), "keeping theirs drops the edit that conflicts");
        assertEquals("draft", status(bob, "d1"));

        // Keeping mine puts the edit back on top of the head. It does not undo theirs: the two are on different
        // elements, and a rule says that they conflict, not what the model should become.
        publish(eve, "d1");
        assertTrue(eve.resolve(new PreferLocalPolicy()).isMerged());
        assertEquals("published", status(eve, "d1"));
        assertEquals("published", status(eve, "d0"));
    }

    @Test void editsTheRuleIsSilentAboutStillMerge() {
        EmfWorkspaceProject bob = workspace("bob").reserving(ONE_PUBLISHED).checkout(PROJECT, metamodel);
        publish(ada, "d0");
        ada.push("ada publishes d0");
        bob.edit(res -> res.getEObject("d1").eSet(feature("title"), "Renamed"));
        assertTrue(bob.conflicts().isEmpty());
        bob.push("bob renames d1");
        assertEquals("published", status(bob, "d0"));
    }

    /** The other builder steps keep the rules, in either order, and a shared or local project's handle has them. */
    @Test void everyWayToAHandleCarriesTheRules(@TempDir Path dir) {
        KeptCopy kept = workspace("r").checkout(PROJECT, metamodel).keep(dir.resolve("docs.xmi"));
        Resumed resumed = workspace("r").reserving(ONE_PUBLISHED).resume(PROJECT, metamodel, kept);
        assertTrue(resumed.fromTheKeptCopy(), () -> "fell back: " + resumed.fullCheckoutBecause());
        EmfWorkspaceProject bob = workspace("bob").reserving(ONE_PUBLISHED).reportingTo(null).stoppableBy(null)
                .recordedBy(EmfWorkspace.NOTIFICATION_RECORDING).checkout(PROJECT, metamodel);
        publish(ada, "d0");
        ada.push("ada publishes d0");
        publish(bob, "d1");
        assertEquals(1, bob.conflicts().size());
        publish(resumed.project(), "d1");
        assertEquals(1, resumed.project().conflicts().size(), "resumed");

        EmfWorkspaceProject shared = workspace("s").reserving(ONE_PUBLISHED).share("p2", seed(), metamodel, "seed");
        assertConflictsWithAPeer(shared, "p2");
        EmfWorkspaceProject local = workspace("l").reserving(ONE_PUBLISHED).createLocal("p3", seed(), metamodel);
        local.share("publish");
        assertConflictsWithAPeer(local, "p3");
    }

    /** Whatever the update gate knows, an update a rule objects to is a conflict with nothing applied. */
    @Test void anUpdateStopsForARuleItsGateDoesNotKnow() {
        var conn = InProcessServerConnection.of(service);
        VersionId base = ada.baseVersion();
        publish(ada, "d0");
        ada.push("ada publishes d0");
        for (ConflictDetection gate : List.of(new FineGrainedConflictDetection(), new AlwaysConflictDetection())) {
            ProjectSpace space = new ProjectSpace(PROJECT, seed(), base);
            publishIn(space, "d1");
            SynchronizationController ruled = new SynchronizationController(conn.endpoint(), space, Branch.DEFAULT,
                    gate, "c").withReservations(ONE_PUBLISHED);
            assertEquals(UpdateResult.Status.CONFLICT, ruled.update().status(), gate.getClass().getSimpleName());
            assertEquals(base, space.baseVersion());
            assertEquals("draft", space.project().element(ModelElementId.fromString("d0")).getAttribute("status"));
            assertTrue(space.hasPendingOperations());
        }
    }

    /** The opposites overlay rebuilds the merge's detector, and keeps the rules added before it. */
    @Test void theOppositesOverlayKeepsRulesAddedBeforeIt() {
        ProjectSpace space = new ProjectSpace(PROJECT, seed(), ada.baseVersion());
        SynchronizationController ruled =
                new SynchronizationController(InProcessServerConnection.of(service).endpoint(), space)
                        .withReservations(ONE_PUBLISHED).withMergeOpposites(Set.of("author"));
        publish(ada, "d0");
        ada.push("ada publishes d0");
        publishIn(space, "d1");
        assertFalse(ruled.resolve(new AbortOnHardConflictPolicy()).isMerged());
    }

    /** The client kit's gateway: its inbox and its syncs, whichever order it is configured in. */
    @Test void aGatewaysInboxAndItsSyncAgree() {
        var conn = InProcessServerConnection.of(service);
        ProjectSpace space = new ProjectSpace(PROJECT, seed(), ada.baseVersion());
        ControllerSyncGateway gateway = new ControllerSyncGateway(conn.endpoint(), space, (project, branch) -> List.of())
                .withReservations(ONE_PUBLISHED).withContainment(null);
        publish(ada, "d0");
        ada.push("ada publishes d0");
        publishIn(space, "d1");
        assertEquals(1, gateway.conflicts().decisions().size());
        assertFalse(gateway.sync(new LogMessage("c", Instant.EPOCH, "publish d1")).isCommitted());
    }

    private static void publishIn(ProjectSpace space, String id) {
        AttributeOperation edit = new AttributeOperation(ModelElementId.fromString(id), "status", "draft", "published");
        edit.apply(space.project());
        space.record(edit);
    }

    private void assertConflictsWithAPeer(EmfWorkspaceProject handle, String project) {
        EmfWorkspaceProject peer = workspace("peer").checkout(project, metamodel);
        publish(peer, "d0");
        peer.push("peer publishes d0");
        publish(handle, "d1");
        assertEquals(1, handle.conflicts().size(), project);
    }

    private EmfWorkspace workspace(String clientId) {
        return EmfWorkspace.of(InProcessServerConnection.of(service), clientId, Clock.systemUTC());
    }

    private void publish(EmfWorkspaceProject p, String id) {
        p.edit(res -> res.getEObject(id).eSet(feature("status"), "published"));
    }

    private Object status(EmfWorkspaceProject p, String id) {
        return p.eObject(id).eGet(feature("status"));
    }

    private EStructuralFeature feature(String name) {
        return ((EClass) metamodel.getEClassifier("Document")).getEStructuralFeature(name);
    }

    private static EPackage metamodel() {
        EcoreFactory f = EcoreFactory.eINSTANCE;
        EPackage docs = f.createEPackage();
        docs.setName("docs");
        docs.setNsURI("http://example.org/docs");
        docs.setNsPrefix("docs");
        EClass document = f.createEClass();
        document.setName("Document");
        for (String name : List.of("title", "status")) {
            EAttribute attribute = f.createEAttribute();
            attribute.setName(name);
            attribute.setEType(EcorePackage.Literals.ESTRING);
            document.getEStructuralFeatures().add(attribute);
        }
        docs.getEClassifiers().add(document);
        return docs;
    }

    private static InMemoryProject seed() {
        InMemoryProject p = new InMemoryProject();
        for (String id : List.of("d0", "d1")) {
            InMemoryModelElement element = new InMemoryModelElement(ModelElementId.fromString(id), "Document");
            element.setAttribute("title", id);
            element.setAttribute("status", "draft");
            p.addElement(element);
        }
        return p;
    }
}
