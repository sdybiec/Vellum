import { describe, expect, it } from "vitest";
import type { WorkspaceFacade } from "@emf-vellum/client";
import { openEditor } from "../cookbook/cookbook.js";

/**
 * Drives the Svelte cookbook recipe so it cannot rot unnoticed. The doc-drift half of the guard lives in
 * `vellum-client-web/test/cookbook.test.ts`; this file proves the recipe still *works*.
 */

/** Base + pending, enough for the working reads to reflect the edit verbs. No worker, no engine. */
class FakeFacade {
  private ops: unknown[] = [];
  version = "v0";
  async project(): Promise<unknown> {
    return { base: { elements: [] }, pending: this.ops };
  }
  async pending(): Promise<unknown[]> {
    return this.ops.slice();
  }
  async hasPending(): Promise<boolean> {
    return this.ops.length > 0;
  }
  async baseVersion(): Promise<string> {
    return this.version;
  }
  async edit(ops: unknown[]): Promise<void> {
    this.ops.push(...ops);
  }
  async commitWithRebase(_m: string, _p?: string): Promise<{ phase: string; version: string }> {
    this.ops = [];
    this.version = "v1";
    return { phase: "commit", version: this.version };
  }
}
const asFacade = (f: FakeFacade) => f as unknown as WorkspaceFacade;

describe("cookbook · Svelte", () => {
  it("renders through the subscription, records an edit, then pushes", async () => {
    const views: string[] = [];
    const { rename, push, stop } = openEditor(asFacade(new FakeFacade()), (v) => views.push(v));

    // Subscribing starts the store, which reads the working state asynchronously.
    await vi_waitFor(() => views.includes("All changes pushed"));

    await rename();
    await vi_waitFor(() => views.includes("1 unsynced edits"));

    await push();
    await vi_waitFor(() => views[views.length - 1] === "All changes pushed");

    stop();
    const seen = views.length;
    await rename(); // unsubscribed → the store no longer renders
    expect(views.length).toBe(seen);
  });
});

/** Minimal poll — the store refreshes on its own microtask, so there is nothing to await directly. */
async function vi_waitFor(predicate: () => boolean, attempts = 50): Promise<void> {
  for (let i = 0; i < attempts; i++) {
    if (predicate()) return;
    await new Promise((r) => setTimeout(r, 2));
  }
  throw new Error("condition never held");
}
