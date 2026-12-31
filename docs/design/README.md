# Design notes

**Status:** live index — every note in this directory is listed here or, for the Workbench drill-downs, in
[vellum-rcp-index.md](vellum-rcp-index.md); checked both ways as of the audit sweep.

Working notes that sit beside [`../Vellum-Specification.md`](../Vellum-Specification.md): each takes
one decision, records the options considered, and says what was built. The architectural *decisions* they turn
on are recorded as [ADRs](../adr/); these notes are the companion detail.

> **"Grounded in the source tree, so a note and the code stay in step" was the intent, not a mechanism.** The
> [audit ledger](design-note-audit-ledger.md) records what a note-by-note read against the code actually found:
> counts that had drifted, types renamed out from under a citation, an entire product tier unmentioned, and one
> case where a note's own audit invalidated a line number elsewhere in it. Nothing compiles a design note. The
> one document here that has stayed exactly true — [vellum-sdk-cookbook.md](vellum-sdk-cookbook.md) — did so
> because a test reads it, and that is the only reason. Treat a note as accurate as of its last audit, which the
> ledger dates.

This page indexes every note by theme. Two families have their own sub-indexes — the Vellum Workbench (RCP)
drill-downs under [vellum-rcp-index.md](vellum-rcp-index.md), and the rendered one-page HTML versions under
[`rendered/README.md`](rendered/README.md).

## Client tiers

The spec sorts clients into three tiers by one structural fact — **where the EMF runtime lives** — because that
single choice decides what a client can do (§3.2). These two notes are a pair; read them together.

- **[tier-a-client.md](tier-a-client.md)** — *Building a Tier A client.* (**built**) The offline, EMF-native tier: the
  reusable **Client Core SDK** (change tracking, ProjectSpace, sync, merge/rerecording, server access) and the
  thin frontends over it (RCP, CLI, IDEs, bots). Covers the six SDK responsibilities and the fork inside each,
  the four `ChangeRecorder` backends (API, notification, command-stack, and the transaction-boundary
  `TransactionalChangeRecorder` — one net composite per committed transaction), and a chooser mapping every
  frontend to its recorder backend and merge policy.
  · [rendered one-page version](rendered/tier-a-client.html) · [live ↗](https://claude.ai/code/artifact/33d36035-d187-439c-8ee2-f362b54a6a66)
- **[tier-bc-client.md](tier-bc-client.md)** — *Building Tier B/C clients.* (**built**) The connectivity-dependent tiers
  behind the REST/JSON gateway: **Tier C** (read / query / mining / admin — built) as a thin skin over the
  gateway, and **Tier B** (server-hosted browser editing) — what it required and why it was a v1 non-goal,
  since built as an extension (see [tier-b-buildout.md](tier-b-buildout.md)).
  · [rendered one-page version](rendered/tier-bc-client.html) · [live ↗](https://claude.ai/code/artifact/66015d44-518d-4833-857a-27e2562d2edc)
- **[tier-b-buildout.md](tier-b-buildout.md)** — *Tier B build-out (server-hosted editing).* (**built**) The build order
  and net-new components to bring Tier B up given Tier A: what's reused from the SDK and fleet server, what's
  genuinely new (session multiplex, push channel, thin view), and why the multiplex is proven headless first.
  · [rendered one-page version](rendered/tier-b-buildout.html) · [live ↗](https://claude.ai/code/artifact/601a7699-fff2-487a-a767-2c59b4ca560d)
- **[emfcloud-modelserver-api.md](emfcloud-modelserver-api.md)** — *Adapting the EMF.cloud Model Server REST
  API.* (**not built**) **An assessment, nothing built.** Their API against ours: the three organising ideas that collide with
  decisions already enforced here (`modeluri` has nowhere to put a version, `save`/`undo` are a different
  persistence model, and the schema endpoints would need server-side EMF), what maps cleanly, and three options
  with the reason to prefer the narrow one.
- **[tier-b-diagram.md](tier-b-diagram.md)** — *Diagram editing over the Tier B view protocol.* (**not built**) **A design, not
  built.** What a canvas needs beyond the tree-editing protocol that exists: where notation lives (and why the
  split is recommended on *this* codebase's conflict semantics rather than on precedent), an ephemeral channel
  that does not record, delta render, and the two gestures that are not what they look like — container drop is
  a reparent, palette create is two facts in one bracket.
- **[dangling-references.md](dangling-references.md)** — *Configurable behaviour for dangling references.* (**built**) **An
  assessment, then a decision, then built.** EMF's `THROW`/`DISCARD`/`RECORD` switch sits at one moment; Vellum has five, and
  already implements all three behaviours without any of them being a choice. The one boundary where a switch
  would be coherent, the unchecked reference targets that made it a real question, and what closing that gap cost
  — three corrections, each forced by a test rather than by review. That boundary was then changed to `THROW`, on
  request and against the note's own recommendation.
- **[bidirectional-references.md](bidirectional-references.md)** — *Bidirectional references.* (**partly built**) **Option B
  is built.** The `eOpposite` name is carried on every recorded reference operation, and the conflict dimension that
  reads it, once switched off, now runs on every EMF workspace's merge. Why `apply` not maintaining the inverse
  decides the options, the delete scan that has the scaling shape the EMF advice warns about, and four ways
  forward.

The Markdown notes are the source of record; the "rendered one-page version" links point at the self-contained
HTML pages committed under [`rendered/`](rendered/) (open them in a browser — laid-out, diagrams, light/dark).
Each also has a "live ↗" link to the same page as an interactive artifact on claude.ai (private by default, so
it opens only for accounts it's been shared with). See [`rendered/README.md`](rendered/README.md) for the full
map of pages to notes and artifacts.

**The through-line — the EMF runtime is the axis:**

| Tier | EMF runtime | What it can do | Offline | Built |
|------|-------------|----------------|---------|-------|
| **A** — full editing clients (JVM) | on the **client** | full edit + local change capture + merge | **yes** | Core SDK + CLI (RCP is the reference frontend) |
| **B** — thin / remote-model clients | on the **server** (session per client) | full edit, browser is a view | no | built as an extension (was a v1 non-goal, §1.2) — see [tier-b-buildout.md](tier-b-buildout.md) |
| **C** — read / query / admin clients | **none** | read, diff, mining, administration — not editing | no | gateway + history/diff + mining + admin console |

Tier A gets true offline because the model is local; the moment the EMF runtime moves off the client (B) or
away entirely (C), offline is gone and the gateway becomes the client's only door in. That one invariant is
what both notes turn on.

## The headless SDK & metamodel-mapping seams

Packaging the client tiers into an embeddable SDK, and the framework-neutral `ModelMapper` seam (ADR 0008) that
lets a metamodel — EMF, JSON-LD, plain JSON — project onto Vellum's operation-versioned core. All four turn on the
same six-point structural contract (identity, type, features, containment, ordering, metamodel id).

- **[choosing-a-change-recorder.md](choosing-a-change-recorder.md)** — *Which recorder, and what each cannot do.* (**reference**)
  The selection guide the four-backend reference in [tier-a-client.md](tier-a-client.md) does not try to be: one
  question decides it (does your code make every edit, or does somebody else's code edit your model too), a table,
  and the bounded limit of each recorder including the JSON-LD ones, which are not `ChangeRecorder`s. Also states
  the two things commonly assumed backwards — that recording needs no command framework, and that
  `VellumCommandStack` is required of command stacks rather than of recording.

- **[managing-metamodels.md](managing-metamodels.md)** — *Managing metamodels.* (**built**) A versioned project is a graph of
  ids and values — enough to merge, version and store, and not enough to render, validate or edit. So a schema
  needs an identity, a way to travel, and a way to be found again by someone who has never seen it. Covers the
  invariant everything rests on (**the server stores a metamodel as opaque bytes and never parses it**); why the
  id is *derived* at share rather than declared; where an nsURI stops being enough — an EMF-free family has none,
  and a stable nsURI is precisely the part that cannot carry a version an upgrade pipeline needs — plus the naming
  hazard of two different things called a content type; the three ways a metamodel travels (per-project
  attachment, server-wide catalog, self-contained export bundle) and **which to read first**, settled by a defect
  in which share reported success while every checkout registered another project's older revision, because the
  catalog is keyed by a namespace many projects share and only the attachment is keyed by *this* project; the
  four client-side pieces and why the store copies a schema and its siblings rather than remembering a path; why
  "skip when unbound" was a hole shaped like the framework's own absence; and the browser's two endpoints, whose
  differing permissions are the design rather than an accident.
- **[model-evolution.md](model-evolution.md)** — *Model evolution.* (**partly built**) The sequel to the note above: what happens to
  stored models when the Ecore itself changes. Separates the three unrelated upgrades all called *migration*
  here (database schema, version format, metamodel); why the version stamp living *inside* the serialized bytes
  is a design choice rather than a detail, since the obvious alternative is a side table that can disagree with
  the data it describes; the three-layer seam that keeps EMF out of the versioning engine, and why a strategy
  that may need to be aborted must not write through its own input. Then the honest price of the shipped default:
  a re-baseline is **the one version in the history that cannot be explained by its own operations**, so old
  versions keep resolving under the old schema while nothing replays across the cut — and, because the lineage is
  linear while models branch, one migration per branch head with a mixed-era window in between. The core point is
  that the designed-but-unbuilt full-fidelity path has a commute property to check, and **a migration that only
  writes the new state has no claim to falsify**: feature removals, class splits and new required features are
  absorbed in silence rather than warned about. Closes with what is built, what is designed, what is neither —
  the tests prove the adapter and not the upgrader — and three consequences of the shape. An operator can now run a
  migration an embedder registers, which records the target metamodel and refuses to write when a commit lands
  during the run; maintenance mode is still an assertion rather than a quiesce, and a client offline across the cut
  is still not reconciled.
- **[operation-capture.md](operation-capture.md)** — *Operation capture.* (**built**) The layer below the recorder chooser:
  what *any* recorder has to get right, whichever backend you pick. Vellum versions operations rather than
  snapshots, so merge, rebase, undo, diff and convergence are all consequences of the operations being right —
  and **right is stronger than "produces the correct new state"**. Covers the three-sentence contract, including
  why a miss must be a *no-op rather than a failure* (merge and replay routinely apply operations to states that
  have moved); what a recorder must capture beyond the new value — the old value, or there is no reverse, and the
  **index faithfully**, since removal is positional and a value-only record cancels the wrong occurrence when a
  value repeats, which is a family of defects the torture harness actually found; why uniqueness is metadata the
  *merge* reads and never changes what apply does; the six families, and why every claim about the algebra is a
  claim about the families it ran over; the two scope questions, and why a vocabulary that cannot say "all of it"
  gets lied to; canonization as three reductions that each correspond to something a user did, semantics-preserving
  and run to a fixpoint; and why a new recorder is a new *observer* rather than a new algebra.
- **[do-undo-redo.md](do-undo-redo.md)** — *Do, undo, redo.* (**built**) Undo in an ordinary EMF editor is a stack operation;
  undo in an **offline-first** one is not, because the edit being undone is already in a durable pending log and
  may already have been sent. Everything here follows from that. Why the recorder demands a
  `VellumCommandStack` rather than listening to any stack — the three things listening gets wrong are *wrong*
  groupings, not coarser ones, and none is detectable from the after-state; why that is refused rather than
  degraded, since nothing at runtime can tell an editor that happens to stay flat from one mis-grouping right
  now; the **three outcomes** of an undo (pop, compensate, compensate-and-discard-history) and the ledger that
  distinguishes them; the value-equality hazard that makes pre-divergence entries permanently non-poppable — an
  inverse is a very likely value-match for an earlier entry, so the danger is an *accepted* pop that removes the
  wrong operation; how the label now says which of the three is about to happen, and why it neither disables the
  action nor changes the behaviour; and what an editor's author does to adopt it.
- **[vellum-sdk.md](vellum-sdk.md)** — *A headless, offline, metamodel-agnostic client API* (**built** — ADR 0011). The living
  status doc for extracting the existing client tiers into one embeddable SDK — the `WorkspaceSdk` façade, the
  de-static/inject/relocate refactor of the UI-coupled services, the `MetamodelBinding` bundle, and the `vellum-sdk`
  aggregate. All four implementation phases complete; §3.3 cross-links the runnable example gallery. §5.4 adds the
  binding's fifth collaborator, instance-conformance enforcement (ADR 0013): the neutral reusable `ModelValidator`, the
  repair-vs-reject rule (posture follows the merge horizon), and the five seams from lint to the opt-in, self-provisioned,
  incremental server trust boundary.
  · [rendered one-page version](rendered/vellum-sdk.html) · [live ↗](https://claude.ai/code/artifact/77b39d8b-6894-4fd8-9569-05ea05518be5)
- **[jsonld-model-mapper-seam.md](jsonld-model-mapper-seam.md)** — *`ModelMapper<JsonLdDocument>`* (**built** — ADR 0009). The
  identity-first JSON binding: `@id`/`@type`/`@context`/embedding/`@list` mapped onto the neutral graph, and the RDF
  set-default vs Vellum's ordered-default reconciliation.
- **[jsonschema-binding-seam.md](jsonschema-binding-seam.md)** — *Making plain JSON Schema first-class (the
  `JsonBinding` seam).* (**built**) Where JSON-LD declares identity/type/reference, a schema is the place to declare what raw JSON
  omits; the layered binding sources (`x-vellum-*` annotations, JSON:API profile, explicit config, positional
  fallback) that make plain JSON a first-class mapper target.
- **[emfjson-binding-seam.md](emfjson-binding-seam.md)** — *An EMF-free JSON metamodel from the emfjson shape*
  (**built** — proposed, then built: `EmfJson` and `EmfJsonLower` in `repository-clientkit-jsonld`). Whether a variant of Eclipse EMF.cloud's emfjson format can be a Vellum JSON metamodel: it already
  answers the six-point contract in-band, so the work is severing two Ecore couplings (type-URI naming, positional
  refs) and supplying a Rubric companion schema — landing as one more source in the `JsonBinding` chain.
  · [rendered one-page version](rendered/emfjson-binding-seam.html) · [live ↗](https://claude.ai/code/artifact/202a872d-a51b-4e88-a766-4e7200ee6f3e)
- **[rubric-metamodel-grammar.md](rubric-metamodel-grammar.md)** — *The Rubric metamodel grammar.* (**built**) The
  concrete draft of the companion JSON metamodel option B above rests on: a small, EMF-free plain-JSON schema language
  (document / datatypes / enums / classes + features) that declares exactly the six facts ADR 0008's contract needs and
  refuses to grow past them, with a worked ExtendedLibrary example, a per-feature conflict-policy hook, and an
  `imports` / qualified-name (`alias:Type`) syntax for cross-metamodel type reuse, and a `featureMap` feature kind that
  renders EMF ordered mixed content as an array of single-key `{member: value}` entries (mapping onto the core's
  `FeatureMapEntry` / `FeatureMapOperation`), including a wildcard `any` member (`##local`/`##other`/`##any`) for open
  content. The grammar is itself expressed as a JSON Schema meta-schema — [`rubric.schema.json`](rubric.schema.json)
  — verified to accept the worked examples (cross-metamodel pair, feature maps, wildcard members) and reject malformed
  documents. **Built** in `repository-clientkit-jsonld` (`…clientkit.jsonld.rubric`): `RubricParser` + the `Rubric`
  model/resolver enforce the grammar at runtime, `RubricConflictPolicy` derives a `FeatureConflictPolicy`, and a
  `RubricMetamodelBinding` + self-registered provider bind a distributed `rubric-json` `MetamodelArtifact`.
  **Instance-conformance enforcement** (ADR 0013) is built on this grammar — a reusable `RubricValidator` invoked at
  five seams with a repair-vs-reject posture per seam (lift/ingress repair, fail-fast edit guards, the pre-commit gate,
  and the opt-in incremental server trust boundary); see [vellum-sdk.md §5.4](vellum-sdk.md) and
  [ADR 0013](../adr/0013-enforcing-the-rubric-grammar.md).
- **[scoping-an-ecore-conformance-validator.md](scoping-an-ecore-conformance-validator.md)** — *Should an embedder's
  Ecore be enforced on the commit path?* (**built** — a scope, and a decision of no until
  ADR 0019 made enforcement optional per writer: `EcoreConformance` and `EcoreModelValidator`, slice 2). Scopes an `EcoreModelValidator`
  against the promotion constraint — the audit finds every existing integrity walker reaching for `element(id)`, which
  promotes into the overlay and would undo ADR 0017's laziness — then settles the premise it was written to serve:
  Sonoteca does not need governance, because `CommitValidator` is already the structural trust boundary and generated
  EMF API makes the rest unrepresentable at compile time. §10 records the decision and its re-open triggers; §11 the two
  cheap replacements that took its place — EMF's own validation on the existing sweep, and the **metamodel-skew check at
  the commit seam**, which is the valuable 5% of governance for a string comparison. **Both are now built**: the skew
  check here, EMF's validation in Sonoteca's sweep (its D-398) — and §11.1 records why that did not use this
  repository's `EmfValidationConstraint`, together with the one measurement a future incremental validator here would
  want (`Diagnostician.VALIDATE_RECURSIVELY`, a couple of microseconds an object against better than half of a
  100 ms budget for one whole-tree call over 5,000 tracks).
- **[rubric-emf-fidelity.md](rubric-emf-fidelity.md)** — *What a production Ecore loses in Rubric, and what to do
  about it* (**built** — written as analysis; `transient`, `readOnly` and the enum wire spelling are in the
  grammar, and `EcoreToRubric` is the converter). The grammar above, measured against a metamodel nobody here wrote: two
  production `.ecore` files (103 classes, 56 enums, **525 features**) plus the external package they inherit from.
  Enumerates every Ecore construct the metamodel uses and where each landed — multiplicity, ordering, containment,
  `eOpposite`, defaults, `eKeys` and identity all converted with no loss — then scores four options (grow the core
  grammar / an extension bag / a layered EMF profile / converter-only) against two rules already in force: a
  declaration must reach a seam, and *optional* is not the same as *backward-compatible*. Argues that `transient` is
  misfiled under the grammar's *Behavioural Ecore* exclusion (the EMF binding already acts on it, so one metamodel
  expressed two ways projects into two different graphs) and agrees with that exclusion on `EOperation`,
  `changeable` and `derived`/`volatile`. Also records the `unique` **inverted-default** defect — EMF defaults a
  many-valued attribute to a set, Rubric to a bag, so a converted metamodel silently changes merge behaviour.
- **[emf-extlibrary-sample-app.md](emf-extlibrary-sample-app.md)** — *A sample EMF application over the Workspace SDK
  (Extended Library)* (**built** — `vellum-sdk-emf-sample`, all ten scenes running and asserted). Options and
  considerations, and the realized module, for a runnable sample that walks an EMF developer through
  the whole offline collaboration loop — share, checkout, offline edit, commit, update, conflict detection/resolution,
  live auto-update, do/undo, attachments, history — driven through the `WorkspaceSdk` façade and the EMF binding, using
  the classic Extended Library metamodel so every rich EMF feature (inheritance, enums, bidirectional `eOpposite`s,
  containment, feature maps, unsettable/derived features) rides the same path. Covers what already exists (the seeded
  `ExtendedLibraryGenerator`, the round-trip test, the `it/example` gallery), the form/home options (narrated `main`
  vs asserted gallery vs RCP vs literate doc), the edit-driver choice (`NotificationChangeRecorder` vs the
  `CommandStackChangeRecorder` do/undo path), the server substrate ladder, a two-librarian scenario mapping each Vellum
  operation to a concrete ExtLibrary edit, and the one load-bearing seam — suspending the recorder around `update()` on
  a live write-through `EmfProject`.
- **[vellum-sdk-golden-paths.md](vellum-sdk-golden-paths.md)** — *Golden paths for the Workspace SDK — reducing developer
  cognitive load* (**built** — all six options). Uses the `vellum-sdk-emf-sample` as evidence: its hand-rolled
  `Librarian` and `EmbeddedServer` helpers were the missing abstractions, so building the sample was in effect a
  usability test of the SDK. Diagnoses five load sources (the façade stops short of the rich scenarios; the
  recorder-suspend-around-update footgun; server-standup boilerplate; multi-object feature wiring; leaked result/latch
  primitives) and **builds the whole convenience layer** above the existing kit, each piece headless-tested:
  a rich **`WorkspaceProject` handle** whose `push` folds the commit-with-rebase loop into one verb (repository-client);
  an EMF-aware **`EmfWorkspaceProject`** + reusable **`RecorderManagedController`** that auto-manage the recorder so the
  footgun cannot fire (repository-clientkit-emf); a **`LocalServer`** server-in-a-box builder (repository-cli);
  outcomes-over-primitives via **`orThrow()`** + a latch-free **`RemoteChangeWatch`** (repository-client/clientkit); a
  drift-guarded **[cookbook](vellum-sdk-cookbook.md)** of seven compiled, tested recipes; and layering/naming discipline —
  front-door vs SPI package docs, `@apiNote` signposts, and an ArchUnit rule that fails the build if the power layer
  reaches up into the façade.
  · [rendered one-page version](rendered/vellum-sdk-golden-paths.html) · [live ↗](https://claude.ai/code/artifact/974f2a47-f3d0-428b-8b13-60b704f31b26)
- **[workspace-admin-parity.md](workspace-admin-parity.md)** — *WorkspaceAdmin parity checklist — Java kit ↔ web kit*
  (**built** — companion to [ADR 0016](../adr/0016-workspace-admin-facade.md)). The living contract pinning the two client kits'
  local-state management surfaces (inspect / reset / bound / session / config) to one shape: a capability-by-capability
  map of what each kit exposes, the deliberate divergences (browser credential threat model; footprint metric), and the
  numbered follow-ons (Java usage/reset accounting; web commit-token introspection; the unifying `WorkspaceAdmin`
  object). Stays in step with the code — a PR that widens one kit's admin surface without updating a row here is the
  drift it exists to catch.
- **[emf-goldenpaths-sample.md](emf-goldenpaths-sample.md)** — *EMF Golden Paths — a type-safe Extended Library sample over
  the Workspace SDK* (**built** — `vellum-sdk-emf-goldenpaths-sample`, a 14-scene tour, all asserted). A second EMF sample
  that drives the offline loop through the **built Golden Paths** layer (`EmfWorkspace` / `EmfWorkspaceProject` / `push` /
  `update` / `resolve` / `RemoteChangeWatch` / `orThrow`) and edits with the **type-safe generated** Extended Library
  classes (`book.setAuthor(w)`, `book.setCategory(BookCategory.SCIENCE_FICTION_LITERAL)`) so the code reads the way an EMF
  developer thinks. The load-bearing prediction held: `EmfModelMapper` creates via the registered `EFactory`, so **not one
  line of Vellum changed** to edit type-safely — the one enabling decision (get the generated model, once trapped in the
  RCP Tycho bundle, onto a JDK-only classpath) resolved to **vendoring** it into a plain-Maven
  `vellum-sdk-emf-sample-model`. The tour runs the whole collaboration loop — share, checkout, offline divergence,
  commit-with-rebase, conflict detect/resolve, live auto-update over SSE, do/undo, attachments, history & revert, and
  presence — then adds the rich-metamodel **breadth** (the `Library.people` FeatureMap, a no-opposite `VideoCassette.cast`,
  the unsettable-enum tri-state; scene 11), **permissions** (READER/WRITER/ADMIN + the last-admin invariant; scene 12),
  **branch & merge** (scene 13), and an **interactive conflict inbox** that upgrades scene 5 from a blanket policy to a
  per-element walk (scene 14). It doubles as a usability test: do/undo, attachments, history, presence, ACL, branching, and
  interactive merge still live at the kit/service layer, each flagged as a candidate handle verb — and presence motivated
  a shipped SDK improvement, `LocalServer.withPresence()`.
  · [rendered one-page version](rendered/emf-goldenpaths-sample.html) · [live ↗](https://claude.ai/code/artifact/99edebfc-1743-48b5-aad6-e5cfc52f7e35)

## Conflict detection & merge

- **[customizing-conflict-detection.md](customizing-conflict-detection.md)** — (**built**) adapting conflict detection to
  domain rules via a `FeatureConflictPolicy`: a *relaxed* order-insensitivity rule and a *stricter*
  keyed-uniqueness rule, the latter designed for two venues (the client merge-time pair rule and the server-side
  `KeyedUniquenessConstraint` over materialized state, which a standard server runs with the keys a project
  declares in its [reserved settings model](reserved-settings-model.md)), the metamodel-derived policy, and the
  unified sync wiring.
  · [rendered one-page version](rendered/customizing-conflict-detection.html) · [live ↗](https://claude.ai/code/artifact/b314a262-278e-4284-b9bc-0db7d4b98b9f)
- **[reservation-conflict-detection.md](reservation-conflict-detection.md)** — (**built**) an alternative detection *engine*
  (EMFStore's reservation-map idea): find conflicts by intersecting operation footprints instead of pairwise
  comparison, with the two domain rules expressed as reservation granularity, an O(n) inverted-index candidate
  finder, and an exhaustive oracle proving it bit-identical to the pairwise strategy — now wired into the sync
  path (gate + `Merger`) via `ConflictDetector.reservationBacked`, and generalized to an open `Reservation` +
  `ReservationContributor` vocabulary so new conflict rules are added from outside the core.
  · [rendered one-page version](rendered/reservation-conflict-detection.html) · [live ↗](https://claude.ai/code/artifact/a4c5f521-eb01-4064-a3fc-8dface3a8359)
  · *"Reservation" here* = a **conflict-detection footprint** (what state an operation claims); distinct from the
  **quota reservations** below (the fleet server's two-phase reserve→confirm/cancel accounting) — same word, two
  unrelated subsystems (`conflict` vs `quota`).
- **[the-conflict-inbox.md](the-conflict-inbox.md)** — *The conflict inbox.* (**built**) What a client hands back when an
  update cannot merge cleanly, and the UI-free layer under the Workbench's
  [Merge Wizard](vellum-rcp-merge-wizard.md). Why hard and soft are not two intensities of one thing — soft
  conflicts are *already auto-merged* by the time you see them, so asking about them is asking a question with no
  answer; why a decision is a connected component rather than an operation pair, and the blast radius a two-button
  choice hides without it; the **three ways to answer an inbox** (a blanket policy, a per-decision walk, or abort
  — which is a return value, not an error, because closing a merge dialog is not a failure); `MergeSession` as the
  headless model a wizard merely renders, built once and index-stable so a second derivation cannot apply choice
  #2 to conflict #3; the one place an interactive policy is refused, since prompting under the fleet-wide sync
  lock would hold it across human thinking time; and which tiers can offer which — the browser surfaces the inbox
  but can only answer it with one rule for the whole merge, and **an inbox of one decision cannot demonstrate a
  per-element choice**.
- **[reserved-settings-model.md](reserved-settings-model.md)** — *The reserved settings model.* (**partly built**) A
  project's conflict settings (the blanket policy, the feature joins, and per-feature order and key rules) kept as
  ordinary elements in the project's own graph under a well-known `settings:root`, beside the structure model, so
  every client uses the same ones and they version with the content. Built: the EMF-free core, the merge rules in
  the `Merger` (the settings at the incoming head, never local pending edits; a conflict on the settings goes to a
  person or the merge aborts), the server's commit-time invariants and `ADMIN`-only writes, the server's keyed
  uniqueness check with keys from each project's own settings, the client's facade and policy seam, the EMF edge
  (`settings.ecore` shipped, `project.settings`), and a Workbench offer to share an installation's settings. Not
  built: a Workbench editor for individual rules. Its "As built" section records where the build departs from the
  design and what each verification step showed, including what an older EMF client does with such a project.
- **[metamodel-aware-merging.md](metamodel-aware-merging.md)** — *Giving the merge the metamodel, and merging off the
  live model.* (**partly built**) **Steps 1 and 2 built: the schema carries containment, opposites and uniqueness, and
  commit validation enforces whole pairs, one container, unique references and feature-map members, and no dangling
  map or feature-map edge; and every merge runs on a neutral copy-on-write overlay written in as a diff — the only path, with the in-place
  merge and its live-model compensations removed. Step 3 was judged under ADR 0021 and withdrawn. Step 4's first item,
  containment loops, is built (2026-12-16): the merge drops a move that would close one, and the server refuses one;
  its other two items are not.** Sorts the fifteen merge defects of 2026-12-08 to 2026-12-10 by cause — a metamodel fact
  the merge or server lacked, the merge running on the live EMF model, or a broken head the server accepted — and
  proposes two remedies: one structural description (`ConformanceSchema` extended with containment, opposites,
  uniqueness, order and feature-map groups, per type) handed to the merge and to commit validation, and a merge that
  runs on a copy-on-write neutral overlay whose validated result is applied to the live model as a diff. Proposes an
  order, the evidence each step needs, and four decisions it cannot make for itself.
- **[ekeys-support.md](ekeys-support.md)** — *Supporting Ecore's `eKeys`.* (**built**) The conformance schema carries
  `eKeys`; commit validation reports two elements of one owner's list with the same key, and a project that refuses
  violations refuses only the duplicates a commit introduces; and a merge asks about a duplicate that two users' edits
  make only together, which no comparison of their operations shows. Runs Vellum's older key rule beside EMF's validator
  and shows where they part (the owner's scope, composite keys, renames), and rejects treating equal keys as the same
  element.
- **[clients-across-a-model-upgrade.md](clients-across-a-model-upgrade.md)** — *Clients across a model upgrade.* (**built**) An upgrade adds a version with a new state and no operations, so a client's update used to replay changes that
  do not join up and show old data as current. The server now refuses that update with a type of its own, and an
  EMF workspace can carry uncommitted edits across: it upgrades two states, with the edits and without, and records their
  difference. A browser workspace without edits reloads itself. An
  operator can close projects, try an upgrade, and run it over every branch behind a checked backup.
- **[lessons-from-emfstore.md](lessons-from-emfstore.md)** — *What EMFStore's design would have prevented.* (**partly built**)
  Compares the client-visible bugs fixed since 1.2.0 with EMFStore 2.11.0. **Built:** no version number is given twice under one
  project id, so a client with a deleted project open can neither update onto nor commit to a new one of the same id; the Java
  client puts a token on every commit; and it asks whether its session is good before it sends 1 MiB or more. **Not built:** project
  ids made by the server.
- **[merging-states-instead-of-edits.md](merging-states-instead-of-edits.md)** — *Merging states instead of edits.* (**partly built**)
  Vellum merged two users' edits and corrected the kept ones until they fit; EMFStore 2 compares three versions of the model and
  records what the result changed. Shows why the first kept producing bugs, and what the second costs. **Built:** the merge of
  versions, wherever the model's structure is known, checked on every merge of small models. **Not built:** removing the merge of
  edits, which projects without a schema and custom conflict rules still use.
- **[server-metamodel-understanding.md](server-metamodel-understanding.md)** — *How far the server should understand
  the metamodel.* (**not built**) **A proposal, nothing built.** States what the server does with metamodels today —
  stores them as bytes, parses them only to project a neutral `ConformanceSchema` it validates against, and stamps
  content with a metamodel version the workbench upgrades from on checkout — and weighs six ways to go further: a
  richer projection, declarative constraints, OCL, a live EMF model on the server, a server that merges, and metamodel
  evolution on the server. Recommends keeping EMF at the edges and the commit path on the projection, and doing
  evolution first: version the schema, record the version on every change package, and check uploads for
  compatibility. Since written, the server can run a migration an embedder registers
  ([model-evolution.md](model-evolution.md) §6).
- **[join-merge-policy-seam.md](join-merge-policy-seam.md)** — *The `JoinMergePolicy` seam
  (CvRDT-on-selected-features).* (**partly built**) An opt-in, per-feature convergent-merge policy that resolves selected features by a
  join (CvRDT semilattice) instead of flagging a conflict — the auto-resolution complement to the detection engines
  above. All three tiers are built in `repository-core` (A: value joins, B: last-writer-wins by commit time, C:
  value-synthesizing joins); only tier A is wired into the workbench.

## Persistence, versioning & history

- **[adding-a-backend-database.md](adding-a-backend-database.md)** — *Adding a backend database.* (**partly built**) What it
  actually costs to support another SQL engine, written while answering "could we use SQLite?". The first
  question is never durability but **which profile** — the fleet coordinator's per-project `SELECT … FOR UPDATE`
  row lock is what lets different projects commit in parallel, so an engine with a database-wide write lock does
  not perform worse, it silently converts per-project serialization into global. Records what is already
  portable by construction (one file owns all 25 tables' DDL, guarded; no dialect abstraction to unpick; exactly
  three dialect-sensitive statements in the whole server) against what is portable only because nothing has
  checked: **70 test files hard-code `jdbc:h2:` and exactly one test class runs against PostgreSQL** (four
  do now, in the `postgres-dialect` CI job). Carries
  the defect that asking the question found — the metamodel catalog wrote through H2-only `MERGE INTO … KEY`,
  so it could not work on PostgreSQL at all — and why the existing guard could not see it: **a guard's scope is
  a claim, and it is the claim least likely to be re-read.** Then SQLite worked through concretely (three
  blockers, one of them the *prescribed* portable spelling, since **every portable spelling is portable across
  the engines it was measured on**), why `BYTEA` works there by accident, and why the durability premise should
  be measured before it is acted on.
- **[the-durability-setting.md](the-durability-setting.md)** — *The durability setting.* (**built**) One boolean out of 79,
  and why it behaves unlike the rest: **it changes a guarantee rather than a behaviour**, so a node with it on
  and one with it off are indistinguishable — same throughput, metrics and tests — until a machine loses
  power. Every design choice follows from having to make an invisible setting legible by other means. Covers why
  the key stays binary while the answer has three cases (forced, already-durable no-op, refuse to boot — which almost
  nothing else here does); why it is deliberately *not* hot-reloadable, since **a setting that reports
  itself changed and is not is the only thing worse than one that cannot change**; and why the cost lives in the
  key's own description, because putting the price anywhere else means the person paying it reads the price
  after choosing. Then the honest problem that remains: the default is `false`, which is arguable rather than
  obvious — the client already fsyncs its pending log per record, so a default-`false` server discards on power
  loss exactly the durability the client pays for, making the trade-off twice in opposite directions. The other
  finding has since been fixed: the startup banner named the security posture per port and said nothing about
  durability, and now carries `[forced writes]` / `[engine-durable by default]` / `[no forced writes]` beside
  it — derived from the URL the node actually opened rather than from the setting, because **a report that
  alters what it reports is not a report** and a banner that re-read the key could announce a setting that never
  took effect.
- **[the-config-schema-fallback.md](the-config-schema-fallback.md)** — *The config schema fallback.* (**not built**) The remedy
  the default note left owed: let `Config` fall back to `ConfigSchema` so a default is stated once. Opens by
  noting **it already exists** — `MutableConfig.entries()` resolves a mutable key's effective value as
  `find(key).orElse(k.defaultValue())`, so the repository already believes the schema default is the value a key
  has when nobody sets it, in the one place where the belief only affects a report. Then where the fallback must
  *not* go: `find` answers two questions with one `Optional` — *what is it?* and *did anyone set it?* — and 36
  keys use the second reading, so **a lookup that can answer "unset" must not also be the lookup that hides it**.
  The proof that this matters is `vellum.db.user`, documented as defaulting to `sa` while the launcher passed
  `null` and the datasource then connected with no credentials at all. H2 binds a file store to the identity
  that created it, measured both directions, so an operator who wrote the documented default explicitly could no
  longer open their own database — **a wrong default is not inert; it is an instruction, and somebody will
  eventually follow it**. Its schema entry now declares no default, which is the half that changes no behaviour;
  making the launcher connect as `sa` would break every store created without one, because **a default that has
  been wrong for long enough stops being a documentation bug and becomes a data format**. Ends with the three
  kinds of default that share one word — documented, literal and *live* — and why the fallback must unify the
  first two and never touch the third.
- **[the-durability-default.md](the-durability-default.md)** — *The durability default.* (**not built**) Why
  `vellum.db.force-writes` defaults to `false`, tested against the other 72 defaults in this schema. Opens with
  a finding: **the default is written down twice and only one copy runs** — `Config.getBoolean(key, fallback)`
  never consults the schema, so `ConfigKey`'s default is documentation and the effective default is the literal
  at each call site. Measured by flipping the schema to `true` and booting: the node came up forcing nothing.
  Then the house pattern (six boolean keys off, two on; 36 keys with no default at all — this system ships
  permissive) and the rule already written into `vellum.request.max-bytes`'s own description: **a setting may
  default to off when its absence is a neutral state, and must default to on when its absence is itself a choice
  with a cost**. By that test `force-writes=false` fails, and so does `drain.timeout=0s`, whose description says
  its default is "a client-visible failure on every node restart". The obstacle is not the latency the setting
  note assumed: this key *refuses to boot* when it cannot be honoured, so **a setting that refuses to boot
  cannot have a safe default until it can tell "the operator asked for this" from "nobody said otherwise"** —
  which a boolean cannot. Sketches the three-valued shape that could, and notes that the startup banner built
  for a different reason is what makes a safe `auto` possible: **you cannot safely degrade until you can
  announce that you degraded**. Ends with what changing a default actually cost the one time it happened here —
  documentation, not latency.
- **[the-storage-durability-spi.md](the-storage-durability-spi.md)** — *The storage-durability SPI.* (**built**) The seam
  the forcing filesystem plugs into, and the part that outlives the mechanism. It exists to protect a
  portability claim nothing else was guarding — adding one H2 import to `repository-server` would have broken no
  build and failed no test, because **a dependency is the quietest place for an architectural commitment to
  die**. Why `enableFor` returns a *URL* rather than being a `void install()`: the effect stays visible, and the
  signature happens to carry SQLite's `PRAGMA synchronous=FULL`, which is a connection setting rather than a
  filesystem — a seam designed around one implementation survives a second only because its return type
  describes what the caller needs. Why `supports` must be narrow, since breadth converts a loud failure into a
  silent one. Then the four `ServiceLoader` SPIs here and what each does when nothing is found, which is not the
  same answer: **the right response to a missing provider is decided by whether its absence is observable** —
  durability being the one where a node with no provider runs perfectly and diverges once, later, on a power
  cut. Also why idempotence is in the contract rather than the implementation (it fails at the *second* node
  only, so it reaches production by construction); why there is deliberately no durability *level*; and **an
  edge the current design gets wrong** — `force-writes=true` against PostgreSQL refuses to start, because
  `supports` conflates "nothing can do this" with "the engine already does it".
- **[the-forcing-filesystem.md](the-forcing-filesystem.md)** — *The forcing filesystem.* (**built**) Making a database
  durable from underneath, after the measurement that H2 issues no `fsync` while committing. A `FilePath` layer
  sees bytes at offsets, not transactions, so **the only policy expressible at that seam is fsync after every
  write** — and the tempting inference that this trivially solves durability is wrong: forcing makes every
  intermediate state durable, *including the bad ones*, so it replaces a small number of recoverable states
  with many durable ones. The real precondition is that **the layer above can recover from every prefix of its
  own writes**, which is what the 61-position sweep actually verifies — not the filesystem, which is three
  lines, but MVStore's crash-consistency, which turns out to have been sound all along and merely unflushed.
  Also: the client's own `DurablePendingLog` named both policies (sync-each at ~1 ms, group-commit with a
  bounded loss window) years earlier, so **the asymmetry is that the client half asked this question and the
  server half never did**; the cost converted (~3.2 fsyncs ≈ 3 ms per commit, against PostgreSQL's one WAL sync
  for the same guarantee) and why group commit is not available at this seam; what shipping one costs — a
  JVM-wide static registry, a second mandatory URL token wanting the same guard `WRITE_DELAY=0` has; and what
  it still does not buy, since a model that proves loss cannot certify its absence.
- **[resolving-a-version.md](resolving-a-version.md)** — *Resolving a version.* (**built**) How a stored version becomes a
  project state, and the design layer under the [snapshot-cache operator guide](../snapshot-cache.md). Separates
  the **two costs inside one `resolve`** — the walk back to the nearest snapshot, and the replay forward — which
  grow with the same number and are relieved by different levers, so a deep replay gets nothing from a bigger
  cache budget while the hit ratio looks healthy throughout. Names the six things in this tree called a
  *snapshot*, including the one that misleads: `SnapshotCache` caches decoded **`Version`** objects, not
  snapshots. The central property is that the cache needs **no invalidation protocol at all** — history is
  append-only, so a cached version is never stale, eviction is purely for memory, and a per-node cache is
  fleet-coherent with no messaging — and that this is a property of the *data model* rather than of the cache.
  Then the three places it is not true: retention pruning, which is housekeeping; a deleted project's id used
  again, which each node finds out by asking; and crypto-shred, which is not housekeeping,
  because the cache holds the **plaintext** behind the store's ciphertext — **a cache is a second copy, and
  every property that was true because there was one copy now has a second place to be false**. Also why the
  budget is bytes rather than entries (sizes vary ~45×, and an over-budget version is never admitted); why **a
  low hit ratio has two causes with opposite remedies**, so the ratio is a symptom and the reuse-distance
  profiler is the diagnosis; why snapshot cadence is safe to get wrong when a re-baseline is not; and why
  `resolve` holds its read lock across the whole ancestor walk rather than per hop.
- **[persistence-and-fleet-coordination.md](persistence-and-fleet-coordination.md)** — (**built**) the commit write path,
  fleet coordination, and the checkout read path. (Home of the *other* "reservation": **quota reservations** —
  the two-phase reserve→confirm/cancel that keeps concurrent commits from overrunning a limit — unrelated to the
  conflict-detection reservations above.)
  · [rendered one-page version](rendered/persistence-and-fleet-coordination.html) · [live ↗](https://claude.ai/code/artifact/dc82d92e-0fbb-40c0-838e-ca491ca4e519)
- **[version-format-migration.md](version-format-migration.md)** — (**built**) how a stored version/snapshot blob's on-disk
  format is versioned (Java-serialization → binary FORMAT_1 → FORMAT_2 + CRC32), how `decode` dispatches and
  fails closed, the golden format-lock, the readers-first flip, and the two migration paths (eager `reencode`,
  lazy opt-in reencode-on-read) that upgrade a store without ever forcing a rewrite before a read.
- **[attachments-and-blob-storage.md](attachments-and-blob-storage.md)** — *Attachments and blob storage.* (**built**) An
  attachment is two things kept deliberately apart — a versioned `File` node carrying a hash, and the bytes in a
  separate content-addressed store — and almost everything else falls out of that split: lean change packages,
  free deduplication, attachments that branch and merge with no special case, and a cached blob that can never go
  stale. Covers hashing on the client so an attach works offline, and why the cache is therefore **not an
  optimization** — between the attach and the upload it holds the only copy, and attachments are the one local
  state that cannot be re-derived; **the one real race** and the grace window that answers it, since reachability
  is computed from committed versions and cannot see an upload in flight, the window is minutes rather than
  microseconds, and the cost of being too mean is a version pointing at bytes nothing can restore; why collection
  unions across *all* retained versions so history never finds a dangling attachment; why removing an attachment
  correctly does not free space; the narrow shape a file conflict is allowed to be; and streaming on both ends,
  where a torn upload leaves a temp file rather than a corrupt blob under a name claiming to be its hash.
- **[branching-and-tagging.md](branching-and-tagging.md)** — *Branching and tagging.* (**built**) A branch is a named line of
  versions with a mutable head and a tag is a movable label; what is not small is what a second branch does to a
  **client**. Covers why the default branch is interop rather than a preference — disagreeing produces a 404 on
  every read of a project that plainly exists, plus an event filter that silently matches nothing, and four sites
  kept the wrong default because **every harness passes a branch explicitly, so nothing ever exercised it**; why a
  merge is just a commit with a second parent, authorized and budgeted as ordinary work; why history returns
  summaries rather than versions; the per-branch storage slot, without which two open branches write one snapshot
  and the loser's uncommitted work is simply gone; why switching branches has **deliberately no destructive
  guard**, since parking is safe and a confirmation in front of a safe operation teaches users to dismiss
  confirmations; tags as labels rather than governance, and the durability story that was not one — a release tag
  that vanished when its node bounced, the third store found behind a promise like that, and the check derived
  from the tree that finds them all; and what is absent, since branches are never deleted.
- **[detecting-model-drift.md](detecting-model-drift.md)** — *Detecting model drift* (**built** — options B and C, status dated in the note). EMFStore checksums a client's project state against the server's after
  an update; Vellum has no equivalent, and this says precisely what it has instead. The gap is narrow and real:
  the commit validator checks **the package against the base**, not the client's own model, so a client whose
  state silently diverged but still emits *applicable* operations commits and propagates the divergence. The
  property is already specified — as a **test oracle** that runs on five substrates and never in production, and
  four of the five defects the torture harness found were exactly this class. Argues that canonicalisation, not
  hashing, is the whole problem, with the three rules already derived in the harness and the trap in the third
  (canonicalising everything would blind the digest to a real ordering divergence); scores four options, including
  why a hash chain over history is the attractive wrong answer — **a history digest is not a state digest**; and
  records the repair path Vellum can offer that EMFStore cannot, since base state and pending edits are separate.
  §9 is what shipped: `ProjectDigest` built on `WireCodec` so the digest inherits the one tested answer to "what
  is this value?" rather than becoming a second one; the digest computed at `Snapshot.of` so a snapshot cannot
  exist without it, carried in version summaries and stored by a new codec format; on-demand verification behind
  a policy seam (log / refuse / **repair by re-checkout and replay**) that is off by default; and the torture
  oracle asserting through the shipped canonicaliser, with value equality kept as a cross-examination so that two
  definitions of "the same model" disagreeing is itself a finding. Endpoint methods **throw rather than returning
  empty** — "cannot compute a digest" and "digests to nothing" must not arrive as the same value — and an
  upgraded old blob gains the format without gaining a digest, because recomputing one now and storing it as
  though it were taken at capture is the one claim a drift detector must not make about itself.
- **[the-browser-digest.md](the-browser-digest.md)** — *The browser digest* (**built** — the obligation is met).
  The one sentence the
  drift note left unsatisfied — *the transpiled engine must produce the identical digest* — decomposed into the
  two problems it actually is, and then both of them measured. The visible half is the missing hash, and it had
  already forced a design change rather than waiting politely: `BrowserSourceClosureTest` refused the import the
  moment `ProjectDigest` touched `Snapshot`, so **the parity obligation arrived as a build failure before it
  arrived as a paragraph**. The browser's own `emu/UUID` hash is `h * 31 + b` rather than MD5 and says so, which
  is correct precisely because nothing compares it across the boundary — making it a precedent for *where* a
  browser hash lives and an anti-precedent for *how faithful* it must be, since **a state digest is the one hash
  that cannot borrow that tolerance, because being compared across the boundary is its entire definition**. The
  invisible half was the finding: thirteen `WireCodec` value kinds, two exercised by the corpus, and a canonical
  form that renders doubles through `Double.toString` — a J2CL emulation whose output is not JavaScript's. A
  fixture was added to find out and **the divergence is real**: `1.0` against `1`, `1.0E21` against `1e+21`,
  `4.9E-324` against `5e-324`, four of six values differing, with the ordinary whole-number double the worst of
  them. Then the larger finding, which came out of trying to measure the first: the gate printed `20/20 ✓`
  anyway, because **every runner compares `JSON.parse`d values and parsing normalises exactly what could
  differ** — so the "byte-for-byte" sentence quoted in four documents was never the claim the gate enforced. It
  now runs a second, text-level stage checked in both directions. **Then the fix**: `WireCodec` carries a double
  as the decimal string of `Double.doubleToLongBits` and a long as its own decimal string, so the wire form no
  longer passes through either runtime's floating-point formatter — pinned on the JVM against published IEEE-754
  patterns and in the browser by the text stage, now 20/20. Measuring `l` on the way found a **live defect**:
  above 2⁵³ a long was silently corrupted by the browser client's own pending-log recovery, which round-trips
  through `JSON.parse`. Two things came free, both previously impossible — `-0.0` survives, and a model holding
  an infinity or a NaN can be serialised at all. Also why `crypto.subtle` is the attractive wrong answer (async,
  so the one definition that exists to be single acquires two API shapes); three ways to have one hash,
  recommending a pure-Java SHA-256 pinned to published vectors *after* somebody measures it; and why digest
  fixtures need the opposite construction from parity fixtures — byte parity wants the two sides to **agree** on
  serialisation and digest parity wants them to **disagree**, so new ones must assert digests equal *and* bytes
  unequal. **`bd` and `bi` were checked
  next and agree** across all three of `BigDecimal.toString`'s rules — trailing zeros, negative scale, and the
  adjusted-exponent threshold where the JDK switches to scientific notation — so that is a no-finding recorded
  because it ran. The first probe of those values reported two divergences and was wrong: it compared the
  engine's output against the *input* strings, flagging the two cases where the JDK itself rewrites its input.
  **A check with a wrong oracle produces findings that look exactly like real ones.** Then `f` and `t`: `f`
  agrees (the `(float)` narrowing is `Math.fround` and it matches at subnormals, `MAX_VALUE`, `-0.0f`, infinity
  and NaN), and **`t` could not run at all.** `java.time` is not emulated by J2CL, so the merge core substitutes
  a hand-written `emu/Instant` whose `parse` accepts only its own `epoch:s:n` form — and `WireCodec` was writing
  ISO-8601. **A project containing a date attribute threw on decode in the browser, and always had.** The class
  had said *"the parity corpus carries no `Instant` values, so these methods are linked but not executed"*: both
  clauses true, the conclusion false, because the codec called `parse` on every `t` it decoded. **A sentence
  about the corpus was read as though it were about the code.** Fixed the same way as the doubles — an
  `Instant` now travels as `<epochSecond>:<nano>`, two integers and no calendar. **All thirteen kinds cross
  now** — the last five were predicted to be cheap and four of them were, but `c` shares `Json.writeString` with
  the most-used kind in the corpus, and that turned up the sweep's quietest finding: **the 67 string values were
  ten lowercase ASCII words** (`a b incoming local note old orig review same urgent`) — not one escape, not one
  byte above `0x7f`, for the entire life of the gate. So a hand-written escaper with seven named cases and a
  `\u` path had only ever run on `[a-z]`. It agrees, now that it has been asked. **Exercised often is not the
  same as exercised widely, and a count is what hides the difference.** Eleven kinds newly checked, **three
  broken**. **Then the hash, the last thing missing**: `Sha256`, pure 32-bit integer arithmetic with its own
  UTF-8 encoder — because `String.getBytes(UTF_8)` is exactly the kind of unverified emulation this note is about
  — pinned to the **published** FIPS 180-4 vectors *and* cross-examined against `MessageDigest`, since the
  vectors alone would pass an implementation correct for four inputs and a differential alone would pass two
  implementations wrong in the same way. One bit flipped in one round constant fails four of seven tests.
  `ProjectDigest` joined the browser closure with it and the gate gained a third stage:
  **`state-digest parity: 32/32 fixtures digest to the Java value`** — so §4's obligation is met and the browser
  tier can verify itself. Cost measured at ~2x the JDK's intrinsic, inside budget, and not what makes it
  affordable: *where* the digest is taken is. **Finally the cross-order corpus**, built the opposite way round
  from the merge fixtures — six pairs reaching one model by two insertion orders, asserting digests equal *and*
  raw encodings unequal. **Two of the six are negative controls that must digest differently**, over models that
  differ only in an *indexed* feature's value order, because "digests are equal" is trivially achievable by
  sorting the whole document and **a corpus of only positive cases is passed by a canonicaliser that is wrong**.
  Injecting exactly that one-line sort fails both controls on the JVM and both in the browser, each naming
  rule 3, while every positive case keeps passing — which is the point. The gate now reports all four stages and
  fails once, because the first stage to throw was masking the one that named the defect. **The two entries the
  note said this would unlock are closed**, and the second one was hiding a defect: `ClientRouteParityTest`'s
  browser `stateDigest` gap is gone (the browser computes a digest, calls the route and compares, with
  `unverified` kept distinct from `agreed` because *a check that did not run must not look like a check that
  found nothing wrong*), and cross-examining the browser torture oracle against the shipped canonicaliser found
  it comparing id, attributes, references, multiAttributes and featureMaps — **omitting element `type` and
  `maps`**. Two replicas whose elements had different types were reported as *equal* by the tiers whose whole job
  is to notice a divergence. **That is the dangerous direction**: a convergence oracle with a false alarm wastes
  an afternoon, one that reads a divergence as a convergence passes. **Both tiers were then run** — browser-storage 34/34 and
  multi-process 22/22 in real Chromium against a live server — and the note is careful about what that proves: the widening
  did not break them (a real risk: had one replica omitted the `maps` key where another carried `{}`, every
  convergence check would have failed), but it did **not** show the tiers now catch a `type` or `maps`
  divergence, because their scenarios produced neither — no browser scenario drove the `map` family at all. That
  question turned up one more overstatement: the oracle exported `ALL_FAMILIES` for six families when the engine
  encodes **eleven**, so a "spans all six families" assertion was a breadth claim over 6 of 11 under a name that
  sounded exhaustive. **A constant called `ALL_` is a completeness claim, and it should be one or be called
  something else.** Renaming was the cheap half; **the other five families were then actually driven** —
  `map`, `moveAttr`, `moveRef`, `moveFeatureMap` and `composite` now appear in the browser-storage tier's convergence, cross-tab and
  branch checks and in the multi-process tier's per-process edits on both trunk and a branch, **browser-storage 40/40, multi-process 22/22** — which makes
  `maps` a facet these runs could genuinely report a divergence in, and leaves `type` inert for a structural
  reason worth stating rather than papering over: no operation family changes an element's type, so converged
  replicas cannot differ in it. Two construction details carry the widening: every indexed feature holds two
  values, because *a move over a one-entry feature is a no-op that still reports as driven*, and every actor
  edits a disjoint feature, or the assertion tests merge policy instead of families. the engine-soak tier's identical
  `OP_FAMILIES` claim was renamed to `GENERATED_FAMILIES` and then **its generator widened too** (19/19 base,
  59/59 soak) — the rename first on purpose, so the missing half stayed visible while it was missing. Widening
  engine-soak needed a change to the seed *model* rather than to the probabilities, and the soak then overturned a
  measurement the base run had settled: see the torture-tiers note for both, and for the keyed-map scrub that
  looked like unfalsifiable code over 19 scenarios and was named by three of the next forty.
- **[history-and-diffing.md](history-and-diffing.md)** — *History and diffing.* (**built**) The central fact is that **a diff
  here is not computed, it is read**: the store holds operations rather than successive snapshots, so the
  difference between two versions already exists and asking what changed is a fetch. Covers what that buys — a
  compare is a read of a span, a move stays a move rather than becoming a delete plus an add, and attribution
  needs no matching heuristic — so the real design work is presentation, not diffing; the one snapshot differ in
  the tree and why it exists (a file edited outside any client, matched by identity rather than position, correct
  but deliberately coarser) as a statement of when that approach is needed and when it is not; why preview
  computes **exactly what apply computes** and simply does not apply, and the two limits stated rather than
  hidden; why an update's two round trips became one, and the care taken to say that a single call *narrows* a
  staleness window rather than closing it; the version-graph geometry kept as a pure reduction outside the paint
  callbacks, so every row draws independently and the layout is testable without a display; why the inspector
  shows both a semantic rendering and the raw wire bytes; and why a history export carries its own metamodel.
- **[history-audit-projection.md](history-audit-projection.md)** — (**not built**) a history/audit read-model projection (a
  first CQRS query side).

## Real-time & presence

- **[realtime-collaboration.md](realtime-collaboration.md)** — *What is live, and what is not.* (**built**) The two notes
  below cover a channel each; this covers how they compose and the boundary they jointly define. **This is not
  live co-editing** — the authoritative path is commit, merge, version, and everything real-time is awareness
  around it; the opt-in convergent-merge policy is a *merge* policy at reconcile time, not a live transport.
  Covers the rule the version-event and presence channels obey — **push pointers, never payloads** — and its best illustration, where
  character-level cursors were added by encoding the caret into the opaque pointer the server never interprets, so
  no wire, hub or relay changed; why auto-update never merges silently and never lands mid-edit, and why a burst
  of peer commits collapses to one catch-up rather than queueing; how a client *feature-probes* presence, where a
  READ denial is good news and every other failure means show nothing, since a stale "nobody else is here" is a
  claim and an empty presence bar is not; why a channel a browser cannot add a header to gets a short-lived stream
  ticket instead of the durable session id; the speculative overlay that **spent several releases built with no
  live source** and now has one, as a third channel that is the single legitimate exception to that rule — the
  content *is* the payload, so the exception is a separate endpoint behind a separate flag, node-local always, and
  the first channel here for which losing a frame is not free; what that overlay actually *shows* in a tree editor,
  and the premise about needing a different editor that nearly left the best part of it unbuilt; and why the other
  two are safe to lose because pull stays authoritative.
- **[realtime-pubsub-notifications.md](realtime-pubsub-notifications.md)** — (**partly built**) real-time pub/sub for
  version-event delivery (the fan-out behind auto-update).
- **[read-only-model-followers.md](read-only-model-followers.md)** — (**built**) serving high-volume, near-realtime reads of a
  model without the CQRS projection: check out once and tail the deltas. The cost model, the per-node follower
  ceilings (a thread *and* a shedder permit per open event stream), the lock-vs-snapshot choice for serving reads,
  and why pull staying authoritative is what makes a dropped stream a non-event. Ends with the caching decision,
  which branches on one question about your metamodel: with a feature map, keeping a typed EMF view in step costs
  ~93 µs per operation and the option set earns its keep; without one, 0.4–0.7 µs, and a single live projection is
  the whole answer. Runnable companion: `ModelFollower` / `ReadOnlyFollowerTour` in `vellum-sdk-emf-sample`, with
  the supported class `EmfFollower` in `repository-clientkit-emf` for applications that read EMF objects, and
  `TypicalModelCostBenchmark` and `BufferedProjectionCeilingBenchmark -Dshape=` behind that split.
- **[projection-cache-reference-implementations.md](projection-cache-reference-implementations.md)** — (**built** — phases 1–6) How those caching patterns became code an adopter depends on rather than reimplements: one seam,
  `ProjectionCache<T>` in `clientkit.projection`, with a conformance contract in the testkit and the
  rebuild-and-compare oracle (`RebuildingProjectionCache`) it checks against — the deliverable that matters,
  because the stateful options can diverge from the replica silently. The note recommended two implementations
  rather than seven; **all seven exist** — A as `GuardedReplica` (the lock discipline that had to leave the
  `ModelFollower` sample first, and that sample is now one of its callers), the rest as kit classes with EMF
  forms in `repository-clientkit-emf`, and E as a base class plus twenty lines of the adopter's own. Also how the
  reason for not building D+F was wrong three times before anyone checked it against the page, and the swap
  hazard that turned out to be the real difficulty; and three audits — cards against code, the options against
  each other (which found a missing single-flight in shipped option C), and the note against the code.
- **[presence-websocket-channel.md](presence-websocket-channel.md)** — (**built**) the server-side WebSocket channel for
  presence: the READ-gated endpoint, the hub/relay, and the per-element/character location frames behind the
  "also here" co-editing decoration.

## Modeling & project structure

- **[reserved-structure-metamodel.md](reserved-structure-metamodel.md)** — (**built**) naming & hierarchy for models within
  a project (the reserved directory-like structure over the neutral graph).
  · [rendered one-page version](rendered/reserved-structure-metamodel.html) · [live ↗](https://claude.ai/code/artifact/67819873-a151-4531-9d52-d6c2b611ee83)
- **[several-models-in-a-live-workspace.md](several-models-in-a-live-workspace.md)** — *Several models in a live
  workspace.* (**partly built**) What an application needs to open a project with folders through `EmfWorkspace`: one live resource
  for each model, several metamodels in one project, and classes of one name in two of them. Built so far: two users can
  each start a project's tree, names that clash after a merge can be settled, and a project opens with a live resource and
  undo for each model, of one metamodel or several, though not yet in the browser.
- **[partition-scoped-reads.md](partition-scoped-reads.md)** — (**partly built**) §14.4 against the build: written as the ask when no
  read reached a partition, it now records all four steps as built — addressable membership (FORMAT_5), a server
  read that answers one partition, a transport verb and client API, and proxies in the EMF mapper — and the
  publish path. Includes the consumer's measurement that asks for it, the
  skew and index-cost measurements it said step 1 was waiting on, the decision rule that settles the whole
  feature from one number (a dominant partition of share `s` caps the saving at `1/s²`), and the consumer's
  answers to it — 0.029% and 11,090 effective partitions, which overturns this note's own worst row, and a
  fan-out of 3 everywhere but the model root, whose partition points at all 21,828 of the others.
- **[addressable-partition-membership.md](addressable-partition-membership.md)** — (**built**) the design for step 1 of that
  note: a fifth `int[]` in the snapshot index holding each element's partition-root slot, FORMAT_5, and the two
  ways it would go silently wrong (a stale declaration, and ADR 0017's copy-forward reusing bytes for an element
  whose partition moved because an edge elsewhere did).

## Keeping these notes honest

- **[design-note-audit-ledger.md](design-note-audit-ledger.md)** — (**reference**) which notes have been read against the code,
  what each audit found, and what is still unaudited. Nothing compiles a design note, so drift is silent; this
  is the record that makes auditing a schedule rather than a suspicion.

- **[proving-a-test-earns-its-place.md](proving-a-test-earns-its-place.md)** — (**reference**) the method behind the two documents
  below: falsification as the primary instrument, the vacuity failure mode it does not catch, the metrics that
  make a green legible (two-way tallies, reconciled totals, distributions, clocks and exit codes), and the
  structural properties that make a suite hard to fool. Written for developers adding or reviewing a test here.

- **[the-falsification-manifest.md](the-falsification-manifest.md)** — (**built**) the *machinery* under the practice above:
  a tab-separated file of proven injections, one row per falsification, that a tool can replay so "we watched
  this fail" survives the afternoon it was true. Covers what a row is and why the last column — the date the
  replay last passed — is the point of the file; why a replay reports three outcomes rather than two, since a
  test that fails for an unrelated reason looks exactly like a test that caught the defect; why a row stores an
  anchor rather than a diff (both go stale, but an anchor's decay is cheap to detect, so the build can ask on
  every commit without compiling anything); what a row costs — about fifteen seconds of every full replay,
  forever — and the test for whether it earns them; and the skip rule, the one place in the apparatus where
  being wrong produces silence rather than a failure, which is why it is checked directly rather than trusted.

- **[testing-the-apparatus.md](testing-the-apparatus.md)** — (**partly built**) the same question one layer out: the falsification
  harness, the scans that pick what to probe, the doc guards, the freshness gates and the CI commands that invoke
  them are untested code whose output is a verdict about correctness. Records the classes of wrong verdict this
  repository's apparatus actually produced — the experiment that did not run, the detector that consumed its own
  reports, the gate whose invocation could not work — and what formalizing the response would take. §2.18 is the
  one section to read if only one: the seventeen shapes before it are **positions in one chain** — the tree read,
  the environment available, the subject aimed at, whether the instrument ran, the moment of the reading, whether
  the instrument moved its own subject, and whether its criterion asks the question intended — of which a `PASS`
  reports none. Five are populated by instances from one fortnight; the last two were found in the note's own
  earlier table while that table was being written, which is the section's most useful result about itself.

- **[finding-retention-defects.md](finding-retention-defects.md)** — (**partly built**) a third failure class, from the
  out-of-memory failure that a 44,400-file import produced: a check that *could* fail, did its job, and whose
  **subject did not contain the property**. The suite exercised the leaking path on every commit of every run
  and never failed, because a token store that retains whole projects satisfies "which version did this token
  produce" perfectly. Records why each of four plausible explanations is or is not the reason — it was not a
  coverage gap — and that a retained-heap instrument *existed* but measured the `PersistenceProvider` while the
  leak sat on `RepositoryService`. Then seven options for catching the next one, what each costs, and which
  one would have worked without anyone anticipating the mechanism. Includes a criticism of the fix that shipped
  with it (a hand-written forbidden set, the decay mode this repo has documented three times) and a live
  recurrence found while writing: a dialect tier reporting PASS with all five tests skipped.

- **[the-testing-vocabulary.md](the-testing-vocabulary.md)** — (**reference**) the names this apparatus coined, and the failure
  each one was coined for. *Seam, probe, canary, anchor, oracle, harness, fixture, corpus floor, anti-vacuity,
  positive witness, facet control, falsification, the skip rule, contract and TCK, double, twin, drift guard,
  freshness guard, substrate ladder, shrink, scrub, closure, cross-order, span, soak, tier, actor, fault axes,
  sweep, ledger* — each with the file it lives in and, where there is one, the green-and-wrong result that made
  it need a name: the suite that passed *because* the members were missing from it, the gate that reported
  31/31 ✓ with two value kinds gone, the absence check satisfied by the void. Also disambiguates the four words
  that mean different things here (*gate*, *guard*, *floor*, *refusal* — the last exits in under a second and is
  not a red), the three that mean two things (*sweep*, *closure*, *golden*), and the two a newcomer reaches for
  that this tree does not use (*unasserted workload*, *closure guard*). Vocabulary, not coverage: it points at
  the three notes below rather than restating them.

- **[ci.md](ci.md)** — (**reference**) *Why the CI workflows are shaped as they are.* The reasoning that used to
  live in comments inside `.github/workflows/*.yml`, word for word, one section per comment block, each named by the
  `# Why:` pointer left in the workflow. The workflows say what CI runs; this says why.
- **[verification-map.md](verification-map.md)** — (**reference**) the complete verification surface in one table: what CI runs on
  every PR, what is gated behind a system property, an environment variable or a Maven profile (with the exact
  invocation for each), and what substantial tiers — the RCP workbench suite, every live-server browser exercise,
  the merge-parity gates — run only when a person chooses to run them. Written because "the build is green" and
  "the system is verified" were easy to confuse, and nothing in the tree distinguished them.

- **[tour-scene-browser-matrix.md](tour-scene-browser-matrix.md)** — (**reference**) the same question asked by *scenario* rather
  than by API: one row per Java tour scene, and whether a browser user can do that thing. Every other coverage
  view here is organised by surface (which verb, which seam, which tier), and a scene can be undoable in a browser
  with every verb it needs present. The scene axis is guarded against the tours; the status column is a judgement.

## Package structure (decompositions)

- **[server-package-structure.md](server-package-structure.md)** — (**built**) how the `server` package was decomposed
  from a 72-file catch-all into a six-file service facade over eight cohesive sub-packages
  (`quota`, `persistence`, `commit`, `codec`, `lock`, `snapshot`, `resolver`, `tag`), the rule for what stays
  at the top level, and how the two-way persistence coupling is kept as explicit back-imports.
- **[transport-package-structure.md](transport-package-structure.md)** — (**built**) the sibling decomposition: how
  `transport` was split by protocol binding into a nine-file shared wire core over `http`, `jetty`, and
  `hessian` (each sub-split by role where a module cut runs through it), the `top ← http ← jetty ← hessian`
  dependency DAG, the `ServerExchange` provider seam including its optional `detach()`, and why the Hessian
  white-box tests moved with the code rather than widening its internals to public. Also the module's
  reachability ledger — which of its classes a launched node actually runs — and what happened when writing that
  down turned an invisible gap into one somebody could read: the hybrid streaming dialect was adopted, and two
  of the claims in this note had to be deleted because they had stopped being true.
- **[low-bandwidth-transport.md](low-bandwidth-transport.md)** — (**built**) what a slow, high-latency link actually
  charges, measured on real payloads rather than argued: round trips (already pinned as protocol invariants),
  connection reuse (already HTTP/2 with the Hessian port sharing the pool), and bytes, which nothing addressed.
  A 200-operation change package is 29,668 bytes of JSON and 1,177 gzipped, so gzipped JSON beats *uncompressed*
  Hessian six times over and compression dominates the transport choice. Records the gzip implementation on the
  JSON port, why the event stream is excluded for flushing rather than chunking, and why the request-size
  ceiling had to move underneath the decompressor before any of it was safe.
- **[admin-package-structure.md](admin-package-structure.md)** — (**built**) the third decomposition: how `admin` was
  split from a 39-file catch-all into a three-file control surface over six operator subsystems (`audit`,
  `retention`, `job`, `health`, `event`, `tenant`), why `audit` was extracted first as the dependency hub, and
  the three package-private test seams whose white-box tests moved with the code.

## Operations & readiness

- **[what-access-control-protects.md](what-access-control-protects.md)** — *What access control protects — and what
  it cannot.* (**built**) The design half of [authentication-and-access-control.md](../authentication-and-access-control.md),
  which covers the providers, recipes and postures. Here: why the vocabulary is deliberately three cumulative
  levels with no negative grants or per-verb exceptions, since an unreadable permission system is one nobody can
  audit; and the consequence an offline-first platform cannot avoid — **enforcement granularity is not transport
  granularity**, so a `READ` grant permits a checkout and a checkout hands over the whole project, permanently.
  Revocation stops the next checkout, not a copy already made; if a subset must not reach someone's laptop it
  belongs in a different project, because the unit of authorization is also the unit of distribution. Also the two
  grant invariants (the sharer owns what they share; a project always keeps one admin) and the transport rule the
  second taught — **name the type, do not map a category**, after a blanket status mapping made datastore failures
  reach clients as stale-base rejections; the three correct enforcement patterns in the secured facade and the
  fourth case nothing distinguishes them from; why model-level permissions are proposed rather than built, and the
  shape worth copying — **widen the subject, not the vocabulary**; and why the operator tier is kept separate.
- **[the-operator-surface.md](the-operator-surface.md)** — *The operator surface.* (**built**)
  [Admin control](../admin-control.md) documents the commands, the CLI and the routes; this is the shape
  underneath, and the failure mode an operator control is uniquely exposed to — **nobody exercises it until the
  day it matters**. Covers one API with thin bindings, so a command means the same thing however it is invoked;
  the three invariants every call holds, and why the audit record is what makes the tier trustworthy rather than
  merely gated; why an unwired subsystem is **refused rather than ignored**, since an operator told "drained" by
  a server with no health wired has been handed a falsehood at the moment they can least check it; and the defect
  itself — a control written, unit-tested, checklist-ticked and never wired, where **the passing test and the
  unreachable component are the same observation**, with a real case of a check documented as called and called
  by nothing. The reachability guard's three exclusions are the interesting part, each forced by a false pass: a
  comment is not a reference, nor an import, nor a string literal that happens to match a class name. Ends with
  the two things a split composition root would silently lose — an admin surface reconciling a *copy* of the
  quotas the commit path enforces, and a drain that gates nothing.
- **[client-diagnostics-and-metrics.md](client-diagnostics-and-metrics.md)** — *Client diagnostics and
  metrics* (**built** — §6 steps 1–5; automatic upload deferred, with conditions). What a Vellum client can tell an application, a
  developer and a support engineer when something goes wrong — and the two facts that decide the shape:
  `repository-client` and `repository-clientkit` contain **no logging and no counters at all**, and the
  diagnostics that do exist (`clientkit/diag`'s Sync Trace and export bundle, built for the Workbench's
  Developer perspective) record **only what the application remembered to wrap**, which is the wrong trade for
  first-failure capture because the failures needing support are the ones nobody expected. Separates the three
  audiences and the three artefacts they actually want, scores metrics and capture options against IBM's FFDC as
  the reference design, and records the considerations that decide it: that Vellum **retries by design**, so
  capture belongs at the throw and persistence at the escape, with the retry count in the record; that data
  protection binds harder than disk, since the audit record already stores a canonical form's length and digest
  and never the form; that a capture which throws destroys the failure it was capturing; and that *nobody was
  looking* must stay distinguishable from *nothing went wrong*.
- **[client-progress-and-cancellation.md](client-progress-and-cancellation.md)** — *Client progress and
  cancellation* (**built** — §6 all five steps; §6a–§6e written after each one). What a user sees while a long
  client action runs, and what they can do about it. Opens with the fact that reframes the question: the
  Workbench's Commit, Update and Sync handlers called through **on the UI thread**, so a slow sync did not draw
  a bad progress bar — it froze the workbench, and a monitor threaded into a call that still blocks the event
  loop would repaint nothing. The work had to move first, and **half of it could not**: applying an update
  mutates the model, which the single-writer contract serializes with editing on that same loop — so §6d splits
  `update` into a fetch and an apply, and only the fetch leaves. Maps where a real denominator exists and then
  **withdraws `commit`'s**: *a known count is not a denominator*, because the question is not whether the total
  is known but whether anything happens between 0 and it. Cancellation is the asymmetric half and is built as
  §4's (1)+(2): stopping is free at two **declared safe points** — a closed enum, guarded from both ends by a
  source scan — offered nowhere else, and it *throws*, so abandoning a blob upload cannot be followed by a
  commit referencing bytes the server does not have. Reusing the retry loop's existing early return would have
  been one line and would have reported a deliberate stop as a sync that did not converge. Binding the second
  safe point in the CLI (§6f) found that **no frontend had a retry loop at all** — a reached safe point inside
  an unreached loop, which passes every guard here — so `sync --wait` exists now, and the interrupt flag is the
  press, claimed by a frontend rather than read everywhere: the same flag means *shutting down* to the SDK's
  own workers. The browser (§6g) takes the design and **refuses the type**: an `AbortSignal`, because the
  platform has one and it composes, with the safe point's words carried on the error and checked character for
  character against the Java enum — §5's rule about a second vocabulary, applied to types.
- **[admin-operator-ui.md](admin-operator-ui.md)** — (**partly built**) the operator UI over the admin control surface (see also
  [`../admin-control.md`](../admin-control.md)).
- **[configuration.md](configuration.md)** — *Configuration.* (**built**) [The reference](../config-reference.md) lists the
  keys; this is the machinery around them, and **the two ways a setting can exist without working** — both of
  which this repository shipped and then caught. The key table is *generated* from a schema and pinned by
  containment, so a key added and never documented fails the build (which is exactly what happened when browser
  and presence keys were added and the reference was never regenerated); line endings are normalised first,
  because a newline convention is not content. Covers layered precedence, typed fail-fast accessors that name the
  offending key, and why boot validation reports **every** error at once rather than teaching an operator to fix
  one thing per restart; why secrets are a different kind of thing rather than a flagged key; the boot-only versus
  mutable split and why "is this currently overridden?" is the column that matters during an incident; the six
  settings that were **constants wearing the shape of settings** — a builder and no key — and the rule that
  closing them produced: *test the setting's effect, never that the launcher called a builder*, because the drain
  lives on two classes and wiring the visible one yields a knob that reads as configured and severs every request
  anyway; and the drift pin that located its document by a fixed relative path and **skipped** when it could not
  find it, so a moved file turned the guard off silently — **a pin that cannot find what it pins is not a passing
  pin**.
- **[quotas-and-tenancy.md](quotas-and-tenancy.md)** — *Quotas and tenancy.* (**built**) Three mechanisms refuse work and get
  confused for one another because all three produce a rejection: the rate limiter counts requests, the load
  shedder reads node state, and **only a quota weighs what a commit contains** — so one commit carrying a thousand
  edits is one request and a thousand units of budget. Lays out the seven scopes and what each keys on, including
  the two pairs whose names suggest one axis: operation type keys by the *verb*, metamodel type by the *noun*;
  branch is the finest scope, keyed on the pair. Covers why enforcement is a two-phase reservation rather than a
  pre-check — a failed commit charges nothing, and two concurrent commits cannot both slip a check-then-use race —
  and the cost of that choice: **the protocol that makes a budget race-safe is what makes it crash-leaky**, so a
  node dying between reserve and confirm permanently shrinks a durable budget, and the reclaim path is recorded
  beside the reservation rather than discovered later. Also why the window scope is not a rate limiter in
  disguise, and the detail that each reservation is tied to the window it was taken in; why refusals are typed per
  scope, since the remedy differs and a status code cannot carry it; and why **the tenant is two different
  things** — a quota subject and a lifecycle object — meeting at the one point where suspension must be enforced
  rather than merely recorded.
- **[server-topologies.md](server-topologies.md)** — *Server topologies.* (**reference**) The step between
  [deployment.md](../deployment.md) (the artifacts) and [sizing and tuning](deployment-sizing-and-tuning.md) (the
  dials): **what shapes a deployment can take, and what each gives up.** Four shapes — in-process, local server,
  single node, fleet — which are not a ladder from worse to better; what an in-process service lacks is precisely
  anything about a *second process*. Why the one-line local server is honest about being non-durable and still
  hands back a real HTTP client, so a test written against it goes through the wire rather than around it; why the
  HTTP provider choice decides a **feature** rather than a performance tier, since presence is Jetty-only and a
  JDK deployment is one *without* presence; why the classpath-resolving default does real work in both directions,
  letting a lean embed boot rather than fail; the specific list of seams a fleet must convert from node-local to
  shared, and why that uniformity is what later let one check ask every seam whether it survives a restart; and
  the sizing mistake the shape invites — **adding nodes buys availability, not commit capacity**, because all
  nodes serialise on the same per-project row.
- **[production-readiness.md](production-readiness.md)** — (**built**) production-readiness assessment, with the tracked
  backlog in **[production-readiness-checklist.md](production-readiness-checklist.md)**.
- **[deployment-sizing-and-tuning.md](deployment-sizing-and-tuning.md)** — *Sizing and tuning a deployment.* (**reference**) The
  operator-facing rules the benchmark suite produced: size the connection pool strictly above the concurrent
  writer count (demand tracks writers and nothing else — not pool size, fleet width, model size, package size or
  network distance); monitor peak-in-use rather than pool errors, because there is a band with zero errors and
  throughput down orders of magnitude; `WRITE_DELAY=0` on any file-backed H2, which is correctness and not
  tuning; what durability, a socket and the engine each cost; why nodes buy availability rather than commit
  capacity; and batching operations per commit as the one large throughput lever. Holds rules, not numbers — the
  measurements stay in the benchmarks it cites, and
  [`SizingGuideTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/docs/SizingGuideTest.java)
  fails the build when the few values it does quote stop matching their source.
- **[errors-across-the-worker.md](errors-across-the-worker.md)** — *Errors across the worker boundary.* (**built**) Every
  workspace verb in the browser runs in a Web Worker, and `postMessage` structured-clones its payload, so an
  error used to arrive on the main thread as a bare `Error`: every `instanceof` false, every field the class
  carried gone. Covers why nothing caught it — the locked-path tests drive the host in-process, where the object
  never crosses anything, while the facade an application holds is on the far side — the reassurance in
  `WorkspaceBusyError`'s own documentation that was really an admission, what the wire form carries now
  (including the correlation id, which is what lets a browser error report be joined to a server trace), and why
  the mapping is a registry table rather than a chain of checks.
- **[sync-and-rebase.md](sync-and-rebase.md)** — *Sync, and the rebase loop.* (**built**) Pushing to a server someone else is
  writing to is one loop with four decisions; the waiting is in the note below and the disagreement is in the
  conflict inbox, so this covers the two where a reasonable implementation is wrong in ways nothing reports.
  What a rebase actually does — rewind, apply incoming, re-apply kept, with rejected operations dropping
  *transitively*; why a third phase exists because **a delete is authoritative across elements**, and why the
  rebased package must be server-valid or the client and the server disagree about what a valid package is. Then
  the two traps: **commit first**, because the durable token deduplicates an already-committed change *before* an
  update could double-apply it — a failure that is invisible for idempotent operations and corrupts a bag add,
  so update-then-commit recovery works in testing and not in production. And **not every refusal wants an
  update**: a lock means the head has not moved, so updating is a round trip that cannot change the answer and
  looks like progress in a log; *already exists* and *last admin* are answers rather than contention, and
  retrying them turns a clear failure into a timeout. Ends with the three policies and their three different
  owners, and why *rejected* and *invalid* must stay distinct — one is "try again", the other is "this will never
  work".
- **[sync-retry-backoff.md](sync-retry-backoff.md)** — *How a Vellum client waits.* (**built**) `SyncRetry`, the waiting
  policy for a refused sync, and why it belongs in the SDK rather than in every adopter's retry loop: all three
  of its decisions were made badly in the benchmark suite first, and the wrong answers read as findings about
  the system rather than about the harness. Holds the measurements — a no-wait loop reporting 98 of 100 clients
  starved after burning 200 attempts in 220 ms, an attempt cap losing ten edits silently on a slower datastore,
  a deadline set below honest waiting reporting a system limit that was its own — plus why a holder's remaining
  lease is a ceiling and never a delay, what the give-up report's two numbers distinguish, and how to pick a
  deadline for an interactive save against a background agent.
- **[browser-locked-sync.md](browser-locked-sync.md)** — *Locked sync in the browser.* (**built**) `WorkspaceHost.syncLocked`
  and the gap it closes: the facade's ordinary `sync` runs update and commit as two separate worker RPC calls, so
  a peer can land a commit between them and the pair is not atomic even locally. Covers when to reach for it
  rather than `commitWithRebase` (which stays the default, because committing first is what makes crash recovery
  exactly-once), the three differently-scoped locks the browser tier holds and which of them a server can see,
  the worker-boundary fix that makes `instanceof` work on an error thrown in the worker, and the backoff the
  optimistic loop grew. Written for the application developer and the operator behind them.
- **[the-workbench-sync-lock.md](the-workbench-sync-lock.md)** — *The workbench's Sync holds a lock on the
  display thread.* (**built**) The one remaining entry on `display-thread-transport-calls.txt` that a fix could remove, taken
  as far as it goes without taking the decision: why running it on a worker races editing and why hopping the
  apply back is ruled out by an invariant the kit already enforces, how the browser tier settled the same
  trade-off in the opposite direction and for a crash-recovery reason rather than a latency one, why the
  composed optimistic loop already existed as `WorkspaceProject#push` but was bound to a stack the workbench was
  not on, and the in-tree benchmark that runs both modes side by side. **Decided and implemented** — §9 records
  what was built, including the one thing the options did not anticipate. Carries its own correction too: the
  first version claimed the composition did not exist in Java, and it did.
- **[lease-renewal.md](lease-renewal.md)** — *Lease renewal on the sync lock.* (**built**) Why a lock a live client is still
  using can expire underneath it, and what both clients now do about it. Covers the argument for a heartbeat
  rather than one extension at the end (by the end the lease is gone, and a lapsed lease is deliberately not
  renewable), the three conditions the server requires before it will extend a tenure, why the token id is
  preserved so a caller's release still works, the two metrics whose rise together is the signal, and the pairing
  between `vellum.sync.lock-lease` and the clients' renewal interval that an operator can break by shortening
  one alone. Written for both the developer integrating a client and the team running the server.

## The Vellum Workbench (Eclipse RCP)

The reference Tier A frontend. This family has its own sub-index:

- **[vellum-rcp-index.md](vellum-rcp-index.md)** — (**reference**) the specification index: the master
  [vellum-rcp-application.md](vellum-rcp-application.md) plus one drill-down per milestone (M0–M11 — scaffolding,
  EMF onboarding, local server + ACL, share/checkout, commit/update, merge wizard, history browser, file
  attachments, developer perspective, packaging & tests), and the standalone notes
  ([model-repositories-vs-emfstore comparison](vellum-rcp-model-repositories-vs-emfstore.md), the
  [tree-based history browser](vellum-rcp-history-browser-tree.md), the
  [startup font pre-warm](vellum-rcp-startup-font-prewarm.md)).
- **[vellum-aware-generated-editor.md](vellum-aware-generated-editor.md)** — (**partly built** · phases 0–6 done, 7 filed as EMF #120) what a metamodel's
  generated EMF editor must change to edit a Vellum model, why four of those changes cannot be made from outside, and
  the JET templates (EMF codegen 2.43) that generate them behind a genmodel switch: EMF's own editor byte for byte
  with it off. Headless they run only precompiled, since EMF never compiles a genmodel's templates outside Eclipse,
  through a codegen-plugin parameter added in Cambium, now in ModelForge; the Extended Library sample is now generated by them, and
  [a guide](../vellum-generated-editor-guide.md) takes a metamodel owner through the same steps. The hooks that
  would let EMF retire the template copies are a checked proposal, filed as EMF #120.

## Specifications & references

- **[vellum-offline-client.md](vellum-offline-client.md)** — *Specification: Vellum Offline Client.* (**built**) The
  offline-first client architecture (ADR 0006) the SDK notes build on.
- **[the-pending-log.md](the-pending-log.md)** — *The pending log.* (**built**) The durability seam under that
  specification: an offline client holds a base snapshot and a log of uncommitted operations, and keeping them
  apart is why a corrupt base is repairable without losing uncommitted work. Covers the contract, which is
  narrower than "it persists" — `append` is durable before it returns, and `readAll` must **drop a torn trailing
  record rather than half-apply it**, which is right because the operation was never acknowledged; why
  length-prefixed framing is the whole mechanism that makes "torn" detectable, and why the browser port matches it
  byte for byte; why the log and its header are one seam, and what the durable **commit token** in that header
  buys — exactly-once recovery when a commit was acknowledged and the acknowledgement never arrived; the two fsync
  policies and the distinction a single word hides, since *durable across a process restart* and *durable across a
  power loss* are different claims; and the fact most worth carrying elsewhere — **the synchronous contract
  chooses the browser's storage**, since IndexedDB is async-only and cannot honour it, which is why the log is on
  OPFS, why the engine runs in a Worker, and why a refused second sync handle doubles as the single-writer check.
- **[../Vellum-Specification.md](../Vellum-Specification.md)** — (**built**) the master specification these notes
  sit beside.
- **[../adr/](../adr/)** — the architecture decision records the notes are the companion detail to.

## Testing

- **[emfstore-test-harvest.md](emfstore-test-harvest.md)** — (**built**) harvesting EMFStore's client test coverage.
- **[benchmark-harness-failure-shapes.md](benchmark-harness-failure-shapes.md)** — *How a benchmark lies.* (**reference**) The
  companion to [testing-the-apparatus.md](testing-the-apparatus.md), which catalogues the ways a test can be
  green and wrong; this does the same for a measurement that is reproducible, internally consistent, and
  describing the harness rather than the system. Eight shapes, each with the case that produced it and the wrong
  conclusion it was reported as: an arm retried harder than the other, a workload too small to measure, a harness
  budget read as a system limit, rows drawn from different configurations, one counter for two events, a label
  contradicting its own number, a substrate too fast to show the defect, and an assertion that does not check the
  thing the table shows. Of every wrong conclusion the performance suite produced, all were the harness and none
  was a defect in Vellum.
- **[the-performance-harness.md](the-performance-harness.md)** — *The performance harness.* (**built**) The companion the two
  notes above did not cover: not the rules the benchmarks produced, nor the ways they lied, but **the suite
  itself**. The twenty-four classes and what each area measures; the three gates (`-Dvellum.bench=true` at ~6m30s,
  `-Dvellum.pg.url` for a real PostgreSQL, and one benchmark deliberately behind neither) plus the
  `-Dvellum.bench.large` dataset opt-in that announces when it skipped; why there is no benchmark framework, only
  a shared fixture with a synthetic-for-curves / real-for-costs split and three injectors; the assertion rule
  (**where a benchmark has a mechanism-specific counter, the counter is the assertion** — a dead cache once passed
  a timing assertion at 1.3× faster) and its sharper form, assert the headline quantity; the reporting contract
  that makes a trend distinguishable from noise in the output rather than only to whoever ran it twice; the
  substrate ladder up to a real database, which withdrew a published conclusion; and what the harness does **not**
  do — nothing is written anywhere, so there is no regression detection, the gate never runs in CI, and the suite's
  own index diagram has drifted five classes without anything noticing.
- **[offline-torture-test-harness.md](offline-torture-test-harness.md)** — *An offline multi-user torture / stress
  test harness* (**built**). A configurable, seed-deterministic harness that stresses the offline client and server across
  eight axes (op-type variety, interleaving, offline↔online, divergence depth, merge policy, access patterns,
  crash/recovery, scale). **All four substrate tiers are realized** and run the *same* actors and scenario behind a
  one-interface `Backend` seam: **A** — in-process direct SDK (the default engine); **B** — EMF-driven, edits through a
  live `NotificationChangeRecorder`; **C** — HTTP/Jetty loopback, exercising the wire codecs and sessions; **D** — a
  JDBC fleet of separate nodes over one shared datastore, coordinating cross-node commits only through the database.
  Both the deterministic logical scheduler and the real-thread barrier runner drive them, with replay/shrink on
  failure. The **eight-layer `ConvergenceOracle`** runs on every tier — convergence, referential integrity, reference
  uniqueness, serial-replay, reverse-cancellation, plus the extra layers now folded in (INV-1 history shape, the
  per-op algebra axiom `(o⁻¹)⁻¹ = o`, and detector self-agreement). Building it surfaced and fixed five latent
  correctness bugs (delete-vs-reference integrity, value-vs-index fidelity, merge-commit invertibility, reference
  uniqueness, and a torn in-process read) — each at its source, with no OT and no CRDT.
  · [rendered one-page version](rendered/offline-torture-test-harness.html) · [live ↗](https://claude.ai/code/artifact/9f9b6f47-06c4-4bb4-8818-a0dd98327573)
- **[the-torture-harness.md](the-torture-harness.md)** — (**built**) *Using* the harness above, as opposed to the design note's
  record of how it was chosen: what a run consists of (a `ScenarioSpec` and a seed — and **a run is a pure function
  of that seed**, which is what makes a failure something you can hand to someone else); why there are two runners
  that cannot find the same bugs, since the deterministic scheduler runs one step at a time and therefore *cannot*
  produce a lost-update interleaving while the barrier runner can but may not replay; the eight oracle layers read
  as a stack rather than a list, because convergence alone says the clients agree and serial replay is what says
  they agree on the right thing; the `Backend` seam over four substrates plus the EMF driver, which is a
  differential axis rather than a substrate; the four fault kinds and why they are not four settings of one knob —
  including the lost answer, the one no other axis produces and the one a retry is the fix for; the two refusals
  that keep the faults honest (a fault a substrate cannot inject is a no-op that the tally reports, and a new axis
  at probability zero draws nothing so old seeds still replay); and how to get from a soak failure to something
  debuggable — take the seed, shrink at a fixed seed, read *which* layer fired, check the tally.
- **[the-merge-parity-gates.md](the-merge-parity-gates.md)** — (**built**) the gates that answer the one question nothing else
  in the tree can: *is the engine users run in a browser the engine the reactor proved correct?* A transpile-level
  divergence is invisible to every Java test, which never sees the transpiled output, and to every browser unit
  suite, which runs against a fake. Covers why the gate has **two sides** and either alone proves nothing — the
  Java generator fails when the merger drifts from the committed bytes, so the corpus pins the code instead of
  tracking it, and the JS side pins the transpile to the corpus; why the same 19 fixtures are replayed through
  five progressively deeper runtime layers, so *which* one diverged is answerable; the two guards on the corpus
  itself, since every runner prints `N/N` and zero-of-zero reads as a tick; the freshness rule and why it moved to
  the loader every consumer calls (a tier once ran green against a bundle two rebuilds out of date); why this gate
  was quoted as comparing bytes where the torture oracles compare values — a claim §5 now records as false until
  the text stage was added, since every runner compared parsed values — and the brittleness that split will
  produce first, which is live for the first time now that something does compare text; and
  the diagonal nobody covers — no gate runs the corpus through the real TypeScript runtime and the real engine at
  once.
- **[the-browser-torture-tiers.md](the-browser-torture-tiers.md)** — (**built**) the built tiers behind the SPA design note
  below: what each can see that no other can, and what the apparatus still does not do. The fact the whole
  exercise turns on (the SPA's engine **is** the Java engine, transpiled and parity-proven, so the job is
  torturing what wraps it — async stores, the worker boundary, Web Locks, the transport, multi-tab); engine-soak in Node
  as the only *deterministic* tier and therefore the one a browser-storage or multi-process failure gets shrunk back into; browser-storage in real
  Chromium for cross-tab shared-store recovery and a writer-lock identity with no Java analog; multi-process in a browser
  *process* per user, which is what makes presence stageable as a real process death. Also the two mid-commit
  crash scenarios and why one mechanism cannot cover both; semantic-not-byte equality and why the narrow fix beat
  the one-line one; and three anti-vacuity findings that generalise — a suite whose five soundness claims were all
  true and all about two thirds of the operation set; a scenario-count floor that must not read the same flag
  the defect corrupts; and a third instance hiding in the word *six* itself, since the engine encodes **eleven**
  families — all three tiers now drive all of them (browser-storage 42/42 and 55/55 soak, multi-process 22/22, engine-soak 19/19 and 59/59 soak,
  the counts having since grown again for element-keyed map keys), renamed before
  widened so the missing half stayed visible while it was missing. Widening engine-soak is where the two sharpest lessons
  are: it needed a change to the seed **model**, not to the generator's probabilities (a move over a one-entry
  list is a no-op that still reports as driven), and the **soak overturned a measurement the base run had
  settled** — a keyed-map delete scrub that changed no outcome across 19 scenarios, with it or without it, was
  named by three of the next forty. *A measurement over a workload is a claim about that workload.*
- **[spa-offline-torture-test-harness.md](spa-offline-torture-test-harness.md)** — *Torturing the SPA client* (**built** — design note, and the engine-soak tier spine green, at [`vellum-client-web/torture/`](../../vellum-client-web/torture/)). How to
  apply the harness above to the **browser tier** of [ADR 0015](../adr/0015-vellum-in-the-browser-offline-first-spas.md).
  The reframing fact: the SPA's merge engine **is** the Java engine transpiled by J2CL (parity-proven by value on every
  runner, and by text on the first — see [the browser digest](the-browser-digest.md) §6), so
  the goal is not re-deriving merge correctness in the browser but torturing what wraps it — the async **IndexedDB** /
  **OPFS** stores, the **Web Worker** / **Web Locks** boundary, `WorkspaceHost` crash-recovery, and the `fetch`
  transport. Options along the same axes (four browser substrate tiers W0/engine-soak/browser-storage/multi-process, the neutral edit-intent driver, the
  logical scheduler + **multi-tab** contention, the reusable oracle deployed as a **Java-vs-browser differential**, and
  the stricter browser determinism discipline), with a shared-workload recommendation (emit the Java `ScenarioSpec` plan
  as JSON and replay it through the browser substrate) and a engine-soak-first build order.
