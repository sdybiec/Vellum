import { ref, toValue, watch, type MaybeRefOrGetter, type Ref } from "vue";
import { VersionEventStream, type ConnectionStatus, type VersionEvent } from "@emf-vellum/client";
import type { VellumClient } from "@emf-vellum/client";

/** The reactive result of {@link useVersionEvents}. */
export interface UseVersionEvents {
  /** The most recent version event, or null before the first one. */
  event: Ref<VersionEvent | null>;
  /** The stream's connection status (`idle` before a `projectId` is given). */
  status: Ref<ConnectionStatus | "idle">;
}

/**
 * Subscribes to a project's version-event stream (ADR 0015 phase 3/4) — the auto-update trigger. `projectId` is
 * reactive (a ref, getter, or plain value): the stream re-opens when it changes and closes when the composable's scope
 * is disposed (a component unmount) — driven by a `watch` with cleanup. Each remote commit updates
 * {@link UseVersionEvents.event} and calls the optional `onEvent` (a consumer runs the engine's `update` from there).
 * A null `projectId` subscribes to nothing.
 */
export function useVersionEvents(
  client: VellumClient,
  projectId: MaybeRefOrGetter<string | null>,
  onEvent?: (event: VersionEvent) => void,
): UseVersionEvents {
  const event = ref<VersionEvent | null>(null);
  const status = ref<ConnectionStatus | "idle">("idle");

  watch(
    () => toValue(projectId),
    (id, _old, onCleanup) => {
      event.value = null;
      if (!id) {
        status.value = "idle";
        return;
      }
      const stream = VersionEventStream.open(client.realtime, id, {
        onEvent: (next) => {
          event.value = next;
          onEvent?.(next);
        },
        onStatus: (next) => {
          status.value = next;
        },
      });
      onCleanup(() => stream.close());
    },
    { immediate: true },
  );

  return { event, status };
}
