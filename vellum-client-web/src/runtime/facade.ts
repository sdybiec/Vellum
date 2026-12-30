import type {
  UpdateOutcome,
  UpdateOptions,
  CommitOutcome,
  WorkspaceCommitOptions,
  CommitRebaseOutcome,
  BranchMergeOptions,
  MergeBranchOutcome,
  PendingMergeOutcome,
  PreviewOutcome,
  WorkspaceUsage,
  CommitStatus,
  LockedSyncOutcome,
} from "./workspace-host.js";
import type { BranchInfo } from "../branches.js";
import type { ShareOptions } from "../endpoint.js";
import { WorkspaceDirectory } from "../workspace/directory.js";
import type { WorkspaceRegistry } from "../workspace/registry.js";
import type { WorkspaceStore } from "../workspace/store.js";

/**
 * The typed browser workspace façade (ADR 0015 phase 4) — the main-thread mirror of the Java
 * [`WorkspaceSdk`](../../../repository-client/src/main/java/com/humanfactor/emf/repository/client/workspace/WorkspaceSdk.java)
 * verbs, over the offline engine running in the Web Worker. Where {@link WorkspaceClient} is the low-level correlated
 * RPC channel (`call(method, …args)`), this is the ergonomic surface an app calls: `open` / `edit` / `update` /
 * `commit` / `sync` plus the workspace reads, each typed and named as in the desktop/CLI SDK, so the mental model
 * transfers. It composes the engine's primitive verbs (notably {@link sync} = update-then-commit) rather than adding
 * any new engine behaviour — the merge/commit logic all lives in the transpiled engine behind the worker.
 */

/** The minimal worker-RPC surface the façade drives — satisfied by {@link WorkspaceClient}, and trivially faked in tests. */
export interface WorkspaceRpc {
  call<T = unknown>(method: string, ...args: unknown[]): Promise<T>;
}

/**
 * The result of {@link WorkspaceFacade.sync} (update-then-commit, spec §7.3). If the update did not reconcile cleanly
 * (a conflict or abort), sync stops **before** committing and returns `phase: "update"` with that outcome, so the
 * caller resolves the conflict and retries; otherwise it returns `phase: "commit"` with both outcomes.
 */
export type SyncOutcome =
  | { phase: "update"; update: UpdateOutcome }
  | { phase: "commit"; update: UpdateOutcome; commit: CommitOutcome };

/**
 * One entry of the conflict inbox (spec §9.1): a cluster of mutually-conflicting local vs incoming operations from the
 * last update that aborted on a hard conflict. `local`/`incoming` are opaque `WireCodec` operation arrays.
 */
export interface WorkspaceConflict {
  local: unknown[];
  incoming: unknown[];
}

/** An update reconciled cleanly (safe to commit on top) when it is up to date or a clean merge. */
function reconciled(update: UpdateOutcome): boolean {
  return update.status === "UP_TO_DATE" || update.status === "MERGED";
}

/**
 * Optional main-thread context that makes a {@link WorkspaceFacade} registry-aware (ADR 0016). When both are supplied,
 * {@link WorkspaceFacade.forget} becomes **atomic** — it drops the worker-side workspace *and* removes this project's
 * {@link WorkspaceRegistry} entry in one call, closing the "forget the host but leak the registry row" footgun. Omit it
 * (the default) for the worker-only behaviour, where the caller manages the registry itself.
 */
export interface WorkspaceContext {
  /** The cross-project registry to keep in step with this workspace's lifecycle. */
  registry?: WorkspaceRegistry;
  /** This workspace's project id — required to address its {@link registry} entry. */
  projectId?: string;
}

export class WorkspaceFacade {
  constructor(
    private readonly rpc: WorkspaceRpc,
    private readonly context: WorkspaceContext = {},
  ) {}

  /**
   * Opens the workspace (`WorkspaceSdk.use`): recovers from the persisted snapshot + pending log if present, else
   * initializes from `initialBase` at `initialVersion`. Call with no arguments to reopen an existing workspace.
   */
  open(initialBase?: unknown, initialVersion?: string): Promise<void> {
    // Pass only the provided args so the engine sees `undefined` (recover) vs an explicit initial base.
    if (initialBase === undefined) return this.rpc.call<void>("open");
    if (initialVersion === undefined) return this.rpc.call<void>("open", initialBase);
    return this.rpc.call<void>("open", initialBase, initialVersion);
  }

  /**
   * Creates a new project on the server from `initial` and opens a local workspace at its first version
   * (`WorkspaceSdk.share`). Fails if a workspace already exists locally for this project. Returns the new version.
   * `options` records the project's metamodel id, content-type and containment policy ({@link ShareOptions}).
   */
  share(initial: unknown, message?: string, options?: ShareOptions): Promise<{ version: string }> {
    if (options !== undefined) return this.rpc.call<{ version: string }>("share", initial, message, options);
    return message === undefined
      ? this.rpc.call<{ version: string }>("share", initial)
      : this.rpc.call<{ version: string }>("share", initial, message);
  }

  /**
   * Checks out the project from the server (`WorkspaceSdk.checkout`): materializes its current state and opens a local
   * workspace from it, or recovers the existing local workspace if it was already checked out. Unlike {@link open}, no
   * initial base is supplied — the server provides it.
   */
  checkout(): Promise<void> {
    return this.rpc.call<void>("checkout");
  }

  /**
   * Checks out the project at a specific past `version` (`WorkspaceSdk.checkoutVersion`): materializes the state as it
   * was then and opens the local workspace from it. Fails if a workspace already exists locally.
   */
  checkoutVersion(version: string): Promise<{ version: string }> {
    return this.rpc.call<{ version: string }>("checkoutVersion", version);
  }

  /**
   * Discards the uncommitted local edits (`WorkspaceAdmin.revert`, ADR 0016) and restores the workspace to its base
   * version, **keeping the checkout**. The data-loss-free counterpart to {@link forget}: use it for "undo my local
   * changes" (a discard button, or backing out of an edit session), where {@link forget} would drop the whole
   * workspace. Idempotent on a clean workspace.
   */
  revert(): Promise<void> {
    return this.rpc.call<void>("revert");
  }

  /**
   * Drops the project's local workspace (`WorkspaceSdk.forget`): clears the pending log, deletes the snapshot, and
   * releases the session — no local trace remains. A later {@link checkout} re-fetches it from the server. When this
   * façade was constructed with a {@link WorkspaceContext} (a registry + this project id), the forget is **atomic**: it
   * also removes the project's {@link WorkspaceRegistry} entry, so the catalog never outlives the workspace it names.
   */
  async forget(): Promise<void> {
    await this.rpc.call<void>("forget");
    const { registry, projectId } = this.context;
    if (registry && projectId !== undefined) {
      await registry.remove(projectId);
    }
  }

  /** Records local edits into the pending log (`WorkspaceSdk.edit` → `ApiChangeRecorder`). */
  edit(ops: unknown[]): Promise<void> {
    return this.rpc.call<void>("record", ops);
  }

  /**
   * Pulls and reconciles the server's changes into the local workspace (`WorkspaceSdk.update`). The result carries the
   * whole merged project only with `{ withProject: true }`, which costs a full encoding of the model.
   */
  update(policy = "PreferLocal", options?: UpdateOptions): Promise<UpdateOutcome> {
    return options === undefined
      ? this.rpc.call<UpdateOutcome>("update", policy)
      : this.rpc.call<UpdateOutcome>("update", policy, options);
  }

  /**
   * A dry run of {@link update} (`WorkspaceSdk.previewUpdate` → `MergePreview`): reports what reconciling under `policy`
   * would do — status + conflict clusters + the would-be merged state — **without touching the workspace**.
   */
  previewUpdate(policy = "PreferLocal"): Promise<PreviewOutcome> {
    return this.rpc.call<PreviewOutcome>("previewUpdate", policy);
  }

  /**
   * Sends the pending edits to the server and confirms the commit locally (`WorkspaceSdk.commit`). With
   * `{ withChanges: true }` the outcome names the elements the commit changed in the working project.
   */
  commit(message: string, options?: WorkspaceCommitOptions): Promise<CommitOutcome> {
    return options === undefined
      ? this.rpc.call<CommitOutcome>("commit", message)
      : this.rpc.call<CommitOutcome>("commit", message, options);
  }

  /**
   * The **optimistic-commit-with-rebase** loop (spec §7.1): commit the local edits, and on a stale base reconcile under
   * `policy` and retry — the exactly-once-safe way to push, and the **correct recovery path** after an uncertain commit
   * (a crash/ack-loss mid-commit). Prefer this over {@link sync} when the intent is "push my edits" or "recover an
   * in-flight commit": committing *first* lets the durable idempotency token de-duplicate our own already-committed
   * change (spec §14.3) before an update could re-merge and double-apply a non-idempotent op. Returns `phase: "update"`
   * if a reconcile aborts on a hard conflict — resolve via {@link conflicts} / {@link resolve} and call again.
   */
  commitWithRebase(message: string, policy = "PreferLocal"): Promise<CommitRebaseOutcome> {
    return this.rpc.call<CommitRebaseOutcome>("commitWithRebase", message, policy);
  }

  /**
   * Update-then-commit (`WorkspaceSdk.sync`): reconcile the server's changes, then — only if that reconciled cleanly —
   * commit the local edits. On a conflict/abort it stops after the update (nothing is committed) so the caller can
   * resolve; see {@link SyncOutcome}.
   */
  /**
   * **Update-then-commit inside the server's `sync` lock** (spec §7.3) — {@link sync}'s pessimistic counterpart.
   *
   * The difference is not a detail: {@link sync} runs its two steps unlocked, as two separate worker calls, so
   * another client can land a commit between them and nothing notices. This holds the server's lock across both, and
   * the server refuses every other writer's commit while it is held. One worker call, so the whole section is atomic.
   *
   * Reach for it when writers must not interleave at all; prefer {@link commitWithRebase} for "push my edits", which
   * needs no lock and is the exactly-once-safe recovery path. Contended projects serialize under this, by design.
   *
   * @throws {@link import("../errors.js").LeaseExpiredError} when the sync outlived its lock lease and another client
   *         took the project. Nothing was committed and the edits are intact, but the merge must be redone.
   */
  syncLocked(message: string, policy = "PreferLocal"): Promise<LockedSyncOutcome> {
    return this.rpc.call<LockedSyncOutcome>("syncLocked", message, policy);
  }

  async sync(message: string, policy = "PreferLocal"): Promise<SyncOutcome> {
    const update = await this.update(policy);
    if (!reconciled(update)) {
      return { phase: "update", update };
    }
    const commit = await this.commit(message);
    return { phase: "commit", update, commit };
  }

  /**
   * The unresolved-conflict inbox from the last {@link update} that aborted on a hard conflict (`WorkspaceSdk.conflicts`
   * → `ConflictInbox`): each entry clusters the conflicting local vs incoming operations. Empty when the last update
   * merged cleanly.
   */
  conflicts(): Promise<WorkspaceConflict[]> {
    return this.rpc.call<WorkspaceConflict[]>("conflicts");
  }

  /**
   * Resolves the pending conflicts (`WorkspaceSdk.resolve`) by re-merging under `policy` — `PreferLocal` keeps the
   * local side, `PreferIncoming` the server side. On success the workspace rebases; returns the same shape as
   * {@link update}.
   */
  resolve(policy = "PreferLocal", options?: UpdateOptions): Promise<UpdateOutcome> {
    return options === undefined
      ? this.rpc.call<UpdateOutcome>("resolve", policy)
      : this.rpc.call<UpdateOutcome>("resolve", policy, options);
  }

  /**
   * Resolves the pending conflicts element by element: keeps the server's side of each conflict whose local edits
   * write one of `theirs` (element IDs) and the local side of every other; a conflict cluster ({@link conflicts}) is
   * taken as a whole. Returns the same shape as {@link update}.
   */
  resolveKeepingTheirs(theirs: readonly string[], options?: UpdateOptions): Promise<UpdateOutcome> {
    return options === undefined
      ? this.rpc.call<UpdateOutcome>("resolveKeepingTheirs", [...theirs])
      : this.rpc.call<UpdateOutcome>("resolveKeepingTheirs", [...theirs], options);
  }

  /** The current working project (base snapshot + pending applied). */
  project<T = unknown>(): Promise<T> {
    return this.rpc.call<T>("project");
  }

  /**
   * A read-only navigator over the working project's element graph (`WorkspaceSdk.dir` → `DirectoryFacade`): fetches
   * {@link project} once and wraps it in a {@link WorkspaceDirectory} for walking elements, references, and subtrees.
   */
  async dir(): Promise<WorkspaceDirectory> {
    return WorkspaceDirectory.of(await this.project());
  }

  /** The uncommitted local operations. */
  pending<T = unknown>(): Promise<T[]> {
    return this.rpc.call<T[]>("pending");
  }

  /**
   * The project's branches and the version each head points at (`GET /projects/{id}/branches`) — enough to populate a
   * branch picker and to start a merge without a second round trip per branch.
   */
  branches(): Promise<BranchInfo[]> {
    return this.rpc.call<BranchInfo[]>("branches");
  }

  /**
   * Creates a branch forked at `from`, or at this workspace's current base when omitted — "branch from here".
   *
   * The workspace stays on its own branch. Switching in place would strand the pending log, whose operations were
   * recorded against the branch it is on; an app opens a second workspace on the new branch instead.
   */
  createBranch(name: string, from?: string): Promise<BranchInfo> {
    return from === undefined
      ? this.rpc.call<BranchInfo>("createBranch", name)
      : this.rpc.call<BranchInfo>("createBranch", name, from);
  }

  /**
   * Merges `branch` into this workspace's branch and lands it as one **merge commit** carrying that branch's tip as a
   * second parent (spec §6) — the browser counterpart of the Java tour's scene 13.
   *
   * Only the work done since the two branches forked is carried across; the fork point is computed from their
   * histories. Returns `status: "ABORTED"` with the conflict clusters when the reconcile cannot be made
   * automatically — **nothing is committed in that case** — and throws if the workspace has uncommitted edits, which
   * a merge cannot safely land on top of.
   */
  mergeFrom(branch: string, policy = "PreferLocal", message?: string): Promise<MergeBranchOutcome> {
    return message === undefined
      ? this.rpc.call<MergeBranchOutcome>("mergeFrom", branch, policy)
      : this.rpc.call<MergeBranchOutcome>("mergeFrom", branch, policy, message);
  }

  /**
   * Merges what `branch` did since it and this workspace's branch last met, and **commits nothing**: the changes are
   * pending afterwards, beside any edits that already were, for the user to look at, change, {@link revert} or commit.
   * The commit that sends them records the merge, and the next one starts after it.
   *
   * Returns `status: "ABORTED"` with the conflicts when some are the user's to decide, having changed nothing; call again
   * with `keepingTheirs`, the ids of the elements to take from `branch`, or with a `policy`.
   */
  mergeBranch(branch: string, options: BranchMergeOptions = {}): Promise<PendingMergeOutcome> {
    return this.rpc.call<PendingMergeOutcome>("mergeBranch", branch, options);
  }

  /** What {@link mergeBranch} would ask about, changing nothing. */
  conflictsWithBranch(branch: string): Promise<PendingMergeOutcome> {
    return this.rpc.call<PendingMergeOutcome>("conflictsWithBranch", branch);
  }

  /** The version of another branch the pending edits merge, or null when no merge waits to be committed. */
  mergedFrom(): Promise<string | null> {
    return this.rpc.call<string | null>("mergedFrom");
  }

  /** The base version the workspace is anchored at. */
  baseVersion(): Promise<string> {
    return this.rpc.call<string>("baseVersion");
  }

  /** Whether the workspace has uncommitted local edits. */
  hasPending(): Promise<boolean> {
    return this.rpc.call<boolean>("hasPending");
  }

  /**
   * The local-storage accounting for this workspace (`WorkspaceAdmin.usage`, ADR 0016): pending-op count + byte
   * footprint and the persisted snapshot size. A read — no write lock — so it is cheap to poll for a "N unsynced edits,
   * M KB local" indicator.
   */
  usage(): Promise<WorkspaceUsage> {
    return this.rpc.call<WorkspaceUsage>("usage");
  }

  /**
   * The in-flight (unconfirmed) commit's exactly-once state, or null when none is outstanding
   * (`WorkspaceAdmin.pendingCommit`, ADR 0016 FO-3) — the web mirror of Java's `commitToken()`. A read; surfaces a
   * "recover stuck sync" affordance.
   */
  pendingCommit(): Promise<CommitStatus | null> {
    return this.rpc.call<CommitStatus | null>("pendingCommit");
  }

  /**
   * Clears a **stuck** in-flight commit token, keeping the pending edits (`WorkspaceAdmin.clearStuckCommit`, mirrors
   * Java's `clearCommitToken()`). Returns whether one was cleared. **Hazardous** — the next commit mints a fresh token,
   * so only use it after confirming the original commit did not land; {@link commitWithRebase} is the safe recovery.
   */
  clearStuckCommit(): Promise<boolean> {
    return this.rpc.call<boolean>("clearStuckCommit");
  }
}

/**
 * Wraps a worker-RPC channel ({@link WorkspaceClient}) in the typed {@link WorkspaceFacade}. Pass a
 * {@link WorkspaceContext} (a registry + this project's id) to make {@link WorkspaceFacade.forget} atomic — dropping the
 * workspace and its registry entry together.
 */
export function workspaceFacade(rpc: WorkspaceRpc, context: WorkspaceContext = {}): WorkspaceFacade {
  return new WorkspaceFacade(rpc, context);
}

/**
 * Forgets **every** locally checked-out workspace (`WorkspaceAdmin.forgetAll`, ADR 0016). Because each project runs in
 * its own worker, the caller supplies `forgetWorkspace(projectId)` — how to reach one project's worker and drop it
 * (typically that project's `WorkspaceFacade.forget()`); this walks the {@link WorkspaceRegistry}, forgets each, and
 * sweeps its catalog entry (idempotent even if `forgetWorkspace` already removed it). Returns the ids it forgot. A
 * `forgetWorkspace` that throws aborts the sweep, leaving the remaining entries intact so the caller can retry.
 */
export async function forgetAllWorkspaces(
  registry: WorkspaceRegistry,
  forgetWorkspace: (projectId: string) => Promise<void>,
): Promise<string[]> {
  const entries = await registry.list();
  for (const entry of entries) {
    await forgetWorkspace(entry.projectId);
    await registry.remove(entry.projectId);
  }
  return entries.map((e) => e.projectId);
}

/** A whole-workspace storage report ({@link workspaceUsage}, ADR 0016 `WorkspaceAdmin.usage`). */
export interface StorageReport {
  /** The number of locally checked-out projects. */
  projectCount: number;
  /** The persisted base-snapshot size per project, in bytes. */
  projects: Array<{ projectId: string; snapshotBytes: number }>;
  /** The total base-snapshot bytes across every project. */
  snapshotBytes: number;
  /** The persisted registry blob's size, in bytes. */
  registryBytes: number;
  /** The browser's overall origin storage estimate, when available (`navigator.storage.estimate()`). */
  estimate?: { usage?: number; quota?: number };
}

/** The store slice {@link workspaceUsage} reads — the registry blob, snapshots, and the slot mapping. */
type UsageStore = Pick<WorkspaceStore, "loadRegistry" | "readSnapshot" | "projectSlot">;

/**
 * A main-thread storage report over the whole workspace (ADR 0016 `WorkspaceAdmin.usage`): per-project snapshot bytes
 * (from the `WorkspaceStore`), the registry-blob size, and — when the environment offers it — the origin's overall
 * `navigator.storage.estimate()`. It reads only main-thread-visible state (snapshots + registry); a project's pending
 * bytes live in its worker, available per-project via {@link WorkspaceFacade.usage}. Pass `estimate` to inject the quota
 * probe (defaults to `navigator.storage.estimate()` where present, omitted otherwise).
 */
export async function workspaceUsage(
  registry: WorkspaceRegistry,
  store: UsageStore,
  options: { estimate?: () => Promise<{ usage?: number; quota?: number }> } = {},
): Promise<StorageReport> {
  const entries = await registry.list();
  const projects = await Promise.all(
    entries.map(async (entry) => {
      const snapshot = await store.readSnapshot(store.projectSlot(entry.projectId));
      return { projectId: entry.projectId, snapshotBytes: snapshot?.byteLength ?? 0 };
    }),
  );
  const registryBlob = await store.loadRegistry();
  const report: StorageReport = {
    projectCount: entries.length,
    projects,
    snapshotBytes: projects.reduce((sum, p) => sum + p.snapshotBytes, 0),
    registryBytes: registryBlob?.byteLength ?? 0,
  };
  const estimate = options.estimate ?? ambientStorageEstimate();
  if (estimate) {
    report.estimate = await estimate();
  }
  return report;
}

/** The ambient `navigator.storage.estimate` bound to `navigator.storage`, or null where the Storage API is absent. */
function ambientStorageEstimate(): (() => Promise<{ usage?: number; quota?: number }>) | null {
  const storage = (globalThis as { navigator?: { storage?: { estimate?: () => Promise<StorageEstimate> } } }).navigator
    ?.storage;
  return storage?.estimate ? () => storage.estimate!() : null;
}

/**
 * Factory-resets the local workspace (ADR 0016 `WorkspaceAdmin.reset`): forgets every checked-out project (via
 * {@link forgetAllWorkspaces} — the caller supplies `forgetWorkspace`, how to drop one project's worker state), then
 * wipes the {@link WorkspaceStore} (`store.reset()` — registry blob + any residual snapshots), then runs the optional
 * `clearCaches` hook (e.g. `clearReadCache`). The destructive whole-workspace lever: it drops **uncommitted local
 * edits** along with everything else, so a caller should gate it behind a "has unsynced work?" confirmation. Returns the
 * project ids it forgot.
 */
export async function resetWorkspaces(
  registry: WorkspaceRegistry,
  store: Pick<WorkspaceStore, "reset">,
  forgetWorkspace: (projectId: string) => Promise<void>,
  options: { clearCaches?: () => Promise<void> } = {},
): Promise<string[]> {
  const forgotten = await forgetAllWorkspaces(registry, forgetWorkspace);
  await store.reset();
  if (options.clearCaches) {
    await options.clearCaches();
  }
  return forgotten;
}
