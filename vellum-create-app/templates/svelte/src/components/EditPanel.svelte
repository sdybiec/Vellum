<script lang="ts">
  import type { WorkspaceFacade } from "@emf-vellum/client";
  import { workspaceStore } from "@emf-vellum/svelte";
  import { stringTargets } from "../targets";

  /**
   * The offline editor — one edit → commit round-trip through the engine in the Web Worker.
   *
   * `workspaceStore` subscribes to the facade and pushes a new state on every change to the working state, the
   * pending log, or the base version. Two details are worth keeping when you replace this UI with your own:
   *
   * 1. **`edit` carries a faithful `oldValue`.** It is read out of the live working state, so the change package is
   *    valid against the version it will be applied to. An invented `oldValue` is rejected at commit time.
   * 2. **`commitWithRebase`, not `commit`.** It is the commit-first loop: on a 409 it reconciles against the new
   *    head and retries, carrying an idempotency token so a lost acknowledgement cannot double-apply the work.
   */
  export let facade: WorkspaceFacade;

  const ws = workspaceStore(facade);

  let pick = 0;
  let value = "";
  let message = "edit from the browser";
  let seeded = "";

  $: targets = stringTargets($ws.project);
  $: target = targets[Math.min(pick, targets.length - 1)];

  // Seed the input from the target, and re-seed when the target changes — including when a commit or a remote
  // update moves its current value out from under an untouched draft.
  $: if (target) {
    const key = `${target.element}\u0000${target.feature}\u0000${target.current}`;
    if (key !== seeded) {
      seeded = key;
      value = target.current;
    }
  }

  async function record(): Promise<void> {
    if (!target) return;
    await ws.edit([
      {
        op: "attribute",
        element: target.element,
        feature: target.feature,
        oldValue: { k: "s", v: target.current },
        newValue: { k: "s", v: value },
      },
    ]);
  }
</script>

<section class="panel">
  <div class="row" style="justify-content: space-between">
    <h2>Offline editor</h2>
    <span class="muted">
      base {$ws.baseVersion ?? "—"}
      {#if $ws.hasPending}<span class="badge">{$ws.pending.length} pending</span>{/if}
    </span>
  </div>

  {#if targets.length === 0}
    <p class="muted">No editable string attributes in this project.</p>
  {:else}
    <label>
      Attribute
      <select bind:value={pick} disabled={$ws.busy}>
        {#each targets as t, i (`${t.element}:${t.feature}`)}
          <option value={i}>{t.element} · {t.feature}</option>
        {/each}
      </select>
    </label>
    <label>
      New value
      <input bind:value disabled={$ws.busy} />
    </label>
    <label>
      Commit message
      <input bind:value={message} disabled={$ws.busy} />
    </label>
    <div class="row">
      <button type="button" on:click={record} disabled={$ws.busy || !target || value === target?.current}>
        Record edit
      </button>
      <button
        type="button"
        class="primary"
        on:click={() => void ws.commitWithRebase(message)}
        disabled={$ws.busy || !$ws.hasPending}
      >
        Commit
      </button>
    </div>
  {/if}

  {#if $ws.error}
    <p class="error" role="alert">{$ws.error instanceof Error ? $ws.error.message : String($ws.error)}</p>
  {/if}

  <p class="muted">
    <strong>Record edit</strong> appends to the durable pending log — it survives a reload with the network off.
    <strong>Commit</strong> pushes with <code>commitWithRebase</code>.
  </p>
</section>
