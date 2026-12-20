<script setup lang="ts">
import { ref, watch, type Ref } from "vue";
import type {
  VellumClient,
  WorkspaceRegistry as WorkspaceRegistryType,
  WorkspaceStore,
  WorkspaceEntry,
  WorkspaceFacade,
  StorageReport,
  DiagnosticsRecorder,
} from "@emf-vellum/client";
import {
  WorkspaceRegistry,
  WorkspaceAdmin,
  IndexedDbWorkspaceStore,
  MemoryWorkspaceStore,
  indexedDbSupported,
  clearReadCache,
  connectMergeCoreWorker,
  workspaceFacade,
  recordingRpc,
  DEFAULT_BRANCH,
} from "@emf-vellum/client";
import { provideVellumClient } from "@emf-vellum/vue";
import { ENGINE_BUNDLE_URLS } from "@emf-vellum/engine";
import ProjectList from "./components/ProjectList.vue";
import LocalCatalog from "./components/LocalCatalog.vue";
import ProjectDetail from "./components/ProjectDetail.vue";
import ManageLocalData from "./components/ManageLocalData.vue";
import DiagnosticsPanel from "./components/DiagnosticsPanel.vue";

/** The signed-in tree. Provides the client into Vue's injection context, then owns selection, catalog and admin. */
const props = defineProps<{ client: VellumClient; username: string | null; recorder: DiagnosticsRecorder | null }>();
const emit = defineEmits<{ disconnect: [] }>();

// Must run during setup, with the real client — `provide` does not unwrap refs.
provideVellumClient(props.client);

const selected = ref<string | null>(null);
// `ref` would strip WorkspaceRegistry's private members from the inferred type; keep the nominal type.
const registry = ref<WorkspaceRegistryType | null>(null) as Ref<WorkspaceRegistryType | null>;
const store = ref<WorkspaceStore | null>(null) as Ref<WorkspaceStore | null>;
const recent = ref<WorkspaceEntry[]>([]);
const report = ref<StorageReport | null>(null);
const adminBusy = ref(false);

/**
 * A `facadeFor` for the storage-report admin, which is pure main-thread (`WorkspaceAdmin.usage` reads only the
 * registry and store). It must never be invoked — if some report-time call reached for a worker it would be a bug, so
 * this throws rather than silently spinning one up.
 */
function readOnlyFacade(): never {
  throw new Error("read-only WorkspaceAdmin (usage) must not open a project worker");
}

// The local workspace catalog persists across reloads (IndexedDB), falling back to memory where unavailable.
async function openStore(): Promise<void> {
  const opened = indexedDbSupported()
    ? await IndexedDbWorkspaceStore.open("vellum-example-spa-vue")
    : new MemoryWorkspaceStore();
  store.value = opened;
  registry.value = new WorkspaceRegistry(opened);
  reloadRecent();
}
void openStore();

function reloadRecent(): void {
  void registry.value?.list().then((list) => (recent.value = list));
}

// The storage report is main-thread only (registry + store), so it refreshes without spinning up a worker.
function reloadReport(): void {
  const reg = registry.value;
  const st = store.value;
  if (!reg || !st) return;
  const admin = new WorkspaceAdmin({ registry: reg, store: st, facadeFor: readOnlyFacade });
  void admin
    .usage()
    .then((r) => (report.value = r))
    .catch(() => (report.value = null));
}
watch([registry, store, recent], reloadReport);

/**
 * Runs a destructive `WorkspaceAdmin` action that needs each project's own worker: it spins up transient engine
 * workers on demand via `facadeFor` (a plain forget/revert/reset needs no checkout), tears every one down in the
 * `finally`, and then refreshes the catalog + storage report. The panel stays disabled while an action is in flight.
 */
async function runAdmin(action: (admin: WorkspaceAdmin) => Promise<unknown>): Promise<void> {
  const live = props.client;
  const reg = registry.value;
  const st = store.value;
  if (!live || !reg || !st) return;
  const workers: Worker[] = [];
  const facadeFor = async (projectId: string): Promise<WorkspaceFacade> => {
    // The workspace's own branch, as the editor registered it. This was the literal "main", while the editor opens the
    // project's first branch, normally the default ("trunk"), and a branch is part of a workspace's storage name. So
    // Forget opened, and forgot, a workspace that did not exist; it removed the catalog entry and left the real one,
    // pending edits included, on disk to come back on the next open. Found in a real browser.
    const branch = (await reg.get(projectId))?.branch ?? DEFAULT_BRANCH;
    const worker = new Worker(new URL("./engine.worker.ts", import.meta.url));
    workers.push(worker);
    const rpc = await connectMergeCoreWorker(worker, {
      bundleScripts: [...ENGINE_BUNDLE_URLS],
      projectId,
      baseUrl: live.baseUrl(),
      sessionId: live.session(),
      branch,
    });
    // Registry-aware so `forget` atomically drops the worker state *and* the catalog entry.
    return workspaceFacade(props.recorder ? recordingRpc(rpc, props.recorder, projectId) : rpc, { registry: reg, projectId });
  };
  adminBusy.value = true;
  try {
    await action(
      new WorkspaceAdmin({ registry: reg, store: st, facadeFor, client: live, clearCaches: () => clearReadCache() }),
    );
  } finally {
    for (const worker of workers) worker.terminate();
    adminBusy.value = false;
    reloadRecent();
    reloadReport();
  }
}

/**
 * The open editor's binding `forget`, registered by `EditPanel` while it is mounted. The project open in the editor can
 * only be forgotten through it: its worker holds the workspace's single-writer handle, so the transient worker
 * `runAdmin` would open for that project is refused. Forgetting through the binding also empties the editor's display
 * rather than leaving it on a deleted workspace.
 */
let editorForget: (() => Promise<void>) | null = null;
function registerEditorForget(forget: (() => Promise<void>) | null): void {
  editorForget = forget;
}

/** Forgets the project open in the editor through its binding, then drops its catalog entry and closes it. */
async function forgetOpen(): Promise<boolean> {
  const forgetEditor = editorForget;
  const open = selected.value;
  if (!forgetEditor || !open) return false;
  adminBusy.value = true;
  try {
    await forgetEditor();
    await registry.value?.remove(open);
    editorForget = null;
    selected.value = null;
  } finally {
    adminBusy.value = false;
    reloadRecent();
    reloadReport();
  }
  return true;
}

async function forget(projectId: string): Promise<void> {
  if (projectId === selected.value && (await forgetOpen())) return;
  await runAdmin((admin) => admin.forget(projectId));
  if (selected.value === projectId) selected.value = null;
}

/** Forget-all and reset: the open project first, through its binding, then the admin takes the rest. */
async function forgetOpenThen(action: (admin: WorkspaceAdmin) => Promise<unknown>): Promise<void> {
  await forgetOpen();
  await runAdmin(action);
  selected.value = null;
}

</script>

<template>
    <header class="topbar">
      <h1>Vellum · Rubric SPA</h1>
      <button type="button" @click="emit('disconnect')">Disconnect</button>
    </header>
    <main class="layout">
      <div class="sidebar">
        <ProjectList :selected="selected" @select="(id: string) => (selected = id)" />
        <LocalCatalog
          :entries="recent"
          :selected="selected"
          @select="(id: string) => (selected = id)"
          @forget="(id: string) => forget(id)"
        />
        <ManageLocalData
          :report="report"
          :entries="recent"
          :busy="adminBusy"
          @forget-all="() => forgetOpenThen((admin) => admin.forgetAll())"
          @reset="() => forgetOpenThen((admin) => admin.reset())"
          @clear-caches="() => runAdmin((admin) => admin.clearCaches())"
        />
        <DiagnosticsPanel v-if="props.recorder" :recorder="props.recorder" />
      </div>
      <ProjectDetail
        v-if="selected"
        :project-id="selected"
        :registry="registry"
        :me="props.username"
        :recorder="props.recorder"
        :on-editor-forget="registerEditorForget"
        @registered="reloadRecent"
      />
      <section v-else class="panel empty">
        Select a project to see its Rubric schema, structure, history, and collaborators.
      </section>
    </main>
</template>
