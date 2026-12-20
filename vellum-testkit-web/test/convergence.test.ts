import { describe, expect, it } from "vitest";
import type { MergeCoreBundle, WorkspaceSession } from "@emf-vellum/client";
import {
  MemoryMergeCoreBundle,
  edit,
  expectConvergence,
  planConvergence,
  project,
  runConvergence,
  shrinkConvergence,
  type ConvergenceEditContext,
  type ConvergenceStep,
  type TestProject,
} from "../src/index.js";

/**
 * The convergence harness on the stand-in engine: what it plans, that it is reproducible, and — since a harness every
 * app passes proves nothing — that an app with a bug in its edits is told so, with a plan small enough to read.
 */

const SEED_PROJECT = () =>
  project({ book: { title: "orig", pages: "100" }, shelf: { label: "A" }, desk: { owner: "nobody" } });

/** A sound app: it edits one attribute of one element, anchored on what the user sees. */
const soundApp = ({ project: seen, pick, random, user }: ConvergenceEditContext) => {
  const element = pick((seen as TestProject).elements)!;
  const feature = pick(Object.keys(element.attributes))!;
  return [edit(seen, element.id, feature, `u${user}-${Math.floor(random() * 1000)}`)];
};

/** The same app with one bad action in five: it points an element at something that was never created. */
const appThatPointsAtNothing = (context: ConvergenceEditContext) =>
  context.random() < 0.2
    ? [{ op: "singleRef", element: "book", feature: "shelvedOn", bidirectional: false, opposite: null, oldValue: null, newValue: "ghost" }]
    : soundApp(context);

describe("a convergence run", () => {
  it("converges a sound app over many seeds, and really ran: edits, versions, reloads, offline users", async () => {
    const runs = await expectConvergence({ seeds: [1, 2, 3, 4, 5, 6, 7, 8], initial: SEED_PROJECT(), edit: soundApp });
    expect(runs.map((r) => r.problems)).toEqual(runs.map(() => []));
    for (const run of runs) {
      expect(run.operations, `seed ${run.seed}`).toBeGreaterThanOrEqual(18); // 6 rounds x 3 users x at least 1 edit
      expect(run.versions, `seed ${run.seed}`).toBeGreaterThanOrEqual(3);
    }
    const kinds = new Set(runs.flatMap((r) => r.steps.map((s) => s.kind)));
    expect([...kinds].sort()).toEqual(["edit", "reload", "sync"]);
    // Somebody stayed offline through a round in which somebody else synced: that is the divergence being tested.
    const stayedOffline = runs.some((run) => {
      const syncs = run.steps.filter((s) => s.kind === "sync").length;
      return syncs > 0 && syncs < 6 * 3;
    });
    expect(stayedOffline).toBe(true);
  });

  it("plans the same steps for the same seed, and different ones for another", () => {
    const options = { initial: SEED_PROJECT(), edit: soundApp };
    expect(planConvergence({ ...options, seed: 7 })).toEqual(planConvergence({ ...options, seed: 7 }));
    expect(planConvergence({ ...options, seed: 7 })).not.toEqual(planConvergence({ ...options, seed: 8 }));
    expect(planConvergence({ ...options, seed: 7, users: 5, rounds: 2 }).every((s) => s.user < 5)).toBe(true);
  });

  it("reproduces: the same seed finds the same problems at the same steps", async () => {
    const options = { seed: 3, initial: SEED_PROJECT(), edit: appThatPointsAtNothing };
    const first = await runConvergence(options);
    const second = await runConvergence(options);
    expect(first.problems.length).toBeGreaterThan(0);
    expect(second).toEqual(first);
  });

  it("tells an app that points at nothing which version broke, and by whom", async () => {
    const run = await runConvergence({ seed: 3, initial: SEED_PROJECT(), edit: appThatPointsAtNothing });
    expect(run.problems).toHaveLength(1);
    expect(run.problems[0]).toMatch(/^version v\d+, committed by user-\d, is not well-formed: book references absent ghost$/);
  });

  it("shrinks that failure to the one edit that caused it", async () => {
    const options = { seed: 3, initial: SEED_PROJECT(), edit: appThatPointsAtNothing };
    const full = await runConvergence(options);
    const smallest = await shrinkConvergence(options, full.steps);
    expect(full.steps.length).toBeGreaterThan(20);
    // One step, not two: every run ends by draining, so the sync that carried the edit to the server is not needed.
    expect(smallest.map((s) => s.kind)).toEqual(["edit"]);
    // The smallest plan fails by itself, and shrinking is deterministic.
    expect((await runConvergence({ ...options, steps: smallest })).problems).toHaveLength(1);
    expect(await shrinkConvergence(options, full.steps)).toEqual(smallest);
  });

  it("brings a user with nothing to commit up to date when they sync, so a reader sees what others wrote", async () => {
    const seen: string[] = [];
    const run = await runConvergence({
      seed: 1,
      users: 2,
      initial: SEED_PROJECT(),
      edit: ({ project: view, user }) => {
        if (user === 0) return [edit(view, "desk", "owner", "user-0")];
        seen.push((view as TestProject).elements.find((e) => e.id === "desk")!.attributes.owner!.v as string);
        return [];
      },
      steps: [{ kind: "edit", user: 0, salt: 1 }, { kind: "sync", user: 0 }, { kind: "sync", user: 1 }, { kind: "edit", user: 1, salt: 2 }],
    });
    expect(run.problems).toEqual([]);
    expect(seen).toEqual(["user-0"]);
  });

  it("never shrinks to a plan the edit function cannot run: a throw is not the failure being minimized", async () => {
    // User 0 marks the desk ready. User 1's action needs that — it throws without it, as an app's code would on a
    // missing selection — and has the bug. User 2 is noise. Dropping anything user 1 depends on makes the plan
    // throw rather than fail, and a shrinker that took a throw for a failure would hand back that plan.
    const app = (context: ConvergenceEditContext) => {
      const desk = (context.project as TestProject).elements.find((e) => e.id === "desk")!;
      if (context.user === 0) return desk.attributes.owner!.v === "ready" ? [] : [edit(context.project, "desk", "owner", "ready")];
      if (context.user === 2) return soundApp({ ...context, project: project({ shelf: { label: "A" } }) });
      if (desk.attributes.owner!.v !== "ready") throw new Error("the desk is not ready");
      return [{ op: "singleRef", element: "book", feature: "shelvedOn", bidirectional: false, opposite: null, oldValue: null, newValue: "ghost" }];
    };
    const needed: ConvergenceStep[] = [
      { kind: "edit", user: 0, salt: 1 },
      { kind: "sync", user: 0 },
      { kind: "sync", user: 1 },
      { kind: "edit", user: 1, salt: 2 },
    ];
    const noise = (salt: number): ConvergenceStep[] => [{ kind: "edit", user: 2, salt }, { kind: "sync", user: 2 }, { kind: "reload", user: 2 }];
    const steps = [...noise(10), needed[0]!, ...noise(11), needed[1]!, needed[2]!, ...noise(12), needed[3]!, ...noise(13)];
    const options = { seed: 1, initial: SEED_PROJECT(), edit: app };
    expect((await runConvergence({ ...options, steps })).problems.join("\n")).toMatch(/book references absent ghost/);
    const smallest = await shrinkConvergence(options, steps);
    expect(smallest).toEqual(needed);
    expect((await runConvergence({ ...options, steps: smallest })).problems.join("\n")).toMatch(/book references absent ghost/);
  });

  it("fails an expectation with the seed, the problem, and a plan to paste back", async () => {
    const failure = await expectConvergence({ seeds: [1, 2, 3], initial: SEED_PROJECT(), edit: appThatPointsAtNothing })
      .then(() => null, (error: Error) => error.message);
    expect(failure).toMatch(/^seed \d did not converge \(\d+ steps, \d+ versions\):/);
    expect(failure).toMatch(/book references absent ghost/);
    expect(failure).toMatch(/the smallest plan that still fails has 1 step\(s\)/);
    const pasted = /rerun it with \{ seed: (\d+), steps: (\[.*\]) \}/.exec(failure!)!;
    const rerun = await runConvergence({
      seed: Number(pasted[1]),
      steps: JSON.parse(pasted[2]!),
      initial: SEED_PROJECT(),
      edit: appThatPointsAtNothing,
    });
    expect(rerun.problems[0]).toMatch(/book references absent ghost/);
  });

  it("says a policy that asks the user cannot be run, instead of hanging on the question", async () => {
    // Everyone rewrites the one title, so the first stale sync meets a hard conflict.
    const run = await runConvergence({
      seed: 1,
      initial: SEED_PROJECT(),
      policy: "AbortOnHardConflict",
      edit: ({ project: seen, user, random }) => [edit(seen, "book", "title", `u${user}-${random()}`)],
    });
    expect(run.problems[0]).toMatch(/user-\d's merge stopped on a conflict \(ABORTED\) — the run cannot answer one/);
  });

  it("gives an edit step the same random numbers whatever steps are dropped around it", async () => {
    // What makes a shrunk plan mean anything: the surviving steps ask the edit function the same question.
    const draws = new Map<string, number[]>();
    const recording = (label: string) => (context: ConvergenceEditContext) => {
      draws.set(label, [...(draws.get(label) ?? []), context.random(), context.random()]);
      return [];
    };
    const plan = planConvergence({ seed: 5, initial: SEED_PROJECT(), edit: soundApp }).filter((step) => step.kind === "edit");
    await runConvergence({ seed: 5, initial: SEED_PROJECT(), edit: recording("all"), steps: plan });
    await runConvergence({ seed: 5, initial: SEED_PROJECT(), edit: recording("last"), steps: plan.slice(-1) });
    expect(draws.get("last")).toEqual(draws.get("all")!.slice(-2));
    expect(new Set(draws.get("all")).size).toBe(draws.get("all")!.length); // and no two steps share a stream
  });

  it("stops at an edit function that throws, naming the step and the user", async () => {
    const boom = () => {
      throw new Error("no element selected");
    };
    await expect(runConvergence({ seed: 1, initial: SEED_PROJECT(), edit: boom })).rejects.toThrow(
      /^step 1 of \d+: the edit function threw for user-\d: no element selected$/,
    );
  });

  it("treats an edit function with nothing to do as nothing, not as a problem", async () => {
    const run = await runConvergence({ seed: 1, initial: SEED_PROJECT(), edit: () => [] });
    expect(run).toMatchObject({ problems: [], versions: 0, operations: 0 });
  });
});

/** The stand-in engine with one method of its sessions replaced: correct about everything else. */
function standInWith(fault: (inner: WorkspaceSession) => Partial<WorkspaceSession>): MergeCoreBundle {
  const real = new MemoryMergeCoreBundle();
  const wrap = (inner: WorkspaceSession): WorkspaceSession => {
    const overrides = fault(inner);
    return new Proxy(inner, {
      get(target, prop) {
        if (prop in overrides) return (overrides as Record<PropertyKey, unknown>)[prop];
        const value = Reflect.get(target, prop);
        return typeof value === "function" ? value.bind(target) : value;
      },
    });
  };
  return new Proxy(real, {
    get(target, prop) {
      if (prop === "openSession") return (...args: Parameters<MergeCoreBundle["openSession"]>) => wrap(target.openSession(...args));
      const value = Reflect.get(target, prop);
      return typeof value === "function" ? value.bind(target) : value;
    },
  });
}

describe("a convergence run is watched finding what it claims to check", () => {
  const options = { initial: SEED_PROJECT(), edit: soundApp };

  it("a version that was broken and later repaired is still reported: head alone would have hidden it", async () => {
    // One user points the book at nothing and syncs, then takes it back and syncs. Head is clean; v2 was served.
    const pointThenRepent = ({ project: seen }: ConvergenceEditContext) => {
      const book = (seen as { elements: Array<{ id: string; references?: Record<string, string[] | string> }> }).elements.find((e) => e.id === "book")!;
      const pointing = JSON.stringify(book.references ?? {}).includes("ghost");
      return [{ op: "singleRef", element: "book", feature: "shelvedOn", bidirectional: false, opposite: null, oldValue: pointing ? "ghost" : null, newValue: pointing ? null : "ghost" }];
    };
    const steps = [
      { kind: "edit", user: 0, salt: 1 },
      { kind: "sync", user: 0 },
      { kind: "edit", user: 0, salt: 2 },
      { kind: "sync", user: 0 },
    ] as const;
    const run = await runConvergence({ seed: 1, users: 1, initial: SEED_PROJECT(), edit: pointThenRepent, steps });
    expect(run.versions).toBe(2);
    expect(run.problems).toEqual(["version v2, committed by user-0, is not well-formed: book references absent ghost"]);
  });

  it("an engine that moves to the head without applying what came in: the user does not hold the head", async () => {
    const bundle = standInWith((inner) => ({
      applyIncoming: (_incoming: string, policy: string, head: string) => inner.applyIncoming("[]", policy, head),
    }));
    // With reloads the run notices sooner and differently: a reload rebuilds the base properly, and no longer matches.
    const withReloads = await runConvergence({ ...options, seed: 2, bundle });
    expect(withReloads.problems.join("\n")).toMatch(/workspace was not the same after a reload/);
    const run = await runConvergence({ ...options, seed: 2, reloadChance: 0, bundle });
    expect(run.problems.join("\n")).toMatch(/user-\d does not hold the head: \w+: has \{.*\}, head has \{.*\}/);
  });

  it("an engine that loses a sync when the base is rebuilt: a reload is not the same workspace", async () => {
    const bundle = standInWith((inner) => ({
      advanceBase: (_ops: string, version: string) => inner.advanceBase!("[]", version),
    }));
    const failing = [1, 2, 3, 4, 5, 6].map((seed) => runConvergence({ ...options, seed, reloadChance: 0.5, bundle }));
    const problems = (await Promise.all(failing)).flatMap((run) => run.problems);
    expect(problems.join("\n")).toMatch(/user-\d's workspace was not the same after a reload/);
  });

  it("an engine that always has something pending: the users never drain, and the run says so and stops", async () => {
    const bundle = standInWith(() => ({ hasPending: () => true }));
    const run = await runConvergence({ ...options, seed: 1, bundle });
    expect(run.problems.join("\n")).toMatch(/did not drain to one head with nothing pending in 20 passes/);
  });
});
