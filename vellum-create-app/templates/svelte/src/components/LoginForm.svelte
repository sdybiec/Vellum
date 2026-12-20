<script lang="ts">
  import { VellumClient } from "@emf-vellum/client";
  import { createEventDispatcher } from "svelte";

  /**
   * The connect screen: a server URL plus credentials, dispatching the logged-in {@link VellumClient} up on success.
   *
   * `VellumClient.open` is synchronous and does no I/O; `login` is the call that talks to the server and establishes
   * the session every later request carries. `connect` is injectable so a test can supply a scripted transport.
   */
  export let connect: (baseUrl: string) => VellumClient = (baseUrl) => VellumClient.open(baseUrl);

  const dispatch = createEventDispatcher<{ connected: VellumClient }>();

  let baseUrl = "__SERVER_URL__";
  let username = "";
  let password = "";
  let error: string | null = null;
  let busy = false;

  async function submit() {
    busy = true;
    error = null;
    const client = connect(baseUrl);
    try {
      await client.login(username, password);
      dispatch("connected", client);
    } catch (err) {
      error = err instanceof Error ? err.message : String(err);
      busy = false;
    }
  }
</script>

<form class="panel" on:submit|preventDefault={submit}>
  <h1>__APP_TITLE__</h1>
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
  <button type="submit" class="primary" disabled={busy}>{busy ? "Connecting…" : "Connect"}</button>
</form>
