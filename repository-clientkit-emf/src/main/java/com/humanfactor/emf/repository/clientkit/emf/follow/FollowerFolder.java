package com.humanfactor.emf.repository.clientkit.emf.follow;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.Writer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Properties;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * The folder one {@link EmfFollower} keeps its model in, locked for as long as it is open.
 *
 * <p>A record names the two files that belong to it and their digests, and is moved into place after them. So whatever
 * moment a process dies at, the folder holds the previous model or the new one, and a file that was damaged since is
 * noticed. The files are derived state: a folder that cannot be read back costs one checkout.
 */
final class FollowerFolder implements AutoCloseable {

    private static final String RECORD = "follower.properties";
    private static final String MODEL = "model-";
    private static final String FILES = "files-";

    /** Writes or reads one file. */
    @FunctionalInterface
    interface Writing {
        void to(OutputStream out) throws IOException;
    }

    /** What the record says, and where its files are. */
    record Kept(Properties record, Path model, Path files) {
    }

    private final Path folder;
    private final FileChannel channel;
    private final FileLock lock;

    private FollowerFolder(Path folder, FileChannel channel, FileLock lock) {
        this.folder = folder;
        this.channel = channel;
        this.lock = lock;
    }

    static FollowerFolder open(Path folder) {
        FileChannel channel = null;
        try {
            Files.createDirectories(folder);
            channel = FileChannel.open(folder.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            FileLock lock = channel.tryLock();
            if (lock == null) {
                throw new OverlappingFileLockException();
            }
            return new FollowerFolder(folder, channel, lock);
        } catch (OverlappingFileLockException held) {
            closeQuietly(channel);
            throw new FollowerFolderException("another follower uses the folder " + folder, held);
        } catch (IOException unusable) {
            closeQuietly(channel);
            throw new FollowerFolderException("the folder " + folder + " cannot be used: " + unusable, unusable);
        }
    }

    /** What was kept, or null if there is nothing that can be trusted. */
    Kept read() {
        Properties record = new Properties();
        try (Reader in = Files.newBufferedReader(folder.resolve(RECORD), StandardCharsets.UTF_8)) {
            record.load(in);
            Path model = checked(record, MODEL);
            Path files = checked(record, FILES);
            return model == null || files == null ? null : new Kept(record, model, files);
        } catch (IOException | IllegalArgumentException unreadable) {
            return null;
        }
    }

    private Path checked(Properties record, String kind) throws IOException {
        String digest = record.getProperty(kind + "digest");
        String name = record.getProperty(kind + "file");
        if (digest == null || name == null || !name.matches("[A-Za-z0-9.-]+")) {
            return null;
        }
        Path file = folder.resolve(name);
        MessageDigest sha = sha256();
        try (InputStream in = new DigestInputStream(new BufferedInputStream(Files.newInputStream(file)), sha)) {
            in.transferTo(OutputStream.nullOutputStream());
        }
        return digest.equals(HexFormat.of().formatHex(sha.digest())) ? file : null;
    }

    void write(Properties record, Writing model, Writing files) throws IOException {
        // A name of its own each time: the record in place still names the files before.
        String suffix = UUID.randomUUID().toString();
        write(record, MODEL, suffix, model);
        write(record, FILES, suffix, files);
        Path partial = folder.resolve(RECORD + ".part");
        try (Writer out = Files.newBufferedWriter(partial, StandardCharsets.UTF_8)) {
            record.store(out, null);
        }
        Files.move(partial, folder.resolve(RECORD), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        try (Stream<Path> all = Files.list(folder)) {
            for (Path file : (Iterable<Path>) all::iterator) {
                String name = file.getFileName().toString();
                if ((name.startsWith(MODEL) || name.startsWith(FILES)) && !name.endsWith(suffix)) {
                    Files.deleteIfExists(file);
                }
            }
        }
    }

    private void write(Properties record, String kind, String suffix, Writing content) throws IOException {
        String name = kind + suffix;
        MessageDigest sha = sha256();
        try (OutputStream out = new DigestOutputStream(
                new BufferedOutputStream(Files.newOutputStream(folder.resolve(name))), sha)) {
            content.to(out);
        }
        record.setProperty(kind + "file", name);
        record.setProperty(kind + "digest", HexFormat.of().formatHex(sha.digest()));
    }

    @Override
    public void close() {
        try {
            lock.release();
        } catch (IOException ignored) {
            // closing the channel releases it too
        }
        closeQuietly(channel);
    }

    private static void closeQuietly(FileChannel channel) {
        if (channel != null) {
            try {
                channel.close();
            } catch (IOException ignored) {
                // nothing is lost: the channel only carries the lock
            }
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException absent) {
            throw new IllegalStateException("every Java runtime has SHA-256", absent);
        }
    }
}
