<script lang="ts">
  import type { VellumClient } from "@emf-vellum/client";
  import { clearReadCache, DiagnosticsRecorder } from "@emf-vellum/client";
  import { devMode } from "./devMode";
  import LoginForm from "./components/LoginForm.svelte";
  import Connected from "./Connected.svelte";

  /**
   * The example SPA in Svelte (ADR 0015 phase 4): a Rubric-model browser workspace on `@emf-vellum/client` +
   * `@emf-vellum/svelte`. The same app as the React example — connect, browse the server catalog and the local "opened"
   * catalog, open a project to see its schema, structure, history, collaborators and auto-update, edit through the
   * offline engine, and manage what the browser keeps.
   *
   * This shell only owns the session, because `setVellumClient` is Svelte *context*: it can only be called while a
   * component initialises, so the client cannot be provided from a branch that renders after login. The connected
   * tree is therefore its own component ({@link Connected}), created once a client exists — which is also what makes
   * `{#key client}` correct: a new session builds a fresh subtree with fresh context.
   */
  let client: VellumClient | null = null;
  let username: string | null = null;
  // One recorder per app. Created only in dev mode — nothing records otherwise.
  const recorder = devMode() ? new DiagnosticsRecorder() : null;

  async function disconnect() {
    const closing = client;
    client = null;
    username = null;
    await closing?.logout();
    // Drop the offline read cache so a signed-out browser can't serve the previous session's reads.
    await clearReadCache().catch(() => undefined);
  }
</script>

{#if !client}
  <LoginForm {recorder} on:connected={(e) => { client = e.detail.client; username = e.detail.username; }} />
{:else}
  {#key client}
    <Connected {client} {username} {recorder} on:disconnect={disconnect} />
  {/key}
{/if}
