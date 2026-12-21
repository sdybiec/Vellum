# Multi-user demo — conflict detection, merge, and live auto-update

A runbook for demonstrating two (or more) users working on the same model at once: divergent edits, a rejected
commit, the Merge Wizard resolving the conflict, and — with live events on — a second client updating the moment the
first commits. It names exact commands and the click-by-click conflict script, and calls out the traps.

## The one rule that makes it work

Conflict/merge in Vellum is **server-mediated**. A demo needs **one shared server** and **two independent clients**,
each with its **own workspace**:

- **One shared server.** Every client must talk to the *same* repository node. Run a single standalone
  `ServerLauncher` node (below), or use one workbench's **Local Vellum** and have the other client **Connect** to it.
- **Isolated workspaces.** The workbench roots its workspace at the Eclipse instance area (`-data` /
  `-Dosgi.instance.area`), and Eclipse single-instances that area — so **two workbenches need two different `-data`
  directories**. (`WorkbenchAdvisor.postStartup()` → `WorkspaceView.atRoot(instanceArea)`.)

> **The #1 trap:** do **not** click *Start Local Vellum* in *both* workbenches. Each Local Vellum spawns its own child
> server with its own per-workspace H2 database (`ChildProcessLauncher` sets
> `VELLUM_DB_URL=jdbc:h2:file:<workspace>/vellum-local-server-data/db;WRITE_DELAY=0`) — that's **two servers**, no shared project,
> no conflict. Run **one** server and connect the others to it.

## What "live" needs (SSE)

For a second client to update the instant the first commits, the server must publish version events over the
`GET /projects/{id}/events` SSE stream. This is **opt-in, off by default** (`vellum.events.enabled` /
`VELLUM_EVENTS_ENABLED`): the standalone launcher command below sets `VELLUM_EVENTS_ENABLED=true`, and the workbench's
**Local Vellum** child turns it on for you. The client side is the **Real-time Updates** toggle on the Vellum menu
(persisted per workspace). Turn it on in the *observing* client.

- Notifications are **best-effort hints**; a manual **Update** always works regardless — so the conflict-and-merge
  script below works even with events off.
- In a **fleet** (shared-DB, multi-node) the in-memory bus is **node-local**: a subscriber on node A is not pushed a
  commit taken on node B — its next Update still catches up. For a single-node demo this doesn't apply.
- Leave `VELLUM_EVENTS_ENABLED` unset (or `=false`) for the default heartbeat-only behavior — useful to contrast
  "manual Update" with "live push" in the same demo.

---

## Option A — two workbenches + one shared server (the full visual demo)

**Recommended for a live, visual conflict-and-merge demo.** Needs a real desktop (or `xvfb`) — the RCP product does
not run in a headless CI sandbox.

### 1. Start one shared server

Run a single standalone node with two named users so the two clients are genuinely different principals:

```sh
# Build the server dist once (assembled at repository-server/target/server-dist).
mvn -o -pl repository-server -am install

# Start one shared node: repository :8080, admin :8081, users alice + bob, live events on.
VELLUM_REPOSITORY_PORT=8080 \
VELLUM_ADMIN_PORT=8081 \
VELLUM_USERS='alice:pw,bob:pw' \
VELLUM_EVENTS_ENABLED=true \
java -cp 'repository-server/target/server-dist/*' com.humanfactor.emf.repository.launch.ServerLauncher
# → "Vellum node up — repository :8080 [plaintext], admin :8081 [plaintext] (standalone, in-memory), live events on (SSE)"
```

Add `VELLUM_DB_URL=jdbc:h2:file:/tmp/vellum-demo/db;WRITE_DELAY=0` if you want the projects (and ACL grants) to survive a restart.

### 2. Launch two workbenches with separate workspaces

Run the built product twice, each pointed at its own `-data`:

```sh
# Client A
./vellum-workbench -data /tmp/ws-alice
# Client B (second machine, or second -data on the same box)
./vellum-workbench -data /tmp/ws-bob
```

*(From Eclipse, two launch configs each with a distinct `-data` and `-Dvellum.server.dist=${workspace_loc:/repository-server}/target/server-dist`.)*

### 3. Connect both to the shared server

In **each** workbench: **Vellum → Connect…**, host `localhost`, port `8080` — client A as `alice/pw`, client B as
`bob/pw`. (Use **Connect**, not *Start Local Vellum*, so both share the one node.)

Now run the [conflict-and-merge script](#the-conflict-and-merge-script).

---

## Option B — one workbench + the CLI as the second user (lighter / scriptable)

The headless `VellumCli` is a full second client — `checkout / commit / update / merge / keep-mine / keep-theirs /
watch` — ideal when you don't want two desktops, or for a scripted/reproducible demo. It embeds no server; point it at
the same base URL.

```sh
# Against the shared node from Option A (or a workbench's Local Vellum base URL):
vellum-cli http://localhost:8080 /tmp/ws-bob-cli
> login bob pw
> checkout demo
> commit "bob's edit"     # after editing; or:
> update                  # pull A's changes; a clash drops into merge → keep-mine / keep-theirs / resolve
> watch demo              # live: prints and auto-updates when someone else commits (needs events on)
```

Client A stays the RCP workbench (so the visual Merge Wizard is still on show); the CLI drives client B.

---

## The conflict-and-merge script

The timing is what produces a conflict — both clients edit the **same element** from the **same base version**, and
the *second* commit is the one that conflicts.

1. **A: create + share the project.** In client A, provision a model (e.g. *Vellum → Load Example: Gutenberg Library*,
   or *New Local Project* + add a model), then **Share…** it to the server as project `demo`. It is now `SHARED`.
2. **B: check it out.** In client B, open the **Model Repositories** view, select `demo`, **Checkout**. Both clients
   now hold `demo` at the same base version.
3. **Both edit the same element.** Open the model in each; change the **same** attribute of the **same** element to
   *different* values — A sets a book title to `"A's title"`, B sets it to `"B's title"`.
4. **A commits first.** In client A: **Commit…** → succeeds, advancing the version.
5. **B commits → rejected.** In client B: **Commit…** → *"The branch moved on — update `demo` and commit again."*
6. **B updates → conflict → Merge Wizard.** In client B: **Update…**. The incoming change clashes with B's local edit,
   so the update returns `CONFLICT` and the **Merge Wizard** opens on the conflict (`UpdateHandler` →
   `MergeSession` → `MergeWizard`). Resolve per row — **Keep Mine** (`"B's title"`), **Keep Theirs** (`"A's title"`),
   or choose per conflict — then **Finish**. The wizard applies the resolved merge (`MERGED`) and B advances.
7. **B commits cleanly.** **Commit…** now succeeds on top of the merged base.

**Live variant (SSE):** before step 4, turn on **Real-time Updates** in client B. If B has *no* local edit to that
element, B's editor auto-updates the instant A commits (no click). If B *does* have a clashing local edit, the
auto-update surfaces the same merge path. Contrast by restarting the server with `VELLUM_EVENTS_ENABLED=false`: B no
longer updates live and must click **Update**.

**Locked Sync variant:** instead of Commit, use **Sync…** (update-then-commit under a server lock). A `CONFLICT`
leaves B's workspace untouched and directs B to **Update** (resolving in the Merge Wizard), then **Sync** again.

---

## Users, roles, and permissions

- Default single user is `admin/admin`. For a believable multi-user story pass real users via
  `VELLUM_USERS='alice:pw,bob:pw'` so commits are attributed correctly.
- To also demo **access control** (M8): grant roles per project in **Permissions…**. A `READER` who tries to Commit is
  denied at the server — distinct from the "not shared yet" case below.

## Troubleshooting

| Symptom | Cause | Fix |
|---|---|---|
| No conflict — B just fast-forwards | B updated before editing, or edited a *different* element | Both edit the **same** element from the **same** base; A commits **before** B |
| `access denied: … may not WRITE` | Committing a **local** (never-shared) project | Share it first. Commit/Update/Sync are disabled for a `LOCAL` project by design (see `vellum-rcp-*` gating) |
| Two servers, project not visible to B | *Start Local Vellum* clicked in both workbenches | Run **one** server; the other clients **Connect** to it |
| B never updates live | Observing client's **Real-time Updates** off, or server started with events off | Toggle it on; ensure the node prints *"live events on (SSE)"* |
| Can't start second workbench | Eclipse instance-area lock (same `-data`) | Give each workbench a distinct `-data` |
| Product won't launch in CI/sandbox | No p2/SWT/display | Run on a desktop or `xvfb`; use Option B (CLI) or the integration tests for headless proof |

## Headless proof (no UI)

The exact behavior these steps demonstrate is pinned by integration tests you can run anywhere:

- `WorkbenchMergeOverHttpTest` — two HTTP clients, share → checkout → divergent commit → `CONFLICT` → `MergeSession`
  keep-theirs / keep-mine / abort.
- `LauncherLiveSseAutoUpdateTest` — a node launched through the real `ServerLauncher` pushes a commit live so client B
  auto-updates over SSE; with `vellum.events.enabled=false` the stream is heartbeat-only and a manual update still
  catches up.
- `AutoUpdateOverSseTest`, `InteractiveMergeTest`, `TwoClientSyncTest` — related two-client sync/merge scenarios.
