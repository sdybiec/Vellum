# @emf-vellum/react

Thin **React bindings** for the Vellum browser client (ADR 0015 phase 4) — hooks over the framework-neutral
[`@emf-vellum/client`](../vellum-client-web). The client holds all the logic; these are just the React lifecycle glue
(context + `useEffect`/`useState`), mirroring the RCP "headless kit + thin UI" split.

## Install

Not yet on a registry: no Vellum JavaScript package is published, and a release ships the Java artifacts
only. Build it from a checkout of this repository and depend on it by path, as the example apps do.
The builds are ordered, because each adapter links the client's built output:

```bash
# in the Vellum checkout
npm --prefix vellum-client-web ci && npm --prefix vellum-client-web run build
npm --prefix vellum-react-web ci && npm --prefix vellum-react-web run build
```

Then add them to your app's `package.json`, with `react` from npm as usual:

```json
"dependencies": {
    "@emf-vellum/client": "file:<checkout>/vellum-client-web",
    "@emf-vellum/react": "file:<checkout>/vellum-react-web"
}
```

`react` is a peer dependency (18 or 19); `@emf-vellum/client` is the core. For the full API surface, see the
[Web SDK reference](../docs/vellum-web-sdk-reference.md).

## Usage

```tsx
import { VellumClient } from "@emf-vellum/client";
import { VellumProvider, useProjects, useVersionEvents, usePresence } from "@emf-vellum/react";

const client = VellumClient.open("https://vellum.example");

function App() {
  return (
    <VellumProvider client={client}>
      <Workspace projectId="my-project" />
    </VellumProvider>
  );
}

function Workspace({ projectId }: { projectId: string }) {
  const { projects, loading, reload } = useProjects();

  // Auto-update: a remote commit re-lists (or, with the engine, runs update()).
  useVersionEvents(projectId, () => reload());

  // "Also here": who else is editing.
  const { peers, announce, status } = usePresence(projectId);

  if (loading) return <p>Loading…</p>;
  return (
    <>
      <ul>{projects.map((id) => <li key={id}>{id}</li>)}</ul>
      <p>{peers.length} also here · {status}</p>
    </>
  );
}
```

## Hooks

| Hook | Wraps | Returns |
| --- | --- | --- |
| `useVellumClient()` | the provided client | the `VellumClient` (throws outside a `<VellumProvider>`) |
| `useProjects()` | `client.projects.listProjects` | `{ projects, loading, error, reload }` |
| `useVersionEvents(projectId, onEvent?)` | `VersionEventStream` | `{ event, status }` — the auto-update trigger |
| `usePresence(projectId)` | `PresenceSession` | `{ peers, announce, status }` — the "also here" list |
| `useWorkspace(facade)` | the offline `WorkspaceFacade` | `{ project, pending, hasPending, baseVersion, busy, error, edit, update, commit, commitWithRebase, sync, resolve, mergeFrom, mergeBranch, revert, checkoutVersion, forget, refresh }` |

Each realtime hook opens its ticket-reconnecting stream on mount and closes it on unmount or when `projectId` changes;
a null `projectId` subscribes to nothing. Everything reactive comes from the client's own callbacks, so there is no
polling.

`useWorkspace` binds the **offline engine** (a `WorkspaceFacade`, running in a Web Worker) to React state — the working
reads plus the SDK edit verbs, each of which runs the facade call and then re-reads the working state so the component
re-renders. It does not open the workspace (the app calls `facade.open()` / `checkout()`); pass `null` for an inert
binding before then. For auto-update, call `update` from a `useVersionEvents` handler: it pulls and merges the
remote commit, then refreshes. `refresh` alone only re-reads the engine, which a remote commit has not moved — this
page used to say "`refresh` (or `update`)", and all three example apps followed it and never showed a remote commit in
their editor. Every verb refreshes after it fails as well as after it succeeds, because `sync` and `commitWithRebase`
can merge and then reject. `resolve` (finish an aborted update), `mergeFrom` (merge another branch in and commit), `mergeBranch` (merge it and leave the result pending), `revert`
(discard local edits) and `checkoutVersion` (open at a past version) are wrapped too, since each changes the workspace.
`forget` (delete the local workspace) is the one verb that does not refresh: it resets the display to empty, because
there is nothing left to read, and a read already in flight when it ran is discarded rather than repainting the
deleted workspace. Prefer
`commitWithRebase` over `sync` to push — it commits first, so a lost-ack retry de-duplicates via the idempotency token
before an update could double-apply a non-idempotent edit.

## Development

```bash
npm install       # symlinks ../vellum-client-web via the file: dependency (build it first)
npm run typecheck   # tsc -p tsconfig.check.json — src *and* test (vitest does not typecheck)
npm test          # vitest (jsdom) + @testing-library/react
npm run build     # emit dist/ (ESM + .d.ts)
```

The tests render each hook with `@testing-library/react` under jsdom, driving fake `EventSource`/`WebSocket` and a
scripted `fetch` through the client — no live server or browser needed.
