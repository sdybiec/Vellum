# Real-browser + live-server exercises

The one thing the Node parity harnesses can't verify: the J2CL-transpiled offline engine running in a **real browser
JS engine**, over **real browser storage** (an OPFS sync-access pending log + an IndexedDB snapshot store), driving the
full loop against a **real Vellum server** — including a commit the server actually accepts. This is the end-to-end proof
that closes ADR 0015 phase 2.

> **Every runner in this directory now runs in CI on every pull request** (`.github/workflows/browser-e2e.yml`):
> Tiers WB and WC, the four conformance contract bindings, and the five SPA-through-the-UI exercises. All of them
> were once assumed to cost "minutes to tens of minutes"; measured, they run between 4 s and 34 s. There was no
> trade-off being preserved — only a number nobody had checked.

All the runners share the {@link ./harness.mjs} scaffolding (build assets → launch the real server → serve one origin →
Chromium), in four families:

- **Engine-direct** — drive the transpiled `WorkspaceHost`/facade straight: `run-live-loop.mjs` (the single-actor
  exercise, below), `run-project-settings.mjs` (a project's reserved settings model, docs/design/reserved-settings-model.md:
  a settings conflict left to nobody but a revert, committed rules in force, the server's two settings rules), `run-model-upgrade.mjs` (the live server upgrades a project's metamodel under two
  workspaces, docs/design/clients-across-a-model-upgrade.md: one reloads itself, one keeps its edit; its server is the
  packaged one run through `UpgradableServer.java`, which registers a migration), `run-wb.mjs` (**Tier WB** — multi-actor over OPFS/IndexedDB/workers, see
  [Tier WB](#tier-wb--multi-actor-real-browser-torture)), and `run-wc.mjs` (**Tier WC** — separate Chromium processes).
- **Operator console** — `run-operator-console.mjs`: the server's own admin page (`admin-ui.html`) on the admin port,
  closing and opening a project and previewing and running a model upgrade, over the same `UpgradableServer.java`.
- **Example SPA (through its UI)** — `run-spa-live.mjs` (proxy) and `run-spa-server-ui.mjs` (server-serves-UI), plus the
  multi-client `run-spa-two-client.mjs` (live auto-update), `run-spa-conflict.mjs` (same-attribute conflict), and
  `run-spa-presence.mjs` (two-user "also here" peer visibility).
- **Framework adapters** — `run-adapters-live.mjs` drives the Svelte + Vue **offline** bindings against the real engine,
  and `run-adapters-online.mjs` the **online** ones (catalog / SSE / presence) against the real server
  ([below](#framework-adapters-run-adapters-livemjs)).
- **Client-over-HTTP** — no engine and no UI, just `@emf-vellum/client` against the live server:
  `run-endpoint-contract.mjs` (the sync-endpoint conformance contract, the live half of a TCK the in-memory server
  runs too — see [below](#endpoint-conformance-contract-run-endpoint-contractmjs)),
  `run-gateway-contract.mjs` (the same for the project-administration gateways — see
  [below](#gateway-conformance-contract-run-gateway-contractmjs)), `run-blob-contract.mjs` (the blob transport
  attachments travel over — see [below](#blob-conformance-contract-run-blob-contractmjs)), and `run-tags.mjs` (the
  tag write path).

Every runner has a named npm script (see [Run](#run)).

`run-live-loop.mjs`:

1. builds the browser assets (the merge-core bundle is a Maven prerequisite; the worker + `live-loop.browser.ts` are
   esbuilt to classic IIFE here — the worker `importScripts()`es the goog bundles, so it must be a classic worker);
2. launches the standalone `vellum-server` on a loopback port;
3. serves the assets and reverse-proxies the JSON API from **one origin**, so the browser is same-origin (no CORS);
4. drives real Chromium through `live-loop.browser.ts`: `login` over `fetch` + **`RepositoryEndpoint.share`** to create
   the project (main thread, so the browser stores stay clean), then the typed `WorkspaceFacade` over a `WorkspaceHost`
   in a real Web Worker (`connectMergeCoreWorker`) over the real `OpfsPendingLogStore` + `IndexedDbWorkspaceStore` +
   `fetch` `RepositoryEndpoint` — **`checkout` from the live server** (materialize its state; the engine is *not* handed
   the base) → `edit` → **commit to the live server** → `update`, then a worker restart where `checkout` **recovers**
   the local workspace;
5. asserts 19 checks: `share` created the project; `checkout` materialized the shared version + the server's state; the
   commit is accepted and advances the server head; `update` is up-to-date; an *uncommitted* edit survives the worker
   restart over the same OPFS + IndexedDB (checkout-recover, no clobber), with the base version persisted; an NDJSON
   streaming commit is accepted; a commit retried with the same `X-Idempotency-Key` de-duplicates to the same
   version without advancing the head (exactly-once, spec §14.3); and the commit-first **`commitWithRebase`** loop,
   driven from a genuinely stale base (the head advanced out of band), rides a real HTTP 409 → reconcile (PreferLocal) →
   retry to land `phase: "commit"` COMMITTED on the live head, rebasing the local base and clearing pending (spec §7.1).

## Run

These exercises run against two **prebuilt** Maven artifacts — the standalone server dist and the transpiled
merge-core bundle. Neither is rebuilt by `npm test`, so both go stale the moment you touch the Java sources behind
them, and a stale one does not announce itself: a browser calling a route the running server predates reports
`no route: POST /projects/…/branches`, which reads as a client bug. Every harness therefore checks freshness before
it starts and **fails** with the artifact, the source file that outdates it, and the command that fixes it. Missing
still skips; stale is a hard error, because a stale artifact produces a result that looks real. Set
`VELLUM_SKIP_FRESHNESS=1` to downgrade it to a warning when running an old server against a new client on
purpose. The engine-bundle half of the check lives in `vellum-engine-mergecore/parity/freshness.mjs` and is
enforced by the bundle loader, so the Node torture tier and the five parity harnesses are covered too — they
load the engine through the same function and cannot obtain it without being current.

```bash
# prerequisites (rebuild whenever the Java sources behind them change):
mvn -pl repository-dist -am package                                   # the standalone server dist
mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore package        # the transpiled merge-core bundle
cd vellum-client-web/e2e && npm install                               # playwright + esbuild (reuses a pre-installed Chromium)

npm test                    # single-actor loop → "real-browser live-server exercise: 19/19 checks pass ✓"
npm run test:wb             # Tier WB fast path → "Tier-WB real-browser torture: 34/34 checks pass ✓"
npm run test:wb:soak        # + the N-user soak (WB_SOAK_USERS=4, WB_SOAK_ROUNDS=3 by default) → 43/43
npm run test:wc             # Tier WC (2 separate Chromium processes) → "Tier-WC multi-browser torture: 22/22 checks pass ✓"
npm run test:wc:soak        # + WC_USERS browser processes (default 3) → 22/22
npm run test:tags           # tag write path against a live server → "7/7 checks pass ✓"
npm run test:project-settings  # a project's reserved settings model, live → "18/18 checks pass ✓"
npm run test:endpoint-contract  # the sync-endpoint TCK against live RepositoryEndpoint → "33/33 ✓"
npm run test:gateway-contract   # the gateway TCK (catalog / ACL / history) against a live server → "27/27 ✓"
npm run test:blob-contract      # the blob-transport TCK (attachments) against a live server → "9/9 ✓"
npm run test:spa            # SPA offline editor through its UI (proxy) → "example-SPA offline-editor exercise: 2/2 ✓"
npm run test:spa:server-ui  # the server-serves-UI / packaged-desktop model → "server-serves-UI exercise: 4/4 ✓"
npm run test:spa:two-client # two clients, live auto-update over SSE → "two-client live auto-update exercise: 5/5 ✓"
npm run test:spa:conflict   # two clients, same-attribute conflict → "two-client conflict exercise: 5/5 ✓"
npm run test:spa:presence   # two DIFFERENT users, "also here" peer visibility → "two-user presence exercise: 4/4 ✓"
npm run test:adapters         # Svelte + Vue OFFLINE bindings vs the real engine → "framework-adapter live exercise: 10/10 ✓"
npm run test:adapters:online  # Svelte + Vue ONLINE bindings (catalog/SSE/presence) → "framework-adapter online exercise: 6/6 ✓"
```

(`test:adapters` also needs the two adapter packages' installed deps — `npm --prefix ../../vellum-svelte-web install` and
`npm --prefix ../../vellum-vue-web install`; it self-skips if `svelte` / `vue` are absent.)

(The SPA runners need the SPA's installed deps too — `npm --prefix ../../vellum-example-spa install`.) Each runner can
still be invoked directly as `node <runner>.mjs`; the scripts above just make them discoverable via `npm run`.

The harness **skips** (exit 2, not a failure) if the server dist, the transpiled bundle, or a JDK is absent, printing
the command that produces each. It is opt-in — not wired into the default `vitest` suite, which has no browser or JDK.

**Attachments need `VELLUM_BLOB_DIR`.** The blob endpoints (`POST /blobs`, `GET /blobs/{hash}`) are routed only when
the server has a blob store, and the standalone server wires one only when `vellum.blob.dir` names a directory — so
a harness exercising `AttachmentService` must pass `serverEnv: { VELLUM_BLOB_DIR: <a temp dir> }` or every upload
comes back `no route: POST /blobs`. The default is deliberate: a server should not accept file bytes it has nowhere
durable to put.

## Endpoint conformance contract (`run-endpoint-contract.mjs`)

Every other runner here drives a *scenario*. This one drives a **contract**: `ENDPOINT_CONTRACT` from
[`vellum-testkit-web`](../../vellum-testkit-web/src/endpoint-checks.ts), the behavioural specification of the browser
sync seam, bound to the production `RepositoryEndpoint` over real HTTP. The same list runs under vitest against the
in-memory `MemoryVellumServer`. Two bindings of one list is the arrangement — the only arrangement — that can catch
the two implementations disagreeing, and the defect it was written for is exactly that: `RepositoryEndpoint` had no
`history` method at all while every fake in the suite had one, so the whole unit suite passed and no browser branch
verb worked against a real server.

The 31 checks cover the seam's verb surface (`share` / `checkout` / `checkoutVersion` / `headOf` / `getChanges` /
`commit` / `commitStream` / `branches` / `createBranch` / `history` / `acquireLock` / `releaseLock`, with a blunt
capability check first, since the motivating defect was a missing method rather than a wrong answer) and its state
transitions, in five groups:

- **the graph** — what `share` establishes, what `commit` advances, what a stale commit is refused *with*, whether
  `history` is a rooted first-parent chain, and whether the two reconstruction routes (`checkout` at head,
  `checkoutVersion` at that id) agree;
- **exactly-once (spec §14.3)** — a repeated `X-Idempotency-Key` replays the first receipt without advancing the head;
  it still replays after the head has moved *past its base*, which pins the guard ordering (token before base —
  reversed, a retry after a lost acknowledgement is rejected as stale, which is precisely the commit that already
  succeeded); and a fresh key on the same base is refused as stale, so the replay is provably the key's doing;
- **the streaming encoding (spec §3.2)** — a `commitStream` advances the head and carries its operations, is refused
  on a stale base like any other, and shares one idempotency key with the buffered path, so a client that streams by
  size and retries buffered does not double-apply. One check crosses `DEFAULT_STREAM_THRESHOLD` with a real
  1,040-operation package, so `commit`'s *auto-routing* is exercised end to end — proven by injection: truncating the
  NDJSON body by one line fails it with `expected 1040, got 1039`, which is also how we know the large commit takes
  the streaming path at all;
- **branches and merges (spec §6)** — `createBranch` forks where told *and* at the head when told nothing; two
  branches keep their own heads and their own first-parent chains, a span
  from the fork point carries only that branch's commits (what a merge reads), and a merge commit lands on its target
  without moving the branch it merged from, refused on a stale base like any other commit;
- **the `sync` lock (spec §7.3)** — exclusive to its owner and released to the next taker; re-acquirable by the
  holder (a renewal, not a deadlock); and blocking someone else's commit, which reaches the client as a
  `ConflictError` (409) rather than the `LockUnavailableError` (423) a contended `acquireLock` raises. Rejections are
  asserted by *kind*, not by message — the class name is the one thing about a failure that survives the wire, and it
  is what turned a missing-verb `TypeError` into a named failure instead of a false pass during fault injection.
- **how a refusal is typed** — a taken project id and a taken branch name are conflicts (409); a branch name, a
  version or a span that does not resolve is a bad request (400), *not* a conflict, because the two mean opposite
  things to a client: 409 is "reconcile and retry", 400 is "this can never succeed". The span check asserts both
  halves — an empty array is the right answer for a span of no commits, so a server that returned it for an
  unreachable one would be indistinguishable from "nothing changed", and a merge reading that commits the agreement.

  Every status here was read off a live server before the check was written; two of the guesses were wrong. Left
  out, and named in the contract as left out: 401/403 need an identity the in-memory server has no notion of (an
  unknown project is 403 rather than 404 on the live server, so as not to leak a project's existence); 402/429/503
  need server configuration a binding cannot arrange; 413 needs a body over the server's limit.

Contention needs someone else, so the server runs with **two users** and the browser logs in as both: `e2e` is the
subject, `ada` is the contender, and the binding grants `ada` `WRITER` on each project the contract shares (both the
lock and commit routes are WRITE-gated). A binding with one identity cannot reach a lock refusal at all, which is why
`EndpointSubject.contender` is required rather than optional.

The runner builds the testkit before it starts — the contract is the one artifact this tier consumes that the harness
does not build, so a stale copy would run an old list and report a green describing nothing in the tree — and refuses
a run whose check count does not match the contract's, or falls below a floor. A tier that only reports "n/n pass"
cannot tell you that n went down.

The list is kept honest by `vellum-testkit-web/test/endpoint-drift.test.ts`, which runs each check against a server
built to fail it — eleven near-misses, each asserting *which* check fails and what it says. Without that, a green run
here cannot tell "every implementation is correct" from "every assertion has been weakened".

```bash
npm run test:endpoint-contract   # → "endpoint contract (live RepositoryEndpoint, two sessions): 29/29 checks pass ✓"
```

**A limit, chosen rather than overlooked**: the merge checks prove a merge commit lands and moves only its target, not
that the second parent was *recorded* — `history` deliberately lifts only `id` and `previous` (the whole of
`VersionLink`, and all a fork-point computation reads), so `mergedFrom` is not observable through this seam. The Java
side pins it instead.

## Gateway conformance contract (`run-gateway-contract.mjs`)

`GATEWAY_CONTRACT` covers the browser's **other** HTTP surface — `RepositoryGateway`, `AclGateway` and
`HistoryGateway`: the project catalog, per-project metadata, role grants, version history and tags. (That the browser
has two HTTP surfaces is itself a recorded finding: `RepositoryEndpoint` serves the offline-sync loop, `gateways.ts`
serves project administration, and neither is authoritative over the other.)

**The axis differs from the endpoint contract, on purpose.** That one binds two *implementations* of the sync seam to
one list. There is only one browser implementation of these gateways, so this one binds one client to two *servers* —
the testkit's in-memory `vellumServerFetch` double, and a live Vellum server. What the pair pins is therefore the
**double**, against the thing it doubles.

That was the gap. `gateways.test.ts` exercises these same three classes against `mockFetch` — canned replies, written
by hand, never compared to a server — and the shared double was demonstrably fictional: `branches` answered a
hardcoded `["trunk"]` whatever the project had, `contentTypeOf` and `metamodelOf` answered `null` whatever `share`
recorded, a head lookup ignored the branch it was given, and ACL, tags and delete were not routed at all. Each is a
way for an app's own tests to be green against a server that never existed. A double nobody compares to the real
thing is a fixture with a network API.

The 18 checks: the catalog after a share and after a delete; `headOf` following a commit *and* resolving a named
branch; `branches` listing a fork; `contentType` / `metamodel` reading back what `share` recorded (and null when it
recorded nothing); `details` composing exactly what the individual reads report; delete requiring the project id as
confirmation and leaving the project alone when it does not match; the sharer becoming ADMIN; grant, re-grant and
revoke; the **last-admin invariant** in both its forms (revoke and demote), with the anti-vacuity pair that a
non-last ADMIN *can* be revoked; history oldest-first with parent links, authors, messages and operation counts;
and tags — the `name → version` map and the `tags` array on each history row, which are two projections of one fact
and must agree.

Every status and ordering was read off a running server before the check was written. Doing that found that
`HistoryGateway.history`'s own doc comment claimed *newest*-first when the server returns oldest-first; nothing acted
on it, but a caller reading `[0]` as the current version would have rendered the project's first commit as its
present state. The comment is fixed and the order is now pinned.

`vellum-testkit-web/test/gateway-drift.test.ts` keeps the list honest with eight faults — six of which are things
the double actually used to do.

```bash
npm run test:gateway-contract   # → "gateway contract (live server): 18/18 checks pass ✓"
```

## Blob conformance contract (`run-blob-contract.mjs`)

`BLOB_CONTRACT` covers the seam attachments travel over — `POST /blobs` and `GET /blobs/{hash}` (spec §14.6), as
`BlobTransport` presents them. Two implementations of one list, like the endpoint contract: `MemoryBlobStore` under
vitest, and the production `transportBlobs` over `fetch` here. It is the browser counterpart of the desktop kit's
`BlobTransportContract`, and asserts the same five things that one does — a round trip, deduplication, distinct
hashes, null for an absent hash, an empty blob — so both clients are held to one story about the same server.

Three checks have no Java counterpart, each for a browser-specific reason:

- **the hash the server files content under is the one the client computed.** `AttachmentService` records a `File`
  node's `blobHash` from `sha256Hex` locally — that is what makes an attachment referenceable with no network — and
  then uploads. If the server addressed the same bytes differently the reference would dangle silently, far from
  its cause. Because the fake computes it with the browser's Web Crypto digest and the live server computes it
  independently in Java, this check is a real agreement between two implementations rather than a tautology.
- **every byte value survives the round trip.** Attachments are arbitrary bytes, and a text-mode body or a UTF-8
  decode corrupts them invisibly on ASCII fixtures. All 256 values, compared byte for byte.
- **a blob larger than one buffer survives.** 256 KiB, varied content — a transport correct at eleven bytes and
  truncating at a quarter megabyte is what a chunking bug looks like.

**This needs `VELLUM_BLOB_DIR`**, which the runner sets to a fresh temp directory per run (fresh so the
deduplication checks observe deduplication rather than inherit it). Until that key existed the standalone server
wired no blob store at all, so the browser's whole attachment feature had no server to be held against — a
fake-only binding would have proved nothing about the pairing, which is the point of a contract bound twice.

`vellum-testkit-web/test/blob-drift.test.ts` keeps the list honest with five faults, every one of which returns a
plausible hash and a successful-looking upload: salted addressing, one hash for everything, an absent blob thrown
rather than returned as null, high bytes corrupted, and a large blob truncated.

```bash
npm run test:blob-contract   # → "blob contract (live transportBlobs): 9/9 checks pass ✓"
```

## Tier WB — multi-actor real-browser torture

`run-wb.mjs` is the browser-substrate torture tier (design note
[`spa-offline-torture-test-harness.md`](../../docs/design/spa-offline-torture-test-harness.md), build-order step 3): the
Node **Tier-WA** harness's *seed → diverge → contend → converge* spine, but run over the **real** browser substrate —
OPFS pending logs, IndexedDB snapshots, Web Workers, the Web Locks single-writer — against one live Vellum server. It
scales `run-live-loop.mjs` from one worker to several actors across workers, pages, and browser contexts. Four checks,
each exercising something the in-memory Node tier structurally cannot:

- **A — multi-user convergence.** Two independent users in two **isolated browser contexts** (each its own OPFS +
  IndexedDB) check out a shared base, diverge offline on different attributes, then contend their commits against the
  live server: user 2's first commit is stale, so it rebases (`update` merges user 1's edit) and retries. Both converge
  to one server head carrying **both** edits, and the two replicas are value-equal at that head — the live
  optimistic-commit loop run for real, concurrently.
- **B — cross-tab shared-store recovery + single-writer identity.** Two tabs (two pages of **one** context → shared
  OPFS + IndexedDB + Web Locks) over one workspace: tab 1 commits then closes; tab 2, a different page, opens the same
  workspace and its `checkout` **recovers the durable state tab 1 left in the shared stores** (not a re-fetch), then
  commits on top. Both edits reach the server head, and both tabs name the same writer lock (`vellum:writer:{projectId}`)
  — the browser-only single-writer identity that has no Java analog.
- **C — simultaneous multi-tab race, single-writer enforced with a typed error.** Two **live** workers on one workspace
  at once: while tab 1 holds the OPFS sync-access handle, tab 2's open is **refused with the typed `WorkspaceBusyError`**
  (`… already open in another tab or worker`) — not an opaque `NoModificationAllowedError` DOMException — because OPFS
  sync handles are exclusive per file per origin. The holding tab keeps working through the refusal; once it releases,
  the second tab opens and recovers the shared state. This makes the single-writer boundary a first-class, catchable
  contract: a second tab can branch on `WorkspaceBusyError` to open read-only or wait, rather than crash. (The error is
  raised in `pending/opfs.ts`, classified by `isExclusiveAccessError`, and its kind is preserved across the worker
  boundary by `connectMergeCoreWorker`; a unit test in `test/mergecore-worker.test.ts` pins both.)
- **D — two branches of one project, live at once.** A workspace is a *(project, branch)* pair, so two branches need
  their own snapshot slot, pending log, and writer lock. Trunk parks uncommitted work; a second live worker opens the
  same project on `feature` — which must be **admitted**, unlike check C's same-branch race — checks out the branch
  head without adopting trunk's parked edit, commits, and advances only the feature head, while trunk's work survives
  intact. When the three names collide nothing raises: `checkout` recovers the existing snapshot, so the second branch
  silently adopts the first's state and reports the branch you asked for while holding the other's work.

  This check found that, and two upstream defects that blocked it: the browser `RepositoryEndpoint` had **no `history`
  method at all**, and `WorkspaceHost`'s capability guard demanded `history` for *every* branching verb — so no browser
  branch verb worked against a real server, while every unit test passed on fakes that implemented all three. Checks
  A–C each hold one branch, which is why none of them could see any of it.

The **`--soak`** flag adds a gated N-user convergence soak (the design note's analog of `-Dvellum.torture=true`, off the
fast path): `WB_SOAK_USERS` (default 4) independent users, each in its own isolated context, each owning one attribute of
a shared element, run `WB_SOAK_ROUNDS` (default 3) rounds of edit-offline-then-contend against the live server. The
converged head must carry every user's latest value and all N real-browser replicas must be value-equal — the same
convergence oracle as check A, scaled up.

## Tier WC — multi-browser (separate processes)

`run-wc.mjs` is the final tier (design note build-order step 4): each user runs in a **separate Chromium process** — its
own OPFS/IndexedDB, its own event loop — sharing nothing with the others but the live Vellum server, so it is the
closest the harness gets to real independent clients (genuine OS-level concurrency and process isolation, where WB's
users are isolated *contexts* inside one browser process). The oracle is WB check A's, run across processes: N users check
out a shared base, diverge offline on distinct attributes, contend commits against the live server, drain, and the
converged head must carry every user's edit with all N cross-process replicas value-equal. 2 processes on the fast path;
`--soak` scales to `WC_USERS` (default 3).

**Deliberately deferred**: *racing* the two live tabs' commits with a mid-commit reload (rather than the clean
hold/refuse/release handshake WB check C asserts) — an inherently non-deterministic scenario (there is no reliable way to
terminate the worker precisely mid-commit-RPC) whose failures shrink back deterministically in Tier WA via the captured
seed + plan.

**Exactly-once commit recovery (now wired end-to-end).** `run-live-loop.mjs` proves the idempotency-token path against
the live server (spec §14.3): a commit retried with the same `X-Idempotency-Key` returns the already-committed version
and does **not** advance the head — so a commit whose ack was lost is de-duplicated, exactly-once, even for
*non-idempotent* operations that merge-elision cannot handle. The server-side dedup (`RepositoryService` +
`InMemoryCommitTokenStore`) and the HTTP header were already in place; the browser **`WorkspaceHost`** now mints a
durable token per commit batch (write-ahead in the pending-log header), reuses it across retries and restarts, and
clears it on a confirmed commit — mirroring the desktop `ProjectSpace` / `SynchronizationController` lifecycle. Its
five-part token lifecycle is unit-tested in `test/workspace-host.test.ts`. The same live exercise also drives the
**commit-first `commitWithRebase`** recovery loop (spec §7.1) from a genuinely stale base through a real HTTP 409 →
reconcile → retry: committing *before* reconciling is what makes the token dedup our own already-committed change before
an update could re-merge and double-apply a non-idempotent op — the ordering the desktop push path uses and the one the
Tier-WA torture harness proved is required.

## SPA offline editor (`run-spa-live.mjs`)

Where `run-live-loop.mjs` drives the engine directly, this drives the actual [`vellum-example-spa`](../../vellum-example-spa)
**through its UI**. It `vite build`s the SPA (which stages the transpiled engine bundles into `dist/engine/` via the
`vellum-engine` plugin), serves the built app from one origin that reverse-proxies the API to a live server, seeds a
Rubric project, then — in real Chromium — logs in, opens the project, edits a string attribute, and commits, asserting
the **live server head advanced with the edited value**. This is the end-to-end proof for the SPA's whole offline-editing
path: the Vite engine-bundle plugin, the classic engine Web Worker, `useEngineWorkspace` / `useWorkspace`, and the
commit-first `commitWithRebase` push. Same prerequisites as `run-live-loop.mjs`, plus the SPA's installed deps
(`npm --prefix vellum-example-spa install`); it self-skips (exit 0) if any are absent.

```bash
npm run test:spa   # → "example-SPA offline-editor exercise: 2/2 checks pass ✓"
```

`run-spa-server-ui.mjs` proves the **packaged-desktop model** (ADR 0015 phase 5): instead of a Node proxy, the **real
Vellum server** serves the built SPA at `/` off its own origin (`VELLUM_UI_DIR` → `StaticSite`), so UI and API share one
origin with no proxy and no CORS. Chromium loads the app from the server origin, logs in (the server field defaults to
that same origin), edits, and commits — proving the server's static-UI serving of the app + its ~4MB engine bundles, the
offline engine booting same-origin (OPFS in a secure context — neither of which a `file://` load allows), **and the "also
here" presence WebSocket connecting** (the server auto-selects Jetty and same-origin browser upgrades are allowed), since
the runner turns on the same realtime opt-ins (`VELLUM_EVENTS_ENABLED` + `VELLUM_PRESENCE_ENABLED`) the desktop enables.

```bash
npm run test:spa:server-ui   # → "server-serves-UI exercise: 4/4 checks pass ✓"
```

`run-spa-two-client.mjs` proves **live auto-update across two independent clients** (ADR 0015 phase 3/4) — the one thing
no single-client runner can show. Over the same server-serves-UI origin (with the version-event SSE stream on), Chromium
opens **two isolated browser contexts** — client A and client B, each its own OPFS + IndexedDB, so both offline engines
open without contending the single-writer lock. Both open the same project; once B's realtime stream is live (`● open`),
client A edits and commits through its offline editor, and client B — untouched — must **auto-advance**: its version-event
stream delivers A's commit, so its detail view re-fetches and its History shows `latest <A's head>` and its Head field
updates to that version, with no reload. This is the browser-tier counterpart of the RCP AutoUpdater, proven across two
real clients.

```bash
npm run test:spa:two-client   # → "two-client live auto-update exercise: 5/5 checks pass ✓"
```

`run-spa-conflict.mjs` makes the second client an **active writer that loses the race** — a same-attribute conflict
resolved through the UI. Both clients check out the same base and edit the **same** string attribute to different values
offline; client A commits first (its base is current), so the head advances to A's value; then client B commits, but B's
engine still sits at the stale base, so its first commit hits a **real HTTP 409** and the commit-first `commitWithRebase`
loop reconciles (PreferLocal re-records B's same-attribute edit against A's new base) and retries — landing B's value on
top. The converged head carries **B's value** at a version above A's: the production optimistic-push path (spec §7.1)
resolving a real conflict across two browser UIs, the live counterpart of the Tier-WA/WB proofs.

```bash
npm run test:spa:conflict   # → "two-client conflict exercise: 5/5 checks pass ✓"
```

## Framework adapters (`run-adapters-live.mjs`)

The example SPA proves `@emf-vellum/react`'s offline-editing binding in a real browser; this closes the same gap for the
**Svelte** (`workspaceStore`) and **Vue** (`useWorkspace`) bindings — the other two the ADR names. `adapters-live.browser.ts`
imports each binding from its package **source** (so `svelte/store` / `vue` resolve from each adapter's own
`node_modules` — no framework dep is added here, and the *published* binding logic is what runs), opens the real J2CL
`WorkspaceHost` in a Web Worker (real OPFS + IndexedDB + `fetch`) against the live server, and drives a checkout → edit →
`commitWithRebase` **through the binding's own reactive surface** — Svelte via `subscribe`, Vue via the returned refs'
`.value`. It asserts, per binding (10 checks total), that the reactive state tracked the checkout, surfaced the pending
edit, cleared it on commit and advanced its base, and that the live server head advanced with the edited value. The
reactive primitives run **headlessly** — no component/template compilation, just the stores/refs a component would read.

```bash
npm run test:adapters   # → "framework-adapter live exercise: 10/10 checks pass ✓"
```

`run-adapters-online.mjs` closes the same gap for the adapters' **online** bindings — the project catalog, the
version-event **SSE** stream, and the **presence WebSocket**: Svelte's `projectsStore` / `versionEventsStore` /
`presenceStore` and Vue's `useProjects` / `useVersionEvents` / `usePresence` (React's are proven live via the SPA). These
take a `VellumClient`, not the offline engine — so there's no worker/J2CL; instead the real server serves a tiny test
page **same-origin** (`VELLUM_UI_DIR`, events + presence on) so the SSE stream and the WebSocket upgrade work. In real
Chromium each binding, read through its own reactive surface (subscribe / refs), lists the seeded catalog, opens the SSE
stream and sees a real commit arrive as a version event, and opens the presence channel (6 checks — 3 per adapter).

```bash
npm run test:adapters:online   # → "framework-adapter online exercise: 6/6 checks pass ✓"
```

`run-spa-presence.mjs` proves the **"also here" feature browser-to-browser** — the one presence behavior no other runner
covers. Two *different* users (`VELLUM_USERS=e2e,ada`; `ada` granted READ, since presence is READ-gated) open the same
project in the SPA. The SPA now **announces** an editing position — the server only lists announced connections, so
without this "Also here" was always empty — and **self-excludes** the local user (the server snapshot is self-inclusive).
Each user then sees exactly the *other* over the real presence WebSocket (and not themselves).

```bash
npm run test:spa:presence   # → "two-user presence exercise: 4/4 checks pass ✓"
```

## What it caught

Standing up the SPA exercise surfaced a client/server **default-branch mismatch**: the read gateways defaulted to a
branch named `"default"`, but the server's default branch is `Branch.DEFAULT = "trunk"` (what a freshly-shared project
lands on) — so `details` / `history` / `head` with no explicit branch 404'd, and the SPA could not open *any* project it
had shared. Fixed by aligning `DEFAULT_BRANCH` in `gateways.ts` to `"trunk"`.

Standing up the real loop earlier surfaced two more bugs the in-memory Node harnesses could not, now fixed in `@emf-vellum/client`:

- **`VellumTransport` unbound `fetch`** — the global `fetch` was called as a bare method reference, which a
  `WorkerGlobalScope` rejects with *"Illegal invocation"* (a `window` tolerates it). Now bound to `globalThis`.
- **`defaultWorkerEnv` missing `CLOSURE_EVAL_PREFILTER`** — the goog bootstrap evals its bundled modules through that
  hook, so it must be set on the worker global before `importScripts`. Now set alongside the debug-loader defines.
