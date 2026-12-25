package com.humanfactor.emf.repository.it.launch;

import com.humanfactor.emf.repository.api.ModelUpgradedException;
import com.humanfactor.emf.repository.api.ProjectInMaintenanceException;
import com.humanfactor.emf.repository.api.admin.Job;
import com.humanfactor.emf.repository.api.admin.JobStatus;
import com.humanfactor.emf.repository.api.admin.MigrationInfo;
import com.humanfactor.emf.repository.api.admin.UpgradePreview;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.launch.ServerLauncher;
import com.humanfactor.emf.repository.migration.AttributeRenameMigration;
import com.humanfactor.emf.repository.migration.MigrationProvider;
import com.humanfactor.emf.repository.migration.MigrationStrategy;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.security.AccessDeniedException;
import com.humanfactor.emf.repository.transport.http.client.AdminHttpClient;
import com.humanfactor.emf.repository.transport.http.client.RepositoryHttpClient;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The operator's half of a model upgrade, over the admin port of a node launched as it ships: a jar beside the server brings
 * the upgrade, and everything else is done from another machine.
 */
class AnOperatorUpgradesAModelRemotelyTest {

    private static final String OLD = "http://example.org/library/1.0.0";
    private static final String NEW = "http://example.org/library/2.0.0";
    private static final ModelElementId BOOK = ModelElementId.fromString("book");
    private static final LogMessage LOG = new LogMessage("alice", Instant.EPOCH, "edit");

    @TempDir
    Path dir;

    /** What the jar holds. */
    public static final class LibraryMigrations implements MigrationProvider {
        @Override
        public Map<String, MigrationStrategy> migrations() {
            AttributeRenameMigration rename = new AttributeRenameMigration("title", "name");
            return Map.of("library-2", new MigrationStrategy() {
                @Override
                public Project migrate(Project state) {
                    return rename.migrate(state);
                }

                @Override
                public Optional<String> sourceMetamodelId() {
                    return Optional.of(OLD);
                }

                @Override
                public Optional<String> targetMetamodelId() {
                    return Optional.of(NEW);
                }
            });
        }
    }

    /** Launches a node with {@link LibraryMigrations} named by a directory on its class path, as a jar in lib/ would. */
    private ServerLauncher.Node launch(JdbcDataSource ds) throws Exception {
        Path services = Files.createDirectories(dir.resolve("jar/META-INF/services"));
        Files.writeString(services.resolve(MigrationProvider.class.getName()), LibraryMigrations.class.getName());
        ClassLoader before = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(
                new URLClassLoader(new URL[] {dir.resolve("jar").toUri().toURL()}, before));
        try {
            return ServerLauncher.launch(ServerLauncher.Config.fromEnvironment(Map.of(
                    "VELLUM_REPOSITORY_PORT", "0", "VELLUM_ADMIN_PORT", "0",
                    "VELLUM_USERS", "op:secret,alice:pw", "VELLUM_OPERATORS", "op",
                    "VELLUM_DB_URL", ds.getURL(),
                    "VELLUM_BACKUP_DIR", dir.resolve("backups").toString())), ds);
        } finally {
            Thread.currentThread().setContextClassLoader(before);
        }
    }

    private static RepositoryHttpClient alice(ServerLauncher.Node node) {
        RepositoryHttpClient client = new RepositoryHttpClient(
                URI.create("http://localhost:" + node.repositoryPort()), HttpClient.newHttpClient());
        client.login("alice", "pw");
        return client;
    }

    private static AdminHttpClient admin(ServerLauncher.Node node, String user, String password) {
        AdminHttpClient admin = new AdminHttpClient(
                URI.create("http://localhost:" + node.adminPort()), HttpClient.newHttpClient());
        admin.login(user, password);
        return admin;
    }

    private static ChangePackage set(String feature, String from, String to) {
        return new ChangePackage(List.of(new AttributeOperation(BOOK, feature, from, to)), LOG);
    }

    private static Job finished(AdminHttpClient op, String id) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            Job job = op.listJobs().stream().filter(j -> j.id().equals(id)).findFirst().orElseThrow();
            if (job.status() != JobStatus.PENDING && job.status() != JobStatus.RUNNING) {
                return job;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("the upgrade did not finish");
    }

    @Test
    void closes_tries_backs_up_and_upgrades_over_the_admin_port() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:upgrade-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (ServerLauncher.Node node = launch(ds)) {
            RepositoryHttpClient alice = alice(node);
            InMemoryProject seed = new InMemoryProject();
            ModelElement book = ModelElement.create(BOOK, "Book");
            book.setAttribute("title", "EMF");
            seed.addElement(book);
            VersionId root = alice.share("library", seed, LOG, OLD);
            alice.createBranch("library", "feature", root);
            AdminHttpClient op = admin(node, "op", "secret");

            // Close and open, by hand.
            assertTrue(op.enterMaintenance("library", "back at noon"));
            assertFalse(op.enterMaintenance("library", "again"));
            assertEquals("op", op.maintenance().get(0).enteredBy());
            assertEquals("back at noon", op.maintenance().get(0).reason());
            var refused = assertThrows(ProjectInMaintenanceException.class,
                    () -> alice.commit("library", Branch.DEFAULT, root, set("title", "EMF", "mine"), LOG));
            assertTrue(refused.getMessage().contains("back at noon"));
            assertTrue(op.exitMaintenance("library"));
            assertFalse(op.exitMaintenance("library"));

            // Try it.
            assertEquals(List.of(new MigrationInfo("library-2", OLD, NEW)), op.migrations());
            UpgradePreview preview = op.previewUpgrade("library-2", null).get(0);
            assertEquals("library", preview.projectId());
            assertTrue(preview.ok());
            assertEquals(List.of("feature", Branch.DEFAULT), preview.branches().stream().map(b -> b.branch()).toList());
            assertEquals(Map.of("Book.title", 1), preview.branches().get(0).valuesGone());
            assertEquals(Map.of("Book.name", 1), preview.branches().get(0).valuesNew());
            assertEquals(null, preview.branches().get(0).violations(), "no target metamodel file, and it says so");
            assertEquals(root, alice.headOf("library", Branch.DEFAULT));

            // Do it.
            Job job = finished(op, op.startUpgrade("library-2", null, true));
            assertEquals(JobStatus.COMPLETED, job.status(), job.detail());
            assertTrue(op.maintenance().isEmpty());
            for (String branch : List.of("feature", Branch.DEFAULT)) {
                assertEquals("EMF", alice.checkout("library", branch).project().element(BOOK).getAttribute("name"));
            }
            try (var backups = Files.list(dir.resolve("backups"))) {
                Path backup = backups.toList().get(0);
                assertTrue(op.verifyBackup(Files.readAllBytes(backup)).ok());
            }
            assertThrows(ModelUpgradedException.class, () -> alice.update("library", Branch.DEFAULT, root));
            VersionId head = alice.headOf("library", Branch.DEFAULT);
            alice.commit("library", Branch.DEFAULT, head, set("name", "EMF", "mine"), LOG);
            assertTrue(op.recentAudit(50).stream().map(e -> e.action()).toList()
                    .containsAll(List.of("maintenance-enter", "maintenance-exit", "upgrade-preview", "upgrade-start",
                            "upgrade-backup", "upgrade")));
        }
    }

    /** Closed stays closed over a restart, which is what keeps users out of a half-finished upgrade when its node dies. */
    @Test
    void a_closure_outlives_the_node_that_made_it() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:closure-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        VersionId root;
        try (ServerLauncher.Node node = launch(ds)) {
            root = alice(node).share("library", new InMemoryProject(), LOG, OLD);
            admin(node, "op", "secret").enterMaintenance("library", "");
        }
        try (ServerLauncher.Node node = launch(ds)) {
            assertThrows(ProjectInMaintenanceException.class,
                    () -> alice(node).commit("library", Branch.DEFAULT, root, set("title", null, "mine"), LOG));
        }
    }

    @Test
    void only_an_operator_may() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:operator-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (ServerLauncher.Node node = launch(ds)) {
            alice(node).share("library", new InMemoryProject(), LOG, OLD);
            AdminHttpClient user = admin(node, "alice", "pw");
            assertThrows(AccessDeniedException.class, () -> user.enterMaintenance("library", ""));
            assertThrows(AccessDeniedException.class, () -> user.exitMaintenance("library"));
            assertThrows(AccessDeniedException.class, user::maintenance);
            assertThrows(AccessDeniedException.class, user::migrations);
            assertThrows(AccessDeniedException.class, () -> user.previewUpgrade("library-2", null));
            assertThrows(AccessDeniedException.class, () -> user.startUpgrade("library-2", null, true));
        }
    }
}
