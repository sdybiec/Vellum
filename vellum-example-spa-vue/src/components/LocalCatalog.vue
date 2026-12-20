<script setup lang="ts">
import type { WorkspaceEntry } from "@emf-vellum/client";

/**
 * The **local workspace catalog** (`WorkspaceSdk.list`): the projects opened on this device, from a
 * `WorkspaceRegistry` persisted through the browser store. Each row re-selects the project, or forgets it. Hidden
 * until at least one project has been opened.
 */
defineProps<{ entries: WorkspaceEntry[]; selected: string | null }>();
const emit = defineEmits<{ select: [projectId: string]; forget: [projectId: string] }>();
</script>

<template>
  <nav v-if="entries.length > 0" class="panel projects local" aria-label="Opened locally">
    <div class="panel-head"><h2>Opened locally</h2></div>
    <ul>
      <li v-for="e in entries" :key="e.projectId" class="catalog-row">
        <button
          type="button"
          :class="e.projectId === selected ? 'selected' : ''"
          @click="emit('select', e.projectId)"
        >
          {{ e.name ?? e.projectId }} <span class="muted mono">@{{ e.baseVersion }}</span>
        </button>
        <button type="button" class="ghost" :title="`Forget ${e.projectId}`" @click="emit('forget', e.projectId)">✕</button>
      </li>
    </ul>
  </nav>
</template>
