import { ConflictError, DEFAULT_BRANCH, LockUnavailableError, ValidationError, VellumError, sha256Hex, type CommitReceipt } from "@emf-vellum/client";
import type { Grants, RemoteRole, VersionSummary } from "@emf-vellum/client";
import type { ChangePackageBody, SyncEndpoint, VersionLink, WireLog } from "@emf-vellum/client";
import { MemoryBlobStore } from "./blobs.js";
import { applyAll, copy, project as buildProject, type TestProject } from "./model.js";
import { describeViolation, type EngineBundle, type EngineViolation } from "./engine.js";

/** One committed version: the state it produced, and the operations that got there from its predecessor. */
export interface MemoryVersion {
  version: string;
  state: TestProject;
  operations: unknown[];
  log: WireLog;
  /** The branch this version was committed onto. */
  branch: string;
  /** The first parent — the branch head this landed on — or null at the project root. */
  previous: string | null;
  /** The second parent when this is a merge commit: the tip of the branch that was merged in (spec §6). */
  mergedFrom: string | null;
  /** The metamodel id the project recorded when this version was stored, or null when it recorded none. */
  metamodel: string | null;
}

/** What `share` records about a project besides its content: its metamodel id and content-type. */
export interface ShareMetadata {
  metamodel?: string;
  contentType?: string;
  /**
   * The project's conformance schema — the JSON a real server returns from `GET /projects/{id}/conformanceSchema`.
   * With it the server judges every commit as a governed server does; see {@link MemoryServerOptions.engine}.
   */
  schema?: unknown;
}

export interface MemoryServerOptions {
  /** Versions are `v1`, `v2`, … by default; override to make ids recognizable in a failure message. */
  versionFor?: (sequence: number) => string;
  /**
   * The identity this handle commits and locks under — the fake's stand-in for the authenticated username the real
   * server derives an owner from. Only contention cares: {@link MemoryVellumServer.asClient} makes a second one.
   */
  identity?: string;
  /**
   * The real merge engine (`loadEngineBundle` from `@emf-vellum/testkit/engine`). With it the server applies every
   * operation through the engine's own operations — references, lists, maps, feature maps and moves, none of which
   * the built-in attribute model applies — so its head is what a real server's would be. It is also what lets the
   * server judge commits against a project's {@link ShareMetadata.schema}. Give a workspace the same engine.
   */
  engine?: EngineBundle;
  /**
   * What happens to a commit that leaves a governed project violating its metamodel. `"record"` (the default, and
   * the real server's default) accepts it and lists it in {@link MemoryVellumServer.flagged}; `"refuse"` throws the
   * `ValidationError` (422) a refusing server answers with. A write to a feature the class does not store — a
   * derived view, or a feature-map member outside its group — is refused under both, as on the real server, and so
   * is a commit whose moves leave an element inside itself (a containment loop).
   */
  conformance?: "record" | "refuse";
}

/**
 * A **second client** of a running {@link MemoryVellumServer}, under a different identity — the three verbs a
 * contention scenario needs from someone who is not the client under test. {@link MemoryVellumServer.asClient} makes
 * one; the live tier's counterpart is a second logged-in user.
 */
export interface MemoryContender {
  acquireLock(projectId: string): Promise<string>;
  releaseLock(projectId: string, token: string): Promise<void>;
  commit(
    projectId: string,
    branch: string,
    expectedBase: string,
    changePackage: ChangePackageBody,
    log: WireLog,
    options?: { idempotencyKey?: string; mergedFrom?: string },
  ): Promise<CommitReceipt>;
}

/**
 * An in-memory Vellum server for the offline sync loop — the {@link SyncEndpoint} the workspace host drives, with the
 * three behaviours a test actually needs to reach and cannot fake convincingly by hand:
 *
 * 1. **A stale commit is rejected**, with the `ConflictError` the real transport raises on HTTP 409 — the trigger for
 *    the whole `commitWithRebase` recovery path.
 * 2. **An idempotency key de-duplicates** (spec §14.3): a retry carrying the key of a commit the server already
 *    accepted returns that same version and does not advance the head. Without this, a test cannot tell a correct
 *    lost-acknowledgement recovery from a double-apply.
 * 3. **Someone else can commit** — {@link commitAs} — which is how a test produces an incoming span at all, and so
 *    the entry point to every update, conflict and auto-update scenario.
 *
 * It stores whole states per version and derives a span by concatenating the operations between two of them, which is
 * enough for the attribute model {@link MemoryMergeCoreBundle} understands.
 *
 * <p><b>Why it reaches past {@link SyncEndpoint}.</b> `SyncEndpoint` is the slice `WorkspaceHost` drives; the seam the
 * browser client actually presents to a server is wider, and {@link ENDPOINT_CONTRACT} holds both implementations to
 * the wider one. So this fake also carries the NDJSON {@link commitStream} and the `sync` lock verbs, which
 * `RepositoryEndpoint` has and nothing had yet exercised on both sides. The direction matters: a double that
 * implements *more* than the real thing hides the seam, but a double that implements *less* leaves whole verbs with
 * only one implementation to disagree with — which is how `history` went missing.
 *
 * <p><b>Rejections are typed the way the transport types them.</b> Every refusal below throws the `@emf-vellum/client`
 * class the real transport maps that status to, with the same status: `ConflictError` (409) for a stale base, a held
 * lock, a duplicate branch name or a re-shared project; a plain `VellumError` (400) for a branch, version or span
 * that does not resolve. Both statuses were read off a live server rather than assumed — the guesses were wrong
 * twice. This matters beyond tidiness: an app that branches on the error type behaved differently against this
 * double than in production for as long as the double threw bare `Error`s, which is the same divergence class the
 * contract exists to catch.
 *
 * <p>The one deliberate difference: an **unknown project** stays a bare `Error` here. The live server answers 403,
 * because the route is ACL-guarded and telling an unauthorized caller that a project does not exist would leak its
 * existence. This fake has no access control to express that with, so the contract does not cover the case rather
 * than have the double assert an authorization outcome it cannot model.
 */
export class MemoryVellumServer implements SyncEndpoint {
  /** Every version of a project, in commit order across all branches — the version store, not one branch's history. */
  private readonly projects = new Map<string, MemoryVersion[]>();
  /** project → branch name → that branch's head version. A branch is a *pointer*; the versions live above. */
  private readonly branchHeads = new Map<string, Map<string, string>>();
  /** Idempotency key → the receipt its commit produced, so a retry returns the original rather than committing again. */
  private readonly receipts = new Map<string, CommitReceipt>();
  /** project → the held `sync` lease: who holds it, and the token they must present to release it (spec §7.3). */
  private readonly locks = new Map<string, { owner: string; token: string }>();
  /** project → the metadata `share` recorded: its metamodel id (ADR 0008) and content-type (ADR 0014). */
  private readonly metadata = new Map<string, { metamodel: string | null; contentType: string | null }>();
  /** project → user → role. A share makes its sharer the project's first ADMIN, as the real server does. */
  private readonly grants = new Map<string, Map<string, RemoteRole>>();
  /** project → tag name → the version it points at. Keyed by name, the direction the server stores. */
  private readonly tags = new Map<string, Map<string, string>>();
  /** project → its metamodel `.ecore` bytes (ADR 0008 Option B(i)); absent until uploaded. */
  private readonly metamodelContent = new Map<string, Uint8Array>();
  /** nsURI → catalog metamodel content (ADR 0008 Option B(ii)). Server-wide, so not keyed by project. */
  private readonly catalog = new Map<string, Uint8Array>();
  /** The versions an {@link upgrade} made. No changes lead across one. */
  private readonly upgrades = new Set<MemoryVersion>();
  private lockCounter = 0;
  /** Each governed project's conformance schema, as JSON text. */
  private readonly schemas = new Map<string, string>();
  private readonly engine: EngineBundle | null;
  private readonly conformance: "record" | "refuse";
  /**
   * Commits accepted although they left a governed project violating its metamodel — what `"record"` records. The
   * assertion surface for "my app's edits are conformant": after a scenario, this should be empty.
   */
  readonly flagged: Array<{ projectId: string; version: string; violations: EngineViolation[] }> = [];
  private readonly versionFor: (sequence: number) => string;
  /** The identity this handle acts under. See {@link MemoryServerOptions.identity}. */
  private readonly identity: string;
  /** Every commit the server accepted, oldest first — the assertion surface for "did this actually reach the server?". */
  readonly commits: Array<{ projectId: string; version: string; operations: unknown[]; log: WireLog }> = [];
  /**
   * The blob store behind `POST /blobs` and `GET /blobs/{hash}` — the content side of a file attachment, which
   * travels *outside* the version history. That separation is the whole reason attachments have their own failure
   * mode, so the store is a peer of the history here rather than part of it.
   */
  readonly blobs = new MemoryBlobStore();

  constructor(options: MemoryServerOptions = {}) {
    this.versionFor = options.versionFor ?? ((sequence) => `v${sequence}`);
    this.identity = options.identity ?? "testkit";
    this.engine = options.engine ?? null;
    this.conformance = options.conformance ?? "record";
  }

  /** Whether this server applies and judges commits with the real engine. */
  get hasEngine(): boolean {
    return this.engine !== null;
  }

  /**
   * Governs `projectId` by `schema` from now on — the JSON a real server returns from
   * `GET /projects/{id}/conformanceSchema`. Every later commit, {@link commitAs} included, is judged against it.
   * Needs the real engine: the rules are the server's own validator, and nothing here re-implements them.
   */
  govern(projectId: string, schema: unknown): void {
    if (!this.engine) {
      throw new Error(
        "a conformance schema needs the real engine to judge commits against it — construct the server with " +
          "{ engine: loadEngineBundle(dir) } from @emf-vellum/testkit/engine",
      );
    }
    this.versionsOf(projectId); // refuses an unknown project
    this.schemas.set(projectId, JSON.stringify(schema));
  }

  /** `SyncEndpoint.conformanceSchema`: what a real server answers, so a workspace's merges know the containment. */
  async conformanceSchema(projectId: string): Promise<unknown | null> {
    return this.conformanceSchemaOf(projectId);
  }

  /** The conformance schema `projectId` is governed by, or null. */
  conformanceSchemaOf(projectId: string): unknown {
    const schema = this.schemas.get(projectId);
    return schema === undefined ? null : JSON.parse(schema);
  }

  /**
   * The state `operations` produce on `base`, judged as a governed server judges a commit. Throws the transport's
   * `ValidationError` for what a real server refuses; returns the violations it would only record.
   */
  private judged(projectId: string, base: TestProject, operations: readonly unknown[]): { state: TestProject; recorded: EngineViolation[] } {
    if (!this.engine) {
      return { state: applyAll(base, operations), recorded: [] };
    }
    const schema = this.schemas.get(projectId);
    if (schema === undefined) {
      return { state: JSON.parse(this.engine.applyOps(JSON.stringify(base), JSON.stringify(operations))) as TestProject, recorded: [] };
    }
    const verdict = JSON.parse(this.engine.judgeCommitJson(JSON.stringify(base), JSON.stringify(operations), schema)) as {
      project: TestProject;
      violations: EngineViolation[];
      refusable?: EngineViolation[]; // absent from an engine older than 1.4.0, which refuses for all of them
      unstoredWrites: EngineViolation[];
      containmentLoops?: EngineViolation[];
    };
    if (verdict.unstoredWrites.length > 0) {
      throw new ValidationError(
        `commit rejected: the change writes a feature the metamodel does not store (${verdict.unstoredWrites.length} ` +
          `violation(s)): ${verdict.unstoredWrites.map(describeViolation).join("; ")}`,
        422,
      );
    }
    const loops = verdict.containmentLoops ?? [];
    if (loops.length > 0) {
      throw new ValidationError(
        `commit rejected: the change would leave an element inside itself, a containment loop (${loops.length} ` +
          `violation(s)): ${loops.map(describeViolation).join("; ")}`,
        422,
      );
    }
    const refusable = verdict.refusable ?? verdict.violations;
    if (refusable.length > 0 && this.conformance === "refuse") {
      throw new ValidationError(
        `commit rejected: the change would violate the project metamodel (${refusable.length} ` +
          `violation(s)): ${refusable.map(describeViolation).join("; ")}`,
        422,
      );
    }
    return { state: verdict.project, recorded: verdict.violations };
  }

  /**
   * A second client of **this** server under `owner` — the same state, a different identity. Contention is the only
   * thing that needs it, and it is the only thing this fake cannot express with one handle: the real server derives a
   * lock's owner from the authenticated session, so "someone else holds it" requires someone else.
   */
  asClient(owner: string): MemoryContender {
    return {
      acquireLock: async (projectId) => this.lockAs(projectId, owner),
      releaseLock: async (projectId, token) => this.unlock(projectId, token),
      commit: async (projectId, branch, expectedBase, changePackage, log, options) =>
        this.commitUnder(owner, projectId, branch, expectedBase, changePackage, log, options),
    };
  }

  /** Seeds a project at its first version, from a compact literal (see {@link buildProject}). Returns that version. */
  seed(projectId: string, elements: Record<string, Record<string, string>>): string {
    return this.seedProject(projectId, buildProject(elements));
  }

  /** Seeds a project at its first version from an explicit state. Returns that version. */
  seedProject(projectId: string, state: TestProject, options: ShareMetadata = {}): string {
    if (this.projects.has(projectId)) throw new ConflictError(`project already shared: ${projectId}`, 409);
    const version = this.versionFor(1);
    // Through the engine when there is one, so the seed has the shape every later state will have.
    const seeded = this.engine ? (JSON.parse(this.engine.applyOps(JSON.stringify(state), "[]")) as TestProject) : copy(state);
    this.projects.set(projectId, [
      {
        version, state: seeded, operations: [], log: log("seed"), branch: DEFAULT_BRANCH, previous: null, mergedFrom: null,
        metamodel: options.metamodel ?? null,
      },
    ]);
    this.branchHeads.set(projectId, new Map([[DEFAULT_BRANCH, version]]));
    this.metadata.set(projectId, { metamodel: options.metamodel ?? null, contentType: options.contentType ?? null });
    this.grants.set(projectId, new Map([[this.identity, "ADMIN"]]));
    this.tags.set(projectId, new Map());
    if (options.schema !== undefined) this.govern(projectId, options.schema);
    return version;
  }

  /**
   * Creates a branch at `from` (defaulting to the default branch's head) and returns its head — which *is* the fork
   * point, because a new branch carries no commits of its own until something is committed onto it.
   */
  seedBranch(projectId: string, name: string, from?: string): { name: string; head: string } {
    const heads = this.headsOf(projectId);
    if (heads.has(name)) throw new ConflictError(`branch already exists: ${name}`, 409);
    const head = from ?? this.head(projectId);
    if (!this.versionsOf(projectId).some((v) => v.version === head)) {
      throw new VellumError(`no such version: ${head} in ${projectId}`, 400);
    }
    heads.set(name, head);
    return { name, head };
  }

  /** Creates a branch as the {@link SyncEndpoint} — the async face of {@link seedBranch}, which arranges one directly. */
  async createBranch(projectId: string, name: string, from?: string): Promise<{ name: string; head: string }> {
    return this.seedBranch(projectId, name, from);
  }

  /** The project's branches and their heads. */
  branchList(projectId: string): Array<{ name: string; head: string }> {
    return [...this.headsOf(projectId)].map(([name, head]) => ({ name, head }));
  }

  /**
   * `null`, always — and unlike the engine double's digest methods this is a real answer rather than a refusal.
   *
   * A server returns `null` here when option B stored no digest for that version, which is most of them: a digest
   * lands where a snapshot lands. This server stores none at all, so `null` is simply true about it, and a client
   * reading it reaches `unverified` — the state that says *nothing checked this*, which is exactly the situation.
   *
   * <p>The distinction that makes this safe is the one {@code HttpSyncEndpoint.stateDigest} is documented against:
   * an endpoint inventing an answer would make <b>"cannot compute a digest" arrive looking like "checked, and
   * fine"</b>. `null` cannot be mistaken for agreement — it is the one answer that says a comparison did not
   * happen. Returning a fabricated digest would be the failure that warning describes; refusing outright would
   * be modelling a broken server rather than a digest-less one.
   */
  async stateDigest(_projectId: string, _version: string): Promise<string | null> {
    return null;
  }

  /** The version record for `version`, for asserting on the graph — notably `mergedFrom` after a merge. */
  version(projectId: string, version: string): MemoryVersion {
    const found = this.versionsOf(projectId).find((v) => v.version === version);
    if (!found) throw new VellumError(`no such version: ${version} in ${projectId}`, 400);
    return found;
  }

  /**
   * Commits `operations` as some other client would — the way a test creates work for its own client to pull in.
   * Unlike {@link commit} this takes no expected base: it is not modelling a racing client, it *is* the other client
   * having already won. Returns the new head version.
   */
  commitAs(
    projectId: string,
    operations: readonly unknown[],
    message = "remote edit",
    author = "someone-else",
    branch = DEFAULT_BRANCH,
  ): string {
    return this.append(projectId, branch, operations, log(message, author), null).version;
  }

  /**
   * Upgrades the project to another metamodel, as an operator's `migrate` does: a new version of `branch` whose content
   * is `state` and which lists no operations, stored whole (`hasSnapshot`). From then on an update from any earlier version is refused with the
   * reason `model-upgraded`, so a workspace without uncommitted edits reloads itself and one with them reports it.
   * The project's stored metamodel content and conformance schema were the old metamodel's and are dropped; upload or
   * {@link govern} by the new ones. Returns the new version.
   */
  upgrade(projectId: string, metamodel: string, state: TestProject, branch = DEFAULT_BRANCH): string {
    const history = this.versionsOf(projectId);
    const entry: MemoryVersion = {
      version: this.versionFor(history.length + 1),
      state: copy(state),
      operations: [],
      log: log(`migrate to ${metamodel}`),
      branch,
      previous: this.head(projectId, branch),
      mergedFrom: null,
      metamodel,
    };
    history.push(entry);
    this.headsOf(projectId).set(branch, entry.version);
    this.metadata.set(projectId, { ...this.metadataOf(projectId), metamodel });
    this.metamodelContent.delete(projectId);
    this.schemas.delete(projectId);
    this.upgrades.add(entry);
    return entry.version;
  }

  /** The head version of a project's default branch, or of `branch` when given. */
  head(projectId: string, branch = DEFAULT_BRANCH): string {
    const head = this.headsOf(projectId).get(branch);
    if (head === undefined) throw new VellumError(`no such branch: ${branch} in ${projectId}`, 400);
    return head;
  }

  /** The committed state at the default branch's head, or at `version` when given. */
  state(projectId: string, version?: string): TestProject {
    return copy(this.version(projectId, version ?? this.head(projectId)).state);
  }

  /** The committed state at a branch's head. */
  stateOf(projectId: string, branch: string): TestProject {
    return copy(this.version(projectId, this.head(projectId, branch)).state);
  }

  /**
   * Appends a version onto `branch`. `mergedFrom` makes it a merge commit — the one thing that gives a version a
   * second parent, and so the only way a cross-branch merge edge enters the graph.
   */
  private append(
    projectId: string,
    branch: string,
    operations: readonly unknown[],
    logMessage: WireLog,
    mergedFrom: string | null,
  ): MemoryVersion {
    const history = this.versionsOf(projectId);
    const previous = this.head(projectId, branch);
    // Judged before anything is stored: a refused commit leaves no version behind.
    const { state, recorded } = this.judged(projectId, this.version(projectId, previous).state, operations);
    const entry: MemoryVersion = {
      version: this.versionFor(history.length + 1),
      state,
      operations: copy([...operations]),
      log: logMessage,
      branch,
      previous,
      mergedFrom,
      metamodel: this.metadataOf(projectId).metamodel,
    };
    history.push(entry);
    this.headsOf(projectId).set(branch, entry.version);
    this.commits.push({ projectId, version: entry.version, operations: entry.operations, log: entry.log });
    if (recorded.length > 0) this.flagged.push({ projectId, version: entry.version, violations: recorded });
    return entry;
  }

  private headsOf(projectId: string): Map<string, string> {
    const heads = this.branchHeads.get(projectId);
    if (!heads) throw new Error(`no such project: ${projectId}`);
    return heads;
  }

  /** Whether this project exists on the server. */
  has(projectId: string): boolean {
    return this.projects.has(projectId);
  }

  /** Every project id, in creation order — what a catalog read would return. */
  projectIds(): string[] {
    return [...this.projects.keys()];
  }

  // --- project administration (what the three gateways read) -------------------------------------------------------
  //
  // These are not part of `SyncEndpoint`; they are the surface `RepositoryGateway`, `AclGateway` and `HistoryGateway`
  // call over HTTP, served here so `vellumServerFetch` can answer those routes out of real state instead of a canned
  // literal. Before this, the double answered `branches` with a hardcoded `["trunk"]`, `contentType` and `metamodel`
  // with `null` whatever `share` recorded, and 404'd on ACL, tags and delete — so every unit test written against it
  // agreed with a fixture rather than with a server. `GATEWAY_CONTRACT` is what keeps these honest.

  /** The metamodel id `share` recorded (ADR 0008), or null. */
  metamodelOf(projectId: string): string | null {
    return this.metadataOf(projectId).metamodel;
  }

  /** The content-type `share` recorded (ADR 0014), or null. */
  contentTypeOf(projectId: string): string | null {
    return this.metadataOf(projectId).contentType;
  }

  /**
   * This project's metamodel **content** — the `.ecore` bytes (ADR 0008 Option B(i)) — or null when none was
   * uploaded. Distinct from {@link metamodelOf}, which is the schema's *identifier*: a project can name a metamodel
   * it never uploaded, and the browser's whole reason for wanting this route is that the id alone cannot be rendered
   * or validated against.
   */
  metamodelContentOf(projectId: string): Uint8Array | null {
    this.metadataOf(projectId); // refuses an unknown project, as the server's READ check does
    return this.metamodelContent.get(projectId) ?? null;
  }

  /** Stores this project's metamodel content, opaquely. The server never parses the bytes, and neither does this. */
  uploadMetamodelContent(projectId: string, ecore: Uint8Array): void {
    this.metadataOf(projectId);
    this.metamodelContent.set(projectId, Uint8Array.from(ecore)); // copied: a caller must not be able to mutate it
  }

  /** Every nsURI in the server-wide catalog (ADR 0008 Option B(ii)), in insertion order. */
  catalogNsUris(): string[] {
    return [...this.catalog.keys()];
  }

  /** One catalog entry, or null when the nsURI is absent. The hash is the SHA-256 the server files it under. */
  async catalogEntry(nsUri: string): Promise<{ content: Uint8Array; hash: string } | null> {
    const found = this.catalog.get(nsUri);
    return found === undefined ? null : { content: Uint8Array.from(found), hash: await sha256Hex(found) };
  }

  /**
   * Puts a metamodel into the catalog and returns its content hash.
   *
   * <p>Computing the hash rather than inventing one is the point. The live server addresses catalog content by
   * SHA-256, and a double that answered an arbitrary token would let a contract check on the hash pass against a
   * fixture — so the fake runs the same digest the browser does, and the contract asserts both against `sha256Hex`.
   */
  async putCatalogMetamodel(nsUri: string, ecore: Uint8Array): Promise<string> {
    const content = Uint8Array.from(ecore);
    this.catalog.set(nsUri, content);
    return sha256Hex(content);
  }

  /** The project's role grants, user → role. A freshly shared project has exactly one: its sharer, as ADMIN. */
  grantsOf(projectId: string): Grants {
    return Object.fromEntries([...this.grantsMapOf(projectId)]) as Grants;
  }

  /**
   * Grants or changes `username`'s role, enforcing the **last-admin invariant**: a project may never be left without
   * an ADMIN, so demoting the only one is refused rather than silently locking everybody out of its permissions.
   */
  grantTo(projectId: string, username: string, role: RemoteRole): void {
    const grants = this.grantsMapOf(projectId);
    if (role !== "ADMIN" && this.isLastAdmin(grants, username)) {
      throw new ConflictError(`cannot demote the last ADMIN of project '${projectId}'`, 409);
    }
    grants.set(username, role);
  }

  /** Revokes `username`'s grant, under the same last-admin invariant. */
  revokeFrom(projectId: string, username: string): void {
    const grants = this.grantsMapOf(projectId);
    if (this.isLastAdmin(grants, username)) {
      throw new ConflictError(`cannot revoke the last ADMIN of project '${projectId}'`, 409);
    }
    grants.delete(username);
  }

  private isLastAdmin(grants: Map<string, RemoteRole>, username: string): boolean {
    return grants.get(username) === "ADMIN" && [...grants.values()].filter((r) => r === "ADMIN").length === 1;
  }

  /** The project's tags, name → the version it points at. */
  tagsOf(projectId: string): Record<string, string> {
    return Object.fromEntries([...this.tagsMapOf(projectId)]);
  }

  /** Attaches `name` to `version`. Re-tagging an existing name **moves** it, as the server's map assignment does. */
  tag(projectId: string, version: string, name: string): void {
    this.version(projectId, version); // refuses an unknown version, the way the server does
    this.tagsMapOf(projectId).set(name, version);
  }

  /** Removes `name`; returns whether it existed. */
  removeTag(projectId: string, name: string): boolean {
    return this.tagsMapOf(projectId).delete(name);
  }

  /**
   * A branch's history rows, **oldest first** — the order the live server returns, verified against it rather than
   * assumed. (`HistoryGateway`'s own doc comment said newest-first; it was wrong, and a caller reading `[0]` as the
   * latest version would have rendered the root commit.)
   */
  historyRows(projectId: string, branch = DEFAULT_BRANCH): VersionSummary[] {
    const tags = this.tagsMapOf(projectId);
    const rows: VersionSummary[] = [];
    for (let cursor: string | null = this.head(projectId, branch); cursor !== null; ) {
      const entry = this.version(projectId, cursor);
      const row: VersionSummary = {
        id: entry.version,
        branch: entry.branch,
        operations: entry.operations.length,
        // An upgrade is stored whole: it lists no operations, so nothing else would lead to its state.
        hasSnapshot: entry.previous === null || this.upgrades.has(entry),
        tags: [...tags].filter(([, v]) => v === entry.version).map(([name]) => name),
      };
      const message = (entry.log as { message?: unknown } | null)?.message;
      const author = (entry.log as { author?: unknown } | null)?.author;
      if (typeof author === "string") row.author = author;
      if (typeof message === "string") row.message = message;
      const time = (entry.log as { timestamp?: unknown } | null)?.timestamp;
      if (typeof time === "string") row.time = time;
      if (entry.previous !== null) row.previous = entry.previous;
      if (entry.mergedFrom !== null) row.mergedFrom = entry.mergedFrom;
      if (entry.metamodel !== null) row.metamodel = entry.metamodel;
      rows.unshift(row);
      cursor = entry.previous;
    }
    return rows;
  }

  /**
   * Removes a project entirely. `confirmation` must equal the project id — the same typed guard the real server
   * applies, so a mis-click cannot destroy a project and a client cannot discover that only in production.
   */
  deleteProject(projectId: string, confirmation: string): void {
    if (confirmation !== projectId) {
      throw new VellumError("delete confirmation must equal the project id", 400);
    }
    this.versionsOf(projectId); // refuses an unknown project
    this.projects.delete(projectId);
    this.branchHeads.delete(projectId);
    this.metadata.delete(projectId);
    this.grants.delete(projectId);
    this.tags.delete(projectId);
    this.locks.delete(projectId);
    this.metamodelContent.delete(projectId);
    // The catalog is deliberately *not* touched: it is server-wide, and a metamodel outlives any one project that
    // used it. Clearing it here would make deleting a project silently unpublish a schema others depend on.
  }

  private metadataOf(projectId: string): { metamodel: string | null; contentType: string | null } {
    const found = this.metadata.get(projectId);
    if (!found) throw new Error(`no such project: ${projectId}`);
    return found;
  }

  private grantsMapOf(projectId: string): Map<string, RemoteRole> {
    const found = this.grants.get(projectId);
    if (!found) throw new Error(`no such project: ${projectId}`);
    return found;
  }

  private tagsMapOf(projectId: string): Map<string, string> {
    const found = this.tags.get(projectId);
    if (!found) throw new Error(`no such project: ${projectId}`);
    return found;
  }

  // --- SyncEndpoint ------------------------------------------------------------------------------------------------

  async headOf(projectId: string, branch: string): Promise<string> {
    return this.head(projectId, branch);
  }

  async getChanges(projectId: string, from: string, to: string): Promise<unknown> {
    // Walk back through first parents, as the server does — which is why a fork point (on both chains) works as
    // `from` for either branch, and why a version on an unrelated branch is reported rather than silently empty.
    const span: unknown[] = [];
    for (let cursor: string | null = to; cursor !== null && cursor !== from; ) {
      const entry = this.version(projectId, cursor);
      span.unshift(...copy(entry.operations));
      cursor = entry.previous;
      if (cursor === null && from !== to) throw new VellumError(`${from} is not an ancestor of ${to}`, 400);
    }
    return span;
  }

  /** The head and the changes to it in one answer, refused across an {@link upgrade}, as the real server does. */
  async update(projectId: string, branch: string, base: string): Promise<{ version: string; operations: unknown }> {
    const version = this.head(projectId, branch);
    for (let cursor: string | null = version; cursor !== null && cursor !== base; ) {
      const entry = this.version(projectId, cursor);
      if (this.upgrades.has(entry)) {
        throw new ConflictError(
          `cannot update ${projectId} from ${base}: the project was upgraded at ${entry.version}. Updating again will ` +
            "not help -- check the project out again.",
          409,
          "model-upgraded",
        );
      }
      cursor = entry.previous;
    }
    return { version, operations: await this.getChanges(projectId, base, version) };
  }

  /** A branch's first-parent chain, root first, each version with what it merged — as `GET /history` returns it. */
  async history(projectId: string, branch: string): Promise<VersionLink[]> {
    const chain: VersionLink[] = [];
    for (let cursor: string | null = this.head(projectId, branch); cursor !== null; ) {
      const entry = this.version(projectId, cursor);
      chain.unshift({
        id: entry.version,
        ...(entry.previous === null ? {} : { previous: entry.previous }),
        ...(entry.mergedFrom === null ? {} : { mergedFrom: entry.mergedFrom }),
        ...(entry.metamodel === null ? {} : { metamodel: entry.metamodel }),
      });
      cursor = entry.previous;
    }
    return chain;
  }

  async branches(projectId: string): Promise<Array<{ name: string; head: string }>> {
    return this.branchList(projectId);
  }

  async checkout(projectId: string, branch: string): Promise<{ project: unknown; version: string }> {
    return { project: this.stateOf(projectId, branch), version: this.head(projectId, branch) };
  }

  async checkoutVersion(projectId: string, version: string): Promise<{ project: unknown; version: string }> {
    return { project: this.state(projectId, version), version };
  }

  /**
   * The **streaming** checkout (`GET /checkout-stream`): the same snapshot, differently encoded — an NDJSON header
   * line and one line per element instead of a single JSON document.
   *
   * <p>As with {@link commitStream}, delegating is the whole claim and deliberately the only one. A fake cannot prove
   * that a chunked NDJSON body reassembles into the right project, because it never encodes one; only the live
   * binding can. What both bindings can be held to is that the *answer* does not depend on which encoding the client
   * chose — the streamed checkout must equal the buffered one, element for element and version for version. That is
   * the property the contract check states, and it is the one a client picking a route by size actually relies on.
   */
  async checkoutStream(projectId: string, branch: string): Promise<{ project: unknown; version: string }> {
    return this.checkout(projectId, branch);
  }

  /** The by-version half of {@link checkoutStream}. */
  async checkoutVersionStream(projectId: string, version: string): Promise<{ project: unknown; version: string }> {
    return this.checkoutVersion(projectId, version);
  }

  async share(
    projectId: string,
    initial: unknown,
    _log: WireLog,
    options: ShareMetadata = {},
  ): Promise<{ version: string }> {
    return { version: this.seedProject(projectId, initial as TestProject, options) };
  }

  async commit(
    projectId: string,
    branch: string,
    expectedBase: string,
    changePackage: ChangePackageBody,
    log: WireLog,
    options?: { idempotencyKey?: string; mergedFrom?: string },
  ): Promise<CommitReceipt> {
    return this.commitUnder(this.identity, projectId, branch, expectedBase, changePackage, log, options);
  }

  /**
   * The **streaming** commit (`POST /commit-stream`): the same commit, differently encoded — one NDJSON header line
   * and one line per operation instead of a single JSON body.
   *
   * <p>Delegating to {@link commit} is the whole claim being made, and it is deliberately the only claim: the encoding
   * itself is the real client's business, and the only binding that can prove an NDJSON body parses is the live one.
   * What the fake is here to pin is that the *outcome* does not depend on which encoding a client picked — same head
   * advance, same stale-base refusal, same idempotency key — so a client that streams above a size threshold behaves
   * identically to one that does not.
   */
  async commitStream(
    projectId: string,
    branch: string,
    expectedBase: string,
    operations: readonly unknown[],
    log: WireLog,
    options?: { idempotencyKey?: string; mergedFrom?: string },
  ): Promise<CommitReceipt> {
    return this.commit(projectId, branch, expectedBase, { operations: [...operations], logMessage: log }, log, options);
  }

  /** Acquires the project's `sync` lock under this handle's identity; returns the token {@link releaseLock} needs. */
  async acquireLock(projectId: string): Promise<string> {
    return this.lockAs(projectId, this.identity);
  }

  /** Releases a `sync` lock. Like the server's `LockManager`, a token that is not the held one is a no-op. */
  async releaseLock(projectId: string, token: string): Promise<void> {
    this.unlock(projectId, token);
  }

  /**
   * Grants the lease to `owner`, or refuses when someone else holds it — the server's `InMemoryLockStore.tryAcquire`
   * minus the lease clock (nothing in a test outlives a 30-second lease, so an expiry path here would be a branch no
   * check could reach). Re-acquiring one you already hold is a **renewal**, not a deadlock: it mints a fresh token.
   */
  private lockAs(projectId: string, owner: string): string {
    const held = this.locks.get(projectId);
    if (held && held.owner !== owner) {
      throw new LockUnavailableError(`the sync lock on ${projectId} is held by ${held.owner}`, 423);
    }
    const token = `lock-${++this.lockCounter}`;
    this.locks.set(projectId, { owner, token });
    return token;
  }

  private unlock(projectId: string, token: string): void {
    if (this.locks.get(projectId)?.token === token) this.locks.delete(projectId);
  }

  /**
   * The commit, under an explicit owner. The three guards run in the order `RepositoryService.commit` runs them —
   * idempotency token, then sync lock, then expected base — and the order is load-bearing at both ends: a retry after
   * a lost acknowledgement arrives with a base the server has itself moved past, so checking the base first would
   * reject the very commit that already succeeded.
   */
  private commitUnder(
    owner: string,
    projectId: string,
    branch: string,
    expectedBase: string,
    changePackage: ChangePackageBody,
    _log: WireLog,
    options?: { idempotencyKey?: string; mergedFrom?: string },
  ): CommitReceipt {
    const key = options?.idempotencyKey;
    if (key !== undefined && this.receipts.has(key)) {
      return this.receipts.get(key)!;
    }
    const held = this.locks.get(projectId);
    if (held && held.owner !== owner) {
      // 409, not the 423 an `acquireLock` contention raises: the server maps a lock-blocked commit to
      // `CommitRejectedException.locked`, so a client sees the same kind it sees for a stale base — retry after
      // reconciling — rather than a lock error it never asked for a lock to get.
      throw new ConflictError(`commit refused: the sync lock on ${projectId} is held by ${held.owner}`, 409);
    }
    const head = this.head(projectId, branch);
    if (expectedBase !== head) {
      // A merge commit is refused on a stale base exactly like any other commit — that is the point of it riding the
      // ordinary commit path, and a fake that exempted merges would hide a real client bug.
      throw new ConflictError(`stale base ${expectedBase}; head is ${head}`, 409);
    }
    const operations = (changePackage.operations as unknown[] | undefined) ?? [];
    const entry = this.append(projectId, branch, operations, changePackage.logMessage, options?.mergedFrom ?? null);
    const receipt: CommitReceipt = {
      version: entry.version,
      branch,
      sequence: this.versionsOf(projectId).length,
    };
    if (key !== undefined) this.receipts.set(key, receipt);
    return receipt;
  }

  /** Every version of a project, across all branches. Named for what it is — a store, not one branch's history. */
  private versionsOf(projectId: string): MemoryVersion[] {
    const versions = this.projects.get(projectId);
    if (!versions) throw new Error(`no such project: ${projectId}`);
    return versions;
  }
}

/** A commit log entry in the wire shape. */
function log(message: string, author = "testkit"): WireLog {
  return { author, timestamp: null, message };
}
