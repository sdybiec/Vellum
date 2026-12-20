<script lang="ts">
  import { VellumClient, recordingFetch, type DiagnosticsRecorder } from "@emf-vellum/client";
  import { createEventDispatcher } from "svelte";

  /** The Sync Trace recorder in dev mode, so the login call itself is recorded — often the one that matters. */
  export let recorder: DiagnosticsRecorder | null = null;
  /** How to open a client from a base URL — injectable so tests can supply one with a scripted transport. */
  export let connect: ((baseUrl: string) => VellumClient) | null = null;

  const open = (url: string): VellumClient =>
    connect
      ? connect(url)
      : VellumClient.open(url, recorder ? { fetch: recordingFetch(globalThis.fetch.bind(globalThis), recorder) } : {});

  const dispatch = createEventDispatcher<{ connected: { client: VellumClient; username: string } }>();

  /**
   * The server URL to pre-fill: a `?vellumBase=` handoff wins (a shell that points the SPA at its server), else — when
   * the app is itself served over http(s) — this page's own origin, else a localhost placeholder.
   */
  function defaultServer(): string {
    if (typeof window === "undefined") return "https://localhost:8443";
    const handoff = new URLSearchParams(window.location.search).get("vellumBase");
    if (handoff) return handoff;
    if (window.location.protocol === "http:" || window.location.protocol === "https:") return window.location.origin;
    return "https://localhost:8443";
  }

  let baseUrl = defaultServer();
  let username = "";
  let password = "";
  let error: string | null = null;
  let busy = false;

  async function submit() {
    busy = true;
    error = null;
    const client = open(baseUrl);
    try {
      await client.login(username, password);
      dispatch("connected", { client, username });
    } catch (err) {
      error = err instanceof Error ? err.message : String(err);
      busy = false;
    }
  }
</script>

<form class="panel login" on:submit|preventDefault={submit}>
  <h1>Vellum · Rubric SPA</h1>
  <label>
    Server
    <input bind:value={baseUrl} placeholder="https://vellum.example" />
  </label>
  <label>
    Username
    <input bind:value={username} autocomplete="username" />
  </label>
  <label>
    Password
    <input type="password" bind:value={password} autocomplete="current-password" />
  </label>
  {#if error}<p class="error" role="alert">{error}</p>{/if}
  <button type="submit" disabled={busy}>{busy ? "Connecting…" : "Connect"}</button>
</form>
