import { useEffect, useState } from "react";
import type { DiagnosticsRecorder, TraceEntry } from "@emf-vellum/client";

/**
 * The dev-mode diagnostics panel — the browser counterpart of the workbench's Developer perspective (M10). It
 * renders the Sync Trace: every HTTP call and every worker verb the session made, newest first, with the
 * `X-Correlation-Id` that joins a row to the server's log for the same request.
 *
 * It is **dev-mode**: `App` mounts it only under `?dev` (or `import.meta.env.DEV`), so a production bundle never
 * pays for it and a user never sees it. Presentational — it takes a recorder and renders; the wiring that feeds
 * the recorder lives in `App`, where the client and the workers are constructed.
 */
export function DiagnosticsPanel({ recorder }: { recorder: DiagnosticsRecorder }) {
  const [entries, setEntries] = useState<TraceEntry[]>(() => recorder.entries());
  const [errorsOnly, setErrorsOnly] = useState(false);

  // The recorder pushes; re-read on every notification rather than polling.
  useEffect(() => recorder.subscribe(() => setEntries(recorder.entries())), [recorder]);

  const summary = recorder.summary();
  const rows = (errorsOnly ? entries.filter((e) => e.error) : entries).slice().reverse();

  return (
    <section className="panel diagnostics" aria-label="Diagnostics">
      <div className="panel-head">
        <h2>Sync trace</h2>
        <button type="button" onClick={() => recorder.clear()} title="Clear the trace">
          Clear
        </button>
      </div>

      <p className="muted">
        {summary.count} op{summary.count === 1 ? "" : "s"} · {summary.errors} error
        {summary.errors === 1 ? "" : "s"} · {summary.totalMillis} ms
        {summary.slowest ? <> · slowest {summary.slowest.op} ({summary.slowest.durationMillis} ms)</> : null}
      </p>

      <label className="diag-filter">
        <input type="checkbox" checked={errorsOnly} onChange={(e) => setErrorsOnly(e.target.checked)} />
        Errors only
      </label>

      {rows.length === 0 ? (
        <p className="muted">Nothing recorded yet.</p>
      ) : (
        <ol className="trace">
          {rows.map((e) => (
            <li key={e.seq} className={e.error ? "trace-row error" : "trace-row"}>
              <span className="mono op">{e.op}</span>
              <span className="mono status">{e.status}</span>
              <span className="muted mono">{e.durationMillis} ms</span>
              {e.correlationId ? <span className="muted mono corr" title="X-Correlation-Id">{e.correlationId}</span> : null}
              {e.detail ? <span className="muted detail">{e.detail}</span> : null}
            </li>
          ))}
        </ol>
      )}

      <div className="diag-actions">
        <button
          type="button"
          disabled={entries.length === 0}
          onClick={() => void navigator.clipboard?.writeText(recorder.toNdjson()).catch(() => undefined)}
        >
          Copy NDJSON
        </button>
        <span className="muted note">One JSON object per line — paste it into a bug report.</span>
      </div>
    </section>
  );
}
