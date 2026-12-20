<script setup lang="ts">
import { computed, ref } from "vue";
import type { StorageReport, WorkspaceEntry } from "@emf-vellum/client";
import { formatBytes } from "../format";

/**
 * The "Manage local data" panel — this app's window onto `WorkspaceAdmin` (ADR 0016). It renders the local storage
 * footprint and the destructive levers an app needs to give users control of what a browser keeps. Presentational:
 * App owns the `WorkspaceAdmin` and passes the report, the catalog and the actions, so the safety tiering (a two-click
 * confirm on the sweeps that drop *every* project) unit-tests without a worker.
 */
const props = defineProps<{
  report: StorageReport | null;
  entries: WorkspaceEntry[];
  /** A destructive action is in flight — disable the controls. */
  busy: boolean;
}>();
const emit = defineEmits<{ forgetAll: []; reset: []; clearCaches: [] }>();

const confirming = ref<"forgetAll" | "reset" | null>(null);

const estimate = computed(() => props.report?.estimate);
const percentUsed = computed(() => {
  const e = estimate.value;
  return e && e.usage !== undefined && e.quota ? Math.min(100, (e.usage / e.quota) * 100) : null;
});
</script>

<template>
  <section class="panel manage-local" aria-label="Manage local data">
    <h2>Manage local data</h2>

    <dl class="storage-summary">
      <div><dt>Projects</dt><dd>{{ report ? report.projectCount : "—" }}</dd></div>
      <div><dt>Snapshots</dt><dd>{{ report ? formatBytes(report.snapshotBytes) : "—" }}</dd></div>
      <div><dt>Catalog</dt><dd>{{ report ? formatBytes(report.registryBytes) : "—" }}</dd></div>
    </dl>

    <p v-if="percentUsed !== null" class="muted">
      Origin storage: {{ formatBytes(estimate?.usage ?? 0) }} of {{ formatBytes(estimate?.quota ?? 0) }}
      ({{ percentUsed.toFixed(percentUsed < 10 ? 1 : 0) }}%)
    </p>

    <div class="manage-actions">
      <button type="button" :disabled="busy" @click="emit('clearCaches')">Clear caches</button>

      <template v-if="confirming === 'forgetAll'">
        <button type="button" class="danger" :disabled="busy" @click="confirming = null; emit('forgetAll')">
          Really forget all {{ entries.length }}?
        </button>
        <button type="button" class="ghost" @click="confirming = null">Cancel</button>
      </template>
      <template v-else-if="confirming === 'reset'">
        <button type="button" class="danger" :disabled="busy" @click="confirming = null; emit('reset')">
          Really factory-reset?
        </button>
        <button type="button" class="ghost" @click="confirming = null">Cancel</button>
      </template>
      <template v-else>
        <button type="button" :disabled="busy || entries.length === 0" @click="confirming = 'forgetAll'">
          Forget all
        </button>
        <button type="button" :disabled="busy" @click="confirming = 'reset'">Factory reset</button>
      </template>
    </div>

    <p class="muted note">
      <strong>Clear caches</strong> drops only re-fetchable derived state. <strong>Forget</strong> and
      <strong>Factory reset</strong> discard local work that has not been pushed.
    </p>
  </section>
</template>
