# Branching and tagging

*For anyone building a client that offers more than one line of work, and for anyone wondering why a project that
plainly exists returns 404.*

A Vellum branch is a **named line of versions with a mutable head**, and a tag is **a movable label bound to one
version**. Both are small. What is not small is what a second branch does to a *client* — because a workspace is
durable, and durable state that two branches share is durable state one of them loses.

---

## 1. The default branch is interop, not a preference

A freshly shared project lands on `trunk`, and every read that takes a branch — checkout, head, history, changes
— resolves against it when the caller does not name one.

That constant has to agree between the Java core and every other client, and the cost of disagreeing is not what
you would expect:

> Disagreeing here does not produce a type error or a clear failure. It produces **a 404 on every read of a
> project that plainly exists** — and, on the version-event stream, a filter that silently matches nothing, so
> auto-update never fires.

Both were live in the browser client at once. The read gateways were aligned to `trunk` only when an
end-to-end exercise hit the 404; four *other* sites kept a `main` default afterwards, and nothing caught them —
because **every harness passes a branch explicitly**, so no test ever exercised the default.

The fix is the boring one and it is the right one: exactly one constant, and everything that needs a default
branch imports it. But the lesson generalises past branch names:

**A default that every test overrides is untested by construction.** Not under-tested — untested, and in a way
that is invisible to coverage, because the line that reads the constant runs on every call.

## 2. A merge is a commit with two parents

Branching is cheap; joining is the interesting half. A merge commit is an ordinary commit whose new version also
records the version it merged **from** as a second parent. The server has no separate merge object, no merge state, and
nothing to abandon halfway. A workspace can have a merge that waits for its commit: see below.

Two consequences worth knowing:

- **Authorization and budgets treat it as ordinary work.** A merge commit is a `WRITE` on the target branch and
  its operations count against every quota — because the work it lands is real work, regardless of where the
  operations were first recorded.
- **It is a separate wire method rather than an overload** of the ordinary commit. That is a transport
  constraint rather than a design preference; the endpoint's own documentation records the same class of rule
  elsewhere — a `null` where an `Optional` would be natural, a `List` where a `Set` would be, because the encoder
  or the client's cast will not survive otherwise.

### Merging before committing

`EmfWorkspaceProject.mergeBranch(other, policy)` on the desktop and `ws.mergeBranch(branch, options)` in the browser bring
another branch's changes into a workspace and commit nothing. The changes are pending edits like any others: the user looks at
them, changes them, or reverts them, and the next commit names the merged version as its second parent. That version is saved in
the pending log's header in the same step as the edits, so a crash keeps both or neither.

- **Where it starts.** What is brought in is what the other branch did since the two last met, and a merge in either direction
  counts as meeting (`MergeBase`, `lastMeeting`). From the fork every time, a second merge would bring in the first one's changes
  again and ask about conflicts already decided.
- **When that version is not on a branch's own chain.** After an earlier merge it is on one chain only. The other side's
  commits since the fork then include that merge, and are not what it did since. Its changes are worked out from the two states
  instead (`StateChanges`): one operation for each value that differs, not the steps that led there.
- **Sides.** In a conflict, local is the workspace's branch and incoming the other, as in an update. The older browser verb
  `mergeFrom`, which commits at once, has them the other way round, and keeps them for its callers.
- **A merge that brings nothing** still leaves something to commit, because the commit is what tells the next merge where to start.
- **One at a time.** A version records one second parent. A merge of a third branch is refused until the first is committed.
- **Two meetings.** Two branches that each merged the other at the same time have met in two versions, and neither holds the
  other. The one on the other branch's chain is used, and a conflict settled in the second may be asked about again.

## 3. History returns summaries, and that is a wire decision

Listing a branch's versions returns **summaries** — id, branch, author, message, operation count, snapshot flag,
parents and tags — not `Version` objects.

> A `Version` carries its whole change package and any materialised snapshot, so returning them would ship every
> operation in the project's history to answer a question about ids and authors.

The JSON route returns the same rows, built by the same helper, so the two bindings cannot drift into
disagreeing about what a history row is.

## 4. Two branches on one client: the part that is not bookkeeping

A workspace is bound to one branch **for its lifetime**, and that is forced by its two durable pieces: the
pending log holds operations recorded against *that* branch's base, and the snapshot is *that* branch's state.
Repointing a live workspace at another branch would strand both. So switching branches means holding a second
workspace, and the only real question is who owns the bookkeeping.

The part that is not bookkeeping is storage. A workspace store's default slot is **the project id**, because for
a long time a workspace was always on one branch:

> The moment two branches are open at once, that default is a silent data-loss bug. Both write the same snapshot,
> and the loser's uncommitted work is simply gone — no error, no conflict, just missing edits.

So each branch gets its own slot, and the default branch deliberately keeps the bare project id — a single-branch
app's storage is byte-identical to what it was before per-branch slots existed. No migration, and no re-checkout
for anyone who never branches.

On the desktop, `EmfWorkspace.onBranch(name)` gives the second workspace, and `KeptCopies` keeps a file for each branch.

### Switching is non-destructive, and that is the design

Because each branch's work is durable and separate, switching never needs to discard anything: leaving a branch
with uncommitted edits **parks** them, and coming back finds them.

There is therefore **deliberately no destructive guard** on switching — no "you have unsaved changes" refusal —
because refusing would protect nothing. What exists instead is a way to ask which parked branches still hold
unsynced work, so a UI can badge them.

**Do not guard against a loss that cannot happen; surface the state instead.** A confirmation dialog in front of
a safe operation teaches users to dismiss confirmations.

## 5. Tags: a label, not governance

A tag is a human name — `v1.0`, `release` — bound to a version id, unique within a project. Re-tagging an
existing name **moves** it, the way a forced tag does in git.

Tagging requires `WRITE`, not `ADMINISTER`. That is the right call and worth stating: a tag names a version, it
does not change what anyone may do with the project. Treating labels as governance is how permission systems
acquire levels nobody can explain.

### The durability story that was not one

The tag store's own documentation said, for a long time, that "a deployment swaps in a durable implementation" —
while no durable implementation existed, the schema had no table for one to write to, and nothing in the launcher
wired one.

> `vellum tag v1.0` bound a release label that vanished when the node that served the call bounced.

**A seam is not a durability story on its own.** Tags were the *third* store found holding state in a map behind
a promise like that — after the fleet lock and commit-token pair, whose tables sat in the schema from the first
migration with nothing writing to them, and the tenant lifecycle's status, where "a suspension lapsed on restart
and was invisible to every other node." Each was found by accident, one at a time, far apart.

None of the existing instruments could have found them, which is the part worth carrying:

| Instrument | Why it passed |
|---|---|
| Seam-contract coverage | Asks whether a seam's members are exercised and whether a multiply-implemented seam has a contract. A store with exactly one implementation that happens to be a map passes both |
| The schema guards | Ask that the migrator and the stores describe the same tables — which says nothing about a store that has no table because nobody wrote one |
| The falsification manifest | Proves the tests that exist catch what they claim, not that a claim exists |

The check that does find them is derived from the tree rather than restated: **if someone wrote an in-memory
implementation of X, then X is state, and "does it survive a restart?" is a live question about it.** Every such
seam must have a non-memory implementation, or an entry arguing that it should not — and *ephemeral is a real
answer*, not a loophole, for something whose own documentation says it is best-effort.

## 6. Budgets: the branch is the finest scope

Quotas can be scoped by branch, keyed on the `(project, branch)` pair — so branches of one project, and
same-named branches of different projects, are budgeted independently. It sits below the identity, tenant and
project scopes, and it is the one that lets a long-running experimental line be capped without capping the work
it branched from.

## 7. What is not here

**Branches are created and committed to; they are not deleted.** There is no delete-branch verb on any surface.
A branch that has served its purpose is merged, or simply stops advancing, and its versions stay reachable in
history — which is consistent with a store whose history is append-only in the first place, and with tags, whose
whole job is to keep naming a version after the line that produced it went quiet.
