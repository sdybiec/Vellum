/**
 * Typed errors mapped from the server's HTTP status codes (see `RepositoryHttpServer.statusFor`). Every rejection from
 * the transport is a {@link VellumError} subclass, so callers can branch on the failure kind rather than parse strings.
 */

/** Base class for every error surfaced by the client. Carries the HTTP status and the server's `{error}` message. */
export class VellumError extends Error {
  constructor(
    override message: string,
    readonly status: number,
    /** The `X-Correlation-Id` the server echoed, for cross-referencing server logs. */
    readonly correlationId?: string,
  ) {
    super(message);
    this.name = new.target.name;
  }
}

/** 401 — no/invalid/expired session. The client should re-authenticate (login) and retry. */
export class AuthError extends VellumError {}

/** 403 — the session is valid but lacks the required permission (e.g. READ/WRITE/ADMIN on the project). */
export class ForbiddenError extends VellumError {}

/** 404 — the addressed resource (project, version, …) does not exist. */
export class NotFoundError extends VellumError {}

/**
 * 409 — a conflict. {@link reason} says which, from the server's `X-Vellum-Conflict` header, because the status alone
 * carries several outcomes whose remedies are opposites:
 *
 * - `"stale-base"` — the head moved. Update, then retry; re-sending the same base is refused again, forever.
 * - `"locked"` — another client holds the sync lock. **Wait**; updating cannot release someone else's lock.
 * - `"already-exists"` — a create collided with an existing id. Neither retrying nor updating helps.
 * - `"model-upgraded"` — an update was refused because the project's metamodel was upgraded after this client's version, so
 *   no changes lead to the head. A workspace without uncommitted edits takes the project again by itself, so from its
 *   `update` this means that it has some, and they are still there. Show them to the user; `revert()` gives them up, and
 *   the update after it reloads.
 * - `"last-admin"` — an ACL change would strand the project. Not contention at all.
 *
 * `undefined` on a server too old to tag its 409s: treat it as `"stale-base"`, whose remedy is merely wasteful rather
 * than wrong when applied to a lock. The header is on the server's CORS expose list, which is what lets a browser read
 * it at all.
 */
export class ConflictError extends VellumError {
  constructor(message: string, status: number, readonly reason?: ConflictReason, correlationId?: string) {
    super(message, status, correlationId);
  }
}

/** The values `X-Vellum-Conflict` carries; see {@link ConflictError.reason}. */
export type ConflictReason = "stale-base" | "locked" | "already-exists" | "last-admin" | "model-upgraded";

/** 402 — a quota was exhausted. {@link scope} names which budget (identity/tenant), from `X-Quota-Scope`. */
export class QuotaError extends VellumError {
  constructor(message: string, status: number, readonly scope?: string, correlationId?: string) {
    super(message, status, correlationId);
  }
}

/**
 * 429 / 503 — rate-limited, overloaded, draining, or the project is closed for maintenance. {@link retryAfterSeconds} is the
 * server's `Retry-After`, if given. {@link kind} says which 503 it was, from `X-Vellum-Unavailable`: `"maintenance"` means
 * an operator closed this one project for a while, so tell the user their edits are kept and try again later.
 * {@link reason} is then what the operator wrote; undefined when nothing was, or when the server is older than 1.10.0.
 */
export class UnavailableError extends VellumError {
  constructor(
    message: string,
    status: number,
    readonly retryAfterSeconds?: number,
    correlationId?: string,
    readonly kind?: UnavailableKind,
    readonly reason?: string,
  ) {
    super(message, status, correlationId);
  }
}

/** The values `X-Vellum-Unavailable` carries; see {@link UnavailableError.kind}. */
export type UnavailableKind = "draining" | "overloaded" | "event-stream-capacity" | "maintenance";

/**
 * 451 — refused on jurisdictional grounds: this node may not serve the tenant that owns the project
 * (data residency). Not a credential failure, which is why the server answers 451 and not 403: the remedy is
 * to send the request to the fleet in {@link pinnedRegion}, not to re-authenticate.
 *
 * The three fields come from the `X-Vellum-Residency-*` headers, which the server exposes to browsers through
 * CORS for this purpose. They are optional because a server older than those headers sends none, exactly as
 * {@link ConflictError.reason} is optional — the message carries all three in prose either way.
 */
export class ResidencyError extends VellumError {
  constructor(
    message: string,
    status: number,
    readonly tenant?: string,
    readonly pinnedRegion?: string,
    readonly nodeRegion?: string,
    correlationId?: string,
  ) {
    super(message, status, correlationId);
  }
}

/** 422 — the server rejected a commit's model as invalid (a validation rule failed). Fix the model and retry. */
export class ValidationError extends VellumError {}

/**
 * 423 — the project's `sync` lock is held by someone else.
 *
 * {@link retryAfterSeconds} is the holder's remaining lease, from `Retry-After`. It is a **ceiling, not a delay**: a
 * lock is held for a measured p95 of 1 ms against a 30 s lease, so sleeping it out would be roughly 30,000x worse than
 * backing off. Use it to bound a wait and to tell a user how long this could last — never as the wait itself.
 */
export class LockUnavailableError extends VellumError {
  constructor(message: string, status: number, readonly retryAfterSeconds?: number, correlationId?: string) {
    super(message, status, correlationId);
  }
}

/**
 * A locked sync outlived its lock lease, and another client took the project before it could commit.
 *
 * Raised client-side rather than mapped from a status, and it can be stated as a fact rather than guessed: inside a
 * locked sync this client *is* the lock owner, and the server's `heldByOther` check is false for the owner — so being
 * told the project is locked there has exactly one explanation. Nothing was committed and the local edits are intact;
 * what was lost is the work, since the merge was computed against a project this client no longer owned. Redo the
 * sync rather than resending it.
 */
export class LeaseExpiredError extends VellumError {
  constructor(message: string, readonly heldForMillis: number, correlationId?: string) {
    super(message, 409, correlationId);
  }
}

/** 413 — the request body exceeded the server's limit (e.g. a change package too large for one request). */
export class PayloadTooLargeError extends VellumError {}

/** A transport-level failure with no HTTP response — offline, DNS, TLS, or a CORS block. Status is 0. */
export class NetworkError extends VellumError {
  constructor(message: string, readonly cause?: unknown) {
    super(message, 0);
  }
}

/**
 * A **local** single-writer failure (status 0, no server involved): the workspace's durable store is already open in
 * another tab or worker of this origin. The OPFS pending log is backed by a synchronous access handle, which the browser
 * makes exclusive per file per origin — so a second live worker for the same workspace cannot acquire it. This is the
 * browser realization of the one-writer-per-workspace guarantee the {@link https Web Locks} name also expresses; unlike
 * the server's 423 {@link LockUnavailableError}, it is raised entirely client-side when the workspace is opened. A tab
 * that catches it should defer to the active tab (open read-only, or wait for the other tab to release) rather than
 * retry immediately. Like every class here it survives the worker boundary intact — see {@link WireError} — which
 * matters because the workspace is opened *in* the worker, so this is always thrown on the far side of it.
 */
export class WorkspaceBusyError extends VellumError {
  constructor(message: string, readonly cause?: unknown) {
    super(message, 0);
  }
}

/**
 * A push kept being refused until its retry budget ran out. Nothing was committed; the edits are still pending.
 *
 * <p>Not a failure of the commit so much as of the *wait*: every attempt was refused because the project was busy,
 * and the loop gave up before the contention did. The work is intact and the next push will carry it. Retry later,
 * or give the operation a longer deadline.
 *
 * <p>{@link attempts} beside {@link elapsedMillis} is what separates the two ways this happens, which look identical
 * without it: many attempts over a short span is losing repeatedly to busy peers — contention, where a longer
 * deadline helps. Few attempts over a long span is a saturated server, where it does not.
 */
export class SyncNotConvergedError extends VellumError {
  constructor(
    readonly verb: string,
    readonly projectId: string,
    readonly attempts: number,
    readonly elapsedMillis: number,
  ) {
    super(
      `${verb} of '${projectId}' did not converge: ${attempts} attempt(s) over ${elapsedMillis} ms were each ` +
        `refused because the project was busy. The work is still pending locally and the next ${verb} will carry ` +
        "it; retry later, or give the operation a longer deadline via SyncRetry.defaults({ deadlineMillis })",
      409,
    );
  }
}

// ---- crossing the worker boundary --------------------------------------------------------------------------------

/**
 * The wire form of an error crossing the main↔worker RPC boundary (`RpcResponse`).
 *
 * <h2>Why this is more than `{name, message}`</h2>
 * `postMessage` structured-clones its payload, and a clone of an `Error` is not an instance of its class — the
 * prototype does not travel. So an error thrown inside the worker used to arrive on the main thread as a bare
 * {@link Error} carrying only the text, and **every `instanceof` check against it was false**. That is not a cosmetic
 * loss: the whole point of a typed refusal is that an app branches on the class rather than matching a message, and
 * the app-facing half of this SDK — `WorkspaceFacade` — is entirely on the far side of that boundary. A
 * {@link LeaseExpiredError} that arrives as an `Error` named `"LeaseExpiredError"` cannot be told from a lock someone
 * else holds without parsing prose, which is exactly what the types exist to avoid.
 *
 * <p>So the class is carried by name and rebuilt on arrival, along with the fields the subclass adds — a conflict's
 * {@link ConflictError.reason}, a lock's {@link LockUnavailableError.retryAfterSeconds}, a lost lease's
 * {@link LeaseExpiredError.heldForMillis}. Those fields are the actionable part; a message that mentions them is not.
 */
export interface WireError {
  name: string;
  message: string;
  status?: number;
  correlationId?: string;
  /** The class-specific fields, per {@link WIRE_TYPES}. Absent for classes that add none. */
  extra?: Record<string, string | number>;
}

/**
 * One entry per {@link VellumError} subclass: how to read its extra fields, and how to rebuild it.
 *
 * <p>Kept as data rather than an `instanceof` ladder so `errors.test.ts` can assert every exported subclass has an
 * entry — a new error type that forgets to register here would otherwise degrade silently to the base class the first
 * time it crossed a worker, months after it was written.
 */
const WIRE_TYPES: Record<
  string,
  { extra?: (error: VellumError) => Record<string, string | number | undefined>; revive: (w: WireError) => VellumError }
> = {
  VellumError: { revive: (w) => new VellumError(w.message, w.status ?? 0, w.correlationId) },
  AuthError: { revive: (w) => new AuthError(w.message, w.status ?? 401, w.correlationId) },
  ForbiddenError: { revive: (w) => new ForbiddenError(w.message, w.status ?? 403, w.correlationId) },
  NotFoundError: { revive: (w) => new NotFoundError(w.message, w.status ?? 404, w.correlationId) },
  ValidationError: { revive: (w) => new ValidationError(w.message, w.status ?? 422, w.correlationId) },
  PayloadTooLargeError: { revive: (w) => new PayloadTooLargeError(w.message, w.status ?? 413, w.correlationId) },
  ConflictError: {
    extra: (e) => ({ reason: (e as ConflictError).reason }),
    revive: (w) =>
      new ConflictError(w.message, w.status ?? 409, w.extra?.reason as ConflictReason | undefined, w.correlationId),
  },
  QuotaError: {
    extra: (e) => ({ scope: (e as QuotaError).scope }),
    revive: (w) => new QuotaError(w.message, w.status ?? 402, w.extra?.scope as string | undefined, w.correlationId),
  },
  UnavailableError: {
    extra: (e) => ({
      retryAfterSeconds: (e as UnavailableError).retryAfterSeconds,
      kind: (e as UnavailableError).kind,
      reason: (e as UnavailableError).reason,
    }),
    revive: (w) =>
      new UnavailableError(
        w.message,
        w.status ?? 503,
        w.extra?.retryAfterSeconds as number | undefined,
        w.correlationId,
        w.extra?.kind as UnavailableKind | undefined,
        w.extra?.reason as string | undefined,
      ),
  },
  ResidencyError: {
    // All three, because the point of the type is that a caller can route on them: a residency refusal that
    // crossed the worker boundary carrying only its message would be a base error with prose, which is the
    // state this type was added to end.
    extra: (e) => ({
      tenant: (e as ResidencyError).tenant,
      pinnedRegion: (e as ResidencyError).pinnedRegion,
      nodeRegion: (e as ResidencyError).nodeRegion,
    }),
    revive: (w) =>
      new ResidencyError(
        w.message,
        w.status ?? 451,
        w.extra?.tenant as string | undefined,
        w.extra?.pinnedRegion as string | undefined,
        w.extra?.nodeRegion as string | undefined,
        w.correlationId,
      ),
  },
  LockUnavailableError: {
    extra: (e) => ({ retryAfterSeconds: (e as LockUnavailableError).retryAfterSeconds }),
    revive: (w) =>
      new LockUnavailableError(w.message, w.status ?? 423, w.extra?.retryAfterSeconds as number | undefined, w.correlationId),
  },
  LeaseExpiredError: {
    extra: (e) => ({ heldForMillis: (e as LeaseExpiredError).heldForMillis }),
    revive: (w) => new LeaseExpiredError(w.message, (w.extra?.heldForMillis as number | undefined) ?? 0, w.correlationId),
  },
  SyncNotConvergedError: {
    extra: (e) => ({
      verb: (e as SyncNotConvergedError).verb,
      projectId: (e as SyncNotConvergedError).projectId,
      attempts: (e as SyncNotConvergedError).attempts,
      elapsedMillis: (e as SyncNotConvergedError).elapsedMillis,
    }),
    revive: (w) =>
      new SyncNotConvergedError(
        (w.extra?.verb as string | undefined) ?? "push",
        (w.extra?.projectId as string | undefined) ?? "",
        (w.extra?.attempts as number | undefined) ?? 0,
        (w.extra?.elapsedMillis as number | undefined) ?? 0,
      ),
  },
  NetworkError: { revive: (w) => new NetworkError(w.message) },
  WorkspaceBusyError: { revive: (w) => new WorkspaceBusyError(w.message) },
};

/** The error classes that survive the worker boundary — the keys of the table above, for tests and for documentation. */
export const WIRE_ERROR_NAMES: readonly string[] = Object.keys(WIRE_TYPES);

/**
 * Flattens a thrown value into its {@link WireError} form, for a worker to post back.
 *
 * <p>An error that is not a {@link VellumError} — a `TypeError` from a bug, an `Error` from the engine — keeps its
 * name and message and nothing else, which is all there is to keep. It revives as a plain `Error`, so the
 * `instanceof VellumError` checks an app writes stay honest about what actually came back.
 */
export function toWireError(error: unknown): WireError {
  if (!(error instanceof VellumError)) {
    const plain = error instanceof Error ? error : new Error(String(error));
    return { name: plain.name || "Error", message: plain.message || String(error) };
  }
  const wire: WireError = { name: error.name, message: error.message, status: error.status };
  if (error.correlationId !== undefined) {
    wire.correlationId = error.correlationId;
  }
  const fields = WIRE_TYPES[error.name]?.extra?.(error) ?? {};
  const extra: Record<string, string | number> = {};
  for (const [key, value] of Object.entries(fields)) {
    if (value !== undefined) {
      extra[key] = value;
    }
  }
  if (Object.keys(extra).length > 0) {
    wire.extra = extra;
  }
  return wire;
}

/**
 * Rebuilds the error a {@link WireError} describes, so `instanceof` works on the main thread.
 *
 * <p>An unregistered name falls back to a plain `Error` carrying the original name and message — the behaviour this
 * whole mechanism replaced. That is the right failure: a main thread running an older bundle than its worker gets a
 * less useful error rather than a broken one.
 */
export function fromWireError(wire: WireError): Error {
  const revive = WIRE_TYPES[wire.name]?.revive;
  if (revive) {
    return revive(wire);
  }
  const plain = new Error(wire.message);
  plain.name = wire.name;
  return plain;
}
