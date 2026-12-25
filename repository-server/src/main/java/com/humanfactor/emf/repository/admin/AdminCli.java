package com.humanfactor.emf.repository.admin;

import com.humanfactor.emf.repository.api.admin.Job;
import com.humanfactor.emf.repository.security.AccessDeniedException;
import com.humanfactor.emf.repository.security.Credentials;
import com.humanfactor.emf.repository.security.Session;
import com.humanfactor.emf.repository.security.SessionId;
import com.humanfactor.emf.repository.security.SessionManager;
import com.humanfactor.emf.repository.api.backup.IntegrityReport;
import com.humanfactor.emf.repository.api.admin.NodeReadiness;
import com.humanfactor.emf.repository.version.VersionId;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * A headless operator CLI over the {@link AdminControlApi} (production-readiness PROD-18). {@link #execute(String)}
 * runs one command and returns its output, so the CLI is fully unit-testable; a {@code main} wires it to
 * stdin/stdout. Privileged commands require an operator login first; every one flows through the API's
 * operator-auth check and admin-action audit.
 */
public final class AdminCli {

    private final AdminControlApi api;
    private final SessionManager sessions;
    private SessionId session; // set by `login`

    public AdminCli(AdminControlApi api, SessionManager sessions) {
        this.api = api;
        this.sessions = sessions;
    }

    public String execute(String line) {
        String[] t = line.trim().split("\\s+");
        if (t.length == 0 || t[0].isEmpty()) {
            return "";
        }
        try {
            return switch (t[0]) {
                case "login" -> login(t);
                case "status" -> status();
                case "drain" -> { api.drainNode(require()); yield "node draining"; }
                case "jobs" -> jobs();
                case "campaigns" -> campaigns();
                case "campaign-run" -> campaignRun(arg(t, 1));
                case "migrations" -> migrations();
                case "migrate" -> migrate(arg(t, 1), arg(t, 2), arg(t, 3));
                case "upgrade-preview" -> upgradePreview(arg(t, 1), projects(t));
                case "upgrade" -> upgrade(t);
                case "maintenance" -> maintenance();
                case "maintenance-enter" -> api.enterMaintenance(require(), arg(t, 1),
                        String.join(" ", java.util.Arrays.asList(t).subList(2, t.length)))
                        ? "closed " + t[1] + " to changes" : t[1] + " was closed already";
                case "maintenance-exit" -> api.exitMaintenance(require(), arg(t, 1))
                        ? "opened " + t[1] : t[1] + " was not closed";
                case "audit-verify" -> auditVerify();
                case "digest" -> api.stateDigest(require(), arg(t, 1), VersionId.of(arg(t, 2)));
                case "canonical" -> canonical(arg(t, 1), arg(t, 2), t.length > 3 ? t[3] : null);
                case "diff" -> diff(arg(t, 1), arg(t, 2), arg(t, 3));
                case "job-cancel" -> { api.cancelJob(require(), arg(t, 1)); yield "cancel requested for " + t[1]; }
                case "tenant-status" -> "tenant " + t[1] + ": " + api.tenantStatus(require(), arg(t, 1));
                case "suspend" -> { api.suspendTenant(require(), arg(t, 1)); yield "suspended " + t[1]; }
                case "resume" -> { api.resumeTenant(require(), arg(t, 1)); yield "resumed " + t[1]; }
                case "delete" -> { api.deleteTenant(require(), arg(t, 1), arg(t, 2)); yield "deleted (crypto-shred) " + t[1]; }
                case "hold" -> { api.placeLegalHold(require(), arg(t, 1)); yield "legal hold placed on " + t[1]; }
                case "release" -> { api.releaseLegalHold(require(), arg(t, 1)); yield "legal hold released on " + t[1]; }
                case "quotas" -> String.join(" ", api.quotaNames(require()));
                case "quota-usage" -> usage(arg(t, 1), arg(t, 2));
                case "reconcile" -> reconcile(arg(t, 1), arg(t, 2));
                case "quota-budget" -> quotaBudget(arg(t, 1), arg(t, 2), arg(t, 3));
                case "projects" -> projects(t.length > 1 ? t[1] : null, t.length > 2 ? Integer.parseInt(t[2]) : 50);
                case "acl" -> acl(arg(t, 1));
                case "acl-grant" -> aclGrant(arg(t, 1), arg(t, 2), arg(t, 3));
                case "acl-revoke" -> aclRevoke(arg(t, 1), arg(t, 2));
                case "config" -> config();
                case "config-set" -> { api.setConfig(require(), arg(t, 1), arg(t, 2)); yield "set " + t[1] + " = " + t[2]; }
                case "config-reset" -> { api.resetConfig(require(), arg(t, 1)); yield "reset " + t[1]; }
                case "audit" -> audit(t.length > 1 ? Integer.parseInt(t[1]) : 20);
                case "backup" -> backup(arg(t, 1));
                case "verify" -> verify(arg(t, 1));
                case "restore" -> restore(arg(t, 1));
                case "help" -> help();
                default -> "error: unknown command '" + t[0] + "' (try help)";
            };
        } catch (AccessDeniedException e) {
            return "denied: " + e.getMessage();
        } catch (IOException e) {
            return "error: " + e.getMessage();
        } catch (IllegalArgumentException | IllegalStateException e) {
            return "error: " + e.getMessage();
        } catch (RuntimeException e) {
            return "error: " + e.getMessage();
        }
    }

    private String usage(String quota, String subject) {
        var u = api.quotaUsage(require(), quota, subject);
        return quota + " " + subject + ": commits=" + u.commits() + " ops=" + u.operations();
    }

    private String config() {
        var entries = api.configEntries(require());
        if (entries.isEmpty()) {
            return "(no mutable config)";
        }
        StringBuilder b = new StringBuilder();
        for (var e : entries) {
            b.append(e.key()).append(" = ").append(e.value());
            if (e.overridden()) {
                b.append(" (overridden, default ").append(e.defaultValue()).append(')');
            }
            b.append('\n');
        }
        return b.toString().stripTrailing();
    }

    private String reconcile(String quota, String subject) {
        var released = api.reconcileQuota(require(), quota, subject);
        return "reconciled " + quota + " " + subject + ": released commits="
                + released.commits() + " ops=" + released.operations();
    }

    private String quotaBudget(String quota, String maxCommits, String maxOperations) {
        api.setQuotaBudget(require(), quota, Long.parseLong(maxCommits), Long.parseLong(maxOperations));
        return "budget for " + quota + " set: maxCommits=" + maxCommits + " maxOperations=" + maxOperations;
    }

    /**
     * One page of projects, one per line: id, version count, the latest version with its time and who the server
     * recorded committing it ("unknown" when it holds no record), the metamodel, and the owners. {@code after} is
     * the previous page's last id; the last line says how to ask for the next page when there is one.
     */
    private String projects(String after, int limit) {
        var page = api.listProjects(require(), after == null || after.equals("-") ? null : after, limit);
        if (page.projects().isEmpty()) {
            return after == null ? "(no projects)" : "(no projects after " + after + ")";
        }
        StringBuilder b = new StringBuilder();
        for (var p : page.projects()) {
            b.append(p.projectId()).append(": ").append(p.versionCount()).append(" version(s)");
            if (p.latestVersion() != null) {
                b.append(", latest ").append(p.latestVersion()).append(" on ").append(p.latestBranch());
                if (p.latestTime() != null) {
                    b.append(" at ").append(p.latestTime());
                }
                b.append(" by ").append(p.latestCommittedBy() == null ? "unknown" : p.latestCommittedBy());
            }
            if (p.metamodelId() != null) {
                b.append(", metamodel ").append(p.metamodelId());
            }
            b.append(", owners ").append(p.owners().isEmpty() ? "(none)" : String.join(" ", p.owners()));
            b.append('\n');
        }
        if (page.next() != null) {
            b.append("more: projects ").append(page.next()).append(' ').append(limit).append('\n');
        }
        return b.toString().stripTrailing();
    }

    private String acl(String project) {
        var grants = api.listAcl(require(), project);
        if (grants.isEmpty()) {
            return "(no grants on " + project + ")";
        }
        StringBuilder b = new StringBuilder();
        for (var g : grants) {
            b.append(g.username()).append(' ').append(g.role().name()).append('\n');
        }
        return b.toString().stripTrailing();
    }

    private String aclGrant(String project, String user, String role) {
        api.grantRole(require(), project, user,
                com.humanfactor.emf.repository.security.Role.valueOf(role.toUpperCase(java.util.Locale.ROOT)));
        return "granted " + role.toUpperCase(java.util.Locale.ROOT) + " to " + user + " on " + project;
    }

    private String aclRevoke(String project, String user) {
        api.revokeRole(require(), project, user);
        return "revoked " + user + " on " + project;
    }

    private String audit(int limit) {
        var events = api.recentAudit(require(), limit);
        if (events.isEmpty()) {
            return "(no audit events)";
        }
        StringBuilder b = new StringBuilder();
        for (var e : events) { // newest first
            b.append(e.timestamp()).append(' ').append(e.actor()).append(' ').append(e.action())
                    .append(' ').append(e.target());
            if (e.detail() != null && !e.detail().isEmpty()) {
                b.append(" (").append(e.detail()).append(')');
            }
            b.append('\n');
        }
        return b.toString().stripTrailing();
    }

    private String backup(String file) throws IOException {
        try (OutputStream out = Files.newOutputStream(Path.of(file))) {
            api.backupStore(require(), out);
        }
        return "backup written to " + file;
    }

    private String verify(String file) throws IOException {
        IntegrityReport report;
        try (InputStream in = Files.newInputStream(Path.of(file))) {
            report = api.verifyBackup(require(), in);
        }
        StringBuilder b = report.ok()
                ? new StringBuilder("archive OK (" + file + ")")
                : new StringBuilder("archive has ").append(report.problems().size()).append(" problem(s):");
        report.problems().forEach(p -> b.append("\n  ").append(p.projectId()).append(": ").append(p.detail()));
        report.notes().forEach(n -> b.append("\n  note: ").append(n));
        return b.toString();
    }

    private String restore(String file) throws IOException {
        com.humanfactor.emf.repository.api.backup.RestoreReport report;
        try (InputStream in = Files.newInputStream(Path.of(file))) {
            report = api.restoreStore(require(), in, "restore");
        }
        StringBuilder b = new StringBuilder("restored from ").append(file);
        if (report.archiveCarriedAcl()) {
            b.append("; ").append(report.aclGrantsRestored()).append(" ACL grant(s) restored");
        }
        if (!report.shreddedTenants().isEmpty()) {
            b.append("; crypto-shredded tenant(s) kept deleted: ").append(report.shreddedTenants());
        }
        report.notes().forEach(n -> b.append("\n  note: ").append(n));
        return b.toString();
    }

    private String login(String[] t) {
        Session s = sessions.login(new Credentials(arg(t, 1), arg(t, 2)));
        this.session = s.id();
        return "logged in as " + s.username();
    }

    private String status() {
        NodeReadiness r = api.nodeReadiness(require());
        return "node: state=" + r.state() + " ready=" + r.ready() + " checks=" + r.checks().size();
    }

    private String jobs() {
        StringBuilder b = new StringBuilder();
        for (Job j : api.listJobs(require())) {
            b.append(j.id()).append(' ').append(j.type()).append(' ').append(j.status())
                    .append(' ').append(j.completed()).append('/').append(j.total())
                    .append(j.detail() == null || j.detail().isEmpty() ? "" : " (" + j.detail() + ")").append('\n');
        }
        return b.length() == 0 ? "(no jobs)" : b.toString().stripTrailing();
    }

    private String campaigns() {
        var types = api.campaignTypes(require());
        return types.isEmpty() ? "(no campaign types registered)" : String.join(" ", types);
    }

    private String migrations() {
        var known = api.migrations(require());
        return known.isEmpty() ? "(no migrations registered)" : String.join("\n", known.stream()
                .map(m -> m.targetMetamodel() == null ? m.name() : m.name() + "  " + (m.sourceMetamodel() == null ? "?" : m.sourceMetamodel()) + " -> "
                        + m.targetMetamodel()).toList());
    }

    private String migrate(String project, String branch, String name) {
        var version = api.migrate(require(), project, branch, name);
        return "migrated " + project + " " + branch + " with " + name + ": now at " + version.id();
    }

    /** The projects a command names after the migration, or null for {@code all}. */
    private static java.util.List<String> projects(String[] t) {
        java.util.List<String> named = java.util.Arrays.stream(t).skip(2).filter(a -> !a.startsWith("--")).toList();
        if (named.isEmpty()) {
            throw new IllegalArgumentException("name the projects, or say all");
        }
        return named.equals(java.util.List.of("all")) ? null : named;
    }

    private String upgradePreview(String name, java.util.List<String> projects) {
        StringBuilder b = new StringBuilder();
        for (var project : api.previewUpgrade(require(), name, projects)) {
            for (var branch : project.branches()) {
                b.append(project.projectId()).append(' ').append(branch.branch()).append(" at ").append(branch.head()).append(": ");
                switch (branch.state()) {
                    case UPGRADED -> b.append("upgraded already");
                    case FAILS -> b.append("FAILS: ").append(branch.problem());
                    case READY -> {
                        b.append(branch.elementsBefore()).append(" -> ").append(branch.elementsAfter()).append(" elements");
                        branch.valuesGone().forEach((f, n) -> b.append("\n    gone  ").append(f).append(" (").append(n).append(')'));
                        branch.valuesNew().forEach((f, n) -> b.append("\n    new   ").append(f).append(" (").append(n).append(')'));
                        if (!branch.repeatable()) {
                            b.append("\n    note  not the same twice, so clients cannot carry uncommitted edits across");
                        }
                        if (branch.violations() == null) {
                            b.append("\n    note  not checked against the target metamodel, which this node cannot read");
                        } else {
                            branch.violations().forEach(v -> b.append("\n    WRONG ").append(v));
                        }
                    }
                }
                b.append('\n');
            }
        }
        return b.length() == 0 ? "(no project needs it)" : b.toString().stripTrailing();
    }

    private String upgrade(String[] t) {
        boolean backup = true;
        for (String option : java.util.Arrays.stream(t).filter(a -> a.startsWith("--")).toList()) {
            if (!option.equals("--no-backup")) {
                throw new IllegalArgumentException("unknown option " + option);
            }
            backup = false;
        }
        Job j = api.startUpgrade(require(), arg(t, 1), projects(t), backup);
        return "started " + j.id() + " over " + j.total() + " project(s)" + (backup ? "" : ", without a backup")
                + "; see jobs";
    }

    private String maintenance() {
        var closed = api.maintenance(require());
        return closed.isEmpty() ? "(no project is closed)" : String.join("\n", closed.stream()
                .map(m -> m.projectId() + " since " + java.time.Instant.ofEpochMilli(m.enteredAt()) + " by " + m.enteredBy()
                        + (m.reason().isEmpty() ? "" : ": " + m.reason())).toList());
    }

    private String campaignRun(String type) {
        Job j = api.startCampaign(require(), type);
        return j.id() + " " + j.status() + " " + j.completed() + "/" + j.total()
                + (j.detail() == null || j.detail().isEmpty() ? "" : " (" + j.detail() + ")");
    }

    /**
     * The canonical form of a version, to stdout or to a file.
     *
     * <p>A file destination is offered because the thing being printed is the whole model as text — megabytes for
     * a real project — and the first use of this command is to diff it against a customer's side with ordinary
     * tools. Printing megabytes into a terminal session is the shape of a command nobody uses twice.
     */
    private String canonical(String projectId, String version, String outFile) throws IOException {
        String form = api.canonicalForm(require(), projectId, VersionId.of(version));
        if (outFile == null) {
            return form;
        }
        Files.writeString(Path.of(outFile), form);
        return "wrote " + form.length() + " chars to " + outFile;
    }

    /**
     * Element-level differences between two versions of a project.
     *
     * <p>Says "identical" rather than printing nothing when they agree. An empty result and a command that did not
     * run look the same on a terminal, and this is a diagnostic whose whole job is to distinguish "nothing is
     * wrong" from "nothing was checked".
     */
    private String diff(String projectId, String from, String to) {
        java.util.List<String> differences =
                api.stateDifferences(require(), projectId, VersionId.of(from), VersionId.of(to), 20);
        if (differences.isEmpty()) {
            return from + " and " + to + " are identical in " + projectId;
        }
        return projectId + ": " + differences.size() + " difference(s) between " + from + " and " + to
                + "\n  " + String.join("\n  ", differences);
    }

    private String auditVerify() {
        return api.verifyAuditIntegrity(require())
                ? "audit chain intact"
                : "AUDIT CHAIN BROKEN — a record has been edited, reordered, or removed";
    }

    private static String help() {
        return "commands: login <u> <pw> | status | drain | jobs | job-cancel <id> |\n"
                + "  campaigns | campaign-run <type> | migrations | migrate <project> <branch> <migration> |\n"
                + "  upgrade-preview <migration> <project...|all> | upgrade <migration> <project...|all> [--no-backup] |\n"
                + "  maintenance | maintenance-enter <project> [reason] | maintenance-exit <project> |\n"
                + "  audit-verify |\n"
                + "  tenant-status <t> | suspend <t> | resume <t> | delete <t> <confirm=t> |\n"
                + "  hold <t> | release <t> | quotas | quota-usage <quota> <subject> |\n"
                + "  reconcile <quota> <subject> | quota-budget <quota> <maxCommits> <maxOperations> |\n"
                + "  projects [after|-] [n] | acl <project> | acl-grant <project> <user> <role> |\n"
                + "  acl-revoke <project> <user> | config | config-set <key> <value> | config-reset <key> |\n"
                + "  audit [n] | backup <file> | verify <file> | restore <file> |\n"
                + "  digest <project> <version> | canonical <project> <version> [outFile] |\n"
                + "  diff <project> <fromVersion> <toVersion> | quit | help";
    }

    /**
     * Reads commands from {@code in} and writes their output to {@code out} until end of input or {@code quit} —
     * the stdin/stdout wiring this class's javadoc has always described and nothing supplied. Until it existed,
     * {@link #execute} was a library method with no caller outside its own unit test: PROD-18 shipped a "CLI over
     * the admin API" that could not be run.
     *
     * <p>{@code ServerLauncher} starts this on the booted node's own {@link AdminControlApi} when
     * {@code vellum.admin.console=true}, so an attached terminal drives the same API the admin port fronts, under
     * the same operator auth and admin-action audit. It is not a remote client: there is no transport here, and a
     * console on a node is a console on that node.
     *
     * <p>Prompts and errors go to {@code out} as well, so a piped script sees the whole transcript in order.
     */
    public void run(InputStream in, java.io.PrintStream out) {
        var reader = new java.io.BufferedReader(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8));
        out.println("vellum admin console — 'help' for commands, 'quit' to exit");
        String line;
        try {
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.equals("quit") || trimmed.equals("exit")) {
                    return;
                }
                if (trimmed.isEmpty()) {
                    continue;
                }
                out.println(execute(trimmed));
                out.flush();
            }
        } catch (IOException e) {
            out.println("error: " + e.getMessage());
        }
    }

    private SessionId require() {
        if (session == null) {
            throw new AccessDeniedException("not logged in (try: login <user> <pw>)");
        }
        return session;
    }

    private static String arg(String[] t, int i) {
        if (i >= t.length) {
            throw new IllegalArgumentException("missing argument " + i);
        }
        return t[i];
    }
}
