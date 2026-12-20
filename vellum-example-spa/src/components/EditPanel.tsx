import { useEffect, useMemo, useState } from "react";
import type { VersionEvent, WorkspaceFacade } from "@emf-vellum/client";
import { useWorkspace } from "@emf-vellum/react";

/** A string-valued attribute on some element — a safe, schema-agnostic edit target derived from the live working state. */
interface StringTarget {
  element: string;
  feature: string;
  current: string;
}

/** A wire string value `{ k: "s", v }`. */
function isStringValue(v: unknown): v is { k: "s"; v: string } {
  return !!v && typeof v === "object" && (v as { k?: unknown }).k === "s" && typeof (v as { v?: unknown }).v === "string";
}

/**
 * Scans the working project for string attributes — the elements carry `attributes: { feature: { k, v } }`. Reading the
 * live value means the edit we build has a faithful `oldValue`, so the change package is valid against the current head
 * (exactly how the torture harness derives edits from each actor's live state).
 */
function stringTargets(project: unknown): StringTarget[] {
  const elements = (project as { elements?: unknown[] } | null)?.elements;
  if (!Array.isArray(elements)) return [];
  const out: StringTarget[] = [];
  for (const el of elements) {
    const e = el as { id?: unknown; attributes?: Record<string, unknown> };
    if (typeof e.id !== "string" || !e.attributes) continue;
    for (const [feature, value] of Object.entries(e.attributes)) {
      if (isStringValue(value)) out.push({ element: e.id, feature, current: value.v });
    }
  }
  return out;
}

/**
 * The offline editor (ADR 0015 phase 2/4): binds an opened {@link WorkspaceFacade} with `@emf-vellum/react`'s
 * `useWorkspace` and drives a real edit → commit round-trip through the J2CL engine in the Web Worker. It edits a
 * string attribute picked from the live working state (so the op's `oldValue` is faithful), records it into the pending
 * log, and pushes with **`commitWithRebase`** — the commit-first, exactly-once-safe path. It auto-refreshes when a
 * remote commit arrives (`remoteEvent`) and reports each committed version up via `onCommitted`.
 */
export function EditPanel({
  facade,
  remoteEvent,
  onCommitted,
  onEditorForget,
}: {
  facade: WorkspaceFacade;
  remoteEvent?: VersionEvent | null;
  onCommitted?: () => void;
  /**
   * Receives this editor's binding `forget` while it is mounted, and null when it unmounts. The app forgets the open
   * project through it: this editor's worker is the only one allowed to hold the workspace, and the binding empties
   * the display instead of leaving it on a deleted workspace.
   */
  onEditorForget?: (forget: (() => Promise<void>) | null) => void;
}) {
  const ws = useWorkspace(facade);
  useEffect(() => {
    onEditorForget?.(ws.forget);
    return () => onEditorForget?.(null);
  }, [onEditorForget, ws.forget]);
  const targets = useMemo(() => stringTargets(ws.project), [ws.project]);

  const [pick, setPick] = useState(0);
  const [message, setMessage] = useState("edit from the browser");
  const target = targets[Math.min(pick, targets.length - 1)];

  /**
   * The edit box shows the target's current value until the user types, then their draft — **derived**, not
   * seeded by an effect. The obvious `useState("")` + `useEffect(() => setValue(target.current))` has a real
   * one-frame gap: the working state arrives, the input renders empty, and only the *next* commit fills it in.
   * A user sees a flash of empty; a test that waits on some other signal and then reads the input sees `""`,
   * which is exactly the flake this replaced (audit ledger, the fourth intermittent test).
   *
   * Keying the draft on the target means a changed selection (or a value pulled in by a remote commit) discards
   * a stale draft automatically, with no effect and no reset to forget.
   */
  const [draft, setDraft] = useState<{ key: string; value: string } | null>(null);
  const targetKey = target ? `${target.element}\u0000${target.feature}\u0000${target.current}` : "";
  const value = draft && draft.key === targetKey ? draft.value : (target?.current ?? "");
  const setValue = (next: string) => setDraft({ key: targetKey, value: next });

  // Auto-update: pull the engine forward when a remote commit lands, so the editor reflects head. `update` is the pull
  // (merging any local edits, PreferLocal) and refreshes after it. This called `refresh` until it was checked in a
  // real browser: `refresh` only re-reads the engine, which a remote commit has not moved, and the editor stayed at
  // the old base while the online panels beside it advanced. The `.catch` keeps a failed pull out of the console's
  // unhandled rejections; the binding's `error` already shows it.
  useEffect(() => {
    if (remoteEvent) void ws.update().catch(() => undefined);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [remoteEvent?.version]);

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

  async function commit() {
    const outcome = await ws.commitWithRebase(message);
    if (outcome.phase === "commit" && outcome.commit.status === "COMMITTED") onCommitted?.();
  }

  return (
    <div className="editor">
      <h3>
        Offline editor
        <span className="muted"> · base {ws.baseVersion ?? "—"}</span>
        {ws.hasPending ? <span className="badge dirty"> {ws.pending.length} pending</span> : null}
      </h3>

      {targets.length === 0 ? (
        <p className="muted">No editable string attributes in this project.</p>
      ) : (
        <div className="edit-controls">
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
            <input value={value} onChange={(e) => setValue(e.target.value)} disabled={ws.busy} />
          </label>
          <label>
            Commit message
            <input value={message} onChange={(e) => setMessage(e.target.value)} disabled={ws.busy} />
          </label>
          <div className="edit-actions">
            <button type="button" onClick={record} disabled={ws.busy || !target || value === target.current}>
              Record edit
            </button>
            <button type="button" className="primary" onClick={commit} disabled={ws.busy || !ws.hasPending}>
              Commit (rebase)
            </button>
          </div>
        </div>
      )}

      {ws.error ? (
        <p className="error" role="alert">
          {ws.error instanceof Error ? ws.error.message : String(ws.error)}
        </p>
      ) : null}

      <p className="muted note">
        Edits record into the durable pending log; <strong>Commit</strong> pushes with the commit-first
        <code> commitWithRebase</code> loop (exactly-once on a lost-ack retry, spec §7.1/§14.3).
      </p>
    </div>
  );
}
