import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import { registerReadCache } from "@emf-vellum/client";
import { App } from "./App";
import "./styles.css";

// The offline read cache: a service worker that keeps GET responses alive across a network blip, so the catalog and
// metadata views still render offline. A no-op where service workers are unavailable (old browser, non-secure
// context); the failure is swallowed because the app works fine without it.
void registerReadCache("/sw.js").catch(() => undefined);

const root = document.getElementById("root");
if (!root) {
  throw new Error("missing #root");
}
createRoot(root).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
