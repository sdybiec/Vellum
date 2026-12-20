import { describe, expect, it } from "vitest";
import type { MergeCoreBundle, WorkspaceSession } from "@emf-vellum/client";
import { WORKSPACE_CONTRACT, type ContractCheck } from "../src/contract-checks.js";
import { MemoryMergeCoreBundle, openTestWorkspace, project } from "../src/index.js";
import { asSubject, CONTRACT_PROJECT } from "./support.js";

/**
 * **The self-test that gives the contract its authority.** A contract every implementation passes proves nothing
 * until you have watched it fail one that deserves to — the same discipline the engine-soak harness applies to
 * its shrinker, and the desktop kit's `DriftDetectionTest` to its projection contract.
 *
 * Each fault below is a realistic near-miss rather than a straw man: an engine that is correct about everything else
 * and wrong about one thing. That is what makes it a fair test of the oracle. Each also asserts *which* check fails
 * and what the message says, because a contract that fails for the wrong reason is only accidentally useful.
 */

/** Runs one named check against a workspace built on `bundle`, and returns the error it threw (or null). */
async function runCheck(name: string, bundle: MergeCoreBundle): Promise<Error | null> {
  const check = WORKSPACE_CONTRACT.find((c) => c.name === name);
  if (!check) throw new Error(`no contract check named "${name}"`);
  const ws = await openTestWorkspace({ initial: CONTRACT_PROJECT(), bundle });
  try {
    await check.run(asSubject(ws));
    return null;
  } catch (err) {
    return err as Error;
  }
}

/** Wraps a session, delegating everything, so a fault can be a one-method override. */
class DelegatingSession implements WorkspaceSession {
  constructor(protected readonly inner: WorkspaceSession) {}
  recordAll(opsJson: string): void {
    this.inner.recordAll(opsJson);
  }
  applyIncoming(incomingJson: string, policy: string, headVersion: string): string {
    return this.inner.applyIncoming(incomingJson, policy, headVersion);
  }
  previewIncoming(incomingJson: string, policy: string): string {
    return this.inner.previewIncoming(incomingJson, policy);
  }
  conflicts(): string {
    return this.inner.conflicts();
  }
  resolve(policy: string): string {
    return this.inner.resolve(policy);
  }
  project(): string {
    return this.inner.project();
  }
  pending(): string {
    return this.inner.pending();
  }
  baseProject(): string {
    return this.inner.baseProject();
  }
  baseVersion(): string {
    return this.inner.baseVersion();
  }
  hasPending(): boolean {
    return this.inner.hasPending();
  }
  changePackageJson(author: string, message: string): string {
    return this.inner.changePackageJson(author, message);
  }
  markCommitted(newVersion: string): void {
    this.inner.markCommitted(newVersion);
  }
  revert(): void {
    this.inner.revert();
  }
}

/** A bundle whose sessions are wrapped by `wrap`. */
function faulty(wrap: (session: WorkspaceSession) => WorkspaceSession): MergeCoreBundle {
  const real = new MemoryMergeCoreBundle();
  return {
    mergeJson: (b, l, i, p) => real.mergeJson(b, l, i, p),
    maxSeverity: (a, b) => real.maxSeverity(a, b),
    openSession: (baseJson, projectId, baseVersion) => wrap(real.openSession(baseJson, projectId, baseVersion)),
    // Delegated like the rest, which here means they throw. A fault bundle is "correct about everything except the
    // one thing", and correct for these three is refusing — writing a plausible digest in to satisfy the compiler
    // would make the fault bundle better behaved than the double it is impersonating.
    digestJson: (projectJson) => real.digestJson(projectJson),
    canonicalFormJson: (projectJson) => real.canonicalFormJson(projectJson),
    validateJson: (projectJson, schemaJson) => real.validateJson(projectJson, schemaJson),
  };
}

describe("the contract fails an engine that deserves to fail it", () => {
  it("catches a session that drops the pending edits it was asked to record", async () => {
    // The realistic version of this bug is an engine that accepts a batch and silently keeps none of it — the working
    // state still looks right for a moment because the UI holds its own copy, and the loss surfaces at commit time.
    const failure = await runCheck(
      "an edit lands in the working state and the pending log, without touching the base",
      faulty(
        (session) =>
          new (class extends DelegatingSession {
            override recordAll(): void {}
          })(session),
      ),
    );

    expect(failure, "a session that records nothing must not pass the contract").not.toBeNull();
    expect(failure!.message).toMatch(/working title after an edit/);
  });

  it("catches a preview that mutates the workspace it was asked only to inspect", async () => {
    // `previewUpdate` is the check most likely to rot, because the cheap implementation of a dry run is to do the
    // real thing and hope nobody looks. Here `previewIncoming` reconciles for real, which every *other* check
    // tolerates — the contract has to be the thing that notices.
    const failure = await runCheck(
      "previewUpdate reports what would happen and changes nothing",
      faulty(
        (session) =>
          new (class extends DelegatingSession {
            override previewIncoming(incomingJson: string, policy: string): string {
              return this.inner.applyIncoming(incomingJson, policy, "v-preview");
            }
          })(session),
      ),
    );

    expect(failure, "a preview that mutates must not pass the contract").not.toBeNull();
    expect(failure!.message).toMatch(/previewUpdate must not/);
  });

  it("catches an abort that reports no conflicts, so the app has nothing to resolve", async () => {
    // An engine that aborts correctly but returns an empty inbox leaves a UI with a dead end: it knows something is
    // wrong and has nothing to show. Every status is right here; only the inbox is empty.
    const failure = await runCheck(
      "a contended update under AbortOnHardConflict fills the conflict inbox and commits nothing",
      faulty(
        (session) =>
          new (class extends DelegatingSession {
            override conflicts(): string {
              return "[]";
            }
          })(session),
      ),
    );

    expect(failure, "an abort with an empty inbox must not pass the contract").not.toBeNull();
    expect(failure!.message).toMatch(/at least one conflict cluster/);
  });

  it("catches a commit that clears pending without telling the server", async () => {
    // The worst failure shape in an offline client: the UI goes clean, the user believes their work is saved, and
    // nothing left the device. Only an assertion on *server* state catches it, which is why the contract carries
    // `serverState()` rather than trusting the client's own view.
    const failure = await runCheck(
      "commit sends the edit to the server, advances the base and clears pending",
      faulty(
        (session) =>
          new (class extends DelegatingSession {
            override changePackageJson(author: string, message: string): string {
              const real = JSON.parse(this.inner.changePackageJson(author, message)) as Record<string, unknown>;
              return JSON.stringify({ ...real, operations: [] }); // commits an empty package
            }
          })(session),
      ),
    );

    expect(failure, "a commit that sends nothing must not pass the contract").not.toBeNull();
    expect(failure!.message).toMatch(/server's title after a commit/);
  });

  it("the unmodified engine passes every check it was just shown to be able to fail", async () => {
    // The other direction. Four faults were caught above; this asserts the catching was not indiscriminate.
    for (const check of WORKSPACE_CONTRACT satisfies ContractCheck[]) {
      const ws = await openTestWorkspace({ initial: CONTRACT_PROJECT() });
      await expect(check.run(asSubject(ws)), `the real engine should pass "${check.name}"`).resolves.toBeUndefined();
    }
  });
});

describe("a subject that cannot reopen is failed, not skipped", () => {
  it("names the recovery checks it is not conformant for", async () => {
    const check = WORKSPACE_CONTRACT.find((c) => c.needsReopen)!;
    const ws = await openTestWorkspace({ initial: project({ book: { title: "orig", pages: "100" } }) });
    const subject = { ...asSubject(ws), reopen: undefined };

    // The vitest wrapper turns a missing `reopen` into a failure; the check itself would throw on the call. Either
    // way the outcome is a failure rather than a green run, which is the property under test.
    await expect(check.run(subject)).rejects.toThrow();
  });
});
