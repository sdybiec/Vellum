<script setup lang="ts">
import { computed, onUnmounted, ref } from "vue";
import type { DiagnosticsRecorder, TraceEntry } from "@emf-vellum/client";

/**
 * The dev-mode diagnostics panel — the browser counterpart of the workbench's Developer perspective (M10). It
 * renders the Sync Trace: every HTTP call and every worker verb the session made, newest first, with the
 * `X-Correlation-Id` that joins a row to the server's log for the same request.
 *
 * Dev-mode only: `Connected` mounts it under `?dev` (or a `vite dev` server), so a production bundle never pays
 * for it. Presentational — the wiring that feeds the recorder lives where the client and workers are built.
 */
const props = defineProps<{ recorder: DiagnosticsRecorder }>();

const entries = ref<TraceEntry[]>(props.recorder.entries());
const errorsOnly = ref(false);

// The recorder pushes; re-read on every notification rather than polling.
const stop = props.recorder.subscribe(() => (entries.value = props.recorder.entries()));
onUnmounted(stop);

const summary = computed(() => {
  void entries.value; // re-derive whenever a row lands
  return props.recorder.summary();
});
const rows = computed(() =>
  (errorsOnly.value ? entries.value.filter((e) => e.error) : entries.value).slice().reverse(),
);

function copyNdjson(): void {
  void navigator.clipboard?.writeText(props.recorder.toNdjson()).catch(() => undefined);
}
</script>

<template>
  <section class="panel diagnostics" aria-label="Diagnostics">
    <div class="panel-head">
      <h2>Sync trace</h2>
      <button type="button" title="Clear the trace" @click="recorder.clear()">Clear</button>
    </div>

    <p class="muted">
      {{ summary.count }} op{{ summary.count === 1 ? "" : "s" }} · {{ summary.errors }} error{{
        summary.errors === 1 ? "" : "s"
      }} · {{ summary.totalMillis }} ms<template v-if="summary.slowest">
        · slowest {{ summary.slowest.op }} ({{ summary.slowest.durationMillis }} ms)</template>
    </p>

    <label class="diag-filter"><input v-model="errorsOnly" type="checkbox" /> Errors only</label>

    <p v-if="rows.length === 0" class="muted">Nothing recorded yet.</p>
    <ol v-else class="trace">
      <li v-for="e in rows" :key="e.seq" :class="e.error ? 'trace-row error' : 'trace-row'">
        <span class="mono op">{{ e.op }}</span>
        <span class="mono status">{{ e.status }}</span>
        <span class="muted mono">{{ e.durationMillis }} ms</span>
        <span v-if="e.correlationId" class="muted mono corr" title="X-Correlation-Id">{{ e.correlationId }}</span>
        <span v-if="e.detail" class="muted detail">{{ e.detail }}</span>
      </li>
    </ol>

    <div class="diag-actions">
      <button type="button" :disabled="entries.length === 0" @click="copyNdjson">Copy NDJSON</button>
      <span class="muted note">One JSON object per line — paste it into a bug report.</span>
    </div>
  </section>
</template>
