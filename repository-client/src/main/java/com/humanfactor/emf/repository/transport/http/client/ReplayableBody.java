package com.humanfactor.emf.repository.transport.http.client;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.function.Supplier;

/**
 * Lets a request whose body comes from a stream be sent a second time.
 *
 * <p>A stream can be read once. When the server answers 401 because the session has expired, the client signs in and
 * sends the request again, and by then some or all of the caller's stream has been read. Handing over the same stream
 * again would upload what is left of it, which is a <em>different</em> blob that the server stores without complaint.
 *
 * <p>So what is read is kept, up to {@value #IN_MEMORY} bytes in memory and beyond that in a temporary file, and a
 * second attempt reads that first and then goes on with the caller's stream. Each {@link #get()} takes the content
 * away from the attempt before it, because the HTTP client may still be reading for that one on another thread.
 */
final class ReplayableBody implements Supplier<InputStream>, AutoCloseable {

    /** How much is kept in memory before a temporary file is used. */
    static final int IN_MEMORY = 1 << 20;

    private final InputStream source;
    private ByteArrayOutputStream head = new ByteArrayOutputStream();
    private Path file;
    private OutputStream fileOut;
    private Attempt current;
    private boolean closed;

    ReplayableBody(InputStream source) {
        this.source = source;
    }

    /**
     * Reads ahead, before the first attempt.
     *
     * @return whether the content has {@value #IN_MEMORY} bytes or more
     */
    synchronized boolean fillsMemory() throws IOException {
        head.write(source.readNBytes(IN_MEMORY));
        return head.size() >= IN_MEMORY;
    }

    /** @return the whole content, from its beginning */
    @Override
    public synchronized InputStream get() {
        try {
            if (closed) {
                throw new IOException("the upload has ended");
            }
            if (current != null) {
                current.closeReplay();
            }
            current = new Attempt(replay());
            return current;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot send the content again", e);
        }
    }

    private InputStream replay() throws IOException {
        if (file == null) {
            return new ByteArrayInputStream(head.toByteArray());
        }
        fileOut.flush();
        return Files.newInputStream(file);
    }

    private void keep(byte[] bytes, int offset, int length) throws IOException {
        if (file == null && head.size() + length > IN_MEMORY) {
            file = Files.createTempFile("vellum-upload", ".tmp");
            fileOut = Files.newOutputStream(file, StandardOpenOption.WRITE);
            head.writeTo(fileOut);
            head = null;
        }
        (file == null ? head : fileOut).write(bytes, offset, length);
    }

    /** Forgets what was kept. Leaves the caller's stream open, as it always was. */
    @Override
    public synchronized void close() {
        closed = true;
        head = null;
        try {
            if (current != null) {
                current.closeReplay();
            }
            if (fileOut != null) {
                fileOut.close();
            }
            if (file != null) {
                Files.deleteIfExists(file);
            }
        } catch (IOException leftBehind) {
            // the upload has its result already; a file in the temporary folder does not change it
        }
    }

    /** What one attempt reads. */
    private final class Attempt extends InputStream {
        private final InputStream replay;
        private boolean replayed;

        Attempt(InputStream replay) {
            this.replay = replay;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            synchronized (ReplayableBody.this) {
                if (closed || current != this) {
                    throw new IOException("the content is being sent again");
                }
                if (!replayed) {
                    int n = replay.read(bytes, offset, length);
                    if (n >= 0) {
                        return n;
                    }
                    replayed = true;
                }
                int n = source.read(bytes, offset, length);
                if (n > 0) {
                    keep(bytes, offset, n);
                }
                return n;
            }
        }

        void closeReplay() throws IOException {
            replay.close();
        }
    }
}
