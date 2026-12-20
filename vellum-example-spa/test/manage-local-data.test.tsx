import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { StorageReport, WorkspaceEntry } from "@emf-vellum/client";
import { ManageLocalData, formatBytes } from "../src/components/ManageLocalData";

afterEach(() => cleanup());

const entries: WorkspaceEntry[] = [
  { projectId: "alpha", baseVersion: "v3", name: "Alpha" } as WorkspaceEntry,
  { projectId: "beta", baseVersion: "v1" } as WorkspaceEntry,
];

const report: StorageReport = {
  projectCount: 2,
  projects: [
    { projectId: "alpha", snapshotBytes: 2048 },
    { projectId: "beta", snapshotBytes: 512 },
  ],
  snapshotBytes: 2560,
  registryBytes: 128,
  estimate: { usage: 5 * 1024 * 1024, quota: 100 * 1024 * 1024 },
};

function renderPanel(overrides: Partial<React.ComponentProps<typeof ManageLocalData>> = {}) {
  const props = {
    report,
    entries,
    busy: false,
    onForget: vi.fn(),
    onForgetAll: vi.fn(),
    onReset: vi.fn(),
    onClearCaches: vi.fn(),
    ...overrides,
  };
  render(<ManageLocalData {...props} />);
  return props;
}

describe("formatBytes", () => {
  it("scales bytes to a human unit", () => {
    expect(formatBytes(512)).toBe("512 B");
    expect(formatBytes(2048)).toBe("2.0 KB");
    expect(formatBytes(5 * 1024 * 1024)).toBe("5.0 MB");
    expect(formatBytes(3 * 1024 * 1024 * 1024)).toBe("3.0 GB");
  });
});

describe("ManageLocalData", () => {
  it("renders the storage summary, the origin estimate, and per-project rows", () => {
    renderPanel();
    // Summary: project count + formatted snapshot/catalog bytes.
    expect(screen.getByText("2")).toBeDefined();
    expect(screen.getByText("2.5 KB")).toBeDefined(); // 2560 snapshot bytes
    expect(screen.getByText("128 B")).toBeDefined(); // registry bytes
    // Estimate bar reports the used fraction (5 of 100 MB → 5%).
    expect(screen.getByRole("progressbar").getAttribute("aria-valuenow")).toBe("5");
    // Rows use the friendly name where present, the id otherwise, with per-project bytes.
    expect(screen.getByText("Alpha")).toBeDefined();
    expect(screen.getByText("beta")).toBeDefined();
    expect(screen.getByText(/2\.0 KB/)).toBeDefined();
  });

  it("forgets a single project via its Forget button", () => {
    const props = renderPanel();
    fireEvent.click(screen.getByTitle("Forget alpha"));
    expect(props.onForget).toHaveBeenCalledWith("alpha");
  });

  it("requires a second click to confirm forget-all", () => {
    const props = renderPanel();
    fireEvent.click(screen.getByRole("button", { name: "Forget all" }));
    expect(props.onForgetAll).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole("button", { name: /confirm — forget all/i }));
    expect(props.onForgetAll).toHaveBeenCalledTimes(1);
  });

  it("requires a second click to confirm factory reset", () => {
    const props = renderPanel();
    fireEvent.click(screen.getByRole("button", { name: "Reset…" }));
    expect(props.onReset).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole("button", { name: /confirm — factory reset/i }));
    expect(props.onReset).toHaveBeenCalledTimes(1);
  });

  it("clears caches without a confirm (safe, derived-only)", () => {
    const props = renderPanel();
    fireEvent.click(screen.getByRole("button", { name: "Clear caches" }));
    expect(props.onClearCaches).toHaveBeenCalledTimes(1);
  });

  it("disables the destructive controls while an action is in flight", () => {
    renderPanel({ busy: true });
    expect((screen.getByTitle("Forget alpha") as HTMLButtonElement).disabled).toBe(true);
    expect((screen.getByRole("button", { name: "Forget all" }) as HTMLButtonElement).disabled).toBe(true);
    expect((screen.getByRole("button", { name: "Reset…" }) as HTMLButtonElement).disabled).toBe(true);
  });

  it("shows an empty state and a placeholder summary before a report loads", () => {
    renderPanel({ report: null, entries: [] });
    expect(screen.getByText("No projects are stored locally.")).toBeDefined();
    expect(screen.getAllByText("—").length).toBeGreaterThan(0);
    // With no projects, Forget all is disabled.
    expect((screen.getByRole("button", { name: "Forget all" }) as HTMLButtonElement).disabled).toBe(true);
  });
});
