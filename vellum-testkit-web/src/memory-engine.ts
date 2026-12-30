import type { MergeCoreBundle, WorkspaceSession } from "@emf-vellum/client";
import {
  applyAll,
  applyOperation,
  copy,
  isAttributeOperation,
  opKey,
  type AttributeOperation,
  type TestProject,
} from "./model.js";

/**
 * An in-memory stand-in for the transpiled J2CL engine, at the level a UI test needs: it models base state, pending
 * edits and versions faithfully, and reconciles single-valued attribute changes with real last-writer / abort
 * semantics. It **applies** element creates, deletes and single-valued references — enough for a file attachment to
 * show up in the project — but it does not **reconcile** them: it is not the merge algebra, and has no operation
 * normalization, no delete-versus-reference reconciliation and no severity lattice. Only attribute operations
 * contend. The real algebra is proven against the Java goldens by
 * `vellum-engine-mergecore/parity`, in the browser by the engine-soak, browser-storage and multi-process torture tiers; duplicating it here would produce a
 * second implementation to keep in step, which is exactly how a test double starts telling comfortable lies.
 *
 * What this *is* faithful to is everything around the algebra, because there the testkit does not substitute at all:
 * {@link openTestWorkspace} drives the real `WorkspaceHost`, the real stores, the real RPC protocol and the real
 * `WorkspaceFacade` over this engine. The pending log, the snapshot, the commit token, `checkout`-recover — all of
 * that is production code in a testkit workspace.
 *
 * Conflict rule: two operations contend when they touch the same element **and** the same feature. Under
 * `AbortOnHardConflict` a contended update aborts and populates the conflict inbox; under any other policy it
 * reconciles — `PreferIncoming` drops the contended local edits, anything else keeps them.
 */
export class MemoryMergeCoreBundle implements MergeCoreBundle {
  mergeJson(baseJson: string, localJson: string, incomingJson: string, policy: string): string {
    const base = JSON.parse(baseJson) as TestProject;
    const local = JSON.parse(localJson) as unknown[];
    const incoming = JSON.parse(incomingJson) as unknown[];
    const outcome = reconcile(base, local, incoming, policy);
    return JSON.stringify({
      status: outcome.status,
      decisionCount: outcome.decisionCount,
      mergedProject: outcome.project,
      mergedPending: outcome.pending,
    });
  }

  /** The stronger of two severity names, by the lattice's own ordering — `NONE` < `SOFT` < `HARD`. */
  maxSeverity(a: string, b: string): string {
    const rank = (s: string) => (s === "HARD" ? 2 : s === "SOFT" ? 1 : 0);
    return rank(a) >= rank(b) ? a : b;
  }

  openSession(baseJson: string, _projectId: string, baseVersion: string): WorkspaceSession {
    return new MemoryWorkspaceSession(JSON.parse(baseJson) as TestProject, baseVersion);
  }

  /**
   * Refused, loudly, and this is the only honest implementation available.
   *
   * The digest's entire claim is byte-identity with what the Java server computes for the same model — not "a
   * hash", *that* hash. A double could produce a well-formed `sha256:` string agreeing with nothing, and every
   * caller would treat it as comparable, which is worse than a throw by exactly the margin between a wrong answer
   * and no answer. The alternative is a third canonicaliser beside the Java one and its transpile, kept in step by
   * hand — the same trade this class already refuses for the merge algebra, where **duplicating it here would
   * produce a second implementation to keep in step, which is exactly how a test double starts telling comfortable
   * lies.** The digest is the case where that is least survivable, because agreement is the whole product.
   *
   * <p>Safe to refuse because nothing reaches it by accident: `digestJson` has exactly two callers, the facade's
   * `baseDigest()` and `verifyAgainstServer()`, both of which a test asks for deliberately. The ordinary sync loop
   * never digests, so a testkit workspace behaves normally right up to the point where someone asks this double
   * for a number it cannot have.
   *
   * <p>Pass a real bundle through `openTestWorkspace`'s `bundle` option to exercise drift for real.
   */
  digestJson(_projectJson: string): string {
    throw new Error(
      "MemoryMergeCoreBundle cannot compute a state digest. The digest is only meaningful as the same function the "
        + "Java server computes, and a stand-in would return a plausible hash that agrees with nothing -- so this "
        + "refuses rather than answering. Drive drift checks against the transpiled engine (pass `bundle` to "
        + "openTestWorkspace), or against a live server through the browser tiers.",
    );
  }

  /** Refused for the same reason as {@link digestJson}: it is the exact text that digest is taken over. */
  canonicalFormJson(_projectJson: string): string {
    throw new Error(
      "MemoryMergeCoreBundle cannot produce the canonical form. It is the input the state digest is taken over, so "
        + "a stand-in would be a second canonicaliser to keep in step with the Java one -- see digestJson.",
    );
  }

  /**
   * Refused on the same grounds, and the grounds are stated most plainly by the thing it would stand in for:
   * `validateJson` exists so the browser runs *the server's own* `SchemaModelValidator` over the same projection
   * the server enforces, because "a validator written separately in TypeScript would be a second implementation
   * of one set of schema rules". A double that answered would be precisely that second implementation, and the
   * failure mode is the worst available — returning `{"violations":[]}` would report every project conformant
   * and pass tests that exist to catch a non-conformant one.
   *
   * <p>Safe to refuse because nothing reaches it by accident: a `ConformanceValidator` is constructed with a
   * schema, so a testkit workspace that configures none never calls this. Drive conformance against the
   * transpiled engine (pass `bundle` to `openTestWorkspace`, or the `run-parity-conformance` tier).
   */
  validateJson(_projectJson: string, _schemaJson: string): string {
    throw new Error(
      "MemoryMergeCoreBundle cannot judge conformance. The point of validateJson is that it is the server's own "
        + "SchemaModelValidator rather than a second implementation of the schema rules, and a stand-in that "
        + "answered 'no violations' would pass every test written to catch a violation. Drive conformance "
        + "against the transpiled engine (pass `bundle` to openTestWorkspace) or a live server.",
    );
  }
}

/** The outcome of one reconcile, in the shape both the session verbs and {@link MergeCoreBundle.mergeJson} report. */
interface Reconciled {
  status: "MERGED" | "ABORTED";
  decisionCount: number;
  /** The would-be working state. */
  project: TestProject;
  /** The would-be pending (rebased local) operations. */
  pending: unknown[];
  /** Conflict clusters — non-empty only when contended operations were found. */
  conflicts: Array<{ local: unknown[]; incoming: unknown[] }>;
}

/** Pure reconcile: no state is touched, so `applyIncoming`, `previewIncoming` and `resolve` all share one rule. */
function reconcile(base: TestProject, local: readonly unknown[], incoming: readonly unknown[], policy: string): Reconciled {
  const contendedKeys = new Set<string>();
  const incomingKeys = new Set(incoming.filter(isAttributeOperation).map(opKey));
  for (const op of local) {
    if (isAttributeOperation(op) && incomingKeys.has(opKey(op))) contendedKeys.add(opKey(op));
  }
  const contendedLocal = local.filter((op) => isAttributeOperation(op) && contendedKeys.has(opKey(op)));
  const contendedIncoming = incoming.filter((op) => isAttributeOperation(op) && contendedKeys.has(opKey(op)));
  const conflicts = contendedKeys.size > 0 ? [{ local: copy(contendedLocal), incoming: copy(contendedIncoming) }] : [];

  const merged = applyAll(base, incoming); // the incoming span lands on the base first
  if (contendedKeys.size > 0 && policy === "AbortOnHardConflict") {
    return { status: "ABORTED", decisionCount: incoming.length, project: applyAll(base, local), pending: copy([...local]), conflicts };
  }
  const kept =
    policy === "PreferIncoming"
      ? local.filter((op) => !(isAttributeOperation(op) && contendedKeys.has(opKey(op))))
      : [...local];
  const rebased = kept.map((op) => rebaseOnto(merged, op));
  return { status: "MERGED", decisionCount: incoming.length, project: applyAll(merged, rebased), pending: rebased, conflicts };
}

/**
 * Re-anchors a local operation on the merged state, so its `oldValue` describes what it will actually be applied to.
 * The real engine calls this normalization, and it matters for more than tidiness: a change package whose `oldValue`
 * disagrees with the committed state is rejected server-side, so a rebase that skipped it would produce edits that
 * pass every local assertion and then fail at the commit.
 */
function rebaseOnto(state: TestProject, op: unknown): unknown {
  if (!isAttributeOperation(op)) return op;
  const current = state.elements.find((e) => e.id === op.element)?.attributes[op.feature];
  return { ...copy(op), oldValue: current ? copy(current) : copy(op.oldValue) } satisfies AttributeOperation;
}

/** What leads from one state to another, in the operations this double applies. */
function changesBetween(from: TestProject, to: TestProject): unknown[] {
  const before = new Map(from.elements.map((e) => [e.id, e] as const));
  const after = new Set(to.elements.map((e) => e.id));
  const ops: unknown[] = [];
  const created = to.elements.filter((e) => !before.has(e.id));
  if (created.length > 0) ops.push({ op: "createDelete", isDelete: false, elements: copy(created) });
  for (const element of to.elements) {
    const old = before.get(element.id);
    if (!old) continue;
    for (const [feature, newValue] of Object.entries(element.attributes)) {
      if (JSON.stringify(newValue) === JSON.stringify(old.attributes[feature])) continue;
      ops.push({ op: "attribute", element: element.id, feature, oldValue: copy(old.attributes[feature] ?? null), newValue: copy(newValue) });
    }
    for (const [feature, targets] of Object.entries(element.references ?? {})) {
      const held = old.references?.[feature] ?? [];
      if (targets.length > 1 || held.length > 1 || targets[0] === held[0]) continue;
      ops.push({ op: "singleRef", element: element.id, feature, oldValue: held[0] ?? null, newValue: targets[0] ?? null });
    }
  }
  const deleted = from.elements.filter((e) => !after.has(e.id));
  if (deleted.length > 0) ops.push({ op: "createDelete", isDelete: true, elements: copy(deleted) });
  return ops;
}

/** One open workspace: base state at a version, plus the uncommitted operations recorded on top of it. */
export class MemoryWorkspaceSession implements WorkspaceSession {
  private ops: unknown[] = [];
  /** The incoming span from a reconcile that aborted, remembered so {@link resolve} can re-merge it. */
  private aborted: { incoming: unknown[]; head: string } | null = null;

  constructor(
    private base: TestProject,
    private version: string,
  ) {}

  recordAll(opsJson: string): void {
    this.ops.push(...(JSON.parse(opsJson) as unknown[]));
  }

  applyIncoming(incomingJson: string, policy: string, headVersion: string): string {
    const incoming = JSON.parse(incomingJson) as unknown[];
    const outcome = reconcile(this.base, this.ops, incoming, policy);
    if (outcome.status === "ABORTED") {
      this.aborted = { incoming, head: headVersion };
      return this.report(outcome);
    }
    this.base = applyAll(this.base, incoming);
    this.ops = outcome.pending;
    this.version = headVersion;
    this.aborted = null;
    return this.report(outcome);
  }

  previewIncoming(incomingJson: string, policy: string): string {
    const outcome = reconcile(this.base, this.ops, JSON.parse(incomingJson) as unknown[], policy);
    return JSON.stringify({
      status: outcome.status,
      decisionCount: outcome.decisionCount,
      conflicts: outcome.conflicts,
      mergedProject: outcome.project,
      mergedPending: outcome.pending,
    });
  }

  conflicts(): string {
    if (!this.aborted) return "[]";
    const outcome = reconcile(this.base, this.ops, this.aborted.incoming, "AbortOnHardConflict");
    return JSON.stringify(outcome.conflicts);
  }

  resolve(policy: string): string {
    if (!this.aborted) {
      return JSON.stringify({ status: "UP_TO_DATE", decisionCount: 0, mergedProject: this.working(), mergedPending: this.ops });
    }
    const { incoming, head } = this.aborted;
    return this.applyIncoming(JSON.stringify(incoming), policy, head);
  }

  project(): string {
    return JSON.stringify(this.working());
  }

  pending(): string {
    return JSON.stringify(this.ops);
  }

  baseProject(): string {
    return JSON.stringify(this.base);
  }

  baseVersion(): string {
    return this.version;
  }

  hasPending(): boolean {
    return this.ops.length > 0;
  }

  changePackageJson(author: string, message: string): string {
    return JSON.stringify({ operations: copy(this.ops), logMessage: { author, timestamp: null, message } });
  }

  markCommitted(newVersion: string): void {
    this.base = this.working();
    this.ops = [];
    this.version = newVersion;
  }

  /**
   * Moves the base by `opsJson` to `newVersion` with nothing pending — how the host rebuilds the base on a reopen
   * from its checkpoint and the journal of syncs since. Having it is what makes a testkit workspace save a sync the
   * way a real one does, as one small journal entry, rather than fall back to rewriting the whole base.
   */
  advanceBase(opsJson: string, newVersion: string): void {
    if (this.ops.length > 0) throw new Error("advanceBase with pending edits");
    this.base = applyAll(this.base, JSON.parse(opsJson) as unknown[]);
    this.version = newVersion;
  }

  revert(): void {
    this.ops = [];
    this.aborted = null;
  }

  /**
   * The branch merge at this double's level: attribute changes contend, and everything else the other branch did is
   * brought in as it is. Local is this branch and incoming the other, as in the real engine.
   */
  mergeBranch(requestJson: string, policy: string, keepingTheirsJson: string | null, dryRun: boolean): string {
    const request = JSON.parse(requestJson) as {
      state: TestProject; theirs: unknown[] | null; ours: unknown[] | null; met: TestProject | null;
    };
    const theirs = request.theirs ?? changesBetween(request.met!, request.state);
    const ours = request.ours === null ? changesBetween(request.met!, this.working()) : [...request.ours, ...this.ops];
    const contended = (a: readonly unknown[], b: readonly unknown[]) => {
      const keys = new Set(b.filter(isAttributeOperation).map(opKey));
      return a.filter(isAttributeOperation).filter((op) => keys.has(opKey(op)));
    };
    const conflicts = contended(ours, theirs).length === 0 ? [] : [{ local: contended(ours, theirs), incoming: contended(theirs, ours) }];
    const theirIds = keepingTheirsJson === null ? null : new Set(JSON.parse(keepingTheirsJson) as string[]);
    if (conflicts.length > 0 && theirIds === null && policy === "AbortOnHardConflict") {
      return JSON.stringify({ status: "ABORTED", decisionCount: 1, conflicts, mergedPending: [] });
    }
    const declined = new Set(
      contended(theirs, ours)
        .filter((op) => (theirIds === null ? policy !== "PreferIncoming" : !theirIds.has(op.element)))
        .map(opKey),
    );
    const state = this.working();
    const brought = theirs
      .filter((op) => !(isAttributeOperation(op) && declined.has(opKey(op))))
      .map((op) => rebaseOnto(state, op));
    if (!dryRun) {
      this.ops.push(...brought);
      this.aborted = null;
    }
    return JSON.stringify({ status: "MERGED", decisionCount: conflicts.length, conflicts: [], mergedPending: brought });
  }

  /** Base plus pending — what the app sees. */
  private working(): TestProject {
    const state = copy(this.base);
    for (const op of this.ops) applyOperation(state, op);
    return state;
  }

  private report(outcome: Reconciled): string {
    return JSON.stringify({
      status: outcome.status,
      decisionCount: outcome.decisionCount,
      mergedProject: outcome.project,
      mergedPending: outcome.pending,
    });
  }
}
