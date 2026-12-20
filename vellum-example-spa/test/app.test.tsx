import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { MemoryWorkspaceStore, VellumClient, WorkspaceRegistry } from "@emf-vellum/client";
import { VellumProvider } from "@emf-vellum/react";
import { App } from "../src/App";
import { LoginForm } from "../src/components/LoginForm";
import { ProjectList } from "../src/components/ProjectList";
import { LocalCatalog } from "../src/components/LocalCatalog";
import { ProjectDetail } from "../src/components/ProjectDetail";

const BASE = "https://vellum.example";

/** A scripted fetch answering the handful of endpoints the app touches. */
function scriptedFetch(): typeof fetch {
  return (async (input: string) => {
    const path = input.slice(BASE.length).split("?")[0];
    const body =
      path === "/login"
        ? { sessionId: "sess-1" }
        : path === "/projects"
          ? { projects: ["alpha", "beta"] }
          : {};
    return new Response(JSON.stringify(body), { status: 200, headers: { "Content-Type": "application/json" } });
  }) as unknown as typeof fetch;
}

function makeClient(): VellumClient {
  return VellumClient.open(BASE, { fetch: scriptedFetch() as never });
}

afterEach(() => cleanup());

describe("App", () => {
  it("shows the login screen before a client is connected", () => {
    render(<App />);
    expect(screen.getByRole("button", { name: /connect/i })).toBeDefined();
  });
});

describe("LoginForm", () => {
  it("logs in and hands the connected client up", async () => {
    const onConnected = vi.fn();
    render(<LoginForm onConnected={onConnected} connect={() => makeClient()} />);

    fireEvent.change(screen.getByLabelText(/username/i), { target: { value: "alice" } });
    fireEvent.change(screen.getByLabelText(/password/i), { target: { value: "pw" } });
    fireEvent.click(screen.getByRole("button", { name: /connect/i }));

    await waitFor(() => expect(onConnected).toHaveBeenCalledTimes(1));
    const client = onConnected.mock.calls[0]![0] as VellumClient;
    expect(client.session()).toBe("sess-1");
  });

  it("defaults the server field to the app's own origin (the server-serves-the-SPA, same-origin case)", () => {
    render(<LoginForm onConnected={vi.fn()} connect={() => makeClient()} />);
    // Under jsdom the page is served over http(s), so the default is location.origin — no URL to type when the server
    // serves the SPA at "/". (A `?vellumBase=` handoff would win over this.)
    expect((screen.getByLabelText(/server/i) as HTMLInputElement).value).toBe(window.location.origin);
  });

  it("surfaces a login error without connecting", async () => {
    const onConnected = vi.fn();
    const failing = () =>
      VellumClient.open(BASE, {
        fetch: (async () =>
          new Response(JSON.stringify({ error: "bad credentials" }), { status: 401 })) as never,
      });
    render(<LoginForm onConnected={onConnected} connect={failing} />);
    fireEvent.click(screen.getByRole("button", { name: /connect/i }));
    await waitFor(() => expect(screen.getByRole("alert").textContent).toMatch(/bad credentials/));
    expect(onConnected).not.toHaveBeenCalled();
  });
});

describe("ProjectList", () => {
  it("renders the catalog and reports the selection", async () => {
    const onSelect = vi.fn();
    render(
      <VellumProvider client={makeClient()}>
        <ProjectList selected="alpha" onSelect={onSelect} />
      </VellumProvider>,
    );
    await waitFor(() => expect(screen.getByRole("button", { name: "beta" })).toBeDefined());
    const alpha = screen.getByRole("button", { name: "alpha" });
    expect(alpha.className).toContain("selected");
    fireEvent.click(screen.getByRole("button", { name: "beta" }));
    expect(onSelect).toHaveBeenCalledWith("beta");
  });
});

describe("LocalCatalog", () => {
  it("stays hidden with no opened projects", () => {
    const { container } = render(
      <LocalCatalog entries={[]} selected={null} onSelect={vi.fn()} onForget={vi.fn()} />,
    );
    expect(container.firstChild).toBeNull();
  });

  it("renders opened entries and reports select + forget", () => {
    const onSelect = vi.fn();
    const onForget = vi.fn();
    render(
      <LocalCatalog
        entries={[{ projectId: "alpha", branch: "trunk", baseVersion: "v3", name: "Alpha" }]}
        selected={null}
        onSelect={onSelect}
        onForget={onForget}
      />,
    );
    fireEvent.click(screen.getByRole("button", { name: /Alpha/ }));
    expect(onSelect).toHaveBeenCalledWith("alpha");
    fireEvent.click(screen.getByTitle("Forget alpha"));
    expect(onForget).toHaveBeenCalledWith("alpha");
  });
});

/** A scripted fetch answering the endpoints ProjectDetail touches, including the `dir` checkout. */
function detailFetch(): typeof fetch {
  return (async (input: string) => {
    const path = input.slice(BASE.length).split("?")[0] ?? "";
    const bodies: Record<string, unknown> = {
      "/projects/p/head": { version: "v7" },
      "/projects/p/branches": { branches: ["trunk"] },
      "/projects/p/contentType": { contentType: "application/rubric+json" },
      "/projects/p/metamodel": { metamodel: "rubric:demo" },
      "/projects/p/history": { versions: [] },
      "/projects/p/checkout": {
        project: {
          elements: [
            { id: "root", type: "Assessment", references: { criteria: ["c1"] } },
            { id: "c1", type: "Criterion" },
          ],
        },
        version: "v7",
        branch: "trunk",
      },
    };
    return new Response(JSON.stringify(bodies[path] ?? {}), {
      status: 200,
      headers: { "Content-Type": "application/json" },
    });
  }) as unknown as typeof fetch;
}

/** A client whose realtime streams never open a real connection (jsdom has no EventSource/WebSocket). */
function detailClient(): VellumClient {
  return VellumClient.open(BASE, {
    fetch: detailFetch() as never,
    eventSourceFactory: (() => ({ close() {} })) as never,
    webSocketFactory: (() => ({ readyState: 1, send() {}, close() {} })) as never,
  });
}

describe("ProjectDetail", () => {
  it("renders the dir structure tree and registers the project in the local catalog", async () => {
    const registry = new WorkspaceRegistry(new MemoryWorkspaceStore());
    const onRegistered = vi.fn();
    render(
      <VellumProvider client={detailClient()}>
        <ProjectDetail projectId="p" registry={registry} onRegistered={onRegistered} me="tester" />
      </VellumProvider>,
    );

    // The dir checkout materializes the element graph: the root shows up in the Structure tree.
    await waitFor(() => expect(screen.getByText("root")).toBeDefined());
    expect(screen.getByText("c1")).toBeDefined();
    expect(screen.getByLabelText("Project structure")).toBeDefined();

    // The project was recorded in the local "opened" catalog (WorkspaceSdk.list) at its head version.
    await waitFor(() => expect(onRegistered).toHaveBeenCalled());
    const entries = await registry.list();
    expect(entries.map((e) => e.projectId)).toContain("p");
    expect(entries.find((e) => e.projectId === "p")?.baseVersion).toBe("v7");
  });
});
