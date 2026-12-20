import { act, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import type { WorkspaceFacade } from "@emf-vellum/client";
import { DocumentEditor } from "../cookbook/cookbook.js";

/**
 * Renders the React cookbook recipe so it cannot rot unnoticed. The doc-drift half of the guard lives in
 * `vellum-client-web/test/cookbook.test.ts`, which reads every package's recipe source; this file proves the recipe
 * still *works*, which a text comparison cannot.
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

describe("cookbook · React", () => {
  it("renders the working state, records an edit, shows the unsynced count, then pushes", async () => {
    const facade = new FakeFacade();
    render(<DocumentEditor workspace={asFacade(facade)} />);

    await waitFor(() => expect(screen.getByText("Rename")).toBeDefined());
    expect(screen.queryByText(/unsynced/)).toBeNull(); // clean workspace → no indicator
    expect(screen.getByText("Push").hasAttribute("disabled")).toBe(true);

    await act(async () => screen.getByText("Rename").click());
    expect(screen.getByText("1 unsynced edits")).toBeDefined();
    expect(screen.getByText("Push").hasAttribute("disabled")).toBe(false);

    await act(async () => screen.getByText("Push").click());
    await waitFor(() => expect(screen.queryByText(/unsynced/)).toBeNull()); // pushed → indicator clears
  });
});
