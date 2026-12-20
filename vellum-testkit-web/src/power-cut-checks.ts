import { MemoryBlobCache } from "@emf-vellum/client";
import { assertEqual, assertTrue } from "./contract-checks.js";
import type { EngineBundle } from "./engine.js";
import { MemoryVellumServer } from "./memory-server.js";
import { applyOperation, copy, edit, project, type TestProject } from "./model.js";
import type { PowerCutMachine } from "./power-cut.js";
import { openTestWorkspace, type TestWorkspace } from "./workspace.js";

/**
 * The power-cut contract: what a workspace's durable stores owe an offline user, runnable against any pair of them.
 *
 * <h2>The property</h2>
 * Take a workspace with offline edits, start one operation, and cut the power at the k-th write the stores make —
 * for every k from the first write to one past the last, and for every way the medium can come back. Restart, open
 * the stores again, open the workspace on them. What it holds — base version, project, pending edits — is
 * <b>exactly the state before the operation or exactly the state after it</b>. Never a mixture, never a pending log
 * that is empty because the cut came between clearing it and refilling it, never the rebased edits under the old base
 * version. And the workspace that came back still works: an edit recorded on it is there after a reload.
 *
 * <h2>Why these operations</h2>
 * Each is one of the ways the three durable parts move together: an edit appends to the log; a merging update moves
 * the base and rewrites the log onto it; a revert empties the log; a commit moves the base and trims the log; a second
 * update writes beside a journal entry that is already there; and a reopen folds that journal into a new checkpoint.
 *
 * <h2>What it cannot say</h2>
 * It proves the stores against the machine it is given. Over {@link callBoundaryMachine} the power is cut only between
 * store calls, so a store whose own `replace` is not all-or-nothing passes; the machine has to tear writes for that to
 * show. It runs the workspace host this package ships with, on the stand-in engine unless `engine` is given. And like
 * every check that passes, it proves nothing until it has been watched failing a store that deserves to — the
 * testkit's own drift test does that for each check here.
 */

/** What a power-cut check needs: a machine factory, and optionally the real engine to merge with. */
export interface PowerCutSubject {
  /** A fresh machine: powered on, nothing on its medium, shared with no other call. */
  machine(): Promise<PowerCutMachine>;
  /** The transpiled engine (`loadEngineBundle`), so merges and the base journal run as they do in a browser. */
  engine?: EngineBundle;
  /** Told what each sweep covered, so a caller can see — or assert — that it was not an empty one. */
  onSweep?(sweep: PowerCutSweep): void;
}

/** What one check's sweep covered. */
export interface PowerCutSweep {
  /** The store writes the operation makes when nothing is cut: one crash point each, and one more after the last. */
  writes: number;
  /** The ways the medium came back, each tried at every crash point. */
  survivals: readonly string[];
  /** Crash points, over all survivals, that reopened as the state before the operation. */
  before: number;
  /** Crash points, over all survivals, that reopened as the state after it. */
  after: number;
}

/** One power-cut check. It throws, naming the crash point and what the workspace reopened as. */
export interface PowerCutCheck {
  name: string;
  run(subject: PowerCutSubject): Promise<void>;
}

const PROJECT = "power-cut";

/** Three elements, so the user's edits and the other client's never touch the same one and a wrong base shows. */
const SEED = () =>
  project({ book: { title: "orig", pages: "100" }, shelf: { label: "A", floor: "1" }, desk: { owner: "nobody" } });

interface World {
  machine: PowerCutMachine;
  server: MemoryVellumServer;
  ws: TestWorkspace;
}

interface Observed {
  baseVersion: string;
  project: unknown;
  pending: unknown[];
}

interface Scenario {
  /** Brings the workspace, which already holds three offline edits, to where the operation starts. */
  prepare?(world: World): Promise<void>;
  /** The operation the power is cut during. */
  operation(world: World): Promise<unknown>;
}

async function boot(machine: PowerCutMachine, server: MemoryVellumServer, engine?: EngineBundle): Promise<TestWorkspace> {
  const stores = await machine.open(PROJECT);
  return openTestWorkspace({
    projectId: PROJECT,
    server,
    storage: { ...stores, blobCache: new MemoryBlobCache() },
    ...(engine ? { engine } : {}),
  });
}

async function observe(ws: TestWorkspace): Promise<Observed> {
  return {
    baseVersion: await ws.facade.baseVersion(),
    project: await ws.facade.project(),
    pending: await ws.facade.pending(),
  };
}

/** A workspace whose three offline edits nothing but its stores hold. */
async function offlineWorkspace(subject: PowerCutSubject): Promise<World> {
  const machine = await subject.machine();
  const server = new MemoryVellumServer(subject.engine ? { engine: subject.engine } : {});
  server.seedProject(PROJECT, SEED());
  const ws = await boot(machine, server, subject.engine);
  for (const [feature, value] of [["title", "mine"], ["pages", "101"], ["title", "mine again"]] as const) {
    await ws.facade.edit([edit(await ws.facade.project(), "book", feature, value)]);
  }
  return { machine, server, ws };
}

/** Another client commits a change to an element the user has not touched. */
function othersCommit(world: World, label: string): void {
  const head = world.server.state(PROJECT);
  world.server.commitAs(PROJECT, [edit(head, "shelf", "label", label), edit(head, "shelf", "floor", `${label}-floor`)]);
}

/** Runs `action` with the power armed to cut; a failure is the cut's doing only if the machine says it is off. */
async function underCut(machine: PowerCutMachine, action: () => Promise<unknown>): Promise<void> {
  try {
    await action();
  } catch (error) {
    if (!machine.isOff()) throw error;
  }
}

const same = (a: unknown, b: unknown) => JSON.stringify(a) === JSON.stringify(b);

/** Opens the workspace on the machine as it is now; a refusal to open is reported with where the sweep was. */
async function reopen(world: World, subject: PowerCutSubject, at: string): Promise<TestWorkspace> {
  try {
    return await boot(world.machine, world.server, subject.engine);
  } catch (error) {
    throw new Error(`${at}: the workspace did not reopen: ${(error as Error).message}`);
  }
}

/** What `seen` becomes when `extra` is recorded on it: the same base, one more pending edit, the project moved by it. */
function withEdit(seen: Observed, extra: unknown): Observed {
  const moved = copy(seen.project as TestProject);
  applyOperation(moved, extra);
  return { baseVersion: seen.baseVersion, project: moved, pending: [...seen.pending, extra] };
}

/**
 * Runs the scenario once uncut to learn its length and its two ends, then once per crash point and survival: cut,
 * restart, reopen, and hold what came back to "before or after" — with both seen somewhere, so the sweep is not
 * vacuous — and to still taking an edit that a reload then finds.
 */
async function everyCrashPoint(subject: PowerCutSubject, scenario: Scenario): Promise<void> {
  const clean = await offlineWorkspace(subject);
  await scenario.prepare?.(clean);
  const before = await observe(clean.ws);
  clean.machine.cutAt(Infinity);
  await scenario.operation(clean);
  const length = clean.machine.writes();
  const after = await observe(clean.ws);
  clean.ws.dispose();
  assertTrue(!same(before, after), "the operation changed nothing, so there is nothing for a power cut to damage");

  // The operation finished and the page reloads with the power still on: it has to be done.
  const reloaded = await reopen(clean, subject, "a plain reload after the operation finished, the power never cut");
  assertEqual(await observe(reloaded), after, "a plain reload after the operation finished did not find it done");
  reloaded.dispose();
  assertTrue(length > 0, "the operation wrote nothing to the stores: is the machine counting their writes?");

  const landed = { before: 0, after: 0 };
  for (const survival of clean.machine.survivals) {
    for (let k = 0; k <= length; k++) {
      const world = await offlineWorkspace(subject);
      await scenario.prepare?.(world);
      world.machine.cutAt(k);
      await underCut(world.machine, () => scenario.operation(world));
      world.ws.dispose();
      await world.machine.restart(survival);

      const at = `power cut at write ${k} of ${length}, medium came back as "${survival}"`;
      const reopened = await reopen(world, subject, at);
      const seen = await observe(reopened);
      const which = same(seen, before) ? "before" : same(seen, after) ? "after" : null;
      if (which === null) {
        throw new Error(
          `${at}: the workspace reopened as neither the state before the operation nor the state after it.\n` +
            `  reopened: ${JSON.stringify(seen)}\n  before:   ${JSON.stringify(before)}\n  after:    ${JSON.stringify(after)}`,
        );
      }
      landed[which]++;

      // It came back; it also has to keep working. An edit appended behind a torn record would be lost here.
      const extra = edit(seen.project, "desk", "owner", `after-cut-${k}`);
      await reopened.facade.edit([extra]);
      reopened.dispose();
      const again = await reopen(world, subject, `${at}, and one edit and a reload later`);
      assertEqual(
        await observe(again),
        withEdit(seen, extra),
        `${at}: the workspace reopened, but an edit recorded on it was not what the next reload found`,
      );
      again.dispose();
    }
  }
  assertTrue(landed.before > 0, "no crash point left the operation undone: the cut is not reaching the stores' writes");
  assertTrue(landed.after > 0, "no crash point left the operation done: not even the cut after its last write");
  subject.onSweep?.({ writes: length, survivals: clean.machine.survivals, ...landed });
}

export const POWER_CUT_CONTRACT: PowerCutCheck[] = [
  {
    name: "an edit is recorded or it is not",
    run: (subject) =>
      everyCrashPoint(subject, {
        operation: async ({ ws }) => ws.facade.edit([edit(await ws.facade.project(), "desk", "owner", "me")]),
      }),
  },
  {
    name: "a merging update is not started or it is finished",
    run: (subject) =>
      everyCrashPoint(subject, {
        prepare: async (world) => othersCommit(world, "B"),
        operation: ({ ws }) => ws.facade.update("PreferLocal"),
      }),
  },
  {
    name: "a revert is not started or it is finished",
    run: (subject) => everyCrashPoint(subject, { operation: ({ ws }) => ws.facade.revert() }),
  },
  {
    name: "a commit is not started or it is finished",
    run: (subject) => everyCrashPoint(subject, { operation: ({ ws }) => ws.facade.commit("offline work") }),
  },
  {
    name: "a second update, beside the first one's journal entry, is not started or it is finished",
    run: (subject) =>
      everyCrashPoint(subject, {
        prepare: async (world) => {
          othersCommit(world, "B");
          await world.ws.facade.update("PreferLocal"); // the first entry, already beside the checkpoint
          othersCommit(world, "C");
        },
        operation: ({ ws }) => ws.facade.update("PreferLocal"),
      }),
  },
  {
    name: "a reopen that is cut short reopens as the same workspace",
    async run(subject) {
      // After an update the base is a checkpoint and one journal entry, and the next open may fold them: a checkpoint
      // write and the entry's deletion. Whatever an open writes, a cut inside it must leave the same workspace.
      const prepared = async () => {
        const world = await offlineWorkspace(subject);
        othersCommit(world, "B");
        await world.ws.facade.update("PreferLocal");
        const expected = await observe(world.ws);
        world.ws.dispose();
        return { world, expected };
      };
      const clean = await prepared();
      clean.world.machine.cutAt(Infinity);
      (await boot(clean.world.machine, clean.world.server, subject.engine)).dispose();
      const length = clean.world.machine.writes();
      assertTrue(
        length > 0,
        "the reopen wrote nothing to the stores, so there was nothing to cut: is the machine counting their writes?",
      );
      let held = 0;
      for (const survival of clean.world.machine.survivals) {
        for (let k = 0; k <= length; k++) {
          const { world, expected } = await prepared();
          world.machine.cutAt(k);
          await underCut(world.machine, async () => (await boot(world.machine, world.server, subject.engine)).dispose());
          await world.machine.restart(survival);
          const at = `power cut at write ${k} of ${length} of a reopen, medium came back as "${survival}"`;
          const reopened = await reopen(world, subject, at);
          assertEqual(await observe(reopened), expected, `${at}: it reopened as a different workspace`);
          reopened.dispose();
          // The reopen that repaired the cut one wrote too (it finished the fold): what it left has to reopen as well.
          const again = await reopen(world, subject, `${at}, and one reload later`);
          assertEqual(await observe(again), expected, `${at}: the reload after that one found a different workspace`);
          again.dispose();
          held++;
        }
      }
      // Every crash point here lands on the one state there is; it is counted as "after" a finished reopen.
      subject.onSweep?.({ writes: length, survivals: clean.world.machine.survivals, before: 0, after: held });
    },
  },
];
