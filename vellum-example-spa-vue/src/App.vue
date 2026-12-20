<script setup lang="ts">
import { ref, type Ref } from "vue";
import type { VellumClient } from "@emf-vellum/client";
import { clearReadCache, DiagnosticsRecorder } from "@emf-vellum/client";
import { devMode } from "./devMode";
import LoginForm from "./components/LoginForm.vue";
import Connected from "./Connected.vue";

/**
 * The example SPA in Vue (ADR 0015 phase 4): a Rubric-model browser workspace on `@emf-vellum/client` + `@emf-vellum/vue`.
 * The same app as the React example — connect, browse the server catalog and the local "opened" catalog, open a
 * project to see its schema, structure, history, collaborators and auto-update, edit through the offline engine, and
 * manage what the browser keeps.
 *
 * This shell only owns the session. `provideVellumClient` puts the client in Vue's injection context, and `provide`
 * does **not** unwrap refs — handing it a `Ref` would give every `useVellumClient()` caller the ref object instead of
 * the client. So the connected tree is its own component ({@link Connected}), created once a real client exists and
 * providing it during its own setup. `:key` on the client rebuilds that subtree for a new session.
 */
// `ref` strips VellumClient's private members from the inferred type; keep the nominal type.
const client = ref<VellumClient | null>(null) as Ref<VellumClient | null>;
const username = ref<string | null>(null);
// One recorder per app. Created only in dev mode — nothing records otherwise.
const recorder = devMode() ? new DiagnosticsRecorder() : null;

function onConnected(connected: VellumClient, user: string): void {
  client.value = connected;
  username.value = user;
}

async function disconnect(): Promise<void> {
  const closing = client.value;
  client.value = null;
  username.value = null;
  await closing?.logout();
  // Drop the offline read cache so a signed-out browser can't serve the previous session's reads.
  await clearReadCache().catch(() => undefined);
}
</script>

<template>
  <LoginForm v-if="!client" :recorder="recorder" @connected="onConnected" />
  <Connected v-else :key="String(client.session())" :client="client" :username="username" :recorder="recorder" @disconnect="disconnect" />
</template>
