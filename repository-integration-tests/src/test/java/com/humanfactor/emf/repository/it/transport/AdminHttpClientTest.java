package com.humanfactor.emf.repository.it.transport;

import com.humanfactor.emf.repository.transport.http.client.AdminHttpClient;
import com.humanfactor.emf.repository.transport.http.server.AdminHttpServer;
import com.humanfactor.emf.repository.admin.AdminControlApi;
import com.humanfactor.emf.repository.api.admin.AdminNotConfiguredException;
import com.humanfactor.emf.repository.admin.audit.InMemoryAuditLog;
import com.humanfactor.emf.repository.admin.job.InMemoryJobStore;
import com.humanfactor.emf.repository.api.admin.Job;
import com.humanfactor.emf.repository.api.admin.JobStatus;
import com.humanfactor.emf.repository.admin.health.NodeHealth;
import com.humanfactor.emf.repository.admin.tenant.TenantLifecycle;
import com.humanfactor.emf.repository.api.admin.TenantStatus;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.crypto.InMemoryTenantKeyring;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.security.AccessDeniedException;
import com.humanfactor.emf.repository.security.InMemoryAclStore;
import com.humanfactor.emf.repository.security.Role;
import com.humanfactor.emf.repository.security.InMemoryAuthenticationStrategy;
import com.humanfactor.emf.repository.security.SessionManager;
import com.humanfactor.emf.repository.server.codec.BinaryVersionCodec;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.server.quota.JdbcIdentityQuota;
import com.humanfactor.emf.repository.api.quota.QuotaUsage;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.persistence.StoreBackup;
import com.humanfactor.emf.repository.api.admin.NodeState;
import com.humanfactor.emf.repository.api.admin.NodeReadiness;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A real client↔server round trip for {@link AdminHttpClient} against {@link AdminHttpServer}: typed calls
 * return the same domain objects as the in-process API, and server-side failures map back to their original
 * exception types — so a remote admin call fails exactly as the in-process one would.
 */
class AdminHttpClientTest {

    private NodeHealth health;
    private InMemoryJobStore jobs;
    private TenantLifecycle tenants;
    private InMemoryTenantKeyring keyring;
    private AdminHttpServer server;
    private AdminHttpClient client;

    @BeforeEach
    void setUp() {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy()
                .addUser("op", "pw").addUser("user", "pw");
        SessionManager sessions = new SessionManager(users);
        InMemoryAuditLog audit = new InMemoryAuditLog();
        health = new NodeHealth().addReadinessProbe(
                com.humanfactor.emf.repository.admin.health.HealthProbe.of("db", () -> { /* ok */ }));
        jobs = new InMemoryJobStore();
        keyring = new InMemoryTenantKeyring();
        tenants = new TenantLifecycle(keyring, null, audit);
        AdminControlApi api = new AdminControlApi(sessions, Set.of("op"), audit)
                .withHealth(health).withJobs(jobs).withTenants(tenants)
                .withSnapshotPolicy(new com.humanfactor.emf.repository.server.snapshot.InMemorySnapshotPolicy(5));

        server = new AdminHttpServer(api, sessions, 0).start();
        client = new AdminHttpClient(URI.create("http://localhost:" + server.port()), HttpClient.newHttpClient());
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void nodeReadinessDecodesAndDrainFlipsIt() {
        client.login("op", "pw");
        NodeReadiness before = client.nodeReadiness();
        assertEquals(NodeState.RUNNING, before.state());
        assertTrue(before.ready());
        assertEquals("db", before.checks().get(0).name());

        client.drainNode();
        NodeReadiness after = client.nodeReadiness();
        assertEquals(NodeState.DRAINING, after.state());
        assertTrue(!after.ready());
        assertTrue(health.draining());
    }

    @Test
    void runtimeConfigIsReadAndRetunedOverHttp() {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy().addUser("op", "pw").addUser("user", "pw");
        SessionManager sessions = new SessionManager(users);
        InMemoryAuditLog audit = new InMemoryAuditLog();
        var boot = com.humanfactor.emf.repository.config.Config.of(
                com.humanfactor.emf.repository.config.ConfigSource.map(java.util.Map.of(
                        "vellum.ratelimit.max", "100", "vellum.ratelimit.window", "1s")));
        var runtime = new com.humanfactor.emf.repository.config.MutableConfig(
                boot, com.humanfactor.emf.repository.config.VellumConfigKeys.SCHEMA);
        var limiter = new com.humanfactor.emf.repository.protocol.RateLimiter(100, 1_000);
        runtime.onChange((k, v) -> {
            if (k.startsWith("vellum.ratelimit.")) {
                limiter.reconfigure(runtime.getInt("vellum.ratelimit.max", limiter.maxPerWindow()),
                        runtime.getDuration("vellum.ratelimit.window",
                                java.time.Duration.ofMillis(limiter.windowMillis())).toMillis());
            }
        });
        AdminControlApi cfgApi = new AdminControlApi(sessions, Set.of("op"), audit).withMutableConfig(runtime);
        AdminHttpServer cfgServer = new AdminHttpServer(cfgApi, sessions, 0).start();
        try {
            AdminHttpClient op = new AdminHttpClient(
                    URI.create("http://localhost:" + cfgServer.port()), HttpClient.newHttpClient());
            op.login("op", "pw");

            // Read the mutable keys.
            assertTrue(op.configEntries().stream()
                    .anyMatch(e -> e.key().equals("vellum.ratelimit.max") && e.value().equals("100")));

            // Set over HTTP → the live limiter is reconfigured, audited server-side, and the override is visible.
            op.setConfig("vellum.ratelimit.max", "250");
            assertEquals(250, limiter.maxPerWindow());
            assertTrue(audit.events().stream().anyMatch(e -> e.action().equals("config-set")));
            assertTrue(op.configEntries().stream().anyMatch(
                    e -> e.key().equals("vellum.ratelimit.max") && e.overridden() && e.value().equals("250")));

            // Reset reverts to the boot value.
            op.resetConfig("vellum.ratelimit.max");
            assertEquals(100, limiter.maxPerWindow());

            // A boot-only key is rejected (400 → IllegalArgumentException); a non-operator is denied (403).
            assertThrows(IllegalArgumentException.class, () -> op.setConfig("vellum.repository.port", "9000"));
            AdminHttpClient user = new AdminHttpClient(
                    URI.create("http://localhost:" + cfgServer.port()), HttpClient.newHttpClient());
            user.login("user", "pw");
            assertThrows(AccessDeniedException.class, () -> user.setConfig("vellum.ratelimit.max", "5"));
        } finally {
            cfgServer.stop();
        }
    }

    @Test
    void quotaBudgetIsRetunedOverHttp() {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy().addUser("op", "pw");
        SessionManager sessions = new SessionManager(users);
        InMemoryAuditLog audit = new InMemoryAuditLog();
        var tenant = new com.humanfactor.emf.repository.server.quota.InMemoryTenantQuota(
                2, com.humanfactor.emf.repository.server.quota.CommitQuota.UNLIMITED);
        AdminControlApi api = new AdminControlApi(sessions, Set.of("op"), audit)
                .withQuotas(java.util.Map.of("tenant", tenant));
        AdminHttpServer qServer = new AdminHttpServer(api, sessions, 0).start();
        try {
            AdminHttpClient op = new AdminHttpClient(
                    URI.create("http://localhost:" + qServer.port()), HttpClient.newHttpClient());
            op.login("op", "pw");

            tenant.reserve("acme", 1).confirm();
            tenant.reserve("acme", 1).confirm(); // at the cap of 2

            op.setQuotaBudget("tenant", 5, -1); // raise the budget over HTTP
            tenant.reserve("acme", 1).confirm();
            assertEquals(3, tenant.usage("acme").commits());
            assertTrue(audit.events().stream().anyMatch(e -> e.action().equals("quota-budget-set")));
        } finally {
            qServer.stop();
        }
    }

    @Test
    void configCommandsAreRefusedWhenUnwiredOverHttp() {
        // The setUp api wires no MutableConfig → 501 → AdminNotConfiguredException client-side.
        client.login("op", "pw");
        assertThrows(AdminNotConfiguredException.class, () -> client.configEntries());
        assertThrows(AdminNotConfiguredException.class, () -> client.setConfig("vellum.ratelimit.max", "5"));
    }

    @Test
    void jobsDecodeAndCancel() {
        jobs.create(Job.pending("j1", "reencode", "tenant:acme", 10));
        client.login("op", "pw");

        List<Job> listed = client.listJobs();
        assertEquals(1, listed.size());
        Job j = listed.get(0);
        assertEquals("j1", j.id());
        assertEquals("reencode", j.type());
        assertEquals(JobStatus.PENDING, j.status());
        assertEquals(10, j.total());

        client.cancelJob("j1");
        assertTrue(jobs.find("j1").cancelRequested());
    }

    @Test
    void tenantLifecycleTypedIncludingGuards() {
        tenants.provision("acme", keyring::withTenant);
        client.login("op", "pw");

        assertEquals(TenantStatus.ACTIVE, client.tenantStatus("acme"));
        client.suspendTenant("acme");
        assertEquals(TenantStatus.SUSPENDED, client.tenantStatus("acme"));
        client.resumeTenant("acme");

        // A wrong confirmation → IllegalArgumentException (400), mapped back from the wire.
        assertThrows(IllegalArgumentException.class, () -> client.deleteTenant("acme", "wrong"));

        // Legal hold → IllegalStateException (409).
        client.placeLegalHold("acme");
        assertThrows(IllegalStateException.class, () -> client.deleteTenant("acme", "acme"));

        // Release, then a crypto-shred delete succeeds.
        client.releaseLegalHold("acme");
        client.deleteTenant("acme", "acme");
        assertEquals(TenantStatus.DELETED, client.tenantStatus("acme"));
    }

    @Test
    void anUnknownTenantHasaNullStatus() {
        client.login("op", "pw");
        assertNull(client.tenantStatus("ghost"));
    }

    @Test
    void snapshotIntervalRoundTrips() {
        client.login("op", "pw");
        var before = client.snapshotInterval("proj");
        assertEquals(5, before.effective());
        assertNull(before.override());
        assertEquals(5, before.defaultInterval());

        client.setSnapshotInterval("proj", 3);
        var after = client.snapshotInterval("proj");
        assertEquals(3, after.effective());
        assertEquals(3, after.override());

        client.clearSnapshotInterval("proj");
        assertNull(client.snapshotInterval("proj").override());
        // Guards: a < 1 interval is rejected at the API (400 → IllegalArgumentException on the client).
        assertThrows(IllegalArgumentException.class, () -> client.setSnapshotInterval("proj", 0));
    }

    @Test
    void backupVerifyAndRestoreRoundTripOverTheClient() {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy().addUser("op", "pw");
        SessionManager sessions = new SessionManager(users);

        // A source node with real history.
        InMemoryPersistenceProvider source = new InMemoryPersistenceProvider();
        RepositoryService svc = new RepositoryService(source);
        LogMessage log = new LogMessage("alice", Instant.EPOCH, "seed");
        InMemoryProject proj = new InMemoryProject();
        proj.addElement(ModelElement.create(ModelElementId.fromString("book"), "Book"));
        svc.share("lib", proj, log);

        StoreBackup tool = new StoreBackup(new BinaryVersionCodec());
        AdminControlApi srcApi = new AdminControlApi(sessions, Set.of("op"), new InMemoryAuditLog())
                .withBackup(tool, source);
        AdminHttpServer srcServer = new AdminHttpServer(srcApi, sessions, 0).start();

        InMemoryPersistenceProvider target = new InMemoryPersistenceProvider();
        AdminControlApi tgtApi = new AdminControlApi(sessions, Set.of("op"), new InMemoryAuditLog())
                .withBackup(tool, target);
        AdminHttpServer tgtServer = new AdminHttpServer(tgtApi, sessions, 0).start();
        try {
            AdminHttpClient src = new AdminHttpClient(
                    URI.create("http://localhost:" + srcServer.port()), HttpClient.newHttpClient());
            AdminHttpClient tgt = new AdminHttpClient(
                    URI.create("http://localhost:" + tgtServer.port()), HttpClient.newHttpClient());
            src.login("op", "pw");
            tgt.login("op", "pw");

            byte[] archive = src.backupStore();
            assertTrue(archive.length > 0);

            // Verify decodes into a typed, sound report.
            assertTrue(tgt.verifyBackup(archive).ok());

            // Restore rebuilds the project on the fresh node.
            tgt.restoreStore(archive);
            assertTrue(target.hasProject("lib"));

            // A second restore is refused (409 → IllegalStateException), since the store is no longer empty.
            assertThrows(IllegalStateException.class, () -> tgt.restoreStore(archive));
        } finally {
            srcServer.stop();
            tgtServer.stop();
        }
    }

    /**
     * A backup taken on a node with project ACLs restores them into an empty node over the admin port, so the
     * recovered store is readable by its users without an operator re-granting by hand (or an embedder keeping a
     * separate access file beside the archive). And an archive from a node whose backup carried no ACL — every
     * archive before this — still verifies and restores, leaving the target's grants as they were and saying so.
     */
    @Test
    void aBackupCarriesProjectAclsIntoAnEmptyNodeAndAnArchiveWithoutThemSaysSo() {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy().addUser("op", "pw");
        SessionManager sessions = new SessionManager(users);
        InMemoryPersistenceProvider source = new InMemoryPersistenceProvider();
        RepositoryService svc = new RepositoryService(source);
        LogMessage log = new LogMessage("alice", Instant.EPOCH, "seed");
        for (String project : List.of("lib", "notes")) {
            InMemoryProject proj = new InMemoryProject();
            proj.addElement(ModelElement.create(ModelElementId.fromString("book"), "Book"));
            svc.share(project, proj, log);
        }
        InMemoryAclStore sourceAcl = new InMemoryAclStore();
        sourceAcl.put("lib", "alice", Role.ADMIN);
        sourceAcl.put("lib", "bob", Role.WRITER);
        sourceAcl.put("notes", "carol", Role.READER);

        AdminControlApi srcApi = new AdminControlApi(sessions, Set.of("op"), new InMemoryAuditLog())
                .withBackup(new StoreBackup(new BinaryVersionCodec()).withAclStore(sourceAcl), source).withAcl(sourceAcl);
        // The 1.2.0 shape: a backup tool with no ACL store, so its archive carries none.
        AdminControlApi legacyApi = new AdminControlApi(sessions, Set.of("op"), new InMemoryAuditLog())
                .withBackup(new StoreBackup(new BinaryVersionCodec()), source);
        AdminHttpServer srcServer = new AdminHttpServer(srcApi, sessions, 0).start();
        AdminHttpServer legacyServer = new AdminHttpServer(legacyApi, sessions, 0).start();

        InMemoryAclStore targetAcl = new InMemoryAclStore();
        AdminControlApi tgtApi = new AdminControlApi(sessions, Set.of("op"), new InMemoryAuditLog())
                .withBackup(new StoreBackup(new BinaryVersionCodec()).withAclStore(targetAcl),
                        new InMemoryPersistenceProvider())
                .withAcl(targetAcl);
        InMemoryAclStore secondAcl = new InMemoryAclStore();
        secondAcl.put("lib", "dave", Role.READER); // seeded on the target before the restore
        AdminControlApi secondApi = new AdminControlApi(sessions, Set.of("op"), new InMemoryAuditLog())
                .withBackup(new StoreBackup(new BinaryVersionCodec()).withAclStore(secondAcl),
                        new InMemoryPersistenceProvider())
                .withAcl(secondAcl);
        AdminHttpServer tgtServer = new AdminHttpServer(tgtApi, sessions, 0).start();
        AdminHttpServer secondServer = new AdminHttpServer(secondApi, sessions, 0).start();
        try {
            AdminHttpClient src = adminOn(srcServer);
            AdminHttpClient legacy = adminOn(legacyServer);
            AdminHttpClient tgt = adminOn(tgtServer);
            AdminHttpClient second = adminOn(secondServer);

            byte[] archive = src.backupStore();
            var verified = tgt.verifyBackup(archive);
            assertTrue(verified.ok(), verified.toString());
            assertTrue(verified.notes().stream().anyMatch(n -> n.contains("3 ACL grant(s)")), verified.toString());

            var restored = tgt.restoreBackup(archive);
            assertTrue(restored.archiveCarriedAcl());
            assertEquals(3, restored.aclGrantsRestored());
            assertEquals(java.util.Map.of("alice", Role.ADMIN, "bob", Role.WRITER), targetAcl.grantsFor("lib"));
            assertEquals(java.util.Map.of("carol", Role.READER), targetAcl.grantsFor("notes"));
            assertEquals(Role.WRITER, tgt.aclRoleOf("lib", "bob"), "and readable over the admin port");

            byte[] old = legacy.backupStore();
            var oldVerified = second.verifyBackup(old);
            assertTrue(oldVerified.ok(), oldVerified.toString());
            assertTrue(oldVerified.notes().stream().anyMatch(n -> n.contains("carries no ACL grants")),
                    oldVerified.toString());
            var oldRestored = second.restoreBackup(old);
            assertTrue(!oldRestored.archiveCarriedAcl());
            assertEquals(0, oldRestored.aclGrantsRestored());
            assertTrue(oldRestored.notes().stream().anyMatch(n -> n.contains("left as they were")),
                    oldRestored.toString());
            assertEquals(java.util.Map.of("dave", Role.READER), secondAcl.grantsFor("lib"),
                    "the target's own grants are untouched by an archive that carries none");
        } finally {
            srcServer.stop();
            legacyServer.stop();
            tgtServer.stop();
            secondServer.stop();
        }
    }

    /**
     * {@code GET /admin/projects} over the client: every project on an H2 store with its version count, its latest
     * version and the user the server authenticated for it (null for a version written with no session), its
     * metamodel and its owners; pages that follow each other; and a non-operator refused.
     */
    @Test
    void theProjectListingCrossesTheWireAPageAtATimeAndOnlyForOperators() {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy()
                .addUser("op", "pw").addUser("alice", "pw");
        SessionManager sessions = new SessionManager(users);
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:admin-project-listing-wire;DB_CLOSE_DELAY=-1");
        var store = new com.humanfactor.emf.repository.server.persistence.JdbcPersistenceProvider(db);
        RepositoryService svc = new RepositoryService(store);
        InMemoryAclStore acl = new InMemoryAclStore();
        var secured = new com.humanfactor.emf.repository.server.SecuredRepositoryService(svc, sessions,
                new com.humanfactor.emf.repository.security.AclAuthorizationStrategy(acl));
        var alice = sessions.login(new com.humanfactor.emf.repository.security.Credentials("alice", "pw")).id();
        LogMessage engine = new LogMessage("vellum-emf", Instant.ofEpochSecond(1_000), "edit");
        ModelElementId book = ModelElementId.fromString("book");
        for (String project : List.of("lib", "maps", "notes")) {
            InMemoryProject proj = new InMemoryProject();
            proj.addElement(ModelElement.create(book, "Book"));
            secured.share(alice, project, proj, engine, "urn:" + project);
        }
        var head = svc.checkout("lib").version();
        var commit = secured.commit(alice, "lib", com.humanfactor.emf.repository.version.Branch.DEFAULT, head,
                new com.humanfactor.emf.repository.change.ChangePackage(List.of(
                        new com.humanfactor.emf.repository.operation.AttributeOperation(book, "title", null, "T")),
                        engine), engine, null);
        acl.put("lib", "bob", Role.WRITER);
        InMemoryProject old = new InMemoryProject();
        old.addElement(ModelElement.create(book, "Book"));
        svc.share("archive", old, engine); // no session: its committer is unknown

        AdminControlApi api = new AdminControlApi(sessions, Set.of("op"), new InMemoryAuditLog())
                .withStore(store).withAcl(acl);
        AdminHttpServer node = new AdminHttpServer(api, sessions, 0).start();
        try {
            AdminHttpClient op = adminOn(node);
            var first = op.listProjects(null, 2);
            assertEquals(List.of("archive", "lib"), first.projects().stream()
                    .map(com.humanfactor.emf.repository.api.admin.ProjectListing::projectId).toList());
            assertEquals("lib", first.next());
            var second = op.listProjects(first.next(), 2);
            assertEquals(List.of("maps", "notes"), second.projects().stream()
                    .map(com.humanfactor.emf.repository.api.admin.ProjectListing::projectId).toList());
            assertNull(second.next());
            assertEquals(4, op.listAllProjects().size());

            var archive = first.projects().get(0);
            assertNull(archive.latestCommittedBy(), "a version with no recorded committer reads as unknown");
            assertEquals("vellum-emf", archive.latestAuthor());
            assertNull(archive.metamodelId());
            var lib = first.projects().get(1);
            assertEquals(2, lib.versionCount());
            assertEquals(1, lib.branchCount());
            assertEquals(commit.id().value(), lib.latestVersion());
            assertEquals(Instant.ofEpochSecond(1_000), lib.latestTime());
            assertEquals("alice", lib.latestCommittedBy());
            assertEquals("vellum-emf", lib.latestAuthor());
            assertEquals("urn:lib", lib.metamodelId());
            assertEquals(List.of("alice"), lib.owners());
            assertEquals(List.of(new com.humanfactor.emf.repository.api.admin.AclGrant("alice", Role.ADMIN),
                    new com.humanfactor.emf.repository.api.admin.AclGrant("bob", Role.WRITER)), lib.grants());

            AdminHttpClient user = new AdminHttpClient(URI.create("http://localhost:" + node.port()),
                    HttpClient.newHttpClient());
            user.login("alice", "pw");
            assertThrows(AccessDeniedException.class, () -> user.listProjects(null, 10),
                    "an owner of every project is still not an operator");
        } finally {
            node.stop();
        }
    }

    private static AdminHttpClient adminOn(AdminHttpServer node) {
        AdminHttpClient c = new AdminHttpClient(URI.create("http://localhost:" + node.port()), HttpClient.newHttpClient());
        c.login("op", "pw");
        return c;
    }

    @Test
    void quotaUsageAndReconcileRoundTripOverTheClient() {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy().addUser("op", "pw");
        SessionManager sessions = new SessionManager(users);

        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:adminquota;DB_CLOSE_DELAY=-1");
        JdbcIdentityQuota identity = JdbcIdentityQuota.ofMaxOperations(db, 10);
        identity.reserve("alice", 4).confirm(); // booked usage
        identity.reserve("alice", 6);           // a reservation leaked by a mid-commit crash

        AdminControlApi api = new AdminControlApi(sessions, Set.of("op"), new InMemoryAuditLog())
                .withQuotas(java.util.Map.of("identity", identity));
        AdminHttpServer quotaServer = new AdminHttpServer(api, sessions, 0).start();
        try {
            AdminHttpClient c = new AdminHttpClient(
                    URI.create("http://localhost:" + quotaServer.port()), HttpClient.newHttpClient());
            c.login("op", "pw");

            assertEquals(List.of("identity"), c.quotaNames());
            assertEquals(new QuotaUsage(1, 4), c.quotaUsage("identity", "alice")); // confirmed usage only

            // Reconcile reclaims the leaked 6-op reservation and returns the reclaimed capacity, decoded typed.
            assertEquals(new QuotaUsage(1, 6), c.reconcileQuota("identity", "alice"));
            assertEquals(new QuotaUsage(1, 4), c.quotaUsage("identity", "alice")); // confirmed usage stands

            // An unknown quota name maps back to NotConfigured (501).
            assertThrows(AdminNotConfiguredException.class, () -> c.reconcileQuota("tenant", "acme"));
        } finally {
            quotaServer.stop();
        }
    }

    @Test
    void aclAdministrationRoundTripsOverTheClient() {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy().addUser("op", "pw");
        SessionManager sessions = new SessionManager(users);
        var acl = new com.humanfactor.emf.repository.security.InMemoryAclStore();
        AdminControlApi api = new AdminControlApi(sessions, Set.of("op"), new InMemoryAuditLog()).withAcl(acl);
        AdminHttpServer aclServer = new AdminHttpServer(api, sessions, 0).start();
        try {
            AdminHttpClient c = new AdminHttpClient(
                    URI.create("http://localhost:" + aclServer.port()), HttpClient.newHttpClient());
            c.login("op", "pw");

            assertTrue(c.listAcl("lib").isEmpty());
            assertNull(c.aclRoleOf("lib", "bob"));

            c.grantRole("lib", "bob", com.humanfactor.emf.repository.security.Role.WRITER);
            assertEquals(com.humanfactor.emf.repository.security.Role.WRITER, c.aclRoleOf("lib", "bob"));
            assertEquals(com.humanfactor.emf.repository.security.Role.WRITER, acl.roleOf("lib", "bob"));
            assertEquals(1, c.listAcl("lib").size());
            assertEquals("bob", c.listAcl("lib").get(0).username());

            c.revokeRole("lib", "bob");
            assertNull(c.aclRoleOf("lib", "bob"));
        } finally {
            aclServer.stop();
        }
    }

    @Test
    void auditTrailRoundTripsOverTheClient() {
        client.login("op", "pw");
        client.drainNode(); // one privileged, audited action

        var recent = client.recentAudit(20);
        assertTrue(recent.stream().anyMatch(e -> e.action().equals("node-drain") && e.actor().equals("op")),
                "the drain must appear in the audit trail read back over the client");
        assertEquals(1, client.recentAudit(1).size()); // bounded
    }

    @Test
    void aNonOperatorGetsAccessDenied() {
        client.login("user", "pw");
        assertThrows(AccessDeniedException.class, () -> client.drainNode());
    }

    @Test
    void anUnwiredSubsystemMapsToNotConfigured() {
        // A server whose API has no tenants wired.
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy().addUser("op", "pw");
        SessionManager sessions = new SessionManager(users);
        AdminControlApi bare = new AdminControlApi(sessions, Set.of("op"), new InMemoryAuditLog()).withHealth(health);
        AdminHttpServer bareServer = new AdminHttpServer(bare, sessions, 0).start();
        try {
            AdminHttpClient c = new AdminHttpClient(
                    URI.create("http://localhost:" + bareServer.port()), HttpClient.newHttpClient());
            c.login("op", "pw");
            assertThrows(AdminNotConfiguredException.class, () -> c.tenantStatus("acme"));
        } finally {
            bareServer.stop();
        }
    }
}
