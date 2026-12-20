import { writable, type Readable } from "svelte/store";
import { PresenceSession, type ConnectionStatus, type Peer } from "@emf-vellum/client";
import type { VellumClient } from "@emf-vellum/client";

/** The reactive value of a {@link presenceStore}. */
export interface PresenceState {
  /** The live peer snapshot — the "also here" list. */
  peers: Peer[];
  /** The presence channel's connection status (`idle` before a `projectId` is given). */
  status: ConnectionStatus | "idle";
}

/** A {@link presenceStore} — a readable {@link PresenceState} plus {@link PresenceStore.announce}. */
export interface PresenceStore extends Readable<PresenceState> {
  /** Announce the local editing position (a structure-node id); re-sent automatically after a reconnect. */
  announce(node: string): void;
}

/**
 * A Svelte store of who else is editing a project — the "also here" decoration (ADR 0015 phase 3/4). It opens the
 * presence channel when the first subscriber attaches and closes it when the last leaves; {@link PresenceState.peers}
 * is the live snapshot, and {@link PresenceStore.announce} publishes the local position (kept live across reconnects).
 * A null `projectId` tracks nothing.
 */
export function presenceStore(client: VellumClient, projectId: string | null): PresenceStore {
  let session: PresenceSession | null = null;
  const { subscribe, set } = writable<PresenceState>({ peers: [], status: "idle" }, () => {
    if (!projectId) {
      set({ peers: [], status: "idle" });
      return;
    }
    let peers: Peer[] = [];
    let status: ConnectionStatus | "idle" = "idle";
    session = PresenceSession.open(client.realtime, projectId, {
      onPeers: (next) => {
        peers = next;
        set({ peers, status });
      },
      onStatus: (next) => {
        status = next;
        set({ peers, status });
      },
    });
    return () => {
      session?.close();
      session = null;
      set({ peers: [], status: "idle" });
    };
  });

  return { subscribe, announce: (node: string) => session?.announce(node) };
}
