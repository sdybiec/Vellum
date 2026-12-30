import { useCallback, useEffect, useRef, useState } from "react";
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

export interface UseWorkspaceResult<P = unknown> {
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
  /**
   * Re-reads the working state from the engine. It does **not** pull a remote commit: for auto-update from a
   * version event, call {@link UseWorkspaceResult.update}.
   */
  refresh: () => Promise<void>;
}

/**
 * Binds a {@link WorkspaceFacade} — the offline engine's per-project editing surface, running in a Web Worker (ADR 0015
 * phase 4) — to React state. It exposes the working state (`project` / `pending` / `hasPending` / `baseVersion`)
 * reactively and the SDK edit verbs (`edit` / `update` / `commit` / `commitWithRebase` / `sync` / `resolve` /
 * `mergeFrom` / `mergeBranch` / `revert` / `checkoutVersion` / `forget`), each of which runs the facade call and then re-reads the working state so the component re-renders. This is the offline-editing counterpart
 * to the online {@link useProjects} / {@link useVersionEvents} hooks.
 *
 * Pass `null` (e.g. before the workspace is opened) to hold an empty, inert binding. The hook does **not** open the
 * workspace — the app calls `facade.open()` / `facade.checkout()` — but it refreshes once the facade becomes non-null.
 * For **auto-update**, call `update` from a version-event handler: it pulls and merges the remote commit, then
 * refreshes. `refresh` alone only re-reads the engine, which a remote commit has not moved; that advice used to be
 * written here as "refresh (or update)", and all three example apps followed it and never showed a remote commit in
 * their editor.
 *
 * <p>`forget` resets the display instead of refreshing it. It was left off the bindings at first, because a refresh after
 * it fails (the workspace is gone), and calling it on the facade left every binding showing the deleted workspace,
 * with a refresh unable to change that. A read that started before the forget and lands after it is discarded, so it
 * cannot repaint what was deleted.
 *
 * <p>A verb that **fails** is refreshed too. `sync` and `commitWithRebase` can merge the server's changes into the workspace and
 * then reject (the commit after the merge hits a newer head, or the network drops), and refreshing only on success left the
 * display on the pre-merge state while the engine had moved.
 * Reads that resolve after the component unmounts (or after the facade changes) are ignored.
 */
export function useWorkspace<P = unknown>(facade: WorkspaceFacade | null): UseWorkspaceResult<P> {
  const [project, setProject] = useState<P | null>(null);
  const [pending, setPending] = useState<unknown[]>([]);
  const [hasPending, setHasPending] = useState(false);
  const [baseVersion, setBaseVersion] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  // Bumped on unmount and on every facade change so a read that resolves late (for the previous facade) is discarded.
  const generation = useRef(0);

  const refresh = useCallback(async () => {
    if (!facade) return;
    const gen = generation.current;
    // Reads never take the write lock, so fetching them together is safe and cheaper than serially.
    const [proj, pend, has, base] = await Promise.all([
      facade.project<P>(),
      facade.pending(),
      facade.hasPending(),
      facade.baseVersion(),
    ]);
    if (gen !== generation.current) return; // a newer facade / an unmount superseded this read
    setProject(proj);
    setPending(pend);
    setHasPending(has);
    setBaseVersion(base);
  }, [facade]);

  // Runs a mutating verb: mark busy, await it, refresh the reads, surface any error — always returning the outcome.
  const run = useCallback(
    async <T>(op: () => Promise<T>): Promise<T> => {
      const gen = generation.current;
      setBusy(true);
      setError(null);
      try {
        const out = await op();
        await refresh();
        return out;
      } catch (err) {
        if (gen === generation.current) setError(err);
        // The verb may have changed the workspace before it failed (a merge, then a rejected commit): re-read so the
        // display matches the engine. A failed re-read must not replace the verb's own error.
        await refresh().catch(() => undefined);
        throw err;
      } finally {
        if (gen === generation.current) setBusy(false);
      }
    },
    [refresh],
  );

  const edit = useCallback((ops: unknown[]) => run(() => facade!.edit(ops)), [run, facade]);
  const update = useCallback(
    (policy?: string, options?: UpdateOptions) => run(() => facade!.update(policy, options)),
    [run, facade],
  );
  const commit = useCallback((message: string) => run(() => facade!.commit(message)), [run, facade]);
  const commitWithRebase = useCallback(
    (message: string, policy?: string) => run(() => facade!.commitWithRebase(message, policy)),
    [run, facade],
  );
  const sync = useCallback((message: string, policy?: string) => run(() => facade!.sync(message, policy)), [run, facade]);
  const resolve = useCallback(
    (policy?: string, options?: UpdateOptions) => run(() => facade!.resolve(policy, options)),
    [run, facade],
  );
  const mergeBranch = useCallback(
    (branch: string, options?: BranchMergeOptions) => run(() => facade!.mergeBranch(branch, options)),
    [facade, run],
  );
  const mergeFrom = useCallback(
    (branch: string, policy?: string, message?: string) => run(() => facade!.mergeFrom(branch, policy, message)),
    [run, facade],
  );
  const revert = useCallback(() => run(() => facade!.revert()), [run, facade]);
  const checkoutVersion = useCallback((version: string) => run(() => facade!.checkoutVersion(version)), [run, facade]);
  const forget = useCallback(async (): Promise<void> => {
    let gen = generation.current;
    setBusy(true);
    setError(null);
    try {
      await facade!.forget();
      // Discard any read still in flight from before the forget: landing now, it would repaint the deleted workspace.
      generation.current += 1;
      gen = generation.current;
      setProject(null);
      setPending([]);
      setHasPending(false);
      setBaseVersion(null);
    } catch (err) {
      if (gen === generation.current) setError(err);
      await refresh().catch(() => undefined); // the forget may have got part-way; show what is actually there
      throw err;
    } finally {
      if (gen === generation.current) setBusy(false);
    }
  }, [facade, refresh]);

  useEffect(() => {
    generation.current += 1;
    // Reset to the inert state for the new (or null) facade, then load its working state.
    setProject(null);
    setPending([]);
    setHasPending(false);
    setBaseVersion(null);
    setError(null);
    if (facade) void refresh();
    return () => {
      generation.current += 1; // discard any in-flight read on unmount
    };
  }, [facade, refresh]);

  return {
    project, pending, hasPending, baseVersion, busy, error,
    edit, update, commit, commitWithRebase, sync, resolve, mergeFrom, mergeBranch, revert, checkoutVersion, forget, refresh,
  };
}
