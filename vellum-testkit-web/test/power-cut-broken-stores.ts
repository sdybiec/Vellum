import {
  MemoryPendingLogStore,
  MemoryWorkspaceStore,
  OpfsPendingLogStore,
  type PendingLogHeader,
  type PendingLogStore,
  type WorkspaceStore,
} from "@emf-vellum/client";
import {
  PowerCutDisk,
  callBoundaryMachine,
  type PowerCutDirectory,
  type PowerCutFile,
  type PowerCutMachine,
} from "../src/index.js";

/**
 * Stores that are wrong in the ways a first attempt at a custom store is wrong, each with one defect, for the drift
 * test to watch the power-cut contract refuse. Not a `.test.ts` file, for the reason `support.ts` gives.
 */

/** Opens the shipped log on `directory`, which it otherwise finds at `navigator.storage`. */
async function shippedLog(directory: PowerCutDirectory, projectId: string): Promise<PendingLogStore> {
  const before = Object.getOwnPropertyDescriptor(globalThis, "navigator");
  Object.defineProperty(globalThis, "navigator", {
    value: { storage: { getDirectory: async () => directory } },
    configurable: true,
    writable: true,
  });
  try {
    return await OpfsPendingLogStore.open(projectId);
  } finally {
    if (before) Object.defineProperty(globalThis, "navigator", before);
  }
}

/** Forwards every call to `inner` except the ones `overrides` replaces. */
function over(inner: PendingLogStore, overrides: Partial<PendingLogStore>): PendingLogStore {
  return {
    append: (record) => inner.append(record),
    flush: () => inner.flush(),
    readAll: () => inner.readAll(),
    clear: () => inner.clear(),
    writeHeader: (header) => inner.writeHeader(header),
    replace: (records, header) => inner.replace(records, header),
    readHeader: () => inner.readHeader(),
    close: () => inner.close(),
    ...overrides,
  };
}

/**
 * A log whose `replace` is the three calls it replaced: clear, append each record, write the header. Each of those is
 * sound on its own; between them the log is durably empty, or holds the new records under the old base version.
 */
export const replaceInSteps = async (): Promise<PowerCutMachine> =>
  new PowerCutDisk({
    pendingLog: async (directory, projectId) => {
      const inner = await shippedLog(directory, projectId);
      return over(inner, {
        replace(records, header) {
          inner.clear();
          for (const record of records) inner.append(record);
          if (header) inner.writeHeader(header);
        },
      });
    },
  });

/** A log that keeps appends in memory and writes them at the next `replace`: fast, and gone with the page. */
export const appendsHeldInMemory = async (): Promise<PowerCutMachine> =>
  new PowerCutDisk({
    pendingLog: async (directory, projectId) => {
      const inner = await shippedLog(directory, projectId);
      const held: Uint8Array[] = [];
      return over(inner, {
        append: (record) => void held.push(record.slice()),
        readAll: () => [...inner.readAll(), ...held],
        replace(records, header) {
          held.length = 0;
          inner.replace(records, header);
        },
      });
    },
  });

/**
 * A log written from scratch the obvious way: records framed as a length and a body in one file, the header as JSON in
 * another, and a `replace` that delegates to nothing clever. Two defects are switchable so each can be seen alone.
 */
export interface NaiveFlaws {
  /** Append at the end of the file even when the last record there is torn, so the new record is behind garbage. */
  appendBehindATornRecord?: boolean;
  /** Believe a record's length prefix without a checksum over its body. */
  noChecksum?: boolean;
}

class NaiveLog implements PendingLogStore {
  private constructor(
    private readonly log: PowerCutFile,
    private readonly slots: [PowerCutFile, PowerCutFile],
    private readonly flaws: NaiveFlaws,
  ) {}

  static async open(directory: PowerCutDirectory, projectId: string, flaws: NaiveFlaws): Promise<NaiveLog> {
    const dir = await directory.getDirectoryHandle(projectId, { create: true });
    const file = async (name: string) => (await dir.getFileHandle(name, { create: true })).createSyncAccessHandle();
    return new NaiveLog(await file("log"), [await file("state-0"), await file("state-1")], flaws);
  }

  // The header and the records as of the last `replace` live in two alternating slot files, each checksummed and
  // numbered by generation, so `replace` and `writeHeader` are one write that lands or does not. Records appended
  // since are frames in the log file, each stamped with the generation it was appended under: a frame from an older
  // generation is already in the slot, or was replaced, and is ignored. The switchable defects are all in that tail.
  private state(): { generation: number; header: PendingLogHeader | null; records: string[] } {
    let best = { generation: 0, header: null as PendingLogHeader | null, records: [] as string[] };
    for (const slot of this.slots) {
      const bytes = new Uint8Array(slot.getSize());
      slot.read(bytes, { at: 0 });
      try {
        const parsed = JSON.parse(new TextDecoder().decode(bytes)) as { sum: number; body: string };
        if (sum(parsed.body) !== parsed.sum) continue;
        const state = JSON.parse(parsed.body) as typeof best;
        if (state.generation > best.generation) best = state;
      } catch {
        // a torn slot: the other one is the state
      }
    }
    return best;
  }

  private install(header: PendingLogHeader | null, records: string[]): void {
    const generation = this.state().generation + 1;
    const body = JSON.stringify({ generation, header, records });
    const bytes = new TextEncoder().encode(JSON.stringify({ sum: sum(body), body }));
    const slot = this.slots[generation % 2]!;
    slot.truncate(0);
    slot.write(bytes, { at: 0 });
    slot.flush(); // the commit point: the tail is now of an older generation, and is ignored from here on
    this.log.truncate(0); // tidying only
    this.log.flush();
  }

  /** The appended records that read back whole, and where the last whole one ends. */
  private tail(): { records: Uint8Array[]; end: number } {
    const bytes = new Uint8Array(this.log.getSize());
    this.log.read(bytes, { at: 0 });
    const view = new DataView(bytes.buffer);
    const generation = this.state().generation;
    const records: Uint8Array[] = [];
    let at = 0;
    while (at + FRAME <= bytes.length) {
      const length = view.getUint32(at);
      const body = bytes.subarray(at + FRAME, at + FRAME + length);
      if (view.getUint32(at + 8) !== generation) break; // appended before the last replace
      if (body.length < length) break; // torn: shorter than it says
      if (!this.flaws.noChecksum && view.getUint32(at + 4) !== sumBytes(body)) break; // torn: not what was written
      records.push(body.slice());
      at += FRAME + length;
    }
    return { records, end: at };
  }

  append(record: Uint8Array): void {
    const frame = new Uint8Array(FRAME + record.length);
    const view = new DataView(frame.buffer);
    view.setUint32(0, record.length);
    view.setUint32(4, sumBytes(record));
    view.setUint32(8, this.state().generation);
    frame.set(record, FRAME);
    let at = this.log.getSize();
    if (!this.flaws.appendBehindATornRecord) {
      at = this.tail().end;
      if (at < this.log.getSize()) this.log.truncate(at); // whatever is past the last whole record goes first
    }
    this.log.write(frame, { at });
    this.log.flush();
  }

  flush(): void {
    this.log.flush();
  }

  readAll(): Uint8Array[] {
    return [...this.state().records.map((r) => Uint8Array.from(atob(r), (c) => c.charCodeAt(0))), ...this.tail().records];
  }

  clear(): void {
    this.install(this.state().header, []);
  }

  writeHeader(header: PendingLogHeader): void {
    // Fold the tail into the slot with the new header, so the pair stays one write.
    this.install(header, this.readAll().map(base64));
  }

  replace(records: Uint8Array[], header: PendingLogHeader | null): void {
    this.install(header, records.map(base64));
  }

  readHeader(): PendingLogHeader | null {
    return this.state().header;
  }

  close(): void {}
}

/** A frame's prefix: body length, body checksum, generation. */
const FRAME = 12;
const base64 = (bytes: Uint8Array) => btoa(String.fromCharCode(...bytes));
const sumBytes = (bytes: Uint8Array) => bytes.reduce((acc, b) => (Math.imul(acc, 31) + b) >>> 0, 7);
const sum = (text: string) => sumBytes(new TextEncoder().encode(text));

/** The from-scratch log with `flaws`; with none it is sound, which the drift test also checks. */
export const naiveLog = (flaws: NaiveFlaws = {}) => async (): Promise<PowerCutMachine> =>
  new PowerCutDisk({ pendingLog: (directory, projectId) => NaiveLog.open(directory, projectId, flaws) });

/** A workspace store one write behind: each write is kept in memory and reaches the medium when the next one arrives. */
export const snapshotsOneWriteBehind = async (): Promise<PowerCutMachine> => {
  const medium = new MemoryWorkspaceStore();
  const pendingLog = new MemoryPendingLogStore();
  return callBoundaryMachine({
    async open() {
      let waiting: (() => Promise<void>) | null = null;
      const later = async (write: () => Promise<void>) => {
        const due = waiting;
        waiting = write;
        await due?.();
      };
      const store: WorkspaceStore = {
        loadRegistry: () => medium.loadRegistry(),
        saveRegistry: (bytes) => medium.saveRegistry(bytes),
        loadSettings: () => medium.loadSettings(),
        saveSettings: (bytes) => medium.saveSettings(bytes),
        readSnapshot: (key) => medium.readSnapshot(key),
        writeSnapshot: (key, bytes) => later(() => medium.writeSnapshot(key, bytes)),
        deleteProject: (key) => later(() => medium.deleteProject(key)),
        projectSlot: (id) => medium.projectSlot(id),
        reset: () => medium.reset(),
        close: () => {},
      };
      return { store, pendingLog };
    },
  });
};

/**
 * A workspace store that takes `deleteProject` at its word and deletes everything the project has. The host calls it
 * with one key at a time — a staged snapshot, a journal entry — and expects only that key to go.
 */
export const deleteProjectDeletesTheProject = async (): Promise<PowerCutMachine> => {
  const medium = new Map<string, Uint8Array>();
  return new PowerCutDisk({
    workspaceStore: async (projectId) => ({
      loadRegistry: async () => null,
      saveRegistry: async () => {},
      loadSettings: async () => null,
      saveSettings: async () => {},
      readSnapshot: async (key) => medium.get(key)?.slice() ?? null,
      writeSnapshot: async (key, bytes) => void medium.set(key, bytes.slice()),
      deleteProject: async () => {
        for (const key of [...medium.keys()]) if (key.startsWith(projectId)) medium.delete(key);
      },
      projectSlot: (id) => id,
      reset: async () => medium.clear(),
      close: () => {},
    }),
  });
};

/** A machine that cuts nothing and counts nothing: what a wrapper that forgot to wrap looks like. */
export const cutsNothing = async (): Promise<PowerCutMachine> => {
  const store = new MemoryWorkspaceStore();
  const pendingLog = new MemoryPendingLogStore();
  return {
    survivals: ["nothing happened"],
    open: async () => ({ store, pendingLog }),
    cutAt: () => {},
    writes: () => 0,
    isOff: () => false,
    restart: async () => {},
  };
};

/** A machine that counts every write and never cuts one: a countdown that was armed and not consulted. */
export const countsButNeverCuts = async (): Promise<PowerCutMachine> => {
  const store = new MemoryWorkspaceStore();
  const pendingLog = new MemoryPendingLogStore();
  const real = callBoundaryMachine({ open: async () => ({ store, pendingLog }) });
  return { ...real, cutAt: () => real.cutAt(Infinity) };
};

/**
 * A log whose `replace` fails for a reason of its own — a full quota, say — with the power on throughout, and only
 * some of the time: the first machine made by one of these factories works, every later one fails. So the contract's
 * uncut run succeeds and the failure arrives inside a run where a cut is armed and has not happened yet.
 */
export const replaceFailsOnItsOwnLater = (): (() => Promise<PowerCutMachine>) => {
  let made = 0;
  return async () => {
    const flaky = made++ > 0;
    return new PowerCutDisk({
      pendingLog: async (directory, projectId) => {
        const inner = await shippedLog(directory, projectId);
        return over(inner, {
          replace(records, header) {
            if (flaky) throw new Error("QuotaExceededError: the log is full");
            inner.replace(records, header);
          },
        });
      },
    });
  };
};
