import { describe, expect, it } from "vitest";
import { MemoryMergeCoreBundle, MemoryVellumServer } from "../src/index.js";

/**
 * **What the doubles do about the state digest, and why the two answers differ.**
 *
 * These two members entered `@emf-vellum/client`'s interfaces on 2026-09-11 and this package did not implement them,
 * which stopped it typechecking — and with it the four TCK contract tiers, which build the testkit before they run.
 * Nothing reported that for two days: `browser-e2e` runs on PR and on push to default, and the gate script in use
 * covered only the six torture tiers. The tests below pin the answers chosen when it was finally fixed, because
 * "it compiles again" is not the interesting property. *What* it compiles to is.
 *
 * The engine double **refuses** and the server double **answers `null`**, and the asymmetry is the point:
 *
 * - A digest is only meaningful as the same function the Java server computes. A stand-in would return a
 *   well-formed `sha256:` string agreeing with nothing, and every caller would compare it as though it were
 *   comparable. The alternative — a third canonicaliser beside the Java one and its transpile — is the second
 *   implementation this package already refuses to keep for the merge algebra.
 * - `null` from an endpoint is not a stand-in at all. It is the production answer for a version option B stored no
 *   digest for, it puts a client into `unverified`, and **`unverified` cannot be mistaken for agreement.** A
 *   fabricated digest could. That is the distinction `HttpSyncEndpoint.stateDigest` is documented against: an
 *   endpoint inventing an answer makes "cannot compute a digest" arrive looking like "checked, and fine".
 */
describe("the doubles and the state digest", () => {
  it("refuses to digest rather than returning a hash that agrees with nothing", () => {
    const bundle = new MemoryMergeCoreBundle();
    expect(() => bundle.digestJson('{"id":"p","elements":[]}')).toThrow(/cannot compute a state digest/);
  });

  it("refuses the canonical form for the same reason, since it is what the digest is taken over", () => {
    const bundle = new MemoryMergeCoreBundle();
    expect(() => bundle.canonicalFormJson('{"id":"p","elements":[]}')).toThrow(/cannot produce the canonical form/);
  });

  it("says why, not just that it cannot", () => {
    // A refusal whose message does not name the route forward is a dead end at the point someone is already stuck.
    // Both messages name openTestWorkspace's `bundle` option or the digestJson entry that explains it.
    const bundle = new MemoryMergeCoreBundle();
    const digest = (() => { try { bundle.digestJson("{}"); } catch (e) { return (e as Error).message; } return ""; })();
    expect(digest).toMatch(/openTestWorkspace/);
    expect(digest).toMatch(/agrees with nothing/);
  });

  it("answers null from the server rather than refusing, because a digest-less server is a real server", () => {
    const server = new MemoryVellumServer();
    return expect(server.stateDigest("p", "v1")).resolves.toBeNull();
  });

  it("does not fabricate a digest for a version that exists", async () => {
    // The tempting shape: a server that stores versions could hash one and look complete. The test that matters is
    // that having the version changes nothing -- storing state and storing a digest are different things, and this
    // server does the first only.
    const server = new MemoryVellumServer();
    const { version } = await server.share("p", { id: "p", elements: [] }, { entries: [] } as never);
    expect(version).toBeTruthy();
    await expect(server.stateDigest("p", version)).resolves.toBeNull();
  });
});
