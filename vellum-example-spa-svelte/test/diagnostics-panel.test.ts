import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/svelte";
import { afterEach, describe, expect, it } from "vitest";
import { DiagnosticsRecorder } from "@emf-vellum/client";
import DiagnosticsPanel from "../src/components/DiagnosticsPanel.svelte";

/** The panel is presentational over a recorder, so it tests with no client, no worker and no server. */

const row = (op: string, error = false) => ({
  startMillis: 0, durationMillis: 5, op, projectId: "p", correlationId: "corr-1",
  status: error ? "ERROR" : "200", error, detail: error ? "boom" : null,
});

afterEach(() => cleanup());

describe("DiagnosticsPanel", () => {
  it("says so when nothing has been recorded", () => {
    render(DiagnosticsPanel, { props: { recorder: new DiagnosticsRecorder() } });
    expect(screen.getByText(/nothing recorded yet/i)).toBeDefined();
  });

  it("renders rows newest first and re-renders as the recorder fills", async () => {
    const recorder = new DiagnosticsRecorder();
    render(DiagnosticsPanel, { props: { recorder } });

    recorder.record(row("GET /projects"));
    recorder.record(row("ws.commit"));

    // Scope to the trace list — the summary line above it also names the slowest op.
    await waitFor(() => expect(screen.getByRole("list")).toBeDefined());
    const ops = within(screen.getByRole("list")).getAllByText(/GET \/projects|ws\.commit/).map((n) => n.textContent);
    expect(ops).toEqual(["ws.commit", "GET /projects"]);
    expect(screen.getAllByTitle("X-Correlation-Id").length).toBe(2);
  });

  it("filters to errors only", async () => {
    const recorder = new DiagnosticsRecorder();
    render(DiagnosticsPanel, { props: { recorder } });
    recorder.record(row("GET /projects"));
    recorder.record(row("ws.commit", true));
    await waitFor(() => expect(screen.getByRole("list")).toBeDefined());

    await fireEvent.click(screen.getByLabelText(/errors only/i));

    await waitFor(() => expect(within(screen.getByRole("list")).queryByText("GET /projects")).toBeNull());
    expect(within(screen.getByRole("list")).getByText("ws.commit")).toBeDefined();
  });

  it("clears the trace", async () => {
    const recorder = new DiagnosticsRecorder();
    render(DiagnosticsPanel, { props: { recorder } });
    recorder.record(row("GET /projects"));
    await waitFor(() => expect(screen.getByRole("list")).toBeDefined());

    await fireEvent.click(screen.getByRole("button", { name: /clear/i }));

    await waitFor(() => expect(screen.getByText(/nothing recorded yet/i)).toBeDefined());
    expect(recorder.size()).toBe(0);
  });
});
