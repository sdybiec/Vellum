import type { WorkspaceFacade } from "@emf-vellum/client";
import { attribute, edit, type AttributeOperation } from "./model.js";

/**
 * The workspace conformance contract: what every implementation of the browser workspace has to do, expressed once
 * and runnable against any of them — the testkit's own {@link openTestWorkspace}, or a real J2CL workspace in the
 * browser tier.
 *
 * The checks are plain async functions that throw, rather than `it` blocks, for two reasons. A consumer can run them
 * without vitest (`@emf-vellum/testkit/contract` wraps them in `describe`/`it` for those who have it), and — more to the
 * point — the testkit's own drift test can *call* them and assert that a deliberately broken engine fails a
 * **named** check. A contract every implementation passes proves nothing until you have watched it fail one that
 * deserves to.
 *
 * What is in scope is the verb surface and its state transitions. What is **not** is the merge algebra: the contract
 * never asserts what a three-way merge of two contending reference edits should produce, because that is settled
 * against the Java goldens by the parity gates and would only be re-guessed here.
 */

/** What a contract check needs from an implementation. */
export interface ContractSubject {
  /** The workspace under test, already checked out. */
  facade: WorkspaceFacade;
  /** Commits `operations` as a different client, and resolves with the new head version. */
  commitAsAnotherClient(operations: readonly unknown[]): Promise<string> | string;
  /** The committed state on the server — what actually landed, as opposed to what the client believes. */
  serverState(): unknown;
  /**
   * Models a reload: a fresh workspace over the same durable storage. Implementations that cannot do this omit it,
   * and the recovery checks are reported as unsupported rather than silently skipped.
   */
  reopen?(): Promise<ContractSubject>;
}

/** One contract check. `open` yields a **fresh** subject, so checks never depend on each other's leftovers. */
export interface ContractCheck {
  name: string;
  /** True when the check needs {@link ContractSubject.reopen}. */
  needsReopen?: boolean;
  run(subject: ContractSubject): Promise<void>;
}

/** Fails with `message`, naming what was expected and what was found. */
export function assertEqual(actual: unknown, expected: unknown, message: string): void {
  const a = JSON.stringify(actual);
  const b = JSON.stringify(expected);
  if (a !== b) throw new Error(`${message}: expected ${b}, got ${a}`);
}

/** Fails with `message` when `condition` is not true. */
export function assertTrue(condition: boolean, message: string): void {
  if (!condition) throw new Error(message);
}

/** Runs `action` and returns the error it threw; fails when it did not throw. */
export async function assertThrows(action: () => Promise<unknown>, message: string): Promise<unknown> {
  try {
    await action();
  } catch (err) {
    return err;
  }
  throw new Error(`${message}: nothing was thrown`);
}

/** An edit to `book.title`, anchored on the workspace's live state so the change package is valid. */
async function editTitle(facade: WorkspaceFacade, value: string): Promise<AttributeOperation> {
  return edit(await facade.project(), "book", "title", value);
}

/**
 * The contract. Every check opens on a project seeded as `{ book: { title: "orig", pages: "100" } }` — the shape
 * {@link openTestWorkspace}'s callers are expected to provide, and the one the checks below assert against.
 */
export const WORKSPACE_CONTRACT: ContractCheck[] = [
  {
    name: "checkout materializes the server's state",
    async run({ facade, serverState }) {
      assertEqual(attribute(await facade.project(), "book", "title"), "orig", "the checked-out title");
      assertEqual(attribute(serverState(), "book", "title"), "orig", "the server's title");
      assertEqual(await facade.hasPending(), false, "a fresh checkout has no pending edits");
    },
  },
  {
    name: "an edit lands in the working state and the pending log, without touching the base",
    async run({ facade }) {
      const base = await facade.baseVersion();
      await facade.edit([await editTitle(facade, "edited")]);

      assertEqual(attribute(await facade.project(), "book", "title"), "edited", "the working title after an edit");
      assertEqual(await facade.hasPending(), true, "hasPending after an edit");
      assertEqual((await facade.pending()).length, 1, "the pending operation count");
      assertEqual(await facade.baseVersion(), base, "an edit must not move the base version");
    },
  },
  {
    name: "commit sends the edit to the server, advances the base and clears pending",
    async run({ facade, serverState }) {
      await facade.edit([await editTitle(facade, "edited")]);
      const before = await facade.baseVersion();

      const outcome = await facade.commit("a message");

      assertEqual(outcome.status, "COMMITTED", "the commit status");
      assertTrue(outcome.version !== before, `the commit must advance the version (still ${before})`);
      assertEqual(await facade.baseVersion(), outcome.version, "the base version after a commit");
      assertEqual(await facade.hasPending(), false, "pending after a commit");
      assertEqual(attribute(serverState(), "book", "title"), "edited", "the server's title after a commit");
    },
  },
  {
    name: "committing a clean workspace is NOTHING_TO_COMMIT, not an error and not an empty version",
    async run({ facade }) {
      const outcome = await facade.commit("nothing to say");
      assertEqual(outcome.status, "NOTHING_TO_COMMIT", "the commit status on a clean workspace");
      assertEqual(outcome.version, await facade.baseVersion(), "the reported version on a clean workspace");
    },
  },
  {
    name: "update with no remote change is UP_TO_DATE",
    async run({ facade }) {
      const outcome = await facade.update();
      assertEqual(outcome.status, "UP_TO_DATE", "the update status with no remote change");
      assertEqual(outcome.version, await facade.baseVersion(), "the version reported by an up-to-date update");
    },
  },
  {
    name: "update pulls another client's commit into the working state",
    async run({ facade, commitAsAnotherClient }) {
      const head = await commitAsAnotherClient([edit(await facade.project(), "book", "pages", "200")]);

      const outcome = await facade.update();

      assertEqual(outcome.status, "MERGED", "the update status after a remote commit");
      assertEqual(await facade.baseVersion(), head, "the base version after pulling a remote commit");
      assertEqual(attribute(await facade.project(), "book", "pages"), "200", "the pulled value");
    },
  },
  {
    name: "an update keeps uncommitted local edits on a different feature",
    async run({ facade, commitAsAnotherClient }) {
      await facade.edit([await editTitle(facade, "mine")]);
      await commitAsAnotherClient([edit(await facade.project(), "book", "pages", "200")]);

      await facade.update();

      assertEqual(attribute(await facade.project(), "book", "title"), "mine", "the local edit after an update");
      assertEqual(attribute(await facade.project(), "book", "pages"), "200", "the incoming edit after an update");
      assertEqual(await facade.hasPending(), true, "the local edit is still uncommitted after an update");
    },
  },
  {
    name: "previewUpdate reports what would happen and changes nothing",
    async run({ facade, commitAsAnotherClient }) {
      await facade.edit([await editTitle(facade, "mine")]);
      await commitAsAnotherClient([edit(await facade.project(), "book", "pages", "200")]);
      const base = await facade.baseVersion();

      const preview = await facade.previewUpdate();

      assertTrue(preview.status !== "UP_TO_DATE", "a preview with a remote commit outstanding is not UP_TO_DATE");
      assertEqual(await facade.baseVersion(), base, "previewUpdate must not move the base version");
      assertEqual(attribute(await facade.project(), "book", "pages"), "100", "previewUpdate must not touch the state");
      assertEqual(await facade.hasPending(), true, "previewUpdate must not clear pending");
    },
  },
  {
    name: "commitWithRebase recovers from a stale base and lands both edits",
    async run({ facade, commitAsAnotherClient, serverState }) {
      await facade.edit([await editTitle(facade, "mine")]);
      await commitAsAnotherClient([edit(await facade.project(), "book", "pages", "200")]);

      const outcome = await facade.commitWithRebase("mine, on top");

      assertEqual(outcome.phase, "commit", "commitWithRebase must reach the commit phase from a stale base");
      assertTrue(outcome.phase === "commit" && outcome.commit.status === "COMMITTED", "the rebased commit status");
      assertEqual(attribute(serverState(), "book", "title"), "mine", "the local edit reached the server");
      assertEqual(attribute(serverState(), "book", "pages"), "200", "the other client's edit survived the rebase");
      assertEqual(await facade.hasPending(), false, "pending after a successful commitWithRebase");
    },
  },
  {
    name: "a contended update under AbortOnHardConflict fills the conflict inbox and commits nothing",
    async run({ facade, commitAsAnotherClient, serverState }) {
      await facade.edit([await editTitle(facade, "mine")]);
      await commitAsAnotherClient([edit(await facade.project(), "book", "title", "theirs")]);

      const outcome = await facade.update("AbortOnHardConflict");

      assertEqual(outcome.status, "ABORTED", "the update status on a contended feature");
      const inbox = await facade.conflicts();
      assertTrue(inbox.length > 0, "an aborted update must report at least one conflict cluster");
      assertTrue(inbox[0]!.local.length > 0 && inbox[0]!.incoming.length > 0, "a cluster names both sides");
      assertEqual(attribute(serverState(), "book", "title"), "theirs", "an aborted update commits nothing");
    },
  },
  {
    name: "resolve(PreferIncoming) takes the server's side and empties the inbox",
    async run({ facade, commitAsAnotherClient }) {
      await facade.edit([await editTitle(facade, "mine")]);
      await commitAsAnotherClient([edit(await facade.project(), "book", "title", "theirs")]);
      await facade.update("AbortOnHardConflict");

      const outcome = await facade.resolve("PreferIncoming");

      assertEqual(outcome.status, "MERGED", "the resolve status");
      assertEqual(attribute(await facade.project(), "book", "title"), "theirs", "the resolved value");
      assertEqual((await facade.conflicts()).length, 0, "the inbox after resolving");
    },
  },
  {
    name: "revert discards uncommitted edits and keeps the checkout",
    async run({ facade }) {
      const base = await facade.baseVersion();
      await facade.edit([await editTitle(facade, "edited")]);

      await facade.revert();

      assertEqual(await facade.hasPending(), false, "pending after a revert");
      assertEqual(attribute(await facade.project(), "book", "title"), "orig", "the working title after a revert");
      assertEqual(await facade.baseVersion(), base, "a revert keeps the checkout at its base version");
    },
  },
  {
    name: "usage counts the uncommitted work",
    async run({ facade }) {
      const clean = await facade.usage();
      assertEqual(clean.pendingOps, 0, "pendingOps on a clean workspace");
      assertEqual(clean.hasPending, false, "hasPending on a clean workspace");

      await facade.edit([await editTitle(facade, "edited")]);

      const dirty = await facade.usage();
      assertEqual(dirty.pendingOps, 1, "pendingOps after one edit");
      assertEqual(dirty.baseVersion, await facade.baseVersion(), "the base version usage reports");
      assertTrue(dirty.pendingBytes > 0, "an uncommitted edit occupies bytes in the durable log");
    },
  },
  {
    name: "no commit is in flight on a workspace at rest",
    async run({ facade }) {
      assertEqual(await facade.pendingCommit(), null, "pendingCommit on a clean workspace");
      await facade.edit([await editTitle(facade, "edited")]);
      assertEqual(await facade.pendingCommit(), null, "pendingCommit after an edit that has not been committed");
    },
  },
  {
    name: "uncommitted work survives a reload, and the reload does not re-fetch over it",
    needsReopen: true,
    async run(subject) {
      await subject.facade.edit([await editTitle(subject.facade, "unsaved")]);
      const base = await subject.facade.baseVersion();

      const reopened = await subject.reopen!();

      assertEqual(attribute(await reopened.facade.project(), "book", "title"), "unsaved", "the recovered edit");
      assertEqual(await reopened.facade.hasPending(), true, "pending after recovery");
      assertEqual(await reopened.facade.baseVersion(), base, "the recovered base version");
    },
  },
  {
    name: "a recovered workspace can still commit its recovered work",
    needsReopen: true,
    async run(subject) {
      await subject.facade.edit([await editTitle(subject.facade, "unsaved")]);

      const reopened = await subject.reopen!();
      const outcome = await reopened.facade.commit("committing what survived");

      assertEqual(outcome.status, "COMMITTED", "the commit status after recovery");
      assertEqual(attribute(reopened.serverState(), "book", "title"), "unsaved", "the recovered edit reached the server");
    },
  },
];
