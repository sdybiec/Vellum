import type { PendingLogStore, WorkspaceStore } from "@emf-vellum/client";
import { OpfsPendingLogStore } from "@emf-vellum/client";

/**
 * A machine whose power can be cut, for testing the stores a browser workspace keeps its durable state in.
 *
 * A workspace is three things on disk — the base snapshot, the pending log and the log's header — and they mean
 * something only together: the header's base version says which base the log's edits are written against. An offline
 * user's pending edits exist nowhere else. So the question a store author has to answer is not "does my store read
 * back what it wrote" but "after the power fails at <em>any</em> write, does the workspace reopen as the state before
 * the operation or the state after it, and never a mixture".
 *
 * This module is what answers it, harvested from the test the shipped stores were made crash-safe against:
 * <ul>
 *   <li>{@link PowerCutMachine} — what the contract (`POWER_CUT_CONTRACT`) needs from a medium: open the stores, cut
 *       the power at the k-th write, come back as one of the ways that medium can come back;</li>
 *   <li>{@link PowerCutDisk} — a disk model with torn writes, for any store built on OPFS-style synchronous access
 *       handles, including the shipped `OpfsPendingLogStore`;</li>
 *   <li>{@link callBoundaryMachine} — an adapter for stores that offer no way to fail inside a call. It cuts the power
 *       <em>between</em> store calls only, and says so.</li>
 * </ul>
 */

/** What a write on a machine whose power has been cut throws. */
export class PowerCut extends Error {
  constructor() {
    super("power cut");
    this.name = "PowerCut";
  }
}

/** The two stores a workspace host writes its durable state to. */
export interface PowerCutStores {
  store: WorkspaceStore;
  pendingLog: PendingLogStore;
}

/** A medium the stores under test write to, and control over when it stops taking writes. */
export interface PowerCutMachine {
  /**
   * Opens the stores over the medium <em>as it is now</em>, as a page load would. Called again without a
   * {@link restart} it models a plain reload: everything written so far is there. Stores from an earlier call are
   * not used again, so an implementation holding exclusive handles releases them here.
   */
  open(projectId: string): Promise<PowerCutStores>;
  /**
   * Arms the cut and restarts the count: the k-th mutating write from now (0 is the very next one) fails, and so
   * does every write after it, until {@link restart}. `Infinity` cuts nothing and only counts.
   */
  cutAt(k: number): void;
  /** Mutating writes attempted since the last {@link cutAt} — an operation's length when nothing was cut. */
  writes(): number;
  /** Whether the power is off: the armed write has been reached. */
  isOff(): boolean;
  /** The ways this medium can come back after a cut, each tried at every crash point. At least one. */
  readonly survivals: readonly string[];
  /** Powers the machine back on with the medium as `survival` leaves it. Stores opened before are dead. */
  restart(survival: string): Promise<void>;
}

/** The mutating calls of each store: the crash points a call-counting wrapper has. */
const WORKSPACE_STORE_WRITES = new Set(["saveRegistry", "saveSettings", "writeSnapshot", "deleteProject", "reset"]);
const PENDING_LOG_WRITES = new Set(["append", "flush", "clear", "writeHeader", "replace"]);

/** The countdown to the cut, shared by everything that writes to one machine. */
class Countdown {
  private remaining = Infinity;
  private attempted = 0;

  arm(k: number): void {
    this.remaining = k;
    this.attempted = 0;
  }

  /** Counts one mutating write, and throws instead of letting it happen once the countdown has run out. */
  tick(): void {
    this.attempted++;
    if (--this.remaining < 0) throw new PowerCut();
  }

  get writes(): number {
    return this.attempted;
  }

  get off(): boolean {
    return this.remaining < 0;
  }
}

/**
 * Wraps `target` so each call named in `writes` is one tick of `countdown`, and the object dies with `alive`.
 * `promised` says the store's writes return promises, so a cut is a rejection, as the store's own failure would be.
 */
function counted<T extends object>(
  target: T,
  writes: Set<string>,
  countdown: Countdown,
  alive: () => boolean,
  promised: boolean,
): T {
  return new Proxy(target, {
    get(inner, prop, receiver) {
      const value = Reflect.get(inner, prop, receiver);
      if (typeof value !== "function") return value;
      if (typeof prop !== "string" || !writes.has(prop)) return value.bind(inner);
      const call = (...args: unknown[]) => {
        if (!alive()) throw new Error(`a store opened before the restart was used after it (${prop})`);
        countdown.tick();
        return (value as (...a: unknown[]) => unknown).apply(inner, args);
      };
      return promised ? async (...args: unknown[]) => call(...args) : call;
    },
  });
}

/** The three ways a {@link PowerCutDisk} can come back. */
export type DiskSurvival = "issued" | "zeroed" | "fsynced";

/** How a {@link PowerCutDisk}'s machine opens the pending log, and optionally the workspace store. */
export interface PowerCutDiskStores {
  /**
   * Opens the pending log under test over `directory`, an OPFS-shaped directory handle whose files are the disk's.
   * Left out, the shipped `OpfsPendingLogStore` is opened.
   */
  pendingLog?: (directory: PowerCutDirectory, projectId: string) => Promise<PendingLogStore>;
  /**
   * Opens the workspace store under test. Each of its writes is a crash point and lands whole, because the disk
   * cannot see inside it. Left out, the disk's own transactional store is used.
   */
  workspaceStore?: (projectId: string) => Promise<WorkspaceStore>;
}

/** The directory handle {@link PowerCutDisk} hands a store: the part of the OPFS API a synchronous log needs. */
export interface PowerCutDirectory {
  getDirectoryHandle(name: string, options?: { create?: boolean }): Promise<PowerCutDirectory>;
  getFileHandle(name: string, options?: { create?: boolean }): Promise<{ createSyncAccessHandle(): Promise<PowerCutFile> }>;
}

/** An OPFS synchronous access handle over one of the disk's files. */
export interface PowerCutFile {
  read(buffer: Uint8Array, options?: { at?: number }): number;
  write(buffer: Uint8Array, options?: { at?: number }): number;
  truncate(newSize: number): void;
  getSize(): number;
  flush(): void;
  close(): void;
}

/**
 * A disk that loses power the way disks do.
 *
 * It holds every file twice — what has been <em>issued</em> and what has been <em>fsynced</em> — and the power is cut
 * at the k-th mutating call: a `write`, `truncate` or `flush` on any file, or a write on the workspace store. A
 * restart sees one of three survivals:
 * <ul>
 *   <li>`issued` — everything issued before the cut reached the disk, fsynced or not, and the write the power failed
 *       during reached it <em>torn</em>: its first half only;</li>
 *   <li>`zeroed` — the same, except the torn write landed at full length with its second half zeros, which is what a
 *       filesystem that commits a file's length before its data leaves. Only a checksum can refuse it;</li>
 *   <li>`fsynced` — only what was fsynced reached it.</li>
 * </ul>
 * A real disk lands somewhere between those, so a layout that is safe at each of them at every crash point is the
 * claim. A workspace-store write is modelled as a transaction: it lands whole or not at all.
 *
 * What it does not model: reordered writes to different files, a medium that corrupts what was already durable, and a
 * workspace store that tears inside one write.
 */
export class PowerCutDisk implements PowerCutMachine {
  readonly survivals: readonly DiskSurvival[] = ["issued", "zeroed", "fsynced"];
  private issued = new Map<string, Uint8Array>();
  private fsynced = new Map<string, Uint8Array>();
  /** The torn write's file as a filesystem that extended it but never wrote its second half leaves it. */
  private zeroed = new Map<string, Uint8Array>();
  private snapshots = new Map<string, Uint8Array>();
  private readonly countdown = new Countdown();
  private boot = 0;

  constructor(private readonly stores: PowerCutDiskStores = {}) {}

  async open(projectId: string): Promise<PowerCutStores> {
    const boot = this.boot;
    const alive = () => boot === this.boot;
    const pendingLog = this.stores.pendingLog
      ? await this.stores.pendingLog(this.directory(), projectId)
      : await this.openShippedLog(projectId);
    const store = this.stores.workspaceStore
      ? counted(await this.stores.workspaceStore(projectId), WORKSPACE_STORE_WRITES, this.countdown, alive, true)
      : new DiskWorkspaceStore(this.snapshots, () => this.tick(boot));
    return { store, pendingLog };
  }

  cutAt(k: number): void {
    this.countdown.arm(k);
  }

  writes(): number {
    return this.countdown.writes;
  }

  isOff(): boolean {
    return this.countdown.off;
  }

  async restart(survival: string): Promise<void> {
    if (!(this.survivals as readonly string[]).includes(survival)) {
      throw new Error(`this disk comes back as one of ${this.survivals.join(", ")}, not ${survival}`);
    }
    const from = survival === "fsynced" ? this.fsynced
      : survival === "zeroed" ? new Map([...this.issued, ...this.zeroed]) : this.issued;
    const next = new Map([...from].map(([name, bytes]) => [name, bytes.slice()] as const));
    this.issued = next;
    this.fsynced = new Map([...next].map(([name, bytes]) => [name, bytes.slice()] as const));
    this.zeroed = new Map();
    this.boot++;
    this.countdown.arm(Infinity);
  }

  /** The disk's root directory, for a store that takes a directory handle. */
  directory(): PowerCutDirectory {
    const make = (prefix: string): PowerCutDirectory => ({
      getDirectoryHandle: async (name) => make(`${prefix}${name}/`),
      getFileHandle: async (name) => {
        const path = `${prefix}${name}`;
        return { createSyncAccessHandle: async () => this.file(path) };
      },
    });
    return make("");
  }

  /**
   * Puts `bytes` on the disk as a file that was written and fsynced long ago — how a test seeds a layout an earlier
   * version of a store left behind, to see a migration survive a cut.
   */
  seed(path: string, bytes: Uint8Array): void {
    this.issued.set(path, bytes.slice());
    this.fsynced.set(path, bytes.slice());
  }

  /** The issued bytes of every file, for a test that wants to look at the layout itself. */
  files(): Map<string, Uint8Array> {
    return new Map([...this.issued].map(([name, bytes]) => [name, bytes.slice()] as const));
  }

  private tick(boot: number): void {
    if (boot !== this.boot) throw new Error("a store opened before the restart was used after it");
    this.countdown.tick();
  }

  private file(path: string): PowerCutFile {
    const disk = this;
    const boot = this.boot;
    if (!this.issued.has(path)) {
      this.issued.set(path, new Uint8Array(0));
      this.fsynced.set(path, new Uint8Array(0));
    }
    const bytes = () => disk.issued.get(path)!;
    const place = (data: Uint8Array, at: number) => {
      const grown = new Uint8Array(Math.max(bytes().length, at + data.length));
      grown.set(bytes());
      grown.set(data, at);
      disk.issued.set(path, grown);
    };
    return {
      read(into, options) {
        const at = options?.at ?? 0;
        const n = Math.max(0, Math.min(into.length, bytes().length - at));
        into.set(bytes().subarray(at, at + n));
        return n;
      },
      write(data, options) {
        const at = options?.at ?? 0;
        const wasOff = disk.countdown.off;
        try {
          disk.tick(boot);
        } catch (cut) {
          if (cut instanceof PowerCut && !wasOff) {
            // The write the power failed during is TORN: its first half reached the disk. Landing every write whole
            // would let a store drop its length bounds and its checksums with every check here still passing.
            const half = Math.floor(data.length / 2);
            const zeroFilled = new Uint8Array(data.length);
            zeroFilled.set(data.subarray(0, half));
            const grown = new Uint8Array(Math.max(bytes().length, at + data.length));
            grown.set(bytes());
            grown.set(zeroFilled, at);
            place(data.subarray(0, half), at);
            // ...or all of it, on a filesystem that sets the length before the data: right size, wrong contents.
            disk.zeroed.set(path, grown);
          }
          throw cut;
        }
        place(data, at);
        return data.length;
      },
      truncate(size) {
        disk.tick(boot);
        disk.issued.set(path, bytes().slice(0, size));
      },
      getSize: () => bytes().length,
      flush() {
        disk.tick(boot);
        disk.fsynced.set(path, bytes().slice());
      },
      close() {},
    };
  }

  /** Opens the shipped log, which finds its directory at `navigator.storage`: lent this disk's for the open. */
  private async openShippedLog(projectId: string): Promise<PendingLogStore> {
    const before = Object.getOwnPropertyDescriptor(globalThis, "navigator");
    Object.defineProperty(globalThis, "navigator", {
      value: { storage: { getDirectory: async () => this.directory() } },
      configurable: true,
      writable: true,
    });
    try {
      return await OpfsPendingLogStore.open(projectId);
    } finally {
      if (before) Object.defineProperty(globalThis, "navigator", before);
      else delete (globalThis as { navigator?: unknown }).navigator;
    }
  }
}

/** The disk's own workspace store: each write is one crash point and lands whole, as a transaction does. */
class DiskWorkspaceStore implements WorkspaceStore {
  constructor(
    private readonly held: Map<string, Uint8Array>,
    private readonly tick: () => void,
  ) {}

  private read(key: string): Uint8Array | null {
    const found = this.held.get(key);
    return found ? found.slice() : null;
  }

  async loadRegistry(): Promise<Uint8Array | null> {
    return this.read("\u0000registry");
  }

  async saveRegistry(bytes: Uint8Array): Promise<void> {
    this.tick();
    this.held.set("\u0000registry", bytes.slice());
  }

  async loadSettings(): Promise<Uint8Array | null> {
    return this.read("\u0000settings");
  }

  async saveSettings(bytes: Uint8Array): Promise<void> {
    this.tick();
    this.held.set("\u0000settings", bytes.slice());
  }

  async readSnapshot(stateKey: string): Promise<Uint8Array | null> {
    return this.read(stateKey);
  }

  async writeSnapshot(stateKey: string, bytes: Uint8Array): Promise<void> {
    this.tick();
    this.held.set(stateKey, bytes.slice());
  }

  async deleteProject(stateKey: string): Promise<void> {
    this.tick();
    this.held.delete(stateKey);
  }

  projectSlot(projectId: string): string {
    return projectId;
  }

  async reset(): Promise<void> {
    this.tick();
    this.held.clear();
  }

  close(): void {}
}

/**
 * A {@link PowerCutMachine} over stores that offer no way to fail inside a call: the power is cut <em>between</em>
 * store calls. `open` opens the stores over the medium as it is now — the same in-memory objects again, or a fresh
 * connection to a real database.
 *
 * <b>What that proves, and what it does not.</b> Every call that returned is taken to be durable and every call that
 * did not is taken never to have happened, so it shows that the workspace moves through recoverable states at every
 * call boundary and that the stores read back, after a reload, what their completed calls wrote. It cannot show that
 * a store's own write is all-or-nothing, because it never interrupts one — for a pending log that is the whole
 * difficulty, and it takes a medium that tears writes ({@link PowerCutDisk}, or a machine written for the store's own
 * medium) to test it.
 */
export function callBoundaryMachine(medium: { open(projectId: string): Promise<PowerCutStores> }): PowerCutMachine {
  const countdown = new Countdown();
  let boot = 0;
  return {
    survivals: ["completed calls"],
    async open(projectId) {
      const opened = await medium.open(projectId);
      const mine = boot;
      const alive = () => mine === boot;
      return {
        store: counted(opened.store, WORKSPACE_STORE_WRITES, countdown, alive, true),
        pendingLog: counted(opened.pendingLog, PENDING_LOG_WRITES, countdown, alive, false),
      };
    },
    cutAt: (k) => countdown.arm(k),
    writes: () => countdown.writes,
    isOff: () => countdown.off,
    async restart() {
      boot++;
      countdown.arm(Infinity);
    },
  };
}
