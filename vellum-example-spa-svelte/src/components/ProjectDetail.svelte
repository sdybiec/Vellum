<script lang="ts">
  import type { DiagnosticsRecorder, ProjectDetails, VersionSummary, WorkspaceRegistry, WorkspaceDirectory } from "@emf-vellum/client";
  import { WorkspaceDirectory as Directory } from "@emf-vellum/client";
  import { getVellumClient, presenceStore, versionEventsStore } from "@emf-vellum/svelte";
  import { createEventDispatcher } from "svelte";
  import DirTreeView from "./DirTreeView.svelte";
  import ProjectEditor from "./ProjectEditor.svelte";

  /**
   * A Rubric project's detail view: its recorded metamodel and content-type, its version history, its structure (the
   * element graph, via `WorkspaceSdk.dir`), and the live collaborators. It auto-updates — a remote commit's version
   * event re-fetches — shows "also here" presence, and records the project in the local "opened" catalog.
   */
  export let projectId: string;
  export let registry: WorkspaceRegistry | null = null;
  /** The logged-in username, so "Also here" can exclude this session (the server snapshot is self-inclusive). */
  export let me: string | null = null;
  /** The Sync Trace recorder in dev mode, threaded to the engine worker so commits are recorded too. */
  export let recorder: DiagnosticsRecorder | null = null;
  /** Receives the open editor's binding `forget` while it is mounted, and null after. */
  export let onEditorForget: ((forget: (() => Promise<void>) | null) => void) | null = null;

  const client = getVellumClient();
  const dispatch = createEventDispatcher<{ registered: void }>();

  let details: ProjectDetails | null = null;
  let history: VersionSummary[] = [];
  let dir: WorkspaceDirectory | null = null;
  let dirUnavailable = false;
  let loading = true;
  let error: unknown = null;

  function load() {
    loading = true;
    error = null;
    dir = null;
    dirUnavailable = false;
    Promise.all([client.projects.details(projectId), client.history.history(projectId)]).then(
      ([d, h]) => {
        details = d;
        history = h;
        loading = false;
        const branch = d.branches[0] ?? "main";
        // Record it in the local "opened" catalog (WorkspaceSdk.list), refreshing baseVersion to head.
        void registry?.register({ projectId, branch, baseVersion: d.head, name: projectId }).then(() => dispatch("registered"));
        // dir: materialize the project (GET /checkout) and wrap it in a WorkspaceDirectory to show its structure.
        client.endpoint.checkout(projectId, branch).then(
          (co) => (dir = Directory.of(co.project)),
          () => (dirUnavailable = true),
        );
      },
      (err) => {
        error = err;
        loading = false;
      },
    );
  }

  // Re-load whenever the selected project changes.
  let loadedFor: string | null = null;
  $: if (projectId !== loadedFor) {
    loadedFor = projectId;
    load();
  }

  // Auto-update: a remote commit re-fetches the details + history + structure.
  $: events = versionEventsStore(client, projectId, () => load());
  // "Also here": announce a position once the structure loads, so this session becomes a visible peer — the server
  // only lists *announced* connections. Peers exclude this user, since the server's snapshot is self-inclusive.
  $: presence = presenceStore(client, projectId);
  let announced: string | null = null;
  $: {
    const here = dir?.roots()[0];
    if (here && here !== announced) {
      announced = here;
      presence.announce(here);
    }
  }
  $: others = me ? $presence.peers.filter((p) => p.user !== me) : $presence.peers;
</script>

<section class="panel detail">
  <div class="panel-head">
    <h2>{projectId}</h2>
    <span class="badge {$events.status}" title={`realtime: ${$events.status}`}>● {$events.status}</span>
  </div>

  {#if loading && !details}<p class="muted">Loading…</p>{/if}
  {#if error}<p class="error">{error instanceof Error ? error.message : String(error)}</p>{/if}

  {#if details}
    <dl class="rubric">
      <dt>Rubric schema (metamodel)</dt>
      <dd>{#if details.metamodel}{details.metamodel}{:else}<span class="muted">— none recorded —</span>{/if}</dd>
      <dt>Content-type</dt>
      <dd>{#if details.contentType}{details.contentType}{:else}<span class="muted">— legacy —</span>{/if}</dd>
      <dt>Head</dt>
      <dd class="mono">{details.head}</dd>
      <dt>Branches</dt>
      <dd>{details.branches.join(", ")}</dd>
    </dl>
  {/if}

  <div class="structure">
    <h3>Structure{#if dir}<span class="muted"> · {dir.all().length} elements</span>{/if}</h3>
    {#if dirUnavailable}
      <p class="muted">Structure unavailable for this project.</p>
    {:else if !dir}
      <p class="muted">Loading…</p>
    {:else if dir.roots().length === 0}
      <p class="muted">No elements.</p>
    {:else}
      <ul class="tree" aria-label="Project structure">
        {#each dir.roots() as id (id)}
          {@const tree = dir.subtree(id)}
          {#if tree}<DirTreeView {tree} />{/if}
        {/each}
      </ul>
    {/if}
  </div>

  <div class="alsohere">
    <h3>Also here ({others.length})</h3>
    {#if others.length === 0}
      <p class="muted">No other collaborators.</p>
    {:else}
      <ul>
        {#each others as peer (`${peer.user}:${peer.node}`)}
          <li><strong>{peer.user}</strong> at <span class="mono">{peer.node}</span></li>
        {/each}
      </ul>
    {/if}
  </div>

  <div class="history">
    <h3>History{#if $events.event}<span class="muted"> · latest {$events.event.version}</span>{/if}</h3>
    <ol>
      {#each history as v (v.id)}
        <li>
          <span class="mono">{v.id}</span> · {v.operations} op{v.operations === 1 ? "" : "s"}{v.author ? ` · ${v.author}` : ""}{v.message ? ` — ${v.message}` : ""}
        </li>
      {/each}
    </ol>
  </div>

  {#if details}
    <div class="edit">
      <ProjectEditor
        {client}
        {projectId}
        branch={details.branches[0] ?? "main"}
        remoteEvent={$events.event}
        {recorder}
        {onEditorForget}
        on:committed={load}
      />
    </div>
  {/if}
</section>
