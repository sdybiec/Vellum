import { describe, expect, it } from "vitest";
import { ConflictError, DEFAULT_BRANCH, LockUnavailableError, type CommitReceipt } from "@emf-vellum/client";
import type { ChangePackageBody, WireLog } from "@emf-vellum/client";
import { ENDPOINT_CONTRACT, type ContractCheck } from "../src/contract.js";
import { MemoryVellumServer } from "../src/memory-server.js";

/**
 * **The self-test that gives the endpoint contract its authority** — the counterpart of `drift.test.ts`, one layer
 * down. That file proves `WORKSPACE_CONTRACT` fails an engine that deserves to fail it; this one proves
 * `ENDPOINT_CONTRACT` fails a *server* that does.
 *
 * <p>It exists because the contract was built out by hand-injecting faults, reading the failures, and reverting —
 * which established that the checks bite, and then left nothing in the tree that would say so again. A green
 * contract with no self-test cannot distinguish "every implementation is correct" from "every check is vacuous",
 * and the second is what a weakened assertion silently turns it into.
 *
 * <p>Each fault below is a realistic near-miss rather than a straw man: a server correct about everything else and
 * wrong about one thing, usually a *guard that is present but reachable around*. Each asserts which check fails and
 * what its message says, because a contract that fails for the wrong reason is only accidentally useful. All of them
 * are expressed by subclassing {@link MemoryVellumServer} through its public surface, so no production-side
 * visibility was widened to make the test possible.
 */

let projects = 0;

/**
 * Runs one named check against `server`, and returns the error it threw (or null). The contender comes from the same
 * server, as in the real binding — a fault lives in the implementation under test, never in the harness around it.
 */
async function runCheck(name: string, server: MemoryVellumServer): Promise<Error | null> {
  const check = ENDPOINT_CONTRACT.find((c) => c.name === name);
  if (!check) throw new Error(`no endpoint contract check named "${name}"`);
  const loosely = (o: object) => o as unknown as Record<string, (...args: never[]) => unknown>;
  const subject = {
    endpoint: loosely(server),
    contender: loosely(server.asClient("someone-else")),
    freshProjectId: () => `drift-${projects++}`,
  };
  try {
    await check.run(subject as unknown as Parameters<typeof check.run>[0]);
    return null;
  } catch (err) {
    return err as Error;
  }
}

const ops = (changePackage: ChangePackageBody) => (changePackage.operations as unknown[] | undefined) ?? [];

describe("the endpoint contract fails a server that deserves to fail it", () => {
  it("catches the verb that is simply not there — the defect the whole contract was written for", async () => {
    // `RepositoryEndpoint` shipped without `history` while every fake had one, so the unit suite was green and no
    // browser branch verb worked against a real server. Absence, not a wrong answer, is the shape to catch first.
    class NoHistory extends MemoryVellumServer {}
    Object.defineProperty(NoHistory.prototype, "history", { value: undefined });

    const failure = await runCheck("implements every verb the contract exercises", new NoHistory());

    expect(failure, "a server missing a required verb must not pass the contract").not.toBeNull();
    expect(failure!.message).toMatch(/does not implement history/);
  });

  it("catches a refusal that is right about everything except its type", async () => {
    // The realistic version: someone throws for a stale base but not the mapped class — a plain Error, or a 500
    // where the server means 409. The commit is correctly refused, so a check that only asserted *something* threw
    // would pass, and `commitWithRebase` would never recognize the conflict it is supposed to recover from.
    class UntypedRefusal extends MemoryVellumServer {
      override async commit(
        projectId: string,
        branch: string,
        expectedBase: string,
        changePackage: ChangePackageBody,
        log: WireLog,
        options?: { idempotencyKey?: string; mergedFrom?: string },
      ): Promise<CommitReceipt> {
        try {
          return await super.commit(projectId, branch, expectedBase, changePackage, log, options);
        } catch (err) {
          throw new Error(err instanceof Error ? err.message : String(err));
        }
      }
    }

    const failure = await runCheck("a commit on a stale base is refused", new UntypedRefusal());

    expect(failure, "an untyped rejection must not pass as a conflict").not.toBeNull();
    expect(failure!.message).toMatch(/expected a ConflictError, got Error/);
  });

  it("catches a commit that checks the base before the idempotency token", async () => {
    // The ordering bug that costs the most and looks the most reasonable. A retry after a lost acknowledgement
    // necessarily carries a base the server's own commit has moved past, so checking the base first rejects exactly
    // the commit that already succeeded — and the client, told "stale", reconciles and re-applies work the server
    // is holding. For a non-idempotent operation nothing downstream can undo that.
    class BaseBeforeToken extends MemoryVellumServer {
      override async commit(
        projectId: string,
        branch: string,
        expectedBase: string,
        changePackage: ChangePackageBody,
        log: WireLog,
        options?: { idempotencyKey?: string; mergedFrom?: string },
      ): Promise<CommitReceipt> {
        const head = await this.headOf(projectId, branch);
        if (expectedBase !== head) throw new ConflictError(`stale base ${expectedBase}; head is ${head}`, 409);
        return super.commit(projectId, branch, expectedBase, changePackage, log, options);
      }
    }

    const failure = await runCheck(
      "an idempotency key still replays after the head has moved past its base",
      new BaseBeforeToken(),
    );

    // This check fails by *propagating the refusal*, not by tripping its own assertion, so the message is the
    // server's. That is the finding rather than an inconvenience: a base-first server does not return a wrong
    // answer to the retry, it rejects it — which is precisely why a client that trusted the rejection would go on
    // to reconcile and re-apply a commit the server already holds.
    expect(failure, "a base-first commit must not pass the exactly-once contract").not.toBeNull();
    expect(failure!.name).toBe("ConflictError");
    expect(failure!.message).toMatch(/stale base/);
  });

  it("catches a streamed commit that returns a receipt for operations it dropped", async () => {
    // The worst shape a streaming path can fail in: the version is minted, the head advances, the receipt looks
    // exactly like a successful commit, and the operations are gone. Only an assertion on the resulting *span*
    // notices, which is why the streaming check reads one back rather than trusting the receipt.
    class StreamDropsOps extends MemoryVellumServer {
      override async commitStream(
        projectId: string,
        branch: string,
        expectedBase: string,
        _operations: readonly unknown[],
        log: WireLog,
        options?: { idempotencyKey?: string; mergedFrom?: string },
      ): Promise<CommitReceipt> {
        return super.commitStream(projectId, branch, expectedBase, [], log, options);
      }
    }

    const failure = await runCheck(
      "a streamed commit advances the head and carries its operations",
      new StreamDropsOps(),
    );

    expect(failure, "a streamed commit that drops its payload must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/streamed operations must be in the span/);
  });

  it("catches a span keyed on the project rather than on the two versions it was given", async () => {
    // A merge asks each side of a fork for its own span. A `getChanges` that ignores its arguments and answers with
    // the default branch's whole chain returns something non-empty and plausible for every call — so the plain span
    // check still passes, and every cross-branch merge quietly becomes an agreement.
    class ProjectWideSpan extends MemoryVellumServer {
      override async getChanges(projectId: string, _from: string, _to: string): Promise<unknown> {
        const chain = await this.history(projectId, "trunk");
        return super.getChanges(projectId, chain[0]!.id, chain[chain.length - 1]!.id);
      }
    }

    const failure = await runCheck(
      "a span from the fork point carries only that branch's commits",
      new ProjectWideSpan(),
    );

    expect(failure, "a span that ignores its endpoints must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/must not report the same operations/);
  });

  it("catches a history that leaves out what a version merged", async () => {
    class ForgetsTheMerge extends MemoryVellumServer {
      override async history(projectId: string, branch: string) {
        return (await super.history(projectId, branch)).map(({ mergedFrom: _, ...row }) => row);
      }
    }
    const failure = await runCheck("a merge commit's second parent is in its branch's history", new ForgetsTheMerge());
    expect(failure, "a merge history does not show must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/the merge commit's second parent/);
  });

  it("catches a merge commit that is exempt from the base check", async () => {
    // `RepositoryService.commit`'s own javadoc argues that merging rides the ordinary commit path so that five
    // guarantees cannot drift into a second implementation. This is that drift, made small: everything normal,
    // except a merge is allowed to land on a base that has moved.
    class MergeSkipsBase extends MemoryVellumServer {
      override async commit(
        projectId: string,
        branch: string,
        expectedBase: string,
        changePackage: ChangePackageBody,
        log: WireLog,
        options?: { idempotencyKey?: string; mergedFrom?: string },
      ): Promise<CommitReceipt> {
        const base = options?.mergedFrom === undefined ? expectedBase : await this.headOf(projectId, branch);
        return super.commit(projectId, branch, base, changePackage, log, options);
      }
    }

    const failure = await runCheck(
      "a merge commit on a stale base is refused like any other commit",
      new MergeSkipsBase(),
    );

    expect(failure, "a merge exempt from the base check must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/must not be exempt from the base check/);
  });

  it("catches a lock that refuses the client already holding it", async () => {
    // Exclusivity implemented as "is it held?" rather than "is it held by someone else?". Every contention check
    // still passes — the second client is refused, as it should be — and the holder deadlocks against itself the
    // first time it renews around a long sync.
    class LockRefusesItsHolder extends MemoryVellumServer {
      private readonly seen = new Set<string>();
      override async acquireLock(projectId: string): Promise<string> {
        if (this.seen.has(projectId)) {
          throw new LockUnavailableError(`the sync lock on ${projectId} is held`, 423);
        }
        this.seen.add(projectId);
        return super.acquireLock(projectId);
      }
      override async releaseLock(projectId: string, token: string): Promise<void> {
        this.seen.delete(projectId);
        return super.releaseLock(projectId, token);
      }
    }

    const failure = await runCheck(
      "re-acquiring a lock you already hold is a renewal, not a refusal",
      new LockRefusesItsHolder(),
    );

    // Like the exactly-once fault above, this one surfaces as the refusal itself rather than as the check's own
    // assertion — the renewal never returns for the check to inspect. The name pins that it failed on the *second*
    // acquire, the one a correct server grants.
    expect(failure, "a lock that refuses its own holder must not pass").not.toBeNull();
    expect(failure!.name).toBe("LockUnavailableError");
    expect(failure!.message).toMatch(/the sync lock on .* is held/);
  });

  it("catches a commit that reaches around the sync lock it correctly refused", async () => {
    // The guard is present and even fires; there is simply a path past it. Modelled as a retry that treats a
    // rejection on a *current* base as spurious — the shape a well-meant "the base was fine, try again" would take.
    // The head then advances under a lock someone else is holding, which is the data-loss case §7.3 exists to stop.
    class CommitEvadesLock extends MemoryVellumServer {
      override async commit(
        projectId: string,
        branch: string,
        expectedBase: string,
        changePackage: ChangePackageBody,
        log: WireLog,
        options?: { idempotencyKey?: string; mergedFrom?: string },
      ): Promise<CommitReceipt> {
        const head = await this.headOf(projectId, branch);
        try {
          return await super.commit(projectId, branch, expectedBase, changePackage, log, options);
        } catch (err) {
          if (!(err instanceof ConflictError) || expectedBase !== head) throw err;
          // The base was current, so the refusal came from the lock. Commit anyway, via the path that has no guard.
          const version = this.commitAs(projectId, ops(changePackage), "evaded", "faulty", branch);
          return { version, branch, sequence: 0 };
        }
      }
    }

    const failure = await runCheck(
      "a commit is refused while someone else holds the sync lock, and accepted once released",
      new CommitEvadesLock(),
    );

    expect(failure, "a commit that lands under another client's lock must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/must not slip past another client's sync lock/);
  });

  it("catches a share that quietly succeeds on a project id already taken", async () => {
    // "Make share idempotent" is a plausible-sounding simplification, and it turns a name collision between two
    // users into one of them silently adopting the other's project — with a version id that is not theirs and a
    // history they have never seen.
    class ShareIsIdempotent extends MemoryVellumServer {
      override async share(projectId: string, initial: unknown, log: WireLog): Promise<{ version: string }> {
        try {
          return await super.share(projectId, initial, log);
        } catch {
          return { version: await this.headOf(projectId, "trunk") };
        }
      }
    }

    const failure = await runCheck(
      "sharing a project id that already exists is refused as a conflict",
      new ShareIsIdempotent(),
    );

    expect(failure, "a share that adopts an existing project must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/must not silently overwrite or fork an existing project/);
  });

  it("catches an unresolvable branch name reported as a conflict", async () => {
    // Both are refusals, so a contract that only asserted "it threw" would accept this. It matters because the two
    // statuses mean opposite things to a client: 409 is "the world moved, reconcile and retry", 400 is "this can
    // never succeed". Reported as a conflict, a typo'd branch name puts `commitWithRebase` into a retry loop.
    class BranchMissIsAConflict extends MemoryVellumServer {
      override async headOf(projectId: string, branch: string): Promise<string> {
        try {
          return await super.headOf(projectId, branch);
        } catch (err) {
          throw new ConflictError(err instanceof Error ? err.message : String(err), 409);
        }
      }
    }

    const failure = await runCheck(
      "naming a branch that does not exist is refused, and not as a conflict",
      new BranchMissIsAConflict(),
    );

    expect(failure, "a 400 reported as a 409 must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/expected a VellumError, got ConflictError/);
  });

  it("catches a span between unrelated versions answered with an empty array", async () => {
    // The quietest failure in the whole seam. `[]` is a legitimate answer for a span of no commits, so an
    // implementation that returns it for an unreachable one is indistinguishable from "nothing changed" — and a
    // merge that reads it concludes the two branches agree and commits the agreement.
    class EmptySpanForUnreachable extends MemoryVellumServer {
      override async getChanges(projectId: string, from: string, to: string): Promise<unknown> {
        try {
          return await super.getChanges(projectId, from, to);
        } catch {
          return [];
        }
      }
    }

    const failure = await runCheck(
      "a span between unrelated versions is refused rather than answered empty",
      new EmptySpanForUnreachable(),
    );

    expect(failure, "an empty span for an unreachable range must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/must be reported, not answered with an empty span/);
  });

  it("catches a commit that silently truncates a large change package", async () => {
    // What an undeclared server-side op cap looks like from a client: a receipt, an advanced head, and quietly
    // fewer operations than were sent. Only a check that crosses the streaming threshold reaches a package big
    // enough for a cap to bite, and only one that counts the span back notices the loss.
    class TruncatesLargePackages extends MemoryVellumServer {
      override async commit(
        projectId: string,
        branch: string,
        expectedBase: string,
        changePackage: ChangePackageBody,
        log: WireLog,
        options?: { idempotencyKey?: string; mergedFrom?: string },
      ): Promise<CommitReceipt> {
        const all = ops(changePackage);
        const capped = all.length > 512 ? { ...changePackage, operations: all.slice(0, 512) } : changePackage;
        return super.commit(projectId, branch, expectedBase, capped, log, options);
      }
    }

    const failure = await runCheck(
      "a change package past the streaming threshold commits, with every operation arriving",
      new TruncatesLargePackages(),
    );

    expect(failure, "a commit that drops operations above a size must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/every operation must survive the encoding/);
  });

  it("catches createBranch forking from the root when no fork point was given", async () => {
    // "Omitted means the beginning" instead of "omitted means now" — a plausible reading, and one that silently
    // gives every branch made without an explicit point a history it did not ask for. Indistinguishable from
    // correct until the default branch has moved.
    class ForksFromTheRoot extends MemoryVellumServer {
      override async createBranch(projectId: string, name: string, from?: string): Promise<{ name: string; head: string }> {
        const chain = await this.history(projectId, DEFAULT_BRANCH);
        return super.createBranch(projectId, name, from ?? chain[0]!.id);
      }
    }

    const failure = await runCheck(
      "createBranch with no fork point forks from the current head",
      new ForksFromTheRoot(),
    );

    expect(failure, "forking from the root must not pass as forking from the head").not.toBeNull();
    expect(failure!.message).toMatch(/an omitted fork point means the head/);
  });

  it("catches a streamed checkout that loses its last element", async () => {
    // The canonical hand-rolled NDJSON bug, and the reason the streaming checks exist at all. A reader that splits on
    // newlines and discards whatever follows the final one works perfectly against a server that terminates its last
    // line — which this one does — and silently drops an element the moment anything doesn't. The loss is one
    // element out of sixty-four, in the middle of a quarter-megabyte body: nothing about the checkout looks wrong,
    // and the project simply opens with something missing.
    class LosesTheTail extends MemoryVellumServer {
      override async checkoutStream(projectId: string, branch: string): Promise<{ project: unknown; version: string }> {
        const full = await super.checkoutStream(projectId, branch);
        const elements = (full.project as { elements: unknown[] }).elements;
        return { ...full, project: { elements: elements.slice(0, -1) } };
      }
    }

    const failure = await runCheck("a streamed checkout is the buffered checkout, element for element",
      new LosesTheTail());

    expect(failure, "a streamed checkout missing an element must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/a streamed checkout at head: the number of elements/);
  });

  it("catches a streamed checkout with the right element count and the wrong elements", async () => {
    // The anti-vacuity pair to the fault above: a reader that mishandles its partial-line buffer can just as easily
    // repeat a line as drop one, and a check comparing only lengths would call that conformant. Here every element
    // comes back as the first, which is what re-parsing a buffer that was never advanced produces.
    class RepeatsTheFirst extends MemoryVellumServer {
      override async checkoutStream(projectId: string, branch: string): Promise<{ project: unknown; version: string }> {
        const full = await super.checkoutStream(projectId, branch);
        const elements = (full.project as { elements: unknown[] }).elements;
        return { ...full, project: { elements: elements.map(() => elements[0]) } };
      }
    }

    const failure = await runCheck("a streamed checkout is the buffered checkout, element for element",
      new RepeatsTheFirst());

    expect(failure, "a streamed checkout of the wrong elements must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/a streamed checkout at head: element 1 differs/);
  });

  it("catches a streamed checkout reassembled into the wrong shape", async () => {
    // The stream is a header line plus element lines, and `{elements: [...]}` is the wrapper that makes those lines
    // the project the buffered route would have sent. A reader that returns the bare array instead is off by one
    // level — and everything downstream that reads `.elements` would find `undefined` and treat the project as empty,
    // which is a checkout that succeeds and opens nothing.
    class ForgetsTheWrapper extends MemoryVellumServer {
      override async checkoutStream(projectId: string, branch: string): Promise<{ project: unknown; version: string }> {
        const full = await super.checkoutStream(projectId, branch);
        return { ...full, project: (full.project as { elements: unknown[] }).elements };
      }
    }

    const failure = await runCheck("a streamed checkout is the buffered checkout, element for element",
      new ForgetsTheWrapper());

    expect(failure, "a streamed checkout that is not a project must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/the streamed project must be \{elements: \[\.\.\.\]\}/);
  });

  it("catches a by-version stream that answers at the head", async () => {
    // Two routes differing by one path segment, both returning a plausible checkout of the same project: the mistake
    // is wiring the by-version stream to the handler beside it, and nothing about the response says which version it
    // came from except the version field. This is why that check commits before it reads — with the head still equal
    // to the version asked for, a route that ignored its argument entirely would pass.
    class AlwaysHead extends MemoryVellumServer {
      override async checkoutVersionStream(projectId: string, _version: string): ReturnType<MemoryVellumServer["checkout"]> {
        return this.checkout(projectId, DEFAULT_BRANCH);
      }
    }

    const failure = await runCheck("a streamed checkout of a past version reaches that version, not the head",
      new AlwaysHead());

    expect(failure, "a by-version stream serving the head must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/must answer at that version, not at the head/);
  });

  it("the unmodified server passes every check it was just shown to be able to fail", async () => {
    // The other direction. Seventeen faults were caught above; this asserts the catching was not indiscriminate, and
    // is also what would notice a check that fails for an incidental reason rather than the one it names.
    //
    // The floor is this loop's own anti-vacuity: iterating an empty contract passes, and so would iterating one
    // somebody had quietly shortened. (A *renamed* check is caught already — `runCheck` throws when it cannot find
    // the name, so each fault above fails loudly rather than silently stopping to test anything.)
    expect(ENDPOINT_CONTRACT.length, "the endpoint contract has been shortened").toBeGreaterThanOrEqual(30);
    for (const check of ENDPOINT_CONTRACT satisfies ContractCheck[]) {
      expect(await runCheck(check.name, new MemoryVellumServer()), `a correct server should pass "${check.name}"`)
        .toBeNull();
    }
  });
});

describe("a subject that cannot contend is failed, not skipped", () => {
  it("names the verbs its second client is missing", async () => {
    // `contender` is required rather than optional precisely so this is a failure. A binding with one identity
    // cannot reach a lock refusal at all, and half the seam only exists under contention — so a contract that let
    // it skip would report green for the part it never ran.
    const check = ENDPOINT_CONTRACT.find((c) => c.name === "implements every verb the contract exercises")!;
    const server = new MemoryVellumServer();
    const subject = {
      endpoint: server as unknown as Record<string, (...args: never[]) => unknown>,
      contender: {} as Record<string, (...args: never[]) => unknown>,
      freshProjectId: () => `drift-no-contender-${projects++}`,
    };

    await expect(check.run(subject as unknown as Parameters<typeof check.run>[0])).rejects.toThrow(
      /second client does not implement commit, acquireLock, releaseLock/,
    );
  });
});
