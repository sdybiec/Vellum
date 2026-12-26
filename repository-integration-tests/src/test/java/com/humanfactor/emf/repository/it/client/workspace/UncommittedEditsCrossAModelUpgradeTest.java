package com.humanfactor.emf.repository.it.client.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.admin.health.MaintenanceMode;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.cli.InProcessServerConnection;
import com.humanfactor.emf.repository.client.workspace.ServerConnection;
import com.humanfactor.emf.repository.clientkit.emf.EmfModelMapper;
import com.humanfactor.emf.repository.clientkit.emf.workspace.CarriedAcross;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspace;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspaceProject;
import com.humanfactor.emf.repository.clientkit.emf.workspace.KeptCopy;
import com.humanfactor.emf.repository.clientkit.emf.workspace.UpgradeNotCarriedException;
import com.humanfactor.emf.repository.clientkit.emf.workspace.UpgradeNotCarriedException.Reason;
import com.humanfactor.emf.repository.drift.ProjectDigest;
import com.humanfactor.emf.repository.merge.AbortOnHardConflictPolicy;
import com.humanfactor.emf.repository.merge.HeadlessMergePolicy;
import com.humanfactor.emf.repository.merge.PreferLocalPolicy;
import com.humanfactor.emf.repository.migration.MigrationService;
import com.humanfactor.emf.repository.migration.MigrationStrategy;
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

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.function.UnaryOperator;

import org.eclipse.emf.common.util.EList;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EDataType;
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
 * Uncommitted edits in a copy kept before the project's model was upgraded are brought to the upgraded project (design
 * note {@code clients-across-a-model-upgrade.md}, step 3).
 *
 * <p>The upgrade here does the three things that tell the approach from renaming features in recorded operations: it
 * renames one ({@code title} to {@code name}), computes one ({@code minutes} from {@code hours}) and drops one
 * ({@code note}).
 */
class UncommittedEditsCrossAModelUpgradeTest {

    private static final String P = "library";
    private static final EPackage V1 = metamodel("http://example.org/crossing/1.0.0", "title", "hours", "note");
    private static final EPackage V2 = metamodel("http://example.org/crossing/2.0.0", "name", "minutes", null);
    private static final EPackage V3 = metamodel("http://example.org/crossing/3.0.0", "name", "minutes", null);
    private static final LogMessage LOG = new LogMessage("operator", Instant.EPOCH, "upgrade");

    @TempDir
    Path dir;

    private VersioningEngine engine;
    private RepositoryService service;

    @BeforeEach
    void setUp() {
        engine = new VersioningEngine(new InMemoryPersistenceProvider());
        service = new RepositoryService(engine);
    }

    // --- what is carried ---

    @Test
    void editsAreCarriedInTheNewModelsTermsAndCommit() {
        KeptCopy kept = shareAndKeep(conn(), library -> {
            set(book(library, "b1"), "title", "One, revised");
            set(book(library, "b1"), "hours", 3);
            add(library, "b9", "Nine", 9);
            EcoreUtil.delete(book(library, "b2"));
            books(library).move(0, book(library, "b3"));
        });
        upgrade(toV2());

        CarriedAcross carried = carry(conn(), kept, abort());

        EmfWorkspaceProject mine = carried.project();
        assertEquals(Set.of(), carried.withoutEffect());
        assertEquals(List.of("b3:Three:180", "b1:One, revised:180", "b9:Nine:540"), booksOf(mine, V2));
        assertTrue(mine.dirty());
        mine.push("carried");
        assertEquals(List.of("b3:Three:180", "b1:One, revised:180", "b9:Nine:540"),
                booksOf(at(V2).checkout(P, V2), V2), "what another user checks out");
    }

    @Test
    void theyAreCarriedOverHttpToo() {
        SessionManager sessions = new SessionManager(new InMemoryAuthenticationStrategy().addUser("alice", "pw"));
        RepositoryHttpServer http = new RepositoryHttpServer(
                new SecuredRepositoryService(service, sessions, new AclAuthorizationStrategy()), sessions, 0).start();
        try {
            RepositoryHttpClient client = new RepositoryHttpClient(
                    URI.create("http://localhost:" + http.port()), HttpClient.newHttpClient());
            client.login("alice", "pw");
            ServerConnection conn = ServerConnection.http(client);
            KeptCopy kept = shareAndKeep(conn, library -> set(book(library, "b1"), "title", "mine"));
            upgrade(toV2());

            EmfWorkspaceProject mine = carry(conn, kept, abort()).project();

            assertEquals("b1:mine:60", booksOf(mine, V2).get(0));
            mine.push("carried");
        } finally {
            http.stop();
        }
    }

    @Test
    void otherUsersChangesFromBothSidesOfTheUpgradeArriveToo() {
        KeptCopy kept = shareAndKeep(conn(), library -> set(book(library, "b1"), "title", "mine"));
        EmfWorkspaceProject before = at(V1).checkout(P, V1);
        before.edit(r -> set(book(root(r), "b2"), "title", "theirs, before"));
        before.push("before the upgrade");
        upgrade(toV2());
        EmfWorkspaceProject after = at(V2).checkout(P, V2);
        after.edit(r -> set(book(root(r), "b3"), "name", "theirs, after"));
        after.push("after the upgrade");

        EmfWorkspaceProject mine = carry(conn(), kept, abort()).project();
        mine.update();

        assertEquals(List.of("b1:mine:60", "b2:theirs, before:120", "b3:theirs, after:180"), booksOf(mine, V2));
        mine.push("carried");
    }

    @Test
    void aCarriedCopyResumesLikeAnyOther() {
        KeptCopy kept = shareAndKeep(conn(), library -> set(book(library, "b1"), "title", "mine"));
        upgrade(toV2());
        EmfWorkspaceProject mine = carry(conn(), kept, abort()).project();
        KeptCopy again = mine.keepWithPending(dir.resolve("again.xmi"));
        mine.close();

        EmfWorkspaceProject resumed = at(V2).resume(P, V2, again).project();

        assertTrue(resumed.dirty());
        assertEquals("b1:mine:60", booksOf(resumed, V2).get(0));
        resumed.push("carried, a session later");
    }

    /** The merge before the upgrade is one of the workspace's own, so what it asks about is the workspace's to choose. */
    @Test
    void theMergeBeforeTheUpgradeAsksOnlyAboutTheKeyedListsTheWorkspaceChose() {
        EPackage keyed = EcoreUtil.copy(V1);
        EClass book = (EClass) keyed.getEClassifier("Book");
        ((EReference) ((EClass) keyed.getEClassifier("Library")).getEStructuralFeature("books")).getEKeys()
                .add((EAttribute) book.getEStructuralFeature("title"));
        EmfWorkspaceProject mine = at(keyed).share(P, seed(), keyed, "seed");
        mine.edit(r -> set(book(root(r), "b1"), "title", "Same"));
        KeptCopy kept = mine.keepWithPending(dir.resolve("mine.xmi"));
        EmfWorkspaceProject before = at(keyed).checkout(P, keyed);
        before.edit(r -> set(book(root(r), "b2"), "title", "Same"));
        before.push("theirs, before the upgrade");
        upgrade(toV2());

        UpgradeNotCarriedException asked = assertThrows(UpgradeNotCarriedException.class,
                () -> at(V2).carryAcrossUpgrade(P, keyed, V2, kept, toV2(), abort()));
        assertEquals(Reason.CONFLICT, asked.reason());

        EmfWorkspaceProject carried = at(V2).askingAboutDuplicatesIn(list -> false)
                .carryAcrossUpgrade(P, keyed, V2, kept, toV2(), abort()).project();
        assertEquals(List.of("b1:Same:60", "b2:Same:120", "b3:Three:180"), booksOf(carried, V2));
    }

    /** An upgrade from before the copy was kept is behind it: only the one since counts. */
    @Test
    void anEarlierUpgradeIsNotInTheWay() {
        at(V1).share(P, seed(), V1, "seed").close();
        upgrade(toV2());
        EmfWorkspaceProject second = at(V2).checkout(P, V2);
        second.edit(r -> set(book(root(r), "b1"), "name", "mine"));
        KeptCopy kept = second.keepWithPending(dir.resolve("second.xmi"));
        migrate(state -> state, V3);

        EmfWorkspaceProject mine =
                at(V3).carryAcrossUpgrade(P, V2, V3, kept, state -> state, abort()).project();

        assertEquals("b1:mine:60", booksOf(mine, V3).get(0));
        mine.push("carried");
    }

    @Test
    void attachmentsAreCarried() {
        EmfWorkspaceProject seeded = at(V1).share(P, seed(), V1, "seed");
        seeded.files().addFile("", "kept.pdf", "hash-kept", 1, "application/pdf");
        ModelElementId removed = seeded.files().addFile("", "removed.pdf", "hash-removed", 2, "application/pdf").id();
        seeded.push("two attachments");
        seeded.files().remove(removed);
        seeded.files().addFile("", "added.pdf", "hash-added", 3, "application/pdf");
        KeptCopy kept = seeded.keepWithPending(dir.resolve("mine.xmi"));
        upgrade(toV2());

        EmfWorkspaceProject mine = carry(conn(), kept, abort()).project();
        mine.push("carried");

        assertEquals(Set.of("hash-kept", "hash-added"), at(V2).checkout(P, V2).files().referencedHashes());
    }

    @Test
    void aCopyWithNothingUncommittedOpensAtTheUpgradedVersionWithNothingPending() {
        KeptCopy kept = shareAndKeep(conn(), library -> { });
        upgrade(toV2());

        CarriedAcross carried = carry(conn(), kept, abort());

        assertFalse(carried.project().dirty());
        assertEquals("b1:One:60", booksOf(carried.project(), V2).get(0));
    }

    // --- what is not, and is said ---

    @Test
    void anEditToADroppedFeatureIsReported() {
        KeptCopy kept = shareAndKeep(conn(), library -> {
            set(book(library, "b1"), "note", "lost");
            set(book(library, "b2"), "title", "kept");
        });
        upgrade(toV2());

        CarriedAcross carried = carry(conn(), kept, abort());

        assertEquals(Set.of(ModelElementId.fromString("b1")), carried.withoutEffect());
        assertEquals("b2:kept:120", booksOf(carried.project(), V2).get(1));
    }

    @Test
    void aConflictFromBeforeTheUpgradeIsRefusedUnlessThePolicyDecidesIt() {
        KeptCopy kept = shareAndKeep(conn(), library -> set(book(library, "b1"), "title", "mine"));
        EmfWorkspaceProject theirs = at(V1).checkout(P, V1);
        theirs.edit(r -> set(book(root(r), "b1"), "title", "theirs"));
        theirs.push("theirs");
        upgrade(toV2());

        assertNotCarried(Reason.CONFLICT, kept, abort(), toV2());

        assertEquals("b1:mine:60", booksOf(carry(conn(), kept, new PreferLocalPolicy()).project(), V2).get(0));
    }

    @Test
    void anotherUpgradeThanTheServersIsRefused() {
        KeptCopy kept = shareAndKeep(conn(), library -> set(book(library, "b1"), "title", "mine"));
        upgrade(toV2());
        UnaryOperator<Project> wrong = state -> {
            Project out = toV2().apply(state);
            out.element(ModelElementId.fromString("b3")).setAttribute("minutes", 1);
            return out;
        };

        UpgradeNotCarriedException refused = assertNotCarried(Reason.UPGRADES_DIFFER, kept, abort(), wrong);

        assertTrue(refused.getMessage().contains("b3"), "it says where: " + refused.getMessage());
    }

    @Test
    void theOtherReasonsAreToldApart() {
        KeptCopy kept = shareAndKeep(conn(), library -> set(book(library, "b1"), "title", "mine"));
        assertNotCarried(Reason.NOT_UPGRADED, kept, abort(), toV2());
        upgrade(toV2());
        assertEquals(Reason.NOT_THIS_UPGRADE, assertThrows(UpgradeNotCarriedException.class,
                () -> at(V3).carryAcrossUpgrade(P, V1, V3, kept, toV2(), abort())).reason());
        migrate(state -> state, V3);
        assertNotCarried(Reason.NOT_THIS_UPGRADE, kept, abort(), toV2());
        KeptCopy elsewhere = new KeptCopy(P, kept.version(), kept.file(), "another|history");
        assertNotCarried(Reason.DIFFERENT_HISTORY, elsewhere, abort(), toV2());
    }

    // --- any edits ---

    /**
     * Whatever the user did, committing the carried edits makes the head exactly what upgrading the user's model would have
     * made: the property the approach is chosen for.
     */
    @Test
    void whateverTheEditsTheHeadIsTheUsersModelUpgraded() {
        for (int seed = 0; seed < 60; seed++) {
            setUp();
            Random random = new Random(seed);
            EmfWorkspaceProject old = at(V1).share(P, seed(), V1, "seed");
            int edits = 1 + random.nextInt(25);
            for (int i = 0; i < edits; i++) {
                int n = i;
                old.edit(r -> randomEdit(root(r), random, n));
            }
            Project expected = normalized(toV2().apply(old.model()));
            KeptCopy kept = old.keepWithPending(dir.resolve("seed-" + seed + ".xmi"));
            old.close();
            upgrade(toV2());

            EmfWorkspaceProject mine = carry(conn(), kept, abort()).project();
            assertEquals(ProjectDigest.of(expected), ProjectDigest.of(mine.model()), "shown, seed " + seed);
            if (mine.dirty()) {
                mine.push("carried");
            }
            assertEquals(ProjectDigest.of(expected), ProjectDigest.of(at(V2).checkout(P, V2).model()), "head, seed " + seed);
            mine.close();
        }
    }

    private static void randomEdit(EObject library, Random random, int n) {
        EList<EObject> books = books(library);
        EObject any = books.isEmpty() ? null : books.get(random.nextInt(books.size()));
        switch (any == null ? 0 : random.nextInt(8)) {
            case 0 -> add(library, "new-" + n, "New " + n, random.nextInt(5));
            case 1 -> set(any, "title", random.nextBoolean() ? null : "T" + random.nextInt(4));
            case 2 -> set(any, "hours", random.nextInt(4));
            case 3 -> set(any, "note", "N" + random.nextInt(4));
            case 4 -> books.move(random.nextInt(books.size()), any);
            case 5 -> EcoreUtil.delete(any);
            case 6 -> set(any, "sequel", books.get(random.nextInt(books.size())));
            default -> set(any, "sequel", null);
        }
    }

    // --- fixture ---

    private ServerConnection conn() {
        return InProcessServerConnection.of(service);
    }

    private EmfWorkspace at(EPackage metamodel) {
        return EmfWorkspace.of(conn()).declaring(metamodel.getNsURI());
    }

    private static HeadlessMergePolicy abort() {
        return new AbortOnHardConflictPolicy();
    }

    private CarriedAcross carry(ServerConnection conn, KeptCopy kept, HeadlessMergePolicy policy) {
        return EmfWorkspace.of(conn).declaring(V2.getNsURI()).carryAcrossUpgrade(P, V1, V2, kept, toV2(), policy);
    }

    /** Refused for {@code reason}, and the user can still open the copy and read the edit. */
    private UpgradeNotCarriedException assertNotCarried(Reason reason, KeptCopy kept, HeadlessMergePolicy policy,
                                                        UnaryOperator<Project> upgrade) {
        UpgradeNotCarriedException refused = assertThrows(UpgradeNotCarriedException.class,
                () -> at(V2).carryAcrossUpgrade(P, V1, V2, kept, upgrade, policy));
        assertEquals(reason, refused.reason(), refused.getMessage());
        EmfWorkspaceProject still = at(V1).openKept(P, V1, kept);
        assertEquals("b1:mine:1", booksOf(still, V1).get(0));
        assertTrue(still.dirty());
        still.close();
        return refused;
    }

    private interface Edit {
        void on(EObject library);
    }

    private KeptCopy shareAndKeep(ServerConnection conn, Edit edit) {
        EmfWorkspaceProject mine = EmfWorkspace.of(conn).declaring(V1.getNsURI()).share(P, seed(), V1, "seed");
        mine.edit(r -> edit.on(root(r)));
        KeptCopy kept = mine.keepWithPending(dir.resolve("mine.xmi"));
        mine.close();
        return kept;
    }

    private void upgrade(UnaryOperator<Project> upgrade) {
        migrate(upgrade, V2);
    }

    /** The operator's upgrade, run over the model alone as CambiumMigrationStrategy runs it. */
    private void migrate(UnaryOperator<Project> upgrade, EPackage to) {
        MaintenanceMode maintenance = new MaintenanceMode();
        maintenance.enter(P);
        new MigrationService(engine, maintenance).migrate(P, Branch.DEFAULT, new MigrationStrategy() {
            @Override
            public Project migrate(Project state) {
                return com.humanfactor.emf.repository.clientkit.emf.BesideTheModel.keeping(state, upgrade);
            }

            @Override
            public Optional<String> targetMetamodelId() {
                return Optional.of(to.getNsURI());
            }
        }, LOG);
    }

    /** {@code title} becomes {@code name}, {@code hours} becomes {@code minutes}, {@code note} is dropped. */
    private static UnaryOperator<Project> toV2() {
        return state -> {
            InMemoryProject out = new InMemoryProject();
            for (ModelElementId id : state.elementIds()) {
                ModelElement e = state.elementForReading(id).deepCopy();
                if (e.type().equals("Book")) {
                    e.setAttribute("name", e.getAttribute("title"));
                    e.setAttribute("title", null);
                    Object hours = e.getAttribute("hours");
                    e.setAttribute("minutes", hours == null ? null : ((Integer) hours) * 60);
                    e.setAttribute("hours", null);
                    e.setAttribute("note", null);
                }
                out.addElement(e);
            }
            return out;
        };
    }

    private static Project normalized(Project v2) {
        EmfModelMapper mapper = new EmfModelMapper();
        return mapper.toProject(mapper.toResource(v2, V2, mapper.newResourceSet(V2),
                org.eclipse.emf.common.util.URI.createURI("expected.xmi")));
    }

    private static Project seed() {
        InMemoryProject p = new InMemoryProject();
        ModelElement library = ModelElement.create(ModelElementId.fromString("lib"), "Library");
        p.addElement(library);
        String[] titles = {"One", "Two", "Three"};
        for (int i = 1; i <= 3; i++) {
            ModelElementId id = ModelElementId.fromString("b" + i);
            ModelElement book = ModelElement.create(id, "Book");
            book.setAttribute("title", titles[i - 1]);
            book.setAttribute("hours", i);
            p.addElement(book);
            library.references("books").add(id);
        }
        return p;
    }

    private static EPackage metamodel(String nsUri, String title, String length, String note) {
        EcoreFactory f = EcoreFactory.eINSTANCE;
        EPackage pkg = f.createEPackage();
        pkg.setName("crossing");
        pkg.setNsPrefix("c");
        pkg.setNsURI(nsUri);
        EClass library = f.createEClass();
        library.setName("Library");
        EClass book = f.createEClass();
        book.setName("Book");
        pkg.getEClassifiers().addAll(List.of(library, book));
        library.getEStructuralFeatures().add(reference("books", book, true));
        book.getEStructuralFeatures().add(attribute(title, EcorePackage.Literals.ESTRING));
        book.getEStructuralFeatures().add(attribute(length, EcorePackage.Literals.EINTEGER_OBJECT));
        if (note != null) {
            book.getEStructuralFeatures().add(attribute(note, EcorePackage.Literals.ESTRING));
        }
        book.getEStructuralFeatures().add(reference("sequel", book, false));
        return pkg;
    }

    private static EAttribute attribute(String name, EDataType type) {
        EAttribute a = EcoreFactory.eINSTANCE.createEAttribute();
        a.setName(name);
        a.setEType(type);
        return a;
    }

    private static EReference reference(String name, EClass type, boolean contained) {
        EReference r = EcoreFactory.eINSTANCE.createEReference();
        r.setName(name);
        r.setEType(type);
        r.setContainment(contained);
        r.setUpperBound(contained ? -1 : 1);
        return r;
    }

    private static EObject root(Resource resource) {
        return resource.getContents().stream().filter(o -> o.eClass().getName().equals("Library")).findFirst().orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static EList<EObject> books(EObject library) {
        return (EList<EObject>) library.eGet(library.eClass().getEStructuralFeature("books"));
    }

    private static EObject book(EObject library, String id) {
        return library.eResource().getEObject(id);
    }

    private static void add(EObject library, String id, String title, int hours) {
        EClass type = (EClass) library.eClass().getEPackage().getEClassifier("Book");
        EObject book = EcoreUtil.create(type);
        set(book, "title", title);
        set(book, "hours", hours);
        ((org.eclipse.emf.ecore.xmi.XMIResource) library.eResource()).setID(book, id);
        books(library).add(book);
    }

    private static void set(EObject object, String feature, Object value) {
        object.eSet(object.eClass().getEStructuralFeature(feature), value);
    }

    private static List<String> booksOf(EmfWorkspaceProject project, EPackage metamodel) {
        EClass type = (EClass) metamodel.getEClassifier("Book");
        return books(root(project.resource())).stream().map(b -> project.resource().getID(b) + ":"
                + b.eGet(type.getEStructuralFeatures().get(0)) + ":" + b.eGet(type.getEStructuralFeatures().get(1))).toList();
    }
}
