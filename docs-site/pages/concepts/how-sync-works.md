# How sync works

Vellum versions a model by the **operations** that change it, not by its serialized files. A workspace records
each change as it happens: set this attribute, add that element, move one across a containment. Commit, update,
conflict detection and merge all work on those operations, on the model level, so a merge can never produce an
invalid serialization or a dangling reference.

![A file diff shows changed text in library.xmi; Vellum records an attribute operation on book b0: feature title, Foundation to Dune](../../../docs/guide/illustrations/svg/02-files-vs-model-operations.svg){ .diagram }

## Commit: optimistic, no lock

A commit sends the workspace's pending operations, with the version they were made against. It succeeds only if
that base is still the branch head. If someone else committed first, the server rejects it, and the workspace has
to update first. No lock is held.

![The commit protocol: accepted when the base is the head, rejected when another commit moved it](../../../docs/diagrams/commit-protocol.svg){ .diagram }

## Update: pull, detect, merge

An update fetches the operations committed since the workspace's base. With no local edits pending, they are
applied as they are. With edits pending, Vellum compares the incoming operations with the local ones. Edits that
do not interfere are both kept. Hard conflicts go to the merger, where a policy or the user chooses per element,
and the merged result is recorded again on the workspace.

![Ada retitles book b0 while Bob changes its page count; Bob commits first, Ada rebases and commits, and both edits are kept](../../../docs/guide/illustrations/svg/07-non-conflicting-merge.svg){ .diagram }

![The update protocol: apply directly, or detect conflicts and merge first](../../../docs/diagrams/update-protocol.svg){ .diagram }

The SDK's `push` does both halves: when the base is stale it updates, merging under the policy it was given, and
commits on top. That is the rebase in the [guide's fifth step](../guides/share-and-sync.md#5-push-and-update).

## Sync: when a retry loop is not acceptable

`sync` runs update and commit under a project lock, so no other commit can interleave. It suits workflows that
need a guaranteed round trip rather than optimistic retries.

![The sync protocol: lock, update, merge, commit, release](../../../docs/diagrams/sync-protocol.svg){ .diagram }

## Offline

A workspace needs the server only to commit and update. Everything else, including editing, undo and the record of
pending operations, is local, so work continues while offline and converges at the next sync.

## Go deeper

- [Conflicts and merging](conflicts-and-merging.md): when two edits conflict, which ones need a person, and what
  happens once one has chosen.
- [Working offline](working-offline.md): what a workspace keeps, what survives a crash, and what `push` does when
  the network comes back.
- [The checkout sequence](../../../docs/published/vellum-checkout-sequence.html): what a checkout does, step by
  step, from the request to the model in the workspace.
- §7 of the [specification](../../../docs/Vellum-Specification.md) is the full protocol, with the cases these
  diagrams leave out.
