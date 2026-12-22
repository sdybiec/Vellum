package com.humanfactor.emf.repository.cli;

import com.humanfactor.emf.repository.api.UpdateSpan;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.client.ApiChangeRecorder;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.history.OperationStats;
import com.humanfactor.emf.repository.merge.AbortOnHardConflictPolicy;
import com.humanfactor.emf.repository.merge.HeadlessMergePolicy;
import com.humanfactor.emf.repository.merge.MergeResult;
import com.humanfactor.emf.repository.merge.Merger;
import com.humanfactor.emf.repository.merge.PreferIncomingPolicy;
import com.humanfactor.emf.repository.merge.PreferLocalPolicy;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.security.Credentials;
import com.humanfactor.emf.repository.security.Session;
import com.humanfactor.emf.repository.security.SessionId;
import com.humanfactor.emf.repository.security.SessionManager;
import com.humanfactor.emf.repository.api.CommitRejectedException;
import com.humanfactor.emf.repository.api.LockToken;
import com.humanfactor.emf.repository.api.CheckoutResult;
import com.humanfactor.emf.repository.server.SecuredRepositoryService;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Headless command-line frontend over the Client Core SDK (spec §3.2, Tier A). Drives the
 * {@link SecuredRepositoryService} with an authenticated session and a
 * {@link HeadlessMergePolicy}. {@link #execute(String)} runs one command and returns its
 * output, so the CLI is fully unit-testable; {@code main} wires it to stdin/stdout.
 */
public final class Cli {

    private record Workspace(ProjectSpace projectSpace, ApiChangeRecorder recorder) {
    }

    private static final String BRANCH = Branch.DEFAULT;
    private static final Instant TIME = Instant.EPOCH;

    private final SecuredRepositoryService server;
    private final SessionManager sessions;
    private final Merger merger = new Merger();

    private SessionId session;
    private String currentUser;
    private String currentProject;
    private final Map<String, Workspace> workspaces = new HashMap<>();

    public Cli(SecuredRepositoryService server, SessionManager sessions) {
        this.server = server;
        this.sessions = sessions;
    }

    public String execute(String line) {
        String[] t = line.trim().split("\\s+");
        if (t.length == 0 || t[0].isEmpty()) {
            return "";
        }
        try {
            return switch (t[0]) {
                case "login" -> login(t[1], t[2]);
                case "whoami" -> requireUser();
                case "share" -> share(t[1]);
                case "checkout" -> checkout(t[1]);
                case "use" -> use(t[1]);
                case "create" -> create(t[1], t[2]);
                case "set" -> set(t[1], t[2], join(t, 3));
                case "commit" -> commit(join(t, 1));
                case "update" -> update(policy(t.length > 1 ? t[1] : ""));
                case "sync" -> sync(join(t, 1));
                case "branch" -> branch(t[1]);
                case "history" -> history();
                case "help" -> help();
                default -> "error: unknown command '" + t[0] + "' (try help)";
            };
        } catch (RuntimeException e) {
            return "error: " + e.getMessage();
        }
    }

    // ---- commands --------------------------------------------------------------

    private String login(String user, String password) {
        Session s = sessions.login(new Credentials(user, password));
        this.session = s.id();
        this.currentUser = s.username();
        return "logged in as " + user;
    }

    private String share(String projectId) {
        requireSession();
        InMemoryProject empty = new InMemoryProject();
        Version v0 = server.share(session, projectId, empty, log("share " + projectId));
        openWorkspace(projectId, empty, v0.id());
        return "shared " + projectId + " (" + v0.id() + ")";
    }

    private String checkout(String projectId) {
        requireSession();
        CheckoutResult co = server.checkout(session, projectId);
        openWorkspace(projectId, co.project(), co.version());
        return "checked out " + projectId + " @ " + co.version();
    }

    private String use(String projectId) {
        requireWorkspace(projectId);
        currentProject = projectId;
        return "using " + projectId;
    }

    private String create(String id, String type) {
        Workspace ws = requireCurrent();
        ws.recorder().create(ModelElement.create(ModelElementId.fromString(id), type));
        return "created " + id + " : " + type;
    }

    private String set(String id, String feature, String value) {
        Workspace ws = requireCurrent();
        ws.recorder().setAttribute(ModelElementId.fromString(id), feature, value);
        return "set " + id + "." + feature + " = " + value;
    }

    private String commit(String message) {
        Workspace ws = requireCurrent();
        ProjectSpace ps = ws.projectSpace();
        if (!ps.hasPendingOperations()) {
            return "nothing to commit";
        }
        try {
            ChangePackage cp = new ChangePackage(ps.pendingOperations(), log(message));
            Version v = server.commit(session, currentProject, BRANCH, ps.baseVersion(), cp, log(message));
            ps.setBaseVersion(v.id());
            ps.clearPending();
            return "committed " + v.id();
        } catch (CommitRejectedException e) {
            return "commit rejected: " + e.getMessage() + " — run update";
        }
    }

    private String update(HeadlessMergePolicy policy) {
        Workspace ws = requireCurrent();
        ProjectSpace ps = ws.projectSpace();
        UpdateSpan span = server.update(session, currentProject, BRANCH, ps.baseVersion());
        VersionId head = span.head();
        if (head.equals(ps.baseVersion())) {
            return "already up to date";
        }
        List<AbstractOperation> incoming = span.operations();
        if (!ps.hasPendingOperations()) {
            incoming.forEach(op -> op.apply(ps.project()));
            ps.setBaseVersion(head);
            return "updated to " + head;
        }
        MergeResult mr = merger.merge(ps.project(), ps.pendingOperations(), incoming, policy);
        if (mr.isAborted()) {
            return "update: conflict — merge aborted (" + mr.decisions().size() + " decision(s))";
        }
        ps.clearPending();
        mr.mergedPending().forEach(ps::record);
        ps.setBaseVersion(head);
        return "merged to " + head + " (kept " + mr.mergedPending().size() + " local op(s))";
    }

    private String sync(String message) {
        Workspace ws = requireCurrent();
        LockToken token = server.acquireLock(session, currentProject);
        try {
            String upd = update(new AbortOnHardConflictPolicy());
            if (upd.startsWith("update: conflict")) {
                return "sync: " + upd;
            }
            String committed = commit(message);
            return "sync: " + committed;
        } finally {
            server.releaseLock(session, currentProject, token);
        }
    }

    private String branch(String name) {
        Workspace ws = requireCurrent();
        Branch b = server.createBranch(session, currentProject, ws.projectSpace().baseVersion(), name);
        return "created branch " + b.name() + " @ " + b.head();
    }

    private String history() {
        requireSession();
        requireWorkspace(currentProject);
        StringBuilder out = new StringBuilder();
        // Who committed, as the server recorded it from the session; the log's author is only what the client
        // wrote, so it is shown as the committer only when the server recorded none (a version from before it did).
        java.util.Map<String, String> committers = server.versionCommitters(session, currentProject);
        for (Version v : server.getHistory(session, currentProject, BRANCH)) {
            LogMessage lm = v.changePackage().logMessage();
            int ops = OperationStats.summarize(v.changePackage().operations()).primitives();
            String committedBy = committers.get(v.id().value());
            out.append(v.id()).append(" [").append(v.branch()).append("] ")
                    .append(committedBy != null ? committedBy : lm.author()).append(": ").append(lm.message())
                    .append(" (").append(ops).append(" ops)");
            if (committedBy != null && !committedBy.equals(lm.author())) {
                out.append(" [log author: ").append(lm.author()).append(']');
            }
            out.append('\n');
        }
        return out.toString().stripTrailing();
    }

    private String help() {
        return String.join("\n",
                "commands: login <u> <pw> | share <p> | checkout <p> | use <p> |",
                "  create <id> <type> | set <id> <feature> <value> |",
                "  commit <msg> | update [--prefer-local|--prefer-incoming] | sync <msg> |",
                "  branch <name> | history | whoami | help");
    }

    // ---- helpers ---------------------------------------------------------------

    private void openWorkspace(String projectId, com.humanfactor.emf.repository.model.Project project, VersionId base) {
        ProjectSpace ps = new ProjectSpace(projectId, project, base);
        ApiChangeRecorder rec = new ApiChangeRecorder();
        rec.install(ps);
        workspaces.put(projectId, new Workspace(ps, rec));
        currentProject = projectId;
    }

    private HeadlessMergePolicy policy(String flag) {
        return switch (flag) {
            case "--prefer-local" -> new PreferLocalPolicy();
            case "--prefer-incoming" -> new PreferIncomingPolicy();
            default -> new AbortOnHardConflictPolicy();
        };
    }

    private LogMessage log(String message) {
        return new LogMessage(currentUser, TIME, message);
    }

    private void requireSession() {
        if (session == null) {
            throw new IllegalStateException("not logged in (run: login <user> <password>)");
        }
        sessions.resolve(session); // validates / expiry
    }

    private String requireUser() {
        requireSession();
        return currentUser;
    }

    private Workspace requireCurrent() {
        requireSession();
        if (currentProject == null) {
            throw new IllegalStateException("no current project (run: share/checkout/use)");
        }
        return requireWorkspace(currentProject);
    }

    private Workspace requireWorkspace(String projectId) {
        Workspace ws = workspaces.get(projectId);
        if (ws == null) {
            throw new IllegalStateException("no local workspace for " + projectId);
        }
        return ws;
    }

    private static String join(String[] t, int from) {
        return from >= t.length ? "" : String.join(" ", java.util.Arrays.copyOfRange(t, from, t.length));
    }

    /**
     * Runs an in-process REPL against a fresh in-memory server (demo entry point). A
     * production launcher would connect to a remote {@link SecuredRepositoryService}.
     */
    public static void main(String[] args) {
        var auth = new com.humanfactor.emf.repository.security.InMemoryAuthenticationStrategy()
                .addUser("admin", "admin");
        var sessions = new SessionManager(auth);
        var server = new SecuredRepositoryService(
                new com.humanfactor.emf.repository.server.RepositoryService(
                        new com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider()),
                sessions, new com.humanfactor.emf.repository.security.AclAuthorizationStrategy());
        Cli cli = new Cli(server, sessions);
        System.out.println("Vellum CLI — type 'help', or 'exit' to quit. Demo user: admin/admin");
        try (var in = new java.io.BufferedReader(new java.io.InputStreamReader(System.in))) {
            String line;
            System.out.print("> ");
            while ((line = in.readLine()) != null) {
                if (line.strip().equals("exit")) {
                    break;
                }
                if (!line.isBlank()) {
                    System.out.println(cli.execute(line));
                }
                System.out.print("> ");
            }
        } catch (java.io.IOException e) {
            System.err.println("io error: " + e.getMessage());
        }
    }
}
