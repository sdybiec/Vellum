<script lang="ts">
  import type { WorkspaceEntry } from "@emf-vellum/client";
  import { createEventDispatcher } from "svelte";

  /**
   * The **local workspace catalog** (`WorkspaceSdk.list`): the projects opened on this device, from a
   * `WorkspaceRegistry` persisted through the browser store. Each row re-selects the project, or forgets it. Hidden
   * until at least one project has been opened.
   */
  export let entries: WorkspaceEntry[] = [];
  export let selected: string | null = null;
  const dispatch = createEventDispatcher<{ select: string; forget: string }>();
</script>

{#if entries.length > 0}
  <nav class="panel projects local" aria-label="Opened locally">
    <div class="panel-head"><h2>Opened locally</h2></div>
    <ul>
      {#each entries as e (e.projectId)}
        <li class="catalog-row">
          <button
            type="button"
            class={e.projectId === selected ? "selected" : ""}
            on:click={() => dispatch("select", e.projectId)}
          >
            {e.name ?? e.projectId} <span class="muted mono">@{e.baseVersion}</span>
          </button>
          <button type="button" class="ghost" title={`Forget ${e.projectId}`} on:click={() => dispatch("forget", e.projectId)}>
            ✕
          </button>
        </li>
      {/each}
    </ul>
  </nav>
{/if}
