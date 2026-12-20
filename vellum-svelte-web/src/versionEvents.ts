import { readable, type Readable } from "svelte/store";
import { VersionEventStream, type ConnectionStatus, type VersionEvent } from "@emf-vellum/client";
import type { VellumClient } from "@emf-vellum/client";

/** The reactive value of a {@link versionEventsStore}. */
export interface VersionEventsState {
  /** The most recent version event, or null before the first one. */
  event: VersionEvent | null;
  /** The stream's connection status (`idle` before a `projectId` is given). */
  status: ConnectionStatus | "idle";
}

/**
 * A Svelte store of a project's version-event stream (ADR 0015 phase 3/4) — the auto-update trigger. It opens the SSE
 * stream when the first subscriber attaches and closes it (and its ticket-reconnect loop) when the last leaves or the
 * store is discarded. Each remote commit updates {@link VersionEventsState.event} and calls the optional `onEvent`
 * callback — a consumer runs the engine's `update` from there. A null `projectId` subscribes to nothing.
 */
export function versionEventsStore(
  client: VellumClient,
  projectId: string | null,
  onEvent?: (event: VersionEvent) => void,
): Readable<VersionEventsState> {
  return readable<VersionEventsState>({ event: null, status: "idle" }, (set) => {
    if (!projectId) {
      set({ event: null, status: "idle" });
      return;
    }
    let event: VersionEvent | null = null;
    let status: ConnectionStatus | "idle" = "idle";
    const stream = VersionEventStream.open(client.realtime, projectId, {
      onEvent: (next) => {
        event = next;
        set({ event, status });
        onEvent?.(next);
      },
      onStatus: (next) => {
        status = next;
        set({ event, status });
      },
    });
    return () => stream.close();
  });
}
