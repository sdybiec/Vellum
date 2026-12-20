<script setup lang="ts">
import { computed, ref, watch } from "vue";
import type { WorkspaceFacade } from "@emf-vellum/client";
import { useWorkspace } from "@emf-vellum/vue";
import { stringTargets } from "../targets";

/**
 * The offline editor — one edit → commit round-trip through the engine in the Web Worker.
 *
 * `useWorkspace` subscribes to the facade and keeps refs for the working state, the pending log and the base
 * version. Two details are worth keeping when you replace this UI with your own:
 *
 * 1. **`edit` carries a faithful `oldValue`.** It is read out of the live working state, so the change package is
 *    valid against the version it will be applied to. An invented `oldValue` is rejected at commit time.
 * 2. **`commitWithRebase`, not `commit`.** It is the commit-first loop: on a 409 it reconciles against the new head
 *    and retries, carrying an idempotency token so a lost acknowledgement cannot double-apply the work.
 */
const props = defineProps<{ facade: WorkspaceFacade }>();

const ws = useWorkspace(() => props.facade);

const pick = ref(0);
const value = ref("");
const message = ref("edit from the browser");

const targets = computed(() => stringTargets(ws.project.value));
const target = computed(() => targets.value[Math.min(pick.value, targets.value.length - 1)]);
const busy = computed(() => ws.busy.value);
const pending = computed(() => ws.pending.value);
const error = computed(() => ws.error.value);

// Seed the input from the target, and re-seed when the target changes — including when a commit or a remote update
// moves its current value out from under an untouched draft. Watched by element, feature and current value, as the
// React and Svelte panels key theirs, and not by the target object: every re-read of the project builds a new object
// for the same attribute, and watching the object reset whatever the user had typed on each one.
const targetKey = computed(() => (target.value ? `${target.value.element}\u0000${target.value.feature}\u0000${target.value.current}` : ""));
watch(
  targetKey,
  () => {
    if (target.value) value.value = target.value.current;
  },
  { immediate: true },
);

async function record(): Promise<void> {
  const t = target.value;
  if (!t) return;
  await ws.edit([
    {
      op: "attribute",
      element: t.element,
      feature: t.feature,
      oldValue: { k: "s", v: t.current },
      newValue: { k: "s", v: value.value },
    },
  ]);
}
</script>

<template>
  <section class="panel">
    <div class="row" style="justify-content: space-between">
      <h2>Offline editor</h2>
      <span class="muted">
        base {{ ws.baseVersion.value ?? "—" }}
        <span v-if="ws.hasPending.value" class="badge">{{ pending.length }} pending</span>
      </span>
    </div>

    <p v-if="targets.length === 0" class="muted">No editable string attributes in this project.</p>
    <template v-else>
      <label>
        Attribute
        <select v-model="pick" :disabled="busy">
          <option v-for="(t, i) in targets" :key="`${t.element}:${t.feature}`" :value="i">
            {{ t.element }} · {{ t.feature }}
          </option>
        </select>
      </label>
      <label>
        New value
        <input v-model="value" :disabled="busy" />
      </label>
      <label>
        Commit message
        <input v-model="message" :disabled="busy" />
      </label>
      <div class="row">
        <button type="button" :disabled="busy || !target || value === target?.current" @click="record()">
          Record edit
        </button>
        <button
          type="button"
          class="primary"
          :disabled="busy || !ws.hasPending.value"
          @click="ws.commitWithRebase(message)"
        >
          Commit
        </button>
      </div>
    </template>

    <p v-if="error" class="error" role="alert">{{ error instanceof Error ? error.message : String(error) }}</p>

    <p class="muted">
      <strong>Record edit</strong> appends to the durable pending log — it survives a reload with the network off.
      <strong>Commit</strong> pushes with <code>commitWithRebase</code>.
    </p>
  </section>
</template>
