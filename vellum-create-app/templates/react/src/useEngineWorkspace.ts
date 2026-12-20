import { useEffect, useState } from "react";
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
 * (ADR 0015 phase 2/4). It spawns the `engine.worker`, connects it over the transpiled-bundle scripts the `vellum-engine`
 * Vite plugin serves, checks out the project into the local workspace, and returns the ready facade — which the UI
 * binds with `@emf-vellum/react`'s `useWorkspace`. The worker is terminated (and a fresh one opened) when `projectId`
 * changes or the component unmounts. A second tab holding the single-writer lock surfaces as `status: "busy"`
 * ({@link WorkspaceBusyError}); a missing engine bundle / failed checkout surfaces as `status: "unavailable"`.
 */
export function useEngineWorkspace(
  client: VellumClient,
  projectId: string,
  branch: string,
  recorder: DiagnosticsRecorder | null = null,
): EngineWorkspace {
  const [state, setState] = useState<EngineWorkspace>({ facade: null, status: "opening", error: null });

  useEffect(() => {
    let disposed = false;
    let worker: Worker | null = null;
    setState({ facade: null, status: "opening", error: null });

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
        setState({ facade, status: "ready", error: null });
      } catch (error) {
        if (disposed) return;
        worker?.terminate();
        // A single-writer lock held by another tab is expected and distinct from a genuine failure.
        const status = error instanceof WorkspaceBusyError ? "busy" : "unavailable";
        setState({ facade: null, status, error });
      }
    })();

    return () => {
      disposed = true;
      worker?.terminate();
    };
  }, [client, projectId, branch, recorder]);

  return state;
}
