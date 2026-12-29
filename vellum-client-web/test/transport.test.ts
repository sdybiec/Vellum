import { describe, expect, it } from "vitest";
import { VellumTransport } from "../src/transport.js";
import {
  AuthError,
  ConflictError,
  ForbiddenError,
  NetworkError,
  NotFoundError,
  QuotaError,
  ResidencyError,
  UnavailableError,
  VellumError,
  WIRE_ERROR_NAMES,
  fromWireError,
  toWireError,
} from "../src/errors.js";
import { fixedCorrelation, mockFetch, streamingFetch } from "./support.js";

const BASE = "https://vellum.example";

function transport(mf: ReturnType<typeof mockFetch>): VellumTransport {
  return new VellumTransport({ baseUrl: BASE, fetch: mf.fetch, correlationId: fixedCorrelation });
}

describe("VellumTransport", () => {
  it("builds URLs, dropping undefined query values and trimming a trailing slash on the base", () => {
    const t = new VellumTransport({ baseUrl: `${BASE}/`, fetch: mockFetch({ json: {} }).fetch });
    expect(t.url("/projects")).toBe(`${BASE}/projects`);
    expect(t.url("/projects/a/head", { branch: "main", missing: undefined })).toBe(
      `${BASE}/projects/a/head?branch=main`,
    );
  });

  it("sends the correlation header on every request and the session header once set", async () => {
    const mf = mockFetch({ json: { ok: true } });
    const t = transport(mf);
    await t.request("GET", "/projects");
    expect(mf.last().headers["X-Correlation-Id"]).toBe("test-correlation");
    expect(mf.last().headers["X-Session-Id"]).toBeUndefined();

    t.setSession("sess-123");
    await t.request("GET", "/projects");
    expect(mf.last().headers["X-Session-Id"]).toBe("sess-123");
  });

  it("JSON-encodes a body and sets Content-Type; forwards an idempotency key", async () => {
    const mf = mockFetch({ json: {} });
    const t = transport(mf);
    await t.request("POST", "/x", { body: { a: 1 }, idempotencyKey: "key-9" });
    expect(mf.last().headers["Content-Type"]).toBe("application/json");
    expect(mf.last().headers["X-Idempotency-Key"]).toBe("key-9");
    expect(mf.last().body).toEqual({ a: 1 });
  });

  it("returns the parsed JSON on success and undefined for an empty body", async () => {
    const mfBody = mockFetch({ json: { value: 42 } });
    expect(await transport(mfBody).request("GET", "/x")).toEqual({ value: 42 });

    const mfEmpty = mockFetch({ text: "" });
    expect(await transport(mfEmpty).request("POST", "/logout")).toBeUndefined();
  });

  it.each([
    [401, AuthError],
    [403, ForbiddenError],
    [404, NotFoundError],
    [409, ConflictError],
    [500, VellumError],
  ])("maps status %i to the typed error", async (status, ctor) => {
    const mf = mockFetch({ status, json: { error: "boom" } });
    await expect(transport(mf).request("GET", "/x")).rejects.toBeInstanceOf(ctor);
    await expect(transport(mf).request("GET", "/x")).rejects.toMatchObject({ status, message: "boom" });
  });

  it("carries the quota scope on a 402", async () => {
    const mf = mockFetch({ status: 402, json: { error: "over budget" }, headers: { "X-Quota-Scope": "tenant" } });
    await expect(transport(mf).request("GET", "/x")).rejects.toMatchObject({
      status: 402,
      scope: "tenant",
    });
    await expect(transport(mf).request("GET", "/x")).rejects.toBeInstanceOf(QuotaError);
  });

  it("carries Retry-After on a 429/503 and exposes the correlation id the server echoed", async () => {
    const mf = mockFetch({
      status: 503,
      json: { error: "draining" },
      headers: { "Retry-After": "12", "X-Correlation-Id": "srv-abc" },
    });
    const err: UnavailableError = await transport(mf)
      .request("GET", "/x")
      .then(() => { throw new Error("expected a rejection"); })
      .catch((e: unknown) => e as UnavailableError);
    expect(err).toBeInstanceOf(UnavailableError);
    expect(err.retryAfterSeconds).toBe(12);
    expect(err.correlationId).toBe("srv-abc");
  });

  it("says which 503 it was, here and across the worker boundary", async () => {
    const mf = mockFetch({
      status: 503,
      json: { error: "project library is closed for maintenance (back at noon).", reason: "back at noon" },
      headers: { "X-Vellum-Unavailable": "maintenance" },
    });
    const err = await transport(mf).request("GET", "/x").catch((e: unknown) => e);
    expect(err).toBeInstanceOf(UnavailableError);
    expect((err as UnavailableError).kind).toBe("maintenance");
    const crossed = fromWireError(toWireError(err));
    expect(crossed).toBeInstanceOf(UnavailableError);
    expect((crossed as UnavailableError).kind).toBe("maintenance");
    expect((crossed as UnavailableError).message).toContain("back at noon");
    expect((err as UnavailableError).reason).toBe("back at noon");
    expect((crossed as UnavailableError).reason).toBe("back at noon");
  });

  it("carries the three residency facts on a 451, and stays typed without them", async () => {
    // The remedy for this refusal is to call another fleet, and its address is one of the headers -- so a
    // caller that has to parse the message to find it is the state these were added to end.
    const withHeaders = mockFetch({
      status: 451,
      json: { error: "tenant 'acme' is pinned to region 'us-east' but was accessed from 'eu-west'" },
      headers: {
        "X-Vellum-Residency-Tenant": "acme",
        "X-Vellum-Residency-Pinned-Region": "us-east",
        "X-Vellum-Residency-Node-Region": "eu-west",
      },
    });
    const err: ResidencyError = await transport(withHeaders)
      .request("GET", "/x")
      .then(() => { throw new Error("expected a rejection"); })
      .catch((e: unknown) => e as ResidencyError);
    expect(err).toBeInstanceOf(ResidencyError);
    expect(err.tenant).toBe("acme");
    expect(err.pinnedRegion).toBe("us-east");
    expect(err.nodeRegion).toBe("eu-west");

    // A server older than the headers sends none. The type must survive that, as ConflictError does without
    // X-Vellum-Conflict -- a client that required them would crash while reading a correct refusal.
    const bare = mockFetch({ status: 451, json: { error: "refused on jurisdictional grounds" } });
    const plain: ResidencyError = await transport(bare)
      .request("GET", "/x")
      .then(() => { throw new Error("expected a rejection"); })
      .catch((e: unknown) => e as ResidencyError);
    expect(plain).toBeInstanceOf(ResidencyError);
    expect(plain.tenant).toBeUndefined();
    expect(plain.message).toBe("refused on jurisdictional grounds");
  });

  it("revives a residency error across the worker boundary with its three facts", () => {
    // Registered in WIRE_TYPES: without the `extra` entry this crosses as a base error carrying prose, which
    // is the same loss the typed mapping above exists to prevent, one boundary over.
    const original = new ResidencyError("pinned elsewhere", 451, "acme", "us-east", "eu-west", "corr-1");
    const revived = fromWireError(toWireError(original));
    expect(revived).toBeInstanceOf(ResidencyError);
    const r = revived as ResidencyError;
    expect([r.tenant, r.pinnedRegion, r.nodeRegion]).toEqual(["acme", "us-east", "eu-west"]);
    expect(WIRE_ERROR_NAMES).toContain("ResidencyError");
  });

  it("wraps a fetch rejection as a NetworkError (status 0)", async () => {
    const fetchThatThrows = async () => {
      throw new TypeError("Failed to fetch");
    };
    const t = new VellumTransport({ baseUrl: BASE, fetch: fetchThatThrows });
    const err: NetworkError = await t
      .request("GET", "/x")
      .then(() => { throw new Error("expected a rejection"); })
      .catch((e: unknown) => e as NetworkError);
    expect(err).toBeInstanceOf(NetworkError);
    expect(err.status).toBe(0);
    expect(err.cause).toBeInstanceOf(TypeError);
  });
});

describe("VellumTransport.streamNdjson", () => {
  const lines = (t: VellumTransport, path = "/x") => {
    const out: unknown[] = [];
    return (async () => {
      for await (const line of t.streamNdjson("GET", path)) out.push(line);
      return out;
    })();
  };

  it("yields one parsed value per line, however the chunks fall", async () => {
    // Every split here is a boundary a reader can get wrong: mid-line, immediately after a newline, and a chunk
    // holding two whole lines. A body delivered as one chunk — which is what a small `Response` gives you — exercises
    // none of them, which is why the chunking is spelled out rather than left to the runtime.
    const mf = streamingFetch(['{"version":"v1","bra', 'nch":"trunk"}\n{"id":"a"}\n', '{"id":"b"}\n{"id":"c"}\n']);
    expect(await lines(transport(mf))).toEqual([
      { version: "v1", branch: "trunk" },
      { id: "a" },
      { id: "b" },
      { id: "c" },
    ]);
  });

  it("reassembles a multi-byte character split across two chunks", async () => {
    // `TextDecoder` without `{stream: true}` turns the half of a UTF-8 sequence at a chunk edge into U+FFFD, and the
    // other half into a second one — silent corruption of exactly the non-ASCII content nobody puts in a fixture.
    const encoded = new TextEncoder().encode('{"title":"café"}\n');
    const cut = encoded.indexOf(0xc3) + 1; // between the two bytes of "é"
    const mf = streamingFetch([encoded.slice(0, cut), encoded.slice(cut)]);
    expect(await lines(transport(mf))).toEqual([{ title: "café" }]);
  });

  it("yields a final line that is not newline-terminated", async () => {
    const mf = streamingFetch(['{"a":1}\n{"b":2}']);
    expect(await lines(transport(mf))).toEqual([{ a: 1 }, { b: 2 }]);
  });

  it("ignores blank lines and an empty body", async () => {
    expect(await lines(transport(streamingFetch(['{"a":1}\n\n\n{"b":2}\n'])))).toEqual([{ a: 1 }, { b: 2 }]);
    expect(await lines(transport(streamingFetch([])))).toEqual([]);
  });

  it("maps a non-2xx to the typed error before yielding anything", async () => {
    // The server resolves a checkout fully before it writes a byte, so a refusal is a clean status and not a
    // truncated stream. A caller must see it as the thrown error it would get from the buffered route.
    const mf = streamingFetch(['{"error":"no such project"}'], { status: 403 });
    await expect(lines(transport(mf))).rejects.toBeInstanceOf(ForbiddenError);
  });

  it("reports a line that is not JSON as a VellumError, not a bare SyntaxError", async () => {
    const mf = streamingFetch(['{"a":1}\nnot json at all\n']);
    const err = await lines(transport(mf), "/projects/p/checkout-stream")
      .then(() => { throw new Error("expected a rejection"); })
      .catch((e: unknown) => e as VellumError);
    expect(err).toBeInstanceOf(VellumError);
    expect(err.message).toMatch(/returned a line that is not JSON: not json at all/);
  });

  it("sends the session and correlation headers like every other request", async () => {
    const mf = streamingFetch(['{"a":1}\n']);
    const t = transport(mf);
    t.setSession("sess-7");
    await lines(t);
    expect(mf.last().headers["X-Session-Id"]).toBe("sess-7");
    expect(mf.last().headers["X-Correlation-Id"]).toBe("test-correlation");
    expect(mf.last().headers["Accept"]).toBe("application/x-ndjson");
  });

  it("wraps a fetch rejection as a NetworkError", async () => {
    const t = new VellumTransport({ baseUrl: BASE, fetch: async () => { throw new TypeError("Failed to fetch"); } });
    await expect(lines(t)).rejects.toBeInstanceOf(NetworkError);
  });
});
