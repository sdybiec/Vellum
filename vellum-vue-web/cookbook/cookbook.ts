/**
 * The Vue half of the web cookbook. The `#region vue-editor` body is quoted verbatim into
 * `docs/vellum-web-cookbook.md`; `test/cookbook.test.ts` drives it, and the drift guard in
 * `vellum-client-web/test/cookbook.test.ts` asserts the doc still matches this source.
 *
 * Vue's adapter is a **composable** returning refs, so the recipe is the `<script setup>` body — the half that carries
 * the logic. It runs headlessly here, with no single-file-component compilation, because refs and `computed` are plain
 * reactivity.
 */
import { computed } from "vue";
import { useWorkspace } from "../src/index.js";
import type { WorkspaceFacade } from "@emf-vellum/client";

// ---- recipe 7 · Vue --------------------------------------------------------------------------------------------

/** What a `<script setup>` block would expose to the template above it. */
export function useDocumentEditor(facade: WorkspaceFacade) {
  // #region vue-editor
  const { project, pending, hasPending, busy, error, edit, commitWithRebase } = useWorkspace(facade);

  // Refs unwrap in the template, so `<span v-if="hasPending">{{ status }}</span>` just works.
  const status = computed(() => {
    if (error.value) return "Could not reach the workspace.";
    if (!project.value) return "Opening…";
    // `hasPending` is the offline-first affordance: work is safe locally, it just has not been pushed yet.
    return hasPending.value ? `${pending.value.length} unsynced edits` : "All changes pushed";
  });

  const rename = () => edit([{ op: "setAttribute", element: "doc", feature: "title", value: "renamed" }]);
  const push = () => commitWithRebase("from the editor");
  // #endregion vue-editor

  return { status, busy, hasPending, rename, push };
}
