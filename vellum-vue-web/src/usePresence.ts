import { ref, toValue, watch, type MaybeRefOrGetter, type Ref } from "vue";
import { PresenceSession, type ConnectionStatus, type Peer } from "@emf-vellum/client";
import type { VellumClient } from "@emf-vellum/client";

/** The reactive result of {@link usePresence}. */
export interface UsePresence {
  /** The live peer snapshot — the "also here" list. */
  peers: Ref<Peer[]>;
  /** The presence channel's connection status (`idle` before a `projectId` is given). */
  status: Ref<ConnectionStatus | "idle">;
  /** Announce the local editing position (a structure-node id); re-sent automatically after a reconnect. */
  announce: (node: string) => void;
}

/**
 * Tracks who else is editing a project — the "also here" decoration (ADR 0015 phase 3/4). `projectId` is reactive: the
 * presence channel re-opens when it changes and closes when the composable's scope is disposed.
 * {@link UsePresence.peers} is the live snapshot, and {@link UsePresence.announce} publishes the local position (kept
 * live across reconnects). A null `projectId` tracks nothing.
 */
export function usePresence(client: VellumClient, projectId: MaybeRefOrGetter<string | null>): UsePresence {
  const peers = ref<Peer[]>([]);
  const status = ref<ConnectionStatus | "idle">("idle");
  let session: PresenceSession | null = null;

  watch(
    () => toValue(projectId),
    (id, _old, onCleanup) => {
      peers.value = [];
      if (!id) {
        status.value = "idle";
        session = null;
        return;
      }
      session = PresenceSession.open(client.realtime, id, {
        onPeers: (next) => {
          peers.value = next;
        },
        onStatus: (next) => {
          status.value = next;
        },
      });
      onCleanup(() => {
        session?.close();
        session = null;
        peers.value = [];
        status.value = "idle";
      });
    },
    { immediate: true },
  );

  return { peers, status, announce: (node: string) => session?.announce(node) };
}
