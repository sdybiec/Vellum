import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/svelte";
import { afterEach, describe, expect, it } from "vitest";
import type { WorkspaceFacade } from "@emf-vellum/client";
import EditPanel from "../src/components/EditPanel.svelte";

/**
 * The starter's tests, and the pattern worth keeping as the app grows: the offline engine is reached through the
 * `WorkspaceFacade` interface, so a component that takes an opened facade can be tested against an in-memory
 * stand-in — no Web Worker, no J2CL bundle, no server. Everything the engine does that your UI cares about (the
 * working state, the pending log, the base version, the outcome of a commit) crosses that one seam.
 */
class FakeFacade {
  private ops: unknown[] = [];
  private version = "v0";
  private title = "orig";

  async project(): Promise<unknown> {
    return { elements: [{ id: "book", type: "Book", attributes: { title: { k: "s", v: this.title } } }] };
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
  async commitWithRebase(): Promise<{ phase: string; commit: { status: string; version: string } }> {
    this.ops = [];
    this.version = "v1";
    this.title = "edited";
    return { phase: "commit", commit: { status: "COMMITTED", version: this.version } };
  }
  async refresh(): Promise<void> {}
}
const asFacade = (f: FakeFacade) => f as unknown as WorkspaceFacade;

afterEach(() => cleanup());

describe("EditPanel", () => {
  it("derives an edit target from the live working state", async () => {
    render(EditPanel, { props: { facade: asFacade(new FakeFacade()) } });

    // Wait on the value being asserted rather than on some earlier signal: the base version and the input are
    // filled by separate async reads, so waiting on one and reading the other is a race.
    await waitFor(() => expect((screen.getByLabelText(/New value/) as HTMLInputElement).value).toBe("orig"));
    expect(screen.getByText(/base v0/)).toBeDefined();
  });

  it("records an edit into the pending log, then commits it", async () => {
    render(EditPanel, { props: { facade: asFacade(new FakeFacade()) } });
    await waitFor(() => expect((screen.getByLabelText(/New value/) as HTMLInputElement).value).toBe("orig"));

    await fireEvent.input(screen.getByLabelText(/New value/), { target: { value: "changed" } });
    await fireEvent.click(screen.getByRole("button", { name: "Record edit" }));
    await waitFor(() => expect(screen.getByText(/1 pending/)).toBeDefined());

    await fireEvent.click(screen.getByRole("button", { name: "Commit" }));
    await waitFor(() => expect(screen.getByText(/base v1/)).toBeDefined());
    // `\d+ pending` and not `pending`: the paragraph below the controls says "pending log", and a bare match
    // would find it and pass no matter what the badge did.
    expect(screen.queryByText(/\d+ pending/)).toBeNull();
  });
});
