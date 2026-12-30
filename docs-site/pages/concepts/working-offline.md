---
drawn_from:
  docs/Vellum-Specification.md: 08bc24fcd0e6afaf
  docs/design/the-pending-log.md: 4a0d88a0a9f744e4
  docs/design/vellum-offline-client.md: 91049f769b98a577
  docs/design/sync-and-rebase.md: e85b3918a3700de1
---

# Working offline

A Vellum workspace needs the server for two things: committing, and fetching what others committed. Everything
else, editing included, happens locally, so work carries on with no connection and catches up at the next sync.
This page explains what a workspace keeps on disk, what survives a crash, and what happens when the network comes
back.

## What a workspace keeps

![A workspace's visible state is its committed base plus pending operations, kept durably with sync metadata; the attachment cache sits apart from the model](../../../docs/guide/illustrations/svg/12-offline-workspace.svg){ .diagram }

| | Holds | Changes |
|---|---|---|
| **The base snapshot** | The model as of the last version this workspace synced with | On sync |
| **The pending log** | Every operation recorded since then, not yet committed | On every edit |

The model you see is the base with the pending operations replayed on top. Keeping the two apart is the design: the
pending log is the only record of work nobody else has, so it is the part with the strict guarantees, and a damaged
base can be repaired without losing it.

```mermaid
stateDiagram-v2
    [*] --> InSync: share or checkout
    InSync --> Pending: edit (recorded to the pending log)
    Pending --> Pending: more edits, online or not
    Pending --> InSync: push (committed, base advances)
    InSync --> InSync: update (others' work arrives)
    Pending --> Conflicted: update finds a hard conflict
    Conflicted --> InSync: resolve with a policy
    Conflicted --> Pending: decline (nothing changed)
```

## What survives a crash

- **An edit is durable before it returns.** Recording an operation writes it to the pending log first, so a
  process that dies a moment later loses nothing it acknowledged.
- **A half-written operation is dropped, never half-applied.** If the process dies while an operation is being
  written, that operation was never acknowledged, so discarding it loses nothing anyone was promised. Applying half
  of it could corrupt the model.
- **A sync cut short reopens as before it or after it, never as a mixture.** The base and the pending log move
  together: the change to the base is recorded before the log moves, and on reopening the workspace keeps whichever
  side the log names. A workspace that cannot tell refuses to open rather than show a base that does not match its
  version.
- **A merge that waits for its commit is kept whole.** After [merging a branch](conflicts-and-merging.md#merging-a-branch), the
  pending log holds the changes and the version they came from, written in one step.
- **Reopening is not a special mode.** The workspace reads the base and the log, replays the pending operations,
  and carries on exactly as before. Nothing downstream knows it recovered.

Before a commit, the pending operations are tidied: an edit and its undo cancel out and store nothing.

## When the network comes back

`push` commits first, and only updates if the server has moved on.

![Edits go to a durable pending log offline; on reconnect the client commits, updates and rebases if the server moved, then commits again](../../../docs/guide/illustrations/svg/06-offline-and-reconnect.svg){ .diagram }

1. **Commit.** Send the pending operations with the version they were made against.
2. **If the server refuses because someone else committed first:** update, merge any conflicts under your policy
   (see [Conflicts and merging](conflicts-and-merging.md)), and commit again on top.

Committing first is what makes recovery safe. Suppose a commit reached the server but its reply was lost. On
reopening, the workspace still holds those operations as pending. Committing again is either refused as stale or
recognised by its idempotency token, so it is applied once. Updating first would apply the committed change *and*
replay the pending copy of it. For an operation like adding to a list, that adds the value twice.

A push ends in one of four ways:

| Outcome | Means |
|---|---|
| **Committed** | The new head version |
| **Nothing to commit** | Nothing was pending; you get the current version, not an error |
| **Conflict** | Your policy declined to settle a hard conflict, so you get the decisions to answer |
| **Invalid** | The server will never accept these operations. Retrying will not help; the reasons say what to fix |

A login that expired while you were offline is renewed when the workspace first needs the server, not before:
editing never waits on it.

## When a project is closed for maintenance

An operator can close a project to changes for a while. You can go on reading, updating and editing. A commit is refused
with the operator's reason, as a `ProjectInMaintenanceException` in Java (`SyncRefusal.Kind.MAINTENANCE`) and an
`UnavailableError` whose `kind` is `"maintenance"` in the browser, and your edits stay pending. Show the message and let the
user try later rather than retrying in a loop: it can last minutes.

## When the model itself is upgraded

When an operator upgrades a project to a new version of its metamodel, no list of changes leads from an older copy to the
upgraded project. An update from such a copy is refused with `ModelUpgradedException`, and the copy and its uncommitted
edits stay as they are. Without uncommitted edits, check the project out again. With them, a Java client can bring them
along:

```java
CarriedAcross carried = EmfWorkspace.of(connection).declaring(NEW_NS_URI)
        .carryAcrossUpgrade(projectId, oldPackage, newPackage, keptCopy, upgrade, new AbortOnHardConflictPolicy());
EmfWorkspaceProject project = carried.project(); // at the upgraded version, the edits pending in the new model
```

`upgrade` turns a state of the old model into one of the new. It must be the upgrade the server ran, and it must keep
element ids. Vellum checks that it gives the server's result before it trusts it with the edits. If they can't be carried,
`UpgradeNotCarriedException` says why, and nothing has changed.

An edit arrives as the difference it made. An edit to something the new model dropped is lost, and
`carried.withoutEffect()` names the elements, so that you can tell the user.

In the browser, a workspace without uncommitted edits takes the upgraded project by itself on its next `update()`, and the
outcome says so with `reloaded: true`. Names in the model may have changed, so an app built for the old model should ask its
user to load the new build. The browser client can't carry edits across: with uncommitted ones, `update()` throws a
`ConflictError` whose `reason` is `"model-upgraded"`, and the edits stay where they are. `revert()` gives them up, and the
next `update()` reloads.

## The same model in the browser

The browser client, `@emf-vellum/client`, works the same way, with its pending log and snapshot stored in the browser
and the merge engine running in a web worker. The two implementations are held to each other by a shared corpus of
merge cases, which both must agree on.

![A Java application uses the workspace SDK and the Java merge core; a browser application uses the TypeScript client in a web worker and the transpiled merge core; both talk to the same server](../../../docs/guide/illustrations/svg/14-java-and-browser.svg){ .diagram }

!!! contributors "For contributors"

    This page is drawn from §7 of the [specification](../../../docs/Vellum-Specification.md) and from the
    notes on [the pending log](../../../docs/design/the-pending-log.md),
    [the offline client](../../../docs/design/vellum-offline-client.md) and
    [sync and the rebase loop](../../../docs/design/sync-and-rebase.md). They are in the source repository, which
    needs access, and the site's build fails when one of them changes until this page has been checked against it
    again.
