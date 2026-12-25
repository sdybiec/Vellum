package com.humanfactor.emf.repository.launch;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * If a PostgreSQL service is reachable, the dialect suite must <b>run</b> rather than skip itself.
 *
 * <h2>The state this exists to make impossible</h2>
 * {@link PostgresStoreIntegrationTest} gates itself on {@code @EnabledIfEnvironmentVariable} naming
 * {@code POSTGRES_URL}, which is right: the default offline build has no database and must not try to reach one.
 * But the gate is an <em>environment variable</em> while the runner's availability probe is a <em>TCP connect</em>,
 * and those two can disagree. There are three states, and the middle one was reported as a pass:
 *
 * <table>
 *   <tr><th>port 5432</th><th>{@code POSTGRES_URL}</th><th>what the sweep said</th><th>what was asserted</th></tr>
 *   <tr><td>closed</td><td>unset</td><td>{@code SKIP — probed for, not found}</td><td>nothing, and it said so</td></tr>
 *   <tr><td>open</td><td>unset</td><td><b>{@code PASS}</b></td><td><b>nothing</b></td></tr>
 *   <tr><td>open</td><td>set</td><td>{@code PASS}</td><td>five cases</td></tr>
 * </table>
 *
 * <p>Starting a database on this machine moved the tier from the honest first row to the false second one: the
 * probe began succeeding, so the tier left the skip list, and the same five non-assertions were printed as a pass.
 * The runner now carries the workflow step's {@code env:} block, which fixes the invocation — and this test fixes
 * the <em>invariant</em>, so it holds under a bare {@code mvn test} and under any runner written later.
 *
 * <h2>Scoped to the invocation that asked for the tier, which the first version was not</h2>
 * The condition is <b>driver on the classpath</b> and not merely a reachable port. The PostgreSQL driver is a
 * {@code postgres-it} profile dependency and nothing else, so its presence <em>is</em> the statement "this run
 * asked for the dialect tier" — the precondition itself rather than a flag describing one.
 *
 * <p>Without that narrowing this guard defeated the configuration it exists to protect. The sweep's main
 * {@code mvn -B -e verify} runs no profile and carries no {@code POSTGRES_URL}; with a database up on the
 * machine — which is the state we worked to reach — the first version failed that check and turned a 50-of-50
 * sweep red. The suite cannot run without the driver, so skipping there is not a misconfiguration but the only
 * possible outcome, and a guard that fires on it is reporting on an invocation that never asked.
 *
 * <h2>Why a failure and not a skip</h2>
 * A skip is the correct answer to "this machine has no database". It is the wrong answer to "this machine has one
 * and nobody pointed the suite at it", because that is a misconfiguration whose only symptom is five tests quietly
 * not running. So the two conditions that cannot both be true of a correctly invoked run — a reachable service and
 * an unset variable — are a failure here, with the fix in the message.
 *
 * <p><b>The accepted cost, stated rather than hidden.</b> Someone running an unrelated PostgreSQL, a port-forward
 * or a pgbouncer on 5432 now gets a red from this module. That is deliberate and it is the direction this
 * repository has repeatedly chosen: a false alarm argues with you, and a silent skip does not. There is no
 * environment variable to silence it, because a flag that turns a guard off is the failure the guard is about —
 * {@code -Dtest='!PostgresTierRunsWhenADatabaseIsReachableTest'} is the escape hatch, and it leaves a trace in
 * the command that a quiet default would not.
 *
 * <h2>What this test cannot say, which is most of the time</h2>
 * <b>It is vacuous unless the profile is active and 5432 is open</b> — so in every CI job but one, in every
 * reactor build, and on every developer machine without a database, it passes having asserted nothing. That is
 * exactly the shape this repository keeps cataloguing, and here it is unavoidable: the property is conditional on
 * the invocation and the environment, so those decide whether there is anything to check. Three consequences
 * worth knowing rather than rediscovering:
 *
 * <ul>
 *   <li><b>It carries no falsification-manifest row.</b> A replay injects a defect and requires the run to fail;
 *       on any machine without a database this test passes injected, so the row would report "not caught" and
 *       read as a decayed guard rather than a missing database. The injection was run by hand against a live
 *       cluster instead, and recorded in the design ledger.</li>
 *   <li><b>A green here is not evidence the dialect suite ran.</b> It is evidence that nothing is both reachable
 *       and unconfigured. Whether the suite executed is a count — {@code 5 run, 0 skipped} against
 *       {@code 5 run, 5 skipped} — and a count is the only thing that settles it.</li>
 *   <li><b>It says nothing about a run with no profile.</b> A reactor build with a database up and no
 *       {@code POSTGRES_URL} is silent here by design, because the driver is absent and the suite could not have
 *       run. If the driver ever becomes a default dependency, this guard starts firing on ordinary builds — which
 *       is correct, and worth knowing before it happens.</li>
 * </ul>
 */
class PostgresTierRunsWhenADatabaseIsReachableTest {

    /** The port {@code ci.yml}'s {@code postgres} job publishes its {@code postgres:16} container on, and the runner probes. */
    private static final int PORT = 5432;

    /** Matches the runner's probe budget. A service that cannot answer in this long is not one we are skipping. */
    private static final int TIMEOUT_MS = 750;

    @Test
    void a_reachable_database_with_no_url_is_a_misconfiguration_and_not_a_skip() {
        if (!driverPresent()) {
            return; // No -Ppostgres-it, so the suite could not run whatever the environment says. Not our business.
        }
        if (!listening()) {
            return; // No database here. The suite's own skip is the right answer and this test has nothing to add.
        }
        String url = System.getenv("POSTGRES_URL");
        assertNotNull(url, () -> """
                something is accepting connections on 127.0.0.1:%d, but POSTGRES_URL is unset -- so \
                PostgresStoreIntegrationTest disabled itself and its five cases did not run, while the \
                runner's port probe reported this machine as having PostgreSQL. A reachable service with \
                no URL pointed at it is the one state that cannot be true of a correct run: a skip would \
                be reported as a pass over nothing.

                Point the suite at it (the credentials supply-chain.yml uses):
                  POSTGRES_URL=jdbc:postgresql://localhost:%d/vellum POSTGRES_USER=vellum POSTGRES_PASSWORD=vellum

                If the service on %d is not yours to test against, exclude this guard explicitly --
                  -Dtest='!PostgresTierRunsWhenADatabaseIsReachableTest'
                -- rather than silencing it by default, which is the failure it exists to prevent.\
                """.formatted(PORT, PORT, PORT));
    }

    /**
     * Whether this run asked for the dialect tier, asked of the classpath rather than of a property.
     *
     * <p>{@code org.postgresql.Driver} reaches a test classpath through the {@code postgres-it} profile and no
     * other route, so loading it answers "was the profile active" without naming the profile — the same reason the
     * tier runner probes a port instead of reading {@code -Ppostgres-it} off a command line.
     */
    private static boolean driverPresent() {
        try {
            Class.forName("org.postgresql.Driver", false, PostgresTierRunsWhenADatabaseIsReachableTest.class
                    .getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError absent) {
            return false;
        }
    }

    /** Whether something is accepting connections. The whole probe, and the same one the tier runner uses. */
    private static boolean listening() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", PORT), TIMEOUT_MS);
            return true;
        } catch (IOException | RuntimeException notThere) {
            return false;
        }
    }
}
