import { useCallback, useEffect, useRef, useState } from "react";
import type {
  VellumClient,
  WorkspaceRegistry as WorkspaceRegistryType,
  WorkspaceStore,
  WorkspaceEntry,
  WorkspaceFacade,
  StorageReport,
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
} from "@emf-vellum/client";
import { VellumProvider } from "@emf-vellum/react";
import { DEFAULT_BRANCH, DiagnosticsRecorder, recordingRpc } from "@emf-vellum/client";
import { ENGINE_BUNDLE_URLS } from "@emf-vellum/engine";
import { LoginForm } from "./components/LoginForm";
import { ProjectList } from "./components/ProjectList";
import { LocalCatalog } from "./components/LocalCatalog";
import { ProjectDetail } from "./components/ProjectDetail";
import { ManageLocalData } from "./components/ManageLocalData";
import { DiagnosticsPanel } from "./components/DiagnosticsPanel";

/**
 * A `facadeFor` for the storage-report admin, which is pure main-thread (`WorkspaceAdmin.usage` reads only the registry
 * and store). It must never be invoked — if some report-time call reached for a worker it would be a bug, so this throws
 * rather than silently spinning one up.
 */
/**
 * Dev mode: the diagnostics panel is opt-in, so a production bundle never renders it and never records. `?dev`
 * turns it on against any build; a `vite dev` server has it on by default.
 */
export function devMode(): boolean {
  if (typeof window !== "undefined" && new URLSearchParams(window.location.search).has("dev")) return true;
  return Boolean((import.meta as { env?: { DEV?: boolean } }).env?.DEV);
}

function readOnlyFacade(): never {
  throw new Error("read-only WorkspaceAdmin (usage) must not open a project worker");
}

/**
 * The example SPA (ADR 0015 phase 4): a Rubric-model browser workspace on `@emf-vellum/client` + `@emf-vellum/react`. It
 * demonstrates the online + realtime surface end to end — connect, browse the server catalog and the local "opened"
 * catalog (`WorkspaceSdk.list` via `WorkspaceRegistry`), and open a Rubric project to see its schema/metadata, its
 * structure (`WorkspaceSdk.dir` via `WorkspaceDirectory`), version history, live collaborators, and auto-update on a
 * remote commit. Live schema-driven editing is provided by the offline engine (J2CL, a Web Worker).
 */
export function App() {
  const [client, setClient] = useState<VellumClient | null>(null);
  const [username, setUsername] = useState<string | null>(null);
  const [selected, setSelected] = useState<string | null>(null);
  const [registry, setRegistry] = useState<WorkspaceRegistryType | null>(null);
  const [store, setStore] = useState<WorkspaceStore | null>(null);
  const [recent, setRecent] = useState<WorkspaceEntry[]>([]);
  const [report, setReport] = useState<StorageReport | null>(null);
  const [adminBusy, setAdminBusy] = useState(false);
  // One recorder per session. Created lazily and only in dev mode — nothing records otherwise.
  const [recorder] = useState(() => (devMode() ? new DiagnosticsRecorder() : null));

  // The local workspace catalog persists across reloads (IndexedDB), falling back to memory where it is unavailable.
  useEffect(() => {
    let cancelled = false;
    void (async () => {
      const opened = indexedDbSupported()
        ? await IndexedDbWorkspaceStore.open("vellum-example-spa")
        : new MemoryWorkspaceStore();
      if (!cancelled) {
        setStore(opened);
        setRegistry(new WorkspaceRegistry(opened));
      }
    })();
    return () => {
      cancelled = true;
    };
  }, []);

  const reloadRecent = useCallback(() => {
    void registry?.list().then(setRecent);
  }, [registry]);
  useEffect(() => reloadRecent(), [reloadRecent]);

  // The storage report is main-thread only (registry + store), so it refreshes without spinning up a worker.
  const reloadReport = useCallback(() => {
    if (!registry || !store) return;
    const admin = new WorkspaceAdmin({ registry, store, facadeFor: readOnlyFacade });
    void admin.usage().then(setReport).catch(() => setReport(null));
  }, [registry, store]);
  useEffect(() => reloadReport(), [reloadReport, recent]);

  /**
   * Runs a destructive `WorkspaceAdmin` action that needs each project's own worker: it spins up transient engine
   * workers on demand via `facadeFor` (a plain forget/revert/reset needs no checkout), tears every one down in the
   * `finally`, and then refreshes the catalog + storage report. The panel stays disabled while an action is in flight.
   */
  const runAdmin = useCallback(
    async (action: (admin: WorkspaceAdmin) => Promise<unknown>) => {
      if (!client || !registry || !store) return;
      const workers: Worker[] = [];
      const facadeFor = async (projectId: string): Promise<WorkspaceFacade> => {
        // The workspace's own branch, as the editor registered it. This was the literal "main", while the editor opens
        // the project's first branch, normally the default ("trunk"), and a branch is part of a workspace's storage
        // name. So Forget opened, and forgot, a workspace that did not exist; it removed the catalog entry and left the
        // real one, pending edits included, on disk to come back on the next open. Found in a real browser.
        const branch = (await registry.get(projectId))?.branch ?? DEFAULT_BRANCH;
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
        return workspaceFacade(recorder ? recordingRpc(rpc, recorder, projectId) : rpc, { registry, projectId });
      };
      setAdminBusy(true);
      try {
        await action(new WorkspaceAdmin({ registry, store, facadeFor, client, clearCaches: () => clearReadCache() }));
      } finally {
        for (const worker of workers) worker.terminate();
        setAdminBusy(false);
        reloadRecent();
        reloadReport();
      }
    },
    [client, registry, store, recorder, reloadRecent, reloadReport],
  );

  /**
   * The open editor's binding `forget`, registered by `EditPanel` while it is mounted. The project open in the editor
   * can only be forgotten through it: its worker holds the workspace's single-writer handle, so the transient worker
   * `runAdmin` would open for that project is refused. Forgetting through the binding also empties the editor's display
   * rather than leaving it on a deleted workspace.
   */
  const editorForget = useRef<(() => Promise<void>) | null>(null);
  const registerEditorForget = useCallback((forget: (() => Promise<void>) | null) => {
    editorForget.current = forget;
  }, []);

  /** Forgets the project open in the editor through its binding, then drops its catalog entry and closes it. */
  const forgetOpen = useCallback(async (): Promise<boolean> => {
    const forgetEditor = editorForget.current;
    if (!forgetEditor || !selected) return false;
    setAdminBusy(true);
    try {
      await forgetEditor();
      await registry?.remove(selected);
      editorForget.current = null;
      setSelected(null);
    } finally {
      setAdminBusy(false);
      reloadRecent();
      reloadReport();
    }
    return true;
  }, [selected, registry, reloadRecent, reloadReport]);

  const forget = useCallback(
    async (projectId: string) => {
      if (projectId === selected && (await forgetOpen())) return;
      await runAdmin((admin) => admin.forget(projectId));
      if (selected === projectId) setSelected(null);
    },
    [runAdmin, selected, forgetOpen],
  );

  /** Forget-all and reset: the open project first, through its binding, then the admin takes the rest. */
  const forgetOpenThen = useCallback(
    async (action: (admin: WorkspaceAdmin) => Promise<unknown>) => {
      await forgetOpen();
      await runAdmin(action);
      setSelected(null);
    },
    [forgetOpen, runAdmin],
  );

  if (!client) {
    return <LoginForm onConnected={(c, user) => { setClient(c); setUsername(user); }} recorder={recorder} />;
  }

  async function disconnect() {
    setSelected(null);
    setClient(null);
    setUsername(null);
    await client?.logout();
    // Drop the offline read cache so a signed-out browser can't serve the previous session's reads.
    await clearReadCache().catch(() => undefined);
  }

  return (
    <VellumProvider client={client}>
      <header className="topbar">
        <h1>Vellum · Rubric SPA</h1>
        <button type="button" onClick={disconnect}>
          Disconnect
        </button>
      </header>
      <main className="layout">
        <div className="sidebar">
          <ProjectList selected={selected} onSelect={setSelected} />
          <LocalCatalog entries={recent} selected={selected} onSelect={setSelected} onForget={forget} />
          <ManageLocalData
            report={report}
            entries={recent}
            busy={adminBusy}
            onForget={forget}
            onForgetAll={() => void forgetOpenThen((admin) => admin.forgetAll())}
            onReset={() => void forgetOpenThen((admin) => admin.reset())}
            onClearCaches={() => void runAdmin((admin) => admin.clearCaches())}
          />
          {recorder ? <DiagnosticsPanel recorder={recorder} /> : null}
        </div>
        {selected ? (
          <ProjectDetail
            projectId={selected}
            registry={registry}
            onRegistered={reloadRecent}
            me={username}
            recorder={recorder}
            onEditorForget={registerEditorForget}
          />
        ) : (
          <section className="panel empty">
            Select a project to see its Rubric schema, structure, history, and collaborators.
          </section>
        )}
      </main>
    </VellumProvider>
  );
}
