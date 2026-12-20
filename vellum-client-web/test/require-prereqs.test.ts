import { afterEach, describe, expect, it, vi } from "vitest";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

/**
 * **`requirePrereqs` — the one production caller of `staleArtifacts`, and the layer that decides what a
 * container's shortcomings mean.**
 *
 * Every browser tier calls it first, and it answers one of four ways: skip, fail, warn-and-continue, or return.
 * The previous entry closed the composition below it and named this as still asserted by nothing.
 *
 * <h2>The assertion that matters is that the two exits stay apart, and that neither becomes zero</h2>
 *
 * Missing exits {@code SKIP} (2); stale exits 1. Both fail CI — deliberately, and the convention is stated in
 * `run-spa-two-client.mjs`: *"A human running this by hand reads the SKIP: line and does not look at the code;
 * CI reads only the code, and a skip there means the workflow's build steps did not produce what they claim to
 * — which must not read as a pass."* So the distinction is for the person reading the log, and the codes are
 * the part a refactor can quietly collapse.
 *
 * <p>**Zero is the one that would be a disaster.** A prerequisite branch that returned instead of exiting, or
 * exited 0, would run the tier against a missing or stale artifact and report a green result about code that is
 * not in the tree — the whole failure the freshness apparatus exists for, arrived at through the gate that
 * guards it. That is asserted on its own rather than inferred from the two cases below.
 *
 * <h2>Mocks, and what keeps them honest</h2>
 *
 * This container has a built dist and a built bundle, so the missing branch cannot be reached without making
 * `existsSync` lie, and the stale branch cannot be reached without making a rule report staleness. Both are
 * mocked. The falsifications are what make these tests claims about the code rather than about the mocks:
 * swapping the two exit codes reddens exactly the two cases that name them, and deleting the lenient branch
 * reddens exactly the override case.
 */
const state = vi.hoisted(() => ({
  absent: [] as string[],
  stale: [] as { what: string; source: string; hint: string }[],
}));

vi.mock("node:fs", async (importOriginal) => {
  const real = await importOriginal<typeof import("node:fs")>();
  return {
    ...real,
    existsSync: (path: string) => (state.absent.some((a) => String(path).includes(a)) ? false : real.existsSync(path)),
  };
});

vi.mock("../../vellum-engine-mergecore/parity/freshness.mjs", async (importOriginal) => {
  const real = await importOriginal<Record<string, unknown>>();
  return {
    ...real,
    dependencyDistStaleness: () => state.stale,
    serverDistStaleness: () => null,
    engineBundleStaleness: () => null,
  };
});

/** Runs `requirePrereqs`, returning the exit code it asked for (or null when it returned normally) and the log. */
async function run(options: { reads?: string[] } = {}) {
  vi.resetModules();
  const lines: string[] = [];
  const log = vi.spyOn(console, "log").mockImplementation((...args: unknown[]) => void lines.push(args.join(" ")));
  // A sentinel throw, because the real process.exit does not return and the code after a `need` failure must
  // not run. A mock that merely records would let execution fall through into branches the real call prevents.
  const exit = vi.spyOn(process, "exit").mockImplementation(((code?: number) => {
    throw new ExitCalled(code ?? 0);
  }) as never);
  try {
    // @ts-expect-error — untyped .mjs
    const { requirePrereqs } = await import("../e2e/harness.mjs");
    requirePrereqs(options);
    return { code: null as number | null, lines };
  } catch (thrown) {
    if (thrown instanceof ExitCalled) return { code: thrown.code, lines };
    throw thrown;
  } finally {
    log.mockRestore();
    exit.mockRestore();
  }
}

class ExitCalled extends Error {
  constructor(readonly code: number) {
    super(`process.exit(${code})`);
  }
}

/**
 * An absolute `source`, because that is what the real rules produce and what `describe` expects: it renders the
 * path with `relative(REPO_ROOT, source)`, so a repo-relative fixture comes out doubled
 * (`vellum-client-web/vellum-client-web/src/…`). The assertion below therefore also covers the relativising,
 * which is the half that exists because a `/`-spelled literal never matches a `\`-separated Windows path.
 */
const REPO = fileURLToPath(new URL("../../", import.meta.url));
const STALE_DIST = {
  what: "@emf-vellum/react's dist",
  source: join(REPO, "vellum-client-web/src/endpoint.ts"),
  hint: "npm --prefix vellum-react-web run build",
};

afterEach(() => {
  state.absent = [];
  state.stale = [];
  delete process.env.VELLUM_SKIP_FRESHNESS;
});

describe("requirePrereqs", () => {
  it("returns without exiting when everything is present and fresh", async () => {
    const { code } = await run();
    expect(code, "a ready container must reach the tier").toBeNull();
  });

  it("skips with the SKIP code when the server dist is missing, naming the build that produces it", async () => {
    state.absent = ["vellum-server"];
    const { code, lines } = await run();
    expect(code).toBe(2);
    expect(lines.join("\n")).toContain("SKIP: missing");
    expect(lines.join("\n"), "the log has to say how to produce it").toContain("mvn -pl repository-dist -am package");
  });

  it("skips when the engine bundle is missing", async () => {
    state.absent = ["vellum-engine-mergecore/target"];
    const { code, lines } = await run();
    expect(code).toBe(2);
    expect(lines.join("\n")).toContain("mvn -Pweb-engine-mergecore");
  });

  /**
   * The hard failure, and the message is half the point: the javadoc records that a stale server dist cost "a
   * real debugging detour", because a browser calling a route the running server predates reports `no route:
   * POST …` and that reads as a client bug. So the refusal has to name the artifact, the source file that aged
   * it, and the command — which is what `describe` renders.
   */
  it("fails with 1 when something is present but stale, naming artifact, source and command", async () => {
    state.stale = [STALE_DIST];
    const { code, lines } = await run();
    expect(code).toBe(1);
    const log = lines.join("\n");
    expect(log).toContain("STALE: @emf-vellum/react's dist is older than its sources");
    expect(log).toContain("newer: vellum-client-web/src/endpoint.ts");
    expect(log).toContain("rebuild: npm --prefix vellum-react-web run build");
    expect(log, "and the way out, or the reader has to find the variable themselves")
      .toContain("VELLUM_SKIP_FRESHNESS=1");
  });

  /**
   * **The property, rather than the two instances.** The cases above pin the specific codes, so they catch a
   * code changing; what they cannot catch is a prerequisite branch that stops exiting at all — a `return` added
   * for a "harmless" case, or a fourth prerequisite written without the exit. This asserts the invariant every
   * such branch has to satisfy: whatever a prerequisite failure does, it must not let the tier run, and it must
   * not report success.
   */
  it("never lets a tier proceed on a missing or stale artifact, whatever the code", async () => {
    for (const setup of [
      () => { state.absent = ["vellum-server"]; },
      () => { state.absent = ["vellum-engine-mergecore/target"]; },
      () => { state.stale = [STALE_DIST]; },
    ]) {
      state.absent = [];
      state.stale = [];
      setup();
      const { code } = await run();
      expect(code, "a prerequisite failure must stop the tier").not.toBeNull();
      expect(code, "and must not report success -- a zero here runs the tier against the wrong code and "
        + "reports a green result about code that is not in the tree").not.toBe(0);
    }
  });

  it("gives missing and stale different codes, because the log is read by a person", async () => {
    state.absent = ["vellum-server"];
    const missing = (await run()).code;
    state.absent = [];
    state.stale = [STALE_DIST];
    const stale = (await run()).code;
    expect(missing).not.toBe(stale);
  });

  /**
   * The documented escape hatch, for deliberately running an old server against a new client. It must warn
   * rather than refuse — and it must say WARN, because a line that still reads STALE beside a tier that ran
   * anyway is the worst of both.
   */
  it("downgrades a staleness to a warning under VELLUM_SKIP_FRESHNESS and does not exit", async () => {
    process.env.VELLUM_SKIP_FRESHNESS = "1";
    state.stale = [STALE_DIST];
    const { code, lines } = await run();
    expect(code, "the override exists so the tier runs").toBeNull();
    const log = lines.join("\n");
    expect(log).toContain("WARN: @emf-vellum/react's dist is older than its sources");
    expect(log, "a STALE label beside a tier that ran anyway is the worst of both").not.toContain("STALE:");
  });

  it("passes its reads through to the dists rule rather than dropping them", async () => {
    const seen: string[][] = [];
    state.stale = [];
    vi.resetModules();
    // @ts-expect-error — untyped .mjs
    const parity = await import("../../vellum-engine-mergecore/parity/freshness.mjs");
    const spy = vi.spyOn(parity, "dependencyDistStaleness").mockImplementation(((...args: unknown[]) => {
      seen.push(args[0] as string[]);
      return [];
    }) as never);
    try {
      await run({ reads: ["vellum-example-spa"] });
      expect(seen.at(-1)).toEqual(["vellum-example-spa"]);
    } finally {
      spy.mockRestore();
    }
  });
});
