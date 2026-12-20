import { describe, expect, it } from "vitest";
import type { WorkspaceFacade } from "@emf-vellum/client";
import { useDocumentEditor } from "../cookbook/cookbook.js";

/**
 * Drives the Vue cookbook recipe so it cannot rot unnoticed. The doc-drift half of the guard lives in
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

describe("cookbook · Vue", () => {
  it("computes the status from the refs across edit and push", async () => {
    const { status, hasPending, rename, push } = useDocumentEditor(asFacade(new FakeFacade()));

    await waitFor(() => status.value === "All changes pushed");
    expect(hasPending.value).toBe(false);

    await rename();
    await waitFor(() => status.value === "1 unsynced edits");
    expect(hasPending.value).toBe(true);

    await push();
    await waitFor(() => status.value === "All changes pushed");
    expect(hasPending.value).toBe(false);
  });
});

/** Minimal poll — the composable refreshes on its own microtask, so there is nothing to await directly. */
async function waitFor(predicate: () => boolean, attempts = 50): Promise<void> {
  for (let i = 0; i < attempts; i++) {
    if (predicate()) return;
    await new Promise((r) => setTimeout(r, 2));
  }
  throw new Error("condition never held");
}
