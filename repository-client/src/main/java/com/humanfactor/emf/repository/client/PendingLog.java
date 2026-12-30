package com.humanfactor.emf.repository.client;

import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.version.VersionId;

import java.util.List;

/**
 * SPI — the durable pending-op log behind {@link ProjectSpace} (spec §14.2/§14.3): the crash-recoverable record of a
 * project space's uncommitted operations plus its small header (identity, base version, in-flight commit token). The
 * two are co-persisted at one location and always written together, so they are one seam.
 *
 * <p>{@link FilePendingLog} is the default filesystem implementation (an append-only {@code pending.log} plus a text
 * {@code header} sidecar). A browser supplies an IndexedDB/OPFS implementation and hands it to
 * {@link ProjectSpace#enableDurability(PendingLog)} / {@link ProjectSpace#recover(PendingLog, com.humanfactor.emf.repository.model.Project)}.
 * Keeping this seam free of any filesystem type is what lets the offline-first engine transpile to the browser
 * (ADR 0015 phase 2) — the same reason the {@code WorkspaceStore} key became an opaque string in phase 2.1.
 *
 * <p>Durability contract: {@link #append} makes an operation durable across a process restart before it returns; an
 * fsync/flush policy (per-record vs group-commit) is the implementation's concern and is surfaced only through
 * {@link #flush}. {@link #readAll} must drop a torn trailing record (a partial write from a crash), never half-apply it.
 */
public interface PendingLog {

    /** Appends one operation, making it durable across a restart (fsync policy is the implementation's concern). */
    void append(AbstractOperation operation);

    /** Group-commit sync point: forces any not-yet-fsynced appends to stable storage (a no-op under per-record sync). */
    void flush();

    /** Reads back every intact operation in order; a torn trailing record is discarded, never half-applied. */
    List<AbstractOperation> readAll();

    /** Empties the log — after a confirmed commit, or when rewriting a canonized pending batch. */
    void clear();

    /**
     * Replaces the whole log with {@code operations}, durably, <b>without an intermediate state that loses them</b>.
     *
     * <h2>Why this is a seam operation and not two calls</h2>
     * {@link ProjectSpace} reshapes its pending batch in three ordinary places — canonizing before a commit,
     * popping an undone entry, trimming a confirmed prefix — and each has to make the log match the new batch. Done
     * as {@link #clear} followed by {@link #append}, there is a window in which the log is durably <em>empty</em>
     * while the operations exist only in memory. Measured rather than argued: a simulated power loss immediately
     * after the truncate recovered <b>zero</b> operations from a three-edit batch, on all three paths
     * ({@code PowerLossDuringRewriteTest}). For an offline-first client that batch is the user's only copy, and on
     * the trim path it is specifically the part the server has not accepted.
     *
     * <p>So the reshape is one operation on this seam, and an implementation whose store can swap atomically is
     * expected to do so. The contract is <em>all or nothing</em>: after a crash at any instant, {@link #readAll}
     * returns either the previous contents or {@code operations}, never a prefix of either and never nothing.
     *
     * <h2>The default is honest, not safe</h2>
     * It does the old thing — clear, append each, flush — because a store that cannot swap has nothing better
     * available, and pretending otherwise would be worse than saying so. It carries the window described above.
     * {@link FilePendingLog} overrides it, and so does the browser's OPFS-backed log ({@code BridgedPendingLog}),
     * onto the JS store's {@code replace} — two slot files and a checksummed generation, added 2026-12-08.
     */
    default void rewrite(List<AbstractOperation> operations) {
        clear();
        for (AbstractOperation operation : operations) {
            append(operation);
        }
        flush();
    }

    /**
     * Replaces the whole batch <b>and</b> the base version it is expressed against, as one durable step.
     *
     * <h2>Why these two are one operation and not two</h2>
     * A rebase re-expresses the pending batch against a new head, so the batch and the base version stop being
     * independent: a batch the merger re-recorded against head is meaningless paired with the base the client was
     * on before. Written as {@link #rewrite} then {@link #writeHeader}, a power loss lands between them and
     * produces exactly that pairing — and it is not a theoretical state. Measured: the client resumes believing a
     * rebased batch belongs at the old base, its commit is refused for a stale base, and the history that results no
     * longer inverts to base — measured as harness finding&nbsp;#5, where seven soak seeds in thirty failed and
     * went to zero once this became one step. (The chain from the stale base to the broken history runs through a
     * duplicated operation; how the duplicate breaks reversal was inferred and, checked directly, the inference
     * did not hold, so the finding records the pairing and the fix rather than a story about the middle.) Reversing the two writes is worse
     * still — the client then commits pre-merge operations onto head without ever merging.
     *
     * <p>So the reshape is one operation on this seam, and an implementation whose store can swap both atomically
     * is expected to do so. The contract is <em>all or nothing</em>: after a crash at any instant, the batch and
     * the base version {@link #readHeader} reports are the pair that were written together, never one of each.
     *
     * <h2>The default is honest, not safe</h2>
     * It does the two writes in the order that fails less badly, because a store with only one atomic unit has
     * nothing better available and pretending otherwise would be worse than saying so. {@link FilePendingLog}
     * overrides it, by writing the base version inside the file its rename swaps; the browser's OPFS-backed log
     * ({@code BridgedPendingLog}) overrides it the same way, with the header inside the slot the JS store swaps.
     */
    default void rebase(List<AbstractOperation> operations, String projectId, VersionId baseVersion,
                        String commitToken) {
        rewrite(operations);
        writeHeader(projectId, baseVersion, commitToken);
    }

    /** Persists the header: the space's {@code projectId}, its base version, and the in-flight commit token (may be null). */
    void writeHeader(String projectId, VersionId baseVersion, String commitToken);

    /**
     * {@link #rebase(List, String, VersionId, String)}, recording also the version of another branch that the batch
     * merges ({@link PendingLogHeader#mergedFrom}), in the same step: a batch that holds a merge no commit names would be
     * merged a second time later, and a name without its batch would leave the merge out for good.
     *
     * <p>The default refuses a merge it cannot record, rather than forgetting it.
     *
     * @throws UnsupportedOperationException if {@code mergedFrom} is not null and this log cannot record it
     */
    default void rebase(List<AbstractOperation> operations, String projectId, VersionId baseVersion,
                        String commitToken, VersionId mergedFrom) {
        if (mergedFrom != null) {
            throw new UnsupportedOperationException("this pending log cannot record a merge that is not committed yet");
        }
        rebase(operations, projectId, baseVersion, commitToken);
    }

    /** {@link #writeHeader(String, VersionId, String)} with the merge the batch holds; null for none. Refuses as above. */
    default void writeHeader(String projectId, VersionId baseVersion, String commitToken, VersionId mergedFrom) {
        if (mergedFrom != null) {
            throw new UnsupportedOperationException("this pending log cannot record a merge that is not committed yet");
        }
        writeHeader(projectId, baseVersion, commitToken);
    }

    /** Reads the persisted header (identity, base version, commit token) for a recovering space. */
    PendingLogHeader readHeader();

    /**
     * The desktop log kept in {@code dir} — {@code pending.log} and its {@code header} sidecar, fsynced per record.
     * The filesystem workspace store opens one through this to reconcile it with the base snapshot before recovery.
     * Host-only, like the store it opens.
     */
    @com.humanfactor.emf.repository.GwtIncompatible
    static PendingLog inDirectory(java.nio.file.Path dir) {
        return new FilePendingLog(dir, true);
    }

    /** Releases the log's resources (e.g. closes the file handle). Best-effort; idempotent for callers. */
    void close();
}
