<script lang="ts" context="module">
  /** Human-readable bytes (1 KB = 1024). */
  export function formatBytes(n: number): string {
    if (n < 1024) return `${n} B`;
    const units = ["KB", "MB", "GB"];
    let value = n / 1024;
    let unit = 0;
    while (value >= 1024 && unit < units.length - 1) {
      value /= 1024;
      unit += 1;
    }
    return `${value.toFixed(value < 10 ? 1 : 0)} ${units[unit]}`;
  }
</script>

<script lang="ts">
  import type { StorageReport, WorkspaceEntry } from "@emf-vellum/client";
  import { createEventDispatcher } from "svelte";

  /**
   * The "Manage local data" panel — this app's window onto `WorkspaceAdmin` (ADR 0016). It renders the local storage
   * footprint and the destructive levers an app needs to give users control of what a browser keeps. Presentational:
   * App owns the `WorkspaceAdmin` and passes the report, the catalog and the actions, so the safety tiering (a
   * two-click confirm on the sweeps that drop *every* project) unit-tests without a worker.
   */
  export let report: StorageReport | null = null;
  export let entries: WorkspaceEntry[] = [];
  /** A destructive action is in flight — disable the controls. */
  export let busy = false;

  const dispatch = createEventDispatcher<{ forget: string; forgetAll: void; reset: void; clearCaches: void }>();

  let confirming: "forgetAll" | "reset" | null = null;

  $: estimate = report?.estimate;
  $: percentUsed =
    estimate && estimate.usage !== undefined && estimate.quota
      ? Math.min(100, (estimate.usage / estimate.quota) * 100)
      : null;
</script>

<section class="panel manage-local" aria-label="Manage local data">
  <h2>Manage local data</h2>

  <dl class="storage-summary">
    <div><dt>Projects</dt><dd>{report ? report.projectCount : "—"}</dd></div>
    <div><dt>Snapshots</dt><dd>{report ? formatBytes(report.snapshotBytes) : "—"}</dd></div>
    <div><dt>Catalog</dt><dd>{report ? formatBytes(report.registryBytes) : "—"}</dd></div>
  </dl>

  {#if percentUsed !== null}
    <p class="muted">
      Origin storage: {formatBytes(estimate?.usage ?? 0)} of {formatBytes(estimate?.quota ?? 0)}
      ({percentUsed.toFixed(percentUsed < 10 ? 1 : 0)}%)
    </p>
  {/if}

  <div class="manage-actions">
    <button type="button" disabled={busy} on:click={() => dispatch("clearCaches")}>Clear caches</button>

    {#if confirming === "forgetAll"}
      <button type="button" class="danger" disabled={busy} on:click={() => { confirming = null; dispatch("forgetAll"); }}>
        Really forget all {entries.length}?
      </button>
      <button type="button" class="ghost" on:click={() => (confirming = null)}>Cancel</button>
    {:else if confirming === "reset"}
      <button type="button" class="danger" disabled={busy} on:click={() => { confirming = null; dispatch("reset"); }}>
        Really factory-reset?
      </button>
      <button type="button" class="ghost" on:click={() => (confirming = null)}>Cancel</button>
    {:else}
      <button type="button" disabled={busy || entries.length === 0} on:click={() => (confirming = "forgetAll")}>
        Forget all
      </button>
      <button type="button" disabled={busy} on:click={() => (confirming = "reset")}>Factory reset</button>
    {/if}
  </div>

  <p class="muted note">
    <strong>Clear caches</strong> drops only re-fetchable derived state. <strong>Forget</strong> and
    <strong>Factory reset</strong> discard local work that has not been pushed.
  </p>
</section>
