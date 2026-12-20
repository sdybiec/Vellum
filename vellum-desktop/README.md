# @emf-vellum/desktop

The **web-tech desktop host** for Vellum (ADR 0015 phase 5, Option D). It supervises a bundled Vellum server as a
**loopback sidecar** and points [`@emf-vellum/client`](../vellum-client-web) at it — so a Tauri/Electron shell gets the
*full-fidelity* server (the real Java merge engine, ACL enforcement, realtime) with **zero engine port**. The client
talks the same JSON/HTTP contract to `http://127.0.0.1:<port>` that it talks to any remote Vellum server.

This is the TypeScript counterpart of the RCP `LocalServerController` (the kit's "spawn a local server, wait for it to
become healthy, adopt/reap it" lifecycle), moved into the desktop shell's main process.

## What's here

| Module | Role |
| --- | --- |
| `freeLoopbackPort` | Allocate a free `127.0.0.1` port for the server to bind. |
| `ProcessLauncher` / `NodeProcessLauncher` | The spawn seam (real over `child_process`; a fake in tests). |
| `httpReadyProbe` | Poll until the server answers HTTP (any status ⇒ up); injectable clock + `fetch`. |
| `LocalVellumServer` | The sidecar supervisor: allocate a port, launch, await readiness, tear down. |
| `startLocalVellum` | Headless bootstrap → a **logged-in** `VellumClient` at the loopback base URL. |
| `runDesktopApp` + `DesktopHost` | The windowed app runner over a shell-neutral host seam. |
| `electronHost` | Adapts Electron's `app`/`BrowserWindow` to `DesktopHost`. |

The core is framework-neutral and dependency-free (only `@emf-vellum/client`). The Electron binding is a typed adapter
against a local interface, so the package builds and tests without `electron` installed — you pass the real module in
at runtime.

## Server contract

`LocalVellumServer` launches the standalone [`vellum-server`](../repository-dist) dist (its `bin/vellum-server` runs
`ServerLauncher`) and configures it through the same `VELLUM_*` environment the docs describe:

- `VELLUM_REPOSITORY_PORT` — the allocated loopback port.
- `VELLUM_USERS` — the local dev credential (`user:password`); on a single-user desktop this is generated, not a secret.
- `VELLUM_UI_DIR` — the built SPA directory; the sidecar serves it at `/` off the **same origin** as the API, so the
  packaged renderer loads the UI from the server's own origin (no proxy, no CORS, no `file://`).
- `VELLUM_EVENTS_ENABLED` / `VELLUM_PRESENCE_ENABLED` — turn on the realtime features the SPA consumes: the version
  -event SSE stream (auto-update) and the "also here" presence WebSocket (which needs the auto-selected Jetty provider,
  bundled in the dist). The standalone server leaves both off by default; `desktopConfigFromResources` enables them.
- `VELLUM_PARENT_PID` — the shell main process's PID (`process.pid`). The Java node runs a parent-death watchdog and
  self-exits if that process dies **without** a clean `stop()` (a hard crash / SIGKILL of the Electron main), so a
  crash never orphans a server that holds the loopback port and file locks. `desktopConfigFromResources` +
  `electron-main` set it; a manually run server omits it (no watchdog).
- `VELLUM_ALLOWED_ORIGINS` — needed only for a **cross-origin dev** UI (e.g. Vite on `http://localhost:5173`). The
  packaged app serves the UI same-origin, so it needs none.

Readiness is "the port answers HTTP", not "a request succeeded" — a `401`/`404` still proves the server bound its
socket and is routing, which is all the supervisor needs before handing the base URL to the client (the client then
does the real authenticated login).

## Headless use

```ts
import { startLocalVellum } from "@emf-vellum/desktop";

const session = await startLocalVellum({
  command: "/Applications/Vellum.app/Contents/Resources/vellum-server/bin/vellum-server",
  credentials: { username: "desktop", password: crypto.randomUUID() },
});
// session.client is a logged-in @emf-vellum/client at session.baseUrl — drive it exactly like the online SDK.
const projects = await session.client.projects.listProjects();
await session.dispose(); // logout + stop the sidecar
```

## Electron shell (`main.ts`)

```ts
import electron from "electron";
import { runDesktopApp, electronHost } from "@emf-vellum/desktop";

runDesktopApp(
  {
    sidecar: {
      command: `${process.resourcesPath}/vellum-server/bin/vellum-server`,
      credentials: { username: "desktop", password: crypto.randomUUID() },
      // Serve the bundled SPA (e.g. ../vellum-example-spa built for production) at "/" off the server's own origin.
      env: { VELLUM_UI_DIR: `${process.resourcesPath}/ui` },
    },
    // No uiUrl: with the server serving the UI, the shell loads the renderer from the server's own origin.
  },
  electronHost(electron),
);
```

`runDesktopApp` waits for the shell, starts the sidecar, and — with no `uiUrl` — opens the window on the **server's own
origin** (the sidecar serves the SPA at `/` from `VELLUM_UI_DIR`), so UI and API share one origin with no proxy, no
CORS, and no `file://`. The renderer logs in itself against that same origin; the session is never passed through the
URL. On quit the sidecar is stopped. (Set `uiUrl` only for a cross-origin dev server such as `http://localhost:5173`,
which then needs the `?vellumBase=` handoff and `VELLUM_ALLOWED_ORIGINS`.)

## Develop

```bash
npm install     # symlinks ../vellum-client-web (build it first)
npm run typecheck
npm test        # vitest (node) — 32 tests, all fakes; no real server or Electron needed
npm run build
```

## Native packaging

The packaging recipe is in place **and exercised**: an Electron main entry, a resource resolver, an `electron-builder`
config, and a resource-staging script — and the Linux target has been built end to end (see *Building an installer*
below). The desktop bundles three payloads alongside the shell — a **JRE**, the **`vellum-server` dist**, and the
**production SPA** — laid out under the app's resources dir as `resources/{jre,server,ui}`.

- **`src/packaging.ts`** — the runtime seam (pure, unit-tested). `resolveBundledResources()` finds the bundled
  `jre/bin/java`, `server/lib`, and `ui/index.html` under `process.resourcesPath` (failing loudly if any is missing);
  `desktopConfigFromResources()` assembles the `runDesktopApp` config — launching the bundled JRE against the dist's
  `lib/*` classpath wildcard (`com.humanfactor.emf.repository.launch.ServerLauncher`, no shell needed), pointing the
  sidecar at the built SPA via `VELLUM_UI_DIR` so it **serves the UI at `/` off its own origin**, and enabling the
  realtime opt-ins (`VELLUM_EVENTS_ENABLED` + `VELLUM_PRESENCE_ENABLED`). It omits `uiUrl`, so the shell loads the
  renderer same-origin — no CORS, no cross-origin handoff, and no `file://` (which would deny the offline engine's
  secure-context OPFS). `devCredentials()` mints a per-launch, loopback-only credential.
- **`src/electron-main.ts`** — the Electron main the installer launches: resolves the resources, builds the config, and
  drives the shell through `electronHost`. `electron` is loaded via `createRequire` so `@emf-vellum/desktop` stays
  dependency-free and typechecks without it installed.
- **`scripts/stage-resources.mjs`** — stages a JRE + the server dist + the built SPA into `./resources/` before the
  build (mirrors the unit-tested `planResourceStaging()`).
- **`electron-builder.yml`** — per-OS targets (dmg/zip, nsis, AppImage/deb), with `extraResources` placing the staged
  payloads at `process.resourcesPath` and `extraMetadata.main` pointing Electron at `dist/electron-main.js` (the
  library `main` stays `dist/index.js`).

### Building an installer

```bash
# from repo root, after building the server dist and the SPA:
mvn -pl repository-dist -am package                    # the standalone server dist (repository-dist/target/vellum-server)
npm --prefix vellum-desktop install                    # electron + electron-builder are devDependencies
npm --prefix vellum-desktop run build

node vellum-desktop/scripts/jlink-runtime.mjs /tmp/vellum-jre   # a small OS-native JRE (java.se + the jdk.* the server needs)
node vellum-desktop/scripts/stage-resources.mjs /tmp/vellum-jre \
  repository-dist/target/vellum-server vellum-example-spa/dist
npm --prefix vellum-desktop run package -- --linux    # electron-builder → vellum-desktop/installers/
```

**This has been run on Linux** — `npm run package -- --linux` produces `installers/Vellum-<version>.AppImage`
(~150 MB) and `installers/Vellum-<version>.deb`, each bundling the trimmed JRE (~58 MB), the `vellum-server` dist, and
the SPA under `resources/{jre,server,ui}` — exactly where `resolveBundledResources()` looks. Verified end to end: the
staged layout resolves through the runtime seam, and the bundled JRE launches the real server from the unpacked app
(`resources/jre/bin/java -cp resources/server/lib/* ServerLauncher` → *Vellum node up*, HTTP `401` before login). The
`installers/` and `resources/` build outputs are git-ignored.

### Signed macOS / Windows installers

A jlink JRE is native to the JDK that produces it (no cross-linking), and code-signing + notarization need each
platform's own toolchain — so the macOS and Windows installers are built **on their own OS**. The
[`desktop-installers`](../.github/workflows/desktop-installers.yml) workflow is that per-OS runner: on
`macos-latest` / `windows-latest` / `ubuntu-latest` it runs the exact pipeline above (server dist → JS packages →
jlink → stage → `electron-builder`) and uploads each installer as a build artifact. It runs on **manual dispatch only**
(Actions → *desktop-installers* → *Run workflow*) — the build is expensive, so it is never triggered by a push or tag.

**Signing is driven by repository secrets and is optional** — with them set the job signs (and, on macOS, notarizes);
without them the same job builds an unsigned installer, so the pipeline is runnable before any certificate exists:

| Secret | Platform | Purpose |
| --- | --- | --- |
| `MAC_CSC_LINK`, `MAC_CSC_KEY_PASSWORD` | macOS | base64 of a Developer-ID `.p12` + its password (the signing identity) |
| `APPLE_ID`, `APPLE_APP_SPECIFIC_PASSWORD`, `APPLE_TEAM_ID` | macOS | notarization credentials (consumed by `build/notarize.cjs`) |
| `WIN_CSC_LINK`, `WIN_CSC_KEY_PASSWORD` | Windows | base64 of an Authenticode `.pfx` + its password |

The macOS app runs under the **hardened runtime** (required for notarization) with `build/entitlements.mac.plist` —
the entitlements that let it host the bundled JVM (JIT, unsigned executable memory, library validation disabled for
the separately-signed JRE). `build/notarize.cjs` is an `afterSign` hook that submits the signed `.app` to Apple only
when the `APPLE_*` credentials are present, and skips otherwise.

The one step this repo cannot perform for you is providing the certificates themselves — a Developer-ID identity and an
Authenticode cert are yours to obtain and store as the secrets above. Once they are set, a manual run of the workflow
produces the signed, notarized installers.
