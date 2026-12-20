import { VellumClient } from "@emf-vellum/client";
import type { VellumClientOptions } from "@emf-vellum/client";
import { LocalVellumServer } from "./sidecar.js";
import type { SidecarConfig } from "./sidecar.js";

/** A running local server plus a logged-in client pointed at it, and the teardown that unwinds both. */
export interface LocalVellumSession {
  readonly client: VellumClient;
  readonly server: LocalVellumServer;
  readonly baseUrl: string;
  /** Log out (best-effort) and stop the sidecar. */
  dispose(): Promise<void>;
}

export interface BootstrapDeps {
  /** The `fetch` the client uses; defaults to global `fetch`. Tests inject a scripted one. */
  readonly fetch?: typeof fetch;
  /** How the server is constructed; tests inject a fake-backed `LocalVellumServer`. */
  readonly makeServer?: (config: SidecarConfig) => LocalVellumServer;
}

/**
 * Start the loopback sidecar and return a logged-in client bound to it — the headless "zero engine port" path.
 * `@emf-vellum/client` runs unchanged; only its base URL differs (localhost instead of a remote server).
 */
export async function startLocalVellum(
  config: SidecarConfig,
  deps: BootstrapDeps = {},
): Promise<LocalVellumSession> {
  const server = deps.makeServer ? deps.makeServer(config) : new LocalVellumServer(config);
  const { baseUrl } = await server.start();

  const options: VellumClientOptions = deps.fetch ? { fetch: deps.fetch } : {};
  const client = VellumClient.open(baseUrl, options);
  await client.login(config.credentials.username, config.credentials.password);

  return {
    client,
    server,
    baseUrl,
    async dispose(): Promise<void> {
      try {
        await client.logout();
      } catch {
        // best-effort — a local logout failure must not block teardown
      }
      await server.stop();
    },
  };
}
