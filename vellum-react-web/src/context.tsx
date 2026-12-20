import { createContext, useContext, type ReactNode } from "react";
import type { VellumClient } from "@emf-vellum/client";

const VellumContext = createContext<VellumClient | null>(null);

/** Provides a {@link VellumClient} to the React tree; the hooks read it from here. */
export function VellumProvider({ client, children }: { client: VellumClient; children: ReactNode }): ReactNode {
  return <VellumContext.Provider value={client}>{children}</VellumContext.Provider>;
}

/** The {@link VellumClient} from the nearest {@link VellumProvider}. Throws if used outside one. */
export function useVellumClient(): VellumClient {
  const client = useContext(VellumContext);
  if (!client) {
    throw new Error("useVellumClient must be used within a <VellumProvider>");
  }
  return client;
}
