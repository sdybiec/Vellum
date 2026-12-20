import { useCallback, useEffect, useState } from "react";
import type { DiagnosticsRecorder, ProjectDetails, VersionSummary, WorkspaceRegistry, WorkspaceDirectory, DirTree } from "@emf-vellum/client";
import { WorkspaceDirectory as Directory } from "@emf-vellum/client";
import { useVellumClient, usePresence, useVersionEvents } from "@emf-vellum/react";
import { ProjectEditor } from "./ProjectEditor";

/**
 * A Rubric project's detail view: its recorded metamodel (the Rubric schema id) and content-type, its version history,
 * its **structure** (the element graph, via `WorkspaceSdk.dir`), and the live collaborators. It **auto-updates** — a
 * remote commit's version event re-fetches — shows the "also here" presence, and records the project in the local
 * "opened" catalog (`WorkspaceSdk.list`). Model editing runs in the offline engine (a Web Worker) via the embedded
 * {@link ProjectEditor}.
 */
export function ProjectDetail({
  projectId,
  registry,
  onRegistered,
  me,
  recorder = null,
  onEditorForget,
}: {
  projectId: string;
  registry: WorkspaceRegistry | null;
  onRegistered: () => void;
  /** The Sync Trace recorder in dev mode, threaded to the engine worker so commits are recorded too. */
  recorder?: DiagnosticsRecorder | null;
  /** Receives the open editor's binding `forget` while it is mounted, and null after. */
  onEditorForget?: (forget: (() => Promise<void>) | null) => void;
  /** The logged-in username, so "Also here" can exclude this session (the server snapshot is self-inclusive). */
  me: string | null;
}) {
  const client = useVellumClient();
  const [details, setDetails] = useState<ProjectDetails | null>(null);
  const [history, setHistory] = useState<VersionSummary[]>([]);
  const [dir, setDir] = useState<WorkspaceDirectory | null>(null);
  const [dirUnavailable, setDirUnavailable] = useState(false);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<unknown>(null);

  const load = useCallback(() => {
    setLoading(true);
    setError(null);
    setDir(null);
    setDirUnavailable(false);
    Promise.all([client.projects.details(projectId), client.history.history(projectId)]).then(
      ([d, h]) => {
        setDetails(d);
        setHistory(h);
        setLoading(false);
        const branch = d.branches[0] ?? "main";
        // Record it in the local "opened" catalog (WorkspaceSdk.list), refreshing baseVersion to head.
        void registry?.register({ projectId, branch, baseVersion: d.head, name: projectId }).then(onRegistered);
        // dir: materialize the project (GET /checkout) and wrap it in a WorkspaceDirectory to show its structure.
        client.endpoint.checkout(projectId, branch).then(
          (co) => setDir(Directory.of(co.project)),
          () => setDirUnavailable(true),
        );
      },
      (err) => {
        setError(err);
        setLoading(false);
      },
    );
  }, [client, projectId, registry, onRegistered]);

  useEffect(() => load(), [load]);

  // Auto-update: a remote commit re-fetches the details + history + structure.
  const { event, status } = useVersionEvents(projectId, () => load());
  // "Also here": who else is editing. Announce a position (the project's primary element) once the structure loads, so
  // this session becomes a visible peer for others — the server only lists *announced* connections. Peers exclude this
  // user, since the server's snapshot is self-inclusive.
  const { peers, announce } = usePresence(projectId);
  useEffect(() => {
    const here = dir?.roots()[0];
    if (here) announce(here);
  }, [dir, announce]);
  const others = me ? peers.filter((peer) => peer.user !== me) : peers;

  return (
    <section className="panel detail">
      <div className="panel-head">
        <h2>{projectId}</h2>
        <span className={`badge ${status}`} title={`realtime: ${status}`}>
          ● {status}
        </span>
      </div>

      {loading && !details ? <p className="muted">Loading…</p> : null}
      {error ? <p className="error">{error instanceof Error ? error.message : String(error)}</p> : null}

      {details ? (
        <dl className="rubric">
          <dt>Rubric schema (metamodel)</dt>
          <dd>{details.metamodel ?? <span className="muted">— none recorded —</span>}</dd>
          <dt>Content-type</dt>
          <dd>{details.contentType ?? <span className="muted">— legacy —</span>}</dd>
          <dt>Head</dt>
          <dd className="mono">{details.head}</dd>
          <dt>Branches</dt>
          <dd>{details.branches.join(", ")}</dd>
        </dl>
      ) : null}

      <div className="structure">
        <h3>Structure{dir ? <span className="muted"> · {dir.all().length} elements</span> : null}</h3>
        {dirUnavailable ? (
          <p className="muted">Structure unavailable for this project.</p>
        ) : !dir ? (
          <p className="muted">Loading…</p>
        ) : dir.roots().length === 0 ? (
          <p className="muted">No elements.</p>
        ) : (
          <ul className="tree" aria-label="Project structure">
            {dir.roots().map((id) => {
              const tree = dir.subtree(id);
              return tree ? <DirTreeView key={id} tree={tree} /> : null;
            })}
          </ul>
        )}
      </div>

      <div className="alsohere">
        <h3>Also here ({others.length})</h3>
        {others.length === 0 ? (
          <p className="muted">No other collaborators.</p>
        ) : (
          <ul>
            {others.map((peer) => (
              <li key={`${peer.user}:${peer.node}`}>
                <strong>{peer.user}</strong> at <span className="mono">{peer.node}</span>
              </li>
            ))}
          </ul>
        )}
      </div>

      <div className="history">
        <h3>History{event ? <span className="muted"> · latest {event.version}</span> : null}</h3>
        <ol>
          {history.map((v) => (
            <li key={v.id}>
              <span className="mono">{v.id}</span> · {v.operations} op{v.operations === 1 ? "" : "s"}
              {v.author ? ` · ${v.author}` : ""}
              {v.message ? ` — ${v.message}` : ""}
            </li>
          ))}
        </ol>
      </div>

      {details ? (
        <div className="edit">
          <ProjectEditor
            client={client}
            projectId={projectId}
            branch={details.branches[0] ?? "main"}
            remoteEvent={event}
            onCommitted={load}
            recorder={recorder}
            onEditorForget={onEditorForget}
          />
        </div>
      ) : null}
    </section>
  );
}

/** Renders one node of the `dir` reference tree; a `truncated` node (a cycle/shared element) is marked, not expanded. */
function DirTreeView({ tree }: { tree: DirTree }) {
  return (
    <li>
      <span className="mono">{tree.id}</span>
      <span className="muted">
        {" · "}
        {tree.type}
        {tree.truncated ? " ↩" : ""}
      </span>
      {tree.children.length > 0 ? (
        <ul>
          {tree.children.map((child, i) => (
            <DirTreeView key={`${child.id}-${i}`} tree={child} />
          ))}
        </ul>
      ) : null}
    </li>
  );
}
