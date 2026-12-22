package com.humanfactor.emf.repository.clientkit.cli;

import com.humanfactor.emf.repository.blob.InMemoryBlobStore;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.clientkit.files.BlobService;
import com.humanfactor.emf.repository.event.InMemoryNotificationTransport;
import com.humanfactor.emf.repository.event.NotificationTransport;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.security.AclAuthorizationStrategy;
import com.humanfactor.emf.repository.security.InMemoryAuthenticationStrategy;
import com.humanfactor.emf.repository.security.SessionManager;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.SecuredRepositoryService;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.transport.http.client.RepositoryHttpClient;
import com.humanfactor.emf.repository.transport.http.server.RepositoryHttpServer;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drives the {@link VellumCli} — a non-RCP consumer of the offline client-kit (ADR 0004) — through a full session
 * against a real HTTP server: login, list repositories, checkout, attach a file, commit (which uploads the blob),
 * and read history. Proves the kit's view-models, seams, and HTTP bindings compose into a working client with only
 * text presentation on top and no embedded server.
 */
class VellumCliTest {

    private static final LogMessage SHARE = new LogMessage("alice", Instant.ofEpochSecond(1_000), "share");

    private RepositoryHttpServer server;
    private URI baseUri;

    @BeforeEach
    void start() {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy().addUser("alice", "pw");
        SessionManager sessions = new SessionManager(users);
        NotificationTransport bus = new InMemoryNotificationTransport(); // publishes version events for the SSE endpoint
        RepositoryService service = new RepositoryService(new InMemoryPersistenceProvider()).withNotifications(bus);
        SecuredRepositoryService secured = new SecuredRepositoryService(service, sessions, new AclAuthorizationStrategy());
        // Worker threads so a held-open SSE stream (a `watch`) never starves other requests (e.g. another client's commit).
        server = new RepositoryHttpServer(secured, sessions, 0)
                .withWorkerThreads(6).withNotifications(bus).withBlobStore(new InMemoryBlobStore()).start();
        baseUri = URI.create("http://localhost:" + server.port());

        RepositoryHttpClient seed = new RepositoryHttpClient(baseUri, HttpClient.newHttpClient());
        seed.login("alice", "pw");
        InMemoryProject project = new InMemoryProject();
        project.addElement(ModelElement.create(ModelElementId.fromString("w"), "Widget"));
        seed.share("Widgets", project, SHARE);
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop();
        }
    }

    /** One Note, optionally titled — untitled breaks the rubric's required feature. */
    private static InMemoryProject note(String id, String title) {
        InMemoryProject project = new InMemoryProject();
        ModelElement note = ModelElement.create(ModelElementId.fromString(id), "Note");
        if (title != null) {
            note.setAttribute("title", title);
        }
        project.addElement(note);
        return project;
    }

    private VellumCli cli(Path workspace) {
        return new VellumCli(baseUri, HttpClient::newHttpClient, workspace);
    }

    @Test
    void drivesAFullOfflineClientSessionThroughTheKit(@TempDir Path workspace) {
        VellumCli cli = cli(workspace);

        assertTrue(cli.execute("login alice pw").contains("logged in as alice"));
        assertTrue(cli.execute("repos").contains("Widgets"), "the shared project is listed");
        assertTrue(cli.execute("checkout Widgets").contains("checked out Widgets"));
        assertTrue(cli.execute("status").contains("0 pending change(s)"), "clean after checkout");

        assertTrue(cli.execute("attach / notes.txt hello from the cli").contains("notes.txt"));
        String status = cli.execute("status");
        assertTrue(status.contains("1 blob(s) awaiting upload"), status);
        assertTrue(!status.contains("0 pending change(s)"), "the File node is a pending change: " + status);

        String commit = cli.execute("commit added notes");
        assertTrue(commit.contains("committed Widgets"), commit);
        assertTrue(commit.contains("1 blob(s) uploaded"), commit);

        assertTrue(cli.execute("history").contains("added notes"), "the commit shows in history");
        assertTrue(cli.execute("status").contains("0 blob(s) awaiting upload"), "clean again after commit");
    }

    /**
     * The inbound binding path, seen from a user's seat: a project whose metamodel the server holds gets a
     * conformance gate on checkout, and a commit that breaks the schema is refused with the reasons.
     *
     * <h2>What this is the far end of</h2>
     * A metamodel is published as bytes and fetched back as bytes; the server carries no format tag because it never
     * interprets what it holds. So nothing could turn a downloaded definition into a {@code MetamodelBinding}, and
     * the seam's mapper, recorder, conflict policy and validator were all unreachable in a shipped client — the only
     * production consumer of the binding registry resolved bindings at <em>share</em> time, to publish.
     *
     * <p>Which family is available is a property of the launch classpath. This CLI ships with none, so a plain
     * install gates nothing; the Rubric family is on the <em>test</em> classpath here, exactly as a user adds it to
     * the launch classpath. Nothing in this file names a Rubric class — {@code ServiceLoader} does the finding,
     * which is what makes it a seam rather than a dependency.
     */
    @Test
    void aPublishedMetamodelGatesCommitsFromTheCliWithoutTheCliKnowingTheFamily(@TempDir Path workspace) {
        String metamodelId = "https://example.org/metamodels/cli/1";
        RepositoryHttpClient seed = new RepositoryHttpClient(baseUri, HttpClient.newHttpClient());
        seed.login("alice", "pw");
        seed.putCatalogMetamodel(metamodelId, ("""
                { "$grammar": "vellum/rubric/1", "id": "%s",
                  "classes": { "Note": { "features": {
                    "title": { "attr": "string", "required": true } } } } }""".formatted(metamodelId))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        seed.share("Notes", note("n1", "Engines"), SHARE, metamodelId, null);
        seed.share("Untitled", note("n2", null), SHARE, metamodelId, null); // already breaks the required title

        VellumCli cli = cli(workspace);
        cli.execute("login alice pw");

        String checkedOut = cli.execute("checkout Notes");
        assertTrue(checkedOut.contains("conformance gate on"),
                "the checkout must report the gate it installed — a commit that starts being refused locally is a "
                        + "surprise otherwise: " + checkedOut);
        assertTrue(checkedOut.contains(metamodelId), "...and which metamodel it came from: " + checkedOut);

        // A project with no published metamodel gets no gate. Without this the assertion above would pass for a CLI
        // that printed the banner unconditionally.
        assertTrue(!cli.execute("checkout Widgets").contains("conformance gate"),
                "a project with no published metamodel must not claim a gate");

        // The conformant project commits, so the gate is not simply refusing everything.
        cli.execute("checkout Notes");
        assertTrue(cli.execute("attach / notes.txt hello").contains("notes.txt"));
        String committed = cli.execute("commit add an attachment");
        assertTrue(committed.contains("committed Notes"), committed);

        // The one that does not conform is refused locally, with what to fix.
        assertTrue(cli.execute("checkout Untitled").contains("conformance gate on"));
        cli.execute("attach / notes.txt hello");
        String refused = cli.execute("commit add an attachment");
        assertTrue(refused.contains("commit refused on Untitled"),
                "a project that does not conform must be refused before anything is sent: " + refused);
        assertTrue(refused.contains("nothing sent"), "the user has to know the server was not reached: " + refused);
        assertTrue(refused.contains("multiplicity") && refused.contains("title"),
                "the violation itself must be shown, or the gate refuses without saying what to fix: " + refused);
    }

    @Test
    void inspectShowsThePendingChangePackageSemanticAndRaw(@TempDir Path workspace) {
        VellumCli cli = cli(workspace);
        cli.execute("login alice pw");
        cli.execute("checkout Widgets");

        assertTrue(cli.execute("inspect").contains("nothing pending"), "clean after checkout");

        cli.execute("attach / notes.txt hello from the cli"); // a File node — one pending op

        String semantic = cli.execute("inspect");
        assertTrue(semantic.contains("recorded op(s)"), "reports the pending count: " + semantic);
        assertTrue(!semantic.contains("0 recorded op(s)"), "the attach is pending: " + semantic);
        assertTrue(semantic.contains("1. "), "lists the operation with a semantic label: " + semantic);

        String raw = cli.execute("inspect --raw");
        assertTrue(raw.contains("{") && raw.contains("operations"),
                "the raw view is the wire change package: " + raw);

        assertTrue(cli.execute("inspect --canonize").contains("(canonized)"),
                "the canonize flag reports the canonized set");
    }

    @Test
    void tracesCommitsAndWritesADiagnosticBundle(@TempDir Path workspace) throws Exception {
        VellumCli cli = cli(workspace);
        cli.execute("login alice pw");
        cli.execute("checkout Widgets");

        assertTrue(cli.execute("trace").contains("no operations traced yet"), "nothing before a commit");

        cli.execute("attach / notes.txt hello from the cli");
        assertTrue(cli.execute("commit added notes").contains("committed Widgets"));

        String trace = cli.execute("trace");
        assertTrue(trace.contains("commit") && trace.contains("COMMITTED"), "the commit is traced: " + trace);
        assertTrue(trace.contains("trace="), "the row carries the propagated trace id: " + trace);

        Path zip = workspace.resolve("diag.zip");
        String wrote = cli.execute("bundle " + zip);
        assertTrue(wrote.contains("wrote diagnostic bundle"), wrote);
        assertTrue(Files.size(zip) > 0, "the bundle zip was written");
    }

    @Test
    void tagsAVersionAndSeesItInHistory(@TempDir Path workspace) {
        VellumCli cli = cli(workspace);
        cli.execute("login alice pw");
        cli.execute("checkout Widgets");

        assertTrue(cli.execute("tags").contains("no tags on Widgets"), "no tags yet");

        String tagged = cli.execute("tag v1.0"); // tags the branch head
        assertTrue(tagged.contains("tagged") && tagged.contains("v1.0"), tagged);
        assertTrue(cli.execute("tags").contains("v1.0"), "the tag is listed");

        String history = cli.execute("history");
        assertTrue(history.contains("[v1.0]"), "the tagged version shows its tag in history: " + history);

        assertTrue(cli.execute("untag v1.0").contains("removed tag v1.0"));
        assertTrue(cli.execute("untag v1.0").contains("no such tag"), "removing again reports absence");
        assertTrue(cli.execute("tags").contains("no tags on Widgets"), "tag is gone");
    }

    @Test
    void guardsCommandsThatNeedLoginOrACheckout(@TempDir Path workspace) {
        VellumCli cli = cli(workspace);

        assertTrue(cli.execute("repos").contains("not logged in"));
        assertTrue(cli.execute("status").contains("not logged in"));

        cli.execute("login alice pw");
        assertTrue(cli.execute("status").contains("no project checked out"));
        assertTrue(cli.execute("commit whatever").contains("no project checked out"));
    }

    @Test
    void reportsUnknownCommandsAndHelp(@TempDir Path workspace) {
        VellumCli cli = cli(workspace);
        assertTrue(cli.execute("help").contains("commit"));
        assertTrue(cli.execute("frobnicate the widget").contains("unknown command: frobnicate"));
        assertTrue(cli.execute("").isEmpty(), "blank line is a no-op");
    }

    @Test
    void managesRoleGrantsWithTheLastAdminGuard(@TempDir Path workspace) {
        VellumCli cli = cli(workspace);
        cli.execute("login alice pw");
        cli.execute("checkout Widgets");

        assertTrue(cli.execute("perms").contains("alice\tADMIN"), "the sharer is admin");

        assertTrue(cli.execute("grant bob WRITER").contains("granted WRITER to bob"));
        assertTrue(cli.execute("perms").contains("bob\tWRITER"));
        assertTrue(cli.execute("grant carol nope").contains("unknown role"));

        // The kit's last-admin invariant is enforced client-side, before the server.
        assertTrue(cli.execute("revoke alice").contains("must keep at least one admin"));
        assertTrue(cli.execute("revoke bob").contains("revoked bob"));
    }

    @Test
    void secondClientAutoUpdatesOverSseWhenTheFirstCommits(@TempDir Path workspace) throws Exception {
        Path aRoot = Files.createDirectories(workspace.resolve("a"));
        Path bRoot = Files.createDirectories(workspace.resolve("b"));
        VellumCli a = cli(aRoot);
        VellumCli b = cli(bRoot);

        a.execute("login alice pw");
        a.execute("checkout Widgets");
        b.execute("login alice pw");
        b.execute("checkout Widgets");

        assertTrue(b.execute("watch").contains("watching Widgets"));

        // A attaches a file and commits; the server pushes a version event down B's SSE stream.
        a.execute("attach / spec.txt hello from A");
        assertTrue(a.execute("commit add spec").contains("committed Widgets"));

        String note = await(() -> b.execute("updates"), "auto-updated", 10);
        assertTrue(note.contains("auto-updated Widgets"), "B applied A's commit automatically: " + note);
        assertTrue(b.execute("files /").contains("spec.txt"), "A's attachment is now in B's checkout");

        assertTrue(b.execute("unwatch").contains("stopped watching"));
    }

    @Test
    void manualUpdatePullsAnotherClientsCommit(@TempDir Path workspace) throws Exception {
        Path aRoot = Files.createDirectories(workspace.resolve("a"));
        Path bRoot = Files.createDirectories(workspace.resolve("b"));
        VellumCli a = cli(aRoot);
        VellumCli b = cli(bRoot);

        a.execute("login alice pw");
        a.execute("checkout Widgets");
        b.execute("login alice pw");
        b.execute("checkout Widgets");

        assertTrue(b.execute("update").contains("already up to date"));

        a.execute("attach / readme.md hi");
        a.execute("commit docs");

        assertTrue(b.execute("update").contains("updated Widgets"), "B pulls A's commit on demand");
        assertTrue(b.execute("files /").contains("readme.md"));
    }

    @Test
    void resolvesAFileConflictChooseSideInTheCli(@TempDir Path workspace) throws Exception {
        VellumCli a = cli(Files.createDirectories(workspace.resolve("a")));
        VellumCli b = cli(Files.createDirectories(workspace.resolve("b")));

        // A creates and commits an attachment; B checks out the version that has it.
        a.execute("login alice pw");
        a.execute("checkout Widgets");
        a.execute("attach / logo.png original-bytes");
        assertTrue(a.execute("commit add logo").contains("committed"));

        b.execute("login alice pw");
        b.execute("checkout Widgets");

        // Both sides repoint the same file at different bytes; A commits first.
        a.execute("replace logo.png A-version");
        assertTrue(a.execute("commit swap logo").contains("committed"));
        b.execute("replace logo.png B-version");

        // B's update collides — an interactive merge opens, rendered as a choose-side file row.
        assertTrue(b.execute("update").contains("conflict: 1 conflict"));
        String rows = b.execute("merge");
        assertTrue(rows.contains("logo.png") && rows.contains("yours") && rows.contains("incoming"), rows);

        assertTrue(b.execute("keep-mine 0").contains("keep mine"));
        assertTrue(b.execute("resolve").contains("merged Widgets"));

        // Local side won: B's file now references B's bytes.
        String bHash = BlobService.sha256("B-version".getBytes(java.nio.charset.StandardCharsets.UTF_8)).substring(0, 10);
        assertTrue(b.execute("files /").contains(bHash), "B keeps its own content: " + b.execute("files /"));
    }

    /** Polls {@code action} until its output contains {@code needle} or the timeout elapses; returns the last output. */
    private static String await(java.util.function.Supplier<String> action, String needle, int seconds)
            throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(seconds);
        String last = "";
        while (System.nanoTime() < deadline) {
            last = action.get();
            if (last.contains(needle)) {
                return last;
            }
            Thread.sleep(50);
        }
        return last;
    }

    /**
     * The history listing names the committer the server recorded, shows the client-written log author beside it
     * when the two differ, and marks the log author as unverified for a version with no recorded committer.
     */
    @Test
    void historyNamesTheRecordedCommitterAndMarksAnUnverifiedAuthor() {
        var id = com.humanfactor.emf.repository.version.VersionId.of("v1");
        assertEquals("alice", VellumCli.committerOf(new com.humanfactor.emf.repository.clientkit.history.HistoryEntry(
                id, "trunk", "alice", "m", 1, false, null, null, null, null, null, "alice")));
        assertEquals("alice, log author vellum-emf", VellumCli.committerOf(
                new com.humanfactor.emf.repository.clientkit.history.HistoryEntry(
                        id, "trunk", "vellum-emf", "m", 1, false, null, null, null, null, null, "alice")));
        assertEquals("vellum-emf, unverified", VellumCli.committerOf(
                new com.humanfactor.emf.repository.clientkit.history.HistoryEntry(
                        id, "trunk", "vellum-emf", "m", 1, false, null, null, null, null, null, null)));
    }
}
