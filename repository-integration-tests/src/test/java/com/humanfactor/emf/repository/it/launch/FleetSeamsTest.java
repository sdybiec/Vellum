package com.humanfactor.emf.repository.it.launch;

import com.humanfactor.emf.repository.protocol.CommitToken;
import com.humanfactor.emf.repository.api.LockToken;
import com.humanfactor.emf.repository.security.Role;
import com.humanfactor.emf.repository.security.server.JdbcAclStore;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.launch.ServerLauncher;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.transport.http.client.RepositoryHttpClient;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <b>Two seams whose defaults are correct on one node and silently wrong on a fleet.</b>
 *
 * <p>{@code RepositoryService} initialises {@code locks} to a node-local {@code LockManager} and
 * {@code commitTokens} to an {@code InMemoryCommitTokenStore}. Both classes carry a {@code withX} builder whose
 * javadoc says to supply the shared {@code Jdbc*} variant "so locks are honored across a node fleet" and "so a
 * retry landing on any node is exactly-once fleet-wide". The launcher called neither, so:
 *
 * <ul>
 *   <li>a {@code sync} lock taken on node A was invisible to node B (spec §7.3, §14.8) — two clients could
 *       hold the same project's lock simultaneously and each believe it was exclusive;</li>
 *   <li>a commit retried onto a different node after a lost response was not recognised as a duplicate
 *       (spec §14.3), so the exactly-once guarantee held per node rather than per fleet.</li>
 * </ul>
 *
 * <p>Both had been shipping since the {@code locks} and {@code commit_tokens} tables entered the schema at V1,
 * written by nobody. Neither is the kind of defect a single-node test can see, which is why these tests boot
 * <b>two</b> nodes over one database — the smallest configuration in which the claim is even meaningful.
 *
 * <p>The single-node suites stayed green throughout, and would have stayed green forever: on one node the
 * in-memory default <em>is</em> the fleet. <b>A default that is correct in the test topology and wrong in the
 * deployed one is invisible to every test that does not change topology.</b>
 */
class FleetSeamsTest {

    private static final LogMessage LOG = new LogMessage("admin", Instant.EPOCH, "seed");
    private static final ModelElementId BOOK = ModelElementId.fromString("b0");

    private static ServerLauncher.Config config(String jdbcUrl) {
        return ServerLauncher.Config.fromEnvironment(Map.of(
                "VELLUM_REPOSITORY_PORT", "0",
                "VELLUM_ADMIN_PORT", "0",
                "VELLUM_USERS", "admin:secret,bob:secret",
                "VELLUM_OPERATORS", "admin",
                "VELLUM_DB_URL", jdbcUrl));
    }

    private static JdbcDataSource datasource(String url) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(url);
        return ds;
    }

    private static RepositoryHttpClient client(ServerLauncher.Node node) {
        return client(node, "admin");
    }

    /**
     * A client logged in as {@code user}. The identity matters for the lock tests and is easy to get wrong:
     * the server takes the lock owner from the <b>session</b>, not from the {@code owner} argument, and
     * {@code JdbcLockStore} lets a holder re-claim its own lock. Two clients on two nodes authenticated as the
     * same user therefore both succeed — correctly — and a cross-node lock test written that way passes
     * whether or not the shared store is wired. This one uses two users so the second acquire is a genuine
     * contention.
     */
    private static RepositoryHttpClient client(ServerLauncher.Node node, String user) {
        RepositoryHttpClient c = new RepositoryHttpClient(
                URI.create("http://localhost:" + node.repositoryPort()), HttpClient.newHttpClient());
        c.login(user, "secret");
        return c;
    }

    private static VersionId seed(RepositoryHttpClient c, String projectId) {
        InMemoryProject project = new InMemoryProject();
        project.addElement(ModelElement.create(BOOK, "Book"));
        return c.share(projectId, project, LOG);
    }

    private static ChangePackage retitle(String title) {
        return new ChangePackage(List.of(new AttributeOperation(BOOK, "title", null, title)), LOG);
    }

    // ---- §7.3, §14.8: a sync lock is fleet-wide ----------------------------------------------------------

    /**
     * Node A takes the lock; node B must be refused. With the node-local default both nodes grant it, and each
     * client proceeds believing it holds an exclusive lock on the same project.
     */
    @Test
    void aSyncLockTakenOnOneNodeIsHonouredOnAnother() throws Exception {
        String url = "jdbc:h2:mem:fleet-locks;DB_CLOSE_DELAY=-1";
        JdbcDataSource ds = datasource(url);

        try (ServerLauncher.Node a = ServerLauncher.launch(config(url), ds);
             ServerLauncher.Node b = ServerLauncher.launch(config(url), ds)) {
            RepositoryHttpClient ca = client(a, "admin");
            RepositoryHttpClient cb = client(b, "bob");
            seed(ca, "shared");
            // Bob needs WRITE to contend for the lock at all. Granted through the shared ACL table rather
            // than either node's API, so the grant is not itself a claim about cross-node visibility.
            new JdbcAclStore(ds).put("shared", "bob", Role.WRITER);

            LockToken held = ca.acquireLock("shared", "alice");
            assertNotNull(held, "node A could not take the lock at all, so this proves nothing about node B");

            assertThrows(RuntimeException.class, () -> cb.acquireLock("shared", "bob"),
                    "node B granted a lock that node A is already holding: sync locks are node-local, so two "
                            + "clients each believe they hold the same project exclusively");

            ca.releaseLock("shared", held);
            assertNotNull(cb.acquireLock("shared", "bob"),
                    "node B still cannot take the lock after node A released it, so the refusal above was not "
                            + "the lock being honoured — it was the lock being broken");
        }
    }

    /** The lock is durable, not just cross-node: the row is in the table the schema has always had. */
    @Test
    void aHeldLockIsRecordedInTheLocksTable() throws Exception {
        String url = "jdbc:h2:mem:fleet-locks-row;DB_CLOSE_DELAY=-1";
        JdbcDataSource ds = datasource(url);

        try (ServerLauncher.Node node = ServerLauncher.launch(config(url), ds)) {
            RepositoryHttpClient c = client(node);
            seed(c, "locked");
            assertEquals(0, rows(ds, "locks"), "the locks table is not empty before a lock is taken");

            assertNotNull(c.acquireLock("locked", "alice"));
            assertEquals(1, rows(ds, "locks"),
                    "no row in `locks` after acquiring one: the lock lives in this node's heap, and the table "
                            + "the migrator has created since V1 is written by nobody");
        }
    }

    // ---- §14.3: exactly-once commit is fleet-wide ---------------------------------------------------------

    /**
     * The retry-onto-another-node case that exactly-once exists for. A client commits with an idempotency
     * token, the response is lost, and the retry is balanced onto a different node — which must recognise the
     * token and return the already-committed version rather than appending a second one.
     */
    @Test
    void aCommitTokenReplayedOnAnotherNodeIsRecognisedAsADuplicate() throws Exception {
        String url = "jdbc:h2:mem:fleet-tokens;DB_CLOSE_DELAY=-1";
        JdbcDataSource ds = datasource(url);

        try (ServerLauncher.Node a = ServerLauncher.launch(config(url), ds);
             ServerLauncher.Node b = ServerLauncher.launch(config(url), ds)) {
            RepositoryHttpClient ca = client(a);
            RepositoryHttpClient cb = client(b);
            VersionId head = seed(ca, "exactly-once");

            CommitToken token = new CommitToken("retry-me");
            VersionId first = ca.commit("exactly-once", Branch.DEFAULT, head, retitle("v1"), LOG, token);
            assertNotNull(first);

            // Without the shared store node B does not recognise the token at all and simply tries the commit,
            // which optimistic concurrency then rejects as a stale base -- so the observed failure is a
            // spurious error handed to a client that was entitled to an idempotent success, not a duplicate.
            VersionId replayed = cb.commit("exactly-once", Branch.DEFAULT, head, retitle("v1"), LOG, token);
            assertEquals(first, replayed,
                    "node B did not return the version node A already committed under this token: the "
                            + "commit-token store is node-local, so exactly-once holds per node and a retry "
                            + "landing anywhere else fails instead of replaying");
            assertEquals(2, versionCount(ds, "exactly-once"),
                    "the store holds more than the share plus one commit, so the replay appended a duplicate "
                            + "even though the client was handed the original version id");
        }
    }

    /** ...and the token is durable: the row is in `commit_tokens`, the other table nothing was writing. */
    @Test
    void aCommitTokenIsRecordedInTheCommitTokensTable() throws Exception {
        String url = "jdbc:h2:mem:fleet-tokens-row;DB_CLOSE_DELAY=-1";
        JdbcDataSource ds = datasource(url);

        try (ServerLauncher.Node node = ServerLauncher.launch(config(url), ds)) {
            RepositoryHttpClient c = client(node);
            VersionId head = seed(c, "tokened");
            assertEquals(0, rows(ds, "commit_tokens"), "commit_tokens is not empty before any tokened commit");

            c.commit("tokened", Branch.DEFAULT, head, retitle("v1"), LOG, new CommitToken("t1"));
            assertEquals(1, rows(ds, "commit_tokens"),
                    "no row in `commit_tokens` after a tokened commit: dedup lives in this node's heap");
        }
    }

    /** The client makes a token for a commit without one, so that costs a row as well. They go by age, not by count. */
    @Test
    void aCommitWithoutATokenIsRecordedUnderOneTheClientMade() throws Exception {
        String url = "jdbc:h2:mem:fleet-tokens-none;DB_CLOSE_DELAY=-1";
        JdbcDataSource ds = datasource(url);

        try (ServerLauncher.Node node = ServerLauncher.launch(config(url), ds)) {
            RepositoryHttpClient c = client(node);
            VersionId head = seed(c, "untokened");
            c.commit("untokened", Branch.DEFAULT, head, retitle("v1"), LOG);
            assertEquals(1, rows(ds, "commit_tokens"));
        }
    }

    // ---- helpers -----------------------------------------------------------------------------------------

    private static int rows(DataSource ds, String table) throws SQLException {
        try (Connection c = ds.getConnection();
             var st = c.prepareStatement("SELECT COUNT(*) FROM " + table);
             var rs = st.executeQuery()) {
            return rs.next() ? rs.getInt(1) : -1;
        }
    }

    private static int versionCount(DataSource ds, String projectId) throws SQLException {
        try (Connection c = ds.getConnection();
             var st = c.prepareStatement("SELECT COUNT(*) FROM versions WHERE project = ?")) {
            st.setString(1, projectId);
            try (var rs = st.executeQuery()) {
                return rs.next() ? rs.getInt(1) : -1;
            }
        }
    }

    /** Guards the two probes above: the tables exist, so a count of 0 means "empty", not "absent". */
    @Test
    void theTablesTheseProbesReadExist() throws Exception {
        String url = "jdbc:h2:mem:fleet-tables;DB_CLOSE_DELAY=-1";
        JdbcDataSource ds = datasource(url);
        try (ServerLauncher.Node ignored = ServerLauncher.launch(config(url), ds)) {
            assertTrue(rows(ds, "locks") >= 0 && rows(ds, "commit_tokens") >= 0);
        }
    }
}
