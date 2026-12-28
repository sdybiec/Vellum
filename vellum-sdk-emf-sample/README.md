# Vellum SDK — EMF sample (Extended Library)

A runnable, headless walkthrough of the Vellum offline collaboration loop, driven through the **EMF binding** over the
classic **Extended Library** metamodel. It is the code companion to the design note
[`docs/design/emf-extlibrary-sample-app.md`](../docs/design/emf-extlibrary-sample-app.md).

Two librarians, **Ada** and **Bob**, curate one shared library. Each edits its own checked-out copy with ordinary EMF
(`EcoreUtil.create`, `eSet`, containment `EList` edits) on a live `XMIResource`; a `NotificationChangeRecorder`
translates those EMF notifications into Vellum's neutral operation algebra, which then `share` / `checkout` / `commit` /
`update` through the client SDK spine (`ProjectSpace` + `SynchronizationController`) against an **embedded in-process
server** — so the whole thing runs with just a JDK.

## Run it

```sh
# from the repo root — run the narrated tour
mvn -q -pl vellum-sdk-emf-sample -am compile exec:java

# or run the asserting test
mvn -q -pl vellum-sdk-emf-sample -am test
```

## What the spine demonstrates today

A deterministic, asserted core loop (`ExtendedLibraryTour`):

1. **Provision & share** a seeded Extended Library (a `Library` with `Writer`s and `Book`s under `stock`, each `Book`
   authored by a `Writer`).
2. **Two checkouts** into write-through `EmfProject`s.
3. **Offline divergence** — Ada and Bob both retitle the same `Book` (a real collision) and each make disjoint edits (a
   page count, a new `Book` with its `author`).
4. **Commit with rebase** and drain — Bob's commit is rejected against Ada's moved head, rebases under
   `PreferLocalPolicy`, and re-commits; both replicas then **converge** to the one server head (asserted).

This already exercises containment (`Library.stock`), a bidirectional reference with `eOpposite`
(`Book.author` ↔ `Writer.books`), scalar attributes, element creation, and operation-based merge — the load-bearing
EMF features, end to end through the sync engine.

**Scene 4b — the trickier EMF features — is edited live.** A client reflectively edits and commits: the
`BookCategory` **enum** (set a literal, then commit a change to a different one; the `unsettable` tri-state is shown
EMF-side via `eIsSet`/`eUnset`), a `Writer` added through the `Library.people` **FeatureMap** group, and a check that
the **derived/volatile** `Writer.name` never crosses into the neutral operation model (while `firstName`/`lastName` do).
A truthful edge the scene documents: the neutral operation model tracks feature *values*, not EMF's set/unset
tri-state, so the unsettable-ness is demonstrated EMF-side rather than as a "cleared at head" commit.

**Scene 5 — conflict resolution — is wired.** Two clients edit the same `Book.title` offline;
`FineGrainedConflictDetection` (per element *and* feature) tells a genuine collision apart from coexisting edits. A
plain `update()` *reports* the collision and leaves the workspace untouched; the same collision is then resolved three
ways — keep-local (`PreferLocalPolicy`), take-incoming (`PreferIncomingPolicy`), and, across two independent collisions
in one update, an `InteractiveMergePolicy` that answers each decision on its own (keep one book, take the other).

**Scene 7 — do / undo — is also wired.** A librarian edits through an EMF.Edit `EditingDomain` + undoable
`BasicCommandStack`, recorded by a `CommandStackChangeRecorder`: a `SetCommand` retitles a `Book`, then `undo()` and
`redo()`. The recorder flushes on execute, undo, *and* redo, so each is captured as a further Vellum operation (pending
grows 1 → 2 → 3) and the model stays in lock-step with the operation log; the redone edit then commits and a peer sees
it at head. All of this is asserted by the tour, so the test guards do/undo too.

**Scenes 6, 8, 9 run over the wire.** These three need a real server (SSE push, blob upload, remote history), so the
tour starts one embedded loopback `RepositoryHttpServer` (secured, on an ephemeral port, with an in-memory blob store)
and runs them against authenticated `RepositoryHttpClient`s — still "clone and run" with only a JDK:

- **6 — live auto-update:** Bob's `AutoUpdater` subscribes to the project's event stream via `SseCommitNotifier`; when
  Ada edits a `Book` title through EMF and commits over HTTP, the server pushes a `VersionEvent` and Bob's replica
  updates itself — no polling.
- **8 — attachments:** Ada `attach`es a cover-image blob (content-hashed, uploaded on commit) and commits a File node;
  Bob checks out the reference and `open`s it to download the exact bytes.
- **9 — history & revert:** Ada builds a version history, lists it through the `HttpHistoryGateway`, tags the head, and
  checks out an earlier version to read the original title.

**Scene 10 — presence — is wired over a WebSocket.** Presence is the one scene that needs a WebSocket, so it uses a
`JettyHttpServer` with a `PresenceHub` (the JDK `RepositoryHttpServer` of scenes 6/8/9 has no WebSocket transport).
Ada and Bob each open a `WebSocketPresenceTransport` channel on the same project, `announce` their location on the same
`Library` element, and each receives a snapshot listing both peers — the "also here" co-editing signal. Because a real
socket handshake and push are genuinely asynchronous, the scene awaits the snapshot with a generous timeout.

**All ten scenes now run and are asserted.** (The tour also embeds a Jetty stack for the presence scene, since
`repository-server` keeps Jetty at `provided` scope.)

The `BookCategory` enum, the `Library.people` **feature map**, and `unsettable`/derived features are now edited live in
**scene 4b** (above); `ExtendedLibraryRoundTripTest` (in `repository-rcp/com.vellum.workbench.samples.extlibrary.tests`)
still pins the finer map fidelity (e.g. the feature-map *ordering* and unset-state preservation) that a live single edit
does not cover.

## A second sample: read-only model followers

`ReadOnlyFollowerTour` is a separate, independently runnable demonstration of a different question — **how an
application serves high-volume, near-realtime reads of a Vellum-hosted model** without polling the repository and
without the CQRS projection. It is the code companion to
[`docs/design/read-only-model-followers.md`](../docs/design/read-only-model-followers.md).

```sh
mvn -q -pl vellum-sdk-emf-sample -am exec:java -Dexec.mainClass=com.humanfactor.emf.repository.sample.extlibrary.ReadOnlyFollowerTour
```

`ModelFollower` is the reusable piece: **check out once, then tail the deltas forever.** It subscribes to the
project's version-event stream, fetches each span **outside** the reader lock and replays it **inside**, runs a
periodic reconcile as the safety net, and exposes `read(Function<Project,T>)` for the application's own read traffic.
It installs **no change recorder**, so its `ProjectSpace` never has pending work and every update is a pure
fast-forward — a follower can never conflict. It is metamodel-neutral; the Extended Library is just the model the
tour happens to replicate. An application that reads EMF objects should use `EmfFollower` from
`repository-clientkit-emf` instead, which also copes with a restored server, a refused sign-in and a restart of its own.

That lock scoping is the load-bearing detail when change packages get large, and it is why the follower does not use
`AutoUpdater`: `AutoUpdater` applies through an `UpdateGuard` wrapped around the whole of `update()`, which puts two
network round-trips inside whatever lock the guard takes. **`FollowerDelayProbe`** measures the difference — on a
4,000-operation change package it reports ~45 ms fetching (staleness; readers keep running) against ~3.7 ms
replaying (the only part that blocks a reader). The first cut of this sample held the lock across both and stalled
readers for the full ~90 ms.

```sh
mvn -q -pl vellum-sdk-emf-sample -am exec:java -Dexec.mainClass=com.humanfactor.emf.repository.sample.extlibrary.FollowerDelayProbe
```

The tour attaches three followers (a search indexer, a reporting service, a catalog API) against a real loopback
server and asserts, in order:

1. **Cold start is once** — three checkouts, and no follower ever checks out again.
2. **Push converges the replicas** — the curator commits and every follower reads the new value.
3. **Reads are local** — a 20,000-read burst causes round-trips bounded by the *reconcile cadence*, not the read
   count.
4. **The delta is a delta** — the change span that carried the edit is compared against the model's element count.
5. **Reads survive a repository outage** — the server is stopped outright; reads keep answering from the last good
   version and the version stamp freezes. Stale, never wrong, and visibly so.
6. **The replica self-heals** — the server returns, the curator commits again, and the followers catch up unaided.
   The transcript reports which channel got there first (in practice the reconcile poll beats the SSE reconnect
   backoff — which is exactly why pull stays authoritative).

`ReadOnlyFollowerTourTest` runs it under `mvn test`. A representative run serves **25,209 reads against 8 server
round-trips**; that ratio, not the timing, is the structural property the test asserts.

## The one seam to get right

The façade is metamodel-agnostic; EMF layers onto the `ProjectSpace` it hands back. When `update()` applies an incoming
span to a **live write-through `EmfProject`**, the notification recorder must be **suspended** (`recorder.suspend()` /
`resume()`), or those applied mutations echo back as new local edits. The tour's `Librarian.suspendedUpdate(...)` shows
the pattern — it is the first thing a real EMF integrator hits.
