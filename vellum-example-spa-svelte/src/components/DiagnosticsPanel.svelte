<script lang="ts">
  import { onDestroy } from "svelte";
  import type { DiagnosticsRecorder, TraceEntry } from "@emf-vellum/client";

  /**
   * The dev-mode diagnostics panel — the browser counterpart of the workbench's Developer perspective (M10). It
   * renders the Sync Trace: every HTTP call and every worker verb the session made, newest first, with the
   * `X-Correlation-Id` that joins a row to the server's log for the same request.
   *
   * Dev-mode only: `Connected` mounts it under `?dev` (or a `vite dev` server), so a production bundle never pays
   * for it. Presentational — the wiring that feeds the recorder lives where the client and workers are built.
   */
  export let recorder: DiagnosticsRecorder;

  let entries: TraceEntry[] = recorder.entries();
  let errorsOnly = false;

  // Subscribe during init, NOT in onMount. Two reasons, one of them load-bearing: the recorder is already
  // collecting, so a row landing between construction and mount would be missed until the next one arrived — and
  // an onMount subscription does not deliver at all under @testing-library/svelte, which was verified by A/B
  // (init-subscribe passes, onMount fails, with everything else held identical). onDestroy tears it down.
  const stop = recorder.subscribe(() => (entries = recorder.entries()));
  onDestroy(stop);

  // Derived from `entries` rather than read off the recorder. `$: summary = recorder.summary()` also happens to
  // work here, but only because Svelte re-runs the block on the same invalidation; deriving from the value the
  // block actually reads does not depend on that, and reads the same either way.
  $: summary = summarize(entries);
  $: rows = (errorsOnly ? entries.filter((e) => e.error) : entries).slice().reverse();

  function summarize(rows_: TraceEntry[]) {
    let errors = 0;
    let totalMillis = 0;
    let slowest: TraceEntry | null = null;
    for (const e of rows_) {
      if (e.error) errors += 1;
      totalMillis += e.durationMillis;
      if (!slowest || e.durationMillis > slowest.durationMillis) slowest = e;
    }
    return { count: rows_.length, errors, totalMillis, slowest };
  }
</script>

<section class="panel diagnostics" aria-label="Diagnostics">
  <div class="panel-head">
    <h2>Sync trace</h2>
    <button type="button" title="Clear the trace" on:click={() => recorder.clear()}>Clear</button>
  </div>

  <p class="muted">
    {summary.count} op{summary.count === 1 ? "" : "s"} · {summary.errors} error{summary.errors === 1 ? "" : "s"} ·
    {summary.totalMillis} ms{#if summary.slowest} · slowest {summary.slowest.op} ({summary.slowest.durationMillis} ms){/if}
  </p>

  <label class="diag-filter"><input type="checkbox" bind:checked={errorsOnly} /> Errors only</label>

  {#if rows.length === 0}
    <p class="muted">Nothing recorded yet.</p>
  {:else}
    <ol class="trace">
      {#each rows as e (e.seq)}
        <li class={e.error ? "trace-row error" : "trace-row"}>
          <span class="mono op">{e.op}</span>
          <span class="mono status">{e.status}</span>
          <span class="muted mono">{e.durationMillis} ms</span>
          {#if e.correlationId}<span class="muted mono corr" title="X-Correlation-Id">{e.correlationId}</span>{/if}
          {#if e.detail}<span class="muted detail">{e.detail}</span>{/if}
        </li>
      {/each}
    </ol>
  {/if}

  <div class="diag-actions">
    <button
      type="button"
      disabled={entries.length === 0}
      on:click={() => void navigator.clipboard?.writeText(recorder.toNdjson()).catch(() => undefined)}
    >
      Copy NDJSON
    </button>
    <span class="muted note">One JSON object per line — paste it into a bug report.</span>
  </div>
</section>
