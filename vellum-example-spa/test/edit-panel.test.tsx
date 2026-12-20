import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { WorkspaceFacade } from "@emf-vellum/client";
import { EditPanel } from "../src/components/EditPanel";

/** An in-memory stand-in for the offline `WorkspaceFacade`: a one-element project with a string `title` attribute. */
class FakeFacade {
  private pendingOps: unknown[] = [];
  version = "v0";
  private title = "orig";
  calls: string[] = [];
  async project<T = unknown>(): Promise<T> {
    return {
      elements: [{ id: "book", type: "Book", attributes: { title: { k: "s", v: this.title } } }],
    } as T;
  }
  async pending<T = unknown>(): Promise<T[]> {
    return this.pendingOps.slice() as T[];
  }
  async hasPending(): Promise<boolean> {
    return this.pendingOps.length > 0;
  }
  async baseVersion(): Promise<string> {
    return this.version;
  }
  async edit(ops: unknown[]): Promise<void> {
    this.calls.push("edit");
    this.pendingOps.push(...ops);
  }
  /** A commit another client made, waiting on the server until this engine pulls it. */
  private remote: { version: string; title: string } | null = null;
  /**
   * Simulate another client's commit: it lands on the **server**, and this engine does not move until something
   * calls `update`, as in the real engine. This fake used to move the engine's base itself, "as a real update would",
   * which let a panel that only called `refresh()` pass this test while the real app never showed a remote commit.
   */
  commitRemotely(version: string, title: string): void {
    this.remote = { version, title };
  }
  async commitWithRebase(_m: string, _p?: string): Promise<{ phase: string; commit: { status: string; version: string } }> {
    this.calls.push("commitWithRebase");
    this.pendingOps = [];
    this.version = "v1";
    return { phase: "commit", commit: { status: "COMMITTED", version: "v1" } };
  }
  /** Pulls a waiting remote commit into the engine, as the real `update` does. */
  async update(): Promise<unknown> {
    this.calls.push("update");
    if (!this.remote) return { status: "UP_TO_DATE", version: this.version };
    this.version = this.remote.version;
    this.title = this.remote.title;
    this.remote = null;
    return { status: "MERGED", version: this.version };
  }
  // Unused by EditPanel but part of the facade surface.
  async commit(): Promise<unknown> {
    return { status: "NOTHING_TO_COMMIT", version: this.version };
  }
  async sync(): Promise<unknown> {
    return { phase: "commit" };
  }
}
const asFacade = (f: FakeFacade) => f as unknown as WorkspaceFacade;

afterEach(() => cleanup());

describe("EditPanel", () => {
  it("registers its binding's forget with the app, and that forget empties the panel; unmounting clears it", async () => {
    // The app forgets the project open in the editor through this registration: the editor's worker is the only one
    // allowed to hold its workspace. Before, the app forgot through another worker on the wrong branch, and nothing
    // was deleted.
    const facade = Object.assign(new FakeFacade(), {
      forgot: 0,
      async forget(): Promise<void> {
        facade.forgot++;
      },
    });
    const seen: Array<(() => Promise<void>) | null> = [];
    const { unmount } = render(<EditPanel facade={asFacade(facade)} onEditorForget={(f) => seen.push(f)} />);
    await waitFor(() => expect(screen.getByText(/base v0/)).toBeDefined());
    const registered = [...seen].reverse().find((f) => f !== null);
    expect(typeof registered).toBe("function");
    await act(async () => {
      await registered!();
    });
    expect(facade.forgot).toBe(1);
    await waitFor(() => expect(screen.getByText(/base —/)).toBeDefined());
    unmount();
    expect(seen[seen.length - 1]).toBeNull();
  });

  it("shows the base version and the derived string-attribute target", async () => {
    render(<EditPanel facade={asFacade(new FakeFacade())} />);
    // Wait on the value being asserted, not on a different signal that lands earlier: `base v0` and the input
    // are filled by separate async reads, so waiting on the former and then reading the latter synchronously is
    // a race (audit ledger, the fourth intermittent test).
    await waitFor(() => expect((screen.getByLabelText(/New value/) as HTMLInputElement).value).toBe("orig"));
    expect(screen.getByText(/base v0/)).toBeDefined();
    expect(screen.getByRole("option", { name: /book · title/ })).toBeDefined();
  });

  it("records an edit into pending, then commits with commitWithRebase", async () => {
    const facade = new FakeFacade();
    const onCommitted = vi.fn();
    render(<EditPanel facade={asFacade(facade)} onCommitted={onCommitted} />);
    await waitFor(() => expect(screen.getByText(/base v0/)).toBeDefined());

    // Change the value and record — Record is enabled only when the value differs from current.
    fireEvent.change(screen.getByLabelText(/New value/), { target: { value: "edited" } });
    fireEvent.click(screen.getByRole("button", { name: /record edit/i }));
    await waitFor(() => expect(screen.getByText(/1 pending/)).toBeDefined());
    expect(facade.calls).toContain("edit");

    // Commit pushes via commitWithRebase and reports the committed version up.
    fireEvent.click(screen.getByRole("button", { name: /commit \(rebase\)/i }));
    await waitFor(() => expect(onCommitted).toHaveBeenCalledTimes(1));
    expect(facade.calls).toContain("commitWithRebase");
    await waitFor(() => expect(screen.getByText(/base v1/)).toBeDefined());
  });

  it("pulls a remote commit into the editor when its version event arrives", async () => {
    const facade = new FakeFacade();
    const event = (version: string) => ({ projectId: "p", branch: "trunk", version });
    const { rerender } = render(<EditPanel facade={asFacade(facade)} remoteEvent={event("v0")} />);
    await waitFor(() => expect(screen.getByText(/base v0/)).toBeDefined());
    expect((screen.getByLabelText(/New value/) as HTMLInputElement).value).toBe("orig");

    // Another client commits: the server's head advances; this engine has not moved.
    facade.commitRemotely("v1", "from-another-client");
    // The version event for the new head arrives → EditPanel pulls it into the engine (ws.update), no reload.
    rerender(<EditPanel facade={asFacade(facade)} remoteEvent={event("v1")} />);

    await waitFor(() => expect(screen.getByText(/base v1/)).toBeDefined());
    // The pulled working state re-seeds the editor with the new server value.
    await waitFor(() =>
      expect((screen.getByLabelText(/New value/) as HTMLInputElement).value).toBe("from-another-client"),
    );
    expect(facade.calls).toContain("update");
  });

  it("disables Record when the value is unchanged and Commit when nothing is pending", async () => {
    render(<EditPanel facade={asFacade(new FakeFacade())} />);
    await waitFor(() => expect(screen.getByText(/base v0/)).toBeDefined());
    expect((screen.getByRole("button", { name: /record edit/i }) as HTMLButtonElement).disabled).toBe(true);
    expect((screen.getByRole("button", { name: /commit \(rebase\)/i }) as HTMLButtonElement).disabled).toBe(true);
  });
});
