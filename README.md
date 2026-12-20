<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/branding/vellum-wordmark-dark.svg">
  <img alt="Vellum — Every change, written to last." src="docs/branding/vellum-wordmark-light.svg" width="440">
</picture>

# Vellum

> *Every change, written to last.*

**Vellum** is an operation-based, offline-capable **version control repository for EMF
models**. Instead of versioning the serialized files of a model, Vellum records the
*operations* that change it — so conflict detection, merging, history and diffing all
happen on the model level, never the text level. Clients edit in parallel (even
offline) and synchronize with a server that keeps the full, fine-grained history.

Vellum understands your models, so an invalid serialization or a dangling link after a
merge simply cannot happen.

**License:** [Eclipse Public License 2.0](LICENSE) (`SPDX-License-Identifier: EPL-2.0`).

## Start here

| You want to… | Read |
|---|---|
| Read the guides | [**The docs site**](https://sdybiec.github.io/Vellum/) ([source](docs-site/README.md)) |
| Find your way around the docs | [**Documentation index & reading paths**](docs/README.md) |
| Understand the design end to end | [**Specification**](docs/Vellum-Specification.md) |
| See the diagrams | [`docs/diagrams/`](docs/diagrams/README.md) |
| Track what's built | [Implementation Status](IMPLEMENTATION.md) |

Core capabilities: operation-based change tracking · commit / update / sync with
optimistic concurrency · fine-grained conflict detection and interactive merging ·
branching history with differencing · pluggable authentication & authorization ·
offline work · model upgrade across metamodel versions (via **Cambium**) · large-model
partitioning (via **Tessera**).

## Build

Maven, **Java 17+**. On a fresh checkout, once:

```bash
tools/setup.sh                               # git hooks (idempotent)
```

It is safe to re-run and it reports what is already in place, so it is also the thing to try when a build
behaves as though a prerequisite went missing. It points `core.hooksPath` at [`.githooks`](.githooks) — whose
pre-commit hook refuses a commit that breaks a
[falsification-manifest](docs/design/falsification-manifest.tsv) anchor, a check the build already performs but
minutes later and from a module you were not working in. It leaves a
`core.hooksPath` you set yourself alone, and it does not touch the browser tier; both are reported rather than
assumed. `tools/setup.sh --hooks-only` stays entirely inside the checkout.

Then:

```bash
mvn test                                     # compile + run the test suite
mvn package                                  # build every module's jar
mvn -pl repository-dist -am package          # + the runnable server distribution (tar.gz)
```

The root `pom.xml` is a Maven **aggregator**, not a jar: each module below produces its own artifact.
The RCP workbench joins the reactor under the `tycho` profile — `mvn -Ptycho clean verify` at the root builds
and tests the whole product in one command — and the browser tier is npm, outside the reactor. Everything the reactor
needs, [the codegen plugin](#the-codegen-plugin) included, comes from Maven Central.

| | |
|---|---|
| Group ID | `com.humanfactor.emf` |
| Reactor parent | `repository-parent` |
| Modules | `repository-core`, `repository-client`, `repository-server`, … (24 in the root aggregator) |
| Base package | `com.humanfactor.emf.repository` |

> **Vellum** is the product name; underneath, the library carries the neutral
> `com.humanfactor.emf.repository` identity (artifacts `repository-*`) — a descriptive name
> in the same `com.humanfactor.emf.*` family as **Cambium** (model evolution,
> `…emf.emodel`) and **Tessera** (model partitioning, `…emf.partitioning`), both of which
> Vellum integrates. Brand on top, library underneath.

### The codegen plugin

The three EMF sample tiers — `vellum-sdk-emf-sample-model`, `-edit`, `-editor` — regenerate the Extended Library
sources from `extlibrary.genmodel` ([`emf-goldenpaths-sample.md`](docs/design/emf-goldenpaths-sample.md)), and
`repository-rcp/emf-codegen` regenerates the Vellum-aware editor, with
[ModelForge](https://github.com/sdybiec/ModelForge), the EMF code generator that used to ship inside Cambium:

```
com.humanfactor.modelforge:modelforge-maven-plugin:1.0.5
```

It is on Maven Central, like everything else the reactor needs, so there is nothing to install and no token to set.
It was vendored in `third-party/m2` until ModelForge 1.0.4 reached Central. To move to a newer release, bump the
`<version>` in the three sample-tier poms and in `repository-rcp/emf-codegen`, twice there: the plugin and
`modelforge-core`, the engine its tests run.

### Browser tier (TypeScript)

The offline-first web client and its adapters ([ADR 0015](docs/adr/0015-vellum-in-the-browser-offline-first-spas.md))
build with **Node 20 + npm**, outside the Maven reactor. `@emf-vellum/client` is the base package the others link to
(`file:` deps → its `dist/`), so build it first — a fresh checkout has no `node_modules` anywhere, so nothing
here runs until it is installed ([the session hook](.claude/hooks/session-start.sh) does all ten packages
automatically on the web):

```bash
npm --prefix vellum-client-web install
npm --prefix vellum-client-web run build      # tsc → dist/ (the offline engine, sync, realtime, codecs)
npm --prefix vellum-client-web test           # vitest
```

Each adapter / app is its own package — `npm install && npm test` in its directory: `@emf-vellum/react` ·
`@emf-vellum/svelte` · `@emf-vellum/vue` (framework bindings) · `@emf-vellum/desktop` (the loopback-sidecar desktop host) ·
`vellum-example-spa` (the reference SPA, with Svelte and Vue ports beside it) · `@emf-vellum/testkit` (the testing
kit) · `create-vellum-app` (the starter
template — `npm test` for its drift guards, `npm run verify` to scaffold, build and test all three templates for
real). The **`web`** job of the `ci` workflow runs every package's typecheck + vitest on a PR;
the opt-in real-browser + live-server exercises (a JDK + the transpiled engine + real Chromium) live in
[`vellum-client-web/e2e`](vellum-client-web/e2e). The transpiled merge-core bundle is a Maven build
(`mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore package`).

## Status

All **11 phases** of the plan (spec §17) are implemented and tested and the suite is green — see
[IMPLEMENTATION.md](IMPLEMENTATION.md) for the suite size, stated once and dated there rather than restated
here — across the **41 top-level packages** of `com.humanfactor.emf.repository`, plus the full EMF integration layer, a JSON/HTTPS
client↔server transport (with idempotent commit, streaming, and a Prometheus `/metrics`
endpoint) plus a Hessian binary binding behind the same seam, shared JDBC stores for horizontal scale, and a real production binding behind every
pluggable SPI (LDAP authn, JDBC persistence, EMF Validation, and the Cambium/Tessera
adapters). See
[IMPLEMENTATION.md](IMPLEMENTATION.md) for the phase-by-phase status and the
custom-strategy SPI reference.

## Packages

Grouped by concern, and **by package rather than by Maven module** — the two do not line up one-to-one, and
the package axis is the one the code and the design notes use. Each is a sub-package of
`com.humanfactor.emf.repository`; see [IMPLEMENTATION.md](IMPLEMENTATION.md#module-layout) for which module
owns which.
The operation core is metamodel-agnostic (spec §4.1) — the EMF integration layer is the only
part that touches Eclipse EMF, and its dependency is `provided`.

**Core model & operations**
- `model` — the attributed-graph model: `ModelElementId`, `ModelElement`, `Project`
- `operation` — the §4.2 operation taxonomy with the `apply`/`reverse`/`canonize` algebra
- `change` — `ChangePackage`, `LogMessage`
- `version` — the version tree: `VersionId`, `Version`, `Branch`, `Snapshot`

**Client**
- `client` — `ChangeRecorder` SPI (+ default), `ProjectSpace`, durable pending log, sync controller
- `conflict` — conflict-detection strategies (fine-grained), detector, requires-closure
- `merge` — two-phase merge + headless merge policies (prefer-local / prefer-incoming / abort) and an interactive per-decision policy

**Server**
- `server` — `VersioningEngine`, `RepositoryService`, `SecuredRepositoryService`, `PersistenceProvider` (in-memory + JDBC), `LockManager`, `CommitQuota` (identity-, tenant-, project-, branch-, role-, time-window, per-operation-type, **and** per-metamodel-type commit budgets over `TenantResolver`/`RoleResolver`/`OperationClassifier`: in-memory + shared JDBC)
- `security` — pluggable authentication (in-memory, LDAP) + sessions, ACL authorization, roles/actions
- `history` — history / diff view-model
- `integrity` — model-integrity constraints + soft conflicts
- `mining` — repository-mining API
- `admin` — audited admin service (with audit-log shipping to a JSON-lines sink), retention/quota, maintenance mode, metrics
- `migration` — metamodel-migration strategy + re-baseline service

**Robustness & scale (§14)**
- `validation` — commit trust-boundary validation
- `protocol` — format negotiation, idempotent commit tokens, rate limiting
- `blob` — content-addressed large-value store (in-memory default + `FilesystemBlobStore`, a streaming, disk-backed production backend)
- `crypto` — per-tenant encryption at rest and the surrounding key lifecycle (all behind the one `TenantKeyring` / `EncryptingVersionCodec` seam):
    - authenticated AES-GCM `PayloadCipher` over the byte-backed persistence provider, keyed per tenant;
    - **key rotation** (generation-stamped blobs open under retained keys; `reencode` then retires the old key), **key escrow & recovery** (data keys wrapped into an `EscrowVault` a custodian's private key can rebuild), an **HSM** boundary (`HsmTenantKeyring` over an `HsmDevice` — keys never leave the device), a **key-usage audit log** (`AuditingTenantKeyring` → NDJSON SIEM), and **key-compromise revocation** (a compromised generation fails closed);
    - **crypto agility** (each generation bound to a `CipherSuite` — AES-GCM / ChaCha20-Poly1305) and **post-quantum** hybrids for all three layers: a hybrid AEAD `PostQuantumCipherSuite`, a hybrid `PostQuantumKeyEncapsulation` (KEM), and a dual `PostQuantumSignatureScheme`, each with a lattice slot behind its seam.
    - See [The worked tutorial](#the-worked-tutorial) for what each proves.
- `signing` — signed commits and forensic chain of custody (built on the post-quantum `crypto` signatures):
    - **signed-commit verification** — `CommitSigner`/`CommitVerifier` sign a change package bound to its project/branch/base context and check it against the author's key in a `SigningTrustStore` (tampering, replay, unknown author, and impostor keys all rejected);
    - **history audit** — a `HistoryAuditor` over a `SignedCommitLog` attests a whole history — every signature valid *and* the chain unbroken — so an inserted, removed, or reordered commit is caught;
    - **chain of custody** — a `ChainOfCustody` exports a portable, custodian-sealed `CustodyBundle` (commits + trust anchors) for offline verification, a `CustodyTransferChain` records signed hand-offs through a chain of custodians, and a `CustodyRevocationList` repudiates a compromised custodian fail-closed while still attesting the sound `trustedPath()`.
    - See [The worked tutorial](#the-worked-tutorial) for what each proves.
- `event` — update-notification transport
- `observability` — Prometheus-format metrics exporter + request counters (scraped at `/metrics`)
- `partition` — large-model partitioning strategies

**Frontends & transport**
- `cli` — headless CLI over the Core SDK
- `gateway` — framework-agnostic REST/JSON seam (read/query routes)
- `transport` — client↔server transport behind the `RepositoryEndpoint` seam. Multiple wires, one sync controller:
    - **JSON/HTTPS** — a JDK-only binding (`RepositoryHttpServer` with tunable connection backlog / worker-pool executor / graceful-drain shutdown / request-response time limits, and `RepositoryHttpClient` with connect and per-request timeouts) over a dependency-free JSON `WireCodec`.
    - **Hessian binary** — `HessianRepositoryServer` + `RemoteRepositoryService` over the same `WireCodec`, guarded by a whitelist-mode deserialization type-allowlist (`HessianTypeAllowlist`; Hessian is a `provided`, opt-in dependency).
    - **RPC & hybrid** — a prototype RPC variant (`HessianRpcServer`/`HessianRpcClient`) marshals the raw domain graph directly via `HessianDomainSerializerFactory`; a **hybrid** (`HybridRepositoryServer`/`HybridRepositoryClient`) routes small chatty calls through RPC and bulk transfers through length-framed streaming — one port, threshold-based, **both wires over one TLS `SSLContext`**.
    - **Jetty 12 deployment** — the RPC endpoint deploys into a real `jakarta.servlet` container two ways: `JettyHessianServer` + `VellumHessianServlet` wraps the servlet-agnostic `HessianSkeleton` (no jar rewriting), and `TransformedHessianServer` mounts Caucho's own `HessianServlet` after the **Eclipse Transformer** ports it `javax`→`jakarta` (a surgical child-first classloader takes only the five servlet-touching classes it rewrites and shares the app's single Hessian `io` copy). Both are CI-verified plaintext and TLS.
    - **Streaming checkout** — a `SnapshotStreamServlet` (read by `SnapshotStreamClient`) beside the RPC one: a fresh client bootstraps the whole project snapshot as NDJSON — element-by-element, never one buffered body — over the `SnapshotSource` seam, then syncs over RPC against the same host.
    - Both the in-process service and the remote clients implement `RepositoryEndpoint`, so the sync controller (commit / update / locked sync, with idempotent commit) runs **unchanged over the network** on any of these wires.

**EMF integration layer** (EMF as a `provided` dependency)
- `emf` — EMF `Resource` ⇄ `Project` mapper (file-based `.ecore`/`.xmi` loaders; enum ↔ literal-name conversion at the boundary; **feature-map groups** mapped through their derived containment subsets and **external cross-metamodel types** resolved by name via `EmfTypes`, so a model with a `books` `EFeatureMapEntry` group and external `Person` patrons round-trips whole), notification + command-stack recorders (with suspend/resume so applied remote updates don't echo back as local edits), write-through EMF-backed project, EMF Validation constraint. A worked `client` tutorial on the real Gutenberg library model runs on top — see [The worked tutorial](#the-worked-tutorial).
- `cambium` — Cambium model-evolution adapter over the `ModelUpgrader` seam
- `tessera` — Tessera partitioning adapter over the `FragmentationPolicy` seam

**Browser tier — offline-first web client** (ADR 0015; separate npm packages, not part of the Maven reactor)
- `vellum-client-web` (`@emf-vellum/client`) — the TypeScript SDK: the `repository-core` merge engine **transpiled to JS (J2CL)** and driven in a **Web Worker** over IndexedDB / OPFS stores (durable pending log + snapshot), a `fetch` `RepositoryEndpoint` (buffered **and** NDJSON streaming commit, idempotent commit tokens), realtime consumption (**version-event SSE auto-update** + presence), a service-worker read cache, and the typed `WorkspaceFacade` — the whole `WorkspaceSdk` verb surface (share / checkout / edit / commit / **commit-first `commitWithRebase`** / update / merge / history / dir) offline
- `vellum-react-web` · `vellum-svelte-web` · `vellum-vue-web` (`@emf-vellum/react` · `@emf-vellum/svelte` · `@emf-vellum/vue`) — framework bindings: reactive projects / presence / version-events + the offline-editing binding (`useWorkspace` / `workspaceStore`)
- `vellum-desktop` (`@emf-vellum/desktop`) — the **web-tech desktop host** (Option D): runs the real Java server as a loopback sidecar serving the SPA same-origin (`VELLUM_UI_DIR`), with a jlink-JRE `electron-builder` packaging recipe
- `vellum-example-spa` · `vellum-example-spa-svelte` · `vellum-example-spa-vue` — the same Rubric-driven reference SPA in each framework, over the adapters + the offline engine
- `vellum-testkit-web` (`@emf-vellum/testkit`) — the **testing kit**: `openTestWorkspace` gives a real `WorkspaceFacade` over the real host, stores and RPC with only the J2CL bundle and the network in memory, plus an in-memory server that raises a real stale-base 409 and de-duplicates on the idempotency key — and a published conformance contract (`@emf-vellum/testkit/contract`) with a drift self-test that shows it failing
- `vellum-create-app` (`create-vellum-app`) — the **starter template**: scaffolds a working offline-first SPA in React / Svelte / Vue, with the classic engine worker and its Vite bundle plugin copied verbatim from the example apps and drift-guarded against them

## Depending on Vellum from another project

**Maven.** Take one coordinate, not five: `com.humanfactor.emf:vellum-sdk-emf` (or `vellum-sdk` for the
metamodel-neutral spine, `vellum-sdk-jsonld` for the JSON-LD binding). They are `pom` aggregates that pull the
right closure transitively — `repository-core`, `repository-client`, `repository-clientkit` and the binding —
so an embedder writes one dependency rather than wiring the fine-grained modules by hand (ADR 0011).

**Published since `v0.1.0`** to GitHub Packages at `https://maven.pkg.github.com/sdybiec/Vellum`. This
repository is private, so GitHub Packages needs authentication *even to read* — a token with `read:packages`
and a matching `<server><id>github</id>…</server>` in `~/.m2/settings.xml` — and then a `<repository>` entry
with that same id in the consuming build:

```xml
<repository>
  <id>github</id>
  <url>https://maven.pkg.github.com/sdybiec/Vellum</url>
</repository>
```

Resolving from `~/.m2` after a `mvn install -DskipTests` here still works and is the better choice while both
repositories are moving together: half a minute warm, no token, and it cannot quietly resolve a *different*
version from the one you are editing.

**Eclipse RCP.** The SDK jars are **real OSGi bundles** — `bnd-maven-plugin` generates each manifest from the
module that owns the packages, so a consumer's target platform reads them rather than inventing them. Their
bundle symbolic names are `groupId.artifactId`:

| Bundle | Exports |
|---|---|
| `com.humanfactor.emf.repository-core` | the operation algebra, model, versions, api, transport |
| `com.humanfactor.emf.repository-client` | `ProjectSpace`, `WorkspaceSdk`, the sync controller, client health and progress |
| `com.humanfactor.emf.repository-clientkit` | the SWT-free view-models and injectable seams |
| `com.humanfactor.emf.repository-clientkit-emf` | the EMF binding |
| `com.humanfactor.emf.repository-clientkit-samples` | the sample models |
| `com.humanfactor.emf.repository-server` | the server tier, for tests that boot one in process |

A consuming target definition therefore needs only a Maven location naming them — **no `<instructions>` block
and no `missingManifest="generate"`**:

```xml
<location includeDependencyDepth="none" includeDependencyScopes="compile"
          includeSource="true" missingManifest="error" type="Maven">
  <dependencies>
    <dependency>
      <groupId>com.humanfactor.emf</groupId>
      <artifactId>repository-clientkit-emf</artifactId>
      <version>0.1.0</version>
      <type>jar</type>
    </dependency>
    <!-- …and each other bundle you need, listed by hand: depth="none" resolves nothing transitively -->
  </dependencies>
</location>
```

`missingManifest="error"` is worth keeping rather than softening to `generate`: it is the difference between
*these are bundles* and *we can make bundles of these*, and it fails by name if a jar ever ships without its
manifest instead of silently wrapping it.

**The p2 repository, for an RCP application.** Since `v0.1.0` it ships as a release asset —
`com.vellum.sdk.repository-0.1.0.zip`, about 2 MB — and that is the route to prefer for a consumer that is not
also developing Vellum: no checkout, no Tycho build, no JDK 21 on the consuming side.

Because this repository is private the download needs a token with `repo` scope, and p2 cannot authenticate to
a release URL by itself. So **unzip it and commit it into the consuming repository** rather than fetching it
during the build. Two megabytes buys a build that is hermetic, offline-capable, reproducible from the consumer's
own history, and needs no credential at build time — and the alternative puts a secret into every build and
every CI run of a downstream project to save nothing.

To build it from source instead — which is what you want while Vellum and its consumer are moving together —
`com.vellum.sdk.repository` produces it under the `tycho` profile:

```sh
mvn -Ptycho clean verify                                     # at the root: one reactor, no install first
# → repository-rcp/com.vellum.sdk.repository/target/repository/          (a p2 site)
#   repository-rcp/com.vellum.sdk.repository/target/*.zip                (the same, as one file)
```

It publishes the `Vellum SDK` feature — the four client bundles, `slf4j.api`, and **`com.vellum.emf.ui`**, the
reusable `VellumUndoAction` that is an `eclipse-plugin` and therefore reachable no other way. Point a target
definition at the directory or the unzipped archive:

```xml
<location includeAllPlatforms="false" includeMode="planner" includeSource="true" type="InstallableUnit">
  <repository location="file:/path/to/com.vellum.sdk.repository/target/repository"/>
  <unit id="com.vellum.sdk.feature.feature.group" version="0.0.0"/>
</location>
```

It carries **only what this project produces**, not the Eclipse platform: `includeAllDependencies` is false, so
the repository stays small and your target resolves org.eclipse.* from the Eclipse release you already depend
on. This is one location among yours, not a target platform on its own.

**Sources are published too**, in their own feature and their own category: `com.vellum.sdk.feature.source`,
carrying an `Eclipse-SourceBundle` for every bundle above. Install it beside the SDK and your IDE attaches
Vellum's sources instead of showing you a decompiler. It is a separate feature deliberately — an adopter
debugging wants it and a build server does not.

Not in it, each on purpose: `repository-server` (an adopter's client never links the server — ADR 0001),
`repository-clientkit-samples` (Gutenberg evaluation content), and the workbench bundles, which are the sample
application rather than the library.

## The worked tutorial

A worked `client` tutorial on the real Gutenberg library model exercises the whole product
surface — each capability below is proven by an example test in `…example`.

**Collaboration & sync**
- **Streaming checkout, near-real-time sync & do / undo / redo** — fresh EMF clients stream the whole library over the wire (`SnapshotStreamClient`, nothing on disk but the schema) and share it over the **Jetty Hessian RPC** server with **near-real-time** polling (`RealtimeSynchronizer`); an editing client drives its local model through `emf.edit` `EditingDomain`/`SetCommand`/`CommandStack` with do / undo / redo — every command, undo, and redo just another operation on the wire — its peer converging in real time.
- **Conflict detection & resolution** — fine-grained per-feature detection lets parallel edits coexist, while a genuine collision is resolved by a headless merge policy (keep-local or take-incoming) or an **interactive** policy that resolves each conflict on its own.
- **Branching with merge across branches** — a `feature` branch forks beside `trunk`, the two diverge, and the branch's work is merged back into trunk (non-overlapping edits integrate untouched, collisions resolved by policy, the feature branch itself untouched).
- **Version history & diff** — a `HistoryBrowser` shows the change log (author, time, message, change summary per commit) and the operation-level diff between any two versions, which — because Vellum versions operations — *is* the exact edit that happened.

**Offline, integrity & security**
- **Offline editing with reconnect** — a roaming client edits while disconnected (pending operations mirrored to a crash-recoverable durable log), survives a process crash, then recovers its offline work from disk and syncs (update + commit) against a server a colleague has since advanced.
- **EMF validation & integrity** — EMF Validation surfaces a metamodel constraint violation (a book missing its required author) as an integrity warning, and the server's trust-boundary validator rejects a structurally malformed commit before it touches the repository.
- **Security & authorization** — the library is served through a `SecuredRepositoryService` where every call carries an authenticated session and a per-project role ACL (`ADMIN ⊇ WRITER ⊇ READER`): a bad password gets no session, a reader can check out but not commit, and a user with no role is refused entirely.

**Model evolution, scale & frontends**
- **Model evolution via Cambium** — the metamodel evolves v2.2.0 → v2.3.0 (a book's `title` renamed to `name`) and the instance migrates through a `CambiumMigrationStrategy` + `ModelUpgrader`, the `MigrationService` re-baselining the head under maintenance mode while older versions stay readable under the old schema.
- **Large-model partitioning via Tessera** — a `TesseraPartitioningStrategy` splits the library into disjoint containment fragments per a `FragmentationPolicy` (fragment on the book features and each book is its own partition; fragment on `patrons` and each person splits off; nothing fragmenting leaves one partition).
- **Command-line frontend** — the whole workflow driven through the headless `Cli` one text command at a time (`login` / `share` / `create` / `set` / `commit` / `branch` / `history`), two users collaborating and a stale commit resolved with `update --prefer-local`.
- **REST/JSON gateway frontend** — a read-only web console reads the library's head, history, and branches over the framework-agnostic `RepositoryGateway` (`POST /login`, `GET /projects/{id}/…`), inheriting the same authentication and authorization (401 / 403) as every other frontend.

**Operations & observability**
- **Observability** — an operator scrapes the server's `/metrics` endpoint and reads Prometheus-format request counters and live repository gauges (projects, versions), the scrape itself unauthenticated and uncounted.
- **Administration & audit** — privileged operations (metrics, maintenance mode, retention dry-run) go through a role-gated `AdminService` that writes an append-only audit record for each, kept locally and shipped as NDJSON to a SIEM sink, with denied attempts never polluting the trail.
- **Repository mining** — a `RepositoryMiner` reports aggregate history statistics (versions, commits per author, change composition, package sizes) and replays conflict-detection strategies over the stored commits, showing the fine-grained strategy conflicts less than the coarse baseline.
- **Large-value blob store** — a book's ~1 MB cover scan goes into a content-addressed, streaming, disk-backed `FilesystemBlobStore` (SHA-256, deduplicated) and the model keeps only the compact hash, with identical content stored once and unreferenced blobs reclaimed by GC.
- **Push notifications** — the server publishes a best-effort `VersionEvent` on each commit, so a client reacts by pulling with `update` the moment a peer commits instead of polling on a timer.

**Horizontal scale & protocol hardening**
- **JDBC persistence & horizontal scale** — the library lives in a shared JDBC datastore and two `RepositoryService` nodes (separate `JdbcPersistenceProvider`s, one shared `JdbcCommitCoordinator`) serve it interchangeably: work on one node is visible on the other, and concurrent commits against the same base serialize fleet-wide so exactly one wins — no lost update across the cluster.
- **Shared session store & quota** — two secured nodes share a `JdbcSessionStore` (a login on one node authorizes work on the other; a logout clears it everywhere) and a `JdbcIdentityQuota` (a per-identity commit budget enforced across the whole cluster, so a user can't dodge it by switching nodes).
- **Request hardening on a lossy, noisy network** — a client stamps its commit with a `CommitToken` so a retry after a lost response returns the *original* version instead of appending a duplicate (exactly-once), while an abusive client is throttled at the transport edge (a fixed-window `RateLimiter`, checked before routing or authentication → HTTP 429 / `RateLimitedException`) and served again once the window rolls over.
- **Multi-tenant isolation** — one `SecuredRepositoryService` serves two tenants walled off on both axes a tenant must never leak across: **data** (a `MapTenantResolver` maps identities to tenants, and a caller from another tenant is refused every read and write through the per-project ACL, the refusal not even confirming a neighbour's project exists) and **budget** (a tenant-keyed `InMemoryTenantQuota` gives each tenant its own commit ceiling, teammates inside a tenant sharing that one budget).

**Encryption at rest** — an `EncryptingVersionCodec` over the byte-backed provider, keys behind a `TenantKeyring` (KMS seam):
- **Per-tenant encryption** — two publisher tenants share one JDBC datastore but each tenant's bytes are sealed under its own AES-GCM data key: the running server round-trips plaintext transparently while the stored `data` column holds ciphertext (proved by a raw `SELECT` against an unencrypted control), and one tenant's history can't be opened with another's key — authenticated decryption rejects the wrong key and any tampering, so a stolen database is inert.
- **Key rotation** — a tenant's data key rotates online without downtime or an up-front rewrite: each blob is stamped with its key generation, so after `rotate` new writes seal under the new key while old versions still open under a retained one; a re-encryption pass (`reencode`) then re-seals every version so the superseded generation can be retired (`retireOldKeys`). Retiring *before* re-encrypting is shown to correctly strand the old data; rotation is per tenant.
- **Key escrow & recovery** — as each data key is minted the keyring wraps it under an escrow *public* key (`EscrowDepositor`) into an `EscrowVault` holding only ciphertext, so when the operational keyring is lost the custodian holding the escrow *private* key (`EscrowRecoveryAgent`) unwraps the deposits and rebuilds the keyring (every rotated generation restored). Recovery is gated on that one private key and scoped to the tenant recovered.
- **Hardware security module** — the data keys never leave a device boundary: an `HsmTenantKeyring` over a `SoftHsmDevice` (a PKCS#11 stand-in) holds each key *inside* the device, addressable only by a handle, and runs the seal/open in the device. Because the only copy lives in the device, shredding it there makes the data unrecoverable — the behavioural proof the application never held the key.
- **Key-usage audit log** — an `AuditingTenantKeyring` decorates any keyring and writes a `KeyUsageEvent` for each seal on write and open on read, and crucially for each *refused* open (a wrong key or tampered blob) — the SIEM signal. Usage is attributed per tenant, and the trail forwards into the server's audit-log-shipping pipeline as NDJSON.
- **Key-compromise revocation** — a compromised generation fails *closed*: the keyring refuses to open any blob sealed under a revoked generation even while its key is still present. The safe runbook is rotate → re-encrypt → revoke, and the active key can't be revoked without rotating first.
- **Crypto agility** — each generation is bound to a `CipherSuite` (AES-GCM or ChaCha20-Poly1305, both real authenticated ciphers), so migrating algorithms is just rotating to a generation under the new suite — new writes seal with the new algorithm while old data still opens, then `reencode` migrates everything so the old algorithm can be retired.

**Post-quantum cryptography** — hybrid constructions behind the same seams, each with a lattice slot:
- **Post-quantum cipher suite** — a `PostQuantumCipherSuite` seals under a hybrid AEAD cascade (an AES-256-GCM leg wrapped by a ChaCha20-Poly1305 leg, leg-keys derived from one stored key by HKDF), so an adversary must break *both* primitives to recover plaintext (harvest-now-decrypt-later). The library migrates to it with the same rotate → re-encrypt → retire flow; a real lattice AEAD swaps into a leg behind the same seam.
- **Post-quantum key encapsulation** — a `PostQuantumKeyEncapsulation` hybrid KEM protects the *data key* (the asymmetric layer Shor's algorithm breaks), combining X25519 and X448 (an ML-KEM stand-in) shared secrets so breaking one leg alone can't recover a wrapped key. The combined secret keys an AES-GCM wrap (the KEM/DEM envelope) that decrypts the library at rest; the second leg is pluggable behind a `KeyEncapsulation` seam.
- **Post-quantum digital signatures** — a `PostQuantumSignatureScheme` dual-signs a commit's change package with Ed25519 + Ed448 (an ML-DSA stand-in) that verify only *together*, so a forger must break *both* schemes. Signed commits are attributable and tamper-evident; the second leg is pluggable behind a `SignatureScheme` seam.

**Signed commits & chain of custody**
- **Signed-commit verification** — a `CommitSigner` signs a commit's change package *bound to its project, branch and base version*, and a `CommitVerifier` checks it against the author's key in a `SigningTrustStore` before it is applied. Tampering, an unknown author, an impostor signing under the wrong key, and a signature replayed onto a different branch or project are all rejected.
- **Signed-commit history audit** — a `HistoryAuditor` over a `SignedCommitLog` attests a *whole* history, verifying every signature *and* that each commit links to its predecessor, so a commit spliced into, removed from, or reordered in the history is caught — a valid signature in the wrong place still breaks the chain check. The audit pinpoints the first break.
- **Chain-of-custody export** — a `ChainOfCustody` seals the ordered signed commits **and** the authors' trust anchors into a portable `CustodyBundle` with the custodian's own signature, exports it to bytes, and re-imports it unchanged; a holder verifies it offline with only the bundle and the custodian's public key. The seal binds everything — rewriting a commit, swapping an embedded author key (which would otherwise fool the audit alone), and a wrong custodian key are all rejected.
- **Chain-of-custody transfer** — a `CustodyTransferChain` records the evidence being handed off through a chain of custodians (locker → lab → court), each signing its transfer and binding the evidence fingerprint and the prior hand-off. Verification names the full custody path and catches a forged hand-off, evidence altered mid-custody, or a custodian excised from the chain.
- **Chain-of-custody revocation** — a `CustodyRevocationList` repudiates a custodian (or a single hand-off) found compromised after the fact: verification fails *closed* from that hand-off on, even though the signature is intact, and still attests how far custody was provably sound (`trustedPath()`). Revocation is scoped and enforced against the list supplied at verification time (a fresh CRL check).
