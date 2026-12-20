import { useMemo, useState } from "react";
import type { WorkspaceFacade } from "@emf-vellum/client";
import { useWorkspace } from "@emf-vellum/react";
import { stringTargets } from "../targets";

/**
 * The offline editor — one edit → commit round-trip through the engine in the Web Worker.
 *
 * `useWorkspace` subscribes to the facade and re-renders on every change to the working state, the pending log, or
 * the base version. Two details are worth keeping when you replace this UI with your own:
 *
 * 1. **`edit` carries a faithful `oldValue`.** It is read out of the live working state, so the change package is
 *    valid against the version it will be applied to. An invented `oldValue` is rejected at commit time.
 * 2. **`commitWithRebase`, not `commit`.** It is the commit-first loop: on a 409 it reconciles against the new head
 *    and retries, carrying an idempotency token so a lost acknowledgement cannot double-apply the work.
 *
 * The input's value is *derived* from the target rather than seeded by an effect — an effect leaves a one-frame gap
 * where the box renders empty before the working state arrives, which users see as a flash and tests see as a flake.
 */
export function EditPanel({ facade }: { facade: WorkspaceFacade }) {
  const ws = useWorkspace(facade);
  const targets = useMemo(() => stringTargets(ws.project), [ws.project]);

  const [pick, setPick] = useState(0);
  const [message, setMessage] = useState("edit from the browser");
  const target = targets[Math.min(pick, targets.length - 1)];

  const [draft, setDraft] = useState<{ key: string; value: string } | null>(null);
  const targetKey = target ? `${target.element}\u0000${target.feature}\u0000${target.current}` : "";
  const value = draft && draft.key === targetKey ? draft.value : (target?.current ?? "");

  async function record() {
    if (!target) return;
    await ws.edit([
      {
        op: "attribute",
        element: target.element,
        feature: target.feature,
        oldValue: { k: "s", v: target.current },
        newValue: { k: "s", v: value },
      },
    ]);
  }

  return (
    <section className="panel">
      <div className="row" style={{ justifyContent: "space-between" }}>
        <h2>Offline editor</h2>
        <span className="muted">
          base {ws.baseVersion ?? "—"}
          {ws.hasPending ? <span className="badge"> {ws.pending.length} pending</span> : null}
        </span>
      </div>

      {targets.length === 0 ? (
        <p className="muted">No editable string attributes in this project.</p>
      ) : (
        <>
          <label>
            Attribute
            <select value={pick} onChange={(e) => setPick(Number(e.target.value))} disabled={ws.busy}>
              {targets.map((t, i) => (
                <option key={`${t.element}:${t.feature}`} value={i}>
                  {t.element} · {t.feature}
                </option>
              ))}
            </select>
          </label>
          <label>
            New value
            <input
              value={value}
              onChange={(e) => setDraft({ key: targetKey, value: e.target.value })}
              disabled={ws.busy}
            />
          </label>
          <label>
            Commit message
            <input value={message} onChange={(e) => setMessage(e.target.value)} disabled={ws.busy} />
          </label>
          <div className="row">
            <button type="button" onClick={record} disabled={ws.busy || !target || value === target.current}>
              Record edit
            </button>
            <button
              type="button"
              className="primary"
              onClick={() => void ws.commitWithRebase(message)}
              disabled={ws.busy || !ws.hasPending}
            >
              Commit
            </button>
          </div>
        </>
      )}

      {ws.error ? (
        <p className="error" role="alert">
          {ws.error instanceof Error ? ws.error.message : String(ws.error)}
        </p>
      ) : null}

      <p className="muted">
        <strong>Record edit</strong> appends to the durable pending log — it survives a reload with the network off.
        <strong> Commit</strong> pushes with <code>commitWithRebase</code>.
      </p>
    </section>
  );
}
