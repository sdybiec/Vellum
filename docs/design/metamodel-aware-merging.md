# Design note — Giving the merge the metamodel, and merging off the live model

*For anyone deciding what to build next in conflict detection and merging, or reviewing why.*

**Status:** proposed 2026-12-10; **steps 1 and 2 built** 2026-12-10 (see [§8, As built](#8-as-built)): the schema
carries containment, opposites and uniqueness, and commit validation enforces the structural rules; and the client's
merge runs on a neutral overlay and lands as a diff — **the only path since 2026-12-10**: the in-place merge, its
switch and the live-model compensations it needed were removed. Step 3 was withdrawn (§8); step 4's first item, containment loops, is built 2026-12-16 (§8, *Containment loops*), and its
other two are not. It answers options 2 and 3 of the design review that followed the merge defects of 2026-12-08 to 2026-12-10.

The short version: of the fifteen merge defects found in those three days, every one that reached head did so because
the merge or the server could not see the metamodel, or because the merge ran on the user's live EMF model. Most of
what the merge needs already exists in this repository, in pieces, derived three separate ways and never handed to the
merge or to the server's commit check. This note proposes handing it over (option 2), and moving the merge off the live
model onto a neutral overlay whose result is then applied to the live model as a diff (option 3).

---

## 1. What went wrong, sorted by cause

Each row is a defect the design ledger records with its date. The causes are the three this note is about:

- **M** — the merge or the server needed a metamodel fact it did not have, and guessed or went without;
- **L** — the merge ran on the live EMF model, which writes both ends of a pair, cannot hold an edge to an absent
  element, and orders lists its own way, while head is the neutral model, which does none of those;
- **V** — the server accepted a head that was structurally broken, because it validates what operations name and not
  the state they leave.

| defect | M | L | V |
| --- | :-: | :-: | :-: |
| A kept reference to an element the other user deleted stranded every later commit | | ✓ | |
| Two moves that nest each other hung the workbench client; the merge could not tell containment on the neutral model | ✓ | ✓ | |
| Two users citing one item in a feature map failed the next live update | ✓ | ✓ | |
| An item cut and never pasted left dangling references at head | | | ✓ |
| An insert into the many end of a pair landed at the end of the list on a live replica | | ✓ | |
| Reordering one end of a many-to-many pair reordered the other end | | ✓ | |
| A set to the value already held reordered the opposite list | | ✓ | |
| A live merge dropped the second end of a recorded pair as a no-op, leaving half a pair at head | | ✓ | ✓ |
| A set and its reversal on a single-with-single pair raised a conflict over edits that changed nothing | ✓ | | |
| A resolved conflict on one end of a pair left half a pair at head, under either policy | ✓ | | ✓ |
| A rejected take left the base's partner in place for a later edit to overwrite | ✓ | | ✓ |
| A merged delete lost the commit-time scrub's edges in the live rewind, and head kept them | | ✓ | ✓ |
| The rewind's restore put a feature-map entry in the wrong place, and head kept entries naming deleted items | | ✓ | ✓ |
| The browser engine's soak held a reference member's value twice in one feature map | ✓ | | ✓ |
| The pair closure rejects edits that did not lose, about 1% of the edits it should keep (measured) | ✓ | | |

Two things follow. **Every V row would have been refused at commit by a server that knew the metamodel**, so a
schema-aware server alone would have kept head well formed through all of them, whatever the client did. And **no L row
can happen on the neutral model**, so a merge that never ran on the live model would have had none of them; the
workbench would instead have needed one correct way to apply a neutral result to a live model.

The fixes made this week are each local and each tested; this note does not propose undoing them. It proposes removing
the conditions that kept producing them.

## 2. What already exists

| fact about the metamodel | where it exists today | who reads it | what the merge does instead |
| --- | --- | --- | --- |
| which references are containment | `ContainmentPolicy`, derived per type (`Type.feature` pairs) from Ecore or Rubric, published with a project ([managing-metamodels.md](managing-metamodels.md) §9) | integrity constraints, partitioning, the delete closure | asks the live model whether a move would close a cycle; on the neutral model the answer is always no |
| which lists are unordered, which are keyed | `EmfModelMapper.conflictPolicy(EPackage…)` → `FeatureConflictPolicy` ([customizing-conflict-detection.md](customizing-conflict-detection.md)) | the conflict detector, when a client wires it | — |
| bounds, multiplicity, types, enum literals | `ConformanceSchema`, projected from `.ecore`, transpiled, fetched by clients, interpreted by `SchemaModelValidator` on server and browser alike (ADR 0019 slice 6) | commit-time conformance validation, **opt-in per project**, and the dry run | reads single-or-list off any operation on the feature (`Merger.writerOf`) |
| which references are opposites | `eOpposite` in the `.ecore`; on each recorded operation as `bidirectional` and `oppositeFeature` | `OppositeReservations`, **opt-in**, off by default | infers the ends of one edit from mutual naming (`Merger.closeRejectionOverPairs`) |
| which lists and feature-map members are unique | `isUnique` in the `.ecore`; on each recorded operation as a `unique` flag, set by the EMF recorder and by nobody in the browser unless the app does | the merge's set-union on multi-valued and feature-map adds | trusts the flag, so a browser app that omits it gets duplicates |

So the facts are all there, and three derivations of them already exist. What is missing is **one description that
carries all of them, travels to every client and to the server, and is handed to the merge and to commit validation.**
The server keeps metamodels as opaque `.ecore` bytes and does not depend on EMF (ADR 0001, ADR 0008 Option B), which is
why `ConformanceSchema` exists as data: it is the one of the three that already crosses that boundary.

## 3. Option 2 — the merge and the server get the metamodel

### 3.1 One structural description

Extend `ConformanceSchema.Feature` with what the merge and validation need, **per type**, since a feature name can be
containment on one class and a cross reference on another (the ADR 0018 collision):

| field | from Ecore | used by |
| --- | --- | --- |
| `containment` | `EReference.isContainment()` | containment policy, cycle and single-container checks, the merge's cycle refusal |
| `opposite` | `eOpposite.getName()` | opposite reservations, the pair closure, partner release, opposite-consistency validation |
| `unique` | `isUnique()` | set-union in the merge, uniqueness validation |
| `ordered` | `isOrdered()` | order-insensitive detection |
| `group` | `ExtendedMetaData.getGroup(f)` | feature-map member uniqueness and validation |
| `key` | the conflict-policy derivation | keyed detection |

*Revised by ADR 0021's rule before any of the three rows below `unique` was built: see
[§8, Step 3 under ADR 0021](#step-3-under-adr-0021--the-three-fields-judged-2026-12-10). None of the three enters:
`ordered` was first judged to enter, and building it showed it has no consumer that changes an outcome (see the
correction at the end of that section); `key` does not enter, and `group` waits for a consumer.*

The existing projector (`EcoreModelValidator`'s schema) fills them; `ConformanceSchemaCodec` carries them, as additive
fields an older reader ignores. `ContainmentPolicy` and `FeatureConflictPolicy` become *views* of the schema rather than
separate derivations, so the three cannot disagree. A project with no schema — a raw neutral or JSON-LD project — keeps
today's behaviour exactly: every reader falls back to what it does now.

### 3.2 The server refuses a broken head

`SchemaModelValidator` gains the structural rules the well-formedness check found violated: whole opposite pairs,
unique references and feature-map members, a single container, and single-valued references holding one value. It
already runs at commit for a project with a schema; these become part of what it checks, scoped to the elements the
package touches and the elements their edges name, so the cost follows the package and not the model.

A refused commit is a typed refusal with the violations, as conformance refusals are now, and the dry run answers the
same question before a commit is attempted. This is the part that protects every client at once, including old ones and
ones nobody has written yet: whatever a merge does wrong, head stays well formed.

What it does to a client: a client whose merge produces a broken package gets a refusal where it now gets a silent
success. Before this ships, the merge must not produce one in any case the torture, soak and property tests reach, or
the server will start refusing real users' syncs. The well-formedness check, now asserted on every committed version
in every randomized harness, is the evidence for that.

### 3.3 The merge reads the schema instead of guessing

| today | with the schema |
| --- | --- |
| single-or-list read off any operation on the feature | read from `Feature.many` |
| ends of one edit inferred from mutual naming, over-rejecting about 1% of the edits it should keep | the opposite pairs are known; the edit's ends still have to be grouped, see §6 |
| a cycle-closing move refused only on a live model | refused on any model, from `containment` |
| set-union only when the operation carries `unique` | from the schema, the operation's flag kept as a fallback for projects without one |
| opposite reservations off by default | on whenever the schema declares a single-valued opposite |
| canonization steps over other slots' sets because they commute on the neutral model | unchanged: that rule is about the neutral model, not the metamodel |

### 3.4 The browser stops depending on the app

`ApiChangeRecorder` stamps `bidirectional`, `oppositeFeature` and `unique` from the schema when it records, as the EMF
recorder does from `EReference`. The engine soak's generator had to be changed on 2026-12-10 to set `unique` by hand;
with the schema, an app could not get this wrong. The browser already fetches `ConformanceSchema` for validation, so
this is a new reader of data it has, not a new transport.

### 3.5 Risks

- **Metamodel evolution.** A merge across a metamodel change must use the schema at the incoming head, as the project
  settings already do. Which schema version a package was recorded under may need to travel with it.
- **Transpile size.** The schema and its readers are already in the transpile closure; the new fields are data.
- **Name-keyed policies.** Moving the readers to per-type answers changes behaviour where homonyms exist. The
  conservative collapse that `conflictPolicy` does now must stay available until every reader asks per type.

## 4. Option 3 — merge off the live model

### 4.1 What happens now

`SynchronizationController` calls `merger.merge(projectSpace.project(), …)` on the model thread. On the workbench that
project is the live EMF model. The merge rewinds the local batch on it, applies the incoming span, and re-applies what
it kept, re-recording each operation against what the live model then holds. Every L row in §1 is a place where the
live model answered differently from the neutral one, and the merge now carries the compensations: `Echoes`, the
rewind's missed-edge restore and its neutral shadow, and the live model's own guards for opposites, unique lists,
cycles and removed elements. Each is tested; together they are the most intricate code in the merge, and the defects
kept arriving one shape at a time.

### 4.2 The proposal: a neutral overlay, then a diff

1. **The merge runs on an overlay**, a copy-on-write neutral `Project` over the live model's neutral reading. An element
   is copied into the overlay the first time the merge writes it; everything else is read through. On the overlay
   every operation has neutral semantics, so nothing echoes, nothing is refused for an absent target, and the rewind is
   exact. The rewind shadow built on 2026-12-09 is this idea at its smallest.
2. **The result is validated** with the option 2 rules, over the overlay's touched elements, before anything reaches the
   live model. An invalid result is an aborted merge.
3. **The overlay is applied to the live model as a diff**, element by element, in an order a live model can hold:
   creations first, then each touched element's attributes, references, maps and feature maps set to the overlay's
   values, then deletions. The live model writes opposite ends itself as it goes; because the target was validated as
   having whole pairs, those writes agree with the target rather than fighting it.

**What it removes.** `Echoes`, the rewind's edge restore and shadow, and every merge-only guard in the live model. The
live/neutral difference is confined to one component, the diff applier, with one property to test: applied to a live
model, any well-formed target leaves the live model's neutral view equal to that target.

**What it adds.** Failure atomicity, which the merge does not have now: an aborted or invalid merge leaves the live
model and the pending work untouched, because nothing was written to it. That matters most to the offline user whose
pending work is weeks old.

### 4.3 Costs, from what has been measured

- **A full neutral copy** of a 628,146-element live model costs 0.99–1.22 s, 804–887 ms of it on the display thread
  (ledger, 2026-12-09, staging). That is why the overlay copies on write: its cost follows the elements a merge touches.
- **The delta journal** brought staging from that full copy to within noise of not staging at all, by doing exactly
  this — touching what changed. The overlay is the same economy applied to the merge.
- **Reads through to the live model** happen on the model thread, as the merge does now. The overlay does not move the
  merge off that thread; moving it would need the live model's state for the touched elements read up front, which the
  operations' footprints make possible and which is a later step.
- **The diff applier** costs in proportion to touched elements. Its list writes must preserve EObject identity — a
  reparent moves the object, a reorder moves within the list — so an open editor keeps its objects.

None of these were measured for this design. The first build step is a benchmark of overlay plus diff against today's
in-place merge on the large model, in one run, as `BaseSnapshotStagingBenchmarkTest` does for staging.

### 4.4 The browser

The browser engine already merges on a neutral model, so it has no L rows. It does merge in place, so the overlay would
give it failure atomicity too, at the cost of a copy on write it does not pay now.

## 5. How the two fit together, and in what order

They are independent and reinforce each other: option 2 makes a broken head impossible to commit, and option 3 makes a
whole class of ways to produce one impossible to write. The proposed order puts protection first:

1. **Validation at the server (§3.2), behind the existing per-project schema.** It protects every client at once and
   it is the smallest change. The randomized harnesses already assert the same rules on every version, so they say in
   advance whether any client would be refused.
2. **The overlay and the diff applier (§4.2), behind a switch**, the way live models were introduced
   (`vellum.structuredSpaces`): the workbench suite runs both paths, and the switch is removed when the overlay path
   has run green through a release.
3. **The schema's new fields and their derivation (§3.1)**, with `ContainmentPolicy` and `FeatureConflictPolicy`
   becoming views of it.
4. **The merge reads the schema (§3.3)**, and the browser recorder stamps flags from it (§3.4). Each guess it replaces
   is removed only once a falsification shows the schema-backed rule catching what the guess caught.

**What proves each step.** The well-formedness check on every committed version, already failing by default in every
randomized harness; replica equals head whenever a replica has nothing pending, which the referrer-index guard showed
by probe on 2026-12-09 and should now assert; and the parity tiers, which hold the browser and the server to one
result.

## 6. What this does not fix

- **Edit boundaries.** The merge sees operations, not the user's edits, so it still has to group the ends of one edit
  to reject them together. The schema says which features are paired; it does not say which operations were one
  gesture. The ~1% over-rejection stays until the recorder marks edit boundaries (option 4 of the review).
- **Domain rules.** A race limited to six entries is still a domain rule; the reserved settings model and
  `KeyedUniquenessConstraint` remain where those live.
- **Cycles from neutral merges.** Accepted at head on 2026-09-17. With the schema the merge could refuse them on every
  client; whether it should is a decision below, not a consequence of this note.

## 7. Decisions needed

1. **Should the server refuse a structurally broken head for projects that publish a schema?** It changes the contract
   for every client: a sync that succeeds today could be refused.
2. **Should a containment cycle become a refusal everywhere**, overturning the 2026-09-17 decision, once the merge can
   avoid composing one on every client? *Decided 2026-12-16: yes — the browser's merge first, then the server's refusal
   on every governed project (§8, Containment loops).*
3. **Should the merge move to an overlay**, accepting a new live-model writer (the diff applier) in exchange for
   removing the merge's live compensations and gaining failure atomicity? *Decided 2026-12-10: yes — first as the
   default, then as the only path, with the compensations removed (§8).*
4. **Does a package record the schema version it was recorded under**, so a merge across a metamodel change knows which
   rules applied to each side?

## 8. As built

### Step 1 — validation at the server (2026-12-10)

**What was built.** Four of §3.1's fields, the ones §3.2's rules read: `ConformanceSchema.Feature` gained
`containment`, `opposite` (the other end's name, for cross-reference pairs only), `unique` and `uniqueMembers` (the
members of a feature-map group that hold each value at most once). `ordered`, `group` and `key` were left for step 3,
which is the step that has a reader for them. The projector is `EcoreSchemas`, not `EcoreModelValidator` as §3.1 says;
it is the one the server and the browser already share. `ConformanceSchemaCodec` writes each field only when it is
known, so a schema projected before this change encodes byte-identically and reads back as *unknown*, never *false*.

`SchemaModelValidator` enforces, for a project whose schema carries the facts:

| rule | code |
| --- | --- |
| an element has at most one container | `multiple-containers` |
| a paired reference is named back by its target | `half-pair` |
| a unique list names each target once | `duplicate-reference` |
| a unique feature-map member holds each value once | `duplicate-feature-map-entry` |
| a feature-map entry, a map key and a map value name elements that exist | `dangling-reference` |
| no two elements of a list share its `eKeys` (added 2026-12-24, [ekeys-support.md](ekeys-support.md)) | `duplicate-key` |

"A single-valued reference holds one value" needed nothing new: the existing upper-bound check already reports it.
Incrementally, the scope widened in three ways: a reference edit's old and new targets are re-checked (the stale end
of a broken pair sits on an element the package never touched); a delete re-checks whatever named the deleted element
through any of the four edge kinds, where it used to read plain references only; and the container scan runs only
for a package that edits containment.

**Decision 1 was answered by the existing posture, not by this step.** Validation runs under the server's
`ConformancePolicy`, whose default is `FLAG_EVERY_WRITER`: violations are recorded and nothing is refused. So for
every existing deployment these rules add findings, not refusals. A refusal happens only where an operator has chosen
`REJECT_EVERY_WRITER` for a project with an uploaded metamodel. Whether the default should move is still open.

**Evidence that an honest merge is never refused.** The randomized and scripted live-model harnesses now commit to a
server under `REJECT_EVERY_WRITER` with the harness's own metamodel uploaded (`GovernedServers`): the journal
property test, the referrer-index guard, the pair-closure measurement, the merge-order cases, the cut cases and the
structured-EMF convergence test. All 34 tests pass, every commit accepted.

**And that the server does refuse a broken merge.** Run against the same harnesses with a fix removed:

| injected | refused as | tests failing |
| --- | --- | --- |
| no partner release in the merge | `half-pair` | 3 |
| no missed-edge restore in the rewind | `dangling-reference` | 7 (6 refused at the commit) |

Each of the eight new validator checks was disabled in turn and each failed at least one test in
`StructuralConformanceRulesTest`. One stayed green on the first pass: widening the delete's referrer scope to maps
and feature maps, which no test exercised. A test now deletes an element named only through those, and the injection
fails it.

**The browser.** The validator is transpiled. Two conformance parity fixtures were added (a clean control and one
case per new violation); the transpiled validator agrees on all ten fixtures and thirty violations.

**Not covered.** The torture tests and the browser soaks still commit to ungoverned servers, so for them the
evidence is the well-formedness check, which asserts the same rules after the fact; containment cycles are not
refused (decision 2); the cost of the widened incremental scope on a large model is not measured; nothing ran on
Windows.

### Step 2 — the overlay and the diff, behind a switch (2026-12-10)

**What was built.** `OverlayProject` (repository-core, `model`) is a copy-on-write neutral `Project` over another: an
element is deep-copied into it the first time the merge asks for it to write, reads go through to the base, and the
base is never written. `OverlayDiff.apply` then writes what the overlay changed into the base in the order §4.2 gives:
created elements added bare; every touched element's features brought to the overlay's values in three passes over
all of them — values a list lacks inserted, surplus removed, the rest reordered by moves (`ReorderableList`), never a
remove and an add — repeated over whatever still differs, because a live model writes the far end of a pair itself;
then removed elements removed. It checks that every touched element, and every element any of them named before or
after, reads afterwards as the overlay does, keyed-map entry order included, and throws naming the first that does
not. `SynchronizationController` routes its three merges through one method that merges in place by default and on an
overlay with `-Dvellum.mergeOverlay=true`, read per merge.

Two things a live base answers differently from a neutral one are carried across. Referrers are the base's answer
corrected for what the overlay rewrote, removed and created. Whether a move closes a containment cycle is answered by
walking up the overlay's own containers, which needs to know which features contain: `Project` gained
`containsThrough(type, feature)`, false on a neutral project and read from the EClass on a live one, so an overlay over
a live model refuses the same moves the live model would, and one over a neutral model refuses none, as before.

**Not built from §4.2:** validation of the overlay before it is applied. A live model has no `ConformanceSchema` on
the client today — `repository-clientkit-emf` does not depend on `repository-emf`, where the projector lives — and
the server's copy is reachable (`GET /projects/{id}/conformanceSchema`) but not fetched by the desktop client. So an
invalid merge result is still caught at the server, by step 1, and not before it reaches the user's model. The diff's
own landing check is the only check before the server.

**What running it found, in order.**

1. *A neutral-merge defect, older than this step.* A kept local edge to an element the incoming span deleted was
   applied on the neutral model and left to the merge's dangling scrub, which pairs it with a removal — unless the
   same batch later deletes the edge's owner, when nothing dangles at the end and the add goes unpaired. The server
   refuses it as a reference to an unknown element, on every commit after. The live model never kept such an add,
   having nothing to point at; the neutral model, and so the browser, did. Reproduced on the code before this step for
   a list entry, a single reference and a map value, on the neutral model only
   (`AKeptReferenceToADeletedElementDoesNotStrandACommitTest#whenTheSameBatchDeletesTheEdgesOwner`). Fixed in the
   merge for every model: such an edge is dropped before it is applied. One merge parity golden changed —
   `delete-vs-reference-prefer-local` loses the add and its removal from its pending; its merged model and digest are
   unchanged.
2. *The dangling scrub asked for every element to write.* On an overlay that would copy the whole model. It reads
   first now, and asks to write only an element that names something absent.
3. *Keyed-map order.* The diff appended new keys at the end; 21 stress tests failed on entry order on the overlay path
   while the diff's own check, which compared elements by `equals`, passed. Maps are now reordered, and the check
   compares key order.
4. *Undo after a merge that leaves the model as it was.* Keeping one's own side of a conflict, on the overlay, writes
   nothing to the live model, so the recorder never saw the space's own work and the workbench kept offering to undo
   an edit whose base had moved (`ARemoteCommitReachesTheOpenEditorTest`, Keep Mine). The space now announces a moved
   base on the model thread after every finished merge, on both paths, and the recorder discards undo on it.

**Evidence.**

| suite | in place | overlay |
| --- | --- | --- |
| integration module | 1677, 2 bookkeeping failures since fixed | the same |
| stress and convergence tests (ungated) | pass | 57, pass |
| live-model harnesses | 37, pass | 37, pass |
| workbench suite | (sweep) | 240, pass |
| merge parity scenarios, overlay against in place | — | all identical: pending, status, digest |

Each overlay mechanism was removed in turn and failed tests: the diff (38 failing tests across 10 classes among the live and
stress tests, and the equivalence test), the cycle answer (`TwoMovesThatNestEachOtherDoNotHangALiveClientTest`, and a
unit test), the reorder pass (12 failures, and the equivalence test), the referrers' correction and the overlay's own
referrers (unit tests; the first is a precision guarantee every caller re-checks, so only a unit test can see it), and
the base-moved announcement (the workbench's Keep Mine test).

**Cost.** `OverlayMergeBenchmarkTest`, both arms in one run, alternating, five rounds:

| books | in place, merging update | overlay |
| --- | --- | --- |
| 100,000 | 103 ms [82–364] | 115 ms [94–166] |
| 628,146 | 1,387 ms [994–1,580] | 1,319 ms [993–1,591] |

The overlay costs nothing this measurement can see. Both arms spend about 1.3 s on the model thread at the large size,
for a one-retitle merge: a cost they share and that this run did not attribute. The full-model dangling scrub is the
obvious candidate, and unconfirmed.

**CI.** `supply-chain` runs the merging classes of the integration module with the switch on, and `rcp-resolve` the
whole workbench suite, whose test bundles now forward `vellum.mergeOverlay` to their JVMs as they forward
`vellum.structuredSpaces`. *Since the overlay became the default, both runs test the off-switch instead (below).*

**Also run:** the integration module with the torture gate open and the overlay on — 1678 tests, 45 skipped, which is
the ungated 63 less the gate's 18, so the torture tiers ran; all passed.

**Not covered.** Nothing ran on Windows; the browser engine merges in place as before — it carries the transpiled
overlay classes and does not use them.

### Step 3 under ADR 0021 — the three fields, judged (2026-12-10)

Nothing here is built. [ADR 0021](../adr/0021-the-boundary-of-the-conformance-schema.md) (proposed) admits a field to
`ConformanceSchema` only when a named consumer reads it and a test fails without it, carries data and never
behaviour, gives an Ecore concept Ecore's meaning, and asks whether a non-EMF family could state the same fact. Its
phase 3 is to apply that to §3.1's three remaining rows before they are built. The code was read for each; the
verdicts follow.

**What the reading found first, and it changes §3.1.** Order and keys already reach the conflict detector through a
family-neutral seam, not only through EMF: `MetamodelBinding.conflictPolicy` is implemented by the EMF binding (from
Ecore, `EmfModelMapper.conflictPolicy`), by the JSON-LD binding, and by Rubric (`RubricConflictPolicy`), and
`ProjectSettings.overlay` lays the project's stored order and key rules over whichever one applies. So §3.1's plan that
`FeatureConflictPolicy` "becomes a view of the schema" would have replaced one family's derivation and left two
others beside it. It is withdrawn. The schema can serve only where no binding exists — and one such place does: the
browser engine constructs `FineGrainedConflictStrategy` with no policy at all (`MergeCoreBundle`), so in the browser
every list is ordered and nothing is keyed, whatever the metamodel says.

| field | consumer | test that would fail without it | non-EMF family could state it | verdict |
| --- | --- | --- | --- | --- |
| `ordered` | `FineGrainedConflictStrategy` and `ReservationContributors`, through `FeatureConflictPolicy.isOrdered` | a transpiled-engine fixture: two users reorder an unordered list concurrently; no conflict with the field, a conflict without | yes (JSON-LD and Rubric already do) | **admit, renamed and with two conditions** |
| `key` | `FineGrainedConflictStrategy`, through `FeatureConflictPolicy.uniqueKey` | the same shape: two users add different elements sharing a key; a hard conflict with the field, none without | yes (Rubric's `keyed:<attr>`) | **do not admit as specified** |
| `group` | none today | none can be written: no consumer reads a feature's group | yes | **not admitted; waits for a consumer** |

**`ordered` — admit as `orderSignificant`, under two conditions.** It passes the rule: a consumer, a writable failing
test, data, and family-neutral. Its distinct value is the browser engine, which today has no source for it, and a
server that merges (`server-metamodel-understanding.md` §3.5), which would have none either.

- *The name.* What the detector needs is not Ecore's `isOrdered()` alone. `EmfModelMapper.isOrdered` lets the
  metamodel's own conflict annotation override it in both directions (`order=ignore`, `order=significant`), and a
  schema that said "unordered" where the annotation says "significant" would relax a conflict the desktop raises —
  the unsafe direction (`FeatureConflictPolicy`'s correctness note). ADR 0021 §4.3 allows a field that means
  something other than Ecore's concept only under its own name, so the field is `orderSignificant`, projected by the
  same rule as `EmfModelMapper.isOrdered`, and documented as such.
- *Condition 1, one derivation.* The projector and `EmfModelMapper.isOrdered` must share one implementation, so the
  browser and the desktop cannot disagree about one Ecore feature. The cheapest form is for `EcoreSchemas` to call
  the same method.
- *Condition 2, the conservative collapse.* `FeatureConflictPolicy` is looked up by feature name, and the EMF
  derivation calls a name unordered only when every homonym is. The schema is per class, so the browser's view must
  collapse the same way until lookups carry the owner's type.

**`key` — do not admit as specified.** It passes the consumer and test halves, and fails ADR 0021 §4.3 and the
one-description goal of this note:

- *Its meaning is not Ecore's.* Ecore's own key concept is `EReference.getEKeys()`. The derivation here uses the
  target class's `isID()` attribute, which in EMF is unique across a resource, not within one list, or an annotation.
  Projecting it under the name `key` would put a Vellum policy under an Ecore name.
- *A neutral channel already exists.* Project settings carry key rules to every client, the server reports duplicates
  in its soft-conflict sweep (`KeyedUniquenessConstraint`, through `ProjectSettings.declaresKeys`), and they override any
  derivation. A schema `key` would be a third source of the same fact. (*Corrected 2026-12-24:* this said the server
  enforces them at commit. It refuses nothing on their account.)

  *2026-12-24:* [ekeys-support.md](ekeys-support.md) added a different field, `eKeys`, with Ecore's own meaning.

  So keys stay in project settings. The open question is the browser, which does not apply settings to its conflict
  detector today; that is a wiring gap in `MergeCoreBundle`, closed by passing it the settings overlay, not by a schema
  field.

**`group` — not admitted.** Step 1's `uniqueMembers` already serves the only consumers a feature-map group has: the
`duplicate-feature-map-entry` rule, and the merge's set-union, which reads a `unique` flag on the operation. Nothing
reads which group a member belongs to. A rule that would — an entry's member must belong to its group, and its value
must fit the member's type — is a candidate, but no defect has called for it. If one does, `group` enters with that
rule and its test.

**What this changes in the order of work.** Step 3 shrinks to one field, `orderSignificant`, built with its two
conditions. Beside it is the browser's wiring gap, which needs no schema change: give `MergeCoreBundle`'s detector the
project settings overlay, and the schema-derived order where the project has an Ecore schema.

**What this judgement cannot say.** No fixture was written, so the two "would fail" tests are claims about tests not
yet run. How often a browser user meets a spurious ordering conflict today is unknown. And whether `orderSignificant`
should also feed a merge on the server waits on that note's decision 5.

#### Correction, the same day: `ordered` fails the rule too, and two claims above were wrong

Building `orderSignificant` was started on the verdict above and stopped before anything was committed, because it
turned out to change nothing. Three things in the judgement were wrong, each found by reading code the judgement had
not read.

1. **The browser does apply the project's settings.** `MergeCoreBundle.conflictSeverity`, which builds
   `FineGrainedConflictStrategy` with no policy, is a test oracle for the engine soak. The browser's merges run
   through `WorkspaceSession`, whose `Merger` lays the settings' order and key rules over its detector exactly as the
   desktop's does. The "wiring gap" above does not exist.
2. **No client uses metamodel-derived order, the desktop included.** Every sync controller is built on
   `FeatureConflictPolicy.defaults()`; `EmfMetamodelBinding.conflictPolicy` is defined and is not wired into any
   merge. So the browser was never behind the desktop here.
3. **An order-only conflict cannot change an outcome.** The fine-grained tables grade it `SOFT`. The merge turns only
   `HARD` conflicts into decisions (`Merger.buildDecisions`), and the fine-grained update gate blocks only on `HARD`
   (`FineGrainedConflictDetection.hasConflict`). Relaxing it to `NONE` changes no decision, no merged result and no
   blocked update, on any client. Its one visible effect would be the soft-warning list in the workbench's merge
   wizard, which `ConflictSurface` builds with its own default detector, and which the browser does not show.

So under ADR 0021 §4.1 `ordered` has **no consumer whose test could fail**: a test of a merge outcome passes with or
without it. It is not admitted. If a soft warning about order on an unordered list becomes worth removing, the
remedy is in `ConflictSurface`, from the live model's own metamodel, and needs no schema field.

Step 3 as planned in §5 is therefore withdrawn: none of the three fields enters the schema. What remains of §3.3 —
the merge reading facts instead of guessing them — stands for the facts that do change outcomes, which step 1
already carries.

### Step 2, continued — the overlay made the default (2026-12-10)

Decision 3 was taken: the client's merge now runs on the overlay unless `-Dvellum.mergeOverlay=false`.
`SynchronizationController.mergesOnAnOverlay` reads the switch as on unless it says `false`; the workbench test bundles'
poms forward `true` by default, because a forwarded value overrides the product's default and so decides which path
the ordinary test run takes. The two CI runs that tested the overlay now test the off-switch: `supply-chain` runs the
merging classes of the integration module with `-Dvellum.mergeOverlay=false`, and `rcp-resolve` the whole workbench
suite. So every ordinary run — the reactor's `verify`, the workbench suite, the torture tiers when gated — now tests the
overlay, and the in-place path keeps the two runs it needs to stay working.

**What made it defensible on the evidence:** the overlay path had already passed, before the switch moved, the
integration module, the ungated and gated stress tests, the live-model harnesses, the workbench suite and the merge
parity equivalence (step 2 above), and the full sweep on every commit since. The benchmark put its cost inside the
noise on the 628,146-element model.

**What the first ordinary run found.** The sweep on the commit that made it the default failed one check, the
reactor's `verify`, in a module none of the overlay runs had covered: `ExtendedLibraryGoldenPathsTourTest`, on the
Extended Library's *generated* model. The diff compared against the live element's views, which show **derived**
features the neutral content does not carry. It wrote null into `Writer.name`, whose generated setter splits a name
into first and last, erasing the writer's names. It also read an empty `books` list on the library — a list the merge
had only looked up, which the neutral model creates on demand — as "`Library.books` should be empty", and
`Library.books` is a view of `stock`, so the library lost every book. The landing check caught both. The diff now
compares against the element's neutral content (`deepCopy`), and skips an empty target feature the content does not
hold. `OverlayDiffLeavesDerivedFeaturesAloneTest` reproduces both with a stand-in live element, and removing either
fix fails it and the tour. Every model the earlier overlay runs used was built in code with dynamic EMF, which has no
derived behaviour; that is why the evidence above missed it.

**What it does not do.** The in-place path, and the live-model compensations the overlay was meant to retire —
`Echoes`, the rewind's shadow and missed-edge restore, the live model's merge-only guards — are all still in the code
and still run under the off-switch. The note's own plan was to remove the switch once the overlay had run green through
a release; that is now the remaining step, and it is the one that delivers the simplification. The overlay is still
not validated against a schema before it is written in (step 2's "not built").

### Step 2, completed — the in-place merge removed (2026-12-10)

The same day the overlay became the default, the in-place path went, without waiting a release: the user's call, on
the evidence that the overlay had passed every suite including the generated-model sample that found its two derived
feature defects.

**What changed.** `Merger.merge` itself runs on an `OverlayProject` of whatever workspace it is given and writes in
only a finished merge, so every caller gets it — the desktop's controller, the browser's engine (whose `Merger` is the
same class, transpiled), `ConflictSurface`, the CLI, and any third party. The controller's switch is gone, and so is
the test that pinned its default.

**What was removed, and why each could go:**
- *The rewind's neutral shadow and missed-edge restore* (`shadowOfEdgesToDeletedTargets`, `applyToShadow`,
  `edgeLanded`, `restoreFromShadow`). They existed because a live model drops an edge to an element the batch deleted;
  the overlay stores ids, so the rewind is a plain reversal again.
- *`MergeRerecord.Echoes`*. It existed because a live model writes the far end of an opposite pair itself; on the
  overlay nothing echoes, so it recorded nothing there already.
- *The live models' `closesContainmentCycle` overrides.* The overlay answers the question from its own state with
  the base's `containsThrough`, so nothing called them. `Project` keeps its default.
- *The two off-switch CI runs*, and the workbench poms' forwarding of the switch.

**What stayed, on purpose.** The live models' own guards — a write that would nest an element in itself does
nothing, a unique list takes no duplicate, an element left uncontained is settled as a root. They are not merge-only:
the fast-forward update applies the server's span straight to the live model, user edits go through them, and so does
the diff.

**What proves the removal.** With the compensations gone, merging in place again fails 21 tests across six of the
live-model harness classes (the cut cases, the journal, the merge-order cases, the pair closure, the referrer index,
the nesting moves) and `AFailedMergeLeavesTheWorkspaceAsItWasTest`, which shows a merge failing in phase 2 leaving the
workspace exactly as it was. So the overlay is now load-bearing, not an alternative. The integration module passed
ungated (1678 tests, 63 skipped) and gated (45 skipped), as did the shared modules, the six parity checks, the browser
engine's 79 soak scenarios and the golden-paths sample.

**Still open.** The overlay is not validated against a schema before it is written in. The browser now writes each
merge through `OverlayDiff` too; its cost there is measured in the section below.


### The browser's merge cost on the overlay, measured (2026-12-10)

The removal above left one cost unmeasured: the browser engine now writes every merge through `OverlayDiff` as well.
`vellum-engine-mergecore/parity/bench-merge-cost.mjs` times `WorkspaceSession.applyIncoming` on a flat library of N
books, with one local retitle pending and one incoming retitle, loading the transpiled bundle from a directory so two
builds can be compared. The baseline is the bundle built from `29d99dec`, the last commit whose browser merge ran in
place. Each arm ran in its own process, alternating, three times; medians of 20 rounds (8 at 100,000), in Node.

| books | case | in place | overlay | of which: encoding the reply |
| ---: | --- | --- | --- | --- |
| 10,000 | different books | 672 / 778 / 816 ms | 687 / 830 / 757 ms | 510–660 ms |
| 10,000 | same book (one decision) | 692 / 744 / 799 ms | 739 / 714 / 922 ms | 540–700 ms |
| 100,000 | different books | 9.4 / 10.2 / 10.6 s | 9.5 / 8.9 / 10.4 s | 6.5–7.9 s |

**The overlay costs nothing measurable in the browser.** The arms' ranges overlap at every size, and the larger of the
two medians changes sides between repeats. That is the same answer the desktop benchmark gave.

**What a merging update costs there is not the merge.** About 80% of each call is `reconcile` encoding the whole
merged project into its reply (`mergedProject`), which `WorkspaceHost.update` hands back to its caller. A CPU profile
at 30,000 books splits the rest of the call:

- **Writing JSON** is the largest single part, and most of it is `Json.writeString` appending one character at a
  time, which the transpiled `StringBuilder` turns into a string conversion per character.
- **The merge itself**, about 0.54 s a call at 30,000 books, is almost all whole-model walks rather than work on the
  edit: two snapshots of every element id (`Merger.idSet`, before and after the incoming span, 34%) and the
  dangling-reference scrub over every element (`DanglingEdges.scrub`, 36%).

None of this is new with the overlay, and the same core code runs on the desktop, where the 628,146-element
benchmark's unattributed ~1.3 s is likely the same two walks; that was not profiled. `WorkspaceHost.update` then
flushes a base snapshot on a merge, a second whole-project encoding that this benchmark does not include. Not
measured: a real browser rather than Node, models with references and maps, and merges of more than one edit.

### The two fixed costs removed (2026-12-10)

The measurement above named two costs that did not depend on the size of an edit, and both are now gone.

- **The JSON writer copies unescaped text whole.** `Json.writeString` sends each run of characters that needs no
  escape to its sink as one string instead of one character at a time. The bytes are unchanged, held to the old
  writer by `JsonWriteStringTest`.
- **The merge no longer walks the model.** It listed every element id before and after the incoming span, and
  scrubbed dangling edges by reading every element. The overlay it runs on now keeps a log of every id it removes and
  can take a snapshot of which ids are present from only what it has changed (`OverlayProject.presence`,
  `everRemovedIds`). The merge reads both lists from those, and scrubs only the referrers of what it removed, which a
  live EMF model answers from its index.

One behaviour changed, deliberately: an edge that was already dangling **before** a merge began, to an element neither
side removed, is no longer repaired by that merge. Such an edge can only come from a head written before the server
checked structure; the commit scrub already made the same choice, and step 1's validation refuses new ones where a
project asks it to. The scrub's real case, an incoming edge to an element the local side deletes and keeps, had no test
until this change and now has two (`MergeScrubsEveryEdgeKindTest`).

| | before | after |
| --- | --- | --- |
| desktop, 628,146 elements, one-edit merging update | 1,134 ms (1,033–1,490) | under 1 ms, every round |
| desktop, 100,000 elements | 169 ms | under 1 ms |
| browser engine, 10,000 books | 706 / 759 / 730 ms | 615 / 489 / 459 ms |
| browser engine, 100,000 books | 8.8 / 8.3 s | 5.9 / 5.5 s, heap 1.4 GB against 3.0 GB |

Each pair ran alternating, in one container; the baseline is `c2d48018`, the commit before either change. The desktop's
unattributed ~1.3 s is therefore accounted for: it was the two walks, and nothing else. What the browser still pays is
almost all the reply's encoding of the whole merged project, which `WorkspaceHost.update` returns to its caller as
`mergedProject`; that is part of the published `UpdateOutcome` type, so removing or deferring it is a decision rather
than a fix.

The engine also ships unoptimized. The browser loads the `BUNDLE_JAR` build, whose transpiler runtime checks are a
large share of every profile, and the optimized `ADVANCED` build the module README describes does not build today: it
fails on `java.time.Duration`, which the browser's Java runtime lacks, and with that emulated it compiles to 596 bytes,
because nothing marks the engine's entry points as exported and Closure removes them. Nothing in CI builds it.

### The merged project made opt-in (2026-12-10)

With the merge's walks gone, a browser update's engine call was almost entirely the reply's encoding of the whole
merged project, returned to the caller as `mergedProject`, which nothing in the repository read. It is now returned
only on request: `update(policy, { withProject: true })`, and the same for `resolve`. The host tells each session it
opens to leave the field out of its replies (`WorkspaceSession.omitProjectFromReplies`) and drops it from an engine
that cannot; when asked, it reads the project fresh. This is a breaking change to the published `UpdateOutcome`, whose
`mergedProject` is now optional, made deliberately.

| | engine call, 10,000 books | `WorkspaceHost.update`, 10,000 books | `WorkspaceHost.update`, 100,000 books |
| --- | --- | --- | --- |
| project in the reply / asked for | 429–459 ms | 938 ms (920–998) | 11.6 s (10.6–11.8) |
| left out | 0.9–1.1 ms | 504 ms (475–577) | 6.4 s (5.2–6.9) |

What a browser update still pays is saving the new base snapshot after a merge (`WorkspaceHost.flush`), which encodes
the whole base project and writes it twice, staged and then in place. That is the browser's form of the cost the
desktop's delta journal removed; it is not addressed here.

### Step 4, before it is built: the failing tests (2026-12-11)

Each item of step 4 now has a test that fails today (`PlainModelClientsNeedTheSchemaTest`, gated on
`vellum.knownGaps`), on a plain-model client recording as the browser engine records and syncing against a server at
its strictest:

- **Containment loops.** Two users each move one item under the other; the plain-model merge keeps both and head
  holds `i1 -> i2 -> i1`. The server reports it and accepts it. Only the merge can refuse it, and only with the
  containment facts the schema already carries.
- **Uniqueness.** Two users add the same item to a unique feature-map member without the `unique` mark, which a
  feature-map add defaults to off. The strict server refuses the second user's commit for the repeat, so that sync
  can never land. With the mark written by hand the merge absorbs the second add: this item is the recorder marking
  operations from the schema.
- **Opposite ends.** An app writes one end of a two-way reference; the strict server refuses half a pair. Naming the
  other end on the operation does **not** fix it: the plain model writes only the end an operation names, where a
  live EMF model writes both and its recorder records both. Writing both ends by hand passes. So this item is a
  recorder that writes the other end, and releases a previous partner's, as EMF's inverse handling does — more than
  the marking the earlier summary of this step assumed.

A fourth gap sits beside them (`AWriteToADerivedFeatureKeepsReplicasEqualTest`): a plain-model write to a derived
feature of the generated Extended Library is accepted and leaves a workbench replica unequal to head. For
`Library.books` the same edit is a no-op on the plain model and empties `stock` on the workbench. Under ADR 0021 that
is a consumer and a failing test for a schema fact about which features can be written, and the decision of what to
do with it — refuse such writes at the server, or translate them — is still open.

### Step 4 has an alternative on record (2026-12-11)

[ADR 0022](../adr/0022-sapwood-as-the-browsers-live-model.md) proposes that a browser app which wants EMF's semantics
edit a live Ecore model (Sapwood) and have its notifications recorded, as the desktop does, instead of the recorder
and the merge reading the schema. For such an app the three items above are the model's to keep. Step 4 as drafted
would then be for plain-model apps only, and whether it is still built for them is left open there. Nothing is
built; its first phase is a spike against the three failing tests recorded above.

*2026-12-13:* the spike ran and the ADR is rejected under its own rule. A Sapwood model and a recorder closed items 2
and 3 with no operation written by hand; item 1 cannot be closed by any recorder, because the loop is made by the
merge on the plain model. ADR 0022 §11 has the detail. Step 4 as drafted is open again for all three.

*2026-12-16:* item 1 is built for every browser app (§8, *Containment loops*), the spike's loop case passes with it, and
the owner reopened ADR 0022 as Proposed. Items 2 and 3 stay the live model's to keep for a Sapwood app, and open for a
plain-model app.

*2026-12-18:* the owner accepted ADR 0022 (its §11k). That settles the route for an app that wants EMF's semantics;
whether step 4 is still built for plain-model apps stays open, as its §9.3.

### Writes to derived features: refused (2026-12-11)

The fourth gap above is closed by a decision: the server refuses a commit that writes a feature its element's class
does not store — a transient or derived feature, or a feature-map member outside its group — on every project with a
metamodel, whatever its conformance policy. Other violations make head wrong and a project may choose to record them;
this one makes replicas disagree, so it is not a project's to choose. `UnstoredFeatureWrites` judges the change
package from its operations and each element's type, which the engine's id index now carries, so the server asks it
on every commit without materialising the project; the conformance dry run reports it as enforced. No schema field
was added: the schema already declared these names and checked only the stored ones, and the rule reads the
difference. The three derived-feature tests left the `knownGaps` gate and assert the refusal under the refusing and
the default policy. A browser or command-line app that writes such a feature now gets a refusal it did not get
before.

### Containment loops (2026-12-16)

Step 4's first item, built in the order decided: the merge first, then the server.

**The merge.** A plain project now learns which features contain from the project's conformance schema:
`ConformanceSchema` answers `containsThrough(type, feature)` from its classes' checked features, inherited ones
included, through a new `ContainmentFacts` interface; `Merger.withContainment` hands those facts to the overlay the
merge runs on, which combines them with its base's own answer. The merge's existing rule then applies to plain projects
too: a kept local move that would close a loop is dropped, and head's move stands, as on a live EMF model. In the
browser the engine session takes the schema (`useSchema`) and the workspace host fetches it once per session, before
the session's first merge, through a new optional `SyncEndpoint.conformanceSchema`. A merge only happens in an update,
which reaches the server anyway, so the schema is not stored for offline use. A project without a metamodel merges as
before.

**The server.** A commit whose moves leave an element inside itself is refused on every project with a metamodel,
whatever its conformance policy, under the code `containment-cycle` (`ContainmentLoops`), and the conformance dry run
reports it. Only a commit with a move is judged, on the state it produces: one pass builds each element's container
from the schema, and each move walks up from its new parent. The testkit's in-memory server refuses it the same way,
through the engine's commit judge. A loop already at a base, touched by no move in the commit, is not reported.

**Evidence.** Core tests for the merge with and without the facts and for the check itself (including a cycle of
plain citations, which is no loop); a server test under the default and the refusing policy, with a legal move and a
project without a metamodel as controls; three testkit real-engine tests, the hand-written loop among them. The
Sapwood spike's loop case, which rejected ADR 0022, now passes. Five faults were injected (the overlay ignoring the
facts, every reference counted as containment, the server never refusing, the host never fetching the schema, the
engine ignoring it), and each failed a test. The host fault also showed the testkit's server accepting the loop, which
is how its refusal was found missing.

**Not covered.** The Java plain-model clients (the command line, the JSON-LD client) still merge without the schema; on
a governed project their loop is now refused at commit, and that client's sync cannot land until the move is undone.
The cost of the server's pass on a large project was not measured. The user whose move is dropped is not told; the
merge raises no conflict for it, as on the desktop.

