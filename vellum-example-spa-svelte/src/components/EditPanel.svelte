<script lang="ts" context="module">
  /** A string-valued attribute on some element — a safe, schema-agnostic edit target derived from the live state. */
  export interface StringTarget {
    element: string;
    feature: string;
    current: string;
  }

  /** A wire string value `{ k: "s", v }`. */
  function isStringValue(v: unknown): v is { k: "s"; v: string } {
    return !!v && typeof v === "object" && (v as { k?: unknown }).k === "s" && typeof (v as { v?: unknown }).v === "string";
  }

  /**
   * Scans the working project for string attributes — elements carry `attributes: { feature: { k, v } }`. Reading the
   * live value means the edit we build has a faithful `oldValue`, so the change package is valid against the current
   * head (exactly how the torture harness derives edits from each actor's live state).
   */
  export function stringTargets(project: unknown): StringTarget[] {
    const elements = (project as { elements?: unknown[] } | null)?.elements;
    if (!Array.isArray(elements)) return [];
    const out: StringTarget[] = [];
    for (const el of elements) {
      const e = el as { id?: unknown; attributes?: Record<string, unknown> };
      if (typeof e.id !== "string" || !e.attributes) continue;
      for (const [feature, value] of Object.entries(e.attributes)) {
        if (isStringValue(value)) out.push({ element: e.id, feature, current: value.v });
      }
    }
    return out;
  }
</script>

<script lang="ts">
  import type { VersionEvent, WorkspaceFacade } from "@emf-vellum/client";
  import { workspaceStore } from "@emf-vellum/svelte";
  import { createEventDispatcher, onDestroy } from "svelte";

  /**
   * Schema-agnostic editing over the offline engine. It picks a string attribute out of the live working state,
   * records the edit into the durable pending log, and pushes with **`commitWithRebase`** — the commit-first,
   * exactly-once-safe path. It auto-refreshes when a remote commit arrives and reports each committed version up.
   */
  export let facade: WorkspaceFacade;
  export let remoteEvent: VersionEvent | null = null;
  /**
   * Receives this editor's binding `forget` while it is mounted, and null when it is destroyed. The app forgets the
   * open project through it: this editor's worker is the only one allowed to hold the workspace, and the binding
   * empties the display instead of leaving it on a deleted workspace.
   */
  export let onEditorForget: ((forget: (() => Promise<void>) | null) => void) | null = null;

  const dispatch = createEventDispatcher<{ committed: void }>();
  const ws = workspaceStore(facade);
  // Registered during init, not in onMount: the store exists by now, and an onMount callback does not run under
  // @testing-library/svelte, as DiagnosticsPanel records from an A/B check. The first version used onMount, and its unit
  // test saw no registration at all. onDestroy unregisters, so the app never holds the forget of an unmounted editor.
  onEditorForget?.(ws.forget);
  onDestroy(() => onEditorForget?.(null));

  let pick = 0;
  let value = "";
  let message = "edit from the browser";
  let seeded = "";

  $: targets = stringTargets($ws.project);
  $: target = targets[Math.min(pick, targets.length - 1)];

  // Seed the input with the current value whenever the selected target changes.
  $: if (target) {
    const key = `${target.element}:${target.feature}:${target.current}`;
    if (key !== seeded) {
      seeded = key;
      value = target.current;
    }
  }

  // Auto-update: pull the engine forward when a remote commit lands, so the editor reflects head. `update` is the pull
  // (merging any local edits, PreferLocal) and refreshes after it. This called `refresh` until it was checked in a
  // real browser: `refresh` only re-reads the engine, which a remote commit has not moved, and the editor stayed at
  // the old base while the online panels beside it advanced. The `.catch` keeps a failed pull out of the console's
  // unhandled rejections; the binding's `error` already shows it.
  let lastRemote: string | null = null;
  $: if (remoteEvent && remoteEvent.version !== lastRemote) {
    lastRemote = remoteEvent.version;
    void ws.update().catch(() => undefined);
  }

  async function record() {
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

  async function commit() {
    const outcome = await ws.commitWithRebase(message);
    if (outcome.phase === "commit" && outcome.commit.status === "COMMITTED") dispatch("committed");
  }
</script>

<div class="editor">
  <h3>
    Offline editor
    <span class="muted"> · base {$ws.baseVersion ?? "—"}</span>
    {#if $ws.hasPending}<span class="badge dirty"> {$ws.pending.length} pending</span>{/if}
  </h3>

  {#if targets.length === 0}
    <p class="muted">No editable string attributes in this project.</p>
  {:else}
    <div class="edit-controls">
      <label>
        Attribute
        <select bind:value={pick} disabled={$ws.busy}>
          {#each targets as t, i (`${t.element}:${t.feature}`)}
            <option value={i}>{t.element} · {t.feature}</option>
          {/each}
        </select>
      </label>
      <label>New value<input bind:value disabled={$ws.busy} /></label>
      <label>Commit message<input bind:value={message} disabled={$ws.busy} /></label>
      <div class="edit-actions">
        <button type="button" on:click={record} disabled={$ws.busy || !target || value === target?.current}>
          Record edit
        </button>
        <button type="button" class="primary" on:click={commit} disabled={$ws.busy || !$ws.hasPending}>
          Commit (rebase)
        </button>
      </div>
    </div>
  {/if}

  {#if $ws.error}
    <p class="error" role="alert">{$ws.error instanceof Error ? $ws.error.message : String($ws.error)}</p>
  {/if}

  <p class="muted note">
    Edits record into the durable pending log; <strong>Commit</strong> pushes with the commit-first
    <code>commitWithRebase</code> loop (exactly-once on a lost-ack retry, spec §7.1/§14.3).
  </p>
</div>
