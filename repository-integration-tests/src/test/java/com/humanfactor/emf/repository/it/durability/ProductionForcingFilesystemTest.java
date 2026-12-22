package com.humanfactor.emf.repository.it.durability;

import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.h2.H2ForcingDurability;
import com.humanfactor.emf.repository.h2.H2ForcingFileSystem;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.server.VersioningEngine;
import com.humanfactor.emf.repository.server.persistence.JdbcPersistenceProvider;
import com.humanfactor.emf.repository.server.persistence.StorageDurability;
import com.humanfactor.emf.repository.version.Branch;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The <b>production</b> forcing filesystem under a simulated power cut.
 *
 * <h2>Why this exists separately</h2>
 * {@code ForcingFilesystemDurabilityTest} established that forcing every write preserves acknowledged commits,
 * using the power-cut harness's <em>own</em> forcing mode — three lines of promotion written for the
 * experiment. That answered the design question and says nothing about the code a deployment runs.
 *
 * <p>{@code H2ForcingDurabilityTest} covers the shipped module's wiring: discovery, URL rewriting,
 * idempotence, and that a real database routed through the scheme actually fsyncs. What it cannot ask is
 * whether that is <em>enough</em>, because it never cuts power.
 *
 * <p>This is the join. It drives {@link H2ForcingFileSystem} — the real class, reached through the real
 * {@link StorageDurability} provider — and cuts power underneath it.
 *
 * <h2>How the two filesystems stack</h2>
 * H2's schemes nest, so the URL is {@code jdbc:h2:file:vellumsync:powercut:/path}: the production filesystem
 * wraps the power-cut model, which wraps the disk. A write goes production → model; the model records it as
 * volatile, and the production layer's {@code force} is what promotes it. So the harness observes the shipped
 * class's own flush decisions rather than simulating them.
 *
 * <p>One consequence is worth naming because it makes the test <em>harder</em>, not easier: the armed cut fires
 * inside the model's {@code write}, which is <b>before</b> the production layer gets to force it. Every cut
 * therefore lands in the most adversarial position available — between a write and its fsync — and the write
 * caught there is correctly lost, since the machine stopped before the flush returned and no commit containing
 * it was ever acknowledged.
 */
class ProductionForcingFilesystemTest {

    private static final String PROJECT = "durability";
    private static final int COMMITS = 20;
    private static final AtomicInteger DB = new AtomicInteger();

    private final ModelElementId book = ModelElementId.fromString("b0");
    private final LogMessage log = new LogMessage("durability", Instant.ofEpochSecond(1_700), "commit");

    @TempDir
    Path dir;

    private Connection keepAlive;

    @BeforeEach
    void installBothFilesystems() {
        PowerCutFileSystem.install();
        H2ForcingFileSystem.register();
    }

    @AfterEach
    void removeTheHarness() {
        keepAlive = null;
        PowerCutFileSystem.uninstall();
        // H2ForcingFileSystem stays registered: it is a production scheme whose registration is idempotent and
        // JVM-scoped by design, and unregistering it would be this test inventing a lifecycle the class does
        // not have.
    }

    /** The plain URL an operator would configure, before any durability rewriting. */
    private String plainUrl(String dbName) {
        return "jdbc:h2:file:" + PowerCutFileSystem.SCHEME + ":" + dir.resolve(dbName).toAbsolutePath()
                + ";DB_CLOSE_ON_EXIT=FALSE;DB_CLOSE_DELAY=-1;WRITE_DELAY=0;TRACE_LEVEL_FILE=0";
    }

    private static JdbcDataSource dataSourceFor(String url) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(url);
        return ds;
    }

    private int commitUntilTheCutFires(String url) {
        VersioningEngine engine;
        try {
            keepAlive = dataSourceFor(url).getConnection();
            engine = new VersioningEngine(new JdbcPersistenceProvider(dataSourceFor(url)));
            InMemoryProject initial = new InMemoryProject();
            initial.addElement(ModelElement.create(book, "Book"));
            engine.share(PROJECT, initial, log);
        } catch (SQLException | RuntimeException stoppedBeforeAnyPromise) {
            keepAlive = null;
            // Only the armed cut may stop a database from opening. Anything else is a defect being swallowed:
            // this returned 0 unconditionally at first, and a stale artifact on the classpath meant the forced
            // arm failed to open at all 61 positions while the sweep reported zero losses. It was reporting
            // that nothing broke because nothing ran.
            if (!PowerCutFileSystem.armedCutFired()) {
                throw new IllegalStateException(
                        "the store failed to open at " + url + " and no cut had fired, so this is a real "
                                + "failure rather than a simulated power loss", stoppedBeforeAnyPromise);
            }
            return 0;
        }
        int acknowledged = 1;
        for (int i = 0; i < COMMITS; i++) {
            try {
                engine.commit(PROJECT, new ChangePackage(
                        List.of(new AttributeOperation(book, "title", null, "title-" + i)), log), log);
                acknowledged++;
            } catch (RuntimeException stopped) {
                break;
            }
        }
        forgetTheDatabase();
        return acknowledged;
    }

    /** Evicts H2's cached store so a reopen reads the stable image rather than live memory. */
    private void forgetTheDatabase() {
        if (keepAlive == null) {
            return;
        }
        try (Statement st = keepAlive.createStatement()) {
            st.execute("SHUTDOWN IMMEDIATELY");
        } catch (Exception expected) {
            // The channels are dead; failing on the way down is the point.
        }
        keepAlive = null;
    }

    private int survivingVersions(String url) {
        try {
            VersioningEngine engine = new VersioningEngine(new JdbcPersistenceProvider(dataSourceFor(url)));
            return engine.history(PROJECT, Branch.DEFAULT).size();
        } catch (RuntimeException gone) {
            return 0;
        }
    }

    /**
     * <b>The measurement.</b> The shipped filesystem, driven through the shipped provider, loses no
     * acknowledged commit at any cut position — where the same workload without it loses at many.
     *
     * <p>Both arms run at every position for the reason the design sweep does it: a forced result is only
     * evidence against an unforced one that actually loses, and if the cut did not discriminate, a green run
     * would be measuring its own gentleness rather than the code.
     */
    @Test
    void theShippedFilesystemLosesNoAcknowledgedCommitAtAnyCutPosition() {
        StorageDurability provider = new H2ForcingDurability();
        int positions = 0;
        int positionsThatCut = 0;
        int positionsWithACommitToLose = 0;
        int unforcedLosses = 0;
        StringBuilder forcedLosses = new StringBuilder();

        // Up to 96 writes and not 64 (D-207). The window is the number of *writes* swept, and how many
        // commits fit inside it depends on how many writes a commit performs — which changed when the
        // version INSERT gained five header columns, taking `positions with a commit at stake` from 10 to 9
        // and tripping this test's own adequacy guard. The guard is right and is left alone at 10: raising it
        // would be tuning the instrument until it agreed. The window is what was calibrated against an
        // incidental write count, so the window is what moved.
        // Up to 112 and not 96, for the same reason: schema V18 (versions.committed_by) is one more ALTER at
        // open, and the writes it adds before the first commit took `positions with a commit at stake` from 11
        // to 6 at 96; at 112 it is 22. The guard is again left alone.
        for (int cutAfter = 4; cutAfter <= 112; cutAfter++) {
            PowerCutFileSystem.reset();
            PowerCutFileSystem.armCutAfterWrites(cutAfter);
            String plain = plainUrl("prod-f-" + DB.incrementAndGet());
            StorageDurability.Assurance assurance = provider.assure(plain);
            assertTrue(assurance instanceof StorageDurability.Assurance.Forced,
                    "the provider did not answer Forced for a file-backed H2 URL: " + assurance);
            String forcedUrl = ((StorageDurability.Assurance.Forced) assurance).jdbcUrl();
            assertTrue(forcedUrl.contains(H2ForcingFileSystem.SCHEME),
                    "the provider did not route the URL through the production scheme: " + forcedUrl);
            int forcedAcked = commitUntilTheCutFires(forcedUrl);
            boolean fired = PowerCutFileSystem.armedCutFired();
            int forcedSurvived = survivingVersions(forcedUrl);
            keepAlive = null;

            PowerCutFileSystem.reset();
            PowerCutFileSystem.armCutAfterWrites(cutAfter);
            String plainOnly = plainUrl("prod-p-" + DB.incrementAndGet());
            int plainAcked = commitUntilTheCutFires(plainOnly);
            int plainSurvived = survivingVersions(plainOnly);
            keepAlive = null;

            positions++;
            if (fired) {
                positionsThatCut++;
            }
            if (forcedAcked > 1) {
                positionsWithACommitToLose++;
            }
            if (plainSurvived < plainAcked) {
                unforcedLosses++;
            }
            if (forcedSurvived != forcedAcked) {
                forcedLosses.append(String.format("%n  cut@%-3d acknowledged=%-3d survived=%-3d",
                        cutAfter, forcedAcked, forcedSurvived));
            }
        }

        System.out.printf("%n==== production forcing filesystem, cut swept over every write ====%n"
                        + "  positions swept                  %d%n"
                        + "  positions where the cut fired    %d%n"
                        + "  positions with a commit at stake %d%n"
                        + "  SHIPPED  positions losing data   %d%n"
                        + "  UNFORCED positions losing data   %d%n"
                        + "  forced writes performed          %d%n",
                positions, positionsThatCut, positionsWithACommitToLose,
                forcedLosses.length() == 0 ? 0 : forcedLosses.toString().split("cut@").length - 1,
                unforcedLosses, H2ForcingFileSystem.forcedWrites());

        assertTrue(positionsThatCut >= positions / 2,
                "only " + positionsThatCut + " of " + positions + " positions fired a cut");
        assertTrue(positionsWithACommitToLose >= 10,
                "only " + positionsWithACommitToLose + " positions had an acknowledged commit behind them");
        assertTrue(H2ForcingFileSystem.forcedWrites() > 0,
                "the production filesystem performed no forced writes across the whole sweep, so H2 is not "
                        + "reaching it and this is measuring the bare power-cut model");
        assertTrue(unforcedLosses > 0,
                "the unforced arm lost nothing at any of " + positions + " positions, so the cut does not "
                        + "discriminate and the shipped result is not evidence of anything");
        assertEquals("", forcedLosses.toString(),
                "the shipped forcing filesystem lost acknowledged commits. The design sweep passed with the "
                        + "harness's own forcing, so a failure here is a defect in the production class rather "
                        + "than in the approach." + forcedLosses);
    }
}
