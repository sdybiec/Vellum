# Model evolution

*What happens to stored models when the metamodel changes — and what the default strategy quietly gives up.*

[Managing metamodels](managing-metamodels.md) is about a schema that stands still: how it is identified, how it
travels, how a client finds it again. This note is about the other case. Ecore changes across releases — an
attribute is renamed, a class is split, a feature is dropped — and every version already stored was recorded
against the schema that no longer exists.

---

## 1. Three different things are called migration here

They are orthogonal axes, and a single stored blob sits at a point on all three at once. Confusing them is the
first way an evolution plan goes wrong.

| Axis | What moves | Where it lives |
|---|---|---|
| **Database schema** | The SQL tables Vellum's own storage uses | `SchemaMigrator`, `Migration`, `VellumSchema`; [docs/schema-migrations.md](../schema-migrations.md) |
| **Version format** | The byte layout of a stored version or snapshot | `BinaryVersionCodec` FORMAT_1 → FORMAT_2; [version-format-migration.md](version-format-migration.md) |
| **Metamodel** | The Ecore the stored *content* conforms to | `MigrationStrategy`, `MigrationService`; this note |

Only the third is model evolution. The first two are Vellum's own housekeeping and can be done without anyone
who uses the repository ever knowing. The third changes what the user's data *means*, and no amount of careful
engineering hides that from them.

## 2. The version stamp lives in the data

The scheme Vellum inherits is an identity triangle: each metamodel version's root `nsURI` embeds its version
(`http://www.humanfactor.com/Library/2.2.0`), and that nsURI maps 1:1:1 to a content type and to one record in
the lineage. A stored snapshot's serialized bytes carry the content type.

So **detecting the content type is detecting the metamodel version** — it is read off the data rather than
looked up beside it.

That is worth naming as a design choice rather than a detail, because the obvious alternative is a side table
mapping version-id → metamodel-version, and a side table can be wrong. It can be wrong at exactly the moment it
matters most, which is after a migration that updated one of the two and not the other. A stamp carried inside
the bytes it describes cannot drift from them; it can only be absent, which is a different and much louder
failure.

> This is the same naming hazard [managing-metamodels.md](managing-metamodels.md) flags from the other side: the
> word *content type* here means a version-stamped nsURI, not a MIME type, and not the `ContentType` the
> clientkit uses to pick a mapper.

## 3. The seam: the core never learns what a metamodel is

Three layers, each with one job:

- `MigrationStrategy` is `Project → Project`. No EMF, no Ecore, no Cambium — just the repository's own neutral
  model in and out. This is the type the versioning engine sees.
- `CambiumMigrationStrategy` owns `Project ⇄ EMF-stream`: materialize the state as an XMI resource under the
  *source* metamodel, hand over the bytes, read the result back under the *target*.
- `ModelUpgrader` is one method, `stream → stream`. It is where the evolution engine plugs in.

Neither the versioning engine nor the operation algebra depends on EMF. The dependency stops at the binding
module, which is the same boundary the rest of the system draws.

**The strategy must not mutate its input**, and that is asserted, not assumed. The reason is not tidiness: the
whole migration process is meant to be abortable — §13.5's verifier compares two paths and rolls back on a
mismatch — and a strategy that upgraded the head state in place has already destroyed the thing the verifier was
going to compare against. *An operation you may need to abort cannot be allowed to write through its own input.*

## 4. Re-baselining, and the one version that cannot explain itself

The shipped default is snapshot upgrade plus re-baseline. `reBaseline` appends a version carrying an
externally-supplied snapshot and an **empty change package**.

Look at what that means in the log. Every other version's state is derivable from its parent plus its own
operations — that is the whole premise of an operation-versioned repository. The migration version's is not. It
is a state that arrived from outside, with nothing recorded about how.

> **A migration version is the one version in the history that cannot be explained by its own operations.**

The consequences follow directly, and they are the honest price of the default:

- Pre-migration versions are **retained and still resolve**, under the old schema. A version from before the cut
  still has `title`; the head has `name`. Both are true at once, which is correct and surprising.
  The history says which schema each one needs: every version records the metamodel id it was stored under, and
  `VersionSummary.metamodel` reports it, so a client opening a version from before the cut can load it under the
  old metamodel and upgrade it rather than read `title` against a metamodel that has `name`. Before that record
  existed the server kept one metamodel per project, which the migration overwrote, and nothing could tell the
  two eras apart. A migration records the metamodel it migrates *from* on every version that has none, which is
  right for any project migrated once since the record existed; a project migrated before it and again after has
  its oldest era recorded under the middle metamodel, because nothing kept the first.
- Nothing replays *across* the cut. Blame, diff and fine-grained history stop at the hinge. The log is two eras
  joined at a version with no operations in it.
- The cut is per **branch head**, because that is what the signature takes — `migrate(projectId, branchName, …)`.
  You can branch a model; you cannot branch a metamodel, whose lineage is a strict linear chain. A project with
  five branches is therefore five migrations, and in between it holds two metamodel versions at once. A merge
  across that boundary is a merge between eras.

## 5. The default cannot fail, and that is the dangerous part

§13.5 designs full-fidelity history migration, and the interesting thing about it is not the per-operation
rewrite table. It is the verifier: for every retained version *v*, materialize *v* under the old metamodel and
upgrade it, then separately replay the *migrated* operations onto the migrated base, and require the two to
agree. A mismatch aborts before anything is committed.

That property exists because operation migration **can be wrong in a detectable way**. Snapshot upgrade plus
re-baseline has no such property available, because it makes no claim about the history it is replacing.

> **A migration that only writes the new state has no claim to falsify.** It produces a plausible new head from
> a plausible old one, and by construction there is nothing it was supposed to preserve.

This matters most where the evolution is not losslessly expressible at all:

| Evolution | What full-fidelity migration would do | What re-baselining does |
|---|---|---|
| Feature removed | Drop the operations on it, and **warn** | Absorb it silently — the state simply lacks the feature |
| Class split or merge | Demand author-supplied semantics; may be undecidable for an old bare attribute-set | Whatever the upgrader wrote, with no second opinion |
| New required feature | Supply a default, and record that the original intent is unrecoverable | Supply a default |

The middle column is a list of things that get *said out loud*. The right column is the same list, unremarked.
Re-baselining is the right default — it is simple and robust and the fidelity is usually not worth its price —
but it should be chosen knowing that its silence is not evidence of a clean upgrade.

## 6. What is built, what is designed, and what is neither

| | Status |
|---|---|
| `MigrationStrategy`, `MigrationService`, `reBaseline`, `MaintenanceMode`, `AttributeRenameMigration` | **Built**, with tests |
| `CambiumMigrationStrategy`, the `ModelUpgrader` SPI | **Built** — the adapter and the seam |
| A production `ModelUpgrader` | **Not present.** Every test here injects a hand-written rename in its place. An embedder supplies one through the migrations it registers |
| `OperationMigrator`, the commute verifier, partial fidelity (§13.5) | **Designed, not built** — and the specification says so itself, in the section |
| Maintenance mode that stops commits; a dry run; every branch of every project; a backup first; all of it over HTTP | **Built** (2026-12-25). See [clients-across-a-model-upgrade.md](clients-across-a-model-upgrade.md) §9 and the operator's guide, [Upgrade a model](../upgrading-a-model.md) |
| An admin verb, CLI command or endpoint that runs a migration | **Built** (2026-12-13). `ServerLauncher` wires `MigrationService` on every node (`AdminControlApi.withMigrations`); an embedder registers migrations by name with `withMigration`; `AdminControlApi.migrate` and the console's `migrations` and `migrate <project> <branch> <migration>` run one, operator only and audited |

Two of those deserve to be stated rather than left in a table.

**The tests prove the adapter, not the upgrader.** The reference `ModelUpgrader` in every migration test loads
XMI under a source metamodel, renames `title → name`, and re-serializes under a target metamodel. It is a real
EMF round trip and it genuinely exercises the seam — but it is a stand-in for the evolution runtime, not the
runtime. What passes is "the adapter hands bytes across the boundary and reads the result back correctly." What
is untested here is any actual chained, delta-only, multi-step upgrade.

**Nothing in production could start a migration** when this was written; since 2026-12-13 an operator can, as the
table says. The rest of this paragraph is the state it replaced. The generic campaign runner is capable of carrying one — it is
fleet-coordinated, checkpointed, resumable, cancellable and audited, which is exactly the list a bulk migration
needs — and its own documentation names *migration/rebaseline* as an example. No campaign registers one.

## 7. Three things a migration does not do

Consequences of the shape as it was, found by reading it and recorded here rather than fixed in this note. The
first two were since addressed (2026-12-13; see the ledger): a migration whose strategy names its target metamodel
now records it and replaces or clears the stored `.ecore`, and the re-baseline now refuses, writing nothing, when a
commit landed while the migration ran. On 2026-12-25 maintenance mode became one that stops commits, and the third item was
addressed for clients.

**It does not update the project's recorded metamodel.** `setMetamodel` and `setMetamodelContent` are written at
share and at restore. The migration path resolves the head, migrates it, and re-baselines; it never touches
either. For a *schema-governed* project — one whose commits are validated against the stored `.ecore` — that
means the conformance gate goes on enforcing the **pre-migration** schema against post-migration state. Whoever
wires a migration into an admin surface owns updating the artifact in the same maintenance window.

**Maintenance mode is an assertion, not a quiesce.** `isInMaintenance` has exactly one reader, and it is
`MigrationService`'s own guard. Commits, checkouts and destructive operations do not consult it. Entering
maintenance mode records that an operator believes the project is quiet; it does not make it quiet.

> The window is visible in the sequence: the head is resolved and migrated in one critical section, and appended
> in another. A commit that lands between them is not rejected. The re-baseline re-reads the branch head inside
> its own lock, so the new version's **parent pointer is correct** — it points at that concurrent commit — while
> the snapshot it carries was migrated from the state *before* it. The log says the migration was built on that
> commit; the state says it was not. The two disagree, and nothing reconciles them.

**It does not reconcile a client that was offline across the cut.** *(Since 2026-12-25 such a client's update is refused,
with nothing changed on it, and [clients-across-a-model-upgrade.md](clients-across-a-model-upgrade.md) plans the rest. What
follows is what happened before.)* Pending operations carry the old
`featureName`. The neutral `Project` is metamodel-agnostic — `setAttribute(String, Object)` — so applying them
does not throw; it reintroduces the old feature. The trust-boundary validator checks package size and
referential integrity (create-before-use, delete-of-existing) and explicitly defers metamodel-type validity to
the binding's validator, which loops straight back to the first item: the validator that would catch this is
governed by the schema the migration did not update.

None of these is a defect in the migration code, which does what it says. They are the seams that the missing
operator surface would have had to close, and they are worth having written down *before* someone builds it.

## 8. If you are planning an evolution

1. **Name which axis you are on.** Database schema, version format and metamodel are three different upgrades
   with three different blast radii.
2. **Decide fidelity first, not last.** Re-baseline is the default and usually right; if audit, blame or
   old-version diffing is a requirement, that is a §13.5 problem and it is not built.
3. **Expect the history to split.** Old versions keep resolving under the old schema. Tell your users that,
   because they will find it themselves otherwise.
4. **Count your branches.** `upgrade` takes them all, and keeps the project closed while some are across and some are not.
   `migrate` takes one, and leaves that window to you.
5. **Update the stored metamodel in the same window** as the state, or a governed project will be validated
   against a schema its own head no longer satisfies.
6. **Quiesce for real.** Maintenance mode does, since 2026-12-25, on every node over one database.
7. **Do not read a clean migration as a verified one.** The default strategy has nothing to verify against.
   Whatever assurance you want, you have to arrange separately.
