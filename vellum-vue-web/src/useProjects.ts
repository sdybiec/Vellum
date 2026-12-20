import { ref, type Ref } from "vue";
import type { VellumClient } from "@emf-vellum/client";

/** The reactive result of {@link useProjects}. */
export interface UseProjects {
  /** The project ids the logged-in caller can read. */
  projects: Ref<string[]>;
  loading: Ref<boolean>;
  /** The error from the last failed load, or null. */
  error: Ref<unknown>;
  /** Re-fetches the catalog — e.g. after a login or a version event. */
  reload: () => void;
}

/**
 * Loads the server's project catalog (`RepositoryGateway.listProjects`) and exposes it as Vue refs (ADR 0015 phase 4).
 * It fetches once on creation and again on {@link UseProjects.reload}. Uses plain refs, so a load that resolves after
 * the owning component has unmounted simply updates a discarded ref — harmless.
 */
export function useProjects(client: VellumClient): UseProjects {
  const projects = ref<string[]>([]);
  const loading = ref(false);
  const error = ref<unknown>(null);

  function reload(): void {
    loading.value = true;
    error.value = null;
    client.projects.listProjects().then(
      (list) => {
        projects.value = list;
        loading.value = false;
      },
      (err) => {
        error.value = err;
        loading.value = false;
      },
    );
  }

  reload();
  return { projects, loading, error, reload };
}
