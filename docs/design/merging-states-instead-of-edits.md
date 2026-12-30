# Design note — Merging states instead of edits

*For the owner, deciding whether to change how Vellum merges, and for whoever builds it.*

**Status:** partly built: the comparison of §6, in tests only, and fixes for the four faults that it found (§7). Vellum still merges edits. Written 2026-12-30, after the fixes for merges that involve a deleted element.

The short version: Vellum merges the two users' *edits*, and corrects the kept ones until they fit. EMFStore did the same until 22
December. It now merges three *versions* of the model, writes the result, and records what that changed as the new pending edits. The merge bugs
fixed this week cannot arise that way, because an edit that undid another leaves nothing to merge. Vellum already has most
of the parts. The proposal was a comparison first, in tests only, and a decision after it. The comparison found four faults in today's merge, now
fixed, and a loss that merging versions cannot avoid. **It does not make the case for switching yet.**

---

## 1. What prompted it

A random test of two users found that 33 of 1,500 sessions failed to merge. After the fixes it is 2 of 40,000
([several-models-in-a-live-workspace.md §3](several-models-in-a-live-workspace.md)). The owner ran the three scenarios first reported against EMFStore, and
all three passed there.

[metamodel-aware-merging.md §1](metamodel-aware-merging.md) sorts fifteen earlier merge defects by cause. Its two remedies, a server that knows the
metamodel and a merge off the live model, are built. This week's defects have a third cause: **the merge edits a list of edits**.

## 2. How each one merges

Read in EMFStore 2.11.2's source. Its merge was not run for this note.

| | Vellum | EMFStore, `emfstore.merge=slots`, the default |
| --- | --- | --- |
| compares | each local operation with each incoming one, by what they claim | base, mine and theirs, property by property: an element's existence, its place, a value, one member of a list, a list's order |
| a conflict | two operations that contradict each other | both changed one property to different values, one deleted what the other changed, or the two together break the structure |
| decided together | operations joined by hard conflicts, then those that require a rejected one, then the ends of a pair | the changes joined by a conflict, a deletion with all changes inside what it deleted, and the changes of an atomic command |
| result | the kept operations are replayed on the incoming version, each corrected for where it lands | a fourth version, put together from the three |
| new pending edits | those corrected operations, after several more passes (§3) | recorded while the difference to the incoming version is written |
| where | a neutral overlay, then written to the live model | worked out on a copy, then written to the live model, with a rollback |

EMFStore's older merge, by operation, is still there for branches and as a setting. It is closer to Vellum's, and what the fork says of
it is Vellum's experience too: the new one passes two tests that were ignored under the old.

## 3. Why merging edits keeps producing bugs

A kept operation was recorded against a state that no longer exists. `Merger` replays it and then has to repair the package. There is a
pass for each way that was found to go wrong:

| pass | why it is there |
| --- | --- |
| `closeRejectionUnderRequires` | an edit that needs a rejected one, or pastes what a rejected edit cut |
| `closeRejectionOverPairs` | the second end of a two-way reference |
| `withoutReservedElementsAlreadyThere` | both users created the same reserved element |
| `rebaseOntoIncomingReparent` | the other user moved the element |
| `releaseOfAnOverwrittenPartner` | a partner that the other user's edit had taken |
| `stripRedundantDeletes` | both users deleted it |
| `dropEditsOfAbsentOwners` | the edited or deleted element is not there |
| `scrubEdgesTo` | links left to what the merge deleted |

Each pass is right about its case. The combinations are what fail. The one case still open is of this kind: the last pass takes a deleted element out of
its old list after a later edit has already inserted into it, and the list's order differs from the server's.

What the bugs become when versions are compared:

| the bug | comparing versions |
| --- | --- |
| both delete an element, and one had added something inside it first | the added element is in none of the three versions, so nothing refers to it |
| cut and pasted, and the other user changed it | mine still has the element. There is a conflict only if it now differs in the same property |
| a deletion is rejected | the element exists in the result, once. Which object stands for it is the writer's matter only |
| a pasted element links to something deleted meanwhile | the reference has no target in the result and is left out of it |
| the case still open | the order is part of the result, and what is recorded is how the list got there |

One difference is not about merging. EMF's plain remove leaves links to the removed object. EMFStore cuts them when
it records the delete. Vellum leaves them until the commit, so that a cut element can be pasted with its links. Now that an element
has one object, that costs nothing, and the note does not propose to change it.

## 4. What Vellum has already

- **The three versions.** The merge rewinds an `OverlayProject` to the base and applies the incoming span. Mine is the workspace itself.
- **A writer.** `OverlayDiff` writes a merged neutral version into a live model, only where it differs, and checks that it landed.
- **The facts it needs**, for a project with a schema: containment, opposites and uniqueness.
- **Vellum's merge stays better in two ways**, and both are to be kept. A failed merge never touches the live model, where EMFStore rolls back. And
  the server refuses a package that does not fit, where EMFStore skips a delete of something absent.

## 5. What it would change

- **The pending edits are no longer the user's.** What is left after a merge is the difference, not the commands. EMFStore keeps only the boundary
  of an atomic command. Undo of an earlier command would compensate instead of taking the edit back, and a commit's history shows less of how the user got there.
- **Rules that look at operations.** `FeatureConflictPolicy` speaks of properties and carries over. A `ReservationContributor`, which is
  published API, sees operations and does not. Neither does a rule that weighs an operation's position in a list.
- **`Decision` names operations**, in 36 files: the policies, the merge dialogs, the audit log and the browser. EMFStore maps each conflict back to
  the operations of both sides, and Vellum could too, so that these need not change.
- **Who gets asked, and when.** Some conflicts of today would go away, such as one over an edit that the user had taken back. Others would be asked in a second round,
  because an answer led to them.
- **A project without a schema** does not say which references contain. Such a project keeps today's merge, or treats every reference as a plain one.
- **The browser** runs the merge as compiled Java. A version merge has no EMF in it and could be compiled too. The parity tests would need both.
- **Cost.** Only elements that either side touched may be read, or a small edit in a large model gets slow. EMFStore had to add that
  the next day, and checks it in tests against a merge of everything.

EMFStore's version is about 4,000 lines, against 1,900 for the four main classes of Vellum's, and eight days old. That it passes three scenarios is a reason to try, not proof.

## 6. The proposal

1. **Compare, in tests only.** Write the version merge over neutral projects. Run it beside `Merger` on the random sessions of
   `ADeletedElementComesBackAsItWasTest` and the torture harness, and sort every difference: today's bug, the new one's bug, or a rule that differs.
   Nothing ships.
2. **Behind a switch**, for projects with a schema, with each conflict mapped back to operations. The pending edits are recorded from the
   difference. This is how the overlay came in.
3. **The default**, once step 1's comparison and the parity tests agree, and the passes of §3 are removed for such projects.

If step 1 finds little, two smaller changes to today's merge are worth making instead. A delete takes its links out at
once, not at the end, which should close the open case. And a delete joins the decision over any edit inside what it
deletes, without two deletes of one thing becoming a conflict to ask about.

Whichever is chosen, the random two-user test stays. It found every bug in this note's table, and the hand-written cases had found none.

## 7. What the comparison found

`VersionMerge` (650 lines, test code) merges three neutral projects. `CompareMergesOfLiveModelsTest` and `CompareMergesUnderTortureTest` run it on
the inputs of every merge that two users of live EMF models, and the torture harness, really make. It was written from the rules in §2, not from EMFStore's
code, and is not EMFStore's merge. It ran twice for each merge: with today's rules, where an edit wins or loses as one (the table), and property by property.

| | Live models, 10,000 sessions | Torture, 150 scenarios |
|---|---|---|
| Merges | 18,404 | 4,002 |
| The same result | 17,400 (94.5%) | 3,601 (90.0%) |
| Only the order of a list differs | 284 | 17 |
| Today's merge lost an edit that nobody contested | 513 (2.8%) | 21 |
| Today's merge left an element without a container | 28 | 0 |
| The version merge forgot an edit | 179 (1.0%) | 13 |
| Equal values in one list, taken for one value | 0 | 349 |
| Not explained by a rule | 0 | 1 |
| Decisions, today / version merge | 11,362 / 7,013 | 1,924 / 1,781 |

Each row counts a merge once, under the first cause that applies. In every merge the version merge's result was sound (one container each, both ends of a pair, nothing dangling), held every
uncontested change, and landed on the server's version as a difference. The one unexplained case is a move out of something the other user deleted, as in fault 4.

**Faults found in today's merge, and fixed since.** None made the clients differ, so the random tests that compare clients could not see them. The
table is from before the fixes.

1. *Taking something out of an element counted as using it.* I delete a shelf; the other user deletes a book on it. Or I delete a
   book, and the other user deletes another that it cites, which takes the citation out of mine. The user was asked, and if the other
   side won, my deletion was dropped. 474 of the 505 lost deletions in the live models. Now `ElementUses` says for both detectors what an edit uses
   (spec §8.4).
2. *An edit undone since still conflicted.* I link my book to another, then delete my book; the other user deletes the other one. The link was
   compared with their deletion, and my deletion was dropped with it. The other 31. `SupersededEdits` leaves such a conflict out, on either side, unless
   the later edit is contested itself.
3. *A deleted book came back without its shelf.* I delete a book, then its empty shelf. The other user's use of the book wins. The book returned, the shelf
   did not, and the book was left at the top of the model. Rejecting the first deletion now rejects the second.
4. *A move was lost with the place it left.* I move a book from one shelf to another; the other user deletes the first shelf. The move did
   nothing, or was dropped with a book I had just made. Now the book is added to the new shelf.

| After the fixes | Live models | Torture |
|---|---|---|
| Merges | 18,337 | 4,002 |
| The same result | 17,847 (97.3%) | 3,609 (90.2%) |
| Today's merge lost an edit that nobody contested | 10 (0.05%) | 14 |
| Today's merge left an element without a container, whatever else differs | 84, now 54 | 15, now 15 |
| Decisions, today / version merge | 7,016 / 6,974 | 1,854 / 1,781 |

**What is left.**

- The 10 are mostly shelves that come back because their book does, which is meant. The rest are moves there and back.
- The 14 set a reference to an element that the other user deleted. A single reference then keeps its earlier value, by an older rule, where the version merge leaves it empty.
- *An element without a container.* I delete a shelf, the other user moves a book onto it, and I win: the shelf goes, and the book stays at the top of the model. The
  version merge does the same. It is a rule to choose: put the book back where it was, or delete it with the shelf.

**What merging versions costs.** A version shows only the last state. If I rename a book and then delete it, and the deletion loses, today's merge
still has the new name and the version merge does not. The same holds for a new element that I made and then moved into something the other side deleted: the
move loses, and the element goes with it. A list that may hold one value twice needs its own rule.

**Property by property** asks a little less, and keeps an element alive when one user edits it and the other deletes it. That
is a rule to choose, not a fault of either.

**Not measured:** recording the difference as pending edits, undo, the browser, speed, and projects without a schema.

**So:** with the four faults fixed, the two agree on nearly everything but the rules above. The comparison stays as a test. Take up step 2 if merge faults
keep coming.

## 8. For the owner

1. When I delete a container and win, and the other user had moved something into it: put that back where it was, or delete it too (§7)?
2. May undo across a merge compensate instead of taking the edit back? Step 2 depends on it.
3. May a custom `ReservationContributor` keep a project on today's merge, or is dropping it a matter for 2.0?
