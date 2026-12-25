# A Sapwood model synced through Vellum

For an app that edits an Ecore model in the browser and wants it shared: several people, offline edits, merges, a
server that keeps every version. The app works on a Sapwood resource, as it would on an EMF resource on the desktop;
a `SapwoodBinding` does the Vellum side. *On npm as `@emf-vellum/sapwood`: see [README.md](README.md).*

## Open

```ts
import { ResourceSet } from "@emf-sapwood/core";
import { SapwoodBinding } from "@emf-vellum/sapwood";

const set = new ResourceSet();
set.packageRegistry.register(pkg);                       // your metamodel, from its .ecore or generated code
const resource = set.createResource("mem:/library.xmi", { useUUIDs: true });
const binding = await SapwoodBinding.open(resource, pkg, workspace);   // workspace: a WorkspaceFacade
```

`open` fills the empty resource from what the workspace holds and starts recording. Keep the binding for as long as
the workspace is open. After the workspace reopens, open a new binding over a new resource, or call `reload()`.

## Edit, then sync

Edit the resource through Sapwood: `eSet`, `eUnset`, list `add`, `move` and `remove`, `create` and add to a
containment. The binding records each change as the operation the desktop would record for the same edit; the spike's
parity gate holds the two recorders to the same operations.

```ts
item.eSet(titleFeature, "Dune");
await binding.sync("Catalogued Dune");    // { update: "MERGED" | "UP_TO_DATE" | ..., commit: "COMMITTED" | null }
```

`sync` records, updates, and commits if the update merged cleanly. Each step is also there on its own: `record()`
hands the recorded edits to the workspace (it is pending from then on, and survives a reload), `update(policy)` takes
what others committed, `commit(message)` sends what is pending.

After an update or a commit the resource is what the workspace holds. Only the elements the call changed are touched,
so a sync costs about the size of the change, not of the model: one remote edit on a 100,000-element model took
1.6 ms to update and 0.3 ms to bring into the resource (ADR 0022 §11g).

## What the binding takes care of

- **Both ends of a two-way reference** are set by Sapwood and recorded as a whole pair, so the server never holds
  half of one.
- **Uniqueness** comes from the metamodel: two people adding the same entry to a unique list end up with it once.
- **Derived and transient features** are not recorded: Vellum stores what the metamodel stores.
- **A delete's leftover references.** A plain `remove`, like a cut, leaves references to what it removed; the commit
  removes them, and the resource follows.
- **Containment loops.** Two people each moving an item under the other's is merged without the loop, and the server
  refuses one that gets past a merge.

## What it does not do

- **Answer a conflict that needs a person.** Under `PreferLocal` or `PreferIncoming` the merge decides; under a policy
  that asks, `sync` returns the update's status and commits nothing. Resolve through the workspace, then `update`.
- **Follow a project to another metamodel.** When the project is upgraded and nothing is uncommitted, the workspace
  reloads and the binding throws `MetamodelUpgradedError`, then and from then on, with the resource as it was. Load the new
  metamodel and open a new binding over an empty resource.
- **Show who changed what.** The workspace has that; the resource holds the model.
- **Bundle itself.** The package ships TypeScript sources. An app's bundler builds it, and must load one copy of
  Sapwood and of `@emf-vellum/client`: [`vellum-example-sapwood`](../vellum-example-sapwood/README.md) does it with Vite's
  `resolve.dedupe`, and is the browser app this binding runs in, in CI, against the live server.

## The example

`example/two-librarians.ts` is the whole flow in one function: two librarians, one offline, both retitling the same
item. `npm run example` prints what happened.
