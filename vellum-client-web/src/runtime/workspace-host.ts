import type { WorkspaceStore } from "../workspace/store.js";
import {
  checkpointBytes,
  deleteEntries,
  footprint,
  replay,
  shouldFold,
  SnapshotJournalError,
  writeEntry,
} from "../workspace/snapshot-journal.js";
import type { PendingLogStore, PendingLogHeader } from "../pending/store.js";
import type { CommitReceipt, ShareOptions } from "../endpoint.js";
import { ConflictError, LeaseExpiredError, SyncNotConvergedError } from "../errors.js";
import { SyncRetry } from "./sync-retry.js";
import type { EngineHost } from "./host.js";
import type { BranchMergeRequest, MergeCoreBundle, WorkspaceSession } from "./engine.js";
import type { MergeOutput } from "../parity/runner.js";
import {
  ancestors,
  chain,
  DEFAULT_BRANCH,
  isMissingVersions,
  lastMeeting,
  mergeBase,
  versionGraph,
  type BranchInfo,
  type VersionLink,
} from "../branches.js";

/**
 * The host orchestration around the synchronous transpiled engine (ADR 0015 phase 2.7): it drives the **asynchronous**
 * browser stores and network transport that the synchronous {@link WorkspaceSession} cannot touch itself. This is the
 * "async I/O hoisted around the synchronous engine" the runtime is built for — a session merges in memory; the host
 * loads the base snapshot, appends to the durable pending log, fetches the incoming span, and flushes the new state, so
 * the engine's methods see only structured values.
 *
 * <ul>
 *   <li><b>{@link WorkspaceStore}</b> (IndexedDB, async): the committed base-state snapshot per project.</li>
 *   <li><b>{@link PendingLogStore}</b> (OPFS sync handle in a worker): the durable, crash-recoverable local edit log.</li>
 *   <li><b>{@link SyncEndpoint}</b> (fetch, async): the server transport — head lookup, change fetch, commit.</li>
 * </ul>
 *
 * <p>The snapshot is the base-version state and the pending log is the local edits on top, so reopening replays the log
 * onto the snapshot to rebuild the working state (the engine's `recover(baseState, pendingLog)` contract). The session
 * exposes {@link WorkspaceSession.baseProject} for the snapshot and {@link WorkspaceSession.pending} for the log.
 */

/** A commit log serialized to the wire (`WireCodec.encodeLog`): author, an ISO-or-null timestamp, and the message. */
export interface WireLog {
  author: string;
  timestamp: string | null;
  message: string;
}

/**
 * A change package in the exact wire form the server's commit decodes (`WireCodec.encodeChangePackage`): the canonized
 * operations and the embedded log. Produced by the transpiled engine ({@link WorkspaceSession.changePackageJson}), so
 * it is byte-identical to the desktop/CLI commit body.
 */
export interface ChangePackageBody {
  operations: unknown;
  logMessage: WireLog;
}

/**
 * The narrow slice of the server transport the sync loop drives — the three methods {@link WorkspaceHost} calls, as a
 * structural interface the concrete `RepositoryEndpoint` satisfies and tests can fake without a real `fetch`.
 */
export interface SyncEndpoint {
  headOf(projectId: string, branch: string): Promise<string>;
  getChanges(projectId: string, from: string, to: string): Promise<unknown>;
  /**
   * The head and the span from `base` to it, in one request — what an update wants; the two above are primitives.
   *
   * Optional, mirroring `RepositoryEndpoint.update`'s default body in the Java client: this interface is a public
   * extension point, so an endpoint written before the route existed must keep working. {@link fetchUpdate} falls
   * back to `headOf` + `getChanges`, which is what every caller did before and costs the same two round trips.
   */
  update?(
    projectId: string,
    branch: string,
    base: string,
  ): Promise<{ version: string; operations: unknown; headDigest?: string | null }>;
  /**
   * The server's state digest for one version, or `null` where no snapshot landed there.
   *
   * **Required rather than optional, unlike `update` above, and the difference is deliberate.** An optional
   * method silently absent means {@link WorkspaceHost.verifyAgainstServer} would have to invent an answer, and
   * the only answers available are "agreed" — which is a lie — or "unverified" for a reason the caller never
   * asked about. The Java side made the same call the other way round for the same purpose: its endpoint default
   * *throws* rather than returning an empty Optional, because **"cannot compute a digest" and "digests to
   * nothing" must not arrive as the same value.** Here, requiring it means an endpoint that cannot answer fails
   * to compile, which is the loudest and cheapest version of that.
   *
   * `null` is different again, and is a real answer: option B stores a digest only where a snapshot lands, so
   * most versions legitimately have none.
   */
  stateDigest(projectId: string, version: string): Promise<string | null>;
  /**
   * The project's conformance schema (`GET /projects/{id}/conformanceSchema`), or `null` for a project shared without
   * a metamodel. The host hands it to its session before the session's first merge, so the merge knows which features
   * contain. Optional, because this interface is a public extension point: an endpoint without it merges as before.
   */
  conformanceSchema?(projectId: string): Promise<unknown | null>;
  /** Materializes the full project state at head — `{ project, version }` — for a fresh checkout. */
  checkout(projectId: string, branch: string): Promise<{ project: unknown; version: string }>;
  /** Materializes the full project state at a specific past `version` — `{ project, version }`. */
  checkoutVersion(projectId: string, version: string): Promise<{ project: unknown; version: string }>;
  /**
   * Creates a new project from an initial state — returns its first `{ version }`. `options` records the project's
   * metamodel id, content-type and containment policy ({@link ShareOptions}); an endpoint may ignore what it can't keep.
   */
  share(projectId: string, initial: unknown, log: WireLog, options?: ShareOptions): Promise<{ version: string }>;
  commit(
    projectId: string,
    branch: string,
    expectedBase: string,
    changePackage: ChangePackageBody,
    log: WireLog,
    /** A durable idempotency token (`X-Idempotency-Key`, spec §14.3): a retry carrying the same key is de-duplicated
     *  server-side, so a commit whose acknowledgement was lost returns the already-committed version instead of a
     *  duplicate. `RepositoryEndpoint.commit` reads `options.idempotencyKey`. `mergedFrom` makes the commit a merge
     *  commit, giving the new version a second parent (spec §6). */
    options?: { idempotencyKey?: string; mergedFrom?: string },
  ): Promise<CommitReceipt>;
  /** Creates a branch forked at `from` (or at the default branch's head when omitted). Optional: only branching needs it. */
  createBranch?(projectId: string, name: string, from?: string): Promise<BranchInfo>;
  /** The project's branches with their heads. Optional: only branching needs it. */
  branches?(projectId: string): Promise<BranchInfo[]>;
  /** A branch's first-parent version chain, root first — what {@link mergeBase} intersects. Optional. */
  history?(projectId: string, branch: string): Promise<VersionLink[]>;

  /**
   * Takes the project's server-side `sync` lock (spec §7.3). Optional: only {@link WorkspaceHost.syncLocked} needs it,
   * and this interface is a public extension point, so an endpoint written before the route existed must keep working.
   */
  acquireLock?(projectId: string, owner?: string): Promise<unknown>;
  /**
   * Extends a lease this caller still holds; `null` means the server cannot renew, so the lease runs as granted.
   * Optional for the same reason, and an endpoint may implement the lock without it — a sync then simply runs on the
   * lease it was granted, which is what happened before renewal existed.
   */
  renewLock?(projectId: string, token: unknown): Promise<unknown>;
  /** Releases a held lock. Optional; required alongside {@link acquireLock}. */
  releaseLock?(projectId: string, token: unknown): Promise<void>;
}

/**
 * The outcome of a {@link WorkspaceHost.mergeFrom}.
 *
 * `status: "ABORTED"` reports a hard conflict **before anything is committed**: a cross-branch merge that cannot be
 * reconciled automatically must stop and show the clusters, not land half of itself. `UP_TO_DATE` means the other
 * branch had nothing this one has not already got.
 */
export type MergeBranchOutcome =
  | { status: "UP_TO_DATE"; version: string; from: string; mergedFrom: string }
  | { status: "ABORTED"; version: string; from: string; mergedFrom: string; decisionCount: number; conflicts: unknown }
  | { status: "MERGED"; version: string; from: string; mergedFrom: string; decisionCount: number };

/** How a {@link WorkspaceHost.mergeBranch} decides conflicts and what it reports. */
export interface BranchMergeOptions extends UpdateOptions {
  /**
   * What decides a conflict, where local is this branch and incoming the other: `AbortOnHardConflict`, the default,
   * stops and changes nothing; `PreferLocal` and `PreferIncoming` take one side throughout.
   */
  policy?: string;
  /**
   * A person's answers instead of a policy: ids of elements whose conflicts take the other branch's side. Every other
   * conflict keeps this branch's, as {@link WorkspaceHost.resolveKeepingTheirs} does for an update.
   */
  keepingTheirs?: readonly string[];
}

/**
 * The outcome of a {@link WorkspaceHost.mergeBranch}. `UP_TO_DATE`: this branch has everything `from` does. `ABORTED`:
 * the conflicts are the user's to decide, and nothing has changed. `MERGED`: the changes are pending, and
 * {@link WorkspaceHost.mergedFrom} names the version until the commit that records it.
 */
export type PendingMergeOutcome = { from: string; mergedFrom: string } & (
  | { status: "UP_TO_DATE"; changes?: ElementChanges }
  | {
      status: "ABORTED";
      decisionCount: number;
      conflicts: Array<{ local: unknown[]; incoming: unknown[] }>;
      changes?: ElementChanges;
    }
  | { status: "MERGED"; decisionCount: number; changes?: ElementChanges; mergedProject?: unknown }
);

/**
 * The result of a {@link WorkspaceHost.syncLocked}: the same two phases as an unlocked sync, but the update and the
 * commit happened inside one server-side lock, so nothing could interleave between them.
 */
export type LockedSyncOutcome =
  | { phase: "update"; update: UpdateOutcome }
  | { phase: "commit"; update: UpdateOutcome; commit: CommitOutcome };

/**
 * The result of {@link WorkspaceHost.verifyAgainstServer} — three outcomes, and the third is not a variant of
 * the first.
 *
 * `unverified` means the server holds no digest for this version, which option B makes the common case: a digest
 * lands where a snapshot lands and nowhere else. Folding it into `agreed` would make the detector report success
 * for versions it never checked — **a check that did not run must not look like a check that found nothing
 * wrong**, which is the failure this whole feature was built to avoid, and which would be reproduced inside its
 * own result type.
 */
export type DriftCheck = {
  status: "agreed" | "drifted" | "unverified";
  version: string;
  local: string;
  remote: string | null;
};

/**
 * The result of an {@link WorkspaceHost.update} or {@link WorkspaceHost.resolve}.
 *
 * `mergedProject`, the whole merged project, is present only when the call passed `{ withProject: true }`. It used to
 * be on every result; encoding it was nearly all of an update's cost on a large model (design ledger, 2026-12-10), and
 * nothing that called `update` read it. Ask for it, or read `project()`, when you need the state.
 */
export type UpdateOutcome =
  | { status: "UP_TO_DATE"; version: string; mergedProject?: unknown; changes?: ElementChanges; reloaded?: true }
  | ({ version: string } & Omit<MergeOutput, "mergedProject"> & {
        mergedProject?: unknown;
        changes?: ElementChanges;
        /**
         * Set when the project's metamodel was upgraded since this replica's version, and the replica, having no
         * uncommitted edits, took the project again instead of merging into it. The status is then `MERGED` and
         * nothing was decided. Everything may have changed, the names of features included: an app written for the
         * old metamodel should stop here and have its user load a newer build.
         */
        reloaded?: true;
      });

/**
 * What an {@link WorkspaceHost.update} or {@link WorkspaceHost.resolve} changed in the working project, asked for with
 * `{ withChanges: true }`: every element it may have changed, as the workspace now holds it, and the ids of those it no
 * longer holds. Over-inclusive by design — it names every element an incoming, prior pending or rebased pending
 * operation names, so an element listed may be unchanged — and complete: an element not listed was not changed. An app
 * keeping a live model of its own (ADR 0022) applies these instead of reading the whole project.
 */
export interface ElementChanges {
  elements: unknown[];
  absent: string[];
}

/** What an {@link WorkspaceHost.update} or {@link WorkspaceHost.resolve} returns besides its outcome. */
export interface UpdateOptions {
  /** Include the whole merged project as `mergedProject`. Off by default: it costs a full encoding of the model. */
  withProject?: boolean;
  /** Include {@link ElementChanges}: the elements the call may have changed. Costs a read of the pending edits. */
  withChanges?: boolean;
}

/** The result of an {@link WorkspaceHost.previewUpdate} — a dry run; the workspace is untouched. */
export type PreviewOutcome =
  | { status: "UP_TO_DATE"; version: string; decisionCount: 0; conflicts: [] }
  | {
      version: string;
      status: string;
      decisionCount: number;
      conflicts: Array<{ local: unknown[]; incoming: unknown[] }>;
      mergedProject: unknown;
      mergedPending: unknown;
      /** Set when the update would take the project again after a model upgrade; see {@link UpdateOutcome}. */
      reloaded?: true;
    };

/** The local-storage accounting for one workspace ({@link WorkspaceHost.usage}, ADR 0016 `WorkspaceAdmin.usage`). */
export interface WorkspaceUsage {
  projectId: string;
  /** The base version the workspace is anchored at. */
  baseVersion: string;
  /** The number of uncommitted local operations in the durable pending log. */
  pendingOps: number;
  /** The durable footprint of those pending operations, in bytes (the sum of the log record payloads). */
  pendingBytes: number;
  /** The persisted base-state snapshot's size, in bytes (0 if none is written yet). */
  snapshotBytes: number;
  /** Whether the workspace has uncommitted local edits. */
  hasPending: boolean;
}

/**
 * The in-flight (unconfirmed) commit's exactly-once state ({@link WorkspaceHost.pendingCommit}, ADR 0016 FO-3) — the
 * web counterpart to the Java kit's `ProjectSpace.commitToken()`. Present only while a durable idempotency token is in
 * flight (a commit attempt has minted one but not yet confirmed).
 */
export interface CommitStatus {
  /** The durable idempotency token (spec §14.3) of the in-flight batch. */
  token: string;
  /** The base version the batch is anchored at. */
  baseVersion: string;
  /** The uncommitted operation count in the batch. */
  pendingOperations: number;
}

/** The result of an {@link WorkspaceHost.commit}. */
export type CommitOutcome =
  | { status: "NOTHING_TO_COMMIT"; version: string; changes?: ElementChanges }
  | { status: "COMMITTED"; version: string; changes?: ElementChanges };

/** What a {@link WorkspaceHost.commit} returns besides its outcome. */
export interface WorkspaceCommitOptions {
  /**
   * Include {@link ElementChanges}: the elements the commit changed in the working project, which are those its removal
   * of references to deleted elements touched — the only change a commit makes to what the workspace holds. On a
   * refused commit those removals stay pending, and the next `update` with changes names them.
   */
  withChanges?: boolean;
}

/**
 * The result of {@link WorkspaceHost.commitWithRebase}: `phase: "commit"` once the local edits are on the server (or
 * there was nothing to commit / the in-flight commit was de-duplicated); `phase: "update"` if an intervening reconcile
 * aborted on a **hard** conflict, so the caller resolves it (`conflicts` / `resolve`) and calls again.
 */
export type CommitRebaseOutcome =
  | { phase: "commit"; commit: CommitOutcome }
  | { phase: "update"; update: UpdateOutcome };

/** What {@link WorkspaceHost} needs to run: the transpiled engine plus the three async seams and the project identity. */
export interface WorkspaceHostDeps {
  bundle: MergeCoreBundle;
  store: WorkspaceStore;
  pendingLog: PendingLogStore;
  endpoint: SyncEndpoint;
  projectId: string;
  /** Mints an opaque idempotency token for a commit batch; defaults to `crypto.randomUUID()`. Injectable for tests. */
  newCommitToken?: () => string;
  /** Defaults to {@link DEFAULT_BRANCH} — the branch a shared project actually lands on. */
  branch?: string;
  /**
   * The **storage** identity for this workspace's snapshot — defaults to `store.projectSlot(projectId)`.
   *
   * It is separable from `projectId` for exactly one reason: `projectId` names the project *on the server*, and by
   * default the slot is derived from it, so two workspaces on two branches of the same project would write the same
   * snapshot and silently clobber each other. A caller keeping more than one branch of a project open locally must
   * give each its own slot ({@link branchSlot} mints the canonical one) — and its own pending log, which it already
   * supplies.
   */
  slot?: string;
  /** Commit-log author identity; defaults to `"browser"`. */
  author?: string;
  /**
   * How often a locked sync renews its lock lease, in milliseconds; `0` disables the heartbeat. Defaults to 10 s,
   * comfortably inside the server's 30 s default lease. Injectable so a test can drive an expiry in a second rather
   * than half a minute.
   */
  leaseRenewalMillis?: number;
  /**
   * How {@link WorkspaceHost.commitWithRebase} waits between refused attempts. Defaults to {@link SyncRetry.defaults}
   * — a 30 s wall-clock deadline with jittered 5 ms→500 ms backoff. Injectable so a test can assert the schedule
   * without spending it, and so a caller with a different tolerance (a background agent, a single-writer project)
   * can say so.
   */
  retry?: SyncRetry;
}

const encoder = new TextEncoder();
const decoder = new TextDecoder();

/** A base snapshot written ahead of a flush's commit point, labelled with the version it is the base of. */
interface StagedSnapshot {
  version: string;
  /** The base project as `WorkspaceSession.baseProject` returns it — the bytes the slot will hold once promoted. */
  project: string;
}

export class WorkspaceHost {
  private readonly branch: string;
  private readonly author: string;
  private readonly slot: string;
  private readonly mintToken: () => string;
  private session: WorkspaceSession | null = null;
  /** The durable idempotency token for the current uncommitted batch (spec §14.3), or `null` when none is in flight —
   *  created write-ahead on the first commit attempt, reused across retries + restarts, cleared on a confirmed commit. */
  private commitToken: string | null = null;
  /** The version of another branch the pending edits merge, which the next commit names; `null` when none waits. */
  private waitingMerge: string | null = null;
  /**
   * The base version the durable state names: where the next journal entry starts. `null` while a {@link flush} runs,
   * and after one that failed, when the durable state is behind the session: see {@link saveIfOwed}.
   */
  private persistedVersion: string | null = null;
  /** Entries beside the checkpoint, and their bytes: where the next one goes, and when a reopen should fold. */
  private journalLength = 0;
  /** The span of the last update that aborted, which a resolve then applies: its journal entry. */
  private abortedSpan: unknown[] | null = null;

  /**
   * How often a locked sync renews its lease, in milliseconds; `0` disables the heartbeat.
   *
   * Well under the server's 30 s default lease and far above any measured hold (a p95 of 1 ms), so an ordinary sync
   * finishes long before the first renewal is due and pays only for scheduling and clearing one timer. An operator who
   * shortens `vellum.sync.lock-lease` below this must shorten this too, or the heartbeat is slower than the thing it
   * keeps alive.
   */
  private readonly leaseRenewalMillis: number;

  /** The waiting policy for the optimistic push loop; see {@link WorkspaceHostDeps.retry}. */
  private readonly retry: SyncRetry;

  constructor(private readonly deps: WorkspaceHostDeps) {
    this.branch = deps.branch ?? DEFAULT_BRANCH;
    this.author = deps.author ?? "browser";
    this.slot = deps.slot ?? deps.store.projectSlot(deps.projectId);
    this.mintToken = deps.newCommitToken ?? (() => (globalThis as { crypto: { randomUUID(): string } }).crypto.randomUUID());
    this.leaseRenewalMillis = deps.leaseRenewalMillis ?? 10_000;
    this.retry = deps.retry ?? SyncRetry.defaults();
  }

  /**
   * Opens the workspace. If a base-state snapshot is persisted it recovers from it — reopening the session at the
   * snapshot and replaying the durable pending log to rebuild the working state; otherwise it initializes a fresh
   * workspace from `initialBase` at `initialVersion` and persists it. Idempotent for a given host instance.
   */
  async open(initialBase?: unknown, initialVersion = "v0"): Promise<void> {
    if (this.session) return;
    const snapshot = await this.recoveredSnapshot();
    if (snapshot) {
      const header = this.deps.pendingLog.readHeader();
      const baseVersion = header?.baseVersion ?? initialVersion;
      const session = await this.rebuiltBase(snapshot, baseVersion);
      const records = this.deps.pendingLog.readAll();
      if (records.length > 0) {
        const ops = records.map((r) => JSON.parse(decoder.decode(r)) as unknown);
        session.recordAll(JSON.stringify(ops)); // replay: apply + re-log onto the base snapshot
      }
      // Recover the in-flight idempotency token — but normalize away a lingering token over *empty* pending: that is a
      // crash between clearing the pending log and clearing the token on a confirmed commit, and reusing it for the next
      // batch would have that batch deduped to the already-committed version (mirrors the desktop `ProjectSpace.restore`).
      // A waiting merge can have brought no edits, and its commit is as real as any other.
      this.waitingMerge = header?.mergedFrom ?? null;
      this.commitToken = records.length === 0 && this.waitingMerge === null ? null : (header?.commitToken ?? null);
      this.session = session;
      session.omitProjectFromReplies?.();
    } else {
      if (initialBase === undefined) {
        throw new Error(`no snapshot for project ${this.deps.projectId} and no initialBase to open from`);
      }
      this.session = this.deps.bundle.openSession(JSON.stringify(initialBase), this.deps.projectId, initialVersion);
      this.session.omitProjectFromReplies?.();
      await deleteEntries(this.deps.store, this.slot, 1); // a forgotten workspace's journal is not this one's
      await this.deps.store.writeSnapshot(this.slot, encoder.encode(JSON.stringify(initialBase)));
      this.deps.pendingLog.writeHeader(this.header(initialVersion));
      this.persistedVersion = initialVersion;
      this.journalLength = 0;
    }
  }

  /**
   * Creates a new project on the server from `initial` (`WorkspaceSdk.share`), then opens the local workspace at the
   * returned first version. Refuses if a workspace already exists locally for this project (share creates; use
   * {@link checkout} / {@link open} for one you already have). Returns the new project's version.
   *
   * `options` records the project's metamodel id (ADR 0008), content-type (ADR 0014) and containment policy, as the
   * Java client's share does; without a metamodel id, a client that opens the project later can't tell which
   * metamodel to read it with.
   */
  async share(initial: unknown, message = "share", options?: ShareOptions): Promise<{ version: string }> {
    if (this.session) throw new Error(`workspace ${this.deps.projectId} is already open — share creates a new project`);
    if (await this.deps.store.readSnapshot(this.slot)) {
      throw new Error(`project ${this.deps.projectId} already exists locally — checkout/open instead of share`);
    }
    const log: WireLog = { author: this.author, timestamp: null, message };
    const receipt = options === undefined
      ? await this.deps.endpoint.share(this.deps.projectId, initial, log)
      : await this.deps.endpoint.share(this.deps.projectId, initial, log, options);
    await this.open(initial, receipt.version);
    return { version: receipt.version };
  }

  /**
   * Checks out the project from the server (`WorkspaceSdk.checkout`): if no local copy exists, materializes the full
   * project state at head from the endpoint and initializes the workspace from it; if the workspace is already checked
   * out locally, recovers it (never clobbering local pending edits). Idempotent.
   */
  async checkout(): Promise<void> {
    if (this.session) return;
    const snapshot = await this.deps.store.readSnapshot(this.slot);
    if (snapshot) {
      await this.open(); // already checked out — recover the persisted snapshot + pending log
      return;
    }
    const result = await this.deps.endpoint.checkout(this.deps.projectId, this.branch);
    await this.open(result.project, result.version);
  }

  /**
   * Checks out the project at a specific past `version` (`WorkspaceSdk.checkoutVersion`): materializes the state as it
   * was at that version and opens the local workspace from it. Refuses if a workspace already exists locally (forget it
   * first) — a browser slot holds one version of a project. Returns the version opened.
   */
  async checkoutVersion(version: string): Promise<{ version: string }> {
    if (this.session) throw new Error(`workspace ${this.deps.projectId} is already open — forget it before checking out another version`);
    if (await this.deps.store.readSnapshot(this.slot)) {
      throw new Error(`project ${this.deps.projectId} already exists locally — forget it before checking out version ${version}`);
    }
    const result = await this.deps.endpoint.checkoutVersion(this.deps.projectId, version);
    await this.open(result.project, result.version);
    return { version: result.version };
  }

  /**
   * Drops the project's local workspace (`WorkspaceSdk.forget`): clears the durable pending log, deletes the base-state
   * snapshot, and releases the in-memory session — leaving no local trace. A subsequent {@link checkout} re-fetches it
   * fresh from the server. Idempotent.
   */
  async forget(): Promise<void> {
    this.deps.pendingLog.clear();
    await this.deps.store.deleteProject(this.stagedSlot());
    await deleteEntries(this.deps.store, this.slot, 1);
    await this.deps.store.deleteProject(this.slot);
    this.session = null;
    this.commitToken = null;
    this.waitingMerge = null;
    this.persistedVersion = null;
    this.journalLength = 0;
    this.abortedSpan = null;
  }

  /**
   * Discards the uncommitted local edits (`WorkspaceAdmin.revert`, ADR 0016), restoring the workspace to its base
   * version: reverts the in-memory session, clears any in-flight commit token, and rewrites the durable pending log
   * empty (via {@link flush}, at the unchanged base version) so the discard survives a reload. Unlike {@link forget} it
   * keeps the checkout — same base snapshot, its local changes gone — so it is the **data-loss-free** answer to "undo my
   * local changes". Idempotent: a no-op on a clean workspace with no token in flight.
   */
  async revert(): Promise<void> {
    const session = this.require();
    if (!this.hasPending() && this.commitToken === null) return;
    session.revert();
    this.commitToken = null;
    this.waitingMerge = null;
    this.abortedSpan = null;
    await this.flush(session.baseVersion(), []); // the base does not move: no entry, only the log
  }

  /** Records local edits: applies + logs them in the engine, then appends each durably to the pending log. */
  async record(ops: unknown[]): Promise<void> {
    const session = this.require();
    await this.saveIfOwed();
    session.recordAll(JSON.stringify(ops));
    for (const op of ops) {
      this.deps.pendingLog.append(encoder.encode(JSON.stringify(op)));
    }
    this.deps.pendingLog.writeHeader(this.header(session.baseVersion()));
  }

  /**
   * Pulls the server's changes and reconciles them against local pending edits (spec §7.2). Fetches the head and the
   * incoming span in one request, reconciles in the session under `policy`, and — on a successful merge — flushes the new base-state
   * snapshot and rewrites the pending log to the rebased edits. An abort leaves the persisted state untouched.
   *
   * After a model upgrade the server refuses the update, since no changes lead to the head. A replica with no uncommitted
   * edits then takes the project again, and the outcome says `reloaded`. One that has edits is left exactly as it was
   * and the refusal is thrown (a `ConflictError` whose reason is `model-upgraded`), because a browser has no upgrader
   * to bring them along: the app shows them to its user, who may {@link revert} them and update again.
   */
  async update(policy: string, options: UpdateOptions = {}): Promise<UpdateOutcome> {
    const session = this.require();
    await this.saveIfOwed();
    await this.tellSchema(session);
    const base = session.baseVersion();
    let span: { version: string; operations: unknown };
    try {
      span = await this.fetchUpdate(base);
    } catch (error) {
      return this.reload(await this.upgradedProject(session, error), options);
    }
    const head = span.version;
    if (head === base) {
      return { status: "UP_TO_DATE", version: base, ...(options.withChanges ? { changes: { elements: [], absent: [] } } : {}) };
    }
    const before = options.withChanges ? (JSON.parse(session.pending()) as unknown[]) : [];
    const out = JSON.parse(session.applyIncoming(JSON.stringify(span.operations), policy, head)) as MergeOutput;
    if (out.status === "MERGED") {
      this.abortedSpan = null;
      await this.flush(head, span.operations as unknown[]); // the base moved by exactly the span it applied
    } else {
      this.abortedSpan = span.operations as unknown[]; // what a resolve will apply, if one follows
    }
    return {
      version: head,
      ...this.withProjectIfAsked(session, out, options),
      ...this.changesIfAsked(session, options, [span.operations as unknown[], before, out]),
    };
  }

  /**
   * The project as the server now holds it, when `refusal` says its model was upgraded and `session` has no edits to
   * lose; otherwise throws `refusal`. The edits are looked for again after the fetch, because an app that drives a host
   * without its write lock can record one meanwhile.
   */
  private async upgradedProject(session: WorkspaceSession, refusal: unknown): Promise<{ project: unknown; version: string }> {
    const upgraded = refusal instanceof ConflictError && refusal.reason === "model-upgraded";
    if (!upgraded || this.hasPending()) throw refusal;
    const head = await this.deps.endpoint.checkout(this.deps.projectId, this.branch);
    if (this.hasPending()) throw refusal;
    return head;
  }

  /**
   * Replaces the replica with `head`. Saved as a whole new checkpoint, by the staged writes of {@link flush}: a crash
   * leaves the old replica or the new one, and the old one reloads again on its next update.
   */
  private async reload(head: { project: unknown; version: string }, options: UpdateOptions): Promise<UpdateOutcome> {
    const before = options.withChanges ? heldIds(this.require()) : [];
    const session = this.deps.bundle.openSession(JSON.stringify(head.project), this.deps.projectId, head.version);
    session.omitProjectFromReplies?.();
    this.session = session;
    this.commitToken = null; // nothing was pending, so no batch is owed an answer
    this.abortedSpan = null;
    await this.flush(head.version);
    const outcome: UpdateOutcome = { status: "MERGED", version: head.version, decisionCount: 0, mergedPending: [], reloaded: true };
    if (options.withProject) outcome.mergedProject = JSON.parse(session.project());
    if (options.withChanges) {
      const elements = (JSON.parse(session.project()) as { elements: Array<{ id: string }> }).elements;
      const held = new Set(elements.map((e) => e.id));
      outcome.changes = { elements, absent: before.filter((id) => !held.has(id)) };
    }
    return outcome;
  }

  /**
   * The {@link ElementChanges} a merge made, when asked: the elements every operation it could have applied or undone
   * names — the incoming span, the pending edits before, and the pending edits after (`mergedPending`). The working
   * project is the base plus pending, so an element none of those name is the same before and after.
   */
  private changesIfAsked(
    session: WorkspaceSession,
    options: UpdateOptions,
    [incoming, before, out]: [unknown[], unknown[], MergeOutput],
  ): { changes?: ElementChanges } {
    if (!options.withChanges) return {};
    if (out.status !== "MERGED") return { changes: { elements: [], absent: [] } }; // nothing applied yet
    return {
      changes: this.changesNamedBy(session, [
        incoming,
        before,
        (out as { mergedPending?: unknown[] }).mergedPending ?? (JSON.parse(session.pending()) as unknown[]),
      ]),
    };
  }

  /** The elements every operation in `batches` names, as the workspace now holds them, and those it does not. */
  private changesNamedBy(session: WorkspaceSession, batches: unknown[][]): ElementChanges {
    const ids = new Set<string>();
    for (const ops of batches) collectElementIds(ops, ids);
    const named = [...ids];
    if (named.length === 0) return { elements: [], absent: [] };
    if (session.elementsJson) return JSON.parse(session.elementsJson(JSON.stringify(named))) as ElementChanges;
    const all = new Map(((JSON.parse(session.project()) as { elements: Array<{ id: string }> }).elements).map((e) => [e.id, e] as const));
    return { elements: named.filter((id) => all.has(id)).map((id) => all.get(id)!), absent: named.filter((id) => !all.has(id)) };
  }

  /**
   * The head and the span to it — one request when the endpoint implements the route, two when it does not.
   *
   * The fallback is not dead code kept for tidiness: `SyncEndpoint` is a published extension point, and an
   * endpoint that predates the route would otherwise stop compiling. It returns exactly what the single call
   * returns, so a caller cannot tell them apart except by counting requests — which is precisely why the Java
   * side asserts the count rather than the answer.
   */
  private async fetchUpdate(base: string): Promise<{ version: string; operations: unknown }> {
    if (this.deps.endpoint.update) {
      return this.deps.endpoint.update(this.deps.projectId, this.branch, base);
    }
    const head = await this.deps.endpoint.headOf(this.deps.projectId, this.branch);
    return {
      version: head,
      operations: head === base ? [] : await this.deps.endpoint.getChanges(this.deps.projectId, base, head),
    };
  }

  /**
   * A **dry run** of {@link update} (spec §7.2, `WorkspaceSdk.previewUpdate`): fetches the server's head + incoming
   * span and reports what reconciling under `policy` *would* do — status, conflict clusters, and the would-be merged
   * state — **without mutating the workspace** (no rebase, no snapshot flush, no inbox change). Short-circuits to
   * `UP_TO_DATE` when already at head (no fetch). Read-only, so it does not take the write lock.
   */
  async previewUpdate(policy: string): Promise<PreviewOutcome> {
    const session = this.require();
    await this.tellSchema(session);
    const base = session.baseVersion();
    // The update's own call, not `getChanges`: the server refuses an update across a model upgrade, and a preview of one
    // would otherwise be computed from changes that do not join up.
    let span: { version: string; operations: unknown };
    try {
      span = await this.fetchUpdate(base);
    } catch (error) {
      const { version, project } = await this.upgradedProject(session, error);
      return { version, status: "MERGED", decisionCount: 0, conflicts: [], mergedProject: project, mergedPending: [], reloaded: true };
    }
    const { version: head, operations: incoming } = span;
    if (head === base) {
      return { status: "UP_TO_DATE", version: base, decisionCount: 0, conflicts: [] };
    }
    const preview = JSON.parse(session.previewIncoming(JSON.stringify(incoming), policy)) as Omit<
      Extract<PreviewOutcome, { mergedProject: unknown }>,
      "version"
    >;
    return { version: head, ...preview };
  }

  /** The project's branches and their heads. */
  async branches(): Promise<BranchInfo[]> {
    return this.requireBranching("branches", ["branches"]).branches!(this.deps.projectId);
  }

  /**
   * Creates a branch forked at `from`, or at this workspace's current base when omitted — the fork point a user means
   * by "branch from here". The workspace itself does **not** switch to it: this host is open on one branch for its
   * lifetime, and silently repointing it would strand the pending log, whose operations were recorded against the
   * branch it is on. An app opens a second workspace on the new branch.
   */
  async createBranch(name: string, from?: string): Promise<BranchInfo> {
    const at = from ?? this.require().baseVersion();
    return this.requireBranching("createBranch", ["createBranch"]).createBranch!(this.deps.projectId, name, at);
  }

  /**
   * Merges `otherBranch` **into this workspace's branch** (spec §6, the Java tour's scene 13): reconciles the work
   * that branch has done since the fork onto this branch's head, and lands it as a single merge commit carrying the
   * other branch's tip as a second parent.
   *
   * <h4>Why it is shaped this way</h4>
   *
   * The reconciliation runs **here**, not on the server, and that is the same split the desktop uses: the merge
   * algebra belongs where the conflict policy and the user's choices are, and the server stays the arbiter of
   * ordering and validity rather than of intent. The server's only extra job is recording the second parent, which
   * is why merging rides the ordinary commit route with a `mergedFrom`.
   *
   * The fork point is computed, not guessed: {@link mergeBase} intersects the two branches' first-parent chains, so
   * only work done *since* they diverged is carried across. Merging from the root instead would re-apply the other
   * branch's whole history and turn every settled edit into a fresh conflict.
   *
   * **It refuses to run with uncommitted local edits.** A merge commit's change package is derived from committed
   * state on both sides; landing one on top of un-pushed work would either drop that work or commit it under a merge
   * message, and neither is something a caller could have meant.
   *
   * {@link mergeBranch} is the one to use for a user who merges: it leaves the result to be looked at before it is
   * committed, works beside uncommitted edits, and starts from the last merge between the branches where this one
   * starts from the fork every time. Its policies also name the sides the way an update does; here "local" is the
   * *other* branch.
   */
  async mergeFrom(otherBranch: string, policy = "PreferLocal", message?: string): Promise<MergeBranchOutcome> {
    const session = this.require();
    const endpoint = this.requireBranching("mergeFrom", ["history"]);
    if (this.hasPending()) {
      throw new Error(
        `cannot merge ${otherBranch} into ${this.branch} with uncommitted local edits — commit or revert them first`,
      );
    }
    const ours = session.baseVersion();
    const theirHead = await endpoint.headOf(this.deps.projectId, otherBranch);
    const base = mergeBase(
      await endpoint.history!(this.deps.projectId, this.branch),
      await endpoint.history!(this.deps.projectId, otherBranch),
    );
    if (base === null) {
      throw new Error(`${otherBranch} and ${this.branch} share no common ancestor in this project`);
    }
    if (base === theirHead) {
      // Their tip is already an ancestor of ours: there is nothing on that branch we do not have.
      return { status: "UP_TO_DATE", version: ours, from: otherBranch, mergedFrom: theirHead };
    }

    // Their work since the fork is the side being merged in; ours is what it must be reconciled against. `PreferLocal`
    // therefore keeps *their* side on a contended feature — "local" here means the operations being merged in, which
    // is the same orientation the Java tour uses.
    const theirs = await endpoint.getChanges(this.deps.projectId, base, theirHead);
    const oursSinceFork = await endpoint.getChanges(this.deps.projectId, base, ours);
    const theirState = await endpoint.checkout(this.deps.projectId, otherBranch);
    const merged = JSON.parse(
      this.deps.bundle.mergeJson(
        JSON.stringify(theirState.project),
        JSON.stringify(theirs),
        JSON.stringify(oursSinceFork),
        policy,
      ),
    ) as MergeOutput;
    if (merged.status !== "MERGED") {
      return {
        status: "ABORTED",
        version: ours,
        from: otherBranch,
        mergedFrom: theirHead,
        decisionCount: merged.decisionCount,
        conflicts: (merged as { conflicts?: unknown }).conflicts ?? [],
      };
    }

    const operations = merged.mergedPending as unknown[];
    const logMessage: WireLog = {
      author: this.author,
      timestamp: null,
      message: message ?? `merge ${otherBranch} into ${this.branch}`,
    };
    const receipt = await endpoint.commit(
      this.deps.projectId,
      this.branch,
      ours,
      { operations, logMessage },
      logMessage,
      { idempotencyKey: this.mintToken(), mergedFrom: theirHead },
    );
    // Pull the merge commit back in the ordinary way, so the local session and snapshot advance through exactly the
    // path every other incoming change takes rather than a second one written for merges.
    //
    // A failure *here* is not a failed merge: the receipt above is the server's confirmation that it landed. Throwing
    // would tell the caller the opposite of the truth and invite them to merge again. The workspace is merely stale,
    // which the next `update` — or a reload, which recovers — fixes on its own.
    try {
      await this.update(policy);
    } catch {
      // deliberately swallowed; the merge is committed, only the local catch-up did not happen
    }
    return {
      status: "MERGED",
      version: receipt.version,
      from: otherBranch,
      mergedFrom: theirHead,
      decisionCount: merged.decisionCount,
    };
  }

  /**
   * Merges what `otherBranch` did since it and this branch last met into the workspace, and **commits nothing**: the
   * changes are pending afterwards, with any edits that already were, for the user to look at and change, and the next
   * commit records them as a merge. {@link revert} discards them with everything else pending. The Java workspace's
   * `EmfWorkspaceProject.mergeBranch`, on the same engine code.
   *
   * When a conflict stops it, nothing has changed; call again with a policy or a person's answers
   * ({@link BranchMergeOptions}). A merge that brings nothing, because its changes are here already or were all
   * declined, still leaves something to commit: committing it is what tells the next merge to start after it.
   *
   * Another merge of the same branch may follow before the commit, and brings in what is newer. One of a third branch is
   * refused until this one is committed, because a version records one merge.
   */
  async mergeBranch(otherBranch: string, options: BranchMergeOptions = {}): Promise<PendingMergeOutcome> {
    return this.mergingBranch(otherBranch, options, false);
  }

  /** What {@link mergeBranch} would ask about, changing nothing: `ABORTED` with the conflicts, or what it would do. */
  async conflictsWithBranch(otherBranch: string): Promise<PendingMergeOutcome> {
    return this.mergingBranch(otherBranch, {}, true);
  }

  /** The version of another branch the pending edits merge, or `null` when no merge waits to be committed. */
  mergedFrom(): string | null {
    this.require();
    return this.waitingMerge;
  }

  private async mergingBranch(from: string, options: BranchMergeOptions, dryRun: boolean): Promise<PendingMergeOutcome> {
    const session = this.require();
    const endpoint = this.requireBranching(dryRun ? "conflictsWithBranch" : "mergeBranch", ["history"]);
    if (!session.mergeBranch) throw new Error("this engine cannot merge a branch without committing it");
    if (from === this.branch) throw new Error(`this workspace is on ${from} already`);
    if (this.commitToken !== null) {
      // The server may hold that batch. Retried under its token, the commit would confirm a merge it never received.
      throw new Error(`a commit of ${this.deps.projectId} was sent and not confirmed; commit again before merging a branch`);
    }
    if (!dryRun) await this.saveIfOwed();
    await this.tellSchema(session);
    const { projectId } = this.deps;
    const based = session.baseVersion();
    const theirHistory = await endpoint.history!(projectId, from);
    const histories = [await endpoint.history!(projectId, this.branch), theirHistory];
    let graph = versionGraph(...histories);
    if (isMissingVersions(graph) && endpoint.branches) {
      // A merge from a third branch: its versions are ancestors too, and only its own history lists them.
      for (const { name } of await endpoint.branches(projectId)) histories.push(await endpoint.history!(projectId, name));
      graph = versionGraph(...histories);
    }
    const head = theirHistory[theirHistory.length - 1]?.id;
    const held = this.waitingMerge === null ? [based] : [based, this.waitingMerge];
    const met = head === undefined ? null : lastMeeting(graph, held, head);
    if (head === undefined || met === null) throw new Error(`${from} and ${this.branch} of ${projectId} share no version`);
    if (met === head) {
      return { status: "UP_TO_DATE", from, mergedFrom: head, ...(options.withChanges ? { changes: { elements: [], absent: [] } } : {}) };
    }
    if (this.waitingMerge !== null && !ancestors(graph, head).has(this.waitingMerge)) {
      throw new Error(
        `a merge of ${this.waitingMerge} into ${projectId} waits to be committed, and a version records one merge; ` +
          `commit it before merging ${from}`,
      );
    }
    const theirMetamodel = graph.get(head)?.metamodel;
    const ourMetamodel = graph.get(based)?.metamodel;
    if (theirMetamodel !== undefined && ourMetamodel !== undefined && theirMetamodel !== ourMetamodel) {
      throw new Error(
        `${from} of ${projectId} is of the metamodel '${theirMetamodel}' and ${this.branch} of '${ourMetamodel}'; upgrade one first`,
      );
    }

    // What each side did since is its commits, where that version is on its own chain. After an earlier merge it is on
    // one chain only, and the other side's commits also hold that merge, which is news to nobody: the engine works the
    // changes out from the two states instead.
    const theirsOnChain = chain(graph, head).includes(met);
    const oursOnChain = chain(graph, based).includes(met);
    const request: BranchMergeRequest = {
      state: (await endpoint.checkoutVersion(projectId, head)).project,
      theirs: theirsOnChain ? await endpoint.getChanges(projectId, met, head) : null,
      ours: !oursOnChain ? null : met === based ? [] : await endpoint.getChanges(projectId, met, based),
      met: theirsOnChain && oursOnChain ? null : (await endpoint.checkoutVersion(projectId, met)).project,
    };
    if (this.session !== session || session.baseVersion() !== based) {
      throw new Error(`${projectId} was updated while ${from} was fetched; merge again`);
    }
    const keeping = options.keepingTheirs === undefined ? null : JSON.stringify([...options.keepingTheirs]);
    const policy = options.policy ?? "AbortOnHardConflict";
    const out = JSON.parse(session.mergeBranch(JSON.stringify(request), policy, keeping, dryRun)) as { status: string; decisionCount: number; conflicts: Array<{ local: unknown[]; incoming: unknown[] }>; mergedPending: unknown[] };
    const merged = out.status === "MERGED";
    const changes = options.withChanges ? { changes: this.changesNamedBy(session, merged && !dryRun ? [out.mergedPending] : []) } : {};
    if (!merged) {
      return { status: "ABORTED", from, mergedFrom: head, decisionCount: out.decisionCount, conflicts: out.conflicts, ...changes };
    }
    if (!dryRun) {
      this.waitingMerge = head;
      // The base has not moved. The edits and the version they merge are saved in one step, or neither is.
      await this.flush(based, []);
    }
    return {
      status: "MERGED",
      from,
      mergedFrom: head,
      decisionCount: out.decisionCount,
      ...changes,
      ...(options.withProject && !dryRun ? { mergedProject: JSON.parse(session.project()) } : {}),
    };
  }

  /**
   * Asserts the endpoint carries the capabilities `verb` actually calls, naming the missing ones.
   *
   * Each verb declares its own: `branches` and `createBranch` need only their namesake route, while `mergeFrom` also
   * needs `history` to find the fork point. An earlier version demanded all three for every verb, which made a server
   * with perfectly good branch routes refuse to create a branch because it could not serve a history the operation
   * never reads. Nothing caught it, because every fake in the test suite implements all three — the fakes were more
   * capable than the real endpoint, so the guard only ever fired in production.
   */
  private requireBranching(verb: string, needs: ReadonlyArray<"branches" | "createBranch" | "history">): SyncEndpoint {
    const endpoint = this.deps.endpoint;
    const missing = needs.filter((cap) => typeof endpoint[cap] !== "function");
    if (missing.length > 0) {
      throw new Error(`this endpoint does not support ${missing.join(" or ")}, which ${verb} needs`);
    }
    return endpoint;
  }

  /** The unresolved-conflict inbox from the last aborted {@link update} (`[{ local, incoming }]`); empty otherwise. */
  conflicts(): unknown {
    return JSON.parse(this.require().conflicts());
  }

  /**
   * Resolves the pending conflicts (spec §9.2) by re-merging the remembered incoming span under `policy`
   * (`PreferLocal` keeps the local side, `PreferIncoming` the server side). On a clean merge the workspace rebases and
   * the new base snapshot + rebased log are flushed; otherwise the inbox stands. Returns the same outcome as
   * {@link update}.
   */
  async resolve(policy: string, options: UpdateOptions = {}): Promise<UpdateOutcome> {
    return this.resolving((session) => session.resolve(policy), options);
  }

  /**
   * Resolves the pending conflicts element by element, as the desktop's `EmfWorkspaceProject.resolveKeepingTheirs`:
   * keeps the server's side of each conflict whose local operations write one of `theirs` (element IDs), and the local
   * side of every other. A conflict cluster ({@link conflicts}) is taken as a whole, so naming any element of it keeps
   * the server's side for all of it. Otherwise as {@link resolve}.
   */
  async resolveKeepingTheirs(theirs: readonly string[], options: UpdateOptions = {}): Promise<UpdateOutcome> {
    return this.resolving((session) => {
      if (session.resolveKeepingTheirs === undefined) {
        throw new Error("this engine resolves conflicts only by policy");
      }
      return session.resolveKeepingTheirs(JSON.stringify([...theirs]));
    }, options);
  }

  private async resolving(
    merge: (session: WorkspaceSession) => string,
    options: UpdateOptions,
  ): Promise<UpdateOutcome> {
    const session = this.require();
    const before = options.withChanges ? (JSON.parse(session.pending()) as unknown[]) : [];
    const incoming = this.abortedSpan ?? [];
    const out = JSON.parse(merge(session)) as MergeOutput;
    if (out.status === "MERGED") {
      // The span the aborted update fetched is what the resolve applied; without it, save the whole base.
      const span = this.abortedSpan;
      this.abortedSpan = null;
      await this.flush(session.baseVersion(), span ?? undefined);
    }
    return {
      version: session.baseVersion(),
      ...this.withProjectIfAsked(session, out, options),
      ...this.changesIfAsked(session, options, [incoming, before, out]),
    };
  }

  /**
   * A reconcile reply as a caller sees it: `mergedProject` only when asked for, read from the session then. An engine
   * that cannot omit it from its reply ({@link WorkspaceSession.omitProjectFromReplies} is optional) has it dropped
   * here, so a caller sees the same shape whichever engine it runs on.
   */
  private withProjectIfAsked(
    session: WorkspaceSession,
    out: MergeOutput,
    options: UpdateOptions,
  ): Omit<MergeOutput, "mergedProject"> & { mergedProject?: unknown } {
    const { mergedProject: _encoded, ...rest } = out;
    return options.withProject ? { ...rest, mergedProject: JSON.parse(session.project()) } : rest;
  }

  /**
   * Sends the pending edits to the server and, on success, confirms the commit locally (spec §7.1): advances the base
   * version, clears the pending log, and flushes the new snapshot. Returns `NOTHING_TO_COMMIT` when the workspace is
   * clean.
   */
  async commit(message: string, options: WorkspaceCommitOptions = {}): Promise<CommitOutcome> {
    const session = this.require();
    await this.saveIfOwed();
    const base = session.baseVersion();
    if (!this.hasPending()) {
      return { status: "NOTHING_TO_COMMIT", version: base, ...(options.withChanges ? { changes: { elements: [], absent: [] } } : {}) };
    }
    // A delete the app recorded without removing the references to the element leaves them naming nothing. The server
    // does not refuse that — its check is on edges a package adds — so it is resolved here, as the desktop resolves
    // it at commit: the engine removes those references as recorded edits, and they join the durable log before the
    // commit goes out, because the batch the server applies and the base a reopen rebuilds from it must both hold
    // them. A crash after this and before the commit leaves the removals pending with the delete they belong to.
    // No header write of its own: the header already names this base, and the token below rewrites it regardless.
    const scrubs = session.scrubDeleted ? (JSON.parse(session.scrubDeleted()) as unknown[]) : [];
    for (const op of scrubs) this.deps.pendingLog.append(encoder.encode(JSON.stringify(op)));
    // The engine builds the exact WireCodec envelope (canonized ops + log); the top-level `log` mirrors its logMessage.
    const changePackage = JSON.parse(session.changePackageJson(this.author, message)) as ChangePackageBody;
    // A durable idempotency token for this batch (spec §14.3), created write-ahead (persisted before the RPC) and reused
    // across retries — even after a crash/restart — so a commit whose ack was lost is de-duplicated by the server rather
    // than appended twice. On a thrown rejection (stale base) the token is *kept*: the server never recorded it, so the
    // post-`update` retry reuses it safely (it commits fresh, or dedups if that ack is then lost).
    const idempotencyKey = this.currentCommitToken(base);
    const receipt = await this.deps.endpoint.commit(
      this.deps.projectId,
      this.branch,
      base,
      changePackage,
      changePackage.logMessage,
      this.waitingMerge === null ? { idempotencyKey } : { idempotencyKey, mergedFrom: this.waitingMerge },
    );
    session.markCommitted(receipt.version);
    // Confirmed: drop the token (a fresh batch mints a new one), then flush the advanced snapshot + cleared pending log.
    // The base moved by the batch the server applied.
    this.commitToken = null;
    this.waitingMerge = null; // the version committed names it
    await this.flush(receipt.version, changePackage.operations as unknown[]);
    return { status: "COMMITTED", version: receipt.version, ...(options.withChanges ? { changes: this.changesNamedBy(session, [scrubs]) } : {}) };
  }

  /**
   * The **optimistic-commit-with-rebase** loop (spec §7.1) — the exactly-once-safe way to push local edits, and the
   * **correct recovery path** after an uncertain commit (a mid-commit ack-loss). It **commits first**; a stale base
   * (`ConflictError`) means the server advanced (someone else committed, *or* our own commit whose ack we lost), so it
   * reconciles under `policy` and retries. Committing first is what makes recovery exactly-once: the durable idempotency
   * token de-duplicates our own already-committed change on the retry (spec §14.3), *before* an update could re-merge and
   * double-apply a non-idempotent op (a bag add). This is why recovery must not use {@link WorkspaceFacade.sync}
   * (update-then-commit): that ordering re-applies the pending onto our own committed version locally, then diverges.
   *
   * ## Waiting between attempts, and why the retry is not a spin
   * Every attempt re-reads head and re-merges, so a loop with no delay re-asks the instant whichever peer won the
   * race lands — and all the contenders do it together. Measured on the Java tier at 100 clients on one project,
   * that shape left **98 of 100 landing nothing**; with the jittered backoff in {@link SyncRetry}, every client
   * landed every edit. The budget is a **wall-clock deadline** rather than an attempt count for the same reason it
   * is there: an attempt cap is calibrated against how long an attempt takes, which is a property of the datastore,
   * so a count that is generous against an in-memory server silently drops commits against a durable one.
   *
   * ## Not every refusal wants an update
   * A 409 tagged `locked` means another client holds the project's sync lock. The head has **not** moved, so
   * updating is a round trip that returns `UP_TO_DATE` and changes nothing — only the wait helps. `already-exists`
   * and `last-admin` are not contention at all and no amount of either waiting or updating resolves them, so they
   * propagate. An untagged 409 is treated as a stale base, whose remedy is merely wasteful rather than wrong when
   * it turns out to have been a lock.
   *
   * @returns `phase: "commit"` once committed (or nothing-to-commit / de-duplicated), or `phase: "update"` when a
   *          reconcile aborted on a hard conflict — resolve it and call again.
   * @throws {@link import("../errors.js").SyncNotConvergedError} if the budget ran out with every attempt refused —
   *         nothing was committed and the pending edits are intact
   */
  async commitWithRebase(message: string, policy = "PreferLocal"): Promise<CommitRebaseOutcome> {
    const session = this.require();
    const budget = this.retry.begin();
    while (budget.mayAttempt()) {
      budget.attempted();
      if (!this.hasPending()) {
        return { phase: "commit", commit: { status: "NOTHING_TO_COMMIT", version: session.baseVersion() } };
      }
      try {
        return { phase: "commit", commit: await this.commit(message) };
      } catch (error) {
        if (!(error instanceof ConflictError)) throw error; // a real failure (network, validation, …) — not retryable here
        if (error.reason === "already-exists" || error.reason === "last-admin") {
          throw error; // not contention: neither waiting nor updating changes the answer
        }
        if (error.reason !== "locked") {
          // The base is stale: reconcile the server's span before the next attempt, since a refused optimistic
          // commit is only worth retrying against the head that refused it.
          const update = await this.update(policy);
          if (update.status !== "UP_TO_DATE" && update.status !== "MERGED") {
            return { phase: "update", update }; // a hard conflict landed in the inbox — caller resolves, then calls again
          }
        }
        await budget.pause();
      }
    }
    throw new SyncNotConvergedError("commitWithRebase", this.deps.projectId, budget.attempts, budget.elapsedMillis());
  }

  /**
   * **Update-then-commit inside the server's `sync` lock** (spec §7.3) — the pessimistic counterpart to
   * {@link commitWithRebase}.
   *
   * The lock is held across the whole read-latest / merge / commit, so no other writer can interleave: the server
   * refuses every other client's commit while it is held. That is the difference from {@link WorkspaceFacade.sync},
   * which does the same two steps *unlocked* — and, being two separate worker calls, is not even atomic locally.
   *
   * ## When to reach for this, and when not to
   * Prefer {@link commitWithRebase} for "push my edits": it commits first, which is what makes crash recovery
   * exactly-once, since the durable idempotency token de-duplicates our own already-committed change before an update
   * could re-merge and double-apply a non-idempotent op. Use this when writers must not interleave at all — the cost
   * is that a contended project serializes, and the risk is the lease below.
   *
   * ## The lease, and why the heartbeat is not optional
   * The lock is a *lease*, because a holder that dies must not block the project forever — and from the server's side
   * a slow holder is indistinguishable from a dead one. So a sync that outlives its lease loses the project, and its
   * commit is then refused after all the merge work is done. The remedy is for a live holder to keep saying so: this
   * renews on a timer for as long as the section lasts. Renewing only at the end cannot work, because by then the
   * lease the slow step consumed is already gone and the server refuses to revive a lapsed one.
   *
   * @throws {@link import("../errors.js").LeaseExpiredError} if the lease was lost mid-sync — nothing was committed
   *         and the pending edits are intact, but the merge must be redone rather than resent
   */
  async syncLocked(message: string, policy = "PreferLocal"): Promise<LockedSyncOutcome> {
    const endpoint = this.deps.endpoint;
    if (!endpoint.acquireLock || !endpoint.releaseLock) {
      throw new Error(
        "syncLocked needs an endpoint that can take the server's sync lock; this one cannot. Use commitWithRebase " +
          "for the optimistic path, which needs no lock.",
      );
    }
    const heldFrom = Date.now();
    const token = await endpoint.acquireLock(this.deps.projectId);
    const stopHeartbeat = this.keepLease(token);
    try {
      const update = await this.update(policy);
      if (update.status !== "UP_TO_DATE" && update.status !== "MERGED") {
        return { phase: "update", update }; // a hard conflict — nothing committed, and the lock released below
      }
      return { phase: "commit", update, commit: await this.commit(message) };
    } catch (error) {
      // Inside the lock this client IS the owner, so the server's heldByOther check is false for it: being told the
      // project is locked here has exactly one cause, and it is worth saying rather than passing on as "locked".
      if (error instanceof ConflictError && error.reason === "locked") {
        throw new LeaseExpiredError(
          `sync of '${this.deps.projectId}' ran for ${Date.now() - heldFrom} ms and outlived its lock lease: ` +
            "another client reclaimed the project, so the commit was refused. Nothing was committed and the local " +
            "edits are intact — redo the sync rather than resending it.",
          Date.now() - heldFrom,
        );
      }
      throw error;
    } finally {
      stopHeartbeat();
      await endpoint.releaseLock(this.deps.projectId, token);
    }
  }

  /**
   * Renews the lease on a timer for as long as the caller holds it; returns the way to stop.
   *
   * A failed renewal is deliberately swallowed. There is nothing useful to do about it from a timer — the merge in
   * flight cannot be safely abandoned — and the loss is reported where it can be *proved*, when the commit is refused.
   * An endpoint without {@link SyncEndpoint.renewLock} gets no heartbeat and runs on the lease it was granted.
   */
  private keepLease(token: unknown): () => void {
    const renew = this.deps.endpoint.renewLock;
    if (!renew || this.leaseRenewalMillis <= 0) {
      return () => {};
    }
    const timer = setInterval(() => {
      void renew.call(this.deps.endpoint, this.deps.projectId, token).catch(() => {
        // See above: the refused commit is where this becomes actionable, and provable.
      });
    }, this.leaseRenewalMillis);
    return () => clearInterval(timer);
  }

  /**
   * The durable idempotency token for the current pending batch, minting + write-ahead-persisting one on first use so it
   * is durable before the commit RPC (spec §14.3). Reused across retries and restarts; {@link commit} clears it on a
   * confirmed commit, so the next batch gets a fresh token.
   */
  private currentCommitToken(baseVersion: string): string {
    if (this.commitToken === null) {
      this.commitToken = this.mintToken();
      this.deps.pendingLog.writeHeader(this.header(baseVersion)); // write-ahead: durable before the RPC
    }
    return this.commitToken;
  }

  /** The current working project (base snapshot + pending applied), as a structured value. */
  project(): unknown {
    return JSON.parse(this.require().project());
  }

  /** The uncommitted local operations, as a structured value. */
  pending(): unknown {
    return JSON.parse(this.require().pending());
  }

  /** The base version the workspace is anchored at. */
  baseVersion(): string {
    return this.require().baseVersion();
  }

  /**
   * The state digest of this workspace's **base** state, computed locally by the transpiled engine.
   *
   * Deliberately not the working project: a digest is only comparable against a version the server also holds,
   * and the working project is base plus uncommitted local edits, which the server has never seen. Digesting
   * that and comparing it would report drift on every workspace with pending work — a detector that cries wolf
   * on the normal case gets switched off, and then nothing is looking at all.
   */
  baseDigest(): string {
    return this.deps.bundle.digestJson(this.require().baseProject());
  }

  /**
   * **Option C in the browser**: compare the local base state against the server's digest for the same version.
   *
   * This is the method the route-parity gap was about. The browser could always *fetch* a digest; what it could
   * not do was compute one to compare against, because `ProjectDigest` hashed with `MessageDigest` and J2CL does
   * not transpile `java.security`. **Fetching an answer you cannot compare is worse than not fetching it, because
   * it looks like verification.** Now the engine computes the identical digest and the comparison means
   * something.
   *
   * <p>Returns a report rather than throwing, and does not repair. What to do about drift is a policy decision —
   * log, refuse, or rebuild the base from the server — and the Java client keeps that behind a seam for the same
   * reason: a detector whose false-positive rate is unknown in a given deployment must not be the thing that
   * halts work on its first disagreement.
   *
   * <p>A server that returns no digest for the version is reported as `unverified`, **not** as agreement. Option
   * B stores a digest only where a snapshot lands, so "no digest here" is a first-class and expected answer —
   * and "could not check" arriving as "checked, fine" is precisely the failure this whole feature exists to
   * avoid.
   */
  async verifyAgainstServer(): Promise<DriftCheck> {
    const session = this.require();
    const version = session.baseVersion();
    const local = this.deps.bundle.digestJson(session.baseProject());
    const remote = await this.deps.endpoint.stateDigest(this.deps.projectId, version);
    if (remote === null || remote === "") {
      return { status: "unverified", version, local, remote: null };
    }
    return { status: local === remote ? "agreed" : "drifted", version, local, remote };
  }

  /** Whether there is anything to commit: local edits, or a merge of another branch, which can have brought none. */
  hasPending(): boolean {
    return this.require().hasPending() || this.waitingMerge !== null;
  }

  /**
   * The local-storage accounting for this workspace (`WorkspaceAdmin.usage`, ADR 0016): pending-op count and byte
   * footprint (from the durable pending log) and the persisted snapshot size. A read — it takes no write lock — so an
   * app can surface "N unsynced edits, M KB local" without disturbing the sync loop.
   */
  async usage(): Promise<WorkspaceUsage> {
    const session = this.require();
    const records = this.deps.pendingLog.readAll();
    const pendingBytes = records.reduce((sum, r) => sum + r.byteLength, 0);
    return {
      projectId: this.deps.projectId,
      baseVersion: session.baseVersion(),
      pendingOps: records.length,
      pendingBytes,
      snapshotBytes: await footprint(this.deps.store, this.slot), // the checkpoint and its journal
      hasPending: this.hasPending(),
    };
  }

  /**
   * The in-flight commit's exactly-once state (`WorkspaceAdmin.pendingCommit`, ADR 0016 FO-3), or null when no commit
   * is in flight. A **read** — surfaces whether a durable idempotency token is outstanding (a commit attempt whose
   * outcome is unconfirmed), so an app can offer a "recover stuck sync" affordance. The web counterpart to Java's
   * `ProjectSpace.commitToken()`.
   */
  pendingCommit(): CommitStatus | null {
    const session = this.require();
    if (this.commitToken === null) return null;
    return {
      token: this.commitToken,
      baseVersion: session.baseVersion(),
      pendingOperations: (JSON.parse(session.pending()) as unknown[]).length,
    };
  }

  /**
   * Clears a **stuck** in-flight commit token (`WorkspaceAdmin.clearStuckCommit`, ADR 0016 FO-3), keeping the pending
   * edits — the manual escape hatch mirroring Java's `ProjectSpace.clearCommitToken()`. Returns whether a token was
   * cleared. **Hazardous:** the next commit mints a *fresh* token, so if the original commit actually landed
   * server-side (only its ack was lost), re-committing double-applies. Use it only after confirming the commit did
   * **not** land; the safe recovery is {@link commitWithRebase}, which reuses the token to de-duplicate. Unlike
   * {@link revert}, it does not discard the pending edits.
   */
  async clearStuckCommit(): Promise<boolean> {
    const session = this.require();
    if (this.commitToken === null) return false;
    this.commitToken = null;
    await this.saveIfOwed();
    this.deps.pendingLog.writeHeader(this.header(session.baseVersion())); // durable: the token is gone before any retry
    return true;
  }

  /**
   * Persists the session as the workspace's new durable state: its base snapshot, its pending edits and the base
   * version they are expressed against — **as one step**, though they live in two stores.
   *
   * <h2>Why this is ordered the way it is</h2>
   * The snapshot is in IndexedDB and the log in OPFS, so no single write covers both. What makes the three agree is
   * that exactly one write decides which state the workspace is in: {@link PendingLogStore.replace}, which installs
   * the new batch and its base version together, all or nothing. Everything else is arranged around it.
   * <ol>
   *   <li>The new base snapshot is <b>staged</b> beside the current one, labelled with its version. Until step 2, a
   *       reboot ignores it: the log still names the old version, and {@link recoveredSnapshot} only takes a staged
   *       snapshot whose version the log names.</li>
   *   <li>The log is replaced. This is the commit point.</li>
   *   <li>The staged snapshot is promoted over the current one and the staged copy dropped. A crash between the two
   *       is repaired on the next open, because the log already names the staged version.</li>
   * </ol>
   *
   * <p>It was four writes — the snapshot, a clear, the appends, the header — and each gap was a different loss,
   * measured in {@code test/pending-power-loss.test.ts}: after the snapshot alone, the pre-merge edits replayed onto
   * the merged base under the old version; after the clear, an offline user's edits were gone with nothing anywhere
   * holding them; after the appends, a rebased batch sat under the base it had been rebased away from.
   *
   * <h2>Usually there is no snapshot to save</h2>
   * A sync moves the base by the operations it applied, and those are what is saved when they are known: one journal
   * entry beside an unchanged checkpoint, written before the commit point in place of step 1, with no step 3
   * ({@code snapshot-journal.ts}). A revert does not move the base and saves only the log. The whole base is saved, by
   * the three steps above, only when no delta is given or the engine cannot replay one; it then becomes the new
   * checkpoint and the journal is dropped. Re-encoding the whole base at every sync was most of a browser update's
   * time on a large model (design ledger, 2026-12-10).
   */
  private async flush(baseVersion: string, delta?: unknown[]): Promise<void> {
    const session = this.require();
    const records = (JSON.parse(session.pending()) as unknown[]).map((op) => encoder.encode(JSON.stringify(op)));
    const from = this.persistedVersion;
    this.persistedVersion = null; // until this succeeds, nobody may add to what is stored
    if (delta !== undefined && from === baseVersion && delta.length === 0) {
      // The base did not move (a revert): only the log changes, and its replace is the whole step.
      this.deps.pendingLog.replace(records, this.header(baseVersion));
      this.persistedVersion = baseVersion;
      return;
    }
    if (delta !== undefined && from !== null && from !== baseVersion && session.advanceBase) {
      // The base moved by `delta`: journal that, beside the checkpoint, before the commit point. A reboot that finds
      // it with the log still naming `from` drops it (snapshot-journal.ts).
      const n = this.journalLength + 1;
      await writeEntry(this.deps.store, this.slot, n, { from, to: baseVersion, ops: delta });
      this.deps.pendingLog.replace(records, this.header(baseVersion)); // the commit point
      this.journalLength = n;
      this.persistedVersion = baseVersion;
      return;
    }
    // No delta to journal, or an engine that cannot replay one: save the whole base, as a new checkpoint.
    const baseProject = session.baseProject();
    const staged: StagedSnapshot = { version: baseVersion, project: baseProject };
    await this.deps.store.writeSnapshot(this.stagedSlot(), encoder.encode(JSON.stringify(staged)));
    this.deps.pendingLog.replace(records, this.header(baseVersion)); // the commit point
    await this.deps.store.writeSnapshot(this.slot, checkpointBytes(baseVersion, baseProject));
    await deleteEntries(this.deps.store, this.slot, 1, this.journalLength); // stale now: the checkpoint is past them
    await this.deps.store.deleteProject(this.stagedSlot());
    this.journalLength = 0;
    this.persistedVersion = baseVersion;
  }

  /**
   * Saves the whole workspace if the last {@link flush} failed. The session had already moved, so what is stored is an
   * older base with its own edits: whole, and what a reopen should find until this succeeds. Writing an edit or a
   * journal entry onto it would label it with a version it does not hold.
   */
  private async saveIfOwed(): Promise<void> {
    if (this.persistedVersion === null) await this.flush(this.require().baseVersion());
  }

  /**
   * The base snapshot the durable log belongs to, finishing a {@link flush} a crash interrupted. A staged snapshot
   * whose version the log's header names was staged by a flush that reached its commit point, so it is promoted; any
   * other staged snapshot belongs to a flush that never committed, and is dropped. Both repairs are idempotent, so a
   * crash during this one is repaired the same way on the next open.
   *
   * <p>"The version the log names" is enough to tell them apart because a version identifies one base state. The
   * promoted snapshot is written as a labelled checkpoint, so any journal entries beside it, which start at an earlier
   * version, read as stale.
   */
  private async recoveredSnapshot(): Promise<Uint8Array | null> {
    const staged = await this.deps.store.readSnapshot(this.stagedSlot());
    if (staged) {
      const { version, project } = JSON.parse(decoder.decode(staged)) as StagedSnapshot;
      if (this.deps.pendingLog.readHeader()?.baseVersion === version) {
        await this.deps.store.writeSnapshot(this.slot, checkpointBytes(version, project));
      }
      await this.deps.store.deleteProject(this.stagedSlot());
    }
    return this.deps.store.readSnapshot(this.slot);
  }

  /**
   * Opens a session on the base the durable log names: the checkpoint, then each journal entry from it to that version
   * (snapshot-journal.ts). Deletes entries that are not on that chain — a sync that never committed, or a fold a crash
   * cut short — and folds the journal into a new checkpoint when it has grown long, here, where nothing is waiting on
   * it. Refuses a journal that cannot reach the logged version, and one this engine cannot replay.
   */
  private async rebuiltBase(snapshot: Uint8Array, baseVersion: string): Promise<WorkspaceSession> {
    const target = this.deps.pendingLog.readHeader()?.baseVersion ?? null;
    const journal = await replay(this.deps.store, this.slot, snapshot, target);
    const session = this.deps.bundle.openSession(
      journal.checkpoint.projectJson,
      this.deps.projectId,
      journal.checkpoint.version ?? baseVersion,
    );
    if (journal.chain.length > 0 && !session.advanceBase) {
      throw new SnapshotJournalError(
        `the base snapshot of ${this.slot} has ${journal.chain.length} journal entries and this engine cannot replay them`,
      );
    }
    for (const entry of journal.chain) {
      session.advanceBase!(JSON.stringify(entry.ops), entry.to);
    }
    if (journal.stored > journal.chain.length) {
      await deleteEntries(this.deps.store, this.slot, journal.chain.length + 1, journal.stored);
    }
    this.journalLength = journal.chain.length;
    this.persistedVersion = session.baseVersion();
    if (journal.chain.length > 0 && shouldFold(journal.chain.length, journal.chainBytes, journal.checkpointBytes)) {
      // One write that lands whole, then the entries: a crash between leaves a checkpoint at the logged version and
      // entries that start before it, which the next open deletes as stale.
      await this.deps.store.writeSnapshot(this.slot, checkpointBytes(session.baseVersion(), session.baseProject()));
      await deleteEntries(this.deps.store, this.slot, 1, journal.chain.length);
      this.journalLength = 0;
    }
    return session;
  }

  /** Where {@link flush} stages a base snapshot before its commit point — beside the slot, never instead of it. */
  private stagedSlot(): string {
    return `${this.slot}#staged`;
  }

  private header(baseVersion: string): PendingLogHeader {
    return {
      projectId: this.deps.projectId,
      baseVersion,
      commitToken: this.commitToken,
      ...(this.waitingMerge === null ? {} : { mergedFrom: this.waitingMerge }),
    };
  }

  /** Sessions already given the project's schema, or found to have none: it is fetched once per session. */
  private readonly schemaTold = new WeakSet<WorkspaceSession>();

  /**
   * Gives `session` the project's conformance schema before its first merge, so the merge knows which features
   * contain and drops a local move that would close a containment loop. Asked only where a merge can follow, which is
   * only online: an update has to reach the server anyway, so the schema need not be stored for offline use. A fetch
   * that fails is tried again before the next merge; the merge goes ahead without it, as every merge did before.
   */
  private async tellSchema(session: WorkspaceSession): Promise<void> {
    if (this.schemaTold.has(session) || !session.useSchema || !this.deps.endpoint.conformanceSchema) return;
    let schema: unknown;
    try {
      schema = await this.deps.endpoint.conformanceSchema(this.deps.projectId);
    } catch {
      return;
    }
    this.schemaTold.add(session);
    if (schema !== null && schema !== undefined) session.useSchema(JSON.stringify(schema));
  }

  private require(): WorkspaceSession {
    if (!this.session) throw new Error("workspace not opened — call open() first");
    return this.session;
  }
}

/** The ids of the elements `session`'s working project holds. */
function heldIds(session: WorkspaceSession): string[] {
  return (JSON.parse(session.project()) as { elements: Array<{ id: string }> }).elements.map((e) => e.id);
}

/** The host verbs that mutate the workspace / touch the server and must run under the write lock (see {@link createWorkspaceHostEngine}). */
export const WORKSPACE_HOST_MUTATING_METHODS: readonly string[] = ["open", "share", "checkout", "checkoutVersion", "record", "update", "resolve", "resolveKeepingTheirs", "commit", "commitWithRebase", "syncLocked", "revert", "clearStuckCommit", "forget", "createBranch", "mergeFrom", "mergeBranch"];

/** The {@link ShareOptions} an engine call carried, keeping only the string fields it may hold. */
function shareOptions(options: unknown): ShareOptions | undefined {
  if (options === undefined || options === null || typeof options !== "object") return undefined;
  const given = options as Record<string, unknown>;
  const out: ShareOptions = {};
  for (const key of ["metamodel", "contentType", "containment"] as const) {
    if (typeof given[key] === "string") out[key] = given[key] as string;
  }
  return out;
}

/**
 * Builds the worker {@link EngineHost} over a {@link WorkspaceHost}: the high-level SDK verb table `serveEngine`
 * dispatches to — `open` / `share` / `checkout` / `checkoutVersion` / `record` / `update` / `resolve` / `commit` /
 * `revert` / `forget` (mutating, {@link WORKSPACE_HOST_MUTATING_METHODS}, run under the per-workspace write lock) plus the `previewUpdate` /
 * `conflicts` / `project` / `pending` / `baseVersion` / `hasPending` reads (`previewUpdate` fetches but never mutates,
 * so it stays lock-free). This is the surface the main thread's `WorkspaceClient` calls; the host drives the async
 * stores + transport behind each verb.
 */
export function createWorkspaceHostEngine(host: WorkspaceHost): EngineHost {
  return {
    open: (initialBase?: unknown, initialVersion?: unknown): Promise<void> =>
      host.open(initialBase, initialVersion === undefined ? undefined : String(initialVersion)),
    share: (initial: unknown, message?: unknown, options?: unknown): Promise<{ version: string }> =>
      host.share(initial, message === undefined ? undefined : String(message), shareOptions(options)),
    checkout: (): Promise<void> => host.checkout(),
    checkoutVersion: (version: unknown): Promise<{ version: string }> => host.checkoutVersion(String(version)),
    revert: (): Promise<void> => host.revert(),
    forget: (): Promise<void> => host.forget(),
    record: (ops: unknown): Promise<void> => host.record(ops as unknown[]),
    update: (policy: unknown, options?: unknown): Promise<UpdateOutcome> =>
      host.update(String(policy), (options ?? {}) as UpdateOptions),
    previewUpdate: (policy: unknown): Promise<PreviewOutcome> => host.previewUpdate(String(policy)),
    conflicts: (): unknown => host.conflicts(),
    resolve: (policy: unknown, options?: unknown): Promise<UpdateOutcome> =>
      host.resolve(String(policy), (options ?? {}) as UpdateOptions),
    resolveKeepingTheirs: (theirs: unknown, options?: unknown): Promise<UpdateOutcome> =>
      host.resolveKeepingTheirs((theirs as unknown[]).map(String), (options ?? {}) as UpdateOptions),
    commit: (message: unknown, options?: unknown): Promise<CommitOutcome> =>
      host.commit(String(message), (options ?? {}) as WorkspaceCommitOptions),
    commitWithRebase: (message: unknown, policy?: unknown): Promise<CommitRebaseOutcome> =>
      host.commitWithRebase(String(message), policy === undefined ? undefined : String(policy)),
    syncLocked: (message: unknown, policy?: unknown): Promise<LockedSyncOutcome> =>
      host.syncLocked(String(message), policy === undefined ? undefined : String(policy)),
    project: (): unknown => host.project(),
    pending: (): unknown => host.pending(),
    baseVersion: (): string => host.baseVersion(),
    hasPending: (): boolean => host.hasPending(),
    usage: (): Promise<WorkspaceUsage> => host.usage(),
    pendingCommit: (): CommitStatus | null => host.pendingCommit(),
    clearStuckCommit: (): Promise<boolean> => host.clearStuckCommit(),
    branches: (): Promise<BranchInfo[]> => host.branches(),
    createBranch: (name: unknown, from?: unknown): Promise<BranchInfo> =>
      host.createBranch(String(name), from === undefined ? undefined : String(from)),
    mergeBranch: (branch: unknown, options?: unknown): Promise<PendingMergeOutcome> =>
      host.mergeBranch(String(branch), (options ?? {}) as BranchMergeOptions),
    conflictsWithBranch: (branch: unknown): Promise<PendingMergeOutcome> => host.conflictsWithBranch(String(branch)),
    mergedFrom: (): string | null => host.mergedFrom(),
    mergeFrom: (branch: unknown, policy?: unknown, message?: unknown): Promise<MergeBranchOutcome> =>
      host.mergeFrom(
        String(branch),
        policy === undefined ? undefined : String(policy),
        message === undefined ? undefined : String(message),
      ),
  };
}

/**
 * Every element id `ops` names, into `into`: the element an operation is on, the targets of a reference, a reparent's
 * child and both parents, a created or deleted subtree's elements and everything they reference, an element-valued map
 * key or value, a feature-map entry's reference, and the same inside a composite. Attribute values are data, never ids.
 */
export function collectElementIds(ops: readonly unknown[], into: Set<string>): void {
  const ref = (v: unknown) => {
    if (typeof v === "string") into.add(v);
  };
  const cell = (v: unknown) => {
    if (v && typeof v === "object") {
      const c = v as { ref?: unknown; k?: unknown; v?: unknown };
      ref(c.ref);
      if (c.k === "ref") ref(c.v);
    }
  };
  for (const raw of ops) {
    const op = raw as Record<string, unknown>;
    ref(op.element);
    switch (op.op) {
      case "reparent":
        ref(op.child);
        ref(op.oldParent);
        ref(op.newParent);
        break;
      case "moveRef":
        ref(op.value);
        break;
      case "multiRef":
        for (const v of (op.values as unknown[]) ?? []) ref(v);
        break;
      case "singleRef":
        ref(op.oldValue);
        ref(op.newValue);
        break;
      case "createDelete":
        for (const e of (op.elements as Array<Record<string, unknown>>) ?? []) {
          ref(e.id);
          for (const targets of Object.values((e.references as Record<string, unknown[]>) ?? {})) for (const t of targets) ref(t);
          for (const entries of Object.values((e.featureMaps as Record<string, Array<{ value: unknown }>>) ?? {})) for (const en of entries) cell(en.value);
          for (const entries of Object.values((e.maps as Record<string, Array<{ key: unknown; value: unknown }>>) ?? {})) {
            for (const en of entries) {
              cell(en.key);
              cell(en.value);
            }
          }
        }
        break;
      case "map":
        cell(op.key);
        cell(op.oldValue);
        cell(op.newValue);
        break;
      case "featureMap":
      case "moveFeatureMap":
        cell(op.entryValue);
        break;
      case "composite":
        ref(op.representative);
        collectElementIds((op.subOperations as unknown[]) ?? [], into);
        break;
    }
  }
}
