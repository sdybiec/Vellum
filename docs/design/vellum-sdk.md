# Vellum SDK — a headless, offline, metamodel-agnostic client API

- **Status:** **Implemented — living status doc.** How to package Vellum's existing client tiers into a documented,
  headless, offline-first SDK that developers embed in their own applications, what UI-coupled logic must be
  refactored down into it, and how the metamodel-specific "fast path" (EMF, JSON-LD, …) should be layered. The
  direction is recorded as [ADR 0011](../adr/0011-headless-vellum-sdk.md) (**Accepted**) and its four implementation
  phases are **complete**: the `WorkspaceSdk` façade is finished (phase 1), the workbench session is de-static and the
  services lifted onto injectable seams (phase 2), the `MetamodelBinding` bundle is formalized over the `ModelMapper`
  SPI (phase 3), and the phase-4 cleanups are closed out (§6). This note now tracks the shipped design rather than a
  proposal. The phase-2 operation-primitive relocation (§4.3) has landed in the kit behind thin RCP adapters, and the
  sole deferred item is the JPMS module-name graph (§7).
- **Audience:** Vellum platform developers planning the SDK extraction, and integrators evaluating what the SDK will
  offer.
- **Related:**
  [ADR 0004](../adr/0004-offline-client-kit.md) (SWT-free, EMF-free `repository-clientkit`),
  [ADR 0005](../adr/0005-client-kit-emf-layer.md) (the opt-in EMF layer),
  [ADR 0008](../adr/0008-framework-neutral-model-mapper-seam.md) (the `ModelMapper` seam + per-project metamodel id),
  [ADR 0009](../adr/0009-non-emf-mapper-targets-and-the-live-edit-crdt-boundary.md) (JSON-LD/JSON bindings + the CRDT
  boundary),
  [ADR 0013](../adr/0013-enforcing-the-rubric-grammar.md) (instance-conformance enforcement — the reusable validator
  and the repair-vs-reject posture per seam, §5.4),
  [jsonschema-binding-seam.md](jsonschema-binding-seam.md) (the plain-JSON binding),
  [vellum-offline-client.md](vellum-offline-client.md) (offline-first architecture),
  [vellum-rcp-model-repositories-vs-emfstore.md](vellum-rcp-model-repositories-vs-emfstore.md) (metamodel
  distribution B(i)/B(ii)/B(iii)).

## 1. Motivation

Vellum today ships one first-class consumer — the Eclipse RCP **Vellum Workbench** — plus a thin non-UI reference
consumer, the CLI. Developers integrating Vellum into their own applications want a **headless** (no SWT, no Eclipse),
**offline-capable**, well-documented client API: connect, share, checkout, edit, commit, update, detect and resolve
conflicts, react to live events, all from plain Java, embeddable in a service, a batch job, a desktop app on another
toolkit, or a test.

> **Scope note — this document is the *Java* SDK.** Since it was written, a second SDK shipped for an entirely
> different runtime: the offline-first **browser tier** of
> [ADR 0015](../adr/0015-vellum-in-the-browser-offline-first-spas.md) — the merge algebra transpiled to JavaScript,
> `@emf-vellum/client` over OPFS/IndexedDB in a worker, framework adapters `@emf-vellum/react` / `@emf-vellum/vue` /
> `@emf-vellum/svelte`, and `@emf-vellum/desktop` packaging the whole thing with a jlinked server. Nothing below covers it,
> and the tier map in §2 is the Java tier map only. Read the two together: the §1 sentence above ("one first-class
> consumer … plus the CLI") describes the Java side and is no longer true of Vellum as a whole.

**The central finding of this note: most of that SDK already exists.** The clean layering demanded by ADR 0004/0005 has
already peeled a metamodel-agnostic, SWT-free client out of the workbench. The work is not to *build* an SDK but to
**package** the existing tiers behind one documented façade, **finish** a handful of stubbed methods, **de-couple** the
reusable logic still trapped in the UI bundles, and **formalize** the metamodel-binding seam that is already in use. So
this note is mostly a map plus a small, concrete backlog.

## 2. What already exists — the tiers

```
repository-core        metamodel-agnostic algebra: Project/ModelElement/ModelElementId, the operation
                       taxonomy, ChangePackage, Merger/ConflictDetector/HeadlessMergePolicy,
                       RepositoryEndpoint (neutral transport contract), Tls, SessionId. No EMF, no transport.
        │
repository-client      the closest thing to "the SDK" today (headless, EMF-free):
                       RepositoryHttpClient, ProjectSpace (durable offline working copy),
                       SynchronizationController (commit/update/sync), ApiChangeRecorder (neutral change
                       recording), ConflictSurface, WorkspaceSdk/Workspace/FilesystemWorkspaceStore,
                       SSE version-events + WebSocket presence, BlobService pieces.
        │
repository-clientkit   SWT-free seams + view-models over the client: SyncGateway, AclGateway, HistoryGateway,
                       BlobTransport/BlobService, RemoteCommitNotifier, PresenceTransport, ConnectivityMonitor,
                       SyncEngine (offline outbox), AutoUpdater, ModelMapper seam (mapping/).
        │
   ┌────┴───────────────────────────────┐
repository-clientkit-emf        repository-clientkit-jsonld     ← opt-in metamodel bindings
   │                                    │
consumers: Vellum Workbench (RCP), VellumCli (headless), <your app>
```

`repository-clientkit-testkit` sits alongside as a **conformance TCK**: every seam has an in-memory fake *and* a
production HTTP binding pinned to identical behaviour. That TCK is the SDK's executable specification.

Two facts anchor the whole design:

- **`repository-client` is already the headless SDK spine** — no EMF, no UI, no server. A non-UI consumer drives the
  full flow through `RepositoryHttpClient` + `ProjectSpace` + `SynchronizationController`.
- **`VellumCli` already proves the extraction** — a second, non-RCP, non-EMF consumer that sits purely on the neutral
  substrate and embeds no server. It is the template for an SDK consumer.

## 3. SDK surface design

### 3.1 Two tiers — a façade over the seams

Offer both, lead with the façade:

- **High-level façade** — `WorkspaceSdk` (a.k.a. a `VellumClient`): `open(root)` → `addServer` → `login` →
  `share`/`checkout` → `use(localName)` → `edit`/`commit`/`update`/`resolve`. The batteries-included 80% path, with a
  durable offline workspace behind it. **This is the primary public surface.**
- **Low-level seams** — `RepositoryEndpoint`, the gateways (`SyncGateway`/`AclGateway`/`HistoryGateway`/
  `BlobTransport`), `ProjectSpace`, `SynchronizationController`, `ChangeRecorder`. Exposed for embedding, advanced
  control, and testing (e.g. running against an in-process server).

The façade's later-phase methods (`removeServer`, `logout`, `forget`, `edit`, `resolve`, `checkoutVersion`,
`importBundle`) were `UnsupportedOperationException` stubs; they are now **implemented** over the existing spine —
`edit` installs an `ApiChangeRecorder` on the space, `resolve` drives a new `SynchronizationController.resolve` that
rebases the durable pending onto the merged head, `checkoutVersion` re-checks-out a handle at a historical version
(a `ServerConnection.checkoutVersion` seam, backed by the HTTP and in-process bindings), `forget`/`removeServer`/
`logout` maintain the registry (with a guard that a server with live handles cannot be removed), and `importBundle`
runs the full import trust boundary before opening the reconstituted workspace. Each is covered by
`WorkspaceSdkLifecycleTest`. The remaining productization work is the injectable threading contract (§3.2) and the
example gallery; the architecture and the low-level path were already in place.

### 3.2 Considerations that shape the API

- **Offline-first is the differentiator — make it first-class, not a footnote.** `ProjectSpace` keeps a **durable
  pending-operation log** plus a **base snapshot** (always *base*, never base+pending) and recovers by replaying the
  log onto the snapshot; `SyncEngine` is an **outbox** that queues commits while offline and drains them on reconnect
  via `ConnectivityMonitor`. The SDK should surface `ProjectSyncStatus`, `enableDurability(dir, SYNC_EACH |
  GROUP_COMMIT)`, and offline commit/queue explicitly.
- **Threading — the one contract that will burn integrators.** `ProjectSpace` is single-writer: model mutation must be
  serialized. The RCP serializes via `Display.syncExec`, the CLI via a direct guard. The SDK must (a) document this
  loudly and (b) take an **injectable serializing executor** so `AutoUpdater`/`SyncEngine` hop edits onto the app's own
  loop instead of assuming SWT.
- **Transport is pluggable — keep the seam.** `RepositoryEndpoint` is the neutral contract; `RepositoryHttpClient` is
  one binding, an in-process `RepositoryService` is another, Hessian resolves via a `ServiceLoader` SPI. Expose it so
  integrators can run in-process in tests and swap protocols.
- **Typed error model.** `RepositoryHttpClient` maps HTTP status → domain exceptions
  (`CommitRejectedException` 409, `AccessDeniedException` 403, `ValidationException` 422, quota 402). Document these as
  the SDK's contract. A status is not always enough on its own: 409 carries more than one outcome, so the response
  tags `X-Vellum-Conflict` (`stale-base`, `locked`, `metamodel-skew`, `last-admin`, `already-exists`) and the client rebuilds the type and
  `CommitRejectedException.Reason` from it — the same device `X-Quota-Scope` provides for 402. That distinction is
  the contract, not a detail: a stale base **requires an update** before retrying, a held lock **requires a wait**
  (updating cannot release someone else's lock), and `CommitResult.rejectionReason()` carries it to callers who
  never see the exception. `metamodel-skew` is the third reason and the only one where **neither** helps: it
  means this build declared a metamodel the project is not under, so the remedy is a different build (or a
  migration of the project), and a client that keeps retrying is wasting round trips. A client opts into the
  check by declaring its metamodel id — `commitDeclaring(...)`, which rides the `X-Declared-Metamodel` header
  over the JSON port and a request/header field over the Hessian routes; through the SDK that is
  `EmfWorkspace.declaring(id)` (or `SynchronizationController.withDeclaredMetamodel`), and the id is the
  caller's to choose rather than the metamodel's nsURI, because what a mismatch is worth refusing over is the
  embedder's compatibility rule. A declared refusal is **thrown** rather than returned, since a returned
  rejection is retried by construction and no retry can clear this one. Declaring nothing is unchanged
  behaviour, and `SyncRefusal.Kind.METAMODEL_SKEW` is the one-shape view of it. A lock refusal likewise carries the holder's **remaining lease** (`Retry-After` on the
  423; a `retryAfterMillis` key over Hessian). It is a **ceiling, not a delay**: a lock is held for a measured p95
  of 1 ms against a 30 s lease, so sleeping the lease out would be ~30,000x worse than backing off. `syncWhenFree`
  uses it to cap a backoff — never to extend one — and to say who blocked it when it gives up. The lease itself is
  now `vellum.sync.lock-lease`, sized to the slowest legitimate hold rather than the median: shortening it speeds
  recovery from a client that died mid-sync and risks expiring under a live one. **503 is the same shape and was
  missed for longer**: a node that is draining and a node that is shedding load both answer 503, and the remedies
  are opposites — leave this node, versus wait and come back to it. The client mapped every 503 to
  `NodeDrainingException`, so a shed request reported a drain that was not happening and dropped both the
  server's message and its `Retry-After`; a caller acting on it answers an overload by spreading it across a
  fleet that is usually just as busy. The response now tags `X-Vellum-Unavailable` (`draining`, `overloaded`,
  `event-stream-capacity`) and the client rebuilds `NodeDrainingException` or `NodeOverloadedException` from it,
  the latter carrying `retryAfterMillis()`. An absent header keeps the historical type, for the same reason a
  missing `X-Vellum-Conflict` does.
- **Auth / TLS / session.** `ClientSession` state machine with transparent re-auth, a `CredentialStore` SPI (in-memory
  / encrypted-file / keychain), `Tls.fromKeyStore` → `SSLContext`. All headless already.
- **Realtime.** Remote commits over SSE (`RepositoryHttpClient.subscribeVersionEvents` → `SseCommitNotifier` →
  `AutoUpdater` with the `DeferWhileDirtyGuard`/`IdleOnlyGuard` admission guards), presence over a separate WebSocket
  (`WebSocketPresenceTransport` → `PresenceRegistry`). Both headless.
- **Documentation strategy.** Ship the TCK contracts as the behavioural guarantee, a javadoc-first public API, the CLI
  as a worked reference, and a runnable example gallery (§3.3).

### 3.3 Example — the whole core loop, headless

```java
// 1. Connect (TLS + transparent re-auth); ProjectSpace is the offline working copy.
var tls    = Tls.fromKeyStore(Path.of("client.p12"), "changeit".toCharArray());
var client = RepositoryHttpClient.https(URI.create("https://vellum.example:8443"), tls)
                                 .withAutoReauthentication("alice", "pw");
var sync   = new SynchronizationController(client, space);           // space : ProjectSpace

// 2. Share a new project (mints v0, caller becomes ADMIN) — or checkout an existing one.
VersionId root = client.share("catalog", initialProject, new LogMessage("alice", now, "seed"));
// CheckoutResult co = client.checkout("catalog", Branch.DEFAULT);

// 3. Edit headlessly — metamodel-agnostic change recording onto the durable pending log.
var editor = new ApiChangeRecorder(space);          // mutates the Project *and* records the operation
var book   = editor.create("Book");
editor.setAttribute(book, "title", "Analytical Engine");

// 4. Update (conflict-gated), resolving with a headless policy if needed, then commit.
UpdateResult u = sync.update();                     // UP_TO_DATE | UPDATED | CONFLICT
if (u.isConflict()) {
    ConflictInbox inbox = new ConflictSurface().inbox(space.project(), space.pendingOperations(), incoming);
    sync.update(ConflictPolicy.KEEP_MINE.automaticPrompt());   // any HeadlessMergePolicy -> MERGED
}
sync.commit(new LogMessage("alice", now, "add a book"));       // durable token; base advances, pending clears
// Offline? SyncEngine queues the commit in the outbox and drains it on reconnect.

// 5. Live events — remote commits and presence, both headless.
AutoCloseable events = client.subscribeVersionEvents("catalog", evt -> autoUpdater.onRemoteCommit(evt));
var presence = new WebSocketPresenceTransport(client)
                   .open("catalog", peers -> registry.replace("catalog", peers));
presence.announce(book);                            // "I'm editing this node"

// 6. Attachments — content-addressed, offline-safe.
var blobs = new BlobService(fileNodeStore, blobTransport, localCache);
var att   = blobs.attach("/covers", "cover.png", pngBytes, "image/png");   // File node keyed by SHA-256
blobs.uploadPending();                              // push cache-only blobs before commit
```

Everything above is neutral — no EMF, no UI. That is the SDK's spine; a typed metamodel binding (§5) only changes step
3's *edit* surface and step 2's model↔`Project` projection.

**Runnable gallery.** Each step above is exercised end-to-end, over a real HTTP/Jetty server, by a test in the
`repository-integration-tests` suite — the example gallery this snippet abbreviates:

- **Whole loop via the façade** — [`WorkspaceSdkTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/client/workspace/WorkspaceSdkTest.java) (a `SynchronizationController` per handle, sync routed) and [`WorkspaceSdkLifecycleTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/client/workspace/WorkspaceSdkLifecycleTest.java) (the later-phase `edit`/`resolve`/`checkoutVersion`/`forget`/`removeServer`).
- **Step 1 — connect + transparent re-auth** — [`SessionExpiryReauthOverHttpTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/example/SessionExpiryReauthOverHttpTest.java) (a session expires between share and commit; the client re-authenticates and the commit lands).
- **Step 2 — share / checkout** — [`StructuredShareCheckoutOverHttpsTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/example/StructuredShareCheckoutOverHttpsTest.java) and [`EmfOnboardingOverKitTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/example/EmfOnboardingOverKitTest.java) (map → share → checkout by a second client).
- **Step 3 — headless edit through the recorder** — [`ShareThenEditThenCommitOverHttpTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/example/ShareThenEditThenCommitOverHttpTest.java) (edits recorded onto the durable pending log, then committed).
- **Step 4 — update, conflict resolution, commit** — [`ConflictResolutionSyncTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/example/ConflictResolutionSyncTest.java) and [`TwoClientSyncTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/example/TwoClientSyncTest.java); the offline-outbox variant is [`OfflineReconnectSyncTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/example/OfflineReconnectSyncTest.java) (edits while disconnected drain on reconnect).
- **Step 5 — live events + presence** — [`AutoUpdateOverSseTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/example/AutoUpdateOverSseTest.java) (SSE version events) and [`RealtimeSyncOverJettyTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/example/RealtimeSyncOverJettyTest.java) (two clients over the real network).
- **Step 6 — content-addressed attachments** — [`WorkbenchAttachmentsOverHttpTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/example/WorkbenchAttachmentsOverHttpTest.java) and [`BlobStoreLargeValueSyncTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/example/BlobStoreLargeValueSyncTest.java).

## 4. Refactoring UI-coupled logic into the SDK

Much of the reusable client logic is *already* SWT-free (27 files in the UI bundle and 12 in the EMF bundle import no UI
at all); the tangle is mostly global static state and lifecycle wiring, not UI entanglement. So the refactor is largely
**de-static → inject → relocate**, not rewrite.

### 4.1 The keystone — de-static the session

`com.vellum.workbench.ui.session.WorkbenchSession` was a **static god-singleton referenced by ~61 files**. It held the
reusable workspace model, the connected-session registry, `ClientSession`, `ConnectivityMonitor`, and diagnostics as
process-global state. Turning it into an **injectable context** is the pivot that unblocks everything else.

**Done (step 1 of the keystone).** All of that mutable state and behaviour now lives on an ordinary instance,
`WorkbenchContext` (registry add/remove/active, listeners, `traced`/`tracedVersioned` + the connectivity-reporting
wrapper, the workspace-model and diagnostics holders). `WorkbenchSession` is reduced to a **thin process-wide locator**
over the one context the application installs — `install(ctx)` / `current()` / `reset()` plus a delegating facade — so
the call sites the Eclipse command framework instantiates with no constructor of their own (handlers, the
`AbstractSourceProvider`, framework-created views) still reach it through a stable static entry point, while services,
tests, and future embedders can hold or construct a `WorkbenchContext` directly. The context is unit-tested off the
workbench (`WorkbenchContextTest`); all ~61 call sites and the SWTBot suite are unchanged (state moved, behaviour
identical). *Remaining:* migrate the long-lived consumers (the four services, the source provider) to take an injected
`WorkbenchContext` in their constructor rather than routing through the locator — a mechanical follow-up that lets the
static facade eventually retire.

Alongside it, relocate the already-SWT-free `RepositorySession` (a plain record) and `RepositoryConnector` (login +
re-auth + gateways; its only UI ties are a preference read and the trust store — pass both as parameters). These are
simply *misfiled* in the UI bundle.

### 4.2 Lift the four services — where the real client logic is trapped

**Done (step 2 — session injection).** The three session-following services — `AutoUpdateService`, `SyncEngineService`,
`PresenceService` — no longer reach the static session. Each takes a `WorkbenchContext` in its constructor and reads
the workspace model / session registry / `ClientSession` off that injected instance; their `get()` singletons remain
but merely bootstrap once over `WorkbenchSession.current()`, so the bodies are context-agnostic and unit-testable
(`InjectedServicesTest`). `ConflictPolicyService` has **no** session coupling (it is preferences + the kit's
`ConflictPolicyStore`/`PolicyMerge`/audit log), so it takes no context.

**Done (step 3 — Display/PlatformUI seams).** The two services that touched the UI toolkit no longer name `Display`,
`PlatformUI`, JFace, the views, editors, or the Merge Wizard. Two toolkit-free seams were extracted and injected:
`UiExecutor` (the single-writer serializing executor — `async`/`sync`, the one place `Display.syncExec`/`asyncExec`
lives, in `DisplayUiExecutor`; a run-inline `DirectUiExecutor` for headless/tests) and, for the auto-updater,
`AutoUpdateReactions` (`refreshViews`/`reloadEditors`/`openMergeWizard`, with all `PlatformUI`/JFace/wizard code in
`WorkbenchAutoUpdateReactions` and a `NoUiAutoUpdateReactions` no-op for headless).

**Done (step 4 — relocate the orchestration into SDK managers).** The headless orchestration now lives in the kit, not
the RCP:

- `UiExecutor` (+ `DirectUiExecutor`) and
  `com.humanfactor.emf.repository.clientkit.realtime.{AutoUpdateReactions, NoUiAutoUpdateReactions}` moved down into the
  SDK; the RCP keeps only the SWT bindings (`DisplayUiExecutor`, `WorkbenchAutoUpdateReactions`).
  The first pair has since moved **again**, to `com.vellum.ui.host` (ADR 0020 step 6), because being SWT-free
  was not enough to be adoptable — a consumer's architecture rule fenced off the name
  `com.humanfactor.emf.repository..`, so the package the seam was declared in was the obstacle. The old names
  remain in `clientkit.host`, deprecated.
- **`AutoUpdateManager`** (`clientkit.realtime`) owns the whole watcher lifecycle — resync, the background opener,
  start/finish-watch, admission wiring, the `react()` decision, and headless conflict resolution — over four seams:
  a `WorldSource` (the host exposes the current connection + checked-out projects + admission), the `UiExecutor`,
  a `ConflictResolution` (`isAutomatic`/`resolve`, with a `manual()` default), and a `ConflictStatus`
  (`markConflicted`/`clearConflicted`, with a `none()` default), plus the `AutoUpdateReactions`.
- **`OutboxPusher`** (`clientkit.sync`) is the relocated `SyncEngine.Pusher` — the rejected-commit
  resolve-then-recommit — over a `ProjectSource` (current client + project lookup + author), the `ConflictResolution`,
  and the `UiExecutor`. The resolve-then-recommit **repeats under a `SyncRetry` budget** while the head keeps moving,
  because a re-commit is rejected when another client landed in the window between our update and our commit — a lost
  race, not a merge conflict. Only outcomes a retry cannot improve are reported as `CONFLICT`, since the engine takes
  those out of the outbox; sustained contention reports `FAILED`, which keeps the push queued. The backoff is spent
  outside the `UiExecutor`, so a GUI host's writer loop is not held across it.
- The RCP `AutoUpdateService`/`SyncEngineService` are now thin adapters: they implement the seams from
  `WorkbenchContext` + `VellumPreferences` + `ConflictPolicyService` + `SyncEngine`, bind the SWT `UiExecutor`, follow
  the session/workspace, and delegate. `WorkbenchConflictResolution` binds the shared `ConflictResolution` seam once
  for both. The managers are unit-tested headless (`SdkManagerHeadlessTest`, no workbench / no server).

`PresenceService` was already SWT-free (needs no manager relocation yet).

**Done (step 5 — inject the source provider).** `WorkbenchSessionSourceProvider` (the `AbstractSourceProvider` that
publishes the `com.vellum.workbench.connected` core-expression variable command `enabledWhen`s bind to) no longer
reaches the static session. It holds an injectable `WorkbenchContext`: the Eclipse framework instantiates it through
the no-arg constructor and it binds the installed context at `initialize`, while a test constructs it with its own
context (`SourceProviderInjectionTest` pins that the variable follows the injected context, not a global).

**Done (step 6 — `ConflictPolicyService` KV-store/logger seams).** The conflict-policy logic is relocated into a kit
`ConflictPolicyManager` (`clientkit.merge`) over two toolkit-free seams in `clientkit.host`: a `KeyValueStore` (the
best-effort namespaced settings store — the RCP binds `EclipsePreferenceStore` over instance-scoped preferences,
a headless embedder binds `InMemoryKeyValueStore`) and a `Logger` (`warn(msg, cause)`; the RCP binds `PlatformLog`,
a headless embedder binds `Logger.noop()`). The manager owns the `ConflictPolicyStore`, the feature joins, the merge
audit trail, and the `resolve` entry; the RCP `ConflictPolicyService` is now a thin adapter that binds the two seams
and delegates every method. The manager is unit-tested headless (`ConflictPolicyManagerTest`: overrides/default,
persistence round-trip across a fresh manager over the same store, feature-join persistence, null-seam rejection).

**Done (step 7 — `PresenceService` manager lift).** For symmetry, the presence orchestration is relocated into a kit
`PresenceManager` (`clientkit.realtime`): the presence WebSocket per checked-out project, the feature-probe
(READ-denied ⇒ available, other failure ⇒ unavailable), the `PresenceRegistry`, per-element/character locations, and
the change-listener fan-out. It follows a `WorldSource` the host supplies (connection + checked-out projects +
heartbeat + enabled flag + username) and is unit-tested headless (`SdkManagerHeadlessTest`). The RCP `PresenceService`
is now a thin adapter over it, exactly like `AutoUpdateService`.

With that, **phase 2 is complete**: every session-following service (`AutoUpdateService`, `SyncEngineService`,
`PresenceService`) and the conflict-policy service are constructor-injected thin adapters over kit SDK managers
(`AutoUpdateManager`, `OutboxPusher`, `PresenceManager`, `ConflictPolicyManager`) that run headless behind toolkit-free
seams, and the source provider is injected.

The genuinely reusable offline-first / realtime / conflict orchestration lives in `com.vellum.workbench.ui.services.*`,
marshalled behind `Display`/`PlatformUI`:

| Service | Reusable core | UI tie to sever | Becomes |
|---|---|---|---|
| `AutoUpdateService` | one `AutoUpdater` per checkout over SSE, admission policy, headless conflict resolution | `Display.syncExec` guard + merge-wizard/view reactions | SDK `AutoUpdateManager` taking an injectable executor + on-event callback; SWT reactions move to an RCP adapter |
| `SyncEngineService` | offline outbox / idempotent commit-retry / rejected-commit resolve-then-recommit | one `Display.syncExec` serializer | SDK component taking the injectable serializing executor (§3.2) |
| `ConflictPolicyService` | already SWT-free: `ConflictPolicyStore` + `PolicyMerge` + `FeatureJoins` + audit log | Eclipse preferences + `PlatformLog` | SDK `ConflictPolicyManager` over a pluggable KV-store + logger |
| `PresenceService` | already "SWT-free": `WebSocketPresenceTransport` + `PresenceRegistry` | session singleton + prefs | SDK `PresenceManager` |

### 4.3 Move the operation primitives (mechanical once 4.1 lands)

**Done (ADR 0011 phase 2, §4.3).** The four SWT-free operation cores now live in the kit, each behind a thin RCP
adapter that unpacks the view session and keeps only the genuinely UI-bound wiring:

- `ShareActions.shareLocal` → kit `clientkit.repo.WorkspaceActions.shareLocal` (the pure
  `client.share → publish-metamodel → workspace.share` sequence, taking the transport client + `ServerSession`); the RCP
  `ShareActions` keeps the one `ModelRepositoriesView.refreshAllAsync()` line after it.
- The non-UI half of `Checkouts` — `ensureMetamodel`/`fetchMetamodel`/`checkedOutFrom` → `WorkspaceActions`; the RCP
  `Checkouts` keeps the `Shell`/`HandlerUtil` selection helpers and the checkout progress dialog and delegates the two
  cores.
- `HistoryPortability` — the self-contained export/import core → kit `clientkit.emf.HistoryPortability` (taking
  `ServerSession` + `RepositoryGateway` + the transport client + a `MetamodelManager`); the RCP `HistoryPortability`
  unpacks the view session and supplies the workbench metamodel manager.
- `WorkbenchMetamodels` — the metamodel-registry singleton bound to the OSGi plugin state location → kit
  `clientkit.emf.MetamodelManager` over a pluggable store dir; the underlying `MetamodelRegistry`/`MetamodelStore` were
  already headless. The RCP `WorkbenchMetamodels` is now a thin binding that passes the plugin state location and keeps
  its `registry()`/`store()` accessors, so its callers are untouched.

`RepositoryConnector`/`RepositorySession` (ADR phase 2) stay in the workbench: `RepositorySession` is already a pure
SDK-typed record but is the workbench's *connected-session view value* (it carries the `ClientSession` state machine
and `ConnectivityMonitor` the views observe), so the kit primitives take the SDK types it holds rather than the record
itself.

### 4.4 Promote the IoC seams (already the right shape)

`MetamodelDistribution.Access` (isRegistered/ecoreFor/register), `ElementTypeIcons`, and `MetamodelResolver` are already
SWT-free inversion-of-control interfaces the EMF layer binds at startup. Promote the interfaces into the SDK; keep the
static-bind or replace with injection.

**Done (ADR 0011 phase 4).** `MetamodelDistribution` moved to the neutral kit
(`clientkit.mapping.MetamodelDistribution`) with its capability neutralized — `metamodelFor(id)` instead of the
EMF-flavored `ecoreFor(nsUri)` — so a non-UI consumer binds a distribution provider the same way the workbench does;
the RCP keeps the `WorkbenchMetamodelDistribution` binding and the share/checkout consumers. `MetamodelResolver`
(`Optional<EPackage> resolve(nsUri)`) moved to the EMF SDK layer (`clientkit.emf.MetamodelResolver`), so a headless EMF
consumer resolves metamodels for `toResource` without the RCP; the RCP keeps `RegistryMetamodelResolver` and its editor
consumers. Both static-bind locators are retained. (The richer `MetamodelArtifact`/`MetamodelBinding` path from phase 3
is the structured successor to the raw-bytes `MetamodelDistribution` seam.) `ElementTypeIcons` is an SWT/image seam and
stays RCP-only.

### 4.5 What stays in the workbench

All views, handlers, dialogs, wizards, preferences, the reflective editor, and the app-shell advisors — including
`WorkbenchAdvisor.postStartup/preShutdown`, currently the wiring seam that starts/stops the four services and restores
the workspace. In the SDK only the workspace half of that lifecycle is a bootstrap — `WorkspaceSdk.open()`/`close()`;
the services half is not, and each manager is constructed and closed by its integrator (§7).

### 4.6 Two cleanups the extraction should also resolve

The two name clashes are **reconciled** (ADR 0011 phase 4). The workbench login session in `clientkit.repo` — a
`ServerInfo` + `UserSession` with `login`/`logout` — is now **`ServerSession`**, distinct from the SDK's transport
seam `client.workspace.ServerConnection` (endpoint + share/checkout/sync). The blob-with-content carried inside an
export bundle is now **`client.workspace.exchange.BundledBlob`**, distinct from the transport `api.BlobRef` (the bare
content-addressed reference). The workspace vocabulary is now **unified** on the SDK's `Workspace`/`ProjectSpace`
naming: the clientkit's observable view-models — formerly `WorkspaceModel`/`ProjectNode` — are **`WorkspaceView`** (an
observable view over the SDK `Workspace` registry, holding lifecycle `ProjectState` and firing `WorkspaceEvent`s) and
**`ProjectSpaceView`** (an observable view over one `ProjectSpaceHandle`, lazily materializing its `ProjectSpace`). One
`Workspace`/`ProjectSpace` vocabulary now runs from the SDK spine through the view-model tier; the headless
`WorkspaceSdk` façade (§3.1) and the observable `WorkspaceView` are the two tiers over the same registry, no longer
named in two disjoint dialects. The public artifact/module boundary is **settled** (ADR 0011 phase 4): a `vellum-sdk`
aggregate now re-exports the neutral spine as one dependency, with `vellum-sdk-emf`/`vellum-sdk-jsonld` adding a
binding (§7). JPMS module names remain an open decision.

## 5. The metamodel-specific "fast path" layer

**The seam already exists and is not EMF-specific.** ADR 0008 introduced a generic binding SPI in the neutral kit
(`clientkit/mapping/ModelMapper.java`):

```java
interface ModelMapper<M> {
    String  metamodelId();       // EMF: EPackage nsURI; JSON-LD: @context IRI
    Project toProject(M model);  // share / commit
    M       toModel(Project p);  // checkout / open
}
```

resolved by `ModelMapperResolver.resolve(metamodelId)`. **EMF is merely the first implementation**
(`repository-clientkit-emf`'s `EmfModelMapping`); **JSON-LD already ships as a second** (`repository-clientkit-jsonld`'s
`JsonLdModelMapping`), with plain JSON / JSON:API layered on top via a `JsonBinding` seam that supplies the three facts
raw JSON omits (identity, type, field-kind). An ArchUnit boundary test keeps these bindings from reaching the server or
`repository.emf` (so a mapper can never drag Jetty back in). EMF is not special-cased anywhere in the neutral core.

### 5.1 A fast path is four collaborators — package them as one bundle

The design principle: *keep the neutral core mapper-free; ship each metamodel as an opt-in module*
`repository-clientkit-<framework>`, depending only on `repository-clientkit` + the framework runtime. A "fast path" is
really four things, and the SDK should package them so a developer adds **one** dependency (`vellum-sdk-emf`,
`vellum-sdk-jsonld`) and gets the whole path:

1. **Structural projection** — the `ModelMapper<M>`. Must satisfy the six-point contract, of which **stable
   position-independent identity is the gate** (`@id` clears it for JSON-LD; XMI id ≡ `ModelElementId` for EMF; plain
   JSON needs a supplied `JsonBinding`).
2. **Change capture** — a `ChangeRecorder` binding at the fidelity the framework allows. ADR 0009 separates this axis
   from projection: EMF's live `NotificationChangeRecorder` (an `EContentAdapter`, high fidelity) vs. JSON-LD's live
   `JsonLdEditor` or before/after `JsonLdSnapshotDiffer` (coarser, for models edited out-of-band). The SDK should name
   **two fidelity tiers** explicitly: *live-recorder* and *snapshot-diff*.
3. **Metamodel-derived conflict policy** — feeds the neutral `ConflictDetector`. EMF derives ordering/keys from
   `isOrdered()`/`isID()` + a `@conflict` `EAnnotation`; JSON-LD defaults predicates to *unordered* unless `@list`.
   This is where a binding earns its keep: the developer's schema drives merge semantics for free.
4. **Metamodel distribution provider** — so a peer that lacks the schema can obtain it (the B(i)/B(ii)/B(iii) work:
   per-project attachment, server-wide content-addressed catalog, portable history bundle). EMF ships `EmfMetamodels`/
   `PortableHistoryBundle`; a JSON-LD binding would distribute its `@context`.

**Recommendation:** define a `MetamodelBinding` bundle interface that packages those four and self-registers with the
`ModelMapperResolver` under its `metamodelId()`. "Add EMF support" becomes one dependency and one `ServiceLoader`
registration, and it gives a clean template for the next binding (protobuf, LinkML, Ecore-less UML, …).

**Done (ADR 0011 phase 3 — the bundle is formalized).** `clientkit.mapping` now carries the SPI:
`MetamodelBinding<M>` bundles the four collaborators — `mapper()`, `changeFidelity()` + `liveRecorder(model)`
(`LIVE_RECORDER` / `SNAPSHOT_DIFF`), `conflictPolicy(model)` (a `FeatureConflictPolicy`), and `metamodelArtifact()`
(a `MetamodelArtifact` = id + format + bytes, or empty). Bindings self-register a `MetamodelBindingProvider` via
`META-INF/services`, discovered by `MetamodelBindings` — a concrete home for the previously-abstract
`ModelMapperResolver` (`MetamodelBindings.asModelMapperResolver()`), resolving a binding from a bare id
(`forId`, JSON-LD's `@context`) or a distributed definition (`forMetamodel`, EMF's `.ecore` bytes), memoizing the
result; an unknown id resolves to empty (the neutral fallback). The two reference bindings retrofit the existing
mappers: `EmfMetamodelBinding` (`LIVE_RECORDER` via `NotificationChangeRecorder`, schema-derived conflict policy,
`.ecore` artifact via `EmfMetamodels.toEcoreBundle`) and `JsonLdMetamodelBinding` (`SNAPSHOT_DIFF`, `@list`-derived
conflict policy, no artifact). Each is conformance-tested, including `ServiceLoader` discovery and the EMF
artifact round-trip.

**A fifth collaborator (ADR 0013).** `MetamodelBinding` also carries a `default Optional<ModelValidator> validator()`
(empty unless the binding overrides it) — the instance-conformance check the four collaborators above never provided.
The Rubric binding returns a `RubricValidator`; §5.4 covers where that validator is invoked and with what posture.

### 5.2 Keep the universal fallback

A developer with **no** binding can still use Vellum by working directly on the neutral `Project`/`AbstractOperation`
substrate — exactly what `VellumCli` does (it never materializes a typed model). Bindings are a *fast path*, never a
requirement; that is the metamodel-agnostic promise.

### 5.3 Explicitly out of scope for the mapper layer

Do **not** fold CRDT into the mapper. ADR 0009 keeps live-edit CRDT as a merge technology composing at the commit seam,
not a `ModelMapper` target — the SDK's merge story stays operation-based, with CRDT as an optional intra-version
co-editing layer for a future ADR.

### 5.4 Instance conformance — enforcing the metamodel (ADR 0013)

The four collaborators of §5.1 *consult* the metamodel (kinds, conflict policy) and *distribute* it, but until
[ADR 0013](../adr/0013-enforcing-the-rubric-grammar.md) nothing **enforced** it against an instance: a model could
violate its declared multiplicity, types, enums, or uniqueness and the SDK would neither repair nor reject it. ADR 0013
adds that as **one reusable validator invoked at several seams, with the enforcement posture chosen per seam** — never
new logic per seam, and never a schema leaking into the neutral core.

**The validator is neutral.** `ModelValidator` (`List<Violation> validate(Project)`) and the `Violation` record live in
`repository-core` (`…repository.validate`) so the client *and* the server can run one; a binding contributes the
concrete implementation through the fifth collaborator, `MetamodelBinding.validator()`. `RubricValidator` is the Rubric
realization (type/abstractness, multiplicity, reference integrity + uniqueness, attribute uniqueness, enum membership,
datatype pattern), the EMF-`Diagnostician` analogue. Detecting a violation and *acting* on it are deliberately
separate — the validator only detects; the seam picks the posture.

**The load-bearing rule — posture follows the merge horizon.** *Repair* (deterministically normalize) at any seam the
merge can observe, because every replica repairs identically so convergence is preserved; *reject* only where a single
actor sees the failure before it enters shared history (untrusted ingress, the pre-commit gate) or at the trusted
server. A reject at or after the merge boundary would let one replica's rebased state validate while another's does not
— divergence. This generalizes exactly the reasoning that made reference uniqueness safe (drop a redundant add, don't
reject it).

The five seams, client-to-server:

1. **Validator (detect).** `RubricValidator` via `MetamodelBinding.validator()` — the piece the other four compose;
   useful on its own as a lint before anything enforces.
2. **Ingress repair (normalize).** `RubricNormalizer`, run in `RubricProjectLift.toProject`, applies the
   convergence-safe subset as dirty external data enters — dedup references and unique attributes, clamp multi-valued
   features to their `upper`. Deterministic, so replicas stay convergent.
3. **Edit-time guards (reject, fail-fast).** `RubricEditor` wraps the neutral `JsonLdEditor` and rejects an edit that
   would violate the schema (`RubricEditException`) before it is applied — best UX, but it covers only edits made
   through the facade, so for a snapshot-diff binding the gates below are the backstops.
4. **Pre-commit gate (reject, pre-share).** `SynchronizationController.withPreCommitValidator(...)` runs the validator
   over the workspace before `commit()` and returns `CommitResult.INVALID` with the violations, never contacting the
   server — the last point a single author owns the failure.
5. **Server trust boundary (reject, opt-in per project).** `RepositoryService.withConformance(ConformanceRegistry)`
   validates at `commit.validate` and rejects with `ValidationException` and no state change; the server stays
   metamodel-agnostic (it holds the registry, not a metamodel). It can **self-provision** from the shipped `rubric-json`
   artifact via `withConformanceFactory(...)` — the client auto-uploads the schema at share (`BindingArtifactDistribution`
   over the existing share flow), and the server reconstructs the validator from those stored, opaque bytes. Enforcement
   is **incremental**: once a base version is proven conformant, later commits re-check only the change's affected
   closure (`ModelValidator.validate(resulting, change)`), so the per-commit cost tracks the change, not the model.

The through-line matches the rest of §5: enforcement logic exists once, in a neutral seam a binding fills in; the
posture is a per-seam policy; and the server's schema-awareness is an explicit, opt-in escalation, not a baseline
coupling — an ungoverned project pays nothing and behaves exactly as before.

## 6. Implementation phases — all complete

All four ADR 0011 phases have landed, each behind the conformance TCK; this section records how, in the order they were
sequenced (highest-value, lowest-risk first):

1. **Finish `WorkspaceSdk`** (the stubbed phases) so there is one documented façade — *done*
   (`WorkspaceSdkLifecycleTest`), and the runnable example gallery (§3.3) exists as the `repository-integration-tests`
   `it/example/` suite — the whole core loop headless (`EmfOnboardingOverKitTest`, `HistoryAndDiffSyncTest`,
   `BranchMergeSyncTest`, …) plus `WorkspaceSdkTest`, each pinned by tests over the HTTP path.
2. **De-static `WorkbenchSession`** into an injectable context — the keystone that frees the four services (§4.1–4.2).
   *Step 1 done:* the state and behaviour now live on an injectable `WorkbenchContext`, with `WorkbenchSession` kept as
   a thin locator over it. *Step 2 done:* the three session-following services (`AutoUpdateService`,
   `SyncEngineService`, `PresenceService`) are constructor-injected with a `WorkbenchContext`. *Step 3 done:* their
   `Display`/`PlatformUI` coupling is behind injected SWT-free seams (`UiExecutor` + `AutoUpdateReactions`). *Step 4
   done:* the auto-update and sync-outbox orchestration is relocated into kit SDK managers (`AutoUpdateManager`,
   `OutboxPusher`), leaving the RCP services as thin seam-binding adapters. *Step 5 done:* the
   `WorkbenchSessionSourceProvider` is injected with a `WorkbenchContext`. *Step 6 done:* the conflict-policy logic is
   relocated into a kit `ConflictPolicyManager` over `KeyValueStore` + `Logger` seams, leaving `ConflictPolicyService`
   a thin binding. *Step 7 done:* `PresenceService`'s orchestration is relocated into a kit `PresenceManager` over a
   `WorldSource` — **phase 2 is complete**.
3. **Formalize the `MetamodelBinding` bundle** over the existing `ModelMapper` SPI, retrofitting the EMF and JSON-LD
   bindings as the two reference implementations (§5.1). *Done* — `MetamodelBinding`/`MetamodelBindingProvider`/
   `MetamodelBindings` in `clientkit.mapping`, with `EmfMetamodelBinding` and `JsonLdMetamodelBinding` self-registered
   via `META-INF/services`.

4. **Cleanups** — the ADR's phase-4 tranche. **Complete.** The two name dualities are reconciled (§4.6):
   `client.workspace.ServerConnection` (transport) vs. the workbench login session `clientkit.repo.ServerSession`, and
   `api.BlobRef` (content-address reference) vs. the export-bundle `client.workspace.exchange.BundledBlob`. The IoC
   seams are promoted (§4.4): `MetamodelDistribution` into the neutral kit and `MetamodelResolver` into the EMF SDK
   layer. The public module boundary is settled (§7): the `vellum-sdk` / `vellum-sdk-emf` / `vellum-sdk-jsonld`
   aggregates. And the workspace vocabulary is unified (§4.6): the observable view-models are `WorkspaceView` /
   `ProjectSpaceView`, in one dialect with the SDK spine. The **only** deferred item is JPMS module names for a clean
   `requires` graph (§7) — an open question, not a blocker, since the repo declares no `module-info` today.

The ADR **phase 2** operation-primitive relocation is also **done** (§4.3): `ShareActions`, the non-UI half of
`Checkouts`, `HistoryPortability`, and `WorkbenchMetamodels` → `MetamodelManager` now live in the kit behind thin RCP
adapters. Every phase of ADR 0011 is complete; the sole remaining open item is the JPMS module-name graph (§7).

## 7. Non-goals / open questions

- **Non-goal:** a new wire protocol or a rewrite of the client tiers — the SDK is a packaging and de-coupling exercise
  over `repository-core`/`repository-client`/`repository-clientkit`.
- **Settled** (ADR 0011 phase 4): the public artifact/module boundary. A `vellum-sdk` `pom` aggregate re-exports the
  neutral spine (`repository-core` + `repository-client` + `repository-clientkit`) as one compile dependency, so an
  embedder writes a single `vellum-sdk` and gets the whole framework-neutral surface transitively. Two binding
  aggregates layer on top — `vellum-sdk-emf` (adds `repository-clientkit-emf`, hence Ecore) and `vellum-sdk-jsonld`
  (adds `repository-clientkit-jsonld`) — each re-exporting `vellum-sdk` plus its metamodel binding. The fine-grained
  modules stay as the build units; the aggregates are the consumption surface, the same way `repository-dist` bundles
  the server tier. **Still open:** JPMS module names for a clean `requires` graph.
- **Answered by what shipped**, not by a recorded decision: whether the SDK ships its own minimal logging/metrics SPI
  or adopts the existing `PlatformLog`-shaped seam. It ships its own. Logging is `clientkit.host.Logger`
  (`warn(msg, cause)`), added by phase 2's `ConflictPolicyService` step; the RCP binds `PlatformLog` behind it and a
  headless embedder binds `Logger.noop()`, so `PlatformLog` sits behind the SDK's seam rather than becoming it.
  Metrics are [client-diagnostics-and-metrics.md](client-diagnostics-and-metrics.md)'s `ClientMetrics` and
  `IncidentRecorder` in `repository-client`, folded into the kit's `DiagnosticBundle`.
- **Answered by what shipped**, likewise: how much of the RCP `services/*` lifecycle (start/stop/restore) becomes an
  opinionated SDK bootstrap vs. a set of pieces the integrator wires themselves. Pieces. `WorkspaceSdk.open()`/`close()`
  owns the workspace — locating it and closing every open project space — and starts no service. `AutoUpdateManager`,
  `SyncEngine`, `ConflictPolicyManager`, `PresenceManager` and `SpeculationManager` all live in `repository-clientkit`
  and are constructed and closed by whoever embeds them: the RCP's `services/*`, `VellumEditorSession`, the CLI. An
  opinionated bootstrap over them would be new work, not an unfinished phase.

  Both items read **Open** while the note's status line called JPMS "the sole deferred item" — four times. The code
  had answered them; the section had not been told.

## Audited against the code

Read against the reactor per the [audit ledger](design-note-audit-ledger.md). Most of this note holds up
unusually well for its length: the §2 tier map is accurate (every one of `SyncGateway`, `AclGateway`,
`HistoryGateway`, `BlobTransport`, `BlobService`, `RemoteCommitNotifier`, `PresenceTransport`,
`ConnectivityMonitor`, `SyncEngine`, `AutoUpdater`, `ConflictSurface`, `ApiChangeRecorder`,
`FilesystemWorkspaceStore`, `VellumCli` exists, in the module the map assigns it); the three `vellum-sdk*`
aggregate poms are in the reactor as §7 describes; `ChangeFidelity.LIVE_RECORDER`/`SNAPSHOT_DIFF` and
`MetamodelDistribution.Access` are real; and the JPMS module graph really is still the sole deferred item —
there is not one `module-info.java` in the tree. The names that look like ghosts (`WorkspaceModel`,
`ProjectNode`, `SyncEngine.Pusher`) are all explicitly labelled as *former* names in the text that uses them,
which is exactly the discipline this sweep keeps finding missing elsewhere.

**Two findings.**

**An entire product tier is missing.** This note's stated job is "how to package Vellum's existing client tiers
into a documented SDK", and it does not mention the browser at all — not once, in 500 lines. Since it was
written, ADR 0015 shipped a second SDK for a different runtime: the merge algebra transpiled to JavaScript,
`@emf-vellum/client` over OPFS/IndexedDB in a worker, and framework adapters `@emf-vellum/react`, `@emf-vellum/vue`,
`@emf-vellum/svelte`, plus `@emf-vellum/desktop`. Six npm packages, and §1 still opens "Vellum today ships one
first-class consumer — the Eclipse RCP Vellum Workbench — plus a thin non-UI reference consumer, the CLI."

This is a different failure from the rest of the sweep, and a worse one. Every other finding has been a
*detail* going stale — a count, a path, a signature — the kind of thing a careful reader corrects mentally.
Here the note is accurate about everything it covers and silent about half the subject, so nothing in it reads
as wrong. **A document is most misleading not where it is incorrect but where it is confidently incomplete**,
because incompleteness leaves no seam for a reader to catch. Handled by scoping the note explicitly to the Java
SDK rather than by absorbing the browser tier into it: the two runtimes genuinely warrant separate documents,
and the honest fix is to say which one this is.

**The admission guards are named wrong.** `DeferWhileDirty`/`IdleOnly` are `DeferWhileDirtyGuard` and
`IdleOnlyGuard` in `clientkit.realtime`. A reader grepping for either finds nothing — the smallest possible
defect, and still one that costs someone a search.
