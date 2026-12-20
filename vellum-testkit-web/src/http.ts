import type { FetchLike } from "@emf-vellum/client";
import type { MemoryVellumServer } from "./memory-server.js";
import { DEFAULT_BRANCH, VellumError } from "@emf-vellum/client";
import type { RemoteRole } from "@emf-vellum/client";

/** One captured HTTP call — what the transport actually put on the wire. */
export interface CapturedRequest {
  method: string;
  url: string;
  /** The path, without origin or query string — what a route match keys on. */
  path: string;
  headers: Record<string, string>;
  /** The request body parsed as JSON, or undefined when there was none or it was not JSON (e.g. an NDJSON stream). */
  body: unknown;
  /** The raw request body, verbatim — for asserting on non-JSON bodies. */
  rawBody?: string;
}

/** A canned reply for {@link mockFetch}. */
export interface MockReply {
  status?: number;
  json?: unknown;
  text?: string;
  headers?: Record<string, string>;
}

export interface MockFetch {
  /** Pass this as `VellumClient.open(url, { fetch })`. */
  fetch: FetchLike;
  /** Every request, in order. */
  calls: CapturedRequest[];
  /** The most recent request; throws when none was made, because an empty assertion is a silent pass. */
  last(): CapturedRequest;
}

/**
 * A scripted `fetch`. Pass one {@link MockReply} to answer every call the same way, or a function to script a
 * sequence — a login, then the call under test, then a failure. Every request is recorded, so a test can assert on
 * what went out (a header, an idempotency key, a body) and not only on what came back.
 *
 * Reach for this when the *HTTP shape* is the subject. When the subject is the offline loop, use
 * {@link openTestWorkspace} instead: it runs the real host over {@link MemoryVellumServer}, and asserting on states
 * rather than on request bodies survives a change to the wire format.
 */
export function mockFetch(reply: MockReply | ((call: CapturedRequest, index: number) => MockReply)): MockFetch {
  const calls: CapturedRequest[] = [];
  const fetch: FetchLike = async (input, init) => {
    const captured = capture(input, init);
    calls.push(captured);
    return respond(typeof reply === "function" ? reply(captured, calls.length - 1) : reply);
  };
  return {
    fetch,
    calls,
    last() {
      const call = calls[calls.length - 1];
      if (!call) throw new Error("no fetch calls were captured");
      return call;
    },
  };
}

/**
 * The routes {@link vellumServerFetch} answers, in the order it tries them.
 *
 * A route may answer asynchronously. Most do not need to — the double's state is in memory — but the metamodel
 * catalog addresses content by SHA-256, and Web Crypto's digest is a promise. Computing that hash rather than
 * inventing a token is what lets a contract check compare it to the browser's own `sha256Hex`, so the async return
 * buys a real assertion rather than convenience.
 */
export type Route = (call: CapturedRequest, server: MemoryVellumServer)
  => MockReply | Promise<MockReply | undefined> | undefined;

/** The project id in a `/projects/{id}/...` path, decoded, or undefined when the path is not one. */
const projectIn = (path: string, tail: string): string | undefined => {
  const match = new RegExp(`^/projects/([^/]+)/${tail}$`).exec(path);
  return match ? decodeURIComponent(match[1]!) : undefined;
};

/** The value of one query parameter of a captured request's URL. */
const queryOf = (call: CapturedRequest, name: string): string | undefined => {
  const query = call.url.split("?")[1];
  if (query === undefined) return undefined;
  const found = new URLSearchParams(query).get(name);
  return found === null ? undefined : found;
};

/** Turns a refusal the server models into the status the transport maps back to a typed error. */
function refusal(run: () => MockReply): MockReply {
  try {
    return run();
  } catch (err) {
    return asRefusal(err);
  }
}

/** The async form of {@link refusal}, for a route whose server call returns a promise. */
async function refusalAsync(run: () => Promise<MockReply>): Promise<MockReply> {
  try {
    return await run();
  } catch (err) {
    return asRefusal(err);
  }
}

/**
 * Bytes to base64 and back, for the metamodel routes — spelled out from the alphabet rather than delegating.
 *
 * Not delegating is the point. The client encodes with `btoa` plus its own chunking, and the contract asserts that
 * arbitrary bytes survive a round trip through this double. If the double called `btoa` too, the check would pass
 * for *any* pair of mutually inverse functions — including a pair that agreed on a wrong answer — and would say
 * nothing about the chunking, which is the part that can actually be wrong. Two independent implementations
 * agreeing is evidence; one implementation agreeing with itself is not. This is the same reasoning that puts the
 * literal `e3b0c442…` in the blob contract's empty-blob check.
 *
 * `Buffer` is not an option here either way: the testkit has to run in a browser, not only under Node.
 */
const ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

function base64(data: Uint8Array): string {
  let out = "";
  for (let i = 0; i < data.length; i += 3) {
    const a = data[i]!;
    const b = i + 1 < data.length ? data[i + 1]! : 0;
    const c = i + 2 < data.length ? data[i + 2]! : 0;
    const group = (a << 16) | (b << 8) | c;
    out += ALPHABET[(group >> 18) & 63]! + ALPHABET[(group >> 12) & 63]!
      + (i + 1 < data.length ? ALPHABET[(group >> 6) & 63]! : "=")
      + (i + 2 < data.length ? ALPHABET[group & 63]! : "=");
  }
  return out;
}

function bytes(text: string): Uint8Array {
  const clean = text.replace(/=+$/, "");
  const out = new Uint8Array(Math.floor((clean.length * 6) / 8));
  let group = 0;
  let bits = 0;
  let at = 0;
  for (const character of clean) {
    const value = ALPHABET.indexOf(character);
    if (value < 0) throw new VellumError(`not base64: ${JSON.stringify(text.slice(0, 40))}`, 400);
    group = (group << 6) | value;
    bits += 6;
    if (bits >= 8) {
      bits -= 8;
      out[at++] = (group >> bits) & 0xff;
    }
  }
  return out;
}

function asRefusal(err: unknown): MockReply {
  const status = (err as { status?: unknown }).status;
  const message = err instanceof Error ? err.message : String(err);
  return { status: typeof status === "number" ? status : 400, json: { error: message } };
}

/**
 * The routes {@link vellumServerFetch} answers, in the order it tries them.
 *
 * Every one is served out of {@link MemoryVellumServer}'s real state. They used to be partly canned — `branches`
 * answered `["trunk"]` whatever the project had, `contentType` and `metamodel` answered `null` whatever `share`
 * recorded, `head` ignored the branch, and ACL, tags and delete were not routed at all — which meant a unit test
 * written against this double agreed with a fixture rather than with a server. `GATEWAY_CONTRACT` runs the real
 * gateways against this and against a live server, so a canned answer now fails.
 */
const ROUTES: Route[] = [
  (call) => (call.method === "POST" && call.path === "/login" ? { json: { sessionId: "testkit-session" } } : undefined),
  (call) => (call.method === "POST" && call.path === "/logout" ? { json: {} } : undefined),
  (call) => (call.method === "GET" && call.path === "/readyz" ? { json: { status: "UP" } } : undefined),
  (call, server) => (call.method === "GET" && call.path === "/projects" ? { json: { projects: server.projectIds() } } : undefined),
  (call, server) => {
    const id = projectIn(call.path, "head");
    return id !== undefined && call.method === "GET"
      ? refusal(() => ({ json: { version: server.head(id, queryOf(call, "branch") ?? DEFAULT_BRANCH) } }))
      : undefined;
  },
  (call, server) => {
    const id = projectIn(call.path, "branches");
    if (id === undefined || call.method !== "GET") return undefined;
    return refusal(() => {
      const heads = server.branchList(id);
      return { json: { branches: heads.map((b) => b.name), heads } };
    });
  },
  (call, server) => {
    const id = projectIn(call.path, "contentType");
    return id !== undefined && call.method === "GET"
      ? refusal(() => ({ json: { contentType: server.contentTypeOf(id) } }))
      : undefined;
  },
  (call, server) => {
    const id = projectIn(call.path, "metamodel");
    return id !== undefined && call.method === "GET"
      ? refusal(() => ({ json: { metamodel: server.metamodelOf(id) } }))
      : undefined;
  },
  (call, server) => {
    const id = projectIn(call.path, "history");
    return id !== undefined && call.method === "GET"
      ? refusal(() => ({ json: { versions: server.historyRows(id, queryOf(call, "branch") ?? DEFAULT_BRANCH) } }))
      : undefined;
  },
  (call, server) => {
    const id = projectIn(call.path, "tags");
    if (id === undefined) return undefined;
    if (call.method === "GET") return refusal(() => ({ json: { tags: server.tagsOf(id) } }));
    if (call.method === "POST") {
      const body = call.body as { name?: string; version?: string } | undefined;
      return refusal(() => {
        server.tag(id, String(body?.version), String(body?.name));
        return { json: { tagged: true } };
      });
    }
    if (call.method === "DELETE") {
      return refusal(() => ({ json: { removed: server.removeTag(id, queryOf(call, "name") ?? "") } }));
    }
    return undefined;
  },
  (call, server) => {
    const id = projectIn(call.path, "acl");
    return id !== undefined && call.method === "GET"
      ? refusal(() => ({ json: { grants: server.grantsOf(id) } }))
      : undefined;
  },
  (call, server) => {
    const match = /^\/projects\/([^/]+)\/acl\/([^/]+)$/.exec(call.path);
    if (!match) return undefined;
    const id = decodeURIComponent(match[1]!);
    const user = decodeURIComponent(match[2]!);
    if (call.method === "PUT") {
      const role = (call.body as { role?: RemoteRole } | undefined)?.role;
      return refusal(() => {
        server.grantTo(id, user, role as RemoteRole);
        return { json: { granted: true } };
      });
    }
    if (call.method === "DELETE") {
      return refusal(() => {
        server.revokeFrom(id, user);
        return { json: { revoked: true } };
      });
    }
    return undefined;
  },
  // The project's metamodel *content* (ADR 0008 Option B(i)) — base64-in-JSON, as the live server encodes it. Note
  // this is a different route from `metamodel` above, which answers the schema's identifier: a project can name a
  // metamodel it never uploaded, so `metamodel` non-null and `metamodelContent` null is a real state.
  (call, server) => {
    const id = projectIn(call.path, "metamodelContent");
    if (id === undefined) return undefined;
    if (call.method === "GET") {
      return refusal(() => {
        const content = server.metamodelContentOf(id);
        return { json: { content: content === null ? null : base64(content) } };
      });
    }
    if (call.method === "POST") {
      const sent = (call.body as { content?: string } | undefined)?.content;
      return refusal(() => {
        server.uploadMetamodelContent(id, bytes(sent ?? ""));
        return { json: { uploaded: id } };
      });
    }
    return undefined;
  },
  // The server-wide metamodel catalog (Option B(ii)). Not project-scoped: one path, no id.
  (call, server) => {
    if (call.path !== "/metamodels") return undefined;
    if (call.method === "GET") {
      const nsUri = queryOf(call, "nsUri");
      if (nsUri === undefined) return { json: { nsUris: server.catalogNsUris() } };
      return refusalAsync(async () => {
        const entry = await server.catalogEntry(nsUri);
        return { json: entry === null ? { content: null, hash: null } : { content: base64(entry.content), hash: entry.hash } };
      });
    }
    if (call.method === "POST") {
      const body = call.body as { nsUri?: string; content?: string } | undefined;
      return refusalAsync(async () => ({
        json: { hash: await server.putCatalogMetamodel(body?.nsUri ?? "", bytes(body?.content ?? "")) },
      }));
    }
    return undefined;
  },
  (call, server) => {
    const id = projectIn(call.path, "delete");
    if (id === undefined || call.method !== "POST") return undefined;
    const confirm = (call.body as { confirm?: string } | undefined)?.confirm;
    return refusal(() => {
      server.deleteProject(id, confirm ?? "");
      return { json: { deleted: true } };
    });
  },
];

/**
 * A `fetch` that answers the **online** reads a browser app makes — login, the project catalog, per-project head,
 * branches, content type — out of a {@link MemoryVellumServer}, so the catalog a component renders and the workspace
 * it edits are the same server rather than two fixtures that agree only until one is edited.
 *
 * It is not the whole REST surface, and it does not pretend to be: an unrouted path comes back as a 404 naming the
 * method and path, which is a legible failure rather than an empty object that makes a test pass for the wrong
 * reason. Pass `extraRoutes` to answer more, or drop to {@link mockFetch} when the response is the subject.
 */
export function vellumServerFetch(server: MemoryVellumServer, extraRoutes: Route[] = []): MockFetch {
  const calls: CapturedRequest[] = [];
  const routes = [...extraRoutes, ...ROUTES];
  const fetch: FetchLike = async (input, init) => {
    const captured = capture(input, init);
    calls.push(captured);
    for (const route of routes) {
      const reply = await route(captured, server);
      if (reply) return respond(reply);
    }
    return respond({
      status: 404,
      json: { message: `testkit server has no route for ${captured.method} ${captured.path}` },
    });
  };
  return {
    fetch,
    calls,
    last() {
      const call = calls[calls.length - 1];
      if (!call) throw new Error("no fetch calls were captured");
      return call;
    },
  };
}

/** Records one outgoing request. */
function capture(input: string, init?: { method?: string; headers?: unknown; body?: unknown }): CapturedRequest {
  const headers: Record<string, string> = {};
  const raw = init?.headers as Record<string, string> | undefined;
  if (raw) for (const [k, v] of Object.entries(raw)) headers[k] = v;
  const rawBody = typeof init?.body === "string" ? init.body : undefined;
  return {
    method: init?.method ?? "GET",
    url: input,
    path: pathOf(input),
    headers,
    body: rawBody === undefined ? undefined : tryJson(rawBody),
    ...(rawBody !== undefined ? { rawBody } : {}),
  };
}

/** Builds the `Response` a reply describes. */
function respond(reply: MockReply): Response {
  const body = reply.text !== undefined ? reply.text : reply.json !== undefined ? JSON.stringify(reply.json) : "";
  return new Response(body, {
    status: reply.status ?? 200,
    headers: { "Content-Type": "application/json", ...(reply.headers ?? {}) },
  });
}

/** The path of a URL, absolute or relative, with the query string dropped. */
function pathOf(url: string): string {
  try {
    return new URL(url).pathname;
  } catch {
    return (url.split("?")[0] ?? url) || "/";
  }
}

/** Parses `text` as JSON, or undefined when it is not one JSON document (e.g. an NDJSON commit stream). */
function tryJson(text: string): unknown {
  try {
    return JSON.parse(text);
  } catch {
    return undefined;
  }
}
