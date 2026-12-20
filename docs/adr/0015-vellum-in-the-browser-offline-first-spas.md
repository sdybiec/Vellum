# ADR 0015 — Vellum in the browser: an offline-first client tier for single-page apps

- **Status:** **Accepted — implemented, phases 0–5.** (The detail, phase by phase: phases 0–1, every
  framework-independent piece of phases 3–4, and the phase-5
  desktop sidecar host + native-packaging recipe; **phase 2's offline-first client loop is complete and verified end to
  end** — the merge/sync core transpiles and links, its **merge-algebra parity gate runs green through every runtime
  layer**, and a **real-browser + live-server exercise** drives the whole loop in Chromium over real OPFS +
  IndexedDB, **sharing + checking out** from a live Vellum server (creating a project, then materializing its state),
  committing to it (buffered **and** a forced NDJSON `commit-stream` the server accepts), and recovering across a worker
  restart; phase 5's native-packaging
  recipe is **built and run** — `electron-builder` produces a Linux **AppImage + `.deb`** bundling a trimmed `jlink`
  JRE + the `vellum-server` dist + the SPA, and the bundled JRE launches the real server from the packaged layout — and
  the **signed macOS/Windows builds are wired** as a per-OS CI workflow with signing/notarization driven by secrets, so
  the only thing left is supplying the code-signing certificates — see Phase progress.) This line deliberately
  quotes no check counts. The harnesses print their own, and the figures in *Phase progress* are dated to the phase
  that produced them — this line once said 19/19 and 12/12 in the present tense, after the gates had grown to 32/32
  and 19/19.
- **Date:** 2026-08-24
- **Deciders:** Vellum maintainers
- **Related:** [ADR 0004](0004-offline-client-kit.md) (the SWT-free, EMF-free `repository-clientkit`),
  [ADR 0006](0006-offline-first-client-architecture.md) (the offline-first runtime a browser must reproduce),
  [ADR 0009](0009-non-emf-mapper-targets-and-the-live-edit-crdt-boundary.md) and
  [ADR 0012](0012-emfjson-shape-and-rubric-json-metamodel.md) (the EMF-free JSON-LD / Rubric model family the web rides),
  [ADR 0011](0011-headless-vellum-sdk.md) (the headless `WorkspaceSdk` façade a web SDK mirrors),
  [ADR 0014](0014-metamodel-neutral-model-content-type.md) (the metamodel-neutral content-type that keeps the server
  agnostic about the browser's models).

---

## Context

Vellum ships two consumers today — the Eclipse RCP **Vellum Workbench** and the headless CLI — both in Java. We want
developers to build **offline-first single-page applications** (JS/TS in the browser) on Vellum: connect, share,
checkout, edit, commit, update, detect/resolve conflicts, and react to live events, with **local reads and writes that
work with no network** and reconcile on reconnect — the same value proposition ADR 0006 gives the desktop.

The client tier was, largely by prior design, already shaped for this (verified against the code):

- **`repository-clientkit` is dependency-light and portable.** Its only runtime dependency is `repository-client`; it
  uses **no reflection and no third-party libraries**, only `java.time` and collections. Its filesystem and threading
  use is quarantined in three areas a browser does not port verbatim — `server/*` (local-server launch, N/A remotely),
  `net/*` (connectivity/truststore, native in a browser), and `realtime/*` (background pollers, replaced by browser
  `EventSource`/`WebSocket`).
- **Persistence is already a seam.** `WorkspaceView` delegates to a `WorkspaceLocator` over the
  **`WorkspaceStore` SPI**; `FilesystemWorkspaceStore` is merely the default. A browser supplies an IndexedDB/OPFS
  implementation and constructs `new WorkspaceLocator(store)`.
- **Transport is already a seam.** The sync layer talks to the neutral **`RepositoryEndpoint`** interface (5 methods);
  `RepositoryHttpClient` is one implementation over `java.net.http`, and `RemoteEndpointProvider` already lets a second
  protocol (Hessian) plug in. The wire format is Vellum's own **dependency-free JSON** (`transport/Json.java`), a small,
  well-defined contract rather than Java serialization.
- **An EMF-free model layer exists.** `repository-clientkit-jsonld` (`JsonLdDocument`, the Rubric family) has **zero
  EMF/Ecore and zero third-party** imports — `java.util`/regex/charset only. This is the natural browser model
  representation; ADR 0014's content-type lets the server carry it agnostically.
- **A parity harness exists.** The `repository-clientkit-testkit` conformance contracts
  (`RepositoryGatewayContract`, `AclGatewayContract`, `HistoryGatewayContract`, `BlobTransportContract`,
  `FileNodeStoreContract`) already pin an in-memory fake and the production HTTP binding to identical behaviour.
- **A façade exists.** ADR 0011's `WorkspaceSdk` (`open → addServer → login → share/checkout → use →
  edit/commit/update/resolve`) is the metamodel-agnostic API a web SDK should mirror.

So this is **not** a "rewrite the client" decision. The offline-first algebra, the model layer, and the seams are
reusable; what is missing is (a) two pieces of server *browser-readiness*, (b) browser implementations of the two seams
plus realtime, and (c) a decision about **where the offline-first engine runs in the browser and how its merge stays
byte-for-byte identical to the server-validated Java client** — parity being the single highest-risk property, because a
divergent browser merge means silent lost updates or corruption, not a visible error.

Two server-side facts block any browser client and must be fixed first:

1. **No CORS.** `RepositoryHttpServer` sets no `Access-Control-*` headers and does not handle `OPTIONS` preflight, so a
   cross-origin SPA cannot call it. The fix is templated in-repo — `AdminHttpServer` and `EditViewHttpServer` already do
   CORS + OPTIONS correctly.
2. **Header-only realtime auth.** SSE (`GET /projects/{id}/events`) and the presence WebSocket carry the session in the
   `X-Session-Id` **header**, but browser `EventSource` and `WebSocket` cannot set request headers. The server must also
   accept the session for those two channels via a query parameter or cookie.

## Decision

**Bring Vellum to single-page apps as a framework-neutral browser client tier that rides the JSON-LD/Rubric model
family, reuses the existing offline-first engine rather than re-deriving it, and is gated for merge parity by the
conformance TCK — delivered in phases, with an online-mostly baseline shipped first and offline-first layered on after.**

Concretely:

1. **Make the server browser-ready** (CORS + a non-header session path for SSE/WebSocket) — a prerequisite for every
   option, small and low-risk.
2. **Ship an online-mostly baseline SDK, `@emf-vellum/client`** — a hand-written TypeScript client over the existing
   dependency-free JSON HTTP surface, with a service worker for read caching. This unblocks SPA developers immediately
   and is useful on its own.
3. **Reuse the existing engine for offline-first by transpiling the Java client tier** (`repository-core` +
   `repository-clientkit` + `repository-clientkit-jsonld`) to JS/Wasm via **J2CL**, supplying browser implementations of
   the `WorkspaceStore` (IndexedDB/OPFS) and `RepositoryEndpoint` (`fetch`) seams and running the engine in a **Web
   Worker**. This is chosen over a hand-written TypeScript merge implementation because **parity is guaranteed by
   construction** — the browser runs the same, server-validated merge code as the RCP/CLI clients. A native TypeScript
   port (Option B) remains the documented fallback if bundle size proves unacceptable, but only behind the TCK plus a
   merge-algebra fixture suite.
4. **Ride the JSON-LD/Rubric family** (`repository-clientkit-jsonld`) as the browser model representation — no Ecore in
   the browser. The **server stays metamodel-agnostic and ACL-authoritative** (never trust the client), preserving the
   invariants of ADR 0014 and ADR 0002.
5. **Keep a framework-neutral core with thin per-framework adapters**, mirroring the RCP "headless kit + thin UI"
   split and the `WorkspaceSdk` API shape, so the web SDK's mental model transfers from the existing docs.

The pivotal scoping input that selects the depth of this work: whether "SPA" means a **pure browser app** served from a
URL (phases 0–2 as written) or a **web-tech desktop app** (Tauri/Electron), for which Option D below is a faster
full-fidelity route; and how strict offline-first is (online-mostly may stop at phase 1). This ADR commits to the
browser path and treats Option D as an acknowledged alternative for the desktop case.

## Options considered

### A. Thin online-only TS client over the HTTP API
Hand-write a TypeScript client for the existing REST/SSE surface, plus a service-worker read cache. **Pro:** smallest
effort; no merge logic to port; unblocks developers now. **Con:** *not* offline-first — no local operation log, merge, or
outbox; writes need connectivity. Adopted as the **phase-1 baseline**, not the destination.

### B. Native TypeScript reimplementation of the client-kit
Port the operation model, change packages, sync engine, merge/reconciliation, and conflict policy to TS; persist to
IndexedDB/OPFS. **Pro:** best web ergonomics, smallest bundle, idiomatic. **Con:** **parity risk** — two independent
implementations of subtle CRDT/merge semantics drift; the gateway TCK contracts help but do not fully cover the merge
algebra, so lost-update/corruption risk persists. Kept as a **documented fallback** behind the TCK + merge fixtures.

### C. Transpile the Java client tier to JS/Wasm (J2CL) — **chosen for the engine**
Compile `repository-core` + `repository-clientkit` + `repository-clientkit-jsonld` and inject browser seam
implementations. **Pro:** merge/protocol **parity guaranteed by construction**; reuses the crown-jewel logic; the
clientkit was deliberately built for it (Eclipse-free, no reflection, no third-party, seam-based). **Con:** toolchain
investment; bundle weight (J2CL is Closure-optimized/smaller but stricter than TeaVM); the `java.nio.file.Path` used as
an opaque key in `WorkspaceStore`/`WorkspaceSdk.open(Path)` needs transpiler emulation or a small refactor to a string
key; `realtime/*` threading is excluded and reimplemented over native `EventSource`/`WebSocket`.

### D. Web-tech desktop app hosting the headless SDK as a sidecar
A Tauri/Electron shell whose web UI calls a bundled JVM (or GraalVM native-image) running `WorkspaceSdk` over localhost.
**Pro:** full fidelity, near-zero client-logic port. **Con:** not a *browser* SPA — ships a binary. The right answer only
if "SPA" means a web-tech desktop app. Realized as phase 5 in [`vellum-desktop`](../../vellum-desktop) (`@emf-vellum/desktop`):
the sidecar supervisor + client bootstrap are built and tested, the installer build has been run on Linux
(`electron-builder` → an AppImage + `.deb` bundling a trimmed `jlink` JRE + the server dist + the SPA), and the signed
macOS/Windows builds are wired as a per-OS CI workflow whose only unmet input is the code-signing certificates.

## Consequences

**Positive.**
- Developers get an offline-first Vellum client at a URL, in the language of the web, reusing the exact merge semantics
  the desktop and CLI already trust.
- The JSON-LD/Rubric family finally has a first-class consumer; the server's metamodel-agnostic and ACL-authoritative
  invariants extend to the browser unchanged.
- The seams (`WorkspaceStore`, `RepositoryEndpoint`, gateways) and the TCK were the enabling investments; this ADR
  spends them rather than adding parallel abstractions.

**Negative / costs.**
- A J2CL toolchain and a Web-Worker-first architecture are new build and runtime surfaces to own; bundle size must be
  budgeted and measured.
- The `java.nio.file.Path` seam coupling (in `WorkspaceStore` and `WorkspaceSdk.open`) needs an opaque-key refactor or
  emulation; some later-phase `WorkspaceSdk` methods are still ADR 0011 stubs and must be finished.
- Realtime reconnect/backoff, hand-rolled on daemon threads today, is rewritten over browser primitives — a divergence
  in behaviour to test.
- The server changes (CORS, cookie/query session for realtime) widen its browser attack surface; they must ship with
  CSRF protection, short-lived tokens, and unchanged server-side ACL enforcement.

**Neutral.**
- The online-only baseline (phase 1) may satisfy some consumers indefinitely; offline-first (phases 2–3) is opt-in depth.
- Option B stays viable; the TCK makes switching engines a measurable, not a leap-of-faith, decision.

## Implementation phases

**Phase 0 — Server browser-readiness (prerequisite).**
Add CORS + `OPTIONS` preflight to `RepositoryHttpServer` (allowing `X-Session-Id`, `Content-Type`, correlation headers),
mirroring `AdminHttpServer`/`EditViewHttpServer`. Add a non-header session path (query param and/or cookie) for
`GET /projects/{id}/events` and the presence WebSocket. Ship with CSRF protection and short-lived/refreshable tokens.
*Exit:* a browser `fetch`, `EventSource`, and `WebSocket` can authenticate against a dev server cross-origin.

**Phase 1 — `@emf-vellum/client` online baseline.**
A hand-written TypeScript client over the dependency-free JSON HTTP surface (login, projects/catalog, share, checkout,
commit, update, history, ACL), plus a service-worker read cache. API shaped to mirror `WorkspaceSdk`. Published to npm,
versioned against the server protocol with a version handshake. *Exit:* an SPA can drive the full online flow; TCK
gateway contracts translated to a JS runner (or run against a live server) pass.

**Phase 2 — Offline-first engine (J2CL) in a Web Worker.**
Transpile `repository-core` + `repository-clientkit` + `repository-clientkit-jsonld`; exclude `server/*`/`net/*`/
`realtime/*`. Implement `WorkspaceStore` over IndexedDB/OPFS (with a durable pending-op log equivalent) and
`RepositoryEndpoint` over `fetch`; refactor the `Path` seam key to an opaque string. Run sync/merge/persistence in a Web
Worker; add multi-tab coordination (Web Locks — one writer per workspace). *Exit:* offline edit → reconnect → reconcile
works in the browser and **passes the conformance TCK plus a merge-algebra fixture suite proving byte-for-byte agreement
with the Java client.**

**Phase 3 — Realtime + presence.**
Consume version events over native `EventSource` and presence over native `WebSocket`, with reconnect/backoff rewritten
for the browser and the phase-0 non-header auth. Wire the "also here" presence decoration. *Exit:* a second browser
client auto-updates and shows presence live.

**Phase 4 — Framework adapters, packaging, docs.**
Thin `@emf-vellum/react` (and/or Vue/Svelte) bindings over the framework-neutral core; a Rubric-driven example SPA;
reference docs mirroring the `WorkspaceSdk` surface; finish the outstanding ADR 0011 façade stubs surfaced by the web
flow. *Exit:* a documented, published SDK a third party can adopt.

**Phase 5 — (Alternative track) web-tech desktop.**
If a full-fidelity desktop-web app is wanted sooner, package `WorkspaceSdk` as a Tauri/Electron sidecar (Option D) and
point `@emf-vellum/client` at localhost — reusing the phase-1 API with zero engine port.

## Phase progress

**At a glance.** Every piece that can be built and verified without a native/browser toolchain is done and green:
phases 0–1 (server browser-readiness + the online `@emf-vellum/client`, including its network-first **service-worker read
cache** for offline catalog/history/metadata reads), phase 2 (the offline-first engine — see below — over a sync
transport with **both commit encodings**: the buffered body and the NDJSON `commit-stream` path that auto-selects for
large change packages, so no browser-tier optimization is left deferred),
phase 3 (realtime consumption + the auto-update wiring), phase 4 (the `@emf-vellum/react`, `@emf-vellum/svelte`, **and**
`@emf-vellum/vue` adapters — all three frameworks the ADR names — reference docs, the example SPA, and the typed
`WorkspaceFacade`: the **entire `WorkspaceSdk` verb surface** is now in the browser, share through `dir`, with `list` and
`dir` also exercised by the reference SPA), and phase 5
(the desktop sidecar host *and* the native-packaging recipe, whose **Linux installer build has now been run** — an
AppImage + `.deb` — with the **signed macOS/Windows builds wired as a per-OS CI workflow**). Phase 2 is exercised in a
real browser against a live server (below); phase 5's Linux installer has been built and the signed mac/win builds are
mechanized, so the **only thing left across the whole ADR is supplying the code-signing certificates** (a Developer-ID
identity + an Authenticode cert) — the one input this repo cannot self-provide.
**Phase 2's offline-first client loop is complete and verified end to end:** the earlier `-source 8` language wall
is **resolved** by the KIE `org.kie.j2cl.tools:j2cl-maven-plugin:0.23.8`, and the real merge core *and* offline-sync
engine (`vellum-engine-mergecore`: 167 real `repository-core` + `repository-client` classes, including `Merger`,
`ProjectSpace`, `SynchronizationController`) **transpile to a JS bundle and link under Closure `ADVANCED`** — the
JRE-emulation gap the link surfaced (the KIE JRE emulates neither `java.time.Instant` / `java.util.UUID` /
`java.util.concurrent.CopyOnWriteArrayList` nor `java.io` streams) is **closed** with `…web.emu` browser emulations
swapped in by a build-time token replace plus `@GwtIncompatible` on the host-only members (core + client tests still
green). The **merge-algebra parity gate (2.8) runs the 19 golden fixtures through the transpiled engine and all 19 agree
with the Java `Merger` byte-for-byte** — a corpus that now spans **every operation family** (attribute, single- and
multi-reference, create/delete, multi-attribute, and feature-map) — via the one-shot `mergeJson`, via the stateful `WorkspaceSession` sync loop
(`recordAll` → `applyIncoming`), and through the async-store `WorkspaceHost` (`open` → `record` → `update` → `commit`),
each behind the main↔worker RPC under the per-workspace write lock, with crash-recovery reopen and a byte-identical
`WireCodec` commit envelope. The **real browser worker entry** (`mergecore.worker.ts`) drives that loop over the real
`IndexedDbWorkspaceStore` / `OpfsPendingLogStore` / `fetch` `RepositoryEndpoint`. That loop is now **exercised in real
Chromium against a live Vellum server** (`vellum-client-web/e2e/`): the transpiled `WorkspaceHost` runs in a real Web
Worker over the real OPFS + IndexedDB stores, commits to the live server (the byte-identical `WireCodec` envelope the
server accepts — both the buffered body **and** a forced NDJSON `commit-stream`), and recovers its uncommitted work
across a worker restart — 12/12 checks (and the exercise caught two
worker-only bugs, now fixed: an unbound `fetch` and a missing Closure eval-prefilter). For phase 5, **the
native-packaging toolchain has now been run on Linux**: `electron-builder` produces an AppImage + `.deb` that bundle a
trimmed `jlink` JRE (~58 MB), the `vellum-server` dist, and the SPA under `resources/{jre,server,ui}`, and the bundled
JRE launches the real server from the packaged layout (verified end to end). The **signed macOS/Windows builds are
wired** as the `desktop-installers` CI workflow — a `macos`/`windows`/`ubuntu` matrix that runs the same pipeline
(server dist → JS packages → `jlink` → stage → `electron-builder`) with code-signing + macOS notarization driven by
repository secrets (unsigned when absent, so it is runnable before any cert exists; it runs on manual dispatch only).
The only step left across the whole ADR is **supplying the signing certificates** — a Developer-ID identity + an
Authenticode cert — after which a manual run of the workflow produces the signed installers. The per-phase detail
follows.

- **Phase 0 — done.** CORS + `OPTIONS` on `RepositoryHttpServer` with an `Origin` allowlist (0.1); short-lived
  single-use stream tickets (`POST /stream-tickets`) minted over the authenticated JSON API (0.2); SSE `?ticket=` auth
  for `GET /projects/{id}/events` (0.3); presence-WebSocket ticket auth + anti-CSWSH `Origin` allowlist (0.4). A
  browser `fetch`/`EventSource`/`WebSocket` can authenticate cross-origin without setting a custom header.
- **Phase 1 — done.** `@emf-vellum/client` (`vellum-client-web/`), a framework-neutral TypeScript client over the
  dependency-free JSON HTTP surface: transport (session/correlation headers, typed error hierarchy), the TCK gateway
  contracts (repository/ACL/history), realtime (ticket-authenticated SSE + presence), and the `VellumClient` façade
  mirroring `WorkspaceSdk`. Tests are the JS translation of the TCK gateway contracts. The **service-worker read cache**
  is done too (`src/sw/read-cache.ts`): a **network-first** cache over the safe, idempotent `GET` reads (catalog,
  `head`/`branches`/`contentType`/`metamodel`, `history`, `checkout`/`checkoutVersion`, `changes`, project-scoped `acl`)
  so an SPA keeps rendering the last-known catalog/history/metadata across a network blip or an offline reload — fresh
  always wins (network first; a successful response is returned *and* cached), and only a genuine network failure serves
  the cached copy. Mutations, auth (`/login`, `/stream-tickets`), the SSE version-event stream, and the presence socket
  are never intercepted. The predicate (`isCacheableReadRequest`), the strategy (`readCacheRespond`), and the install
  wiring (`installReadCache(self)`) are exported and injectable — 22 unit tests green in Node against fakes — with page
  helpers `registerReadCache` / `clearReadCache` (drop on logout). The example SPA registers it via a static
  `public/sw.js` that inlines the same allowlist.
- **Phase 2 — the offline-first client loop is complete and verified end to end (headless *and* real-browser).** The two `java.nio.file.Path`
  seams are portable, all three browser stores are green in Node, and the transpile is **done**: adopting the KIE
  `org.kie.j2cl.tools` plugin (`0.23.8`) resolved the `-source 8` language wall (the Java-17 core transpiles with no
  source change), and the bounded JRE-emulation port is complete (host/crypto/logging excluded;
  `java.time.Instant`/`java.util.UUID`/`CopyOnWriteArrayList`/`java.io`-stream gaps closed via `…web.emu` emulations +
  `@GwtIncompatible`) — the bundle links under `ADVANCED`. The transpiled engine is **wired into the Web Worker runtime**
  across three verb layers — the one-shot `mergeJson`, the stateful `WorkspaceSession` sync loop, and the async-store
  `WorkspaceHost` (`open`/`record`/`update`/`commit`) — served over the main↔worker RPC under the per-workspace write
  lock, with a **real browser worker entry** (`mergecore.worker.ts`) over the real `IndexedDbWorkspaceStore` /
  `OpfsPendingLogStore` / `fetch` `RepositoryEndpoint`. The **merge-algebra parity gate (2.8) is green through every
  layer** (19/19 fixtures), including crash-recovery reopen and a byte-identical `WireCodec` commit envelope. And the
  loop is now **exercised in real Chromium against a live Vellum server** (`vellum-client-web/e2e/run-live-loop.mjs`):
  the transpiled `WorkspaceHost` runs in a real Web Worker over the real OPFS pending log + IndexedDB snapshot store +
  `fetch` transport, `login`s and `share`s a project, commits an offline edit the live server accepts (head advances to
  the committed version), and recovers an uncommitted edit across a worker restart — 12/12 checks. Standing up the real
  loop caught two worker-only bugs the in-memory Node harnesses could not, now fixed: `VellumTransport` called the
  global `fetch` unbound (a `WorkerGlobalScope` rejects that as *"Illegal invocation"*), and `defaultWorkerEnv` did not
  set Closure's `CLOSURE_EVAL_PREFILTER` before `importScripts`. Nothing in phase 2 remains.
  - **2.1 — done (JVM-verified).** The `WorkspaceStore` seam key is an opaque `String` (`ProjectSpaceHandle.stateKey`),
    not a `java.nio.file.Path`; `FilesystemWorkspaceStore` is the sole place it becomes a real `Path`, and the on-disk
    registry format is unchanged.
  - **2.2 — done (JVM-verified).** `ProjectSpace`'s durability is the portable **`PendingLog`** seam
    (`append`/`readAll`/`clear`/header + `close`) with a `PendingLogHeader` value; `FilePendingLog` (wrapping the
    existing `DurablePendingLog` + `Header`) is the sole filesystem impl, and `enableDurability(PendingLog)` /
    `recover(PendingLog, base)` are the portable entries. Proven by an in-memory-log test (enable→record→recover, no
    filesystem).
  - **2.3 — done (`vellum-client-web`).** `OpfsPendingLogStore` — the durable pending-op log over an OPFS synchronous
    access handle (worker-only), record framing byte-compatible with `DurablePendingLog`; `MemoryPendingLogStore` for
    tests. Chosen over IndexedDB because the seam is synchronous.
  - **2.4 — done (`vellum-client-web`).** `IndexedDbWorkspaceStore` — the workspace registry + per-project snapshots in
    IndexedDB (async, matching the coarse checkpoints this layer writes at); `MemoryWorkspaceStore` for tests.
  - **2.5 — done (`vellum-client-web`).** `RepositoryEndpoint` — the sync transport (commit / headOf / getChanges /
    acquireLock / releaseLock) over `fetch`, same JSON/HTTP contract as `RepositoryHttpClient`, sync error statuses
    (409/422/423/413) mapped to typed errors. Exposed as `client.endpoint`.
  - **2.6 — the merge *and* sync engine transpile to a JS bundle (`vellum-engine-mergecore`); language wall cleared.**
    The bounded J2CL port is done for the parity-critical engine: **`vellum-engine-mergecore`** (opt-in
    `web-engine-mergecore`) transpiles the real closure of `repository-core` + `repository-client` — the merge core
    (`merge` / `conflict` / `operation` / `model` / `change` / `version` / `transport` / `api`) **and** the offline-sync
    engine (`client/ProjectSpace` + `client/SynchronizationController` + `ChangeRecorder` / `ConflictDetection` /
    `SyncResults` over the portable `PendingLog` / `RepositoryEndpoint` seams, plus `editsession` / `validate`) — to a
    **JS bundle via KIE `j2cl-maven-plugin:0.23.8`** (`BUILD SUCCESS`, ~10s; **167 classes → `.js`**, Java-17 records and
    all). It stays honest by copying only the browser-safe closure into a generated source root (real sources remain the
    single source of truth) and marking the handful of host-only members **`@GwtIncompatible`** so J2CL strips them
    (`FilePendingLog`/`DurablePendingLog`/`Header` and `ProjectSpace`'s `Path` overloads — the browser uses the OPFS
    `PendingLog` store instead). It needed only small in-place, behaviour-preserving emulation fixes
    (`Stream.toList()`→`Collectors.toList()`, `String.format`→manual hex) — `repository-core`'s 260 and
    `repository-client`'s 79 tests stay green. The `client/workspace` façade (`WorkspaceSdk`, `ServerConnection`,
    credentials) is deliberately out — online concerns already served by `@emf-vellum/client`. **Transpile → link → run:**
    `BUNDLE_JAR` emits per-class JS but does not fully *link*; the Closure `ADVANCED` link (whole-closure reference
    resolution) surfaced that the KIE JRE **does not emulate `java.time.Instant`, `java.util.UUID`,
    `java.util.concurrent.CopyOnWriteArrayList`, or the `java.io` streams** the binary `WireCodec` codec uses (an isolated
    one-class probe fails identically — correcting an earlier note that a probe had *confirmed* those emulate; it had only
    proven they *transpile*). That gap is now **closed**: minimal browser emulations in
    `com.humanfactor.emf.repository.web.emu` are swapped into the *copied* sources by a build-time token replace (JPMS
    walls super-sourcing into `java.*`, so they live in a normal package; `maven.main.skip=true` lets the build skip
    javac), and the host-only members (the binary stream codec, `InMemoryModelElement.readObject`) are `@GwtIncompatible`.
    The `ADVANCED` build now **links cleanly**. J2CL emits `@JsType` members without `goog.exportSymbol`, so the
    *optimized* output tree-shakes the unreferenced entry — the runnable gate therefore loads the **`BUNDLE_JAR`** output
    (every class kept; `vellum.MergeCoreBundle` registered as a `goog.module`) into a Node `vm` and calls
    `MergeCoreBundle.mergeJson(base, local, incoming, policy)`, which mirrors `MergeParityFixturesTest.buildFixture` exactly.
    **The parity gate now runs and is green (2.8): 19/19 fixtures agree with the Java `Merger`.** The bundle is also
    **wired into the Web Worker runtime (2.7):** `createMergeCoreEngine` adapts it to the host's `EngineHost` and
    `startMergeCoreWorker` serves `merge` over the main↔worker RPC under the write lock — proven by
    `run-parity-worker.mjs` (all 19 fixtures agree through the RPC boundary).
  - **2.6 (scaffold) — transpiled against the real core; language wall cleared (`vellum-engine-web`, opt-in `web-engine` profile).**
    The J2CL transpile module: pom (KIE `j2cl-maven-plugin`, the `server/*`/`net/*`/`realtime/*` exclusions), the JsInterop
    entry (`VellumEngine`), the three native seam interfaces, and `BridgedPendingLog` (the concrete sync-to-sync bridge).
    The first `mvn -Pweb-engine` run proved the Maven J2CL route is reachable (J2CL is *not* Bazel-only) but hit a
    `-source 8` language wall on the Vertispan `0.22.0` plugin. **That wall is now resolved:** adopting the actively-
    maintained KIE **`org.kie.j2cl.tools:j2cl-maven-plugin:0.23.8`** (transpiler `v20260527-1`), whose frontend accepts
    Java 17, the real `repository-core` transpiles with **zero `-source 8` errors and no source change** — every record,
    pattern match, and switch expression is accepted. The build now stops only at the **ordinary JRE-emulation wall** (29
    errors / 11 files: mostly host/crypto/logging classes to `excludedPaths`, plus ~5 real gaps — `Stream.toList()` and one
    `String.format`). That confirmed 2.6 was a *bounded, ordinary* J2CL port, not a language barrier — and **that port is
    now complete**: the merge core *and* offline-sync engine transpile and link under Closure `ADVANCED`, with the
    JRE-emulation gaps closed by the `…web.emu` browser emulations (see the transpile plan below). See the module
    [README](../../vellum-engine-web/README.md#first-transpile--findings).
  - **2.7 — built and wired to the transpiled engine (`vellum-client-web/src/runtime`).** The Web Worker + Web Locks
    runtime: `WorkspaceClient` (the main-thread Promise-RPC proxy), `serveEngine` (the worker message loop that takes the
    workspace write lock on mutating methods), and `withWorkspaceWriteLock` over `navigator.locks`. The injected
    `EngineHost` is now **filled by the transpiled engine**: `engine.ts` (`createMergeCoreEngine` /
    `resolveMergeCoreBundle`) adapts `vellum.MergeCoreBundle` to the host's by-name table, marshalling the `WireCodec`
    JSON across the boundary, and `worker.ts` (`startMergeCoreWorker`) serves it with `merge` under the write lock (real
    worker entry: `importScripts('mergecore.js')` → `startMergeCoreWorker({ endpoint: endpointFromWorker(self), bundle:
    resolveMergeCoreBundle(self.goog) })`). Proven both ways: the client-web vitest suite runs the real runtime over a
    faithful fake bundle (`test/engine.test.ts`), and `vellum-engine-mergecore/parity/run-parity-worker.mjs` drives the
    **real transpiled engine** through the RPC channel under the write lock — 19/19 fixtures agree, each merged while
    holding `vellum:writer:parity`. The verb set now spans the offline **edit → reconcile loop**: `MergeCoreBundle.openSession`
    returns a stateful `WorkspaceSession` over the real `ProjectSpace` + `Merger`, exposing `recordAll` → `applyIncoming`
    (+ `project`/`pending`/`baseVersion`/`hasPending`/`revert`); `createWorkspaceSessionEngine` / `startWorkspaceSessionWorker`
    serve it, workspace-mutating verbs under the write lock. `run-parity-session.mjs` drives all 19 fixtures through the
    `recordAll` → `applyIncoming` path (the *same* 4-arg `Merger.merge` the goldens use), reproducing each golden and
    rebasing correctly (base advances on MERGED, holds on ABORTED), every mutation behind the RPC boundary under the lock.
    **The async stores are now driven around the session (the full offline-first loop):** `WorkspaceHost`
    (`src/runtime/workspace-host.ts`) composes the session with the `WorkspaceStore` (base-state snapshots),
    `PendingLogStore` (durable edit log), and `RepositoryEndpoint` (server transport), exposing `open` / `record` /
    `update` / `commit` — persisting at checkpoints, hoisting the network fetch around the synchronous merge, and
    recovering the working state on reopen (the engine's `recover(baseSnapshot, pendingLog)` contract, via the new
    `baseProject` / `changePackageJson` / `markCommitted` session verbs). `run-parity-store.mjs` runs the `open` →
    `record` → `update` → `commit` loop for all 19 fixtures over in-memory stores, reconciling to the goldens, reopening a
    fresh host to the same working state, *and* checking the commit body. The **commit change-package is the engine's
    exact `WireCodec.encodeChangePackage` envelope** (canonized pending ops + a `LogMessage` with a null client
    timestamp — the server stamps the authoritative version time; the emulated `Instant` does not format ISO-8601),
    byte-identical to the desktop/CLI commit by construction. **The real browser worker entry is wired**
    (`src/runtime/mergecore.worker.ts`): a Web Worker `importScripts`es the transpiled bundle, opens the real
    `IndexedDbWorkspaceStore` + `OpfsPendingLogStore` + a `fetch` `RepositoryEndpoint`, and serves the `WorkspaceHost`
    over the main↔worker RPC; the main thread calls `connectMergeCoreWorker(worker, config)` to drive the init handshake
    and get a `WorkspaceClient`. The orchestration (`bootMergeCoreWorker` / `runMergeCoreWorker` /
    `connectMergeCoreWorker`) is injectable and unit-tested end to end with in-memory fakes
    (`test/mergecore-worker.test.ts`); `defaultWorkerEnv` supplies the real stores. **This completes the offline-first
    client loop from the SPA down to the transpiled Java merge engine** — the browser tier runs the server-validated
    merge/sync core in the worker, over OPFS/IndexedDB persistence, against the live server. And it is **verified in a
    real browser against a live server**: `vellum-client-web/e2e/run-live-loop.mjs` drives real Chromium through this
    worker entry over real OPFS + IndexedDB, committing to the standalone `vellum-server` and recovering an uncommitted
    edit across a worker restart — 12/12 checks (the exercise the Node harnesses cannot do). Standing up that real loop
    caught two worker-only bugs now fixed in `@emf-vellum/client` (an unbound global `fetch` a `WorkerGlobalScope` rejects,
    and a missing `CLOSURE_EVAL_PREFILTER` the goog bootstrap needs before `importScripts`).
  - **2.8 — corpus + harness done (the parity gate).** The golden fixtures under `vellum-client-web/parity/merge/` are
    generated by the real Java `Merger` and serialized with `WireCodec` — each is a merge scenario plus its byte-exact
    result. Two generators contribute to the directory (directory-as-truth): `repository-core`'s `MergeParityFixturesTest`
    (a hand-authored base set) and `repository-integration-tests`' `HarvestParityFixturesTest`, which **broadens the corpus
    from the EMFStore harvest catalog** (`HarvestSupport`'s TestElement topology — attributes, 1:1 / 1:N references,
    containment). Twelve fixtures span soft-merge, hard-conflict (prefer-local/-incoming), abort, single- and
    multi-reference (converge / set-union / policy), uninvolved-edit ride-along, and delete-vs-reference/edit.
    `runMergeParity` (JS) replays every fixture against an engine under test and reports per-field disagreement. Both
    sides are tested: each Java generator fails if the merger drifts from the committed bytes; the JS harness passes a
    golden fake and catches a corrupting one. **The transpiled engine (2.6) is now wired in and the gate is green:**
    `vellum-engine-mergecore/parity/run-parity.mjs` loads the J2CL bundle into a Node `vm` and runs all 19 fixtures
    through the real transpiled `Merger` via `MergeCoreBundle.mergeJson` — 19/19 agree with the Java goldens, so the
    merge algebra is byte-for-byte identical in the browser engine. Phase 2's parity gate has gone green.

  *The 2.3/2.4/2.5 browser stores, the 2.7 runtime (transpiled-engine, workspace-session, store-host, and browser-worker
  adapters), the 2.8 parity harness, phase 3's auto-update, phase 4's full `WorkspaceFacade` verb surface, and phase 1's
  service-worker read cache bring `@emf-vellum/client` to **192 vitest cases — all green**; the two Java fixture
  generators add 4 more tests over a 19-fixture corpus, replayed through the transpiled engine by five Node harnesses
  (direct merge, worker-runtime merge, worker-runtime sync loop, async-store loop, conflict/resolve inbox); the default `mvn` reactor is
  unaffected by 2.6.*
- **Phase 3 — consumption layer *and* the auto-update wiring are done.** The browser realtime *transports* landed in phase 1
  (`@emf-vellum/client`'s `Realtime` opens the version-event SSE and presence WebSocket with a freshly-minted stream ticket,
  phases 0.2–0.4). Phase 3 adds the **consumption** layer in `vellum-client-web/src/realtime`:
  - `VersionEventStream` — a resilient consumer of the version-event SSE that delivers each `VersionEvent` (the
    auto-update trigger).
  - `PresenceSession` — a resilient consumer of the presence WebSocket that tracks the peer snapshot for the "also
    here" decoration and re-announces the local position on reconnect.
  - `reconnect.ts` — capped exponential backoff rewritten for the browser. The key wrinkle: a Vellum stream ticket is
    single-use, so native `EventSource`/`WebSocket` auto-reconnect cannot be used (it would replay a spent ticket); each
    consumer mints a fresh ticket per reconnect. Timer + clock are injectable, so reconnect is unit-tested (11 cases)
    without real time.

  The **auto-update wiring is now in place** (`src/realtime/auto-update.ts`), now that the transpiled engine (2.6) and
  its `update` verb (2.7) exist: `AutoUpdater` turns each `VersionEvent` into an engine `update` (reconcile the server's
  changes into the local workspace — the browser equivalent of the RCP `AutoUpdater`). It runs off the engine's `update`
  verb alone, so it drives the in-worker `WorkspaceHost` or the main-thread `WorkspaceClient` (via `workspaceClientTarget`)
  interchangeably, with the guards a browser auto-update needs: it filters events by project/branch, de-duplicates the
  version it last reconciled to, is **single-flight** (a burst of events — or events arriving mid-update — collapses to
  one trailing catch-up, since `update` always reconciles to head), and honors an optional admission gate (`canUpdate`,
  spec §10 — defer while the user is mid-edit). `startAutoUpdate` opens a `VersionEventStream` wired to an `AutoUpdater`
  in one call. 9 unit tests (filter, skip-duplicate, coalescing, admission-defer, error-recovery, stream wiring) green.
  The presence consumption already reaches the UI through `@emf-vellum/react`'s `usePresence` (phase 4). (The phase-4
  façade surface those verbs plug into is now complete — see phase 4 below.) The **"also here" decoration is functional
  and proven browser-to-browser**: the example SPA announces an editing position (the server lists only *announced*
  connections) and self-excludes the local user (the server snapshot is self-inclusive by design), and
  `vellum-client-web/e2e/run-spa-presence.mjs` drives **two different users** (the second granted READ, since presence is
  READ-gated) into the same project in real Chromium — each sees exactly the other over the real presence WebSocket, with
  itself excluded (4/4). This is phase 3's exit criterion ("a second browser client auto-updates and shows presence
  live") met end to end, alongside the auto-update proof in `run-spa-two-client.mjs`.
- **Phase 4 — done; the entire `WorkspaceSdk` verb surface is now available in the browser.** Three framework
  adapters (React, Svelte, *and* Vue), the reference docs, and the example SPA all landed. `@emf-vellum/react` (`vellum-react-web/`) is the thin React binding over the
  framework-neutral `@emf-vellum/client` — `VellumProvider`/`useVellumClient` (context), `useProjects` (catalog),
  `useVersionEvents` (auto-update subscription over `VersionEventStream`), and `usePresence` (the "also here" list over
  `PresenceSession`). React is a peer dependency; the hooks are only React lifecycle glue (the client holds the logic),
  mirroring the RCP "headless kit + thin UI" split. 7 hook tests (jsdom + `@testing-library/react`, fake
  `EventSource`/`WebSocket`) green. The ADR's parenthetical *"(and/or Vue/Svelte)"* second adapter is **also delivered**:
  `@emf-vellum/svelte` (`vellum-svelte-web/`) exposes the same surface as Svelte stores — `setVellumClient`/`getVellumClient`
  (context), `projectsStore`, `versionEventsStore`, `presenceStore` — each a readable store whose start/stop lifecycle
  opens and closes the underlying fetch/SSE/WebSocket on subscribe/unsubscribe (Svelte's `$store` auto-subscription
  drives it on mount/teardown). 8 store tests (Node — a Svelte store is just a `subscribe` object, so no
  compiler/DOM needed — over the same fake-`EventSource`/`WebSocket` + scripted-`fetch` harness as the React hooks)
  green. And the **third named adapter** landed too: `@emf-vellum/vue` (`vellum-vue-web/`) exposes the same surface as Vue 3
  composables — `provideVellumClient`/`useVellumClient` (provide/inject), `useProjects`, `useVersionEvents`,
  `usePresence` — returning `ref`s, with a reactive `projectId` whose scoped `watch` re-opens the SSE/WebSocket on change
  and cleans up on unmount. So **all three frameworks the ADR names (React, Svelte, Vue) now ride the one
  framework-neutral core unchanged** — hooks, stores, and composables — the concrete proof of the framework-neutral
  design. 8 composable tests (Node — each run in a Vue `effectScope` so `watch` cleanup fires on stop — over the same
  fake-`EventSource`/`WebSocket` + scripted-`fetch` harness). And **every binding of all three frameworks — offline *and*
  online — is now proven in a real browser against the real server**, not just the fake harness: the React bindings ride
  the example SPA (and its `run-spa-*` exercises), and for Svelte + Vue two `vellum-client-web/e2e` runners drive the
  bindings through their own reactive surface (subscribe / refs). `run-adapters-live.mjs` drives the offline
  `workspaceStore` / `useWorkspace` over a real `WorkspaceHost` in a Web Worker — a checkout → edit → `commitWithRebase`
  that advances the live head (10/10); `run-adapters-online.mjs` drives the online `projectsStore` / `versionEventsStore`
  / `presenceStore` (and the Vue trio) against the real server same-origin — listing the catalog, seeing a live commit
  arrive over the version-event SSE, and opening the presence WebSocket (6/6). The **reference docs** are done too:
  [`docs/vellum-web-sdk-reference.md`](../vellum-web-sdk-reference.md) maps every `WorkspaceSdk` verb to its browser
  equivalent (available-now / engine-gated / n/a) and documents the full `@emf-vellum/client` + `@emf-vellum/react` +
  `@emf-vellum/svelte` + `@emf-vellum/vue` surface.
  The **Rubric-driven example SPA** (`vellum-example-spa/`, `@emf-vellum/example-rubric-spa`) is done too: a Vite + React
  reference app over `@emf-vellum/client` + `@emf-vellum/react` that logs in, browses the server project catalog (`useProjects`)
  **and the local "opened" catalog** (`WorkspaceSdk.list` via `WorkspaceRegistry`, persisted through the browser store —
  each row re-selectable or forgettable, `WorkspaceSdk.forget`), and opens a Rubric-model project to show its recorded
  Rubric schema (metamodel) + content-type, **its structure** (the element graph, `WorkspaceSdk.dir` via
  `WorkspaceDirectory` over a `GET /checkout`), its version history, and its live "also here" collaborators
  (`usePresence`), auto-updating on a remote commit's version event (`useVersionEvents`). So the `list` and `dir` verbs
  are now exercised by the reference SPA, not just the unit/parity suites. It's the copy-me shape a third party starts
  from; the read-only view is exactly where the engine's edit/commit/update verbs slot in. 7 tests (jsdom + scripted
  `fetch`) green — including the local catalog's rows/forget and a project detail rendering its `dir` tree while
  registering itself in the local catalog — and `vite build` bundles the whole app; the read-only view is where the
  façade's edit/commit/update verbs now slot in. **The typed engine façade is
  delivered** (`vellum-client-web/src/runtime/facade.ts`): `WorkspaceFacade` mirrors the `WorkspaceSdk` verbs over the
  worker RPC — `open` (use) / `edit` / `update` / `commit` and the compound `sync` (update-then-commit, which stops
  before committing if the update surfaces a conflict), plus the `project`/`pending`/`baseVersion`/`hasPending` reads —
  so an app calls typed methods instead of raw `client.call("…")`. 7 façade tests (verb mapping, `open` arg-passing,
  and `sync` composition incl. the conflict-stop) green; the SDK reference's `WorkspaceSdk`→browser table now marks
  those rows delivered. **`checkout` is wired too**: the server already materializes full project state
  (`GET /projects/{id}/checkout` → `{ project, version }`), so `RepositoryEndpoint.checkout` + `WorkspaceHost.checkout`
  (fetch-then-open, or recover the local copy without clobbering pending edits) + `WorkspaceFacade.checkout` complete the
  fresh-open path with no server change. It is **proven live**: the real-browser exercise now opens the workspace with
  `checkout` (the engine is never handed the base) and, on the worker restart, `checkout` *recovers* the local
  workspace — 12/12 in real Chromium against the live server. **`share` is wired too** (`RepositoryEndpoint.share` +
  `WorkspaceHost.share` — create the project on the server from an initial state, then open it locally, refusing if a
  local copy already exists — + `WorkspaceFacade.share`); the real-browser exercise creates its project through
  `RepositoryEndpoint.share`. **`conflicts` / `resolve` are wired** — the one pair that needed a *new engine verb*: the
  transpiled `WorkspaceSession` now remembers the incoming span + decisions when a reconcile ABORTs on a hard conflict,
  so `conflicts()` surfaces the unresolved local-vs-incoming clusters and `resolve(policy)` re-merges that same span
  under a resolving policy (rebasing on a clean merge), threaded through `WorkspaceHost` and `WorkspaceFacade`.
  **`previewUpdate` is wired too** — a *dry-run* reconcile: `WorkspaceSession.previewIncoming` merges on a **copy** of
  the workspace (the live session is never mutated) so `WorkspaceHost.previewUpdate` / `WorkspaceFacade.previewUpdate`
  report what an update *would* do (status + conflict clusters + the would-be merged state) without touching local
  state, and — being read-only — without the write lock. All three are proven against the real transpiled engine by
  `parity/run-parity-conflicts.mjs` (18/18: preview is non-mutating, abort → inbox → resolve → cleared). The
  **workspace-registry cluster is wired too**: `WorkspaceHost.checkoutVersion` (open at a past version, guarding an
  existing local copy) + `WorkspaceHost.forget` (drop the snapshot + pending log + session) + their façade verbs, and a
  new `WorkspaceRegistry` — the cross-project catalog over the `WorkspaceStore` registry blob (`register`/`list`/`get`/
  `remove`) that realizes `WorkspaceSdk.list()`. Finally **`dir` is wired** — `WorkspaceFacade.dir()` wraps the working
  project in a read-only `WorkspaceDirectory` that navigates the element/reference graph (`all` / `node` / `children` /
  `roots` / `subtree`, cycle-guarded); the neutral wire model carries references uniformly (no containment flag), so the
  directory navigates the reference graph itself. **With `dir`, the entire `WorkspaceSdk` verb surface is delivered in
  the browser** — share, checkout, checkoutVersion, use/open, edit, previewUpdate, update, conflicts, resolve, commit,
  sync, forget, list, and dir — nothing outstanding.
- **Phase 5 — the sidecar host and native-packaging recipe are built and verified, the Linux installer build has been run, and the signed mac/win builds are wired as a CI workflow; only the code-signing certificates remain to be supplied.** The web-tech desktop
  route (Option D) needs no J2CL — it runs the *real* Java server as a loopback sidecar and points `@emf-vellum/client` at
  it, so `@emf-vellum/desktop` (`vellum-desktop/`) is the framework-neutral host that landed: `LocalVellumServer` (the
  TypeScript counterpart of the RCP `LocalServerController`) allocates a free `127.0.0.1` port, launches the standalone
  [`vellum-server`](../../repository-dist) dist with the matching `VELLUM_*` env (`VELLUM_REPOSITORY_PORT`, `VELLUM_USERS`,
  `VELLUM_ALLOWED_ORIGINS`), waits for it to answer HTTP (`httpReadyProbe` — any status ⇒ up; a crash-before-ready
  rejects with `ServerExitedError`), and tears it down on exit. `startLocalVellum` returns a **logged-in** `VellumClient`
  at the loopback base URL — the "zero engine port" path proven end to end. `runDesktopApp` over a shell-neutral
  `DesktopHost` seam (with an `electronHost` adapter) starts the sidecar and stops it on quit — the bundled SPA being the
  phase-4 [`vellum-example-spa`](../../vellum-example-spa) built for production. **The sidecar serves the SPA itself**, at
  `/` off the same origin as the API (`VELLUM_UI_DIR` → the server's `StaticSite` fallback), so the shell loads the
  renderer from the server's own origin — one origin for UI + API, no CORS, no cross-origin handoff. This is what makes
  the SPA's absolute asset paths and its offline-engine Web Worker's secure context (OPFS) work: a `file://` load
  resolves absolute `/assets` + `/engine` paths against the filesystem root and denies the worker a secure context, so
  it could not boot the engine at all. (A dev shell can still point at a Vite dev server cross-origin via an explicit
  `uiUrl` + the `?vellumBase=…` handoff + `VELLUM_ALLOWED_ORIGINS`.) The sidecar is also reaped on a hard shell crash:
  it is launched with `VELLUM_PARENT_PID` = the shell main's PID, so the Java node's parent-death watchdog self-exits if
  the shell dies without a clean `stop()`, never orphaning a server on the loopback port. Every seam (port scan, process
  spawn, readiness probe, shell host) is injectable, so 32 vitest cases (all fakes; no real server or Electron) are green
  — typecheck clean, `tsc` build produces `dist/`. The **native-packaging recipe is in place and has been run on Linux**:
  `packaging.ts` resolves the bundled JRE / server dist / SPA under `process.resourcesPath` (`resources/{jre,server,ui}`)
  and assembles the runner config — launching the bundled JRE against the dist's `lib/*` classpath (`ServerLauncher`, no
  shell) with `VELLUM_UI_DIR` pointed at the bundled `ui/` so the server serves the SPA at `/`, and the shell loads it
  from the server origin; `electron-main.ts` is the Electron entry (electron loaded via
  `createRequire` so the package stays dependency-free); `scripts/stage-resources.mjs` stages the three payloads; and
  `electron-builder.yml` declares the per-OS targets (dmg/zip, nsis, AppImage/deb), placing the staged payloads at
  `process.resourcesPath` via `extraResources` and pointing Electron at `dist/electron-main.js` via `extraMetadata.main`.
  The resolution/staging logic is unit-tested (9 cases). **The Linux installer build has now been produced end to end**
  (`electron + electron-builder` are pinned devDependencies): `npm run package -- --linux` stages a **trimmed `jlink`
  runtime** (`java.se` + the jdk crypto/reflection/http modules the server touches, ~58 MB) plus the server dist and the
  SPA, then emits `Vellum-<version>.AppImage` (~150 MB) and `Vellum-<version>.deb` (~113 MB), each carrying
  `resources/{jre,server,ui}` exactly where `resolveBundledResources()` looks. Verified: the packaged layout resolves
  through the runtime seam, and the bundled JRE launches the *real* server from the unpacked app
  (`resources/jre/bin/java -cp resources/server/lib/* ServerLauncher` → *Vellum node up*, HTTP `401` pre-login). **The
  signed macOS/Windows builds are wired** as the `desktop-installers` GitHub Actions workflow
  (`.github/workflows/desktop-installers.yml`): a `macos`/`windows`/`ubuntu` matrix that runs the identical pipeline on
  each OS (each `jlink`s its own native JRE — a jlink runtime can't be cross-linked, which is *why* the mac/win builds
  must run on their own OS) and signs from repository secrets — `MAC_CSC_LINK`/`WIN_CSC_LINK` for the code-signing
  identities, `APPLE_ID`/`APPLE_APP_SPECIFIC_PASSWORD`/`APPLE_TEAM_ID` for notarization (the `build/notarize.cjs`
  `afterSign` hook), with `build/entitlements.mac.plist` granting the hardened-runtime app the entitlements to host the
  bundled JVM. Signing is optional (unsigned when the secrets are absent), so the workflow is runnable before any
  certificate exists (it runs on manual dispatch only). The one input this repo cannot self-provide is the certificates
  themselves — a Developer-ID identity and an Authenticode cert — after which a manual run produces the signed,
  notarized installers.

### Phase 2 transpile plan (slice-by-slice, with status)

The engine transpile is the highest-risk, highest-cost step; it is planned as discrete, independently-verifiable slices
rather than one leap. **All six slices are done.** Slice 4's language wall is cleared and its bounded JRE-emulation port
is complete — the real core transpiles Java 17 through the KIE plugin (finding below) and links under Closure `ADVANCED`;
slice 5's Web-Worker runtime is filled by the transpiled engine (the `mergecore.worker.ts` entry over the real
OPFS/IndexedDB stores); and **slice 6's merge-algebra parity gate is green through every runtime layer** (19/19), with
the whole loop additionally exercised in real Chromium against a live server (12/12). Slice by slice:

1. **The second seam — `ProjectSpace` durability. (done, 2.2 + 2.3)** `ProjectSpace` persists its crash-recoverable
   pending-op log through the portable `PendingLog` interface (with a `PendingLogHeader` value); `FilePendingLog`
   (wrapping `DurablePendingLog` + `Header`) is the filesystem impl; `enableDurability(PendingLog)` /
   `recover(PendingLog, base)` are the portable entries (2.2). The **browser store landed** (2.3, `vellum-client-web`):
   `OpfsPendingLogStore` over an **OPFS synchronous access handle** — the byte-level, worker-only durable log the
   transpiled `PendingLog` adapter drives (with `MemoryPendingLogStore` for tests). Record framing matches
   `DurablePendingLog` (length-prefixed, torn-tail-safe).
   *Design note — why OPFS, not IndexedDB:* the seam is **synchronous** (`append` durable before it returns), and
   IndexedDB is asynchronous-only, so it cannot back this log; the OPFS sync access handle (worker-only) is the
   browser's `FileChannel` equivalent and the correct fit. IndexedDB is reserved for the coarser, async `WorkspaceStore`
   snapshot/registry layer that crosses the worker boundary anyway.
2. **The browser `WorkspaceStore`. (done, 2.4)** `IndexedDbWorkspaceStore` (`vellum-client-web`) persists the workspace
   registry and per-project base-state snapshots in **IndexedDB** (with `MemoryWorkspaceStore` for tests). Blobs are
   opaque — the transpiled engine owns `Workspace`/`Project` serialization. IndexedDB (async) fits this coarse layer,
   as opposed to the synchronous pending log's OPFS handle. The engine bridges its synchronous `Workspace` view by
   holding the registry in memory and flushing to this store at checkpoints.
3. **`RepositoryEndpoint` over `fetch`. (done, 2.5)** The sync transport seam
   (`repository-core/.../api/RepositoryEndpoint.java`, 5 methods) has a browser client (`RepositoryEndpoint` in
   `vellum-client-web`, on `client.endpoint`) over the phase-1 `VellumTransport`/`fetch`, speaking the same JSON/HTTP
   contract as `RepositoryHttpClient`: commit / headOf / getChanges / acquireLock / releaseLock, with the sync error
   statuses (409/422/423/413) mapped to typed errors. Operation-bearing payloads are opaque `WireCodec` wire values the
   transpiled engine produces/consumes. **Both commit encodings are now done**: the buffered single-JSON-body path
   (`POST /commit`), and the **NDJSON streaming path** (`POST /commit-stream`) that `commit()` auto-selects at or above
   `DEFAULT_STREAM_THRESHOLD` (1024) operations — one header line (`{ expectedBase, log }`) then one operation per line,
   `Content-Type: application/x-ndjson`, **byte-identical to the desktop `RepositoryHttpClient`'s stream** — so the
   server parses a large change package incrementally under its op cap instead of holding it as one tree. It rides the
   full stack for free: `WorkspaceHost.commit` passes the engine's change package to `endpoint.commit`, which routes by
   the operation count. (A new `VellumTransport.requestRaw` sends the pre-encoded NDJSON body reusing the same
   session/correlation/idempotency headers + typed-error mapping.) 5 endpoint tests (auto-route by size, exact NDJSON
   body, `forceStream`, opaque-package fallback, 409→`ConflictError`) green, and the real-browser live-server exercise
   now forces one `commit-stream` against the running server (a proof a fake `fetch` cannot give).
4. **Toolchain. (done via exit (a); the bounded emulation port is complete in `vellum-engine-mergecore`, 2.6)** The `vellum-engine-web` module is **scaffolded**: its
   pom configures the transpile of `repository-core` + the browser-relevant subset of
   `repository-client`/`repository-clientkit` + `repository-clientkit-jsonld` (excluding `server/*`/`net/*`/`realtime/*`),
   and the `com.humanfactor.emf.repository.web` package holds the JsInterop entry (`VellumEngine`) and the three seam
   bridges to the `vellum-client-web` stores — with `BridgedPendingLog` the concrete sync-to-sync example. It is opt-in
   via the root `web-engine` profile (kept out of the default reactor).
   **First transpile — result:** running `mvn -Pweb-engine -pl vellum-engine-web -am package` established that the
   Maven J2CL route (the Vertispan `j2cl-maven-plugin`, which was previously assumed Bazel-gated) **is reachable and
   runs** here: `0.22.0` and the Closure compiler + JRE-emulation bundles download through the agent proxy from Maven
   Central, the four reactor deps build as the transpile inputs, and the plugin enters its transpile step. It then aborts
   at **one wall**: the frontend parses at **`-source 8`** and rejects the Java 17 language level `repository-core` uses —
   32 errors (records, pattern-matching `instanceof`, switch expressions/rules, private interface methods) — and the
   `build` goal has **no input source-level parameter** (only `compilationLevel` / `languageOut` / `enableSourcemaps`),
   so configuration cannot raise it. The gate is therefore a *diagnosed* toolchain limit with two real exits: **(a)** a
   J2CL frontend that accepts source 17 (newer than the Maven-plugin route's newest `0.22.0` — i.e. J2CL's Bazel
   distribution or a locally-built newer plugin), or **(b)** a Java-8-level source set for the transpiled subset (a
   split of the shared core, since down-leveling it wholesale is an undesirable regression). Bundle size is budgeted and
   measured once one of these produces a bundle; Option B (native TS port) stays the documented fallback if the cost
   proves unacceptable.
   **Exit (b) — probed (`vellum-engine-proto`, opt-in `web-engine-proto` profile).** A self-contained Java-8 rewrite of a
   representative merge-core slice (the `OppositeReservations` opposite-endpoint conflict logic + its `Conflict` /
   `Severity` / operation-model cluster, 16 classes) **transpiles green** through the *same* `j2cl-maven-plugin:0.22.0`
   that rejects the real core — `BUILD SUCCESS`, JS emitted for every class including the record-derived
   `OppositeReservations$Claim`. So exit (b) is *feasible*, and the [prototype README](../../vellum-engine-proto/README.md)
   prices it: the per-idiom rewrite is mechanical (record → final class, `instanceof` pattern binding → cast, switch
   expression → classic switch, private interface method → static helper), but the scale is real (81 records across 49
   files, ~120 pattern-match sites in `repository-core` alone) and the *architectural* cost has no free option —
   down-levelling in place regresses the shared modern core, while a parallel Java-8 source set incurs a standing
   byte-parity sync tax on every future merge-core change. Net: **exit (a) is preferable wherever a Java-17-capable J2CL
   is attainable** (zero source changes, parity by construction); exit (b) is the proven-viable fallback with a budgeted
   maintenance cost.
   **Exit (a) — investigated and adopted (the pom now uses it).** The Vertispan `com.vertispan.j2cl` line tops out at
   `0.22.0`, but it is not the only Maven J2CL route: the actively-maintained continuation is
   **`org.kie.j2cl.tools:j2cl-maven-plugin`** (the KIE / Drools team), at **`0.23.8`** with transpiler **`v20260527-1`**
   (≈3 years newer), both on Maven Central and reachable through the proxy here. Two builds settle it: a Java-17 probe
   with all four idioms (record, pattern match, switch expression, private interface method) **transpiles green** through
   KIE `0.23.8`; and the **real `repository-core`, re-run with the KIE plugin, produces zero `-source 8` errors — every
   record/pattern-match/switch is accepted with no source change.** The build then stops at the *ordinary* J2CL
   JRE-emulation wall — **29 errors across 11 files**, all `cannot find symbol` / `org.slf4j does not exist`, in two clean
   buckets: (i) classes that were always meant to be excluded (SLF4J logging, PBKDF2/post-quantum crypto, `System.getenv`
   host config — the same category as `server/*`/`net/*`/`realtime/*`, removed by turning on `excludedPaths`), and (ii) a
   tiny set of real gaps in the genuine transpiled surface — essentially `Stream.toList()` (Java 16, in `Merger` /
   `CreateDeleteOperation` / `ConflictResult` → `collect(Collectors.toList())`) and one `String.format` in `Json`. So
   **exit (a) wins**: the language wall is gone for free (`vellum-engine-web/pom.xml` now points at KIE `0.23.8`), and
   phase 2.6's remaining work is the *bounded, ordinary* J2CL port — not exit (b)'s shared-core regression. The exit-(b)
   prototype stands as the priced fallback.
   **Realized (`vellum-engine-mergecore`).** The bounded port is **done**, as a sibling module that curates the
   browser-safe closure by *copying* it into a generated source root (rather than `excludedPaths` on the whole core), so
   the transpiled set is self-contained and the real sources stay the single source of truth. It transpiles the merge
   core **and** the `ProjectSpace`/`SynchronizationController` sync engine (167 classes), **links under Closure
   `ADVANCED`**, and passes its parity gate (slice 6). The emulation gaps the link surfaced beyond `Stream.toList` /
   `String.format` — `java.time.Instant`, `java.util.UUID`, `java.util.concurrent.CopyOnWriteArrayList`, the binary
   `java.io` stream codec — are closed with `…web.emu` browser emulations (token-swapped into the copy) plus
   `@GwtIncompatible` on host-only members. See the [module README](../../vellum-engine-mergecore/README.md).
5. **Runtime. (built + wired to the transpiled engine, 2.7)** Sync/merge/persistence run in a **Web Worker**; **Web
   Locks** enforce one writer per workspace across tabs. The runtime is in `vellum-client-web/src/runtime`:
   `WorkspaceClient` (the main-thread Promise-RPC proxy), `serveEngine` (the worker message loop, taking the workspace
   write lock on mutating methods), and `withWorkspaceWriteLock` over `navigator.locks`. The `EngineHost` is now
   **filled by the transpiled engine**: `engine.ts` (`createMergeCoreEngine` / `resolveMergeCoreBundle`) adapts the
   transpiled `vellum.MergeCoreBundle` to the host's by-name method table, marshalling the `WireCodec` JSON across the
   boundary, and `worker.ts` (`startMergeCoreWorker`) serves it with `merge` under the write lock. The real worker entry
   is `importScripts('mergecore.js')` → `startMergeCoreWorker({ endpoint: endpointFromWorker(self), bundle:
   resolveMergeCoreBundle(self.goog) })`. This is proven end to end: the client-web vitest suite runs the real runtime
   over a faithful fake bundle, and `vellum-engine-mergecore/parity/run-parity-worker.mjs` drives the **real transpiled
   engine** through the main↔worker RPC channel under the write lock — all 19 golden fixtures agree, each merged behind
   the boundary while holding `vellum:writer:parity`. The verb set is now the **full stateful sync loop**, not just
   `merge` / `maxSeverity`: `MergeCoreBundle.openSession` returns a `WorkspaceSession` over the real `ProjectSpace` +
   `Merger` (`recordAll`, `applyIncoming` with rebase-on-`MERGED`, `changePackageJson` emitting the `WireCodec` commit
   envelope, `markCommitted`, `revert`), and `WorkspaceHost` drives that synchronous engine around the async
   `IndexedDbWorkspaceStore` snapshot store + `OpfsPendingLogStore` (an OPFS sync handle, worker-only) + `fetch`
   `RepositoryEndpoint` — `open` / `record` / `update` / `commit`, with reopen replaying the persisted pending log onto
   the snapshot for crash recovery. `run-parity-session.mjs` and `run-parity-store.mjs` drive the real transpiled engine
   through both loops (session verbs; store-backed commit envelope + crash-recovery reopen), and the real browser worker
   entry (`mergecore.worker.ts`) is exercised end to end in the real-browser gate below.
6. **Parity gate. (green against the transpiled engine, 2.8)** The exit bar is unchanged: the transpiled engine proves
   byte-for-byte agreement with the server-validated Java merge — the property that makes transpilation (Option C) worth
   its cost over a hand-written port. The **merge-algebra corpus and its runner exist**: `MergeParityFixturesTest` (Java)
   emits golden fixtures from the real `Merger` via `WireCodec` (a base set, broadened by `HarvestParityFixturesTest` from
   the EMFStore harvest catalog), and `runMergeParity` (JS) replays them against an engine under test. **That engine is
   now the J2CL-transpiled merge core:** `vellum-engine-mergecore/parity/run-parity.mjs` loads the transpiled
   `BUNDLE_JAR` bundle into a Node `vm` and runs all 19 fixtures through `MergeCoreBundle.mergeJson` — **19/19 agree with
   the Java goldens.** The parity gate now runs green through **every runtime layer**: the bare bundle (`run-parity`),
   the main↔worker RPC boundary under the write lock (`run-parity-worker`), the stateful session verbs
   (`run-parity-session`), and the store-backed host with its `WireCodec` commit envelope and crash-recovery reopen
   (`run-parity-store`) — all 19/19. And the whole loop is additionally exercised in **real Chromium against a live
   server** (`vellum-client-web/e2e/run-live-loop.mjs`): the transpiled engine in a real Web Worker over real OPFS +
   IndexedDB commits to the standalone `vellum-server` (buffered **and** a forced NDJSON `commit-stream` the live server
   accepts) and recovers an uncommitted edit across a worker restart — 12/12 checks, the one proof the Node harnesses
   cannot give. The corpus was **broadened from 12 to 19** with the hard cases
   the recon/torture work surfaced: concurrent double-delete convergence, delete-vs-reference across all three policy
   arms (abort / prefer-local / prefer-incoming), an idempotent concurrent edit that must *not* hard-conflict, plus the
   two op families that previously had **no parity coverage** — `MultiAttributeOperation` (multi-valued attribute:
   set-union automerge) and `FeatureMapOperation` (feature map: concurrent datatype adds reconciled, and a ref entry
   whose target is concurrently deleted aborts as a hard conflict). **Every operation family the merge core defines —
   attribute, single-reference, multi-reference, create/delete, multi-attribute, and feature-map — now has
   transpile-parity coverage.** All 19 agree byte-for-byte through every layer, so the transpiled engine reproduces
   these cases too; the corpus can be broadened further from the randomized torture regressions as needed. Applying the
   Java offline **torture harness** to the browser tier — the substrate tiers, the shared-workload differential oracle,
   and the browser-specific determinism/concurrency considerations — is worked through in the design note
   [`spa-offline-torture-test-harness.md`](../design/spa-offline-torture-test-harness.md), and its first tier is built:
   **the engine-soak tier** ([`vellum-client-web/torture/`](../../vellum-client-web/torture/)) runs N real `WorkspaceHost` actors over
   in-memory stores + the transpiled engine against one shared in-memory server with genuine optimistic-commit / linear
   version semantics, under a seeded logical scheduler (diverge → contend → drain), with adversarial delete-vs-reference /
   double-delete and mid-edit crash + durable-recovery axes, against a server that **validates every change package**
   (finding #1 — a commit is rejected if the package would dangle a reference or duplicate a target at head, so
   referential integrity holds at each commit, not only at the converged head). Its oracle now mirrors the Java
   `ConvergenceOracle` in full: convergence (semantic value equality) + referential integrity + reference uniqueness,
   plus the algebra/detector layers driven directly over the transpiled engine — serial-replay reference,
   reverse-cancellation, INV-1, the algebra axiom `(o⁻¹)⁻¹ = o`, and detector self-agreement. Three op-level primitives
   were added to the `@JsType` `MergeCoreBundle` to expose that surface to JS — `applyOps` / `reverseOps` /
   `conflictSeverity` — so those checks run the same server-validated algebra and conflict detector, transpiled; 19
   default scenarios + a soak all green and deterministic, with the parity gate still 19/19 across all five harnesses
   after the bundle grew. A captured plan **replays deterministically** and a delta-debugger (`ddmin`) shrinks a failure
   to a minimal reproducer — the design note's mechanism for diagnosing a future non-deterministic real-browser (browser-storage/multi-process)
   failure back in this tier — self-tested against a planted finding-#1 fault that reduces from a ~70-step plan to a
   single offending edit. A dedicated **mid-commit crash** scenario (the server accepts a commit but the ack is lost,
   then the client crashes and recovers) asserts **idempotent** recovery — and building it surfaced and fixed a real
   engine gap: the merge's rerecord left a single-valued *no-op* (`old == new`) in the merged pending, which re-committed
   as a redundant empty version. The fix extends `MergeRerecord`'s no-op elision (already covering double-removes and
   set-union adds) to attribute / single-reference / map ops, in the **shared merge core** — so desktop/CLI gain the same
   idempotent recovery; one parity golden's `mergedPending` shrank to `[]`, and the parity gate stays 19/19. **the browser-storage tier — the real-browser tier — is built too**
   ([`vellum-client-web/e2e/run-browser-storage.mjs`](../../vellum-client-web/e2e/run-browser-storage.mjs), over the shared live-browser
   `harness.mjs` the single-actor `run-live-loop.mjs` now also uses): the engine-soak spine run over the real browser substrate —
   OPFS + IndexedDB + Web Workers + the Web Locks single-writer — against a live server, scaling the single-actor
   exercise to several actors across workers, pages, and contexts. Three checks (16/16, stable): **multi-user
   convergence** (two isolated-context users diverge offline then contend commits against the live server, rebasing to
   one head that carries both edits); **cross-tab shared-store recovery** (two tabs of one context hand a workspace
   across shared OPFS + IndexedDB — recover, no clobber — under one `vellum:writer:{projectId}` lock identity); and the
   **simultaneous multi-tab race** — two *live* workers on one workspace at once, where the second is refused with a
   **typed `WorkspaceBusyError`** rather than an opaque OPFS `NoModificationAllowedError`, the holder keeps working, and
   the second is admitted once it releases. OPFS sync-access handles are exclusive per file per origin, so single-writer
   is enforced at the storage layer; the client now surfaces that as a first-class, catchable contract
   (`pending/opfs.ts` classifies the contention and raises the typed error; its kind survives the worker boundary; a
   unit test + the browser-storage check pin it). A **gated N-user soak** (`run-browser-storage.mjs --soak`) scales the multi-user convergence
   oracle to N isolated-context users × R rounds against the live server (19/19 with the soak). **the multi-process tier** — the final
   tier ([`run-multi-process.mjs`](../../vellum-client-web/e2e/run-multi-process.mjs)) — runs each user in a **separate Chromium process** (its
   own OPFS/IndexedDB + event loop, sharing only the live server) and asserts the same cross-process convergence, so the
   ladder **engine-soak (deterministic, shrinkable) → browser-storage (real browser, multi-context) → multi-process (multi-process)** is complete. The one
   remaining torture item is inherently non-deterministic (racing two live tabs with a mid-commit reload, shrinkable back
   in engine-soak). **Exactly-once commit recovery is now wired end-to-end:** the server dedup (`RepositoryService` +
   `InMemoryCommitTokenStore`) and the HTTP `X-Idempotency-Key` header were already in place, and the browser
   `WorkspaceHost` now mints a durable idempotency token per commit batch (spec §14.3) — write-ahead in the pending-log
   header, reused across retries + restarts, cleared on a confirmed commit, and normalized away when it lingers over
   empty pending — mirroring the desktop `ProjectSpace` / `SynchronizationController`. The live E2E proves it against the
   real server (a retry with the same key de-duplicates to the same version without advancing the head), so exactly-once
   now holds for *all* op types, not just the no-op-elidable cases the merge normalizer covers.

## References

- ADR 0004 / 0006 / 0011 / 0012 / 0014 (above) — the seams, offline-first runtime, façade, model family, and neutral
  content-type this builds on.
- `repository-clientkit-jsonld` — the EMF-free browser model layer (`JsonLdDocument`, Rubric).
- `repository-clientkit-testkit` — the conformance contracts used as the browser parity gate.
- `repository-core/.../api/RepositoryEndpoint.java`, `repository-client/.../workspace/WorkspaceStore.java` — the two
  seams a browser implements; the latter's key is now the opaque `String` `ProjectSpaceHandle.stateKey` (phase 2.1).
- `repository-client/.../client/PendingLog.java` — the portable durable pending-op log seam (`FilePendingLog` = the
  filesystem impl); `ProjectSpace.enableDurability(PendingLog)`/`recover(PendingLog, …)` are the browser entries (2.2).
- `vellum-client-web/` — the `@emf-vellum/client` TypeScript SDK; `vellum-react-web/` — the `@emf-vellum/react` bindings;
  `vellum-svelte-web/` — the `@emf-vellum/svelte` bindings; `vellum-vue-web/` — the `@emf-vellum/vue` bindings.
- `docs/vellum-web-sdk-reference.md` — the Web SDK reference, mirroring the `WorkspaceSdk` surface.
- `AdminHttpServer` / `EditViewHttpServer` — the in-repo CORS + OPTIONS template for phase 0.
