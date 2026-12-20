import {
  AttachmentService,
  DEFAULT_BRANCH,
  MemoryBlobCache,
  MemoryPendingLogStore,
  MemoryWorkspaceStore,
  WORKSPACE_HOST_MUTATING_METHODS,
  WorkspaceClient,
  WorkspaceHost,
  createWorkspaceHostEngine,
  loopback,
  serveEngine,
  workspaceFacade,
  type BlobCache,
  type MergeCoreBundle,
  type PendingLogStore,
  type WorkspaceFacade,
  type WorkspaceStore,
} from "@emf-vellum/client";
import type { EngineBundle } from "./engine.js";
import { MemoryMergeCoreBundle } from "./memory-engine.js";
import { MemoryVellumServer } from "./memory-server.js";
import type { TestProject } from "./model.js";

/** Tokens minted by default so far, across every workspace: see {@link TestWorkspaceOptions.newCommitToken}. */
let tokensMinted = 0;

export interface TestWorkspaceOptions {
  /** The project to open. Defaults to `"proj"`. */
  projectId?: string;
  /** The branch the workspace tracks. Defaults to {@link DEFAULT_BRANCH} — what a shared project lands on. */
  branch?: string;
  /** Seeds the server with this project state and checks it out. Mutually exclusive with an existing `server`. */
  initial?: TestProject;
  /** An existing server to attach to — pass one to give two workspaces the same backend. */
  server?: MemoryVellumServer;
  /** Reuse durable storage from an earlier workspace, to model a reload. See {@link TestWorkspace.reopen}. */
  storage?: TestWorkspaceStorage;
  /** Commit-log author. Defaults to `"testkit"`. */
  author?: string;
  /**
   * Mints idempotency tokens. Defaults to one deterministic counter shared by every workspace in the process, so a
   * failure message is reproducible **and** no two workspaces mint the same token. It was a counter per workspace,
   * each starting at `token-1`: a second workspace's first commit, or a reloaded workspace's next one, then carried
   * a token the server had already answered, was taken for a retry of that earlier commit, and was dropped while
   * reporting `COMMITTED`.
   */
  newCommitToken?: () => string;
  /**
   * The engine to run. Defaults to {@link MemoryMergeCoreBundle}; override it to drive the workspace with a
   * deliberately broken engine, which is how the testkit's own drift test proves the contract can fail.
   */
  bundle?: MergeCoreBundle;
  /**
   * The **real** merge engine (`loadEngineBundle` from `@emf-vellum/testkit/engine`), in place of the stand-in: the
   * workspace then merges with the same algebra the browser, the desktop and the server run — operation
   * normalization, delete-versus-reference reconciliation, lists, maps, feature maps, moves. A server this call
   * creates gets the same engine, so its head is computed the same way; an existing `server` must have been built
   * with one (`new MemoryVellumServer({ engine })`), or the two would apply the same commit differently.
   */
  engine?: EngineBundle;
  /** With `engine` and `initial`: the conformance schema the new project is governed by. See `MemoryVellumServer`. */
  schema?: unknown;
  /** With `engine`, for a server this call creates: `"refuse"` or `"record"` (the default). See `MemoryVellumServer`. */
  conformance?: "record" | "refuse";
}

/** The durable side of a workspace — what survives a reload, and so what {@link TestWorkspace.reopen} carries over. */
export interface TestWorkspaceStorage {
  store: WorkspaceStore;
  pendingLog: PendingLogStore;
  /**
   * The attachment content cache. It belongs to the durable side because a `File` node in the pending log outlives a
   * reload while its bytes exist nowhere else yet — losing the cache here would model a browser that silently
   * corrupts unsynced attachments, and would let a broken app pass.
   */
  blobCache: BlobCache;
}

export interface TestWorkspace {
  /** The real {@link WorkspaceFacade} — the same class an app holds, over the same host and RPC protocol. */
  facade: WorkspaceFacade;
  /**
   * A real {@link AttachmentService} over this workspace and the server's blob store, sharing the durable
   * {@link TestWorkspaceStorage.blobCache} — so an attachment survives {@link reopen} exactly as it would a reload.
   */
  files: AttachmentService;
  /** The in-memory server behind it: seed state, commit as another user, assert on what arrived. */
  server: MemoryVellumServer;
  /** The project this workspace is open on. */
  projectId: string;
  /** The durable storage, for handing to {@link reopen}. */
  storage: TestWorkspaceStorage;
  /**
   * Models a reload: builds a **fresh** host, RPC channel and facade over the *same* durable storage and server, then
   * checks out — which recovers rather than re-fetches. This is the only way to test that uncommitted work survives,
   * and it is the scenario hand-rolled fakes cannot reach at all, because they keep their state in the fake.
   */
  reopen(): Promise<TestWorkspace>;
  /** Releases the RPC channel. Optional — nothing here holds a timer or a handle. */
  dispose(): void;
}

/**
 * Opens a workspace for a test: a real {@link WorkspaceFacade}, over the real `WorkspaceHost`, over the real
 * in-memory `WorkspaceStore` and `PendingLogStore`, over the real worker RPC protocol — with a `loopback` channel
 * instead of a `Worker`, {@link MemoryMergeCoreBundle} instead of the transpiled engine, and
 * {@link MemoryVellumServer} instead of a server.
 *
 * The substitution points are deliberately the two that a unit test cannot have: the J2CL bundle (which needs a Maven
 * build and a classic worker) and the network. **Everything between them is production code**, so the pending log,
 * the snapshot, the write lock, the commit token and the `checkout`-recover path all behave as they will in the
 * browser — and there is no second implementation of the verbs to drift out of step with the first.
 *
 * ```ts
 * const ws = await openTestWorkspace({ initial: project({ book: { title: "orig" } }) });
 * await ws.facade.edit([edit(await ws.facade.project(), "book", "title", "edited")]);
 * await ws.facade.commitWithRebase("my edit");
 * expect(attribute(ws.server.state("proj"), "book", "title")).toBe("edited");
 * ```
 */
export async function openTestWorkspace(options: TestWorkspaceOptions = {}): Promise<TestWorkspace> {
  const projectId = options.projectId ?? "proj";
  const branch = options.branch ?? DEFAULT_BRANCH;
  if (options.engine && options.bundle) {
    throw new Error("pass `engine` (the real engine) or `bundle` (a custom one), not both");
  }
  if (options.engine && options.server && !options.server.hasEngine) {
    throw new Error(
      "this workspace runs the real engine and its server does not: they would apply the same commit differently. " +
        "Build the server with the same engine — new MemoryVellumServer({ engine }).",
    );
  }
  if (options.schema !== undefined && !options.engine) {
    throw new Error("a conformance `schema` needs the real `engine` to judge commits against it");
  }
  const server = options.server
    ?? new MemoryVellumServer(options.engine ? { engine: options.engine, conformance: options.conformance ?? "record" } : {});
  if (options.initial && !server.has(projectId)) {
    server.seedProject(projectId, options.initial, options.schema !== undefined ? { schema: options.schema } : {});
  }
  if (!server.has(projectId)) {
    throw new Error(`no project ${projectId} on the server — pass \`initial\`, or seed it before opening`);
  }
  const storage: TestWorkspaceStorage = options.storage ?? {
    store: new MemoryWorkspaceStore(),
    pendingLog: new MemoryPendingLogStore(),
    blobCache: new MemoryBlobCache(),
  };

  const built = build(projectId, branch, server, storage, options);
  await built.facade.checkout(); // materializes from the server, or recovers durable state when `storage` was reused
  return built;

  function build(
    id: string,
    onBranch: string,
    backend: MemoryVellumServer,
    durable: TestWorkspaceStorage,
    opts: TestWorkspaceOptions,
  ): TestWorkspace {
    const host = new WorkspaceHost({
      bundle: opts.engine ?? opts.bundle ?? new MemoryMergeCoreBundle(),
      store: durable.store,
      pendingLog: durable.pendingLog,
      endpoint: backend,
      projectId: id,
      branch: onBranch,
      author: opts.author ?? "testkit",
      newCommitToken: opts.newCommitToken ?? (() => `token-${++tokensMinted}`),
    });
    const [main, worker] = loopback();
    serveEngine(worker, createWorkspaceHostEngine(host), {
      mutatingMethods: WORKSPACE_HOST_MUTATING_METHODS,
      workspaceId: id,
    });
    const client = new WorkspaceClient(main);
    const facade = workspaceFacade(client);
    return {
      facade,
      files: new AttachmentService(facade, backend.blobs, { cache: durable.blobCache }),
      server: backend,
      projectId: id,
      storage: durable,
      reopen: () => openTestWorkspace({ ...opts, projectId: id, branch: onBranch, server: backend, storage: durable }),
      dispose: () => client.dispose(),
    };
  }
}
