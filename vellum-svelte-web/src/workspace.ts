import { writable, type Readable } from "svelte/store";
import type {
  WorkspaceFacade,
  CommitOutcome,
  CommitRebaseOutcome,
  UpdateOutcome,
  UpdateOptions,
  SyncOutcome,
  MergeBranchOutcome,
  BranchMergeOptions,
  PendingMergeOutcome,
} from "@emf-vellum/client";

/** The reactive value of a {@link workspaceStore}. */
export interface WorkspaceState<P = unknown> {
  /** The working project (base snapshot + pending applied), or null before the first read / when no facade is given. */
  project: P | null;
  /** The uncommitted local operations. */
  pending: unknown[];
  /** Whether the workspace has uncommitted local edits. */
  hasPending: boolean;
  /** The base version the workspace is anchored at, or null before the first read. */
  baseVersion: string | null;
  /** True while a mutation or refresh is in flight. */
  busy: boolean;
  /** The error from the last failed verb, or null. */
  error: unknown;
}

/** A {@link workspaceStore} — a readable {@link WorkspaceState} plus the offline SDK edit verbs. */
export interface WorkspaceStore<P = unknown> extends Readable<WorkspaceState<P>> {
  /** Records local edits into the pending log, then refreshes the reactive reads. */
  edit(ops: unknown[]): Promise<void>;
  /** Pulls + reconciles the server's changes, then refreshes. */
  update(policy?: string, options?: UpdateOptions): Promise<UpdateOutcome>;
  /** Sends the pending edits to the server, then refreshes. */
  commit(message: string): Promise<CommitOutcome>;
  /** Commit-first optimistic push (rebases on a stale base), then refreshes — the exactly-once-safe way to push. */
  commitWithRebase(message: string, policy?: string): Promise<CommitRebaseOutcome>;
  /** Update-then-commit, then refreshes. */
  sync(message: string, policy?: string): Promise<SyncOutcome>;
  /** Resolves the conflicts an aborted update left by re-merging under `policy`, then refreshes. */
  resolve(policy?: string, options?: UpdateOptions): Promise<UpdateOutcome>;
  /** Merges another branch into this one as a merge commit and pulls it into the workspace, then refreshes. */
  mergeFrom(branch: string, policy?: string, message?: string): Promise<MergeBranchOutcome>;
  /** Merges another branch and commits nothing: its changes are pending, to be looked at first. Then refreshes. */
  mergeBranch(branch: string, options?: BranchMergeOptions): Promise<PendingMergeOutcome>;
  /** Discards the uncommitted local edits, keeping the checkout at its base version, then refreshes. */
  revert(): Promise<void>;
  /** Opens the local workspace at a past `version` (refused if one already exists here), then refreshes. */
  checkoutVersion(version: string): Promise<{ version: string }>;
  /**
   * Deletes the local workspace (pending log and snapshot) and resets the display to empty: no project, nothing
   * pending, no base version. Unlike every other verb it does not refresh afterwards, because there is nothing left to
   * read. A later `checkout`/`checkoutVersion` opens a workspace again. On failure the display is re-read and kept.
   */
  forget(): Promise<void>;
  /** Re-reads the working state from the engine. It does **not** pull a remote commit: for auto-update, call `update`. */
  refresh(): Promise<void>;
}

const INERT: WorkspaceState = { project: null, pending: [], hasPending: false, baseVersion: null, busy: false, error: null };

/**
 * A Svelte store binding of a {@link WorkspaceFacade} — the offline engine's per-project editing surface, running in a
 * Web Worker (ADR 0015 phase 4). It exposes the working state (`project` / `pending` / `hasPending` / `baseVersion`)
 * reactively and the SDK edit verbs (`edit` / `update` / `commit` / `commitWithRebase` / `sync` / `resolve` /
 * `mergeFrom` / `mergeBranch` / `revert` / `checkoutVersion` / `forget`), each of which runs the facade call and then re-reads the working state so subscribers update. The Svelte-store counterpart of `@emf-vellum/react`'s
 * `useWorkspace`, and the offline-editing sibling of {@link projectsStore} / {@link presenceStore}.
 *
 * It reads the working state when the first subscriber attaches and stops tracking when the last leaves — so an unused
 * store makes no request, and a read that resolves after everyone has unsubscribed is ignored. The store does **not**
 * open the workspace (the app calls `facade.open()` / `facade.checkout()`); pass `null` for an inert store before then,
 * in which case the verbs reject.
 *
 * <p>For **auto-update**, call `update` from a {@link versionEventsStore} subscription: it pulls and merges the remote
 * commit, then refreshes. `refresh` alone only re-reads the engine, which a remote commit has not moved; that advice
 * used to be written here as "refresh (or update)", and all three example apps followed it and never showed a remote
 * commit in their editor.
 *
 * <p>`forget` resets the display instead of refreshing it. It was left off the bindings at first, because a refresh after
 * it fails (the workspace is gone), and calling it on the facade left every binding showing the deleted workspace,
 * with a refresh unable to change that. A read that started before the forget and lands after it is discarded, so it
 * cannot repaint what was deleted.
 *
 * <p>A verb that **fails** is refreshed too. `sync` and `commitWithRebase` can merge the server's changes into the
 * workspace and then reject (the commit after the merge hits a newer head, or the network drops), and refreshing only
 * on success left the display on the pre-merge state while the engine had moved.
 */
export function workspaceStore<P = unknown>(facade: WorkspaceFacade | null): WorkspaceStore<P> {
  let active = false;
  // Bumped by forget, so a read that started before it and resolves after it is discarded.
  let generation = 0;
  const { subscribe, update: setState } = writable<WorkspaceState<P>>({ ...(INERT as WorkspaceState<P>) }, () => {
    active = true;
    if (facade) void refresh();
    return () => {
      active = false;
    };
  });

  async function refresh(): Promise<void> {
    if (!facade) return;
    const gen = generation;
    // Reads never take the write lock, so fetching them together is safe and cheaper than serially.
    const [project, pending, hasPending, baseVersion] = await Promise.all([
      facade.project<P>(),
      facade.pending(),
      facade.hasPending(),
      facade.baseVersion(),
    ]);
    if (active && gen === generation) setState((s) => ({ ...s, project, pending, hasPending, baseVersion }));
  }

  async function forget(): Promise<void> {
    const f = require();
    if (active) setState((s) => ({ ...s, busy: true, error: null }));
    try {
      await f.forget();
      generation += 1; // discard any read still in flight from before the forget
      // Applied whether or not anyone is subscribed: a store re-read on the next subscribe would only fail now.
      setState((s) => ({ ...s, project: null, pending: [], hasPending: false, baseVersion: null }));
    } catch (error) {
      if (active) setState((s) => ({ ...s, error }));
      await refresh().catch(() => undefined); // the forget may have got part-way; show what is actually there
      throw error;
    } finally {
      if (active) setState((s) => ({ ...s, busy: false }));
    }
  }

  function require(): WorkspaceFacade {
    if (!facade) throw new Error("workspaceStore: no workspace — pass an opened WorkspaceFacade");
    return facade;
  }

  // Runs a mutating verb: mark busy, await it, refresh the reads, surface any error — always returning the outcome.
  async function run<T>(op: (f: WorkspaceFacade) => Promise<T>): Promise<T> {
    const f = require();
    if (active) setState((s) => ({ ...s, busy: true, error: null }));
    try {
      const out = await op(f);
      await refresh();
      return out;
    } catch (error) {
      if (active) setState((s) => ({ ...s, error }));
      // The verb may have changed the workspace before it failed (a merge, then a rejected commit): re-read so the
      // display matches the engine. A failed re-read must not replace the verb's own error.
      await refresh().catch(() => undefined);
      throw error;
    } finally {
      if (active) setState((s) => ({ ...s, busy: false }));
    }
  }

  return {
    subscribe,
    refresh,
    edit: (ops) => run((f) => f.edit(ops)),
    update: (policy, options) => run((f) => f.update(policy, options)),
    commit: (message) => run((f) => f.commit(message)),
    commitWithRebase: (message, policy) => run((f) => f.commitWithRebase(message, policy)),
    sync: (message, policy) => run((f) => f.sync(message, policy)),
    resolve: (policy, options) => run((f) => f.resolve(policy, options)),
    mergeFrom: (branch, policy, message) => run((f) => f.mergeFrom(branch, policy, message)),
    mergeBranch: (branch, options) => run((f) => f.mergeBranch(branch, options)),
    revert: () => run((f) => f.revert()),
    checkoutVersion: (version) => run((f) => f.checkoutVersion(version)),
    forget,
  };
}
