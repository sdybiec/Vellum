<script setup lang="ts">
import type { VellumClient } from "@emf-vellum/client";
import { useEngineWorkspace } from "../engineWorkspace";
import EditPanel from "./EditPanel.vue";

/**
 * Owns the offline engine's lifecycle for one project, and renders the editor once it is open.
 *
 * The split matters: {@link EditPanel} takes an already-opened facade, so it can be unit-tested against a fake
 * without a Web Worker, while everything that can go wrong at startup is handled here. Two of those cases are not
 * errors and should not read like errors — `busy` means another tab of this browser holds the workspace's
 * single-writer lock, and `unavailable` usually means the J2CL bundle has not been built yet.
 *
 * `projectId` is passed as a getter, so changing the selection tears the old worker down and opens a fresh one.
 */
const props = defineProps<{ client: VellumClient; projectId: string }>();

const { facade, status, error } = useEngineWorkspace(props.client, () => props.projectId, "main");
</script>

<template>
  <section v-if="status === 'opening'" class="panel muted">Opening the offline workspace…</section>
  <section v-else-if="status === 'busy'" class="panel muted">
    This workspace is open in another tab (single writer) — edit there.
  </section>
  <section v-else-if="status === 'unavailable' || !facade" class="panel muted">
    Offline editing unavailable{{ error instanceof Error ? `: ${error.message}` : "" }}. Build the engine with
    <code>mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore package</code> in your Vellum checkout.
  </section>
  <EditPanel v-else :facade="facade" />
</template>
