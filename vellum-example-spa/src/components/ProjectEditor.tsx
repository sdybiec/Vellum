import type { DiagnosticsRecorder, VellumClient, VersionEvent } from "@emf-vellum/client";
import { useEngineWorkspace } from "../useEngineWorkspace";
import { EditPanel } from "./EditPanel";

/**
 * Owns the offline engine's lifecycle for a project and renders the {@link EditPanel} once it is ready. Kept separate
 * from {@link EditPanel} (which takes an already-opened facade, so it is unit-testable without a worker) and mounted by
 * {@link ProjectDetail} only after the project's branch is known, so the engine opens on the right branch from the
 * start. It renders a status line while the engine is opening / held by another tab / unavailable.
 */
export function ProjectEditor({
  client,
  projectId,
  branch,
  remoteEvent,
  onCommitted,
  recorder = null,
  onEditorForget,
}: {
  client: VellumClient;
  projectId: string;
  branch: string;
  remoteEvent?: VersionEvent | null;
  onCommitted?: () => void;
  recorder?: DiagnosticsRecorder | null;
  /** Receives the editor's binding `forget` while the editor is mounted, and null after. */
  onEditorForget?: (forget: (() => Promise<void>) | null) => void;
}) {
  const engine = useEngineWorkspace(client, projectId, branch, recorder);

  if (engine.status === "opening") {
    return <p className="muted">Opening the offline engine…</p>;
  }
  if (engine.status === "busy") {
    return <p className="muted">The offline workspace is open in another tab (single writer) — edit there.</p>;
  }
  if (engine.status === "unavailable" || !engine.facade) {
    const detail = engine.error instanceof Error ? `: ${engine.error.message}` : "";
    return (
      <p className="muted">
        Offline editor unavailable{detail}. Build the engine with{" "}
        <code>mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore package</code>.
      </p>
    );
  }
  return (
    <EditPanel facade={engine.facade} remoteEvent={remoteEvent} onCommitted={onCommitted} onEditorForget={onEditorForget} />
  );
}
