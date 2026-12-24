// A release run that failed part-way is finished by re-running it: tools/release-resume.mjs decides what the re-run
// does with the tag and the packages the failed attempt left behind. release.yml can only run on GitHub, so this is
// where those decisions are exercised, the tag ones against a real git remote.
import { execFileSync, spawnSync } from "node:child_process";
import { chmodSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { afterEach, beforeEach, describe, expect, it } from "vitest";
// @ts-expect-error a plain .mjs tool with no declarations
import { decideTag, publishedFrom, reactorModules, remainingModules } from "../../tools/release-resume.mjs";

const REPO = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
const TOOL = join(REPO, "tools/release-resume.mjs");

describe("the tag", () => {
  const at = { tag: "v9.9.9", commit: "aaa" };

  it("is created when there is none, on any attempt", () => {
    expect(decideTag({ ...at, tagCommit: null, attempt: 1 }).action).toBe("create");
    expect(decideTag({ ...at, tagCommit: null, attempt: 2 }).action).toBe("create");
  });

  it("is accepted on this commit by a re-run only", () => {
    expect(decideTag({ ...at, tagCommit: "aaa", attempt: 2 }).action).toBe("resume");
    expect(decideTag({ ...at, tagCommit: "aaa", attempt: 1 })).toMatchObject({ action: "refuse" });
    expect(decideTag({ ...at, tagCommit: "aaa", attempt: NaN })).toMatchObject({ action: "refuse" });
  });

  it("is refused on another commit, even by a re-run", () => {
    expect(decideTag({ ...at, tagCommit: "bbb", attempt: 2 })).toMatchObject({ action: "refuse" });
  });
});

describe.skipIf(process.platform === "win32")("the tag step against a real remote", () => {
  let dir: string;
  const git = (...args: string[]) => execFileSync("git", ["-C", join(dir, "work"), ...args], { encoding: "utf8" }).trim();
  const run = (command: string, attempt: number, runs = 0) => {
    const r = spawnSync("node", [TOOL, command], {
      cwd: join(dir, "work"),
      encoding: "utf8",
      env: {
        ...process.env, PATH: `${dir}:${process.env.PATH}`, TAG: "v9.9.9", GITHUB_SHA: git("rev-parse", "HEAD"),
        GITHUB_REPOSITORY: "o/r", GITHUB_RUN_ATTEMPT: String(attempt), CI_RUNS: String(runs), GH_LOG: join(dir, "gh.log"),
      },
    });
    return { status: r.status, said: r.stdout + r.stderr };
  };
  const remoteTag = () => git("ls-remote", "origin", "refs/tags/v9.9.9^{}").split("\t")[0];
  const dispatches = () => readFileSync(join(dir, "gh.log"), "utf8").split("\n").filter((l) => l.includes("dispatches")).length;

  beforeEach(() => {
    dir = mkdtempSync(join(tmpdir(), "vellum-release-resume-"));
    execFileSync("git", ["init", "-q", "--bare", join(dir, "remote")]);
    execFileSync("git", ["init", "-q", join(dir, "work")]);
    git("config", "user.name", "t");
    git("config", "user.email", "t@example.invalid");
    git("config", "commit.gpgsign", "false");
    git("config", "tag.gpgsign", "false");
    git("remote", "add", "origin", join(dir, "remote"));
    git("commit", "-q", "--allow-empty", "-m", "one");
    writeFileSync(join(dir, "gh.log"), "");
    writeFileSync(join(dir, "gh"), '#!/bin/sh\necho "$@" >> "$GH_LOG"\ncase "$*" in *runs*) echo "$CI_RUNS";; esac\n');
    chmodSync(join(dir, "gh"), 0o755);
  });
  afterEach(() => rmSync(dir, { recursive: true, force: true }));

  it("creates the tag and starts ci, then a re-run carries on without doing either again", () => {
    expect(run("tag", 1).status).toBe(0);
    expect(remoteTag()).toBe(git("rev-parse", "HEAD"));
    expect(dispatches()).toBe(1);

    // The re-run is a fresh checkout, which has no local tag.
    git("tag", "-d", "v9.9.9");
    const again = run("tag", 2, 1);
    expect(again.said).toContain("already on this commit");
    expect(again.status).toBe(0);
    expect(dispatches()).toBe(1);
  });

  it("starts ci on a re-run when the first attempt stopped between the tag and that", () => {
    run("tag", 1);
    run("tag", 2, 0);
    expect(dispatches()).toBe(2);
  });

  it("refuses a fresh run for a tag that exists, and says how to finish the old one", () => {
    run("tag", 1);
    const fresh = run("check", 1);
    expect(fresh.status).toBe(1);
    expect(fresh.said).toContain("Re-run failed jobs");
  });

  it("refuses a tag on another commit", () => {
    run("tag", 1);
    git("commit", "-q", "--allow-empty", "-m", "two");
    expect(run("tag", 2).status).toBe(1);
    expect(remoteTag()).toBe(git("rev-parse", "HEAD~1"));
  });

  it("does not take an unreachable remote for a missing tag", () => {
    git("remote", "set-url", "origin", join(dir, "nowhere"));
    expect(run("check", 1).status).toBe(1);
  });
});

describe("the packages", () => {
  const modules = [{ module: ".", artifactId: "parent" }, { module: "core", artifactId: "core" }, { module: "x/y", artifactId: "y" }];
  const files = (a: string) => (a === "parent" ? ["parent.pom"] : [`${a}.pom`, `${a}.jar`]);
  const on = (...there: string[]) => async (_: string, f: string) => there.includes(f);

  it("deploys only the modules that are not there", async () => {
    expect(await remainingModules(modules, files, on())).toEqual({ remaining: [".", "core", "x/y"], done: [] });
    expect(await remainingModules(modules, files, on("parent.pom", "core.pom", "core.jar")))
      .toEqual({ remaining: ["x/y"], done: [".", "core"] });
  });

  it("stops at a module that is there in part, naming what is missing", async () => {
    await expect(remainingModules(modules, files, on("core.pom"))).rejects.toThrow(/core \(missing core\.jar\)/);
  });

  it("stops at a module that installed nothing, which would otherwise read as already done", async () => {
    await expect(remainingModules(modules, () => [], on())).rejects.toThrow(/installed nothing/);
  });

  it("takes only 404 for a no", () => {
    expect(publishedFrom(200, "u")).toBe(true);
    expect(publishedFrom(404, "u")).toBe(false);
    for (const s of [401, 403, 429, 500]) expect(() => publishedFrom(s, "u")).toThrow(/could not ask/);
  });

  it("finds the default reactor's modules, and none a profile adds", () => {
    const found = reactorModules(REPO).map((m: { module: string }) => m.module);
    expect(found).toContain(".");
    expect(found).toContain("repository-core");
    expect(found).not.toContain("vellum-engine-mergecore");
    expect(found.length).toBeGreaterThan(20);
  });
});
