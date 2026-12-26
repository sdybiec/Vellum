import type { VellumTransport } from "./transport.js";
import type { Grants, ProjectDetails, RemoteRole, VersionSummary } from "./types.js";
import { DEFAULT_BRANCH } from "./branches.js";

// The server's default branch (`Branch.DEFAULT` in repository-core) — what head/history/details resolve against when no
// branch is named. Must match the server, else a read of a freshly-shared project (which lands on this branch) 404s.

/**
 * The project catalog and per-project metadata (the `RepositoryGateway` contract of the conformance TCK, over HTTP).
 * Read-oriented online operations: list the catalog, resolve a project's head/branches/content-type, and delete a
 * project. Mirrors `HttpRepositoryGateway` (Java) so the JS client and the server-validated Java client agree.
 */
export class RepositoryGateway {
  constructor(private readonly transport: VellumTransport) {}

  /** All project ids on the server (`GET /projects`). */
  async listProjects(): Promise<string[]> {
    const resp = await this.transport.request<{ projects: string[] }>("GET", "/projects");
    return resp.projects ?? [];
  }

  /** The head version id on `branch` (`GET /projects/{id}/head`). */
  async headOf(projectId: string, branch: string = DEFAULT_BRANCH): Promise<string> {
    const resp = await this.transport.request<{ version: string }>(
      "GET",
      `/projects/${seg(projectId)}/head`,
      { query: { branch } },
    );
    return resp.version;
  }

  /** The project's branch names (`GET /projects/{id}/branches`). */
  async branches(projectId: string): Promise<string[]> {
    const resp = await this.transport.request<{ branches: string[] }>(
      "GET",
      `/projects/${seg(projectId)}/branches`,
    );
    return resp.branches ?? [];
  }

  /** The recorded content-type (ADR 0014), or null (`GET /projects/{id}/contentType`). */
  async contentTypeOf(projectId: string): Promise<string | null> {
    const resp = await this.transport.request<{ contentType: string | null }>(
      "GET",
      `/projects/${seg(projectId)}/contentType`,
    );
    return resp.contentType ?? null;
  }

  /**
   * The server's state digest for one version (`GET /projects/{id}/stateDigest`).
   *
   * The version is required rather than defaulting to head, and the server enforces that too. A client checking
   * for drift knows exactly which version it believes it is at, and a digest for a *different* version than the
   * caller meant is a mismatch report about nothing — the most confusing answer a drift detector can give.
   *
   * This route was recorded as unreachable from the browser for most of its life, and the reason was not that
   * nobody had got round to it: `ProjectDigest` hashed with `MessageDigest`, which J2CL does not transpile, so
   * the browser had no local digest to compare a fetched one against. **Fetching an answer you cannot compare is
   * worse than not fetching it**, because it looks like verification. The engine now ships a transpiled SHA-256
   * and computes the identical digest, which is what made this method worth adding rather than merely possible.
   */
  async stateDigest(projectId: string, version: string): Promise<string | null> {
    const resp = await this.transport.request<{ stateDigest: string | null }>(
      "GET",
      `/projects/${seg(projectId)}/stateDigest`,
      { query: { version } },
    );
    return resp.stateDigest ?? null;
  }

  /** The recorded metamodel id (ADR 0008), or null (`GET /projects/{id}/metamodel`). */
  async metamodelOf(projectId: string): Promise<string | null> {
    const resp = await this.transport.request<{ metamodel: string | null }>(
      "GET",
      `/projects/${seg(projectId)}/metamodel`,
    );
    return resp.metamodel ?? null;
  }

  /** A composed {@link ProjectDetails} — head + branches + content-type + metamodel, fetched concurrently. */
  async details(projectId: string): Promise<ProjectDetails> {
    const [head, branches, contentType, metamodel] = await Promise.all([
      this.headOf(projectId),
      this.branches(projectId),
      this.contentTypeOf(projectId),
      this.metamodelOf(projectId),
    ]);
    return { projectId, head, branches, contentType, metamodel };
  }

  /**
   * Deletes a project (`POST /projects/{id}/delete`). The server requires a typed confirmation equal to the project
   * id (the same guard the RCP/CLI clients send), so a mis-click cannot destroy a project.
   */
  async deleteProject(projectId: string, confirmation: string): Promise<void> {
    await this.transport.request("POST", `/projects/${seg(projectId)}/delete`, { body: { confirm: confirmation } });
  }
}

/**
 * Project role grants (the `AclGateway` contract of the conformance TCK, over HTTP). Requires ADMIN on the project;
 * the server enforces the last-admin invariant (a change/revoke that would leave a project with no admin is rejected).
 */
export class AclGateway {
  constructor(private readonly transport: VellumTransport) {}

  /** The user → role map for the project (`GET /projects/{id}/acl`). */
  async grants(projectId: string): Promise<Grants> {
    const resp = await this.transport.request<{ grants: Grants }>("GET", `/projects/${seg(projectId)}/acl`);
    return resp.grants ?? {};
  }

  /** Grants or changes a user's role (`PUT /projects/{id}/acl/{user}`). */
  async grant(projectId: string, username: string, role: RemoteRole): Promise<void> {
    await this.transport.request("PUT", `/projects/${seg(projectId)}/acl/${seg(username)}`, { body: { role } });
  }

  /** Revokes a user's grant (`DELETE /projects/{id}/acl/{user}`). */
  async revoke(projectId: string, username: string): Promise<void> {
    await this.transport.request("DELETE", `/projects/${seg(projectId)}/acl/${seg(username)}`);
  }
}

/**
 * A project's version history and its tags (the `HistoryGateway` contract of the conformance TCK, over HTTP).
 *
 * <p>The tag verbs are named for their Java counterparts on purpose — `tag` / `removeTag` / `tags`, matching
 * `clientkit`'s `HistoryGateway` — so the same operation reads the same way whichever client an SPA developer
 * arrives from. They were absent here until a client-parity sweep found the read half wired and the write half
 * not: a browser could render a release marker on a history row with no way to create one.
 */
export class HistoryGateway {
  constructor(private readonly transport: VellumTransport) {}

  /**
   * The version rows on `branch`, **oldest first**, as the server orders them (`GET /projects/{id}/history`) — the
   * project's root is `[0]` and its head is the last row.
   *
   * This comment said *newest*-first until the gateway conformance contract asked a live server. Nothing acted on
   * it (the example SPA renders the whole list and takes "latest" from the version-event stream), but a caller that
   * read `[0]` as the current version would have rendered the project's first commit as its present state.
   */
  async history(projectId: string, branch: string = DEFAULT_BRANCH): Promise<VersionSummary[]> {
    const resp = await this.transport.request<{ versions: HistoryRow[] }>(
      "GET",
      `/projects/${seg(projectId)}/history`,
      { query: { branch } },
    );
    return (resp.versions ?? []).map(toVersionSummary);
  }

  /**
   * The project's tags as `name → version id` (`GET /projects/{id}/tags`).
   *
   * Keyed by name rather than by version because that is the direction the server stores and a caller asks in —
   * "where does `v2.0` point". A version carries its own names already, on {@link VersionSummary.tags}.
   */
  async tags(projectId: string): Promise<Record<string, string>> {
    const resp = await this.transport.request<{ tags?: Record<string, string> }>(
      "GET",
      `/projects/${seg(projectId)}/tags`,
    );
    return resp?.tags ?? {};
  }

  /**
   * Attaches `name` to `version` (`POST /projects/{id}/tags`). Requires WRITE.
   *
   * Re-tagging an existing name moves it, as the server's map assignment does; this reports what the server did
   * rather than guarding against it, so the two clients cannot disagree about what a repeated tag means.
   */
  async tag(projectId: string, version: string, name: string): Promise<void> {
    await this.transport.request("POST", `/projects/${seg(projectId)}/tags`, { body: { name, version } });
  }

  /** Removes `name`, returning whether it existed (`DELETE /projects/{id}/tags`). Requires WRITE. */
  async removeTag(projectId: string, name: string): Promise<boolean> {
    const resp = await this.transport.request<{ removed?: boolean }>(
      "DELETE",
      `/projects/${seg(projectId)}/tags`,
      { query: { name } },
    );
    return resp?.removed === true;
  }
}

interface HistoryRow {
  id: string;
  branch: string;
  author?: string;
  committedBy?: string | null;
  message?: string;
  time?: string | null;
  operations: number;
  hasSnapshot?: boolean;
  previous?: string | null;
  mergedFrom?: string | null;
  tags?: string[];
  metamodel?: string | null;
}

function toVersionSummary(row: HistoryRow): VersionSummary {
  const summary: VersionSummary = {
    id: row.id,
    branch: row.branch,
    operations: row.operations,
    hasSnapshot: row.hasSnapshot === true,
    tags: row.tags ?? [],
  };
  if (row.author != null) summary.author = row.author;
  if (row.committedBy != null) summary.committedBy = row.committedBy;
  if (row.message != null) summary.message = row.message;
  if (row.time != null) summary.time = row.time;
  if (row.previous != null) summary.previous = row.previous;
  if (row.mergedFrom != null) summary.mergedFrom = row.mergedFrom;
  if (row.metamodel != null) summary.metamodel = row.metamodel;
  return summary;
}

/** URL-encodes one path segment (a project id or username may contain characters needing escaping). */
function seg(value: string): string {
  return encodeURIComponent(value);
}
