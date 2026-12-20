<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import type { VersionEvent, WorkspaceFacade } from "@emf-vellum/client";
import { useWorkspace } from "@emf-vellum/vue";
import { stringTargets } from "../targets";

/**
 * Schema-agnostic editing over the offline engine. It picks a string attribute out of the live working state, records
 * the edit into the durable pending log, and pushes with **`commitWithRebase`** — the commit-first, exactly-once-safe
 * path. It auto-refreshes when a remote commit arrives and reports each committed version up.
 */
const props = defineProps<{
  facade: WorkspaceFacade;
  remoteEvent?: VersionEvent | null;
  /**
   * Receives this editor's binding `forget` while it is mounted, and null when it unmounts. The app forgets the open
   * project through it: this editor's worker is the only one allowed to hold the workspace, and the binding empties
   * the display instead of leaving it on a deleted workspace.
   */
  onEditorForget?: ((forget: (() => Promise<void>) | null) => void) | null;
}>();
const emit = defineEmits<{ committed: [] }>();

const ws = useWorkspace(() => props.facade);
onMounted(() => props.onEditorForget?.(ws.forget));
onBeforeUnmount(() => props.onEditorForget?.(null));

const pick = ref(0);
const value = ref("");
const message = ref("edit from the browser");

const targets = computed(() => stringTargets(ws.project.value));
const target = computed(() => targets.value[Math.min(pick.value, targets.value.length - 1)]);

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

// Auto-update: pull the engine forward when a remote commit lands, so the editor reflects head. `update` is the pull
// (merging any local edits, PreferLocal) and refreshes after it. This called `refresh` until it was checked in a
// real browser: `refresh` only re-reads the engine, which a remote commit has not moved, and the editor stayed at
// the old base while the online panels beside it advanced. The `.catch` keeps a failed pull out of the console's
// unhandled rejections; the binding's `error` already shows it.
watch(
  () => props.remoteEvent?.version,
  (version) => {
    if (version) void ws.update().catch(() => undefined);
  },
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

async function commit(): Promise<void> {
  const outcome = await ws.commitWithRebase(message.value);
  if (outcome.phase === "commit" && outcome.commit.status === "COMMITTED") emit("committed");
}
</script>

<template>
  <div class="editor">
    <h3>
      Offline editor
      <span class="muted"> · base {{ ws.baseVersion.value ?? "—" }}</span>
      <!-- An interpolated space, because the leading space inside the badge is dropped by Vue's whitespace condensing:
           the heading read "base v01 pending" here while React and Svelte read "base v0 1 pending". Found by the
           conflict tier's heading check, the first check to read this heading in a browser. -->
      <template v-if="ws.hasPending.value">{{ " " }}</template>
      <span v-if="ws.hasPending.value" class="badge dirty">{{ ws.pending.value.length }} pending</span>
    </h3>

    <p v-if="targets.length === 0" class="muted">No editable string attributes in this project.</p>
    <div v-else class="edit-controls">
      <label>
        Attribute
        <select v-model.number="pick" :disabled="ws.busy.value">
          <option v-for="(t, i) in targets" :key="`${t.element}:${t.feature}`" :value="i">
            {{ t.element }} · {{ t.feature }}
          </option>
        </select>
      </label>
      <label>New value<input v-model="value" :disabled="ws.busy.value" /></label>
      <label>Commit message<input v-model="message" :disabled="ws.busy.value" /></label>
      <div class="edit-actions">
        <button type="button" :disabled="ws.busy.value || !target || value === target?.current" @click="record">
          Record edit
        </button>
        <button type="button" class="primary" :disabled="ws.busy.value || !ws.hasPending.value" @click="commit">
          Commit (rebase)
        </button>
      </div>
    </div>

    <p v-if="ws.error.value" class="error" role="alert">
      {{ ws.error.value instanceof Error ? ws.error.value.message : String(ws.error.value) }}
    </p>

    <p class="muted note">
      Edits record into the durable pending log; <strong>Commit</strong> pushes with the commit-first
      <code>commitWithRebase</code> loop (exactly-once on a lost-ack retry, spec §7.1/§14.3).
    </p>
  </div>
</template>
