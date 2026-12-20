<script lang="ts">
  import type { VellumClient } from "@emf-vellum/client";
  import { clearReadCache } from "@emf-vellum/client";
  import LoginForm from "./components/LoginForm.svelte";
  import Connected from "./Connected.svelte";

  /**
   * The app shell owns only the session, and hands a real client to {@link Connected}.
   *
   * The split is forced by how `setVellumClient` works: it is Svelte *context*, so it can only be called while a
   * component initialises. A branch that renders after login therefore cannot provide the client — a separate
   * component must, and `{#key client}` makes a new session build a fresh subtree with fresh context.
   */
  let client: VellumClient | null = null;

  async function disconnect() {
    const closing = client;
    client = null;
    await closing?.logout();
    // Drop the offline read cache too, so a signed-out browser cannot serve the previous session's reads.
    await clearReadCache().catch(() => undefined);
  }
</script>

{#if !client}
  <main>
    <LoginForm on:connected={(e) => (client = e.detail)} />
  </main>
{:else}
  {#key client}
    <Connected {client} on:disconnect={disconnect} />
  {/key}
{/if}
