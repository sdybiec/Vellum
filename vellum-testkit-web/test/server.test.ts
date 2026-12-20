import { describe, expect, it } from "vitest";
import { ConflictError, VellumClient } from "@emf-vellum/client";
import { MemoryVellumServer, mockFetch, vellumServerFetch, project } from "../src/index.js";
import { DEFAULT_BRANCH } from "@emf-vellum/client";

/**
 * The in-memory server's own behaviour. The three properties below are the ones a hand-rolled fake gets wrong, and
 * getting them wrong is worse than having no fake: a test that cannot produce a 409 will never exercise the recovery
 * path, and one that cannot de-duplicate will call a double-apply a pass.
 */

const pkg = (operations: unknown[]) => ({ operations, logMessage: { author: "t", timestamp: null, message: "m" } });
const log = { author: "t", timestamp: null, message: "m" };

describe("MemoryVellumServer", () => {
  it("rejects a commit against a stale base with the error the real transport raises on 409", async () => {
    const server = new MemoryVellumServer();
    const base = server.seed("proj", { book: { title: "orig" } });
    server.commitAs("proj", []); // someone else moved the head

    await expect(server.commit("proj", DEFAULT_BRANCH, base, pkg([]), log)).rejects.toBeInstanceOf(ConflictError);
    await expect(server.commit("proj", DEFAULT_BRANCH, base, pkg([]), log)).rejects.toThrow(/stale base/);
  });

  it("de-duplicates a retry carrying the same idempotency key, without advancing the head", async () => {
    const server = new MemoryVellumServer();
    const base = server.seed("proj", { book: { title: "orig" } });

    const first = await server.commit("proj", DEFAULT_BRANCH, base, pkg([]), log, { idempotencyKey: "k1" });
    const retry = await server.commit("proj", DEFAULT_BRANCH, base, pkg([]), log, { idempotencyKey: "k1" });

    expect(retry.version).toBe(first.version);
    expect(server.head("proj")).toBe(first.version);
    expect(server.commits).toHaveLength(1);
  });

  it("de-duplicates even when the head has moved past the retry's base — the lost-ack case", async () => {
    // The order matters: a retry after a lost acknowledgement carries the base the server has itself already left
    // behind. Checking the base before the key would reject the commit that in fact succeeded.
    const server = new MemoryVellumServer();
    const base = server.seed("proj", { book: { title: "orig" } });
    const first = await server.commit("proj", DEFAULT_BRANCH, base, pkg([]), log, { idempotencyKey: "k1" });
    server.commitAs("proj", []);

    const retry = await server.commit("proj", DEFAULT_BRANCH, base, pkg([]), log, { idempotencyKey: "k1" });

    expect(retry.version).toBe(first.version);
  });

  it("serves a span as the operations between two versions", async () => {
    const server = new MemoryVellumServer();
    const from = server.seed("proj", { book: { title: "orig" } });
    server.commitAs("proj", [{ op: "attribute", element: "book", feature: "title", oldValue: { k: "s", v: "orig" }, newValue: { k: "s", v: "a" } }]);
    const to = server.commitAs("proj", [{ op: "attribute", element: "book", feature: "title", oldValue: { k: "s", v: "a" }, newValue: { k: "s", v: "b" } }]);

    expect(await server.getChanges("proj", from, to)).toHaveLength(2);
    expect(server.state("proj").elements[0]!.attributes.title).toEqual({ k: "s", v: "b" });
  });

  it("share creates a project a later checkout can materialize", async () => {
    const server = new MemoryVellumServer();
    const { version } = await server.share("fresh", project({ note: { body: "hi" } }), log);

    expect(server.projectIds()).toEqual(["fresh"]);
    expect(await server.checkout("fresh", DEFAULT_BRANCH)).toEqual({ project: server.state("fresh"), version });
  });
});

describe("vellumServerFetch", () => {
  it("serves login and the catalog out of the same server the workspace edits", async () => {
    const server = new MemoryVellumServer();
    server.seed("alpha", { book: { title: "a" } });
    server.seed("beta", { book: { title: "b" } });
    const http = vellumServerFetch(server);
    const client = VellumClient.open("https://vellum.example", { fetch: http.fetch });

    await client.login("someone", "secret");

    expect(await client.projects.listProjects()).toEqual(["alpha", "beta"]);
    expect(await client.projects.headOf("alpha")).toBe(server.head("alpha"));
    expect(http.calls.map((c) => `${c.method} ${c.path}`)).toContain("POST /login");
  });

  it("answers an unrouted path with a 404 that names it, rather than an empty object", async () => {
    const http = vellumServerFetch(new MemoryVellumServer());
    const response = await http.fetch("https://vellum.example/projects/x/blobs", { method: "GET", headers: {} });

    expect(response.status).toBe(404);
    expect(await response.text()).toMatch(/no route for GET \/projects\/x\/blobs/);
  });
});

describe("mockFetch", () => {
  it("scripts a sequence of replies and records what went out", async () => {
    const http = mockFetch((call) => (call.path === "/login" ? { json: { sessionId: "s1" } } : { status: 503, json: {} }));
    const client = VellumClient.open("https://vellum.example", { fetch: http.fetch });

    await client.login("someone", "secret");
    await expect(client.projects.listProjects()).rejects.toThrow();

    expect(http.calls).toHaveLength(2);
    expect(http.last().path).toBe("/projects");
    expect(http.calls[0]!.body).toMatchObject({ username: "someone" });
  });

  it("throws rather than passing silently when nothing was captured", () => {
    expect(() => mockFetch({ json: {} }).last()).toThrow(/no fetch calls/);
  });
});
