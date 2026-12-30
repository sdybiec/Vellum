import { act, render, renderHook, waitFor } from "@testing-library/react";
import { createElement, type ReactNode } from "react";
import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { VellumClient } from "@emf-vellum/client";
import { VellumProvider, useProjects, usePresence, useVellumClient, useVersionEvents, useWorkspace } from "../src/index.js";
import type { WorkspaceFacade } from "@emf-vellum/client";

const BASE = "https://vellum.example";

/**
 * A fake `EventSource` — `implements EventSource`, built on the real `EventTarget`.
 *
 * The version this replaces modelled exactly the members the hook's stream happened to call and was handed over
 * through `as unknown as EventSource`, a cast that erases every check the compiler could make. What it erased was
 * the one that mattered: no `addEventListener`, so no test here could express a **named** SSE event, and the
 * server's `revoked` / `expired` frames reaching nobody was invisible. TypeScript's DOM library is written outside
 * this repository, so `implements` lets it require members nobody here thought of.
 */
class FakeEventSource extends EventTarget implements EventSource {
  readonly CONNECTING = 0 as const;
  readonly OPEN = 1 as const;
  readonly CLOSED = 2 as const;
  readonly withCredentials = false;
  readyState: number = 0;

  // `EventSource` narrows these past `EventTarget`, so a subclass restates them and delegates straight through.
  override addEventListener<K extends keyof EventSourceEventMap>(type: K,
    listener: (this: EventSource, ev: EventSourceEventMap[K]) => unknown,
    options?: boolean | AddEventListenerOptions): void;
  override addEventListener(type: string, listener: (this: EventSource, event: MessageEvent) => unknown,
    options?: boolean | AddEventListenerOptions): void;
  override addEventListener(type: string, listener: EventListenerOrEventListenerObject,
    options?: boolean | AddEventListenerOptions): void;
  override addEventListener(type: string, listener: unknown, options?: boolean | AddEventListenerOptions): void {
    super.addEventListener(type, listener as EventListenerOrEventListenerObject, options);
  }

  override removeEventListener<K extends keyof EventSourceEventMap>(type: K,
    listener: (this: EventSource, ev: EventSourceEventMap[K]) => unknown,
    options?: boolean | EventListenerOptions): void;
  override removeEventListener(type: string, listener: (this: EventSource, event: MessageEvent) => unknown,
    options?: boolean | EventListenerOptions): void;
  override removeEventListener(type: string, listener: EventListenerOrEventListenerObject,
    options?: boolean | EventListenerOptions): void;
  override removeEventListener(type: string, listener: unknown, options?: boolean | EventListenerOptions): void {
    super.removeEventListener(type, listener as EventListenerOrEventListenerObject, options);
  }

  static instances: FakeEventSource[] = [];
  onopen: ((this: EventSource, ev: Event) => unknown) | null = null;
  onmessage: ((this: EventSource, ev: MessageEvent) => unknown) | null = null;
  onerror: ((this: EventSource, ev: Event) => unknown) | null = null;
  closed = false;
  constructor(readonly url: string) {
    super();
    FakeEventSource.instances.push(this);
  }
  /** A **named** frame. Reaches only listeners registered for it, because `EventTarget` says so — not this class. */
  emitNamed(type: string, data: string): void {
    this.dispatchEvent(new MessageEvent(type, { data }));
  }

  close(): void {
    this.closed = true;
    this.readyState = this.CLOSED;
  }

  emit(data: string): void {
    const event = new MessageEvent("message", { data });
    this.onmessage?.call(this as EventSource, event);
    this.dispatchEvent(event);
  }
}

/**
 * A fake `WebSocket` — `implements WebSocket`, built on the real `EventTarget`, for the same reason as the
 * `EventSource` above. The version this replaces carried a hand-written listener map and reached the hook through
 * `as unknown as WebSocket`; the map was written by the same hand as the code it was testing, so it could only
 * agree with itself about what "a named frame" means.
 */
class FakeWebSocket extends EventTarget implements WebSocket {
  static instances: FakeWebSocket[] = [];

  readonly CONNECTING = 0 as const;
  readonly OPEN = 1 as const;
  readonly CLOSING = 2 as const;
  readonly CLOSED = 3 as const;
  readonly extensions = "";
  readonly protocol = "";
  readonly bufferedAmount = 0;
  binaryType: BinaryType = "blob";
  readyState = 1;
  sent: string[] = [];
  closed = false;

  onopen: ((this: WebSocket, ev: Event) => unknown) | null = null;
  onmessage: ((this: WebSocket, ev: MessageEvent) => unknown) | null = null;
  onerror: ((this: WebSocket, ev: Event) => unknown) | null = null;
  onclose: ((this: WebSocket, ev: CloseEvent) => unknown) | null = null;

  constructor(readonly url: string) {
    super();
    FakeWebSocket.instances.push(this);
  }

  override addEventListener<K extends keyof WebSocketEventMap>(type: K,
    listener: (this: WebSocket, ev: WebSocketEventMap[K]) => unknown,
    options?: boolean | AddEventListenerOptions): void;
  override addEventListener(type: string, listener: EventListenerOrEventListenerObject,
    options?: boolean | AddEventListenerOptions): void;
  override addEventListener(type: string, listener: unknown, options?: boolean | AddEventListenerOptions): void {
    super.addEventListener(type, listener as EventListenerOrEventListenerObject, options);
  }

  override removeEventListener<K extends keyof WebSocketEventMap>(type: K,
    listener: (this: WebSocket, ev: WebSocketEventMap[K]) => unknown,
    options?: boolean | EventListenerOptions): void;
  override removeEventListener(type: string, listener: EventListenerOrEventListenerObject,
    options?: boolean | EventListenerOptions): void;
  override removeEventListener(type: string, listener: unknown, options?: boolean | EventListenerOptions): void {
    super.removeEventListener(type, listener as EventListenerOrEventListenerObject, options);
  }

  send(data: string | ArrayBufferLike | Blob | ArrayBufferView): void {
    if (typeof data === "string") this.sent.push(data);
  }

  /** Delivers a **named** frame, which reaches only its own listeners — never `onmessage`. */
  emitNamed(type: string, data: string): void {
    this.dispatchEvent(new MessageEvent(type, { data }));
  }

  /** Idempotent, as the platform's is: closing a closed socket does nothing and fires nothing. */
  close(code?: number, reason?: string): void {
    if (this.readyState === this.CLOSED) return;
    this.closed = true;
    this.readyState = this.CLOSED;
    const event = closeEvent(code ?? 1000, reason ?? "");
    this.onclose?.call(this as WebSocket, event);
    this.dispatchEvent(event);
  }

  open(): void {
    this.readyState = this.OPEN;
    const event = new Event("open");
    this.onopen?.call(this as WebSocket, event);
    this.dispatchEvent(event);
  }

  emit(data: string): void {
    const event = new MessageEvent("message", { data });
    this.onmessage?.call(this as WebSocket, event);
    this.dispatchEvent(event);
  }
}

/**
 * A `close` event carrying its code and reason. `CloseEvent` is a browser global and is not one in every runtime
 * these tests run under, so the constructor is used where it exists and an `Event` carrying the same fields stands
 * in where it does not.
 */
function closeEvent(code: number, reason: string): CloseEvent {
  const Ctor = (globalThis as { CloseEvent?: new (type: string, init: { code: number; reason: string }) => CloseEvent })
    .CloseEvent;
  if (Ctor) return new Ctor("close", { code, reason });
  return Object.assign(new Event("close"), { code, reason, wasClean: code === 1000 }) as unknown as CloseEvent;
}

/** A mock fetch that answers the ticket mint and a projects listing. */
function mockFetch(): typeof fetch {
  let ticket = 0;
  return (async (input: string, init?: RequestInit) => {
    const path = input.slice(BASE.length).split("?")[0];
    const body =
      path === "/stream-tickets"
        ? { ticket: `tkt-${ticket++}`, expiresInSeconds: 60 }
        : path === "/projects"
          ? { projects: ["alpha", "beta"] }
          : {};
    return new Response(JSON.stringify(body), { status: 200, headers: { "Content-Type": "application/json" } });
  }) as unknown as typeof fetch;
}

function makeClient(): VellumClient {
  return VellumClient.open(BASE, {
    fetch: mockFetch() as never,
    eventSourceFactory: (url) => new FakeEventSource(url),
    webSocketFactory: (url) => new FakeWebSocket(url),
  });
}

function wrapper(client: VellumClient) {
  return ({ children }: { children: ReactNode }) => createElement(VellumProvider, { client, children });
}

beforeEach(() => {
  FakeEventSource.instances = [];
  FakeWebSocket.instances = [];
});
afterEach(() => {
  FakeEventSource.instances = [];
  FakeWebSocket.instances = [];
});

describe("useVellumClient", () => {
  it("throws when used outside a provider", () => {
    expect(() => renderHook(() => useVellumClient())).toThrow(/VellumProvider/);
  });
  it("returns the provided client", () => {
    const client = makeClient();
    const { result } = renderHook(() => useVellumClient(), { wrapper: wrapper(client) });
    expect(result.current).toBe(client);
  });
});

describe("useVersionEvents", () => {
  it("delivers version events and closes the stream on unmount", async () => {
    const client = makeClient();
    const { result, unmount } = renderHook(() => useVersionEvents("proj"), { wrapper: wrapper(client) });

    await waitFor(() => expect(FakeEventSource.instances).toHaveLength(1));
    const source = FakeEventSource.instances[0]!;
    act(() => source.emit(JSON.stringify({ projectId: "proj", branch: "main", version: "v9" })));
    expect(result.current.event).toEqual({ projectId: "proj", branch: "main", version: "v9" });

    unmount();
    expect(source.closed).toBe(true);
  });

  it("subscribes to nothing for a null projectId", () => {
    const client = makeClient();
    const { result } = renderHook(() => useVersionEvents(null), { wrapper: wrapper(client) });
    expect(FakeEventSource.instances).toHaveLength(0);
    expect(result.current.status).toBe("idle");
  });
});

describe("usePresence", () => {
  it("tracks the peer snapshot and closes on unmount", async () => {
    const client = makeClient();
    const { result, unmount } = renderHook(() => usePresence("proj"), { wrapper: wrapper(client) });

    await waitFor(() => expect(FakeWebSocket.instances).toHaveLength(1));
    const socket = FakeWebSocket.instances[0]!;
    act(() => socket.open());
    act(() => socket.emit(JSON.stringify({ t: "present", peers: [{ user: "ana", node: "n1", since: "2026-01-01T00:00:00Z" }] })));
    expect(result.current.peers).toEqual([{ user: "ana", node: "n1", since: "2026-01-01T00:00:00Z" }]);

    act(() => result.current.announce("n2"));
    expect(socket.sent.some((f) => f.includes('"announce"') && f.includes("n2"))).toBe(true);

    unmount();
    expect(socket.closed).toBe(true);
  });
});

describe("useProjects", () => {
  it("loads the project catalog on mount", async () => {
    const client = makeClient();
    const { result } = renderHook(() => useProjects(), { wrapper: wrapper(client) });
    await waitFor(() => expect(result.current.loading).toBe(false));
    expect(result.current.projects).toEqual(["alpha", "beta"]);
    expect(result.current.error).toBeNull();
  });
});

/**
 * A minimal in-memory stand-in for the offline `WorkspaceFacade`: it models base + pending so the working reads
 * (`project` / `pending` / `hasPending` / `baseVersion`) reflect the edit verbs, without a worker or the real engine.
 */
class FakeFacade {
  base: unknown;
  private pendingOps: unknown[] = [];
  version = "v0";
  calls: string[] = [];
  constructor(base: unknown = { elements: [] }) {
    this.base = base;
  }
  async project<T = unknown>(): Promise<T> {
    return { base: this.base, pending: this.pendingOps } as T;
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
  async commit(_message: string): Promise<{ status: string; version: string }> {
    this.calls.push("commit");
    if (this.pendingOps.length === 0) return { status: "NOTHING_TO_COMMIT", version: this.version };
    this.pendingOps = [];
    this.version = "v1";
    return { status: "COMMITTED", version: this.version };
  }
  async commitWithRebase(_message: string, _policy?: string): Promise<{ phase: string; commit: { status: string; version: string } }> {
    this.calls.push("commitWithRebase");
    const commit = await this.commit(_message);
    return { phase: "commit", commit };
  }
  async update(_policy?: string): Promise<{ status: string; version: string }> {
    this.calls.push("update");
    return { status: "UP_TO_DATE", version: this.version };
  }
  async sync(message: string, policy?: string): Promise<{ phase: string; update: unknown; commit?: unknown }> {
    this.calls.push("sync");
    const update = await this.update(policy);
    const commit = await this.commit(message);
    return { phase: "commit", update, commit };
  }
}
const asFacade = (f: FakeFacade) => f as unknown as WorkspaceFacade;

describe("useWorkspace", () => {
  it("loads the working state once the facade is given", async () => {
    const facade = new FakeFacade({ elements: ["seed"] });
    const { result } = renderHook(() => useWorkspace(asFacade(facade)));
    await waitFor(() => expect(result.current.baseVersion).toBe("v0"));
    expect(result.current.project).toEqual({ base: { elements: ["seed"] }, pending: [] });
    expect(result.current.hasPending).toBe(false);
  });

  it("holds an inert binding for a null facade", () => {
    const { result } = renderHook(() => useWorkspace(null));
    expect(result.current.project).toBeNull();
    expect(result.current.baseVersion).toBeNull();
    expect(result.current.pending).toEqual([]);
    expect(result.current.hasPending).toBe(false);
  });

  it("edit records into pending and re-reads the working state", async () => {
    const facade = new FakeFacade();
    const { result } = renderHook(() => useWorkspace(asFacade(facade)));
    await waitFor(() => expect(result.current.baseVersion).toBe("v0"));

    await act(async () => {
      await result.current.edit([{ op: "a" }]);
    });
    expect(result.current.pending).toEqual([{ op: "a" }]);
    expect(result.current.hasPending).toBe(true);
  });

  it("commitWithRebase pushes, refreshes to the new version, and clears pending", async () => {
    const facade = new FakeFacade();
    const { result } = renderHook(() => useWorkspace(asFacade(facade)));
    await waitFor(() => expect(result.current.baseVersion).toBe("v0"));

    await act(async () => {
      await result.current.edit([{ op: "a" }]);
    });
    let outcome: unknown;
    await act(async () => {
      outcome = await result.current.commitWithRebase("m");
    });
    expect(outcome).toEqual({ phase: "commit", commit: { status: "COMMITTED", version: "v1" } });
    expect(result.current.baseVersion).toBe("v1"); // refreshed after the mutation
    expect(result.current.hasPending).toBe(false);
    expect(facade.calls).toContain("commitWithRebase");
  });

  it("surfaces a verb error and clears busy", async () => {
    const facade = new FakeFacade();
    facade.edit = async () => {
      throw new Error("record failed");
    };
    const { result } = renderHook(() => useWorkspace(asFacade(facade)));
    await waitFor(() => expect(result.current.baseVersion).toBe("v0"));

    await act(async () => {
      await expect(result.current.edit([{ op: "a" }])).rejects.toThrow("record failed");
    });
    expect(result.current.error).toBeInstanceOf(Error);
    expect(result.current.busy).toBe(false);
  });

  it("a verb that merges and then fails still refreshes, so the display shows the merged state", async () => {
    // sync = update (merges, moves the base) + commit; the commit can reject after the merge has landed. Refreshing
    // only on success left the display on the pre-merge state while the engine had moved.
    const facade = new FakeFacade();
    const { result } = renderHook(() => useWorkspace(asFacade(facade)));
    await waitFor(() => expect(result.current.baseVersion).toBe("v0"));
    facade.sync = async () => {
      facade.version = "v2";
      throw new Error("commit rejected after the merge");
    };
    await act(async () => {
      await expect(result.current.sync("m")).rejects.toThrow("commit rejected after the merge");
    });
    expect(result.current.baseVersion).toBe("v2");
    expect(result.current.error).toBeInstanceOf(Error);
  });

  it("resolve, mergeFrom and mergeBranch merge into the workspace and refresh", async () => {
    const facade = Object.assign(new FakeFacade(), {
      async resolve(): Promise<{ status: string; version: string }> {
        facade.version = "v3";
        return { status: "MERGED", version: "v3" };
      },
      async mergeFrom(branch: string): Promise<{ status: string; version: string; from: string }> {
        facade.version = "v4";
        return { status: "MERGED", version: "v4", from: branch };
      },
      async mergeBranch(branch: string, options?: { policy?: string }): Promise<{ status: string; from: string }> {
        facade.version = `${branch}:${options?.policy}`; // any change the binding can only show by reading again
        return { status: "MERGED", from: branch };
      },
    });
    const { result } = renderHook(() => useWorkspace(asFacade(facade)));
    await waitFor(() => expect(result.current.baseVersion).toBe("v0"));
    await act(async () => {
      await result.current.resolve("PreferLocal");
    });
    expect(result.current.baseVersion).toBe("v3");
    await act(async () => {
      await result.current.mergeFrom("feature");
    });
    expect(result.current.baseVersion).toBe("v4");
    await act(async () => {
      await result.current.mergeBranch("draft", { policy: "PreferIncoming" });
    });
    expect(result.current.baseVersion).toBe("draft:PreferIncoming");
  });

  it("revert and checkoutVersion change the workspace and refresh", async () => {
    const facade = Object.assign(new FakeFacade(), {
      async revert(): Promise<void> {
        facade["pendingOps"] = []; // the real revert discards the pending edits and keeps the base
      },
      async checkoutVersion(version: string): Promise<{ version: string }> {
        facade.version = version;
        return { version };
      },
    });
    const { result } = renderHook(() => useWorkspace(asFacade(facade)));
    await waitFor(() => expect(result.current.baseVersion).toBe("v0"));
    await act(async () => {
      await result.current.edit([{ op: "a" }]);
    });
    expect(result.current.hasPending).toBe(true);
    await act(async () => {
      await result.current.revert();
    });
    expect(result.current.hasPending).toBe(false);
    expect(result.current.pending).toEqual([]);
    await act(async () => {
      await result.current.checkoutVersion("v7");
    });
    expect(result.current.baseVersion).toBe("v7");
  });

  it("forget deletes the workspace and resets the display to empty", async () => {
    const facade = Object.assign(new FakeFacade({ elements: ["seed"] }), {
      async forget(): Promise<void> {},
    });
    const { result } = renderHook(() => useWorkspace(asFacade(facade)));
    await waitFor(() => expect(result.current.baseVersion).toBe("v0"));
    await act(async () => {
      await result.current.edit([{ op: "a" }]);
    });
    await act(async () => {
      await result.current.forget();
    });
    expect(result.current.project).toBeNull();
    expect(result.current.baseVersion).toBeNull();
    expect(result.current.pending).toEqual([]);
    expect(result.current.hasPending).toBe(false);
    expect(result.current.error).toBeNull();
    expect(result.current.busy).toBe(false);
  });

  it("a forget that fails keeps the display and surfaces the error", async () => {
    const facade = Object.assign(new FakeFacade(), {
      async forget(): Promise<void> {
        throw new Error("forget failed");
      },
    });
    const { result } = renderHook(() => useWorkspace(asFacade(facade)));
    await waitFor(() => expect(result.current.baseVersion).toBe("v0"));
    await act(async () => {
      await expect(result.current.forget()).rejects.toThrow("forget failed");
    });
    expect(result.current.baseVersion).toBe("v0");
    expect(result.current.error).toBeInstanceOf(Error);
    expect(result.current.busy).toBe(false);
  });

  it("a read that started before forget cannot repaint the deleted workspace", async () => {
    // A read the test holds open: started before the forget, released after it.
    let release: (() => void) | null = null;
    const facade = Object.assign(new FakeFacade(), {
      forgotten: false,
      async forget(): Promise<void> {
        facade.forgotten = true;
      },
    });
    const realProject = facade.project.bind(facade);
    const gate = () => {
      facade.project = (() => new Promise((resolve) => {
        release = () => resolve(realProject());
      })) as typeof facade.project;
    };
    const { result } = renderHook(() => useWorkspace(asFacade(facade)));
    await waitFor(() => expect(result.current.baseVersion).toBe("v0"));
    gate();
    let late!: Promise<void>;
    act(() => {
      late = result.current.refresh(); // in flight, held at project()
    });
    await act(async () => {
      await result.current.forget();
    });
    await act(async () => {
      release!();
      await late;
    });
    expect(result.current.project).toBeNull();
    expect(result.current.baseVersion).toBeNull();
  });

  it("refresh re-reads without a mutation (it does not pull a remote commit: that is update)", async () => {
    const facade = new FakeFacade();
    const { result } = renderHook(() => useWorkspace(asFacade(facade)));
    await waitFor(() => expect(result.current.baseVersion).toBe("v0"));

    facade.version = "v5"; // a remote commit advanced the workspace out of band
    await act(async () => {
      await result.current.refresh();
    });
    expect(result.current.baseVersion).toBe("v5");
  });
});

describe("VellumProvider", () => {
  it("renders its children", () => {
    const client = makeClient();
    const { container } = render(
      createElement(VellumProvider, { client, children: createElement("span", null, "ok") }),
    );
    expect(container.textContent).toBe("ok");
  });
});
