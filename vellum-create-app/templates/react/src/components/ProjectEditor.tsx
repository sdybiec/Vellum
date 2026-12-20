import type { VellumClient } from "@emf-vellum/client";
import { useEngineWorkspace } from "../useEngineWorkspace";
import { EditPanel } from "./EditPanel";

/**
 * Owns the offline engine's lifecycle for one project, and renders the editor once it is open.
 *
 * The split matters: {@link EditPanel} takes an already-opened facade, so it can be unit-tested against a fake
 * without a Web Worker, while everything that can go wrong at startup is handled here. Two of those cases are not
 * errors and should not read like errors — `busy` means another tab of this browser holds the workspace's
 * single-writer lock, and `unavailable` usually means the J2CL bundle has not been built yet.
 */
export function ProjectEditor({ client, projectId }: { client: VellumClient; projectId: string }) {
  const engine = useEngineWorkspace(client, projectId, "main");

  if (engine.status === "opening") {
    return <section className="panel muted">Opening the offline workspace…</section>;
  }
  if (engine.status === "busy") {
    return <section className="panel muted">This workspace is open in another tab (single writer) — edit there.</section>;
  }
  if (engine.status === "unavailable" || !engine.facade) {
    const detail = engine.error instanceof Error ? `: ${engine.error.message}` : "";
    return (
      <section className="panel muted">
        Offline editing unavailable{detail}. Build the engine with{" "}
        <code>mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore package</code> in your Vellum checkout.
      </section>
    );
  }
  return <EditPanel facade={engine.facade} />;
}
