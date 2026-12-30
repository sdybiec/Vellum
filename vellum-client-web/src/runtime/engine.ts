import type { EngineHost } from "./host.js";
import type { MergeRequest, MergeOutput, MergeEngineUnderTest } from "../parity/runner.js";

/**
 * The adapter from the **J2CL-transpiled merge core** (`vellum-engine-mergecore`, ADR 0015 phase 2.6) to the Web Worker
 * runtime's {@link EngineHost} (phase 2.7). The transpiled bundle exposes a small `@JsType` surface under the global
 * `vellum` namespace — the same `Merger` / `WireCodec` the desktop and CLI run, now in JavaScript — and this module
 * turns it into the by-name method table the worker host dispatches to, marshalling the JSON the engine speaks across
 * the boundary. This is the concrete `EngineHost` referenced by `host.ts`: in the browser it wraps the real transpiled
 * bundle; the runtime's unit tests wrap a faithful fake with the same contract.
 */

/**
 * The JavaScript surface the transpiled `MergeCoreBundle` exposes (its `@JsType(namespace = "vellum")` methods). Both
 * take/return `WireCodec` JSON as strings — the engine owns `Project`/operation serialization, so the boundary is plain
 * text, not structured objects.
 */
export interface MergeCoreBundle {
  /**
   * Replays one merge scenario through the transpiled `Merger`: decode base + local + incoming from their `WireCodec`
   * JSON, apply the local ops, merge under the named policy, and return `{status, decisionCount, mergedProject,
   * mergedPending}` as a JSON string.
   */
  mergeJson(baseJson: string, localJson: string, incomingJson: string, policy: string): string;
  /** The stronger of two conflict-severity names — a pure merge-core primitive. */
  maxSeverity(a: string, b: string): string;
  /**
   * Opens a stateful {@link WorkspaceSession} over the transpiled offline-sync engine (the broadened verb surface): a
   * `ProjectSpace`-backed local workspace at `baseVersion`, driven through the session's edit → reconcile verbs.
   */
  openSession(baseJson: string, projectId: string, baseVersion: string): WorkspaceSession;
  /**
   * The **state digest** of a project in `WireCodec` JSON — `sha256:` and 64 hex characters, byte-identical to
   * what the server computes for the same model.
   *
   * Identical is the whole claim, and it is not free: the engine carries a transpiled SHA-256 rather than calling
   * `crypto.subtle` (which is asynchronous, and would leave one definition with two API shapes), and the wire
   * form had to stop depending on either runtime's number and date formatters before the two sides agreed at all.
   * See `docs/design/the-browser-digest.md`.
   */
  digestJson(projectJson: string): string;
  /**
   * The canonical text the digest is taken over — the input, exposed so a mismatch is debuggable.
   *
   * A digest that differs and cannot be explained is worse than no digest: the first thing anyone needs is
   * *which* part of the model the two sides disagree about.
   */
  canonicalFormJson(projectJson: string): string;
  /**
   * **Metamodel conformance** (§14.1, ADR 0019 slice 6): the violations in a `WireCodec` project, judged against a
   * `ConformanceSchema` in the codec's JSON. Returns `{"violations":[{code, element, feature, message}, …]}`.
   *
   * The same `SchemaModelValidator` the server runs, over the same projection the server enforces — which is the
   * whole design. A validator written separately in TypeScript would be a second implementation of one set of
   * schema rules, and a client-side validator that disagrees with the server either blocks a legal write or
   * passes one the server refuses.
   */
  validateJson(projectJson: string, schemaJson: string): string;
}

/**
 * The transpiled offline-sync engine's stateful surface (ADR 0015 phase 2.7): the real `ProjectSpace` + `Merger` local
 * edit → reconcile loop, exposed to JavaScript. Every payload crosses as `WireCodec` JSON. Held by the worker for the
 * lifetime of one open workspace.
 */
export interface WorkspaceSession {
  /** Decode a WireCodec-JSON operation array, apply each to the workspace, and log it to the pending list. */
  recordAll(opsJson: string): void;
  /** Reconcile a server-fetched incoming span against local pending edits; returns the merge-result JSON. */
  applyIncoming(incomingJson: string, policy: string, headVersion: string): string;
  /**
   * Leave `mergedProject` out of every later `applyIncoming` / `resolve` reply. Encoding the whole project was nearly
   * all of an update's cost, and the host returns it only when a caller asks (`{ withProject: true }`). Optional, so
   * an engine without it still works: the host then drops the field itself.
   */
  omitProjectFromReplies?(): void;
  /**
   * Move the base by `opsJson` to `newVersion` with no pending edits recorded: how a reopen rebuilds the base from a
   * checkpoint and the journal of syncs since (`snapshot-journal.ts`). Optional: without it the host saves the whole
   * base at every sync, as it did before the journal.
   */
  advanceBase?(opsJson: string, newVersion: string): void;
  /**
   * Remove every reference left naming an element the pending edits delete, as recorded edits, and return them as a
   * JSON array (`"[]"` when there were none). The host calls it before a commit and appends what comes back to its
   * durable log, because they are part of the batch the commit carries. An app writes its own operations, and a
   * delete written without removing the references to the element otherwise reaches the server with them dangling.
   * Optional: an engine without it commits the batch as the app wrote it.
   */
  scrubDeleted?(): string;
  /**
   * Tell this session's merges which features contain, from the project's conformance schema (the JSON
   * `GET /projects/{id}/conformanceSchema` returns). A merge then drops a kept local move that would close a
   * containment loop — two users each moving one item under the other — as the desktop's merge on a live EMF model
   * does. Optional: an engine without it merges as before, and the loop reaches the server, which refuses it.
   */
  useSchema?(schemaJson: string): void;
  /**
   * The named elements of the current workspace project as `{"elements": [...], "absent": [ids]}`: how the host
   * answers `update(policy, { withChanges: true })` without encoding the whole project. Optional: without it the host
   * reads the whole project and picks the elements out, which gives the same answer at the old cost.
   */
  elementsJson?(idsJson: string): string;
  /** Dry-run reconcile on a copy (no mutation): returns the would-be merge result JSON (`{status, conflicts, …}`). */
  previewIncoming(incomingJson: string, policy: string): string;
  /** The unresolved-conflict inbox from the last aborted reconcile, as JSON (`[{ local, incoming }]`); empty otherwise. */
  conflicts(): string;
  /** Resolve the pending conflicts by re-merging the remembered incoming span under `policy`; returns the merge-result JSON. */
  resolve(policy: string): string;
  /**
   * Resolve the pending conflicts element by element: keeps the server's side of each conflict whose local operations
   * write one of the element IDs in `idsJson` (a JSON array of strings), and the local side of the rest; a conflict
   * cluster is taken as a whole. Returns the merge-result JSON, as {@link resolve}. Optional: an engine without it
   * resolves only by policy.
   */
  resolveKeepingTheirs?(idsJson: string): string;
  /**
   * Merge another branch into the workspace without committing: its changes join the pending edits. `requestJson` is a
   * {@link BranchMergeRequest}; `keepingTheirsJson` is a JSON array of element ids whose conflicts take the other
   * branch's side, the rest keeping this one's, or null to decide by `policy`. With `dryRun` nothing is changed.
   * Returns `{status, decisionCount, conflicts, mergedPending}` as JSON, where `mergedPending` is what was brought in;
   * in a conflict `local` is this branch and `incoming` the other. Optional: an engine without it cannot merge a branch
   * into uncommitted work.
   */
  mergeBranch?(requestJson: string, policy: string, keepingTheirsJson: string | null, dryRun: boolean): string;
  /** The current workspace project, in WireCodec JSON. */
  project(): string;
  /** The current pending (uncommitted local) operations, in WireCodec JSON. */
  pending(): string;
  /** The committed base-version state (pending unwound), in WireCodec JSON — what the host persists as the snapshot. */
  baseProject(): string;
  /** The base version the workspace is anchored at. */
  baseVersion(): string;
  /** Whether the workspace has uncommitted local edits. */
  hasPending(): boolean;
  /** The commit change package in the exact `WireCodec` envelope (canonized ops + log), as a JSON string. */
  changePackageJson(author: string, message: string): string;
  /** Confirm a server commit: drop pending edits and advance the base version to the committed one. */
  markCommitted(newVersion: string): void;
  /** Discard uncommitted edits, restoring the workspace to its base version. */
  revert(): void;
}

/**
 * What {@link WorkspaceSession.mergeBranch} needs from the server. What each side did since the two branches last met is
 * its commits, when that version is on its own chain, and otherwise, after an earlier merge, `null`: the engine then
 * works it out from `met`, the project as it was at that version.
 */
export interface BranchMergeRequest {
  /** The other branch's project at the version merged. */
  state: unknown;
  /** The operations from the version the two last met in to `state`, or null. */
  theirs: unknown | null;
  /** The operations from that version to this workspace's base, or null; the engine adds the pending edits. */
  ours: unknown | null;
  /** The project at that version; needed when either is null. */
  met: unknown | null;
}

/** The minimal Closure runtime surface used to fetch the transpiled module by namespace (`goog.module.get`). */
export interface GoogRuntime {
  module: { get(name: string): unknown };
}

/** The goog-module namespace the transpiled entrypoint registers under. */
export const MERGE_CORE_NAMESPACE = "vellum.MergeCoreBundle";

/** The engine verbs that mutate the workspace and must run under its exclusive write lock (see {@link createMergeCoreEngine}). */
export const MERGE_CORE_MUTATING_METHODS: readonly string[] = ["merge"];

/** The session verbs that mutate the workspace and must run under its exclusive write lock (see {@link createWorkspaceSessionEngine}). */
export const WORKSPACE_SESSION_MUTATING_METHODS: readonly string[] = ["recordAll", "applyIncoming", "resolve", "resolveKeepingTheirs", "revert"];

/**
 * Fetches the transpiled `MergeCoreBundle` from a loaded Closure runtime. In a real Web Worker the bundle is brought in
 * with `importScripts('mergecore.js')` (which registers the goog module) and this reads it off `self.goog`; in Node the
 * bundle is evaluated in a `vm` context and this reads it off that context's `goog`. Throws if the module is absent or
 * does not have the expected shape (e.g. the bundle was not loaded first).
 */
export function resolveMergeCoreBundle(goog: GoogRuntime): MergeCoreBundle {
  const bundle = goog.module.get(MERGE_CORE_NAMESPACE) as Partial<MergeCoreBundle> | null | undefined;
  if (
    !bundle ||
    typeof bundle.mergeJson !== "function" ||
    typeof bundle.validateJson !== "function" ||
    typeof bundle.maxSeverity !== "function" ||
    typeof bundle.openSession !== "function"
  ) {
    throw new Error(`transpiled ${MERGE_CORE_NAMESPACE} not found — is the merge-core bundle loaded?`);
  }
  return bundle as MergeCoreBundle;
}

/** Runs one merge through the transpiled engine, marshalling the request to JSON and the reply back to an object. */
export function mergeWith(bundle: MergeCoreBundle, request: MergeRequest): MergeOutput {
  const out = bundle.mergeJson(
    JSON.stringify(request.base),
    JSON.stringify(request.local),
    JSON.stringify(request.incoming),
    request.policy,
  );
  return JSON.parse(out) as MergeOutput;
}

/**
 * Adapts a transpiled bundle to the {@link MergeEngineUnderTest} the merge-parity gate measures — the typed, direct
 * (non-worker) view of the engine. `vellum-engine-mergecore`'s parity harness drives the *same* engine through this.
 */
export function mergeCoreEngineUnderTest(bundle: MergeCoreBundle): MergeEngineUnderTest {
  return { merge: (request) => mergeWith(bundle, request) };
}

/**
 * Builds the worker {@link EngineHost} over a transpiled bundle: the by-name method table `serveEngine` dispatches to.
 * `merge` is classed as **mutating** ({@link MERGE_CORE_MUTATING_METHODS}) — it is the reconciliation step of an update
 * that advances the workspace to the merged state, so it runs under the per-workspace write lock; `maxSeverity` is a
 * pure read. Arguments arrive as the RPC's `unknown[]`, so each verb validates/narrows its own inputs.
 */
export function createMergeCoreEngine(bundle: MergeCoreBundle): EngineHost {
  return {
    merge: (request: unknown): MergeOutput => mergeWith(bundle, request as MergeRequest),
    maxSeverity: (a: unknown, b: unknown): string => bundle.maxSeverity(String(a), String(b)),
  };
}

/** Opens a stateful workspace session over the transpiled engine — the worker holds one per open workspace. */
export function openWorkspaceSession(
  bundle: MergeCoreBundle,
  projectId: string,
  base: unknown,
  baseVersion: string,
): WorkspaceSession {
  return bundle.openSession(JSON.stringify(base), projectId, baseVersion);
}

/**
 * Builds the worker {@link EngineHost} over a stateful {@link WorkspaceSession}: the broadened sync-loop verb table
 * `serveEngine` dispatches to. `recordAll` / `applyIncoming` / `revert` are **mutating**
 * ({@link WORKSPACE_SESSION_MUTATING_METHODS}) — they advance the workspace, so they run under the per-workspace write
 * lock; `project` / `pending` / `baseVersion` / `hasPending` are reads. Structured values are marshalled to/from the
 * session's `WireCodec` JSON at the boundary.
 */
export function createWorkspaceSessionEngine(session: WorkspaceSession): EngineHost {
  return {
    recordAll: (ops: unknown): void => session.recordAll(JSON.stringify(ops)),
    applyIncoming: (incoming: unknown, policy: unknown, headVersion: unknown): MergeOutput =>
      JSON.parse(session.applyIncoming(JSON.stringify(incoming), String(policy), String(headVersion))) as MergeOutput,
    previewIncoming: (incoming: unknown, policy: unknown): unknown =>
      JSON.parse(session.previewIncoming(JSON.stringify(incoming), String(policy))),
    conflicts: (): unknown => JSON.parse(session.conflicts()),
    resolve: (policy: unknown): MergeOutput => JSON.parse(session.resolve(String(policy))) as MergeOutput,
    project: (): unknown => JSON.parse(session.project()),
    pending: (): unknown => JSON.parse(session.pending()),
    baseVersion: (): string => session.baseVersion(),
    hasPending: (): boolean => session.hasPending(),
    revert: (): void => session.revert(),
  };
}
