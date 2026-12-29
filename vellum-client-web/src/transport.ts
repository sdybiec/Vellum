import {
  AuthError,
  ConflictError,
  type ConflictReason,
  ForbiddenError,
  LockUnavailableError,
  NetworkError,
  NotFoundError,
  PayloadTooLargeError,
  QuotaError,
  ResidencyError,
  UnavailableError,
  type UnavailableKind,
  ValidationError,
  VellumError,
} from "./errors.js";

/** The subset of `fetch` the transport needs — injectable so tests can supply a stub and the browser its native. */
export type FetchLike = (input: string, init?: RequestInit) => Promise<Response>;

export interface TransportOptions {
  /** Absolute base URL of the Vellum server, e.g. `https://vellum.example` (no trailing slash required). */
  baseUrl: string;
  /** Defaults to the global `fetch`. Supply one for tests or a custom (retrying) fetch. */
  fetch?: FetchLike;
  /** Mints an `X-Correlation-Id` per request so a browser action can be traced through the server logs. */
  correlationId?: () => string;
}

export interface RequestOptions {
  query?: Record<string, string | number | boolean | undefined>;
  /** A value to JSON-encode as the request body (sets `Content-Type: application/json`). */
  body?: unknown;
  /** `X-Idempotency-Key` — set on a retriable write (e.g. commit) so a replay is de-duplicated server-side. */
  idempotencyKey?: string;
  signal?: AbortSignal;
}

const SESSION_HEADER = "X-Session-Id";

/**
 * The HTTP transport for the Vellum JSON API: sets the session and correlation headers, encodes/decodes JSON, and maps
 * the server's status codes to the typed {@link VellumError} hierarchy. Holds the current session id (set by
 * {@link VellumClient.login}) and applies it to every request. Everything above this — the gateways — is transport
 * agnostic. Matches the wire contract of `RepositoryHttpClient` (the Java client) exactly.
 */
export class VellumTransport {
  private readonly baseUrl: string;
  private readonly fetchImpl: FetchLike;
  private readonly correlationId: () => string;
  private session: string | null = null;

  constructor(options: TransportOptions) {
    this.baseUrl = options.baseUrl.replace(/\/+$/, "");
    // The global `fetch` must be invoked with `this` === the global scope. A `WorkerGlobalScope` enforces this and
    // throws "Illegal invocation" if `fetch` is called as a bare method reference (a `window` is lenient), so bind the
    // default to `globalThis`. An injected `options.fetch` is used as-is (the caller owns its binding).
    const globalFetch = (globalThis as { fetch?: FetchLike }).fetch;
    const chosen = options.fetch ?? (globalFetch ? globalFetch.bind(globalThis) : undefined);
    if (!chosen) {
      throw new Error("no fetch available — pass options.fetch");
    }
    this.fetchImpl = chosen;
    this.correlationId = options.correlationId ?? defaultCorrelationId;
  }

  setSession(id: string | null): void {
    this.session = id;
  }

  currentSession(): string | null {
    return this.session;
  }

  /** The server base URL this transport targets (no trailing slash). */
  target(): string {
    return this.baseUrl;
  }

  /** Builds an absolute URL for `path` with an optional query string (undefined values are dropped). */
  url(path: string, query?: RequestOptions["query"]): string {
    const search = query
      ? Object.entries(query)
          .filter(([, v]) => v !== undefined)
          .map(([k, v]) => `${encodeURIComponent(k)}=${encodeURIComponent(String(v))}`)
          .join("&")
      : "";
    return this.baseUrl + path + (search ? `?${search}` : "");
  }

  async request<T>(method: string, path: string, options: RequestOptions = {}): Promise<T> {
    const headers: Record<string, string> = { "X-Correlation-Id": this.correlationId() };
    if (this.session) {
      headers[SESSION_HEADER] = this.session;
    }
    if (options.idempotencyKey) {
      headers["X-Idempotency-Key"] = options.idempotencyKey;
    }
    const init: RequestInit = { method, headers };
    if (options.body !== undefined) {
      headers["Content-Type"] = "application/json";
      init.body = JSON.stringify(options.body);
    }
    if (options.signal) {
      init.signal = options.signal;
    }

    let response: Response;
    try {
      response = await this.fetchImpl(this.url(path, options.query), init);
    } catch (cause) {
      throw new NetworkError(`request to ${path} failed (offline, TLS, or CORS)`, cause);
    }

    const text = await response.text();
    const parsed = text ? safeJson(text) : undefined;
    if (!response.ok) {
      throw toError(response, parsed);
    }
    return parsed as T;
  }

  /**
   * Sends a request with a **pre-encoded raw body** and an explicit `Content-Type` — the escape hatch the JSON
   * {@link request} isn't (it JSON-encodes its body). Used for the NDJSON streaming-commit path, whose body is one
   * header line plus one operation per line, not a single JSON document. Session/correlation/idempotency headers and
   * the typed-error mapping are applied identically to {@link request}; only the body encoding differs.
   */
  async requestRaw<T>(
    method: string,
    path: string,
    raw: { body: string; contentType: string; query?: RequestOptions["query"]; idempotencyKey?: string; signal?: AbortSignal },
  ): Promise<T> {
    const headers: Record<string, string> = {
      "X-Correlation-Id": this.correlationId(),
      "Content-Type": raw.contentType,
    };
    if (this.session) {
      headers[SESSION_HEADER] = this.session;
    }
    if (raw.idempotencyKey) {
      headers["X-Idempotency-Key"] = raw.idempotencyKey;
    }
    const init: RequestInit = { method, headers, body: raw.body };
    if (raw.signal) {
      init.signal = raw.signal;
    }

    let response: Response;
    try {
      response = await this.fetchImpl(this.url(path, raw.query), init);
    } catch (cause) {
      throw new NetworkError(`request to ${path} failed (offline, TLS, or CORS)`, cause);
    }

    const text = await response.text();
    const parsed = text ? safeJson(text) : undefined;
    if (!response.ok) {
      throw toError(response, parsed);
    }
    return parsed as T;
  }

  /**
   * Sends **binary** and reads a JSON reply — `POST /blobs`, whose body is the file's bytes rather than a document.
   * The JSON {@link request} cannot express this (it JSON-encodes its body) and {@link requestRaw} is string-only, so
   * bytes need their own door. Session, correlation and error mapping are identical.
   */
  async requestBytes<T>(
    method: string,
    path: string,
    raw: { body: Uint8Array; contentType?: string; query?: RequestOptions["query"]; signal?: AbortSignal },
  ): Promise<T> {
    const headers: Record<string, string> = {
      "X-Correlation-Id": this.correlationId(),
      "Content-Type": raw.contentType ?? "application/octet-stream",
    };
    if (this.session) {
      headers[SESSION_HEADER] = this.session;
    }
    const init: RequestInit = { method, headers, body: raw.body as BodyInit };
    if (raw.signal) {
      init.signal = raw.signal;
    }

    let response: Response;
    try {
      response = await this.fetchImpl(this.url(path, raw.query), init);
    } catch (cause) {
      throw new NetworkError(`request to ${path} failed (offline, TLS, or CORS)`, cause);
    }

    const text = await response.text();
    const parsed = text ? safeJson(text) : undefined;
    if (!response.ok) {
      throw toError(response, parsed);
    }
    return parsed as T;
  }

  /**
   * Reads a **binary** response — `GET /blobs/{hash}`, whose body is the file itself. A 404 resolves to `null`
   * rather than throwing, because "the server does not have this blob" is an answer an offline-first client acts on
   * (fall back to the local cache) rather than an error; every other non-2xx maps to the usual typed error.
   */
  async fetchBytes(path: string, options: { query?: RequestOptions["query"]; signal?: AbortSignal } = {}): Promise<Uint8Array | null> {
    const headers: Record<string, string> = { "X-Correlation-Id": this.correlationId() };
    if (this.session) {
      headers[SESSION_HEADER] = this.session;
    }
    const init: RequestInit = { method: "GET", headers };
    if (options.signal) {
      init.signal = options.signal;
    }

    let response: Response;
    try {
      response = await this.fetchImpl(this.url(path, options.query), init);
    } catch (cause) {
      throw new NetworkError(`request to ${path} failed (offline, TLS, or CORS)`, cause);
    }

    if (response.status === 404) {
      return null;
    }
    if (!response.ok) {
      const text = await response.text();
      throw toError(response, text ? safeJson(text) : undefined);
    }
    return new Uint8Array(await response.arrayBuffer());
  }

  /**
   * Reads an **NDJSON** response one line at a time — the receiving half of the streaming pair whose sending half is
   * {@link requestRaw} (spec §3.2). Yields each line's parsed JSON as it arrives off the socket.
   *
   * <p>The reason this is a generator rather than a method returning an array is the only property streaming buys on
   * this side: the body is never held as one string, and never parsed as one document. A checkout of a large project
   * is a megabytes-long response, and `await response.text()` followed by `JSON.parse` peaks at roughly three copies
   * of it — the text, the parse tree, and the result. Consuming it line by line peaks at one line plus whatever the
   * caller accumulates. That is exactly what the desktop client's `receiveCheckoutStream` does with a
   * `BufferedReader`, and keeping the shape the same keeps the two clients' memory behaviour the same.
   *
   * <p>Non-2xx is mapped to the usual typed error <em>before</em> the first line is yielded, which the server makes
   * possible by resolving a checkout fully before it writes any bytes: a caller therefore sees an authorization or
   * lookup failure as a thrown error, not as a truncated stream.
   *
   * <p>A response with no readable `body` (a `fetch` polyfill, or a stub that supplies only text) falls back to
   * buffering the whole body and splitting it. That is a correctness fallback, not a fast path: it yields the same
   * lines and loses the memory property.
   */
  async *streamNdjson(
    method: string,
    path: string,
    options: { query?: RequestOptions["query"]; signal?: AbortSignal } = {},
  ): AsyncGenerator<unknown, void, undefined> {
    const headers: Record<string, string> = {
      "X-Correlation-Id": this.correlationId(),
      Accept: "application/x-ndjson",
    };
    if (this.session) {
      headers[SESSION_HEADER] = this.session;
    }
    const init: RequestInit = { method, headers };
    if (options.signal) {
      init.signal = options.signal;
    }

    let response: Response;
    try {
      response = await this.fetchImpl(this.url(path, options.query), init);
    } catch (cause) {
      throw new NetworkError(`request to ${path} failed (offline, TLS, or CORS)`, cause);
    }
    if (!response.ok) {
      const text = await response.text();
      throw toError(response, text ? safeJson(text) : undefined);
    }

    const body = (response as { body?: ReadableStream<Uint8Array> | null }).body;
    if (!body) {
      for (const line of (await response.text()).split("\n")) {
        if (line.trim()) yield parseLine(line, path);
      }
      return;
    }

    const reader = body.getReader();
    const decoder = new TextDecoder();
    let pending = "";
    let drained = false;
    try {
      for (;;) {
        const { done, value } = await reader.read();
        if (done) break;
        pending += decoder.decode(value, { stream: true });
        // A chunk boundary falls wherever the network put it, so a line can span chunks and a chunk can hold many.
        for (let nl = pending.indexOf("\n"); nl >= 0; nl = pending.indexOf("\n")) {
          const line = pending.slice(0, nl);
          pending = pending.slice(nl + 1);
          if (line.trim()) yield parseLine(line, path);
        }
      }
      pending += decoder.decode(); // flush any partial multi-byte sequence the last chunk ended on
      drained = true;
      if (pending.trim()) yield parseLine(pending, path);
    } finally {
      // A caller that stops iterating early (a `break`, or an error downstream) leaves the socket open otherwise.
      if (!drained) await reader.cancel().catch(() => undefined);
      reader.releaseLock();
    }
  }
}

/**
 * Parses one NDJSON line. A `SyntaxError` here means the server sent something that is not the protocol, so it is
 * re-thrown as a {@link VellumError} — a caller branching on the typed hierarchy should not have to also catch bare
 * `SyntaxError` to cover a malformed response. 502 is the closest honest status from the client's seat: the request
 * itself succeeded, and what came back was not what the route promises.
 */
function parseLine(line: string, path: string): unknown {
  try {
    return JSON.parse(line);
  } catch {
    throw new VellumError(`${path} returned a line that is not JSON: ${line.slice(0, 120)}`, 502);
  }
}

function safeJson(text: string): unknown {
  try {
    return JSON.parse(text);
  } catch {
    return { error: text };
  }
}

function messageOf(parsed: unknown): string | undefined {
  return parsed && typeof parsed === "object" && "error" in parsed
    ? String((parsed as { error: unknown }).error)
    : undefined;
}

function toError(response: Response, parsed: unknown): VellumError {
  const status = response.status;
  const correlationId = response.headers.get("X-Correlation-Id") ?? undefined;
  const message = messageOf(parsed) ?? `${status} ${response.statusText}`;
  switch (status) {
    case 401:
      return new AuthError(message, status, correlationId);
    case 402: {
      const scope = response.headers.get("X-Quota-Scope") ?? undefined;
      return new QuotaError(message, status, scope, correlationId);
    }
    case 403:
      return new ForbiddenError(message, status, correlationId);
    case 404:
      return new NotFoundError(message, status, correlationId);
    case 409: {
      // The status carries several outcomes with opposite remedies; the header says which. See ConflictError.
      const reason = response.headers.get("X-Vellum-Conflict") ?? undefined;
      return new ConflictError(message, status, reason as ConflictReason | undefined, correlationId);
    }
    case 413:
      return new PayloadTooLargeError(message, status, correlationId);
    case 422:
      return new ValidationError(message, status, correlationId);
    case 451: {
      // Jurisdictional refusal. The three headers are the structured form of what the message says in prose,
      // and they are what lets a caller route rather than parse. See ResidencyError.
      return new ResidencyError(
        message,
        status,
        response.headers.get("X-Vellum-Residency-Tenant") ?? undefined,
        response.headers.get("X-Vellum-Residency-Pinned-Region") ?? undefined,
        response.headers.get("X-Vellum-Residency-Node-Region") ?? undefined,
        correlationId,
      );
    }
    case 423: {
      // The holder's remaining lease, as a ceiling on a wait — never as the wait. See LockUnavailableError.
      const lease = Number(response.headers.get("Retry-After"));
      return new LockUnavailableError(message, status, Number.isFinite(lease) ? lease : undefined, correlationId);
    }
    case 429:
    case 503: {
      const header = response.headers.get("Retry-After");
      const retryAfter = header ? Number(header) : undefined;
      const kind = (response.headers.get("X-Vellum-Unavailable") ?? undefined) as UnavailableKind | undefined;
      const reason = parsed && typeof parsed === "object" ? (parsed as { reason?: unknown }).reason : undefined;
      return new UnavailableError(message, status, Number.isFinite(retryAfter) ? retryAfter : undefined, correlationId, kind,
        typeof reason === "string" ? reason : undefined);
    }
    default:
      return new VellumError(message, status, correlationId);
  }
}

function defaultCorrelationId(): string {
  const c = (globalThis as { crypto?: { randomUUID?: () => string } }).crypto;
  return c?.randomUUID ? c.randomUUID() : Math.random().toString(36).slice(2);
}
