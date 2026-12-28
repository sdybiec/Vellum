# Design note — Clients across a model upgrade

*For anyone changing how a Vellum client, or a tool built on one, behaves after an operator upgrades a project's
metamodel.*

**Status:** steps 1 and 2 built, 2026-12-25, and steps 3 to 5 in Vellum the same day (§5, §7, §8, §9). Bindery does
not use steps 3 to 5 yet. [Model evolution](model-evolution.md) covers the server's
half. This is the clients' half, which its §7 named as missing.

The short version: an upgrade adds a version whose content changed and which lists no operations, so no client can reach it
by replaying changes. The server now says so instead of sending changes that do not join up. A client then takes the project
again, and can bring its uncommitted edits with it.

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
edits stay as they were. `metamodelId()` names the metamodel the project has now, over every transport, so that a client can say
whether its application knows it without reading the message; a server older than 1.9.0 leaves it null.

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

| step | what | where | evidence it needs, or has |
| --- | --- | --- | --- |
| 1 | the server refuses an update across an upgrade; the type crosses HTTP, Hessian and the browser client | Vellum | an old replica is told and left untouched, over each transport; an ordinary update costs one more indexed read at most |
| 2 | a clean copy of an upgraded project is checked out again on Open; Update on an old copy says what to do | Bindery | the three rows of §1 as tests, the first two now ending in an editable document |
| 3 | uncommitted edits carried, as §4 | **built** in Vellum's EMF workspace (§7); Bindery's Open uses it once it is released | the third row as a test; a property test over random edits; a mismatched upgrader refused with the copy unharmed |
| 4 | the browser: a clean replica reloads itself; pending edits are kept and reported, since it has no upgrader | **built** (§8) | the reload in a real browser, against a live server that upgrades the project |
| 5 | the operator's half: a maintenance mode that stops commits, a dry run, every branch of every project, a backup first, reachable over HTTP, and upgraders a packaged server can load | **built** (§9) | the whole of it over the admin port of a launched node; a commit in flight when a project is closed; a run stopped half-way and finished |

The advice to operators is still to have everyone commit before the upgrade; until an application uses step 3, it is
necessary.

## 6. What this does not cover

- **A project shared without a metamodel id** has nothing recorded, so upgrading it is not detected. The same holds for a
  migration that names no target.
- **Branches.** An upgrade is per branch. Merging a branch that has not been upgraded into one that has still replays old
  operations on new state. `upgrade` takes a project's branches together. A branch made afterwards from an old version is
  old again, and running `upgrade` once more finds it.
- **Versions upgraded before Vellum 1.3.0** record one metamodel for both sides.
- **`StructuredEmfRepository.incrementalCheckout`** asks for the raw changes to decide which files to rewrite, so across an
  upgrade it can call a file unchanged whose features were renamed. The checkout in memory is right; write every file.

## 7. Step 3 as built

`EmfWorkspace.carryAcrossUpgrade(projectId, oldMetamodel, metamodel, keptCopy, upgrade, policy)` does what §4 says and
returns the project at the upgraded version with the edits pending, and the elements whose edits made no difference in the
new model. What the building settled:

- **The upgrade is a function from one neutral state to another**, the shape of the server's `MigrationStrategy`, so one
  Cambium upgrader can serve both. It is given the model alone: attachments' `File` nodes and the project's settings are
  set aside and put back (`BesideTheModel`).
- **Conflicts from before the upgrade are the merge policy's.** Bringing the copy to the last version before the upgrade is
  an ordinary merge in the old model. With `AbortOnHardConflictPolicy` a conflict carries nothing and says so. Conflicts
  with changes made after the upgrade come from the next `update`, as usual.
- **Five reasons for refusing are told apart** (`UpgradeNotCarriedException.Reason`), and each leaves the copy as it was.
- **The recorded edits are replayed on the upgraded version before anything is returned**, and must make exactly the model
  the user is shown.

**It cannot carry edits across two upgrades at once.** The client's upgrader would need every version in between; the
caller is told, and an application that has them could call it once for each when the versions between are still served.

**An upgrade that creates elements must give them the same ids each time.** One that splits a class and lets EMF choose the
new objects' ids makes another state on every run, so the check in §4 refuses it. That is safe and not helpful. Matching
such elements by their place in the model would lift it.

**Settings are kept word for word.** A rule that names a feature the upgrade renamed no longer applies to anything.

## 8. Step 4 as built

`update` in the browser client takes the project again when the server refuses with `model-upgraded` and the workspace has
no uncommitted edits. Its outcome is `MERGED` with `reloaded: true`. What the building settled:

- **`MERGED`, not a new status.** Callers, ours included, read any status they do not know as a conflict to resolve. The flag
  is there for the app that wants to know, and should: after a reload the names of features may have changed.
- **An app written for the old metamodel is not stopped.** The browser client declares no metamodel, so nothing refuses an old
  app that goes on writing `title`; the project's own metamodel then reports it, or refuses it where the project says to.
  Such an app should look at `reloaded` and have its user load the new build. The Sapwood binding, which does know its
  metamodel, stops by itself: it throws `MetamodelUpgradedError` and sends nothing more, because writing the new project
  into the old model would silently drop what the old one has no name for.
- **Edits are never discarded for the user.** `update`, `previewUpdate` and `commitWithRebase` throw the refusal and leave the
  workspace as it was. `revert()`, then `update()`, is the way out.
- **The reload is saved in the staged writes an update uses**, so a crash leaves the old copy or the new one.

## 9. Step 5 as built

The operator's guide is [Upgrade a model](../upgrading-a-model.md). What the building settled:

- **Maintenance mode was a note that nobody read.** One node kept it in memory, and only the migration looked at it, to check
  that somebody had made it. It is a row in the database now, checked inside the critical section every commit takes, and
  closing a project takes that section too. So "closed" means that no commit is still being written, on any node.
- **A refusal of its own, and a 503.** As a stale base or a lock it would send clients, released ones included, into a retry
  loop against something that lasts minutes. A client older than the type sees an unavailable server, stops, and shows
  the message.
- **A project is across when all its branches are.** Each head records the metamodel it was stored under, so the run can tell
  what is left, and needs no memory of its own. The project's own metamodel id moves last. A project between the two is
  kept closed, because clients would find two models in it.
- **The strategy runs on every branch before the first write**, and again to write. That costs a second run, and holds one
  branch in memory where keeping the results would hold them all.
- **The dry run says whether the upgrade is repeatable**, since §4 refuses to carry edits across one that is not, and an
  operator can still have it fixed then.
- **The admin page runs an upgrade only after a preview of the same projects**, and only on those the preview found ready, so
  what an operator read is what runs. The API does not ask for that: a script may have its own reasons.
- **The backup is of the whole store**, which is what the backup tool makes, and is read back before anything is changed.

**What it does not do.** The packaged server has no validator for metamodels, so its dry run does not check the result
against the new one, and says so. Users are told when they commit, not
when the project closes.
