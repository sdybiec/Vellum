import { runMergeCoreWorker, defaultWorkerEnv, type WorkerScope } from "@emf-vellum/client";

/**
 * The SPA's offline-engine Web Worker entry (ADR 0015 phase 2). Vite bundles this as a *classic* worker (see
 * `worker.format` in `vite.config.ts`), so at runtime it can `importScripts` the transpiled J2CL `goog` bundles the
 * `vellum-engine` plugin serves. All the logic lives in `@emf-vellum/client`'s `runMergeCoreWorker`; this is only the shim
 * that binds it to the worker global scope. The main thread drives it with `connectMergeCoreWorker`.
 */
const scope = self as unknown as WorkerScope;
runMergeCoreWorker(scope, defaultWorkerEnv(scope));
