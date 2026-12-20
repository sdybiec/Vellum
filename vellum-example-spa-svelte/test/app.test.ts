import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/svelte";
import { afterEach, describe, expect, it, vi } from "vitest";
import { VellumClient } from "@emf-vellum/client";
import App from "../src/App.svelte";
import LoginForm from "../src/components/LoginForm.svelte";
import LocalCatalog from "../src/components/LocalCatalog.svelte";

/**
 * The Svelte example SPA's tests, mirroring the React example's: the shell shows login before a client exists, the
 * login form hands a connected client up, and the local catalog renders and forgets entries. Nothing here needs the
 * offline engine — the components that do take an already-opened facade.
 */

const BASE = "https://vellum.example";

/** A scripted fetch answering the handful of endpoints the app touches. */
function scriptedFetch(): typeof fetch {
  return (async (input: string) => {
    const path = input.slice(BASE.length).split("?")[0];
    const body = path === "/login" ? { sessionId: "sess-1" } : path === "/projects" ? { projects: ["alpha", "beta"] } : {};
    return new Response(JSON.stringify(body), { status: 200, headers: { "Content-Type": "application/json" } });
  }) as unknown as typeof fetch;
}

const makeClient = (): VellumClient => VellumClient.open(BASE, { fetch: scriptedFetch() as never });

afterEach(() => cleanup());

describe("App", () => {
  it("shows the login screen before a client is connected", () => {
    render(App);
    expect(screen.getByRole("button", { name: /connect/i })).toBeDefined();
  });
});

describe("LoginForm", () => {
  it("logs in and dispatches the connected client", async () => {
    const connected = vi.fn();
    const { component } = render(LoginForm, { props: { connect: () => makeClient() } });
    component.$on("connected", (e) => connected(e.detail));

    await fireEvent.input(screen.getByLabelText(/username/i), { target: { value: "alice" } });
    await fireEvent.input(screen.getByLabelText(/password/i), { target: { value: "pw" } });
    await fireEvent.click(screen.getByRole("button", { name: /connect/i }));

    await waitFor(() => expect(connected).toHaveBeenCalledTimes(1));
    const detail = connected.mock.calls[0]![0] as { client: VellumClient; username: string };
    expect(detail.username).toBe("alice");
    expect(detail.client.session()).toBe("sess-1");
  });

  it("surfaces a failed login without dispatching", async () => {
    const connected = vi.fn();
    const failing = () =>
      VellumClient.open(BASE, {
        fetch: (async () => new Response("nope", { status: 401 })) as unknown as never,
      });
    const { component } = render(LoginForm, { props: { connect: failing } });
    component.$on("connected", connected);

    await fireEvent.click(screen.getByRole("button", { name: /connect/i }));

    await waitFor(() => expect(screen.getByRole("alert")).toBeDefined());
    expect(connected).not.toHaveBeenCalled();
  });
});

describe("LocalCatalog", () => {
  it("is hidden with no entries and lists them once opened", async () => {
    const { rerender } = render(LocalCatalog, { props: { entries: [], selected: null } });
    expect(screen.queryByLabelText(/opened locally/i)).toBeNull();

    await rerender({ entries: [{ projectId: "alpha", branch: "main", baseVersion: "v3" }], selected: null });
    expect(screen.getByLabelText(/opened locally/i)).toBeDefined();
    expect(screen.getByText(/@v3/)).toBeDefined();
  });

  it("dispatches select and forget for a row", async () => {
    const select = vi.fn();
    const forget = vi.fn();
    const { component } = render(LocalCatalog, {
      props: { entries: [{ projectId: "alpha", branch: "main", baseVersion: "v3" }], selected: null },
    });
    component.$on("select", (e) => select(e.detail));
    component.$on("forget", (e) => forget(e.detail));

    await fireEvent.click(screen.getByRole("button", { name: /alpha/i }));
    expect(select).toHaveBeenCalledWith("alpha");

    await fireEvent.click(screen.getByTitle(/forget alpha/i));
    expect(forget).toHaveBeenCalledWith("alpha");
  });
});
