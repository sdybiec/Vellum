import { describe, expect, it } from "vitest";
import { MemoryPendingLogStore, MemoryWorkspaceStore } from "@emf-vellum/client";
import { POWER_CUT_CONTRACT, PowerCut, PowerCutDisk, callBoundaryMachine, type PowerCutMachine } from "../src/index.js";
import {
  appendsHeldInMemory,
  countsButNeverCuts,
  cutsNothing,
  deleteProjectDeletesTheProject,
  naiveLog,
  replaceFailsOnItsOwnLater,
  replaceInSteps,
  snapshotsOneWriteBehind,
} from "./power-cut-broken-stores.js";

/**
 * The power-cut contract watched failing stores that deserve it.
 *
 * A contract the shipped stores pass proves nothing about the contract. Each store here has one defect of the kind a
 * custom store is likely to have, and the test pins which checks refuse it and in what words — and, as much to the
 * point, which checks do <em>not</em>, because a check that fails everything is as uninformative as one that fails
 * nothing.
 */

const EDIT = "an edit is recorded or it is not";
const UPDATE = "a merging update is not started or it is finished";
const REVERT = "a revert is not started or it is finished";
const COMMIT = "a commit is not started or it is finished";
const SECOND = "a second update, beside the first one's journal entry, is not started or it is finished";
const REOPEN = "a reopen that is cut short reopens as the same workspace";

/** What each check says about the stores `machine` yields: null where it passes. */
async function verdicts(machine: () => Promise<PowerCutMachine>): Promise<Record<string, string | null>> {
  const out: Record<string, string | null> = {};
  for (const check of POWER_CUT_CONTRACT) {
    try {
      await check.run({ machine });
      out[check.name] = null;
    } catch (error) {
      out[check.name] = (error as Error).message;
    }
  }
  return out;
}

const failing = (seen: Record<string, string | null>) => Object.keys(seen).filter((name) => seen[name] !== null);

describe("the power-cut contract refuses stores that deserve it", () => {
  const NEITHER = /reopened as neither the state before the operation nor the state after it/;
  const LOST_LATER = /an edit recorded on it was not what the next reload found/;
  const refusedBy = new Map<string, string[]>();
  const note = (store: string, seen: Record<string, string | null>) => refusedBy.set(store, failing(seen));

  it("a replace made of clear, append and writeHeader: every operation that moves the base", async () => {
    const seen = await verdicts(replaceInSteps);
    note("replace in steps", seen);
    // A revert passes, and rightly: it empties the log under the SAME base version, so "cleared, header not yet
    // rewritten" is already the state after it. The base has to move for the steps to be tellable apart.
    expect(failing(seen)).toEqual([UPDATE, COMMIT, SECOND]);
    for (const name of [UPDATE, COMMIT, SECOND]) expect(seen[name]).toMatch(NEITHER);
  });

  it("appends held in memory until the next replace: an edit that returned is not there after a reload", async () => {
    const seen = await verdicts(appendsHeldInMemory);
    note("appends held in memory", seen);
    expect(seen[EDIT]).toMatch(/a plain reload after the operation finished did not find it done/);
    expect(failing(seen)).toEqual([EDIT, UPDATE, REVERT, COMMIT, SECOND]);
  });

  it("a log written from scratch passes when it is sound", async () => {
    expect(failing(await verdicts(naiveLog()))).toEqual([]);
  });

  it("...and fails the edit check alone when it appends behind a torn record", async () => {
    const seen = await verdicts(naiveLog({ appendBehindATornRecord: true }));
    note("append behind a torn record", seen);
    expect(failing(seen)).toEqual([EDIT]);
    expect(seen[EDIT]).toMatch(LOST_LATER);
  });

  it("...and only when the disk comes back zero-filled, when it has no checksum", async () => {
    const seen = await verdicts(naiveLog({ noChecksum: true }));
    note("no checksum", seen);
    expect(failing(seen)).toEqual([EDIT]);
    // A torn write that is merely short is caught by its length. The one that lands at full length with zeros for a
    // body is caught by nothing but a checksum, which is the reason that survival is in the model.
    expect(seen[EDIT]).toMatch(/medium came back as "zeroed": the workspace did not reopen/);
  });

  it("a workspace store one write behind: every check, since no completed write can be relied on", async () => {
    const seen = await verdicts(snapshotsOneWriteBehind);
    note("snapshots one write behind", seen);
    expect(failing(seen)).toEqual([EDIT, UPDATE, REVERT, COMMIT, SECOND, REOPEN]);
    expect(seen[SECOND]).toMatch(/the workspace did not reopen/);
  });

  it("a deleteProject that deletes the whole project: seen one reload after the cut reopen", async () => {
    const seen = await verdicts(deleteProjectDeletesTheProject);
    note("deleteProject deletes everything", seen);
    expect(failing(seen)).toEqual([UPDATE, COMMIT, SECOND, REOPEN]);
    expect(seen[REOPEN]).toMatch(/the reload after that one found a different workspace/);
  });

  it("a machine that counts no writes is told so, instead of passing an empty sweep", async () => {
    const seen = await verdicts(cutsNothing);
    expect(failing(seen)).toEqual([EDIT, UPDATE, REVERT, COMMIT, SECOND, REOPEN]);
    for (const name of failing(seen)) expect(seen[name]).toMatch(/is the machine counting their writes\?/);
  });

  it("a machine that counts writes and never cuts one is told that no crash point left anything undone", async () => {
    const seen = await verdicts(countsButNeverCuts);
    // The reopen check has one state to land on, cut or not, so it cannot tell; the five with two states can.
    expect(failing(seen)).toEqual([EDIT, UPDATE, REVERT, COMMIT, SECOND]);
    for (const name of failing(seen)) expect(seen[name]).toMatch(/no crash point left the operation undone/);
  });

  it("a store's own failure with the power on is passed through, not read as a power cut", async () => {
    // The uncut run works and every later one fails, so the failure arrives with a cut armed and not yet reached.
    // Swallowed there, "your replace threw" would become a workspace that reopens as the state before: a pass.
    const check = POWER_CUT_CONTRACT.find((c) => c.name === REVERT)!;
    await expect(check.run({ machine: replaceFailsOnItsOwnLater() })).rejects.toThrow(/QuotaExceededError: the log is full/);
  });

  it("every check has refused at least one of those stores", () => {
    const refusing = new Set([...refusedBy.values()].flat());
    expect([...refusing].sort()).toEqual(POWER_CUT_CONTRACT.map((check) => check.name).sort());
  });
});

describe("what a sweep over the shipped stores covers", () => {
  it("tries every survival at every write and one past the last, and sees both outcomes", async () => {
    for (const check of POWER_CUT_CONTRACT) {
      let sweep: { writes: number; survivals: readonly string[]; before: number; after: number } | null = null;
      await check.run({ machine: async () => new PowerCutDisk(), onSweep: (s) => (sweep = s) });
      expect(sweep, check.name).not.toBeNull();
      expect(sweep!.survivals).toEqual(["issued", "zeroed", "fsynced"]);
      expect(sweep!.writes, check.name).toBeGreaterThanOrEqual(2);
      expect(sweep!.before + sweep!.after, check.name).toBe(3 * (sweep!.writes + 1));
      if (check.name !== REOPEN) expect(sweep!.before, check.name).toBeGreaterThan(0);
      expect(sweep!.after, check.name).toBeGreaterThan(0);
    }
  });
});

describe("PowerCutDisk", () => {
  const bytes = (text: string) => new TextEncoder().encode(text);
  const text = (b: Uint8Array | undefined) => (b ? new TextDecoder().decode(b) : undefined);
  const file = async (disk: PowerCutDisk, name = "f") =>
    (await disk.directory().getFileHandle(name, { create: true })).createSyncAccessHandle();

  it("tears the write the power fails during: half of it issued, zeros for the rest on a length-first filesystem", async () => {
    for (const [survival, expected] of [
      ["issued", "kept+torn"],
      ["zeroed", "kept+torn\0\0\0\0"],
      ["fsynced", "kept+"],
    ] as const) {
      const disk = new PowerCutDisk();
      const handle = await file(disk);
      handle.write(bytes("kept+"), { at: 0 });
      handle.flush();
      disk.cutAt(0);
      expect(() => handle.write(bytes("torn----"), { at: 5 })).toThrow(PowerCut);
      expect(disk.isOff()).toBe(true);
      await disk.restart(survival);
      expect(text(disk.files().get("f")), survival).toBe(expected);
    }
  });

  it("lets nothing through once the power is off, not even a torn half", async () => {
    const disk = new PowerCutDisk();
    const handle = await file(disk);
    disk.cutAt(1);
    handle.write(bytes("one"), { at: 0 });
    expect(() => handle.flush()).toThrow(PowerCut); // the cut
    expect(() => handle.write(bytes("LATER!"), { at: 3 })).toThrow(PowerCut);
    await disk.restart("issued");
    expect(text(disk.files().get("f"))).toBe("one");
    expect(disk.isOff()).toBe(false);
  });

  it("counts writes, truncates, flushes and workspace-store writes, and nothing that only reads", async () => {
    const disk = new PowerCutDisk();
    const { store } = await disk.open("p");
    const handle = await file(disk);
    disk.cutAt(Infinity);
    handle.write(bytes("abcd"), { at: 0 });
    handle.truncate(2);
    handle.flush();
    handle.read(new Uint8Array(2), { at: 0 });
    handle.getSize();
    await store.writeSnapshot("p", bytes("snapshot"));
    await store.readSnapshot("p");
    await store.deleteProject("p#x");
    expect(disk.writes()).toBe(5);
  });

  it("lands a workspace-store write whole or not at all, under every survival", async () => {
    for (const survival of ["issued", "zeroed", "fsynced"]) {
      const disk = new PowerCutDisk();
      const { store } = await disk.open("p");
      await store.writeSnapshot("p", bytes("first"));
      disk.cutAt(0);
      await expect(store.writeSnapshot("p", bytes("second"))).rejects.toThrow(PowerCut);
      await disk.restart(survival);
      expect(text((await (await disk.open("p")).store.readSnapshot("p")) ?? undefined), survival).toBe("first");
    }
  });

  it("refuses a handle or store from before the restart, so a test cannot write through a dead page", async () => {
    const disk = new PowerCutDisk();
    const handle = await file(disk);
    const { store } = await disk.open("p");
    await disk.restart("issued");
    expect(() => handle.write(bytes("x"), { at: 0 })).toThrow(/opened before the restart/);
    await expect(store.writeSnapshot("p", bytes("x"))).rejects.toThrow(/opened before the restart/);
  });

  it("seeds a file as written long ago, and names an unknown survival instead of guessing", async () => {
    const disk = new PowerCutDisk();
    disk.seed("p/old-layout", bytes("legacy"));
    await disk.restart("fsynced");
    expect(text(disk.files().get("p/old-layout"))).toBe("legacy");
    await expect(disk.restart("half")).rejects.toThrow(/issued, zeroed, fsynced, not half/);
  });

  it("puts the navigator back after lending it to the shipped log", async () => {
    const before = Object.getOwnPropertyDescriptor(globalThis, "navigator");
    await new PowerCutDisk().open("p");
    expect(Object.getOwnPropertyDescriptor(globalThis, "navigator")).toEqual(before);
  });
});

describe("callBoundaryMachine", () => {
  const stores = () => {
    const store = new MemoryWorkspaceStore();
    const pendingLog = new MemoryPendingLogStore();
    return callBoundaryMachine({ open: async () => ({ store, pendingLog }) });
  };

  it("cuts between store calls: the armed call never reaches the store, earlier ones are whole", async () => {
    const machine = stores();
    const { store, pendingLog } = await machine.open("p");
    machine.cutAt(2);
    pendingLog.append(new Uint8Array([1]));
    await store.writeSnapshot("p", new Uint8Array([2]));
    expect(() => pendingLog.append(new Uint8Array([3]))).toThrow(PowerCut);
    await expect(store.writeSnapshot("p", new Uint8Array([4]))).rejects.toThrow(PowerCut);
    expect(machine.isOff()).toBe(true);
    await machine.restart("completed calls");
    const again = await machine.open("p");
    expect(again.pendingLog.readAll()).toEqual([new Uint8Array([1])]);
    expect(await again.store.readSnapshot("p")).toEqual(new Uint8Array([2]));
  });

  it("counts every mutating call of both stores, and no read", async () => {
    const machine = stores();
    const { store, pendingLog } = await machine.open("p");
    machine.cutAt(Infinity);
    pendingLog.append(new Uint8Array([1]));
    pendingLog.flush();
    pendingLog.writeHeader({ projectId: "p", baseVersion: "v0", commitToken: null });
    pendingLog.replace([], null);
    pendingLog.clear();
    pendingLog.readAll();
    pendingLog.readHeader();
    await store.saveRegistry(new Uint8Array());
    await store.saveSettings(new Uint8Array());
    await store.writeSnapshot("p", new Uint8Array());
    await store.deleteProject("p");
    await store.loadRegistry();
    await store.readSnapshot("p");
    store.projectSlot("p");
    expect(machine.writes()).toBe(9);
  });

  it("refuses stores from before the restart", async () => {
    const machine = stores();
    const { pendingLog } = await machine.open("p");
    await machine.restart("completed calls");
    expect(() => pendingLog.append(new Uint8Array([1]))).toThrow(/opened before the restart/);
  });
});
