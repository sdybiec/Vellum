package com.humanfactor.emf.repository.clientkit.cli;

import com.humanfactor.emf.repository.api.CheckoutResult;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.client.SyncResults.CommitResult;
import com.humanfactor.emf.repository.client.SyncResults.UpdateResult;
import com.humanfactor.emf.repository.client.workspace.Protocol;
import com.humanfactor.emf.repository.client.workspace.ServerInfo;
import com.humanfactor.emf.repository.client.workspace.SessionAuthenticator;
import com.humanfactor.emf.repository.clientkit.WorkspaceView;
import com.humanfactor.emf.repository.clientkit.acl.HttpAclGateway;
import com.humanfactor.emf.repository.clientkit.acl.PermissionsModel;
import com.humanfactor.emf.repository.clientkit.diag.ChangePackageInspector;
import com.humanfactor.emf.repository.clientkit.diag.DiagnosticBundle;
import com.humanfactor.emf.repository.clientkit.diag.DiagnosticsRecorder;
import com.humanfactor.emf.repository.clientkit.diag.TraceEntry;
import com.humanfactor.emf.repository.clientkit.files.Attachment;
import com.humanfactor.emf.repository.clientkit.files.BlobService;
import com.humanfactor.emf.repository.clientkit.files.HttpBlobTransport;
import com.humanfactor.emf.repository.clientkit.files.ProjectSpaceFileNodeStore;
import com.humanfactor.emf.repository.clientkit.history.HistoryModel;
import com.humanfactor.emf.repository.clientkit.history.HistoryMarker;
import com.humanfactor.emf.repository.clientkit.history.HistoryRow;
import com.humanfactor.emf.repository.clientkit.history.HttpHistoryGateway;
import com.humanfactor.emf.repository.clientkit.mapping.MetamodelBinding;
import com.humanfactor.emf.repository.clientkit.merge.FileConflictRenderer;
import com.humanfactor.emf.repository.clientkit.merge.MergeRow;
import com.humanfactor.emf.repository.clientkit.merge.MergeSession;
import com.humanfactor.emf.repository.clientkit.realtime.AutoUpdateEvent;
import com.humanfactor.emf.repository.clientkit.realtime.AutoUpdater;
import com.humanfactor.emf.repository.clientkit.realtime.SseCommitNotifier;
import com.humanfactor.emf.repository.clientkit.realtime.UpdateGuard;
import com.humanfactor.emf.repository.clientkit.repo.HttpRepositoryGateway;
import com.humanfactor.emf.repository.clientkit.repo.ModelRepositoriesModel;
import com.humanfactor.emf.repository.clientkit.repo.RemoteProjectEntry;
import com.humanfactor.emf.repository.clientkit.repo.ServerSession;
import com.humanfactor.emf.repository.clientkit.repo.WorkspaceActions;
import com.humanfactor.emf.repository.clientkit.sync.CommitViewModel;
import com.humanfactor.emf.repository.clientkit.sync.ControllerSyncGateway;
import com.humanfactor.emf.repository.clientkit.sync.UpdateViewModel;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.Canonization;
import com.humanfactor.emf.repository.security.Credentials;
import com.humanfactor.emf.repository.security.Role;
import com.humanfactor.emf.repository.security.SessionId;
import com.humanfactor.emf.repository.transport.Json;
import com.humanfactor.emf.repository.validate.ModelValidator;
import com.humanfactor.emf.repository.validate.Violation;
import com.humanfactor.emf.repository.transport.http.client.RepositoryHttpClient;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Supplier;

/**
 * A headless, non-RCP reference client over the offline client-kit (ADR 0004). It talks to a <b>remote</b> HTTP
 * server and drives the kit's view-models — repositories (M4), checkout, commit (M5), file attachments (M9), and
 * history (M7) — supplying only text presentation and a synchronous execution model. Its whole point is to prove
 * the extraction pays off: a second consumer of the kit that reuses every view-model, seam, and HTTP binding, and
 * embeds no server.
 *
 * <p>{@link #execute(String)} runs one command and returns its output, so the CLI is fully unit-testable;
 * {@link #main(String[])} wires it to stdin/stdout.
 */
public final class VellumCli {

    private final URI baseUri;
    private final Supplier<HttpClient> httpClients;
    private final Path workspaceRoot;

    private RepositoryHttpClient client; // null until login
    private String user;
    private ServerSession connection;
    private WorkspaceView workspace;
    private final Map<String, Checkout> checkouts = new LinkedHashMap<>();
    private final Map<String, AutoUpdater> watchers = new LinkedHashMap<>();
    private final Map<String, Queue<String>> notifications = new ConcurrentHashMap<>();
    private final Map<String, MergeSession> merges = new LinkedHashMap<>(); // an in-flight merge per conflicted project
    private final DiagnosticsRecorder trace = new DiagnosticsRecorder(); // M10 sync trace over this session's ops
    private String current; // the project subsequent commands act on

    /** One checked-out project: its editing space plus the kit bindings that act on it. */
    private record Checkout(ProjectSpace space, ControllerSyncGateway sync, BlobService blobs) {
    }

    public VellumCli(URI baseUri, Supplier<HttpClient> httpClients, Path workspaceRoot) {
        this.baseUri = Objects.requireNonNull(baseUri, "baseUri");
        this.httpClients = Objects.requireNonNull(httpClients, "httpClients");
        this.workspaceRoot = Objects.requireNonNull(workspaceRoot, "workspaceRoot");
    }

    /** Runs one command line and returns its rendered output (never throws — errors are returned as text). */
    public String execute(String line) {
        String[] t = line.strip().split("\\s+");
        if (t.length == 0 || t[0].isEmpty()) {
            return "";
        }
        try {
            return switch (t[0]) {
                case "login" -> login(arg(t, 1), arg(t, 2));
                case "repos" -> repos();
                case "checkout" -> checkout(arg(t, 1));
                case "use" -> use(arg(t, 1));
                case "status" -> status();
                case "inspect" -> inspect(t);
                case "files" -> files(t.length > 1 ? arg(t, 1) : "/");
                case "attach" -> attach(arg(t, 1), arg(t, 2), tail(line, 3));
                case "replace" -> replace(arg(t, 1), tail(line, 2));
                case "commit" -> commit(tail(line, 1));
                case "update" -> update();
                case "merge" -> merge();
                case "keep-mine" -> keep(arg(t, 1), com.humanfactor.emf.repository.merge.MergeChoice.ACCEPT_LOCAL);
                case "keep-theirs" -> keep(arg(t, 1), com.humanfactor.emf.repository.merge.MergeChoice.ACCEPT_INCOMING);
                case "keep-all-mine" -> keepAll(com.humanfactor.emf.repository.merge.MergeChoice.ACCEPT_LOCAL);
                case "keep-all-theirs" -> keepAll(com.humanfactor.emf.repository.merge.MergeChoice.ACCEPT_INCOMING);
                case "resolve" -> resolve();
                case "history" -> history();
                case "tag" -> tag(arg(t, 1), arg(t, 2));
                case "tags" -> tags();
                case "untag" -> untag(arg(t, 1));
                case "perms" -> perms();
                case "grant" -> grant(arg(t, 1), arg(t, 2));
                case "revoke" -> revoke(arg(t, 1));
                case "watch" -> watch();
                case "updates" -> updates();
                case "unwatch" -> unwatch();
                case "trace" -> showTrace();
                case "bundle" -> bundle(arg(t, 1));
                case "help" -> help();
                default -> "unknown command: " + t[0] + " (try `help`)";
            };
        } catch (CliError e) {
            return e.getMessage();
        } catch (RuntimeException e) {
            return "error: " + e.getMessage();
        }
    }

    // ---- commands ----------------------------------------------------------------------------------

    private String login(String user, String password) {
        RepositoryHttpClient http = new RepositoryHttpClient(baseUri, httpClients.get());
        String sid = http.login(user, password);
        ServerSession conn = new ServerSession(
                new ServerInfo("cli", baseUri.getHost(), baseUri.getPort(), Protocol.HTTPS, null));
        SessionAuthenticator authenticator = credentials -> new SessionId(sid);
        conn.login(new Credentials(user, password), authenticator);
        WorkspaceView ws = WorkspaceView.atRoot(workspaceRoot);
        ws.restore();

        closeWatchers();
        this.client = http;
        this.user = user;
        this.connection = conn;
        this.workspace = ws;
        this.checkouts.clear();
        this.notifications.clear();
        this.merges.clear();
        this.current = null;
        return "logged in as " + user + " @ " + baseUri;
    }

    private String repos() {
        requireLogin();
        ModelRepositoriesModel repos = new ModelRepositoriesModel(connection, new HttpRepositoryGateway(client),
                workspace);
        repos.refresh();
        List<RemoteProjectEntry> entries = repos.entries();
        if (entries.isEmpty()) {
            return "(no projects on the server)";
        }
        StringBuilder out = new StringBuilder();
        for (RemoteProjectEntry entry : entries) {
            out.append(entry.projectId())
               .append(entry.checkedOutLocally() ? "\t[checked out]" : "\t[remote]")
               .append('\n');
        }
        return out.toString().stripTrailing();
    }

    /**
     * Checks a project out and, when a metamodel binding for it can be rebuilt from what the server holds, installs
     * that binding's conformance validator as the pre-commit gate (ADR 0013).
     *
     * <p>This is the inbound binding path's first production consumer. Which families are available is a property of
     * the classpath — {@code MetamodelBindings.serviceLoaded()} finds whatever binding modules are present, and this
     * CLI ships with none, so a plain install gates nothing. Adding {@code repository-clientkit-jsonld} (or
     * {@code -emf}) to the launch classpath turns it on, which is what the {@code ServiceLoader} seam is for.
     *
     * <p>The gate is <b>reported</b> rather than silent: a commit that starts being refused locally is a surprise
     * unless the checkout said the gate was installed and which family installed it.
     */
    private String checkout(String projectId) {
        requireLogin();
        CheckoutResult co = client.checkout(projectId, Branch.DEFAULT);
        ProjectSpace space = new ProjectSpace(projectId, co.project(), co.version());
        ControllerSyncGateway sync = new ControllerSyncGateway(client, space);
        String gate = "";
        Optional<MetamodelBinding<?>> binding = WorkspaceActions.bindingFor(client, projectId);
        Optional<ModelValidator> validator = binding.flatMap(MetamodelBinding::validator);
        if (validator.isPresent()) {
            sync.withPreCommitValidator(validator.get());
            gate = "  (conformance gate on, from " + binding.orElseThrow().metamodelId() + ")";
        }
        checkouts.put(projectId, new Checkout(space, sync,
                new BlobService(new ProjectSpaceFileNodeStore(space), new HttpBlobTransport(client))));
        current = projectId;
        return "checked out " + projectId + " @ " + co.version().value() + gate;
    }

    private String use(String projectId) {
        if (!checkouts.containsKey(projectId)) {
            return "not checked out: " + projectId + " (run `checkout " + projectId + "`)";
        }
        current = projectId;
        return "now on " + projectId;
    }

    private String status() {
        Checkout c = requireCurrent();
        int pending = new CommitViewModel(current, c.sync()).preview().overallCount();
        int uploads = c.blobs().pendingUploadCount();
        return "project " + current + " @ " + c.space().baseVersion().value()
                + ": " + pending + " pending change(s), " + uploads + " blob(s) awaiting upload";
    }

    /**
     * The pending change package for the current checkout — what the next {@code commit} will send (M10 diagnostics
     * through the kit's {@link ChangePackageInspector}). {@code inspect --canonize} shows the canonized set commit
     * actually applies; {@code inspect --raw} prints the exact wire JSON instead of semantic labels.
     */
    private String inspect(String[] tokens) {
        Checkout c = requireCurrent();
        boolean raw = hasFlag(tokens, "--raw");
        boolean canonize = hasFlag(tokens, "--canonize");
        List<AbstractOperation> recorded = c.space().pendingOperations();
        List<AbstractOperation> ops = canonize ? Canonization.canonize(recorded) : recorded;
        ChangePackageInspector inspector = new ChangePackageInspector();

        StringBuilder out = new StringBuilder("project ").append(current)
                .append(" @ ").append(c.space().baseVersion().value()).append(": ")
                .append(recorded.size()).append(" recorded op(s) · ")
                .append(inspector.compositeCount(ops)).append(" composite / ")
                .append(inspector.overallCount(ops)).append(" overall")
                .append(canonize ? " (canonized)" : "");
        if (recorded.isEmpty()) {
            return out.append("\n  nothing pending").toString();
        }
        if (raw) {
            LogMessage log = new LogMessage(user, Instant.EPOCH, "(pending — not yet committed)");
            return out.append('\n').append(Json.write(inspector.rawWire(ops, log))).toString();
        }
        List<String> labels = inspector.semantic(ops);
        for (int i = 0; i < labels.size(); i++) {
            out.append("\n  ").append(i + 1).append(". ").append(labels.get(i));
        }
        return out.toString();
    }

    private static boolean hasFlag(String[] tokens, String flag) {
        for (String token : tokens) {
            if (token.equals(flag)) {
                return true;
            }
        }
        return false;
    }

    /** The version an update landed, for the M10 trace range — only when it actually moved the head. */
    private static String landedVersion(UpdateResult result) {
        return switch (result.status()) {
            case UPDATED, MERGED -> result.version().value();
            default -> null;
        };
    }

    /**
     * The session's Sync Trace (M10 through the kit's {@link DiagnosticsRecorder}): every {@code commit}/{@code
     * update} timed and recorded with the W3C {@code traceId} it propagated and the version range it produced.
     */
    private String showTrace() {
        requireLogin();
        List<TraceEntry> entries = trace.entries();
        if (entries.isEmpty()) {
            return "no operations traced yet (commit or update to record one)";
        }
        StringBuilder out = new StringBuilder("sync trace (" + entries.size() + " op(s)):");
        for (TraceEntry e : entries) {
            out.append("\n  #").append(e.seq()).append(' ').append(e.op())
                    .append(' ').append(e.durationMillis()).append("ms ").append(e.status());
            if (e.hasChangePackage()) {
                out.append(' ').append(shortHash(e.fromVersion())).append('→').append(shortHash(e.toVersion()));
            }
            if (e.traceId() != null) {
                out.append(" trace=").append(e.traceId());
            }
        }
        return out.toString();
    }

    /** Writes a diagnostic bundle (README + the sync-trace NDJSON) as a zip for a bug report (M10 §7). */
    private String bundle(String path) {
        requireLogin();
        if (path.isBlank()) {
            return "usage: bundle <path>";
        }
        DiagnosticBundle bundle = new DiagnosticBundle()
                .add("README.txt", "Vellum CLI diagnostic bundle\nuser: " + user
                        + "\nserver: " + baseUri + "\ntrace entries: " + trace.entries().size() + "\n")
                .addTrace(trace);
        try {
            bundle.writeTo(Path.of(path));
        } catch (Exception failed) {
            return "could not write bundle to " + path + ": " + failed.getMessage();
        }
        return "wrote diagnostic bundle to " + path + " (" + trace.entries().size() + " trace op(s))";
    }

    private String attach(String folderPath, String name, String content) {
        Checkout c = requireCurrent();
        if (folderPath.isEmpty() || name.isEmpty()) {
            return "usage: attach <folder> <name> <content…>";
        }
        Attachment a = c.blobs().attach(folderPath, name, content.getBytes(StandardCharsets.UTF_8), contentType(name));
        return "attached " + a.path() + "  (" + a.size() + " B, " + shortHash(a.blobHash()) + ") — commit to upload";
    }

    private String commit(String message) {
        Checkout c = requireCurrent();
        if (message.isBlank()) {
            return "usage: commit <message…>";
        }
        CommitViewModel commit = new CommitViewModel(current, c.sync());
        if (!commit.canCommit()) {
            return "nothing to commit on " + current;
        }
        int uploaded = c.blobs().uploadPending(); // push cache-only attachment bytes before the structure change
        String base = c.space().baseVersion().value();
        CommitResult result = trace.aroundVersioned("commit", current, base,
                () -> commit.commit(user, message), r -> r.status().name(),
                r -> r.isCommitted() ? r.newVersion().value() : null);
        if (result.isInvalid()) {
            // The pre-commit gate refused it. Reporting only "rejected" would hide the one thing the gate is for:
            // what to fix. Nothing was sent and the pending edits are kept, so a retry after the fix works.
            StringBuilder out = new StringBuilder("commit refused on " + current + " — the workspace does not "
                    + "conform to its metamodel (" + result.violations().size() + " violation(s), nothing sent):");
            for (Violation violation : result.violations()) {
                out.append("\n  ").append(violation);
            }
            return out.toString();
        }
        if (!result.isCommitted()) {
            return "commit rejected on " + current;
        }
        String blobs = uploaded > 0 ? " (" + uploaded + " blob(s) uploaded)" : "";
        return "committed " + current + " @ " + result.newVersion().value() + blobs;
    }

    private String history() {
        Checkout c = requireCurrent();
        HistoryModel history = new HistoryModel(new HttpHistoryGateway(client), current, Branch.DEFAULT,
                c.space().baseVersion());
        history.refresh();
        StringBuilder out = new StringBuilder();
        for (HistoryRow row : history.rows()) {
            String marker = row.markers().contains(HistoryMarker.HEAD) ? "HEAD"
                    : row.markers().contains(HistoryMarker.BASE) ? "BASE" : "    ";
            out.append(shortHash(row.entry().id().value())).append(' ')
               .append(marker).append("  ")
               .append(row.entry().message())
               .append("  (").append(committerOf(row.entry())).append(")");
            if (row.entry().isTagged()) {
                out.append("  [").append(String.join(", ", row.entry().tags())).append(']');
            }
            out.append('\n');
        }
        return out.toString().stripTrailing();
    }

    /**
     * Who committed a history row: the server-recorded {@code committedBy}, with the client-written log author
     * beside it when the two differ, or — for a version the server recorded no committer for — the log author
     * marked as the client's own claim.
     */
    static String committerOf(com.humanfactor.emf.repository.clientkit.history.HistoryEntry entry) {
        if (entry.committedBy() == null) {
            return entry.author() + ", unverified";
        }
        if (entry.author() == null || entry.committedBy().equals(entry.author())) {
            return entry.committedBy();
        }
        return entry.committedBy() + ", log author " + entry.author();
    }

    /** Binds a named tag to a version (default: the current branch head) — M7 tags from a non-RCP client. */
    private String tag(String name, String versionArg) {
        requireCurrent();
        if (name.isEmpty()) {
            return "usage: tag <name> [versionId]";
        }
        VersionId target = versionArg.isEmpty() ? client.headOf(current, Branch.DEFAULT) : VersionId.of(versionArg);
        client.tag(current, target, name);
        return "tagged " + shortHash(target.value()) + " as " + name;
    }

    /** Lists the current project's tags as {@code name -> shortHash}. */
    private String tags() {
        requireCurrent();
        Map<String, VersionId> tags = client.tags(current);
        if (tags.isEmpty()) {
            return "(no tags on " + current + ")";
        }
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, VersionId> tag : tags.entrySet()) {
            out.append(tag.getKey()).append(" -> ").append(shortHash(tag.getValue().value())).append('\n');
        }
        return out.toString().stripTrailing();
    }

    /** Removes a named tag from the current project. */
    private String untag(String name) {
        requireCurrent();
        if (name.isEmpty()) {
            return "usage: untag <name>";
        }
        return client.removeTag(current, name) ? "removed tag " + name : "no such tag: " + name;
    }

    private String files(String folderPath) {
        Checkout c = requireCurrent();
        List<Attachment> attachments = c.blobs().list(folderPath);
        if (attachments.isEmpty()) {
            return "(no attachments under " + folderPath + ")";
        }
        StringBuilder out = new StringBuilder();
        for (Attachment a : attachments) {
            out.append(a.path()).append('\t').append(a.size()).append(" B")
               .append('\t').append(shortHash(a.blobHash()))
               .append(c.blobs().isPendingUpload(a) ? "\t[not uploaded]" : "")
               .append('\n');
        }
        return out.toString().stripTrailing();
    }

    private String replace(String name, String content) {
        Checkout c = requireCurrent();
        if (name.isEmpty()) {
            return "usage: replace <name> <content…>";
        }
        Attachment target = c.blobs().list("/").stream()
                .filter(a -> a.name().equals(name) || a.path().equals(name))
                .findFirst().orElse(null);
        if (target == null) {
            return "no such attachment: " + name + " (see `files`)";
        }
        Attachment updated = c.blobs().replace(target, content.getBytes(StandardCharsets.UTF_8));
        return "replaced " + updated.path() + "  (" + updated.size() + " B, " + shortHash(updated.blobHash())
                + ") — commit to upload";
    }

    private String update() {
        Checkout c = requireCurrent();
        String base = c.space().baseVersion().value();
        UpdateViewModel updates = new UpdateViewModel(c.sync());
        UpdateResult result = trace.aroundVersioned("update", current, base,
                () -> updates.update(), r -> r.status().name(), VellumCli::landedVersion);
        switch (result.status()) {
            case UP_TO_DATE:
                return current + " is already up to date";
            case UPDATED:
                merges.remove(current);
                return "updated " + current + " to " + result.version().value();
            case MERGED:
                merges.remove(current);
                return "merged incoming changes into " + current + " at " + result.version().value();
            case CONFLICT:
            default:
                // Open an interactive merge over the conflict inbox; file conflicts render as choose-side file rows.
                MergeSession session = new MergeSession(c.sync().conflicts(),
                        new FileConflictRenderer(c.space().project()));
                merges.put(current, session);
                return "conflict: " + session.rows().size() + " conflict(s) to resolve — `merge` to list, "
                        + "keep-mine/keep-theirs <n> (or keep-all-mine/keep-all-theirs), then `resolve`";
        }
    }

    private String merge() {
        requireCurrent();
        MergeSession session = requireMerge();
        StringBuilder out = new StringBuilder();
        List<MergeRow> rows = session.rows();
        for (int i = 0; i < rows.size(); i++) {
            MergeRow row = rows.get(i);
            String mark = row.choice().map(ch -> ch == com.humanfactor.emf.repository.merge.MergeChoice.ACCEPT_LOCAL
                    ? "[mine]  " : "[theirs]").orElse("[ ? ]  ");
            out.append('[').append(i).append("] ").append(mark).append(' ').append(row.description()).append('\n');
        }
        for (String warning : session.softWarnings()) {
            out.append("  (soft) ").append(warning).append('\n');
        }
        out.append(session.isComplete() ? "all resolved — run `resolve`"
                : session.unresolvedCount() + " unresolved");
        return out.toString();
    }

    private String keep(String indexArg, com.humanfactor.emf.repository.merge.MergeChoice choice) {
        requireCurrent();
        MergeSession session = requireMerge();
        int index;
        try {
            index = Integer.parseInt(indexArg);
        } catch (NumberFormatException bad) {
            return "usage: keep-mine <row>  /  keep-theirs <row>";
        }
        if (index < 0 || index >= session.rows().size()) {
            return "no such conflict row: " + index;
        }
        session.resolve(index, choice);
        return "row " + index + " → " + (choice == com.humanfactor.emf.repository.merge.MergeChoice.ACCEPT_LOCAL
                ? "keep mine" : "keep theirs")
                + (session.isComplete() ? " (all resolved — run `resolve`)" : "");
    }

    private String keepAll(com.humanfactor.emf.repository.merge.MergeChoice choice) {
        requireCurrent();
        MergeSession session = requireMerge();
        if (choice == com.humanfactor.emf.repository.merge.MergeChoice.ACCEPT_LOCAL) {
            session.keepAllLocal();
        } else {
            session.keepAllIncoming();
        }
        return "kept all " + (choice == com.humanfactor.emf.repository.merge.MergeChoice.ACCEPT_LOCAL ? "mine" : "theirs")
                + " — run `resolve`";
    }

    private String resolve() {
        Checkout c = requireCurrent();
        MergeSession session = requireMerge();
        if (!session.isComplete()) {
            return session.unresolvedCount() + " conflict(s) still unresolved — see `merge`";
        }
        UpdateResult result = c.sync().resolveWith(session.prompt());
        if (result.status() == UpdateResult.Status.MERGED) {
            merges.remove(current);
            return "merged " + current + " @ " + result.version().value();
        }
        return "merge did not apply (" + result.status() + ")";
    }

    private MergeSession requireMerge() {
        MergeSession session = merges.get(current);
        if (session == null) {
            throw new CliError("no active merge on " + current + " (run `update`)");
        }
        return session;
    }

    private String perms() {
        requireCurrent();
        PermissionsModel permissions = new PermissionsModel(new HttpAclGateway(client), current);
        permissions.refresh();
        StringBuilder out = new StringBuilder();
        permissions.grants().forEach((u, role) -> out.append(u).append('\t').append(role).append('\n'));
        return out.toString().stripTrailing();
    }

    private String grant(String username, String roleName) {
        requireCurrent();
        if (username.isEmpty() || roleName.isEmpty()) {
            return "usage: grant <user> <READER|WRITER|ADMIN>";
        }
        Role role;
        try {
            role = Role.valueOf(roleName.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException bad) {
            return "unknown role: " + roleName + " (READER|WRITER|ADMIN)";
        }
        PermissionsModel permissions = new PermissionsModel(new HttpAclGateway(client), current);
        permissions.refresh();
        permissions.grant(username, role);
        return "granted " + role + " to " + username + " on " + current;
    }

    private String revoke(String username) {
        requireCurrent();
        if (username.isEmpty()) {
            return "usage: revoke <user>";
        }
        PermissionsModel permissions = new PermissionsModel(new HttpAclGateway(client), current);
        permissions.refresh();
        if (!permissions.canRevoke(username)) {
            return "cannot revoke " + username + ": a project must keep at least one admin";
        }
        permissions.revoke(username);
        return "revoked " + username + " on " + current;
    }

    private String watch() {
        Checkout c = requireCurrent();
        if (watchers.containsKey(current)) {
            return "already watching " + current;
        }
        String project = current;
        Queue<String> inbox = notifications.computeIfAbsent(project, k -> new ConcurrentLinkedQueue<>());
        AutoUpdater updater = new AutoUpdater(project, Branch.DEFAULT, c.sync(),
                new SseCommitNotifier(client), UpdateGuard.direct());
        updater.addListener(event -> inbox.add(renderAutoUpdate(event)));
        updater.start();
        watchers.put(project, updater);
        return "watching " + project + " for remote commits (see `updates`)";
    }

    private String updates() {
        Checkout c = requireCurrent();
        Queue<String> inbox = notifications.get(current);
        if (inbox == null || inbox.isEmpty()) {
            return "(no updates)";
        }
        StringBuilder out = new StringBuilder();
        for (String note = inbox.poll(); note != null; note = inbox.poll()) {
            out.append(note).append('\n');
        }
        return out.toString().stripTrailing();
    }

    private String unwatch() {
        requireCurrent();
        AutoUpdater updater = watchers.remove(current);
        if (updater == null) {
            return "not watching " + current;
        }
        updater.close();
        return "stopped watching " + current;
    }

    private static String renderAutoUpdate(AutoUpdateEvent event) {
        if (event.isDeferred()) {
            // An admission policy held the update back (mid-edit); it re-attempts when the editing state quiets.
            return "remote commit " + event.trigger().version().value() + " to " + event.projectId()
                    + " — deferred until local edits settle";
        }
        if (event.isConflict()) {
            return "remote commit " + event.trigger().version().value()
                    + " conflicts with local changes — run `update` after resolving";
        }
        if (event.wasApplied()) {
            return "auto-updated " + event.projectId() + " to " + event.result().version().value();
        }
        return event.projectId() + " already up to date at " + event.result().version().value();
    }

    private void closeWatchers() {
        watchers.values().forEach(AutoUpdater::close);
        watchers.clear();
    }

    private static String help() {
        return String.join("\n",
                "commands:",
                "  login <user> <pw>            authenticate against the server",
                "  repos                        list the server's projects",
                "  checkout <project>           check a project out for editing",
                "  use <project>                switch the current project",
                "  status                       pending changes + blobs to upload",
                "  inspect [--canonize] [--raw] the pending change package (semantic; or canonized / raw wire)",
                "  files [folder]               list attachments (path, size, hash, upload badge)",
                "  attach <folder> <name> <…>   attach a file (content inline; committed later)",
                "  replace <name> <…>           repoint an attachment at new bytes (committed later)",
                "  commit <message…>            upload pending blobs, then commit",
                "  update                       pull incoming changes (CONFLICT opens a merge)",
                "  merge                        list the open merge's conflicts",
                "  keep-mine <n> / keep-theirs <n>   choose a side for conflict row n",
                "  keep-all-mine / keep-all-theirs   choose a side for every conflict",
                "  resolve                      apply the resolved merge",
                "  history                      the current project's version history (tags shown in [brackets])",
                "  tag <name> [versionId]       tag a version (default: the branch head)",
                "  tags                         list the current project's tags",
                "  untag <name>                 remove a tag",
                "  perms                        list the current project's role grants",
                "  grant <user> <role>          grant READER|WRITER|ADMIN",
                "  revoke <user>                revoke a grant (blocked for the last admin)",
                "  watch / updates / unwatch    auto-update on remote commits; drain notifications",
                "  trace                        the session's sync trace (commit/update timings, trace ids, versions)",
                "  bundle <path>                write a diagnostic bundle (README + sync-trace NDJSON) as a zip",
                "  help                         this text");
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private void requireLogin() {
        if (client == null) {
            throw new CliError("not logged in (run `login <user> <pw>`)");
        }
    }

    private Checkout requireCurrent() {
        requireLogin();
        if (current == null) {
            throw new CliError("no project checked out (run `checkout <project>`)");
        }
        return checkouts.get(current);
    }

    private static String arg(String[] tokens, int index) {
        return index < tokens.length ? tokens[index] : "";
    }

    /** Everything from token {@code from} onward, as one space-joined string (for free-text messages/content). */
    private static String tail(String line, int from) {
        String[] t = line.strip().split("\\s+", from + 1);
        return t.length > from ? t[from] : "";
    }

    private static String shortHash(String hash) {
        if (hash == null || hash.length() <= 10) {
            return hash;
        }
        return hash.substring(0, 10) + "…";
    }

    private static String contentType(String name) {
        String lower = name.toLowerCase();
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".txt") || lower.endsWith(".md")) {
            return "text/plain";
        }
        if (lower.endsWith(".json")) {
            return "application/json";
        }
        return "application/octet-stream";
    }

    /** A user-facing, already-formatted error carried out of a command without a stack trace. */
    private static final class CliError extends RuntimeException {
        private static final long serialVersionUID = 1L;

        CliError(String message) {
            super(message);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: vellum-cli <base-url> [workspace-dir]");
            System.exit(2);
            return;
        }
        URI baseUri = URI.create(args[0]);
        Path workspaceRoot = Path.of(args.length > 1 ? args[1] : ".vellum-cli");
        Files.createDirectories(workspaceRoot);
        VellumCli cli = new VellumCli(baseUri, HttpClient::newHttpClient, workspaceRoot);
        System.out.println("Vellum client-kit CLI — `help` for commands, Ctrl-D to quit.");
        try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            String line;
            System.out.print("vellum> ");
            while ((line = reader.readLine()) != null) {
                String output = cli.execute(line);
                if (!output.isEmpty()) {
                    System.out.println(output);
                }
                System.out.print("vellum> ");
            }
        }
        System.out.println();
    }
}
