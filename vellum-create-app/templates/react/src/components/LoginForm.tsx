import { useState, type FormEvent } from "react";
import { VellumClient } from "@emf-vellum/client";

/** How to open a client from a base URL — injectable so a test can supply one with a scripted transport. */
export type Connect = (baseUrl: string) => VellumClient;

/**
 * The connect screen: a server URL plus credentials, handing the logged-in {@link VellumClient} up on success.
 *
 * `VellumClient.open` is synchronous and does no I/O; `login` is the call that talks to the server and establishes
 * the session every later request carries.
 */
export function LoginForm({ onConnected, connect }: { onConnected: (client: VellumClient) => void; connect?: Connect }) {
  const open = connect ?? ((baseUrl: string) => VellumClient.open(baseUrl));
  const [baseUrl, setBaseUrl] = useState("__SERVER_URL__");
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
      onConnected(client);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
      setBusy(false);
    }
  }

  return (
    <form className="panel" onSubmit={submit}>
      <h1>__APP_TITLE__</h1>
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
        <input
          type="password"
          value={password}
          onChange={(e) => setPassword(e.target.value)}
          autoComplete="current-password"
        />
      </label>
      {error ? (
        <p className="error" role="alert">
          {error}
        </p>
      ) : null}
      <button type="submit" className="primary" disabled={busy}>
        {busy ? "Connecting…" : "Connect"}
      </button>
    </form>
  );
}
