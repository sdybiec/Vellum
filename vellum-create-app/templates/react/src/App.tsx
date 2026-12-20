import { useState } from "react";
import type { VellumClient } from "@emf-vellum/client";
import { clearReadCache } from "@emf-vellum/client";
import { VellumProvider } from "@emf-vellum/react";
import { LoginForm } from "./components/LoginForm";
import { ProjectPicker } from "./components/ProjectPicker";
import { ProjectEditor } from "./components/ProjectEditor";

/**
 * The app shell: a session, a project selection, and the offline editor for whichever project is selected.
 *
 * `VellumProvider` puts the signed-in client into React context, which is what `@emf-vellum/react`'s hooks
 * (`useProjects`, `useVersionEvents`, `usePresence`) read. The offline engine is *not* in context — it belongs to
 * one project at a time, so {@link ProjectEditor} owns its lifecycle and passes the opened facade down.
 */
export function App() {
  const [client, setClient] = useState<VellumClient | null>(null);
  const [projectId, setProjectId] = useState<string | null>(null);

  async function disconnect() {
    const closing = client;
    setProjectId(null);
    setClient(null);
    await closing?.logout();
    // Drop the offline read cache too, so a signed-out browser cannot serve the previous session's reads.
    await clearReadCache().catch(() => undefined);
  }

  if (!client) {
    return (
      <main>
        <LoginForm onConnected={setClient} />
      </main>
    );
  }

  return (
    <VellumProvider client={client}>
      <main>
        <div className="row" style={{ justifyContent: "space-between" }}>
          <h1>__APP_TITLE__</h1>
          <button type="button" onClick={disconnect}>
            Disconnect
          </button>
        </div>
        <ProjectPicker selected={projectId} onSelect={setProjectId} />
        {projectId ? (
          <ProjectEditor client={client} projectId={projectId} />
        ) : (
          <section className="panel muted">Pick a project to open it into a local workspace.</section>
        )}
      </main>
    </VellumProvider>
  );
}
