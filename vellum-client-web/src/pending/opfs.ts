import { decodeHeader, encodeHeader, type PendingLogHeader, type PendingLogStore } from "./store.js";
import { concatBytes, crc32, decodeAll, encodeRecord, intactLength } from "./records.js";
import { WorkspaceBusyError } from "../errors.js";

/**
 * The real browser {@link PendingLogStore}: the durable pending-op log over **OPFS synchronous access handles** — the
 * browser's `FileChannel` equivalent, and the only web primitive that satisfies the seam's synchronous
 * durable-before-return contract (ADR 0015 phase 2). Sync access handles are available **only inside a Web Worker**, so
 * the offline engine runs there; opening the handles is async ({@link open}), but every subsequent operation is
 * synchronous, mirroring the desktop `FilePendingLog`.
 *
 * <h2>Two slots, so a replacement is never half-written</h2>
 * The log and its header live together in one of two slot files, `log.0` and `log.1`. Each slot begins with a
 * checksummed preamble — a generation number, the header, and the length of the batch written with it — and then the
 * batch; ordinary appends follow it. {@link replace} writes the slot that is <em>not</em> current, fsyncs it, and only
 * then treats it as current. Recovery reads both and takes the valid slot with the higher generation.
 *
 * <p>So a power loss at any instant leaves one of two things on disk: the previous slot, untouched, or the new one,
 * complete — never an empty log and never a batch paired with the wrong base version. Those are the two windows the
 * earlier single-file layout had, and both are on the paths that matter most:
 * <ul>
 *   <li><b>rewrite</b> was truncate-then-append, so the log was durably empty while a reshaped batch existed only in
 *       memory. On the desktop that window was measured to recover zero operations from a three-edit batch, and an
 *       offline batch is the user's only copy;</li>
 *   <li><b>rebase</b> was rewrite-then-header, so a crash between them paired the batch the merger re-recorded
 *       against head with the base the client was on before — harness finding #5 on the desktop, where it broke the
 *       history's reversal in seven soak seeds of thirty.</li>
 * </ul>
 * The desktop closed both with an atomic rename. OPFS has no synchronous rename, so the slot generation is the
 * commit point instead: the replacement is invisible until its preamble checks out, and the checksum covers the batch,
 * so a slot whose preamble landed and whose batch did not is rejected rather than half-read.
 *
 * <p>A header write alone ({@link writeHeader}) is a replacement with the same records — the header was a separate
 * file rewritten by truncate-then-write, so a torn write made it unreadable JSON and the workspace failed to open.
 * The host writes the header on every record, almost always unchanged, so an unchanged header is skipped: the copy is
 * paid only when the base version or commit token actually moves.
 *
 * <h2>Upgrading</h2>
 * A workspace written by an earlier version has `pending.log` and `header` and no slots. {@link open} migrates it with
 * one {@link replace} and then empties the old files; until the new slot is valid the old files are what recovery
 * reads, so a crash during the migration loses nothing either.
 *
 * <p>Two fsync policies: per-record (`syncEach`, the default — each append durable before it returns) or group-commit
 * (append writes; {@link flush} fsyncs), exactly as `DurablePendingLog`. A replacement always fsyncs before it returns.
 */
export class OpfsPendingLogStore implements PendingLogStore {
  private unsynced = false;

  private constructor(
    private readonly slots: [SyncAccessHandle, SyncAccessHandle],
    private current: number,
    private generation: number,
    private header: PendingLogHeader | null,
    private recordsStart: number,
    private logSize: number,
    private readonly syncEach: boolean,
  ) {}

  /**
   * Opens (creating if absent) the durable log for `name` under the origin's private file system. Must be called from a
   * Web Worker — sync access handles are unavailable on the main thread. `syncEach` selects the fsync policy.
   */
  static async open(name: string, options: { syncEach?: boolean } = {}): Promise<OpfsPendingLogStore> {
    const root = await getOpfsRoot();
    const dir = await root.getDirectoryHandle(name, { create: true });
    const opened: SyncAccessHandle[] = [];
    try {
      for (const file of [SLOT_FILES[0], SLOT_FILES[1], LEGACY_LOG, LEGACY_HEADER]) {
        opened.push(await openSyncAccess(dir, file, name));
      }
    } catch (error) {
      for (const handle of opened) handle.close(); // don't leak the handles already acquired
      throw error;
    }
    const [slot0, slot1, legacyLog, legacyHeader] = opened as [SyncAccessHandle, SyncAccessHandle, SyncAccessHandle, SyncAccessHandle];
    const syncEach = options.syncEach ?? true;
    const found = [readSlot(slot0), readSlot(slot1)];
    const best = found[0] && (!found[1] || found[0].generation > found[1].generation) ? 0 : found[1] ? 1 : -1;
    let store: OpfsPendingLogStore;
    if (best >= 0) {
      const slot = found[best]!;
      const handle = best === 0 ? slot0 : slot1;
      // A crash mid-append leaves a torn record at the end. The next append goes where the intact records end, over
      // it, not after it: landing after it, the torn record's length prefix would swallow the new one on the next read.
      const end = slot.recordsStart + intactLength(readRange(handle, slot.recordsStart, handle.getSize()));
      store = new OpfsPendingLogStore([slot0, slot1], best, slot.generation, slot.header, slot.recordsStart, end, syncEach);
    } else {
      // No valid slot: a fresh workspace, or one written before slots existed. Either way the legacy files say what
      // there is — empty for a fresh one — and one replacement moves it into a slot.
      const records = decodeAll(readRange(legacyLog, 0, legacyLog.getSize())).map((view) => view.slice());
      const header = decodeHeaderLeniently(readRange(legacyHeader, 0, legacyHeader.getSize()));
      store = new OpfsPendingLogStore([slot0, slot1], 1, 0, null, 0, 0, syncEach);
      if (records.length > 0 || header !== null) {
        store.replace(records, header);
      }
    }
    // The legacy files are read only when no slot is valid, so emptying them is housekeeping, not a commit step.
    for (const legacy of [legacyLog, legacyHeader]) {
      if (legacy.getSize() > 0) {
        legacy.truncate(0);
        legacy.flush();
      }
    }
    legacyLog.close();
    legacyHeader.close();
    return store;
  }

  append(record: Uint8Array): void {
    this.requireSlot();
    const framed = encodeRecord(record);
    this.active().write(framed, { at: this.logSize }); // one write per record: a torn tail is only ever the last one
    this.logSize += framed.length;
    if (this.syncEach) {
      this.active().flush();
    } else {
      this.unsynced = true; // durable to a worker restart; fsync batched to flush()
    }
  }

  flush(): void {
    if (this.unsynced) {
      this.active().flush();
      this.unsynced = false;
    }
  }

  readAll(): Uint8Array[] {
    if (this.logSize === 0) return [];
    return decodeAll(readRange(this.active(), this.recordsStart, this.logSize)).map((view) => view.slice());
  }

  clear(): void {
    this.replace([], this.header);
  }

  writeHeader(header: PendingLogHeader): void {
    if (this.header !== null && sameHeader(this.header, header)) return; // unchanged: nothing to make durable
    this.flush(); // the records carried over must include any appends not yet fsynced
    this.replace(this.readAll(), header);
  }

  readHeader(): PendingLogHeader | null {
    return this.header ? { ...this.header } : null;
  }

  /**
   * Installs `records` and `header` as the whole log, all or nothing: the slot that is not current is rewritten and
   * fsynced, and becomes current only once it is complete. After a crash at any instant, recovery reads either the
   * previous log and header or these — never a mixture, never a prefix, never nothing.
   */
  replace(records: Uint8Array[], header: PendingLogHeader | null): void {
    const target = 1 - this.current;
    const generation = this.generation + 1;
    const batch = concatBytes(records.map(encodeRecord));
    const preamble = encodePreamble(generation, header, batch);
    const handle = this.slot(target);
    handle.truncate(0);
    handle.write(concatBytes([preamble, batch]), { at: 0 });
    handle.flush(); // the commit point: until this returns, recovery still reads the other slot
    this.current = target;
    this.generation = generation;
    this.header = header ? { ...header } : null;
    this.recordsStart = preamble.length;
    this.logSize = preamble.length + batch.length;
    this.unsynced = false;
  }

  close(): void {
    this.slots[0].close();
    this.slots[1].close();
  }

  private active(): SyncAccessHandle {
    return this.slot(this.current);
  }

  private slot(index: number): SyncAccessHandle {
    return index === 0 ? this.slots[0] : this.slots[1];
  }

  /** A store that has never been replaced has no slot yet; the first append creates one with an empty batch. */
  private requireSlot(): void {
    if (this.recordsStart === 0) this.replace([], this.header);
  }
}

// ---- slot format ---------------------------------------------------------------------------------------------------
//
//   magic "VPL2" | generation u32 | header length u32 | header JSON | batch length u32 | crc32 u32 | batch | appends...
//
// All integers big-endian, like the record framing. The checksum covers everything from the generation through the end
// of the batch, so a preamble that reached the disk without its batch does not validate. Appends are outside it, and are
// protected the way they always were: each is one framed write, and a torn last one is dropped.

const SLOT_FILES = ["log.0", "log.1"] as const;
const LEGACY_LOG = "pending.log";
const LEGACY_HEADER = "header";
const MAGIC = [0x56, 0x50, 0x4c, 0x32]; // "VPL2"

interface Slot {
  generation: number;
  header: PendingLogHeader | null;
  recordsStart: number;
}

function encodePreamble(generation: number, header: PendingLogHeader | null, batch: Uint8Array): Uint8Array {
  const headerBytes = header ? encodeHeader(header) : new Uint8Array(0);
  const out = new Uint8Array(4 + 4 + 4 + headerBytes.length + 4 + 4);
  const view = new DataView(out.buffer);
  out.set(MAGIC, 0);
  view.setUint32(4, generation, false);
  view.setUint32(8, headerBytes.length, false);
  out.set(headerBytes, 12);
  const batchLengthAt = 12 + headerBytes.length;
  view.setUint32(batchLengthAt, batch.length, false);
  view.setUint32(batchLengthAt + 4, crc32([out.subarray(4, batchLengthAt + 4), batch]), false);
  return out;
}

/** The slot in `handle` if it is complete and intact, or null — a fresh, torn or foreign file reads as no slot. */
function readSlot(handle: SyncAccessHandle): Slot | null {
  const size = handle.getSize();
  if (size < 20) return null;
  const fixed = readRange(handle, 0, 12);
  if (!MAGIC.every((b, i) => fixed[i] === b)) return null;
  const fixedView = new DataView(fixed.buffer, fixed.byteOffset, fixed.byteLength);
  const generation = fixedView.getUint32(4, false);
  const headerLength = fixedView.getUint32(8, false);
  const batchLengthAt = 12 + headerLength;
  if (batchLengthAt + 8 > size) return null;
  const tail = readRange(handle, batchLengthAt, batchLengthAt + 8);
  const tailView = new DataView(tail.buffer, tail.byteOffset, tail.byteLength);
  const batchLength = tailView.getUint32(0, false);
  const recordsStart = batchLengthAt + 8;
  if (recordsStart + batchLength > size) return null;
  const covered = readRange(handle, 4, batchLengthAt + 4);
  const batch = readRange(handle, recordsStart, recordsStart + batchLength);
  if (crc32([covered, batch]) !== tailView.getUint32(4, false)) return null;
  const header = headerLength === 0 ? null : decodeHeader(readRange(handle, 12, batchLengthAt));
  return { generation, header, recordsStart };
}

function readRange(handle: SyncAccessHandle, from: number, to: number): Uint8Array {
  const buffer = new Uint8Array(Math.max(0, to - from));
  if (buffer.length > 0) handle.read(buffer, { at: from });
  return buffer;
}

/** A legacy header that a torn write left unparseable reads as absent rather than refusing to open the workspace. */
function decodeHeaderLeniently(bytes: Uint8Array): PendingLogHeader | null {
  try {
    return decodeHeader(bytes);
  } catch {
    return null;
  }
}

function sameHeader(a: PendingLogHeader, b: PendingLogHeader): boolean {
  return (
    a.projectId === b.projectId &&
    a.baseVersion === b.baseVersion &&
    a.commitToken === b.commitToken &&
    a.mergedFrom === b.mergedFrom
  );
}

/**
 * Whether OPFS is reachable here (its directory API is present). This is a coarse gate — the definitive check is that a
 * file handle exposes `createSyncAccessHandle`, which {@link OpfsPendingLogStore.open} verifies, since that method
 * exists only in a Worker context.
 */
export function opfsSyncAccessSupported(): boolean {
  const nav = (globalThis as { navigator?: { storage?: { getDirectory?: unknown } } }).navigator;
  return typeof nav?.storage?.getDirectory === "function";
}

async function getOpfsRoot(): Promise<DirectoryHandleLike> {
  const nav = (globalThis as { navigator?: { storage?: { getDirectory?: () => Promise<DirectoryHandleLike> } } })
    .navigator;
  const getDirectory = nav?.storage?.getDirectory;
  if (!getDirectory) {
    throw new Error("OPFS is unavailable — the durable pending log needs a browser Worker with origin private storage");
  }
  return getDirectory.call(nav.storage);
}

async function openSyncAccess(dir: DirectoryHandleLike, fileName: string, workspaceName: string): Promise<SyncAccessHandle> {
  const fileHandle = await dir.getFileHandle(fileName, { create: true });
  if (typeof fileHandle.createSyncAccessHandle !== "function") {
    throw new Error("synchronous access handles are unavailable — the offline engine must run in a Web Worker");
  }
  try {
    return await fileHandle.createSyncAccessHandle();
  } catch (error) {
    // OPFS sync access handles are exclusive per file per origin: a second live worker for the same workspace cannot
    // acquire one while the first holds it. Surface that as the typed single-writer error, not an opaque DOMException.
    if (isExclusiveAccessError(error)) {
      throw new WorkspaceBusyError(
        `workspace "${workspaceName}" is already open in another tab or worker (its durable log is single-writer)`,
        error,
      );
    }
    throw error;
  }
}

/**
 * Whether `error` is the OPFS "a sync access handle / writable stream is already open on this file" rejection — the
 * signal that another live worker of this origin holds the workspace's durable log. Detected by DOMException name
 * (`NoModificationAllowedError` / `InvalidStateError`, which browsers use here) or, as a fallback, the characteristic
 * message. Exported for unit testing the classification without a real OPFS handle.
 */
export function isExclusiveAccessError(error: unknown): boolean {
  if (!error || typeof error !== "object") {
    return false;
  }
  const name = (error as { name?: string }).name;
  if (name === "NoModificationAllowedError" || name === "InvalidStateError") {
    return true;
  }
  const message = String((error as { message?: string }).message ?? "");
  return /another open (access handle|writable stream)/i.test(message);
}

// Minimal structural types for the OPFS sync-access API, so this compiles independently of the DOM lib's version
// (the sync access handle was added to lib.dom.d.ts relatively late). At runtime these are the native browser objects.

interface SyncAccessHandle {
  read(buffer: Uint8Array, options?: { at?: number }): number;
  write(buffer: Uint8Array, options?: { at?: number }): number;
  truncate(newSize: number): void;
  getSize(): number;
  flush(): void;
  close(): void;
}

interface FileHandleLike {
  createSyncAccessHandle?: () => Promise<SyncAccessHandle>;
}

interface DirectoryHandleLike {
  getDirectoryHandle(name: string, options?: { create?: boolean }): Promise<DirectoryHandleLike>;
  getFileHandle(name: string, options?: { create?: boolean }): Promise<FileHandleLike>;
}
