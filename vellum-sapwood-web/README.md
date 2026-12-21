# @emf-vellum/sapwood

A [Sapwood](https://github.com/sdybiec/Sapwood) live model synced through a Vellum workspace: the app edits an Ecore
model in the browser through Sapwood's API, and Vellum records, merges and stores those edits as it does a desktop
EMF model's. This is phase 5 of [ADR 0022](../docs/adr/0022-sapwood-as-the-browsers-live-model.md).

**On npm since Vellum 1.1.2**, with the other `@emf-vellum` packages: `npm install @emf-vellum/sapwood`. ADR 0022's
three preconditions for publishing it held (§11j), and the owner decided on 2026-12-20 to publish the `@emf-vellum`
packages. It takes `@emf-sapwood/core` as a peer dependency, so an app holds one copy of Sapwood (§11j).

## What is here

| | |
| --- | --- |
| `src/binding.ts` | `SapwoodBinding`: open a resource from a workspace, then `record`, `update`, `commit`, `sync`, `reload`. |
| `src/recorder.ts` | Sapwood notifications as Vellum operations, held to the desktop's recorder by the spike's parity gate. |
| `src/writeback.ts` | The resource brought to what the workspace holds: by the elements an update names, or whole. |
| `src/model.ts` | A Sapwood resource as Vellum's element list. |
| [`GUIDE.md`](GUIDE.md) | How an app uses it, and what it does not do. |
| `example/` | Two librarians editing one library, one of them offline; `npm run example` runs and prints it. |
| `test/` | The binding against the real engine and a server that refuses anything its metamodel rejects. |

The spike (`../vellum-sapwood-spike`) keeps the gates that proved this code — phase 1's cases, the parity gate, the
write-back and convergence gates, the measurements — and runs them against this package's sources.

## Running it

```sh
# This repository provisioned as CLAUDE.md says: the engine bundle and the client and testkit dists, fresh.
npm install
npm run typecheck
npx vitest run        # no `test` script, as in the spike: a package no workflow runs declares no gate entry point
npm run example
```
