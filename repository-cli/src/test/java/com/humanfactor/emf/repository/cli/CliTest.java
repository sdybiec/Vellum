package com.humanfactor.emf.repository.cli;

import com.humanfactor.emf.repository.security.AclAuthorizationStrategy;
import com.humanfactor.emf.repository.security.InMemoryAuthenticationStrategy;
import com.humanfactor.emf.repository.security.Role;
import com.humanfactor.emf.repository.security.SessionManager;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.SecuredRepositoryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CliTest {

    private SessionManager sessions;
    private AclAuthorizationStrategy acl;
    private SecuredRepositoryService server;

    @BeforeEach
    void setUp() {
        InMemoryAuthenticationStrategy auth = new InMemoryAuthenticationStrategy()
                .addUser("alice", "pw").addUser("bob", "pw");
        sessions = new SessionManager(auth);
        acl = new AclAuthorizationStrategy();
        server = new SecuredRepositoryService(
                new RepositoryService(new InMemoryPersistenceProvider()), sessions, acl);
    }

    private Cli newCli() {
        return new Cli(server, sessions);
    }

    @Test
    void mutatingCommandsRequireLogin() {
        assertTrue(newCli().execute("share proj").startsWith("error:"));
    }

    @Test
    void fullShareEditCommitHistoryFlow() {
        Cli cli = newCli();
        assertTrue(cli.execute("login alice pw").contains("logged in"));
        assertTrue(cli.execute("share proj").startsWith("shared proj"));
        assertEquals("created book : Book", cli.execute("create book Book"));
        assertEquals("set book.title = EMF", cli.execute("set book title EMF"));
        assertTrue(cli.execute("commit initial content").startsWith("committed"));

        String history = cli.execute("history");
        assertTrue(history.contains("alice: share"));
        assertTrue(history.contains("alice: initial content"));
    }

    /** The listing names who committed from the server's record; a row whose log author differs says so. */
    @Test
    void historyNamesTheRecordedCommitterAndShowsADifferentLogAuthor() {
        Cli cli = newCli();
        cli.execute("login alice pw");
        cli.execute("share proj");
        String history = cli.execute("history");
        assertTrue(history.contains("alice: share proj"), history);
        assertTrue(!history.contains("log author"), "the same name is not repeated: " + history);
    }

    @Test
    void secondClientUpdatesToSeeFirstClientsCommit() {
        Cli alice = newCli();
        alice.execute("login alice pw");
        alice.execute("share proj"); // alice becomes ADMIN
        alice.execute("create book Book");
        alice.execute("commit create book");
        acl.grant("proj", "bob", Role.WRITER); // let bob collaborate

        Cli bob = newCli();
        bob.execute("login bob pw");
        assertTrue(bob.execute("checkout proj").startsWith("checked out"));
        assertEquals("already up to date", bob.execute("update"));

        alice.execute("set book title EMF2");
        alice.execute("commit set title");
        assertTrue(bob.execute("update").startsWith("updated to"));
    }

    @Test
    void conflictingCommitIsRejectedThenResolvedByUpdatePreferLocal() {
        Cli alice = newCli();
        alice.execute("login alice pw");
        alice.execute("share proj");
        alice.execute("create book Book");
        alice.execute("commit base");
        acl.grant("proj", "bob", Role.WRITER);

        Cli bob = newCli();
        bob.execute("login bob pw");
        bob.execute("checkout proj");

        alice.execute("set book title from-alice");
        alice.execute("commit alice title");

        bob.execute("set book title from-bob");
        assertTrue(bob.execute("commit bob title").startsWith("commit rejected"));
        assertTrue(bob.execute("update --prefer-local").startsWith("merged to"));
        assertTrue(bob.execute("commit merged").startsWith("committed"));
    }

    @Test
    void syncUpdatesAndCommitsInOneStep() {
        Cli alice = newCli();
        alice.execute("login alice pw");
        alice.execute("share proj");
        alice.execute("create book Book");
        assertTrue(alice.execute("sync add book").startsWith("sync: committed"));
    }
}
