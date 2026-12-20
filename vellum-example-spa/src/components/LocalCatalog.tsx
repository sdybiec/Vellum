import type { WorkspaceEntry } from "@emf-vellum/client";

/**
 * The **local workspace catalog** (`WorkspaceSdk.list`): the projects opened on this device, from a `WorkspaceRegistry`
 * persisted through the browser store. Each row re-selects the project, or forgets it (`WorkspaceSdk.forget` at the
 * catalog level — `WorkspaceRegistry.remove`). Hidden until at least one project has been opened.
 */
export function LocalCatalog({
  entries,
  selected,
  onSelect,
  onForget,
}: {
  entries: WorkspaceEntry[];
  selected: string | null;
  onSelect: (projectId: string) => void;
  onForget: (projectId: string) => void;
}) {
  if (entries.length === 0) {
    return null;
  }
  return (
    <nav className="panel projects local" aria-label="Opened locally">
      <div className="panel-head">
        <h2>Opened locally</h2>
      </div>
      <ul>
        {entries.map((e) => (
          <li key={e.projectId} className="catalog-row">
            <button
              type="button"
              className={e.projectId === selected ? "selected" : ""}
              onClick={() => onSelect(e.projectId)}
            >
              {e.name ?? e.projectId} <span className="muted mono">@{e.baseVersion}</span>
            </button>
            <button type="button" className="ghost" title={`Forget ${e.projectId}`} onClick={() => onForget(e.projectId)}>
              ✕
            </button>
          </li>
        ))}
      </ul>
    </nav>
  );
}
