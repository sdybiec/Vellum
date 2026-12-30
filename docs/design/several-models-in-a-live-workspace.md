# Design note — Several models in a live workspace

**Status:** **partly built**: section 2 is built; sections 3 to 5 are a proposal. · **Scope:** what the EMF client kit and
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
| Open a project with a tree through `EmfWorkspace` | refused: `no EClass 'ProjectStructure' reachable from` the metamodel |
| Commit declaring a second metamodel | refused as metamodel skew: a project records one |
| Use two metamodels that each declare `Book` | an element carries only `Book`; `EmfTypes` refuses the name, `StructuredEmfProject` gives it to the first metamodel listed |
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

## 3. One live resource for each model

`EmfWorkspace` gains a way to open a project as several models. The handle holds one `ResourceSet` with a resource for
each `Model` node, and the tree beside them in a neutral store, as `File` nodes are kept today
(`EmfProjectWithFiles`).

- **One index of ids over all the resources.** Not one `EmfProject` for each model, as `StructuredEmfProject` has for
  each metamodel: that one cannot hold a reference from one model to another, and links between models are a main
  reason to put them in one project.
- **An element is in the resource of the root that contains it.** A root belongs to the `Model` node that names it. A
  root no node names yet (an operation creates the root before its node) waits in a holding resource and moves when the
  node arrives.
- **One recorder and one command stack for each resource**, all writing to the project's one pending list. So undo is
  for each model, and commit, update and conflicts stay for the whole project.
- **A kept copy is still one unit**: a file for each model and one for the tree, written first and switched to
  together, with one pending list and one history check.

A project without a tree opens as it does today, through the calls that exist now.

## 4. Several metamodels, and classes of one name

These are two questions with one answer.

**Proposal.** The metamodel a project records stays what it is: the one its unqualified type names belong to. Any
further metamodel is named by the `Model` nodes that use it, and its elements carry a qualified type,
`<nsURI>#<name>`.

- **Nothing stored changes.** A project with one metamodel reads and writes exactly as before.
- **Adding a metamodel never changes what an existing element means.** Qualifying only the names that clash would: the
  day a second `Book` arrives, every stored `Book` becomes ambiguous.
- **The server can still refuse an out-of-date client.** A commit declares every metamodel the client was built with
  that it writes to. The server accepts one that is the project's recorded metamodel, or that a `Model` node names at
  the head or in this commit. A client still on `library/1` after the project moved to `library/2` is refused as today.

**What has to learn the qualified form**: the EMF, JSON-LD and Sapwood bindings; the conformance check, which needs a
schema for each metamodel; rules that name a type, in access control and project settings; labels; and the browser
client.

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
this. Until it is built, the server refuses to upgrade a project that uses more than one metamodel.

## 6. Order

1. Section 2. Built.
2. Section 3, for a project whose models share one metamodel. Useful without the rest.
3. Section 4.
4. Section 5.

An older client cannot open a project that has a tree. It is refused when it opens the project, before it can write.
