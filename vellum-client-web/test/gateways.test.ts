import { describe, expect, it } from "vitest";
import { AclGateway, HistoryGateway, RepositoryGateway } from "../src/gateways.js";
import { VellumTransport } from "../src/transport.js";
import { fixedCorrelation, mockFetch, type Captured, type Reply } from "./support.js";

const BASE = "https://vellum.example";

/** Routes canned replies by "METHOD path" so a details() fan-out can answer all four calls. */
function router(routes: Record<string, Reply>): ReturnType<typeof mockFetch> {
  return mockFetch((call: Captured) => {
    const path = call.url.slice(BASE.length).split("?")[0];
    const reply = routes[`${call.method} ${path}`];
    if (!reply) throw new Error(`unexpected ${call.method} ${path}`);
    return reply;
  });
}

function transport(mf: ReturnType<typeof mockFetch>): VellumTransport {
  return new VellumTransport({ baseUrl: BASE, fetch: mf.fetch, correlationId: fixedCorrelation });
}

describe("RepositoryGateway", () => {
  it("lists projects (empty when the field is absent)", async () => {
    const gw = new RepositoryGateway(transport(mockFetch({ json: { projects: ["a", "b"] } })));
    expect(await gw.listProjects()).toEqual(["a", "b"]);

    const empty = new RepositoryGateway(transport(mockFetch({ json: {} })));
    expect(await empty.listProjects()).toEqual([]);
  });

  it("resolves head on a given branch", async () => {
    const mf = mockFetch({ json: { version: "v9" } });
    const gw = new RepositoryGateway(transport(mf));
    expect(await gw.headOf("proj", "feature")).toBe("v9");
    expect(mf.last().url).toBe(`${BASE}/projects/proj/head?branch=feature`);
  });

  it("URL-encodes a project id with reserved characters into one path segment", async () => {
    const mf = mockFetch({ json: { branches: ["default"] } });
    await new RepositoryGateway(transport(mf)).branches("team/app one");
    expect(mf.last().url).toBe(`${BASE}/projects/team%2Fapp%20one/branches`);
  });

  it("composes details() from four concurrent reads", async () => {
    const mf = router({
      "GET /projects/p/head": { json: { version: "head-1" } },
      "GET /projects/p/branches": { json: { branches: ["default", "wip"] } },
      "GET /projects/p/contentType": { json: { contentType: "application/emf+json" } },
      "GET /projects/p/metamodel": { json: { metamodel: "http://example/mm" } },
    });
    const details = await new RepositoryGateway(transport(mf)).details("p");
    expect(details).toEqual({
      projectId: "p",
      head: "head-1",
      branches: ["default", "wip"],
      contentType: "application/emf+json",
      metamodel: "http://example/mm",
    });
    expect(mf.calls).toHaveLength(4);
  });

  it("normalizes a null content-type / metamodel to null", async () => {
    const gw = new RepositoryGateway(transport(mockFetch({ json: { contentType: null } })));
    expect(await gw.contentTypeOf("p")).toBeNull();
  });

  it("sends the typed confirmation on delete", async () => {
    const mf = mockFetch({ text: "" });
    await new RepositoryGateway(transport(mf)).deleteProject("p", "p");
    expect(mf.last().method).toBe("POST");
    expect(mf.last().url).toBe(`${BASE}/projects/p/delete`);
    expect(mf.last().body).toEqual({ confirm: "p" });
  });
});

describe("AclGateway", () => {
  it("reads grants (empty when absent)", async () => {
    const gw = new AclGateway(transport(mockFetch({ json: { grants: { alice: "ADMIN", bob: "READER" } } })));
    expect(await gw.grants("p")).toEqual({ alice: "ADMIN", bob: "READER" });

    const empty = new AclGateway(transport(mockFetch({ json: {} })));
    expect(await empty.grants("p")).toEqual({});
  });

  it("grants a role with PUT and the role in the body", async () => {
    const mf = mockFetch({ text: "" });
    await new AclGateway(transport(mf)).grant("p", "carol", "WRITER");
    expect(mf.last().method).toBe("PUT");
    expect(mf.last().url).toBe(`${BASE}/projects/p/acl/carol`);
    expect(mf.last().body).toEqual({ role: "WRITER" });
  });

  it("revokes a grant with DELETE", async () => {
    const mf = mockFetch({ text: "" });
    await new AclGateway(transport(mf)).revoke("p", "carol");
    expect(mf.last().method).toBe("DELETE");
    expect(mf.last().url).toBe(`${BASE}/projects/p/acl/carol`);
  });
});

describe("HistoryGateway", () => {
  it("maps version rows, defaulting the optional fields", async () => {
    const mf = mockFetch({
      json: {
        versions: [
          {
            id: "v2",
            branch: "default",
            author: "alice",
            message: "second",
            operations: 3,
            hasSnapshot: true,
            previous: "v1",
            tags: ["release"],
          },
          { id: "v1", branch: "default", operations: 0 },
        ],
      },
    });
    const rows = await new HistoryGateway(transport(mf)).history("p");
    expect(mf.last().url).toBe(`${BASE}/projects/p/history?branch=trunk`); // the server's default branch (Branch.DEFAULT)
    expect(rows[0]).toEqual({
      id: "v2",
      branch: "default",
      author: "alice",
      message: "second",
      operations: 3,
      hasSnapshot: true,
      previous: "v1",
      tags: ["release"],
    });
    // Root row: optionals dropped, hasSnapshot false, tags empty.
    expect(rows[1]).toEqual({ id: "v1", branch: "default", operations: 0, hasSnapshot: false, tags: [] });
    expect(rows[1]).not.toHaveProperty("author");
    expect(rows[1]).not.toHaveProperty("previous");
  });

  // committedBy is the server's record of the authenticated committer, author the client's own log author;
  // a null committedBy (a version from before the record, or an older server) is dropped, never filled from author.
  it("maps committedBy beside the client's author, and drops it when the server recorded none", async () => {
    const mf = mockFetch({
      json: {
        versions: [
          { id: "v2", branch: "trunk", author: "vellum-emf", committedBy: "alice", operations: 1 },
          { id: "v1", branch: "trunk", author: "vellum-emf", committedBy: null, operations: 0 },
        ],
      },
    });
    const rows = await new HistoryGateway(transport(mf)).history("p");
    expect(rows[0]).toMatchObject({ author: "vellum-emf", committedBy: "alice" });
    expect(rows[1]?.author).toBe("vellum-emf");
    expect(rows[1]).not.toHaveProperty("committedBy");
  });

  // A null metamodel is unknown, not the project's current one: guessing it here would hide that from the caller.
  it("maps the metamodel each version was stored under, and drops it when the server recorded none", async () => {
    const mf = mockFetch({
      json: {
        versions: [
          { id: "v1", branch: "trunk", metamodel: null, operations: 0 },
          { id: "v2", branch: "trunk", metamodel: "http://example/1.0.0", operations: 1 },
          { id: "v3", branch: "trunk", metamodel: "http://example/2.0.0", operations: 0 },
        ],
      },
    });
    const rows = await new HistoryGateway(transport(mf)).history("p");
    expect(rows.map((r) => r.metamodel)).toEqual([undefined, "http://example/1.0.0", "http://example/2.0.0"]);
    expect(rows[0]).not.toHaveProperty("metamodel");
  });

  it("gives each version's time, and drops it when the server has none", async () => {
    const mf = mockFetch({
      json: {
        versions: [
          { id: "v2", branch: "trunk", operations: 1, time: "2026-12-22T09:30:00Z" },
          { id: "v1", branch: "trunk", operations: 0, time: null },
        ],
      },
    });
    const rows = await new HistoryGateway(transport(mf)).history("p");
    expect(rows[0]?.time).toBe("2026-12-22T09:30:00Z");
    expect(rows[1]).not.toHaveProperty("time");
  });

  it("returns an empty list when the server sends no versions field", async () => {
    const rows = await new HistoryGateway(transport(mockFetch({ json: {} }))).history("p", "wip");
    expect(rows).toEqual([]);
  });

  // The tag write path. It was missing while `VersionSummary.tags` was already populated, so a browser could
  // render a release marker it had no way to create -- found by the client-parity sweep, not by a failing test.
  it("reads the project's tags as name → version", async () => {
    const mf = mockFetch({ json: { tags: { "v2.0": "v7", nightly: "v9" } } });
    const tags = await new HistoryGateway(transport(mf)).tags("p");
    expect(mf.last().method).toBe("GET");
    expect(mf.last().url).toBe(`${BASE}/projects/p/tags`);
    expect(tags).toEqual({ "v2.0": "v7", nightly: "v9" });
  });

  it("reads an absent tags field as no tags rather than throwing", async () => {
    await expect(new HistoryGateway(transport(mockFetch({ json: {} }))).tags("p")).resolves.toEqual({});
  });

  it("attaches a tag to a version", async () => {
    const mf = mockFetch({ json: { tagged: true } });
    await new HistoryGateway(transport(mf)).tag("p", "v7", "v2.0");
    expect(mf.last().method).toBe("POST");
    expect(mf.last().url).toBe(`${BASE}/projects/p/tags`);
    // Field names are the server's, and match what RepositoryHttpClient.tag posts.
    expect(mf.last().body).toEqual({ name: "v2.0", version: "v7" });
  });

  it("removes a tag by name on the query string, and reports whether it existed", async () => {
    const gone = mockFetch({ json: { removed: true } });
    await expect(new HistoryGateway(transport(gone)).removeTag("p", "v2.0")).resolves.toBe(true);
    expect(gone.last().method).toBe("DELETE");
    expect(gone.last().url).toBe(`${BASE}/projects/p/tags?name=v2.0`);

    // A name that was never attached is a false, not an error -- the Java client reports the same.
    const absent = mockFetch({ json: { removed: false } });
    await expect(new HistoryGateway(transport(absent)).removeTag("p", "nope")).resolves.toBe(false);
  });

  it("escapes a tag name that would otherwise alter the query string", async () => {
    const mf = mockFetch({ json: { removed: false } });
    await new HistoryGateway(transport(mf)).removeTag("p", "release/2.0 final&x=1");
    expect(mf.last().url).toBe(`${BASE}/projects/p/tags?name=release%2F2.0%20final%26x%3D1`);
  });
});
