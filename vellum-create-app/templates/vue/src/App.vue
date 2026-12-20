<script setup lang="ts">
import { ref, type Ref } from "vue";
import type { VellumClient } from "@emf-vellum/client";
import { clearReadCache } from "@emf-vellum/client";
import LoginForm from "./components/LoginForm.vue";
import Connected from "./Connected.vue";

/**
 * The app shell owns only the session, and hands a real client to {@link Connected}.
 *
 * The split is forced by how injection works: `provide` does **not** unwrap refs, so providing a `Ref<VellumClient>`
 * would hand every `useVellumClient()` caller the ref object instead of the client. The connected tree therefore
 * provides the client during its own setup, and `:key` rebuilds that subtree for a new session.
 */
// `ref` strips VellumClient's private members from the inferred type; keep the nominal type.
const client = ref<VellumClient | null>(null) as Ref<VellumClient | null>;

async function disconnect(): Promise<void> {
  const closing = client.value;
  client.value = null;
  await closing?.logout();
  // Drop the offline read cache too, so a signed-out browser cannot serve the previous session's reads.
  await clearReadCache().catch(() => undefined);
}
</script>

<template>
  <main v-if="!client">
    <LoginForm @connected="(c: VellumClient) => (client = c)" />
  </main>
  <Connected v-else :key="String(client.session())" :client="client" @disconnect="disconnect" />
</template>
