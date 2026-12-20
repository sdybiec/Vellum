import { writable, type Readable } from "svelte/store";
import type { VellumClient } from "@emf-vellum/client";

/** The reactive value of a {@link projectsStore}. */
export interface ProjectsState {
  /** The project ids the logged-in caller can read. */
  projects: string[];
  loading: boolean;
  /** The error from the last failed load, or null. */
  error: unknown;
}

/** A {@link projectsStore} — a readable {@link ProjectsState} plus a manual {@link ProjectsStore.reload}. */
export interface ProjectsStore extends Readable<ProjectsState> {
  /** Re-fetches the catalog — e.g. after a login or a version event. */
  reload(): void;
}

/**
 * A Svelte store of the server's project catalog (`RepositoryGateway.listProjects`), ADR 0015 phase 4. It loads when
 * the first subscriber attaches and stops tracking when the last one leaves — so an unused store makes no request, and
 * a load that resolves after everyone has unsubscribed is ignored. {@link ProjectsStore.reload} re-fetches on demand.
 */
export function projectsStore(client: VellumClient): ProjectsStore {
  let active = false;
  const { subscribe, update } = writable<ProjectsState>({ projects: [], loading: false, error: null }, () => {
    active = true;
    load();
    return () => {
      active = false;
    };
  });

  function load(): void {
    update((s) => ({ ...s, loading: true, error: null }));
    client.projects.listProjects().then(
      (list) => {
        if (active) update((s) => ({ ...s, projects: list, loading: false }));
      },
      (err) => {
        if (active) update((s) => ({ ...s, error: err, loading: false }));
      },
    );
  }

  return { subscribe, reload: load };
}
