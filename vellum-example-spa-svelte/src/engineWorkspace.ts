import { readable, type Readable } from "svelte/store";
import type { VellumClient, WorkspaceFacade } from "@emf-vellum/client";
import { connectMergeCoreWorker, workspaceFacade, recordingRpc, WorkspaceBusyError, type DiagnosticsRecorder } from "@emf-vellum/client";
import { ENGINE_BUNDLE_URLS } from "@emf-vellum/engine";

/** The lifecycle of the offline engine for one project. */
export type EngineStatus = "opening" | "ready" | "busy" | "unavailable";

export interface EngineWorkspace {
  /** The opened facade once `status === "ready"`, else null. */
  facade: WorkspaceFacade | null;
  status: EngineStatus;
  /** The startup error when `status` is `busy` / `unavailable`, else null. */
  error: unknown;
}

/**
 * Opens the offline engine (a J2CL {@link WorkspaceFacade} in a Web Worker) for `projectId` and owns its lifecycle
 * (ADR 0015 phase 2/4) — the Svelte spelling of the React example's `useEngineWorkspace`. A `readable` store is the
 * right shape here: the start function runs on first subscription and its return value is the teardown, so the worker
 * is terminated exactly when the last subscriber goes away. Callers make a *new* store when `projectId` changes; the
 * old one's teardown fires as its component unmounts.
 *
 * A second tab holding the single-writer lock surfaces as `status: "busy"` ({@link WorkspaceBusyError}); a missing
 * engine bundle or a failed checkout surfaces as `status: "unavailable"`.
 */
export function engineWorkspace(
  client: VellumClient,
  projectId: string,
  branch: string,
  recorder: DiagnosticsRecorder | null = null,
): Readable<EngineWorkspace> {
  return readable<EngineWorkspace>({ facade: null, status: "opening", error: null }, (set) => {
    let disposed = false;
    let worker: Worker | null = null;

    void (async () => {
      try {
        worker = new Worker(new URL("./engine.worker.ts", import.meta.url));
        const rpc = await connectMergeCoreWorker(worker, {
          bundleScripts: [...ENGINE_BUNDLE_URLS],
          projectId,
          baseUrl: client.baseUrl(),
          sessionId: client.session(),
          branch,
        });
        const facade = workspaceFacade(recorder ? recordingRpc(rpc, recorder, projectId) : rpc);
        await facade.checkout(); // materialize the project locally (or recover it), so the working state is ready
        if (disposed) {
          worker.terminate();
          return;
        }
        set({ facade, status: "ready", error: null });
      } catch (error) {
        if (disposed) return;
        worker?.terminate();
        // A single-writer lock held by another tab is expected and distinct from a genuine failure.
        set({ facade: null, status: error instanceof WorkspaceBusyError ? "busy" : "unavailable", error });
      }
    })();

    return () => {
      disposed = true;
      worker?.terminate();
    };
  });
}
