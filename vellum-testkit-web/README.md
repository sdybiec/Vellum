# `@emf-vellum/testkit` — the testing kit

Test an offline-first Vellum app without a Web Worker, a J2CL engine bundle, or a server.

```ts
import { openTestWorkspace, project, edit, attribute } from "@emf-vellum/testkit";

const ws = await openTestWorkspace({ initial: project({ book: { title: "orig" } }) });

await ws.facade.edit([edit(await ws.facade.project(), "book", "title", "edited")]);
await ws.facade.commitWithRebase("my edit");

expect(attribute(ws.server.state(ws.projectId), "book", "title")).toBe("edited");
```

## What is real, and what is not

The temptation with a kit like this is to ship a hand-written `FakeFacade` — an object with the right method names
that returns plausible values. That is a second implementation of the workspace verbs, and it starts lying the day
the first one changes.

So `openTestWorkspace` does not do that. It builds the **real** `WorkspaceFacade`, over the **real** `WorkspaceHost`,
over the **real** `MemoryWorkspaceStore` and `MemoryPendingLogStore`, over the **real** worker RPC protocol. Two
things are substituted, and they are exactly the two a unit test cannot have:

| Substituted | Why | What is lost |
| --- | --- | --- |
| The J2CL engine bundle | It is a Maven build artifact loaded by a classic Web Worker. | The **merge algebra** — no operation normalization, no reference reconciliation, no delete handling. Get it back with [the real engine](#merging-for-real). |
| The network | There is no server in a vitest process. | Nothing about the client; `MemoryVellumServer` implements the same `SyncEndpoint`. |

Everything between those two is production code, which is why the behaviours that matter most offline are the real
ones rather than approximations of them: the durable pending log, the base snapshot, the write lock, the commit
token, and `checkout`-recover.

**The stand-in engine does not merge like the product, and it is not meant to.** It reconciles attribute edits and
nothing else. Vellum proves the real algebra against the Java goldens in `vellum-engine-mergecore/parity` and in real
Chromium against a live server in the [torture tiers](../docs/design/spa-offline-torture-test-harness.md); a second
implementation of it here would be a thing to keep in step, not a proof. So when *how your edits merge* is what a
test is about, do not approximate it: run the real engine.

## Merging for real

```ts
import { loadEngineBundle } from "@emf-vellum/testkit/engine";   // Node only
import { openTestWorkspace, expectWellFormed } from "@emf-vellum/testkit";

const engine = loadEngineBundle();   // the bundles @emf-vellum/engine carries; or pass a directory
const ws = await openTestWorkspace({ engine, initial });
```

`loadEngineBundle` loads the transpiled engine — the same `Merger` the browser, the desktop and the server run — into
the test process. With it:

- **The workspace merges with the real algebra**: operation normalization, delete-versus-reference reconciliation,
  lists, maps, feature maps, moves. `test-engine/real-merges.test.ts` runs one scenario both ways: on the real engine
  a reference to an element someone else deleted is reconciled away, and on the stand-in the same app code leaves it
  dangling.
- **The server applies commits the same way**, so its head is what a real server's would be. A server you build
  yourself needs the same engine: `new MemoryVellumServer({ engine })`.
- **The server can refuse what production refuses.** Give a project its conformance schema — the JSON your server
  returns from `GET /projects/{id}/conformanceSchema`, saved as a fixture — and every commit is judged by the
  server's own validator, run through the engine:

  ```ts
  const ws = await openTestWorkspace({ engine, initial, schema, conformance: "refuse" });
  await ws.facade.edit([setOneEndOfATwoWayReference]);
  await expect(ws.facade.commit("…")).rejects.toThrow(ValidationError);   // [half-pair] …
  ```

  Under `"record"`, the default and the real server's default, a violating commit is accepted and listed in
  `ws.server.flagged`; assert that it is empty at the end of a scenario. A write to a feature the metamodel does not
  store — a derived view, or a feature-map member outside its group — is refused under both, as on the real server.

It refuses rather than falls back: a missing, incomplete or out-of-date bundle directory is an error naming the build
command, because a test that quietly ran on the stand-in would pass for the wrong reason.

### Is the model still sound?

```ts
expectWellFormed(ws.server.state(ws.projectId), { what: "head", engine, schema });
expectWellFormed(await ws.facade.project(), { what: "my workspace", engine, schema });
```

`expectWellFormed` throws listing every problem. Without a schema it checks what holds for any model — nothing
dangles, no reference list or map repeats — plus the single-valued references and unique feature-map members you
name (`structuralProblems`). With an engine and a schema it also runs the server's own validator
(`conformanceProblems`): types, bounds, containment, both ends of two-way references, uniqueness. These are the
checks Vellum's own randomized tests assert after every sync; each has been broken by a real merge defect.

## The scenarios worth having a kit for

Each of these is reachable in a few lines, and effectively unreachable with a hand-rolled fake:

```ts
// 1. Someone else committed while you were offline — the entry point to every conflict and auto-update test.
ws.server.commitAs(ws.projectId, [edit(ws.server.state(ws.projectId), "book", "pages", "200")]);
await ws.facade.commitWithRebase("mine");    // rides a real 409 → reconcile → retry

// 2. A reload. Uncommitted work survives, because the pending log and snapshot are the real ones.
await ws.facade.edit([...]);
const reloaded = await ws.reopen();          // fresh host + facade, same durable storage
expect(await reloaded.facade.hasPending()).toBe(true);

// 3. A lost acknowledgement. The server de-duplicates on the idempotency key, so a retry cannot double-apply.

// 4. A model upgrade. The next update reloads a workspace without edits, and is refused to one that has some.
server.upgrade("proj", "http://example.org/2.0", upgradedProject);
```

## The online surface

```ts
const server = new MemoryVellumServer();
server.seed("alpha", { book: { title: "a" } });
const client = VellumClient.open("https://vellum.example", { fetch: vellumServerFetch(server).fetch });
```

`vellumServerFetch` answers login, the catalog, per-project head, branches and content type **out of the same server
the workspace commits to**, so the list a component renders and the project it edits cannot disagree. It is not the
whole REST surface; an unrouted path returns a 404 naming the method and path, which is a legible failure rather than
an empty object that makes a test pass for the wrong reason. Use `mockFetch` when the HTTP shape itself is the
subject.

## The conformance contract

`@emf-vellum/testkit/contract` publishes what a browser workspace must do, as a suite you can run against any
implementation:

```ts
import { workspaceContract } from "@emf-vellum/testkit/contract";
workspaceContract("my workspace", async () => ({ facade, commitAsAnotherClient, serverState, reopen }));
```

16 checks covering the verb surface and its state transitions — checkout, edit, commit, `NOTHING_TO_COMMIT`, update,
`previewUpdate`'s non-mutation, `commitWithRebase` from a stale base, the conflict inbox, `resolve`, `revert`,
`usage`, and recovery across a reload. The checks are plain async functions (`WORKSPACE_CONTRACT`), so a runner that
is not vitest can use them too.

A subject without `reopen()` **fails** the recovery checks rather than skipping them: a silent skip would let an
implementation claim conformance for behaviour it never implemented.

### It has been watched failing

A contract every implementation passes proves nothing until you have seen it fail one that deserves to. `test/drift.test.ts`
breaks the testkit's own engine in four realistic ways — each correct about everything else — and asserts *which*
check catches each, and what the message says:

| Injected fault | Caught by |
| --- | --- |
| `recordAll` keeps nothing | the edit check, on the working state |
| `previewIncoming` reconciles for real | the preview check, on "must not touch the state" |
| an abort reports an empty inbox | the conflict check, on "at least one conflict cluster" |
| `changePackageJson` commits an empty package | the commit check, **on the server's state** — the client looks fine |

The last one is the reason the contract carries `serverState()` at all. An offline client whose UI goes clean while
nothing left the device is the worst failure shape there is, and only an assertion on the server catches it.

## Do my app's edits converge?

Scripted two-user tests check the collisions you thought of. This runs the ones you did not: several users, each a
real workspace, make **your app's own edits** in a seeded random order, stay offline for a while, reload, and sync.

```ts
import { expectConvergence } from "@emf-vellum/testkit";
import { loadEngineBundle } from "@emf-vellum/testkit/engine";

await expectConvergence({
  seeds: [1, 2, 3, 4, 5, 6],
  initial: myStartingProject,
  engine: loadEngineBundle(),         // the real merge; without it only attribute edits are reconciled
  schema: mySavedConformanceSchema,   // optional: every version is then held to the server's validator too
  edit: ({ project, pick, random, user }) => myApp.randomAction(project, { pick, random, user }),
});
```

`edit` is the only part you write: given what one user sees, return the operations one action of your app produces.
Use the `random` and `pick` it is handed, never `Math.random`, or a failure will not reproduce. After the run every
user must have drained to the head with nothing pending and hold exactly the head's model; no edit or sync may have
been refused; a reload must have changed nothing; and **every committed version** — not only the last — must be
well-formed. A failure names the seed and is shrunk to the smallest plan that still fails:

```
seed 1 did not converge (47 steps, 12 versions):
  - version v2, committed by user-2, is not well-formed: [half-pair] i5.mentor: references 'i2', but 'i2.mentees' does not name 'i5' back
the smallest plan that still fails has 1 step(s):
  - version v2, committed by user-1, is not well-formed: [half-pair] i6.mentor: references 'i2', but 'i2.mentees' does not name 'i6' back
rerun it with { seed: 1, steps: [{"kind":"edit","user":1,"salt":308655969}] }
```

That report is real: it is this package's own test of an app that sets one end of a two-way reference and not the
other. Nothing in the client repairs that, because only your app knows which feature is the other end.

**What the client does repair, and how this harness found it.** Its first real finding was an app whose delete did
not first remove the references to the item. Head was left citing a missing element — but only sometimes: a merge
removed the leftover references on the way, a plain commit from an up-to-date workspace did not, so a scripted test
of "delete an item" passed or failed by accident of what else was going on. The server accepts such a delete (its
check is on references a package *adds*). Since then `@emf-vellum/client` removes, at every commit, the references to
whatever the batch deletes, as the desktop client does. This package's tests pin it both ways, on the real engine.
The stand-in engine has no such step.

For the collisions that are already settled, `docs/merge-cases.md` lists every merge fixture in words: what each
person did, the policy, and the outcome your users will get.

`runConvergence` returns the run instead of throwing, `shrinkConvergence` minimizes a failing plan, and
`planConvergence` shows what a seed will do. Options: `users` (3), `rounds` (6), `editsPerRound` (3), `syncChance`
(0.6), `reloadChance` (0.15), `policy`.

What it cannot say: that a merge kept the edit a person would have wanted — two users agreeing on a model in which one
of their edits lost is convergence. And it runs only policies that decide by themselves; one that asks the user is
reported as a problem, since the run cannot answer.

## Power cuts, for a custom store

A workspace keeps three things on the device: the base snapshot, the pending log, and the log's header naming the base
version the log's edits are written against. They mean something only together, and an offline user's pending edits
exist nowhere else. If you write your own `WorkspaceStore` or `PendingLogStore`, "it reads back what it wrote" is not
the test. This is:

```ts
import { powerCutContract } from "@emf-vellum/testkit/contract";
import { PowerCutDisk, callBoundaryMachine } from "@emf-vellum/testkit";

// A pending log built on OPFS-style synchronous access handles, on a disk that tears writes.
powerCutContract("MyLogStore", async () =>
  new PowerCutDisk({ pendingLog: (directory, projectId) => MyLogStore.open(directory, projectId) }));

// A workspace store with no way to fail inside a call: the power is cut between its calls.
powerCutContract("MyWorkspaceStore", async () => {
  const db = await freshDatabase();
  return callBoundaryMachine({
    open: async () => ({ store: await MyWorkspaceStore.open(db), pendingLog: new MemoryPendingLogStore() }),
  });
});
```

For each of six operations — an edit, a merging update, a revert, a commit, a second update, and a reopen — the
contract runs it once to count the writes your stores make, then once per write with the power cut at that write, for
every way the medium can come back. After each restart it opens your stores and a workspace on them, and holds what it
finds (base version, project, pending edits) to **exactly the state before the operation or exactly the state after
it**. Then it records one more edit and reloads, because a workspace that reopens but loses the next edit has not
survived. A failure names the crash point:

```
power cut at write 3 of 13, medium came back as "issued": the workspace reopened as neither the state before
the operation nor the state after it.
  reopened: {"baseVersion":"v1","project":…,"pending":[]}
```

`PowerCutDisk` is the disk model the shipped stores were made crash-safe against. It keeps every file as *issued* and
as *fsynced*, tears the write the power fails during, and comes back three ways: everything issued with that write's
first half; the same with the write at full length and zeros for its second half (only a checksum refuses that one);
or only what was fsynced. Hand your log the disk's `directory()` in place of `navigator.storage.getDirectory()`. With
no options it tests the shipped `OpfsPendingLogStore`.

`callBoundaryMachine` is for a store you cannot interrupt. It counts each mutating call as one crash point, so it
shows that the workspace is recoverable at every call boundary and that your store reads back, after a reload, what
its completed calls wrote. **It cannot show that one call is all-or-nothing**, because it never cuts inside one. For
a `WorkspaceStore` over a transactional database that is the right test. For a pending log it is not enough: use the
disk, or implement `PowerCutMachine` for your own medium (five methods and a list of survivals).

Pass `{ engine }` as the third argument to merge with the real engine. `POWER_CUT_CONTRACT` is the same checks as
plain async functions, and `onSweep` reports how many writes each one covered.

### It has been watched failing

`test/power-cut-drift.test.ts` runs the contract against stores that each have one defect, and pins which checks
refuse each — and which do not:

| Store | Refused by |
| --- | --- |
| `replace` done as clear, append, write header | update, commit, second update. **Not** revert: it keeps the base version, so the half-done state is already the state after |
| appends held in memory until the next `replace` | the edit check, on a plain reload; and every sweep that reloads |
| a from-scratch log that appends behind a torn record | the edit check alone, on the edit recorded after the restart |
| the same log with no checksum | the edit check alone, and only when the disk comes back zero-filled |
| a workspace store one write behind | all six |
| a `deleteProject` that deletes the whole project | update, commit, second update, and the reopen check one reload later |
| a machine that counts no writes | all six, told that nothing was counted, instead of passing an empty sweep |

The from-scratch log with neither defect passes all six, so it is the defects the contract refuses and not the store.
That log took two attempts to get right: its first version folded appended records into a slot and truncated the
file as two steps, and the edit check refused it at write 4 of 7.

What it does not cover: writes to different files reordered by the device, a medium that corrupts what was already
durable, a workspace-store write torn inside one transaction, and any host but the one this package ships.

## Running it

```sh
npm install && npm test     # the contract, its drift tests, the doubles, the cookbook recipe
npm run test:engine         # the same kit on the real engine; needs the Maven-built engine bundle
npm run build               # dist/, for consumers
```
