import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { get } from "svelte/store";
import { VellumClient } from "@emf-vellum/client";
import type { VersionEvent } from "@emf-vellum/client";
import { projectsStore } from "../src/projects.js";
import { versionEventsStore } from "../src/versionEvents.js";
import { presenceStore } from "../src/presence.js";
import { workspaceStore } from "../src/workspace.js";
import type { ProjectsState, PresenceState, VersionEventsState, WorkspaceState } from "../src/index.js";
import type { WorkspaceFacade } from "@emf-vellum/client";

const BASE = "https://vellum.example";

/**
 * Fake realtime channels, **compiler-checked against the platform interfaces**.
 *
 * Both are declared `implements` and built on the real `EventTarget`, and the `as unknown as` casts that used to
 * carry them into the client are gone. The version these replace modelled exactly the three members the binding
 * happened to call, and the cast erased the one check that would have said so — neither had `addEventListener`, so
 * no test could express a **named** SSE event, so nothing noticed that the server's `revoked` and `expired` frames
 * reached no listener at all. TypeScript's DOM library is written outside this repository, which is what lets it
 * demand a member nobody here thought of.
 */
class FakeEventSource extends EventTarget implements EventSource {
  static instances: FakeEventSource[] = [];

  readonly CONNECTING = 0 as const;
  readonly OPEN = 1 as const;
  readonly CLOSED = 2 as const;
  readonly withCredentials = false;
  readyState: number = 0;
  closed = false;

  onopen: ((this: EventSource, ev: Event) => unknown) | null = null;
  onmessage: ((this: EventSource, ev: MessageEvent) => unknown) | null = null;
  onerror: ((this: EventSource, ev: Event) => unknown) | null = null;

  constructor(readonly url: string) {
    super();
    FakeEventSource.instances.push(this);
  }

  // `EventSource` narrows these past `EventTarget`, so a subclass restates them; they delegate straight through.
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

  close(): void {
    this.closed = true;
    this.readyState = this.CLOSED;
  }

  emit(data: string): void {
    const event = new MessageEvent("message", { data });
    this.onmessage?.call(this as EventSource, event);
    this.dispatchEvent(event);
  }

  /** A **named** frame. Reaches only listeners registered for that name, because `EventTarget` says so. */
  emitNamed(type: string, data: string): void {
    this.dispatchEvent(new MessageEvent(type, { data }));
  }
}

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

/** A scripted fetch answering the ticket mint and the projects listing. */
function mockFetch(fail = false): typeof fetch {
  let ticket = 0;
  return (async (input: string) => {
    const path = input.slice(BASE.length).split("?")[0];
    if (path === "/projects" && fail) {
      return new Response(JSON.stringify({ error: "boom" }), { status: 500 });
    }
    const body =
      path === "/stream-tickets"
        ? { ticket: `tkt-${ticket++}`, expiresInSeconds: 60 }
        : path === "/projects"
          ? { projects: ["alpha", "beta"] }
          : {};
    return new Response(JSON.stringify(body), { status: 200, headers: { "Content-Type": "application/json" } });
  }) as unknown as typeof fetch;
}

function makeClient(fail = false): VellumClient {
  return VellumClient.open(BASE, {
    fetch: mockFetch(fail) as never,
    eventSourceFactory: (url) => new FakeEventSource(url),
    webSocketFactory: (url) => new FakeWebSocket(url),
  });
}

const tick = () => new Promise((r) => setTimeout(r, 0));
async function waitFor(cond: () => boolean, tries = 50): Promise<void> {
  for (let i = 0; i < tries; i++) {
    if (cond()) return;
    await tick();
  }
  throw new Error("waitFor: condition never met");
}

beforeEach(() => {
  FakeEventSource.instances = [];
  FakeWebSocket.instances = [];
});
afterEach(() => {
  FakeEventSource.instances = [];
  FakeWebSocket.instances = [];
});

describe("projectsStore", () => {
  it("loads the catalog on first subscribe", async () => {
    const store = projectsStore(makeClient());
    const seen: ProjectsState[] = [];
    const unsub = store.subscribe((s) => seen.push(s));
    expect(seen[0]).toEqual({ projects: [], loading: true, error: null }); // initial + load kicks off synchronously
    await waitFor(() => get(store).projects.length > 0);
    expect(get(store)).toEqual({ projects: ["alpha", "beta"], loading: false, error: null });
    unsub();
  });

  it("does not fetch until subscribed", async () => {
    const client = makeClient();
    const spy = vi.spyOn(client.projects, "listProjects");
    projectsStore(client);
    await tick();
    expect(spy).not.toHaveBeenCalled();
  });

  it("reload re-fetches", async () => {
    const client = makeClient();
    const spy = vi.spyOn(client.projects, "listProjects");
    const store = projectsStore(client);
    const unsub = store.subscribe(() => {});
    await waitFor(() => get(store).loading === false);
    expect(spy).toHaveBeenCalledTimes(1);
    store.reload();
    await waitFor(() => get(store).loading === false && spy.mock.calls.length === 2);
    expect(spy).toHaveBeenCalledTimes(2);
    unsub();
  });

  it("surfaces a load error", async () => {
    const store = projectsStore(makeClient(true));
    const unsub = store.subscribe(() => {});
    await waitFor(() => get(store).error !== null);
    expect(get(store).loading).toBe(false);
    expect(String((get(store).error as Error).message)).toMatch(/boom/);
    unsub();
  });
});

describe("versionEventsStore", () => {
  it("subscribes to nothing for a null projectId", async () => {
    const store = versionEventsStore(makeClient(), null);
    const unsub = store.subscribe(() => {});
    await tick();
    expect(FakeEventSource.instances).toHaveLength(0);
    expect(get(store).status).toBe("idle");
    unsub();
  });

  it("delivers events and calls onEvent, closing the stream on unsubscribe", async () => {
    const onEvent = vi.fn();
    const store = versionEventsStore(makeClient(), "proj", onEvent);
    const seen: VersionEventsState[] = [];
    const unsub = store.subscribe((s) => seen.push(s));

    await waitFor(() => FakeEventSource.instances.length === 1);
    const source = FakeEventSource.instances[0]!;
    source.emit(JSON.stringify({ projectId: "proj", branch: "main", version: "v9" }));

    expect(get(store).event).toEqual({ projectId: "proj", branch: "main", version: "v9" });
    expect(onEvent).toHaveBeenCalledWith({ projectId: "proj", branch: "main", version: "v9" });

    unsub();
    expect(source.closed).toBe(true);
  });
});

describe("presenceStore", () => {
  it("tracks peers, announces, and closes on unsubscribe", async () => {
    const store = presenceStore(makeClient(), "proj");
    const seen: PresenceState[] = [];
    const unsub = store.subscribe((s) => seen.push(s));

    await waitFor(() => FakeWebSocket.instances.length === 1);
    const socket = FakeWebSocket.instances[0]!;
    socket.open();
    socket.emit(JSON.stringify({ t: "present", peers: [{ user: "ana", node: "n1", since: "2026-01-01T00:00:00Z" }] }));

    expect(get(store).peers).toEqual([{ user: "ana", node: "n1", since: "2026-01-01T00:00:00Z" }]);

    store.announce("n2");
    expect(socket.sent.some((f) => f.includes('"announce"') && f.includes("n2"))).toBe(true);

    unsub();
    expect(socket.closed).toBe(true);
  });

  it("tracks nothing for a null projectId", async () => {
    const store = presenceStore(makeClient(), null);
    const unsub = store.subscribe(() => {});
    await tick();
    expect(FakeWebSocket.instances).toHaveLength(0);
    expect(get(store)).toEqual({ peers: [], status: "idle" });
    unsub();
  });
});

/** An in-memory stand-in for the offline `WorkspaceFacade`: models base + pending so the reads reflect the edit verbs. */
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
  async commitWithRebase(message: string, _policy?: string): Promise<{ phase: string; commit: unknown }> {
    this.calls.push("commitWithRebase");
    return { phase: "commit", commit: await this.commit(message) };
  }
  async update(_policy?: string): Promise<{ status: string; version: string }> {
    this.calls.push("update");
    return { status: "UP_TO_DATE", version: this.version };
  }
  async sync(message: string, policy?: string): Promise<{ phase: string; update: unknown; commit: unknown }> {
    this.calls.push("sync");
    return { phase: "commit", update: await this.update(policy), commit: await this.commit(message) };
  }
}
const asFacade = (f: FakeFacade) => f as unknown as WorkspaceFacade;

describe("workspaceStore", () => {
  it("loads the working state on first subscribe", async () => {
    const facade = new FakeFacade({ elements: ["seed"] });
    const store = workspaceStore(asFacade(facade));
    const unsub = store.subscribe(() => {});
    await waitFor(() => get(store).baseVersion !== null);
    expect(get(store).project).toEqual({ base: { elements: ["seed"] }, pending: [] });
    expect(get(store).hasPending).toBe(false);
    unsub();
  });

  it("does not read the facade until subscribed", async () => {
    const facade = new FakeFacade();
    const spy = vi.spyOn(facade, "project");
    workspaceStore(asFacade(facade));
    await tick();
    expect(spy).not.toHaveBeenCalled();
  });

  it("holds an inert state for a null facade and rejects its verbs", async () => {
    const store = workspaceStore(null);
    const unsub = store.subscribe(() => {});
    expect(get(store)).toEqual({ project: null, pending: [], hasPending: false, baseVersion: null, busy: false, error: null });
    await expect(store.edit([{ op: "a" }])).rejects.toThrow(/no workspace/);
    unsub();
  });

  it("edit records into pending and re-reads the working state", async () => {
    const facade = new FakeFacade();
    const store = workspaceStore(asFacade(facade));
    const unsub = store.subscribe(() => {});
    await waitFor(() => get(store).baseVersion !== null);
    await store.edit([{ op: "a" }]);
    expect(get(store).pending).toEqual([{ op: "a" }]);
    expect(get(store).hasPending).toBe(true);
    unsub();
  });

  it("commitWithRebase pushes, refreshes to the new version, and clears pending", async () => {
    const facade = new FakeFacade();
    const store = workspaceStore(asFacade(facade));
    const unsub = store.subscribe(() => {});
    await waitFor(() => get(store).baseVersion !== null);
    await store.edit([{ op: "a" }]);
    const outcome = await store.commitWithRebase("m");
    expect(outcome).toEqual({ phase: "commit", commit: { status: "COMMITTED", version: "v1" } });
    expect(get(store).baseVersion).toBe("v1");
    expect(get(store).hasPending).toBe(false);
    expect(facade.calls).toContain("commitWithRebase");
    unsub();
  });

  it("surfaces a verb error and clears busy", async () => {
    const facade = new FakeFacade();
    facade.edit = async () => {
      throw new Error("record boom");
    };
    const store = workspaceStore(asFacade(facade));
    const unsub = store.subscribe(() => {});
    await waitFor(() => get(store).baseVersion !== null);
    await expect(store.edit([{ op: "a" }])).rejects.toThrow("record boom");
    expect(get(store).error).toBeInstanceOf(Error);
    expect(get(store).busy).toBe(false);
    unsub();
  });

  it("a verb that merges and then fails still refreshes, so the display shows the merged state", async () => {
    // sync = update (merges, moves the base) + commit; the commit can reject after the merge has landed. Refreshing
    // only on success left the display on the pre-merge state while the engine had moved.
    const facade = new FakeFacade();
    facade.sync = async () => {
      facade.version = "v2";
      throw new Error("commit rejected after the merge");
    };
    const store = workspaceStore(asFacade(facade));
    const unsub = store.subscribe(() => {});
    await waitFor(() => get(store).baseVersion !== null);
    await expect(store.sync("m")).rejects.toThrow("commit rejected after the merge");
    expect(get(store).baseVersion).toBe("v2");
    expect(get(store).error).toBeInstanceOf(Error);
    unsub();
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
    const store = workspaceStore(asFacade(facade));
    const unsub = store.subscribe(() => {});
    await waitFor(() => get(store).baseVersion !== null);
    await store.resolve("PreferLocal");
    expect(get(store).baseVersion).toBe("v3");
    await store.mergeFrom("feature");
    expect(get(store).baseVersion).toBe("v4");
    await store.mergeBranch("draft", { policy: "PreferIncoming" });
    expect(get(store).baseVersion).toBe("draft:PreferIncoming");
    unsub();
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
    const store = workspaceStore(asFacade(facade));
    const unsub = store.subscribe(() => {});
    await waitFor(() => get(store).baseVersion !== null);
    await store.edit([{ op: "a" }]);
    expect(get(store).hasPending).toBe(true);
    await store.revert();
    expect(get(store).hasPending).toBe(false);
    expect(get(store).pending).toEqual([]);
    await store.checkoutVersion("v7");
    expect(get(store).baseVersion).toBe("v7");
    unsub();
  });

  it("forget deletes the workspace and resets the display to empty", async () => {
    const facade = Object.assign(new FakeFacade(), {
      async forget(): Promise<void> {},
    });
    const store = workspaceStore(asFacade(facade));
    const unsub = store.subscribe(() => {});
    await waitFor(() => get(store).baseVersion !== null);
    await store.edit([{ op: "a" }]);
    await store.forget();
    const s = get(store);
    expect(s.project).toBeNull();
    expect(s.baseVersion).toBeNull();
    expect(s.pending).toEqual([]);
    expect(s.hasPending).toBe(false);
    expect(s.error).toBeNull();
    expect(s.busy).toBe(false);
    unsub();
  });

  it("a forget that fails keeps the display and surfaces the error", async () => {
    const facade = Object.assign(new FakeFacade(), {
      async forget(): Promise<void> {
        throw new Error("forget failed");
      },
    });
    const store = workspaceStore(asFacade(facade));
    const unsub = store.subscribe(() => {});
    await waitFor(() => get(store).baseVersion !== null);
    await expect(store.forget()).rejects.toThrow("forget failed");
    expect(get(store).baseVersion).toBe("v0");
    expect(get(store).error).toBeInstanceOf(Error);
    expect(get(store).busy).toBe(false);
    unsub();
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
    const store = workspaceStore(asFacade(facade));
    const unsub = store.subscribe(() => {});
    await waitFor(() => get(store).baseVersion !== null);
    gate();
    const late = store.refresh(); // in flight, held at project()
    await store.forget();
    release!();
    await late;
    expect(get(store).project).toBeNull();
    expect(get(store).baseVersion).toBeNull();
    unsub();
  });

  it("refresh re-reads without a mutation (it does not pull a remote commit: that is update)", async () => {
    const facade = new FakeFacade();
    const store = workspaceStore(asFacade(facade));
    const unsub = store.subscribe(() => {});
    await waitFor(() => get(store).baseVersion !== null);
    facade.version = "v5"; // a remote commit advanced the workspace out of band
    await store.refresh();
    expect(get(store).baseVersion).toBe("v5");
    unsub();
  });
});
