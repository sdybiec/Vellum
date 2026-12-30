---
drawn_from:
  docs/Vellum-Specification.md: e8bf12b510ac6923
  docs/design/the-conflict-inbox.md: 74721e800a2fdeee
  docs/design/sync-and-rebase.md: e85b3918a3700de1
  docs/design/customizing-conflict-detection.md: 211e60a870fcbb71
  docs/design/reserved-settings-model.md: b189fa743f48bfce
---

# Conflicts and merging

When two people edit the same model offline, most of what they do combines without anyone noticing: one renames a
book, the other adds a writer, and both changes land. Vellum can tell, because it compares the **operations** each
side recorded, not two versions of a file. This page explains when two operations conflict, which conflicts need a
person, and what happens once one has chosen.

## When two edits conflict

Two operations conflict when the result of applying both depends on which goes first, or when applying one makes
the other meaningless. Vellum checks this on the level of each element's attributes and references.

| Ada does | Bob does | Result |
|---|---|---|
| Retitles book `b0` | Adds a writer | **No conflict**: different elements |
| Retitles book `b0` | Changes `b0`'s page count | **No conflict**: different features |
| Sets `b0`'s title to *A* | Sets `b0`'s title to *B* | **Hard**: one title has to win |
| Deletes book `b0` | Retitles book `b0` | **Hard**: the retitle has nothing left to apply to |
| Removes `w0` from a list | Adds `w0` to the same list | **Hard**: presence, not order |
| Adds a book to the stock | Adds a different book to the stock | **Soft**: both are kept; only their order differs |

**Soft** conflicts are merged for you. Both changes go in, and you get a warning, because what is at stake is a
secondary property such as the order of a list. **Hard** conflicts are the ones where both changes cannot coexist
without losing what one side meant, so they wait for a choice.

!!! note "Conservative by design"

    Working out exactly which operations conflict would be too expensive, so Vellum approximates, in one direction
    only. It may report a conflict where none strictly exists; it never misses a real one.

Some problems only show on the whole model, such as a cycle in a hierarchy the metamodel forbids. The server checks
those in the background, at an interval, and reports them as warnings, without stopping anyone's work.

![Three layers: structural validity checked by the repository, metamodel conformance by an optional server check and the binding's validator, and domain correctness by the application](../../../docs/guide/illustrations/svg/18-integrity-and-validation.svg){ .diagram }

## A choice is a cluster, not a pair

Conflicting operations are grouped before you are asked anything. One **decision** is a set of local operations and
a set of incoming ones that hang together: accepting one side means rejecting the other. So a decision may cover
several operations on each side.

That grouping has a consequence worth showing anyone who chooses. Keeping *their* side of a decision drops your
operation **and every local operation that depends on it**. The SDK computes that set, so a merge screen can show
the full cost of a choice before it is made.

## Three ways to answer

| Answer | In the SDK | Means |
|---|---|---|
| A blanket policy | `PreferLocalPolicy`, `PreferIncomingPolicy`, `TimeBasedLwwPolicy` (last writer wins), a per-feature policy | One rule for every decision in the merge |
| A walk through the decisions | `InteractiveMergePolicy`, which asks for each decision in turn | A different side for each collision |
| Not now | The prompt returns nothing | The workspace is left exactly as it was |

A plain `update()` under the default policy reports a conflict and applies nothing; `resolve(policy)` then answers
it, as the guide's [collision](../guides/share-and-sync.md#when-edits-collide) does. Declining is not an error: the
project stays conflicted, and the user updates again when ready.

## What happens after you choose

Vellum works out three versions of the model: the one you both started from, yours and theirs. It puts the result together
from them property by property, with your answers where both sides changed the same thing. What turns their version into the
result becomes your new pending changes.

- **The side that loses goes back to how it was** before either of you changed it. A book you moved onto a shelf that the
  other person deleted is back on its old shelf.
- **Keeping your side brings back what they deleted**, with your edit in it. If they had edited it before they deleted it,
  those edits are kept too.
- **Cutting and pasting an element is a move**, so an edit that someone else made to it meanwhile goes with it.
- **Undo still works after a merge.** Undoing something from before it puts the old value back as a new edit.

This holds for EMF models, and in the browser for a project shared with a metamodel. Without one, or with
[conflict rules of your own](#conflict-rules-of-your-own), the operations you kept are applied again on top of theirs instead. An element
that the other person deleted then stays deleted.

`push` uses the same machinery. It tries to commit first. If someone else's commit got there first, it updates,
merges under the policy you gave it, and commits on top. That is the rebase in the guide's
[fifth step](../guides/share-and-sync.md#5-push-and-update).

## Merging a branch

A project can have branches beside `trunk`. `EmfWorkspace.onBranch` opens a project on one, and merging it back asks the same
questions as an update does, with local being the branch you are on:

```java
EmfWorkspaceProject trunk = EmfWorkspace.of(conn).checkout("library", LibraryPackage.eINSTANCE);
trunk.mergeBranch("second-edition", new AbortOnHardConflictPolicy());
```

In the browser it is `ws.mergeBranch("second-edition")`.

- **Nothing is committed.** The other branch's changes are pending edits afterwards, beside any you already had. Look at them,
  change them or revert them. The next commit records which version was merged.
- **If a conflict needs a person, nothing has changed.** Ask, then merge again with the answers.
- **Merging again brings only what is new** since the two branches last met, whichever way that merge went.
- **A merge can bring no edits**, because you kept your side throughout. Commit it all the same: that is what stops the next
  merge from asking again.

## Fitting conflicts to your metamodel

The default rules know nothing about your metamodel: every many-valued reference is treated as ordered, and nothing
is assumed unique. A `FeatureConflictPolicy` adds what the metamodel means, by feature name:

- **Order does not matter.** For a feature declared unordered, a soft ordering conflict becomes no conflict. A hard
  add-against-remove stays hard, because it is about whether the element is there at all.
- **A key must be unique.** For a feature keyed by an attribute, two people adding *different* elements with the
  same key at the same time is a hard conflict. An element whose key is not set yet shares it with nothing, so two
  people can each add a blank one.

```java
FeatureConflictPolicy.builder().unordered("tags").keyedBy("books", "isbn").build();
```

Or derive it from the metamodel: `EmfModelMapper.conflictPolicy(ePackage)` reads unordered references from
`isOrdered() == false` and keys from containment targets with an ID attribute. An `EAnnotation` with source
`http://humanfactor.com/emf/conflict` overrides either. Neither policy applies by itself: build the
`SynchronizationController` with `new ConflictDetector(new FineGrainedConflictStrategy(policy))`. To have the rules
apply in every client without code, put them in the project's settings, below.

A duplicate key can also arrive across two *separate* commits, which no merge ever compares. The server checks for
that too, for every key the project declares in its own settings, below.

### Keys your metamodel already declares

If a reference in your `.ecore` has `eKeys`, there is nothing to configure. Two elements of one owner's list may not
have the same key, exactly as EMF's own validation has it: a key can be several attributes, and two different
libraries may each hold a book with the same one.

- **In a merge**, two people whose edits only *together* make a duplicate are asked about it as a conflict. Say Ada
  renames one book to *Emma* while Bob adds another *Emma*. Taking hers drops Bob's edit. Keeping his keeps both books,
  because the choice never deletes someone else's work; one of them then needs another title.
- **At the server**, a duplicate is recorded, or refused if the project refuses metamodel violations. Only a duplicate
  the commit introduces is refused. One that was already there does not stop unrelated work.

This differs from `keyedBy` above, which is one attribute and holds across the whole project.

Not every duplicate is worth stopping a merge for. A desktop application can say which keyed lists its merges ask about;
in the others, both edits merge:

```java
EmfWorkspace.of(conn).askingAboutDuplicatesIn(list -> list == LibraryPackage.Literals.LIBRARY__BOOKS);
```

The choice is asked for again at each merge, so it can follow a setting. It changes only what this application asks. A
project that refuses metamodel violations still refuses the commit, until one of the two elements is changed.

## Conflict rules of your own

Some rules are about your domain rather than a feature. Say only one document may be published at a time: two people
publishing two different documents touch nothing in common, so no built-in rule pairs their edits. You can add one by
saying what an edit *claims*. Two edits conflict where their claims do:

<!-- source: repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/client/workspace/AWorkspacesOwnConflictRulesReachEverySyncTest.java#reserving -->
```java
/** One slot for the whole project: publishing any document claims it. */
private record Publishing(ModelElementId document) implements Reservation {
    @Override public Severity conflictsWith(Reservation other) {
        return other instanceof Publishing p && !p.document.equals(document) ? Severity.HARD : Severity.NONE;
    }

    @Override public List<Object> keys() {
        return List.of("publishing");
    }
}

private static final ReservationContributor ONE_PUBLISHED = (operations, claims) -> {
    for (AbstractOperation op : operations) {
        if (op instanceof AttributeOperation a && a.featureName().equals("status")
                && "published".equals(a.newValue())) {
            claims.add(new Publishing(a.modelElementId()));
        }
    }
};
```

Give the rule to the workspace, and every handle taken from it applies it to `conflicts`, `update`, `resolve`, `push`
and `sync`:

```java
EmfWorkspace.of(conn).reserving(ONE_PUBLISHED).checkout("docs", metamodel);
```

- **A rule can raise a conflict, never hide one.** The built-in rules and the project's settings still apply.
- **Claims are compared only when they share a key**, so give claims that can conflict the same `keys()`.
- **A project with such a rule merges edits**, not versions, so [what an answer does](#what-happens-after-you-choose)
  is a little different.
- **Keeping your side does not undo theirs.** It puts your edits back on top of the server's version. If both documents
  are then published, it is for the person or your code to put one back.
- **It holds only in the clients that install it.** A browser, or a client without the rule, merges without it, and the
  server does not check it. If the project's settings can say it, say it there.

Without an `EmfWorkspace`, call `withReservations` on the `SynchronizationController` or the `WorkspaceSdk`.

## Settings that belong to the project

Everything above can also be kept in the project itself: which side wins when nobody is asked, and rules for
particular features, such as an order that does not matter, a key that must be unique, or a join. Then everyone who
syncs the project resolves conflicts the same way, and a change to the settings is versioned like any other edit.

<!-- source: repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/conflict/ProjectSettingsAcrossClientsTest.java#project-settings -->
```java
settings.setConflictPolicy("KEEP_THEIRS");
settings.addRule("books", null, "isbn", null); // no two books may share an isbn
```

`settings` is a project's `settings()`. The edits are recorded and pushed like any others, and four rules govern them:

- **Only a project admin can change them.** The server refuses the whole push from anyone else.
- **They take effect once they are pushed.** Until then they are a local edit, and your own syncs still use the
  settings everyone else has, so an unpushed change cannot decide how its own sync resolves.
- **A conflict on the settings themselves is always put to a person.** No automatic policy settles one, so a
  headless client's sync stops and leaves the workspace as it was. The browser client answers conflicts with one
  rule for the whole merge and never as a person, so there the way out is to revert, which discards every pending
  edit, and update again.
- **The project's settings beat your own.** Where they name a policy, it is the one every automatic resolution
  uses. Your own choice still applies to projects that name none.

To see the rules applied, [What happens when two people edit the same model](merge-cases.md) lists every case the
merge is tested against: what each person did, the policy, and what the model was afterwards.

!!! contributors "For contributors"

    This page is drawn from §8 and §9 of the [specification](../../../docs/Vellum-Specification.md) and from
    the notes on [the conflict inbox](../../../docs/design/the-conflict-inbox.md),
    [sync and the rebase loop](../../../docs/design/sync-and-rebase.md) and
    [customizing conflict detection](../../../docs/design/customizing-conflict-detection.md). They are in the source
    repository, which needs access, and the site's build fails when one of them changes until this page has been
    checked against it again. The project's own settings are described in
    [the reserved settings model](../../../docs/design/reserved-settings-model.md), whose "As built" section says what
    exists and where it departs from the design.
