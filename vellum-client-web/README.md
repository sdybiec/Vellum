# @emf-vellum/client

The framework-neutral **browser client** for the Vellum model repository — the *online-mostly* baseline delivered in
**phase 1** of [ADR 0015](../docs/adr/0015-vellum-in-the-browser-offline-first-spas.md). It lets a pure browser SPA
drive the full online flow (`open → login → gateways / realtime`) over the server's dependency-free JSON contract,
with **no EMF, no Eclipse, no Java** on the wire — just typed HTTP.

It mirrors the shape of the headless Java `WorkspaceSdk`, so the mental model transfers between the two clients, and it
is typed against the same wire contract the conformance TCK pins for the Java `RepositoryHttpClient`. For the full API
surface and the `WorkspaceSdk`→browser mapping, see the [Web SDK reference](../docs/vellum-web-sdk-reference.md). Offline-first (a
local operation log, merge, and outbox) is layered on in a later phase; this surface is designed to absorb that without
a breaking change.

## Install

Not yet on a registry: no Vellum JavaScript package is published, and a release ships the Java artifacts
only. Build it from a checkout of this repository and depend on it by path, as the example apps do:

```bash
# in the Vellum checkout
npm --prefix vellum-client-web ci && npm --prefix vellum-client-web run build
```

Then add it to your app's `package.json`:

```json
"dependencies": {
    "@emf-vellum/client": "file:<checkout>/vellum-client-web"
}
```

Requires a host with `fetch` (every modern browser; Node ≥ 18). The realtime channels use the browser's `EventSource`
and `WebSocket`, both injectable for tests or non-browser hosts.

## Usage

```ts
import { VellumClient } from "@emf-vellum/client";

const vellum = VellumClient.open("https://vellum.example");
await vellum.login("alice", "s3cret");

// Repository catalog + per-project metadata
const ids = await vellum.projects.listProjects();
const details = await vellum.projects.details(ids[0]); // head + branches + contentType + metamodel

// The schema itself, not just its id
const ecore = await vellum.metamodels.contentOf(ids[0]);           // Uint8Array | null
const available = await vellum.metamodels.catalog();               // nsURIs in the server-wide catalog

// Version history (oldest-first, ending at the head — the server's order)
const history = await vellum.history.history(ids[0]);

// ACL (requires ADMIN on the project)
await vellum.acl.grant(ids[0], "bob", "WRITER");
const grants = await vellum.acl.grants(ids[0]);

// Realtime: a short-lived stream ticket authenticates the browser stream,
// so the durable session id never appears in a URL.
const events = await vellum.realtime.openVersionEvents(ids[0]); // EventSource (SSE)
const presence = await vellum.realtime.openPresence(ids[0]);    // WebSocket
```

### Errors

Every rejection is a typed [`VellumError`](./src/errors.ts) subclass, so callers branch on the failure kind instead of
parsing strings:

| Status  | Error               | Meaning                                              |
| ------- | ------------------- | ---------------------------------------------------- |
| 401     | `AuthError`         | No / invalid / expired session — re-`login`.         |
| 403     | `ForbiddenError`    | Session valid, permission missing.                   |
| 404     | `NotFoundError`     | Project / version does not exist.                    |
| 409     | `ConflictError`     | Optimistic conflict (stale base) — update and retry. |
| 402     | `QuotaError`        | Quota exhausted (`.scope` names the budget).         |
| 429/503 | `UnavailableError`  | Rate-limited / draining (`.retryAfterSeconds`).      |
| 0       | `NetworkError`      | No HTTP response — offline, TLS, or a CORS block.    |

```ts
import { ConflictError } from "@emf-vellum/client";

try {
  await vellum.projects.deleteProject(id, id); // typed confirmation guards a mis-click
} catch (err) {
  if (err instanceof ConflictError) { /* refresh and retry */ }
  else throw err;
}
```

## Realtime consumption — auto-update + presence

Phase 1's `Realtime` opens the ticketed SSE and presence WebSocket; phase 3 (ADR 0015) adds the **consumption** layer on
top: a reconnecting version-event stream that drives auto-update, and a presence session with an "also here" registry.

```ts
import { VersionEventStream, PresenceSession } from "@emf-vellum/client";

// Auto-update: a remote commit → a VersionEvent → the engine runs an update.
const events = VersionEventStream.open(vellum.realtime, "my-project", {
  onEvent: (e) => engine.update(e.projectId, e.branch), // e = { projectId, branch, version }
});

// Presence: track who else is editing, for the "also here" decoration.
const presence = PresenceSession.open(vellum.realtime, "my-project", {
  onPeers: (peers) => render(peers), // peers = [{ user, node, since }] — a full snapshot on every change
});
presence.announce("structure-node-id"); // re-sent automatically after a reconnect
```

Both **rewrite reconnect/backoff for the browser**, and there's a real wrinkle: a Vellum stream ticket is
*single-use*, so the platform's native `EventSource`/`WebSocket` auto-reconnect can't be used (it would replay a spent
ticket and 401). Each consumer manages its own loop instead — on a drop it mints a **fresh ticket** and reconnects with
capped exponential backoff (immediate first retry, 500 ms→30 s, then gives up), matching the desktop client's schedule.
Presence is advisory: a send while disconnected is dropped, and the local position is **re-announced** on reconnect so
the peer view is restored. The timer and clock are injectable, so the reconnect behavior is unit-tested without real
time.

## Realtime tickets

A browser `EventSource` / `WebSocket` cannot set the `X-Session-Id` header, so the realtime channels authenticate with a
**short-lived, single-use stream ticket** minted over the authenticated JSON API (`POST /stream-tickets`, ADR 0015
phases 0.2–0.4). Each `open*` call mints a fresh ticket and connects with `?ticket=…`, keeping the durable session id
out of URLs and logs. This is transparent — you call `openVersionEvents` / `openPresence` and the ticket dance happens
underneath.

## Service-worker read cache (`installReadCache`)

A **network-first** service-worker cache over the safe, idempotent `GET` reads (catalog,
`head`/`branches`/`contentType`/`metamodel`, `history`, `checkout`/`checkoutVersion`, `changes`, project-scoped `acl`),
so the SPA keeps rendering the last-known catalog/history/metadata across a network blip or an offline reload. Fresh
always wins — each matched request hits the network first and a successful response is both returned and cached; only a
genuine network failure serves the cached copy. Mutations, auth, the SSE version-event stream, and the presence socket
are never intercepted.

```ts
// sw.js (the worker script)
import { installReadCache } from "@emf-vellum/client";
installReadCache(self);

// in the app
import { registerReadCache, clearReadCache } from "@emf-vellum/client";
await registerReadCache("/sw.js"); // null (no-op) where service workers are unavailable
// …drop it on logout:
await clearReadCache();
```

An unbundled worker served as a static file can't `import` a bare specifier; it inlines the same network-first strategy
over the exported `READ_ENDPOINT_PATTERNS` allowlist. The predicate (`isCacheableReadRequest`), the strategy
(`readCacheRespond`), and the install wiring are exported and injectable, so they unit-test in Node against fakes.

## Server requirements

The server must have the phase-0 browser-readiness wiring enabled:

- **CORS** with the SPA's origin on the allowlist (`vellum.allowed.origins`) — credential-free, so the browser sends no
  cookies and the session travels in the `X-Session-Id` header.
- **Stream tickets** (`POST /stream-tickets`) and ticket-authenticated SSE / presence endpoints.

See ADR 0015 phase 0 for the server-side details.

## Offline durability (`PendingLogStore`)

The browser realization of the engine's durable pending-op log (ADR 0015 phase 2). The offline-first engine records
each uncommitted operation to a crash-recoverable log so work survives a reload; on the desktop that log is a file, in
the browser it is a `PendingLogStore`:

```ts
import { OpfsPendingLogStore } from "@emf-vellum/client";

// In a Web Worker only — synchronous access handles are unavailable on the main thread.
const log = await OpfsPendingLogStore.open("my-project");
log.append(serializedOperationBytes); // durable before it returns (per-record fsync)
const records = log.readAll();         // replay on reload; a torn trailing record is dropped
log.writeHeader({ projectId: "my-project", baseVersion: "v3", commitToken: null });
log.replace(rebasedRecords, { projectId: "my-project", baseVersion: "v4", commitToken: null }); // all or nothing
```

The store is deliberately **synchronous** — `append` makes a record durable before returning — because that is the
seam the Java engine defines. The only web primitive that honors it is an **OPFS synchronous access handle**
(`FileSystemSyncAccessHandle`), the browser's `FileChannel` equivalent, which exists **only inside a Web Worker**. That
is why the engine runs in a worker. IndexedDB is asynchronous-only and cannot back a synchronous append-log, so it is
reserved for the coarser, async workspace snapshot/registry store, not this log.

- `OpfsPendingLogStore` — the real store; `open(name)` is async (opening the handle), every operation after is sync.
- `MemoryPendingLogStore` — no persistence; used in tests and as a fallback where OPFS is unavailable.
- Records use the same framing as the desktop `DurablePendingLog`, byte for byte: `[-3][len][crc32][body]`, the
  checksum over the length and the body. Recovery reads the longest valid prefix — the first record that is torn
  (short) or corrupt (the right length, the wrong contents, as a filesystem that commits a size before its data
  leaves it) ends the log, and nothing after it is replayed, since a later operation can depend on an earlier one.
  Records written before 1.0.0, a bare `[len][body]`, are still read. Record bytes are opaque here — the transpiled
  engine serializes each operation (via `WireCodec`) and hands the bytes across the seam.
- **`replace(records, header)` is the one way to reshape the log**, and it is all or nothing: after a power loss at any
  instant the store reads back either what it held before or exactly the new records under the new header. A merge,
  a revert and a commit each go through it, because done as `clear` + `append` + `writeHeader` the log is durably
  empty for a moment — and an offline user's edits exist nowhere else — and a rebased batch can be left under the base
  it was rebased away from. `OpfsPendingLogStore` does it with two slot files, `log.0` and `log.1`. Each slot opens
  with a checksummed preamble holding a generation number, the header and the batch's length, and a replacement
  writes and fsyncs the slot that is not current. A workspace written before 1.0.0 (`pending.log` + `header`) is
  migrated on its first open. A custom `PendingLogStore` has to provide the same guarantee: it is a required method.
- `WorkspaceHost` adds the base snapshot, which lives in IndexedDB, by staging it under its version before the
  `replace` and promoting it after. A reboot promotes a staged snapshot only when the log names its version. So the
  snapshot, the log and the base version move together, though no single write covers both stores.

## Merge parity gate (`runMergeParity`)

Phase 2's exit criterion: the browser engine must reproduce the server-validated Java merge **byte-for-byte** (ADR 0015).
The golden corpus under [`parity/merge/`](./parity/merge) is generated by the real Java `Merger` and serialized with the
same `WireCodec` the engine uses — each fixture is a merge scenario (base project, local ops, incoming ops, policy) plus
the exact merged result. Two generators contribute to the directory independently: `repository-core`'s
`MergeParityFixturesTest` (a hand-authored base set) and `repository-integration-tests`' `HarvestParityFixturesTest`, which
reuses the **EMFStore harvest** scenario catalog (`HarvestSupport`'s TestElement topology — attributes, a 1:1
reference, a 1:N reference, containment) for the harder cases. `runMergeParity` replays every fixture in the directory
against an engine under test:

```ts
import { runMergeParity, assertParity, type MergeEngineUnderTest } from "@emf-vellum/client";

// engine is the J2CL-transpiled VellumEngine's merge, adapted to the MergeEngineUnderTest interface (phase 2.6)
const results = await runMergeParity(engine, fixtures);
assertParity(results); // throws, naming the fixtures + fields, on any disagreement
```

Because the transpiled engine runs the *same* merge and `WireCodec` the fixtures were produced with, agreement is exact
— that is the property that makes transpilation (over a hand-written port) worth its cost. The harness is real and
tested today (a golden fake passes; a corrupting fake is caught, per field); wiring the transpiled engine in is the
final step. The Java generator keeps the corpus honest, on **every build**: `MergeParityFixturesTest` fails if the merger's
output drifts from the committed bytes, and `-Dvellum.parity.write=true` regenerates them. That guard used to be
manual-only and nobody was running it — the class was named `MergeParityFixtures`, which Surefire's includes do
not match, so it was compiled and never executed. Since the JS runners below check the transpiled engine
*against these goldens*, a stale corpus would have left every one of them passing while proving nothing about
the Java engine they are supposed to agree with. `EveryTestClassIsRunTest` now fails the build on any test class
Surefire cannot see.

## Engine runtime — Web Worker + Web Locks (sketch)

The offline engine (the J2CL-transpiled Java client, [`vellum-engine-web`](../vellum-engine-web)) runs in a **Web
Worker**, and the main thread drives it over a small Promise-based RPC. Mutating operations run under a **Web Lock**
named for the workspace, so two tabs cannot write the same workspace concurrently and corrupt it (ADR 0015 phase 2).

```ts
// --- worker.ts (inside the Worker) ---
import { serveEngine, endpointFromWorker } from "@emf-vellum/client";
// const engine = makeEngineHost(VellumEngine.create(pendingLogStore, workspaceStore, endpoint)); // phase 2.6
serveEngine(endpointFromWorker(self as unknown as Worker), engine, {
  workspaceId: "my-workspace",
  mutatingMethods: ["checkout", "share", "commit", "update", "deleteProject"], // these take the write lock
});

// --- main thread ---
import { WorkspaceClient, endpointFromWorker } from "@emf-vellum/client";
const client = new WorkspaceClient(endpointFromWorker(new Worker("./worker.js", { type: "module" })));
await client.login("alice", "s3cret");
const receipt = await client.commit("my-project", "main", head); // serialized across tabs by the Web Lock
```

- **`WorkspaceClient`** (main thread) — turns each `call(method, ...args)` into a correlated request and resolves the
  returned promise when the worker replies; a worker-side error is rethrown as a real `Error` with its original name.
- **`serveEngine`** (worker) — the message loop: dispatches to the `EngineHost` method table, wrapping a mutating call
  in `withWorkspaceWriteLock` (read-only calls run directly), and posts the result or a serialized error back.
- **`withWorkspaceWriteLock` / `workspaceWriteLockName`** — one exclusive writer per workspace via `navigator.locks`;
  falls back to running directly where Web Locks is unavailable.

This is the **runtime sketch**: the RPC, the lock orchestration, and the worker host are real and tested (via an
in-memory `loopback` channel); the `EngineHost` is the injected `WorkspaceSdk`-shaped surface the transpiled
`VellumEngine` will implement, and the async storage/network stores are driven inside the host, around the synchronous
engine. Typed client verbs beyond the illustrative `login` / `commit` land with the engine surface.

## Sync endpoint (`RepositoryEndpoint`)

The five server operations the offline engine's synchronization loop drives — optimistic commit, head lookup, change
fetch, and `sync` locking — over the same JSON/HTTP contract as the desktop `RepositoryHttpClient` (ADR 0015 phase 2).
Exposed on the client as `client.endpoint`:

```ts
import { ConflictError } from "@emf-vellum/client";

const head = await vellum.endpoint.headOf("my-project", "main");
try {
  const receipt = await vellum.endpoint.commit(
    "my-project", "main", head,
    changePackageWire, // WireCodec output — opaque to the client
    logWire,
    { idempotencyKey: durableCommitToken }, // a retry with the same token de-dupes server-side
  );
  // receipt: { version, branch, sequence }
} catch (err) {
  if (err instanceof ConflictError) { /* stale base — fetch head, rebase, retry */ }
}

const ops = await vellum.endpoint.getChanges("my-project", fromVersion, toVersion); // opaque wire ops
const lock = await vellum.endpoint.acquireLock("my-project");
await vellum.endpoint.releaseLock("my-project", lock);
```

The operation-bearing payloads (change package, log, returned operations, lock token) are **opaque wire values** the
transpiled engine produces and consumes via `WireCodec`; this client forwards them and handles only the HTTP mechanics.

`commit` has two wire encodings, chosen by size: the buffered single-JSON-body path (`POST /commit`), and an **NDJSON
streaming path** (`POST /commit-stream`) it auto-selects at or above `DEFAULT_STREAM_THRESHOLD` (1024) operations — a
header line then one operation per line, `Content-Type: application/x-ndjson`, byte-identical to the desktop
`RepositoryHttpClient`'s stream — so the server parses a large change package incrementally under its op cap. Tune it
with `options.streamThreshold`, force it with `options.forceStream`, or call `endpoint.commitStream(...)` directly.
Reading has the same two encodings. `checkout` / `checkoutVersion` return the snapshot as one JSON document;
`checkoutStream` / `checkoutVersionStream` read `GET /checkout-stream` and `GET /checkoutVersion-stream` as NDJSON — a
`{version, branch}` header line, then one encoded element per line — and reassemble the identical `CheckoutResult`
without ever holding the body as a single string. Unlike `commit` there is no auto-routing, because a client cannot
know how large the answer is before it asks: an app that opens arbitrarily large projects should call the streaming
form outright.

Sync failures map to typed errors: `ConflictError` (409, stale base), `LockUnavailableError` (423, lock held),
`ValidationError` (422, invalid model), `PayloadTooLargeError` (413).

**`validate` asks the server whether a commit would be accepted, without committing** (ADR 0019 slice 6) — the one
thing that makes a refusing posture tolerable for a writer that has been offline, because a session's work is
checked before it is pushed rather than after:

```ts
const verdict = await vellum.endpoint.validate("my-project", "main", head, changePackageWire);
if (!wouldBeAccepted(verdict)) { /* the server WOULD refuse this */ }
if (wouldBeFlagged(verdict)) { /* it would land, and be recorded against you */ }
```

Three fields, because they are three facts: `governed` (is anything checking this writer at all), `enforced`
(would a violation *refuse* it), and `violations`. `governed: false` means nothing would check it, so an empty
verdict there is not the same statement as an empty one from a governed project. It needs WRITE, it writes nothing
server-side, and it answers for the base you name — a head that moves afterwards can still change the outcome.

## Metamodels (`MetamodelGateway`)

The schema surface (ADR 0008), on `client.metamodels`. Two endpoints with different scope: `contentOf` / `upload`
read and write **this project's** `.ecore` bytes (`/projects/{id}/metamodelContent`; reading needs READ, writing
needs ADMINISTER), while `catalog` / `catalogEntry` / `publish` work against the **server-wide** catalog keyed by
nsURI (`/metamodels`; only a session is required, because a metamodel is a shared schema rather than a project's
property).

Content is `Uint8Array` in both directions. The wire carries it base64-encoded inside JSON — the same way
`exportHistory` does, since it rides the ordinary request path rather than a binary one — and that encoding stops at
the gateway: an `.ecore` is arbitrary bytes, and a caller that had to know about base64 is a caller that can get it
wrong. The catalog is content-addressed by plain SHA-256, so `publish`'s hash equals `sha256Hex(ecore)` computed in
the browser.

## Metamodel conformance (`ConformanceGateway`, `ConformanceValidator`)

Check an edit against the project's metamodel **locally**, with no round trip (ADR 0019 slice 6), on
`client.conformance`:

```ts
const validator = await conformanceValidatorFor(client.conformance, engine, "library");
if (validator === null) {
  // The server cannot describe what it checks -- ask it instead (see `validate` on the sync endpoint above).
} else {
  for (const [elementId, problems] of await validator.byElement(projectJson)) {
    decorate(elementId, problems);
  }
}
```

`schemaOf` fetches the metamodel as **data** (`/projects/{id}/conformanceSchema`, READ) — not the `.ecore` bytes
`MetamodelGateway.contentOf` serves. The two are different on purpose: parsing Ecore means EMF and EMF does not
transpile, so the server projects the schema once and both sides run the *same* `SchemaModelValidator` over it.
This is deliberately not a validator written in TypeScript — a second reading of the rules diverges, and a
client-side validator that disagrees with the server either blocks a legal write or passes one the server refuses.
`validateJson` on the engine bundle is the transpiled entry point, and
`vellum-engine-mergecore/parity/run-parity-conformance.mjs` holds it to the JVM's verdicts in CI.

**`schemaOf` returning `null` does not mean "unconstrained".** A project's validator may be a predicate with no
data form, so `null` means "this server cannot tell you the rules" — and `conformanceValidatorFor` answers `null`
rather than building a validator that would report every project clean. Use `endpoint.validate` then.

A verdict here answers "is what I am holding conformant?" It does not answer "would my commit be accepted?", which
also depends on the project's posture, on which validator the server runs, and on a head that may have moved —
`endpoint.validate` is that question. And it checks only what the projection expresses: whole-state invariants,
`EValidator`s and OCL are not in it, the same limits the server's own Ecore validator states.

## Workspace storage (`WorkspaceStore`)

The browser realization of the engine's `WorkspaceStore` seam (ADR 0015 phase 2): durable storage for the workspace
registry (servers, checked-out project handles, tokenless sessions) and each project's materialized base-state
snapshot. Unlike the pending log, this is **asynchronous** — registry and snapshot I/O happen at coarse checkpoints
(app load, checkout, share, remove), not per-operation — so it maps to **IndexedDB**:

```ts
import { IndexedDbWorkspaceStore } from "@emf-vellum/client";

const store = await IndexedDbWorkspaceStore.open("my-workspace");
await store.saveRegistry(serializedWorkspaceBytes);      // servers + handles + tokenless sessions
const slot = store.projectSlot("my-project");            // opaque per-project key
await store.writeSnapshot(slot, serializedProjectBytes); // materialized base state
const snapshot = await store.readSnapshot(slot);         // null if never checked out
```

- `IndexedDbWorkspaceStore` — the real store (works on the main thread or in a Worker); `MemoryWorkspaceStore` is the
  in-memory test/fallback impl. Both satisfy one shared contract.
- Blobs are opaque `Uint8Array`s — the transpiled engine owns the `Workspace`/`Project` serialization; the store only
  persists and returns bytes, storing detached copies.
- Why IndexedDB, not OPFS: this layer's I/O is coarse and async-friendly, and IndexedDB is structured, transactional,
  and generous on quota. The synchronous per-operation pending log takes OPFS instead (see above).

## Development

```bash
npm install
npm run typecheck   # tsc -p tsconfig.check.json — src *and* test (vitest does not typecheck)
npm test            # vitest run
npm run build       # emit dist/ (ESM + .d.ts)
```

The tests are the JS translation of the conformance TCK's gateway contracts (the phase-1 exit criterion): they drive
each gateway and the transport error mapping against a scripted `fetch`, and the realtime ticket flow against injected
`EventSource` / `WebSocket` factories — no live server needed.
