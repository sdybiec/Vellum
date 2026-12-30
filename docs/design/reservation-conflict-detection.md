# Design note — Reservation-based conflict detection

**Status:** built, **wired in**, and **open** — `ConflictDetector.reservationBacked(policy)` drives the real sync
seams (the update gate and the `Merger`) through the reservation index, verified equivalent to the pairwise
strategy; the reservation vocabulary is an open `Reservation` + `ReservationContributor` SPI, not a fixed struct,
so developers add whole new conflict rules without touching the core, and `EmfWorkspace.reserving` or
`SynchronizationController.withReservations` puts them into real syncs. · **Scope:** an alternative
conflict-detection *engine* that finds conflicts by intersecting operation footprints (EMFStore's reservation-map
idea) instead of the pairwise `conflicts(a, b)` dispatch — why it's more ergonomic, how it stays a bit-identical
drop-in, how the two domain rules become reservation *granularity*, and how the vocabulary is extended. ·
**Related:** [customizing-conflict-detection.md](customizing-conflict-detection.md) (the `FeatureConflictPolicy`
and the two rules it reuses); spec §8.2 (conservative approximation), §8.4–§8.5 (the relations and the
reference-index tables). **Grounded in**
`conflict/{Reservation,Reservations,ReservationContributor,ReservationContributors,ReservationIndex,ReservationConflictDetector,ConflictDetector,OppositeReservations,FeatureConflictPolicy,FineGrainedConflictStrategy,Conflict,ConflictResult,Severity}.java`,
`client/FineGrainedConflictDetection.java`, `merge/Merger.java`,
`clientkit/emf/{EmfModelMapper,NotificationTranslator}.java`,
tests `conflict/{ReservationConflictDetectorTest,ReservationBackedDetectorTest,OppositeReservationTest,OppositeSyncPathTest}.java`,
`clientkit/emf/OppositeMetadataTest.java`, `example/GeneralizedReservationTest.java`.

---

> **Stop asking "does A conflict with B?" pairwise; ask each operation "what state do you claim?"** Conflicts
> fall out of footprint intersection — an O(n) index, not an O(n²) matrix — and the two domain rules become a
> question of *what gets reserved*, not new comparison branches.

## Why a second engine

The shipped detector is pairwise: `ConflictDetectionStrategy.conflicts(a, b) → Severity`, run as an
O(local × incoming) double loop. It works, but a new rule means reasoning about operation *pairs*, and the
`FeatureConflictPolicy` overlay (order-relax, keyed uniqueness) rides on top of that pairwise logic. EMFStore's
reservation-map approach is the ergonomic alternative EMF developers reach for: each operation declares the model
state it lays claim to — its **footprint** — and two change-sets conflict where their footprints **intersect**.
The conflict semantics live *with the operation* ("here is what I touch"), set-intersection composes them
automatically, and it is O(n) build + overlap, not O(n²).

## The footprint — an open `Reservation` vocabulary

The footprint is **not a fixed struct**. It is a list of `Reservation` claims, and a `Reservation` is an open
interface — each claim carries *its own* conflict rule and *its own* candidacy keys:

```java
public interface Reservation {
    Severity conflictsWith(Reservation other);   // does this claim contradict that one, and how hard?
    List<Object> keys();                          // the index keys two claims must share to be compared
}
```

Because the severity of a collision rides on the reservation rather than on a central `conflicts(a, b)` switch,
adding a whole new kind of conflict is adding a new `Reservation` type — no edit to any resolver. Operations do
not implement `Reservation` themselves; a `ReservationContributor` maps flattened primitives to claims:

```java
@FunctionalInterface
public interface ReservationContributor {
    void contribute(List<AbstractOperation> primitives, List<Reservation> sink);
}
```

`ReservationContributors.standard(policy)` is the built-in vocabulary — the claims that reproduce the pairwise
strategy exactly:

| Reservation | Contributed for | Conflicts when | Candidacy keys |
|---|---|---|---|
| `Existence` | `CreateDeleteOperation` + what every edit *uses* (spec §8.4) | a delete and a use name the same element | element id |
| `Slot` | `AttributeOperation`, `SingleReferenceOperation` | same `(element, feature, opType)`, different value → hard | owner element id |
| `MultiReference` | `MultiReferenceOperation`, move | targets overlap — graded through the reference-index tables (shared target → Table 1, different → Table 2), **soft dropped to none for an unordered feature** | owner + each target id |
| `MultiAttribute` | `MultiAttributeOperation`, move | the datatype analogue of `MultiReference` (spec §8.5): the same Table 1 / Table 2 grading over *values* rather than target ids, with the same order-relax drop | `(element, feature)` partition |
| `KeyUniqueness` | keyed adds (`FeatureConflictPolicy.uniqueKey`) | same `(feature, key)`, different element → hard | `(feature, key)` partition |
| `MapKey` | `MapOperation` (an EMap put/update/remove) | same `(element, feature, key)`, different resulting value → hard | `(element, feature, key)` partition |

A composite has no direct claim; every contributor is handed the flattened primitives. Two more built-in
contributors are **opt-in** — off unless you ask for them — because each catches *strictly more* than the pairwise
strategy: `Opposite` (the bidirectional-endpoint contradiction, [below](#opposite-reservations)) and `Container`
(concurrent reparent — a child has one container, so adding the same child under two containment owners is hard).
And the vocabulary is genuinely open: a developer supplies their own `Reservation` + `ReservationContributor` and
registers it with `withContributor` — the [extension point](#extending-the-vocabulary) — with no change to the
core at all.

## The two rules are reservation *granularity*

This is the point of the exercise: the domain rules from
[the customization note](customizing-conflict-detection.md) need no special comparison code here — they change
*what a footprint reserves*:

- **Order-relax** — a multi claim records whether its feature is ordered (`FeatureConflictPolicy.isOrdered`).
  For an unordered feature the ordering (soft) collisions are dropped, so two edits that differ only in resulting
  order no longer intersect; only presence (add vs remove of the same element) survives.
- **Keyed uniqueness** — a **set-level key partition**: an add of a keyed element reserves `(feature, keyValue)`.
  Two sides adding *different* elements under the same key intersect on that partition → hard.

## Severity comes from the collision's kind

Intersection tells you two footprints overlap; the **kind** of overlap gives the severity, re-expressing §8.4–§8.5
over footprints: a `deletes ∩ uses` overlap is hard; a single-slot overlap with a different value is hard; a
multi overlap resolves through the reference-index tables (shared target → Table 1; different target → Table 2;
soft relaxed to none for an unordered feature). Because those resolvers reproduce the tables exactly, the
verdicts are **identical** to the pairwise strategy — which is the safety property that makes it a drop-in.

**Verified.** `ReservationConflictDetectorTest` runs an exhaustive oracle: for the entire
`{add, remove, move} × {add, remove, move} × {same, different target} × {ordered, unordered}` matrix — plus
attributes, references, deletes, composites, and keyed adds — it asserts the footprint verdict equals
`FineGrainedConflictStrategy.conflicts` under the same policy, both directions. `detect(...)` produces a
`ConflictResult` identical to `ConflictDetector.detect`.

## The inverted index — where O(n) shows up

`detect` builds an inverted index `key → incoming ops`, then resolves each local op only against the incoming ops
that share a key — its **candidates**. The keys are a **sound over-approximation**: every conflict source implies
a shared key —

- delete-vs-use → the **element id** (both the `Existence` claims key it),
- single/multi collision → the **owner element id** (both claims key it),
- shared-target multi → the **target id** (each `MultiReference` keys every target),
- keyed uniqueness → the `(feature, key)` **partition**

— so two ops with disjoint key sets *cannot* conflict, and skipping them can't drop a conflict (§8.2: the keying
may over-include, never under-include). Candidates are visited in incoming order, so the result is the identical
*list*, not merely an equal set — proven against a brute-force reference (`detectBruteForce`) and the pairwise
detector. Each op's footprint — the `List<Reservation>` its contributors produce — is compiled **once** and cached
by identity, so an op in many comparisons is built once, not per pair.

## How it landed — wired in as the candidate finder

Adoption is **hybrid**, matching EMFStore, and it is now the shipped shape: the reservation index is the fast
candidate finder, and the existing severity resolution grades candidates and builds the merge decisions — so
nothing about the hard/soft model or the decision graph changes.

`ConflictDetector.reservationBacked(policy)` is the entry point. It returns a plain `ConflictDetector` whose
`detect` finds candidates through a shared `ReservationIndex` (O(n)) and grades only those with the fine-grained
strategy under `policy`; `requires` and everything else are unchanged. Because it *is* a `ConflictDetector`, it
drops into every sync seam that already takes one — the update gate (`FineGrainedConflictDetection`), the
`Merger`, and the unified `SynchronizationController(server, projectSpace, branch, ConflictDetector, clientId)`
constructor — with **no change to those classes**:

```java
ConflictDetector detector = ConflictDetector.reservationBacked(mapper.conflictPolicy(library));
var controller = new SynchronizationController(server, projectSpace, branch, detector, clientId);
```

The keying that drives candidacy lives in one place (`ReservationIndex`), shared by both the footprint detector
and `reservationBacked`, so the sound over-approximation has a single source of truth. `reservationBacked` ties
the strategy and the candidate policy together by construction (the fine-grained strategy with that policy), so
the index stays sound for what grades the candidates — it is not meant to front an unrelated custom strategy. It
reuses the same `FeatureConflictPolicy` (hand-built or metamodel-derived), so the customization work is shared,
not duplicated. Tests assert `reservationBacked` `detect` equals the pairwise detector across default, unordered,
and keyed policies; that the keying is sound over the whole reference-index matrix (a real conflict always shares
a key); that `requires` is unchanged; and that the gate and the `Merger` see the same hard conflict through it.

<a id="opposite-reservations"></a>
## Opposite reservations — an opt-in contributor

EMFStore's `OppositeReservationMap` reserves *both* ends of a bidirectional edit. A bidirectional reference op
implies an edit on the other side: `A.ref = B` makes `B.oppositeRef` point at `A`. When `oppositeRef` is
single-valued, two operations that force the **same** `B.oppositeRef` to **different** owners contradict —
`A.books += book` and `C.books += book` both claim `book.author`, and a book has one author. Neither operation
*names* the other's element, so the structural pass (and the pairwise strategy) miss it — **unless the opposite
operation was itself recorded.** The notification recorder records both ends of a bidirectional edit, so it is
already covered; the gap is the API-recorder direction, where only one end is written.

`ReservationConflictDetector.withOpposites(singleValuedFeatures)` reserves, per bidirectional reference op, the
opposite endpoint `(target, oppositeFeature) := owner` — attach (set / add) claims the owner, detach
(remove / unset) claims *none* — and raises **hard** when two ops claim the same endpoint for different owners
(attach-vs-detach included). It reads the opposite feature now carried on the op (`oppositeFeature`, stamped by
the notification translator from `EReference.getEOpposite()`) and the set of single-valued reference names from
`EmfModelMapper.singleValuedReferenceFeatures(...)`, derived **conservatively** — a many-valued homonym excludes
a name, so a many-valued opposite (which accumulates, not contradicts) is never mistaken for a 1:1 endpoint.

**Why it is opt-in.** This dimension catches *strictly more* than the pairwise strategy, so turning it on breaks
the bit-identical equivalence on purpose — it is a deliberate, stronger check. It is **off by default** (an empty
single-valued set is inert), so the exhaustive oracle and the default `reservationBacked` sync path stay
bit-identical to the pairwise strategy.

**Surfacing it in the sync path.** The opposite claim/conflict logic lives in one place (`OppositeReservations`),
shared by the footprint detector's `withOpposites` dimension and an opt-in overlay on the pairwise
`FineGrainedConflictStrategy(policy, singleValuedOpposites)` — so the two grading paths cannot diverge.
Surfacing it in the sync path was the choice between routing through the footprint detector or teaching the
strategy the rule; **teaching the strategy is the cleaner answer**, because the whole sync path already grades
through it. `ConflictDetector.reservationBacked(policy, singleValuedOpposites)` carries the overlay, and the
reservation index already makes the candidate — the two adds share the target element `book` in `uses` — so the
update gate and the `Merger` surface the opposite conflict with **no change to either**. Reservation-backed with
opposites and the pairwise strategy with opposites then produce identical results (index vs double loop over the
same shared logic), extending the equivalence into the opposite-aware mode.

<a id="extending-the-vocabulary"></a>
## Extending the vocabulary — new rules without touching the core

The opposite and container reservations are *built-in* opt-in claims, but they are not privileged: they use the
exact mechanism a developer has. A new conflict rule is a `Reservation` (carrying its own `conflictsWith` and
`keys`) plus a `ReservationContributor` that emits it. Nothing in the resolver or the index changes — the new claim
grades itself, and its `keys()` make it a candidate. [Getting it into a sync](#getting-a-rule-into-a-sync) is one call.

`example/GeneralizedReservationTest` writes exactly this from **outside** the conflict package, on the public API
only. A domain rule — *any two concurrent edits to a document's `status` conflict, even to the same value* —
is one record and one lambda:

```java
record StatusEdit(ModelElementId document) implements Reservation {
    public Severity conflictsWith(Reservation other) {
        return other instanceof StatusEdit s && s.document().equals(document) ? Severity.HARD : Severity.NONE;
    }
    public List<Object> keys() { return List.of(document); }
}

var detector = new ReservationConflictDetector().withContributor((primitives, sink) -> {
    for (AbstractOperation p : primitives)
        if (p instanceof AttributeOperation a && a.featureName().equals("status"))
            sink.add(new StatusEdit(a.modelElementId()));
});
```

The built-in `Slot` rule calls two identical `status := published` edits *no conflict* (same value); the custom
rule makes them **hard** — and it flows through `detect(...)` because the reservation's key makes the pair a
candidate. The same test turns on the built-in `Container` dimension with `withContainers("children")` and shows a
concurrent reparent (the same child added under two parents) going **hard**, where both the closed multi-reference
dimension and the pairwise strategy see nothing. This is the answer to "does Vellum cover EMFStore's full
reservation range?": the fixed dimensions cover the common cases, and the open `Reservation` SPI covers the rest —
including rules EMFStore never enumerated — because the vocabulary is a contribution point, not a closed struct.

### Getting a rule into a sync

`ReservationConflictDetector` is the engine on its own: useful to ask about two operations, and not what a sync takes.
Until 2026-12-24 this note said that a custom contributor needed no change to the sync wiring, which was wrong. A
sync takes a `ConflictDetector`, there was no way from one to the other but an adapter of the developer's own, and an
adapter lost the project's settings, since those overlay a `FineGrainedConflictStrategy` only. Now the rules go onto
the detector a sync already has:

| Where | Call |
|---|---|
| A whole-project EMF handle | `EmfWorkspace.of(conn).reserving(rule)`, for every handle taken from it |
| The neutral SDK | `WorkspaceSdk.withReservations(rule)` |
| The client kit's gateway | `ControllerSyncGateway.withReservations(rule)`, its inbox included |
| A controller | `SynchronizationController.withReservations(rule)` |
| A detector | `ConflictDetector.withReservations(rule)` |

What holds for all of them:

- **A rule can raise a verdict and never lower one.** The detector takes the worse of the strategy's verdict and the
  rules', so a rule cannot break the conservative approximation (spec §8.2). This is narrower than EMFStore, whose
  modifier may also take reservations away. Relaxing is what the feature policy's order rule and the project's
  settings are for.
- **The project's settings still apply**, over the strategy underneath.
- **The rules go on the merge, whatever the update gate.** A gate that lets an update through with edits pending does
  not apply it: the merge integrates it, and a conflict a rule finds there is `CONFLICT` with nothing applied.
- **Verdicts are the standalone detector's.** `AddedReservationsReachTheDetectorTest` compares the two over every pair
  of a set of operations, by index and pairwise.
- **A rule says that two edits conflict, not what the model should become.** Keeping mine puts my edits back on top of
  the head; it does not undo theirs when the two are on different elements.
- **Rules are code, so they hold for the clients that install them.** Another client of the project, a browser
  included, merges without them, and the server does not check them. A rule the settings can express belongs there.

`AWorkspacesOwnConflictRulesReachEverySyncTest` runs a rule through every sync verb of a handle against a server.

**`MapKey` — EMFStore's `MapKeyReservation`, now built.** This was the one EMFStore reservation Vellum lacked,
because the model and operation algebra had no EMF `EMap` at all — no map feature, so nothing for a map-key claim
to key on. EMap support has since been added (a first-class map cell on the element, a `MapOperation`, codec and
EMF-mapping coverage — the metamodel-mapping change the gap actually needed), and with it `MapKey` joins the
built-in `standard` vocabulary above: a `MapOperation` reserves its `(element, feature, key)`, and two ops that
set the same entry to different values conflict — a keyed analogue of `Slot`, graded identically by the pairwise
strategy so the drop-in equivalence extends to maps. It is exactly the shape the `StatusEdit` example predicted —
a `Reservation` keyed by a partition plus a contributor — the difference being that, as a common EMF feature, it
ships built-in rather than as a developer add-on. That closes the last gap with EMFStore's enumerated set; the
open SPI remains the answer for anything beyond it.

## Bottom line

Footprint intersection is a more ergonomic engine — declare an operation's claim, and conflicts (and the two
domain rules) emerge from set overlap rather than pairwise branches — and it is O(n) via an inverted index over
reservation keys. It reproduces the pairwise strategy's verdicts exactly (an exhaustive oracle proves it), and it
is now wired in through `ConflictDetector.reservationBacked` as the candidate finder in front of the existing
severity grading — a transparent drop-in for the sync gate and the `Merger`, no change to either. And because a
claim is an open `Reservation` — carrying its own severity and its own candidacy keys — the vocabulary *extends*
rather than being edited: the opt-in opposite and container reservations catch contradictions the pairwise
strategy structurally cannot, and a developer's own rule is one record plus a `withContributor` lambda, from
outside the package, with no core change. One last simplification closed the loop: candidacy and grading now draw
from the **same** `ReservationContributors.standard` vocabulary, so the sound over-approximation and the resolver
have a single source of truth, and the old closed `ReservationSet` struct is gone.

## Audited against the code

Read against `repository-core/.../conflict` per the [audit ledger](design-note-audit-ledger.md). **One finding**,
and the note came through the rest intact: the `Reservation` interface matches its code block exactly, every named
test exists (`ReservationConflictDetectorTest`, `ReservationBackedDetectorTest`, `OppositeReservationTest`,
`OppositeSyncPathTest`, `OppositeMetadataTest`, `GeneralizedReservationTest`), and the three names that read like
missing types are all correct in context — `OppositeReservationMap` and `MapKeyReservation` are EMFStore's
upstream names, `StatusEdit` is this note's own worked example of a developer-supplied claim, and `ReservationSet`
is named precisely because it was *removed*.

**`MultiAttribute` was missing from the vocabulary table.** `ReservationContributors.standard(policy)` returns six
contributors; the table listed five. The many-valued *attribute* claim — the datatype analogue of
`MultiReference`, with the same Table 1 / Table 2 grading and the same order-relax drop — arrived with the
multi-attribute operation family and never reached the table, while its reference twin sat one row above it. Now
added.

The shape is by now familiar: **a table describing a set that later grew.** It is the third instance in this
sweep — `server.tag`, `HalBinding`'s absence, and now this — and the common thread is that adding a member to a
family in code is a one-file change, while the note listing that family lives somewhere the change never touches.
The claim worth taking from it: **a design note that enumerates a set has taken on a maintenance obligation that
nothing enforces**, and the honest options are to enumerate and audit on a schedule, or to point at the code that
enumerates (`ReservationContributors.standard`) and describe only the *shape*.

**One stale path, shared with three sibling notes.** The Grounded-in list pointed at `emf/EmfModelMapper` and
`emf/NotificationTranslator`; both live in `clientkit/emf` since the EMF adapter moved to
`repository-clientkit-emf`. The sweep found the same stale `emf/` prefix in
[customizing-conflict-detection.md](customizing-conflict-detection.md),
[tier-a-client.md](tier-a-client.md), and [tier-b-buildout.md](tier-b-buildout.md), covering six types between
them — all corrected. The instructive part is the one that was *right*:
`vellum-rcp-share-checkout.md`'s `emf/StructuredEmfRepository` is correct, because that single type is all
`repository-emf`'s `emf` package still holds. A prefix that is stale in six places and accurate in the seventh
cannot be fixed by find-and-replace, which is the argument for checking each reference against the code rather
than pattern-matching the ones that look wrong.
