import { useState, type FormEvent } from "react";
import { VellumClient, recordingFetch, type DiagnosticsRecorder } from "@emf-vellum/client";

/** How to open a client from a base URL — injectable so tests can supply one with a scripted transport. */
export type Connect = (baseUrl: string) => VellumClient;

/**
 * The default: a plain client, or — in dev mode — one whose `fetch` is wrapped so every HTTP call lands in the
 * Sync Trace. This is the right place for it because it is where the client's `fetch` is chosen; wrapping later
 * would miss the login itself, which is exactly the call a developer wants when auth is the problem.
 */
function defaultConnect(recorder: DiagnosticsRecorder | null): Connect {
  return (baseUrl) =>
    VellumClient.open(baseUrl, recorder ? { fetch: recordingFetch(globalThis.fetch.bind(globalThis), recorder) } : {});
}

/**
 * The server URL to pre-fill: a `?vellumBase=` handoff wins (a shell that points the SPA at its server), else — when the
 * app is itself served over http(s) — this page's own origin (the same-origin case: the server serves the SPA at `/`),
 * else a localhost placeholder for a file:// / non-http load.
 */
function defaultServer(): string {
  if (typeof window === "undefined") return "https://localhost:8443";
  const handoff = new URLSearchParams(window.location.search).get("vellumBase");
  if (handoff) return handoff;
  if (window.location.protocol === "http:" || window.location.protocol === "https:") return window.location.origin;
  return "https://localhost:8443";
}

/** The connect screen: a server URL + credentials; on success it hands the logged-in {@link VellumClient} up. */
export function LoginForm({
  onConnected,
  connect,
  recorder = null,
}: {
  onConnected: (client: VellumClient, username: string) => void;
  connect?: Connect;
  recorder?: DiagnosticsRecorder | null;
}) {
  const open = connect ?? defaultConnect(recorder);
  const [baseUrl, setBaseUrl] = useState(defaultServer);
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  async function submit(event: FormEvent) {
    event.preventDefault();
    setBusy(true);
    setError(null);
    const client = open(baseUrl);
    try {
      await client.login(username, password);
      onConnected(client, username);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
      setBusy(false);
    }
  }

  return (
    <form className="panel login" onSubmit={submit}>
      <h1>Vellum · Rubric SPA</h1>
      <label>
        Server
        <input value={baseUrl} onChange={(e) => setBaseUrl(e.target.value)} placeholder="https://vellum.example" />
      </label>
      <label>
        Username
        <input value={username} onChange={(e) => setUsername(e.target.value)} autoComplete="username" />
      </label>
      <label>
        Password
        <input type="password" value={password} onChange={(e) => setPassword(e.target.value)} autoComplete="current-password" />
      </label>
      {error ? <p className="error" role="alert">{error}</p> : null}
      <button type="submit" disabled={busy}>
        {busy ? "Connecting…" : "Connect"}
      </button>
    </form>
  );
}
