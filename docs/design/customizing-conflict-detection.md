# Design note — Customizing conflict detection for domain rules

**Status:** built — the `FeatureConflictPolicy` seam, the order-relax and keyed-uniqueness rules, the
metamodel-derived policy, the unified sync wiring, and the server-side keyed-uniqueness integrity constraint are
implemented and tested. · **Scope:** how a developer adapts conflict detection to metamodel-specific semantics
without rewriting the strategy — the two motivating cases (a *stricter* keyed-uniqueness rule and a *relaxed*
order-insensitivity rule) and where each is enforced. · **Related:** spec §8.2 (conservative approximation), §8.3
(pluggable strategy), §8.5 (hard/soft severity, reference-index tables, model-integrity conflicts);
[tier-a-client.md](tier-a-client.md) (the `ChangeRecorder`/merge SDK). **Grounded in**
`conflict/{FeatureConflictPolicy,FineGrainedConflictStrategy,ConflictDetectionStrategy,ConflictDetector}.java`,
`client/{FineGrainedConflictDetection,SynchronizationController}.java`, `merge/Merger.java`,
`clientkit/emf/EmfModelMapper.java`, `integrity/{KeyedUniquenessConstraint,IntegrityChecker}.java`,
`server/SoftConflictService.java`.

---

> **The default conflict tables are metamodel-agnostic; real metamodels are not.** A `FeatureConflictPolicy`
> supplies the per-feature semantics the operation algebra erases — used to *relax* ordering conflicts and to
> *raise* keyed-uniqueness ones — and keyed uniqueness is enforced in two venues because concurrency is only
> half the problem.

## The gap — feature semantics are erased at the EMF boundary

Detection runs on operations (spec §8.4). An operation exposes only a **feature name** (a bare `String`) and, for
references, an unpopulated bidirectional/opposite hint — there is **no `EStructuralFeature`, no
`ordered`/`unique`/`containment` flag** reachable from it. `FineGrainedConflictStrategy` therefore infers
structure from operation *subtype* and treats **every multi-valued reference as ordered**, with no uniqueness
notion. Two domain rules fall straight into that gap:

- **Stricter — keyed uniqueness.** Keyed elements in a containment list must be unique (e.g. no two books share
  an ISBN). Concurrently adding two *different* elements that share a key is, structurally, two adds of different
  values → the §8.5 tables call it **soft** (auto-merged) → the duplicate slips in silently.
- **Relaxed — order-insensitivity.** For a feature whose element order carries no meaning, two edits that differ
  only in resulting order are flagged **soft** ("index conflict", a warning) when they should be **no conflict at
  all**.

Both are *feature-level* facts the detector cannot see. Everything below is about getting those facts to it.

## The seam — `FeatureConflictPolicy`

A small, metamodel-agnostic value keyed by **feature name** (all an operation carries):

```java
boolean isOrdered(String feature);          // default true
Optional<String> uniqueKey(String feature); // default empty
```

`FineGrainedConflictStrategy` takes one (default `FeatureConflictPolicy.defaults()`, which declares nothing — so
the shipped path is byte-identical). The strategy consults it at exactly two points, keeping the correct
structural skeleton intact:

- **Order-relax** — in the reference-index branch: a feature the policy calls unordered has its **soft** (index)
  verdict downgraded to **none**. A **hard** add-vs-remove is a *presence* conflict, not ordering, and is kept.
- **Keyed uniqueness** — an overlay folded in by `Severity.max`, so it can only *raise* severity: when the two
  operations add different elements sharing a key into the same keyed feature, the verdict is **hard**. The key
  is read from each added element's own create grouped in the same composite (the realistic recording shape).

## Keyed uniqueness lives in two venues

The overlay above catches only **concurrent** adds — it compares an operation *pair* during a merge. A duplicate
introduced across *separate* commits has no pair to compare and slips through. So the same constraint is enforced
a second time, server-side, over materialized state:

| | Client rule — `FineGrainedConflictStrategy` overlay | Server net — `KeyedUniquenessConstraint` |
|---|---|---|
| Sees | an operation **pair** (local vs incoming) | **materialized** project state |
| Catches | concurrent duplicate adds → **hard** at merge time | a duplicate across **separate commits** → violation |
| Runs | in the sync/merge path (client) | in `SoftConflictService`/`IntegrityChecker` (server, async — §8.5) |
| Misses | non-concurrent duplicates (no pair) | nothing timing-related — it is post-hoc |

`KeyedUniquenessConstraint` implements the existing `IntegrityConstraint` SPI (alongside
`ReferentialIntegrityConstraint`): global per feature, over *distinct* elements (the same element referenced
twice is not a duplicate); unset keys are skipped (an unset key is a "missing key" concern, not a duplicate one),
and dangling targets are left to the referential constraint. **One `FeatureConflictPolicy` drives both venues** —
declared once, checked concurrently at merge time and globally in the integrity pass.

> **Correction (2026-12-05): the server net is built but not installed.** `ServerLauncher.softConflictChecker`
> installs sibling uniqueness, referential integrity, single container and acyclic containment, and not
> `KeyedUniquenessConstraint`. It needs a policy, and the EMF-free server has no metamodel to derive one from;
> `ContainmentInvariantsTest` records why. So in a standard deployment the second venue does not run, and a
> duplicate key committed across two separate commits is caught nowhere. The table above describes the design and
> the tested class, not a running server. [reserved-settings-model.md](reserved-settings-model.md) proposes the
> policy source the server lacks.
>
> **Update (2026-12-06): the server net runs, where a project declares a key.** The reserved settings model is built
> ([reserved-settings-model.md](reserved-settings-model.md), "As built"), and `softConflictChecker` now installs
> `KeyedUniquenessConstraint.declaredBySettings()`, which reads the keys from each project's own settings at the
> head being checked. So the second venue runs in a standard deployment for every key a project declares there,
> and `TheServerChecksModelIntegrityTest` asserts both halves through the launcher's own checker. A key that only a
> metamodel's `EAnnotation` declares is still known to EMF clients alone; the server checks it once an `ADMIN` puts
> it in the project's settings.

## Where the policy comes from

- **Hand-built** — `FeatureConflictPolicy.builder().unordered("tags").keyedBy("books", "isbn").build()`.
- **Metamodel-derived** — `EmfModelMapper.conflictPolicy(ePackage...)` walks every reachable many-valued
  reference and reads: *unordered* from `EReference.isOrdered() == false`; a *key* from a containment feature
  whose target `EClass` has an `isID()` attribute. An `EAnnotation` (source
  `http://humanfactor.com/emf/conflict`, details `order=ignore|significant`, `key=<attr>`) overrides either.
  Because the policy is name-keyed, homonyms are merged **conservatively**: a name is unordered only when
  *every* many-reference with that name is unordered (never silently relax — §8.2), and a key is registered only
  when all keyed homonyms agree (an ambiguous key is dropped rather than guessed).

**Nothing applies the metamodel-derived policy by itself.** `EmfWorkspace`, `WorkspaceSdk` and the workbench build their
detectors over `FeatureConflictPolicy.defaults()`; the derived policy reaches a sync only through the controller
constructor below. The policy source every client does read is the project's own settings
([reserved-settings-model.md](reserved-settings-model.md)).

The derivation lives in the `emf` binding layer; the `FeatureConflictPolicy` it returns stays metamodel-agnostic,
so the core stays Eclipse-free and the strategy never sees EMF.

## Unified wiring — one detector, both decisions

The sync path has two conflict seams that were configured independently: the update-time gate
(`ConflictDetection` on `SynchronizationController`) and the `Merger`'s own `ConflictDetector`. A new
`SynchronizationController(server, projectSpace, branch, ConflictDetector, clientId)` constructor derives **both**
from one detector — the gate is a `FineGrainedConflictDetection` over it, the merger uses the same instance — so
the update decision and the merge decisions can no longer be configured to disagree:

```java
FeatureConflictPolicy policy = mapper.conflictPolicy(library);
ConflictDetector detector = new ConflictDetector(new FineGrainedConflictStrategy(policy));
var controller = new SynchronizationController(server, projectSpace, branch, detector, clientId);
```

## Rules the policy cannot express

A policy knows order and keys. Any other rule — one published document per project, a status nobody else may touch — is
a `Reservation` and a `ReservationContributor`, added with `EmfWorkspace.reserving` or
`SynchronizationController.withReservations`:
[reservation-conflict-detection.md](reservation-conflict-detection.md#getting-a-rule-into-a-sync).

## Correctness — the contract is asymmetric (§8.2)

Detection must **never miss a real conflict**; false positives are tolerated. That asymmetry governs the two
rules:

- **Tightening (keyed uniqueness) is always safe** — it only raises severity, so it cannot introduce a false
  negative. Folded in by `max`.
- **Relaxing (order) is dangerous** — turning soft into none can *drop* a real conflict, so it is gated on
  genuine order-independence. The policy asserting `unordered(f)` is the developer taking responsibility that
  reordering `f` is semantically a no-op; the metamodel-derived path takes it from `EReference.isOrdered()`.

Two more invariants held: the `requires` relation is untouched (rejecting a keyed add already pulls its create
via the create-requirement rule), and both rules run **after** canonization (spec §5.3), which has already
collapsed edit-then-undo churn on both sides — so a custom rule never sees redundant operations.

## Bottom line

Declare per-feature semantics **once** — hand-built or straight from the metamodel — and the same policy relaxes
ordering conflicts and enforces keyed uniqueness at the merge boundary (through a unified gate + merger), while
the server integrity pass catches the non-concurrent duplicates the merge boundary structurally cannot. The
strategy's correct structural skeleton is untouched; customization is a value object and two consult points, not
a rewrite.
