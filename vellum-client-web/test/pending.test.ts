import { afterEach, describe, expect, it, vi } from "vitest";
import { concatBytes, decodeAll, encodeRecord, intactLength } from "../src/pending/records.js";
import {
  MemoryPendingLogStore,
  decodeHeader,
  encodeHeader,
  type PendingLogHeader,
} from "../src/pending/store.js";
import { OpfsPendingLogStore } from "../src/pending/opfs.js";

const bytes = (...values: number[]) => Uint8Array.from(values);

describe("record framing", () => {
  // The same constant as the Java `ARecordIsFramedTheSameOnBothPlatformsTest.HELLO`. The two logs are meant to be
  // byte-compatible; each side used to test its reader against its own writer, which a change to one side passes.
  // Two tests asserting one string make the shared format a checked claim.
  it("frames a record exactly as the desktop does: [-3][len][crc32(len, body)][body]", () => {
    const hex = (b: Uint8Array) => Array.from(b, (x) => x.toString(16).padStart(2, "0")).join("");
    expect(hex(encodeRecord(new TextEncoder().encode("hello")))).toBe("fffffffd" + "00000005" + "46f6d486" + "68656c6c6f");
  });

  it("drops a last record whose body came back as zeros — the right length, the wrong contents", () => {
    const whole = concatBytes([encodeRecord(bytes(1, 1)), encodeRecord(bytes(2, 2, 2, 2))]);
    whole.fill(0, whole.length - 4); // the file's size landed; its data did not
    expect(decodeAll(whole).map((r) => Array.from(r))).toEqual([[1, 1]]);
  });

  it("ends the log at a corrupt record in the middle, though the ones after it are intact", () => {
    const whole = concatBytes([encodeRecord(bytes(1)), encodeRecord(bytes(2)), encodeRecord(bytes(3))]);
    const middleBody = encodeRecord(bytes(1)).length + 12;
    whole[middleBody] = whole[middleBody]! ^ 0x01; // one flipped bit
    expect(decodeAll(whole).map((r) => Array.from(r))).toEqual([[1]]); // 3 depends on what came before it
    expect(intactLength(whole)).toBe(encodeRecord(bytes(1)).length);
  });

  it("reads records written before checksums, and records appended after them", () => {
    const legacy = (body: Uint8Array) => {
      const out = new Uint8Array(4 + body.length);
      new DataView(out.buffer).setInt32(0, body.length, false);
      out.set(body, 4);
      return out;
    };
    const mixed = concatBytes([legacy(bytes(7, 7)), legacy(bytes(8)), encodeRecord(bytes(9))]);
    expect(decodeAll(mixed).map((r) => Array.from(r))).toEqual([[7, 7], [8], [9]]);
  });

  it("round-trips multiple records in order", () => {
    const buffer = concatBytes([encodeRecord(bytes(1, 2, 3)), encodeRecord(bytes()), encodeRecord(bytes(9))]);
    const records = decodeAll(buffer);
    expect(records.map((r) => Array.from(r))).toEqual([[1, 2, 3], [], [9]]);
  });

  it("drops a torn trailing record (a partial write) but keeps the intact prefix", () => {
    const whole = concatBytes([encodeRecord(bytes(1, 1)), encodeRecord(bytes(2, 2, 2, 2))]);
    const torn = whole.subarray(0, whole.length - 2); // lop the tail off the last record's body
    expect(decodeAll(torn).map((r) => Array.from(r))).toEqual([[1, 1]]);
  });

  it("drops a torn length prefix and reads an empty buffer as no records", () => {
    expect(decodeAll(bytes(0, 0, 1))).toEqual([]); // <4 bytes of length prefix
    expect(decodeAll(bytes())).toEqual([]);
  });
});

describe("header codec", () => {
  it("round-trips a header and reads empty bytes as null", () => {
    const header: PendingLogHeader = { projectId: "p", baseVersion: "v3", commitToken: "tok" };
    expect(decodeHeader(encodeHeader(header))).toEqual(header);
    expect(decodeHeader(bytes())).toBeNull();
  });

  it("normalizes missing token / base version to null", () => {
    const header: PendingLogHeader = { projectId: "p", baseVersion: null, commitToken: null };
    expect(decodeHeader(encodeHeader(header))).toEqual(header);
  });
});

describe("MemoryPendingLogStore", () => {
  it("appends, reads back in order, and clears", () => {
    const store = new MemoryPendingLogStore();
    store.append(bytes(1));
    store.append(bytes(2, 2));
    expect(store.readAll().map((r) => Array.from(r))).toEqual([[1], [2, 2]]);
    store.clear();
    expect(store.readAll()).toEqual([]);
  });

  it("returns detached copies, so mutating a read record does not corrupt the log", () => {
    const store = new MemoryPendingLogStore();
    store.append(bytes(7));
    store.readAll()[0]![0] = 99;
    expect(Array.from(store.readAll()[0]!)).toEqual([7]);
  });

  it("round-trips the header", () => {
    const store = new MemoryPendingLogStore();
    expect(store.readHeader()).toBeNull();
    const header: PendingLogHeader = { projectId: "p", baseVersion: "v1", commitToken: null };
    store.writeHeader(header);
    expect(store.readHeader()).toEqual(header);
  });

  it("close is idempotent and blocks further appends", () => {
    const store = new MemoryPendingLogStore();
    store.close();
    store.close();
    expect(store.isOpen()).toBe(false);
    expect(() => store.append(bytes(1))).toThrow();
  });
});

// ---- OpfsPendingLogStore over a fake synchronous access handle (no real OPFS in Node) --------------------------------

/** An in-memory stand-in for a FileSystemSyncAccessHandle — the sync byte-file the real store writes to. */
class FakeSyncAccess {
  buf = new Uint8Array(0);
  closed = false;
  flushed = 0;
  read(into: Uint8Array, options?: { at?: number }): number {
    const at = options?.at ?? 0;
    const n = Math.max(0, Math.min(into.length, this.buf.length - at));
    into.set(this.buf.subarray(at, at + n));
    return n;
  }
  write(data: Uint8Array, options?: { at?: number }): number {
    const at = options?.at ?? 0;
    if (at + data.length > this.buf.length) {
      const grown = new Uint8Array(at + data.length);
      grown.set(this.buf);
      this.buf = grown;
    }
    this.buf.set(data, at);
    return data.length;
  }
  truncate(size: number): void {
    this.buf = this.buf.subarray(0, size).slice();
  }
  getSize(): number {
    return this.buf.length;
  }
  flush(): void {
    this.flushed++;
  }
  close(): void {
    this.closed = true;
  }
}

/** A fake OPFS tree that memoizes handles by path, so files persist across a reopen within a test. */
function installFakeOpfs(): Map<string, FakeSyncAccess> {
  const files = new Map<string, FakeSyncAccess>();
  const makeDir = (prefix: string): unknown => ({
    async getDirectoryHandle(name: string) {
      return makeDir(`${prefix}${name}/`);
    },
    async getFileHandle(name: string) {
      const key = `${prefix}${name}`;
      return {
        async createSyncAccessHandle() {
          let handle = files.get(key);
          if (!handle) {
            handle = new FakeSyncAccess();
            files.set(key, handle);
          }
          return handle;
        },
      };
    },
  });
  vi.stubGlobal("navigator", { storage: { getDirectory: async () => makeDir("") } });
  return files;
}

describe("OpfsPendingLogStore", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("appends and reads back records through the sync-access byte file", async () => {
    installFakeOpfs();
    const store = await OpfsPendingLogStore.open("proj");
    store.append(bytes(1, 2));
    store.append(bytes(3));
    expect(store.readAll().map((r) => Array.from(r))).toEqual([[1, 2], [3]]);
  });

  it("persists records and header across a reopen (the reload path)", async () => {
    installFakeOpfs();
    const first = await OpfsPendingLogStore.open("proj");
    first.append(bytes(5, 5));
    first.writeHeader({ projectId: "proj", baseVersion: "v9", commitToken: "tok-1" });
    first.close();

    const reopened = await OpfsPendingLogStore.open("proj");
    expect(reopened.readAll().map((r) => Array.from(r))).toEqual([[5, 5]]);
    expect(reopened.readHeader()).toEqual({ projectId: "proj", baseVersion: "v9", commitToken: "tok-1" });
    // A waiting merge is part of the header, and one that differs only in it is a different header.
    reopened.writeHeader({ projectId: "proj", baseVersion: "v9", commitToken: "tok-1", mergedFrom: "v7" });
    reopened.close();
    const merging = await OpfsPendingLogStore.open("proj");
    expect(merging.readHeader()?.mergedFrom).toBe("v7");
    merging.writeHeader({ projectId: "proj", baseVersion: "v9", commitToken: "tok-1" });
    expect(merging.readHeader()).toEqual({ projectId: "proj", baseVersion: "v9", commitToken: "tok-1" });
  });

  it("clear empties the log", async () => {
    installFakeOpfs();
    const store = await OpfsPendingLogStore.open("proj");
    store.append(bytes(1));
    store.clear();
    expect(store.readAll()).toEqual([]);
  });

  it("per-record sync flushes on every append; group-commit defers to flush()", async () => {
    // A header write installs the first slot (log.0, with its own fsync), so the counts below are appends alone.
    const files = installFakeOpfs();
    const header = { projectId: "p", baseVersion: "v0", commitToken: null };
    const syncEach = await OpfsPendingLogStore.open("a", { syncEach: true });
    syncEach.writeHeader(header);
    const eachSlot = files.get("a/log.0")!;
    const installed = eachSlot.flushed;
    syncEach.append(bytes(1));
    syncEach.append(bytes(2));
    expect(eachSlot.flushed - installed).toBe(2); // one fsync per append

    const grouped = await OpfsPendingLogStore.open("b", { syncEach: false });
    grouped.writeHeader(header);
    const log = files.get("b/log.0")!;
    const before = log.flushed;
    grouped.append(bytes(1));
    grouped.append(bytes(2));
    expect(log.flushed - before).toBe(0); // deferred
    grouped.flush();
    expect(log.flushed - before).toBe(1); // one batched fsync
    grouped.flush();
    expect(log.flushed - before).toBe(1); // nothing unsynced → no-op
  });

  it("closes every handle it opened — both slots, and the pre-slot files it read on open", async () => {
    const files = installFakeOpfs();
    const store = await OpfsPendingLogStore.open("proj");
    store.writeHeader({ projectId: "proj", baseVersion: null, commitToken: null });
    store.close();
    for (const name of ["log.0", "log.1", "pending.log", "header"]) {
      expect(files.get(`proj/${name}`)!.closed, name).toBe(true);
    }
  });
});
