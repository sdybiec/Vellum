package com.humanfactor.emf.repository.it.launch;

import com.humanfactor.emf.repository.api.backup.RestoreReport;
import com.humanfactor.emf.repository.api.admin.TenantStatus;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.launch.ServerLauncher;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.security.Credentials;
import com.humanfactor.emf.repository.security.SessionId;
import com.humanfactor.emf.repository.transport.http.client.RepositoryHttpClient;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <b>Disaster recovery for the keyring the server actually ships</b> (production-readiness PROD-05, ⚠️ P0).
 *
 * <p>PROD-05's key-DR bullet was ticked on {@code KeyDisasterRecoveryDrillTest}, which is a correct drill for
 * {@code InMemoryTenantKeyring} armed with escrow: lose the keyring, recover it from an escrow vault, restore
 * the archive, read again. <b>The launcher builds neither of those things.</b> An encrypted node runs
 * {@code DerivedTenantKeyring}, which has no escrow and no wrapped key copy — its recovery inputs are the master
 * secret (operator-held, outside the database) and the per-tenant salt in {@code tenant_key_salts}. So the drill
 * exercised a recovery path production does not have: the same shape as the eight reachability findings, one
 * layer further in — not an unreachable control, but a control drilled against the wrong subject.
 *
 * <p>Measuring it turned up two defects, and the second is the more serious:
 *
 * <ol>
 *   <li><b>The archive could not be restored.</b> {@code StoreBackup} captured versions, branches and metamodel
 *       ids, and not the salts. Restoring into a fresh database therefore produced ciphertext with no key
 *       material — and because {@code saltFor} mints a salt on first use, the first read <em>silently created a
 *       different key</em>. Not a loud "keys missing": a healthy-looking, provisioned tenant sitting over history
 *       nothing could ever open.</li>
 *   <li><b>The archive was plaintext.</b> The launcher built the operator's backup tool with a hardcoded
 *       {@code BinaryVersionCodec} rather than the store's own codec. The provider decrypts on read, so
 *       {@code backup} re-encoded the decrypted versions in the clear: on an encrypted node, {@code backupStore}
 *       wrote an unencrypted copy of every tenant's history — into the one artifact most likely to leave the
 *       machine, and around the PROD-10 crypto-shred, while the live store beside it was correctly ciphertext.
 *       Nothing was wrong with {@code StoreBackup}, whose javadoc promises exactly the opposite; the defect was
 *       one argument at the composition root.</li>
 * </ol>
 *
 * <p>The two hid each other. A plaintext archive needs no keys to restore, so the missing salts could not
 * surface; and the missing salts made "does restore work?" a question nobody could answer cleanly. This is the
 * same lesson as the retention archive one row over — <b>a row can be broken by a change entirely inside
 * another row</b> — with the sting that the fix for PROD-09's archive (write through the store's codec) is
 * precisely what PROD-05's archive was missing.
 */
@Tag("docs")
class ShippedKeyringDisasterRecoveryTest {

    private static final String MASTER = "test-master-secret-do-not-reuse";
    private static final ModelElementId BOOK = ModelElementId.fromString("b0");
    private static final LogMessage LOG = new LogMessage("admin", Instant.EPOCH, "seed");
    private static final String SECRET_VALUE = "confidential-board-minutes";
    private static final AtomicInteger DB = new AtomicInteger();

    private static String freshUrl(String tag) {
        return "jdbc:h2:mem:dr-" + tag + "-" + DB.incrementAndGet() + ";DB_CLOSE_DELAY=-1";
    }

    private static JdbcDataSource ds(String url) {
        JdbcDataSource d = new JdbcDataSource();
        d.setURL(url);
        return d;
    }

    private static ServerLauncher.Config config(String url, Map<String, String> extra) {
        Map<String, String> env = new LinkedHashMap<>(Map.of(
                "VELLUM_REPOSITORY_PORT", "0",
                "VELLUM_ADMIN_PORT", "0",
                "VELLUM_USERS", "admin:secret",
                "VELLUM_OPERATORS", "admin",
                "VELLUM_DB_URL", url,
                "VELLUM_KEYRING_MASTER", MASTER,
                "VELLUM_ENCRYPTION_AT_REST", "true",
                "VELLUM_TENANTS", "acme",
                "VELLUM_GOVERNANCE_PROJECT_TENANTS", "acmeDocs=acme"));
        env.putAll(extra);
        return ServerLauncher.Config.fromEnvironment(env);
    }

    private static RepositoryHttpClient client(ServerLauncher.Node node) {
        RepositoryHttpClient c = new RepositoryHttpClient(
                URI.create("http://localhost:" + node.repositoryPort()), HttpClient.newHttpClient());
        c.login("admin", "secret");
        return c;
    }

    private static SessionId operator(ServerLauncher.Node node) {
        return node.sessions().login(new Credentials("admin", "secret")).id();
    }

    /** Shares a project owned by tenant {@code acme} and commits a recognisable secret into its history. */
    private static void seed(ServerLauncher.Node node) {
        RepositoryHttpClient c = client(node);
        InMemoryProject project = new InMemoryProject();
        project.addElement(ModelElement.create(BOOK, "Book"));
        VersionId head = c.share("acmeDocs", project, LOG);
        c.commit("acmeDocs", Branch.DEFAULT, head, new ChangePackage(
                List.of(new AttributeOperation(BOOK, "title", null, SECRET_VALUE)), LOG), LOG);
    }

    private static byte[] backup(ServerLauncher.Node node) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        node.admin().backupStore(operator(node), out);
        return out.toByteArray();
    }

    /**
     * The project's grants came back with its history: the launched node's backup carries its ACL, so the drill no
     * longer re-grants by hand. Until it did, this was a real step of the runbook — a restored store was readable
     * by nobody until an operator re-established the grants — and the drill performed it rather than skip it.
     */
    private static void assertTheAclCameBack(RestoreReport report, JdbcDataSource ds) {
        assertTrue(report.archiveCarriedAcl(), "the launched node's archive carries no ACL: " + report);
        assertEquals(com.humanfactor.emf.repository.security.Role.ADMIN,
                new com.humanfactor.emf.repository.security.server.JdbcAclStore(ds).roleOf("acmeDocs", "admin"),
                "the sharer's grant did not come back with the history: " + report);
    }

    // ---- the drill -----------------------------------------------------------------------------------------

    /**
     * <b>The drill PROD-05's P0 bullet is about, against the keyring the server deploys.</b> Take an operator
     * backup of an encrypted node; lose the node and its entire database; stand a new node on an empty database
     * with nothing but the same master secret; restore; read the history.
     *
     * <p>Before the salts travelled in the archive this was impossible — not "fiddly", impossible: the key is
     * {@code HKDF(master, salt)} and the salt existed only in the database that was lost.
     */
    @Test
    void aBackupOfAnEncryptedNodeRestoresOntoAnEmptyDatabaseWithOnlyTheMasterSecret() {
        byte[] archive;
        String origin = freshUrl("origin");
        try (ServerLauncher.Node node = ServerLauncher.launch(config(origin, Map.of()), ds(origin))) {
            seed(node);
            archive = backup(node);
        }

        String recovery = freshUrl("recovery");
        JdbcDataSource recovered = ds(recovery);
        try (ServerLauncher.Node node = ServerLauncher.launch(config(recovery, Map.of()), recovered)) {
            // The restore decodes every version, so without the salts it throws here rather than reaching the
            // assertion below. Caught so the failure says which half of DR is missing instead of surfacing a
            // bare CipherException from four frames down.
            RestoreReport report;
            try {
                report = node.admin().restoreStore(operator(node), new ByteArrayInputStream(archive), "restore");
            } catch (RuntimeException e) {
                throw new AssertionError("the restored node cannot read its own history: the archive does not "
                        + "carry the tenant key salts, so the master secret alone cannot re-derive the keys it "
                        + "was sealed with (" + e + ")", e);
            }
            assertTheAclCameBack(report, recovered);

            assertEquals(SECRET_VALUE,
                    client(node).checkout("acmeDocs", Branch.DEFAULT)
                            .project().element(BOOK).getAttribute("title"),
                    "the restored node cannot read its own history: the archive does not carry the tenant key "
                            + "salts, so the master secret alone cannot re-derive the keys it was sealed with");
        }
    }

    /**
     * The control that makes the drill a claim about <em>keys</em>. A recovery node holding a different master
     * secret must not be able to read the same archive — otherwise the restore above would prove only that the
     * bytes travelled, and the archive would be self-opening to anyone who obtained it.
     */
    @Test
    void theArchiveIsInertToANodeWithoutTheMasterSecret() {
        byte[] archive;
        String origin = freshUrl("inert-origin");
        try (ServerLauncher.Node node = ServerLauncher.launch(config(origin, Map.of()), ds(origin))) {
            seed(node);
            archive = backup(node);
        }

        String stolen = freshUrl("inert-stolen");
        Map<String, String> wrongMaster = Map.of("VELLUM_KEYRING_MASTER", "a-different-master-secret");
        try (ServerLauncher.Node node = ServerLauncher.launch(config(stolen, wrongMaster), ds(stolen))) {
            SessionId sid = operator(node);
            RuntimeException refused = assertThrows(RuntimeException.class,
                    () -> {
                        node.admin().restoreStore(sid, new ByteArrayInputStream(archive), "restore");
                        client(node).checkout("acmeDocs", Branch.DEFAULT);
                    },
                    "an archive restored under a master secret that did not seal it was readable: carrying the "
                            + "salts has made the archive self-opening, which is a leak rather than a backup");
            assertNotNull(refused);
        }
    }

    // ---- the archive must be ciphertext --------------------------------------------------------------------

    /**
     * <b>The operator backup of an encrypted node must not contain plaintext.</b> This is the leak: the launcher
     * built the backup tool with a hardcoded plain codec, so the archive was a full unencrypted export while the
     * store was ciphertext.
     */
    @Test
    void theOperatorBackupOfAnEncryptedNodeIsCiphertext() {
        String url = freshUrl("cipher");
        try (ServerLauncher.Node node = ServerLauncher.launch(config(url, Map.of()), ds(url))) {
            seed(node);
            assertFalse(contains(backup(node), SECRET_VALUE),
                    "the committed value is readable in the operator backup: `backupStore` on an encrypted node "
                            + "writes plaintext, so the archive is an unencrypted copy of every tenant's history "
                            + "and a way around the crypto-shred");
        }
    }

    /**
     * The control for the probe above, and it is not a formality — it is what makes the assertion an assertion.
     * With encryption off, the same search finds the same value in the same archive, so a green above means
     * "encrypted" rather than "the needle was never findable".
     */
    @Test
    void withoutEncryptionTheSameSearchFindsThePlaintext() {
        String url = freshUrl("cipher-control");
        Map<String, String> off = Map.of("VELLUM_ENCRYPTION_AT_REST", "false");
        try (ServerLauncher.Node node = ServerLauncher.launch(config(url, off), ds(url))) {
            seed(node);
            assertTrue(contains(backup(node), SECRET_VALUE),
                    "the probe cannot find a known plaintext value even with encryption off, so it is incapable "
                            + "of detecting plaintext and the ciphertext assertion above is vacuous");
        }
    }

    // ---- the shred travels with the archive ----------------------------------------------------------------

    /**
     * <b>A tenant shredded before the backup stays shredded through a restore.</b> The salt section carries
     * tombstones, not just live salts: without that, the restored store would see an unknown tenant, mint a
     * fresh salt on first use, and present a live, empty tenant over history nothing can read — the exact
     * resurrection {@code JdbcTenantKeySalts} keeps its tombstone row to prevent, reached through the backup
     * path instead of the boot path.
     */
    @Test
    void aTenantShreddedBeforeTheBackupCannotBeResurrectedByRestoringIt() {
        byte[] archive;
        String origin = freshUrl("shred-before");
        try (ServerLauncher.Node node = ServerLauncher.launch(config(origin, Map.of()), ds(origin))) {
            seed(node);
            node.admin().deleteTenant(operator(node), "acme", "acme");
            archive = backup(node);
        }

        String recovery = freshUrl("shred-before-recovery");
        try (ServerLauncher.Node node = ServerLauncher.launch(config(recovery, Map.of()), ds(recovery))) {
            SessionId sid = operator(node);
            node.admin().restoreStore(sid, new ByteArrayInputStream(archive), "restore");

            assertEquals(TenantStatus.DELETED, node.admin().tenantStatus(sid, "acme"),
                    "the restored node does not know the tenant was deleted");
            assertThrows(RuntimeException.class,
                    () -> client(node).checkout("acmeDocs", Branch.DEFAULT),
                    "a crypto-shredded tenant's history became readable again after a restore: the archive "
                            + "carried a live salt where a tombstone belonged, so the restore undid the erasure");
        }
    }

    /**
     * <b>And the honest half: a shred does NOT reach an archive taken before it.</b> That archive still carries
     * the tenant's salt, so a holder of the master secret can still restore and read it.
     *
     * <p>This is pinned deliberately rather than left implicit, for two reasons. It is the cost of making the
     * archive restorable at all, and someone reading only the crypto-shred story would reasonably assume the
     * opposite — the retention archive one row over <em>is</em> shreddable, on purpose. And pinning it stops the
     * "fix": dropping the salts to make old backups inert would silently restore the original defect, in which
     * no encrypted archive can be restored by anyone. Erasure across existing DR archives is a backup-expiry
     * obligation on the operator, documented in {@code docs/backup-restore-dr.md}; it is not something this
     * archive format can deliver while remaining a backup.
     */
    @Test
    void aShredAfterTheBackupDoesNotReachThatArchive() {
        byte[] archive;
        String origin = freshUrl("shred-after");
        try (ServerLauncher.Node node = ServerLauncher.launch(config(origin, Map.of()), ds(origin))) {
            seed(node);
            archive = backup(node);                                    // ...taken first
            node.admin().deleteTenant(operator(node), "acme", "acme"); // ...then the shred
        }

        String recovery = freshUrl("shred-after-recovery");
        JdbcDataSource recovered = ds(recovery);
        try (ServerLauncher.Node node = ServerLauncher.launch(config(recovery, Map.of()), recovered)) {
            assertTheAclCameBack(
                    node.admin().restoreStore(operator(node), new ByteArrayInputStream(archive), "restore"),
                    recovered);
            assertEquals(SECRET_VALUE,
                    client(node).checkout("acmeDocs", Branch.DEFAULT)
                            .project().element(BOOK).getAttribute("title"),
                    "a DR archive taken BEFORE a shred no longer restores. That may look like an improvement to "
                            + "the erasure story; it is the restore defect returning. Expiring old archives is "
                            + "the operator's obligation — see docs/backup-restore-dr.md");
        }
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private static boolean contains(byte[] haystack, String needle) {
        byte[] n = needle.getBytes(StandardCharsets.UTF_8);
        outer:
        for (int i = 0; i + n.length <= haystack.length; i++) {
            for (int j = 0; j < n.length; j++) {
                if (haystack[i + j] != n[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }
}
