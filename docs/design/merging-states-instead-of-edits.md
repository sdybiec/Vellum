# Design note — Merging states instead of edits

*For the owner, deciding whether to change how Vellum merges, and for whoever builds it.*

**Status:** partly built: wherever a merge knows the model's structure, Vellum merges versions (§9). Undo is as §5 says. A merge that does not know the structure,
or has rules written against operations, still merges edits, so the passes of §3 are still there. Written 2026-12-30. Sections 1 to 7 are
as they were before the decision.

The short version: Vellum merged the two users' *edits*, and corrected the kept ones until they fit. EMFStore did the same until 22
December, and now merges three *versions* of the model. The comparison of §7 found four more faults, and fixing those one at a time left thousands in
an exhaustive check of small histories. So the owner chose the other way: **a merge that is a function of three versions, whose cases can be
counted and all be checked.** §9 says what it does, what checked it, and what it does not cover.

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

**Faults left in today's merge.** None makes the clients differ, so the random tests that compare clients could not see them.

1. *Taking something out of an element counts as using it.* I delete a shelf; the other user deletes, or moves away, a book on it. Or I delete a
   book, and the other user deletes another that it cites, which takes the citation out of mine. Nothing conflicts, but the user is asked, and if the other
   side wins, my deletion is dropped. 474 of the 505 lost deletions in the live models.
2. *An edit that I have since undone still conflicts.* I link my book to another, then delete my book; the other user deletes the other one. The link is
   compared with their deletion, and my deletion is dropped with it. The other 31.
3. *A deleted book comes back without its shelf.* I delete a book, then its empty shelf. The other user's use of the book wins. The book returns, the shelf
   does not, and the book is left at the top of the model.
4. *A move is lost with the place it left.* I move a book from one shelf to another; the other user deletes the first shelf. If the move is dropped with
   that shelf, a book I had just made goes too. 8 merges in each run.

**What merging versions costs.** A version shows only the last state. If I rename a book and then delete it, and the deletion loses, today's merge
still has the new name and the version merge does not. The same holds for a new element that I made and then moved into something the other side deleted: the
move loses, and the element goes with it. A list that may hold one value twice needs its own rule.

**Property by property** asks a little less, and keeps an element alive when one user edits it and the other deletes it. That
is a rule to choose, not a fault of either.

**Not measured:** recording the difference as pending edits, undo, the browser, speed, and projects without a schema.

**So:** fix the four faults in today's merge first. They are small, and with them the two agree on nearly everything but the rules above. Keep the
comparison as a test. Take up step 2 if merge faults keep coming after that.

## 8. What the owner decided

1. Not the four fixes but the switch. With the four fixed, `Merger` still broke a rule in thousands of 91,970 small histories. Correctness comes before the cost named in §7.
2. Undo across a merge may compensate: it is a new edit that puts the old value back.
3. A custom `ReservationContributor` keeps a project on the merge of edits. Dropping it stays a matter for 2.0.

## 9. What was built

`VersionMerge` works out the merged version, `MergeOfVersions` reads the versions, asks and records, and `VersionDifference` writes the
new pending edits. They read only what either side touched and what holds or refers to it.

**The rules.** Written from the rules of EMFStore's merge, not from its code.

- Each version is a set of properties: an element's existence and place, an attribute, a link, a map entry, each value of a list, a list's order. Equal values in one list are numbered.
- Changes that need each other are decided together: a deletion with everything inside, both ends of a pair, a user's command, and a new link with the
  deletion of what it points to. Each clash is asked once.
- **A change that loses gives the base value back.** A book moved onto a shelf that the winner deleted is back where it was. EMFStore puts it at the top of the model.
- Something new inside something that the winner deleted is not created. The user was asked.
- **An element whose deletion lost has the values it had when it was deleted**, unless the other side changed them. This closes the loss that §7 calls unavoidable.
- When both reorder a list, theirs comes first, and nobody is asked.
- When two changes that were fine alone make a loop, or put two in a place for one, that is a further clash.
- If mine wins where two elements have one key, both stay, as before.

**What users see differently.** Keeping mine brings back an element that the other user deleted; it could not before. A cut and paste is a move, so the
other user's edit of the element goes along with it. Something undone asks nothing. An undo step from before a merge does not take the edit back but
records the opposite.

**What still merges edits:**

- a neutral project that nobody told its structure (`SynchronizationController.withStructure`, or the browser without a schema), if what the merge touches has references;
- an application's own `ReservationContributor` or conflict strategy, and a feature with `uniqueKey`;
- a log of edits that does not lead from the base to the model, because an edit was recorded and never applied, or the other way round;
- a merge that touches a containing reference between types the schema does not know, or a map or feature map that may contain elements.

**What checked it.**

| check | size | result |
| --- | --- | --- |
| `EveryMergeOfASmallModelTest`, complete, also through `Merger` | 21,242,764 merges | sound, nothing uncontested lost, lands and rewinds, in all |
| the same, the sample that each build takes | 826,686 merges | the same |
| live EMF models, 300 sessions of two users under either choice | about 520 merges | clients agree with the server |
| torture with its long runs: one JVM, HTTP, JDBC, Hessian, power cuts, lost answers, contention | 40 tests | clients agree with the server, to the order of map entries |
| the browser's engine against the JVM | 120 merges | the same to the byte |

The small models have containment, two-way references of each kind, plain links, lists with repeats, maps and feature maps. "Complete" means every pair of versions that a few
edits reach, over every base. It says nothing of larger models except that the rules look at one property and its neighbors at a time.

**A limit.** An edit of a map does not say where the entry goes, so a merge keeps their order of a map, and entries that I removed and that stay go to the
end.

**Speed.** One merge on one machine, in milliseconds: the best of four for a plain model, the median of five for a live EMF model, writing the result included.

| model | edits on each side | plain: edits | plain: versions | live: edits | live: versions |
| --- | --- | --- | --- | --- | --- |
| 2,000 books | 30 | 0.4 to 3 | 1 to 9 | 2 to 8 | 3 to 14 |
| 2,000 books | 1,000 | 29 to 85 | 31 to 50 | 41 to 107 | 68 to 100 |
| 100,000 books, 50 on a shelf | 30 | 0.6 to 20 | 1 to 53 | 5 to 8 | 7 to 10 |
| 100,000 books, 50 on a shelf | 1,000 | 70 to 216 | 46 to 161 | 102 to 287 | 107 to 226 |
| 100,000 books on one shelf | 30 | 0.6 to 141 | 2 to 397 | 3 to 416 | 5 to 781 |
| 100,000 books on one shelf | 1,000 | 40 to 291 | 34 to 507 | 110 to 856 | 98 to 1,022 |

The high ends have deletions: a deletion compares the whole list that it leaves.

At first the merge read everything above each edited element, and a live merge of 30 edits in 100,000 books took 94 to 147 ms, or 426 to 648 on one shelf. It now
reads a container that nobody touched in two cases only. After a move it reads all of them, since only a move can end up below something deleted or inside itself: whoever deletes
an element names what is inside. And for an element with another key, the list that holds it. Both ways of choosing gave the same questions and the same edits in 826,811 merges of small models and in
the live-model and torture tests. `WhatContainsAnEditedElementTest` holds the two cases, which those models are too shallow to reach.

In the browser (Chromium 158, a worker, `applyIncoming` with its JSON; medians of three to seven, but 1.10.0 and 1.11.0 on one shelf ran once):

| model | edits on each side | 1.10.0: edits | 1.11.0: versions | versions now |
| --- | --- | --- | --- | --- |
| 2,000 books, 50 on a shelf | 30 | 6 to 13 | 37 to 52 | 12 to 27 |
| 2,000 books, 50 on a shelf | 1,000 | 501 to 1,054 | 1,524 to 1,554 | 334 to 401 |
| 100,000 books, 50 on a shelf | 30 | 5 to 150 | 366 to 1,061 | 18 to 446 |
| 100,000 books, 50 on a shelf | 1,000 | 775 to 2,057 | 2,612 to 3,718 | 654 to 2,016 |
| 100,000 books on one shelf | 30 | 10 to 3,511 | 3,183 to 6,673 | 31 to 6,475 |
| 100,000 books on one shelf | 1,000 | 973 to 6,531 | 4,348 to 122,381 | 694 to 9,381 |

The two minutes were a search of the whole list for each of its members. Four steps of 1.11.0 did that: finding where an element goes back into a list, writing a list's
new values and its order, asking for a link or a value of an element, and collecting the edits of each question. A touched element with 4,000 links took over 2.7 s in Java.
All four now look a position up. The old and the new code gave the same model, questions and edits in 800,000 random merges, and `AMergeOfLongListsTest` merges lists of 100,000.

**Not done:** removing the merge of edits, which waits for the list above. One of its passes is gone: `stripRedundantDeletes`, which another had come to cover.
