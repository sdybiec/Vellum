<script setup lang="ts">
import { computed } from "vue";
import { useProjects, useVellumClient } from "@emf-vellum/vue";

/**
 * The server catalog. `useProjects` loads on mount and re-exposes `reload` — worth a button, because a reload that
 * fails while offline leaves the previous list on screen rather than blanking it.
 *
 * Read the composable's refs through `computed` rather than destructuring them into the template. Both work at
 * runtime — a top-level ref unwraps in the template either way — but this way `vue-tsc` sees `string[]` instead of
 * the ref object, so `v-for="id in projects"` types `id` as a string.
 */
defineProps<{ selected: string | null }>();
const emit = defineEmits<{ select: [projectId: string] }>();

const state = useProjects(useVellumClient());
const projects = computed(() => state.projects.value);
const loading = computed(() => state.loading.value);
const error = computed(() => state.error.value);
const reload = state.reload;
</script>

<template>
  <nav class="panel" aria-label="Projects">
    <div class="row" style="justify-content: space-between">
      <h2>Projects</h2>
      <button type="button" title="Refresh" @click="reload()">↻</button>
    </div>
    <p v-if="loading" class="muted">Loading…</p>
    <p v-if="error" class="error">{{ error instanceof Error ? error.message : String(error) }}</p>
    <p v-if="!loading && projects.length === 0" class="muted">No projects.</p>
    <ul>
      <li v-for="id in projects" :key="id">
        <button type="button" :class="id === selected ? 'selected' : ''" @click="emit('select', id)">{{ id }}</button>
      </li>
    </ul>
  </nav>
</template>
