# The Sapwood spike (ADR 0022, phase 1)

A [Sapwood](https://github.com/sdybiec/Sapwood) model's notifications, recorded as Vellum operations and synced
through a testkit workspace on the real engine against an in-memory server set to refuse anything its metamodel
rejects. It answers one question: with a live Ecore model in the browser, do the cases a plain-model app gets wrong
come out right with **no operation written by hand**?

**Its code has moved** to [`@emf-vellum/sapwood`](../vellum-sapwood-web/README.md) (ADR 0022 phase 5, on npm since Vellum 1.1.2): the mapper, the recorder and write-back live there, and every gate here runs against those sources.

**It is a spike.** It is in no workflow and no sweep, it depends on Sapwood from npm (`@emf-sapwood/*` 0.5.0), and its
recorder covers only the shapes the gate needs. What it found is in
[ADR 0022](../docs/adr/0022-sapwood-as-the-browsers-live-model.md), under *As run*, and in the design ledger.

## Running it

```sh
# ../vellum-sapwood-web installed too: these tests import its sources, and resolve Sapwood from its node_modules
# so that one copy of the core is loaded (vitest.config.mjs says why).
(cd ../vellum-sapwood-web && npm install)
# This repository provisioned as CLAUDE.md says: the engine bundle and the client and testkit dists, fresh.
npm install
npx tsc -p tsconfig.json
npx vitest run
```

Read at Sapwood `d09fb9c`; widened (below) against `ec48ea2`, which has Sapwood's fixes for the first two
differences listed at the end. **Needs Sapwood `3ec1765` or later** since the move-index workaround was removed:
against an older Sapwood the recorder reports every move between lists as unhandled, and eight tests fail.
Every published `@emf-sapwood/*` release is later; it uses 0.5.0.

## What is here

| File | What it is |
| --- | --- |
| `model/plain.ecore` | The metamodel of `PlainModelClientsNeedTheSchemaTest`, as a file both sides read: items with a containment, a two-way `mentor`/`mentees` pair, and a library with a feature map whose member `held` is unique, plus a derived `count`. Widened with an integer, a boolean, an enum, a multi-valued string and a string-to-string map on items. |
| `model/ProjectSchema.java` | Projects that file into the conformance schema with Vellum's own Java code (`EcoreSchemas`), so the server judges by the real rules. |
| `model/plain.schema.json` | Its output. |
| `../vellum-sapwood-web/src/model.ts` | A Sapwood resource as Vellum's flat element list: the counterpart of the desktop's `EmfModelMapper`, cut down. |
| `../vellum-sapwood-web/src/recorder.ts` | Sapwood notifications as Vellum operations: the counterpart of the desktop's `NotificationTranslator`, cut down. |
| `test/gate.test.ts` | The gate's four cases, and three controls writing the same edits as an app does today. |
| `parity/scripts.json`, `parity/RecordDesktop.java`, `parity/desktop/` | Phase 2: eleven scripted edits, the desktop recorder run over each on a dynamic EMF model of the same `.ecore`, and what it recorded, kept as fixtures. Regenerate with `java -cp <clientkit-emf's classpath and target/classes> parity/RecordDesktop.java model/plain.ecore parity/scripts.json parity/desktop`. |
| `test/parity.test.ts` | The same scripts on a Sapwood model; the operations must equal the fixtures, in order. |
| `../vellum-sapwood-web/src/writeback.ts` | Phase 3: makes the Sapwood model hold the workspace's project, recorder paused. |
| `test/writeback.test.ts` | Its tests and the phase-3 gate: the testkit's convergence run with Sapwood-backed users. |
| `measure/two-copies.measure.ts`, `vitest.measure.config.mjs` | Phase 4: the second copy's memory and time, at 10,000 and 100,000 elements. |
| `test/wider.test.ts` | Past the gate: creates, deletes, every attribute kind, maps and moves, with the author's model checked against head; two-user merges of the same; a control. |

## What it found

| Case | Outcome |
| --- | --- |
| One `eSet` of one end of a two-way reference | **Passes.** Sapwood reports both ends (the far end first, as Java EMF does) and both are recorded. Setting it again to a new partner releases the old partner's end too. The control, one end written by hand, is refused as half a pair. |
| Two users add the same item to a unique feature-map member | **Passes.** The map's notification is recorded with `unique` read from the member's declaration; the merge absorbs the second add. The control, without the mark, has its second sync refused. |
| A write to a derived feature | **Passes, by the recorder's rule.** Sapwood stores an uncomputed derived feature and notifies; the recorder drops any write to a transient feature. The control, written by hand, is refused. |
| Two users each move an item under the other | **Fails.** Each user's move is recorded correctly, as one `reparent`, but the loop is made by the merge, which runs in the engine on the plain model and never asks the Sapwood model anything. Head holds `i1` and `i2` inside each other. **Passes since 2026-12-16**, with no change here: the workspace now gives its merges the project's schema, and the merge drops the move that would close the loop (ADR 0022 §11b). |

## Widened (2026-12-16)

Past the gate's shapes, with no operation written by hand and, for one user, the strongest check the spike makes: **the
author's model, mapped as the desktop maps an EMF model, equals what the server holds.**

| Case | Outcome |
| --- | --- |
| Create an item with attributes, tags, a note and a child, then cite an existing item from it | **Passes.** One create carrying the subtree, then the containment add, then both ends of the pair. |
| Set, change and unset an integer, a boolean and an enum; add, move and remove tags | **Passes, after a fix.** Sapwood reports an unset enum as a SET to its first literal; the recorder sent that literal and head held a value the model does not count as set. It now records an attribute as absent whenever the model's `eIsSet` says so, the mapper's own rule. |
| Put, change and remove map entries | **Passes.** An entry's value change is recorded from the entry's own notification, as on the desktop. |
| Delete an item that holds a child and is cited | **Passes for head; the author's model differs.** One unlink and one delete of the subtree; the workspace removes the citation when it commits. The author's model keeps it: a plain remove leaves references to the removed object, in Sapwood as in EMF, and Sapwood has no `EcoreUtil.delete`. |
| Build an item, point it at an existing one, then add it | **Passes, after a fix.** The first version threw out of the app's own `eSet`: the existing item's end notifies while the new item has no ID. Such a change is now kept until the item's create and recorded right after it. |
| Two users create items; add the same tag; put map entries with different and the same key | **Pass.** Both creates land; a unique tag is held once; different keys both land and the same key keeps the later sync's value. |
| One user deletes an item the other cites offline | **Passes.** The citation does not reach head. |
| One user creates a child under an item the other deletes | **Lands with no container**, a second root beside the library that nobody made. Not a recorder finding: the hand-written control gets the same head, so it is the plain-model merge's outcome. |

Five faults injected into the recorder (a default recorded as a value, attribute moves, map value changes, kept changes
never released, deletes recorded as unlinks only) each failed at least one case.

Three differences from Java EMF met on the way, each worked around here and recorded for Sapwood:

- **Proxies to Ecore's own types do not resolve.** An `.ecore` read by `@emf-sapwood/xmi` keeps `eType` proxies to
  `http://www.eclipse.org/emf/2002/Ecore#//EString` and the like, and `resolveAll` cannot resolve them: a resource
  set finds a proxy's resource only among the resources it holds, never through its package registry by namespace
  URI. `test/support.ts` bound them by hand. **Fixed in Sapwood (issue #40, PR #43); the workaround is gone.**
- **A containment REMOVE is delivered before the object has its new container.** On Java EMF the object is already
  in its new container when the old one's REMOVE is delivered (checked here against EMF itself), and the desktop
  translator relies on that to tell a move from a delete. Sapwood's order of notifications matches Java EMF's; the
  model's state while one is delivered does not. The recorder held the REMOVE until the next notification said which
  it was. **Fixed in Sapwood (issue #41, PR #44); the recorder now decides at the REMOVE, as the desktop's does.**
- **A derived feature with no computed body is stored and notifies**, where generated Java EMF code for one has no
  storage and sends nothing. Sapwood's specification says so; a recorder has to filter it.

## Phase 2: the recorder parity gate (2026-12-16)

Eleven scripts (attributes of every kind, a unique multi-valued string, a map, each end of the two-way pair, moves,
a created subtree, a reference set on a new item before it is added, a deleted subtree, the feature map, a derived
write), each run on the desktop recorder and on this one. **All eleven record exactly the same operations in the same
order** — since the desktop fix below; before it, ten did and the eleventh differed at one operation, the desktop's.

- **Unsetting an enum.** The desktop recorded the enum's default (`good`) as the new value; this recorder recorded
  absent. The desktop's own model mapper leaves an attribute that is not set out of the element, so after that commit
  the desktop's head held `condition = good` and the desktop's model did not count it as set: head and the author's
  replica disagreed. **Fixed on the desktop the same day**: both recorders now record an attribute that is not set as
  absent, old value and new, and all eleven scripts match with nothing pinned.
- **A reference set on a new item before the item is added.** Both recorders now give the new item its ID at that
  moment and record the link before the create. This recorder used to hold the link back until the create; the
  desktop's order commits cleanly, so the recorder was changed to match it.

Five faults injected into the recorder (the unique mark dropped from adds, attribute moves dropped, reference moves
dropped, the desktop's enum default, the feature map's unique mark dropped) each failed at least one script.

**Not covered:** generated classes, a second metamodel, operations from write-back, and anything the scripts do not
name. The fixtures are recorded by hand, so a change to the desktop recorder does not fail this gate until they are
regenerated.

## Phase 3: write-back (2026-12-16)

`src/writeback.ts` brings a Sapwood model to exactly what the workspace holds, with the recorder paused
(`recorder.suspended`). It works from the workspace's whole `project()` rather than from a list of what an update
applied, so one function serves an update, a reload and a rebuild from nothing; the cost of that read is unmeasured.

The gate is the testkit's convergence run over its eight seeds, with each user's app a Sapwood model written back
before every edit, rebuilt from nothing about one edit in seven, and edited only through Sapwood's API: **every seed
converges**, every version passing the server's validator. Five injected faults each fail a test. The run also found
a false failure in the testkit's reload check (element order compared), fixed there.

**Not covered:** a separate live-against-plain property test, generated classes, a second metamodel, and cost.

## Phase 4: the measurements (2026-12-17)

`SIZES=<n> REPEATS=1 npx vitest run --config vitest.measure.config.mjs`, three processes per size, Node 22 on a
4-core container; heap after a full collection. Medians, and the three readings agreed closely:

| Elements | Engine copy | Sapwood copy | Open workspace | Rebuild Sapwood model | Update | Read whole project | Write-back |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 10,000 | 27.3 MB | 9.5 MB | 0.54 s | 0.22 s | 9 ms | 0.53 s | 0.13 s |
| 100,000 | 271.5 MB | 95.1 MB | 5.4 s | 4.8 s | 12.6 ms | 6.4 s | 1.5 s |

- **The second copy is about a third of the engine's**, 0.95 KB an element against 2.7 KB. Option D (one copy) would
  save that third and no more: the engine's own copy is the larger cost.
- **Write-back from the whole state is the cost that hurts.** One remote edit at 100,000 elements: the update takes
  12.6 ms, then reading the project takes 6.4 s and the write-back 1.5 s, to change one attribute. At 10,000 it is
  0.66 s against 9 ms. An update that says what it applied, so write-back touches only those elements, is needed before
  this is usable on a large model.
- **Not measured:** a browser (this is Node), the worker split (both copies here are in one process), heap outside
  JavaScript, and any model but this one.

## Write-back by changes (2026-12-17)

`update(policy, { withChanges: true })` and `commit(message, { withChanges: true })` now name the elements they
changed, and `src/writeback.ts`'s `writeBackChanges` applies only those. On the phase-4 benchmark one remote edit at
100,000 elements costs **1.6 ms to update and 0.3 ms to write back**, against 7.0 s and 1.8 s from the whole state.
The gate (`test/writeback.test.ts`, *write-back by changes*) keeps three Sapwood-backed users equal to their workspaces
from changes alone over six seeds. It found the recorder recording a move to the end of a list at index 0, because
Sapwood delivered the old container's REMOVE before the object was in its new list. Fixed in Sapwood (issue #74, PR
#75); the recorder's workaround, which took the index from the following ADD, is gone, and parity script
`move-to-the-end` holds the result to the desktop.
