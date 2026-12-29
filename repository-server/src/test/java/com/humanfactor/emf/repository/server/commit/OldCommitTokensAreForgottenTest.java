package com.humanfactor.emf.repository.server.commit;

import com.humanfactor.emf.repository.protocol.CommitToken;
import com.humanfactor.emf.repository.version.VersionId;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** {@link CommitTokenStore#forgetOlderThan} on both stores. */
class OldCommitTokensAreForgottenTest {

    private static final CommitToken TOKEN = new CommitToken("t");
    private static final VersionId V1 = VersionId.of("v1");

    @Test
    void inMemory() {
        forgets(new InMemoryCommitTokenStore());
    }

    @Test
    void inADatabase() {
        forgets(new JdbcCommitTokenStore(database("both")));
    }

    private static void forgets(CommitTokenStore store) {
        store.record("p", TOKEN, V1);
        store.record("q", TOKEN, V1);
        store.forgetOlderThan(Duration.ofHours(1));
        assertEquals(V1, store.find("p", TOKEN));
        assertEquals(V1, store.find("q", TOKEN));

        store.forgetOlderThan(Duration.ZERO);
        assertNull(store.find("p", TOKEN));
        assertNull(store.find("q", TOKEN));
        store.record("p", TOKEN, VersionId.of("v2"));
        assertEquals(VersionId.of("v2"), store.find("p", TOKEN));
    }

    @Test
    void onlyThoseThatAreOldEnough() throws Exception {
        JdbcDataSource database = database("ages");
        JdbcCommitTokenStore store = new JdbcCommitTokenStore(database);
        long now = System.currentTimeMillis();
        store.record("p", new CommitToken("old"), V1);
        store.record("p", new CommitToken("young"), V1);
        store.record("p", new CommitToken("undated"), V1);
        date(database, "old", now - Duration.ofDays(31).toMillis());
        date(database, "young", now - Duration.ofDays(29).toMillis());
        date(database, "undated", null); // recorded by a node from before the column

        store.forgetOlderThan(Duration.ofDays(30));
        assertNull(store.find("p", new CommitToken("old")));
        assertEquals(V1, store.find("p", new CommitToken("young")));
        assertEquals(V1, store.find("p", new CommitToken("undated")), "its age is not known, so it counts from now");

        store.forgetOlderThan(Duration.ZERO);
        assertNull(store.find("p", new CommitToken("undated")), "and it has a date now");
    }

    private static void date(JdbcDataSource database, String token, Long at) throws Exception {
        try (Connection c = database.getConnection();
             PreparedStatement ps = c.prepareStatement("UPDATE commit_tokens SET created_at = ? WHERE token = ?")) {
            ps.setObject(1, at);
            ps.setString(2, token);
            assertEquals(1, ps.executeUpdate());
        }
    }

    private static JdbcDataSource database(String name) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:tokens-" + name + ";DB_CLOSE_DELAY=-1");
        return ds;
    }
}
