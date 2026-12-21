# ADR 0022 — Sapwood as the browser's live model: Ecore itself, where the schema stops

- **Status:** Accepted — by the owner on 2026-12-18, once every phase (§8) was built and every precondition of
  phase 5 held (§11j, §11k). §9.3 to §9.5 stay open: acceptance decides the route, not those three. It was
  proposed on 2026-12-11; rejected on 2026-12-13, when its spike passed three of the four gate cases and failed the
  containment loop, under its own rule that a failed gate withdraws it rather than patches it; and reopened by the
  owner on 2026-12-16, once the loop was closed at the merge and the server, not in this record's adapter, and all
  four passed (§11b). All five phases are built (§11b, §11d to §11h); phase 5's package, `@emf-vellum/sapwood`, is on
  npm since Vellum 1.1.2, with `@emf-vellum/client` and the rest (§11p). It answered the
  stop condition of
  [ADR 0021](0021-the-boundary-of-the-conformance-schema.md) (§4.5): when the browser needs EMF's runtime, the need
  is met with Ecore itself in the browser, decided in its own record. This is that record.
- **Date:** 2026-12-11
- **Deciders:** Vellum maintainers, with Sapwood's maintainers for §6 and §9
- **Related:** [ADR 0021](0021-the-boundary-of-the-conformance-schema.md) (the schema carries Ecore's structure as
  data and never EMF's runtime), [ADR 0015](0015-vellum-in-the-browser-offline-first-spas.md) (the browser tier: the
  transpiled merge engine in a worker, the durable pending log, the offline-first loop),
  [ADR 0019](0019-optional-per-writer-metamodel-conformance.md) (the conformance schema and its one validator),
  [metamodel-aware-merging.md](../design/metamodel-aware-merging.md) (step 4, and the failing tests written for it),
  [dangling-references.md](../design/dangling-references.md)

## 1. Context

A browser app on Vellum writes its own operations. `WorkspaceFacade.edit(ops)` takes wire-format operations against a
plain JSON model, and nothing between the app and the server knows the metamodel the way a live EMF model does. On
the desktop the app edits EMF objects and a recorder turns EMF's notifications into operations, so the model itself
keeps both ends of a two-way reference, refuses a duplicate in a unique list, will not hold a containment loop, and
never stores a derived feature. In the browser each of those is the app's job, and each is an open or recently
closed defect:

| What a live EMF model does for the desktop | In the browser today |
| --- | --- |
| writes both ends of a two-way reference | the app must write both; one end lands as half a pair (`PlainModelClientsNeedTheSchemaTest`, gated, failing) |
| knows which lists are unique | the app must mark each operation `unique`; unmarked, two users' same add is refused as a duplicate (same test class) |
| cannot hold a containment loop | a merge on the plain model commits one (same test class) |
| does not store a derived feature | on a project with a metamodel the server refuses the write since 2026-12-11, because nothing on the client could stop it |
| a delete removes the references to its target | the client removes them at commit since 2026-12-11, because the app did not |

Step 4 of the merging note proposes to close the first three by teaching the browser's recorder and merge to read the
conformance schema. That makes the schema a second, partial runtime for Ecore, one rule at a time, which is the growth
ADR 0021 was written to stop. ADR 0021's alternative was Ecore itself in the browser, and it said plainly that
neither route to that had been assessed.

One now can be. [Sapwood](https://github.com/sdybiec/Sapwood) is a clean-room TypeScript implementation of Ecore from
the same family as Vellum, read for this record at commit `2c53580` (2026-12-11).

## 2. What Sapwood is, as read

Stated from its repository at that commit. It was read, not built: none of its tests were run for this record.

| | |
| --- | --- |
| **Built** | `@sapwood/core`: Ecore bootstrap from an `.ecore`, reflective `EObject` and `EList`, containment, opposites, multiplicity, uniqueness, unsettable and derived features, typed notifications in Java EMF's order, adapters and a content adapter, resources, URIs, resource IDs with generated UUIDs, emfjson, feature maps. Its phase 1 gate is recorded as passed. No runtime dependencies. |
| **Partly built** | `@sapwood/xmi`: reader and writer, with a byte-for-byte round trip of Java-written files as the phase 2 gate. Open there: wildcards, the text of mixed content, feature-map members with opposites. |
| **Not built** | `@sapwood/change` (change recorder, the Sapwood Protocol's change format, transactions), the code generator, the editing domain, `@sapwood/sync`, UI bindings, version detection. |
| **How it is held to EMF** | A conformance suite: scenarios whose expected results are recorded from Java EMF, eighteen families at that commit. Deviations are listed. |
| **Status** | Unpublished; packages are at `0.0.0`. Node 22 or newer. EPL-2.0, as Vellum is. Which project adopts it first is one of its open questions. |

Two things in its specification bear directly on Vellum.

**It plans its own sync.** A WebSocket protocol in which the server applies a change if nothing since the client's
base touched the same object and feature and otherwise rejects it, and the client then undoes its pending changes,
applies the server's and re-executes its *commands*. The specification calls the server test infrastructure and says
projects that need one build their own. It also lists Vellum as a browser storage engine: *"IndexedDB cache plus
pending queue, reconciled through the server"*.

**It is clean-room.** No code may be ported or translated from Java EMF or from other Ecore implementations
(Sapwood's decision 0001).

## 3. Decision

**3.1 Sapwood is the browser's live model, and it is optional.** An app that wants EMF's semantics in the browser
edits a Sapwood model. An app that does not keeps writing operations against the plain model, exactly as today.
Nothing in `@emf-vellum/client` comes to depend on Sapwood.

**3.2 Vellum keeps sync, merge and durability.** The operation log, the server, the three-way merge with its
policies and conflict inbox, the transpiled engine and the crash-safe pending log are unchanged. Sapwood supplies the
model the user edits, and nothing about how edits travel.

**3.3 The seam is an adapter with two halves**, a new package in this repository, the browser's counterpart of
`repository-clientkit-emf`:

- *a recorder*: a Sapwood content adapter that turns each notification into the Vellum operation the desktop's
  `NotificationTranslator` would have produced, and passes them to `WorkspaceFacade.edit`;
- *a write-back*: after an update, a resolve or a revert, the changes are applied to the Sapwood model with the
  recorder suspended, as `OverlayDiff` writes a merge's result into a live EMF model.

**3.4 The recorder reads notifications, not change descriptions.** Vellum's log is ordered forward operations with
their old values. EMF's change model describes how to go *back*. Notifications are what the desktop records from, and
they are in Sapwood's core today, so the adapter does not wait for `@sapwood/change`.

**3.5 The schema stops growing toward a runtime.** For apps on the adapter, step 4 of the merging note is met by the
model: opposites, uniqueness and containment are Sapwood's to keep. `ConformanceSchema` stays what ADR 0021 says it
is — the facts the server's validator reads. The plain-model path keeps its limits, documented, and the server keeps
refusing or recording what breaks them.

**3.6 The merge is not rewritten and does not move.** It stays the Java merge, transpiled, running on its own copy of
the project in the worker. One merge on both clients is the property the parity fixtures exist to hold.

**3.7 Not before Vellum 1.0.0.** A release does not take a dependency on an unpublished `0.0.0` package.

## 4. Reasoning

**Why a live model and not more schema.** Every row of the table in §1 is the same gap: something EMF does by
*running*, which a description of EMF cannot do. Keeping both ends of a pair is behaviour. So is refusing a loop. ADR
0021 drew its line between facts that are read and behaviour that is run, and each of these is on the far side of it.
Step 4 as drafted would have crossed the line three times and called it reading the schema.

**Why Sapwood and not the other route.** ADR 0021 named two: an existing JavaScript Ecore, or EMF's own core
transpiled. Sapwood's first decision records a review of the existing ones: ecore.js had core semantics missing or
incorrect and had been inactive since 2018. Transpiling EMF's core has not been attempted here and
is not assessed by this record either; what Sapwood has that a transpile would not is a suite that holds it to Java
EMF scenario by scenario, which is the same evidence this project asks of its own merge.

**Why the merge stays where it is.** This project's merge defects were found by randomized runs over many days, and
fixed in one body of code that both clients run. A second merge in TypeScript would start that count again with
nothing to hold it to the first.

**Why the adapter is the risk, and is smaller than it was.** Most of the defects this ledger records in December
2026 were in the desktop's live-model integration: list order under opposites, a live model echoing the far end of a
reference, derived features meeting the diff writer. A TypeScript twin of the recorder and the write-back will meet
them again. But the merge no longer runs on the live model — it runs on an overlay and writes a finished result — so
the surface that touches the live model is the recorder and the write-back and nothing else. The desktop had more.

**Why sync ownership has to be said now.** Sapwood's planned protocol and Vellum's disagree about who decides a
conflict and what the client does afterwards. Neither is wrong; they are different products. A Vellum-backed app
cannot run both. `@sapwood/change` and `@sapwood/sync` are not written, so today the question costs a paragraph in
each project's specification, and after they exist it costs an adapter between two wire formats and two sets of
offline semantics.

## 5. Options considered

| | Option | Outcome |
| --- | --- | --- |
| A | **Recorder and write-back adapter.** Sapwood is the live model; Vellum is unchanged underneath. | **Chosen** (§3). |
| B | **Metamodel only.** Use Sapwood to load an `.ecore` in the browser or Node — XMI import and export, typed operation builders — with no live model. | Not chosen on its own: it leaves every row of §1 where it is. It arrives with A. |
| C | **Vellum behind the Sapwood Protocol.** Vellum's server speaks Sapwood's sync protocol to `@sapwood/sync` clients. | Not now. The protocol is unwritten, and its conflict rule is not Vellum's. Raised with Sapwood under §6. |
| D | **The engine merges on Sapwood objects.** The transpiled merge runs on the Sapwood model directly, as the desktop's runs on EMF, so the browser holds one copy of the model. | Deferred. It needs the model and the engine on one thread and a Java interface implemented across the transpile boundary. Worth revisiting if the second copy (§7) is measured to hurt. |
| E | **Rewrite the merge in TypeScript on Sapwood.** | Rejected (§3.6). |
| F | **Keep extending the schema** (step 4 as drafted). | Rejected for apps on the adapter (§3.5). It remains the only route for plain-model apps, and whether to take it for them is step 4's decision, not this one's. |

## 6. What has to be agreed with Sapwood

Sapwood is a separate project with its own decisions; these are requests, not consequences.

1. **Sync ownership.** For a Vellum-backed app, Vellum's client owns the pending queue, the merge and the conflict
   decision, and `@sapwood/sync` is not in the path. Sapwood's specification lists Vellum as a storage engine
   *reconciled through the server*; the sentence should say which server and whose rules.
2. **The change format.** If the Sapwood Protocol's change format is to be the family's interchange for changes, it
   should map onto Vellum operations without loss: objects by ID and never by path, list changes with their index,
   old values present, both ends of an opposite as separate changes in notification order. Sapwood's identity rule
   already says IDs. The rest is cheap to ask before the format exists.
3. **Where the adapter lives.** Here. It mirrors this project's `NotificationTranslator` and `EmfModelMapper`, which
   are Vellum's code over EMF's API and not EMF's code — but Sapwood's clean-room rule is Sapwood's to interpret, and
   keeping the adapter out of its repository keeps the question from arising.
4. **Vellum as first consumer.** Sapwood asks which project adopts it first. The spike in §8 would exercise its
   notification order, its resource IDs and its feature maps under a real recorder before its 1.0, and would need
   the gaps it lists (feature-map members with opposites, among them) either closed or known.

**Answered (2026-12-17).** Sapwood accepted its ADR 0049: an app synced by Vellum uses Sapwood's core and not the sync
add-on, and Vellum owns the pending queue, the merge, the conflict decisions and the server for it (§6.1). The
protocol's change format need not carry Vellum's operations (§6.2). The adapter lives here (§6.3). Vellum is not the
sync add-on's first adopter; Sapwood's specification now says so (§6.4). See §11i.

## 7. Consequences

- **Two copies of the model in the browser**: the engine's, in the worker, and Sapwood's, where the UI can bind to
  it. Not measured. The engine's copy alone costs seconds to encode and parse at 100,000 elements (the merging note,
  §8).
- **The write-back needs a change, not a project.** An update can return the whole merged project today, and that
  encoding was most of an update's cost before it became opt-in. The adapter needs what the update applied —
  the incoming span and the rewritten pending edits — which the host already holds for its journal and does not
  return.
- **Identity.** Vellum needs a stable ID on every element. Sapwood resources can generate them, and keep an ID
  through a remove and re-add. The mapping between a Vellum element ID and a Sapwood resource ID is one-to-one and
  has to be stated, including for a document loaded without IDs.
- **Shape.** Vellum's project is a flat list of elements with containment as references and maps as their own
  structure; Ecore's is a containment tree in which a map's entries are contained objects. `EmfModelMapper` settles
  that mapping for the desktop, and the adapter has to make the same choices, case by case.
- **Metamodels come from the server.** Vellum's server stores each project's metamodel and a catalog by namespace
  URI, with a hash, and Sapwood bootstraps from an `.ecore`. A dynamic model needs no build step. Generated typed
  classes wait for Sapwood's code generator.
- **A new parity obligation.** For the same scripted edits, the TypeScript recorder must produce the operations the
  Java recorder produces. Without that gate the two clients record differently and the merge cannot know.
- **Plain-model apps are a second class of client, by choice.** They exist today, they are simpler, and for a
  project with no Ecore metamodel they are the only kind. Their limits become a documented property of the path.
- **A dependency on a project that has not shipped.** If Sapwood stalls, apps on the adapter stall with it and
  plain-model apps do not. That is the reason for §3.1.

## 8. Implementation phases

Each phase has a gate, and none is started by this record.

1. **A record-only spike.** A Sapwood model built from a testkit project's metamodel and state; a content adapter
   producing Vellum operations; those operations through `openTestWorkspace` on the real engine against a governed
   in-memory server. *Gate:* the browser equivalents of the three gated cases in `PlainModelClientsNeedTheSchemaTest`
   pass with no operation written by hand — a whole pair from one `eSet`, one entry from two users' same add, no
   loop — and a write to a derived feature produces no operation at all. If they do not pass, this record is
   withdrawn rather than patched.
2. **The recorder parity gate.** Scripted edits run on the desktop recorder and on the adapter; the operations are
   compared. The desktop's side is recorded as fixtures, as the merge's are.
3. **Write-back.** An update that returns what it applied; the adapter applying it with the recorder suspended; a
   reload that rebuilds the Sapwood model from the workspace. *Gate:* the convergence harness, with a Sapwood-backed
   app as its edit function, over the seeds the testkit already runs — every user holds the head, every version is
   well-formed — and a live-against-plain property test of the kind that found the desktop's ordering defects.
4. **Measured.** Memory and open time with both copies at 10,000 and 100,000 elements. This is the evidence for or
   against option D.
5. **Published**, once Sapwood is: the package, a guide, and an example app moved onto it.

## 9. Decisions this record leaves open

1. ~~Whether Sapwood agrees to §6.1, and what its specification then says about Vellum.~~ Settled 2026-12-17: it does
   (Sapwood ADR 0049), and its specification says Vellum uses the core and syncs through Vellum (§11i).
2. ~~Whether the Sapwood Protocol's change format and Vellum's operations converge, or stay two formats with a
   mapping.~~ Settled with 1: they stay two, and no mapping is needed, since a Vellum-backed app never speaks the
   protocol.
3. Whether step 4 of the merging note is still built for plain-model apps, in part or at all.
4. Whether the adapter records from notifications permanently, or moves to Sapwood's change recorder once it exists
   and is shown to carry order and old values.
5. Whether an app built on generated classes may open a project whose metamodel is newer than its build. Sapwood
   lists the same question; Vellum's answer on the desktop is upgrade on checkout.

## 10. What this record does not establish

- That Sapwood's core behaves as its documents say. It was read at one commit. Its suite was not run here, and its
  deviations list was not checked against what Vellum's recorder depends on.
- That the adapter is small. Its desktop counterpart is where most of the defects this ledger records for December
  2026 were found.
- Any cost. Nothing in §7 is measured.
- That EMF's own core, transpiled, would be worse. It was not tried.
- Anything about mobile shells or a second native runtime, which Sapwood's vision includes and this record ignores.

## 11. As run: the phase-1 spike (2026-12-13)

Built as `vellum-sapwood-spike/`, against Sapwood at `d09fb9c` — forty commits past the `2c53580` §2 was read at,
with `@sapwood/change` and the code generator now in it. A spike: outside every workflow and sweep, reaching Sapwood
by a path alias. Its recorder is the desktop `NotificationTranslator` cut down to the gate's shapes; its mapper is
`EmfModelMapper` cut down likewise. The metamodel is `PlainModelClientsNeedTheSchemaTest`'s, written as an `.ecore`
that Sapwood's XMI reader and Vellum's Java projection both read, so the in-memory server judged every commit by the
schema a governed server would derive. Each user edited through Sapwood's API; no operation was written by hand.

| Case | Result |
| --- | --- |
| One `eSet` of one end of a two-way reference | **Passed.** Sapwood reports both ends, the far end first as Java EMF does, and both are recorded. A second `eSet` to a new partner releases the old partner's end too. The control — one end written by hand — is refused as half a pair. |
| Two users add the same item to a unique feature-map member | **Passed.** The map's notification is recorded with `unique` read from the member's declaration, and the merge absorbs the second add. The control, without the mark, has the second user's sync refused. |
| A write to a derived feature | **Passed — by the recorder's rule, not the model's.** Sapwood stores a derived feature the class does not compute, and notifies; the recorder drops writes to transient features. The control is refused. |
| Two users each move an item under the other | **Failed.** Each move is recorded correctly, as one `reparent`. Head ends with `i1` and `i2` inside each other. |

**Why the fourth cannot pass, and what this record got wrong.** §3.5 said that for an app on the adapter
"opposites, uniqueness and containment are Sapwood's to keep". Two of the three are, because each is a property of
one user's edit and the model shapes the edit. A containment loop is not: each user's move is sound in that user's
model, and the loop is made by the **merge**, which runs in the engine on the plain model and never consults the live
one. Sapwood would refuse the loop if asked — it rejects containment cycles, deviation D1 from Java EMF, which accepts
them (checked against EMF itself for this section) — but nothing asks it. A write-back (phase 3) would only meet the
loop after it had been committed. Closing it needs something at the merge: the merge consulting the live model, which
is option D in §5, or the plain-model merge refusing the move from the schema's containment facts, which is the
neutral-merge option the owner declined on 2026-12-09.

**What else the spike found in Sapwood**, each worked around in the spike and none a Vellum defect:

- *Proxies to Ecore's own types do not resolve.* An `.ecore` read by `@sapwood/xmi` keeps `eType` proxies such as
  `http://www.eclipse.org/emf/2002/Ecore#//EString`, and `resolveAll` leaves them: a resource set finds a proxy's
  resource only among those it holds, never through its package registry by namespace URI, where Java EMF's
  `ResourceSetImpl.getResource` finds a registered package. A feature-map attribute so loaded is not a feature map.
  No Sapwood test uses a type from an `.ecore` it has read. The spike binds them by hand.
- *The state of the model while a containment REMOVE is delivered differs from Java EMF.* On Java EMF the object
  already has its new container when the old one's REMOVE arrives — checked against EMF itself — and the desktop
  translator relies on that to tell a move from a delete. Sapwood delivers the same notifications in the same order
  with the object still in its old container. Its conformance suite compares notification order, not the state a
  listener reads during one, and its deviations list does not mention it. The spike's recorder holds the REMOVE
  until the next notification settles it.
- *Sapwood has decided Vellum is the first adopter of its sync add-on* (its roadmap and specification, 2026-12-13:
  "Bindery first, then Vellum with the sync add-on in phase 3"). That is the opposite of §6.1 here, which asked that
  Vellum own sync for a Vellum-backed app. Neither decision was taken with the other in view.

**What the spike does not establish.** Only the gate's shapes: no deletes, creates under a merge, maps, attributes
beyond one string, or write-back. One metamodel. Nothing measured. And the three passes say what a recorder over
Sapwood can do; they do not say Sapwood is the right live model, which the failed case leaves open.

**What is left standing.** The two problems §1 listed that are properties of one user's edit — half pairs, and the
unique mark a plain-model app must remember — are solved by a live Ecore model and a recorder, shown here. Whether to
pursue that without the containment claim, and how to close the loop at the merge, are decisions for a new record.

### 11a. Widened past the gate (2026-12-16)

The spike was extended to the shapes §11 says it did not reach, at the owner's request and with this record still
rejected: creates with a subtree, deletes, integer, boolean, enum and unset attributes, a multi-valued string with
moves, a string-to-string map, and two-user merges of each. Against Sapwood `ec48ea2`, which has Sapwood's fixes for
the first two differences in §11 (Sapwood issues #40 and #41); the workaround for the first is gone and the recorder now
decides a move from a delete at the REMOVE, as the desktop's does. The new check is the strongest the spike makes: for
one user, **the author's Sapwood model, mapped as `EmfModelMapper` maps an EMF model, equals head** after the commit.

**Every widened case passes**, two after a fix to the recorder:

- *A value the model no longer counts as set.* Sapwood reports an unset enum as a SET to its first literal; the
  recorder sent the literal and head held a value the mapper leaves out. It now records an attribute as absent
  whenever `eIsSet` says so. The desktop's translator and mapper read as if they disagree the same way; that was not
  checked.
- *A change naming an object not yet in the model.* Building an item and pointing it at an existing one before adding
  it made the existing item's opposite end notify while the new item had no ID, and the recorder threw out of the
  app's own `eSet`. Such a change is now kept and recorded right after the item's create.

**Two outcomes that are not the recorder's:**

- *A deleted item's citations stay in the author's model.* Head is right (the workspace removes them at commit), but a
  plain remove leaves references to the removed object, in Sapwood as in EMF, and Sapwood has no `EcoreUtil.delete`.
  An app would need one, or a write-back, before its model and head agree after a delete.
- *A child created under an item another user deletes lands with no container*: a second root beside the library.
  A control writing the same operations by hand gets the same head, so this is the plain-model merge's outcome for any
  client; no structural check flags it, because an element with no container is a root.

Five faults injected into the recorder each failed at least one case. Still not established: write-back, a second
metamodel, generated classes, cost, and anything the merge does with a live model in the loop.

**On the containment loop**, asked of this record since: Sapwood knows the containment and refuses a cycle in its own
model, but no Sapwood model ever holds this one. Each user's model holds only that user's valid move; the loop is made
by the merge in the engine, on the plain model, and reaches the server from there. A Sapwood model would meet it only
on write-back, after the server holds it. Using Sapwood's knowledge would mean the merge asking the live model before
keeping a move, as the desktop merge asks the EMF model, and in the browser the engine and the live model are on
different sides of an asynchronous boundary.

### 11b. The loop case passes (2026-12-16)

The owner decided to close the loop at the merge and then at the server (`metamodel-aware-merging.md`, decision 2 and
§8 *Containment loops*). The browser's merge now receives the project's schema, knows which features contain, and drops
a kept move that would close a loop, as the desktop's does on a live model; the server refuses a commit that leaves an
element inside itself. Case 1 of the gate, the one case that failed, passes with no change to the spike's recorder,
and is an ordinary test since. It passes because of the merge, not because of Sapwood, which is what §11 said it would
take. Whether that reopens this record is the owner's decision; its status is unchanged here.

### 11c. Reopened (2026-12-16)

The owner reopened this record once its gate was met: the browser equivalents of the three gated cases pass with no
operation written by hand, and a write to a derived feature produces none (§8, phase 1). Two things about that are
worth stating plainly, because they change what the record claims:

- **The gate was met partly outside this record.** The containment loop passes because the merge now reads the
  project's schema and the server refuses a loop (§11b), which serves every browser app, Sapwood or not. §3.5's claim
  that "opposites, uniqueness and containment are Sapwood's to keep" holds for the first two only: they are properties
  of one user's edit, and the live model shapes it. Containment loops are the merge's to keep.
- **The rule that withdrew it was applied, then superseded by a decision, not by a patch.** Nothing in the spike's
  recorder changed to make case 1 pass; a decision about the merge (`metamodel-aware-merging.md`, decision 2) did.

What reopening does not do: decide §6 with Sapwood's maintainers (their issue #42 is open, and their roadmap still
names Vellum as the first adopter of their sync add-on), or start phase 2. Phase 2, the recorder parity gate against
the desktop recorder, is the next step if this record goes ahead; §11a's widened cases are a start on its shapes but
not the gate.

### 11d. As run: phase 2, the recorder parity gate (2026-12-16)

Eleven scripted edits run on the desktop recorder over a dynamic EMF model and on the spike's recorder over a Sapwood
model of the same `.ecore`; the desktop's operations are kept as fixtures (`vellum-sapwood-spike/parity/`). **Ten match
exactly, in order. One differs at one operation, and the defect is the desktop's:** unsetting a non-unsettable enum,
the desktop records the enum's default as the new value, while its own model mapper leaves an unset attribute out of
the element, so after the commit head holds the default and the author's replica does not count it as set. The spike
records absent, which keeps head and replica equal; the difference is pinned, not matched. A second difference, the
order of a link set on a new item before the item is added, was the spike's, and the spike now records it as the
desktop does.

Five faults injected into the spike's recorder each failed at least one script. The gate does not cover generated
classes, a second metamodel or write-back's operations, and its fixtures are regenerated by hand, so a later change to
the desktop recorder is caught only when they are. Whether to fix the desktop's unset-enum recording is a separate
decision: it changes what the desktop records.

**The owner decided to fix it, the same day.** The desktop recorder now records an attribute's old and new values as
absent whenever EMF does not count the attribute as set, which is what its mapper has always written; an unsettable
attribute set explicitly, even to its default, stays set. Regenerating the fixtures moved one more operation into
agreement, an old value at its default that both recorders had written as the default, and the spike now records it as
absent too. **All eleven scripts match exactly**, with nothing pinned
(`AnAttributeAtItsDefaultIsRecordedAsUnsetTest` holds the desktop side).

### 11e. As run: phase 3, write-back (2026-12-16)

`vellum-sapwood-spike/src/writeback.ts` makes a Sapwood model hold exactly the workspace's `project()`: it creates
what is missing, places every containment list (which also drops what the project no longer holds), sets attributes,
multi-valued attributes, maps, the feature map and reference membership, and then orders every many-valued reference
by moves alone, which do not touch the opposite end, so ordering one list cannot disturb another. A reference that a
pending delete left behind points at a detached object, as a cut leaves it in EMF. The recorder gained
`suspended()`, so nothing written back is recorded as an edit.

**It works from the state, not from what an update applied**, which departs from §8's wording. The same function then
serves an update, a reload and a model rebuilt from nothing, and needs no engine change; the price is a read of the
whole project per call, which is phase 4's to measure. An update that names what it applied is the optimisation if
that read proves too slow.

**The gate passes**: the testkit's convergence run over its eight seeds, three users each, with a Sapwood-backed app
whose model is written back before every edit and rebuilt from nothing about one edit in seven, every edit made
through Sapwood's API and recorded by the spike, against a server refusing anything its metamodel rejects. Every user
holds the head and every version passes the server's validator. Five faults in write-back and the recorder's pause
(the order pass skipped, roots never removed, an absent attribute never unset, stray references forgotten, the
recorder not paused) each fail a test.

**It found a defect in the testkit, not in write-back.** The run reported a reload as changing a workspace when two
users had each created an item at one position: the reload listed the same elements in another order. Element order
is not part of a Vellum model (`ProjectDigest`), so the run's reload check now compares elements by id, at the
owner's decision; a test on the real engine reproduces it without Sapwood.

**Not established:** a live-against-plain property test of the kind that found the desktop's ordering defects (§8
names it beside the convergence run; the convergence run compares the live model to the workspace on every edit,
which covers much of it but was not built as one); generated classes; a second metamodel; and any cost.

### 11f. As run: phase 4, the measurements (2026-12-17)

`vellum-sapwood-spike/measure/`: a library shaped like the spike's metamodel in use, three runs per size each in its
own process, heap read after a full collection, on Node 22 in one 4-core container.

| Elements | Engine copy | Sapwood copy | Open workspace | Rebuild Sapwood model | Update | Read whole project | Write-back |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 10,000 | 27.3 MB | 9.5 MB | 0.54 s | 0.22 s | 9 ms | 0.53 s | 0.13 s |
| 100,000 | 271.5 MB | 95.1 MB | 5.4 s | 4.8 s | 12.6 ms | 6.4 s | 1.5 s |

**On option D (§5):** the second copy costs about a third of what the engine's own copy does (0.95 KB an element
against 2.7 KB), so one copy would save that third. That is the case for D in numbers, and it is not decisive: the
engine's copy is the larger cost, and D does nothing about it.

**On write-back (§11e):** working from the whole state is what hurts. After one remote edit at 100,000 elements the
update itself takes 12.6 ms; reading the project takes 6.4 s and the write-back 1.5 s, to change one attribute. The
read is the engine encoding the whole model, the cost the opt-in `mergedProject` removed from every update on
2026-12-10. **An update that says what it applied is therefore a precondition for write-back on a large model**, which
is what §8's phase 3 asked for in the first place; the state-based write-back stays right for a reload and a first
open, where the whole model is wanted anyway.

**Not measured:** a browser (this is Node); the worker split, where the engine's copy would be in a worker and the
Sapwood copy on the main thread (here both are in one heap); memory outside the JavaScript heap; other metamodels.

### 11g. An update that says what it changed (2026-12-17)

At the owner's decision, after §11f. `update(policy, { withChanges: true })`, `resolve` and `commit` in
`@emf-vellum/client` now return `changes`: every element the call may have changed in the working project, as the
workspace holds it, and the ids it no longer holds. The engine encodes just those (`WorkspaceSession.elementsJson`, new
and optional; without it the host reads the project and picks them out). The ids are every element named by the
incoming operations, the pending edits before the merge, and the pending edits after it; for a commit, by its removal
of references to deleted elements, the one change a commit makes to the working project. The working project is the
base plus pending, so an element none of those name cannot have changed: over-inclusive, never short. A refused
commit leaves its removals pending, and the next update's changes name them.

The spike's `writeBackChanges` applies only those elements. **One remote edit at 100,000 elements now costs 1.6 ms to
update and 0.3 ms to write back**, where reading the whole project and writing it back cost 7.0 s and 1.8 s (three
runs each, one process per run; the changes path is the second update of its run, so it is also the warmer one, and
both paths took one attribute).

**What the gates found on the way**: the commit's reference cleanup changed the working project without saying so,
which is why `commit` reports changes too; a child left behind by another user's delete of its parent had to be put at
the top even while still inside its detached parent; and a defect in the spike's recorder, a move to the end of a list
recorded at index 0, because Sapwood delivers the old container's REMOVE before the object is in its new list, where
Java EMF has it in both. The recorder took the index from the ADD that completes the move until Sapwood fixed the
order (its issue #74, PR #75, merged 2026-12-17); the workaround is now removed, the recorder reads the index during the
REMOVE as the desktop's does, and a new parity script holds it to the desktop's operations.

**Tests**: a testkit test on the real engine applies only the reported changes to a mirror over random edits by
another user and its own, six seeds; the spike's write-back-by-changes gate does the same with three Sapwood-backed
users against a strict server, six seeds. Faults caught: pending edits before or after the merge left out, the
commit's cleanup not reported, the move index left at the REMOVE's guess, an orphan left in its detached parent.
**Not shown necessary**: collecting the references inside a created or deleted subtree; left in, as it can only add
elements, never drop one.

**Not established**: a change larger than one attribute (a big paste or delete scales with its size, and the first
unknown id makes write-back walk the model once); the worker split; a browser.

### 11h. Phase 5, built unpublished (2026-12-17)

At the owner's decision, ahead of phase 5's preconditions: Sapwood is not published (`0.0.0`), Vellum 1.0.0 is not
released (§3.7), and Sapwood has not answered §6.1 (its issue #42). `vellum-sapwood-web` is the package phase 5 names,
built so that publishing is the only step left: `@emf-vellum/sapwood`, `private`, in no workflow and no release, reaching
Sapwood by path as the spike does. The spike's mapper, recorder and write-back moved into it, and the spike's gates run
against those sources. New: `SapwoodBinding`, which opens a resource from a workspace and then records, updates,
commits and reloads, writing back by the elements each call names (§11g); a guide (`GUIDE.md`, in the package rather
than on the published docs site, which documents only what can be installed); and an example, two librarians with one
offline, run as a test.

**Tests**: four binding tests against the real engine and a refusing server, and the example. Faults caught: an
update's changes not applied, a commit's not applied, a reload recorded as an edit. **Not built**: a browser example
app (nothing bundles Sapwood for a browser yet), and the move of an existing example app onto it that §8 names; both
wait for a published Sapwood.

### 11i. Sapwood agrees on sync ownership (2026-12-17)

Sapwood's issue #42, raised under §6, had no answer for most of this record's life. At the owner's direction it was
raised again as a proposed decision record in Sapwood's own format (Sapwood PR #77), and the owner then accepted it
there (Sapwood PR #78, which closed #42). **Sapwood ADR 0049**: an app synced by Vellum uses `@sapwood/core` (and
`@sapwood/xmi` for metamodels), not the sync add-on; Vellum owns the pending queue, the merge, the conflict decisions
and the server; the adapter lives in Vellum's repository; and Vellum is not the sync add-on's first adopter, which
Sapwood's specification and phase 2 roadmap now say. Nothing in Sapwood's sync add-on, protocol or reference server
changed.

The record also names what Vellum relies on: the order of Sapwood's notifications and the model's state while each is
delivered, as Sapwood's conformance scenarios `notifications/observed-container` and `notifications/observed-index`
record it, and asks that a change to those traces come with a note to Vellum.

**Phase 5's preconditions after this**: Sapwood published (still `0.0.0`) and Vellum 1.0.0 released (§3.7) remain;
§6 is no longer one of them. §9.1 and §9.2 are settled; §9.3 to §9.5 stay open.

### 11j. Sapwood published; the preconditions hold (2026-12-18)

Sapwood's JavaScript packages are published on npm under a new scope: `@emf-sapwood/core`, `@emf-sapwood/xmi`,
`@emf-sapwood/validation` and `@emf-sapwood/sync`, each at `0.1.0`. Vellum 1.0.0 was released on 2026-12-17, and
1.0.1 after it. With §11i, **every precondition phase 5 named now holds**: Sapwood published, Vellum 1.0.0 released
(§3.7), and sync ownership settled. The table in §2 describes Sapwood as it was read, at `0.0.0`, and is left as
written.

`@emf-vellum/sapwood` and the spike now depend on `@emf-sapwood/core` and `@emf-sapwood/xmi` at exactly `0.1.0` from npm,
in place of the path mappings into a Sapwood checkout. The imports were renamed and nothing else in the code changed.
Run with the local Sapwood checkout moved aside, so only the published packages could be reached: the binding's four
tests and its example pass, and the spike's 40 gate tests pass (phase 1's cases, the parity gate, write-back and
convergence). The spike first failed all 40 with `eContents is not a function`: it imports the binding's sources,
which resolved Sapwood from the binding's `node_modules` while the tests resolved it from the spike's, so two copies of
the core were loaded and an object made by one was not an `EObject` to the other. The spike's test config now
resolves both to the binding's copy. An app has one copy, so this was the spike's layout and not a Sapwood defect.
The measurements were not rerun.

**What is still not done**: publishing `@emf-vellum/sapwood`. It depends on `@emf-vellum/client`, which the owner has
decided to keep off npm for now (2026-12-17), so it stays `private`, in no workflow and no release. §9.3 to §9.5 stay
open, and this record stays Proposed until the owner decides it.

### 11k. Accepted (2026-12-18)

The owner accepted this record on 2026-12-18. What it decides: a browser app that wants EMF's semantics edits a
Sapwood model; `@emf-vellum/sapwood`, in this repository, records its notifications as Vellum operations and writes
merges back; Vellum keeps sync, the merge and durability (§6.1, agreed by Sapwood's ADR 0049). The evidence it set out
to gather is in §11 to §11j: phase 1's four cases, widened to deletes, creates, maps and more attribute kinds; the
recorder parity gate against the desktop's fixtures; write-back under the convergence harness; the measurements; and
the package, its guide and its example, tested against Sapwood's published `0.1.0`.

**What acceptance does not change.** `@emf-vellum/sapwood` stays `private` and in no workflow, because `@emf-vellum/client`
is kept off npm by a separate decision (2026-12-17); publishing it waits on that one, not on this record. §9.3 to
§9.5 stay open. And §10's limits still hold where §11 did not test them: Sapwood's own conformance suite was not run
here, and EMF's core transpiled was never tried as an alternative.

### 11l. Sapwood 0.2.0 (2026-12-18)

Sapwood published 0.2.0 of its packages, which now also include `@emf-sapwood/edit`, `@emf-sapwood/change` and
`@emf-sapwood/storage`. `@emf-vellum/sapwood` and the spike moved from `@emf-sapwood/core` and `@emf-sapwood/xmi` at
exactly `0.1.0` to exactly `0.2.0`. No code changed. Bindery's browser Vellum engine needed this move: it uses this
binding with Bindery's other browser packages, which moved to Sapwood 0.2.0, and an app that loads two copies of
Sapwood's core can't mix their objects (the spike's §11j failure). Run against the published packages: the binding's
typecheck, its four tests and its example pass, and so do the spike's typecheck and its 40 gate tests. The
measurements were not rerun. This changes nothing that §11k decided.

### 11m. Sapwood 0.4.0 (2026-12-19)

Sapwood published 0.4.0, whose XMI reader again reads a reference whose opposite is transient (a book's `author`,
with a writer's derived `books`), which every earlier release dropped on load. `@emf-vellum/sapwood` and the spike moved
from `@emf-sapwood/core` and `@emf-sapwood/xmi` at exactly `0.2.0` to exactly `0.4.0`, for the same reason as §11l:
Bindery's browser packages move to it, and its browser Vellum engine uses this binding beside them. One change of code
came with it: 0.3.0 made `EClass.eGroupOf`, which the binding used to tell a feature-map member from a stored feature,
internal (Sapwood's ADR 0058), so the binding reads the same extended metadata itself, in `groupOf` in `model.ts`: the
map a feature's `group` names, or a mixed class's `:mixed` map for its element features. On the spike's metamodel it
gives Sapwood's answer for all 14 features. Run against the published packages: the binding's typecheck, its 12 tests
and its example, and the spike's typecheck and its 40 gate tests, all pass. The measurements were not rerun. This
changes nothing that §11k decided.

### 11n. Sapwood 0.5.0 (2026-12-19)

Sapwood published 0.5.0, which makes `EClass.eGroupOf` public again (Sapwood PR 103): the feature map a feature of a
class belongs to, which a binding outside Sapwood needs to tell a feature-map member from a stored feature.
`@emf-vellum/sapwood` and the spike moved from `@emf-sapwood/core` and `@emf-sapwood/xmi` at exactly `0.4.0` to exactly
`0.5.0`, and the binding's `stored` and its recorder call `eGroupOf` again: `groupOf` in `model.ts`, which §11m added to
read the same extended metadata, is gone, so the binding no longer repeats Sapwood's rule. 0.5.0's one change that needs
attention, the protocol version every sync `open` now carries, is in `@emf-sapwood/sync`, which neither package uses.
Run against the published packages: the binding's typecheck, its 12 tests and its example, and the spike's typecheck and
its 40 gate tests, all pass. The measurements were not rerun. This changes nothing that §11k decided.

### 11o. The example app, in a browser (2026-12-19)

Phase 5's last named piece: an example app moved onto the binding. At the owner's decision it is a **new** app,
`vellum-example-sapwood`, not a move of an existing one: the three Rubric examples show the plain-model API and stay a
working reference for it. It is the first time the binding runs in a browser.

**What it is.** A Vite app with no framework. It logs in, lists projects, and for the one opened fetches the project's
own `.ecore` from the server (`metamodels.contentOf`), reads it with Sapwood in memory, opens the offline engine in a Web
Worker as the other examples do, and opens a `SapwoodBinding` over an empty resource. The page edits that Sapwood model
through a reflective view (text attributes, an add per containment, a delete) and calls `sync`. It holds no metamodel
and writes no operation: both come from the project and from the binding's recorder.

**What it took.** One copy of Sapwood and of `@emf-vellum/client` in the bundle and in the typecheck: the binding is linked
by `file:` and resolves both from its own `node_modules`, so the app sets Vite's `resolve.dedupe` and `tsconfig` `paths`
to its own copies, for §11j's reason. In the container used, the binding's `node_modules` still held Sapwood 0.1.0
against a manifest naming 0.5.0, which made the typecheck report two incompatible `Resource` types until it was
reinstalled. Nothing in the binding changed.

**What ran.** The app's typecheck and its 7 unit tests (the metamodel loader against the binding's own `.ecore`, and the
view against a real Sapwood model). And `run-spa-sapwood.mjs`, 16 checks, passing on its first run: the app built by
Vite and served by the live server; two Chromium clients log in and open a project seeded with its `.ecore`; A retitles
`i0` and syncs, B retitles `i1` and syncs (merging A's), A syncs and takes B's; A adds an item and B deletes `i0`, each
syncing; each page ends holding the other's changes, and the server's head lists two items, without `i0`, with B's title
for `i1`. All three checks run in CI from this date: the typecheck and tests in `web`, the browser tier in `browser`.

**What it does not show.** A conflict that asks: `sync` uses `PreferLocal`. Edits to numbers, enums, many-valued
attributes and non-containment references, which the view does not offer, though the binding records them. A project
whose server holds no `.ecore`, which the app declines. And it publishes nothing: the app is `private`, as the binding
and `@emf-vellum/client` are.

**Where that leaves this record.** Every phase of §8 is built and run, phase 5 in a browser. What stays is §9.3 to §9.5,
and publishing, which waits on `@emf-vellum/client`.

## 12. References

- Sapwood: `README.md`, `docs/spec/sapwood-spec.md` (the vision, *Notifications, adapters and change recording*,
  *Java reference server*, *Browser persistence, Bindery and Tessera*, *Open questions*), `docs/roadmap/phase-2.md`,
  and decisions 0001 (clean room) and 0008 (resource IDs), at commit `2c53580`.
- This repository: `repository-clientkit-emf` (`NotificationTranslator`, `EmfModelMapper`, `EmfProject`),
  `repository-core` (`OverlayProject`, `OverlayDiff`, `DanglingEdges`), `PlainModelClientsNeedTheSchemaTest`,
  `vellum-testkit-web` (the real engine, the governed in-memory server, the convergence harness), and
  [docs/merge-cases.md](../merge-cases.md).
- The design ledger, 2026-12-09 to 2026-12-11: the desktop live-model defects, the step 4 failing tests, the refusal
  of writes to unstored features, and the browser's commit-time scrub.

### 11p. Phase 5's package on npm (2026-12-21)

`@emf-vellum/sapwood` was published to npm at 1.1.2, with `@emf-vellum/client`, `engine`, `react`, `svelte`, `vue` and
`testkit`, by the `npm` workflow from the `v1.1.2` tag, each with a provenance statement. It had stayed unpublished only
because `@emf-vellum/client` was (§11j); the owner decided on 2026-12-20 to publish the `@emf-vellum` packages, and the
ledger records the four steps that made them publishable and the 1.1.1 attempt npm refused. It takes `@emf-sapwood/core`
as a peer, so an app holds one copy of Sapwood. Installed from the registry into an empty project, the packages load,
the engine runs from the installed package, and `npm audit signatures` verifies their attestations.

