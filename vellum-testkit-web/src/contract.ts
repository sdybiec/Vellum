import { describe, it } from "vitest";
import { WORKSPACE_CONTRACT, type ContractSubject } from "./contract-checks.js";
import { ENDPOINT_CONTRACT, type EndpointSubject } from "./endpoint-checks.js";
import { GATEWAY_CONTRACT, type GatewaySubject } from "./gateway-checks.js";
import { BLOB_CONTRACT, type BlobSubject } from "./blob-checks.js";
import { REALTIME_CONTRACT, type RealtimeSubject } from "./realtime-checks.js";
import { POWER_CUT_CONTRACT } from "./power-cut-checks.js";
import type { PowerCutMachine } from "./power-cut.js";
import type { EngineBundle } from "./engine.js";

/**
 * Runs the workspace conformance contract as a vitest suite.
 *
 * This is a separate entry point (`@emf-vellum/testkit/contract`) because it imports vitest, and the rest of the testkit
 * must stay usable from a runner that is not vitest. The checks themselves live in `contract-checks.ts` as plain
 * functions; this only names them and wires each to a fresh subject.
 *
 * ```ts
 * import { workspaceContract } from "@emf-vellum/testkit/contract";
 * import { openTestWorkspace, project } from "@emf-vellum/testkit";
 *
 * workspaceContract("openTestWorkspace", async () => {
 *   const ws = await openTestWorkspace({ initial: project({ book: { title: "orig", pages: "100" } }) });
 *   return {
 *     facade: ws.facade,
 *     commitAsAnotherClient: (ops) => ws.server.commitAs(ws.projectId, ops),
 *     serverState: () => ws.server.state(ws.projectId),
 *     reopen: async () => …,
 *   };
 * });
 * ```
 *
 * A check that needs {@link ContractSubject.reopen} against a subject that has none is **failed**, not skipped — a
 * silent skip would let an implementation claim conformance for recovery behaviour it never implemented.
 */
export function workspaceContract(name: string, open: () => Promise<ContractSubject>): void {
  describe(`workspace contract: ${name}`, () => {
    for (const check of WORKSPACE_CONTRACT) {
      it(check.name, async () => {
        const subject = await open();
        if (check.needsReopen && !subject.reopen) {
          throw new Error(
            `${name} does not implement reopen(), so it cannot claim the recovery part of the contract; ` +
              "provide reopen() or state plainly that this implementation is not conformant",
          );
        }
        await check.run(subject);
      });
    }
  });
}

/**
 * Runs the **sync-endpoint** conformance contract as a vitest suite — the layer beneath the workspace facade.
 *
 * Bind it to whatever implements the seam. The fake binding runs here; the live binding runs in the e2e tier
 * against `RepositoryEndpoint` over a real server, using {@link ENDPOINT_CONTRACT} directly, because a plain Node
 * runner cannot call `it()`. Both drive the same list, which is the whole point: a check that only one side runs
 * is a check that cannot detect them disagreeing.
 *
 * ```ts
 * import { endpointContract } from "@emf-vellum/testkit/contract";
 *
 * let n = 0;
 * const server = new MemoryVellumServer();
 * endpointContract("MemoryVellumServer", async () => ({
 *   endpoint: server,
 *   contender: server.asClient("someone-else"), // the contention checks need a second identity
 *   freshProjectId: () => `contract-${n++}`,
 * }));
 * ```
 */
export function endpointContract(name: string, open: () => Promise<EndpointSubject>): void {
  describe(`endpoint contract: ${name}`, () => {
    for (const check of ENDPOINT_CONTRACT) {
      it(check.name, async () => {
        const subject = await open();
        await check.run(subject as unknown as Parameters<typeof check.run>[0]);
      });
    }
  });
}

/**
 * Runs the **gateway** conformance contract as a vitest suite — the project-administration surface.
 *
 * Unlike the other two, this binds one client to two *servers*: here the in-memory `vellumServerFetch` double, and
 * in the e2e tier a live Vellum server. It is the double that is under test.
 *
 * ```ts
 * gatewayContract("vellumServerFetch", async () => ({ projects, acl, versions, share, commit, self, otherUser }));
 * ```
 */
export function gatewayContract(name: string, open: () => Promise<GatewaySubject>): void {
  describe(`gateway contract: ${name}`, () => {
    for (const check of GATEWAY_CONTRACT) {
      it(check.name, async () => {
        const subject = await open();
        await check.run(subject as unknown as Parameters<typeof check.run>[0]);
      });
    }
  });
}

/**
 * Runs the **blob transport** conformance contract as a vitest suite — the seam attachments travel over.
 *
 * Two implementations of one seam, like the endpoint contract: `MemoryBlobStore` here, and the production
 * `transportBlobs` over `fetch` in the e2e tier (which needs a server started with `VELLUM_BLOB_DIR`).
 */
export function blobContract(name: string, open: () => Promise<BlobSubject>): void {
  describe(`blob contract: ${name}`, () => {
    for (const check of BLOB_CONTRACT) {
      it(check.name, async () => {
        const subject = await open();
        await check.run(subject as unknown as Parameters<typeof check.run>[0]);
      });
    }
  });
}

/**
 * Runs the **realtime** conformance contract as a vitest suite — the version-event stream and the presence channel.
 *
 * Two implementations of one seam, like the endpoint contract: `MemoryRealtimeServer` here, and real
 * `EventSource` / `WebSocket` against a live server in the e2e tier. The consumers are the same classes in both.
 *
 * Every check waits on a condition rather than asserting immediately, because delivery is asynchronous in both
 * bindings and by wildly different amounts — see `RealtimeSubject.settle`.
 */
export function realtimeContract(name: string, open: () => Promise<RealtimeSubject>): void {
  describe(`realtime contract: ${name}`, () => {
    for (const check of REALTIME_CONTRACT) {
      it(check.name, async () => {
        const subject = await open();
        await check.run(subject as unknown as Parameters<typeof check.run>[0]);
      });
    }
  });
}

/**
 * Runs the **power-cut** contract as a vitest suite: at every write a workspace's stores make during an edit, a
 * merging update, a revert, a commit and a reopen, the power is cut, the machine restarted, and the reopened workspace
 * held to "the state before or the state after". For a custom `WorkspaceStore` or `PendingLogStore`.
 *
 * `machine` yields a **fresh** machine each time it is called; the contract calls it once per crash point.
 *
 * ```ts
 * // A pending log built on OPFS-style synchronous access handles, over a disk that tears writes:
 * powerCutContract("MyLogStore", async () =>
 *   new PowerCutDisk({ pendingLog: async (directory, projectId) => MyLogStore.open(directory, projectId) }));
 *
 * // A workspace store with no way to fail inside a call: the power is cut between its calls only.
 * powerCutContract("MyWorkspaceStore", async () => {
 *   const db = await freshDatabase();
 *   return callBoundaryMachine({
 *     open: async () => ({ store: await MyWorkspaceStore.open(db), pendingLog: new MemoryPendingLogStore() }),
 *   });
 * });
 * ```
 *
 * Each check runs a whole sweep, so give the suite room: `options.timeout` is per check, in milliseconds.
 */
export function powerCutContract(
  name: string,
  machine: () => Promise<PowerCutMachine>,
  options: { engine?: EngineBundle; timeout?: number } = {},
): void {
  describe(`power-cut contract: ${name}`, () => {
    for (const check of POWER_CUT_CONTRACT) {
      it(check.name, () => check.run({ machine, ...(options.engine ? { engine: options.engine } : {}) }), options.timeout ?? 60_000);
    }
  });
}

export { WORKSPACE_CONTRACT, assertEqual, assertTrue, assertThrows } from "./contract-checks.js";
export type { ContractSubject, ContractCheck } from "./contract-checks.js";
export { ENDPOINT_CONTRACT, REQUIRED_ENDPOINT_MEMBERS, REQUIRED_CONTENDER_MEMBERS } from "./endpoint-checks.js";
export type { EndpointSubject } from "./endpoint-checks.js";
export { GATEWAY_CONTRACT, REQUIRED_GATEWAY_MEMBERS } from "./gateway-checks.js";
export type { GatewaySubject } from "./gateway-checks.js";
export { BLOB_CONTRACT, REQUIRED_BLOB_MEMBERS } from "./blob-checks.js";
export type { BlobSubject } from "./blob-checks.js";
export { REALTIME_CONTRACT, REQUIRED_REALTIME_MEMBERS } from "./realtime-checks.js";
export type { RealtimeSubject, EventsHandle, PresenceHandle, SeenEvent, SeenPeer } from "./realtime-checks.js";
