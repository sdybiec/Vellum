<script lang="ts">
  import type { DiagnosticsRecorder, VellumClient, VersionEvent } from "@emf-vellum/client";
  import { engineWorkspace } from "../engineWorkspace";
  import EditPanel from "./EditPanel.svelte";
  import { createEventDispatcher } from "svelte";

  /**
   * Owns the offline engine's lifecycle for a project and renders the {@link EditPanel} once it is ready. Kept
   * separate from EditPanel (which takes an already-opened facade, so it unit-tests without a worker) and mounted only
   * after the branch is known, so the engine opens on the right branch from the start.
   *
   * The reactive store assignment below is what drives the worker lifecycle: when `projectId` or `branch` changes a
   * *new* store is built, and Svelte's `$engine` auto-subscription drops the old one — whose last subscriber going
   * away runs `engineWorkspace`'s teardown and terminates the worker. Unmounting does the same.
   */
  export let client: VellumClient;
  export let projectId: string;
  export let branch: string;
  export let remoteEvent: VersionEvent | null = null;
  export let recorder: DiagnosticsRecorder | null = null;
  /** Receives the editor's binding `forget` while the editor is mounted, and null after. */
  export let onEditorForget: ((forget: (() => Promise<void>) | null) => void) | null = null;

  const dispatch = createEventDispatcher<{ committed: void }>();

  $: engine = engineWorkspace(client, projectId, branch, recorder);
</script>

{#if $engine.status === "opening"}
  <p class="muted">Opening the offline engine…</p>
{:else if $engine.status === "busy"}
  <p class="muted">The offline workspace is open in another tab (single writer) — edit there.</p>
{:else if $engine.status === "unavailable" || !$engine.facade}
  <p class="muted">
    Offline editor unavailable{$engine.error instanceof Error ? `: ${$engine.error.message}` : ""}. Build the engine
    with <code>mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore package</code>.
  </p>
{:else}
  <EditPanel facade={$engine.facade} {remoteEvent} {onEditorForget} on:committed={() => dispatch("committed")} />
{/if}
