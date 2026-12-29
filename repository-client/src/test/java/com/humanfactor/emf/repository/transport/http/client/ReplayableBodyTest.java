package com.humanfactor.emf.repository.transport.http.client;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Each attempt to send a body starts at its beginning, however far the one before it came. */
class ReplayableBodyTest {

    private static final int LIMIT = ReplayableBody.IN_MEMORY;

    @Test
    void everyAttemptReadsAllOfIt() throws IOException {
        Set<String> before = files();
        for (int size : new int[] {0, 1, LIMIT, LIMIT + 1, 3 * LIMIT}) {
            for (int readFirst : new int[] {0, 1, LIMIT / 2, LIMIT, LIMIT + 1, 2 * LIMIT, 4 * LIMIT}) {
                byte[] content = new byte[size];
                new Random(size).nextBytes(content);
                try (ReplayableBody body = new ReplayableBody(new ByteArrayInputStream(content))) {
                    body.get().readNBytes(readFirst);
                    // the second one ends while it repeats, or later
                    body.get().readNBytes(readFirst / 2 + 1);
                    assertArrayEquals(content, body.get().readAllBytes(), size + " bytes, " + readFirst + " read before");
                    assertArrayEquals(content, body.get().readAllBytes(), size + " bytes, all read before");
                }
            }
        }
        assertEquals(before, files(), "no temporary file is left behind");
    }

    @Test
    void anAttemptThatWasReplacedTakesNothingFromTheNextOne() throws IOException {
        byte[] content = {1, 2, 3, 4};
        try (ReplayableBody body = new ReplayableBody(new ByteArrayInputStream(content))) {
            InputStream first = body.get();
            assertEquals(1, first.read());
            InputStream second = body.get();
            assertThrows(IOException.class, first::read);
            assertArrayEquals(content, second.readAllBytes());
        }
    }

    @Test
    void afterTheUploadNothingCanBeRead() throws IOException {
        ReplayableBody body = new ReplayableBody(new ByteArrayInputStream(new byte[] {1, 2}));
        InputStream attempt = body.get();
        body.close();
        assertThrows(IOException.class, attempt::read);
        assertThrows(UncheckedIOException.class, body::get);
    }

    private static Set<String> files() throws IOException {
        Set<String> names = new TreeSet<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(
                Path.of(System.getProperty("java.io.tmpdir")), "vellum-upload*")) {
            files.forEach(file -> names.add(file.getFileName().toString()));
        }
        return names;
    }
}
