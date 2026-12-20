import { useEffect, useRef, useState } from "react";
import { VersionEventStream, type ConnectionStatus, type VersionEvent } from "@emf-vellum/client";
import { useVellumClient } from "./context.js";

export interface UseVersionEventsResult {
  /** The most recent version event, or null before the first one. */
  event: VersionEvent | null;
  /** The stream's connection status (`idle` before a `projectId` is given). */
  status: ConnectionStatus | "idle";
}

/**
 * Subscribes to a project's version-event stream for the lifetime of the component (ADR 0015 phase 3/4). Each remote
 * commit surfaces as {@link UseVersionEventsResult.event} and calls the optional `onEvent` — the auto-update hook: a
 * consumer runs the engine's `update` from there. Passing a null `projectId` subscribes to nothing. The subscription
 * (and its ticket-reconnect loop) is opened on mount and closed on unmount or when `projectId` changes.
 */
export function useVersionEvents(
  projectId: string | null,
  onEvent?: (event: VersionEvent) => void,
): UseVersionEventsResult {
  const client = useVellumClient();
  const [event, setEvent] = useState<VersionEvent | null>(null);
  const [status, setStatus] = useState<ConnectionStatus | "idle">("idle");
  const onEventRef = useRef(onEvent);
  onEventRef.current = onEvent;

  useEffect(() => {
    if (!projectId) {
      setStatus("idle");
      return;
    }
    setEvent(null);
    const stream = VersionEventStream.open(client.realtime, projectId, {
      onEvent: (next) => {
        setEvent(next);
        onEventRef.current?.(next);
      },
      onStatus: setStatus,
    });
    return () => stream.close();
  }, [client, projectId]);

  return { event, status };
}
