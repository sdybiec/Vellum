<script lang="ts">
  import type { VellumClient } from "@emf-vellum/client";
  import { setVellumClient } from "@emf-vellum/svelte";
  import { createEventDispatcher } from "svelte";
  import ProjectPicker from "./components/ProjectPicker.svelte";
  import ProjectEditor from "./components/ProjectEditor.svelte";

  /** The signed-in tree: provides the client into context, then owns the project selection. */
  export let client: VellumClient;

  // Must run during init — this is why the connected tree is a separate component from App.
  setVellumClient(client);

  const dispatch = createEventDispatcher<{ disconnect: void }>();
  let projectId: string | null = null;
</script>

<main>
  <div class="row" style="justify-content: space-between">
    <h1>__APP_TITLE__</h1>
    <button type="button" on:click={() => dispatch("disconnect")}>Disconnect</button>
  </div>
  <ProjectPicker selected={projectId} on:select={(e) => (projectId = e.detail)} />
  {#if projectId}
    <ProjectEditor {client} {projectId} />
  {:else}
    <section class="panel muted">Pick a project to open it into a local workspace.</section>
  {/if}
</main>
