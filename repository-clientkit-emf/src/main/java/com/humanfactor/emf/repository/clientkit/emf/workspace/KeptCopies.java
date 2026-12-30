package com.humanfactor.emf.repository.clientkit.emf.workspace;

import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The copies of projects a client kept at its last clean close, in one directory, so that the next launch can
 * {@link EmfWorkspace#resume} from one instead of checking the whole project out again.
 *
 * <p>{@link EmfWorkspaceProject#keep} writes a copy and returns a {@link KeptCopy}; this is what keeps that
 * {@code KeptCopy} between sessions, and the order it does it in is the whole of its value. Sonoteca wrote it first
 * (its D-1020 and D-1022) and it is here so that every client resuming a large model need not write it again.
 * On a 628,146-element project over HTTP a resume took 4.7-5.6 s against a checkout's 12.2-13.2 s (Sonoteca D-1027).
 *
 * <h2>Two files for each branch of a project, and the record is what says a copy exists</h2>
 *
 * <p>{@code <projectId>.xmi} is the copy and {@code <projectId>.version} its record: the version on the first line
 * and the lineage on the second. A copy is only worth anything with its version, because a resume continues from
 * <em>that</em> version: paired with the wrong one, the changes since would be applied to a model that already
 * holds them, or the model would miss changes it never had. So:
 * <ul>
 *   <li>{@link #keep} deletes the record before it writes the copy, and writes the record, to a temporary file
 *       moved over atomically, only once the copy is in place. A close abandoned half-way, by a shutdown budget or
 *       by the machine, leaves a copy with no record, which is no copy at all.</li>
 *   <li>{@link #take} deletes the record as it reads it, so a copy is offered to one launch. A session that then
 *       ends without a clean close leaves nothing, and the next launch is a whole checkout. That costs one slow
 *       launch after a crash; it cannot cost a project.</li>
 * </ul>
 *
 * <p>Neither is the whole of the safety. {@code keep} on the handle refuses work it has not committed, and
 * {@code resume} checks the copy is of the project asked for, that the server names the same history at its
 * version, and takes a whole checkout with the reason when it cannot use it. A record with no second line, written
 * before lineages were kept, is offered without one, and {@code resume} does not resume from it.
 *
 * <p>The directory is derived state, like a search index: a client restoring its server from a backup can throw it
 * away, and a copy of a version the restored repository never had is one {@code resume} refuses anyway.
 */
public final class KeptCopies {

    /** Project ids become file names here, so only the characters an id is made of. */
    private static final Pattern A_FILE_NAME = Pattern.compile("[A-Za-z0-9._-]+");

    private final Path directory;

    private KeptCopies(Path directory) {
        this.directory = Objects.requireNonNull(directory, "directory");
    }

    /** The copies kept in {@code directory}, which need not exist yet. */
    public static KeptCopies in(Path directory) {
        return new KeptCopies(directory);
    }

    /** The directory the copies are kept in. */
    public Path directory() {
        return directory;
    }

    /**
     * The copy kept for {@code projectId} at the last clean close, if there is one; it is not offered again.
     *
     * @throws IllegalArgumentException for a project id that cannot be a file name
     * @throws UncheckedIOException when the record exists and cannot be read or removed
     */
    public Optional<KeptCopy> take(String projectId) {
        return take(projectId, Branch.DEFAULT);
    }

    /** {@link #take(String)} of the copy kept on {@code branch}; each branch has its own. */
    public Optional<KeptCopy> take(String projectId, String branch) {
        Path record = record(projectId, branch);
        if (!Files.isRegularFile(record)) {
            return Optional.empty();
        }
        try {
            List<String> lines = Files.readAllLines(record, StandardCharsets.UTF_8);
            Files.delete(record);
            String version = lines.isEmpty() ? "" : lines.get(0).strip();
            if (version.isEmpty()) {
                return Optional.empty();
            }
            // No second line is a record from before lineages were kept: a copy resume will not use.
            String lineage = lines.size() > 1 && !lines.get(1).isBlank() ? lines.get(1).strip() : null;
            return Optional.of(new KeptCopy(projectId, VersionId.of(version), copy(projectId, branch), lineage, branch));
        } catch (IOException unreadable) {
            throw new UncheckedIOException("Could not read the copy kept for " + projectId, unreadable);
        }
    }

    /**
     * Keeps a copy of {@code handle} for the next launch.
     *
     * @return why nothing was kept, or empty when a copy was. A close calls this on its way out, so a reason is
     *     returned rather than thrown: a close that could not keep a copy has still closed.
     * @throws IllegalArgumentException for a project id that cannot be a file name
     */
    public Optional<String> keep(EmfWorkspaceProject handle) {
        String projectId = handle.projectId();
        if (handle.dirty()) {
            return Optional.of("it has work that was never committed");
        }
        Path record = record(projectId, handle.branch());
        try {
            Files.createDirectories(directory);
            Files.deleteIfExists(record);
            KeptCopy kept = handle.keep(copy(projectId, handle.branch()));
            Path partial = record.resolveSibling(record.getFileName() + ".part");
            Files.writeString(partial, kept.version().value() + "\n"
                    + (kept.lineage() == null ? "" : kept.lineage()) + "\n", StandardCharsets.UTF_8);
            Files.move(partial, record, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return Optional.empty();
        } catch (IOException | UncheckedIOException failed) {
            return Optional.of("the copy could not be written: " + failed.getMessage());
        }
    }

    private Path copy(String projectId, String branch) {
        return directory.resolve(checked(projectId) + suffix(branch) + ".xmi");
    }

    private Path record(String projectId, String branch) {
        return directory.resolve(checked(projectId) + suffix(branch) + ".version");
    }

    /**
     * {@code @} and the branch, or nothing for the default one, whose copies keep the names they always had. {@code @}
     * is in no project id. A branch may be named in any characters, and two may differ only in case, which some file
     * systems ignore: whatever is not a small letter, a digit or a hyphen is written as its code.
     */
    private static String suffix(String branch) {
        if (branch.equals(Branch.DEFAULT)) {
            return "";
        }
        StringBuilder name = new StringBuilder("@");
        for (char c : branch.toCharArray()) {
            if (c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-') {
                name.append(c);
            } else {
                name.append('%').append(String.format("%04x", (int) c));
            }
        }
        return name.toString();
    }

    private static String checked(String projectId) {
        if (!A_FILE_NAME.matcher(projectId).matches()) {
            throw new IllegalArgumentException(
                    "A project id that is not a file name cannot have a kept copy: " + projectId);
        }
        return projectId;
    }
}
