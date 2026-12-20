import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import { registerReadCache } from "@emf-vellum/client";
import { App } from "./App";
import "./styles.css";

// The offline read cache (ADR 0015 phase 1): keeps the catalog/history/metadata views alive across a network blip.
// A no-op where service workers are unavailable (old browser, non-secure context); failure is swallowed — the app
// works fine without it.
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
