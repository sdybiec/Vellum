# Design note — Bidirectional references

**Status:** **option B is built; the rest stands as assessment.** Prompted by
[EMF Dos and Don'ts #11](https://eclipsesource.com/blogs/2015/05/26/emf-dos-and-donts-11/), which argues for
making every reference bidirectional so a delete can remove cross-references from the deleted side instead of
scanning the model for them. The finding is that this repository already carries the `eOpposite` information on
every recorded reference operation, already has a conflict dimension that reads it, and **had that dimension
switched off**; and that the scaling problem the post describes is present here, on the client, unmeasured. The
dimension is now reachable — see [What option B turned out to be](#what-option-b-turned-out-to-be). ·
**Scope:** what supporting bidirectional references would mean and cost; not an implementation plan. ·
**Related:** [reservation-conflict-detection.md](reservation-conflict-detection.md),
[customizing-conflict-detection.md](customizing-conflict-detection.md),
[dangling-references.md](dangling-references.md), [reserved-structure-metamodel.md](reserved-structure-metamodel.md);
spec §4.2, §8.5, ADR 0008. **Grounded in** `operation/ReferenceOperation.java`,
`operation/{MultiReferenceOperation,SingleReferenceOperation}.java`, `conflict/OppositeReservations.java`,
`conflict/ConflictDetector.java`, `clientkit/emf/NotificationTranslator.java`, `client/ApiChangeRecorder.java`,
`merge/Merger.java`, and `vellum-sdk-emf-sample-model/.../extlibrary.ecore`.

---

> The post's own list of alternatives ends with "a model repository (CDO, EMFStore)". Vellum is that third
> option, and it already declines `EcoreUtil.delete` in favour of recording the scrub itself. So the question is
> not whether to take the advice — it is which half of it was taken, and which half was built and never
> switched on.

## What the post argues

Make references bidirectional, because then a delete can unhook cross-references from the side being deleted
rather than searching for them. `EcoreUtil.delete` is O(model): it walks everything looking for inbound
references. The post's alternative, if references stay unidirectional, is a cross-reference map — an adapter, or
a model repository — and under either approach, it says, you must not call `EcoreUtil.delete`.

## What is already here

**The flag is live data, not a placeholder.** `ReferenceOperation` carries `bidirectional` and `oppositeFeature`,
and `NotificationTranslator` fills them from the real metamodel — `EmfModelMapper.oppositeFeatureName` — on every
SET, UNSET, ADD and REMOVE. The shipped sample metamodel is full of opposites (`Book.author ↔ Writer.books`,
`Library.branches ↔ Library.parentBranch`, `Lendable.borrowers ↔ Borrower.borrowed`), so these fields are
populated on operations the golden-paths tour commits every time it runs.

**A conflict dimension already reads them.** `OppositeReservations` computes what a bidirectional edit implies
for the other end — `A.ref = B` implies `B.opp = A` — and grades two operations that force the same
single-valued opposite endpoint to different owners as a hard conflict **that neither operation names**. It is
shared by the pairwise strategy and the footprint detector so the two cannot diverge, and it is careful about
what it deliberately excludes: a reparent contributes nothing, because containment's own "opposite" is a
separate dimension with its own contributor.

**And it is inert.** The dimension fires only for feature names a caller declares single-valued, and nothing in
production declares any; with an empty set it returns immediately. `Book.author` is single-valued, so two users
assigning the same book to different writers is a real contradiction in the shipped sample model, and it is
ungraded today.

## The crux: `apply` does not maintain the inverse

`MultiReferenceOperation.apply` and `SingleReferenceOperation.apply` write `elementId.featureName` and nothing
else. In Vellum's own state model **a bidirectional reference is two independent edges**; what keeps them in step
is EMF on the client, which fires notifications on both ends, and a recorder that observes both and records both
operations.

So the flag is metadata *for the conflict layer*, not an invariant of the model. That single fact decides most of
what follows: adopting "make everything bidirectional" as modelling advice does not, by itself, give this system
anything, because the server's model does not know the two edges are one edge.

## The scaling claim, checked rather than accepted

It holds, and the problem is here. `ApiChangeRecorder.delete` finds inbound edges by walking **every element in
the project** — three times, once each for plain references, feature maps and keyed maps. `Merger` does the same
when it scrubs what a merge orphaned. That is the O(model) scan the post objects to, reproduced in the place the
post says a model repository would avoid it.

If the model knew the inverse, a delete could read the opposite feature and go straight to the holders.

## Four options

**A — leave it.** Only defensible if built-and-unreached machinery is acceptable. The dimension exists, is
tested, and grades nothing.

**B — switch on the opposite dimension.** Derive the single-valued opposite feature names from the Ecore on the
client and hand them to the conflict surface. This finishes something two-thirds paid for and buys conflicts that
no operation names. *(Taken — and two things about it were wrong in this note's first draft; see below.)*

**C — make the inverse an invariant of `apply`.** The full EMF semantics, and the option to argue against. It
changes **the result of replaying existing history**, so `canonicalForm`, `stateDigest` and `HistoryChain` change
meaning for every stored version; it needs exact parity in the transpiled browser engine, which five harnesses
compare against Java goldens; and it makes the recorder's second operation redundant, so one user gesture would
produce different operation sequences depending on who applied it.

**D — index inbound edges.** The post's own alternative — the cross-reference map — kept on the client. Buys the
scaling win with no change to operation semantics, history meaning, or the wire. The cost is an index that must
stay correct across every mutation path, and four walkers in this tree have each promised "every edge" and missed
three of the four structures that carry one.

**The recommendation is B now, D only if delete latency is measured to be a real problem, and explicitly not C** —
C changes what stored history means, for a benefit the conflict layer already gets from the flag it is handed.

## What option B turned out to be

**Built:** `MetamodelBinding.singleValuedOpposites()` (empty by default, the sibling of `containmentPolicy()`),
overridden by `EmfMetamodelBinding` with the metamodel's own derivation; `ConflictSurface.withOpposites(…)`, the
copy seam beside `withContainment`; and `ControllerSyncGateway.withOpposites(…)`, so the seam is reachable from
the kit rather than having both ends and no middle.

**This note said to publish the names at share. That was wrong**, and the reasoning was an over-generalised
analogy. The containment policy is published because the **server** consumes it — `SoftConflictService` walks
real containment edges to compute soft conflicts, and it cannot derive them from bytes it deliberately does not
parse. Nothing server-side consumes the opposite names: the only reader is the client's conflict detector, and a
client editing EMF has the metamodel in hand. So option B needs **no wire change, no `share` parameter, and no
transport work at all** — which also means it cannot be got wrong in three transports.

**The overlay now reaches the merge as well as the inbox, and the way it does is the interesting part.**
`SynchronizationController` ties its merger and its update gate to one detector *on purpose* — its javadoc names
separate detectors as the standing gotcha, because a gate grading by one strategy can wave through what a merger
grading by another would stop. The first reading of that rule said the merge was therefore out of reach without
also moving the gate off `AlwaysConflictDetection`, which would make many currently-blocked updates auto-merge.

**That reading was too strong, and the reason is directional.** `AlwaysConflictDetection` blocks on *any*
incoming change against *any* local pending change — a strict superset of every conflict any strategy can grade.
Nothing the merger newly considers a conflict can slip past a gate that is already stopping everything
contested. So the dangerous direction is not merely unlikely here, it is unreachable, and
`withMergeOpposites(…)` installs the overlay on the merger alone.

**The precondition is enforced rather than documented.** The seam refuses any gate that is not maximally coarse,
naming the one it found, so a controller whose gate has since become fine-grained cannot acquire a second
detector by this route — it has to go back to sharing one. A comment would have said the same thing and been
true right up until someone changed the gate.

## Considerations

**Publishing at share means widening a parameter, never adding an overload.** `ProjectManagementEndpoint`'s
contract forbids overloads and `default` methods — that is how the idempotency token was once silently dropped —
and it is now enforced by `ModuleBoundaryTest`. Three transports, and both route-parity guards will want the
field covered.

**`eOpposite` cannot be a complete answer to dangling references here, even in principle.** It covers plain
references. This model also holds edges in feature-map entries, map values and map keys, and none of those has a
notion of an opposite. "Make everything bidirectional" is advice about one of four structures.

**It does not replace the trust boundary's target rule.** `eOpposite` keeps two ends consistent within one
client's resource set; it says nothing about a package a buggy or hostile client composes. See
[dangling-references.md](dangling-references.md).

**Single-valued is the only interesting case for conflict.** Two actors adding to the same multi-valued opposite
converge; two actors forcing the same single-valued opposite do not. The dimension is right to ask for the
single-valued names rather than assume, and wrong to be handed none.

**Two lists that EMF keeps in step still have two orders.** A project records each end's list in its own order, and
EMF fills one end while the other is being set, so a model built link by link used to return some lists in the order
of the project's elements instead. `TwoWayReferenceOrder` restores the recorded order when a model is built
(2026-12-23). A reference that is `ordered="false"`, or carries `order=ignore`, is left as EMF built it.

## What this note cannot say

**The scaling argument is structural, not measured.** The delete scan has the shape the post describes; nobody
has timed it on a large project here, and "same shape as the post describes" is the honest claim rather than "we
have a latency problem". Option D should not be taken on this note alone.

**Nothing has been traced through `tessera` partitioning**, where the two ends of an opposite can live in
different resources — which is where a bidirectional invariant would be hardest to hold and is exactly the case
this note does not cover.
