import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { effectScope, nextTick, ref, shallowRef } from "vue";
import { VellumClient } from "@emf-vellum/client";
import { useProjects } from "../src/useProjects.js";
import { useVersionEvents } from "../src/useVersionEvents.js";
import { usePresence } from "../src/usePresence.js";
import { useWorkspace } from "../src/useWorkspace.js";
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

/** Runs a composable inside a disposable effect scope, so `watch`-based cleanup fires on `stop()`. */
function inScope<T>(fn: () => T): { result: T; stop: () => void } {
  const scope = effectScope();
  const result = scope.run(fn)!;
  return { result, stop: () => scope.stop() };
}

beforeEach(() => {
  FakeEventSource.instances = [];
  FakeWebSocket.instances = [];
});
afterEach(() => {
  FakeEventSource.instances = [];
  FakeWebSocket.instances = [];
});

describe("useProjects", () => {
  it("loads the catalog on creation", async () => {
    const { result } = inScope(() => useProjects(makeClient()));
    expect(result.loading.value).toBe(true);
    await waitFor(() => result.projects.value.length > 0);
    expect(result.projects.value).toEqual(["alpha", "beta"]);
    expect(result.loading.value).toBe(false);
    expect(result.error.value).toBeNull();
  });

  it("reload re-fetches", async () => {
    const client = makeClient();
    const spy = vi.spyOn(client.projects, "listProjects");
    const { result } = inScope(() => useProjects(client));
    await waitFor(() => result.loading.value === false);
    expect(spy).toHaveBeenCalledTimes(1);
    result.reload();
    await waitFor(() => result.loading.value === false && spy.mock.calls.length === 2);
    expect(spy).toHaveBeenCalledTimes(2);
  });

  it("surfaces a load error", async () => {
    const { result } = inScope(() => useProjects(makeClient(true)));
    await waitFor(() => result.error.value !== null);
    expect(result.loading.value).toBe(false);
    expect(String((result.error.value as Error).message)).toMatch(/boom/);
  });
});

describe("useVersionEvents", () => {
  it("subscribes to nothing for a null projectId", async () => {
    const { result } = inScope(() => useVersionEvents(makeClient(), null));
    await tick();
    expect(FakeEventSource.instances).toHaveLength(0);
    expect(result.status.value).toBe("idle");
  });

  it("delivers events and calls onEvent, closing the stream when the scope stops", async () => {
    const onEvent = vi.fn();
    const { result, stop } = inScope(() => useVersionEvents(makeClient(), "proj", onEvent));

    await waitFor(() => FakeEventSource.instances.length === 1);
    const source = FakeEventSource.instances[0]!;
    source.emit(JSON.stringify({ projectId: "proj", branch: "main", version: "v9" }));

    expect(result.event.value).toEqual({ projectId: "proj", branch: "main", version: "v9" });
    expect(onEvent).toHaveBeenCalledWith({ projectId: "proj", branch: "main", version: "v9" });

    stop();
    expect(source.closed).toBe(true);
  });

  it("re-opens the stream when a reactive projectId changes", async () => {
    const projectId = ref<string | null>("one");
    const { stop } = inScope(() => useVersionEvents(makeClient(), projectId));
    await waitFor(() => FakeEventSource.instances.length === 1);

    projectId.value = "two";
    await nextTick();
    await waitFor(() => FakeEventSource.instances.length === 2);
    expect(FakeEventSource.instances[0]!.closed).toBe(true); // the old stream was closed
    stop();
  });
});

describe("usePresence", () => {
  it("tracks peers, announces, and closes when the scope stops", async () => {
    const { result, stop } = inScope(() => usePresence(makeClient(), "proj"));

    await waitFor(() => FakeWebSocket.instances.length === 1);
    const socket = FakeWebSocket.instances[0]!;
    socket.open();
    socket.emit(JSON.stringify({ t: "present", peers: [{ user: "ana", node: "n1", since: "2026-01-01T00:00:00Z" }] }));

    expect(result.peers.value).toEqual([{ user: "ana", node: "n1", since: "2026-01-01T00:00:00Z" }]);

    result.announce("n2");
    expect(socket.sent.some((f) => f.includes('"announce"') && f.includes("n2"))).toBe(true);

    stop();
    expect(socket.closed).toBe(true);
  });

  it("tracks nothing for a null projectId", async () => {
    const { result } = inScope(() => usePresence(makeClient(), null));
    await tick();
    expect(FakeWebSocket.instances).toHaveLength(0);
    expect(result.peers.value).toEqual([]);
    expect(result.status.value).toBe("idle");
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

describe("useWorkspace", () => {
  it("loads the working state on creation", async () => {
    const facade = new FakeFacade({ elements: ["seed"] });
    const { result } = inScope(() => useWorkspace(asFacade(facade)));
    await waitFor(() => result.baseVersion.value !== null);
    expect(result.project.value).toEqual({ base: { elements: ["seed"] }, pending: [] });
    expect(result.hasPending.value).toBe(false);
  });

  it("holds an inert binding for a null facade and rejects its verbs", async () => {
    const { result } = inScope(() => useWorkspace(null));
    await tick();
    expect(result.project.value).toBeNull();
    expect(result.baseVersion.value).toBeNull();
    await expect(result.edit([{ op: "a" }])).rejects.toThrow(/no workspace/);
  });

  it("edit records into pending and re-reads the working state", async () => {
    const facade = new FakeFacade();
    const { result } = inScope(() => useWorkspace(asFacade(facade)));
    await waitFor(() => result.baseVersion.value !== null);
    await result.edit([{ op: "a" }]);
    expect(result.pending.value).toEqual([{ op: "a" }]);
    expect(result.hasPending.value).toBe(true);
  });

  it("commitWithRebase pushes, refreshes to the new version, and clears pending", async () => {
    const facade = new FakeFacade();
    const { result } = inScope(() => useWorkspace(asFacade(facade)));
    await waitFor(() => result.baseVersion.value !== null);
    await result.edit([{ op: "a" }]);
    const outcome = await result.commitWithRebase("m");
    expect(outcome).toEqual({ phase: "commit", commit: { status: "COMMITTED", version: "v1" } });
    expect(result.baseVersion.value).toBe("v1");
    expect(result.hasPending.value).toBe(false);
    expect(facade.calls).toContain("commitWithRebase");
  });

  it("reloads when a reactive facade ref changes", async () => {
    // `shallowRef`, not `ref`, and the compiler is the reason. `WorkspaceFacade` holds its transport and its
    // registry context in `private readonly` fields, so `ref<WorkspaceFacade | null>()` is typed
    // `Ref<UnwrapRef<WorkspaceFacade> | null, ...>` — and `UnwrapRef` walks the class into a structural type with
    // the private members gone, which is then not a `WorkspaceFacade` and not accepted here. `shallowRef` is
    // `Ref<T, T>`, so the type survives; it is also what this ought to be regardless, since deep-proxying a worker
    // handle is nothing anyone wants. This surfaced the first time these tests were typechecked at all.
    const facadeRef = shallowRef<WorkspaceFacade | null>(null);
    const { result } = inScope(() => useWorkspace(facadeRef));
    await tick();
    expect(result.baseVersion.value).toBeNull(); // inert while null

    const facade = new FakeFacade({ elements: ["opened"] });
    facadeRef.value = asFacade(facade);
    await waitFor(() => result.baseVersion.value !== null);
    expect(result.project.value).toEqual({ base: { elements: ["opened"] }, pending: [] });
  });

  it("surfaces a verb error and clears busy", async () => {
    const facade = new FakeFacade();
    facade.edit = async () => {
      throw new Error("record boom");
    };
    const { result } = inScope(() => useWorkspace(asFacade(facade)));
    await waitFor(() => result.baseVersion.value !== null);
    await expect(result.edit([{ op: "a" }])).rejects.toThrow("record boom");
    expect(result.error.value).toBeInstanceOf(Error);
    expect(result.busy.value).toBe(false);
  });

  it("a verb that merges and then fails still refreshes, so the display shows the merged state", async () => {
    // sync = update (merges, moves the base) + commit; the commit can reject after the merge has landed. Refreshing
    // only on success left the display on the pre-merge state while the engine had moved.
    const facade = new FakeFacade();
    facade.sync = async () => {
      facade.version = "v2";
      throw new Error("commit rejected after the merge");
    };
    const { result } = inScope(() => useWorkspace(asFacade(facade)));
    await waitFor(() => result.baseVersion.value !== null);
    await expect(result.sync("m")).rejects.toThrow("commit rejected after the merge");
    expect(result.baseVersion.value).toBe("v2");
    expect(result.error.value).toBeInstanceOf(Error);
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
    const { result } = inScope(() => useWorkspace(asFacade(facade)));
    await waitFor(() => result.baseVersion.value !== null);
    await result.resolve("PreferLocal");
    expect(result.baseVersion.value).toBe("v3");
    await result.mergeFrom("feature");
    expect(result.baseVersion.value).toBe("v4");
    await result.mergeBranch("draft", { policy: "PreferIncoming" });
    expect(result.baseVersion.value).toBe("draft:PreferIncoming");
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
    const { result } = inScope(() => useWorkspace(asFacade(facade)));
    await waitFor(() => result.baseVersion.value !== null);
    await result.edit([{ op: "a" }]);
    expect(result.hasPending.value).toBe(true);
    await result.revert();
    expect(result.hasPending.value).toBe(false);
    expect(result.pending.value).toEqual([]);
    await result.checkoutVersion("v7");
    expect(result.baseVersion.value).toBe("v7");
  });

  it("forget deletes the workspace and resets the display to empty", async () => {
    const facade = Object.assign(new FakeFacade(), {
      async forget(): Promise<void> {},
    });
    const { result } = inScope(() => useWorkspace(asFacade(facade)));
    await waitFor(() => result.baseVersion.value !== null);
    await result.edit([{ op: "a" }]);
    await result.forget();
    expect(result.project.value).toBeNull();
    expect(result.baseVersion.value).toBeNull();
    expect(result.pending.value).toEqual([]);
    expect(result.hasPending.value).toBe(false);
    expect(result.error.value).toBeNull();
    expect(result.busy.value).toBe(false);
  });

  it("a forget that fails keeps the display and surfaces the error", async () => {
    const facade = Object.assign(new FakeFacade(), {
      async forget(): Promise<void> {
        throw new Error("forget failed");
      },
    });
    const { result } = inScope(() => useWorkspace(asFacade(facade)));
    await waitFor(() => result.baseVersion.value !== null);
    await expect(result.forget()).rejects.toThrow("forget failed");
    expect(result.baseVersion.value).toBe("v0");
    expect(result.error.value).toBeInstanceOf(Error);
    expect(result.busy.value).toBe(false);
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
    const { result } = inScope(() => useWorkspace(asFacade(facade)));
    await waitFor(() => result.baseVersion.value !== null);
    gate();
    const late = result.refresh(); // in flight, held at project()
    await result.forget();
    release!();
    await late;
    expect(result.project.value).toBeNull();
    expect(result.baseVersion.value).toBeNull();
  });

  it("refresh re-reads without a mutation (it does not pull a remote commit: that is update)", async () => {
    const facade = new FakeFacade();
    const { result } = inScope(() => useWorkspace(asFacade(facade)));
    await waitFor(() => result.baseVersion.value !== null);
    facade.version = "v5"; // a remote commit advanced the workspace out of band
    await result.refresh();
    expect(result.baseVersion.value).toBe("v5");
  });
});
