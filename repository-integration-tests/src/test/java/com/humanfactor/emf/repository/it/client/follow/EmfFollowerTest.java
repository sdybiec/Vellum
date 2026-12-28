package com.humanfactor.emf.repository.it.client.follow;

import com.humanfactor.emf.repository.admin.health.MaintenanceMode;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.client.workspace.ServerConnection;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspace;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspaceProject;
import com.humanfactor.emf.repository.migration.MigrationService;
import com.humanfactor.emf.repository.migration.MigrationStrategy;
import com.humanfactor.emf.repository.model.InMemoryModelElement;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.security.AclAuthorizationStrategy;
import com.humanfactor.emf.repository.security.InMemoryAuthenticationStrategy;
import com.humanfactor.emf.repository.security.SessionManager;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.SecuredRepositoryService;
import com.humanfactor.emf.repository.server.VersioningEngine;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.transport.http.client.RepositoryHttpClient;
import com.humanfactor.emf.repository.transport.http.server.RepositoryHttpServer;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.clientkit.emf.follow.EmfFollower;
import com.humanfactor.emf.repository.clientkit.emf.follow.EmfFollower.Change;
import com.humanfactor.emf.repository.clientkit.emf.follow.FollowerFolderException;
import com.humanfactor.emf.repository.clientkit.emf.follow.MetamodelNotAcceptedException;
import com.humanfactor.emf.repository.clientkit.emf.follow.ProjectNotFoundException;
import com.humanfactor.emf.repository.event.InMemoryNotificationTransport;
import com.humanfactor.emf.repository.security.AccessDeniedException;
import com.humanfactor.emf.repository.security.AuthenticationException;
import com.humanfactor.emf.repository.security.Role;
import com.humanfactor.emf.repository.version.VersionId;

import org.eclipse.emf.common.util.EList;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EDataType;
import org.eclipse.emf.ecore.EEnum;
import org.eclipse.emf.ecore.EEnumLiteral;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link EmfFollower} against a real HTTP server: what it shows, and that it is never wrong for long when the server
 * is restarted, restored, upgraded or refuses it. The reader may only read; another user commits.
 */
@Timeout(60)
class EmfFollowerTest {

    private static final String P = "library";
    private static final String V1_URI = "http://example.org/library/1";
    private static final String V2_URI = "http://example.org/library/2";
    /** Longer than any test, so that only an event or a retry can be the reason for an update. */
    private static final Duration NEVER = Duration.ofHours(1);

    @TempDir
    Path dir;

    private final EPackage metamodel = metamodel(V1_URI);
    private final List<EmfFollower> followers = new ArrayList<>();
    private final BlockingQueue<Change> changes = new LinkedBlockingQueue<>();
    private final AtomicInteger deletions = new AtomicInteger();
    private final AtomicInteger logins = new AtomicInteger();

    private VersioningEngine engine;
    private String readersPassword = "reads";
    private RepositoryHttpServer server;
    private int port;

    @BeforeEach
    void start() {
        engine = new VersioningEngine(new InMemoryPersistenceProvider());
        up();
        share(engine -> { });
    }

    @AfterEach
    void stop() {
        followers.forEach(EmfFollower::close);
        down();
    }

    // --- following ---

    @Test
    void aCommitIsShownWithoutAsking() throws Exception {
        EmfFollower follower = open(follower().askingEvery(NEVER));
        assertEquals("b1:One:PAPER, b2:Two:PAPER", books(follower));
        assertNotNull(follower.lastCurrent());

        VersionId version = commit(library -> set(book(library, "b1"), "title", "Eins"));

        Change change = next();
        assertEquals(version, change.version());
        assertEquals(version, follower.version());
        assertEquals("b1:Eins:PAPER, b2:Two:PAPER", books(follower));
        assertEquals(Set.of("b1"), change.elementIds());
        assertEquals(Set.of("Book"), types(change));
        assertNull(follower.problem());
    }

    @Test
    void aChangeNamesWhatWasCreatedMovedAndDeleted() throws Exception {
        EmfFollower follower = open(follower());

        commit(library -> add(library, "Three"));
        Change created = next();
        String third = follower.read(model -> model.id(books(model.resource().getContents().get(0)).get(2)));
        assertEquals(Set.of("lib", third), created.elementIds());
        assertEquals(Set.of("Library", "Book"), types(created));

        commit(library -> books(library).move(0, 2));
        Change moved = next();
        assertTrue(moved.elementIds().contains("lib"), moved::toString);
        assertEquals(third + ":Three:PAPER, b1:One:PAPER, b2:Two:PAPER", books(follower));

        commit(library -> EcoreUtil.delete(book(library, "b1")));
        Change deleted = next();
        assertTrue(deleted.elementIds().contains("b1"), deleted::toString);
        assertTrue(types(deleted).contains("Book"), deleted::toString);
        assertEquals(third + ":Three:PAPER, b2:Two:PAPER", books(follower));

        commit(library -> {
            EObject book = EcoreUtil.create(books(library).get(0).eClass());
            parts(book).add(EcoreUtil.create(book.eClass()));
            books(library).add(book);
        });
        Change nested = next();
        String part = follower.read(model -> model.id(
                parts(books(model.resource().getContents().get(0)).get(2)).get(0)));
        assertTrue(nested.elementIds().contains(part), nested::toString);

        commit(library -> EcoreUtil.delete(books(library).get(2)));
        Change withItsPart = next();
        assertTrue(withItsPart.elementIds().contains(part), withItsPart::toString);
        assertEquals(third + ":Three:PAPER, b2:Two:PAPER", books(follower));
    }

    @Test
    void anEnumValueOfTheApplicationIsShown() throws Exception {
        EmfFollower follower = open(follower());

        commit(library -> set(book(library, "b2"), "format", format(library, "AUDIO")));

        next();
        assertEquals("b1:One:PAPER, b2:Two:AUDIO", books(follower));
    }

    @Test
    void commitsInQuickSuccessionAreOneUpdateIfAsked() throws Exception {
        EmfFollower follower = open(follower().askingEvery(NEVER).waitingForMore(Duration.ofSeconds(2)));
        awaitListening(follower);
        VersionId before = follower.version();

        commit(library -> set(book(library, "b1"), "title", "Uno"));
        VersionId last = commit(library -> set(book(library, "b2"), "title", "Dos"));

        Change change = next();
        assertEquals(before, change.previous());
        assertEquals(last, change.version());
        assertEquals(Set.of("b1", "b2"), change.elementIds());
    }

    @Test
    void aReaderSeesOneVersionWhileOthersCommit() throws Exception {
        EmfFollower follower = open(follower());
        AtomicBoolean done = new AtomicBoolean();
        BlockingQueue<String> torn = new LinkedBlockingQueue<>();
        AtomicInteger reads = new AtomicInteger();
        List<Thread> readers = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Thread reader = new Thread(() -> {
                while (!done.get()) {
                    follower.read(model -> {
                        EObject library = model.resource().getContents().get(0);
                        Object first = get(book(library, "b1"), "title");
                        Object second = get(book(library, "b2"), "title");
                        VersionId version = model.version();
                        if (!version.value().equals("v0") && !first.equals(second)) {
                            torn.add(version + ": " + first + ", " + second);
                        }
                        return reads.incrementAndGet();
                    });
                }
            });
            reader.start();
            readers.add(reader);
        }
        try {
            VersionId last = null;
            for (int i = 0; i < 20; i++) {
                String title = "round " + i;
                last = commit(library -> {
                    set(book(library, "b1"), "title", title);
                    set(book(library, "b2"), "title", title);
                });
            }
            VersionId newest = last;
            await("the last commit", () -> newest.equals(follower.version()));
        } finally {
            done.set(true);
            for (Thread reader : readers) {
                reader.join();
            }
        }
        assertEquals(List.of(), List.copyOf(torn));
        assertTrue(reads.get() > 0);
    }

    @Test
    void refreshAndCloseAreRefusedInsideARead() {
        EmfFollower follower = open(follower());

        follower.read(model -> assertThrows(IllegalStateException.class, follower::refresh));
        follower.read(model -> assertThrows(IllegalStateException.class, follower::close));
        follower.close();

        assertThrows(IllegalStateException.class, follower::refresh);
        assertEquals("b1:One:PAPER, b2:Two:PAPER", books(follower), "still readable");
    }

    @Test
    void aFailingListenerDoesNotStopIt() throws Exception {
        AtomicInteger heard = new AtomicInteger();
        EmfFollower follower = open(follower().telling(new EmfFollower.Listener() {
            @Override
            public void changed(EmfFollower source, Change change) {
                source.read(model -> model.version());
                heard.incrementAndGet();
                throw new IllegalStateException("the listener's own");
            }
        }));

        commit(library -> set(book(library, "b1"), "title", "Eins"));
        await("the first", () -> heard.get() == 1);
        commit(library -> set(book(library, "b1"), "title", "Uno"));
        await("the second", () -> heard.get() == 2);
        assertNull(follower.problem());
    }

    // --- the server goes and comes ---

    @Test
    void aRestartedServerIsFollowedAgainWithANewSession() throws Exception {
        EmfFollower follower = open(follower().askingEvery(NEVER));
        awaitListening(follower);
        Instant before = follower.lastCurrent();
        down();
        assertThrows(RuntimeException.class, follower::refresh);
        assertNotNull(follower.problem());
        assertEquals(before, follower.lastCurrent());
        assertEquals("b1:One:PAPER, b2:Two:PAPER", books(follower));

        up();
        commit(library -> set(book(library, "b1"), "title", "Eins"));

        await("the commit", () -> books(follower).startsWith("b1:Eins"));
        await("no problem", () -> follower.problem() == null);
    }

    @Test
    void aServerRestoredToAnOlderVersionIsShownAsItIs() throws Exception {
        commit(library -> set(book(library, "b1"), "title", "Lost"));
        EmfFollower follower = open(follower());
        assertTrue(books(follower).startsWith("b1:Lost"));

        restoreTo(engine -> { });

        Change change = next();
        assertTrue(change.reloaded());
        assertEquals("v0", change.version().value());
        assertEquals("b1:One:PAPER, b2:Two:PAPER", books(follower));
    }

    @Test
    void anotherHistoryWithTheSameVersionNumbersIsNoticed() throws Exception {
        commit(library -> set(book(library, "b1"), "title", "Mine"));
        EmfFollower follower = open(follower());

        restoreTo(engine -> commit(library -> set(book(library, "b2"), "title", "Theirs")));

        Change change = next();
        assertTrue(change.reloaded());
        assertEquals(change.previous(), change.version(), "the same number, another version");
        assertEquals("b1:One:PAPER, b2:Theirs:PAPER", books(follower));
    }

    @Test
    void anotherProjectOfTheSameNameIsNoticed() throws Exception {
        EmfFollower follower = open(follower());
        InMemoryProject another = seed();
        another.element(ModelElementId.fromString("b1")).setAttribute("title", "Another");

        down();
        engine = new VersioningEngine(new InMemoryPersistenceProvider());
        new RepositoryService(engine).share(P, another, LOG, V1_URI);
        up();

        assertTrue(next().reloaded());
        assertEquals("v0", follower.version().value(), "only its first state tells them apart");
        assertEquals("b1:Another:PAPER, b2:Two:PAPER", books(follower));
    }

    @Test
    void aModelThatWentWrongIsLoadedAgain() throws Exception {
        EmfFollower follower = open(follower());
        // What readers must not do. The next change to b1 has nothing to change.
        follower.read(model -> {
            EcoreUtil.delete(book(model.resource().getContents().get(0), "b1"));
            return null;
        });

        VersionId version = commit(library -> EcoreUtil.delete(book(library, "b1")));
        await("the version", () -> version.equals(follower.version()));
        commit(library -> set(book(library, "b2"), "title", "Zwei"));

        await("the server's model", () -> books(follower).equals("b2:Zwei:PAPER"));
        assertNull(follower.problem());
    }

    @Test
    void aModelThatDiffersFromTheServersIsLoadedAgain() throws Exception {
        down();
        engine = new VersioningEngine(new InMemoryPersistenceProvider(), 1); // a digest with every version
        share(engine -> { });
        up();
        EmfFollower follower = open(follower());
        // Again what readers must not do, and no change of the server's touches it.
        follower.read(model -> {
            set(book(model.resource().getContents().get(0), "b1"), "title", "Wrong");
            return null;
        });

        commit(library -> set(book(library, "b2"), "title", "Zwei"));

        await("the server's model", () -> books(follower).equals("b1:One:PAPER, b2:Zwei:PAPER"));
    }

    @Test
    void aChangeThatCannotBeAppliedIsNeverSeenHalfDone() throws Exception {
        EmfFollower follower = open(follower().askingEvery(NEVER));
        awaitListening(follower);
        // The second of the two operations sets a value the application's metamodel doesn't have for the moment.
        EEnumLiteral audio = ((EEnum) metamodel.getEClassifier("Format")).getEEnumLiteral("AUDIO");
        audio.setName("TAPE");
        audio.setLiteral("TAPE");
        try {
            EPackage own = metamodel(V1_URI);
            commitThrough(own, library -> {
                set(book(library, "b1"), "title", "Half done");
                set(book(library, "b1"), "format", format(library, "AUDIO"));
            });
            await("the failure", () -> follower.problem() != null);
            assertThrows(IllegalStateException.class, () -> follower.read(EmfFollower.Model::version));
        } finally {
            audio.setName("AUDIO");
            audio.setLiteral("AUDIO");
        }
        follower.refresh();
        assertEquals("b1:Half done:AUDIO, b2:Two:PAPER", books(follower));
    }

    // --- refusals ---

    @Test
    void aChangedPasswordIsNotTriedOverAndOver() throws Exception {
        EmfFollower follower = open(follower().askingEvery(Duration.ofMillis(100)));
        down();
        readersPassword = "changed";
        up();

        await("the refusal", () -> follower.problem() instanceof AuthenticationException);
        Thread.sleep(500); // for a try of the event stream that was under way
        int tried = logins.get();
        Thread.sleep(6000);
        assertEquals(tried, logins.get(), "tries with the old password");
        assertEquals("b1:One:PAPER, b2:Two:PAPER", books(follower));
    }

    @Test
    void itGoesOnOnceARefreshSucceedsAfterARefusal() throws Exception {
        EmfFollower follower = open(follower());
        grants.revoke(P, "reader");
        assertThrows(AccessDeniedException.class, follower::refresh);
        assertInstanceOf(AccessDeniedException.class, follower.problem());

        grants.grant(P, "reader", Role.READER);
        follower.refresh();
        assertNull(follower.problem());
        commit(library -> set(book(library, "b1"), "title", "Eins"));

        await("the commit", () -> books(follower).startsWith("b1:Eins"));
    }

    @Test
    void aDeletedProjectIsToldAndItsLastModelKept() throws Exception {
        EmfFollower follower = open(follower());

        signedInAsWriter().deleteProject(P, P);

        await("told", () -> deletions.get() == 1);
        assertInstanceOf(ProjectNotFoundException.class, follower.problem());
        assertThrows(ProjectNotFoundException.class, follower::refresh);
        assertEquals("b1:One:PAPER, b2:Two:PAPER", books(follower));
        assertEquals(1, deletions.get());
    }

    @Test
    void aProjectTheUserMayNoLongerReadIsNotTakenForDeleted() throws Exception {
        EmfFollower follower = open(follower());

        grants.revoke(P, "reader");
        signedInAsWriter().deleteProject(P, P);

        await("the refusal", () -> follower.problem() instanceof AccessDeniedException);
        assertEquals("b1:One:PAPER, b2:Two:PAPER", books(follower));
        assertEquals(0, deletions.get());
    }

    @Test
    void aProjectThatIsNotThereCannotBeOpened() {
        assertThrows(ProjectNotFoundException.class,
                () -> open(EmfFollower.of(signedInAsWriter(), "nothing", metamodel)));
    }

    @Test
    void anUpgradedProjectKeepsItsLastModel() throws Exception {
        EmfFollower follower = open(follower());

        upgrade();
        commitThrough(metamodel(V2_URI), library -> set(book(library, "b1"), "title", "In the new metamodel"));

        await("the refusal", () -> follower.problem() != null);
        assertEquals("b1:One:PAPER, b2:Two:PAPER", books(follower));
        assertTrue(changes.isEmpty());
    }

    @Test
    void anotherProjectOfAnotherMetamodelIsNotTaken() throws Exception {
        EmfFollower follower = open(follower());

        down();
        engine = new VersioningEngine(new InMemoryPersistenceProvider());
        InMemoryProject another = seed();
        another.element(ModelElementId.fromString("b1")).setAttribute("title", "Another");
        new RepositoryService(engine).share(P, another, LOG, V2_URI);
        up();

        await("the refusal", () -> follower.problem() instanceof MetamodelNotAcceptedException);
        assertEquals("b1:One:PAPER, b2:Two:PAPER", books(follower));
    }

    @Test
    void onlyAnAcceptedMetamodelIsOpened() {
        MetamodelNotAcceptedException refused = assertThrows(MetamodelNotAcceptedException.class,
                () -> open(follower().accepting(V2_URI::equals)));

        assertEquals(V1_URI, refused.metamodelId());
    }

    // --- the folder ---

    @Test
    void itStartsFromItsFolderWhileTheServerIsDown() throws Exception {
        VersionId kept = commit(library -> set(book(library, "b1"), "format", format(library, "AUDIO")));
        open(follower().keptIn(dir)).close();
        down();

        EmfFollower follower = open(follower().keptIn(dir));
        assertEquals("b1:One:AUDIO, b2:Two:PAPER", books(follower));
        assertEquals(kept, follower.version());
        assertNotNull(follower.problem());
        assertNull(follower.lastCurrent(), "not known to be current");

        up();
        commit(library -> set(book(library, "b2"), "title", "Zwei"));
        Change change = next();
        assertTrue(!change.reloaded(), "only what was new was fetched");
        assertEquals("b1:One:AUDIO, b2:Zwei:PAPER", books(follower));
    }

    @Test
    void aFolderOfAnotherHistoryIsNotBelieved() throws Exception {
        commit(library -> set(book(library, "b1"), "title", "Mine"));
        open(follower().keptIn(dir)).close();
        restoreTo(engine -> commit(library -> set(book(library, "b2"), "title", "Theirs")));

        assertEquals("b1:One:PAPER, b2:Theirs:PAPER", books(open(follower().keptIn(dir))));
    }

    @Test
    void aFolderFromBeforeAnUpgradeIsLoadedAgain() throws Exception {
        open(follower().keptIn(dir)).close();
        upgrade();
        commitThrough(metamodel(V2_URI), library -> set(book(library, "b1"), "title", "Eins"));

        assertEquals("b1:Eins:PAPER, b2:Two:PAPER", books(open(follower().keptIn(dir))));
    }

    @Test
    void aDamagedFileIsFetchedAgain() throws Exception {
        open(follower().keptIn(dir)).close();
        try (Stream<Path> files = Files.list(dir)) {
            Path model = files.filter(f -> f.getFileName().toString().startsWith("model-")).findFirst().orElseThrow();
            Files.writeString(model, Files.readString(model).replace("One", "0ne"));
        }

        assertEquals("b1:One:PAPER, b2:Two:PAPER", books(open(follower().keptIn(dir))));

        followers.forEach(EmfFollower::close);
        try (Stream<Path> files = Files.list(dir)) {
            assertEquals(4, files.count(), "the damaged files were replaced");
        }
        down();
        assertEquals("b1:One:PAPER, b2:Two:PAPER", books(open(follower().keptIn(dir))));
    }

    @Test
    void aDamagedFileIsNotShownWithoutTheServer() throws Exception {
        open(follower().keptIn(dir)).close();
        try (Stream<Path> files = Files.list(dir)) {
            Path model = files.filter(f -> f.getFileName().toString().startsWith("model-")).findFirst().orElseThrow();
            Files.writeString(model, Files.readString(model).replace("One", "0ne"));
        }
        down();

        assertThrows(RuntimeException.class, () -> open(follower().keptIn(dir)));
    }

    @Test
    void aFolderHasOneFollower() throws Exception {
        EmfFollower first = open(follower().keptIn(dir));
        assertThrows(FollowerFolderException.class, () -> open(follower().keptIn(dir)));
        first.close();
        open(follower().keptIn(dir));

        Path file = Files.writeString(dir.resolve("a file"), "");
        assertThrows(FollowerFolderException.class, () -> open(follower().keptIn(file)));
    }

    // --- the server ---

    private AclAuthorizationStrategy grants;

    private void up() {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy()
                .addUser("writer", "writes").addUser("reader", readersPassword);
        SessionManager sessions = new SessionManager(credentials -> {
            if (credentials.username().equals("reader")) {
                logins.incrementAndGet();
            }
            return users.authenticate(credentials);
        });
        InMemoryNotificationTransport events = new InMemoryNotificationTransport();
        grants = new AclAuthorizationStrategy();
        grants.grant(P, "writer", Role.ADMIN);
        grants.grant(P, "reader", Role.READER);
        grants.grant("nothing", "writer", Role.ADMIN);
        server = new RepositoryHttpServer(new SecuredRepositoryService(
                new RepositoryService(engine).withNotifications(events), sessions, grants), sessions, port)
                .withWorkerThreads(12).withNotifications(events).start();
        port = server.port();
    }

    private void down() {
        if (server != null) {
            server.stop();
            server = null;
        }
    }

    private void restoreTo(Consumer<VersioningEngine> then) {
        down();
        engine = new VersioningEngine(new InMemoryPersistenceProvider());
        share(then);
        up();
    }

    private void share(Consumer<VersioningEngine> then) {
        new RepositoryService(engine).share(P, seed(), LOG, V1_URI);
        then.accept(engine);
    }

    private static final LogMessage LOG = new LogMessage("writer", Instant.ofEpochSecond(1), "seed");

    private void upgrade() {
        MaintenanceMode maintenance = new MaintenanceMode();
        maintenance.enter(P);
        new MigrationService(engine, maintenance).migrate(P, Branch.DEFAULT, new MigrationStrategy() {
            @Override
            public Project migrate(Project state) {
                return state;
            }

            @Override
            public Optional<String> targetMetamodelId() {
                return Optional.of(V2_URI);
            }
        }, LOG);
    }

    private VersionId commit(Consumer<EObject> edit) {
        return commitThrough(metamodel, edit);
    }

    /** In process, so that it works while no server runs; a running one hears of it through the engine's service. */
    private VersionId commitThrough(EPackage as, Consumer<EObject> edit) {
        ServerConnection connection = server == null
                ? com.humanfactor.emf.repository.cli.InProcessServerConnection.of(new RepositoryService(engine))
                : ServerConnection.http(signedInAsWriter());
        EmfWorkspaceProject writer = EmfWorkspace.of(connection, "writer", java.time.Clock.systemUTC())
                .declaring(as.getNsURI()).checkout(P, as);
        try {
            edit.accept(writer.resource().getContents().get(0));
            writer.push("an edit");
            return writer.baseVersion();
        } finally {
            writer.close();
        }
    }

    private RepositoryHttpClient client() {
        return new RepositoryHttpClient(URI.create("http://localhost:" + port), HttpClient.newHttpClient());
    }

    private RepositoryHttpClient signedInAsWriter() {
        RepositoryHttpClient client = client();
        client.login("writer", "writes");
        return client;
    }

    // --- the follower ---

    private EmfFollower.Builder follower() {
        return EmfFollower.of(client(), P, metamodel).signingInAs("reader", "reads").askingEvery(Duration.ofMillis(200))
                .telling(new EmfFollower.Listener() {
                    @Override
                    public void changed(EmfFollower follower, Change change) {
                        assertSame(change.version(), follower.read(EmfFollower.Model::version));
                        changes.add(change);
                    }

                    @Override
                    public void deleted(EmfFollower follower) {
                        deletions.incrementAndGet();
                    }
                });
    }

    private EmfFollower open(EmfFollower.Builder with) {
        EmfFollower follower = with.open();
        followers.add(follower);
        return follower;
    }

    /** With no other reason to ask, a commit is only heard of once the follower listens. */
    private void awaitListening(EmfFollower follower) throws InterruptedException {
        VersionId version = commit(library -> set(book(library, "b1"), "title", "Listening?"));
        assertEquals(version, next().version());
        commit(library -> set(book(library, "b1"), "title", "One"));
        next();
    }

    private Change next() throws InterruptedException {
        Change change = changes.poll(30, TimeUnit.SECONDS);
        assertNotNull(change, "no change");
        return change;
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < end, () -> "waited in vain for " + what);
            Thread.sleep(10);
        }
    }

    private static String books(EmfFollower follower) {
        return follower.read(model -> books(model.resource().getContents().get(0)).stream()
                .map(book -> model.id(book) + ":" + get(book, "title") + ":" + get(book, "format"))
                .collect(Collectors.joining(", ")));
    }

    private static Set<String> types(Change change) {
        return change.types().stream().map(EClass::getName).collect(Collectors.toSet());
    }

    // --- the model ---

    @SuppressWarnings("unchecked")
    private static EList<EObject> books(EObject library) {
        return (EList<EObject>) get(library, "books");
    }

    @SuppressWarnings("unchecked")
    private static EList<EObject> parts(EObject book) {
        return (EList<EObject>) get(book, "parts");
    }

    private static EObject book(EObject library, String id) {
        Resource resource = library.eResource();
        return resource.getEObject(id);
    }

    private static Object get(EObject object, String feature) {
        return object.eGet(object.eClass().getEStructuralFeature(feature));
    }

    private static void set(EObject object, String feature, Object value) {
        object.eSet(object.eClass().getEStructuralFeature(feature), value);
    }

    private static Object format(EObject library, String name) {
        EDataType type = (EDataType) library.eClass().getEPackage().getEClassifier("Format");
        return type.getEPackage().getEFactoryInstance().createFromString(type, name);
    }

    private static void add(EObject library, String title) {
        EObject book = EcoreUtil.create((EClass) library.eClass().getEPackage().getEClassifier("Book"));
        set(book, "title", title);
        books(library).add(book);
    }

    private static InMemoryProject seed() {
        InMemoryProject seed = new InMemoryProject();
        ModelElementId first = ModelElementId.fromString("b1");
        ModelElementId second = ModelElementId.fromString("b2");
        InMemoryModelElement library = new InMemoryModelElement(ModelElementId.fromString("lib"), "Library");
        library.references("books").addAll(List.of(first, second));
        seed.addElement(library);
        for (ModelElementId id : List.of(first, second)) {
            InMemoryModelElement book = new InMemoryModelElement(id, "Book");
            book.setAttribute("title", id == first ? "One" : "Two");
            seed.addElement(book);
        }
        return seed;
    }

    private static EPackage metamodel(String nsUri) {
        EcoreFactory f = EcoreFactory.eINSTANCE;
        EPackage p = f.createEPackage();
        p.setName("library");
        p.setNsPrefix("library");
        p.setNsURI(nsUri);
        EEnum format = f.createEEnum();
        format.setName("Format");
        for (String name : List.of("PAPER", "AUDIO")) {
            EEnumLiteral literal = f.createEEnumLiteral();
            literal.setName(name);
            literal.setValue(format.getELiterals().size());
            format.getELiterals().add(literal);
        }
        EClass library = f.createEClass();
        library.setName("Library");
        EClass book = f.createEClass();
        book.setName("Book");
        EAttribute title = f.createEAttribute();
        title.setName("title");
        title.setEType(EcorePackage.Literals.ESTRING);
        EAttribute kind = f.createEAttribute();
        kind.setName("format");
        kind.setEType(format);
        book.getEStructuralFeatures().addAll(List.of(title, kind));
        EReference parts = f.createEReference();
        parts.setName("parts");
        parts.setEType(book);
        parts.setContainment(true);
        parts.setUpperBound(-1);
        book.getEStructuralFeatures().add(parts);
        EReference books = f.createEReference();
        books.setName("books");
        books.setEType(book);
        books.setContainment(true);
        books.setUpperBound(-1);
        library.getEStructuralFeatures().add(books);
        p.getEClassifiers().addAll(List.of(format, library, book));
        return p;
    }
}
