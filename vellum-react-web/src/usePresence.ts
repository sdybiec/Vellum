import { useCallback, useEffect, useRef, useState } from "react";
import { PresenceSession, type ConnectionStatus, type Peer } from "@emf-vellum/client";
import { useVellumClient } from "./context.js";

export interface UsePresenceResult {
  /** The live peer snapshot — the "also here" list. */
  peers: Peer[];
  /** The presence channel's connection status (`idle` before a `projectId` is given). */
  status: ConnectionStatus | "idle";
  /** Announce the local editing position (a structure-node id); re-sent automatically after a reconnect. */
  announce: (node: string) => void;
}

/**
 * Tracks who else is editing a project — the "also here" decoration (ADR 0015 phase 3/4). Opens a presence channel for
 * the lifetime of the component; {@link UsePresenceResult.peers} is the live snapshot, and {@link
 * UsePresenceResult.announce} publishes the local position (kept live across reconnects). A null `projectId` tracks
 * nothing.
 */
export function usePresence(projectId: string | null): UsePresenceResult {
  const client = useVellumClient();
  const [peers, setPeers] = useState<Peer[]>([]);
  const [status, setStatus] = useState<ConnectionStatus | "idle">("idle");
  const sessionRef = useRef<PresenceSession | null>(null);

  useEffect(() => {
    if (!projectId) {
      setStatus("idle");
      setPeers([]);
      return;
    }
    const session = PresenceSession.open(client.realtime, projectId, { onPeers: setPeers, onStatus: setStatus });
    sessionRef.current = session;
    return () => {
      session.close();
      sessionRef.current = null;
      setPeers([]);
    };
  }, [client, projectId]);

  const announce = useCallback((node: string) => {
    sessionRef.current?.announce(node);
  }, []);

  return { peers, status, announce };
}
