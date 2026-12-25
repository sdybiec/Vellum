# Design note — Clients across a model upgrade

*For anyone changing how a Vellum client, or a tool built on one, behaves after an operator upgrades a project's
metamodel.*

**Status:** step 1 built, 2026-12-25; the rest is the plan (§5). [Model evolution](model-evolution.md) covers the server's
half. This is the clients' half, which its §7 named as missing.

The short version: an upgrade adds a version whose content changed and which lists no operations, so no client can reach it
by replaying changes. The server now says so instead of sending changes that do not join up. A client then takes the project
again, and in a later step brings its uncommitted edits with it.

---

## 1. What happened before

Measured through Bindery against a launched node on 2026-12-25 (Vellum 1.5.0): one project, metamodel 1.0.0 renaming
`title` to `summary` in 2.0.0, upgraded with the `migrate` command while clients held copies.

| client | what it saw |
| --- | --- |
| old application, document open | Update reported success and moved the base to the head. The model still showed the state from before, without a change another user had committed at 2.0.0. The next Commit was refused as metamodel skew |
| new application, clean local copy | opened read-only, as an upgraded view of the old copy. Update did not change that; only an explicit checkout did |
| new application, uncommitted edits in the copy | the edits were shown and could not be committed. A checkout discarded them |

The first row is the serious one. The replica was wrong and nothing said so: `getChanges` walks the versions from the base
to the head and concatenates their operations, the upgrade contributes none, and operations on `summary` mean nothing to a
model that has `title`. A client that declares no metamodel, such as the browser's, would also have been allowed to commit
on top.

EMFStore 2.1.0 upgrades a local copy with its uncommitted changes, on the client, by rewriting the names in its recorded
operations. It refuses a copy whose changes are kept in a file, and cannot carry a step that computes a value.

## 2. The rule

> Changes do not join up across an upgrade. A client whose base is on the other side of one must take the project again.

The server can tell: every version records the metamodel it was stored under (`setVersionMetamodel`), and only sharing,
importing and migrating a project ever set it. If the base's and the head's are both recorded and differ, an upgrade lies
between them.

## 3. Where to enforce it

- **In the server's `update`.** One place, reached by every client that syncs, over every transport, and by clients already
  released: they get a 409 with a readable message where they used to get wrong data. **Chosen.**
- **In `getChanges`.** History views ask it for the changes of one version, the upgrade's included, and an empty answer is
  right for them. Not here.
- **In each client**, by comparing metamodel ids. Three clients to get right, and none of the released ones would.

The refusal has a type of its own, `ModelUpgradedException`. It is not a stale base, whose remedy is the update that was just
refused, and not metamodel skew, which says the *application* is the wrong version: an up-to-date application with an old
copy is refused too, and only needs a new checkout. Nothing is changed on the client: the copy, its base and its pending
edits stay as they were.

## 4. Carrying uncommitted edits

The client has the old state it started from (*B*), its edits, and an upgrader. The server has the version before the upgrade
(*P*) and the upgraded one (*M*).

1. Update the copy to *P* in the old model. These are ordinary changes, and an ordinary merge.
2. Upgrade two states with the application's upgrader: *P*, and *P* with the user's edits.
3. **Check the upgraded *P* against *M*.** If they differ, the client's upgrader is not the one the server ran; stop.
4. Check out *M*, write the difference between the two upgraded states into it with `OverlayDiff`, and let the recorder
   record it. The edits are now pending operations in the new model.
5. Update from *M* to the head as usual, with the usual conflicts.

This does not rewrite operations, so it needs no table of names and also carries steps that compute, split or merge. Its costs:
an edit becomes the difference it made, so a move that was undone, or two edits to one value, are recorded as one or none; and
an edit to something the new model dropped is lost, which the user must be told. Element ids must survive the upgrade, as
`CambiumMigrationStrategy` already requires.

## 5. The plan

| step | what | where | evidence it needs |
| --- | --- | --- | --- |
| 1 | the server refuses an update across an upgrade; the type crosses HTTP, Hessian and the browser client | Vellum | an old replica is told and left untouched, over each transport; an ordinary update costs one more indexed read at most |
| 2 | a clean copy of an upgraded project is checked out again on Open; Update on an old copy says what to do | Bindery | the three rows of §1 as tests, the first two now ending in an editable document |
| 3 | uncommitted edits carried, as §4 | Vellum's EMF workspace, then Bindery's Open | the third row as a test; a property test over random edits; a mismatched upgrader refused with the copy unharmed |
| 4 | the browser: a clean replica reloads itself; pending edits are kept and reported, since it has no upgrader | Vellum | the reload in a real browser |
| 5 | the operator's half: a maintenance mode that stops commits, a dry run, every branch of every project, a backup first, reachable over HTTP, and upgraders a packaged server can load | Vellum | separate note |

Until step 3, the advice to operators is: have everyone commit and close before the upgrade.

## 6. What this does not cover

- **A project shared without a metamodel id** has nothing recorded, so upgrading it is not detected. The same holds for a
  migration that names no target.
- **Branches.** An upgrade is per branch. Merging a branch that has not been upgraded into one that has still replays old
  operations on new state. Step 5 should upgrade branches together; until then the operator has to.
- **Versions upgraded before Vellum 1.3.0** record one metamodel for both sides.
- **`StructuredEmfRepository.incrementalCheckout`** asks for the raw changes to decide which files to rewrite, so across an
  upgrade it can call a file unchanged whose features were renamed. The checkout in memory is right; write every file.
