package com.humanfactor.emf.repository.client;

import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.version.VersionId;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

/**
 * Default filesystem {@link PendingLog}: an append-only, crash-consistent {@link DurablePendingLog}
 * ({@code pending.log}) plus a text {@link Header} sidecar ({@code header}), both under one directory (spec §14.2).
 * This is the sole place the pending-log seam touches {@code java.nio.file} — a browser store implements
 * {@link PendingLog} over IndexedDB/OPFS instead (ADR 0015 phase 2).
 */
@com.humanfactor.emf.repository.GwtIncompatible // filesystem impl — stripped from the browser transpile
final class FilePendingLog implements PendingLog {

    private static final String LOG = "pending.log";
    private static final String HEADER = "header";

    private static final String REWRITE = "pending.log.rewriting";

    private final Path dir;
    private final boolean syncEachRecord;
    private DurablePendingLog log; // replaced by rewrite(), which swaps the file underneath it

    /** Opens (creating the directory and log file if absent) the durable log under {@code dir} with the fsync policy. */
    FilePendingLog(Path dir, boolean syncEachRecord) {
        try {
            Files.createDirectories(dir);
            this.dir = dir;
            this.syncEachRecord = syncEachRecord;
            this.log = new DurablePendingLog(dir.resolve(LOG), syncEachRecord);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot open pending log at " + dir, e);
        }
    }

    /**
     * Replaces the log by writing a complete replacement beside it and renaming it into place.
     *
     * <h2>Why the rename, and what it does and does not buy</h2>
     * The batch is written to {@code pending.log.rewriting} and fsynced <em>before</em> anything replaces the live
     * log, so at every instant the directory holds one intact log: the old one until the rename, the new one
     * after. {@code ATOMIC_MOVE} is what makes the changeover indivisible, and it is the reason the temp file is a
     * sibling — an atomic move is only guaranteed within a filesystem.
     *
     * <p>What it does not buy is a durable <em>directory entry</em>: POSIX wants the containing directory fsynced
     * after a rename, and the JDK exposes no portable way to do that. So a power loss in the instant after the
     * rename can still, on some filesystems, come back to the old log. That is the honest residual, and it is a
     * different failure from the one this replaces: coming back to the previous batch loses at most the reshape
     * (a canonization, an undo, a trim), where truncate-then-rebuild lost the entire batch. Recovery from the
     * previous contents is always sound — the operations are all still there — which is why this ordering is the
     * safe one.
     *
     * <p>A leftover {@code pending.log.rewriting} means power was lost before the rename. It is deleted rather
     * than consulted: it is by definition the copy that never became authoritative, and recovery reads only
     * {@code pending.log}, which in that case is still the previous intact batch.
     */
    @Override public void rewrite(List<AbstractOperation> operations) {
        Path replacement = dir.resolve(REWRITE);
        try {
            Files.deleteIfExists(replacement); // a leftover from an earlier interrupted rewrite; never authoritative
            DurablePendingLog staged = new DurablePendingLog(replacement, false);
            try {
                for (AbstractOperation operation : operations) {
                    staged.append(operation);
                }
                staged.flushAlways(); // fsync the whole replacement BEFORE it can replace anything
            } finally {
                staged.close();
            }
            swapIn(replacement, "rewrite");
        } catch (IOException e) {
            throw new UncheckedIOException("cannot rewrite pending log at " + dir, e);
        }
    }

    /**
     * The atomic changeover both {@link #rewrite} and {@link #rebase} end with: release this log's own handle,
     * <b>check that nobody else still holds the outgoing file</b>, rename the staged replacement over it, reopen.
     *
     * <h2>The check, and why it is here rather than in a test</h2>
     * Renaming over a file another handle holds is refused on Windows and free on POSIX, and the POSIX success is
     * the damaging one: the outgoing file is unlinked with the other holder's descriptor still on it, so that
     * holder appends into a file nothing will read again and reads back the batch from before the swap. The class
     * has been diagnosed three times and each round found only the holders that happened to be followed by a
     * rename — which is the argument for asserting at the rename, where every holder is followed by one.
     *
     * <p>{@code NoLeakedPendingLogHandles} cannot cover this: it is an end-of-test rule and the overlap that
     * actually failed was transient, both spaces open across one commit and neither open at the end. This check
     * sees exactly that window, and it sees it in the field rather than only under JUnit.
     *
     * <p>The order matters. This log's own handle is released <em>first</em>, so whatever the registry still holds
     * afterwards belongs to somebody else by construction and the check needs no notion of ownership.
     */
    private void swapIn(Path replacement, String operation) throws IOException {
        Path live = dir.resolve(LOG);
        log.close(); // release the handle on the outgoing file so the rename can take effect for readers
        try {
            OpenPendingLogs.assertNotHeldElsewhere(live, operation);
        } catch (PendingLogHeldElsewhereException held) {
            // Put this log back as it was found. The handle was released a line ago only to make the rename
            // possible, and the rename is not happening; a space left holding a closed channel would fail its next
            // append with a ClosedChannelException naming nothing, burying the diagnosis this exception carries.
            // The staged replacement stays on disk and the next rewrite deletes it, which is what it already does
            // for one left by an interrupted rewrite.
            log = new DurablePendingLog(live, syncEachRecord);
            throw held;
        }
        Files.move(replacement, live, StandardCopyOption.ATOMIC_MOVE);
        log = new DurablePendingLog(live, syncEachRecord);
    }

    @Override public void append(AbstractOperation operation) {
        log.append(operation);
    }

    @Override public void flush() {
        log.flush();
    }

    @Override public List<AbstractOperation> readAll() {
        return log.readAll();
    }

    @Override public void clear() {
        log.clear();
    }

    /**
     * Replaces the batch and the base version together, atomically — the rebase seam (offline-client spec §8.6).
     *
     * <h2>Why one rename can do what two writes cannot</h2>
     * A rebase changes the pending batch and the base version it is expressed against, and those live in two
     * files. Neither order of two writes is safe: leave the batch new and the base old and the client resumes
     * believing a rebased batch belongs at the pre-merge base — measured to put a duplicated operation into
     * permanent history (open finding&nbsp;#5); leave the base new and the batch old and it commits pre-merge
     * operations onto head without ever merging, which is worse. So the base version is written <em>inside</em>
     * the file the {@code ATOMIC_MOVE} swaps, as a stamp ahead of the records, and the pair changes in one
     * instant.
     *
     * <p>The header sidecar is written afterwards and is deliberately <b>not</b> part of the atomic step. A power
     * loss between the rename and that write leaves a log carrying the merged batch stamped with the new base and
     * a sidecar still naming the old one — and {@link #readHeader} prefers the stamp precisely so that state
     * recovers correctly.
     *
     * <p><b>Once the sidecar has caught up, the stamp is retired here</b> — one four-byte write — rather than at the
     * next header write, as it was until 2026-12-08. Left live, a stamp outlived its window by however long the user
     * went without a header write, and "live" stopped meaning "a rebase was cut short": a stamp damaged a week later
     * looked exactly like one damaged in the window. Retired here, a live stamp means the crash came between the
     * rename and this line, which is the one fact recovery needs in order to repair a damaged one from the staged
     * base snapshot ({@code FilesystemWorkspaceStore.open}).
     */
    @Override public void rebase(List<AbstractOperation> operations, String projectId, VersionId baseVersion,
                                 String commitToken) {
        rebase(operations, projectId, baseVersion, commitToken, null);
    }

    /** As above, the merged version in the same stamp and so in the same instant. */
    @Override public void rebase(List<AbstractOperation> operations, String projectId, VersionId baseVersion,
                                 String commitToken, VersionId mergedFrom) {
        Path replacement = dir.resolve(REWRITE);
        try {
            Files.deleteIfExists(replacement); // a leftover from an earlier interrupted rewrite; never authoritative
            DurablePendingLog staged = new DurablePendingLog(replacement, false);
            try {
                // The pairing: this batch belongs to this base AND to this token, all three swapped at once.
                staged.writeStamp(baseVersion.value(), tokenAndMerge(commitToken, mergedFrom));
                for (AbstractOperation operation : operations) {
                    staged.append(operation);
                }
                staged.flushAlways();
            } finally {
                staged.close();
            }
            swapIn(replacement, "rebase");
            Header.write(dir.resolve(HEADER), projectId, baseVersion, commitToken, mergedFrom);
            log.clearStamp(); // the sidecar says the same now; see above
        } catch (IOException e) {
            throw new UncheckedIOException("cannot rebase pending log at " + dir, e);
        }
    }

    /** What a stamp says after the base: the token, and on a line of its own the version merged, when there is one. */
    private static String tokenAndMerge(String commitToken, VersionId mergedFrom) {
        return mergedFrom == null ? commitToken : (commitToken == null ? "" : commitToken) + "\n" + mergedFrom.value();
    }

    @Override public void writeHeader(String projectId, VersionId baseVersion, String commitToken) {
        writeHeader(projectId, baseVersion, commitToken, null);
    }

    @Override public void writeHeader(String projectId, VersionId baseVersion, String commitToken,
                                      VersionId mergedFrom) {
        try {
            // Retire any stamp first: from here the sidecar is the newer of the two, and a stamp left in place
            // would answer a later recovery with the base some earlier rebase swapped in.
            log.clearStamp();
            Header.write(dir.resolve(HEADER), projectId, baseVersion, commitToken, mergedFrom);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write header at " + dir, e);
        }
    }

    /**
     * The persisted header, with the log's stamp preferred over the sidecar's base version when one is live.
     *
     * <p>That preference is the whole point of the stamp: it exists only in the window between a rebase's atomic
     * rename and its sidecar write, and in that window it is the newer of the two. Outside it, {@link #writeHeader}
     * has retired the stamp and this reads the sidecar exactly as it always did.
     */
    @Override public PendingLogHeader readHeader() {
        try {
            Header header = Header.read(dir.resolve(HEADER));
            String stamped = log.stamp();
            if (stamped == null) {
                return new PendingLogHeader(header.projectId, header.baseVersion, header.commitToken, header.mergedFrom);
            }
            // A stamp outranks the sidecar, because it is written inside the file whose rename is the atomic
            // instant: if both exist, the stamp is the newer of the two. writeHeader retires the stamp first
            // precisely so the sidecar can take over afterwards.
            int split = stamped.indexOf('\n');
            if (split < 0) {
                return new PendingLogHeader(header.projectId, VersionId.of(stamped), header.commitToken);
            }
            String token = stamped.substring(split + 1);
            VersionId mergedFrom = null;
            int merge = token.indexOf('\n');
            if (merge >= 0) {
                mergedFrom = VersionId.of(token.substring(merge + 1));
                token = token.substring(0, merge);
            }
            return new PendingLogHeader(header.projectId, VersionId.of(stamped.substring(0, split)),
                    token.isEmpty() ? null : token, mergedFrom);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read header at " + dir, e);
        }
    }

    @Override public void close() {
        try {
            log.close();
        } catch (IOException ignored) {
            // best-effort: nothing a caller can do, and the descriptor is reclaimed at process exit
        }
    }
}
