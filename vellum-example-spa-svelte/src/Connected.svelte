<script lang="ts">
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
  import { setVellumClient } from "@emf-vellum/svelte";
  import { createEventDispatcher, onMount } from "svelte";
  import { ENGINE_BUNDLE_URLS } from "@emf-vellum/engine";
  import ProjectList from "./components/ProjectList.svelte";
  import LocalCatalog from "./components/LocalCatalog.svelte";
  import ProjectDetail from "./components/ProjectDetail.svelte";
  import ManageLocalData from "./components/ManageLocalData.svelte";
  import DiagnosticsPanel from "./components/DiagnosticsPanel.svelte";

  /** The signed-in tree. Provides the client into context, then owns selection, the local catalog and admin. */
  export let client: VellumClient;
  export let username: string | null = null;
  /** The Sync Trace recorder, or null outside dev mode. */
  export let recorder: DiagnosticsRecorder | null = null;

  // Must run during init — this is why the connected tree is a separate component from App.
  setVellumClient(client);

  const dispatch = createEventDispatcher<{ disconnect: void }>();

  let selected: string | null = null;
  let registry: WorkspaceRegistryType | null = null;
  let store: WorkspaceStore | null = null;
  let recent: WorkspaceEntry[] = [];
  let report: StorageReport | null = null;
  let adminBusy = false;

  /**
   * A `facadeFor` for the storage-report admin, which is pure main-thread (`WorkspaceAdmin.usage` reads only the
   * registry and store). It must never be invoked — if some report-time call reached for a worker it would be a bug,
   * so this throws rather than silently spinning one up.
   */
  function readOnlyFacade(): never {
    throw new Error("read-only WorkspaceAdmin (usage) must not open a project worker");
  }

  // The local workspace catalog persists across reloads (IndexedDB), falling back to memory where unavailable.
  onMount(async () => {
    const opened = indexedDbSupported()
      ? await IndexedDbWorkspaceStore.open("vellum-example-spa-svelte")
      : new MemoryWorkspaceStore();
    store = opened;
    registry = new WorkspaceRegistry(opened);
    reloadRecent();
  });

  function reloadRecent(): void {
    void registry?.list().then((list) => (recent = list));
  }

  // The storage report is main-thread only (registry + store), so it refreshes without spinning up a worker.
  function reloadReport(): void {
    if (!registry || !store) return;
    const admin = new WorkspaceAdmin({ registry, store, facadeFor: readOnlyFacade });
    void admin
      .usage()
      .then((r) => (report = r))
      .catch(() => (report = null));
  }
  $: if (registry && store && recent) reloadReport();

  /**
   * Runs a destructive `WorkspaceAdmin` action that needs each project's own worker: it spins up transient engine
   * workers on demand via `facadeFor` (a plain forget/revert/reset needs no checkout), tears every one down in the
   * `finally`, and then refreshes the catalog + storage report. The panel stays disabled while an action is in flight.
   */
  async function runAdmin(action: (admin: WorkspaceAdmin) => Promise<unknown>): Promise<void> {
    if (!registry || !store) return;
    const openRegistry = registry;
    const workers: Worker[] = [];
    const facadeFor = async (projectId: string): Promise<WorkspaceFacade> => {
      // The workspace's own branch, as the editor registered it. This was the literal "main", while the editor opens the
      // project's first branch, normally the default ("trunk"), and a branch is part of a workspace's storage name. So
      // Forget opened, and forgot, a workspace that did not exist; it removed the catalog entry and left the real one,
      // pending edits included, on disk to come back on the next open. Found in a real browser.
      const branch = (await openRegistry.get(projectId))?.branch ?? DEFAULT_BRANCH;
      const worker = new Worker(new URL("./engine.worker.ts", import.meta.url));
      workers.push(worker);
      const rpc = await connectMergeCoreWorker(worker, {
        bundleScripts: [...ENGINE_BUNDLE_URLS],
        projectId,
        baseUrl: client.baseUrl(),
        sessionId: client.session(),
        branch,
      });
      // Registry-aware so `forget` atomically drops the worker state *and* the catalog entry.
      return workspaceFacade(recorder ? recordingRpc(rpc, recorder, projectId) : rpc, { registry: openRegistry, projectId });
    };
    adminBusy = true;
    try {
      await action(new WorkspaceAdmin({ registry, store, facadeFor, client, clearCaches: () => clearReadCache() }));
    } finally {
      for (const worker of workers) worker.terminate();
      adminBusy = false;
      reloadRecent();
      reloadReport();
    }
  }

  /**
   * The open editor's binding `forget`, registered by `EditPanel` while it is mounted. The project open in the editor
   * can only be forgotten through it: its worker holds the workspace's single-writer handle, so the transient worker
   * `runAdmin` would open for that project is refused. Forgetting through the binding also empties the editor's
   * display rather than leaving it on a deleted workspace.
   */
  let editorForget: (() => Promise<void>) | null = null;
  function registerEditorForget(forget: (() => Promise<void>) | null): void {
    editorForget = forget;
  }

  /** Forgets the project open in the editor through its binding, then drops its catalog entry and closes it. */
  async function forgetOpen(): Promise<boolean> {
    const forgetEditor = editorForget;
    const open = selected;
    if (!forgetEditor || !open) return false;
    adminBusy = true;
    try {
      await forgetEditor();
      await registry?.remove(open);
      editorForget = null;
      selected = null;
    } finally {
      adminBusy = false;
      reloadRecent();
      reloadReport();
    }
    return true;
  }

  async function forget(projectId: string): Promise<void> {
    if (projectId === selected && (await forgetOpen())) return;
    await runAdmin((admin) => admin.forget(projectId));
    if (selected === projectId) selected = null;
  }

  /** Forget-all and reset: the open project first, through its binding, then the admin takes the rest. */
  async function forgetOpenThen(action: (admin: WorkspaceAdmin) => Promise<unknown>): Promise<void> {
    await forgetOpen();
    await runAdmin(action);
    selected = null;
  }
</script>

<header class="topbar">
  <h1>Vellum · Rubric SPA</h1>
  <button type="button" on:click={() => dispatch("disconnect")}>Disconnect</button>
</header>
<main class="layout">
  <div class="sidebar">
    <ProjectList {selected} on:select={(e) => (selected = e.detail)} />
    <LocalCatalog
      entries={recent}
      {selected}
      on:select={(e) => (selected = e.detail)}
      on:forget={(e) => void forget(e.detail)}
    />
    <ManageLocalData
      {report}
      entries={recent}
      busy={adminBusy}
      on:forget={(e) => void forget(e.detail)}
      on:forgetAll={() => void forgetOpenThen((admin) => admin.forgetAll())}
      on:reset={() => void forgetOpenThen((admin) => admin.reset())}
      on:clearCaches={() => void runAdmin((admin) => admin.clearCaches())}
    />
    {#if recorder}<DiagnosticsPanel {recorder} />{/if}
  </div>
  {#if selected}
    <ProjectDetail
      projectId={selected}
      {registry}
      me={username}
      {recorder}
      onEditorForget={registerEditorForget}
      on:registered={reloadRecent}
    />
  {:else}
    <section class="panel empty">
      Select a project to see its Rubric schema, structure, history, and collaborators.
    </section>
  {/if}
</main>
