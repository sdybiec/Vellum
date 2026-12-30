/**
 * Branches — the browser's view of a project's named lines of versions (spec §4.3, §6.2).
 *
 * <h2>The default branch is interop, not a preference</h2>
 *
 * {@link DEFAULT_BRANCH} must equal Java's `Branch.DEFAULT`. A freshly shared project lands on it, and every
 * read that takes a branch (`checkout`, `head`, `history`, `changes`) resolves against it when the caller does
 * not name one. Disagreeing with the server here does not produce a type error or a clear failure — it produces
 * a 404 on every read of a project that plainly exists, and, on the version-event stream, a filter that silently
 * matches nothing so auto-update never fires. Both were live in this client: the read gateways were aligned to
 * `"trunk"` when the SPA exercise hit the 404, and four other sites kept a `"main"` default that nothing
 * exercised, because every harness passes a branch explicitly.
 *
 * So there is exactly one constant, and everything that needs a default branch imports it.
 */

/** The branch a shared project starts on — Java's `Branch.DEFAULT`. */
export const DEFAULT_BRANCH = "trunk";

/** A branch as the server reports it: its name and the version its head points at. */
export interface BranchInfo {
  name: string;
  /** The head version id, when the server reported one. */
  head?: string;
}

/**
 * Rejects a branch name the server would refuse or that would corrupt a URL — checked here so the failure names
 * the input rather than arriving as a 400 from two layers away. Names travel as a query parameter and as a map key
 * in the version store, so whitespace and the path/query delimiters are out.
 */
export function isValidBranchName(name: unknown): name is string {
  return typeof name === "string" && name.length > 0 && name.length <= 255 && !/[\s/?#&=]/.test(name);
}

/**
 * The storage slot for one branch of a project — the canonical way to keep two branches of the same project open
 * locally without them clobbering each other.
 *
 * A `WorkspaceStore`'s default slot is the project id, because for a long time a workspace was always on one branch.
 * The moment two are open at once that default is a silent data-loss bug: both write the same snapshot, and the
 * loser's uncommitted work is simply gone. Passing this as `WorkspaceHostDeps.slot` is what separates them.
 *
 * The default branch keeps the bare project id, so a single-branch app's storage is byte-identical to what it was
 * before this existed — no migration, and no re-checkout for anyone who never branches.
 */
export function branchSlot(projectId: string, branch: string): string {
  return branch === DEFAULT_BRANCH ? projectId : `${projectId}@${branch}`;
}

/** What {@link mergeBase} and {@link lastMeeting} read of a version, as `GET /history` reports it. */
export interface VersionLink {
  id: string;
  /** The version it was committed on. */
  previous?: string;
  /** The version of another branch it merged: its second parent. */
  mergedFrom?: string;
  /** The metamodel it was stored under, when the server says. */
  metamodel?: string;
}

/**
 * The **fork point** of two branches: the most recent version on both of their first-parent chains.
 *
 * The server's `history` walks a branch head back to the project root, so two branches' histories share a prefix
 * ending at the version they diverged from. Returning the newest shared version — rather than, say, the root —
 * is what makes a merge carry only the work done *since* the fork; merging from the root would re-apply the
 * branch's entire history over the target and turn every long-settled edit into a fresh conflict.
 *
 * `theirs` is walked newest-first, so the result is guaranteed to lie on **their** chain — which is what
 * `getChanges(base, theirHead)` requires, since it walks back from `theirHead` through `previous`.
 *
 * Returns null when the two share no ancestor at all, which should be impossible within one project and is
 * therefore reported rather than papered over.
 *
 * It does not know of merges: after one, {@link lastMeeting} finds the version the branches met in.
 */
export function mergeBase(ours: readonly VersionLink[], theirs: readonly VersionLink[]): string | null {
  const oursById = new Set(ours.map((v) => v.id));
  for (let i = theirs.length - 1; i >= 0; i -= 1) {
    const candidate = theirs[i]!;
    if (oursById.has(candidate.id)) return candidate.id;
  }
  return null;
}

/** Versions by id, from the histories of any number of branches. */
export type VersionGraph = ReadonlyMap<string, VersionLink>;

/** The graph {@link lastMeeting} walks, from the histories of the branches concerned. */
export function versionGraph(...histories: ReadonlyArray<readonly VersionLink[]>): VersionGraph {
  return new Map(histories.flat().map((v) => [v.id, v] as const));
}

/**
 * Whether a version in `graph` merged one that is not: its ancestors are in the history of a branch not added yet, and
 * {@link lastMeeting} needs them.
 */
export function isMissingVersions(graph: VersionGraph): boolean {
  for (const version of graph.values()) {
    if (version.mergedFrom !== undefined && !graph.has(version.mergedFrom)) return true;
  }
  return false;
}

/**
 * Where two branches last met: the newest version both hold all of, counting what each has merged — Java's `MergeBase`,
 * held to the same cases. A merge of one into the other starts from it, so it brings in only what is newer than the
 * last merge between them, whichever way that went. The fork point would bring the earlier changes in again, as
 * conflicts with themselves.
 *
 * Two branches that each merged the other can have met in two versions, neither of which holds the other. One on
 * `theirs`' own chain is then chosen; what was settled in the other may be asked about again.
 *
 * @param ours   the versions one side holds: its base, and a version merged but not committed yet
 * @param theirs the other branch's head
 */
export function lastMeeting(graph: VersionGraph, ours: readonly string[], theirs: string): string | null {
  const held = new Set<string>();
  for (const version of ours) for (const id of ancestors(graph, version)) held.add(id);
  const shared = [...ancestors(graph, theirs)].filter((id) => held.has(id));
  const newest = new Set(shared);
  for (const id of shared) {
    if (!newest.has(id)) continue;
    for (const older of ancestors(graph, id)) if (older !== id) newest.delete(older);
  }
  for (const id of chain(graph, theirs)) if (newest.has(id)) return id;
  return [...newest][0] ?? null;
}

/** `head` and what it was committed on, newest first. */
export function chain(graph: VersionGraph, head: string): string[] {
  const out: string[] = [];
  for (let at = graph.get(head); at !== undefined; at = at.previous === undefined ? undefined : graph.get(at.previous)) {
    out.push(at.id);
  }
  return out;
}

/** `version` and everything it was made from, by commit or by merge, nearest first. */
export function ancestors(graph: VersionGraph, version: string): Set<string> {
  const found = new Set<string>();
  const queue = [version];
  for (let i = 0; i < queue.length; i += 1) {
    const at = graph.get(queue[i]!);
    if (at === undefined || found.has(at.id)) continue;
    found.add(at.id);
    if (at.previous !== undefined) queue.push(at.previous);
    if (at.mergedFrom !== undefined) queue.push(at.mergedFrom);
  }
  return found;
}
