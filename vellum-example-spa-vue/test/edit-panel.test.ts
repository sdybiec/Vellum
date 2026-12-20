import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/vue";
import { afterEach, describe, expect, it } from "vitest";
import type { WorkspaceFacade } from "@emf-vellum/client";
import EditPanel from "../src/components/EditPanel.vue";
import { stringTargets } from "../src/targets";

/**
 * The edit panel takes an already-opened facade, so the whole record → commit loop tests with no worker and no engine.
 * A base+pending fake is enough: what is under test is the panel's use of the adapter's workspace composable.
 */

/** Base + pending, enough for the working reads to reflect the edit verbs. */
class FakeFacade {
  private ops: unknown[] = [];
  version = "v0";
  committed: string[] = [];
  constructor(private base: unknown) {}
  async project(): Promise<unknown> {
    return this.base;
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
  async commitWithRebase(message: string): Promise<{ phase: string; commit: { status: string; version: string } }> {
    this.committed.push(message);
    this.ops = [];
    this.version = "v1";
    return { phase: "commit", commit: { status: "COMMITTED", version: this.version } };
  }
  async refresh(): Promise<void> {}
  /** A commit another client made, waiting on the server until this engine pulls it. */
  private remote: { version: string; base: unknown } | null = null;
  /** Another client's commit lands on the **server**; this engine moves only when something calls `update`. */
  commitRemotely(version: string, base: unknown): void {
    this.remote = { version, base };
  }
  pulled = 0;
  /** Pulls a waiting remote commit into the engine, as the real `update` does. */
  async update(): Promise<{ status: string; version: string }> {
    this.pulled++;
    if (!this.remote) return { status: "UP_TO_DATE", version: this.version };
    this.version = this.remote.version;
    this.base = this.remote.base;
    this.remote = null;
    return { status: "MERGED", version: this.version };
  }
}
const asFacade = (f: FakeFacade) => f as unknown as WorkspaceFacade;

const project = { elements: [{ id: "book", attributes: { title: { k: "s", v: "orig" }, isbn: { k: "i", v: 5 } } }] };

afterEach(() => cleanup());

describe("stringTargets", () => {
  it("finds string attributes and ignores other value kinds", () => {
    expect(stringTargets(project)).toEqual([{ element: "book", feature: "title", current: "orig" }]);
  });

  it("is safe on a null or shapeless project", () => {
    expect(stringTargets(null)).toEqual([]);
    expect(stringTargets({})).toEqual([]);
  });
});

describe("EditPanel", () => {
  it("registers its binding's forget with the app, and that forget empties the panel; unmounting clears it", async () => {
    // The app forgets the project open in the editor through this registration: the editor's worker is the only one
    // allowed to hold its workspace. Before, the app forgot through another worker on the wrong branch, and nothing
    // was deleted.
    const facade = Object.assign(new FakeFacade(project), {
      forgot: 0,
      async forget(): Promise<void> {
        facade.forgot++;
      },
    });
    const seen: Array<(() => Promise<void>) | null> = [];
    const { unmount } = render(EditPanel, {
      props: { facade: asFacade(facade), onEditorForget: (f: (() => Promise<void>) | null) => seen.push(f) },
    });
    await waitFor(() => expect(screen.getByText(/base v0/)).toBeDefined());
    const registered = [...seen].reverse().find((f) => f !== null);
    expect(typeof registered).toBe("function");
    await registered!();
    expect(facade.forgot).toBe(1);
    await waitFor(() => expect(screen.getByText(/base —/)).toBeDefined());
    unmount();
    expect(seen[seen.length - 1]).toBeNull();
  });


  it("pulls a remote commit into the editor when its version event arrives", async () => {
    // The panel used to call refresh(), which only re-reads the engine; a remote commit has not moved the engine, so
    // the real app's editor stayed at the old base. This fake moves only on update(), as the real engine does.
    const facade = new FakeFacade(project);
    const event = (version: string) => ({ projectId: "p", branch: "trunk", version });
    const { rerender } = render(EditPanel, { props: { facade: asFacade(facade), remoteEvent: event("v0") } });
    await waitFor(() => expect(screen.getByText(/base v0/)).toBeDefined());

    facade.commitRemotely("v1", {
      elements: [{ id: "book", attributes: { title: { k: "s", v: "from-another-client" }, isbn: { k: "i", v: 5 } } }],
    });
    await rerender({ facade: asFacade(facade), remoteEvent: event("v1") });

    await waitFor(() => expect(screen.getByText(/base v1/)).toBeDefined());
    await waitFor(() =>
      expect((screen.getByLabelText(/new value/i) as HTMLInputElement).value).toBe("from-another-client"),
    );
    expect(facade.pulled).toBeGreaterThan(0);
  });
  it("keeps what the user typed when the project is re-read unchanged", async () => {
    // A re-read builds new objects for the same attribute. The panel used to watch the target object, so any re-read
    // (an update that found nothing, a refresh) reset the box to the current value and disabled Record edit: the
    // server-UI tier failed once on exactly that, between its fill and its click.
    class Rereading extends FakeFacade {
      override async project(): Promise<unknown> {
        return JSON.parse(JSON.stringify(await super.project()));
      }
    }
    const facade = new Rereading(project);
    const event = (version: string) => ({ projectId: "p", branch: "trunk", version });
    const { rerender } = render(EditPanel, { props: { facade: asFacade(facade), remoteEvent: event("v0") } });
    await waitFor(() => expect(screen.getByText(/base v0/)).toBeDefined());

    const input = screen.getByLabelText(/new value/i) as HTMLInputElement;
    await fireEvent.update(input, "typed by the user");
    const pulls = facade.pulled;
    await rerender({ facade: asFacade(facade), remoteEvent: event("v0-again") });
    await waitFor(() => expect(facade.pulled).toBeGreaterThan(pulls));
    await new Promise((r) => setTimeout(r, 20));

    expect(input.value).toBe("typed by the user");
    expect((screen.getByRole("button", { name: /record edit/i }) as HTMLButtonElement).disabled).toBe(false);
  });

  it("records an edit and then commits it with rebase", async () => {
    const facade = new FakeFacade(project);
    render(EditPanel, { props: { facade: asFacade(facade) } });

    await waitFor(() => expect(screen.getByText(/base v0/)).toBeDefined());
    const record = screen.getByRole("button", { name: /record edit/i }) as HTMLButtonElement;
    expect(record.disabled).toBe(true); // unchanged value → nothing to record

    await fireEvent.update(screen.getByLabelText(/new value/i), "changed");
    await waitFor(() => expect(record.disabled).toBe(false));
    await fireEvent.click(record);

    await waitFor(() => expect(screen.getByText(/1 pending/)).toBeDefined());

    await fireEvent.click(screen.getByRole("button", { name: /commit \(rebase\)/i }));
    await waitFor(() => expect(facade.committed).toEqual(["edit from the browser"]));
    await waitFor(() => expect(screen.queryByText(/\d+ pending/)).toBeNull()); // the badge, not the prose note
  });

  it("says so when the project has no editable string attributes", async () => {
    render(EditPanel, { props: { facade: asFacade(new FakeFacade({ elements: [] })) } });
    await waitFor(() => expect(screen.getByText(/no editable string attributes/i)).toBeDefined());
  });
});
