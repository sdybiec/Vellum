import { useProjects } from "@emf-vellum/react";

/**
 * The server catalog. `useProjects` reads the client out of context, loads on mount, and re-exposes `reload` — which
 * is worth a button, because a reload that fails while offline leaves the previous list on screen rather than
 * blanking it.
 */
export function ProjectPicker({
  selected,
  onSelect,
}: {
  selected: string | null;
  onSelect: (projectId: string) => void;
}) {
  const { projects, loading, error, reload } = useProjects();

  return (
    <nav className="panel" aria-label="Projects">
      <div className="row" style={{ justifyContent: "space-between" }}>
        <h2>Projects</h2>
        <button type="button" onClick={reload} title="Refresh">
          ↻
        </button>
      </div>
      {loading ? <p className="muted">Loading…</p> : null}
      {error ? <p className="error">{error instanceof Error ? error.message : String(error)}</p> : null}
      {!loading && projects.length === 0 ? <p className="muted">No projects.</p> : null}
      <ul>
        {projects.map((id) => (
          <li key={id}>
            <button type="button" className={id === selected ? "selected" : ""} onClick={() => onSelect(id)}>
              {id}
            </button>
          </li>
        ))}
      </ul>
    </nav>
  );
}
