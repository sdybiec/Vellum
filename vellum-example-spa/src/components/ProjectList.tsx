import { useProjects } from "@emf-vellum/react";

/** The project catalog sidebar — the projects the logged-in caller can read, with the current selection highlighted. */
export function ProjectList({ selected, onSelect }: { selected: string | null; onSelect: (projectId: string) => void }) {
  const { projects, loading, error, reload } = useProjects();

  return (
    <nav className="panel projects" aria-label="Projects">
      <div className="panel-head">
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
