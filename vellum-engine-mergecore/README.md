# vellum-engine-mergecore — the merge + sync engine as a JS bundle (J2CL)

**ADR 0015 phase 2.6 — the bounded J2CL port, driven to a real JavaScript bundle.** This module transpiles the
actual, server-validated **merge core and offline-sync engine** of `repository-core` + `repository-client` — the same
Java 17 source the desktop and CLI compile — to JavaScript with the KIE J2CL plugin. It is the concrete proof of the
whole ADR-0015 bet: the parity-critical merge/conflict/operation code **and** the `ProjectSpace` +
`SynchronizationController` offline-edit → reconcile loop run in the browser *by construction*, not via a hand-written
port.

```bash
mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore package    # BUILD SUCCESS, ~10s (BUNDLE_JAR, per-class JS)
node vellum-engine-mergecore/parity/run-parity.mjs                # parity gate (direct): 19/19 agree ✓
node vellum-engine-mergecore/parity/run-parity-worker.mjs         # parity gate (worker runtime, merge verb): 19/19 ✓
node vellum-engine-mergecore/parity/run-parity-session.mjs        # parity gate (worker runtime, sync loop): 19/19 ✓
node vellum-engine-mergecore/parity/run-parity-store.mjs          # parity gate (async stores around the loop): 19/19 ✓
```

The second line **runs the merge-algebra parity gate against the transpiled engine** (ADR 0015 phase 2.8): it loads the
J2CL bundle into a Node `vm` and replays every golden fixture under `vellum-client-web/parity/merge/` through the
transpiled `vellum.MergeCoreBundle.mergeJson`. Because the browser engine runs the *same* `Merger` + `WireCodec` the
goldens were generated with, agreement is exact — all 19 fixtures pass.

The third line runs the same 19 fixtures **through the Web Worker runtime** (phase 2.7): it builds the `EngineHost`
adapter over the transpiled bundle and drives every merge across the main↔worker RPC message channel, under the
per-workspace write lock — exactly as `vellum-client-web/src/runtime` does in the browser. All 19 agree *and* each merge
ran while holding `vellum:writer:parity`, proving the engine is wired into the runtime, not just callable directly.

The fourth line drives the **broadened sync-loop verbs**: the transpiled `WorkspaceSession` — the real `ProjectSpace`
(local workspace: base state + pending log + base version) plus `Merger` — exposed to JS. For each fixture it opens a
session on the base project, `recordAll`s the local edits, and `applyIncoming`s the incoming span across the RPC
boundary, reproducing the golden result through the record → reconcile loop (not the one-shot `mergeJson`) and rebasing
correctly (base advances on MERGED, holds on ABORTED) — all 24 mutations under the write lock.

The fifth line drives the **async stores around the session** (the offline-first client loop): a `WorkspaceHost`
composes the engine with an in-memory `WorkspaceStore` (base-state snapshots), `PendingLogStore` (durable edit log), and
a fake `RepositoryEndpoint`, and runs `open` → `record` → `update` → `commit` per fixture — persisting the base
snapshot, appending each edit durably, fetching the incoming span, reconciling in the session, flushing the new base
snapshot + rebased log, and sending the commit change package. It then **reopens a fresh host over the same durable
stores** (a crash / reload) and asserts the recovered working state matches — the engine's `recover(baseSnapshot,
pendingLog)` contract, with the real transpiled engine — and checks the commit body is the exact `WireCodec` envelope
(`{operations, logMessage}`, canonized ops, null client timestamp), byte-identical to the desktop/CLI commit.

The runtime adapters (`createMergeCoreEngine` / `createWorkspaceSessionEngine` / the `WorkspaceHost` +
`createWorkspaceHostEngine` / `resolveMergeCoreBundle` / `startMergeCoreWorker` / `startWorkspaceSessionWorker` /
`startWorkspaceHostWorker`) live in `vellum-client-web/src/runtime/{engine,worker,workspace-host}.ts` and are unit-tested
there (`test/engine.test.ts` + `test/workspace-host.test.ts`, real runtime over faithful fakes).

### The exposed engine surface

| Entry | Kind | Purpose |
| --- | --- | --- |
| `MergeCoreBundle.mergeJson(base, local, incoming, policy)` | static | one-shot merge (the parity primitive) |
| `MergeCoreBundle.maxSeverity(a, b)` | static | conflict-severity join |
| `MergeCoreBundle.openSession(base, projectId, baseVersion)` | static | open a stateful `WorkspaceSession` |
| `WorkspaceSession.recordAll(opsJson)` | mutating | apply + log local edits |
| `WorkspaceSession.applyIncoming(incoming, policy, headVersion)` | mutating | reconcile the server span; rebase on merge |
| `WorkspaceSession.changePackageJson(author, message)` | read | the commit body in the exact `WireCodec` envelope (canonized ops + log) |
| `WorkspaceSession.markCommitted(newVersion)` | mutating | confirm a server commit (drop pending, advance base) |
| `WorkspaceSession.revert()` | mutating | discard uncommitted edits |
| `WorkspaceSession.project()` / `pending()` / `baseVersion()` / `hasPending()` | read | working state |
| `WorkspaceSession.baseProject()` | read | committed base-state (pending unwound) — the host's snapshot |

Output: `target/vellum-engine-mergecore-*/…/sources/com/humanfactor/emf/repository/**/*.impl.java.js` — including
`merge/Merger`, `conflict/OppositeReservations` (its Java-17 `record Claim` transpiled **directly**, no down-levelling),
`transport/WireCodec`, `model/ModelElementId`, the `client/ProjectSpace` + `client/SynchronizationController` sync
engine, `client/ChangeRecorder`/`ApiChangeRecorder`/`SyncResults`, `editsession/EditSessionSpace`/`ViewCommand`, and the
exported `MergeCoreBundle` entrypoint. **167 real `repository-core` / `repository-client` classes → JS.**

## How it stays honest (no fork of the core)

J2CL transpiles whole modules, and `repository-core` mixes the client merge code with server code (JDBC, `java.net.http`,
crypto, SLF4J) that J2CL can't emulate — and the KIE `build` goal has no source-exclude knob. So this module does **not**
depend on `repository-core` as a transpiled module. Instead it **copies exactly the browser-safe closure** into a
generated source root (`target/browser-src`, a build artifact) and transpiles that self-contained set:

- **Copied (the closure):** from `repository-core` — `merge` / `conflict` / `operation` / `model` / `change` /
  `version` / `editsession` / `validate`, plus the top-level `transport` (`WireCodec`, `Json`, …) and `api`
  value/exception types, `protocol/CommitToken`, and the `GwtIncompatible` marker; from `repository-client` — the
  `client` package (`ProjectSpace`, `SynchronizationController`, `ChangeRecorder`, `ConflictDetection`, `SyncResults`,
  the portable `PendingLog` seam …).
- **Not copied:** `server`-adjacent packages (`config`, `security`, `crypto`, `logging`, `tracing`, `protocol` bar
  `CommitToken`, `resilience`, `integrity`, `event`, `api/admin|backup|quota`, `transport/http`), the merge **audit
  cluster** (`MergeAuditExport` & co., the only `MessageDigest` user), `client/RealtimeSynchronizer` (thread-based),
  and the `client/workspace` façade (`WorkspaceSdk`, `ServerConnection`, credentials, directory, exchange) — those are
  online/host concerns already served by `@emf-vellum/client` (phase 1), not part of the offline sync *engine*.
- **Stripped, not excluded:** the filesystem durability impls (`FilePendingLog`, `DurablePendingLog`, `Header`) and
  `ProjectSpace`'s own `enableDurability(Path)` / `recover(Path,…)` overloads are marked **`@GwtIncompatible`** — javac
  compiles them (the JDK has `java.nio.file`), and J2CL strips them (and their imports) before emitting JS. This is the
  idiomatic way to keep host-only members on an otherwise browser-safe class; the browser reaches the same
  `PendingLog` seam through the OPFS store instead.

The real sources in `repository-core` / `repository-client` remain the single source of truth; nothing is forked or moved.

## The bounded port, itemised

Adopting the KIE `org.kie.j2cl.tools:j2cl-maven-plugin` `0.23.8` (transpiler `v20260527-1`) cleared the Java-17 language
wall for free (exit (a)). The **`BUNDLE_JAR` transpile** (per-class JS emit) then needed only these behaviour-preserving,
in-place fixes in the shared core:

| Language/JRE gap | Fix (in `repository-core`, behaviour-preserving) | Sites |
| --- | --- | --- |
| `Stream.toList()` (Java 16) | `.collect(Collectors.toList())`, kept immutable via `Collections.unmodifiableList` where returned | `Merger`, `ConflictResult`, `CreateDeleteOperation`, `editsession/ViewCommand` |
| `String.format("\\u%04x", …)` | manual 4-digit hex via `Integer.toHexString` | `Json` |
| `MessageDigest` | n/a — confined to the excluded audit cluster | (scoped out) |
| host-only `Path` members | `@GwtIncompatible` (stripped by J2CL, no-op on the JVM) | `ProjectSpace` + `FilePendingLog`/`DurablePendingLog`/`Header` |
| host-only `java.io` stream codec | `@GwtIncompatible` on the binary `*Stream`/`writeNeutral`/`readNeutral`/`*String` helpers (the browser uses the JSON path) | `WireCodec`, `InMemoryModelElement.readObject` |
| JRE types the KIE JRE lacks (`java.time.Instant`, `java.util.UUID`, `java.util.concurrent.CopyOnWriteArrayList`) | browser emulations in `…web.emu`, swapped into the *copied* sources by a build-time token replace | `…web/emu/{Instant,UUID,CopyOnWriteArrayList}` |

Every edit is in-place in the shared core (they compile and behave identically for the desktop/server build — verified
by `repository-core`'s and `repository-client`'s suites staying green — run them, rather than trusting a count
pinned here that only this file would have to keep updating), so there is **no parallel source
set and no sync tax** — the exit-(a) payoff over exit (b).

## Transpile → link → run — closing the gap so the gate runs

`BUNDLE_JAR` (per-class JS emit) is permissive: it only needs a referenced JRE namespace *forward-declared*. Emitting an
**optimized** bundle (Closure `ADVANCED`, `-Dmergecore.compilationLevel=ADVANCED`) does full reference resolution and
*link-checks every transpiled class*, which surfaced the gaps `BUNDLE_JAR` tolerated: the KIE JRE
(`jre-v20260527-1.jar`) **does not emulate `java.time.Instant`, `java.util.UUID`, `java.util.concurrent.CopyOnWriteArrayList`,
or the `java.io` streams** the binary `WireCodec` codec uses. (An isolated one-class probe fails identically, so this is
the emulation surface, not our code — correcting an earlier note that a probe *confirmed* those were emulated; that probe
only proved they *transpile* under `BUNDLE_JAR`.) The gap is now **closed** three ways:

- **Emulate what the parity path links to.** `Instant`, `UUID`, and `CopyOnWriteArrayList` get minimal browser
  emulations in `com.humanfactor.emf.repository.web.emu`. Super-sourcing them into `java.*` is walled by JPMS
  (`package exists in another module: java.base`), so they live in a normal package and the module pom's
  `maven-antrun-plugin` token-rewrites `java.time.Instant` / `java.util.UUID` /
  `java.util.concurrent.CopyOnWriteArrayList` to the `emu` types **in the copied sources only** (a `target/` artifact —
  the real core is untouched). `maven.main.skip=true` lets the build run without javac, so the `emu` classes need no
  sealed-package tricks; J2CL does its own frontend compilation. The parity corpus mints no ids and carries no `Instant`
  values, so these link but are never executed by the gate.
- **Strip the host-only members.** The binary `java.io` stream codec in `WireCodec` (`writeProjectStream`/`readProjectStream`/
  `encodeOpBinary`/`decodeOpBinary` and their `writeNeutral`/`readNeutral`/`writeString`/`readString` helpers) and
  `InMemoryModelElement.readObject` are `@GwtIncompatible` — the browser reaches the same wire format through the JSON
  path, so stripping the stream variants costs nothing.
- **Un-strip the reachable id mints.** `ModelElementId.create()`, `CommitToken.create()`, and
  `SynchronizationController`'s default-client-id constructor were briefly `@GwtIncompatible`; because the sync surface
  reaches them, they are restored and link through the `emu` `UUID` instead. `ModelElementId.deriveFrom` stays
  `@GwtIncompatible` (unreachable from the browser closure).

With those in place the **`ADVANCED` build links cleanly** and emits an optimized `mergecore.js`. One J2CL wrinkle
remains for the *optimized* artifact: J2CL emits `@JsType` members without a `goog.exportSymbol`, so Closure's
dead-code pass prunes the unreferenced `mergeJson`/`maxSeverity` exports from the optimized output. The **runnable gate
therefore loads the `BUNDLE_JAR` output** — which keeps every class and registers `vellum.MergeCoreBundle` as a
`goog.module` — into a Node `vm` (`parity/run-parity.mjs`), retrieves it via `goog.module.get`, and calls `mergeJson`.
The `ADVANCED` link stays valuable as the whole-closure link check; the gate runs on the un-pruned `BUNDLE_JAR` engine.

The transpiled `MergeCoreBundle.mergeJson(base, local, incoming, policy)` mirrors the Java `MergeParityFixturesTest.buildFixture`
step for step (decode → apply local → merge → encode), and the harness feeds it through `vellum-client-web`'s
`runMergeParity` / `assertParity`. **Result: 19/19 fixtures agree with the Java goldens** — the merge algebra is
byte-for-byte identical in the browser engine.

## Scope achieved, and what's next

This bundles the parity-critical **merge/conflict/operation/model/wire** core **and** the offline-sync **engine**
(`ProjectSpace` + `SynchronizationController` + `ChangeRecorder`/`ConflictDetection`/`SyncResults` over the portable
`PendingLog` / `RepositoryEndpoint` seams) — the full offline-edit → record → reconcile loop — and **runs the phase-2.8
merge parity gate against it, green**. It deliberately does **not** include the `client/workspace` façade (`WorkspaceSdk`,
`ServerConnection`, credentials, directory, exchange): those are the online connection/catalog/auth concerns already
covered by `@emf-vellum/client`, not the engine.

**Wired into the Web Worker runtime (phase 2.7), sync loop and all.** The transpiled bundle is driven through the
runtime seam: `vellum-client-web/src/runtime/engine.ts` adapts `vellum.MergeCoreBundle` and its stateful
`WorkspaceSession` to the `EngineHost` the worker host dispatches to (`createMergeCoreEngine` /
`createWorkspaceSessionEngine` / `resolveMergeCoreBundle`), and `worker.ts` (`startMergeCoreWorker` /
`startWorkspaceSessionWorker`) serves them over the main↔worker RPC channel with the workspace-mutating verbs under the
per-workspace write lock. The verb set spans the offline **edit → reconcile loop** — `openSession` → `recordAll` → `applyIncoming` (+ `project` /
`pending` / `baseVersion` / `baseProject` / `markCommitted` / `revert`) — over the real `ProjectSpace` + `Merger`, and
the host now **drives the async stores around it**: `WorkspaceHost` (`src/runtime/workspace-host.ts`) composes the
session with the `WorkspaceStore` (base-state snapshots), `PendingLogStore` (durable edit log), and `RepositoryEndpoint`
(server transport) to expose the high-level SDK verbs `open` / `record` / `update` / `commit` — persisting at
checkpoints, hoisting the network fetch around the synchronous merge, and recovering the working state on reopen. Proven
end to end by `run-parity-session.mjs` (sync loop) and `run-parity-store.mjs` (stores + crash recovery + commit). The
commit change package is the engine's exact `WireCodec.encodeChangePackage` envelope (canonized ops + a `LogMessage`
with a null client timestamp — the server stamps the authoritative version time), byte-identical to the desktop/CLI.

**The real browser worker entry is wired (`src/runtime/mergecore.worker.ts`).** A Web Worker `importScripts`es the
transpiled bundle, opens the real `IndexedDbWorkspaceStore` (snapshots) + `OpfsPendingLogStore` (durable log, on an OPFS
sync handle only reachable inside a worker) + a `fetch` `RepositoryEndpoint`, and serves the `WorkspaceHost`'s SDK verbs
over the main↔worker RPC. The main thread calls `connectMergeCoreWorker(worker, config)` to drive the init handshake and
get a `WorkspaceClient`. The orchestration (`bootMergeCoreWorker` / `runMergeCoreWorker` / `connectMergeCoreWorker`) is
injectable and unit-tested end to end with in-memory fakes (`test/mergecore-worker.test.ts`); `defaultWorkerEnv` supplies
the real stores. This completes the offline-first client loop from the SPA down to the transpiled Java merge engine.

`target/` is git-ignored; re-run the build command above to regenerate, then the `node` commands to re-run the gates.
