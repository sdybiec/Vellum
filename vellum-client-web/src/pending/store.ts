import { concatBytes, decodeAll, encodeRecord } from "./records.js";

/**
 * The persisted header of a pending-op log — the browser mirror of the Java `PendingLogHeader`: a recovering project
 * space's identity, base version, and in-flight commit token (spec §14.2/§14.3). Stored alongside the op log and
 * written with it.
 */
export interface PendingLogHeader {
  projectId: string;
  /** The committed base version's value, or null if never shared/checked out. */
  baseVersion: string | null;
  /** The in-flight commit token's value, or null when none is pending. */
  commitToken: string | null;
  /**
   * The version of another branch whose changes are among the pending operations and which the next commit names as its
   * second parent; absent when no merge waits to be committed. Written with the operations, because either without the
   * other would merge the same changes twice or lose them.
   */
  mergedFrom?: string;
}

/**
 * The browser realization of the Java `PendingLog` seam (ADR 0015 phase 2), at the **byte** level: the durable,
 * crash-recoverable store for a project space's pending operations plus its header. The transpiled offline engine's
 * `PendingLog` adapter serializes each operation (via `WireCodec`) and drives this store; the store persists opaque
 * records and never interprets them.
 *
 * <p>The contract is **synchronous** — `append` must make a record durable before it returns — which is why the real
 * backing is an OPFS synchronous access handle ({@link OpfsPendingLogStore}), the browser's `FileChannel` equivalent,
 * available inside a Web Worker. IndexedDB is async-only and cannot honor this contract, so it backs the coarser,
 * async `WorkspaceStore` (snapshots/registry) instead, not this log. {@link MemoryPendingLogStore} is the in-memory
 * implementation for tests and non-persistent hosts.
 */
export interface PendingLogStore {
  /** Frames and appends one operation's bytes, durable before returning (flush policy is the implementation's). */
  append(record: Uint8Array): void;
  /** Group-commit sync point: forces not-yet-flushed appends to stable storage (a no-op where every append syncs). */
  flush(): void;
  /** Reads back every intact operation record in order; a torn trailing record is discarded. */
  readAll(): Uint8Array[];
  /** Empties the log, keeping the header — the same all-or-nothing step as {@link replace} with no records. */
  clear(): void;
  /** Persists the header (identity, base version, commit token), all or nothing. */
  writeHeader(header: PendingLogHeader): void;
  /**
   * Installs `records` and `header` as the whole log, **all or nothing**: after a crash at any instant, {@link readAll}
   * and {@link readHeader} return either what they returned before or exactly these — never a prefix, never an empty
   * log in between, and never these records under the previous header.
   *
   * <p>This is the operation every reshape of the pending batch is made of — a merge rebasing it onto a new head, a
   * revert emptying it, a commit trimming it — and the reason it is one call rather than {@link clear}, a run of
   * {@link append}s and {@link writeHeader}: done as separate writes, the log is durably empty while the batch exists
   * only in memory, and the batch and its base version can be paired wrongly. For an offline user that batch is the
   * only copy. The desktop `PendingLog.rebase` states the same contract.
   */
  replace(records: Uint8Array[], header: PendingLogHeader | null): void;
  /** Reads the persisted header, or null if none has been written. */
  readHeader(): PendingLogHeader | null;
  /** Releases the store's resources. Idempotent for callers. */
  close(): void;
}

/**
 * In-memory {@link PendingLogStore} — no persistence. Exercises the exact record framing ({@link encodeRecord} /
 * {@link decodeAll}) a persistent backend does, so the log semantics (append order, torn-tail drop, clear, header
 * round-trip) are covered without a filesystem. Used in tests and as a fallback where OPFS is unavailable.
 */
export class MemoryPendingLogStore implements PendingLogStore {
  private buffer: Uint8Array = new Uint8Array(0);
  private header: PendingLogHeader | null = null;
  private open = true;

  append(record: Uint8Array): void {
    this.requireOpen();
    this.buffer = concatBytes([this.buffer, encodeRecord(record)]);
  }

  flush(): void {
    /* nothing to fsync in memory */
  }

  readAll(): Uint8Array[] {
    return decodeAll(this.buffer).map((view) => view.slice()); // detached copies, not views into the live buffer
  }

  clear(): void {
    this.requireOpen();
    this.buffer = new Uint8Array(0);
  }

  replace(records: Uint8Array[], header: PendingLogHeader | null): void {
    this.requireOpen();
    this.buffer = concatBytes(records.map(encodeRecord)); // one assignment each: nothing observes the step between
    this.header = header ? { ...header } : null;
  }

  writeHeader(header: PendingLogHeader): void {
    this.requireOpen();
    this.header = { ...header };
  }

  readHeader(): PendingLogHeader | null {
    return this.header ? { ...this.header } : null;
  }

  close(): void {
    this.open = false;
  }

  /** Whether the store is still open (test/introspection aid). */
  isOpen(): boolean {
    return this.open;
  }

  private requireOpen(): void {
    if (!this.open) throw new Error("pending log store is closed");
  }
}

/** Serializes a header to its persisted bytes (compact JSON). */
export function encodeHeader(header: PendingLogHeader): Uint8Array {
  return new TextEncoder().encode(JSON.stringify(header));
}

/** Parses persisted header bytes, or null for an empty/absent header. */
export function decodeHeader(bytes: Uint8Array): PendingLogHeader | null {
  if (bytes.length === 0) return null;
  const parsed = JSON.parse(new TextDecoder().decode(bytes)) as PendingLogHeader;
  return {
    projectId: parsed.projectId,
    baseVersion: parsed.baseVersion ?? null,
    commitToken: parsed.commitToken ?? null,
    ...(parsed.mergedFrom != null ? { mergedFrom: parsed.mergedFrom } : {}),
  };
}
