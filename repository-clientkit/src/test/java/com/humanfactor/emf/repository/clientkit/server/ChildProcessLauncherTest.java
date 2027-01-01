package com.humanfactor.emf.repository.clientkit.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The production child-JVM launcher's decisions, in a build that runs them.
 *
 * <h2>Where these came from</h2>
 * The dist-resolution cases are moved verbatim in substance from
 * {@code com.vellum.workbench.tests.ServerDistResolutionTest}. They were good tests in the wrong place:
 * {@code repository-rcp} declares no modules outside the {@code tycho} profile, so neither they nor the class they
 * cover was built by the default build. Nothing about them needed Eclipse — they are filesystem logic over temp
 * directories — and the class they cover no longer lives there either.
 *
 * <p>The environment and settings cases are new. The child's environment is where the trial server's whole posture
 * is decided — its operator credential, its durable database, its parent PID for self-reaping — and none of it had
 * ever been asserted anywhere, in any profile. A launcher whose {@code VELLUM_DB_URL} silently stopped being set
 * would produce a trial server that loses every ACL grant on restart, which is a support ticket that reads like a
 * permissions bug.
 */
class ChildProcessLauncherTest {

    // ---- the child's environment ---------------------------------------------------------------------------------

    /**
     * The trial server's posture, as a map. Asserted item by item because each entry is a separate decision and a
     * missing one fails quietly: no operator credential is a server nobody can log into, no {@code VELLUM_DB_URL} is
     * a server that forgets its grants, no parent PID is a child that outlives its host and holds the H2 files.
     */
    @Test
    void theChildBootsAsAPersistentSingleUserTrialServer(@TempDir Path workspace) {
        ProcessBuilder builder = new ProcessBuilder("true");
        ChildProcessLauncher launcher = new ChildProcessLauncher(ChildProcessSettings.under(workspace));

        boolean persistent = launcher.configure(builder, 8080, 9090, "token-1");

        Map<String, String> env = builder.environment();
        assertEquals("8080", env.get("VELLUM_REPOSITORY_PORT"));
        assertEquals("9090", env.get("VELLUM_ADMIN_PORT"));
        assertEquals("admin:admin", env.get("VELLUM_USERS"), "the trial operator");
        assertEquals("local", env.get("VELLUM_AUTH_PROVIDER"),
                "the local provider, so admin is a real manageable credential and User Management works out of the box");
        assertEquals("admin", env.get("VELLUM_AUTH_LOCAL_BOOTSTRAP_USERNAME"));
        assertEquals("admin", env.get("VELLUM_AUTH_LOCAL_BOOTSTRAP_PASSWORD"));
        assertEquals("token-1", env.get("VELLUM_INSTANCE_TOKEN"));
        assertEquals("jdk", env.get("VELLUM_HTTP_PROVIDER"));
        assertEquals("true", env.get("VELLUM_EVENTS_ENABLED"));
        assertEquals(Long.toString(ProcessHandle.current().pid()), env.get("VELLUM_PARENT_PID"),
                "the child self-reaps on this pid if the host dies without an orderly teardown");

        assertTrue(persistent, "a writable workspace must give the child a durable database");
        assertNotNull(env.get("VELLUM_DB_URL"),
                "the child must be pointed at a file database — without one it forgets every ACL grant on restart, "
                        + "and the next session's commit is denied against a fresh, empty server");
        assertTrue(env.get("VELLUM_DB_URL").startsWith("jdbc:h2:file:"),
                "projects AND their ACL grants have to survive a restart: " + env.get("VELLUM_DB_URL"));
        // The half this assertion used to state and not check. A file-backed URL survives a clean shutdown on
        // its own; surviving a CRASH needs WRITE_DELAY=0, because H2 buffers by default and a killed JVM was
        // measured losing every acknowledged commit it had not yet flushed. "Have to survive a restart" is the
        // stronger claim, and it was being made by a check that only proved the data went to a file at all.
        assertTrue(env.get("VELLUM_DB_URL").contains("WRITE_DELAY=0"),
                "the child server's database buffers writes by default, so an acknowledged commit is lost if the "
                        + "process is killed rather than closed: " + env.get("VELLUM_DB_URL"));

        // And that it stays open between operations (D-208). H2 closes a file-backed database when its last
        // session goes, and closing compacts the whole store -- so with a connection opened and closed per
        // operation, the store was compacted and reopened in every gap. Asserted here because it is one
        // parameter in a string that looks like tuning and is not.
        assertTrue(env.get("VELLUM_DB_URL").contains("DB_CLOSE_DELAY=-1"),
                "a store compacted and reopened between every two operations is what this prevents: "
                        + env.get("VELLUM_DB_URL"));
        assertTrue(Files.isDirectory(workspace.resolve("vellum-local-server-data")),
                "the database directory is provisioned before the child is told to use it");
    }

    /** Durable storage is best-effort: an unusable data directory downgrades the child rather than failing the launch. */
    @Test
    void anUnusableDataDirectoryFallsBackToAnEphemeralChild(@TempDir Path workspace) throws IOException {
        Path blocked = workspace.resolve("blocked");
        Files.createFile(blocked); // a regular file where a directory must go — createDirectories will fail
        ChildProcessSettings settings = new ChildProcessSettings(0, "jdk", blocked, workspace, null,
                ChildProcessSettings.NO_PUBLICATION, () -> { });
        ProcessBuilder builder = new ProcessBuilder("true");

        boolean persistent = new ChildProcessLauncher(settings).configure(builder, 1, 2, "token-2");

        assertFalse(persistent, "the run-record must record ephemeral, matching what the child actually got");
        assertNull(builder.environment().get("VELLUM_DB_URL"),
                "an unset DB url is how the child knows to run in memory; a half-set one would fail at boot");
    }

    /** The pinned-port preference is honoured; the admin port is never pinned. */
    @Test
    void aPinnedRepositoryPortIsUsedAndTheAdminPortStaysFloating(@TempDir Path workspace) {
        ChildProcessSettings pinned = new ChildProcessSettings(7777, "auto", null, workspace, null,
                ChildProcessSettings.NO_PUBLICATION, () -> { });
        assertEquals(7777, pinned.fixedRepositoryPort());
        assertEquals("auto", pinned.httpProvider());
        assertThrows(IllegalArgumentException.class,
                () -> new ChildProcessSettings(-1, "jdk", null, workspace, null,
                        ChildProcessSettings.NO_PUBLICATION, () -> { }),
                "a negative port is a configuration error, not an ephemeral request");
    }

    // ---- where things live ---------------------------------------------------------------------------------------

    /** The log, the run-record and the database share a workspace, so a reset can clear them together. */
    @Test
    void theWorkspacePathsAreSiblings(@TempDir Path workspace) {
        ChildProcessSettings settings = ChildProcessSettings.under(workspace);
        assertEquals(workspace.resolve("vellum-local-server.log"), settings.logPath());
        assertEquals(workspace.resolve("vellum-local-server.pid"), settings.recordPath());
        assertEquals(workspace.resolve("vellum-local-server-data"), settings.databaseDir());
        assertNull(settings.bundledDist(), "a host with no install ships no bundled dist");
    }

    /** An explicit data directory is used verbatim — the Reset action targets the same one, so they must agree. */
    @Test
    void anExplicitDataDirectoryOverridesTheWorkspaceDefault(@TempDir Path workspace, @TempDir Path elsewhere) {
        ChildProcessSettings settings = new ChildProcessSettings(0, "jdk", elsewhere, workspace, null,
                ChildProcessSettings.NO_PUBLICATION, () -> { });
        assertEquals(elsewhere, settings.databaseDir());
        assertEquals(workspace.resolve("vellum-local-server.log"), settings.logPath(), "the log stays in the workspace");
    }

    /** Reset removes the database tree and the run-record, and says whether anything was left behind. */
    @Test
    void deletingDurableStateClearsTheDatabaseTree(@TempDir Path workspace) throws IOException {
        ChildProcessLauncher launcher = new ChildProcessLauncher(ChildProcessSettings.under(workspace));
        Path data = Files.createDirectories(workspace.resolve("vellum-local-server-data"));
        Files.writeString(data.resolve("db.mv.db"), "not really a database");

        assertTrue(launcher.deleteDurableState(), "nothing should be left behind");
        assertFalse(Files.exists(data));
        assertTrue(launcher.deleteDurableState(), "deleting state that is already gone is a success, not an error");
    }

    // ---- resolving the dist to launch against --------------------------------------------------------------------

    /** A directory that actually carries the server jar resolves to its {@code dir/*} glob, verbatim. */
    @Test
    void aPopulatedDistResolvesToItsGlob(@TempDir Path root) throws IOException {
        Path dist = seededServerDist(root.resolve("target").resolve("server-dist"));
        assertEquals(dist.toAbsolutePath() + File.separator + "*",
                ChildProcessLauncher.classpathForConfiguredDist(dist.toString()));
    }

    /** A non-directory value is a literal classpath the caller supplied — trusted verbatim, never validated. */
    @Test
    void aLiteralClasspathIsTrustedVerbatim() {
        String literal = "/opt/vellum/a.jar" + File.pathSeparator + "/opt/vellum/b.jar";
        assertEquals(literal, ChildProcessLauncher.classpathForConfiguredDist(literal));
    }

    /**
     * The running JVM's own classpath survives, because that is the value a real caller passes.
     *
     * <p>{@code LocalServerChildProcessTest} sets {@code -Dvellum.server.dist} to {@code java.class.path}, which is
     * the documented "literal classpath, trusted verbatim" route and the same one a developer takes. The test above
     * looked like it covered this and did not: its entries are Unix-shaped, so on Windows the string is
     * {@code /opt/a.jar;/opt/b.jar}, which is a legal path and parses. A real Windows classpath is
     * {@code C:\a.jar;C:\b.jar}, where the colons make {@code Path.of} throw {@code InvalidPathException} — a
     * launch that failed with "failed to launch local server", saying nothing about a path.
     *
     * <p>This one has whatever shape the platform actually produces, so it is the assertion the other could not
     * make. Being honest about its reach: on Linux it passes with or without the fix, because {@code /a:/b} parses
     * there. It fails on Windows without it.
     */
    @Test
    void theRunningJvmsOwnClasspathIsTrustedVerbatim() {
        String actual = System.getProperty("java.class.path");
        assertEquals(actual, ChildProcessLauncher.classpathForConfiguredDist(actual),
                "the JVM's own classpath is what a caller passes as a literal dist; it must come back unchanged");
    }

    /**
     * A Windows-shaped classpath is returned verbatim rather than parsed.
     *
     * <p>Written out literally so the failing shape is visible in the source rather than only reachable by running
     * on Windows. It passes on both platforms for different reasons — {@code ;} is the separator there, {@code :}
     * here — and either way the point stands: a multi-entry classpath is never handed to {@code Path.of}.
     */
    @Test
    void aWindowsShapedClasspathIsNeverParsedAsAPath() {
        String windows = "C:\\vellum\\a.jar;C:\\vellum\\b.jar";
        assertEquals(windows, ChildProcessLauncher.classpathForConfiguredDist(windows));
    }

    /** The reported misconfiguration: pointed at {@code target/classes}; recovers to the sibling {@code server-dist}. */
    @Test
    void pointingAtTargetClassesRecoversToTheSiblingServerDist(@TempDir Path root) throws IOException {
        Path target = Files.createDirectories(root.resolve("target"));
        Path classes = Files.createDirectories(target.resolve("classes"));
        Path dist = seededServerDist(target.resolve("server-dist"));
        assertEquals(dist.toAbsolutePath() + File.separator + "*",
                ChildProcessLauncher.classpathForConfiguredDist(classes.toString()));
    }

    /** Pointed at {@code target} itself (the module build dir): recovers to the child {@code server-dist}. */
    @Test
    void pointingAtTargetRecoversToTheChildServerDist(@TempDir Path root) throws IOException {
        Path target = Files.createDirectories(root.resolve("target"));
        Path dist = seededServerDist(target.resolve("server-dist"));
        assertEquals(dist.toAbsolutePath() + File.separator + "*",
                ChildProcessLauncher.classpathForConfiguredDist(target.toString()));
    }

    /** No jar and no recoverable {@code server-dist} nearby: an actionable failure that names the real directory. */
    @Test
    void anUnrecoverableDirectoryFailsWithActionableGuidance(@TempDir Path root) throws IOException {
        Path classes = Files.createDirectories(root.resolve("target").resolve("classes"));

        LocalServerException failure = assertThrows(LocalServerException.class,
                () -> ChildProcessLauncher.classpathForConfiguredDist(classes.toString()));

        assertTrue(failure.getMessage().contains(classes.toAbsolutePath().toString()),
                "names the empty/missing dist directory: " + failure.getMessage());
        assertTrue(failure.getMessage().contains("server-dist"),
                "points the user at server-dist: " + failure.getMessage());
    }

    /** Creates {@code dir} and drops a plausible {@code repository-server-*.jar} into it, returning the directory. */
    private static Path seededServerDist(Path dir) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("repository-server-1.13.0.jar"), "not really a jar");
        return dir;
    }
}
