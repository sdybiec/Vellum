<script setup lang="ts">
import { ref } from "vue";
import { VellumClient } from "@emf-vellum/client";

/**
 * The connect screen: a server URL plus credentials, emitting the logged-in {@link VellumClient} on success.
 *
 * `VellumClient.open` is synchronous and does no I/O; `login` is the call that talks to the server and establishes
 * the session every later request carries. `connect` is injectable so a test can supply a scripted transport.
 */
const props = withDefaults(defineProps<{ connect?: (baseUrl: string) => VellumClient }>(), {
  connect: (baseUrl: string) => VellumClient.open(baseUrl),
});
const emit = defineEmits<{ connected: [client: VellumClient] }>();

const baseUrl = ref("__SERVER_URL__");
const username = ref("");
const password = ref("");
const error = ref<string | null>(null);
const busy = ref(false);

async function submit(): Promise<void> {
  busy.value = true;
  error.value = null;
  const client = props.connect(baseUrl.value);
  try {
    await client.login(username.value, password.value);
    emit("connected", client);
  } catch (err) {
    error.value = err instanceof Error ? err.message : String(err);
    busy.value = false;
  }
}
</script>

<template>
  <form class="panel" @submit.prevent="submit">
    <h1>__APP_TITLE__</h1>
    <label>
      Server
      <input v-model="baseUrl" placeholder="https://vellum.example" />
    </label>
    <label>
      Username
      <input v-model="username" autocomplete="username" />
    </label>
    <label>
      Password
      <input v-model="password" type="password" autocomplete="current-password" />
    </label>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <button type="submit" class="primary" :disabled="busy">{{ busy ? "Connecting…" : "Connect" }}</button>
  </form>
</template>
