package com.humanfactor.emf.repository.it.transport;

import com.humanfactor.emf.repository.api.LockToken;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.protocol.CommitToken;
import com.humanfactor.emf.repository.transport.http.client.RepositoryHttpClient;
import com.humanfactor.emf.repository.version.VersionId;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A connection that ends before the response begins is retried once, because nothing was answered.
 *
 * <h2>Where this came from</h2>
 * Not from reading the client. One run in twenty of the full reactor, in the flake soak, failed
 * {@code FleetSeamsTest.aSyncLockTakenOnOneNodeIsHonouredOnAnother} with
 *
 * <pre>
 *   TransportException: transport failure calling http://localhost:42323
 *     Caused by: IOException: HTTP/1.1 header parser received no bytes
 *       Caused by: EOFException: EOF reached while reading
 * </pre>
 *
 * <p>on a lock request issued right after an error response on the same client. That is the textbook keep-alive
 * race: HTTP/1.1 clients pool connections, servers close them whenever they like, and when the close lands between
 * the client taking one out of the pool and the server reading from it, the request goes into a socket that is
 * already finished. The nineteen clean runs around it are the interesting half — it is rare enough to look like a
 * fluke and real enough to reach a user as a lock or a commit that failed for no reason they can act on.
 *
 * <h2>What is deterministic here and what is not</h2>
 * The <em>race</em> is not reproducible on demand; whether the client has noticed the peer's FIN before it reuses
 * the connection is a matter of scheduling. Its <em>observable</em> is exactly reproducible, and is the thing the
 * client has to survive: a request whose response head never begins. The server below produces that outright, by
 * closing one connection without answering, so the test states the behaviour rather than gambling on the timing
 * that provokes it.
 *
 * <h2>The paragraph above was true of the assertion and false of the fixture</h2>
 * This test then became a flake itself, and the nightly {@code flake-hunt} soak caught it on two consecutive
 * nights — failing run 5 of 12 and run 2 of 12, in a test nobody was hunting.
 *
 * <p>The cause was one missing header. {@link RudeServer} closed the connection after every answer while
 * advertising HTTP/1.1's default of keep-alive, so the client pooled a socket the server had already finished
 * with. Whether it noticed the FIN before reusing it is exactly the scheduling question this class says it does
 * not depend on: unloaded it always noticed, so the second request reached the server, was dropped, and the retry
 * became request three. Under load it sometimes did not, and then the stale socket's EOF consumed the client's
 * single retry <em>before the dropped request was ever sent</em> — two no-response events, one retry, and a
 * failure with the shape of the defect rather than the defect.
 *
 * <p>Measured rather than argued, by driving this scenario in a loop against the real client: <b>unloaded, 300 of
 * 300 passed either way</b> — which is why forty repetitions in isolation found nothing — and <b>under CPU
 * contention, 8 of 1200 failed without the header and 0 of 1200 with it.</b>
 *
 * <p>So the server now says {@code Connection: close}, which is merely the truth about what it is about to do.
 * The request count is deterministic again and the behaviour under test is untouched.
 *
 * <p>One observation left standing rather than acted on: a client whose single retry is spent on a stale pooled
 * connection has none left for a genuine transient. In production that is not the same trap, because there the
 * stale connection <em>is</em> the transient and one retry clears it; it took a fixture that manufactured two
 * consecutive faults to turn it into a failure. Changing the retry budget on the strength of a fixture artefact
 * would trade a real guarantee — {@link #aServerThatNeverAnswersStillFailsRatherThanRetryingForever} — for an
 * imagined one.
 */
class ClosedConnectionRetryTest {

    /**
     * A minimal HTTP/1.1 server that answers every request with a version except the ones it is told to drop,
     * which it closes without writing a byte, or after a part of the answer.
     *
     * <p>Hand-rolled rather than a Jetty handler because the fault is <em>below</em> what a servlet API can
     * express: "close the socket without producing a response" is not a response, and every server framework
     * exists to stop you doing it.
     */
    private static final class RudeServer implements AutoCloseable {

        private final ServerSocket socket;
        private final AtomicInteger served = new AtomicInteger();
        private final List<Integer> dropped = new CopyOnWriteArrayList<>();
        private final Thread accepting;
        private final String cutAnswer;
        /** The idempotency key of each request, or "none". */
        private final List<String> keys = new CopyOnWriteArrayList<>();

        RudeServer(int... dropRequestNumbers) throws IOException {
            this("", dropRequestNumbers);
        }

        /** Writes {@code cutAnswer} to the requests it drops, before it closes the connection. */
        RudeServer(String cutAnswer, int... dropRequestNumbers) throws IOException {
            this.cutAnswer = cutAnswer;
            for (int n : dropRequestNumbers) {
                dropped.add(n);
            }
            this.socket = new ServerSocket(0);
            this.accepting = new Thread(this::acceptLoop, "rude-server");
            this.accepting.setDaemon(true);
            this.accepting.start();
        }

        URI uri() {
            return URI.create("http://localhost:" + socket.getLocalPort());
        }

        /** How many requests reached the server, dropped ones included — a retry is visible here as one more. */
        int received() {
            return served.get();
        }

        private void acceptLoop() {
            while (!socket.isClosed()) {
                try (Socket connection = socket.accept()) {
                    // One request per connection, and the answer SAYS SO with `Connection: close`.
                    //
                    // It did not, and that omission was a flake this soak caught twice: the server closed after
                    // every answer while advertising HTTP/1.1's default of keep-alive, so the client pooled a
                    // connection the server had already finished with. Whether it noticed the FIN before reusing
                    // it is pure scheduling — unloaded it usually did, under a full reactor it sometimes did not
                    // — and when it did not, the stale socket produced an EOF that consumed the client's single
                    // retry before the deliberately-dropped request had even been sent. Two no-response events,
                    // one retry, and a test that failed for a reason it was not about.
                    //
                    // Which is precisely the nondeterminism the class javadoc says it replaced with an exact
                    // observable. The observable is exact; the fixture around it was not. Telling the truth about
                    // the close costs one header and makes the request count deterministic, and the behaviour
                    // under test — a response head that never begins is retried once — is untouched.
                    if (!readRequest(connection.getInputStream())) {
                        continue;
                    }
                    int n = served.incrementAndGet();
                    if (dropped.contains(n)) {
                        // the fault: close with no status line, no headers, nothing, or in the middle of the answer
                        connection.getOutputStream().write(cutAnswer.getBytes(StandardCharsets.UTF_8));
                        connection.getOutputStream().flush();
                        continue;
                    }
                    OutputStream out = connection.getOutputStream();
                    out.write(("HTTP/1.1 200 OK\r\nConnection: close\r\n"
                            + "Content-Type: application/json\r\nContent-Length: 16\r\n\r\n{\"version\":\"v1\"}")
                            .getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } catch (IOException closed) {
                    return; // the socket was closed by close(), or the client went away; either way we are done
                }
            }
        }

        /** Reads the request head and the body; false when the peer hung up first. */
        private boolean readRequest(InputStream in) throws IOException {
            StringBuilder head = new StringBuilder();
            int b;
            while (!head.toString().endsWith("\r\n\r\n") && (b = in.read()) >= 0) {
                head.append((char) b);
            }
            if (head.length() == 0) {
                return false;
            }
            keys.add(head.toString().lines().filter(line -> line.toLowerCase(java.util.Locale.ROOT).startsWith("x-idempotency-key:"))
                    .map(line -> line.substring(line.indexOf(':') + 1).trim()).findFirst().orElse("none"));
            if (head.toString().toLowerCase(java.util.Locale.ROOT).contains("transfer-encoding: chunked")) {
                // To the end: closing with something unread resets the connection, which is another fault.
                StringBuilder body = new StringBuilder();
                while (!body.toString().endsWith("\r\n0\r\n\r\n") && (b = in.read()) >= 0) {
                    body.append((char) b);
                }
                return true;
            }
            long length = contentLength(head.toString());
            for (long i = 0; i < length; i++) {
                if (in.read() < 0) {
                    break;
                }
            }
            return true;
        }

        private static long contentLength(String head) {
            for (String line : head.split("\r\n")) {
                if (line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) {
                    return Long.parseLong(line.substring(line.indexOf(':') + 1).trim());
                }
            }
            return 0;
        }

        @Override
        public void close() throws IOException {
            socket.close();
            accepting.interrupt();
        }
    }

    private static final LockToken TOKEN = new LockToken("p", "alice", 0L, 1L);

    /**
     * A {@code POST} whose connection dies before the response head succeeds on the retry.
     *
     * <p>A write, deliberately, and the only kind of write this retries: the response never began, so the server
     * did not answer, so nothing was done twice. The assertion on {@code received()} is what distinguishes an
     * actual retry from a client that quietly swallowed the failure — the request must have reached the server a
     * second time.
     */
    @Test
    void aRequestWhoseConnectionDiesBeforeAnyResponseIsSentAgain() throws Exception {
        try (RudeServer server = new RudeServer(2)) {
            RepositoryHttpClient client = new RepositoryHttpClient(server.uri(), HttpClient.newHttpClient());

            client.releaseLock("p", TOKEN); // request 1: answered
            try {
                client.releaseLock("p", TOKEN); // request 2: dropped, so this must become request 3
            } catch (RuntimeException surfaced) {
                // Caught and restated rather than left to propagate: the symptom is a transport error, and a
                // transport error is what this would look like whether the retry was absent or merely broken.
                throw new AssertionError(
                        "the client gave up on a request the server never answered. Nothing came back — no status "
                                + "line, no headers — so the request was not served and retrying it cannot repeat "
                                + "any effect. This is the shape of the pooled-connection race that failed one "
                                + "full-reactor run in twenty, and it reaches a caller as a lock or a commit that "
                                + "failed for no reason they can act on.", surfaced);
            }

            assertEquals(3, server.received(),
                    "the second call succeeded without reaching the server a second time, so it was not retried — "
                            + "something answered it that should not have");
        }
    }

    /**
     * The retry is once, not a loop: a server that never answers still fails, and fails reporting what happened.
     *
     * <p>Without this, "retry when nothing came back" is one edit away from an unbounded retry against a dead
     * endpoint — the failure mode where a client hangs instead of reporting, which is worse than the flake.
     */
    @Test
    void aServerThatNeverAnswersStillFailsRatherThanRetryingForever() throws Exception {
        try (RudeServer server = new RudeServer(1, 2, 3, 4, 5)) {
            RepositoryHttpClient client = new RepositoryHttpClient(server.uri(), HttpClient.newHttpClient());

            RuntimeException failure = org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,
                    () -> client.releaseLock("p", TOKEN));

            assertEquals(2, server.received(), "exactly one retry — one original attempt and one more");
            assertTrue(failure.getMessage().contains("retried once"),
                    "the failure must say a retry happened, or the same symptom now hides one extra round trip "
                            + "against a dead server: " + failure.getMessage());
        }
    }

    /** Every place at which an answer can end: in the status line, after it, in and after the headers, in the body. */
    private static final List<String> CUT_ANSWERS = List.of(
            "HTT",
            "HTTP/1.1 200 OK\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: 16\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: 16\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: 16\r\n\r\n{\"ver",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n10\r\n{\"ver");

    /**
     * An answer that breaks off means that the server had done what was asked, so a write is not sent again and its
     * caller is told. It was once: the JDK reports the end of the connection in the same way wherever it comes.
     */
    @Test
    void aWriteIsNotSentAgainWhenItsAnswerBreaksOff() throws Exception {
        for (String cut : CUT_ANSWERS) {
            try (RudeServer server = new RudeServer(cut, 1)) {
                RepositoryHttpClient client = new RepositoryHttpClient(server.uri(), HttpClient.newHttpClient());

                RuntimeException failure = org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,
                        () -> client.releaseLock("p", TOKEN), cut);

                assertEquals(1, server.received(), "sent again after: " + cut);
                assertTrue(failure.getMessage().contains("may have been carried out"), failure.getMessage());
            }
        }
    }

    /**
     * What does no harm when it is made twice is still sent again: a read, and a commit, which the server knows again by
     * its token: the caller's, or else one that the client makes for the call.
     */
    @Test
    void aReadAndACommitAreSentAgainWhenTheirAnswerBreaksOff() throws Exception {
        for (String cut : CUT_ANSWERS) {
            try (RudeServer server = new RudeServer(cut, 1)) {
                new RepositoryHttpClient(server.uri(), HttpClient.newHttpClient()).metamodelOf("p");
                assertEquals(2, server.received(), "a read after: " + cut);
            }
            for (boolean streamed : new boolean[] {false, true}) {
                for (CommitToken token : new CommitToken[] {null, CommitToken.create()}) {
                    try (RudeServer server = new RudeServer(cut, 1)) {
                        RepositoryHttpClient client = new RepositoryHttpClient(server.uri(), HttpClient.newHttpClient());
                        assertEquals(VersionId.of("v1"), commit(client, streamed, token));
                        assertEquals(2, server.received(), "a commit after: " + cut);
                        assertEquals(server.keys.get(0), server.keys.get(1), "the same commit");
                        assertNotEquals("none", server.keys.get(0));
                        if (token != null) {
                            assertEquals(token.value(), server.keys.get(0));
                        }

                        commit(client, streamed, null);
                        assertNotEquals(server.keys.get(0), server.keys.get(2), "another call is another commit");
                    }
                }
            }
        }
    }

    private static VersionId commit(RepositoryHttpClient client, boolean streamed, CommitToken token) {
        LogMessage log = new LogMessage("alice", Instant.ofEpochSecond(1_700), "edit");
        ChangePackage change = new ChangePackage(List.of(
                new AttributeOperation(ModelElementId.fromString("x"), "name", null, "new")), log);
        return streamed ? client.commitStream("p", "main", VersionId.of("v0"), change, log, token)
                : client.commit("p", "main", VersionId.of("v0"), change, log, token);
    }
}
