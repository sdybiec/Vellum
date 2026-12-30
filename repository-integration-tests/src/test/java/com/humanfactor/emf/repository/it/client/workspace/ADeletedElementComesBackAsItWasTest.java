package com.humanfactor.emf.repository.it.client.workspace;

import com.humanfactor.emf.repository.cli.InProcessServerConnection;
import com.humanfactor.emf.repository.clientkit.emf.CommandStackChangeRecorder;
import com.humanfactor.emf.repository.clientkit.emf.VellumCommandStack;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspace;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspaceProject;
import com.humanfactor.emf.repository.merge.HeadlessMergePolicy;
import com.humanfactor.emf.repository.merge.MergeChoice;
import com.humanfactor.emf.repository.model.InMemoryModelElement;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.transport.WireCodec;

import org.eclipse.emf.common.command.AbstractCommand;
import org.eclipse.emf.common.util.EList;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.eclipse.emf.ecore.change.ChangeDescription;
import org.eclipse.emf.ecore.change.util.ChangeRecorder;
import org.eclipse.emf.ecore.resource.Resource;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A merge that rejects a delete brings the element back, and a user can paste what they cut. Either way there is one
 * object for one element: EMF's plain remove leaves references to the object it removed, so a second one for the same
 * id put that id into a list twice, and the clients then differed or the update failed.
 *
 * <p>The random case found these. One it can still reach, about once in 20,000 sessions and in none of its seeds, is in
 * {@code docs/design/several-models-in-a-live-workspace.md}: a delete replayed ahead of the removal from its list.
 */
class ADeletedElementComesBackAsItWasTest {

    private static final String PROJECT = "library";

    private final EPackage metamodel = buildMetamodel();
    private final RepositoryService service = new RepositoryService(new InMemoryPersistenceProvider());
    private final Map<Resource, VellumCommandStack> stacks = new HashMap<>();
    private final Map<EmfWorkspaceProject, List<EObject>> cut = new HashMap<>();
    private MergeChoice choice = MergeChoice.ACCEPT_INCOMING;
    private UpdateWatch watch = (service, client, at, policy, update) -> update.accept(policy);
    private EmfWorkspaceProject ada;
    private EmfWorkspaceProject ben;

    @Test void aRejectedDeleteBringsBackTheObjectItsReferrersHold() {
        open();
        EObject music = book(ben, "music");
        EObject painting = book(ben, "painting");
        run(ada, () -> cites(book(ada, "music")).add(book(ada, "painting")));
        sync("a link");

        run(ada, () -> many(shelf(ada, "painting"), "books").add(book(ada, "music")));
        run(ben, () -> many(shelf(ben, "music"), "books").remove(music));
        sync("Ada's move is kept, Ben's delete is not");

        assertSame(music, book(ben, "music"));
        assertEquals(List.of(music), many(painting, "citedBy"));
    }

    @Test void whatWasCutCanBePastedAfterAnotherUserKeptIt() {
        open();
        EObject music = book(ben, "music");
        run(ada, () -> set(book(ada, "music"), "title", "kept"));
        run(ben, () -> many(shelf(ben, "music"), "books").remove(music));
        sync("Ada's edit is kept");

        assertEquals("kept", get(music, "title"));
        run(ben, () -> many(shelf(ben, "painting"), "books").add(music));
        sync("moved, not created again");
        assertEquals(2, many(shelf(ada, "painting"), "books").size());
    }

    @Test void aCutAndPasteIsAMoveAndTakesAnotherUsersEditAlong() {
        open();
        EObject music = book(ben, "music");
        run(ada, () -> set(book(ada, "music"), "title", "kept"));
        run(ben, () -> many(shelf(ben, "music"), "books").remove(music));
        run(ben, () -> many(shelf(ben, "painting"), "books").add(music));
        sync("both are kept");
        assertEquals("kept", get(music, "title"));
        assertSame(shelf(ben, "painting"), music.eContainer());
    }

    @Test void anElementInAnotherDocumentStaysThere() {
        open();
        EObject music = book(ben, "music");
        EObject painting = book(ben, "painting");
        run(ada, () -> cites(book(ada, "music")).add(book(ada, "painting")));
        sync("a link");

        run(ada, () -> set(book(ada, "music"), "title", "kept"));
        Resource other = new org.eclipse.emf.ecore.xmi.impl.XMIResourceImpl();
        run(ben, () -> {
            many(shelf(ben, "music"), "books").remove(music);
            other.getContents().add(music);
        });
        sync("Ada's edit is kept");

        assertSame(other, music.eResource());
        assertEquals(List.of(book(ben, "music")), many(painting, "citedBy"));
    }

    @Test void deletingWhatAnotherUserDeletedAfterAddingToItCommits() {
        open();
        run(ada, () -> ada.resource().getContents().remove(shelf(ada, "music")));
        EObject shelf = shelf(ben, "music");
        run(ben, () -> many(shelf, "books").add(newBook("new")));
        run(ben, () -> ben.resource().getContents().remove(shelf));
        sync("both deleted it");
        assertEquals(1, shelves(ben).size());
    }

    @Test void aPasteLeavesOutALinkToWhatIsGone() {
        open();
        EObject music = book(ben, "music");
        run(ben, () -> cites(music).add(book(ben, "painting")));
        sync("a link");
        run(ben, () -> many(shelf(ben, "music"), "books").remove(music));
        sync("cut");
        run(ada, () -> many(shelf(ada, "painting"), "books").remove(book(ada, "painting")));
        sync("what it cites is deleted");

        run(ben, () -> many(shelf(ben, "music"), "books").add(music));
        sync("pasted");
        assertTrue(cites(book(ada, "music")).isEmpty());
        assertTrue(cites(music).isEmpty());
    }

    @Test void aPasteDeletedAgainBeforeTheCommitCommits() {
        open();
        EObject music = book(ben, "music");
        run(ben, () -> cites(music).add(book(ben, "painting")));
        sync("a link");
        run(ben, () -> many(shelf(ben, "music"), "books").remove(music));
        sync("cut");
        run(ada, () -> many(shelf(ada, "painting"), "books").remove(book(ada, "painting")));
        sync("what it cites is deleted");

        run(ben, () -> many(shelf(ben, "music"), "books").add(music));
        run(ben, () -> set(shelf(ben, "music"), "label", "between"));
        run(ben, () -> many(shelf(ben, "music"), "books").remove(music));
        sync("pasted and deleted");
        assertTrue(many(shelf(ada, "music"), "books").isEmpty());
    }

    @Test void redoOfMovingATopElementIntoAContainerDoesNotCreateIt() {
        open();
        run(ada, () -> ada.resource().getContents().add(newBook("lone")));
        sync("a book on no shelf");
        EObject lone = ben.resource().getContents().stream().filter(e -> e.eClass().getName().equals("Book"))
                .findFirst().orElseThrow();
        run(ben, () -> many(shelf(ben, "music"), "books").add(lone));
        VellumCommandStack stack = stacks.get(ben.resource());
        stack.undo();
        stack.redo();
        sync("shelved");
        assertEquals(2, many(shelf(ada, "music"), "books").size());
    }

    /** Create, retitle, link, move, plain and clean cut, paste, delete a shelf, undo and redo, under either choice. */
    @Test void clientsThatDeleteAndPasteAtRandomConverge() {
        for (int seed = 0; seed < 300; seed++) {
            ADeletedElementComesBackAsItWasTest one = new ADeletedElementComesBackAsItWasTest();
            one.choice = seed % 2 == 0 ? MergeChoice.ACCEPT_INCOMING : MergeChoice.ACCEPT_LOCAL;
            one.session(seed);
        }
    }

    private void session(int seed) {
        open();
        Random random = new Random(seed);
        for (int round = 0; round < 6; round++) {
            for (EmfWorkspaceProject client : List.of(ada, ben)) {
                for (int i = random.nextInt(5); i > 0; i--) {
                    editAtRandom(client, random);
                }
            }
            sync("seed " + seed + " round " + round);
        }
    }

    /** Runs the random session of {@code seed}, with {@code watch} around each update that may merge. */
    static void watched(int seed, MergeChoice choice, UpdateWatch watch) {
        ADeletedElementComesBackAsItWasTest one = new ADeletedElementComesBackAsItWasTest();
        one.choice = choice;
        one.watch = watch;
        one.session(seed);
    }

    /** Runs {@code update}, which merges under {@code policy}. */
    interface UpdateWatch {
        void around(RepositoryService service, EmfWorkspaceProject client, String at, HeadlessMergePolicy policy,
                    Consumer<HeadlessMergePolicy> update);
    }

    private void editAtRandom(EmfWorkspaceProject client, Random random) {
        List<EObject> shelves = shelves(client);
        if (shelves.isEmpty()) {
            return;
        }
        EObject one = any(shelves, random);
        EObject other = any(shelves, random);
        EObject book = any(many(one, "books"), random);
        EObject target = any(many(other, "books"), random);
        List<EObject> held = cut.computeIfAbsent(client, c -> new ArrayList<>());
        EObject back = any(held, random);
        VellumCommandStack stack = stacks.get(client.resource());
        int kind = random.nextInt(9);
        if (kind == 0) {
            EObject added = newBook("n" + random.nextInt(100));
            run(client, () -> many(one, "books").add(added));
        } else if (kind == 1 && book != null) {
            run(client, () -> set(book, "title", "n" + random.nextInt(100)));
        } else if (kind == 2 && book != null && target != null) {
            run(client, () -> cites(book).add(target));
        } else if (kind == 3 && book != null) {
            run(client, () -> many(other, "books").add(book));
        } else if (kind == 4 && book != null) {
            held.add(book);
            run(client, () -> many(one, "books").remove(book));
        } else if (kind == 5 && book != null) {
            held.add(book);
            run(client, () -> {
                cites(book).clear();
                many(book, "citedBy").clear();
                many(one, "books").remove(book);
            });
        } else if (kind == 6 && back != null && back.eContainer() == null && back.eResource() == null) {
            run(client, () -> many(one, "books").add(back));
        } else if (kind == 7 && shelves.size() > 1) {
            run(client, () -> client.resource().getContents().remove(one));
        } else if (kind == 8 && stack.canUndo()) {
            stack.undo();
            if (random.nextBoolean()) {
                stack.redo();
            }
        }
    }

    private static EObject any(List<EObject> from, Random random) {
        return from.isEmpty() ? null : from.get(random.nextInt(from.size()));
    }

    // --- fixture ----------------------------------------------------------------

    private void open() {
        InMemoryProject two = shelf("music");
        InMemoryProject painting = shelf("painting");
        for (ModelElementId each : painting.elementIds()) {
            two.addElement(painting.element(each));
        }
        single("cleo").share(PROJECT, two, metamodel, "two shelves");
        ada = stacked("ada");
        ben = stacked("ben");
    }

    private EmfWorkspaceProject stacked(String user) {
        return single(user).recordedBy(resource -> new CommandStackChangeRecorder(resource,
                stacks.computeIfAbsent(resource, r -> new VellumCommandStack()))).checkout(PROJECT, metamodel);
    }

    private void run(EmfWorkspaceProject client, Runnable edit) {
        stacks.get(client.resource()).execute(command(client, edit));
    }

    /** Each updates and pushes in turn; both, and a fresh checkout, then hold the same project. */
    private void sync(String at) {
        for (EmfWorkspaceProject client : List.of(ada, ben)) {
            watch.around(service, client, at, decision -> choice, client::update);
            client.push(at, decision -> choice);
        }
        ada.update();
        Map<String, Object> fresh = state(single("fresh").checkout(PROJECT, metamodel));
        assertEquals(fresh, state(ada), at);
        assertEquals(fresh, state(ben), at);
    }

    private static List<EObject> shelves(EmfWorkspaceProject client) {
        return client.resource().getContents().stream().filter(e -> e.eClass().getName().equals("Shelf")).toList();
    }

    private static EObject shelf(EmfWorkspaceProject client, String name) {
        return client.resource().getEObject(name + "-shelf");
    }

    private static EObject book(EmfWorkspaceProject client, String name) {
        return client.resource().getEObject(name + "-book");
    }

    private EObject newBook(String title) {
        EObject added = metamodel.getEFactoryInstance().create((EClass) metamodel.getEClassifier("Book"));
        set(added, "title", title);
        return added;
    }

    private static Map<String, Object> state(EmfWorkspaceProject client) {
        Map<String, Object> state = new TreeMap<>();
        for (ModelElementId id : client.space().project().elementIds()) {
            state.put(id.value(), WireCodec.encodeElement(client.space().project().elementForReading(id)));
        }
        return state;
    }

    private EmfWorkspace single(String user) {
        return EmfWorkspace.of(InProcessServerConnection.of(service), user, Clock.systemUTC());
    }

    private static InMemoryProject shelf(String name) {
        InMemoryModelElement shelf = new InMemoryModelElement(id(name + "-shelf"), "Shelf");
        shelf.references("books").add(id(name + "-book"));
        InMemoryModelElement book = new InMemoryModelElement(id(name + "-book"), "Book");
        book.setAttribute("title", name + "-book");
        InMemoryProject project = new InMemoryProject();
        project.addElement(shelf);
        project.addElement(book);
        return project;
    }

    private static AbstractCommand command(EmfWorkspaceProject project, Runnable edit) {
        return new AbstractCommand("edit") {
            private ChangeDescription change;

            @Override public boolean canExecute() {
                return true;
            }

            @Override public void execute() {
                ChangeRecorder recorder = new ChangeRecorder(project.resource().getResourceSet());
                edit.run();
                change = recorder.endRecording();
                recorder.dispose();
            }

            @Override public void undo() {
                change.applyAndReverse();
            }

            @Override public void redo() {
                change.applyAndReverse();
            }
        };
    }

    private static List<EObject> cites(EObject book) {
        return many(book, "cites");
    }

    @SuppressWarnings("unchecked")
    private static EList<EObject> many(EObject eo, String feature) {
        return (EList<EObject>) eo.eGet(feature(eo, feature));
    }

    private static Object get(EObject eo, String feature) {
        return eo.eGet(feature(eo, feature));
    }

    private static void set(EObject eo, String feature, Object value) {
        eo.eSet(feature(eo, feature), value);
    }

    private static EStructuralFeature feature(EObject eo, String name) {
        return eo.eClass().getEStructuralFeature(name);
    }

    private static ModelElementId id(String value) {
        return ModelElementId.fromString(value);
    }

    private static EPackage buildMetamodel() {
        EcoreFactory f = EcoreFactory.eINSTANCE;
        EPackage pkg = f.createEPackage();
        pkg.setName("shelves");
        pkg.setNsPrefix("shelves");
        pkg.setNsURI("http://example.org/shelves");
        EClass book = f.createEClass();
        book.setName("Book");
        EAttribute title = f.createEAttribute();
        title.setName("title");
        title.setEType(EcorePackage.Literals.ESTRING);
        book.getEStructuralFeatures().add(title);
        EReference cites = reference("cites", book, false);
        EReference citedBy = reference("citedBy", book, false);
        cites.setEOpposite(citedBy);
        citedBy.setEOpposite(cites);
        book.getEStructuralFeatures().add(cites);
        book.getEStructuralFeatures().add(citedBy);
        EClass shelf = f.createEClass();
        shelf.setName("Shelf");
        shelf.getEStructuralFeatures().add(reference("books", book, true));
        EAttribute label = f.createEAttribute();
        label.setName("label");
        label.setEType(EcorePackage.Literals.ESTRING);
        shelf.getEStructuralFeatures().add(label);
        pkg.getEClassifiers().addAll(List.of(book, shelf));
        return pkg;
    }

    private static EReference reference(String name, EClass type, boolean containment) {
        EReference reference = EcoreFactory.eINSTANCE.createEReference();
        reference.setName(name);
        reference.setEType(type);
        reference.setUpperBound(-1);
        reference.setContainment(containment);
        return reference;
    }
}
