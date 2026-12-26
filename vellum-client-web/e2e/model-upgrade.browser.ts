import { connectMergeCoreWorker, workspaceFacade, ConflictError, VellumTransport, RepositoryEndpoint, HistoryGateway, type WorkspaceFacade } from "../dist/index.js";

/**
 * The browser side of `run-model-upgrade.mjs`: two workspaces, each the transpiled engine in a real Web Worker over
 * OPFS and IndexedDB, on two projects of one live server. The runner upgrades both projects between {@link before} and
 * {@link after}; one workspace has an uncommitted edit by then and the other has none.
 */

const OLD = "http://example.org/library/1.0.0";
const book = (feature: string, v: string) => ({
  elements: [{ id: "book", type: "Book", attributes: { [feature]: { k: "s", v } }, references: {}, maps: {}, featureMaps: {}, multiAttributes: {} }],
});
const set = (feature: string, from: string, to: string) => ({
  op: "attribute", element: "book", feature, oldValue: { k: "s", v: from }, newValue: { k: "s", v: to },
});

interface Cfg {
  serverUrl: string;
  workerUrl: string;
  bundleScripts: string[];
  clean: string;
  edited: string;
}

const held = async (ws: WorkspaceFacade) => ({
  book: (await ws.project<{ elements: Array<{ attributes: unknown }> }>()).elements[0]!.attributes,
  base: await ws.baseVersion(),
  pending: await ws.pending(),
});

let sessionId = "";
let endpoint: RepositoryEndpoint;
let history: HistoryGateway;
const open: Record<string, { worker: Worker; ws: WorkspaceFacade }> = {};

async function start(cfg: Cfg, projectId: string): Promise<WorkspaceFacade> {
  const worker = new Worker(cfg.workerUrl);
  const ws = workspaceFacade(
    await connectMergeCoreWorker(worker, { bundleScripts: cfg.bundleScripts, projectId, baseUrl: cfg.serverUrl, sessionId, branch: "trunk" }),
  );
  await ws.checkout();
  open[projectId] = { worker, ws };
  return ws;
}

/** What a promise was refused with, as plain data the runner can read. */
const refusal = (p: Promise<unknown>) =>
  p.then(
    () => null,
    (e: unknown) => ({ reason: e instanceof ConflictError ? e.reason : undefined, message: String((e as Error).message) }),
  );

async function before(cfg: Cfg) {
  const login = await fetch(cfg.serverUrl + "/login", {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ username: "e2e", password: "e2epass" }),
  });
  ({ sessionId } = (await login.json()) as { sessionId: string });
  const transport = new VellumTransport({ baseUrl: cfg.serverUrl });
  transport.setSession(sessionId);
  endpoint = new RepositoryEndpoint(transport);
  history = new HistoryGateway(transport);
  for (const id of [cfg.clean, cfg.edited]) {
    await endpoint.share(id, book("title", "EMF"), { author: "e2e", timestamp: null, message: "init" }, { metamodel: OLD });
  }
  const clean = await start(cfg, cfg.clean);
  const edited = await start(cfg, cfg.edited);
  await edited.edit([set("title", "EMF", "mine")]);
  return { clean: await held(clean), edited: await held(edited) };
}

async function after(cfg: Cfg) {
  // Someone else commits in the new model first, so the head is past the upgrade and not the upgrade itself.
  const head = await endpoint.checkout(cfg.clean, "trunk");
  const theirs = await endpoint.commit(
    cfg.clean, "trunk", head.version,
    { operations: [set("name", "EMF", "theirs")], logMessage: { author: "e2e", timestamp: null, message: "theirs" } },
    { author: "e2e", timestamp: null, message: "theirs" },
  );

  // The clean workspace: a preview changes nothing, the update reloads, and the next one is ordinary.
  const ws = open[cfg.clean]!.ws;
  const preview = await ws.previewUpdate();
  const afterPreview = await held(ws);
  const update = await ws.update("AbortOnHardConflict", { withChanges: true });
  const reloaded = await held(ws);
  const again = await ws.update();
  // A page reload: a new worker over the same stored files finds the upgraded project without asking for it again.
  open[cfg.clean]!.worker.terminate();
  const restarted = await start(cfg, cfg.clean);
  const reopened = await held(restarted);
  await restarted.edit([set("name", "theirs", "after")]);
  const commit = await restarted.commit("after the upgrade");
  const server = await endpoint.checkout(cfg.clean, "trunk");

  // The history says which metamodel each version is in, and the first one still reads as it was written.
  const rows = await history.history(cfg.clean);
  const first = await endpoint.checkoutVersion(cfg.clean, rows[0]!.id);
  const versions = {
    metamodels: rows.map((row) => row.metamodel ?? null),
    stored: rows.map((row) => [row.operations, row.hasSnapshot]),
    first: (first.project as { elements: Array<{ attributes: unknown }> }).elements[0]!.attributes,
  };

  // The one with an edit: refused, from every path, and as it was; giving the edit up lets it reload.
  const mine = open[cfg.edited]!.ws;
  const refusals = [await refusal(mine.update()), await refusal(mine.previewUpdate()), await refusal(mine.commitWithRebase("push"))];
  const kept = await held(mine);
  open[cfg.edited]!.worker.terminate();
  const mineAgain = await start(cfg, cfg.edited);
  const keptAfterRestart = await held(mineAgain);
  await mineAgain.revert();
  const gaveUp = await mineAgain.update();
  const editedReloaded = await held(mineAgain);

  return {
    theirs: theirs.version, preview, afterPreview, update, reloaded, again, reopened, commit,
    server: { version: server.version, book: (server.project as { elements: Array<{ attributes: unknown }> }).elements[0]!.attributes },
    versions, refusals, kept, keptAfterRestart, gaveUp, editedReloaded,
  };
}

(window as unknown as { modelUpgrade: unknown }).modelUpgrade = { before, after };
