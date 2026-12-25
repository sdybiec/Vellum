import { describe, expect, it } from "vitest";
import { MemoryWorkspaceStore } from "../src/workspace/store.js";
import { MemoryPendingLogStore } from "../src/pending/store.js";
import { loopback } from "../src/runtime/protocol.js";
import { WorkspaceClient } from "../src/runtime/client.js";
import { serveEngine } from "../src/runtime/host.js";
import { type LockManagerLike } from "../src/runtime/locks.js";
import {
  WorkspaceHost,
  createWorkspaceHostEngine,
  WORKSPACE_HOST_MUTATING_METHODS,
  type SyncEndpoint,
  type ChangePackageBody,
  type WireLog,
} from "../src/runtime/workspace-host.js";
import { FakeBundle, FakeSession } from "./fake-engine.js";
import { SnapshotJournalError, entrySlot } from "../src/workspace/snapshot-journal.js";
import type { ShareOptions } from "../src/endpoint.js";
import type { WorkspaceSession } from "../src/runtime/engine.js";
import {
  ConflictError,
  LeaseExpiredError,
  LockUnavailableError,
  SyncNotConvergedError,
  type ConflictReason,
} from "../src/errors.js";
import { SyncRetry } from "../src/runtime/sync-retry.js";

const decoder = new TextDecoder();

/** A scriptable in-memory server transport, recording the commit body it received. */
class FakeEndpoint implements SyncEndpoint {

  /**
   * No snapshot here, so no digest — the honest answer for a fake that stores no versioned history.
   *
   * `null` is a real answer rather than a shrug: option B stores a digest only where a snapshot lands, so most
   * versions legitimately have none, and `verifyAgainstServer` reports that as `unverified` rather than folding
   * it into `agreed`. Required by `SyncEndpoint` rather than optional, which is how the compiler brought every
   * fake in this package here by name the moment the method was added.
   */
  async stateDigest(): Promise<string | null> {
    return this.serverDigest;
  }
  /** What the server claims for the base version; `null` is "no snapshot landed here", the common case. */
  serverDigest: string | null = null;
  head = "v0";
  incoming: unknown = [];
  committed: { base: string; body: ChangePackageBody; log: WireLog } | null = null;
  checkoutState: { project: unknown; version: string } = { project: { elements: ["srv"] }, version: "v0" };
  checkouts = 0;
  protected seq = 0;
  calls: string[] = []; // records method-call order, to assert commit-first reconcile

  async headOf(): Promise<string> {
    this.calls.push("headOf");
    return this.head;
  }
  async getChanges(): Promise<unknown> {
    this.calls.push("getChanges");
    return this.incoming;
  }
  async checkout(): Promise<{ project: unknown; version: string }> {
    this.checkouts += 1;
    return this.checkoutState;
  }
  checkoutVersionArgs: string | null = null;
  async checkoutVersion(_projectId: string, version: string): Promise<{ project: unknown; version: string }> {
    this.checkoutVersionArgs = version;
    return { project: { elements: ["old"] }, version };
  }
  shared: { initial: unknown; log: WireLog; options?: ShareOptions } | null = null;
  async share(_projectId: string, initial: unknown, log: WireLog, options?: ShareOptions): Promise<{ version: string }> {
    this.shared = options === undefined ? { initial, log } : { initial, log, options };
    return { version: "v1" };
  }
  keys: Array<string | undefined> = [];
  failNext = 0; // reject the next N commits with a ConflictError (stale base) — the ack never records anything server-side
  /** The `X-Vellum-Conflict` tag those rejections carry; `undefined` is a server too old to tag its 409s. */
  failReason: ConflictReason | undefined = undefined;
  async commit(
    _projectId: string,
    branch: string,
    expectedBase: string,
    changePackage: ChangePackageBody,
    log: WireLog,
    options?: { idempotencyKey?: string },
  ): Promise<{ version: string; branch: string; sequence: number }> {
    this.calls.push("commit");
    this.keys.push(options?.idempotencyKey);
    if (this.failNext > 0) {
      this.failNext -= 1;
      throw new ConflictError(this.failReason ?? "stale base", 409, this.failReason);
    }
    this.committed = { base: expectedBase, body: changePackage, log };
    return { version: `v${++this.seq + 1}`, branch, sequence: this.seq };
  }
}

/**
 * A {@link FakeEndpoint} that also serves the server's `sync` lock, so the locked path can be driven.
 *
 * Separate from the base fake on purpose: the lock verbs are optional on {@link SyncEndpoint}, and a test that an
 * endpoint *without* them is refused rather than silently unlocked needs one that genuinely lacks them.
 */
class LockingEndpoint extends FakeEndpoint {
  heldBy: string | null = null;
  renewals = 0;
  /** After this many renewals, the lease is treated as lost — a competitor took the project. */
  loseLeaseAfterRenewals = Number.POSITIVE_INFINITY;
  /** How long the read-latest step takes, so a slow section can be driven rather than waited for. */
  stallMillis = 0;
  private lost = false;

  /**
   * The update's read-latest round trip is the slow step in a real locked sync, so that is where the stall belongs.
   *
   * `headOf` rather than `getChanges`, because the host skips the span fetch entirely when it is already at head —
   * a stall there would silently never run, and the test would pass for the wrong reason.
   */
  override async headOf(): Promise<string> {
    if (this.stallMillis > 0) {
      await new Promise((resolve) => setTimeout(resolve, this.stallMillis));
    }
    return super.headOf();
  }

  async acquireLock(): Promise<unknown> {
    this.calls.push("acquireLock");
    this.heldBy = "me";
    return { id: "lock-1" };
  }

  async renewLock(): Promise<unknown> {
    this.calls.push("renewLock");
    this.renewals += 1;
    if (this.renewals >= this.loseLeaseAfterRenewals) {
      this.lost = true;
      this.heldBy = "someone-else";
      throw new LockUnavailableError("lease lost", 423);
    }
    return { id: "lock-1" };
  }

  async releaseLock(): Promise<void> {
    this.calls.push("releaseLock");
    this.heldBy = null;
  }

  /** Once the lease is lost, the server refuses this client's commit as LOCKED — the case the diagnosis names. */
  override async commit(
    projectId: string,
    branch: string,
    expectedBase: string,
    changePackage: ChangePackageBody,
    log: WireLog,
    options?: { idempotencyKey?: string },
  ): Promise<{ version: string; branch: string; sequence: number }> {
    if (this.lost) {
      this.calls.push("commit");
      throw new ConflictError("project is locked by another client's sync", 409, "locked");
    }
    return super.commit(projectId, branch, expectedBase, changePackage, log, options);
  }
}

class SerializingLocks implements LockManagerLike {
  readonly log: string[] = [];
  private readonly tail = new Map<string, Promise<unknown>>();
  request<T>(name: string, _o: { mode?: "exclusive" | "shared" }, cb: () => Promise<T>): Promise<T> {
    const prior = this.tail.get(name) ?? Promise.resolve();
    const run = prior.then(async () => {
      this.log.push(`acquire:${name}`);
      try {
        return await cb();
      } finally {
        this.log.push(`release:${name}`);
      }
    });
    this.tail.set(name, run.then(() => undefined, () => undefined));
    return run;
  }
}

/** A fake engine whose sessions, like the transpiled one, leave `mergedProject` out of replies once asked to. */
class LeanSession extends FakeSession {
  omit = false;
  omitProjectFromReplies(): void {
    this.omit = true;
  }
  private lean(reply: string): string {
    if (!this.omit) return reply;
    const { mergedProject: _dropped, ...rest } = JSON.parse(reply) as Record<string, unknown>;
    return JSON.stringify(rest);
  }
  override applyIncoming(incomingJson: string, policy: string, headVersion: string): string {
    return this.lean(super.applyIncoming(incomingJson, policy, headVersion));
  }
  override resolve(policy: string): string {
    return this.lean(super.resolve(policy));
  }
}

class LeanBundle extends FakeBundle {
  readonly sessions: LeanSession[] = [];
  override openSession(baseJson: string, _projectId: string, baseVersion: string): WorkspaceSession {
    const session = new LeanSession(JSON.parse(baseJson), baseVersion);
    this.sessions.push(session);
    return session;
  }
}

function makeHost(store = new MemoryWorkspaceStore(), log = new MemoryPendingLogStore(), endpoint = new FakeEndpoint(), newCommitToken?: () => string) {
  const host = new WorkspaceHost({ bundle: new FakeBundle(), store, pendingLog: log, endpoint, projectId: "proj", ...(newCommitToken ? { newCommitToken } : {}) });
  return { host, store, log, endpoint };
}

/** A deterministic token minter for the idempotency-token lifecycle tests: tok-1, tok-2, … */
function tokenSequence() {
  let n = 0;
  return () => `tok-${++n}`;
}

describe("WorkspaceHost — async stores around the session", () => {
  it("open (fresh) initializes and persists the base snapshot + header", async () => {
    const { host, store, log } = makeHost();
    await host.open({ elements: [] }, "v0");
    expect(decoder.decode((await store.readSnapshot(store.projectSlot("proj")))!)).toBe(JSON.stringify({ elements: [] }));
    expect(log.readHeader()).toEqual({ projectId: "proj", baseVersion: "v0", commitToken: null });
    expect(host.baseVersion()).toBe("v0");
  });

  it("share creates the project on the server and opens the local workspace at its first version", async () => {
    const { host, store, endpoint } = makeHost();
    const out = await host.share({ elements: ["seed"] }, "first commit");
    expect(out).toEqual({ version: "v1" });
    // sent the initial state + a null-timestamp log (the server stamps the time)
    expect(endpoint.shared).toEqual({
      initial: { elements: ["seed"] },
      log: { author: "browser", timestamp: null, message: "first commit" },
    });
    expect(host.baseVersion()).toBe("v1");
    expect(host.project()).toEqual({ base: { elements: ["seed"] }, pending: [] });
    expect(decoder.decode((await store.readSnapshot(store.projectSlot("proj")))!)).toBe(
      JSON.stringify({ elements: ["seed"] }),
    );
  });

  it("share records the metamodel id, content-type and containment it's given", async () => {
    const { host, endpoint } = makeHost();
    await host.share({ elements: [] }, "first", { metamodel: "http://example.com/library", contentType: "library" });
    expect(endpoint.shared?.options).toEqual({ metamodel: "http://example.com/library", contentType: "library" });
  });

  it("the engine's share passes the options a worker call carried, keeping only their string fields", async () => {
    const { host, endpoint } = makeHost();
    const engine = createWorkspaceHostEngine(host);
    await engine.share!({ elements: [] }, undefined, { metamodel: "http://example.com/library", containment: 3 });
    expect(endpoint.shared?.options).toEqual({ metamodel: "http://example.com/library" });
    expect(endpoint.shared?.log.message).toBe("share");
  });

  it("share refuses when a workspace already exists locally", async () => {
    const store = new MemoryWorkspaceStore();
    const log = new MemoryPendingLogStore();
    const first = makeHost(store, log);
    await first.host.open({ elements: [] }, "v0");

    const second = makeHost(store, log);
    await expect(second.host.share({ elements: [] })).rejects.toThrow(/already exists locally/);
    expect(second.endpoint.shared).toBeNull(); // never hit the server
  });

  it("checkout materializes server state into a fresh workspace", async () => {
    const { host, store, endpoint } = makeHost();
    endpoint.checkoutState = { project: { elements: ["book"] }, version: "v7" };

    await host.checkout();
    expect(endpoint.checkouts).toBe(1);
    expect(host.baseVersion()).toBe("v7");
    expect(host.project()).toEqual({ base: { elements: ["book"] }, pending: [] });
    // persisted, so a reopen recovers without another fetch
    expect(decoder.decode((await store.readSnapshot(store.projectSlot("proj")))!)).toBe(
      JSON.stringify({ elements: ["book"] }),
    );
  });

  it("checkoutVersion opens the project at a past version", async () => {
    const { host, endpoint } = makeHost();
    const out = await host.checkoutVersion("v3");
    expect(endpoint.checkoutVersionArgs).toBe("v3");
    expect(out).toEqual({ version: "v3" });
    expect(host.baseVersion()).toBe("v3");
    expect(host.project()).toEqual({ base: { elements: ["old"] }, pending: [] });
  });

  it("checkoutVersion refuses when a workspace already exists locally", async () => {
    const store = new MemoryWorkspaceStore();
    const log = new MemoryPendingLogStore();
    const first = makeHost(store, log);
    await first.host.open({ elements: [] }, "v0");
    const second = makeHost(store, log);
    await expect(second.host.checkoutVersion("v1")).rejects.toThrow(/already exists locally/);
  });

  it("forget clears the pending log, deletes the snapshot, and drops the session", async () => {
    const store = new MemoryWorkspaceStore();
    const log = new MemoryPendingLogStore();
    const { host } = makeHost(store, log);
    await host.open({ elements: ["seed"] }, "v0");
    await host.record([{ op: "edit" }]);

    await host.forget();
    expect(await store.readSnapshot(store.projectSlot("proj"))).toBeNull(); // snapshot dropped
    expect(log.readAll()).toEqual([]); // pending log cleared
    expect(() => host.hasPending()).toThrow(/not opened/); // session dropped

    // a fresh host over the same stores finds nothing local — checkout re-fetches from the server.
    const reopened = makeHost(store, log);
    await reopened.host.checkout();
    expect(reopened.endpoint.checkouts).toBe(1);
  });

  it("revert discards pending edits, keeps the checkout, and clears the durable log + token", async () => {
    const store = new MemoryWorkspaceStore();
    const log = new MemoryPendingLogStore();
    const { host } = makeHost(store, log);
    await host.open({ elements: ["seed"] }, "v0");
    await host.record([{ op: "edit1" }, { op: "edit2" }]);
    expect(host.hasPending()).toBe(true);

    await host.revert();

    expect(host.hasPending()).toBe(false); // in-memory edits gone
    expect(host.baseVersion()).toBe("v0"); // still checked out at the same base (unlike forget)
    expect(host.project()).toEqual({ base: { elements: ["seed"] }, pending: [] });
    expect(log.readAll()).toEqual([]); // durable pending log cleared
    expect(log.readHeader()).toEqual({ projectId: "proj", baseVersion: "v0", commitToken: null });

    // survives a reload: a fresh host over the same stores recovers a clean workspace.
    const reopened = makeHost(store, log);
    await reopened.host.open();
    expect(reopened.host.pending()).toEqual([]);
    expect(reopened.host.baseVersion()).toBe("v0");
  });

  it("revert clears an in-flight commit token, so the next batch mints a fresh one", async () => {
    const store = new MemoryWorkspaceStore();
    const log = new MemoryPendingLogStore();
    const { host, endpoint } = makeHost(store, log, new FakeEndpoint(), tokenSequence());
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "a" }]);
    endpoint.failNext = 1;
    await expect(host.commit("m")).rejects.toThrow("stale base"); // tok-1 is now durable in the header
    expect(log.readHeader()?.commitToken).toBe("tok-1");

    await host.revert(); // discards the edits AND the stuck token

    expect(host.hasPending()).toBe(false);
    expect(log.readHeader()?.commitToken).toBeNull();
    // the next batch commits under a FRESH token, not the reverted tok-1
    await host.record([{ op: "b" }]);
    await host.commit("m2");
    expect(endpoint.keys).toEqual(["tok-1", "tok-2"]);
  });

  it("revert is a no-op on a clean workspace", async () => {
    const { host } = makeHost();
    await host.open({ elements: [] }, "v0");
    await host.revert();
    expect(host.hasPending()).toBe(false);
    expect(host.baseVersion()).toBe("v0");
  });

  it("pendingCommit surfaces the in-flight token; clearStuckCommit drops it but keeps the edits", async () => {
    const store = new MemoryWorkspaceStore();
    const log = new MemoryPendingLogStore();
    const { host, endpoint } = makeHost(store, log, new FakeEndpoint(), tokenSequence());
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "a" }]);

    expect(host.pendingCommit()).toBeNull(); // no token minted yet
    endpoint.failNext = 1;
    await expect(host.commit("m")).rejects.toThrow("stale base"); // mints + persists tok-1, kept on rejection

    expect(host.pendingCommit()).toEqual({ token: "tok-1", baseVersion: "v0", pendingOperations: 1 });
    expect(log.readHeader()?.commitToken).toBe("tok-1");

    // clear the stuck token — the pending edits survive, unlike revert
    expect(await host.clearStuckCommit()).toBe(true);
    expect(host.pendingCommit()).toBeNull();
    expect(log.readHeader()?.commitToken).toBeNull();
    expect(host.hasPending()).toBe(true); // edits kept
    expect(await host.clearStuckCommit()).toBe(false); // nothing to clear now

    // the next commit mints a FRESH token (tok-2), not the cleared tok-1
    await host.commit("m2");
    expect(endpoint.keys).toEqual(["tok-1", "tok-2"]);
  });

  it("usage reports pending op count/bytes and the snapshot size", async () => {
    const { host, log } = makeHost();
    await host.open({ elements: ["seed"] }, "v0");
    await host.record([{ op: "a" }, { op: "bb" }]);

    const usage = await host.usage();
    expect(usage.projectId).toBe("proj");
    expect(usage.baseVersion).toBe("v0");
    expect(usage.pendingOps).toBe(2);
    expect(usage.hasPending).toBe(true);
    // pendingBytes is the sum of the durable log record payloads (the raw op bytes).
    const expectedPendingBytes = log.readAll().reduce((n, r) => n + r.byteLength, 0);
    expect(usage.pendingBytes).toBe(expectedPendingBytes);
    expect(usage.pendingBytes).toBeGreaterThan(0);
    // snapshotBytes matches the persisted base snapshot.
    expect(usage.snapshotBytes).toBe(new TextEncoder().encode(JSON.stringify({ elements: ["seed"] })).byteLength);

    // after a revert the pending accounting is zero; the snapshot remains.
    await host.revert();
    const clean = await host.usage();
    expect(clean.pendingOps).toBe(0);
    expect(clean.pendingBytes).toBe(0);
    expect(clean.hasPending).toBe(false);
    expect(clean.snapshotBytes).toBeGreaterThan(0);
  });

  it("checkout recovers an existing local workspace instead of re-fetching (no clobber)", async () => {
    const store = new MemoryWorkspaceStore();
    const log = new MemoryPendingLogStore();
    const first = makeHost(store, log);
    await first.host.open({ elements: ["local"] }, "v3");
    await first.host.record([{ op: "unsaved" }]);

    const second = makeHost(store, log); // a new tab checks out the same project it already has locally
    await second.host.checkout();
    expect(second.endpoint.checkouts).toBe(0); // no server round-trip
    expect(second.host.baseVersion()).toBe("v3");
    expect(second.host.pending()).toEqual([{ op: "unsaved" }]); // local edits preserved
  });

  it("record appends each edit durably to the pending log", async () => {
    const { host, log } = makeHost();
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "a" }, { op: "b" }]);
    const records = log.readAll().map((r) => JSON.parse(decoder.decode(r)));
    expect(records).toEqual([{ op: "a" }, { op: "b" }]);
    expect(host.hasPending()).toBe(true);
  });

  it("recovers the working state on reopen from the persisted snapshot + pending log (crash recovery)", async () => {
    const store = new MemoryWorkspaceStore();
    const log = new MemoryPendingLogStore();
    const first = makeHost(store, log);
    await first.host.open({ elements: ["seed"] }, "v0");
    await first.host.record([{ op: "edit1" }]);

    // A fresh host over the SAME durable stores (a new tab / a reload) recovers without the server.
    const second = makeHost(store, log);
    await second.host.open(); // no initialBase — recover from snapshot
    expect(second.host.baseVersion()).toBe("v0");
    expect(second.host.pending()).toEqual([{ op: "edit1" }]);
    expect(second.host.project()).toEqual({ base: { elements: ["seed"] }, pending: [{ op: "edit1" }] });
  });

  it("update pulls from the endpoint, reconciles, and flushes the new base snapshot + rebased log", async () => {
    const { host, store, log, endpoint } = makeHost();
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "local" }]);
    endpoint.head = "v1";
    endpoint.incoming = [{ op: "remote" }];

    const out = await host.update("PreferLocal");
    expect(out).toMatchObject({ status: "MERGED", version: "v1" });
    expect(host.baseVersion()).toBe("v1");
    // The checkpoint is untouched; the base's move is journalled beside it as the span the update applied, and the
    // pending log holds the rebased edits. A reopen rebuilds the new base from the two.
    expect(decoder.decode((await store.readSnapshot(store.projectSlot("proj")))!)).toBe(JSON.stringify({ elements: [] }));
    expect(JSON.parse(decoder.decode((await store.readSnapshot(`${store.projectSlot("proj")}#j1`))!))).toEqual({
      from: "v0",
      to: "v1",
      ops: [{ op: "remote" }],
    });
    expect(log.readAll().map((r) => JSON.parse(decoder.decode(r)))).toEqual([{ op: "remote" }]);
    expect(log.readHeader()?.baseVersion).toBe("v1");
    const reopened = makeHost(store, log, endpoint).host;
    await reopened.open();
    expect(reopened.baseVersion()).toBe("v1");
    expect(reopened.project()).toEqual(host.project());
  });

  // Encoding the whole merged project was nearly all of an update's cost on a large model (design ledger,
  // 2026-12-10), and nothing that called update read it; so it is opt-in. Run against two engines: one that leaves it
  // out of its replies when asked, as the transpiled engine does, and one that cannot, whose field the host must drop.
  // The first is what catches a host that returns the reply's project instead of reading project(): with the field
  // omitted there is nothing in the reply to return.
  for (const [engine, bundle] of [
    ["an engine that omits it", () => new LeanBundle()],
    ["an engine that cannot", () => new FakeBundle()],
  ] as const) {
    it(`update and resolve leave the whole project out unless asked, and read it fresh when asked (${engine})`, async () => {
      const endpoint = new FakeEndpoint();
      const engineBundle = bundle();
      const store = new MemoryWorkspaceStore();
      const pendingLog = new MemoryPendingLogStore();
      const host = new WorkspaceHost({ bundle: engineBundle, store, pendingLog, endpoint, projectId: "proj" });
      await host.open({ elements: [] }, "v0");
      await host.record([{ op: "local" }]);
      endpoint.head = "v1";
      endpoint.incoming = [{ op: "remote" }];
      const plain = await host.update("PreferLocal");
      expect(plain).toMatchObject({ status: "MERGED", version: "v1" });
      expect("mergedProject" in plain).toBe(false);

      endpoint.head = "v2";
      endpoint.incoming = [{ op: "remote2" }];
      const asked = await host.update("PreferLocal", { withProject: true });
      expect(asked).toMatchObject({ status: "MERGED", version: "v2" });
      expect((asked as { mergedProject?: unknown }).mergedProject).toEqual(host.project());

      endpoint.head = "v3";
      endpoint.incoming = [{ op: "remote3" }];
      expect(await host.update("AbortOnHardConflict")).toMatchObject({ status: "ABORTED" });
      const resolved = await host.resolve("PreferLocal");
      expect(resolved).toMatchObject({ status: "MERGED", version: "v3" });
      expect("mergedProject" in resolved).toBe(false);
      const again = await host.resolve("PreferLocal", { withProject: true });
      expect((again as { mergedProject?: unknown }).mergedProject).toEqual(host.project());
      // Reopened from its saved snapshot, the other way a host gets a session: the same, without being asked.
      const reopened = new WorkspaceHost({ bundle: engineBundle, store, pendingLog, endpoint, projectId: "proj" });
      await reopened.open();
      endpoint.head = "v4";
      endpoint.incoming = [{ op: "remote4" }];
      const afterReopen = await reopened.update("PreferLocal");
      expect(afterReopen).toMatchObject({ status: "MERGED", version: "v4" });
      expect("mergedProject" in afterReopen).toBe(false);
      if (engineBundle instanceof LeanBundle) {
        // The saving is the engine not encoding it at all, which the host's shape cannot show: ask the engine.
        expect(engineBundle.sessions.length).toBe(2);
        expect(engineBundle.sessions.every((s) => s.omit)).toBe(true);
      }
    });
  }

  it("previewUpdate is a dry run: reports the outcome without mutating the workspace", async () => {
    const { host, store, log, endpoint } = makeHost();
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "local" }]);
    endpoint.head = "v1";
    endpoint.incoming = [{ op: "remote" }];

    const snapshotBefore = decoder.decode((await store.readSnapshot(store.projectSlot("proj")))!);

    const preview = await host.previewUpdate("AbortOnHardConflict");
    expect(preview).toMatchObject({ status: "ABORTED", version: "v1", decisionCount: 1 });
    expect(preview.conflicts).toEqual([{ local: [{ op: "local" }], incoming: [{ op: "remote" }] }]);

    // nothing changed: base, pending, snapshot, and the (empty) conflict inbox are all as before.
    expect(host.baseVersion()).toBe("v0");
    expect(host.pending()).toEqual([{ op: "local" }]);
    expect(host.conflicts()).toEqual([]);
    expect(log.readHeader()?.baseVersion).toBe("v0");
    expect(decoder.decode((await store.readSnapshot(store.projectSlot("proj")))!)).toBe(snapshotBefore);
  });

  it("previewUpdate short-circuits to UP_TO_DATE at head (no fetch)", async () => {
    const { host, endpoint } = makeHost();
    await host.open({ elements: [] }, "v0");
    endpoint.head = "v0";
    expect(await host.previewUpdate("PreferLocal")).toEqual({ status: "UP_TO_DATE", version: "v0", decisionCount: 0, conflicts: [] });
  });

  it("surfaces the conflict inbox on an aborted update, then resolves it", async () => {
    const { host, store, log, endpoint } = makeHost();
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "local" }]);
    endpoint.head = "v1";
    endpoint.incoming = [{ op: "remote" }];

    const aborted = await host.update("AbortOnHardConflict");
    expect(aborted).toMatchObject({ status: "ABORTED", version: "v1" });
    expect(host.baseVersion()).toBe("v0"); // not rebased

    const inbox = host.conflicts() as Array<{ local: unknown[]; incoming: unknown[] }>;
    expect(inbox).toEqual([{ local: [{ op: "local" }], incoming: [{ op: "remote" }] }]);

    const resolved = await host.resolve("PreferIncoming");
    expect(resolved).toMatchObject({ status: "MERGED", version: "v1" });
    expect(host.baseVersion()).toBe("v1"); // rebased on resolve
    expect(host.conflicts()).toEqual([]); // inbox cleared
    // the resolve journalled the span the aborted update fetched, and rebased the pending log
    expect(log.readHeader()?.baseVersion).toBe("v1");
    expect(JSON.parse(decoder.decode((await store.readSnapshot(`${store.projectSlot("proj")}#j1`))!))).toEqual({
      from: "v0",
      to: "v1",
      ops: [{ op: "remote" }],
    });
    const reopened = makeHost(store, log, endpoint).host;
    await reopened.open();
    expect(reopened.project()).toEqual(host.project());
  });

  it("resolveKeepingTheirs hands the engine the IDs as JSON and rebases as resolve does", async () => {
    const asked: string[] = [];
    class KeepingBundle extends FakeBundle {
      override openSession(baseJson: string, projectId: string, baseVersion: string): WorkspaceSession {
        const session = super.openSession(baseJson, projectId, baseVersion) as FakeSession & WorkspaceSession;
        session.resolveKeepingTheirs = (idsJson: string) => {
          asked.push(idsJson);
          return session.resolve("PreferIncoming");
        };
        return session;
      }
    }
    const store = new MemoryWorkspaceStore();
    const log = new MemoryPendingLogStore();
    const endpoint = new FakeEndpoint();
    const host = new WorkspaceHost({ bundle: new KeepingBundle(), store, pendingLog: log, endpoint, projectId: "proj" });
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "local" }]);
    endpoint.head = "v1";
    endpoint.incoming = [{ op: "remote" }];
    expect(await host.update("AbortOnHardConflict")).toMatchObject({ status: "ABORTED" });
    expect(await host.resolveKeepingTheirs(["e1", "e2"])).toMatchObject({ status: "MERGED", version: "v1" });
    expect(asked).toEqual(['["e1","e2"]']);
    expect(host.baseVersion()).toBe("v1");
    expect(log.readHeader()?.baseVersion).toBe("v1");
  });

  it("resolveKeepingTheirs fails on an engine that resolves only by policy", async () => {
    const { host } = makeHost();
    await host.open({ elements: [] }, "v0");
    await expect(host.resolveKeepingTheirs(["e1"])).rejects.toThrow("only by policy");
  });

  it("conflicts is empty and resolve is UP_TO_DATE when nothing is pending", async () => {
    const { host } = makeHost();
    await host.open({ elements: [] }, "v0");
    expect(host.conflicts()).toEqual([]);
    expect(await host.resolve("PreferLocal")).toMatchObject({ status: "UP_TO_DATE", version: "v0" });
  });

  it("update short-circuits when already at head (no fetch, no flush)", async () => {
    const { host, endpoint } = makeHost();
    await host.open({ elements: [] }, "v0");
    endpoint.head = "v0";
    expect(await host.update("PreferLocal")).toEqual({ status: "UP_TO_DATE", version: "v0" });
  });

  it("commit sends the change package, confirms locally, and flushes", async () => {
    const { host, store, log, endpoint } = makeHost();
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "local" }]);

    const out = await host.commit("my message");
    expect(out.status).toBe("COMMITTED");
    // The commit body is the WireCodec envelope; the top-level log mirrors the change package's logMessage.
    const wireLog = { author: "browser", timestamp: null, message: "my message" };
    expect(endpoint.committed).toEqual({
      base: "v0",
      body: { operations: [{ op: "local" }], logMessage: wireLog },
      log: wireLog,
    });
    expect(host.hasPending()).toBe(false);
    expect(host.baseVersion()).toBe(out.version);
    expect(log.readAll()).toEqual([]); // cleared after commit
    expect(log.readHeader()?.baseVersion).toBe(out.version);
    void store;
  });

  describe("references to what the batch deletes", () => {
    /** The fake engine with a `scrubDeleted`: it finds `leftovers` once, records them, and then finds nothing. */
    class ScrubbingBundle extends FakeBundle {
      asked = 0;
      constructor(private leftovers: unknown[]) {
        super();
      }
      override openSession(baseJson: string, projectId: string, baseVersion: string): WorkspaceSession {
        const session = super.openSession(baseJson, projectId, baseVersion);
        (session as WorkspaceSession).scrubDeleted = () => {
          this.asked++;
          const found = this.leftovers;
          this.leftovers = [];
          session.recordAll(JSON.stringify(found));
          return JSON.stringify(found);
        };
        return session;
      }
    }
    const scrub = { op: "multiRef", element: "lib", feature: "items", isAdd: false, index: 1, values: ["gone"] };
    const hostOver = (bundle: FakeBundle, endpoint = new FakeEndpoint(), log = new MemoryPendingLogStore()) => ({
      host: new WorkspaceHost({ bundle, store: new MemoryWorkspaceStore(), pendingLog: log, endpoint, projectId: "proj" }),
      endpoint,
      log,
    });
    const logged = (log: MemoryPendingLogStore) => log.readAll().map((r) => JSON.parse(decoder.decode(r)) as unknown);

    it("are removed by the engine before the commit, and the removals are in the package the server gets", async () => {
      const { host, endpoint } = hostOver(new ScrubbingBundle([scrub]));
      await host.open({ elements: [] }, "v0");
      await host.record([{ op: "delete", element: "gone" }]);
      expect((await host.commit("m")).status).toBe("COMMITTED");
      expect(endpoint.committed!.body.operations).toEqual([{ op: "delete", element: "gone" }, scrub]);
    });

    it("are in the durable log before the server is asked, so a lost acknowledgement reopens with them", async () => {
      // The endpoint looks at the log at the moment the commit arrives: the removals have to be there already,
      // under a header that still names the old base, or a reopen after a lost ack would rebuild the batch short.
      const log = new MemoryPendingLogStore();
      const seen: { ops: unknown[]; base: string | null | undefined }[] = [];
      class Watching extends FakeEndpoint {
        override async commit(): Promise<never> {
          seen.push({ ops: logged(log), base: log.readHeader()?.baseVersion });
          throw new Error("the acknowledgement was lost");
        }
      }
      const bundle = new ScrubbingBundle([scrub]);
      const { host } = hostOver(bundle, new Watching(), log);
      await host.open({ elements: [] }, "v0");
      await host.record([{ op: "delete", element: "gone" }]);
      await expect(host.commit("m")).rejects.toThrow("the acknowledgement was lost");
      expect(seen).toEqual([{ ops: [{ op: "delete", element: "gone" }, scrub], base: "v0" }]);
      // And they stay pending with the delete they belong to: nothing was committed.
      expect(host.pending()).toEqual([{ op: "delete", element: "gone" }, scrub]);
      expect(logged(log)).toEqual([{ op: "delete", element: "gone" }, scrub]);
    });

    it("are asked for on every attempt and appended once: a retried commit does not log them twice", async () => {
      const bundle = new ScrubbingBundle([scrub]);
      const endpoint = new FakeEndpoint();
      endpoint.failNext = 1;
      const { host, log } = hostOver(bundle, endpoint);
      await host.open({ elements: [] }, "v0");
      await host.record([{ op: "delete", element: "gone" }]);
      await expect(host.commit("m")).rejects.toBeInstanceOf(ConflictError);
      expect(logged(log)).toEqual([{ op: "delete", element: "gone" }, scrub]);
      expect((await host.commit("m")).status).toBe("COMMITTED");
      expect(bundle.asked).toBe(2);
      expect(endpoint.committed!.body.operations).toEqual([{ op: "delete", element: "gone" }, scrub]);
    });

    it("costs a clean batch nothing: no append when the engine finds none", async () => {
      const log = new MemoryPendingLogStore();
      const { host } = hostOver(new ScrubbingBundle([]), new FakeEndpoint(), log);
      await host.open({ elements: [] }, "v0");
      await host.record([{ op: "local" }]);
      let appends = 0;
      const append = log.append.bind(log);
      log.append = (record) => {
        appends++;
        append(record);
      };
      await host.commit("m");
      expect(appends).toBe(0);
    });

    it("are not asked of an engine that cannot answer: the batch goes as the app wrote it", async () => {
      const { host, endpoint } = hostOver(new FakeBundle());
      await host.open({ elements: [] }, "v0");
      await host.record([{ op: "delete", element: "gone" }]);
      await host.commit("m");
      expect(endpoint.committed!.body.operations).toEqual([{ op: "delete", element: "gone" }]);
    });
  });

  it("commit is a no-op on a clean workspace", async () => {
    const { host, endpoint } = makeHost();
    await host.open({ elements: [] }, "v0");
    expect(await host.commit("x")).toEqual({ status: "NOTHING_TO_COMMIT", version: "v0" });
    expect(endpoint.committed).toBeNull();
  });
});

describe("WorkspaceHost — commit idempotency token (spec §14.3)", () => {
  it("mints a token, persists it write-ahead, sends it as the idempotency key, and clears it on success", async () => {
    const { host, log, endpoint } = makeHost(undefined, undefined, undefined, tokenSequence());
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "a" }]);
    await host.commit("m");
    expect(endpoint.keys).toEqual(["tok-1"]); // the durable token rode along as X-Idempotency-Key
    expect(log.readHeader()?.commitToken).toBeNull(); // cleared on the confirmed commit
  });

  it("reuses the SAME token across a rejected retry (the server never recorded a rejected commit)", async () => {
    const { host, endpoint } = makeHost(undefined, undefined, undefined, tokenSequence());
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "a" }]);
    endpoint.failNext = 1;
    await expect(host.commit("m")).rejects.toThrow("stale base"); // first attempt fails — token kept
    await host.commit("m"); // retry
    expect(endpoint.keys).toEqual(["tok-1", "tok-1"]); // exactly-once: the retry dedups to the same key
  });

  it("mints a FRESH token for the next batch after a confirmed commit", async () => {
    const { host, endpoint } = makeHost(undefined, undefined, undefined, tokenSequence());
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "a" }]);
    await host.commit("first");
    await host.record([{ op: "b" }]);
    await host.commit("second");
    expect(endpoint.keys).toEqual(["tok-1", "tok-2"]);
  });

  it("recovers the durable token across a restart and reuses it (no re-mint)", async () => {
    const store = new MemoryWorkspaceStore();
    const log = new MemoryPendingLogStore();
    const first = makeHost(store, log, new FakeEndpoint(), tokenSequence());
    await first.host.open({ elements: [] }, "v0");
    await first.host.record([{ op: "a" }]);
    first.endpoint.failNext = 1;
    await expect(first.host.commit("m")).rejects.toThrow(); // token tok-1 is now durable in the header
    expect(log.readHeader()?.commitToken).toBe("tok-1");

    // A fresh host over the SAME durable stores (a reload after the lost ack) must reuse the recovered token, not mint.
    const second = makeHost(store, log, new FakeEndpoint(), () => "tok-FRESH");
    await second.host.open();
    await second.host.commit("m");
    expect(second.endpoint.keys).toEqual(["tok-1"]); // the recovered token, NOT "tok-FRESH"
  });

  it("normalizes away a lingering token over empty pending on recovery (crash between clearing pending and token)", async () => {
    const store = new MemoryWorkspaceStore();
    const log = new MemoryPendingLogStore();
    const first = makeHost(store, log, new FakeEndpoint(), tokenSequence());
    await first.host.open({ elements: [] }, "v0");
    await first.host.record([{ op: "a" }]);
    await first.host.commit("m"); // pending cleared, token cleared, snapshot persisted
    // Simulate a crash between clearing the pending log and clearing the token: an empty log with a lingering token.
    log.writeHeader({ projectId: "proj", baseVersion: "v2", commitToken: "stale" });

    const second = makeHost(store, log, new FakeEndpoint(), () => "tok-FRESH");
    await second.host.open(); // empty pending + a token → normalize the token to null
    await second.host.record([{ op: "b" }]);
    await second.host.commit("m");
    expect(second.endpoint.keys).toEqual(["tok-FRESH"]); // a fresh token, not the stale "stale"
  });
});

describe("WorkspaceHost — commitWithRebase (commit-first optimistic push, spec §7.1)", () => {
  it("commits first on a clean base and reports phase \"commit\" — no update round-trip precedes the commit", async () => {
    const { host, endpoint } = makeHost();
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "local" }]);

    const out = await host.commitWithRebase("m");
    expect(out).toEqual({ phase: "commit", commit: { status: "COMMITTED", version: host.baseVersion() } });
    // Commit-FIRST: the very first server call is the commit, not a headOf/getChanges reconcile — this ordering is what
    // lets the durable idempotency token dedup our own already-committed change before an update could double-apply it.
    expect(endpoint.calls[0]).toBe("commit");
    expect(endpoint.calls).toEqual(["commit"]);
    expect(host.hasPending()).toBe(false);
  });

  it("returns phase \"commit\" for nothing-to-commit without touching the server", async () => {
    const { host, endpoint } = makeHost();
    await host.open({ elements: [] }, "v0");
    expect(await host.commitWithRebase("m")).toEqual({ phase: "commit", commit: { status: "NOTHING_TO_COMMIT", version: "v0" } });
    expect(endpoint.calls).toEqual([]);
  });

  it("rebases on a stale base: commit → ConflictError → update → retry commit → phase \"commit\"", async () => {
    const { host, endpoint } = makeHost();
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "local" }]);
    endpoint.failNext = 1; // first commit rejects: the server head has advanced under us
    endpoint.head = "v1";
    endpoint.incoming = [{ op: "remote" }];

    const out = await host.commitWithRebase("m", "PreferLocal");
    expect(out.phase).toBe("commit");
    expect(out).toMatchObject({ phase: "commit", commit: { status: "COMMITTED" } });
    // The failed commit came first, then the reconcile (headOf + getChanges), then the successful retry commit.
    expect(endpoint.calls).toEqual(["commit", "headOf", "getChanges", "commit"]);
    expect(host.baseVersion()).toBe(out.phase === "commit" ? out.commit.version : "");
    expect(host.hasPending()).toBe(false);
  });

  it("stops at phase \"update\" when the rebase aborts on a hard conflict (caller resolves, then calls again)", async () => {
    const { host, endpoint } = makeHost();
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "local" }]);
    endpoint.failNext = 1;
    endpoint.head = "v1";
    endpoint.incoming = [{ op: "remote" }];

    const out = await host.commitWithRebase("m", "AbortOnHardConflict");
    expect(out).toMatchObject({ phase: "update", update: { status: "ABORTED", version: "v1" } });
    expect(host.baseVersion()).toBe("v0"); // not rebased — the local edits still sit on the old base
    expect(host.conflicts()).toEqual([{ local: [{ op: "local" }], incoming: [{ op: "remote" }] }]);
    // Then the caller resolves and calls commitWithRebase again — this time it commits on the rebased base.
    const resumed = await host.resolve("PreferLocal");
    expect(resumed).toMatchObject({ status: "MERGED", version: "v1" });
    const out2 = await host.commitWithRebase("m", "AbortOnHardConflict");
    expect(out2).toMatchObject({ phase: "commit", commit: { status: "COMMITTED" } });
  });

  it("reuses the same idempotency token across the rebase (exactly-once on ack-loss recovery)", async () => {
    const { host, endpoint } = makeHost(undefined, undefined, undefined, tokenSequence());
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "local" }]);
    endpoint.failNext = 1;
    endpoint.head = "v1";
    endpoint.incoming = [{ op: "remote" }];

    await host.commitWithRebase("m", "PreferLocal");
    // Both commit attempts carried the SAME durable token: the server dedups our own change instead of appending twice.
    expect(endpoint.keys).toEqual(["tok-1", "tok-1"]);
  });
});

describe("WorkspaceHost over the worker runtime", () => {
  it("serves the SDK verbs, mutations under the write lock and reads without", async () => {
    const locks = new SerializingLocks();
    const { host, endpoint } = makeHost();
    const [main, worker] = loopback();
    serveEngine(worker, createWorkspaceHostEngine(host), {
      mutatingMethods: WORKSPACE_HOST_MUTATING_METHODS,
      workspaceId: "proj",
      locks,
    });
    const client = new WorkspaceClient(main);

    await client.call("open", { elements: [] }, "v0");
    await client.call("record", [{ op: "a" }]);
    endpoint.head = "v1";
    endpoint.incoming = [{ op: "r" }];
    await client.call("update", "PreferLocal");
    await client.call("commit", "msg");
    expect(locks.log.filter((e) => e === "acquire:vellum:writer:proj")).toHaveLength(4); // open, record, update, commit

    locks.log.length = 0;
    expect(await client.call("baseVersion")).toBeTypeOf("string");
    await client.call("project");
    await client.call("pending");
    await client.call("hasPending");
    expect(locks.log).toEqual([]); // reads never lock
  });

  it("drives commitWithRebase through the RPC channel under the write lock (rebase on a stale base)", async () => {
    const locks = new SerializingLocks();
    const { host, endpoint } = makeHost();
    const [main, worker] = loopback();
    serveEngine(worker, createWorkspaceHostEngine(host), {
      mutatingMethods: WORKSPACE_HOST_MUTATING_METHODS,
      workspaceId: "proj",
      locks,
    });
    const client = new WorkspaceClient(main);

    await client.call("open", { elements: [] }, "v0");
    await client.call("record", [{ op: "local" }]);
    endpoint.failNext = 1; // first commit rejects (stale base): the server advanced under us
    endpoint.head = "v1";
    endpoint.incoming = [{ op: "remote" }];

    locks.log.length = 0;
    // The commit-first loop crosses the worker boundary: commit → ConflictError → update → retry, all in one RPC call.
    const out = await client.call<{ phase: string; commit?: { status: string } }>("commitWithRebase", "msg", "PreferLocal");
    expect(out).toMatchObject({ phase: "commit", commit: { status: "COMMITTED" } });
    // A single logical mutation — the whole rebase runs inside ONE write-lock acquisition (not one per inner verb).
    expect(locks.log.filter((e) => e === "acquire:vellum:writer:proj")).toHaveLength(1);
    expect(await client.call("hasPending")).toBe(false);
  });
});

describe("WorkspaceHost — locked sync (spec §7.3)", () => {
  /**
   * The lock brackets **both** steps, which is the whole difference from the unlocked `sync`.
   *
   * `WorkspaceFacade.sync` runs update-then-commit as two separate worker calls, so another client can land a commit
   * between them and nothing notices. Asserting the call *order* is what pins that this one does not: acquire before
   * the update, release after the commit, with nothing outside the bracket.
   */
  it("holds the server lock across the update and the commit, and releases it after", async () => {
    const endpoint = new LockingEndpoint();
    const { host } = makeHost(new MemoryWorkspaceStore(), new MemoryPendingLogStore(), endpoint);
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "add" }]);

    const out = await host.syncLocked("locked save");

    expect(out.phase).toBe("commit");
    expect(endpoint.calls[0]).toBe("acquireLock");
    expect(endpoint.calls[endpoint.calls.length - 1]).toBe("releaseLock");
    expect(endpoint.calls).toContain("commit");
    expect(endpoint.heldBy).toBeNull(); // released, not leaked — a leaked lease blocks the project until it expires
  });

  /** The lock is released even when the update aborts on a hard conflict, and nothing is committed. */
  it("releases the lock when a hard conflict stops it before the commit", async () => {
    const endpoint = new LockingEndpoint();
    endpoint.head = "v9";
    endpoint.incoming = [{ op: "conflict" }];
    const { host } = makeHost(new MemoryWorkspaceStore(), new MemoryPendingLogStore(), endpoint);
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "conflict" }]); // the FakeBundle reports a conflict for a matching incoming op

    const out = await host.syncLocked("locked save", "AbortOnHardConflict");

    expect(out.phase).toBe("update");
    expect(endpoint.calls).not.toContain("commit");
    expect(endpoint.heldBy).toBeNull(),
      "a lock held past an aborted update blocks the project for the whole lease, for nothing";
  });

  /**
   * A sync that outlives its lease says so, rather than passing on "the project is locked".
   *
   * Inside the lock this client *is* the owner, so a LOCKED refusal has exactly one cause. The distinction matters
   * because the two need different work: an ordinary lock refusal means wait, and this means the merge was computed
   * against a project this client no longer owned and has to be redone.
   */
  it("names a lost lease instead of reporting a generic lock", async () => {
    const endpoint = new LockingEndpoint();
    endpoint.loseLeaseAfterRenewals = 1; // the first heartbeat finds the project gone
    endpoint.stallMillis = 60; // a section slow enough that a heartbeat lands inside it, as a real one would
    const host = new WorkspaceHost({
      bundle: new FakeBundle(),
      store: new MemoryWorkspaceStore(),
      pendingLog: new MemoryPendingLogStore(),
      endpoint,
      projectId: "proj",
      leaseRenewalMillis: 5,
    });
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "add" }]);

    const lost = await host.syncLocked("locked save").catch((error: unknown) => error);

    expect(lost).toBeInstanceOf(LeaseExpiredError);
    expect((lost as LeaseExpiredError).heldForMillis).toBeGreaterThan(0);
    expect(endpoint.renewals).toBeGreaterThan(0); // vacuous otherwise: no heartbeat, no lease to lose
    expect(endpoint.calls).toContain("releaseLock"); // released even on the failure path
  });

  /** An endpoint that cannot take the lock is refused outright, not silently run unlocked. */
  it("refuses to run unlocked against an endpoint with no lock verbs", async () => {
    const { host } = makeHost(); // the plain FakeEndpoint has no acquireLock
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "add" }]);

    await expect(host.syncLocked("locked save")).rejects.toThrow(/needs an endpoint that can take the server/);
  });

  /** The verb is served over the worker RPC and runs under the write lock, like every other mutation. */
  it("is a mutating host verb, so it runs under the cross-tab write lock", () => {
    expect(WORKSPACE_HOST_MUTATING_METHODS).toContain("syncLocked");
  });
});

/**
 * The optimistic push's waiting, which for a long time was not waiting at all.
 *
 * `commitWithRebase` retried a refused commit 64 times with no delay between attempts. Every attempt re-reads head
 * and re-merges, so all the contenders re-ask the instant whichever peer won the race lands — measured on the Java
 * tier at 100 clients on one project, that shape left 98 of 100 landing nothing. The guard that closed the same
 * defect across seven Java call sites (`RebaseLoopsWaitTest`) scans `.java` only and could not see this one.
 */
describe("WorkspaceHost — the optimistic push waits between attempts", () => {
  /** Records every delay it was asked to wait, and returns immediately, so a schedule can be asserted not endured. */
  function recordingSleeper() {
    const waits: number[] = [];
    return { waits, sleep: async (ms: number) => void waits.push(ms) };
  }

  /** A clock that only advances when a wait is taken, so a deadline is reached deterministically. */
  function fakeClock(start = 0) {
    let millis = start;
    return { now: () => millis, advance: (by: number) => (millis += by) };
  }

  function hostWith(endpoint: FakeEndpoint, retry: SyncRetry) {
    return new WorkspaceHost({
      bundle: new FakeBundle(),
      store: new MemoryWorkspaceStore(),
      pendingLog: new MemoryPendingLogStore(),
      endpoint,
      projectId: "proj",
      retry,
    });
  }

  /** The load-bearing claim: a refused attempt is followed by a wait, and the wait grows. */
  it("backs off between refused attempts instead of re-asking immediately", async () => {
    const sleeper = recordingSleeper();
    const endpoint = new FakeEndpoint();
    endpoint.failNext = 3;
    const host = hostWith(endpoint, SyncRetry.defaults({ sleep: sleeper.sleep, random: () => 0 }));
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "add" }]);

    const out = await host.commitWithRebase("push");

    expect(out.phase).toBe("commit");
    expect(sleeper.waits.length).toBe(3); // one per refusal, and not one per success
    // With jitter pinned to zero the schedule is exactly the doubling: 5, 10, 20.
    expect(sleeper.waits).toEqual([5, 10, 20]);
  });

  /** Jitter is what keeps clients refused at the same moment from waking at the same moment and colliding again. */
  it("spreads the wait with jitter, up to double the backoff", async () => {
    const sleeper = recordingSleeper();
    const endpoint = new FakeEndpoint();
    endpoint.failNext = 2;
    const host = hostWith(endpoint, SyncRetry.defaults({ sleep: sleeper.sleep, random: () => 1 }));
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "add" }]);

    await host.commitWithRebase("push");

    // random() = 1 is the top of the jitter range: the delay is the backoff plus itself, not the backoff alone.
    expect(sleeper.waits).toEqual([10, 20]);
  });

  /**
   * A held lock is not a stale base, and the difference is a round trip per attempt.
   *
   * The head has not moved, so an update returns `UP_TO_DATE` and changes nothing — and it cannot release someone
   * else's lock. Only the wait helps. This is the distinction `ConflictError.reason` exists for; before it, both
   * refusals were one untagged 409 and this loop had to answer them identically.
   */
  it("waits without updating when the refusal is another client's lock", async () => {
    const sleeper = recordingSleeper();
    const endpoint = new FakeEndpoint();
    endpoint.failNext = 2;
    endpoint.failReason = "locked";
    const host = hostWith(endpoint, SyncRetry.defaults({ sleep: sleeper.sleep, random: () => 0 }));
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "add" }]);

    const out = await host.commitWithRebase("push");

    expect(out.phase).toBe("commit");
    expect(sleeper.waits.length).toBe(2); // it still waited — the wait is the only thing that helps
    expect(endpoint.calls.filter((c) => c === "headOf")).toEqual([]); // …and never re-read a head that had not moved
  });

  /** An untagged 409 is a stale base: the remedy is merely wasteful, not wrong, if it turns out to have been a lock. */
  it("still updates when the refusal carries no reason", async () => {
    const endpoint = new FakeEndpoint();
    endpoint.failNext = 1;
    const host = hostWith(endpoint, SyncRetry.defaults({ sleep: async () => {}, random: () => 0 }));
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "add" }]);

    await host.commitWithRebase("push");

    expect(endpoint.calls).toContain("headOf"); // it reconciled before retrying, as a stale base requires
  });

  /** Two 409s are not contention at all, and looping on them burns a budget against an answer that will not change. */
  it("propagates a conflict no amount of waiting or updating can resolve", async () => {
    for (const reason of ["already-exists", "last-admin"] as const) {
      const sleeper = recordingSleeper();
      const endpoint = new FakeEndpoint();
      endpoint.failNext = 99;
      endpoint.failReason = reason;
      const host = hostWith(endpoint, SyncRetry.defaults({ sleep: sleeper.sleep }));
      await host.open({ elements: [] }, "v0");
      await host.record([{ op: "add" }]);

      const thrown = await host.commitWithRebase("push").catch((error: unknown) => error);

      expect(thrown).toBeInstanceOf(ConflictError);
      expect((thrown as ConflictError).reason).toBe(reason);
      expect(sleeper.waits).toEqual([]); // it did not wait even once for something a wait cannot fix
    }
  });

  /**
   * After a model upgrade no changes lead from an old version to the head, and the server says so. The replica stays
   * where it was, with its edits: the update, the preview and the commit loop all report it, and none of them retries.
   */
  it("reports a model upgrade once, from every path that catches up, and keeps the replica and its edits", async () => {
    class UpgradedEndpoint extends FakeEndpoint {
      updates = 0;
      async update(): Promise<{ version: string; operations: unknown }> {
        this.updates += 1;
        throw new ConflictError("the project was upgraded; check it out again", 409, "model-upgraded");
      }
    }
    const sleeper = recordingSleeper();
    const endpoint = new UpgradedEndpoint();
    endpoint.failNext = 99; // a commit from the old version is a stale base, which sends the loop to update
    const host = hostWith(endpoint, SyncRetry.defaults({ sleep: sleeper.sleep }));
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "add" }]);

    for (const attempt of [
      () => host.update("PreferLocal"),
      () => host.previewUpdate("PreferLocal"),
      () => host.commitWithRebase("push"),
    ]) {
      const thrown = await attempt().catch((error: unknown) => error);
      expect(thrown).toBeInstanceOf(ConflictError);
      expect((thrown as ConflictError).reason).toBe("model-upgraded");
    }
    expect(endpoint.updates).toBe(3); // one each: asking again gives the same answer
    expect(sleeper.waits).toEqual([]);
    expect(endpoint.calls).not.toContain("getChanges"); // the raw changes would not join up
    expect(await host.baseVersion()).toBe("v0");
    expect(await host.hasPending()).toBe(true);
  });

  /** An endpoint whose project was upgraded: no update leads to the head from any version before it. */
  class UpgradedProject extends FakeEndpoint {
    updates = 0;
    override checkoutState = {
      project: { elements: [{ id: "book", name: "EMF" }, { id: "shelf" }] } as unknown,
      version: "v2",
    };
    async update(_p: string, _b: string, base: string): Promise<{ version: string; operations: unknown }> {
      this.updates += 1;
      if (base !== this.checkoutState.version) {
        throw new ConflictError("the project was upgraded; check it out again", 409, "model-upgraded");
      }
      return { version: base, operations: [] };
    }
  }

  /** With nothing uncommitted there is nothing to lose, so the replica takes the project again by itself, and says so. */
  it("reloads a clean replica across a model upgrade, durably, and marks the outcome", async () => {
    const store = new MemoryWorkspaceStore();
    const log = new MemoryPendingLogStore();
    const endpoint = new UpgradedProject();
    const { host } = makeHost(store, log, endpoint);
    await host.open({ elements: [{ id: "book", title: "EMF" }] }, "v0");

    const out = await host.update("AbortOnHardConflict");

    expect(out).toEqual({ status: "MERGED", version: "v2", decisionCount: 0, mergedPending: [], reloaded: true });
    expect(host.baseVersion()).toBe("v2");
    expect((host.project() as { base: unknown }).base).toEqual(endpoint.checkoutState.project);
    expect(await host.update("PreferLocal")).toEqual({ status: "UP_TO_DATE", version: "v2" });

    // what a reload of the page finds is the upgraded project, not the old one
    const reopened = makeHost(store, log, endpoint);
    await reopened.host.open();
    expect(reopened.host.baseVersion()).toBe("v2");
    expect((reopened.host.project() as { base: unknown }).base).toEqual(endpoint.checkoutState.project);
    expect(endpoint.checkouts).toBe(1);

    // and work goes on: the next edit commits onto the upgraded version
    await reopened.host.record([{ op: "edit" }]);
    expect((await reopened.host.commit("after")).status).toBe("COMMITTED");
    expect(endpoint.committed?.base).toBe("v2");
  });

  it("names every element, and those that are gone, when a reload is asked for its changes", async () => {
    class PlainBundle extends FakeBundle {
      override openSession(baseJson: string, projectId: string, version: string): WorkspaceSession {
        const session = super.openSession(baseJson, projectId, version);
        session.project = () => baseJson; // the real engine's shape: the elements themselves
        return session;
      }
    }
    const endpoint = new UpgradedProject();
    const host = new WorkspaceHost({
      bundle: new PlainBundle(), store: new MemoryWorkspaceStore(), pendingLog: new MemoryPendingLogStore(), endpoint, projectId: "proj",
    });
    await host.open({ elements: [{ id: "book" }, { id: "dropped" }] }, "v0");

    const out = await host.update("PreferLocal", { withChanges: true, withProject: true });

    expect(out.changes).toEqual({ elements: (endpoint.checkoutState.project as { elements: unknown[] }).elements, absent: ["dropped"] });
    expect(out.mergedProject).toEqual(endpoint.checkoutState.project);
  });

  it("previews the reload without doing it", async () => {
    const endpoint = new UpgradedProject();
    const { host } = makeHost(undefined, undefined, endpoint);
    await host.open({ elements: [] }, "v0");

    expect(await host.previewUpdate("PreferLocal")).toEqual({
      status: "MERGED", version: "v2", decisionCount: 0, conflicts: [],
      mergedProject: endpoint.checkoutState.project, mergedPending: [], reloaded: true,
    });
    expect(host.baseVersion()).toBe("v0");
  });

  it("leaves the replica as it was when the reload's checkout fails, and reloads on the next update", async () => {
    const endpoint = new UpgradedProject();
    const { host } = makeHost(undefined, undefined, endpoint);
    await host.open({ elements: ["old"] }, "v0");
    const checkout = endpoint.checkout.bind(endpoint);
    endpoint.checkout = async () => { throw new TypeError("offline"); };

    await expect(host.update("PreferLocal")).rejects.toThrow("offline");
    expect(host.baseVersion()).toBe("v0");

    endpoint.checkout = checkout;
    expect(await host.update("PreferLocal")).toMatchObject({ version: "v2", reloaded: true });
  });

  /** An edit made while the project was being fetched is an edit like any other: the reload must not take it away. */
  it("does not reload over an edit made while it was fetching the project", async () => {
    const endpoint = new UpgradedProject();
    const { host } = makeHost(undefined, undefined, endpoint);
    await host.open({ elements: ["old"] }, "v0");
    const checkout = endpoint.checkout.bind(endpoint);
    endpoint.checkout = async () => {
      await host.record([{ op: "typed meanwhile" }]);
      return checkout();
    };

    const thrown = await host.update("PreferLocal").catch((error: unknown) => error);

    expect((thrown as ConflictError).reason).toBe("model-upgraded");
    expect(host.baseVersion()).toBe("v0");
    expect(host.pending()).toEqual([{ op: "typed meanwhile" }]);
  });

  /** The way out for a user who gives the edits up: discard them, and the next update reloads. */
  it("reloads after a revert of the edits that held it back", async () => {
    const endpoint = new UpgradedProject();
    const { host } = makeHost(undefined, undefined, endpoint);
    await host.open({ elements: [] }, "v0");
    await host.record([{ op: "add" }]);
    await expect(host.update("PreferLocal")).rejects.toThrow("upgraded");
    expect(endpoint.checkouts).toBe(0); // refused before a whole project is fetched for nothing
    await host.revert();
    expect(await host.update("PreferLocal")).toMatchObject({ version: "v2", reloaded: true });
  });

  /**
   * The base moves in memory before it is saved, so a save that fails (storage full, say) leaves the two apart. The
   * next sync must then not journal only its own step: an entry from the saved version to the new one that lacks the
   * step in between rebuilds a base no version ever had.
   */
  it("saves the whole base after a save that failed, rather than a journal with a step missing", async () => {
    const store = new MemoryWorkspaceStore();
    const log = new MemoryPendingLogStore();
    const { host, endpoint } = makeHost(store, log);
    await host.open({ elements: [] }, "v0");
    endpoint.head = "v1";
    endpoint.incoming = [{ op: "first" }];
    const write = store.writeSnapshot.bind(store);
    store.writeSnapshot = async () => { throw new Error("QuotaExceededError"); };
    await expect(host.update("PreferIncoming")).rejects.toThrow("QuotaExceededError");

    // An edit meanwhile is refused while nothing can be saved, and what is stored still opens, at the version it holds.
    await expect(host.record([{ op: "edit" }])).rejects.toThrow("QuotaExceededError");
    const meanwhile = makeHost(store, log);
    await meanwhile.host.open();
    expect(meanwhile.host.baseVersion()).toBe("v0");
    store.writeSnapshot = write;

    endpoint.head = "v2";
    endpoint.incoming = [{ op: "second" }];
    await host.update("PreferIncoming");
    const live = (host.project() as { base: unknown }).base;

    const reopened = makeHost(store, log);
    await reopened.host.open();
    expect(reopened.host.baseVersion()).toBe("v2");
    expect((reopened.host.project() as { base: unknown }).base).toEqual(live);
  });

  /**
   * The budget is a duration, not a count — the second finding behind the Java `SyncRetry`.
   *
   * An attempt cap is calibrated against how long an attempt takes, which is a property of the datastore rather than
   * of the client: the old cap of 64 was ample against an in-memory server and would silently drop commits against a
   * durable one. So this asserts *both* halves — the loop stops on elapsed time, and how many attempts that buys is
   * a consequence of the deadline rather than a constant. A caller who can wait a minute gets well past 64.
   */
  it("bounds the loop by elapsed time, not by a number of attempts", async () => {
    async function giveUp(deadlineMillis: number) {
      const clock = fakeClock();
      const endpoint = new FakeEndpoint();
      endpoint.failNext = Number.MAX_SAFE_INTEGER; // never converges: the budget is the only thing that can end this
      endpoint.failReason = "locked"; // a pure wait loop, so each attempt costs exactly one pause
      const host = hostWith(
        endpoint,
        SyncRetry.defaults({ deadlineMillis, sleep: async (ms) => void clock.advance(ms), now: clock.now, random: () => 0 }),
      );
      await host.open({ elements: [] }, "v0");
      await host.record([{ op: "add" }]);
      const thrown = await host.commitWithRebase("push").catch((error: unknown) => error);
      return { thrown, host };
    }

    const short = await giveUp(5_000);
    expect(short.thrown).toBeInstanceOf(SyncNotConvergedError);
    expect((short.thrown as SyncNotConvergedError).elapsedMillis).toBeGreaterThanOrEqual(5_000);
    expect((short.thrown as SyncNotConvergedError).message).toMatch(/did not converge/);
    expect(await short.host.hasPending()).toBe(true); // nothing committed, and the work intact for the next push

    // The same code, a longer deadline: attempts are bought with time, so the count is not a property of the loop.
    const patient = await giveUp(60_000);
    expect((patient.thrown as SyncNotConvergedError).attempts).toBeGreaterThan(64); // the old cap stopped here
    expect((patient.thrown as SyncNotConvergedError).attempts).toBeGreaterThan(
      (short.thrown as SyncNotConvergedError).attempts,
    );
  });
});

describe("WorkspaceHost — drift detection against the server (option C, browser side)", () => {
  /**
   * The route-parity gap this closes read, for most of its life: *calling this route without a local digest to
   * compare against would fetch an answer the browser cannot use*. The browser can compute one now, so what these
   * tests pin is not that the call happens but that its **three outcomes stay three**.
   */
  it("agrees when the server's digest matches the locally computed one", async () => {
    const { host, endpoint } = makeHost();
    await host.open("v0");
    endpoint.serverDigest = host.baseDigest();

    const check = await host.verifyAgainstServer();

    expect(check.status).toBe("agreed");
    expect(check.local).toBe(check.remote);
    expect(check.version).toBe(host.baseVersion());
  });

  it("reports drift, and carries both digests so the report can be acted on", async () => {
    const { host, endpoint } = makeHost();
    await host.open("v0");
    endpoint.serverDigest = "fake:deadbeef";

    const check = await host.verifyAgainstServer();

    expect(check.status).toBe("drifted");
    expect(check.remote).toBe("fake:deadbeef");
    expect(check.local).not.toBe(check.remote);
  });

  /**
   * **The assertion that keeps the whole thing honest.** Option B stores a digest only where a snapshot lands, so
   * a server with none for this version is the common case rather than an error — and folding that into "agreed"
   * would make the detector report success for versions it never checked. A check that did not run must not look
   * like a check that found nothing wrong, which is the failure this feature exists to prevent; reproducing it in
   * the feature's own result type would be the quietest possible way to do so.
   */
  it("reports unverified — not agreed — when the server holds no digest for the version", async () => {
    const { host, endpoint } = makeHost();
    await host.open("v0");
    endpoint.serverDigest = null;

    const check = await host.verifyAgainstServer();

    expect(check.status).toBe("unverified");
    expect(check.remote).toBeNull();
    expect(check.local).not.toBe("");
  });

  /**
   * Pending work must not make an honest client look drifted.
   *
   * <p>The digest is taken over the **base** state, not the working project: the working project is base plus
   * uncommitted local edits, which the server has never seen, so digesting that would report drift on every
   * workspace with pending work. A detector that cries wolf on the normal case gets switched off, and then
   * nothing is looking at all.
   */
  it("ignores uncommitted local edits, which the server has never seen", async () => {
    const { host, endpoint } = makeHost();
    await host.open("v0");
    const beforeEdits = host.baseDigest();
    await host.record([{ op: "attribute", element: "e", feature: "f", oldValue: null, newValue: "local" }]);

    expect(host.hasPending()).toBe(true);
    expect(host.baseDigest()).toBe(beforeEdits);

    endpoint.serverDigest = beforeEdits;
    expect((await host.verifyAgainstServer()).status).toBe("agreed");
  });
});

/** A fake engine that cannot replay a journal, as an engine built before `advanceBase` cannot. */
class NoReplayBundle extends FakeBundle {
  override openSession(baseJson: string, projectId: string, baseVersion: string): WorkspaceSession {
    const session = super.openSession(baseJson, projectId, baseVersion) as FakeSession & { advanceBase?: unknown };
    Object.defineProperty(session, "advanceBase", { value: undefined });
    return session;
  }
}

describe("the base snapshot journal", () => {
  const slot = (store: MemoryWorkspaceStore) => store.projectSlot("proj");
  async function entries(store: MemoryWorkspaceStore): Promise<unknown[]> {
    const out: unknown[] = [];
    for (let n = 1; ; n++) {
      const bytes = await store.readSnapshot(entrySlot(slot(store), n));
      if (bytes === null) return out;
      out.push(JSON.parse(decoder.decode(bytes)));
    }
  }
  const reopen = async (store: MemoryWorkspaceStore, log: MemoryPendingLogStore, endpoint: FakeEndpoint, bundle = new FakeBundle()) => {
    const host = new WorkspaceHost({ bundle, store, pendingLog: log, endpoint, projectId: "proj" });
    await host.open();
    return host;
  };
  // A checkpoint large enough that a handful of entries stays under a quarter of it, so a reopen does not fold.
  const largeBase = { elements: Array.from({ length: 400 }, (_, i) => `element-${i}`) };

  it("rebuilds the base after updates, a commit, a revert and a resolve, journalling each move and nothing else", async () => {
    const { host, store, log, endpoint } = makeHost();
    await host.open(largeBase, "v0");
    await host.record([{ op: "a" }]);
    endpoint.head = "h1";
    endpoint.incoming = [{ op: "r1" }];
    await host.update("PreferLocal");
    await host.commit("one");
    await host.record([{ op: "b" }]);
    await host.revert(); // the base does not move: no entry
    await host.record([{ op: "c" }]);
    endpoint.head = "h2";
    endpoint.incoming = [{ op: "r2" }];
    expect(await host.update("AbortOnHardConflict")).toMatchObject({ status: "ABORTED" });
    await host.resolve("PreferLocal");
    await host.record([{ op: "d" }]);

    expect((await entries(store)).map((e) => (e as { from: string; to: string }).from + "→" + (e as { to: string }).to))
      .toEqual(["v0→h1", "h1→v2", "v2→h2"]);
    const reopened = await reopen(store, log, endpoint);
    expect(reopened.baseVersion()).toBe(host.baseVersion());
    expect(reopened.project()).toEqual(host.project());
    expect(reopened.pending()).toEqual(host.pending());
    expect(await entries(store)).toHaveLength(3); // small beside the checkpoint: not folded

    // …and the reopened host keeps journalling from where the durable state left off.
    endpoint.head = "h3";
    endpoint.incoming = [{ op: "r3" }];
    await reopened.update("PreferLocal");
    expect(await entries(store)).toHaveLength(4);
    expect((await reopen(store, log, endpoint)).project()).toEqual(reopened.project());
  });

  it("folds a long journal into a labelled checkpoint on reopen, and reopens the same after it", async () => {
    const { host, store, log, endpoint } = makeHost();
    await host.open({ elements: [] }, "v0"); // a tiny checkpoint: one entry is already more than a quarter of it
    endpoint.head = "h1";
    endpoint.incoming = [{ op: "r1" }];
    await host.update("PreferLocal");
    expect(await entries(store)).toHaveLength(1);
    const folded = await reopen(store, log, endpoint);
    expect(await entries(store)).toEqual([]);
    expect(decoder.decode((await store.readSnapshot(slot(store)))!).startsWith('{"journalCheckpoint":"h1"')).toBe(true);
    expect(folded.project()).toEqual(host.project());
    expect((await reopen(store, log, endpoint)).project()).toEqual(host.project());
  });

  it("deletes an entry for a sync that never reached its commit point", async () => {
    const { host, store, log, endpoint } = makeHost();
    await host.open(largeBase, "v0");
    const before = host.project();
    // What a crash between the entry and the log's replace leaves: an entry the log does not name.
    await store.writeSnapshot(entrySlot(slot(store), 1), new TextEncoder().encode(JSON.stringify({ from: "v0", to: "h9", ops: [] })));
    const reopened = await reopen(store, log, endpoint);
    expect(reopened.baseVersion()).toBe("v0");
    expect(reopened.project()).toEqual(before);
    expect(await entries(store)).toEqual([]);
  });

  it("refuses to open on a journal that cannot reach the version the log names", async () => {
    const { host, store, log, endpoint } = makeHost();
    await host.open(largeBase, "v0");
    endpoint.head = "h1";
    endpoint.incoming = [{ op: "r1" }];
    await host.update("PreferLocal");
    endpoint.head = "h2";
    await host.update("PreferLocal");
    await store.deleteProject(entrySlot(slot(store), 2));
    await expect(reopen(store, log, endpoint)).rejects.toThrow(SnapshotJournalError);
  });

  it("saves the whole base, as before, with an engine that cannot replay a journal", async () => {
    const store = new MemoryWorkspaceStore();
    const log = new MemoryPendingLogStore();
    const endpoint = new FakeEndpoint();
    const host = new WorkspaceHost({ bundle: new NoReplayBundle(), store, pendingLog: log, endpoint, projectId: "proj" });
    await host.open(largeBase, "v0");
    endpoint.head = "h1";
    endpoint.incoming = [{ op: "r1" }];
    await host.update("PreferLocal");
    expect(await entries(store)).toEqual([]);
    expect(decoder.decode((await store.readSnapshot(slot(store)))!).startsWith('{"journalCheckpoint":"h1"')).toBe(true);
    expect((await reopen(store, log, endpoint, new NoReplayBundle())).project()).toEqual(host.project());
  });

  it("opens a workspace saved before the journal: a bare snapshot, and one a crash left staged", async () => {
    const store = new MemoryWorkspaceStore();
    const log = new MemoryPendingLogStore();
    const endpoint = new FakeEndpoint();
    // The layout a 1.0.0 host left mid-flush: the old base in the slot, the new one staged, the log naming the new.
    await store.writeSnapshot(slot(store), new TextEncoder().encode(JSON.stringify({ elements: ["old"] })));
    await store.writeSnapshot(`${slot(store)}#staged`, new TextEncoder().encode(JSON.stringify({ version: "v1", project: JSON.stringify({ elements: ["new"] }) })));
    log.replace([new TextEncoder().encode(JSON.stringify({ op: "kept" }))], { projectId: "proj", baseVersion: "v1", commitToken: null });
    const opened = await reopen(store, log, endpoint);
    expect(opened.baseVersion()).toBe("v1");
    expect(opened.project()).toEqual({ base: { elements: ["new"] }, pending: [{ op: "kept" }] });
    // And with nothing staged: the bare slot is the base the log names.
    await store.deleteProject(`${slot(store)}#staged`);
    await store.writeSnapshot(slot(store), new TextEncoder().encode(JSON.stringify({ elements: ["bare"] })));
    expect((await reopen(store, log, endpoint)).project()).toEqual({ base: { elements: ["bare"] }, pending: [{ op: "kept" }] });
  });
});
