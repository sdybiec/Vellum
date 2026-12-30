package com.humanfactor.emf.repository.it.client.workspace;

import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.client.SyncResults.CommitResult;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.client.SynchronizationController;
import com.humanfactor.emf.repository.client.SyncResults.UpdateResult;
import com.humanfactor.emf.repository.client.workspace.directory.AutoRename;
import com.humanfactor.emf.repository.client.workspace.directory.DirNode;
import com.humanfactor.emf.repository.client.workspace.directory.DirectoryFacade;
import com.humanfactor.emf.repository.client.workspace.directory.Structure;
import com.humanfactor.emf.repository.merge.MergeChoice;
import com.humanfactor.emf.repository.model.InMemoryModelElement;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.settings.Settings;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.version.VersionId;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two users who work offline from one version and each do something the other cannot see: start the project's folder
 * tree, start its settings, list its first model, or use one name. Each must still be able to commit.
 */
class TwoUsersStartOneProjectsFoldersTest {

    private static final String PROJECT = "library";
    private static final ModelElementId ROOT = ModelElementId.fromString("r");

    private RepositoryService service;
    private User ada;
    private User bob;

    private final class User {
        final ProjectSpace space;
        final DirectoryFacade folders;
        final SynchronizationController sync;
        int asked;

        User(VersionId version) {
            space = new ProjectSpace(PROJECT, service.checkout(PROJECT).project().copy(), version);
            folders = new DirectoryFacade(space);
            sync = new SynchronizationController(service, space);
        }

        void commit() {
            assertEquals(CommitResult.Status.COMMITTED, sync.commit(log()).status());
        }

        void update() {
            UpdateResult.Status status = sync.update(decision -> {
                asked++;
                return MergeChoice.ACCEPT_LOCAL;
            }).status();
            assertTrue(status == UpdateResult.Status.MERGED || status == UpdateResult.Status.UPDATED, status::name);
        }

        List<String> names() {
            return folders.list("").stream().map(DirNode::name).sorted().toList();
        }
    }

    @BeforeEach void setUp() {
        service = new RepositoryService(new InMemoryPersistenceProvider());
        InMemoryProject seed = new InMemoryProject();
        seed.addElement(new InMemoryModelElement(ROOT, "Library"));
        VersionId version = service.share(PROJECT, seed, log()).id();
        ada = new User(version);
        bob = new User(version);
    }

    @Test void bothStartTheFolderTree() {
        ada.folders.createFolder("", "Fiction");
        bob.folders.createFolder("", "Maps");
        bob.commit();

        ada.update();
        ada.commit();
        bob.update();

        assertEquals(0, ada.asked);
        assertEquals(List.of("Fiction", "Maps"), ada.names());
        assertEquals(List.of("Fiction", "Maps"), bob.names());
    }

    @Test void bothListTheModelTheProjectBeganWith() {
        ModelElementId adas = ada.folders.listExistingModel("Library", ROOT, "urn:lib");
        bob.folders.listExistingModel("Library", ROOT, "urn:lib");
        bob.commit();

        ada.update();
        assertEquals(List.of("Library"), ada.names());
        assertEquals(0, ada.asked);
        assertEquals(CommitResult.Status.NOTHING_TO_COMMIT, ada.sync.commit(log()).status(), "they did the same");

        assertEquals(List.of("Library"), bob.names());
        assertEquals(adas, bob.folders.resolve("Library"));
        assertEquals(List.of(ROOT), bob.space.project().element(adas).references(Structure.ROOT));
        assertEquals("urn:lib", bob.space.project().element(adas).getAttribute(Structure.METAMODEL_NS_URI));
        assertThrows(IllegalStateException.class, () -> bob.folders.listExistingModel("Again", ROOT, "urn:lib"));
    }

    @Test void bothStartTheSettings() {
        addRule(ada, "a");
        addRule(bob, "b");
        bob.commit();

        // Settings are only ever merged with a person's answer, which a policy of the caller's is not, so where the
        // two sides are not in conflict the merge must come out right by itself.
        ada.update();
        ada.commit();

        assertEquals(2, service.checkout(PROJECT).project().element(Settings.SETTINGS_ROOT)
                .references(Settings.RULES).size(), "neither side's rule is lost");
    }

    @Test void theLaterCommitGivesWayWhenBothUseOneName() {
        ada.folders.createFolder("", "Seed");
        ada.commit();
        bob.update();
        ModelElementId adas = ada.folders.createModel("", "Grimm", null);
        ModelElementId bobs = bob.folders.createModel("", "Grimm", null);
        bob.commit();

        ada.update();
        assertEquals(1, ada.folders.clashes().size());
        List<DirNode> renamed = ada.folders.settleNames();
        ada.commit();
        bob.update();

        assertEquals(List.of(adas), renamed.stream().map(DirNode::id).toList());
        assertEquals(bobs, bob.folders.resolve("Grimm"), "what was committed first keeps its name");
        assertEquals(adas, bob.folders.resolve(AutoRename.autoName("Grimm", adas)));
        assertEquals(List.of(), bob.folders.clashes());
    }

    @Test void twoUsersWhoSettleOneCommittedClashAgree() {
        ada.folders.createFolder("", "Seed");
        ada.commit();
        bob.update();
        ada.folders.createFile("", "map.png", "h1", 1, "image/png");
        bob.folders.createFile("", "map.png", "h2", 1, "image/png");
        bob.commit();
        ada.update();
        ada.commit(); // without settling, as an older client does
        bob.update();

        assertEquals(ada.folders.resolve("map.png"), bob.folders.resolve("map.png"), "both find the same one");
        List<DirNode> byAda = ada.folders.settleNames();
        List<DirNode> byBob = bob.folders.settleNames();

        assertEquals(1, byAda.size());
        assertEquals(byAda, byBob);
        bob.commit();
        ada.update();
        assertEquals(0, ada.asked);
        assertEquals(List.of(), ada.folders.clashes());
    }

    private static void addRule(User user, String id) {
        InMemoryModelElement rule = new InMemoryModelElement(ModelElementId.fromString("settings:rule:" + id),
                Settings.FEATURE_RULE);
        rule.setAttribute("feature", id);
        AbstractOperation op = new CompositeOperation(List.of(
                new CreateDeleteOperation(new InMemoryModelElement(Settings.SETTINGS_ROOT, Settings.PROJECT_SETTINGS),
                        false),
                new CreateDeleteOperation(rule, false),
                new MultiReferenceOperation(Settings.SETTINGS_ROOT, Settings.RULES, true, 0, List.of(rule.id()))));
        op.apply(user.space.project());
        user.space.record(op);
    }

    private static LogMessage log() {
        return new LogMessage("test", Instant.now(), "test");
    }
}
