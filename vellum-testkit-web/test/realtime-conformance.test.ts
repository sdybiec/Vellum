import { PresenceSession, Realtime, VellumTransport, VersionEventStream } from "@emf-vellum/client";
import type { Peer, VersionEvent } from "@emf-vellum/client";
import { realtimeContract } from "../src/contract.js";
import type { EventsHandle, PresenceHandle } from "../src/realtime-checks.js";
import { MemoryRealtimeServer } from "../src/realtime.js";
import { MemoryVellumServer } from "../src/memory-server.js";
import { mockFetch } from "../src/http.js";
import { CONTRACT_PROJECT } from "./support.js";

/**
 * The **in-memory binding** of the realtime contract: the production `VersionEventStream` and `PresenceSession`
 * running over `MemoryRealtimeServer` instead of a network.
 *
 * The live counterpart runs in the e2e tier against a real server in real Chromium (`npm run test:realtime-contract`).
 * Both drive the same `REALTIME_CONTRACT`, and since the consumers are identical in both, what the pair pins is that
 * an app's realtime behaviour does not depend on which one it is talking to.
 *
 * `Realtime` mints a stream ticket over HTTP before opening either channel, so the transport here answers
 * `POST /stream-tickets` with a canned ticket; the double keys its channels off the URL rather than the ticket.
 */

let n = 0;

/** A transport whose only job is to answer the ticket mint, since the channels themselves are injected. */
function ticketingTransport(): VellumTransport {
  return new VellumTransport({
    baseUrl: "http://testkit",
    fetch: mockFetch({ json: { ticket: "testkit-ticket" } }).fetch,
  });
}

realtimeContract("MemoryRealtimeServer", async () => {
  const versions = new MemoryVellumServer();
  const channels = new MemoryRealtimeServer();
  const realtimeFor = (user: string) => new Realtime(ticketingTransport(), channels.factoriesFor(user));
  const mine = realtimeFor("testkit");
  const theirs = realtimeFor("someone-else");

  return {
    async freshProject(): Promise<string> {
      const projectId = `realtime-contract-${n++}`;
      await versions.share(projectId, CONTRACT_PROJECT(), log("init"));
      return projectId;
    },

    async openEvents(projectId: string): Promise<EventsHandle> {
      const handle: EventsHandle = {
        seen: [], statuses: [], notices: [],
        close: () => stream.close(),
      };
      const stream = VersionEventStream.open(mine, projectId, {
        onEvent: (event: VersionEvent) => handle.seen.push(event),
        onStatus: (status) => handle.statuses.push(status),
        onNotice: (notice) => handle.notices.push(notice),
        // No retries: a check that revokes access should not wait out a backoff schedule to find out.
        backoff: { baseMillis: 1, maxMillis: 1, maxAttempts: 1 },
      });
      // `VersionEventStream.open` is synchronous and connects in the background, so returning here would hand back a
      // handle that is not yet subscribed — and the very next thing a check does is cause an event. Waiting for the
      // open status is what makes "opened a subscription" mean what it says. Every check failed before this, on both
      // channels, and the fake found it only because its latency is *shorter* than a real one's: live, the same race
      // would have been intermittent.
      await awaitOpen(() => handle.statuses.includes("open"), `an event stream on ${projectId}`);
      return handle;
    },

    openPresence: (projectId: string) => joinPresence(mine, projectId),
    openPresenceAsOther: (projectId: string) => joinPresence(theirs, projectId),

    async commit(projectId: string): Promise<string> {
      const base = await versions.headOf(projectId, "trunk");
      const message = `edit-${n++}`;
      const receipt = await versions.commit(
        projectId, "trunk", base,
        { operations: [edit(message)], logMessage: log(message) }, log(message),
      );
      // The double is not wired to the version store — nothing in an in-memory fake watches for commits — so the
      // binding publishes the event the server would have. That is the binding's job, not the contract's: what the
      // contract asserts is what a subscriber sees, which is the same question on both sides.
      channels.publishVersion({ projectId, branch: "trunk", version: receipt.version });
      return receipt.version;
    },

    async revokeRead(projectId: string): Promise<void> {
      channels.revokeRead(projectId);
    },

    /** Microtasks plus one macrotask turn — enough for the double, which never touches the network. */
    settle: () => new Promise<void>((resolve) => setTimeout(resolve, 1)),
  };
});

async function joinPresence(realtime: Realtime, projectId: string): Promise<PresenceHandle> {
  let latest: Peer[] = [];
  const statuses: string[] = [];
  const session = PresenceSession.open(realtime, projectId, {
    onPeers: (peers) => (latest = peers),
    onStatus: (status) => statuses.push(status),
    backoff: { baseMillis: 1, maxMillis: 1, maxAttempts: 1 },
  });
  await awaitOpen(() => statuses.includes("open"), `a presence session on ${projectId}`);
  return {
    peers: () => latest,
    announce: (node: string) => session.announce(node),
    close: () => session.close(),
  };
}

/** Waits for a channel to report itself open, so a handle is never handed back un-subscribed. */
async function awaitOpen(ready: () => boolean, what: string): Promise<void> {
  for (let i = 0; i < 200; i++) {
    if (ready()) return;
    await new Promise((resolve) => setTimeout(resolve, 1));
  }
  throw new Error(`${what} never reported open`);
}

const log = (message: string) => ({ author: "testkit", timestamp: null, message });
const edit = (to: string) => ({
  op: "attribute", element: "book", feature: "title",
  oldValue: { k: "s", v: "orig" }, newValue: { k: "s", v: to },
});
