package com.humanfactor.emf.repository.it.client.workspace;

import com.humanfactor.emf.repository.api.CheckoutResult;
import com.humanfactor.emf.repository.api.RepositoryEndpoint;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.cli.InProcessServerConnection;
import com.humanfactor.emf.repository.client.progress.ProgressSink;
import com.humanfactor.emf.repository.client.workspace.ServerConnection;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspace;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspaceProject;
import com.humanfactor.emf.repository.clientkit.emf.workspace.KeptCopy;
import com.humanfactor.emf.repository.clientkit.emf.workspace.Resumed;
import com.humanfactor.emf.repository.model.InMemoryModelElement;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.progress.WorkCounter;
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

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A handle opened from the copy an earlier session kept, rather than checked out whole
 * ({@link EmfWorkspaceProject#keep}, {@link EmfWorkspace#resume}).
 *
 * <p>Asked for by an embedder (Sonoteca, its ADR 0044 and D-1018): a desktop client re-opens the same project at
 * every launch, and a checkout costs the whole project every time — 14.9 s for 628,146 elements at 0.2.3. These
 * tests hold the four things that make a resumed handle safe to use in place of a checked-out one: it is at head,
 * it asked the server for nothing whole, nothing it read is recorded as an edit, and a copy that cannot be used
 * falls back to a full checkout that says why.
 */
class AHandleResumesFromWhatItKeptTest {

    private static final String PROJECT = "library";
    private static final ModelElementId BOOK = ModelElementId.fromString("b0");
    private static final ModelElementId SHELF = ModelElementId.fromString("s0");

    @TempDir
    Path dir;

    private EPackage metamodel;
    private RepositoryService service;

    /** How many times anything asked the server for a whole project. */
    private final AtomicInteger wholeCheckouts = new AtomicInteger();

    @BeforeEach void setUp() {
        metamodel = buildMetamodel();
        service = new RepositoryService(new InMemoryPersistenceProvider());
    }

    // ---- the case the method exists for ------------------------------------------------------------------------

    @Test void resumesAtTheKeptVersionWhenNothingWasCommittedSince() {
        EmfWorkspaceProject first = workspace("ada").share(PROJECT, seed("A"), metamodel, "seed");
        KeptCopy kept = first.keep(dir.resolve("library.xmi"));
        first.close();
        wholeCheckouts.set(0);

        Resumed resumed = workspace("ada").resume(PROJECT, metamodel, kept);

        assertTrue(resumed.fromTheKeptCopy(), () -> "fell back: " + resumed.fullCheckoutBecause());
        assertEquals(0, wholeCheckouts.get(), "a resume asks the server for nothing whole");
        assertEquals("A", titleOf(resumed.project()));
        assertEquals(kept.version(), resumed.project().baseVersion());
        assertFalse(resumed.project().dirty(), "reading the copy back is not an edit");
    }

    @Test void catchesUpWithWhatSomebodyElseCommittedSinceTheCopyWasKept() {
        EmfWorkspaceProject ada = workspace("ada").share(PROJECT, seed("A"), metamodel, "seed");
        KeptCopy kept = ada.keep(dir.resolve("library.xmi"));
        ada.close();
        EmfWorkspaceProject bob = workspace("bob").checkout(PROJECT, metamodel);
        retitle(bob, "Bob");
        bob.push("bob retitles");
        wholeCheckouts.set(0);

        Resumed resumed = workspace("ada").resume(PROJECT, metamodel, kept);

        assertTrue(resumed.fromTheKeptCopy(), () -> "fell back: " + resumed.fullCheckoutBecause());
        assertEquals(0, wholeCheckouts.get(), "the commits since the copy, not the project");
        assertEquals("Bob", titleOf(resumed.project()));
        assertEquals(bob.baseVersion(), resumed.project().baseVersion());
        assertFalse(resumed.project().dirty(), "an applied incoming span is not a local edit");
    }

    @Test void andIsAsSafeToCommitFromAsACheckedOutHandle() {
        EmfWorkspaceProject ada = workspace("ada").share(PROJECT, seed("A"), metamodel, "seed");
        KeptCopy kept = ada.keep(dir.resolve("library.xmi"));
        ada.close();

        EmfWorkspaceProject resumed = workspace("ada").resume(PROJECT, metamodel, kept).project();
        retitle(resumed, "Ada again");
        assertTrue(resumed.dirty(), "an edit after the resume is recorded");
        resumed.push("ada retitles after resuming");

        assertEquals("Ada again", titleOf(workspace("bob").checkout(PROJECT, metamodel)));
    }

    @Test void keepsTheReferencesBetweenElementsAndTheirIds() {
        // The copy is XMI because the element ids are the resource's ids, and a reference is written as one.
        InMemoryProject seed = seed("A");
        InMemoryModelElement shelf = new InMemoryModelElement(SHELF, "Shelf");
        shelf.references("holds").add(BOOK);
        seed.addElement(shelf);
        EmfWorkspaceProject ada = workspace("ada").share(PROJECT, seed, metamodel, "seed");
        KeptCopy kept = ada.keep(dir.resolve("library.xmi"));
        ada.close();

        EmfWorkspaceProject resumed = workspace("ada").resume(PROJECT, metamodel, kept).project();

        EObject held = (EObject) ((List<?>) resumed.eObject("s0")
                .eGet(resumed.eObject("s0").eClass().getEStructuralFeature("holds"))).get(0);
        assertEquals("b0", resumed.resource().getID(held));
        assertEquals(project(resumed), project(workspace("bob").checkout(PROJECT, metamodel)),
                "the resumed model is the checked-out one, element by element and id by id");
    }

    @Test void readsTheCopyWithItsReferencesResolvedAtTheEndNotAsTheyAreParsed() {
        // Not a timing assertion, which would be a machine's opinion. Without this option a reference to an element
        // further down the file is looked up by walking everything read so far: 220 s for a 32 MB copy of 125,061
        // elements, against 0.9-1.3 s with it, and a checkout of the same project in 2.9 s. The resume would be
        // correct and seventy-five times slower than the checkout it exists to avoid.
        assertEquals(Boolean.TRUE, EmfWorkspaceProject.KEPT_COPY_LOAD_OPTIONS
                .get(org.eclipse.emf.ecore.xmi.XMLResource.OPTION_DEFER_IDREF_RESOLUTION));
    }

    // ---- what keep refuses ---------------------------------------------------------------------------------

    @Test void aHandleWithSomethingUncommittedKeepsNothing() {
        EmfWorkspaceProject ada = workspace("ada").share(PROJECT, seed("A"), metamodel, "seed");
        retitle(ada, "not yet committed");

        assertThrows(IllegalStateException.class, () -> ada.keep(dir.resolve("library.xmi")));
        assertFalse(Files.exists(dir.resolve("library.xmi")), "and writes no file");
    }

    // ---- the copies that cannot be used ------------------------------------------------------------------

    @Test void aCopyThatCannotBeReadIsACheckoutThatSaysSo() throws Exception {
        EmfWorkspaceProject ada = workspace("ada").share(PROJECT, seed("A"), metamodel, "seed");
        KeptCopy kept = ada.keep(dir.resolve("library.xmi"));
        ada.close();
        Files.writeString(kept.file(), "<not a model");

        Resumed resumed = workspace("ada").resume(PROJECT, metamodel, kept);

        assertFalse(resumed.fromTheKeptCopy());
        assertTrue(resumed.fullCheckoutBecause().orElseThrow().contains("could not be used"));
        assertEquals("A", titleOf(resumed.project()));
        assertFalse(resumed.project().dirty());
    }

    @Test void aCopyOfAVersionThisServerNeverHadIsACheckoutThatSaysSo() {
        EmfWorkspaceProject ada = workspace("ada").share(PROJECT, seed("A"), metamodel, "seed");
        KeptCopy real = ada.keep(dir.resolve("library.xmi"));
        ada.close();
        KeptCopy elsewhere = new KeptCopy(PROJECT, VersionId.of("a-version-from-another-server"), real.file(),
                real.lineage());

        Resumed resumed = workspace("ada").resume(PROJECT, metamodel, elsewhere);

        assertFalse(resumed.fromTheKeptCopy());
        assertEquals("A", titleOf(resumed.project()));
        assertFalse(resumed.project().dirty());
    }

    @Test void aCopyOfAnotherProjectIsACheckoutThatSaysSo() {
        EmfWorkspaceProject ada = workspace("ada").share(PROJECT, seed("A"), metamodel, "seed");
        KeptCopy kept = ada.keep(dir.resolve("library.xmi"));
        ada.close();
        workspace("ada").share("another", seed("Z"), metamodel, "seed");

        Resumed resumed = workspace("ada").resume("another", metamodel, kept);

        assertFalse(resumed.fromTheKeptCopy());
        assertTrue(resumed.fullCheckoutBecause().orElseThrow().contains("kept for library"));
        assertEquals("Z", titleOf(resumed.project()));
    }

    // ---- a project under a deleted one's id, whose first version is not v0 ----------------------------------

    @Test void aProjectUnderADeletedOnesIdResumesLikeAnyOther() {
        workspace("ada").share(PROJECT, seed("old"), metamodel, "seed").close();
        service.deleteProject(PROJECT);
        EmfWorkspaceProject ada = workspace("ada").share(PROJECT, seed("A"), metamodel, "seed");
        KeptCopy kept = ada.keep(dir.resolve("library.xmi"));
        ada.close();
        assertNotNull(kept.lineage(), "a copy without one is one resume will not use");

        Resumed resumed = workspace("ada").resume(PROJECT, metamodel, kept);

        assertTrue(resumed.fromTheKeptCopy(), () -> "fell back: " + resumed.fullCheckoutBecause());
        assertEquals("A", titleOf(resumed.project()));
    }

    @Test void aCopyOfTheDeletedProjectIsACheckoutOfTheNewOne() {
        EmfWorkspaceProject ada = workspace("ada").share(PROJECT, seed("old"), metamodel, "seed");
        KeptCopy kept = ada.keep(dir.resolve("library.xmi"));
        ada.close();
        service.deleteProject(PROJECT);
        workspace("bob").share(PROJECT, seed("new"), metamodel, "seed").close();

        Resumed resumed = workspace("ada").resume(PROJECT, metamodel, kept);

        assertFalse(resumed.fromTheKeptCopy());
        assertEquals("new", titleOf(resumed.project()));
    }

    // ---- a version number is a count, not a history ---------------------------------------------------------

    @Test void keepRecordsWhatNamesTheHistoryAtTheKeptVersion() {
        EmfWorkspaceProject ada = workspace("ada").share(PROJECT, seed("A"), metamodel, "seed");
        retitle(ada, "A, edited");
        ada.push("an edit, so the chain is not the root's");
        KeptCopy kept = ada.keep(dir.resolve("library.xmi"));
        ada.close();

        assertNotNull(kept.lineage(), "a copy without one is one resume will not use");
        assertEquals(service.storedDigest(PROJECT, VersionId.of("v0")) + "|"
                + service.historyChain(PROJECT, kept.version()), kept.lineage());
    }

    @Test void aCopyFromAHistoryThatWentAnotherWayAfterTheSameStartIsACheckout() {
        // The restored server: the same project, started from the same state, committed to differently
        // after the copy's version number was reached once already.
        EmfWorkspaceProject ada = workspace("ada").share(PROJECT, seed("A"), metamodel, "seed");
        retitle(ada, "Ada's edit");
        ada.push("ada's v1");
        KeptCopy kept = ada.keep(dir.resolve("library.xmi"));
        ada.close();
        RepositoryService restored = new RepositoryService(new InMemoryPersistenceProvider());
        EmfWorkspaceProject there = workspaceOn(restored, "bob").share(PROJECT, seed("A"), metamodel, "seed");
        retitle(there, "Bob's edit");
        there.push("bob's v1");
        assertEquals(kept.version(), there.baseVersion(), "the premise: the same number");
        there.close();

        Resumed resumed = workspaceOn(restored, "ada").resume(PROJECT, metamodel, kept);

        assertFalse(resumed.fromTheKeptCopy());
        assertTrue(resumed.fullCheckoutBecause().orElseThrow().contains("is not the one the copy was kept from"));
        assertEquals("Bob's edit", titleOf(resumed.project()));
    }

    @Test void aCopyFromAnotherHistoryAtTheSameVersionNumberIsACheckoutThatSaysSo() {
        // Version ids are a counter. A second server -- or this one restored from a backup and committed to
        // since -- holds the copy's version number with other contents, and resuming there would apply the
        // changes since to the wrong base, then send that to everybody at the first commit.
        EmfWorkspaceProject ada = workspace("ada").share(PROJECT, seed("A"), metamodel, "seed");
        KeptCopy kept = ada.keep(dir.resolve("library.xmi"));
        ada.close();
        RepositoryService other = new RepositoryService(new InMemoryPersistenceProvider());
        EmfWorkspaceProject there = workspaceOn(other, "ada").share(PROJECT, seed("Other"), metamodel, "seed");
        assertEquals(kept.version(), there.baseVersion(),
                "the premise: the other history has the copy's version number");
        there.close();
        wholeCheckouts.set(0);

        Resumed resumed = workspaceOn(other, "ada").resume(PROJECT, metamodel, kept);

        assertFalse(resumed.fromTheKeptCopy(), "the same number, another history");
        assertTrue(resumed.fullCheckoutBecause().orElseThrow().contains("is not the one the copy was kept from"),
                () -> "said: " + resumed.fullCheckoutBecause());
        assertEquals(1, wholeCheckouts.get());
        assertEquals("Other", titleOf(resumed.project()));
    }

    @Test void aCopyThatCarriesNoRecordOfItsHistoryIsACheckoutThatSaysSo() {
        EmfWorkspaceProject ada = workspace("ada").share(PROJECT, seed("A"), metamodel, "seed");
        KeptCopy kept = ada.keep(dir.resolve("library.xmi"));
        ada.close();
        KeptCopy unverifiable = new KeptCopy(PROJECT, kept.version(), kept.file(), null);

        Resumed resumed = workspace("ada").resume(PROJECT, metamodel, unverifiable);

        assertFalse(resumed.fromTheKeptCopy(), "cannot tell is a checkout, never a guess");
        assertTrue(resumed.fullCheckoutBecause().orElseThrow().contains("no record of its history"));
        assertEquals("A", titleOf(resumed.project()));
    }

    // ---- the defect found beside it ------------------------------------------------------------------------

    @Test void recordedByKeepsTheProgressSinkReportingToGaveIt() {
        // recordedBy used to build its workspace without the sink, so reportingTo(sink).recordedBy(r) reported
        // nothing: a fluent chain whose order silently decided whether a checkout said how far it had got.
        workspace("ada").share(PROJECT, seed("A"), metamodel, "seed");
        List<String> tasks = new ArrayList<>();
        ProgressSink sink = new ProgressSink() {
            @Override public void begin(String task, int total) {
                tasks.add(task);
            }

            @Override public void worked(int units) {
            }

            @Override public void done() {
            }
        };

        workspace("bob").reportingTo(sink).recordedBy(EmfWorkspace.NOTIFICATION_RECORDING)
                .checkout(PROJECT, metamodel);

        assertFalse(tasks.isEmpty(), "the checkout reported to the sink given before recordedBy");
    }

    // ---- fixtures ----------------------------------------------------------------------------------------

    private EmfWorkspace workspace(String clientId) {
        return workspaceOn(service, clientId);
    }

    private EmfWorkspace workspaceOn(RepositoryService server, String clientId) {
        return EmfWorkspace.of(counting(InProcessServerConnection.of(server)), clientId, Clock.systemUTC());
    }

    /** The in-process connection, counting every request for a whole project. */
    private ServerConnection counting(ServerConnection inner) {
        return new ServerConnection() {
            @Override public RepositoryEndpoint endpoint() {
                return inner.endpoint();
            }

            @Override public CheckoutResult checkout(String projectId) {
                wholeCheckouts.incrementAndGet();
                return inner.checkout(projectId);
            }

            @Override public CheckoutResult checkout(String projectId, WorkCounter counter) {
                wholeCheckouts.incrementAndGet();
                return inner.checkout(projectId, counter);
            }

            @Override public CheckoutResult checkoutVersion(String projectId, VersionId version) {
                wholeCheckouts.incrementAndGet();
                return inner.checkoutVersion(projectId, version);
            }

            @Override public VersionId share(String projectId, Project initial, LogMessage log) {
                return inner.share(projectId, initial, log);
            }
        };
    }

    private static EPackage buildMetamodel() {
        EcoreFactory f = EcoreFactory.eINSTANCE;
        EPackage lib = f.createEPackage();
        lib.setName("library");
        lib.setNsURI("http://example.org/resume");
        lib.setNsPrefix("lib");
        EClass book = f.createEClass();
        book.setName("Book");
        EAttribute title = f.createEAttribute();
        title.setName("title");
        title.setEType(EcorePackage.Literals.ESTRING);
        book.getEStructuralFeatures().add(title);
        lib.getEClassifiers().add(book);
        EClass shelf = f.createEClass();
        shelf.setName("Shelf");
        var holds = f.createEReference();
        holds.setName("holds");
        holds.setEType(book);
        holds.setUpperBound(-1);
        shelf.getEStructuralFeatures().add(holds);
        lib.getEClassifiers().add(shelf);
        return lib;
    }

    private static InMemoryProject seed(String title) {
        InMemoryProject p = new InMemoryProject();
        InMemoryModelElement book = new InMemoryModelElement(BOOK, "Book");
        book.setAttribute("title", title);
        p.addElement(book);
        return p;
    }

    private static void retitle(EmfWorkspaceProject p, String to) {
        p.edit(res -> {
            EObject book = res.getEObject("b0");
            book.eSet(feature(book, "title"), to);
        });
    }

    private static String titleOf(EmfWorkspaceProject p) {
        EObject book = p.eObject("b0");
        return (String) book.eGet(feature(book, "title"));
    }

    private static EStructuralFeature feature(EObject o, String name) {
        return o.eClass().getEStructuralFeature(name);
    }

    /** A comparable view of a handle's model: each element's id, class, attributes and references. */
    private static String project(EmfWorkspaceProject p) {
        Project model = p.model();
        StringBuilder all = new StringBuilder();
        List<String> ids = new ArrayList<>();
        model.elementIds().forEach(id -> ids.add(id.value()));
        ids.stream().sorted().forEach(id -> {
            var element = model.element(ModelElementId.fromString(id));
            all.append(id).append(' ').append(element.type()).append(' ')
                    .append(new java.util.TreeMap<>(element.attributes())).append(' ')
                    .append(new java.util.TreeMap<>(element.allReferences())).append('\n');
        });
        return all.toString();
    }
}
