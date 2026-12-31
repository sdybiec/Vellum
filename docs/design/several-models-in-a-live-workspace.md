# Design note — Several models in a live workspace

**Status:** **partly built**: sections 2 and 3 are built; section 4 is built for EMF and the server, and not for the browser; section 5 is a proposal. · **Scope:** what the EMF client kit and
the server need so that an application can open a project with folders and several models, each as a live EMF
resource, and work on it as it does on a project with one model · **Related:**
[reserved-structure-metamodel.md](reserved-structure-metamodel.md) (the folder tree),
[vellum-offline-client.md](vellum-offline-client.md) §6.5 (equal names),
[server-metamodel-understanding.md](server-metamodel-understanding.md), ADR 0008, ADR 0019.

## 1. Where it stands

A project can hold a tree of `Folder` and `Model` nodes. The workbench browses it, and `ResourcePerModelMapper`
converts a whole project to one resource per model and back. An application built on `EmfWorkspace`, which adds
keeping, resuming, offline opening, undo and conflicts, cannot use any of that:

| Tried | What happens today |
|---|---|
| Open a project with a tree through `EmfWorkspace` | was refused: `no EClass 'ProjectStructure' reachable from` the metamodel; opens as several models (section 3) |
| Commit declaring a second metamodel | refused as metamodel skew: a project records one. No declaration is needed for a second one (section 4) |
| Use two metamodels that each declare `Book` | an element carries only `Book`; `EmfTypes` refuses the name, `StructuredEmfProject` gives it to the first metamodel listed; now stored qualified (section 4) |
| Two users add the first folder before syncing | the second could never commit; fixed (section 2) |
| Two users use one name in one folder | both are kept, nobody is told; can now be settled (section 2) |

## 2. Starting a tree twice, and equal names (built)

The structure root's id is fixed, so two users can both create it. The merge now treats a second create of a reserved
element (`ReservedIds`) as the same element. `DirectoryFacade.listExistingModel` gives the model a project began with
a node whose id follows from the model's root, so that two users who each list it list it once.

A merge keeps both nodes when two users use one name, as it always has: neither changed the other's node, so there is
no conflict to ask about. `settleNames()` renames afterwards. What is already committed keeps its name, and the suffix
follows from the node's id, so two clients that settle the same clash agree. It is a call, not part of the merge,
because an application may prefer to ask its user.

## 3. One live resource for each model (built)

`EmfWorkspace.withSeveralModels()` opens a project as several models, by every call that opens one: checkout, share,
create locally, resume, and open a kept copy. The handle then answers `models()`, one for each `Model` node that names
a root, each with a live resource of its own; `directory()`, the folders; and `createModel` and `deleteModel`, which
change content and node as one operation. All the resources are in one `ResourceSet`, and the tree is beside them in a
neutral store, as `File` nodes are (`EmfProjectWithFiles`). Without the call a handle is what it was.

- **One index of ids over all the resources.** Not one `EmfProject` for each model, as `StructuredEmfProject` has for
  each metamodel: that one cannot hold a reference from one model to another, and links between models are a main
  reason to put them in one project.
- **An element is in the resource of the root that contains it**, and a root is in the resource of the `Model` node
  that names it. Any other root is in the handle's own `resource()`, and moves when a node names it. A resource goes
  by its root, so renaming or moving a model leaves its editor and its undo alone.
- **One recorder and one command stack for each resource**, all writing to the project's one pending list. So undo is
  for each model, and commit, update and conflicts stay for the whole project. The recorders share what they have seen
  move and what a running command has collected, because a move or a two-way link between two models notifies in both
  resources and is one edit.
- **Undo adds the opposite edit when another model's edit came after.** The pending list is shared, so an edit in one
  model always buries the last edit of the other. Discarding the history there, the default with one model, would leave
  each model one step of undo.
- **A kept copy is one file**, the whole project with its tree in the wire form. The proposal was a file for each
  model. XMI would have named elements of another model by its file, and every file would have had to be switched to
  together. A copy kept of the project as one model still opens, with its uncommitted work.
- **A tree node says so in its id**, which starts with `structure:`. Its type cannot: an application may have a class
  `Folder` or `Model` of its own. Nodes made before this are told by type, or by their containers up to the root.

Not covered yet: carrying uncommitted work across an upgrade (refused, with a message that says to commit first), and
`EmfFollower`, which still opens a project as one model.

**Merges this made easier to reach.** A random test of two clients found merges that failed, each in a project of one
model too. They are fixed, and the random tests no longer stay off them (`ADeletedElementComesBackAsItWasTest`):

| Two users | What happened | Now |
|---|---|---|
| One deletes an element the other's elements still refer to, by a two-way reference, and the merge brings it back | the clients differed, or the update failed with "the merged result did not land" | the object that was removed is the element again, not a second object of the same id |
| One deletes an element and adds the same one back, and the other links to it | the same | the same, and a paste is rejected with the cut it depends on |
| Both delete one element, and one of them had just added something inside it, in edits that are commands | the second commit was refused, "delete of unknown element" | a delete that is kept names only what is there |
| One pastes an element whose links lead to something deleted since the cut | every commit was refused, "reference to unknown element" | the commit leaves those links out |

One is left, about 1 in 20,000 random sessions. A user who keeps their own side moves an element into a container the
other user deletes, deletes that element, and adds another to the list it came from. The merged edits then take the
deleted one out of its old list after the add instead of before it, and that list's order differs between the user and
the server until the project is checked out again.

## 4. Several metamodels, and classes of one name

These are two questions with one answer.

**Accepted 2026-12-30. Built 2026-12-31 for EMF and the server.** The metamodel a project records stays what it is: the one its unqualified type names belong to. Any
further metamodel is named by the `Model` nodes that use it, and its elements carry a qualified type,
`<nsURI>#<name>`.

- **Nothing stored changes.** A project with one metamodel reads and writes exactly as before.
- **Adding a metamodel never changes what an existing element means.** Qualifying only the names that clash would: the
  day a second `Book` arrives, every stored `Book` becomes ambiguous.
- **The server can still refuse an out-of-date client.** A commit declares the project's recorded metamodel as before,
  so a client still on `library/1` after the project moved to `library/2` is refused as today. A further metamodel needs
  no declaration. The note first asked for one, but the type of every element already names its metamodel. A client that
  lacks `film/2` cannot open or update a project that has elements of it, so it has no commit to be refused.

**In an application.** `EmfWorkspace.withSeveralModels(EPackage...)` takes the further metamodels the application knows,
and `createModel(folder, name, content, root, metamodel)` says which one a new model is of. Whether a class is qualified
follows from the recorded metamodel alone (`EmfTypeNames`), so two applications with different further metamodels call it
the same. The recorded metamodel includes every package its references reach. Elements of different metamodels can refer
to each other. A user whose application lacks a metamodel is told which one, when opening the project or when updating,
and an open copy keeps its uncommitted work.

**On the server.** The conformance check judges each element by its own metamodel. It takes the recorded one from what
the project stores, and a further one from the server's metamodel catalogue: publish it there
(`putCatalogMetamodel`) before the first commit that uses it. Where the policy refuses commits, an element of a metamodel
the catalogue lacks is refused, with a message that says so; elsewhere it is reported. The schema a client is given has
the classes of all of them, as they are at the head of the trunk.

**What needed no change**: project settings, whose rules name features and not types, and quotas for each type, which
compare whole names. A quota on films' `Book` names `<nsURI>#Book`. Labels show `Book`.

**Not covered yet:**

- **The browser.** The Sapwood binding cannot open a project with folders at all, so it has not met a qualified name.
  Both come together.
- **JSON-LD and Rubric tools** know one metamodel, and take a type by the part after its `#`. Use them on projects of one.
- **`StructuredEmfProject`**, which has one resource for each metamodel, keeps an element with a qualified type and does
  not show it.
- **The containment published for a project when it is shared** covers the recorded metamodel. Server checks that go by
  it, rather than by the schema, do not see a further one's containment.

Alternatives considered:

| Alternative | Why not |
|---|---|
| Refuse a metamodel that declares a class name the project already uses | Small, but names such as `Library`, `Person` and `Model` are common, and the user meets the refusal only when adding a document |
| Work the class out from the `Model` node that contains the element | An element arrives before its container is known, and a reader of one element or one operation would need the whole project |
| Record a list of metamodels with the project | A second record of what the `Model` nodes already say, which a merge could make disagree with them |
| Declare nothing for projects with several metamodels | Works today, and gives up the refusal that keeps an out-of-date client from damaging a migrated project |

## 5. Upgrades

An upgrade rewrites a project from one metamodel to its successor. With several, it has to convert only the elements of
the one that moved and leave the others alone, and update the `Model` nodes that name it. Nothing before section 4 needs
this. Until it is built, the server refuses to upgrade a project that has
elements of more than one metamodel.

## 6. Order

1. Section 2. Built.
2. Section 3, for a project whose models share one metamodel. Built.
3. Section 4. Built for EMF and the server; the browser comes with folders there.
4. Section 5.

An older client cannot open a project that has a tree. It is refused when it opens the project, before it can write.
