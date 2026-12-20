<script setup lang="ts">
import type { DiagnosticsRecorder, VellumClient, VersionEvent } from "@emf-vellum/client";
import { useEngineWorkspace } from "../engineWorkspace";
import EditPanel from "./EditPanel.vue";

/**
 * Owns the offline engine's lifecycle for a project and renders the {@link EditPanel} once it is ready. Kept separate
 * from EditPanel (which takes an already-opened facade, so it unit-tests without a worker) and mounted only after the
 * branch is known, so the engine opens on the right branch from the start.
 */
const props = defineProps<{
  client: VellumClient;
  projectId: string;
  branch: string;
  remoteEvent?: VersionEvent | null;
  recorder?: DiagnosticsRecorder | null;
  /** Receives the editor's binding `forget` while the editor is mounted, and null after. */
  onEditorForget?: ((forget: (() => Promise<void>) | null) => void) | null;
}>();
const emit = defineEmits<{ committed: [] }>();

const { facade, status, error } = useEngineWorkspace(
  props.client,
  () => props.projectId,
  () => props.branch,
  props.recorder ?? null,
);
</script>

<template>
  <p v-if="status === 'opening'" class="muted">Opening the offline engine…</p>
  <p v-else-if="status === 'busy'" class="muted">
    The offline workspace is open in another tab (single writer) — edit there.
  </p>
  <p v-else-if="status === 'unavailable' || !facade" class="muted">
    Offline editor unavailable{{ error instanceof Error ? `: ${error.message}` : "" }}. Build the engine with
    <code>mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore package</code>.
  </p>
  <EditPanel
    v-else
    :facade="facade"
    :remote-event="remoteEvent"
    :on-editor-forget="onEditorForget"
    @committed="emit('committed')"
  />
</template>
