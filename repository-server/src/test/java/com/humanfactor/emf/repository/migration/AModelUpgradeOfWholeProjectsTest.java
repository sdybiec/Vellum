package com.humanfactor.emf.repository.migration;

import com.humanfactor.emf.repository.admin.audit.InMemoryAuditLog;
import com.humanfactor.emf.repository.admin.health.MaintenanceMode;
import com.humanfactor.emf.repository.admin.job.CampaignRunner;
import com.humanfactor.emf.repository.admin.job.InMemoryJobStore;
import com.humanfactor.emf.repository.api.ProjectInMaintenanceException;
import com.humanfactor.emf.repository.api.admin.Job;
import com.humanfactor.emf.repository.api.admin.JobStatus;
import com.humanfactor.emf.repository.api.admin.UpgradePreview;
import com.humanfactor.emf.repository.api.admin.UpgradePreview.State;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.VersioningEngine;
import com.humanfactor.emf.repository.server.codec.BinaryVersionCodec;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.server.persistence.StoreBackup;
import com.humanfactor.emf.repository.validate.Violation;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A model upgrade as an operator runs it: tried first, every branch, a checked backup before it, and finished if it stops. */
class AModelUpgradeOfWholeProjectsTest {

    private static final String OLD = "http://example.org/library/1.0.0";
    private static final String NEW = "http://example.org/library/2.0.0";
    private static final ModelElementId BOOK = ModelElementId.fromString("book");
    private static final LogMessage LOG = new LogMessage("alice", Instant.EPOCH, "edit");

    @TempDir
    Path dir;

    private final InMemoryPersistenceProvider store = new InMemoryPersistenceProvider();
    private final VersioningEngine engine = new VersioningEngine(store);
    private final MaintenanceMode maintenance = new MaintenanceMode();
    private final RepositoryService service = new RepositoryService(engine).withMaintenance(maintenance);
    private final InMemoryJobStore jobs = new InMemoryJobStore();
    private final InMemoryAuditLog audit = new InMemoryAuditLog();
    private final List<Runnable> background = new ArrayList<>();
    private UpgradeRunner runner;

    @BeforeEach
    void setUp() {
        runner = runner(dir.resolve("backups"));
    }

    private UpgradeRunner runner(Path backups) {
        // A target metamodel in which every book has a name.
        ProjectUpgrader upgrader = new ProjectUpgrader(engine, (id, ecore) -> Optional.of(project -> {
            List<Violation> missing = new ArrayList<>();
            for (ModelElementId each : project.elementIds()) {
                if (project.element(each).getAttribute("name") == null) {
                    missing.add(Violation.feature("REQUIRED", each.value(), "name", "a book needs a name"));
                }
            }
            return missing;
        }));
        return new UpgradeRunner(service, maintenance, upgrader, new CampaignRunner(jobs, audit, "node").withMaxAttempts(1),
                jobs, audit, new StoreBackup(new BinaryVersionCodec()), store, backups, background::add);
    }

    private static MigrationStrategy strategy(UnaryOperator<Project> migrate) {
        return new MigrationStrategy() {
            @Override
            public Project migrate(Project state) {
                return migrate.apply(state);
            }

            @Override
            public Optional<String> sourceMetamodelId() {
                return Optional.of(OLD);
            }

            @Override
            public Optional<String> targetMetamodelId() {
                return Optional.of(NEW);
            }

            @Override
            public Optional<byte[]> targetMetamodelContent() {
                return Optional.of(new byte[] {2});
            }
        };
    }

    private static final MigrationStrategy RENAME = strategy(new AttributeRenameMigration("title", "name")::migrate);

    private void share(String project, String metamodel) {
        InMemoryProject p = new InMemoryProject();
        ModelElement book = ModelElement.create(BOOK, "Book");
        book.setAttribute(metamodel.equals(NEW) ? "name" : "title", project);
        p.addElement(book);
        service.share(project, p, LOG, metamodel);
    }

    /** The project with a second branch, one commit ahead of the first. */
    private void shareWithABranch(String project) {
        share(project, OLD);
        VersionId root = service.headOf(project, Branch.DEFAULT);
        service.createBranch(project, root, "feature");
        service.commit(project, "feature", root,
                new ChangePackage(List.of(new AttributeOperation(BOOK, "title", project, project + "+")), LOG), LOG, "alice");
    }

    private Object value(String project, String branch, String feature) {
        return service.checkout(project, branch).project().element(BOOK).getAttribute(feature);
    }

    /** Runs what was started, and returns how it ended. */
    private Job finish(Job started) {
        List<Runnable> work = List.copyOf(background);
        background.clear();
        work.forEach(Runnable::run);
        return jobs.find(started.id());
    }

    @Test
    void every_branch_of_every_project_that_needs_it_and_no_other() {
        shareWithABranch("a");
        share("b", OLD);
        share("already", NEW);
        share("unrelated", "http://example.org/music");

        Job job = runner.start("to-2", RENAME, null, true, "op");
        assertEquals(JobStatus.PENDING, job.status(), "starting it answers before it has run");
        assertEquals(2, job.total());
        job = finish(job);

        assertEquals(JobStatus.COMPLETED, job.status(), job.detail());
        assertEquals("a", value("a", Branch.DEFAULT, "name"));
        assertEquals("a+", value("a", "feature", "name"));
        assertNull(value("a", "feature", "title"));
        assertEquals("b", value("b", Branch.DEFAULT, "name"));
        assertEquals(NEW, service.metamodel("a").orElseThrow());
        assertEquals(1, service.getHistory("already", Branch.DEFAULT).size());
        assertEquals(1, service.getHistory("unrelated", Branch.DEFAULT).size());
        assertEquals("op", service.versionCommitters("a").get(service.headOf("a", "feature").value()));
        assertTrue(maintenance.list().isEmpty(), "the projects are open again");
        // Nothing left to do, which the operator is told rather than given an empty job.
        assertThrows(IllegalArgumentException.class, () -> runner.start("to-2", RENAME, null, true, "op"));
    }

    @Test
    void the_projects_are_closed_before_the_backup_and_the_backup_is_from_before_the_upgrade() throws Exception {
        share("a", OLD);
        VersionId root = service.headOf("a", Branch.DEFAULT);
        List<String> seen = new ArrayList<>();
        MigrationStrategy watching = strategy(state -> {
            assertThrows(ProjectInMaintenanceException.class, () -> service.commit("a", Branch.DEFAULT, root,
                    new ChangePackage(List.of(new AttributeOperation(BOOK, "title", "a", "x")), LOG), LOG, "alice"));
            try (var files = Files.list(dir.resolve("backups"))) {
                files.map(f -> f.getFileName().toString()).forEach(seen::add);
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            return RENAME.migrate(state);
        });
        assertEquals(JobStatus.COMPLETED, finish(runner.start("to-2", watching, List.of("a"), true, "op")).status());

        assertTrue(seen.get(0).endsWith(".vellum-backup"), "the upgrade ran before there was a backup: " + seen);
        InMemoryPersistenceProvider restored = new InMemoryPersistenceProvider();
        try (InputStream in = Files.newInputStream(dir.resolve("backups").resolve(seen.get(0)))) {
            new StoreBackup(new BinaryVersionCodec()).restore(in, restored);
        }
        assertEquals(1, restored.versionCount("a"));
        assertEquals("a", new VersioningEngine(restored).resolve("a", root).element(BOOK).getAttribute("title"));
    }

    @Test
    void without_a_backup_nothing_is_touched() throws Exception {
        share("a", OLD);
        assertThrows(IllegalArgumentException.class, () -> runner(null).start("to-2", RENAME, null, true, "op"));

        Path file = Files.createFile(dir.resolve("not-a-directory"));
        Job failed = finish(runner(file).start("to-2", RENAME, null, true, "op"));
        assertEquals(JobStatus.FAILED, failed.status());
        assertEquals("a", value("a", Branch.DEFAULT, "title"));
        assertTrue(maintenance.list().isEmpty());

        assertEquals(JobStatus.COMPLETED, finish(runner(null).start("to-2", RENAME, null, false, "op")).status());
    }

    @Test
    void trying_it_says_what_it_would_do_and_changes_nothing() {
        shareWithABranch("a");
        share("already", NEW);
        UpgradePreview.BranchPreview main = runner.preview(RENAME, List.of("a")).get(0).branches().get(1);
        assertEquals(State.READY, main.state(), main.problem());
        assertEquals(Map.of("Book.title", 1), main.valuesGone());
        assertEquals(Map.of("Book.name", 1), main.valuesNew());
        assertEquals(List.of(), main.violations());
        assertTrue(main.repeatable());
        assertEquals(State.UPGRADED, runner.preview(RENAME, List.of("already")).get(0).branches().get(0).state());

        // Drops the title, and adds an element with a new id each time.
        var bad = runner.preview(strategy(state -> {
            Project next = new AttributeRenameMigration("title", "unused").migrate(state);
            next.element(BOOK).setAttribute("unused", null);
            next.addElement(ModelElement.create(ModelElementId.fromString(UUID.randomUUID().toString()), "Shelf"));
            return next;
        }), null).get(0).branches().get(0);
        assertEquals(Map.of("Book.title", 1), bad.valuesGone());
        assertEquals(Map.of(), bad.valuesNew());
        assertEquals(2, bad.elementsAfter());
        assertEquals(2, bad.violations().size());
        assertFalse(bad.repeatable());

        var failing = runner.preview(strategy(state -> {
            throw new IllegalStateException("cannot read this");
        }), List.of("a")).get(0);
        assertFalse(failing.ok());
        assertTrue(failing.branches().get(0).problem().contains("cannot read this"));

        assertEquals(2, engine.versionCount("a"));
        assertEquals(OLD, service.metamodel("a").orElseThrow());
        assertTrue(maintenance.list().isEmpty());
    }

    /** It fails on the second branch, and the first is not left upgraded by itself. */
    @Test
    void a_project_it_fails_on_is_left_as_it_was_and_opened() {
        shareWithABranch("a");
        MigrationStrategy failsOnMain = strategy(state -> {
            if (state.element(BOOK).getAttribute("title").equals("a")) {
                throw new IllegalStateException("cannot");
            }
            return RENAME.migrate(state);
        });
        Job job = finish(runner.start("to-2", failsOnMain, null, true, "op"));
        assertEquals(JobStatus.FAILED, job.status());
        assertTrue(job.detail().contains("cannot"), job.detail());
        assertEquals(2, engine.versionCount("a"));
        assertEquals("a+", value("a", "feature", "title"));
        assertTrue(maintenance.list().isEmpty());
    }

    /** Stopped between two branches, as a node that dies is: two models in one project, so it stays closed till finished. */
    @Test
    void one_stopped_half_way_stays_closed_and_running_it_again_finishes_it() {
        shareWithABranch("a");
        int[] runs = {0};
        MigrationStrategy stops = strategy(state -> {
            if (++runs[0] == 4) { // two to check both branches, one written, and then this
                throw new IllegalStateException("disk full");
            }
            return RENAME.migrate(state);
        });
        assertEquals(JobStatus.FAILED, finish(runner.start("to-2", stops, null, true, "op")).status());
        assertEquals("a+", value("a", "feature", "name"));
        assertEquals("a", value("a", Branch.DEFAULT, "title"));
        assertEquals(OLD, service.metamodel("a").orElseThrow());
        assertTrue(maintenance.isInMaintenance("a"));

        Job again = finish(runner.start("to-2", RENAME, null, true, "op"));
        assertEquals(JobStatus.COMPLETED, again.status(), again.detail());
        assertEquals("a", value("a", Branch.DEFAULT, "name"));
        assertEquals(4, engine.versionCount("a"), "the branch that was across is not upgraded twice");
        assertEquals(NEW, service.metamodel("a").orElseThrow());
        assertTrue(maintenance.list().isEmpty());
    }

    @Test
    void a_project_an_operator_had_closed_stays_closed() {
        share("a", OLD);
        service.enterMaintenance("a", "op", "stocktaking");
        assertEquals(JobStatus.COMPLETED, finish(runner.start("to-2", RENAME, null, true, "op")).status());
        assertEquals("stocktaking", maintenance.find("a").orElseThrow().reason());
    }

    @Test
    void one_it_was_not_made_for_is_refused() {
        share("music", "http://example.org/music");
        assertEquals(State.FAILS, runner.preview(RENAME, List.of("music")).get(0).branches().get(0).state());
        Job job = finish(runner.start("to-2", RENAME, List.of("music"), true, "op"));
        assertEquals(JobStatus.FAILED, job.status());
        assertEquals(1, engine.versionCount("music"));
        assertThrows(IllegalArgumentException.class, () -> runner.start("to-2", RENAME, List.of("nowhere"), true, "op"));
        // One that names no target cannot tell which branches are across.
        assertThrows(IllegalArgumentException.class,
                () -> runner.preview(new AttributeRenameMigration("title", "name"), List.of("music")));
    }
}
