import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/vue";
import { afterEach, describe, expect, it } from "vitest";
import { VellumClient } from "@emf-vellum/client";
import App from "../src/App.vue";
import LoginForm from "../src/components/LoginForm.vue";
import LocalCatalog from "../src/components/LocalCatalog.vue";

/**
 * The Vue example SPA's tests, mirroring the React example's: the shell shows login before a client exists, the login
 * form emits a connected client, and the local catalog renders and forgets entries. Nothing here needs the offline
 * engine — the components that do take an already-opened facade.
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
  it("logs in and emits the connected client", async () => {
    const { emitted } = render(LoginForm, { props: { connect: () => makeClient() } });

    await fireEvent.update(screen.getByLabelText(/username/i), "alice");
    await fireEvent.update(screen.getByLabelText(/password/i), "pw");
    await fireEvent.click(screen.getByRole("button", { name: /connect/i }));

    await waitFor(() => expect(emitted().connected).toBeDefined());
    const [client, username] = emitted().connected![0] as [VellumClient, string];
    expect(username).toBe("alice");
    expect(client.session()).toBe("sess-1");
  });

  it("surfaces a failed login without emitting", async () => {
    const failing = () =>
      VellumClient.open(BASE, { fetch: (async () => new Response("nope", { status: 401 })) as unknown as never });
    const { emitted } = render(LoginForm, { props: { connect: failing } });

    await fireEvent.click(screen.getByRole("button", { name: /connect/i }));

    await waitFor(() => expect(screen.getByRole("alert")).toBeDefined());
    expect(emitted().connected).toBeUndefined();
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

  it("emits select and forget for a row", async () => {
    const { emitted } = render(LocalCatalog, {
      props: { entries: [{ projectId: "alpha", branch: "main", baseVersion: "v3" }], selected: null },
    });

    await fireEvent.click(screen.getByRole("button", { name: /alpha/i }));
    expect(emitted().select![0]).toEqual(["alpha"]);

    await fireEvent.click(screen.getByTitle(/forget alpha/i));
    expect(emitted().forget![0]).toEqual(["alpha"]);
  });
});
