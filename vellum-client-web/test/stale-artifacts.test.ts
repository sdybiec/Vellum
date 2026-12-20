import { describe, expect, it, vi } from "vitest";

/**
 * **`staleArtifacts` reaches all three freshness rules — the composition, not the rules.**
 *
 * Each of the three rules now has its own tests, and that is necessary and not sufficient: one composition root
 * is where this branch has been caught before. `staleArtifacts` is the pre-flight `CLAUDE.md` tells every
 * session to run and the function `requirePrereqs` calls on behalf of every browser tier, and **a surface
 * dropped from it fails silently in the worst direction** — the array comes back shorter, the tier starts, and a
 * green result describes code that is not in the tree. No assertion anywhere said the three rules were wired
 * in.
 *
 * <h2>This test exists because the reason given for not writing it was false</h2>
 *
 * The previous entry recorded this gap as unclosable from here: `e2e/harness.mjs` imports `playwright`, which is
 * declared in `vellum-client-web/e2e/package.json` and not the parent's, so the client's vitest tier supposedly
 * could not import the harness — making a new test tier inside `e2e` the price, and therefore a decision rather
 * than a fix.
 *
 * <p>**It imports fine.** Node resolves a bare specifier from the directory of the file that wrote it, not from
 * whatever imported that file, so `playwright` resolves out of `e2e/node_modules` no matter who pulled
 * `harness.mjs` in. One `await import` settles it, and reasoning about the module system instead of running that
 * import is the same mistake as the two reachability claims corrected earlier on this branch.
 *
 * <h2>Mocked rules, because the claim is the wiring</h2>
 *
 * The three rules return sentinels here. That is deliberate: asserting the composition against their real
 * answers would make this a fourth copy of their own tests and would say nothing when a rule's call site
 * disappeared — on a fresh tree every rule answers "fresh", so a dropped surface and a clean one are the same
 * empty array. Sentinels make the call sites the only thing under test.
 */
const sentinel = vi.hoisted(() => ({
  DIST: { what: "@emf-vellum/react's dist", source: "vellum-client-web/src/endpoint.ts", hint: "npm run build" },
  SERVER: { what: "the server dist", source: "repository-server/src/main/X.java", hint: "mvn dist" },
  ENGINE: { what: "the transpiled engine bundle", source: "repository-core/src/main/Y.java", hint: "mvn engine" },
  seen: { dependants: null as string[] | null },
}));

vi.mock("../../vellum-engine-mergecore/parity/freshness.mjs", async (importOriginal) => {
  const real = await importOriginal<Record<string, unknown>>();
  return {
    ...real,
    dependencyDistStaleness: (dependants: string[]) => {
      sentinel.seen.dependants = dependants;
      return [sentinel.DIST];
    },
    serverDistStaleness: () => sentinel.SERVER,
    engineBundleStaleness: () => sentinel.ENGINE,
  };
});

// @ts-expect-error — untyped .mjs, like the parity loader; the directive covers the line that follows it.
const harness = () => import("../e2e/harness.mjs");

describe("staleArtifacts, as a composition", () => {
  it("reports every one of the three surfaces, and in rebuild order", async () => {
    const { staleArtifacts } = await harness();

    // The order is pinned as it stands, so a reordering is visible rather than silent. It is NOT asserted to be
    // the right order: nothing in the tree argues for this one over any other, and the deepest-first rule
    // `CLAUDE.md` records is about the rebuilds *within* the dists' own refusal, not about these three.
    expect(staleArtifacts(["vellum-example-spa"])).toEqual([sentinel.DIST, sentinel.SERVER, sentinel.ENGINE]);
  });

  /**
   * The rules answer `null` for "fresh" and the composition has to drop those rather than push them, or
   * `requirePrereqs` sees a non-empty array and refuses every tier on a clean tree. Checked by making all three
   * fresh at once, which is also the state `CLAUDE.md` promises prints an empty array.
   */
  it("is empty when every rule says fresh, which is the documented pre-flight answer", async () => {
    // @ts-expect-error — untyped .mjs
    const parity = await import("../../vellum-engine-mergecore/parity/freshness.mjs");
    const dist = vi.spyOn(parity, "serverDistStaleness").mockReturnValue(null);
    const engine = vi.spyOn(parity, "engineBundleStaleness").mockReturnValue(null);
    const links = vi.spyOn(parity, "dependencyDistStaleness").mockReturnValue([]);
    try {
      const { staleArtifacts } = await harness();
      expect(staleArtifacts([])).toEqual([]);
    } finally {
      dist.mockRestore();
      engine.mockRestore();
      links.mockRestore();
    }
  });

  /**
   * **The `reads` argument has to arrive, and repo-relative.** `staleArtifacts` maps each package directory
   * through `relative(REPO, resolve(REPO, d))` before handing it over, and `dependencyDistStaleness` keys its
   * graph on repo-relative directory names — so an absolute path or a `./`-prefixed one matches no package and
   * the rule checks nothing while still answering `[]`. That is the under-refusal the dists' own tests call out
   * as the one that would not be deliberate.
   */
  it("hands the dists rule its reads, normalised to repo-relative directory names", async () => {
    const { staleArtifacts } = await harness();
    staleArtifacts(["vellum-example-spa", "./vellum-react-web"]);
    expect(sentinel.seen.dependants).toEqual(["vellum-example-spa", "vellum-react-web"]);
  });

  it("asks the dists rule even for a tier that names no packages", async () => {
    const { staleArtifacts } = await harness();
    sentinel.seen.dependants = null;
    staleArtifacts([]);
    expect(sentinel.seen.dependants, "the call itself must happen, with an empty list").toEqual([]);
  });
});
