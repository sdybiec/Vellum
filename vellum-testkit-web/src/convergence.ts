import type { MergeCoreBundle } from "@emf-vellum/client";
import type { EngineBundle } from "./engine.js";
import { MemoryVellumServer } from "./memory-server.js";
import type { TestProject } from "./model.js";
import { conformanceProblems, structuralProblems, type WellFormedRules } from "./well-formed.js";
import { openTestWorkspace, type TestWorkspace } from "./workspace.js";

/**
 * A convergence run for an app's own edits: several users, each a real testkit workspace, make the edits your app
 * makes, go offline and come back in a seeded random order, and are then held to what a multi-user model has to be.
 *
 * <h2>Why an app needs its own</h2>
 * This project's soaks torture the merge with edits of their own invention over a model of their own. They say
 * nothing about <em>your</em> operations over <em>your</em> model: whether the references your app writes survive
 * someone else's delete, whether the pairs you set stay whole, whether an edit your code builds from what one user
 * sees is still valid by the time it reaches the server. Those were where this project's own merge defects were —
 * found by randomized runs, not by the scripted cases written first — and the runs are cheap to have.
 *
 * <h2>What is checked</h2>
 * <ul>
 *   <li><b>Nothing is refused.</b> No edit is rejected when it is recorded, and no sync is refused by the server.</li>
 *   <li><b>A reload changes nothing.</b> A user who reloads holds the same version, the same elements and the same
 *       pending edits. Elements are matched by id: the order of the element list is not part of a model.</li>
 *   <li><b>Everyone drains.</b> Syncing in turn brings every user to the head with nothing pending.</li>
 *   <li><b>Everyone agrees.</b> Each user's project is the server's head.</li>
 *   <li><b>Every version is well-formed</b>, not only the last: no dangling reference, no repeated entry, and — given
 *       the real engine and a schema — nothing the server's own validator objects to.</li>
 * </ul>
 *
 * <h2>What it cannot say</h2>
 * That a merge kept the edit a person would have wanted: both users agreeing on a model in which one of their edits
 * lost is convergence. That anything holds under a policy that asks the user, since the run never answers. And on the
 * stand-in engine, anything about references or lists, which it does not reconcile — pass `engine` for those.
 */

/** One step of a run: a user edits, syncs, or reloads. */
export interface ConvergenceStep {
  kind: "edit" | "sync" | "reload";
  user: number;
  /** For an edit: what seeds its random numbers, so the step draws the same ones whatever steps are dropped around it. */
  salt?: number;
}

/** What the app's edit function is given. */
export interface ConvergenceEditContext {
  /** What this user sees now: the base they last synced plus their own pending edits. */
  project: unknown;
  /** Which user, from 0. */
  user: number;
  /** A seeded random number in [0, 1). Use this and never `Math.random`, or a failure will not reproduce. */
  random(): number;
  /** One of `items`, by {@link random}; undefined when there are none. */
  pick<T>(items: readonly T[]): T | undefined;
}

export interface ConvergenceOptions {
  /** Seeds everything. A failure names it, and the same seed with the same edit function fails the same way. */
  seed: number;
  /** The project every user starts from. */
  initial: unknown;
  /**
   * Your app's edits: the operations one user action produces, given what that user sees. Return `[]` when there is
   * nothing to do. It is called once per edit step, so it should make one action's worth of operations.
   */
  edit(context: ConvergenceEditContext): unknown[] | Promise<unknown[]>;
  /** How many users. Default 3. */
  users?: number;
  /** Rounds of "everyone edits, some sync". Default 6. */
  rounds?: number;
  /** The most edit steps one user takes in a round. Default 3. */
  editsPerRound?: number;
  /** The chance a user syncs at the end of a round; the rest stay offline and diverge further. Default 0.6. */
  syncChance?: number;
  /** The chance a user reloads after editing in a round. Default 0.15. */
  reloadChance?: number;
  /** The merge policy every sync uses. One that decides by itself: `PreferLocal` (the default) or `PreferIncoming`. */
  policy?: string;
  /** The real engine (`loadEngineBundle`). Without it the stand-in merges, which reconciles attribute edits only. */
  engine?: EngineBundle;
  /**
   * An engine of your own in place of both — how this package's tests plant a fault in the stand-in to watch a check
   * fail. Not with `engine`. The server still applies commits with the stand-in model.
   */
  bundle?: MergeCoreBundle;
  /** The project's conformance schema; needs `engine`. Every version is then held to the server's validator too. */
  schema?: unknown;
  /** With a schema: whether the server refuses a commit that breaks it, or records it. Default `record`. */
  conformance?: "record" | "refuse";
  /** Rules the structural check cannot know without a metamodel: which references hold one target, and so on. */
  rules?: WellFormedRules;
  /** Replays these steps instead of planning from the seed — what the shrinker does, and how a failure is rerun. */
  steps?: readonly ConvergenceStep[];
}

/** What a run did and what it found. */
export interface ConvergenceRun {
  seed: number;
  /** The steps taken, replayable through {@link ConvergenceOptions.steps}. */
  steps: ConvergenceStep[];
  /** Everything wrong, in the order found. Empty when the run converged and every version was well-formed. */
  problems: string[];
  /** Versions committed, the seed version not counted. */
  versions: number;
  /** Operations the edit function produced and the workspaces recorded. */
  operations: number;
}

const PROJECT = "convergence";

/** A seeded PRNG (mulberry32), the one this project's soaks use. */
function rngFor(seed: number): () => number {
  let a = seed >>> 0;
  return () => {
    a |= 0;
    a = (a + 0x6d2b79f5) | 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

function shuffled<T>(random: () => number, items: readonly T[]): T[] {
  const out = items.slice();
  for (let i = out.length - 1; i > 0; i--) {
    const j = Math.floor(random() * (i + 1));
    [out[i], out[j]] = [out[j]!, out[i]!];
  }
  return out;
}

/** The steps a seed plans: each round every user edits (and may reload), then some of them sync. */
export function planConvergence(options: ConvergenceOptions): ConvergenceStep[] {
  const random = rngFor(options.seed);
  const users = options.users ?? 3;
  const steps: ConvergenceStep[] = [];
  for (let round = 0; round < (options.rounds ?? 6); round++) {
    const order = shuffled(random, Array.from({ length: users }, (_, i) => i));
    for (const user of order) {
      const edits = 1 + Math.floor(random() * (options.editsPerRound ?? 3));
      for (let k = 0; k < edits; k++) steps.push({ kind: "edit", user, salt: Math.floor(random() * 0x7fffffff) });
      if (random() < (options.reloadChance ?? 0.15)) steps.push({ kind: "reload", user });
    }
    for (const user of order) if (random() < (options.syncChance ?? 0.6)) steps.push({ kind: "sync", user });
  }
  return steps;
}

/** Key order inside an element is not meaning; the order of a list is. Elements are a set, so they sort by id. */
function canonical(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(canonical);
  if (value && typeof value === "object") {
    const out: Record<string, unknown> = {};
    for (const key of Object.keys(value).sort()) out[key] = canonical((value as Record<string, unknown>)[key]);
    return out;
  }
  return value;
}

function elementsById(project: unknown): Map<string, string> {
  const elements = ((project as { elements?: Array<{ id: string }> } | null)?.elements ?? []) as Array<{ id: string }>;
  return new Map(elements.map((e) => [e.id, JSON.stringify(canonical(e))] as const));
}

/** Where `mine` and `head` differ, as the first few elements that do; null when they are the same model. */
function difference(mine: unknown, head: unknown): string | null {
  const a = elementsById(mine);
  const b = elementsById(head);
  const differing = [...new Set([...a.keys(), ...b.keys()])].filter((id) => a.get(id) !== b.get(id)).sort();
  if (differing.length === 0) return null;
  const shown = differing.slice(0, 3).map((id) => `${id}: has ${a.get(id) ?? "nothing"}, head has ${b.get(id) ?? "nothing"}`);
  return `${shown.join("; ")}${differing.length > 3 ? `; and ${differing.length - 3} more` : ""}`;
}

const message = (error: unknown) => (error instanceof Error ? error.message : String(error));

/** Runs one plan and reports what it found. It does not throw for a problem in the model: it lists it. */
export async function runConvergence(options: ConvergenceOptions): Promise<ConvergenceRun> {
  const users = options.users ?? 3;
  const policy = options.policy ?? "PreferLocal";
  const steps = (options.steps ?? planConvergence(options)).map((step) => ({ ...step }));
  const problems: string[] = [];
  const server = new MemoryVellumServer(
    options.engine ? { engine: options.engine, conformance: options.conformance ?? "record" } : {},
  );
  server.seedProject(PROJECT, options.initial as TestProject, options.schema !== undefined ? { schema: options.schema } : {});
  const workspaces: TestWorkspace[] = [];
  for (let i = 0; i < users; i++) {
    workspaces.push(
      await openTestWorkspace({
        projectId: PROJECT,
        server,
        author: `user-${i}`, // so a broken version names who committed it
        ...(options.engine ? { engine: options.engine } : {}),
        ...(options.bundle ? { bundle: options.bundle } : {}),
      }),
    );
  }
  let operations = 0;

  // Elements are compared by id, not by their place in the list: element order is not part of a model (Vellum's
  // ProjectDigest holds elements as an identity set), and a correct reload can list them in another order.
  const observe = async (ws: TestWorkspace) =>
    JSON.stringify({
      version: await ws.facade.baseVersion(),
      project: [...elementsById(await ws.facade.project())].sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0)),
      pending: await ws.facade.pending(),
    });

  /**
   * Brings the user up to date and pushes what they have: a commit that merges first if the server moved, or, with
   * nothing to commit, an update — otherwise a user who only reads would never see anyone else's edits until the
   * drain. A refusal or an unanswered conflict is a problem.
   */
  const sync = async (user: number, at: string): Promise<boolean> => {
    try {
      if (!(await workspaces[user]!.facade.hasPending())) {
        await workspaces[user]!.facade.update(policy);
        return true;
      }
      const outcome = await workspaces[user]!.facade.commitWithRebase(`user-${user}`, policy);
      if (outcome.phase === "update") {
        problems.push(`${at}: user-${user}'s merge stopped on a conflict (${outcome.update.status}) — the run cannot answer one; use a policy that decides`);
        return false;
      }
      return true;
    } catch (error) {
      problems.push(`${at}: user-${user}'s sync was refused: ${message(error)}`);
      return false;
    }
  };

  let healthy = true;
  for (let n = 0; n < steps.length && healthy; n++) {
    const step = steps[n]!;
    const ws = workspaces[step.user];
    if (!ws) continue; // a step for a user this run does not have: a plan replayed with fewer users
    const at = `step ${n + 1} of ${steps.length}`;
    if (step.kind === "edit") {
      const random = rngFor((options.seed ^ (step.salt ?? 0)) >>> 0);
      let ops: unknown[];
      try {
        ops = await options.edit({
          project: await ws.facade.project(),
          user: step.user,
          random,
          pick: (items) => (items.length === 0 ? undefined : items[Math.floor(random() * items.length)]),
        });
      } catch (error) {
        throw new Error(`${at}: the edit function threw for user-${step.user}: ${message(error)}`);
      }
      if (ops.length === 0) continue;
      try {
        await ws.facade.edit(ops);
        operations += ops.length;
      } catch (error) {
        problems.push(`${at}: user-${step.user}'s edit was not accepted: ${message(error)} — the operations were ${JSON.stringify(ops)}`);
        healthy = false;
      }
    } else if (step.kind === "reload") {
      const before = await observe(ws);
      ws.dispose();
      workspaces[step.user] = await ws.reopen();
      if ((await observe(workspaces[step.user]!)) !== before) {
        problems.push(`${at}: user-${step.user}'s workspace was not the same after a reload`);
        healthy = false;
      }
    } else {
      healthy = await sync(step.user, at);
    }
  }

  if (healthy) {
    // Drain: everyone syncs in turn until all of them are at the head with nothing pending.
    let drained = false;
    for (let pass = 0; pass < 20 && healthy && !drained; pass++) {
      for (let user = 0; user < users && healthy; user++) {
        const ws = workspaces[user]!;
        try {
          await ws.facade.update(policy);
        } catch (error) {
          problems.push(`draining: user-${user}'s update failed: ${message(error)}`);
          healthy = false;
          break;
        }
        if (await ws.facade.hasPending()) healthy = await sync(user, "draining");
      }
      drained = healthy;
      for (const ws of workspaces) {
        drained &&= (await ws.facade.baseVersion()) === server.head(PROJECT) && !(await ws.facade.hasPending());
      }
    }
    if (healthy && !drained) problems.push("the users did not drain to one head with nothing pending in 20 passes");
    if (healthy && drained) {
      const head = server.state(PROJECT);
      for (let user = 0; user < users; user++) {
        const differs = difference(await workspaces[user]!.facade.project(), head);
        if (differs) problems.push(`user-${user} does not hold the head: ${differs}`);
      }
    }
  }

  // Every committed version, whatever happened above: a version that was broken and later repaired was still served.
  const rows = server.historyRows(PROJECT);
  for (const row of rows) {
    const state = server.state(PROJECT, row.id);
    const found = structuralProblems(state, options.rules);
    if (options.engine && options.schema !== undefined) found.push(...conformanceProblems(options.engine, state, options.schema));
    if (found.length > 0) {
      problems.push(`version ${row.id}${row.author ? `, committed by ${row.author}` : ""}, is not well-formed: ${found.slice(0, 3).join("; ")}`);
      break; // the first broken version is the one to look at; later ones mostly inherit it
    }
  }
  for (const ws of workspaces) ws.dispose();
  return { seed: options.seed, steps, problems, versions: rows.length - 1, operations };
}

/**
 * The smallest plan that still fails, by delta debugging: drop a chunk of steps, keep the rest if the run still has a
 * problem, and refine. An edit step keeps its own random numbers when others are dropped, so the edit function is
 * asked the same question of whatever model is then in front of it.
 */
export async function shrinkConvergence(options: ConvergenceOptions, failing: readonly ConvergenceStep[]): Promise<ConvergenceStep[]> {
  const fails = async (steps: ConvergenceStep[]) => {
    try {
      return (await runConvergence({ ...options, steps })).problems.length > 0;
    } catch {
      return false; // the edit function could not act on this plan's model: not the failure being minimized
    }
  };
  let current = failing.slice();
  let granularity = 2;
  while (current.length > 1) {
    const chunk = Math.ceil(current.length / granularity);
    let reduced = false;
    for (let i = 0; i < current.length; i += chunk) {
      const complement = current.slice(0, i).concat(current.slice(i + chunk));
      if (complement.length > 0 && complement.length < current.length && (await fails(complement))) {
        current = complement;
        granularity = Math.max(granularity - 1, 2);
        reduced = true;
        break;
      }
    }
    if (!reduced) {
      if (granularity >= current.length) break;
      granularity = Math.min(current.length, granularity * 2);
    }
  }
  return current;
}

/**
 * Runs each seed and throws on the first that has a problem, with the seed, the problems, and the smallest plan that
 * still fails — ready to paste back as `steps`. Returns every run when all of them converge.
 */
export async function expectConvergence(
  options: Omit<ConvergenceOptions, "seed" | "steps"> & { seeds: readonly number[] },
): Promise<ConvergenceRun[]> {
  const { seeds, ...rest } = options;
  const runs: ConvergenceRun[] = [];
  for (const seed of seeds) {
    const run = await runConvergence({ ...rest, seed });
    if (run.problems.length > 0) {
      const smallest = await shrinkConvergence({ ...rest, seed }, run.steps);
      const again = await runConvergence({ ...rest, seed, steps: smallest });
      throw new Error(
        `seed ${seed} did not converge (${run.steps.length} steps, ${run.versions} versions):\n` +
          run.problems.map((p) => `  - ${p}`).join("\n") +
          `\nthe smallest plan that still fails has ${smallest.length} step(s):\n` +
          again.problems.map((p) => `  - ${p}`).join("\n") +
          `\nrerun it with { seed: ${seed}, steps: ${JSON.stringify(smallest)} }`,
      );
    }
    runs.push(run);
  }
  return runs;
}
