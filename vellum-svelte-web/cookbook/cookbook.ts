/**
 * The Svelte half of the web cookbook. The `#region svelte-editor` body is quoted verbatim into
 * `docs/vellum-web-cookbook.md`; `test/cookbook.test.ts` drives it, and the drift guard in
 * `vellum-client-web/test/cookbook.test.ts` asserts the doc still matches this source.
 *
 * Svelte's adapter is a **store** rather than a hook, so the recipe is written as store usage — which is exactly what a
 * component's `$workspace` auto-subscription compiles to. Keeping it at store level means the recipe runs headlessly,
 * with no `.svelte` compilation step, and stays honest about what the adapter actually provides.
 */
import { workspaceStore, type WorkspaceState } from "../src/index.js";
import type { WorkspaceFacade } from "@emf-vellum/client";

// ---- recipe 6 · Svelte -----------------------------------------------------------------------------------------

/**
 * Returns an unsubscribe handle plus the store, so a caller (or a component's `onDestroy`) can tear the subscription
 * down. In a `.svelte` file you would write `$workspace.hasPending` instead and let the compiler do this.
 */
export function openEditor(facade: WorkspaceFacade, render: (view: string) => void) {
  // #region svelte-editor
  const workspace = workspaceStore(facade);

  // In a .svelte component this is `$workspace` — the compiler writes this subscription for you.
  const stop = workspace.subscribe((state: WorkspaceState) => {
    if (state.error) return render("Could not reach the workspace.");
    if (!state.project) return render("Opening…");

    // `hasPending` is the offline-first affordance: work is safe locally, it just has not been pushed yet.
    render(state.hasPending ? `${state.pending.length} unsynced edits` : "All changes pushed");
  });

  const rename = () => workspace.edit([{ op: "setAttribute", element: "doc", feature: "title", value: "renamed" }]);
  const push = () => workspace.commitWithRebase("from the editor");
  // #endregion svelte-editor

  return { workspace, rename, push, stop };
}
