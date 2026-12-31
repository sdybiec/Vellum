package com.humanfactor.emf.repository.it.client.workspace;

import com.humanfactor.emf.repository.cli.InProcessServerConnection;
import com.humanfactor.emf.repository.client.SyncResults.CommitResult;
import com.humanfactor.emf.repository.client.SyncResults.UpdateResult;
import com.humanfactor.emf.repository.client.workspace.directory.DirectoryCollisionException;
import com.humanfactor.emf.repository.client.workspace.directory.FolderDeletePolicy;
import com.humanfactor.emf.repository.clientkit.emf.EmfMetamodels;
import com.humanfactor.emf.repository.clientkit.emf.CommandStackChangeRecorder;
import com.humanfactor.emf.repository.clientkit.emf.EmfConflict;
import com.humanfactor.emf.repository.clientkit.emf.VellumCommandStack;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspace;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspaceModel;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspaceProject;
import com.humanfactor.emf.repository.clientkit.emf.workspace.KeptCopy;
import com.humanfactor.emf.repository.clientkit.emf.workspace.Resumed;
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
import org.eclipse.emf.ecore.xmi.XMIResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link EmfWorkspace#withSeveralModels}: each model a project's folders list is in a live resource of its own, with
 * its own undo, while links, commits, updates, conflicts and kept copies are the whole project's.
 */
class AProjectOpensAsSeveralLiveModelsTest {

    private static final String PROJECT = "shelves";

    @TempDir
    Path dir;

    private EPackage metamodel;
    private boolean refusing; // whether the server holds every commit to the metamodels
    private EPackage[] further = {}; // the metamodels each workspace has beside it
    private RepositoryService service;
    private int names;

    @BeforeEach void setUp() {
        metamodel = buildMetamodel("shelves");
        service = new RepositoryService(new InMemoryPersistenceProvider());
    }

    @Test void eachModelHasItsOwnResourceForEveryClient() {
        EmfWorkspaceProject ada = twoModels();
        EmfWorkspaceProject ben = workspace("ben").checkout(PROJECT, metamodel);

        assertEquals(List.of("art/painting", "music"), paths(ben));
        EmfWorkspaceModel music = model(ben, "music");
        EmfWorkspaceModel painting = model(ben, "art/painting");
        assertNotSame(music.resource(), painting.resource());
        assertEquals(List.of(music.root()), music.resource().getContents());
        assertEquals(List.of(painting.root()), painting.resource().getContents());
        assertTrue(ben.resource().getContents().isEmpty(), "every element belongs to a listed model");
        assertFalse(ben.dirty(), "opening records nothing");
        assertEquals("music-book", music.resource().getID(books(music).get(0)), "ids survive the move");
        assertEquals(paths(ada), paths(ben));
    }

    @Test void aLinkFromOneModelToAnotherIsTheObjectItselfInBothDirections() {
        EmfWorkspaceProject ada = twoModels();
        EmfWorkspaceProject ben = workspace("ben").checkout(PROJECT, metamodel);
        EObject song = books(model(ada, "music")).get(0);
        EObject canvas = books(model(ada, "art/painting")).get(0);

        cites(song).add(canvas);
        ada.push("a link");
        ben.update();

        EObject bensSong = books(model(ben, "music")).get(0);
        EObject bensCanvas = books(model(ben, "art/painting")).get(0);
        assertEquals(List.of(bensCanvas), cites(bensSong));
        assertEquals(List.of(bensSong), many(bensCanvas, "citedBy"));
        EmfWorkspaceProject cy = workspace("cy").checkout(PROJECT, metamodel);
        assertEquals(List.of(books(model(cy, "art/painting")).get(0)), cites(books(model(cy, "music")).get(0)),
                "and a checkout builds it");
        assertFalse(ben.dirty());

        cites(bensSong).clear();
        ben.push("no link");
        ada.update();
        assertTrue(cites(song).isEmpty());
        assertTrue(many(canvas, "citedBy").isEmpty());
    }

    @Test void aModelAnotherUserAddsRenamesAndDeletesFollowsHere() {
        EmfWorkspaceProject ada = twoModels();
        EmfWorkspaceProject ben = workspace("ben").checkout(PROJECT, metamodel);
        int[] told = {0};
        ben.onModelsChanged(() -> told[0]++);
        Resource music = model(ben, "music").resource();

        EmfWorkspaceModel film = ada.createModel("", "film", shelf("film"), id("film-shelf"));
        ada.push("film");
        ben.update();
        assertEquals(List.of("art/painting", "film", "music"), paths(ben));
        assertEquals("film-book", model(ben, "film").resource().getID(books(model(ben, "film")).get(0)));
        assertEquals(1, told[0]);

        ada.directory().rename(film.node(), "cinema");
        ada.directory().move(film.node(), "art");
        ada.push("renamed");
        Resource before = model(ben, "film").resource();
        ben.update();
        assertSame(before, model(ben, "art/cinema").resource(), "a rename keeps the resource, and its editor");
        assertEquals(1, told[0]);

        ada.deleteModel(model(ada, "art/cinema"));
        assertEquals(1, ada.space().pendingOperations().size(), "one operation");
        ada.push("deleted");
        ben.update();
        assertEquals(List.of("art/painting", "music"), paths(ben));
        assertNull(ben.eObject("film-book"));
        assertSame(music, model(ben, "music").resource());
        assertEquals(2, told[0]);
        assertFalse(ben.dirty());
    }

    @Test void aModelAddedHereAndRevertedIsGone() {
        EmfWorkspaceProject ada = twoModels();
        ada.createModel("", "film", shelf("film"), id("film-shelf"));
        assertEquals(1, ada.space().pendingOperations().size(), "its content and its node together");

        ada.revert();
        assertEquals(List.of("art/painting", "music"), paths(ada));
        assertNull(ada.eObject("film-shelf"));
        assertFalse(ada.dirty());
        assertThrows(DirectoryCollisionException.class,
                () -> ada.createModel("", "music", shelf("film"), id("film-shelf")));
        assertFalse(ada.dirty(), "a taken name changes nothing");
    }

    @Test void undoIsForEachModel() {
        Map<Resource, VellumCommandStack> stacks = new HashMap<>();
        twoModels();
        EmfWorkspaceProject ada = EmfWorkspace.of(InProcessServerConnection.of(service), "ada", Clock.systemUTC())
                .withSeveralModels()
                .recordedBy(resource -> new CommandStackChangeRecorder(resource,
                        stacks.computeIfAbsent(resource, r -> new VellumCommandStack())))
                .checkout(PROJECT, metamodel);
        EmfWorkspaceModel music = model(ada, "music");
        EmfWorkspaceModel painting = model(ada, "art/painting");
        EObject song = books(music).get(0);
        EObject canvas = books(painting).get(0);
        VellumCommandStack musicStack = stacks.get(music.resource());

        musicStack.execute(command(ada, () -> set(song, "title", "one")));
        musicStack.execute(command(ada, () -> set(song, "title", "two")));
        stacks.get(painting.resource()).execute(command(ada, () -> set(canvas, "title", "oil")));
        ada.createModel("", "film", shelf("film"), id("film-shelf"));

        assertTrue(musicStack.canUndo(), "neither an edit nor a new model elsewhere touches this undo");
        musicStack.undo();
        assertEquals("one", get(song, "title"));
        assertTrue(musicStack.canUndo(), "and one step back does not discard the rest");
        musicStack.undo();
        assertEquals("music-book", get(song, "title"));
        assertEquals("oil", get(canvas, "title"));
        musicStack.redo();
        assertEquals("one", get(song, "title"));

        ada.push("edits");
        EmfWorkspaceProject ben = workspace("ben").checkout(PROJECT, metamodel);
        assertEquals("one", get(books(model(ben, "music")).get(0), "title"));
        assertEquals("oil", get(books(model(ben, "art/painting")).get(0), "title"));
    }

    @Test void oneCommandOverTwoModelsIsOneOperationAndOneUndo() {
        Map<Resource, VellumCommandStack> stacks = new HashMap<>();
        twoModels();
        EmfWorkspaceProject ada = EmfWorkspace.of(InProcessServerConnection.of(service), "ada", Clock.systemUTC())
                .recordedBy(resource -> new CommandStackChangeRecorder(resource,
                        stacks.computeIfAbsent(resource, r -> new VellumCommandStack())))
                .withSeveralModels().checkout(PROJECT, metamodel);
        EObject music = model(ada, "music").root();
        EObject painting = model(ada, "art/painting").root();
        EObject song = books(model(ada, "music")).get(0);
        VellumCommandStack stack = stacks.get(music.eResource());

        stack.execute(command(ada, () -> {
            cites(song).add(books(model(ada, "art/painting")).get(0));
            many(painting, "books").add(song); // moves it from one model to the other
        }));
        assertEquals(1, ada.space().pendingOperations().size());
        assertEquals("music-book", model(ada, "art/painting").resource().getID(song), "it keeps its id");

        stack.undo();
        assertFalse(ada.dirty());
        assertSame(music, song.eContainer());

        stack.redo();
        ada.push("moved");
        EmfWorkspaceProject ben = workspace("ben").checkout(PROJECT, metamodel);
        assertEquals(2, books(model(ben, "art/painting")).size());
        assertTrue(books(model(ben, "music")).isEmpty());
        assertEquals("music-book", id(ben, books(model(ben, "art/painting")).get(1)));
    }

    @Test void aMoveBetweenModelsWithoutACommandStackIsOneOperation() {
        EmfWorkspaceProject ada = twoModels();
        EmfWorkspaceProject ben = workspace("ben").checkout(PROJECT, metamodel);
        EObject song = books(model(ada, "music")).get(0);

        many(model(ada, "art/painting").root(), "books").add(song);
        assertEquals(1, ada.space().pendingOperations().size(), ada.space().pendingOperations().toString());
        ada.push("moved");
        ben.update();
        assertEquals("music-book", id(ben, books(model(ben, "art/painting")).get(1)));

        set(books(model(ben, "art/painting")).get(1), "title", "after the move");
        ben.push("edited where it is now");
        ada.update();
        assertEquals("after the move", get(song, "title"));
    }

    @Test void aConflictIsFoundInWhicheverModelItIs() {
        EmfWorkspaceProject ada = twoModels();
        EmfWorkspaceProject ben = workspace("ben").checkout(PROJECT, metamodel);
        set(books(model(ada, "art/painting")).get(0), "title", "Ada's");
        ada.push("Ada's title");
        EObject bens = books(model(ben, "art/painting")).get(0);
        set(bens, "title", "Ben's");
        set(books(model(ben, "music")).get(0), "title", "no conflict");

        assertEquals(UpdateResult.Status.CONFLICT, ben.update().status());
        List<EmfConflict> conflicts = ben.conflicts();
        assertEquals(1, conflicts.size());
        assertSame(bens, conflicts.get(0).element());
        assertEquals("Ada's", conflicts.get(0).features().get(0).theirs());

        ben.resolveKeepingTheirs(Set.of(bens));
        assertEquals("Ada's", get(bens, "title"));
        assertEquals("no conflict", get(books(model(ben, "music")).get(0), "title"));
        assertEquals(CommitResult.Status.COMMITTED, ben.commit("resolved").status());
    }

    @Test void aKeptCopyHoldsEveryModelAndTheUncommittedWork() {
        EmfWorkspaceProject ada = twoModels();
        cites(books(model(ada, "music")).get(0)).add(books(model(ada, "art/painting")).get(0));
        ada.push("a link");
        set(books(model(ada, "music")).get(0), "title", "uncommitted");
        ada.createModel("art", "film", shelf("film"), id("film-shelf"));
        KeptCopy kept = ada.keepWithPending(dir.resolve("shelves.kept"));

        for (EmfWorkspaceProject back : List.of(workspace("ada").openKept(PROJECT, metamodel, kept),
                resumed(workspace("ada").resume(PROJECT, metamodel, kept)))) {
            assertEquals(List.of("art/film", "art/painting", "music"), paths(back));
            assertEquals(2, back.space().pendingOperations().size());
            EObject song = books(model(back, "music")).get(0);
            assertEquals("uncommitted", get(song, "title"));
            assertEquals(List.of(books(model(back, "art/painting")).get(0)), cites(song));
            assertTrue(back.resource().getContents().isEmpty());
        }
        EmfWorkspaceProject back = resumed(workspace("ada").resume(PROJECT, metamodel, kept));
        back.push("kept work");
        assertEquals(paths(back), paths(workspace("ben").checkout(PROJECT, metamodel)));
        KeptCopy clean = back.keep(dir.resolve("shelves.kept"));
        assertEquals(paths(back), paths(resumed(workspace("ada").resume(PROJECT, metamodel, clean))));
    }

    @Test void aProjectKeptAsOneModelOpensAsSeveralAndIsListed() {
        EmfWorkspaceProject one = single("ada").share(PROJECT, shelf("music"), metamodel, "one model");
        set(one.eObject("music-book"), "title", "uncommitted");
        KeptCopy kept = one.keepWithPending(dir.resolve("one.xmi"));

        EmfWorkspaceProject ada = resumed(workspace("ada").resume(PROJECT, metamodel, kept));
        assertTrue(ada.models().isEmpty(), "no folders yet");
        assertEquals("uncommitted", get(ada.eObject("music-book"), "title"));
        EObject shelf = ada.resource().getContents().get(0);

        ada.directory().listExistingModel("music", id("music-shelf"), metamodel.getNsURI());
        assertSame(shelf, model(ada, "music").root(), "the same object, in a resource of its own");
        assertSame(model(ada, "music").resource(), shelf.eResource());
        ada.push("listed");
        assertEquals(List.of("music"), paths(workspace("ben").checkout(PROJECT, metamodel)));
    }

    @Test void aLocalProjectHasModelsBeforeItIsShared() {
        EmfWorkspaceProject ada = workspace("ada").createLocal(PROJECT, new InMemoryProject(), metamodel);
        ada.createModel("", "music", shelf("music"), id("music-shelf"));
        KeptCopy kept = ada.keep(dir.resolve("local.kept"));
        EmfWorkspaceProject back = resumed(workspace("ada").resume(PROJECT, metamodel, kept));
        assertEquals(List.of("music"), paths(back));

        back.share("published");
        assertEquals(List.of("music"), paths(workspace("ben").checkout(PROJECT, metamodel)));
    }

    @Test void anApplicationClassNamedLikeATreeNodeStaysInItsModel() {
        EmfWorkspaceProject ada = twoModels();
        EObject folder = metamodel.getEFactoryInstance().create((EClass) metamodel.getEClassifier("Folder"));
        set(folder, "title", "a box file");
        many(model(ada, "music").root(), "books").add(folder);
        ada.directory().createFolder("", "empty");
        ada.push("both kinds of folder");

        EmfWorkspaceProject ben = workspace("ben").checkout(PROJECT, metamodel);
        assertEquals("a box file", get(books(model(ben, "music")).get(1), "title"));
        assertEquals(3, ben.directory().list("").size());
    }

    @Test void deletingOnlyTheNodeLeavesTheContentUnlisted() {
        EmfWorkspaceProject ada = twoModels();
        EObject shelf = model(ada, "music").root();
        ada.directory().delete(model(ada, "music").node(), FolderDeletePolicy.REQUIRE_EMPTY);

        assertEquals(List.of("art/painting"), paths(ada));
        assertSame(ada.resource(), shelf.eResource());
        assertEquals("music-shelf", ada.resource().getID(shelf));
        assertEquals(1, ada.space().pendingOperations().size());
    }

    @Test void deletingAModelLeavesOthersReferencesForTheUserToRelease() {
        EmfWorkspaceProject ada = twoModels();
        EObject song = books(model(ada, "music")).get(0);
        cites(song).add(books(model(ada, "art/painting")).get(0));
        ada.push("a link");

        ada.deleteModel(model(ada, "art/painting"));
        assertEquals(1, cites(song).size(), "as documented");
        cites(song).clear();
        ada.push("deleted and released");
        EmfWorkspaceProject ben = workspace("ben").checkout(PROJECT, metamodel);
        assertEquals(List.of("music"), paths(ben));
        assertTrue(cites(books(model(ben, "music")).get(0)).isEmpty());
    }

    // --- several metamodels -------------------------------------------------------

    @Test void classesOfOneNameInTwoMetamodelsStayApart() {
        EPackage films = films();
        withAFilm(films);
        EmfWorkspaceProject ben = workspace("ben").checkout(PROJECT, metamodel);

        EObject song = books(model(ben, "music")).get(0);
        EObject film = books(model(ben, "film")).get(0);
        assertSame(metamodel.getEClassifier("Book"), song.eClass());
        assertSame(films.getEClassifier("Book"), film.eClass());
        assertEquals("Book", ben.space().project().element(id("music-book")).type(), "stored as it always was");
        assertEquals("http://example.org/films#Book", ben.space().project().element(id("film-book")).type());
        assertEquals("http://example.org/films",
                ben.space().project().element(model(ben, "film").node()).getAttribute("metamodelNsUri"));
        assertFalse(ben.dirty());
    }

    @Test void aSecondMetamodelIsEditedLikeTheFirst() {
        EPackage films = films();
        EmfWorkspaceProject ada = withAFilm(films);
        EmfWorkspaceProject ben = workspace("ben").checkout(PROJECT, metamodel);
        EObject remake = films.getEFactoryInstance().create((EClass) films.getEClassifier("Book"));

        set(remake, "title", "remake");
        books(model(ada, "film")).add(remake);
        many(remake, "basedOn").add(books(model(ada, "music")).get(0));
        cites(remake).add(books(model(ada, "film")).get(0));
        ada.push("a remake");
        ben.update();
        EObject bens = books(model(ben, "film")).get(1);
        assertSame(films.getEClassifier("Book"), bens.eClass());
        assertEquals(books(model(ben, "music")), many(bens, "basedOn"), "a link from one metamodel to the other");

        books(model(ben, "film")).remove(bens); // recorded after EMF has taken it out of its resource
        ben.push("no remake");
        ada.update();
        assertEquals(1, books(model(ada, "film")).size());
        assertEquals(state(workspace("fresh").checkout(PROJECT, metamodel)), state(ada));

        ada.deleteModel(model(ada, "film"));
        ada.push("no film");
        ben.update();
        assertEquals(List.of("art/painting", "music"), paths(ben));
    }

    @Test void aDeletedElementOfASecondMetamodelComesBackAsItWas() {
        EPackage films = films();
        withAFilm(films);
        Map<Resource, VellumCommandStack> stacks = new HashMap<>();
        EmfWorkspaceProject ada = stacked("ada", stacks);
        EmfWorkspaceProject ben = workspace("ben").checkout(PROJECT, metamodel);
        EmfWorkspaceModel film = model(ada, "film");
        EObject book = books(film).get(0);

        stacks.get(film.resource()).execute(command(ada, () -> books(film).remove(book)));
        assertEquals("http://example.org/films#Book", ((com.humanfactor.emf.repository.operation.CreateDeleteOperation)
                ada.space().pendingOperations().stream().flatMap(op -> java.util.stream.Stream.concat(
                        java.util.stream.Stream.of(op), op.subOperations().stream()))
                        .filter(op -> op instanceof com.humanfactor.emf.repository.operation.CreateDeleteOperation)
                        .findFirst().orElseThrow()).elements().iterator().next().type());
        set(books(model(ben, "film")).get(0), "title", "kept");
        ben.push("an edit of what Ada deleted");
        ada.update(decision -> MergeChoice.ACCEPT_INCOMING);

        EObject back = books(model(ada, "film")).get(0);
        assertSame(films.getEClassifier("Book"), back.eClass());
        assertEquals("kept", get(back, "title"));
    }

    @Test void aKeptCopyHoldsModelsOfEachMetamodel() {
        EPackage films = films();
        EmfWorkspaceProject ada = withAFilm(films);
        set(books(model(ada, "film")).get(0), "title", "offline");
        KeptCopy kept = ada.keepWithPending(dir.resolve("copy"));

        EmfWorkspaceProject again = resumed(workspace("ada").resume(PROJECT, metamodel, kept));
        assertSame(films.getEClassifier("Book"), books(model(again, "film")).get(0).eClass());
        assertEquals("offline", get(books(model(again, "film")).get(0), "title"));
        again.push("from the copy");
        assertEquals(state(workspace("fresh").checkout(PROJECT, metamodel)), state(again));
    }

    @Test void anApplicationWithoutTheSecondMetamodelIsToldWhichOneItLacks() {
        withAFilm(films());
        further = new EPackage[0];
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> workspace("old").checkout(PROJECT, metamodel));
        assertTrue(refused.getMessage().contains("http://example.org/films"), refused.getMessage());
        EmfWorkspaceProject ada = workspace("ada").share("other", new InMemoryProject(), metamodel, "empty");
        assertThrows(IllegalArgumentException.class,
                () -> ada.createModel("", "film", shelf("film"), id("film-shelf"), buildMetamodel("films")));
        assertFalse(ada.dirty());
    }

    /** Ben's application was built before films: he is told so, and his copy is as it was. */
    @Test void aUserWhoLacksTheSecondMetamodelKeepsWhatTheyHaveOpen() {
        EPackage films = films();
        twoModels();
        further = new EPackage[0];
        EmfWorkspaceProject ben = workspace("ben").checkout(PROJECT, metamodel);
        set(books(model(ben, "music")).get(0), "title", "mine");
        further = new EPackage[] {films};
        EmfWorkspaceProject ada = workspace("ada").checkout(PROJECT, metamodel);
        ada.createModel("", "film", shelf("film"), id("film-shelf"), films);
        ada.push("a film");

        Map<String, Object> before = state(ben);
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> ben.update());
        assertTrue(refused.getMessage().contains("http://example.org/films"), refused.getMessage());
        assertEquals(before, state(ben));
        assertEquals("mine", get(books(model(ben, "music")).get(0), "title"));
        assertTrue(ben.dirty());
        assertEquals(List.of("art/painting", "music"), paths(ben));
    }

    /** Two clients edit at random and take turns to sync; every client and a fresh checkout hold the same project. */
    @Test void clientsThatEditAtRandomConverge() {
        editAtRandomAndConverge();
    }

    /** The same with models of two metamodels that name their classes alike. */
    @Test void clientsThatEditModelsOfTwoMetamodelsAtRandomConverge() {
        films();
        editAtRandomAndConverge();
    }

    /** And with a server that refuses a commit either metamodel does not allow: no honest client makes one. */
    @Test void aServerThatChecksBothMetamodelsRefusesNoneOfThoseCommits() {
        films();
        refusing = true;
        editAtRandomAndConverge();
    }

    private void editAtRandomAndConverge() {
        for (int seed = 0; seed < 200; seed++) {
            service = refusing ? com.humanfactor.emf.repository.it.integrity.GovernedServers.rejecting()
                    : new RepositoryService(new InMemoryPersistenceProvider());
            twoModels();
            Map<Resource, VellumCommandStack> stacks = new HashMap<>();
            Random random = new Random(seed);
            List<EmfWorkspaceProject> clients = List.of(stacked("ada", stacks), stacked("ben", stacks));
            for (int round = 0; round < 8; round++) {
                String at = "seed " + seed + " round " + round;
                for (EmfWorkspaceProject client : clients) {
                    for (int i = random.nextInt(5); i > 0; i--) {
                        editAtRandom(client, stacks, random, at);
                    }
                    wellFormed(client, at);
                }
                for (EmfWorkspaceProject client : clients) {
                    client.update(decision -> MergeChoice.ACCEPT_INCOMING);
                    wellFormed(client, at);
                    client.push("round", decision -> MergeChoice.ACCEPT_INCOMING);
                }
                clients.get(0).update();
                Map<String, Object> fresh = state(workspace("fresh").checkout(PROJECT, metamodel));
                for (EmfWorkspaceProject client : clients) {
                    assertFalse(client.dirty(), at);
                    wellFormed(client, at);
                    assertEquals(fresh, state(client), at);
                }
            }
        }
    }

    private void editAtRandom(EmfWorkspaceProject client, Map<Resource, VellumCommandStack> stacks, Random random,
                              String at) {
        List<EmfWorkspaceModel> models = client.models().stream().filter(m -> m.root() != null).toList();
        if (models.isEmpty()) {
            return;
        }
        EmfWorkspaceModel one = models.get(random.nextInt(models.size()));
        EmfWorkspaceModel other = models.get(random.nextInt(models.size()));
        VellumCommandStack stack = stacks.get(one.resource());
        List<EObject> books = List.copyOf(books(one));
        EObject book = books.isEmpty() ? null : books.get(random.nextInt(books.size()));
        String fresh = "n" + names++;
        switch (random.nextInt(9)) {
            case 0 -> stack.execute(command(client, () -> {
                EObject added = of(one).getEFactoryInstance().create((EClass) of(one).getEClassifier("Book"));
                set(added, "title", fresh);
                many(one.root(), "books").add(added);
            }));
            case 1 -> {
                if (book != null) {
                    stack.execute(command(client, () -> set(book, "title", fresh)));
                }
            }
            case 2 -> {
                List<EObject> targets = List.copyOf(books(other));
                if (book != null && !targets.isEmpty()) {
                    EObject target = targets.get(random.nextInt(targets.size()));
                    if (of(one) == of(other)) {
                        stack.execute(command(client, () -> cites(book).add(target)));
                    } else if (of(other) == metamodel) {
                        stack.execute(command(client, () -> many(book, "basedOn").add(target)));
                    }
                }
            }
            case 3 -> {
                if (book != null && of(one) == of(other)) {
                    stack.execute(command(client, () -> many(other.root(), "books").add(book)));
                }
            }
            case 4 -> {
                if (book != null) {
                    stack.execute(command(client, () -> {
                        cites(book).clear();
                        many(book, "citedBy").clear();
                        releaseFilmsOf(client, List.of(book));
                        many(one.root(), "books").remove(book);
                    }));
                }
            }
            case 5 -> client.createModel("", fresh, shelf(fresh), id(fresh + "-shelf"),
                    further.length > 0 && random.nextBoolean() ? further[0] : metamodel);
            case 6 -> client.directory().rename(one.node(), fresh);
            case 7 -> {
                if (models.size() > 1) {
                    stack.execute(command(client, () -> {
                        for (EObject each : books) {
                            cites(each).clear();
                            many(each, "citedBy").clear();
                        }
                        releaseFilmsOf(client, books);
                    }));
                    client.deleteModel(one);
                }
            }
            default -> {
                if (stack.canUndo()) {
                    stack.undo();
                }
            }
        }
        wellFormed(client, at);
    }

    private void releaseFilmsOf(EmfWorkspaceProject client, List<EObject> deleted) {
        for (EmfWorkspaceModel each : client.models()) {
            if (each.root() != null && of(each) != metamodel) {
                books(each).forEach(film -> many(film, "basedOn").removeAll(deleted));
            }
        }
    }

    private static EPackage of(EmfWorkspaceModel model) {
        return model.root().eClass().getEPackage();
    }

    /** Every resource holds its model's root and nothing else at the top, and knows every element's id. */
    private static void wellFormed(EmfWorkspaceProject client, String at) {
        int held = 0;
        List<XMIResource> resources = new ArrayList<>(List.of(client.resource()));
        for (EmfWorkspaceModel model : client.models()) {
            assertEquals(model.root() == null ? List.of() : List.of(model.root()), model.resource().getContents(), at);
            resources.add(model.resource());
        }
        for (XMIResource resource : resources) {
            for (Iterator<EObject> all = resource.getAllContents(); all.hasNext(); held++) {
                EObject eo = all.next();
                assertSame(eo, client.eObject(resource.getID(eo)), at);
            }
        }
        int elements = 0;
        for (ModelElementId ignored : client.model().elementIds()) {
            elements++;
        }
        assertEquals(elements, held, at);
    }

    private static Map<String, Object> state(EmfWorkspaceProject client) {
        Map<String, Object> state = new TreeMap<>();
        for (ModelElementId id : client.space().project().elementIds()) {
            state.put(id.value(), WireCodec.encodeElement(client.space().project().elementForReading(id)));
        }
        return state;
    }

    private EmfWorkspaceProject stacked(String user, Map<Resource, VellumCommandStack> stacks) {
        return workspace(user).recordedBy(resource -> new CommandStackChangeRecorder(resource,
                stacks.computeIfAbsent(resource, r -> new VellumCommandStack()))).checkout(PROJECT, metamodel);
    }

    // --- fixture ----------------------------------------------------------------

    /** {@code music} and {@code art/painting}, committed by Ada. */
    private EmfWorkspaceProject twoModels() {
        EmfWorkspaceProject ada = workspace("ada").share(PROJECT, new InMemoryProject(), metamodel, "empty");
        if (refusing) {
            service.uploadMetamodel(PROJECT, EmfMetamodels.toEcoreBundle(metamodel));
            for (EPackage each : further) {
                service.putCatalogMetamodel(each.getNsURI(), EmfMetamodels.toEcoreBundle(each));
            }
        }
        ada.directory().createFolder("", "art");
        ada.createModel("", "music", shelf("music"), id("music-shelf"));
        ada.createModel("art", "painting", shelf("painting"), id("painting-shelf"));
        ada.push("two models");
        return ada;
    }

    private EmfWorkspace workspace(String user) {
        return single(user).withSeveralModels(further);
    }

    private EmfWorkspace single(String user) {
        return EmfWorkspace.of(InProcessServerConnection.of(service), user, Clock.systemUTC());
    }

    private static EmfWorkspaceProject resumed(Resumed resumed) {
        assertTrue(resumed.fullCheckoutBecause().isEmpty(), () -> resumed.fullCheckoutBecause().get());
        return resumed.project();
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

    /** What an editing domain's command does: undo by the changes made, in whichever resource. */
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

    private static List<String> paths(EmfWorkspaceProject project) {
        return project.models().stream().map(EmfWorkspaceModel::path).toList();
    }

    private static EmfWorkspaceModel model(EmfWorkspaceProject project, String path) {
        return project.models().stream().filter(m -> m.path().equals(path)).findFirst().orElseThrow();
    }

    private static List<EObject> books(EmfWorkspaceModel model) {
        return many(model.root(), "books");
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

    private static String id(EmfWorkspaceProject project, EObject eo) {
        return ((org.eclipse.emf.ecore.xmi.XMIResource) eo.eResource()).getID(eo);
    }

    private static ModelElementId id(String value) {
        return ModelElementId.fromString(value);
    }

    /** A second metamodel with a {@code Shelf} and a {@code Book} of its own, whose books can refer to the first's. */
    private EPackage films() {
        EPackage films = buildMetamodel("films");
        ((EClass) films.getEClassifier("Book")).getEStructuralFeatures()
                .add(reference("basedOn", (EClass) metamodel.getEClassifier("Book"), false));
        further = new EPackage[] {films};
        return films;
    }

    /** {@link #twoModels}, and {@code film} of the second metamodel. */
    private EmfWorkspaceProject withAFilm(EPackage films) {
        EmfWorkspaceProject ada = twoModels();
        ada.createModel("", "film", shelf("film"), id("film-shelf"), films);
        ada.push("a film");
        return ada;
    }

    private static EPackage buildMetamodel(String name) {
        EcoreFactory f = EcoreFactory.eINSTANCE;
        EPackage pkg = f.createEPackage();
        pkg.setName(name);
        pkg.setNsPrefix(name);
        pkg.setNsURI("http://example.org/" + name);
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
        EClass folder = f.createEClass(); // named like a node of the project's tree
        folder.setName("Folder");
        folder.getESuperTypes().add(book);
        EClass shelf = f.createEClass();
        shelf.setName("Shelf");
        shelf.getEStructuralFeatures().add(reference("books", book, true));
        pkg.getEClassifiers().addAll(List.of(book, folder, shelf));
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
