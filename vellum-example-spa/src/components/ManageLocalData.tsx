import { useState } from "react";
import type { StorageReport, WorkspaceEntry } from "@emf-vellum/client";

/**
 * The "Manage local data" panel — the example SPA's window onto `@emf-vellum/client`'s `WorkspaceAdmin` (ADR 0016). It
 * renders the local storage footprint (per-project snapshot bytes + the origin's storage estimate) and the destructive
 * levers an app needs to give users control of what a browser keeps: forget one project, forget all, factory-reset, and
 * clear derived caches. This component is presentational — App owns the `WorkspaceAdmin` and passes a report, the
 * catalog, and the action callbacks — so the safety tiering (a two-click confirm on the destructive sweeps) and the
 * layout unit-test without a worker.
 */

export interface ManageLocalDataProps {
  report: StorageReport | null;
  entries: WorkspaceEntry[];
  /** A destructive action is in flight — disable the controls. */
  busy: boolean;
  onForget: (projectId: string) => void;
  onForgetAll: () => void;
  onReset: () => void;
  onClearCaches: () => void;
}

/** Human-readable bytes (1 KB = 1024). */
export function formatBytes(n: number): string {
  if (n < 1024) return `${n} B`;
  const units = ["KB", "MB", "GB"];
  let value = n / 1024;
  let unit = 0;
  while (value >= 1024 && unit < units.length - 1) {
    value /= 1024;
    unit += 1;
  }
  return `${value.toFixed(value < 10 ? 1 : 0)} ${units[unit]}`;
}

export function ManageLocalData(props: ManageLocalDataProps): JSX.Element {
  const { report, entries, busy, onForget, onForgetAll, onReset, onClearCaches } = props;
  // Two-click confirm for the sweeps that drop *every* project — no accidental factory reset.
  const [confirming, setConfirming] = useState<"forgetAll" | "reset" | null>(null);

  const estimate = report?.estimate;
  const percentUsed =
    estimate && estimate.usage !== undefined && estimate.quota ? Math.min(100, (estimate.usage / estimate.quota) * 100) : null;

  return (
    <section className="panel manage-local" aria-label="Manage local data">
      <h2>Manage local data</h2>

      <dl className="storage-summary">
        <div>
          <dt>Projects</dt>
          <dd>{report ? report.projectCount : "—"}</dd>
        </div>
        <div>
          <dt>Snapshots</dt>
          <dd>{report ? formatBytes(report.snapshotBytes) : "—"}</dd>
        </div>
        <div>
          <dt>Catalog</dt>
          <dd>{report ? formatBytes(report.registryBytes) : "—"}</dd>
        </div>
      </dl>

      {estimate && estimate.usage !== undefined ? (
        <div className="storage-estimate">
          <div className="bar" role="progressbar" aria-valuenow={Math.round(percentUsed ?? 0)}>
            <div className="fill" style={{ width: `${percentUsed ?? 0}%` }} />
          </div>
          <p className="muted">
            {formatBytes(estimate.usage)}
            {estimate.quota ? ` of ${formatBytes(estimate.quota)} used by this site` : " used by this site"}
          </p>
        </div>
      ) : null}

      {entries.length > 0 ? (
        <ul className="local-projects">
          {entries.map((entry) => {
            const bytes = report?.projects.find((p) => p.projectId === entry.projectId)?.snapshotBytes;
            return (
              <li key={entry.projectId}>
                <span className="name">{entry.name ?? entry.projectId}</span>
                <span className="muted">
                  {entry.baseVersion}
                  {bytes !== undefined ? ` · ${formatBytes(bytes)}` : ""}
                </span>
                <button type="button" disabled={busy} onClick={() => onForget(entry.projectId)} title={`Forget ${entry.projectId}`}>
                  Forget
                </button>
              </li>
            );
          })}
        </ul>
      ) : (
        <p className="muted">No projects are stored locally.</p>
      )}

      <div className="actions">
        <button type="button" disabled={busy} onClick={onClearCaches}>
          Clear caches
        </button>

        {confirming === "forgetAll" ? (
          <button type="button" className="danger" disabled={busy} onClick={() => { setConfirming(null); onForgetAll(); }}>
            Confirm — forget all
          </button>
        ) : (
          <button type="button" disabled={busy || entries.length === 0} onClick={() => setConfirming("forgetAll")}>
            Forget all
          </button>
        )}

        {confirming === "reset" ? (
          <button type="button" className="danger" disabled={busy} onClick={() => { setConfirming(null); onReset(); }}>
            Confirm — factory reset
          </button>
        ) : (
          <button type="button" className="danger" disabled={busy} onClick={() => setConfirming("reset")}>
            Reset…
          </button>
        )}
      </div>

      <p className="muted small">
        Forget and reset drop uncommitted local edits. Commit or sync first if you need to keep them.
      </p>
    </section>
  );
}
