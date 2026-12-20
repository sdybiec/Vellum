/**
 * The React half of the web cookbook. Each `#region id` … `#endregion id` is quoted verbatim into
 * `docs/vellum-web-cookbook.md`; `test/cookbook.test.tsx` renders these components, and the drift guard in
 * `vellum-client-web/test/cookbook.test.ts` asserts the doc still matches this source.
 *
 * The three framework recipes (`react-editor`, `svelte-editor`, `vue-editor`) are deliberately the *same* task in three
 * spellings — render the working state, record an edit, push, and show an unsynced indicator — because the adapters are
 * symmetric by design. Read one and you can read all three.
 */
import { useWorkspace, useProjects, VellumProvider } from "../src/index.js";
import type { WorkspaceFacade } from "@emf-vellum/client";
import type { VellumClient } from "@emf-vellum/client";
import type { ReactNode } from "react";

// ---- recipe 5 · React ------------------------------------------------------------------------------------------

// #region react-editor
export function DocumentEditor({ workspace }: { workspace: WorkspaceFacade }) {
  const { project, hasPending, pending, busy, error, edit, commitWithRebase } = useWorkspace(workspace);

  if (error) return <p role="alert">Could not reach the workspace.</p>;
  if (!project) return <p>Opening…</p>;

  return (
    <>
      <button disabled={busy} onClick={() => edit([{ op: "setAttribute", element: "doc", feature: "title", value: "renamed" }])}>
        Rename
      </button>

      {/* `hasPending` is the offline-first affordance: work is safe locally, it just has not been pushed yet. */}
      {hasPending && <span>{pending.length} unsynced edits</span>}

      <button disabled={busy || !hasPending} onClick={() => commitWithRebase("from the editor")}>
        Push
      </button>
    </>
  );
}
// #endregion react-editor

/** Wires the client into the tree once, at the root; every hook below reads it from context. */
export function App({ client, workspace }: { client: VellumClient; workspace: WorkspaceFacade }): ReactNode {
  return (
    <VellumProvider client={client}>
      <ProjectList />
      <DocumentEditor workspace={workspace} />
    </VellumProvider>
  );
}

function ProjectList() {
  const { projects, loading } = useProjects();
  return loading ? <p>Loading…</p> : <ul>{projects.map((id) => <li key={id}>{id}</li>)}</ul>;
}
