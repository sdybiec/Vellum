import type { VellumTransport } from "./transport.js";
import { VellumError } from "./errors.js";
import { isValidBranchName, type BranchInfo, type VersionLink } from "./branches.js";

/**
 * A change package serialized to the wire (the output of the engine's `WireCodec.encodeChangePackage`). Opaque here —
 * the browser transport forwards it as the commit body and never inspects an operation's structure.
 */
export type WireChangePackage = unknown;
/** A commit log message serialized to the wire (`WireCodec.encodeLog`). Opaque. */
export type WireLogMessage = unknown;
/** The operations between two versions, serialized to the wire (`WireCodec.decodeOps` input). Opaque. */
export type WireOperations = unknown;
/** A `sync`-lock token as the server returned it (`WireCodec.decodeLock` input). Opaque; pass it back to release. */
export type WireLockToken = unknown;

/** One instance-conformance violation, as the server's validator reported it (§14.1). */
export interface ConformanceViolation {
  /** A stable kebab-case slug for the violated constraint — `unknown-type`, `multiplicity`, `type-mismatch`, … */
  code: string;
  /** The offending element's id. */
  element: string;
  /** The feature the violation is about, or `null` for an element-level one (an unknown or abstract type). */
  feature: string | null;
  message: string;
}

/**
 * The verdict of {@link RepositoryEndpoint.validate}: **would this commit be accepted?** (§14.1, ADR 0019 slice 6).
 *
 * <p>Three readings, not one, because an empty `violations` list is not a single fact:
 *
 * <ul>
 *   <li>`governed: false` — no validator covers this project, so *nothing was checked*. An empty list here means
 *       nobody looked, which a client must not read as "conformant".</li>
 *   <li>`governed: true, enforced: false` — the project is governed and this writer is only *flagged*: a violating
 *       commit would be **accepted** and recorded against them. Use {@link wouldBeFlagged}.</li>
 *   <li>`governed: true, enforced: true` — the writer's posture is `REJECT`: violations mean refusal.</li>
 * </ul>
 */
export interface ConformanceVerdict {
  governed: boolean;
  enforced: boolean;
  violations: ConformanceViolation[];
}

/**
 * Whether the server would accept this commit as far as conformance goes — true for an ungoverned project, a clean
 * governed one, and a violating one whose writer is only flagged. It says nothing about the stale-base check, the sync
 * lock, the quotas or the metamodel-skew check, any of which can still refuse the commit.
 */
export const wouldBeAccepted = (verdict: ConformanceVerdict): boolean =>
  !verdict.enforced || verdict.violations.length === 0;

/**
 * Whether the commit would land **and** be recorded as non-conformant. Usually a failure the client should treat as
 * its own even though the server does not — it ships the violation and leaves a finding naming this writer.
 */
export const wouldBeFlagged = (verdict: ConformanceVerdict): boolean =>
  verdict.governed && !verdict.enforced && verdict.violations.length > 0;

/**
 * A project's partitioning declaration, or the server's statement that it has none.
 *
 * `declared: false` is a **normal answer** about a project that exists: both halves are required for a
 * declaration to name a cut, so a project with one or neither has none. It is also the one cause of an unscoped
 * {@link PartitionCheckoutResult} that a caller can remedy, by publishing one.
 */
export type DeclarationResult =
  | { declared: false }
  | { declared: true; containment: string; fragmenting: string };

/** The receipt a commit returns: the new version id, its branch, and its sequence number. */
export interface CommitReceipt {
  version: string;
  branch: string;
  sequence: number;
}

/**
 * One partition of a project, or the server's refusal to scope the read.
 *
 * `scoped: false` is a **normal answer**, not an error — the project published no containment/fragmenting
 * declaration, the head carries no snapshot, its snapshot predates the partitioned format, its stored
 * partitioning was computed under a declaration that has since changed, or the snapshot does not hold `member`.
 * The remedy in every case is {@link RepositoryEndpoint.checkout}. The server answers 200 either way precisely
 * so a client switches on this flag rather than on a status code it would share with real failures.
 *
 * `project` is a **fragment**: references leaving the partition point at elements it does not contain. See
 * {@link RepositoryEndpoint.checkoutPartition} for what this browser can and cannot do with that.
 */
export type PartitionCheckoutResult =
  | { scoped: false }
  | {
      scoped: true;
      /** The id naming the partition — its root, which is often not the member that was asked for. */
      root: string;
      /** The containment/fragmenting declaration the membership was computed under. */
      declaration: string;
      /** How many elements the whole snapshot holds, so a caller can see the size of what it did not receive. */
      snapshotElementCount: number;
      project: unknown;
      version: string;
      branch: string | null;
    };

/**
 * A materialized checkout: the full project state at a version, as the server reconstructed it. `project` is an opaque
 * `WireCodec` project value the engine opens a workspace from; `version` is the head the state is anchored at.
 */
export interface CheckoutResult {
  project: unknown;
  version: string;
  /**
   * The branch the checkout is on, or `null` when the route is not branch-scoped.
   *
   * <p>Nullable because {@link RepositoryEndpoint.checkoutVersion} addresses a *version*, and a version can sit on
   * more than one branch — so the server answers `"branch": null` there, on the buffered and streamed routes alike.
   * It was typed `string` until the streaming checkout was built, which was wrong for the by-version route the whole
   * time and went unnoticed because nothing reads this field: a `WorkspaceHost` tracks the branch it checked out on
   * and never takes it from the response. Found by a header guard that demanded a string and rejected a valid stream.
   */
  branch: string | null;
}

/** Optional recorded metadata for a {@link RepositoryEndpoint.share}. */
export interface ShareOptions {
  /** The project's metamodel id (ADR 0008), stored opaquely; omit for a plain share. */
  metamodel?: string;
  /** The project's content-type (ADR 0014), stored opaquely; omit when none is recorded. */
  contentType?: string;
  /**
   * The project's containment policy (spec §8.5): the feature names holding parent→child edges,
   * comma-separated, as in `"owns,parts"`. Omit and the node falls back to its configured set.
   *
   * <p>Why the browser declares this rather than deriving it, unlike the EMF client. The authoritative
   * source is `EReference.isContainment()`, and there is no EMF here — so a web app states the features
   * its own model uses. The syntax is deliberately the one `vellum.soft-conflicts.containment-features`
   * uses, so a published policy and a configured one stay interchangeable rather than becoming two
   * formats with two parsers.
   *
   * <p>What is lost by omitting it: the server's two containment checks — `single-container` and
   * `containment-acyclic` — walk no edges and report every project clean, which is indistinguishable
   * from a project that has no containment problems.
   */
  containment?: string;
}

/** Options for a {@link RepositoryEndpoint.commit}. */
export interface CommitOptions {
  /**
   * A durable idempotency token (`X-Idempotency-Key`): retrying a commit with the same token after a lost response
   * returns the already-committed version instead of appending a duplicate (spec §14.3).
   */
  idempotencyKey?: string;
  /** Advisory lock-owner identity; superseded server-side by the authenticated session, so it is not sent. */
  owner?: string;
  /**
   * The tip of the branch being merged in. Supplying it makes this a **merge commit**: the appended version carries
   * it as a second parent, which is what puts the cross-branch merge edge into the version graph (spec §6).
   *
   * <p>It rides the same commit route rather than one of its own, and that is deliberate on both sides of the wire: a
   * merge commit must be idempotent under retry, refused on a stale base and refused under someone else's sync lock,
   * exactly like any commit. A separate path would be a second place for those guarantees to drift.
   */
  mergedFrom?: string;
  /**
   * Operation-count threshold at or above which {@link RepositoryEndpoint.commit} auto-routes to the NDJSON
   * streaming endpoint (`/commit-stream`) instead of one buffered JSON body, so the server parses the change package
   * incrementally under its op cap rather than holding it as a single tree. Defaults to {@link DEFAULT_STREAM_THRESHOLD}
   * (matching the desktop client). A change package with an unknown/absent operations array always takes the buffered path.
   */
  streamThreshold?: number;
  /** Forces the NDJSON streaming path regardless of size (spec §3.2). */
  forceStream?: boolean;
}

/** Default op-count threshold above which a commit auto-streams as NDJSON (mirrors the desktop `RepositoryHttpClient`). */
export const DEFAULT_STREAM_THRESHOLD = 1024;

/**
 * The browser realization of the Java `RepositoryEndpoint` seam (ADR 0015 phase 2): the five server operations the
 * offline engine's synchronization loop drives — optimistic commit, head lookup, change fetch, and `sync` locking —
 * over the same dependency-free JSON/HTTP contract as `RepositoryHttpClient`. Built on the phase-1 {@link
 * VellumTransport}, so it carries the session and correlation headers and maps status codes to the typed error
 * hierarchy (a stale-base commit → `ConflictError`, a held lock → `LockUnavailableError`).
 *
 * <p>Payloads that carry model operations — the change package, the log, the returned operations and lock token — are
 * **opaque wire values** the transpiled engine produces and consumes via `WireCodec`; this client forwards them and
 * only handles the HTTP mechanics, so it needs no knowledge of an operation's structure.
 *
 * <p>Two commit encodings, both protocol-correct: the buffered single-JSON-body path (`/commit`) for typical sizes,
 * and the NDJSON streaming path (`/commit-stream`) that {@link RepositoryEndpoint.commit} auto-selects above
 * {@link DEFAULT_STREAM_THRESHOLD} operations (or on `forceStream`) so the server parses a large change package
 * incrementally under its op cap. The NDJSON body is byte-identical to the desktop `RepositoryHttpClient`'s stream.
 */
export class RepositoryEndpoint {
  constructor(private readonly transport: VellumTransport) {}

  /**
   * Optimistic commit onto `branch` at `expectedBase` (`POST /projects/{id}/commit`). A stale base is rejected with a
   * {@link import("./errors.js").ConflictError}. Returns the new version's {@link CommitReceipt}.
   */
  async commit(
    projectId: string,
    branch: string,
    expectedBase: string,
    changePackage: WireChangePackage,
    log: WireLogMessage,
    options: CommitOptions = {},
  ): Promise<CommitReceipt> {
    const ops = (changePackage as { operations?: unknown } | null)?.operations;
    const threshold = options.streamThreshold ?? DEFAULT_STREAM_THRESHOLD;
    if (options.forceStream || (Array.isArray(ops) && ops.length >= threshold)) {
      return this.commitStream(projectId, branch, expectedBase, ops as unknown[], log, options);
    }
    return this.transport.request<CommitReceipt>("POST", `/projects/${seg(projectId)}/commit`, {
      query: options.mergedFrom ? { branch, mergedFrom: options.mergedFrom } : { branch },
      body: { expectedBase, changePackage, log },
      ...(options.idempotencyKey ? { idempotencyKey: options.idempotencyKey } : {}),
    });
  }

  /**
   * **Would this commit be accepted?** (`POST /projects/{id}/validate`) — §14.1's pre-flight, answered without
   * writing anything (ADR 0019 slice 6).
   *
   * <p>Under the `REJECT` posture a non-conformant commit is refused with no state change. For a browser client
   * that has been editing offline, finding that out at push time means a session's work bounces and the cause is
   * an edit from twenty minutes ago. This asks the question while there is still something to do about it, and the
   * answer comes from the server's own validator rather than a second opinion.
   *
   * <p>**It costs what a governed commit costs** (one resolve plus one full validation server-side), so it is a
   * pre-flight before pushing a session — not a per-keystroke check. The local {@link
   * import("./conformance.js").ConformanceValidator} is the edit-time answer, with no round trip.
   *
   * <p>**It is an answer, not a promise.** The head can move, the project's metamodel artifact can be replaced and
   * the writer's posture can change between asking and committing, so a clean verdict followed by a refusal is not
   * a contradiction — handle the refusal anyway. Requires WRITE: a session that cannot commit cannot ask.
   */
  async validate(
    projectId: string,
    branch: string,
    expectedBase: string,
    changePackage: WireChangePackage,
  ): Promise<ConformanceVerdict> {
    const reply = await this.transport.request<{
      governed?: boolean; enforced?: boolean; violations?: ConformanceViolation[];
    }>("POST", `/projects/${seg(projectId)}/validate`, {
      query: { branch },
      body: { expectedBase, changePackage },
    });
    return {
      governed: reply.governed === true,
      enforced: reply.enforced === true,
      violations: reply.violations ?? [],
    };
  }

  /**
   * The **streaming** commit (`POST /projects/{id}/commit-stream`, spec §3.2): the body is NDJSON — one header line
   * (`{ expectedBase, log }`), then one operation per line — byte-identical to the desktop `RepositoryHttpClient`'s
   * stream, so the server parses it incrementally under its per-commit op cap rather than as one buffered tree. Returns
   * the same {@link CommitReceipt} as the buffered {@link commit}. Callers normally let {@link commit} auto-route by
   * size; this is the explicit entry (and what `forceStream` reaches).
   */
  async commitStream(
    projectId: string,
    branch: string,
    expectedBase: string,
    operations: readonly unknown[],
    log: WireLogMessage,
    options: CommitOptions = {},
  ): Promise<CommitReceipt> {
    const lines = [JSON.stringify({ expectedBase, log }), ...operations.map((op) => JSON.stringify(op))];
    return this.transport.requestRaw<CommitReceipt>("POST", `/projects/${seg(projectId)}/commit-stream`, {
      query: options.mergedFrom ? { branch, mergedFrom: options.mergedFrom } : { branch },
      body: lines.join("\n") + "\n",
      contentType: "application/x-ndjson",
      ...(options.idempotencyKey ? { idempotencyKey: options.idempotencyKey } : {}),
    });
  }

  /**
   * Creates a new project on the server from an initial state (`POST /projects/{id}/share`): the opaque `WireCodec`
   * `initial` project and its `log` become the project's first version, on the server's default branch. Returns that
   * version's {@link CommitReceipt} — whose `branch` field reports the branch the project was actually created on (a
   * new project always starts on the server default; there is no client-chosen initial branch, matching the Java
   * `RepositoryHttpClient.share`). `options.metamodel` / `options.contentType` record the project's metamodel id
   * (ADR 0008) / content-type (ADR 0014), and `options.containment` publishes its containment policy (§8.5)
   * so the server's soft-conflict checks can walk real edges without parsing a metamodel it stores as bytes.
   */
  async share(
    projectId: string,
    initial: unknown,
    log: WireLogMessage,
    options: ShareOptions = {},
  ): Promise<CommitReceipt> {
    return this.transport.request<CommitReceipt>("POST", `/projects/${seg(projectId)}/share`, {
      body: {
        initial,
        log,
        ...(options.metamodel !== undefined ? { metamodel: options.metamodel } : {}),
        ...(options.contentType !== undefined ? { contentType: options.contentType } : {}),
        ...(options.containment !== undefined ? { containment: options.containment } : {}),
      },
    });
  }

  /**
   * Materializes the project's current state on `branch` (`GET /projects/{id}/checkout`): the full `WireCodec` project
   * plus the head version it is anchored at. This is what a fresh browser checkout opens its local workspace from.
   */
  async checkout(projectId: string, branch: string): Promise<CheckoutResult> {
    return this.transport.request<CheckoutResult>("GET", `/projects/${seg(projectId)}/checkout`, { query: { branch } });
  }

  /**
   * Materializes the project's state at a specific past `version` (`GET /projects/{id}/checkoutVersion`): the full
   * `WireCodec` project as it was at that version. Like {@link checkout} but pinned to a version rather than head.
   */
  async checkoutVersion(projectId: string, version: string): Promise<CheckoutResult> {
    return this.transport.request<CheckoutResult>("GET", `/projects/${seg(projectId)}/checkoutVersion`, {
      query: { version },
    });
  }

  /**
   * The server's state digest for one version (`GET /projects/{id}/stateDigest`), or `null` where option B stored
   * none — a digest lands where a snapshot lands, so most versions legitimately have none.
   *
   * <p>Required by {@link SyncEndpoint} rather than optional, and the compiler is what found this: adding the
   * method to that interface failed the build here by name. That is the intended shape. An endpoint silently
   * missing a digest method would leave {@code verifyAgainstServer} inventing an answer, and the only answers
   * available are "agreed", which is a lie, or "unverified" for a reason nobody asked about — so
   * <b>"cannot compute a digest" would arrive looking exactly like "checked, and fine"</b>, which is the failure
   * the drift feature exists to prevent, reproduced inside its own transport.
   */
  async stateDigest(projectId: string, version: string): Promise<string | null> {
    const resp = await this.transport.request<{ stateDigest: string | null }>(
      "GET",
      `/projects/${seg(projectId)}/stateDigest`,
      { query: { version } },
    );
    return resp.stateDigest ?? null;
  }

  /**
   * The project's conformance schema (`GET /projects/{id}/conformanceSchema`), or `null` when it is shared without a
   * metamodel. The workspace hands it to its merges, which then know which features contain.
   */
  async conformanceSchema(projectId: string): Promise<unknown | null> {
    const resp = await this.transport.request<{ schema: unknown | null }>(
      "GET",
      `/projects/${seg(projectId)}/conformanceSchema`,
    );
    return resp.schema ?? null;
  }

  /**
   * Materializes **one partition** of the project (`GET /projects/{id}/checkout-partition`) — step 3 of
   * `docs/design/partition-scoped-reads.md`, from this client.
   *
   * Give `branch` to scope at that branch's head, or `version` to scope at a specific version. A caller
   * resolving references out of the fragment must use `version`: the partition it fetches next has to come from
   * the same version, or the result mixes two versions into one model.
   *
   * `member` may be **any** element of the wanted partition — the server answers with the partition holding it
   * and names the real root in the response. That is deliberate (step 2 widened the server read for exactly this
   * reason), so a caller following a reference does not have to know whether its target is a root.
   *
   * ## What this browser can and cannot do with the result
   *
   * It can **read** one partition without the server materialising the project: that is the whole saving, and
   * `snapshotElementCount` beside the fragment's own size reports it.
   *
   * It cannot yet **navigate out** of one automatically. The Java client resolves an inter-partition reference
   * through EMF proxies (step 4), and this client has no EMF — its project is an opaque `WireCodec` value the
   * transpiled engine opens a workspace from, so the equivalent fault-in belongs inside that engine rather than
   * in TypeScript here. What a caller *can* do is call this method again with the id it could not resolve,
   * passing the same `version`; the fetch is the resolution, it is simply not automatic.
   */
  async checkoutPartition(
    projectId: string,
    at: { branch: string } | { version: string },
    member: string,
  ): Promise<PartitionCheckoutResult> {
    return this.transport.request<PartitionCheckoutResult>(
      "GET",
      `/projects/${seg(projectId)}/checkout-partition`,
      { query: { ...at, member } },
    );
  }

  /**
   * The project's partitioning declaration (`GET /projects/{id}/declaration`), or the negative.
   *
   * This is the diagnosis for an unscoped {@link checkoutPartition}. `scoped: false` has five causes and
   * `declared: false` identifies the one a caller can do something about — nothing was published, so no snapshot
   * in the project carries a partitioning and no member will ever scope. Without this the browser could only
   * count fallbacks; the Java client's `scopedCheckoutFallbacks` has the same blind spot and the same remedy.
   *
   * Requires READ.
   */
  async declaration(projectId: string): Promise<DeclarationResult> {
    return this.transport.request<DeclarationResult>(
      "GET",
      `/projects/${seg(projectId)}/declaration`,
    );
  }

  /**
   * Publishes both halves of the declaration (`POST /projects/{id}/declaration`) and returns it as stored.
   * Requires **ADMINISTER**.
   *
   * Both halves in one call, because the server has no route that sets one: a reader observing half a publish
   * would stamp a snapshot with a fingerprint nothing can ever match, and that snapshot's partitioning would be
   * unreadable for the life of the version. Passing `null` for either half retracts the declaration.
   *
   * **It does not re-partition history.** An assignment is computed where a snapshot is stored, so this governs
   * commits made after it; a scoped read of an existing version still answers `scoped: false`.
   */
  async setDeclaration(
    projectId: string,
    containment: string | null,
    fragmenting: string | null,
  ): Promise<DeclarationResult> {
    return this.transport.request<DeclarationResult>(
      "POST",
      `/projects/${seg(projectId)}/declaration`,
      { body: { containment, fragmenting } },
    );
  }

  /**
   * The **streaming** checkout (`GET /projects/{id}/checkout-stream`, spec §3.2) — the receiving counterpart of
   * {@link commitStream}, and the same wire the desktop client's `checkoutStream` reads. The response is NDJSON: one
   * header line (`{version, branch}`), then one encoded element per line, which this reassembles into the identical
   * {@link CheckoutResult} the buffered {@link checkout} returns.
   *
   * <p><b>Why it exists.</b> The buffered checkout holds the whole project as one JSON string and then as one parse
   * tree before the result is built, so its peak is several copies of a snapshot that grows without bound. Streaming
   * peaks at one line plus the elements accumulated so far. Until this was added the browser could *write* a project
   * too large to buffer (commit auto-routes to the stream past `DEFAULT_STREAM_THRESHOLD` operations) and could not
   * read it back — an asymmetry inside one feature that was recorded as a gap rather than chosen.
   *
   * <p>Unlike commit, this does <b>not</b> auto-route: {@link checkout} cannot know how large the answer is before it
   * asks. Callers that open arbitrarily large projects should prefer this one outright.
   */
  async checkoutStream(projectId: string, branch: string): Promise<CheckoutResult> {
    return this.receiveCheckoutStream(`/projects/${seg(projectId)}/checkout-stream`, { branch });
  }

  /** The by-version half of {@link checkoutStream} (`GET /projects/{id}/checkoutVersion-stream`). */
  async checkoutVersionStream(projectId: string, version: string): Promise<CheckoutResult> {
    return this.receiveCheckoutStream(`/projects/${seg(projectId)}/checkoutVersion-stream`, { version });
  }

  /**
   * Reassembles an NDJSON checkout stream. The first line is the header; every line after it is one encoded element,
   * and `{elements: [...]}` is exactly what the server's `WireCodec.encodeProject` produces — so the project this
   * builds is the same value the buffered route would have sent, not an approximation of it.
   */
  private async receiveCheckoutStream(path: string, query: Record<string, string>): Promise<CheckoutResult> {
    const elements: unknown[] = [];
    let header: { version?: unknown; branch?: unknown } | undefined;
    for await (const line of this.transport.streamNdjson("GET", path, { query })) {
      if (header === undefined) {
        header = line as { version?: unknown; branch?: unknown };
      } else {
        elements.push(line);
      }
    }
    // Only `version` is required. `branch` is null on the by-version route — see {@link CheckoutResult.branch} — so
    // demanding a string here rejects a perfectly good stream, which is exactly what the first live run did.
    if (header === undefined || typeof header.version !== "string") {
      throw new VellumError(`${path} did not begin with a {version, branch} header line`, 502);
    }
    return {
      project: { elements },
      version: header.version,
      branch: typeof header.branch === "string" ? header.branch : null,
    };
  }

  /**
   * Creates a branch named `name` forked at `from` (`POST /projects/{id}/branches`), and returns it. Omit `from` to
   * fork from the current head of the server's default branch.
   *
   * A new branch carries **no commits of its own** — its head *is* the fork point until something is committed onto
   * it. That is why creating one is safe and cheap, and why an app can offer it as an ordinary action rather than a
   * ceremony.
   */
  async createBranch(projectId: string, name: string, from?: string): Promise<BranchInfo> {
    if (!isValidBranchName(name)) {
      throw new Error(`not a usable branch name: ${JSON.stringify(name)}`);
    }
    return this.transport.request<BranchInfo>("POST", `/projects/${seg(projectId)}/branches`, {
      body: from === undefined ? { name } : { name, from },
    });
  }

  /**
   * The project's branches (`GET /projects/{id}/branches`), each with the version its head points at — the head is
   * what a merge starts from, so listing without it would force a second round trip per branch.
   */
  async branches(projectId: string): Promise<BranchInfo[]> {
    const reply = await this.transport.request<{ branches?: string[]; heads?: BranchInfo[] }>(
      "GET",
      `/projects/${seg(projectId)}/branches`,
    );
    // Prefer `heads` (name + head); fall back to the bare name list a server predating it returns.
    if (Array.isArray(reply?.heads)) return reply.heads;
    return (reply?.branches ?? []).map((name) => ({ name }));
  }

  /**
   * A branch's versions oldest-first, each with its parents and metamodel (`GET /projects/{id}/history`).
   *
   * Only the fields of {@link VersionLink} are lifted: what finding where two branches last met reads
   * ({@link lastMeeting}). The route returns richer rows (author, message, operation count, tags) for a history
   * *view*; a merge does not need them, and widening this return type further would make every caller carry a shape it
   * has no use for.
   */
  async history(projectId: string, branch: string): Promise<VersionLink[]> {
    const resp = await this.transport.request<{
      versions?: Array<{ id: string; previous?: string | null; mergedFrom?: string | null; metamodel?: string | null }>;
    }>(
      "GET",
      `/projects/${seg(projectId)}/history`,
      { query: { branch } },
    );
    return (resp?.versions ?? []).map((v) => ({
      id: v.id,
      ...(v.previous != null ? { previous: v.previous } : {}),
      ...(v.mergedFrom != null ? { mergedFrom: v.mergedFrom } : {}),
      ...(v.metamodel != null ? { metamodel: v.metamodel } : {}),
    }));
  }

  /** The current head version id of `branch` (`GET /projects/{id}/head`). */
  async headOf(projectId: string, branch: string): Promise<string> {
    const resp = await this.transport.request<{ version: string }>("GET", `/projects/${seg(projectId)}/head`, {
      query: { branch },
    });
    return resp.version;
  }

  /** The operations between two versions, oldest first, as an opaque wire value (`GET /projects/{id}/changes`). */
  async getChanges(projectId: string, from: string, to: string): Promise<WireOperations> {
    const resp = await this.transport.request<{ operations: WireOperations }>(
      "GET",
      `/projects/${seg(projectId)}/changes`,
      { query: { from, to } },
    );
    return resp.operations ?? [];
  }

  /**
   * The head and the span from `base` to it, in one request (`GET /projects/{id}/update`).
   *
   * The composition an update actually wants. `headOf` + `getChanges` cost two round trips and were never two
   * questions: `getChanges` takes an explicit `to` because its other callers are history queries with arbitrary
   * intervals, so an update spent a request fetching the argument for the next one. Both remain, and are still the
   * right primitives for a liveness poll and for history.
   */
  async update(
    projectId: string,
    branch: string,
    base: string,
  ): Promise<{ version: string; operations: WireOperations; headDigest: string | null }> {
    const resp = await this.transport.request<{
      version: string;
      operations: WireOperations;
      headDigest?: string | null;
    }>("GET", `/projects/${seg(projectId)}/update`, { query: { branch, base } });
    // `headDigest` is the server's stored digest for the head it just named, or null where option B stored none.
    // It is the reason a drift check after update need not cost a round trip — and, on a head that is not a
    // snapshot, need not cost the server a full resolve. An older server omits the field, which reads as null:
    // "verify separately if you want to", which is exactly what was true before it existed.
    return { version: resp.version, operations: resp.operations ?? [], headDigest: resp.headDigest ?? null };
  }

  /**
   * Whether the server already holds a digest for a version (`?stored=true`) — without making it compute one.
   *
   * <p>`stateDigest` cannot answer this: it returns a stored digest where option B put one and otherwise resolves
   * the model and digests it, so "is a cheap answer available?" and "answer whatever it costs" are the same call.
   * Null here is **"none stored"**, an ordinary answer, not "could not check".
   */
  async storedDigest(projectId: string, version: string): Promise<string | null> {
    const resp = await this.transport.request<{ stateDigest: string | null }>(
      "GET",
      `/projects/${seg(projectId)}/stateDigest`,
      { query: { version, stored: "true" } },
    );
    return resp.stateDigest ?? null;
  }

  /**
   * Acquires the project's `sync` lock (`POST /projects/{id}/lock`), held under the authenticated session identity.
   * A lock held by someone else is rejected with a {@link import("./errors.js").LockUnavailableError}. Returns the
   * opaque token to pass to {@link releaseLock}.
   */
  async acquireLock(projectId: string, _owner?: string): Promise<WireLockToken> {
    const resp = await this.transport.request<{ token: WireLockToken }>("POST", `/projects/${seg(projectId)}/lock`, {
      body: {},
    });
    return resp.token;
  }

  /**
   * Extends a lock lease this caller still holds (`POST /projects/{id}/renewlock`).
   *
   * The lease exists for the holder that *dies*, and from outside a slow holder looks the same — so a long
   * critical section keeps saying it is alive rather than hoping the lease is generous enough. This matters more
   * here than in the Java client, not less: a browser syncs in a worker over links that are typically slower.
   *
   * Continues an existing tenure rather than starting a new one. The server matches on the token, so a lease that
   * has *already* lapsed is refused with a {@link import("./errors.js").LockUnavailableError} rather than being
   * handed back — in that window another client may have taken the project, committed, and released it, which
   * would leave this caller's base stale and its in-flight merge computed against a project it no longer owned.
   *
   * Returns `null` when the server does not support renewal, in which case the lease simply runs as it was
   * granted. That is the behaviour before renewal existed, so a caller treats `null` as "no renewal here" and
   * carries on — never as "the lease was lost".
   */
  async renewLock(projectId: string, token: WireLockToken): Promise<WireLockToken | null> {
    const resp = await this.transport.request<{ renewed?: boolean; token?: WireLockToken }>(
      "POST",
      `/projects/${seg(projectId)}/renewlock`,
      { body: { token } },
    );
    return resp.renewed === true && resp.token !== undefined ? resp.token : null;
  }

  /** Releases a previously acquired `sync` lock (`POST /projects/{id}/unlock`). */
  async releaseLock(projectId: string, token: WireLockToken): Promise<void> {
    await this.transport.request("POST", `/projects/${seg(projectId)}/unlock`, { body: { token } });
  }
}

/** URL-encodes one path segment (a project id may contain characters needing escaping). */
function seg(value: string): string {
  return encodeURIComponent(value);
}
