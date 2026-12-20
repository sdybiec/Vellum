# Vellum · Sapwood example

A browser app that edits a Vellum project as a **live Ecore model**: [Sapwood](https://github.com/sdybiec/Sapwood), a
TypeScript Ecore, holds the model, and [`@emf-vellum/sapwood`](../vellum-sapwood-web/README.md) syncs it through a Vellum
workspace. This is phase 5 of [ADR 0022](../docs/adr/0022-sapwood-as-the-browsers-live-model.md): the example app the
record names, and the first time the binding runs in a browser.

The app ships **no metamodel of its own**. It logs in, lists the server's projects, and for the one you open it fetches
that project's `.ecore` (`GET /projects/{id}/metamodelContent`), reads it with Sapwood, opens the offline engine in a
Web Worker as the other examples do, and fills a Sapwood resource from the workspace. The page then edits the Sapwood
model and nothing else: a reflective view shows every object, its text attributes, a button per containment to add a
child, and a delete. **Sync** records what changed, takes what others committed, and commits. Every operation comes
from the binding's recorder, from Sapwood's own notifications.

```bash
# 1. The engine bundle and the server, as for the other examples (see the repository's CLAUDE.md):
mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore package -DskipTests
# 2. The binding, then this app:
npm --prefix ../vellum-sapwood-web ci
npm ci
npm run dev        # http://localhost:5173, connect to a running vellum-server
npm run build      # dist/, with the engine bundles under dist/engine/
npm test           # the metamodel loader and the view, against a real Sapwood model
```

A project opens here only if the server holds its `.ecore`. The workbench uploads it when it shares a project; a
project shared without one (the Rubric examples' projects, say) gets a message instead of a model.

## What it shows

| | |
| --- | --- |
| `src/metamodel.ts` | A project's `.ecore` bytes read into a Sapwood package, in memory. |
| `src/view.ts` | A reflective view: any metamodel, edited through `eSet`, list `add` and a containment remove. |
| `src/main.ts` | Log in, pick a project, open the engine and the binding, Sync. Plain DOM, no framework. |
| `vite.config.ts` | One copy of Sapwood and of `@emf-vellum/client` in the bundle (`resolve.dedupe`). |

The real-browser test is `vellum-client-web/e2e/run-spa-sapwood.mjs`: two Chromium clients edit one project, each
syncs, and each must end holding the other's retitle, new item and delete, as the server's head does.

## What it does not do

- **Ask about a conflict.** Sync uses the binding's default, `PreferLocal`; an app that wants to ask resolves through
  the workspace, as `@emf-vellum/sapwood`'s guide says.
- **Edit every kind of feature.** The view edits single-valued text attributes and containments. Numbers, enums,
  many-valued attributes and non-containment references are in the model and synced, but not offered as fields.
- **Publish.** It is `private`, as `@emf-vellum/sapwood` and `@emf-vellum/client` are.
