import { onScopeDispose, ref, watch, type Ref, type MaybeRefOrGetter, toValue } from "vue";
import type { VellumClient, WorkspaceFacade } from "@emf-vellum/client";
import { connectMergeCoreWorker, workspaceFacade, recordingRpc, WorkspaceBusyError, type DiagnosticsRecorder } from "@emf-vellum/client";
import { ENGINE_BUNDLE_URLS } from "@emf-vellum/engine";

/** The lifecycle of the offline engine for one project. */
export type EngineStatus = "opening" | "ready" | "busy" | "unavailable";

export interface UseEngineWorkspace {
  /** The opened facade once `status === "ready"`, else null. */
  facade: Ref<WorkspaceFacade | null>;
  status: Ref<EngineStatus>;
  /** The startup error when `status` is `busy` / `unavailable`, else null. */
  error: Ref<unknown>;
}

/**
 * Opens the offline engine (a J2CL {@link WorkspaceFacade} in a Web Worker) for `projectId` and owns its lifecycle
 * (ADR 0015 phase 2/4) — the Vue spelling of the React example's `useEngineWorkspace`. It takes reactive sources, so
 * changing the project or branch tears the old worker down and opens a fresh one; `onScopeDispose` does the same when
 * the owning component unmounts.
 *
 * A second tab holding the single-writer lock surfaces as `status: "busy"` ({@link WorkspaceBusyError}); a missing
 * engine bundle or a failed checkout surfaces as `status: "unavailable"`.
 */
export function useEngineWorkspace(
  client: VellumClient,
  projectId: MaybeRefOrGetter<string>,
  branch: MaybeRefOrGetter<string>,
  recorder: DiagnosticsRecorder | null = null,
): UseEngineWorkspace {
  const facade = ref<WorkspaceFacade | null>(null) as Ref<WorkspaceFacade | null>;
  const status = ref<EngineStatus>("opening");
  const error = ref<unknown>(null);

  let worker: Worker | null = null;
  let generation = 0;

  function teardown(): void {
    worker?.terminate();
    worker = null;
  }

  async function open(project: string, onBranch: string): Promise<void> {
    const mine = ++generation;
    teardown();
    facade.value = null;
    status.value = "opening";
    error.value = null;
    try {
      const spawned = new Worker(new URL("./engine.worker.ts", import.meta.url));
      worker = spawned;
      const rpc = await connectMergeCoreWorker(spawned, {
        bundleScripts: [...ENGINE_BUNDLE_URLS],
        projectId: project,
        baseUrl: client.baseUrl(),
        sessionId: client.session(),
        branch: onBranch,
      });
      const opened = workspaceFacade(recorder ? recordingRpc(rpc, recorder, project) : rpc);
      await opened.checkout(); // materialize the project locally (or recover it), so the working state is ready
      if (mine !== generation) {
        spawned.terminate(); // a newer open superseded this one while we awaited
        return;
      }
      facade.value = opened;
      status.value = "ready";
    } catch (err) {
      if (mine !== generation) return;
      teardown();
      // A single-writer lock held by another tab is expected and distinct from a genuine failure.
      status.value = err instanceof WorkspaceBusyError ? "busy" : "unavailable";
      error.value = err;
    }
  }

  watch(
    () => [toValue(projectId), toValue(branch)] as const,
    ([project, onBranch]) => void open(project, onBranch),
    { immediate: true },
  );
  onScopeDispose(() => {
    generation += 1; // invalidate any in-flight open
    teardown();
  });

  return { facade, status, error };
}
