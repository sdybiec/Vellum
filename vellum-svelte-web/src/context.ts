import { getContext, setContext } from "svelte";
import type { VellumClient } from "@emf-vellum/client";

/** The Svelte context key the client is stored under (a symbol, so it can't collide with a string key). */
const VELLUM_CLIENT_KEY = Symbol("vellum-client");

/**
 * Puts a {@link VellumClient} into Svelte context so descendant components can read it with {@link getVellumClient} —
 * the Svelte-idiomatic equivalent of React's `<VellumProvider>`. Call it during a component's initialization (e.g. in
 * the root `App.svelte`'s `<script>`). The stores themselves take an explicit client, so context is a convenience, not
 * a requirement.
 */
export function setVellumClient(client: VellumClient): void {
  setContext(VELLUM_CLIENT_KEY, client);
}

/**
 * The {@link VellumClient} from the nearest ancestor that called {@link setVellumClient}. Must be called during
 * component initialization (Svelte's `getContext` rule); throws if no client is in context.
 */
export function getVellumClient(): VellumClient {
  const client = getContext<VellumClient | undefined>(VELLUM_CLIENT_KEY);
  if (!client) {
    throw new Error("getVellumClient: no VellumClient in context — call setVellumClient(client) in an ancestor component");
  }
  return client;
}
