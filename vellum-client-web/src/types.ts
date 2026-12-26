/** The role a user holds on a project (server `Role` enum): `ADMIN` ⊇ `WRITER` ⊇ `READER`. */
export type RemoteRole = "READER" | "WRITER" | "ADMIN";

/** A user → role map for a project (the `GET /projects/{id}/acl` `grants` object). */
export type Grants = Record<string, RemoteRole>;

/** A snapshot of a project's server-side state, composed from head + branches + recorded metamodel/content-type. */
export interface ProjectDetails {
  projectId: string;
  /** The head version id on the default branch. */
  head: string;
  /** The project's branch names (always includes the default branch). */
  branches: string[];
  /** The metamodel-neutral content-type recorded at share time (ADR 0014), or null for a legacy/heterogeneous project. */
  contentType: string | null;
  /** The recorded metamodel id / nsURI (ADR 0008), or null when none was recorded. */
  metamodel: string | null;
}

/** One row of a project's version history (`GET /projects/{id}/history` `versions[]`). */
export interface VersionSummary {
  /** The version id. */
  id: string;
  branch: string;
  /**
   * The author the client wrote into the commit's log message, echoed verbatim — the client's claim (a library
   * may write its own name here), not the server's. For who committed, read `committedBy`.
   */
  author?: string;
  /**
   * The username the server authenticated for the commit, recorded by the server. Absent when unknown: a version
   * from before the server recorded committers, or a server older than the field.
   */
  committedBy?: string;
  message?: string;
  /**
   * When the version was committed, as ISO-8601: the time the client recorded, or the server's where it sent none, as
   * this one does. Absent for a version sent without a time to a server that didn't yet record its own.
   */
  time?: string;
  /** The number of operations this version's change package carried. */
  operations: number;
  /** Whether a full snapshot was persisted at this version (vs. a delta). */
  hasSnapshot: boolean;
  /** The parent version id on the same branch, or absent for the root. */
  previous?: string;
  /** For a merge commit, the version merged in from another branch. */
  mergedFrom?: string;
  tags: string[];
  /**
   * The id of the metamodel (ADR 0008) this version's state was stored under. After a model upgrade it differs between
   * the versions before and after it, so read a past version with the metamodel its own row names, not the project's.
   * Absent when unknown: the project records no metamodel, the version is older than the record, or the server is.
   * Absent never means "the project's current one".
   */
  metamodel?: string;
}

/** A minted stream ticket for authenticating the SSE / presence channels from a browser (ADR 0015 phase 0.2). */
export interface StreamTicket {
  ticket: string;
  expiresInSeconds: number;
}
