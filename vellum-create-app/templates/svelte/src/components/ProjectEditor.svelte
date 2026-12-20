<script lang="ts">
  import type { VellumClient } from "@emf-vellum/client";
  import { engineWorkspace } from "../engineWorkspace";
  import EditPanel from "./EditPanel.svelte";

  /**
   * Owns the offline engine's lifecycle for one project, and renders the editor once it is open.
   *
   * The split matters: {@link EditPanel} takes an already-opened facade, so it can be unit-tested against a fake
   * without a Web Worker, while everything that can go wrong at startup is handled here. Two of those cases are not
   * errors and should not read like errors — `busy` means another tab of this browser holds the workspace's
   * single-writer lock, and `unavailable` usually means the J2CL bundle has not been built yet.
   *
   * `engine` is rebuilt whenever `projectId` changes; the previous store's teardown terminates the old worker as its
   * last subscriber goes away.
   */
  export let client: VellumClient;
  export let projectId: string;

  $: engine = engineWorkspace(client, projectId, "main");
</script>

{#if $engine.status === "opening"}
  <section class="panel muted">Opening the offline workspace…</section>
{:else if $engine.status === "busy"}
  <section class="panel muted">This workspace is open in another tab (single writer) — edit there.</section>
{:else if $engine.status === "unavailable" || !$engine.facade}
  <section class="panel muted">
    Offline editing unavailable{$engine.error instanceof Error ? `: ${$engine.error.message}` : ""}. Build the engine
    with <code>mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore package</code> in your Vellum checkout.
  </section>
{:else}
  <EditPanel facade={$engine.facade} />
{/if}
