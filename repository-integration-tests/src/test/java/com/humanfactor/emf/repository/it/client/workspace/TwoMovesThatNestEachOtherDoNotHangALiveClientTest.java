package com.humanfactor.emf.repository.it.client.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.api.CheckoutResult;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.client.SyncResults.CommitResult;
import com.humanfactor.emf.repository.client.SyncResults.UpdateResult;
import com.humanfactor.emf.repository.client.SynchronizationController;
import com.humanfactor.emf.repository.clientkit.emf.EmfModelMapper;
import com.humanfactor.emf.repository.clientkit.emf.NotificationChangeRecorder;
import com.humanfactor.emf.repository.clientkit.emf.StructuredEmfProject;
import com.humanfactor.emf.repository.drift.ProjectDigest;
import com.humanfactor.emf.repository.merge.PreferLocalPolicy;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.ReparentOperation;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;
import org.eclipse.emf.common.util.EList;
import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.eclipse.emf.ecore.xmi.XMIResource;
import org.junit.jupiter.api.Test;

/**
 * <b>Two users each moving an item under the other's does not hang a live client</b> — whether the live client is
 * the one merging, or receives a head that another client merged.
 *
 * <h2>The shape</h2>
 * One user moves {@code i1} under {@code i2} and commits. The other, not yet updated, moves {@code i2} under {@code i1}.
 * Each move is legal on the state its user saw; together they nest each item inside the other. The design accepts that
 * at a merged head on the neutral model, which can hold a cycle (design ledger, 2026-09-17). A live EMF model cannot,
 * and before this fix it did not get the chance to say so: EMF does not refuse the move, and the notification recorder
 * walked the new subtree round the cycle until the heap was gone — under a second on 256 MB (design ledger,
 * 2026-12-09). Found by {@link ALiveJournaledReplicaReopensAsItWasTest}.
 *
 * <h2>What is asserted</h2>
 * <ol>
 *   <li><b>A live client merging</b> is asked which of the two moves stands. Keeping its own puts the other item back where it
 *       was, so its commit nests one item under the other, not each under each.</li>
 *   <li><b>A live client receiving a cycle</b> that two neutral clients composed at head finishes its update and can
 *       still commit. What its model shows of the two items is not asserted, because it cannot match head: a live
 *       model cannot hold the cycle head holds. That is the residual gap this fix leaves, and the ledger records it.</li>
 * </ol>
 */
class TwoMovesThatNestEachOtherDoNotHangALiveClientTest {

    private static final LogMessage LOG = new LogMessage("test", Instant.EPOCH, "edit");
    private static final String PROJECT = "nesting";
    private static final Duration NO_HANG = Duration.ofSeconds(60);
    private static final ModelElementId LIB = ModelElementId.fromString("lib");
    private static final ModelElementId I1 = ModelElementId.fromString("i1");
    private static final ModelElementId I2 = ModelElementId.fromString("i2");

    private static final EPackage PKG;
    private static final EClass LIBRARY;
    private static final EClass ITEM;
    private static final EAttribute TITLE;
    private static final EReference ITEMS;
    private static final EReference CHILDREN;

    static {
        EcoreFactory f = EcoreFactory.eINSTANCE;
        PKG = f.createEPackage();
        PKG.setName("nest");
        PKG.setNsURI("http://example.org/nesting");
        PKG.setNsPrefix("nest");
        ITEM = f.createEClass();
        ITEM.setName("Item");
        LIBRARY = f.createEClass();
        LIBRARY.setName("Library");
        PKG.getEClassifiers().addAll(List.of(ITEM, LIBRARY));
        TITLE = f.createEAttribute();
        TITLE.setName("title");
        TITLE.setEType(EcorePackage.Literals.ESTRING);
        CHILDREN = containment(f, "children", ITEM);
        ITEM.getEStructuralFeatures().addAll(List.of(TITLE, CHILDREN));
        ITEMS = containment(f, "items", ITEM);
        LIBRARY.getEStructuralFeatures().add(ITEMS);
    }

    private static EReference containment(EcoreFactory f, String name, EClass type) {
        EReference r = f.createEReference();
        r.setName(name);
        r.setEType(type);
        r.setUpperBound(-1);
        r.setContainment(true);
        return r;
    }

    @Test
    void aLiveClientMergingKeepsOneOfTheMovesThatNestItemsInEachOther() {
        RepositoryService service = new RepositoryService(new InMemoryPersistenceProvider());
        service.share(PROJECT, seed(), LOG);
        LiveUser first = new LiveUser(service);
        LiveUser second = new LiveUser(service);

        first.move("i1", "i2");
        assertEquals(CommitResult.Status.COMMITTED, first.controller.commit(LOG).status());
        second.move("i2", "i1");
        assertEquals(CommitResult.Status.REJECTED, second.controller.commit(LOG).status(), "refused as stale");

        UpdateResult merged = assertTimeoutPreemptively(NO_HANG,
                () -> second.suspended(() -> second.controller.update(new PreferLocalPolicy())),
                "the merge hung re-applying the move that nests the items");
        assertEquals(UpdateResult.Status.MERGED, merged.status());
        assertEquals(CommitResult.Status.COMMITTED, second.controller.commit(LOG).status());

        Project head = service.checkout(PROJECT).project();
        assertEquals(List.of(I2), head.element(I1).references("children"), "mine was preferred, so my move stands");
        assertEquals(List.of(), head.element(I2).references("children"), "and the one that would nest it back does not");
        assertTrue(head.element(LIB).references("items").contains(I1), "that item is back where it was");
        Project mine = second.space.project().copy();
        assertTrue(head.equals(mine), "the merging client's model is not head's:\n  "
                + String.join("\n  ", ProjectDigest.differences(head, mine, 6)));
    }

    @Test
    void aLiveClientReceivingANestingAnotherClientMergedDoesNotHang() {
        RepositoryService service = new RepositoryService(new InMemoryPersistenceProvider());
        service.share(PROJECT, seed(), LOG);
        LiveUser live = new LiveUser(service);
        NeutralUser first = new NeutralUser(service);
        NeutralUser second = new NeutralUser(service);

        // Two neutral clients compose the nesting at head, as the design allows on the neutral model.
        first.move(I1, I2);
        assertEquals(CommitResult.Status.COMMITTED, first.controller.commit(LOG).status());
        second.move(I2, I1);
        assertEquals(CommitResult.Status.REJECTED, second.controller.commit(LOG).status());
        second.controller.update(new PreferLocalPolicy());
        assertEquals(CommitResult.Status.COMMITTED, second.controller.commit(LOG).status());
        Project head = service.checkout(PROJECT).project();
        assertEquals(List.of(I1), head.element(I2).references("children"), "precondition: head nests i1 under i2");
        assertEquals(List.of(I2), head.element(I1).references("children"), "precondition: and i2 under i1");

        UpdateResult received = assertTimeoutPreemptively(NO_HANG,
                () -> live.suspended(live.controller::update), "the live client hung applying a nesting");
        assertEquals(UpdateResult.Status.UPDATED, received.status());
        live.library.getEObject("i0").eSet(TITLE, "still working"); // an ordinary edit, outside the nesting
        assertEquals(CommitResult.Status.COMMITTED, live.controller.commit(LOG).status(),
                "the live client can still commit after receiving the nesting");
        assertEquals("still working", service.checkout(PROJECT).project().element(ModelElementId.fromString("i0"))
                .getAttribute("title"), "and its edit reached the server");
    }

    /** A workbench-like user: a live structured project recorded by notification. */
    private static final class LiveUser {
        final ProjectSpace space;
        final XMIResource library;
        final NotificationChangeRecorder recorder;
        final SynchronizationController controller;

        LiveUser(RepositoryService service) {
            CheckoutResult checkout = service.checkout(PROJECT);
            StructuredEmfProject project = StructuredEmfProject.of(checkout.project(), List.of(PKG));
            space = new ProjectSpace(PROJECT, project, checkout.version());
            library = project.resourceFor(PKG);
            recorder = new NotificationChangeRecorder(library);
            recorder.install(() -> space);
            controller = new SynchronizationController(service, space);
        }

        @SuppressWarnings("unchecked")
        void move(String item, String under) {
            ((EList<EObject>) library.getEObject(under).eGet(CHILDREN)).add(library.getEObject(item));
        }

        <T> T suspended(Supplier<T> sync) {
            recorder.suspend();
            try {
                return sync.get();
            } finally {
                recorder.resume();
            }
        }
    }

    /** A browser- or CLI-like user: a neutral project, its moves recorded as the operations themselves. */
    private static final class NeutralUser {
        final ProjectSpace space;
        final SynchronizationController controller;

        NeutralUser(RepositoryService service) {
            CheckoutResult checkout = service.checkout(PROJECT);
            space = new ProjectSpace(PROJECT, checkout.project(), checkout.version());
            controller = new SynchronizationController(service, space);
        }

        void move(ModelElementId item, ModelElementId under) {
            Project p = space.project();
            AbstractOperation op = new ReparentOperation(item, LIB, "items",
                    p.element(LIB).references("items").indexOf(item), under, "children",
                    p.element(under).references("children").size());
            op.apply(p);
            space.record(op);
        }
    }

    /** A library holding three items side by side. */
    @SuppressWarnings("unchecked")
    private static Project seed() {
        EmfModelMapper mapper = new EmfModelMapper();
        XMIResource resource = (XMIResource) mapper.newResourceSet(PKG).createResource(URI.createURI("seed.xmi"));
        EObject lib = EcoreUtil.create(LIBRARY);
        resource.setID(lib, LIB.toString());
        resource.getContents().add(lib);
        for (String id : List.of("i0", "i1", "i2")) {
            EObject item = EcoreUtil.create(ITEM);
            resource.setID(item, id);
            item.eSet(TITLE, id);
            ((EList<EObject>) lib.eGet(ITEMS)).add(item);
        }
        return mapper.toStructuredProject(resource, "Library", PKG.getNsURI());
    }
}
