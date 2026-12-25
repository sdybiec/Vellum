import { describe, expect, it } from "vitest";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, utimesSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve, sep } from "node:path";

// Kept on one line: the directive below suppresses the error on the line that follows it, and splitting this
// import across two put the untyped-module error on the second, where nothing covered it.
// @ts-expect-error — plain .mjs loader, shared by the parity harnesses and the tier runner; no types published.
import { REPO_ROOT, engineBundleSources, engineBundleStaleness, linkedPackages, moduleOfJar, serverDistSourceDirs, serverDistStaleness, staleDependencyDists, staleLinkedDists } from "../../vellum-engine-mergecore/parity/freshness.mjs";

/**
 * **The third freshness surface: the `file:`-linked package dists.**
 *
 * The engine bundle and the server dist each refuse loudly when they are behind their sources, naming the file
 * that aged them. The JavaScript dists had no such rule, and the gap had a shape the other two do not: the only
 * way an unbuilt dist announced itself was `Cannot find module '@emf-vellum/svelte'`, which is the *missing* case.
 * A dist that is present but was built before `vellum-client-web/src` last changed let every check that reads it
 * pass against the previous version of the client and say nothing at all.
 *
 * <h2>Why these tests describe graphs instead of making directories stale</h2>
 *
 * `staleLinkedDists` is pure over `{links, source, distAt}`, for `selectBundles`' reason: arranging real
 * directories into each of these states means a build per case, and the rule is then only ever exercised by the
 * states a container happens to be in. A described graph covers the ordering and the propagation in milliseconds.
 * The one thing it cannot cover is the reading of the filesystem, which the last test here does against the real
 * checkout.
 */

/** A package as the rule sees it. `at` values are relative numbers — only their order matters. */
function pkg(dir: string, { links = [] as string[], srcAt = 0, srcPath = `${dir}/src/index.ts`, distAt = null as number | null } = {}) {
  return [dir, { dir, name: `@emf-vellum/${dir}`, links, source: { at: srcAt, path: srcPath }, distAt }] as const;
}

const graph = (...entries: ReturnType<typeof pkg>[]) => new Map(entries as unknown as [string, unknown][]);

describe("staleLinkedDists", () => {
  it("says nothing about a dist built after its own sources", () => {
    const g = graph(pkg("client", { srcAt: 10, distAt: 20 }));
    expect(staleLinkedDists(g, ["client"])).toEqual([]);
  });

  it("names the package, the source file that aged it, and the one command that fixes it", () => {
    const g = graph(pkg("client", { srcAt: 30, srcPath: "client/src/endpoint.ts", distAt: 20 }));
    expect(staleLinkedDists(g, ["client"])).toEqual([
      { what: "@emf-vellum/client's dist", source: "client/src/endpoint.ts", hint: "npm --prefix client run build" },
    ]);
  });

  it("ages a dist when an upstream package's SOURCES moved, not merely when its dist was rebuilt", () => {
    // The adapter's own sources are ancient and its dist is newer than them, so a per-package rule sees nothing.
    // What makes it stale is the client source edit behind it — the exact case that went unnoticed.
    const g = graph(
      pkg("client", { srcAt: 30, srcPath: "client/src/endpoint.ts", distAt: 40 }),
      pkg("svelte", { links: ["client"], srcAt: 10, distAt: 20 }),
    );
    expect(staleLinkedDists(g, ["svelte"]).map((s: { what: string; source: string }) => [s.what, s.source]))
      .toEqual([["@emf-vellum/svelte's dist", "client/src/endpoint.ts"]]);
  });

  it("propagates through a chain, deepest dependency first, so the rebuilds come out runnable in order", () => {
    const g = graph(
      pkg("client", { srcAt: 30, srcPath: "client/src/endpoint.ts", distAt: 20 }),
      pkg("svelte", { links: ["client"], srcAt: 10, distAt: 25 }),
      pkg("app", { links: ["svelte"], srcAt: 10, distAt: 26 }),
    );
    expect(staleLinkedDists(g, ["app"]).map((s: { hint: string }) => s.hint)).toEqual([
      "npm --prefix client run build",
      "npm --prefix svelte run build",
      "npm --prefix app run build",
    ]);
  });

  it("reports each stale dist once, however many paths through the graph reach it", () => {
    const g = graph(
      pkg("client", { srcAt: 30, distAt: 20 }),
      pkg("svelte", { links: ["client"], srcAt: 10, distAt: 40 }),
      pkg("vue", { links: ["client"], srcAt: 10, distAt: 40 }),
      pkg("app", { links: ["svelte", "vue", "client"], srcAt: 10, distAt: 40 }),
    );
    expect(staleLinkedDists(g, ["app"]).map((s: { hint: string }) => s.hint))
      .toEqual(["npm --prefix client run build"]);
  });

  it("leaves an unbuilt dist alone — a consumer of one says `Cannot find module` itself, loudly", () => {
    const g = graph(pkg("client", { srcAt: 30, distAt: null }));
    expect(staleLinkedDists(g, ["client"])).toEqual([]);
  });

  it("checks only what was asked for and its dependencies, not every package in the checkout", () => {
    const g = graph(
      pkg("client", { srcAt: 10, distAt: 20 }),
      pkg("desktop", { links: ["client"], srcAt: 30, distAt: 20 }),
      pkg("svelte", { links: ["client"], srcAt: 10, distAt: 20 }),
    );
    expect(staleLinkedDists(g, ["svelte"])).toEqual([]);
  });

  it("breaks a `file:` cycle rather than recursing until the stack goes", () => {
    const g = graph(
      pkg("a", { links: ["b"], srcAt: 30, distAt: 20 }),
      pkg("b", { links: ["a"], srcAt: 10, distAt: 40 }),
    );
    expect(staleLinkedDists(g, ["a"]).map((s: { hint: string }) => s.hint)).toEqual(["npm --prefix a run build"]);
  });

  it("ignores a `file:` spec that points at nothing, instead of reading it as fresh-at-zero", () => {
    const g = graph(pkg("app", { links: ["gone"], srcAt: 10, distAt: 20 }));
    expect(staleLinkedDists(g, ["app", "gone"])).toEqual([]);
  });
});

describe("staleDependencyDists", () => {
  /**
   * The exclusion that decides whether the guard is usable at all. `vellum-client-web`'s own typecheck and test
   * compile from `src` and never read `dist`; the five `run-spa-*` tiers rebuild `vellum-example-spa/dist`
   * themselves. Checking a dependant's own dist would refuse seven checks that handle the edit correctly, and a
   * guard that cries on a correct tree is a guard somebody turns off.
   */
  it("checks what a package LINKS, never the dist the package builds for itself", () => {
    const g = graph(
      pkg("client", { srcAt: 10, distAt: 20 }),
      pkg("app", { links: ["client"], srcAt: 30, distAt: 20 }),
    );
    expect(staleLinkedDists(g, ["app"])).toHaveLength(1);
    expect(staleDependencyDists(g, ["app"])).toEqual([]);
  });

  it("still reaches a linked dist that is stale", () => {
    const g = graph(
      pkg("client", { srcAt: 30, distAt: 20 }),
      pkg("app", { links: ["client"], srcAt: 10, distAt: 40 }),
    );
    expect(staleDependencyDists(g, ["app"]).map((s: { hint: string }) => s.hint))
      .toEqual(["npm --prefix client run build"]);
  });

  it("says nothing for a package that links nothing, which is how most tiers are left unaffected", () => {
    const g = graph(pkg("client", { srcAt: 30, distAt: 20 }));
    expect(staleDependencyDists(g, ["client", "absent"])).toEqual([]);
  });
});

describe("linkedPackages, against this checkout", () => {
  it("finds the packages by reading the directory, with @emf-vellum/client among them", () => {
    const found = linkedPackages();
    expect(found.get("vellum-client-web").name).toBe("@emf-vellum/client");
    expect(found.get("vellum-client-web").links).toEqual([]);
  });

  /**
   * The claim that makes "derived, not listed" worth anything: a `file:` spec naming a directory this reader does
   * not treat as a package would be an edge the guard cannot follow, and the dist behind it would go unchecked
   * with nothing saying so. The engine bundle's over-refusal is deliberate; an under-refusal here would not be.
   */
  it("resolves every `file:` spec in the checkout to a package it knows", () => {
    const found = linkedPackages();
    const dangling = [...found.values()].flatMap((p: { dir: string; links: string[] }) =>
      p.links.filter((link) => !found.has(link)).map((link) => `${p.dir} -> ${link}`));
    expect(dangling).toEqual([]);
  });

  it("reads at least one real link, so a reader that silently found none would fail here", () => {
    const linked = [...linkedPackages().values()].filter((p: { links: string[] }) => p.links.length > 0);
    expect(linked.length).toBeGreaterThan(0);
  });
});

/**
 * **The second freshness surface, which until now no test could reach.**
 *
 * The ledger entry that declined to test `staleArtifacts` gave a reason — its three computations "are covered by
 * `freshness.test.ts` at the level below" — and that was true of the dist links above and of neither of the
 * other two. The server dist's rule was computed inline in `vellum-client-web/e2e/harness.mjs`, which imports
 * `playwright` from its own `package.json`, so this tier could not import it at all: the surface was untestable
 * by construction and the justification for leaving it so was the thing nothing checked.
 *
 * <h2>Why these tests build a dist instead of describing one</h2>
 *
 * The opposite choice from the described graphs above, for the opposite reason. `staleLinkedDists` is pure over
 * a graph, so a description covers all of it. This rule *is* the filesystem reading — a jar name becomes a
 * module directory becomes an mtime — and that chain is the whole of what can break. A few temp directories
 * with explicit mtimes cost milliseconds and no build, and they cover the part the described form cannot.
 */
/**
 * **A jar-name fixture in a test is a release surface, and this file learned that the expensive way.**
 *
 * `ReleaseGate` derives version-bearing artifact paths from the real artifact ids in the poms, so a literal
 * joining one of those ids to a version reads as a *stated version* that disagrees with the project's. The
 * first version of this block gave the temp-tree fixtures a version of their own and spelled a `-SNAPSHOT`
 * qualifier against a real module name, and it failed the gate in four places —
 * caught by a sweep, invisible to the vitest tier, the typecheck and the docs pass. `CLAUDE.md`'s Releasing
 * section says so already: the gate lists surfaces "including ones its own docstring does not mention (the JS
 * bundle-directory references, **a jar-name fixture in a test**)".
 *
 * <p><b>Stating the current version would have been the wrong fix, and that is the part worth knowing.</b> It
 * passes the gate today — the gate asks whether every stated version *agrees now* — and breaks at the next
 * release, because the bump's Ant half rewrites `vellum-engine-mergecore-*` across `.mjs`/`.ts`/`.js` and
 * `repository-server-*` across `.java`, and nothing rewrites one of our artifact ids inside a `.ts` file. A
 * green gate is necessary and not sufficient for a new release surface; only a bump round trip shows whether
 * anything maintains it.
 *
 * <p>So no fixture here joins one of this project's artifact ids to a version. `widget` and `gadget` are not
 * ours and `9.9.9` tracks nothing, which keeps this file off the surface list altogether — a surface removed
 * needs no tooling to maintain it. The regex under test never looks at the name, so nothing is lost; and the
 * **real** jar names are covered where they cannot go stale, by `serverDistSourceDirs, against this checkout`
 * below, which reads whatever the built dist actually contains and spells no version at all.
 */
describe("moduleOfJar", () => {
  it("maps a packaged jar back to the module that built it", () => {
    expect(moduleOfJar("widget-9.9.9.jar")).toBe("widget");
    // `widget`, not a real module name, for the reason above: this is the qualifier our jars carry during
    // development, and spelling it against a real artifact id is what failed the release gate.
    expect(moduleOfJar("widget-9.9.9-SNAPSHOT.jar")).toBe("widget");
  });

  it("strips the version from a third-party jar too, digits in the name and all", () => {
    expect(moduleOfJar("jetty-http2-common-12.0.36.jar")).toBe("jetty-http2-common");
    expect(moduleOfJar("jakarta.enterprise.cdi-api-4.0.1.jar")).toBe("jakarta.enterprise.cdi-api");
  });

  /**
   * **Pinned as it is, with what it costs written down rather than fixed.** `-SNAPSHOT` is the only qualifier
   * the pattern knows, so a version scheme with any other (`-RC1`, `.Final`) leaves the whole filename standing,
   * no module directory matches it, and the caller's `existsSync` filter drops that module — the dist's inputs
   * shrink and its guard goes dark over whatever it dropped, silently, which is the one failure mode this
   * repository's own rule calls never fine.
   *
   * Widening the pattern would be a change to what a guard computes, so it is raised and not taken; the floor
   * two blocks down is what makes the day it matters loud instead of silent.
   */
  it("does NOT strip a qualifier it does not know, which is what the population floor below exists for", () => {
    expect(moduleOfJar("widget-9.9.9-RC1.jar")).toBe("widget-9.9.9-RC1.jar");
  });
});

describe("serverDistStaleness, over a built dist", () => {
  /** A dist holding `jars`, beside module directories for `modules`, with every source at `srcAt` seconds. */
  function tree({ jars, modules, srcAt, distAt }:
      { jars: string[]; modules: string[]; srcAt: number; distAt: number }) {
    const root = mkdtempSync(join(tmpdir(), "vellum-dist-"));
    const lib = join(root, "dist", "lib");
    mkdirSync(lib, { recursive: true });
    for (const jar of jars) {
      const at = join(lib, jar);
      writeFileSync(at, "");
      utimesSync(at, distAt, distAt);
    }
    for (const module of modules) {
      const src = join(root, module, "src", "main");
      mkdirSync(src, { recursive: true });
      const at = join(src, "Thing.java");
      writeFileSync(at, "");
      utimesSync(at, srcAt, srcAt);
    }
    return { root, dist: join(root, "dist") };
  }

  it("says nothing when the dist was packaged after its modules' sources", () => {
    const t = tree({ jars: ["widget-9.9.9.jar"], modules: ["widget"], srcAt: 1_000, distAt: 2_000 });
    expect(serverDistStaleness(t.dist, t.root)).toBeNull();
  });

  it("names the source file that aged it and the one command that rebuilds it", () => {
    const t = tree({ jars: ["gadget-9.9.9.jar"], modules: ["gadget"], srcAt: 2_000, distAt: 1_000 });
    expect(serverDistStaleness(t.dist, t.root)).toEqual({
      what: "the server dist",
      source: join(t.root, "gadget", "src", "main", "Thing.java"),
      hint: "mvn -pl repository-dist -am package -DskipTests",
    });
  });

  /** Every date is in order here; which server starts is not. */
  it("refuses a dist that holds one jar in two versions, naming them", () => {
    const t = tree({ jars: ["widget-9.9.8.jar", "widget-9.9.9.jar", "gadget-1.0.jar"], modules: ["widget"], srcAt: 1_000, distAt: 2_000 });
    expect(serverDistStaleness(t.dist, t.root)).toEqual({
      what: "the server dist",
      problem: "holds more than one version of a jar: widget-9.9.8.jar, widget-9.9.9.jar",
      hint: "mvn -pl repository-dist -am package -DskipTests",
    });
  });

  /**
   * The dist is mostly third-party jars — 38 of the 41 in this checkout — and a jar with no sibling module
   * contributes no source root. Asserted because the failure is in the quiet direction: were a stripped name to
   * collide with some unrelated directory, that directory's mtime would start deciding whether the server dist
   * is stale.
   */
  it("counts only jars that name a module directory in the checkout", () => {
    const t = tree({
      jars: ["widget-9.9.9.jar", "jetty-server-12.0.36.jar", "slf4j-api-2.0.16.jar"],
      modules: ["widget"],
      srcAt: 1_000,
      distAt: 2_000,
    });
    expect(serverDistSourceDirs(t.dist, t.root)).toEqual([join(t.root, "widget", "src", "main")]);
  });

  /**
   * Absent is null, which is the engine bundle rule's documented convention and a change from the inline
   * version: that one called `readdirSync` on `lib/` with no existence check. Safe where it was called from —
   * `requirePrereqs` skips on a missing `lib/` before it gets here — and not safe in the by-hand pre-flight
   * `CLAUDE.md` tells a reader to run on any tree, which is the caller that would have hit it.
   */
  it("reports nothing for a dist that was never built, rather than throwing", () => {
    expect(serverDistStaleness(join(tmpdir(), "vellum-no-such-dist"), tmpdir())).toBeNull();
  });
});

/**
 * **The first freshness surface, and the last of the three to get a test.**
 *
 * A stale engine bundle is the worst of the three to run against: the five parity harnesses compare Java bytes
 * against JavaScript bytes, so a bundle two rebuilds old means the parity corpus agrees with an engine nobody
 * is shipping, and agrees loudly. The rule itself had no test — the previous entry closed the server dist's and
 * recorded this one as still open.
 *
 * <h2>What is worth asserting here is not the comparison</h2>
 *
 * `source.at <= newestUnder(bundle).at` is one line and hard to get wrong. The fragile parts are the **source
 * list**, which is hand-written and silently narrows when a path stops existing, and the two properties that
 * read like accidents and are decisions: the pom being an input, and whole source roots rather than the
 * transpile closure.
 */
describe("engineBundleSources, against this checkout", () => {
  /**
   * **The floor, and the same vacuity as the server dist's by a different route.** `newestOf` skips a path that
   * is not there, so a renamed module or a relocated source root drops an input with nothing saying so: the
   * guard narrows, keeps passing, and stops watching whatever left. With all four gone it answers `at: 0` and
   * the bundle is never stale.
   */
  it("names inputs that all exist", () => {
    const sources: string[] = engineBundleSources();
    for (const path of sources) expect(existsSync(path), `${path} is no longer in the checkout`).toBe(true);
  });

  /**
   * The pom is in the list because `vellum-engine-mergecore`'s antrun `replace` rules rewrite the copied
   * sources, so editing it changes what the transpiler sees without any `.java` file changing. It is the one
   * input a tidying pass would remove as "not a source", which is why it is named rather than counted.
   */
  it("includes the pom, whose antrun rules change what gets transpiled", () => {
    expect(engineBundleSources().some((p: string) => p.endsWith(`vellum-engine-mergecore${sep}pom.xml`))).toBe(true);
  });

  /**
   * **Derived from the pom, which retires the hand-maintained count this block used to assert.**
   *
   * The rule's javadoc says the list is "the three source roots `vellum-engine-mergecore/pom.xml` names
   * (`core.src`, `client.src`, and its own), plus the pom itself". That is a derivation, so it can be run —
   * which is how the RCP freshness guard's five-against-six was found one commit ago, on a list whose stated
   * derivation turned out not to describe the tree.
   *
   * <p>Run here it checks out. The pom declares three `*.src` properties: `core.src` and `client.src`, which
   * the `maven-resources-plugin` copies into `${browser.src}`, and `browser.src` itself, which resolves under
   * `${project.build.directory}` and is the copy's *output* rather than an input. `add-source` then adds only
   * `${browser.src}`, so the engine module's own `src/main/java` is an input by Maven's default source
   * directory rather than by anything the pom says — which is why the javadoc calls it "its own" and why it
   * cannot be derived from a property.
   *
   * <p>So the set is pinned as an equality with **no number in it**: the non-generated `*.src` properties the
   * pom declares, plus the module's own source root, plus the pom. A third module added to the transpile — a
   * realistic change, since the engine already pulls from two — arrives as a new property and fails this
   * immediately, where before it would have left the guard quietly not watching it.
   */
  it("watches exactly the pom's non-generated source roots, its own sources, and the pom", () => {
    const engineDir = join(REPO_ROOT, "vellum-engine-mergecore");
    const pom = readFileSync(join(engineDir, "pom.xml"), "utf8");

    const declared = [...pom.matchAll(/<([a-zA-Z0-9_.]+\.src)>([^<]+)<\/\1>/g)].map((m) => ({
      name: m[1] as string,
      value: m[2] as string,
    }));
    expect(declared.length, "no `*.src` properties found in the engine pom, so this derivation compares "
      + "against nothing and would agree with any list").toBeGreaterThanOrEqual(2);

    // `${project.build.directory}` means target/: a copy's destination, not a source anyone edits.
    const inputs = declared
      .filter((p) => !p.value.includes("${project.build.directory}"))
      .map((p) => resolve(p.value.replace("${project.basedir}", engineDir)));
    expect(inputs.length, "every `*.src` property looks generated, so nothing was derived").toBeGreaterThanOrEqual(2);

    const expected = [...inputs, join(engineDir, "src", "main", "java"), join(engineDir, "pom.xml")].sort();
    expect([...engineBundleSources()].sort()).toEqual(expected);
  });
});

describe("engineBundleStaleness, over a built bundle", () => {
  /** A bundle directory at `bundleAt`, and source files at `srcAt`, both in seconds. */
  function built({ srcAt, bundleAt }: { srcAt: number; bundleAt: number }) {
    const root = mkdtempSync(join(tmpdir(), "vellum-bundle-"));
    const bundle = join(root, "bundle");
    mkdirSync(bundle, { recursive: true });
    const out = join(bundle, "engine.js");
    writeFileSync(out, "");
    utimesSync(out, bundleAt, bundleAt);

    const write = (name: string) => {
      const at = join(root, name);
      writeFileSync(at, "");
      utimesSync(at, srcAt, srcAt);
      return at;
    };
    const core = write("core.java");
    const pom = write("pom.xml");
    return { bundle, core, pom, sources: [core, write("client.java"), pom] };
  }

  it("says nothing when the bundle was built after its sources", () => {
    const b = built({ srcAt: 1_000, bundleAt: 2_000 });
    expect(engineBundleStaleness(b.bundle, b.sources)).toBeNull();
  });

  it("names the source that aged it and the rebuild that fixes it", () => {
    const b = built({ srcAt: 2_000, bundleAt: 1_000 });
    expect(engineBundleStaleness(b.bundle, b.sources)).toEqual({
      what: "the transpiled engine bundle",
      source: b.core,
      hint: "mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore clean package -DskipTests",
    });
  });

  /**
   * **The pom alone ages the bundle**, which is the half that would disappear if the list were narrowed to
   * things that look like sources. The two `.java` files here are older than the bundle, so only the pom can
   * make this stale.
   */
  it("is stale when only the pom moved, no source file having changed", () => {
    const b = built({ srcAt: 1_000, bundleAt: 2_000 });
    utimesSync(b.pom, 3_000, 3_000);
    expect(engineBundleStaleness(b.bundle, b.sources)).toEqual({
      what: "the transpiled engine bundle",
      source: b.pom,
      hint: "mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore clean package -DskipTests",
    });
  });

  /**
   * **The over-refusal is deliberate, so it is pinned.** The rule watches whole `src/main/java` roots rather
   * than the include/exclude closure the pom declares, so a file the transpiler never reads still refuses the
   * tier. The tempting optimisation — narrow it to the transpiled set — means a second copy of the pom's rules
   * in JavaScript that can drift silently, against a cost of one ~18-second rebuild. A test that only ever
   * aged a transpiled file would leave that trade undefended.
   */
  it("refuses on a file inside a watched root even when nothing transpiles it", () => {
    const root = mkdtempSync(join(tmpdir(), "vellum-bundle-"));
    const bundle = join(root, "bundle");
    mkdirSync(bundle, { recursive: true });
    const out = join(bundle, "engine.js");
    writeFileSync(out, "");
    utimesSync(out, 2_000, 2_000);

    const sourceRoot = join(root, "repository-core", "src", "main", "java");
    mkdirSync(join(sourceRoot, "server", "internal"), { recursive: true });
    const untranspiled = join(sourceRoot, "server", "internal", "NeverTranspiled.java");
    writeFileSync(untranspiled, "");
    utimesSync(untranspiled, 3_000, 3_000);

    expect(engineBundleStaleness(bundle, [sourceRoot])?.source).toBe(untranspiled);
  });

  /** The documented convention, shared with the server dist's rule: a missing artifact is the caller's to report. */
  it("reports nothing for a bundle that was never built", () => {
    expect(engineBundleStaleness(join(tmpdir(), "vellum-no-such-bundle"), [])).toBeNull();
  });
});

/**
 * **Two suites need built artifacts, so they run in the `browser` job, and this checks that they still do.**
 * `server-dist-checkout.test.ts` reads the built server dist; `require-prereqs.test.ts` fakes a missing artifact but
 * needs the real server dist, engine bundle and `java` for its "ready" cases. `web-ci` builds no Java and runs
 * `test:no-artifacts`, which excludes exactly those two; the `browser` job runs `test:artifacts` after building both
 * artifacts and installing the e2e package. Either half could go without the other noticing — an exclusion nobody
 * else runs, or a run before the builds — and the suites would stop running anywhere while every job stayed green.
 * This file runs in the `web` job, so it is the side that can see both.
 */
describe("the suites that need built artifacts, split between two jobs", () => {
  // One job of ci.yml, from its `  name:` line to the next job's, so an order check reads that job alone.
  const job = (name: string): string => {
    const lines = readFileSync(join(REPO_ROOT, ".github", "workflows", "ci.yml"), "utf8").split("\n");
    const start = lines.indexOf(`  ${name}:`);
    expect(start, `ci.yml has no ${name} job`).toBeGreaterThanOrEqual(0);
    const next = lines.findIndex((l, i) => i > start && /^  [A-Za-z0-9_-]+:\s*$/.test(l));
    return lines.slice(start, next < 0 ? lines.length : next).join("\n");
  };
  const scripts = JSON.parse(readFileSync(join(REPO_ROOT, "vellum-client-web", "package.json"), "utf8")).scripts;
  const moved = ["test/server-dist-checkout.test.ts", "test/require-prereqs.test.ts"];

  it("excludes exactly those suites from what the web job runs", () => {
    for (const file of moved) expect(existsSync(join(REPO_ROOT, "vellum-client-web", file)), `${file} is gone`).toBe(true);
    expect(scripts["test:no-artifacts"]).toBe(`vitest run ${moved.map((f) => `--exclude ${f}`).join(" ")}`);
    expect(job("web")).toContain("npm --prefix vellum-client-web run test:no-artifacts");
    expect(job("web")).not.toMatch(/npm --prefix vellum-client-web (run )?test\s*$/m);
  });

  it("runs them in the browser job, after the builds and the e2e install they need", () => {
    expect(scripts["test:artifacts"]).toBe(`vitest run ${moved.join(" ")}`);
    const e2e = job("browser");
    const runs = e2e.indexOf("npm --prefix vellum-client-web run test:artifacts");
    expect(runs, "the browser job no longer runs them").toBeGreaterThanOrEqual(0);
    for (const prerequisite of [
      "mvn -B -ntp -DskipTests -pl repository-dist -am package",
      "mvn -B -ntp -Pweb-engine-mergecore -pl vellum-engine-mergecore package",
      "npm --prefix vellum-client-web/e2e ci",
    ]) {
      const at = e2e.indexOf(prerequisite);
      expect(at, `the browser job no longer runs ${prerequisite}`).toBeGreaterThanOrEqual(0);
      expect(runs, `the browser job runs them before ${prerequisite}`).toBeGreaterThan(at);
    }
  });
});
