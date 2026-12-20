import { inject, provide, type InjectionKey } from "vue";
import type { VellumClient } from "@emf-vellum/client";

/** The Vue injection key the client is provided under (a symbol, so it can't collide with a string key). */
const VELLUM_CLIENT_KEY: InjectionKey<VellumClient> = Symbol("vellum-client");

/**
 * Provides a {@link VellumClient} to the Vue component tree so descendants can read it with {@link useVellumClient} —
 * the Vue-idiomatic equivalent of React's `<VellumProvider>`. Call it during a component's `setup` (e.g. in the root
 * `App.vue`). The composables themselves take an explicit client, so this is a convenience, not a requirement.
 */
export function provideVellumClient(client: VellumClient): void {
  provide(VELLUM_CLIENT_KEY, client);
}

/**
 * The {@link VellumClient} provided by the nearest ancestor that called {@link provideVellumClient}. Must be called
 * during component `setup` (Vue's `inject` rule); throws if no client has been provided.
 */
export function useVellumClient(): VellumClient {
  const client = inject(VELLUM_CLIENT_KEY, null);
  if (!client) {
    throw new Error("useVellumClient: no VellumClient provided — call provideVellumClient(client) in an ancestor component");
  }
  return client;
}
