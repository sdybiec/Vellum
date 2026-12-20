<script lang="ts">
  import { getVellumClient, projectsStore } from "@emf-vellum/svelte";
  import { createEventDispatcher } from "svelte";

  /**
   * The server catalog. `projectsStore` loads on first subscription and exposes `{ projects, loading, error }` plus
   * `reload()` — worth a button, because a reload that fails while offline leaves the previous list on screen rather
   * than blanking it.
   */
  export let selected: string | null = null;

  const dispatch = createEventDispatcher<{ select: string }>();
  const projects = projectsStore(getVellumClient());
</script>

<nav class="panel" aria-label="Projects">
  <div class="row" style="justify-content: space-between">
    <h2>Projects</h2>
    <button type="button" on:click={() => projects.reload()} title="Refresh">↻</button>
  </div>
  {#if $projects.loading}<p class="muted">Loading…</p>{/if}
  {#if $projects.error}
    <p class="error">{$projects.error instanceof Error ? $projects.error.message : String($projects.error)}</p>
  {/if}
  {#if !$projects.loading && $projects.projects.length === 0}<p class="muted">No projects.</p>{/if}
  <ul>
    {#each $projects.projects as id (id)}
      <li>
        <button type="button" class={id === selected ? "selected" : ""} on:click={() => dispatch("select", id)}>
          {id}
        </button>
      </li>
    {/each}
  </ul>
</nav>
