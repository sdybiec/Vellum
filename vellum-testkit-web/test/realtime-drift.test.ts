import { describe, expect, it } from "vitest";
import { PresenceSession, Realtime, VellumTransport, VersionEventStream } from "@emf-vellum/client";
import type { BackoffOptions, ConnectionStatus, Peer, PresenceSessionOptions, VersionEvent } from "@emf-vellum/client";
import { REALTIME_CONTRACT, type ContractCheck } from "../src/contract.js";
import type { EventsHandle, PresenceHandle, RealtimeSubject } from "../src/realtime-checks.js";
import { MemoryRealtimeServer } from "../src/realtime.js";
import { MemoryVellumServer } from "../src/memory-server.js";
import { mockFetch } from "../src/http.js";
import { CONTRACT_PROJECT } from "./support.js";

/**
 * **The self-test for the realtime contract** — the fourth of these, and the one whose headline fault is not
 * hypothetical: it is the shape the browser client was actually in until this contract was written.
 *
 * A stream that ends silently when READ is revoked, instead of saying so, is exactly what a client sees when it
 * listens on `onmessage` alone: the server's named `revoked` frame reaches nobody, the connection then drops, and a
 * transient-looking error is all that is left. The client read that as "reconnect", burned its retry budget against
 * a server that had already refused it, and told the app nothing. `RevokesSilently` below reproduces that from the
 * server's side of the seam, and the contract check fails it.
 *
 * The other faults are the ordinary ways a fan-out gets built wrong — one shared room, the caller included in their
 * own peer list, announcements appended rather than replaced — each of which passes every check that does not
 * specifically look for it.
 */

let n = 0;

function ticketingTransport(): VellumTransport {
  return new VellumTransport({
    baseUrl: "http://testkit",
    fetch: mockFetch({ json: { ticket: "testkit-ticket" } }).fetch,
  });
}

/** Builds the same subject the conformance binding builds, over whichever (possibly faulty) double is handed in. */
function subjectOver(channels: MemoryRealtimeServer): RealtimeSubject {
  const versions = new MemoryVellumServer();
  const realtimeFor = (user: string) => new Realtime(ticketingTransport(), channels.factoriesFor(user));
  const mine = realtimeFor("testkit");
  const theirs = realtimeFor("someone-else");
  const nudge: BackoffOptions = { baseMillis: 1, maxMillis: 1, maxAttempts: 1 };

  return {
    async freshProject() {
      const projectId = `realtime-drift-${n++}`;
      await versions.share(projectId, CONTRACT_PROJECT(), log("init"));
      return projectId;
    },
    async openEvents(projectId: string): Promise<EventsHandle> {
      const handle: EventsHandle = { seen: [], statuses: [], notices: [], close: () => stream.close() };
      const stream = VersionEventStream.open(mine, projectId, {
        onEvent: (event: VersionEvent) => handle.seen.push(event),
        onStatus: (status) => handle.statuses.push(status),
        onNotice: (notice) => handle.notices.push(notice),
        backoff: nudge,
      });
      await until(() => handle.statuses.includes("open"), `an event stream on ${projectId}`);
      return handle;
    },
    openPresence: (projectId: string) => join(mine, projectId, nudge),
    openPresenceAsOther: (projectId: string) => join(theirs, projectId, nudge),
    async commit(projectId: string) {
      const base = await versions.headOf(projectId, "trunk");
      const message = `edit-${n++}`;
      const receipt = await versions.commit(
        projectId, "trunk", base,
        { operations: [edit(message)], logMessage: log(message) }, log(message),
      );
      channels.publishVersion({ projectId, branch: "trunk", version: receipt.version });
      return receipt.version;
    },
    async revokeRead(projectId: string) {
      channels.revokeRead(projectId);
    },
    settle: () => new Promise<void>((resolve) => setTimeout(resolve, 1)),
  };
}

/** Runs one named realtime check against a (possibly faulty) double, and returns the error it threw (or null). */
async function runCheck(name: string, channels: MemoryRealtimeServer): Promise<Error | null> {
  const check = REALTIME_CONTRACT.find((c) => c.name === name);
  if (!check) throw new Error(`no realtime contract check named "${name}"`);
  try {
    await check.run(subjectOver(channels) as unknown as Parameters<typeof check.run>[0]);
    return null;
  } catch (err) {
    return err as Error;
  }
}

describe("the realtime contract fails a channel that deserves to fail it", () => {
  it("catches a stream that ends silently when READ is revoked", async () => {
    // The defect this contract was written for, reproduced from the server's side. A client that never hears the
    // named frame sees only a dropped connection, treats it as transient, and reconnects into a refusal — spending
    // its whole backoff schedule while the app is told nothing about why its data stopped moving.
    class RevokesSilently extends MemoryRealtimeServer {
      override revokeRead(projectId: string): void {
        this.dropStreams(projectId); // the connection dies; no notice is sent
      }
    }

    const failure = await runCheck(
      "revoking READ ends the stream with a revocation notice, not a silent drop", new RevokesSilently());

    expect(failure, "a silent revocation must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/waiting for a notice that access is gone/);
  });

  it("catches a bus that fans every commit to every subscriber", async () => {
    // The isolation failure. Every single-project check passes against this, and in an app with several projects
    // open it makes each of them refresh whenever any other is committed to.
    class FansEverywhere extends MemoryRealtimeServer {
      override publishVersion(event: { projectId: string; branch: string; version: string }): void {
        for (const projectId of this.knownProjects()) super.publishVersion({ ...event, projectId });
      }
      private knownProjects(): string[] {
        return [...(this as unknown as { streams: Map<string, unknown> }).streams.keys()];
      }
    }

    const failure = await runCheck("a stream hears only its own project", new FansEverywhere());

    expect(failure, "cross-project fan-out must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/must hear its own project's commit and no other's/);
  });

  it("catches a stream that replays one event instead of delivering each", async () => {
    // A cache or a de-duplicator taken one step too far: the first event is right, and every one after it is that
    // same event again. The single-commit check passes perfectly.
    class RepeatsTheFirst extends MemoryRealtimeServer {
      private first = new Map<string, { projectId: string; branch: string; version: string }>();
      override publishVersion(event: { projectId: string; branch: string; version: string }): void {
        const held = this.first.get(event.projectId) ?? event;
        this.first.set(event.projectId, held);
        super.publishVersion(held);
      }
    }

    const failure = await runCheck("several commits arrive in order, each with its own version", new RepeatsTheFirst());

    expect(failure, "a replayed event must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/must arrive in commit order, each carrying its own version/);
  });

  it("catches a hub whose peers do not say who they are", async () => {
    // Self-exclusion is the *app's* job — the server snapshot is self-inclusive — which an app can only do if every
    // entry names its user. A hub that anonymised them would make "also here" show the local user their own cursor
    // with no way to tell. (The mistake actually made here was the opposite one, a double that excluded the caller;
    // the live binding refused it on the first run, and the check's own comment records that.)
    const hub = new MemoryRealtimeServer();
    const inner = hub as unknown as {
      peerList: (projectId: string) => Array<{ user: string }>;
    };
    const real = inner.peerList.bind(hub);
    inner.peerList = (projectId: string) => real(projectId).map((peer) => ({ ...peer, user: "" }));

    const failure = await runCheck("the snapshot is self-inclusive, and names who announced", hub);

    expect(failure, "an anonymous peer list must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/every entry must name its user/);
  });

  it("catches a hub that appends positions instead of replacing them", async () => {
    // An editor announces on every selection change, so an appending hub shows one colleague as a crowd, each at a
    // position they left seconds ago. This is the common path, not an edge case.
    const hub = new MemoryRealtimeServer();
    const inner = hub as unknown as {
      announced: Map<object, { node: string; since: string }>;
      rooms: Map<string, Set<{ user: string; deliver: (f: string) => void }>>;
      broadcast: (projectId: string) => void;
    };
    const history = new Map<object, Array<{ node: string; since: string }>>();
    const original = inner.broadcast.bind(hub);
    inner.broadcast = function (projectId: string) {
      for (const [socket, held] of inner.announced) {
        const seen = history.get(socket) ?? [];
        if (!seen.some((h) => h.node === held.node)) seen.push({ ...held });
        history.set(socket, seen);
      }
      for (const socket of this.rooms.get(projectId) ?? []) {
        const peers: unknown[] = [];
        for (const [other, seen] of history) {
          if (other === socket) continue;
          const who = (other as { user: string }).user;
          for (const at of seen) peers.push({ user: who, node: at.node, since: at.since });
        }
        socket.deliver(JSON.stringify({ t: "present", peers }));
      }
      void original;
    };

    const failure = await runCheck(
      "moving between elements replaces the peer's position rather than adding one", hub);

    expect(failure, "an appending hub must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/moving must replace the announcement, not add a second/);
  });

  it("catches one shared presence room across every project", async () => {
    // The presence analogue of the fan-out fault, and worse: it shows an app's users colleagues on projects they
    // may have no right to read at all.
    class OneRoom extends MemoryRealtimeServer {
      override factoriesFor(user: string) {
        const real = super.factoriesFor(user);
        return {
          ...real,
          webSocketFactory: (url: string) => real.webSocketFactory(url.replace(/\/presence\/[^?]+/, "/presence/all")),
        };
      }
    }

    const failure = await runCheck("presence rooms are per project", new OneRoom());

    expect(failure, "a single shared room must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/must not appear here/);
  });

  it("the unmodified double passes every check it was just shown to be able to fail", async () => {
    // The other direction, and this contract's own anti-vacuity floor: iterating a shortened list passes too.
    expect(REALTIME_CONTRACT.length, "the realtime contract has been shortened").toBeGreaterThanOrEqual(10);
    for (const check of REALTIME_CONTRACT satisfies ContractCheck[]) {
      expect(await runCheck(check.name, new MemoryRealtimeServer()), `a correct channel should pass "${check.name}"`)
        .toBeNull();
    }
  }, 20000);
});

async function join(realtime: Realtime, projectId: string, backoff: BackoffOptions): Promise<PresenceHandle> {
  let latest: Peer[] = [];
  const statuses: ConnectionStatus[] = [];
  const options: PresenceSessionOptions = {
    onPeers: (peers: Peer[]) => (latest = peers),
    onStatus: (status: ConnectionStatus) => statuses.push(status),
    backoff,
  };
  const session = PresenceSession.open(realtime, projectId, options);
  await until(() => statuses.includes("open"), `a presence session on ${projectId}`);
  return { peers: () => latest, announce: (node) => session.announce(node), close: () => session.close() };
}

async function until(ready: () => boolean, what: string): Promise<void> {
  for (let i = 0; i < 500; i++) {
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
