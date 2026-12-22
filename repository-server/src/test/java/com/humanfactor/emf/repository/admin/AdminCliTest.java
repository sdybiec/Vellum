package com.humanfactor.emf.repository.admin;

import com.humanfactor.emf.repository.admin.tenant.TenantLifecycle;
import com.humanfactor.emf.repository.api.admin.TenantStatus;
import com.humanfactor.emf.repository.admin.job.InMemoryJobStore;
import com.humanfactor.emf.repository.api.admin.Job;
import com.humanfactor.emf.repository.admin.health.NodeHealth;
import com.humanfactor.emf.repository.admin.audit.InMemoryAuditLog;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.crypto.InMemoryTenantKeyring;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.security.InMemoryAuthenticationStrategy;
import com.humanfactor.emf.repository.security.SessionManager;
import com.humanfactor.emf.repository.server.codec.BinaryVersionCodec;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.persistence.StoreBackup;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the {@link AdminCli} dispatch over {@link AdminControlApi} (production-readiness PROD-18):
 * privileged commands require an operator login, and each drives the audited control operation.
 */
class AdminCliTest {

    private InMemoryJobStore jobs;
    private NodeHealth health;
    private TenantLifecycle tenants;
    private InMemoryTenantKeyring keyring;
    private AdminCli cli;

    @BeforeEach
    void setUp() {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy()
                .addUser("op", "pw").addUser("user", "pw");
        SessionManager sessions = new SessionManager(users);
        InMemoryAuditLog audit = new InMemoryAuditLog();
        health = new NodeHealth();
        jobs = new InMemoryJobStore();
        keyring = new InMemoryTenantKeyring();
        tenants = new TenantLifecycle(keyring, null, audit);
        AdminControlApi api = new AdminControlApi(sessions, Set.of("op"), audit)
                .withHealth(health).withJobs(jobs).withTenants(tenants);
        cli = new AdminCli(api, sessions);
    }

    @Test
    void commandsRequireLogin() {
        assertTrue(cli.execute("drain").startsWith("denied"), "must require login first");
    }

    // ---- model inspection: the operator's answer to "the digests disagree, where?" ---------------------------

    /** A server with one project and two versions, plus a CLI wired to inspect it. */
    private record Inspectable(AdminCli cli, RepositoryService server) { }

    private static final ModelElementId BOOK = ModelElementId.fromString("b1");

    private static Inspectable inspectable(boolean wireRepository) {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy().addUser("op", "pw");
        SessionManager sessions = new SessionManager(users);
        InMemoryAuditLog audit = new InMemoryAuditLog();

        RepositoryService server = new RepositoryService(new InMemoryPersistenceProvider());
        InMemoryProject p = new InMemoryProject();
        ModelElement book = ModelElement.create(BOOK, "Book");
        book.setAttribute("title", "Dune");
        p.addElement(book);
        LogMessage log = new LogMessage("alice", Instant.ofEpochSecond(1_700), "edit");
        server.share("P", p, log);
        server.commit("P", com.humanfactor.emf.repository.version.Branch.DEFAULT,
                new com.humanfactor.emf.repository.change.ChangePackage(
                        java.util.List.of(new com.humanfactor.emf.repository.operation.AttributeOperation(
                                BOOK, "title", "Dune", "Dune Messiah")), log), log);

        AdminControlApi api = new AdminControlApi(sessions, Set.of("op"), audit);
        if (wireRepository) {
            api.withRepository(server);
        }
        AdminCli inspector = new AdminCli(api, sessions);
        inspector.execute("login op pw");
        return new Inspectable(inspector, server);
    }

    /**
     * The three commands together answer the question EMFStore could not: a checksum disagreed, so <em>where</em>.
     *
     * <p>The digest is asserted equal to {@code ProjectDigest.of} over a checkout rather than merely well-formed.
     * A command that returned a correctly-shaped digest of the wrong thing would pass a
     * {@code startsWith("sha256:")} check and mislead the one person who had nowhere else to look.
     */
    @Test
    void operatorInspectsModelStateWhenADigestIsDisputed(@TempDir Path dir) throws Exception {
        Inspectable it = inspectable(true);

        String digest = it.cli().execute("digest P v1");
        assertEquals(com.humanfactor.emf.repository.drift.ProjectDigest.of(it.server().checkout("P").project()),
                digest, "the CLI reported a digest of something other than the version it was asked about");

        String form = it.cli().execute("canonical P v1");
        assertTrue(form.contains("Dune Messiah"),
                "the canonical form does not contain the model's own content: " + form);
        assertEquals(com.humanfactor.emf.repository.drift.ProjectDigest.PREFIX
                        + com.humanfactor.emf.repository.drift.Sha256.ofUtf8(form), digest,
                "the canonical form the operator is handed does not hash to the digest they were shown, so the "
                        + "two commands describe different states and neither can be trusted to explain the other");

        Path out = dir.resolve("v1.canonical.json");
        String wrote = it.cli().execute("canonical P v1 " + out);
        assertTrue(wrote.startsWith("wrote "), wrote);
        assertEquals(form, java.nio.file.Files.readString(out),
                "the file written differs from what the same command printed");

        String diff = it.cli().execute("diff P v0 v1");
        assertTrue(diff.contains("b1") && diff.contains("Dune Messiah"),
                "the diff does not name the element and value that changed: " + diff);

        assertTrue(it.cli().execute("diff P v1 v1").contains("identical"),
                "comparing a version with itself must say so rather than print nothing, which is what a command "
                        + "that never ran also prints");
    }

    /**
     * A node that cannot inspect model state says so, by name.
     *
     * <p>The alternative — an empty diff — reads as "the versions agree", which is the exact false negative this
     * whole area is arranged against. The operator is investigating a disagreement; telling them there is none is
     * worse than telling them nothing.
     */
    @Test
    void aNodeThatCannotInspectModelStateSaysSoRatherThanReportingNoDifference() {
        Inspectable it = inspectable(false);

        for (String command : java.util.List.of("digest P v1", "canonical P v1", "diff P v0 v1")) {
            String out = it.cli().execute(command);
            assertTrue(out.startsWith("error:") && out.contains("repository"),
                    "`" + command + "` must name the missing capability, not look like a clean result: " + out);
            assertFalse(out.contains("identical"), "`" + command + "` reported agreement it never checked");
        }
    }

    @Test
    void modelInspectionRequiresOperatorLogin() {
        Inspectable it = inspectable(true);
        AdminCli anonymous = new AdminCli(
                new AdminControlApi(new SessionManager(new InMemoryAuthenticationStrategy().addUser("op", "pw")),
                        Set.of("op"), new InMemoryAuditLog()).withRepository(it.server()),
                new SessionManager(new InMemoryAuthenticationStrategy().addUser("op", "pw")));
        assertTrue(anonymous.execute("canonical P v1").startsWith("denied"),
                "the canonical form is the whole model as text; it must not be readable without an operator login");
    }

    @Test
    void operatorRetunesAQuotaBudget() {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy().addUser("op", "pw");
        SessionManager sessions = new SessionManager(users);
        InMemoryAuditLog audit = new InMemoryAuditLog();
        var tenant = new com.humanfactor.emf.repository.server.quota.InMemoryTenantQuota(
                2, com.humanfactor.emf.repository.server.quota.CommitQuota.UNLIMITED);
        AdminControlApi api = new AdminControlApi(sessions, Set.of("op"), audit)
                .withQuotas(java.util.Map.of("tenant", tenant));
        AdminCli qCli = new AdminCli(api, sessions);

        assertTrue(qCli.execute("quota-budget tenant 5 -1").startsWith("denied"), "requires login");
        qCli.execute("login op pw");

        tenant.reserve("acme", 1).confirm();
        tenant.reserve("acme", 1).confirm();
        assertTrue(qCli.execute("quota-budget tenant 5 -1").contains("maxCommits=5"));
        tenant.reserve("acme", 1).confirm();
        assertEquals(3, tenant.usage("acme").commits());
    }

    @Test
    void operatorListsSetsAndResetsRuntimeConfig() {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy().addUser("op", "pw").addUser("user", "pw");
        SessionManager sessions = new SessionManager(users);
        InMemoryAuditLog audit = new InMemoryAuditLog();
        var boot = com.humanfactor.emf.repository.config.Config.of(
                com.humanfactor.emf.repository.config.ConfigSource.map(java.util.Map.of("vellum.ratelimit.max", "100")));
        var runtime = new com.humanfactor.emf.repository.config.MutableConfig(
                boot, com.humanfactor.emf.repository.config.VellumConfigKeys.SCHEMA);
        var limiter = new com.humanfactor.emf.repository.protocol.RateLimiter(100, 1_000);
        runtime.onChange((k, v) -> {
            if (k.startsWith("vellum.ratelimit.")) {
                limiter.reconfigure(runtime.getInt("vellum.ratelimit.max", limiter.maxPerWindow()), 1_000);
            }
        });
        AdminControlApi api = new AdminControlApi(sessions, Set.of("op"), audit).withMutableConfig(runtime);
        AdminCli cfgCli = new AdminCli(api, sessions);

        assertTrue(cfgCli.execute("config-set vellum.ratelimit.max 250").startsWith("denied"), "requires login");
        cfgCli.execute("login op pw");

        assertTrue(cfgCli.execute("config").contains("vellum.ratelimit.max = 100"));
        assertEquals("set vellum.ratelimit.max = 250", cfgCli.execute("config-set vellum.ratelimit.max 250"));
        assertEquals(250, limiter.maxPerWindow(), "the live limiter is retuned");
        assertTrue(cfgCli.execute("config").contains("vellum.ratelimit.max = 250 (overridden"));

        assertEquals("reset vellum.ratelimit.max", cfgCli.execute("config-reset vellum.ratelimit.max"));
        assertEquals(100, limiter.maxPerWindow());

        // A boot-only key is rejected with a readable error.
        assertTrue(cfgCli.execute("config-set vellum.repository.port 9000").startsWith("error:"));
    }

    @Test
    void anOperatorDrainsTheNode() {
        assertTrue(cli.execute("login op pw").startsWith("logged in"));
        assertEquals("node draining", cli.execute("drain"));
        assertTrue(health.draining());
    }

    @Test
    void aNonOperatorIsDenied() {
        cli.execute("login user pw");
        assertTrue(cli.execute("drain").startsWith("denied"));
    }

    @Test
    void listsJobsAndCancels() {
        jobs.create(Job.pending("j1", "reencode", "t", 3));
        cli.execute("login op pw");
        assertTrue(cli.execute("jobs").contains("j1"));
        assertTrue(cli.execute("job-cancel j1").contains("j1"));
        assertTrue(jobs.find("j1").cancelRequested());
    }

    @Test
    void governsaTenantThroughTheCli() {
        tenants.provision("acme", keyring::withTenant);
        cli.execute("login op pw");
        assertTrue(cli.execute("suspend acme").contains("suspended"));
        assertTrue(cli.execute("tenant-status acme").contains("SUSPENDED"));
        cli.execute("resume acme");
        assertTrue(cli.execute("hold acme").contains("legal hold placed"));
        assertTrue(cli.execute("delete acme acme").startsWith("error"), "delete refused under legal hold");
        cli.execute("release acme");
        assertTrue(cli.execute("delete acme acme").contains("crypto-shred"));
        assertEquals(TenantStatus.DELETED, tenants.status("acme"));
    }

    @Test
    void backupVerifyAndRestoreThroughTheCli(@TempDir Path dir) {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy().addUser("op", "pw");
        SessionManager sessions = new SessionManager(users);
        InMemoryPersistenceProvider source = new InMemoryPersistenceProvider();
        RepositoryService svc = new RepositoryService(source);
        LogMessage log = new LogMessage("alice", Instant.EPOCH, "seed");
        InMemoryProject proj = new InMemoryProject();
        proj.addElement(ModelElement.create(ModelElementId.fromString("book"), "Book"));
        svc.share("lib", proj, log);
        StoreBackup tool = new StoreBackup(new BinaryVersionCodec());

        AdminCli srcCli = new AdminCli(new AdminControlApi(sessions, Set.of("op"), new InMemoryAuditLog())
                .withBackup(tool, source), sessions);
        srcCli.execute("login op pw");
        String file = dir.resolve("store.vellum").toString();
        assertTrue(srcCli.execute("backup " + file).contains("backup written"));
        assertTrue(srcCli.execute("verify " + file).contains("OK"));

        // Restore into a fresh node through the CLI rebuilds the project.
        InMemoryPersistenceProvider target = new InMemoryPersistenceProvider();
        AdminCli tgtCli = new AdminCli(new AdminControlApi(sessions, Set.of("op"), new InMemoryAuditLog())
                .withBackup(tool, target), sessions);
        tgtCli.execute("login op pw");
        assertTrue(tgtCli.execute("restore " + file).contains("restored"));
        assertTrue(target.hasProject("lib"));
        // A second restore is refused — the store is no longer empty.
        assertTrue(tgtCli.execute("restore " + file).startsWith("error"));
    }

    @Test
    void helpAndUnknownCommand() {
        assertTrue(cli.execute("help").contains("commands:"));
        assertTrue(cli.execute("frobnicate").startsWith("error: unknown command"));
    }

    @Test
    void migrateRunsARegisteredMigrationByName() {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy().addUser("op", "pw");
        SessionManager sessions = new SessionManager(users);
        var engine = new com.humanfactor.emf.repository.server.VersioningEngine(new InMemoryPersistenceProvider());
        LogMessage log = new LogMessage("op", Instant.EPOCH, "share");
        InMemoryProject initial = new InMemoryProject();
        initial.addElement(ModelElement.create(BOOK, "Book"));
        engine.share("lib", initial, log);
        var maintenance = new com.humanfactor.emf.repository.admin.health.MaintenanceMode();
        AdminControlApi api = new AdminControlApi(sessions, Set.of("op"), new InMemoryAuditLog())
                .withMigrations(new com.humanfactor.emf.repository.migration.MigrationService(engine, maintenance),
                        maintenance)
                .withMigration("rename",
                        new com.humanfactor.emf.repository.migration.AttributeRenameMigration("title", "name"));
        AdminCli migrating = new AdminCli(api, sessions);

        assertTrue(migrating.execute("migrate lib trunk rename").startsWith("denied"), "must require login first");
        migrating.execute("login op pw");
        assertEquals("rename", migrating.execute("migrations"));
        assertTrue(migrating.execute("migrate lib trunk rename").startsWith("migrated lib trunk with rename: now at v"));
        assertTrue(migrating.execute("migrate lib trunk nope").startsWith("error: no migration named 'nope'"));
    }

    /**
     * {@code projects} pages through the node's projects: one line each with the version count, the latest version
     * and who the server recorded committing it ("unknown" when it holds no record), and the owners; a "more:" line
     * names the command for the next page.
     */
    @Test
    void projectsListsEachProjectsLatestCommitterAndOwnersAPageAtATime() {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy()
                .addUser("op", "pw").addUser("alice", "pw");
        SessionManager sessions = new SessionManager(users);
        InMemoryPersistenceProvider store = new InMemoryPersistenceProvider();
        RepositoryService service = new RepositoryService(store);
        com.humanfactor.emf.repository.security.InMemoryAclStore acl =
                new com.humanfactor.emf.repository.security.InMemoryAclStore();
        com.humanfactor.emf.repository.server.SecuredRepositoryService secured =
                new com.humanfactor.emf.repository.server.SecuredRepositoryService(service, sessions,
                        new com.humanfactor.emf.repository.security.AclAuthorizationStrategy(acl));
        var alice = sessions.login(new com.humanfactor.emf.repository.security.Credentials("alice", "pw")).id();
        LogMessage log = new LogMessage("vellum-emf", Instant.ofEpochSecond(60), "share");
        for (String id : List.of("a", "b")) {
            InMemoryProject p = new InMemoryProject();
            p.addElement(ModelElement.create(BOOK, "Book"));
            secured.share(alice, id, p, log, "urn:" + id);
        }
        InMemoryProject old = new InMemoryProject();
        old.addElement(ModelElement.create(BOOK, "Book"));
        var legacy = service.share("c", old, log);
        AdminCli projects = new AdminCli(new AdminControlApi(sessions, Set.of("op"), new InMemoryAuditLog())
                .withStore(store).withAcl(acl), sessions);

        assertTrue(projects.execute("projects").startsWith("denied"), "must require an operator login");
        projects.execute("login op pw");
        String first = projects.execute("projects - 2");
        String[] lines = first.split("\n");
        assertEquals(3, lines.length, first);
        assertTrue(lines[0].startsWith("a: 1 version(s), latest "), first);
        assertTrue(lines[0].contains(" by alice, metamodel urn:a, owners alice"), first);
        assertEquals("more: projects b 2", lines[2], first);
        assertEquals("c: 1 version(s), latest " + legacy.id().value() + " on trunk at 1970-01-01T00:01:00Z by unknown,"
                + " owners (none)", projects.execute("projects b 2"));
        assertEquals("(no projects after c)", projects.execute("projects c"));
    }
}
