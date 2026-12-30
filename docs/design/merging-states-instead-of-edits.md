# Design note — Merging states instead of edits

*For the owner, deciding whether to change how Vellum merges, and for whoever builds it.*

**Status:** a proposal, nothing built. Written 2026-12-30, after the fixes for merges that involve a deleted element.

The short version: Vellum merges the two users' *edits*, and corrects the kept ones until they fit. EMFStore did the same until 22
December. It now merges three *versions* of the model, writes the result, and records what that changed as the new pending edits. The merge bugs
fixed this week cannot arise that way, because an edit that undid another leaves nothing to merge. Vellum already has most
of the parts. The proposal is a comparison first, in tests only, and a decision after it.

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

## 7. For the owner

1. Is step 1 worth building now, or after the folder work?
2. May undo across a merge compensate instead of taking the edit back? Step 2 depends on it.
3. May a custom `ReservationContributor` keep a project on today's merge, or is dropping it a matter for 2.0?
