<script setup lang="ts">
import { ref } from "vue";
import { VellumClient, recordingFetch, type DiagnosticsRecorder } from "@emf-vellum/client";

/** The connect screen: a server URL + credentials; on success it emits the logged-in {@link VellumClient}. */
const props = withDefaults(
  defineProps<{
    /** How to open a client from a base URL — injectable so tests can supply one with a scripted transport. */
    connect?: ((baseUrl: string) => VellumClient) | null;
    /** The Sync Trace recorder in dev mode, so the login call itself is recorded — often the one that matters. */
    recorder?: DiagnosticsRecorder | null;
  }>(),
  { connect: null, recorder: null },
);

const open = (url: string): VellumClient =>
  props.connect
    ? props.connect(url)
    : VellumClient.open(url, props.recorder ? { fetch: recordingFetch(globalThis.fetch.bind(globalThis), props.recorder) } : {});

const emit = defineEmits<{ connected: [client: VellumClient, username: string] }>();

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

const baseUrl = ref(defaultServer());
const username = ref("");
const password = ref("");
const error = ref<string | null>(null);
const busy = ref(false);

async function submit(): Promise<void> {
  busy.value = true;
  error.value = null;
  const client = open(baseUrl.value);
  try {
    await client.login(username.value, password.value);
    emit("connected", client, username.value);
  } catch (err) {
    error.value = err instanceof Error ? err.message : String(err);
    busy.value = false;
  }
}
</script>

<template>
  <form class="panel login" @submit.prevent="submit">
    <h1>Vellum · Rubric SPA</h1>
    <label>Server<input v-model="baseUrl" placeholder="https://vellum.example" /></label>
    <label>Username<input v-model="username" autocomplete="username" /></label>
    <label>Password<input v-model="password" type="password" autocomplete="current-password" /></label>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <button type="submit" :disabled="busy">{{ busy ? "Connecting…" : "Connect" }}</button>
  </form>
</template>
