<script setup lang="ts">
import { computed, ref, watch } from "vue";
import type { DiagnosticsRecorder, ProjectDetails, VersionSummary, WorkspaceRegistry, WorkspaceDirectory } from "@emf-vellum/client";
import { WorkspaceDirectory as Directory } from "@emf-vellum/client";
import { useVellumClient, usePresence, useVersionEvents } from "@emf-vellum/vue";
import DirTreeView from "./DirTreeView.vue";
import ProjectEditor from "./ProjectEditor.vue";

/**
 * A Rubric project's detail view: its recorded metamodel and content-type, its version history, its structure (the
 * element graph, via `WorkspaceSdk.dir`), and the live collaborators. It auto-updates — a remote commit's version
 * event re-fetches — shows "also here" presence, and records the project in the local "opened" catalog.
 */
const props = defineProps<{
  projectId: string;
  registry: WorkspaceRegistry | null;
  /** The logged-in username, so "Also here" can exclude this session (the server snapshot is self-inclusive). */
  me: string | null;
  /** The Sync Trace recorder in dev mode, threaded to the engine worker so commits are recorded too. */
  recorder?: DiagnosticsRecorder | null;
  /** Receives the open editor's binding `forget` while it is mounted, and null after. */
  onEditorForget?: ((forget: (() => Promise<void>) | null) => void) | null;
}>();
const emit = defineEmits<{ registered: [] }>();

const client = useVellumClient();

const details = ref<ProjectDetails | null>(null);
const history = ref<VersionSummary[]>([]);
const dir = ref<WorkspaceDirectory | null>(null);
const dirUnavailable = ref(false);
const loading = ref(true);
const error = ref<unknown>(null);

function load(): void {
  loading.value = true;
  error.value = null;
  dir.value = null;
  dirUnavailable.value = false;
  const id = props.projectId;
  Promise.all([client.projects.details(id), client.history.history(id)]).then(
    ([d, h]) => {
      details.value = d;
      history.value = h;
      loading.value = false;
      const branch = d.branches[0] ?? "main";
      // Record it in the local "opened" catalog (WorkspaceSdk.list), refreshing baseVersion to head.
      void props.registry?.register({ projectId: id, branch, baseVersion: d.head, name: id }).then(() => emit("registered"));
      // dir: materialize the project (GET /checkout) and wrap it in a WorkspaceDirectory to show its structure.
      client.endpoint.checkout(id, branch).then(
        (co) => (dir.value = Directory.of(co.project)),
        () => (dirUnavailable.value = true),
      );
    },
    (err) => {
      error.value = err;
      loading.value = false;
    },
  );
}

watch(() => props.projectId, load, { immediate: true });

// Auto-update: a remote commit re-fetches the details + history + structure.
const { event, status } = useVersionEvents(client, () => props.projectId, () => load());
// "Also here": announce a position once the structure loads, so this session becomes a visible peer — the server only
// lists *announced* connections. Peers exclude this user, since the server's snapshot is self-inclusive.
const { peers, announce } = usePresence(client, () => props.projectId);
watch(dir, (d) => {
  const here = d?.roots()[0];
  if (here) announce(here);
});
const latest = computed(() => event.value);
const realtimeStatus = computed(() => status.value);
const others = computed(() => (props.me ? peers.value.filter((p) => p.user !== props.me) : peers.value));
const roots = computed(() => dir.value?.roots() ?? []);
</script>

<template>
  <section class="panel detail">
    <div class="panel-head">
      <h2>{{ projectId }}</h2>
      <span :class="`badge ${realtimeStatus}`" :title="`realtime: ${realtimeStatus}`">● {{ realtimeStatus }}</span>
    </div>

    <p v-if="loading && !details" class="muted">Loading…</p>
    <p v-if="error" class="error">{{ error instanceof Error ? error.message : String(error) }}</p>

    <dl v-if="details" class="rubric">
      <dt>Rubric schema (metamodel)</dt>
      <dd>
        <template v-if="details.metamodel">{{ details.metamodel }}</template>
        <span v-else class="muted">— none recorded —</span>
      </dd>
      <dt>Content-type</dt>
      <dd>
        <template v-if="details.contentType">{{ details.contentType }}</template>
        <span v-else class="muted">— legacy —</span>
      </dd>
      <dt>Head</dt>
      <dd class="mono">{{ details.head }}</dd>
      <dt>Branches</dt>
      <dd>{{ details.branches.join(", ") }}</dd>
    </dl>

    <div class="structure">
      <h3>Structure<span v-if="dir" class="muted"> · {{ dir.all().length }} elements</span></h3>
      <p v-if="dirUnavailable" class="muted">Structure unavailable for this project.</p>
      <p v-else-if="!dir" class="muted">Loading…</p>
      <p v-else-if="roots.length === 0" class="muted">No elements.</p>
      <ul v-else class="tree" aria-label="Project structure">
        <template v-for="id in roots" :key="id">
          <DirTreeView v-if="dir.subtree(id)" :tree="dir.subtree(id)!" />
        </template>
      </ul>
    </div>

    <div class="alsohere">
      <h3>Also here ({{ others.length }})</h3>
      <p v-if="others.length === 0" class="muted">No other collaborators.</p>
      <ul v-else>
        <li v-for="peer in others" :key="`${peer.user}:${peer.node}`">
          <strong>{{ peer.user }}</strong> at <span class="mono">{{ peer.node }}</span>
        </li>
      </ul>
    </div>

    <div class="history">
      <h3>History<span v-if="latest" class="muted"> · latest {{ latest.version }}</span></h3>
      <ol>
        <li v-for="v in history" :key="v.id">
          <span class="mono">{{ v.id }}</span> · {{ v.operations }} op{{ v.operations === 1 ? "" : "s" }}{{
            v.author ? ` · ${v.author}` : ""
          }}{{ v.message ? ` — ${v.message}` : "" }}
        </li>
      </ol>
    </div>

    <div v-if="details" class="edit">
      <ProjectEditor
        :client="client"
        :project-id="projectId"
        :branch="details.branches[0] ?? 'main'"
        :remote-event="latest"
        :recorder="recorder"
        :on-editor-forget="onEditorForget"
        @committed="load"
      />
    </div>
  </section>
</template>
