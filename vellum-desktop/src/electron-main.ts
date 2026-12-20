import { createRequire } from "node:module";
import { existsSync } from "node:fs";
import { randomBytes } from "node:crypto";
import process from "node:process";
import { electronHost, type ElectronApi } from "./electron.js";
import { runDesktopApp } from "./app.js";
import { resolveBundledResources, desktopConfigFromResources, devCredentials } from "./packaging.js";

/**
 * The Electron main-process entry for the packaged desktop app (ADR 0015 phase 5) — the `main` that
 * `electron-builder` launches. It resolves the bundled JRE / server dist / SPA under `process.resourcesPath`, assembles
 * the {@link runDesktopApp} config, and drives the shell through {@link electronHost}. `electron` is loaded via
 * `createRequire` (not an `import`) so `@emf-vellum/desktop` stays dependency-free and typechecks without `electron`
 * installed; at runtime the Electron process supplies it. All the resolution logic lives in `packaging.ts` and is
 * unit-tested; this file is the thin, browser-untestable shim.
 */
const require = createRequire(import.meta.url);
const electron = require("electron") as ElectronApi;

// `resourcesPath` is Electron-only (absent under plain Node); fall back to the app dir for an unpackaged `electron .` run.
const proc = process as unknown as { resourcesPath?: string; platform: string };
const resourcesPath = proc.resourcesPath ?? process.cwd();

const resources = resolveBundledResources({
  resourcesPath,
  platform: proc.platform,
  exists: existsSync,
});

const config = desktopConfigFromResources(resources, {
  // A per-launch loopback-only dev credential — 128 bits of entropy, never persisted.
  credentials: devCredentials(() => randomBytes(16).toString("hex")),
  // This Electron main is the sidecar's parent: pass our PID so the Java node self-exits if we die without a clean
  // shutdown (a hard crash), rather than orphaning a server that holds the loopback port and file locks.
  parentPid: process.pid,
});

void runDesktopApp(config, electronHost(electron));
