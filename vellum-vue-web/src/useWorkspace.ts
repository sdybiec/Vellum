import { ref, toValue, watch, type MaybeRefOrGetter, type Ref } from "vue";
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

/** The reactive result of {@link useWorkspace}. */
export interface UseWorkspace<P = unknown> {
  /** The working project (base snapshot + pending applied), or null before the first read / when no facade is given. */
  project: Ref<P | null>;
  /** The uncommitted local operations. */
  pending: Ref<unknown[]>;
  /** Whether the workspace has uncommitted local edits. */
  hasPending: Ref<boolean>;
  /** The base version the workspace is anchored at, or null before the first read. */
  baseVersion: Ref<string | null>;
  /** True while a mutation or refresh is in flight. */
  busy: Ref<boolean>;
  /** The error from the last failed verb, or null. */
  error: Ref<unknown>;
  /** Records local edits into the pending log, then refreshes the reactive reads. */
  edit: (ops: unknown[]) => Promise<void>;
  /** Pulls + reconciles the server's changes, then refreshes. */
  update: (policy?: string, options?: UpdateOptions) => Promise<UpdateOutcome>;
  /** Sends the pending edits to the server, then refreshes. */
  commit: (message: string) => Promise<CommitOutcome>;
  /** Commit-first optimistic push (rebases on a stale base), then refreshes — the exactly-once-safe way to push. */
  commitWithRebase: (message: string, policy?: string) => Promise<CommitRebaseOutcome>;
  /** Update-then-commit, then refreshes. */
  sync: (message: string, policy?: string) => Promise<SyncOutcome>;
  /** Resolves the conflicts an aborted update left by re-merging under `policy`, then refreshes. */
  resolve: (policy?: string, options?: UpdateOptions) => Promise<UpdateOutcome>;
  /** Merges another branch into this one as a merge commit and pulls it into the workspace, then refreshes. */
  mergeFrom: (branch: string, policy?: string, message?: string) => Promise<MergeBranchOutcome>;
  /** Merges another branch and commits nothing: its changes are pending, to be looked at first. Then refreshes. */
  mergeBranch: (branch: string, options?: BranchMergeOptions) => Promise<PendingMergeOutcome>;
  /** Discards the uncommitted local edits, keeping the checkout at its base version, then refreshes. */
  revert: () => Promise<void>;
  /** Opens the local workspace at a past `version` (refused if one already exists here), then refreshes. */
  checkoutVersion: (version: string) => Promise<{ version: string }>;
  /**
   * Deletes the local workspace (pending log and snapshot) and resets the display to empty: no project, nothing
   * pending, no base version. Unlike every other verb it does not refresh afterwards, because there is nothing left to
   * read. A later `checkout`/`checkoutVersion` opens a workspace again. On failure the display is re-read and kept.
   */
  forget: () => Promise<void>;
  /** Re-reads the working state from the engine. It does **not** pull a remote commit: for auto-update, call `update`. */
  refresh: () => Promise<void>;
}

/**
 * Binds a {@link WorkspaceFacade} — the offline engine's per-project editing surface, running in a Web Worker (ADR 0015
 * phase 4) — to Vue refs. It exposes the working state (`project` / `pending` / `hasPending` / `baseVersion`) reactively
 * and the SDK edit verbs (`edit` / `update` / `commit` / `commitWithRebase` / `sync` / `resolve` / `mergeFrom` / `mergeBranch` /
 * `revert` / `checkoutVersion` / `forget`), each of which runs the facade call and then re-reads the working state so the refs update. The Vue-composable counterpart of `@emf-vellum/react`'s
 * `useWorkspace` / `@emf-vellum/svelte`'s `workspaceStore`, and the offline-editing sibling of {@link useProjects} /
 * {@link usePresence}.
 *
 * `facade` is reactive: pass a ref/getter and the refs reset and reload when it changes (e.g. null → an opened facade),
 * and reads are discarded when the composable's scope is disposed. It does **not** open the workspace (the app calls
 * `facade.open()` / `facade.checkout()`); a null facade holds an inert binding and its verbs reject.
 *
 * <p>For **auto-update**, call `update` from a {@link useVersionEvents} handler: it pulls and merges the remote commit,
 * then refreshes. `refresh` alone only re-reads the engine, which a remote commit has not moved; that advice used to be
 * written here as "refresh (or update)", and all three example apps followed it and never showed a remote commit in
 * their editor.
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
export function useWorkspace<P = unknown>(facade: MaybeRefOrGetter<WorkspaceFacade | null>): UseWorkspace<P> {
  const project = ref<P | null>(null) as Ref<P | null>;
  const pending = ref<unknown[]>([]);
  const hasPending = ref(false);
  const baseVersion = ref<string | null>(null);
  const busy = ref(false);
  const error = ref<unknown>(null);
  // Bumped on every facade change and on scope disposal so a read that resolves late (for the previous facade) is dropped.
  let generation = 0;

  async function refresh(): Promise<void> {
    const f = toValue(facade);
    if (!f) return;
    const gen = generation;
    // Reads never take the write lock, so fetching them together is safe and cheaper than serially.
    const [proj, pend, has, base] = await Promise.all([f.project<P>(), f.pending(), f.hasPending(), f.baseVersion()]);
    if (gen !== generation) return; // a newer facade / a disposal superseded this read
    project.value = proj;
    pending.value = pend;
    hasPending.value = has;
    baseVersion.value = base;
  }

  // Runs a mutating verb: mark busy, await it, refresh the reads, surface any error — always returning the outcome.
  async function run<T>(op: (f: WorkspaceFacade) => Promise<T>): Promise<T> {
    const f = toValue(facade);
    if (!f) throw new Error("useWorkspace: no workspace — pass an opened WorkspaceFacade");
    const gen = generation;
    busy.value = true;
    error.value = null;
    try {
      const out = await op(f);
      await refresh();
      return out;
    } catch (err) {
      if (gen === generation) error.value = err;
      // The verb may have changed the workspace before it failed (a merge, then a rejected commit): re-read so the
      // display matches the engine. A failed re-read must not replace the verb's own error.
      await refresh().catch(() => undefined);
      throw err;
    } finally {
      if (gen === generation) busy.value = false;
    }
  }

  async function forget(): Promise<void> {
    const f = toValue(facade);
    if (!f) throw new Error("useWorkspace: no workspace — pass an opened WorkspaceFacade");
    let gen = generation;
    busy.value = true;
    error.value = null;
    try {
      await f.forget();
      generation += 1; // discard any read still in flight from before the forget
      gen = generation;
      project.value = null;
      pending.value = [];
      hasPending.value = false;
      baseVersion.value = null;
    } catch (err) {
      if (gen === generation) error.value = err;
      await refresh().catch(() => undefined); // the forget may have got part-way; show what is actually there
      throw err;
    } finally {
      if (gen === generation) busy.value = false;
    }
  }

  watch(
    () => toValue(facade),
    (f, _old, onCleanup) => {
      generation += 1;
      // Reset to the inert state for the new (or null) facade, then load its working state.
      project.value = null;
      pending.value = [];
      hasPending.value = false;
      baseVersion.value = null;
      error.value = null;
      if (f) void refresh();
      onCleanup(() => {
        generation += 1; // discard any in-flight read on facade change / scope disposal
      });
    },
    { immediate: true },
  );

  return {
    project,
    pending,
    hasPending,
    baseVersion,
    busy,
    error,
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
