<script setup lang="ts">
import { ref } from "vue";
import type { VellumClient } from "@emf-vellum/client";
import { provideVellumClient } from "@emf-vellum/vue";
import ProjectPicker from "./components/ProjectPicker.vue";
import ProjectEditor from "./components/ProjectEditor.vue";

/** The signed-in tree: provides the client into Vue's injection context, then owns the project selection. */
const props = defineProps<{ client: VellumClient }>();
const emit = defineEmits<{ disconnect: [] }>();

// Must run during setup, with the real client — `provide` does not unwrap refs.
provideVellumClient(props.client);

const projectId = ref<string | null>(null);
</script>

<template>
  <main>
    <div class="row" style="justify-content: space-between">
      <h1>__APP_TITLE__</h1>
      <button type="button" @click="emit('disconnect')">Disconnect</button>
    </div>
    <ProjectPicker :selected="projectId" @select="(id: string) => (projectId = id)" />
    <ProjectEditor v-if="projectId" :client="props.client" :project-id="projectId" />
    <section v-else class="panel muted">Pick a project to open it into a local workspace.</section>
  </main>
</template>
