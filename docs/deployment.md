# API docs & deploy artifacts

PROD-13 packages Vellum for reproducible, verifiable deployment: an OpenAPI spec for the HTTP transport, a
container image, a Helm chart, and a supply-chain story.

## OpenAPI

[`deploy/api/openapi.yaml`](../deploy/api/openapi.yaml) is the OpenAPI 3.0 spec for the
`RepositoryHttpServer` routes — login, share/checkout/commit, head/changes/history/branches, lock/unlock,
blob streaming, and the ops endpoints (`/metrics`, `/healthz`, `/readyz`). It documents the session header,
the correlation/trace headers (PROD-03/07), the idempotency key (PROD-14.3), and the full error-status map
(401/402/403/409/413/422/423/429/503) the client reconstructs into typed exceptions.

`OpenApiSpecTest` guards it against drift: it asserts every route the server actually exposes is documented,
so adding a route without documenting it fails the build. Generate client SDKs / rendered docs from the spec
with any OpenAPI generator (`openapi-generator`, Redoc, Swagger UI).

## HTTP server provider (JDK or Jetty)

The HTTP transport runs on one of two interchangeable providers, chosen by `vellum.http.provider` — the same
routing, streaming, TLS rotation, and app-layer protections (rate limiter, load-shedder, drain) on either; only
the socket layer differs:

- **`jetty`** — an embedded **Jetty 12** server, the production provider: **HTTP/2** (h2 negotiated by ALPN over
  TLS, h2c over cleartext) alongside HTTP/1.1, a **real per-connection idle timeout** wired to
  `vellum.request.timeout`, WebSocket **presence**, and TLS with **zero-downtime certificate rotation**
  (`ReloadableSslContext` → Jetty `SslContextFactory`, PROD-12). The client-facing repository port and the
  operator admin port switch together.
- **`jdk`** — the JDK's built-in `com.sun.net.httpserver`. Zero extra dependencies; fine for development, CI, and
  low-traffic internal single nodes, and the deliberate choice for the bundled **Local Vellum** (single-user, so it
  wants the lean, fast host). HTTP/1.1 only, no WebSocket, and its per-request deadline is a coarse process-global
  (`sun.net.httpserver.maxReqTime`).
- **`auto`** (**default**) — resolve against the runtime classpath: use **Jetty when its jars are present** (the
  standalone server ships them), else fall back to the **JDK** host. So a normal server deployment gets Jetty
  automatically, while a lean embed that ships no Jetty jars still boots on the JDK host instead of failing. An
  explicit `jetty`/`jdk` always overrides; the Local Vellum child launcher pins `jdk` explicitly for this reason.

Select it with one config key — no code change:

```sh
VELLUM_HTTP_PROVIDER=jetty   # or jdk, or auto (the default)
```

**Extra dependencies.** Like EMF / Hessian / the servlet API, Jetty is `provided` — the JDK-only core never
pulls it in, which is why the `auto` default degrades to the JDK host when they are absent rather than failing to
boot. A deployment on Jetty (explicitly, or by letting `auto` pick it) puts these on the runtime classpath /
image (all at the one Jetty version the root POM's `jetty.version` property sets):

- `org.eclipse.jetty.ee10:jetty-ee10-servlet` — the Servlet 6 container;
- `org.eclipse.jetty.http2:jetty-http2-server` — the HTTP/2 transport;
- `org.eclipse.jetty:jetty-alpn-server` + `org.eclipse.jetty:jetty-alpn-java-server` — ALPN for h2 over TLS.

Under Jetty the JDK servers are built *handler-only* (they route requests but bind no socket), so exactly one
socket is opened per port. The `RepositoryHttpClient` **negotiates HTTP/2 transparently** — h2 over TLS (ALPN)
or h2c over cleartext against the Jetty provider, falling back to HTTP/1.1 against the JDK provider; the wire
protocol never changes the returned domain objects (`httpVersion()` reports what a call negotiated). The Tier B
edit-view client does the same. HTTP/2 is not limited to the JSON transport: every embedded-Jetty binding builds
its connector from one shared factory (`JettyConnectors`), so the legacy Hessian RPC deployments
(`JettyHessianServer`, `TransformedHessianServer`) speak h2/h2c on the same terms. See the
[config reference](config-reference.md) for the keys and the transport design note for the provider seam.

## Legacy Hessian RPC port (optional)

Beyond the two JSON ports, a node can expose the legacy **Hessian binary-RPC** transport on a third port for
older clients. It is **opt-in and off by default** — set
`vellum.hessian.port` to enable it:

```sh
VELLUM_HESSIAN_PORT=8090                 # a fixed port; omit the var to disable, 0 for an ephemeral one
VELLUM_HESSIAN_TLS_KEYSTORE=/etc/vellum/hessian.p12   # its own keystore (see below)
VELLUM_SECRET_HESSIAN_TLS_PASSWORD=…
```

- It runs on **embedded Jetty** regardless of `vellum.http.provider` (so it pulls in the same Jetty `provided`
  dependencies), and speaks **HTTP/2** like the JSON ports. Unlike them it has **no `com.sun.net.httpserver`
  fallback**: setting `vellum.hessian.port` on a deployment that ships no Jetty jars is refused at boot, naming
  the requirement and the remedy, rather than failing later inside Jetty with a `NoClassDefFoundError`. It fronts the *same guarded* repository the JSON
  ports serve, plus its streaming-checkout route.
- It carries its **own TLS keystore** (`vellum.hessian.tls.keystore` / `vellum.hessian.tls.password`),
  independent of the repository and admin keystores — typically an internal-CA certificate. Its certificate
  **rotates with the node's**: `POST /admin/node/tls-reload` re-reads every configured keystore from disk and
  hot-swaps all three connectors, with no restart and no dropped connection (PROD-12).
- **Security posture: authenticated and authorized, like every other port.** Each call carries the caller's
  `X-Session-Id` — a session from the JSON port's `login`, so one login serves every port a node opens — and is
  checked against the project ACL, the tenant-lifecycle write gate, data residency and the identity quota before
  it reaches the repository — with one exception worth naming rather than glossing: the four **metamodel catalog**
  calls are server-wide, not project-scoped, so none of those four checks has a subject to apply to. Reading the
  catalog needs only a session, deliberately: a metamodel is a *schema* rather than data — it says what shapes
  exist, not what anyone modelled, and a client that cannot read it cannot interpret a project it does have
  access to. Writing is where the edge was: a namespace pointer is **append-only for everyone**
  (`SecuredRepositoryService.putCatalogMetamodel`), with the node's operators as the only correction path, and
  that is what stands in for an ACL there. A call with no session is refused with `AuthenticationException`; a session without
  the right grant, with `AccessDeniedException`; an unauthenticated `/checkout` gets `401`. The `owner` argument
  the RPC interface carries is **ignored** in favour of the session's principal, so no authenticated caller can
  commit or take a lock in someone else's name.

  Every call on **both** routes — RPC and the checkout stream — carries the caller's **correlation id**
  (`X-Correlation-Id`) and **W3C traceparent**, stamped by the client per call and bound around the server's
  dispatch, so work done over this port joins the same audit trail and the same trace as work done over the JSON
  ports. A caller in no scope of its own still gets an id
  minted rather than omitted.

  All eight **commit quotas** apply here too — identity, tenant, project, branch, role, time-window,
  operation-type and metamodel-type — each refusing with its own exception so a client can tell which ceiling it
  hit — and an `importHistory` is charged for the operations it lands, against the four of those eight that are
  defined for a project that does not exist yet. It also observes the node's **drain state** and the **rate
  limit**: while the node is draining, `share`, `commit` and `importHistory` are refused here as on the JSON
  ports (the gate is on the guarded service, so no transport can miss it), and `vellum.ratelimit.*` meters this port from the *same* per-caller budget — one session gets one
  allowance however it spreads its traffic across ports. A throttled caller gets `429` with `Retry-After`.

  Bind it to an internal interface anyway. Defence in depth is worth having, and the port still exposes a wire
  the JSON port does not; what changed is that the network is no longer the *only* thing between a stranger and
  every project on the node. The port must differ from the repository and admin ports (the launcher rejects a
  collision); `Node.hessianPort()` reports the bound port (`-1` when disabled).

  This is a **breaking change for clients that predate it**: a client that never authenticated is now refused
  on every call, and the remedy is to call `useSession(...)` with a session id (below). There is deliberately no
  flag to turn the guard off — a switch that restores an unauthenticated write path into every project is not a
  compatibility option, it is the hole with a name.
- **Not in the distribution.** `repository-dist` packages `repository-server` and Jetty only, so the binding jar
  is not in `lib/` and setting `vellum.hessian.port` on the release tarball or the container image fails at boot
  with *"no `EmbeddedServerProvider` is on the classpath"*. Add `repository-transport-hessian` and
  `com.caucho:hessian` to `lib/` to enable it.

### Edge controls on this port

The six controls the launcher configures per port all reach this one, carried together as an
`EmbeddedServerPolicy` through the `EmbeddedServerProvider` SPI:

| Control | Key |
|---|---|
| rate limit (429 + `Retry-After`) | `vellum.ratelimit.max` / `.window` — the *same* limiter instance the JSON ports use, so a caller spreading traffic across ports spends one budget |
| admission ceiling (503 + `Retry-After`) | `vellum.admission.max-concurrent` — the same shedder instance, for the same reason |
| connection idle timeout | `vellum.request.timeout` |
| drain window on shutdown | `vellum.drain.timeout` (PROD-04) |
| request counters | one `RequestCounters` per node, so `/metrics` reports the node's request rate rather than the JSON ports' |
| request body ceiling (413) | `vellum.request.max-bytes` — 256 MiB by default, and now on **both** ports: the JSON port parsed every non-blob body with `readAllBytes()` until this port got a ceiling and became the stronger of the two. On the RPC route it has to be at the transport: a skeleton deserialises the whole argument graph before it invokes anything, so a call carrying a large `byte[]` (`importHistory`, `uploadMetamodel`) is in heap before any guarded method could object. A declared `Content-Length` is refused as `413`; a chunked body is stopped at the same ceiling by a cap on the request stream, which Hessian reports as a fault rather than a status |
| node drain gate | below the transport, in `SecuredRepositoryService`, so no port can lack it |

`vellum_http_errors_total` counts a request that failed, on all three ports. Both the HTTP-level refusals this
port issues (429, 503, 501, 401, 403, 404, 405) and a call that reaches the endpoint and throws are counted — the
latter arrives as a Hessian fault inside a `200`, and used to be left out on the argument that such a call was
visible below the transport anyway. It was not: the audit log records admin actions and login outcomes, and the
operation-error metric is dropped whenever `vellum.tracing.sample-rate` is `0`, which is the default.

The RPC routes accept `POST` only and the checkout route `GET` only; anything else is `405`, counted like any
other refusal.

Two of these arrived in one pass, three in a later one and the counters in a third, and the gap between them is
worth stating: the first pass closed the two controls it was asked about and did not ask whether they were a
category. They were — a
documented, runtime-tunable `vellum.*` key applied to two of the node's three ports — and the other three sat
that way until someone compared the ports knob by knob. They travel together now so that a binding gets all of
them or none, rather than whichever the person wiring it remembered.

### Connecting a client

The port serves six routes: four because an RPC skeleton dispatches exactly one interface per mount, and two
more because the bulk calls are streamed rather than dispatched.

| Route | Surface | Calls |
|---|---|---|
| `/rpc` | `RepositoryEndpoint` | commit, commitDeclaring, commitMergeDeclaring, headOf, getChanges, update, stateDigest, storedDigest, historyChain, canonicalForm, checkoutVersion, acquireLock, renewLock, releaseLock, dryRunConformance |
| `/rpc/projects` | `ProjectManagementEndpoint` | share, listProjects, deleteProject, branches, createBranch, history, commitMerge, exportHistory, importHistory, tags, tag, removeTag, listGrants, grantRole, revokeRole |
| `/rpc/metamodels` | `MetamodelEndpoint` | metamodelOf, contentTypeOf, declarationOf, setDeclaration, uploadMetamodel, downloadMetamodel, catalogNsUris, catalogMetamodel, catalogMetamodelHash, putCatalogMetamodel |
| `/checkout` | streaming (NDJSON) | checkout, checkoutVersion |
| `/commit-stream` | streaming (framed) | commit |
| `/changes-stream` | streaming (framed) | getChanges |

The **Calls** column is method names and nothing else, so it can be compared to the interfaces the routes
dispatch —
[`HessianRouteCoverageTest`](../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/docs/HessianRouteCoverageTest.java)
fails the build on a call this table omits, a call it invents, or a route mounted here and unlisted (or listed
and unmounted). It was written in prose until that check existed, and the prose had already stopped naming seven
of the port's twenty-eight calls. `commit` has two forms — with and without a `CommitToken`, both on the wire;
`/checkout` streams a whole project's baseline as newline-delimited JSON rather than returning it.

**The two framed routes, and when a client uses them.** `/rpc` marshals one buffered object graph per call,
which is the right shape for `headOf` and a lock and the wrong one for a change package that can be arbitrarily
large. So `commit` and `getChanges` are served twice: over RPC, and over a length-framed stream that moves one
operation at a time and never holds the payload whole at either end. A `VellumHessianClient` chooses per call
without being asked — `headOf`, both lock calls, and a `commit` below 256 operations go over RPC; a larger
commit, a commit carrying a `CommitToken`, and every `getChanges` are streamed. `withStreamThreshold(int)`
moves that boundary, which is worth doing where operations are unusually large, since the threshold counts
operations rather than bytes.

Both framed routes carry the same edge controls as the RPC ones — the session header, the rate limit, the body
ceiling, admission control, the drain window and the error counters — because they are mounted through the same
`EmbeddedServerPolicy`. They add one limit of their own: a single frame may not exceed 16 MiB, and a streamed
commit may not exceed 5,000,000 operations, which is the same backstop and the same number the JSON port's
`/commit-stream` applies. An over-long commit is drained before it is refused, so the client reads a clean
rejection rather than a reset connection.

**Still JSON-only, and deliberately.** `login` — the one call that must work without a session, so it carries
the throttle, the lockout and the password-hashing cost this binding does not implement; a second unthrottled
way to guess passwords is not a feature. Blobs are the one bulk transfer that is genuinely incremental end to
end — the store is `put(InputStream)`/`open()` and the JSON route never materialises an attachment at either
end — so moving them to RPC would *destroy* an incremental path rather than merely fail to add one. (Contrast
`exportHistory`, which this port does serve: the service builds that bundle whole regardless, so there was no
incremental path to lose. The test is whether one exists, not how big the bytes are.) Version events (SSE) and
presence (WebSocket) cannot be RPC at all, because they push, and
`stream-tickets` mints the credential those streams authenticate with, so it would authenticate nothing.
`healthz`, `readyz` and `metrics` are infrastructure endpoints for probes and scrapers rather than client
capabilities.

**Still JSON-only, and not deliberately: `logout`.** A `VellumHessianClient` can present a session and cannot
end one, so a caller must keep a JSON client alive purely to tear down. That is an artefact of the order the two
clients were written in, not a decision — the same asymmetry the session refresh had in the other direction —
and it is recorded as a debt rather than dressed up as a design choice. Both lists are held to the dispatch
table by
[`HessianSurfaceParityTest`](../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/docs/HessianSurfaceParityTest.java),
which fails the build on a JSON route that is neither reachable here nor written down as absent, on anything
argued out of this port that later appears on it, and on an entry naming a route that no longer exists. This
paragraph was prose until that check existed, and the prose was already missing six of the eleven absences.

The client needs `repository-transport-hessian` **and** `com.caucho:hessian` on its classpath — the module
scopes Hessian `provided`, so it does not arrive transitively.

Authentication is the JSON port's: `login` there, then present the session on the Hessian wire.
`VellumHessianClient` holds all four routes behind one connection, one TLS configuration and one session, so
there is one place to authenticate rather than four:

```java
String session = jsonClient.login("alice", "…");     // the repository port, as usual

VellumHessianClient vellum = new VellumHessianClient(
        URI.create("https://vellum.internal:8090"), tls).useSession(session);

vellum.projects().share("lib", seed, log, null, null);
CheckoutResult baseline = vellum.checkout("lib");
vellum.sync().commit("lib", Branch.DEFAULT, baseline.version(), changes, log, null);
vellum.metamodels().putCatalogMetamodel("http://vellum/lib", ecore);
```

The individual stubs (`HessianRpcClient`, `SnapshotStreamClient`) remain, each with its own `useSession` — the
counterpart of `RepositoryHttpClient.useSession`, and the same session value.

**Sessions expire** (30 minutes by default), and every route then refuses with `AuthenticationException`. Give
the client a session source and it recovers transparently — one refresh, one retry, across all four routes:

```java
vellum.withSessionRefresh(() -> jsonClient.login("alice", "…"));
```

A source rather than a username and password, because this binding cannot log in: `login` lives on the JSON
port with the throttle and the lockout. It is also the observation point — it is called exactly when a re-auth
is attempted, which is what `RepositoryHttpClient` needs a separate `ReauthenticationListener` for. Returning
`null` or throwing means "no fresh session", and the caller's original `AuthenticationException` stands.

Through the workspace registry, the binding resolves over the `RemoteEndpointProvider` SPI. The SPI has no
credential parameter — same as HTTPS — so the session is bound afterwards, which is what
`ConnectionProvider.httpDefault()` does for the JSON client and what a Hessian deployment's own
`ConnectionProvider` does here:

```java
ServerInfo server = new ServerInfo("prod", "vellum.internal", 8090, Protocol.HESSIAN, "main");
RepositoryEndpoint endpoint = server.endpoint(tls);   // tls trusting the port's internal-CA certificate
if (endpoint instanceof HessianRpcClient hessian) {
    hessian.useSession(session);
}
```

The commit idempotency token (PROD-14.3) travels this port, and until recently it did not: the overload that
carries it is a `default` on `RepositoryEndpoint`, `HessianRpcClient` inherited rather than overrode it, and a
concrete class resolves an inherited default *locally* — so the token was discarded on the client and
exactly-once was silently at-least-once here. It is now overridden, and
[`HessianRpcClientSurfaceTest`](../repository-transport-hessian/src/test/java/com/humanfactor/emf/repository/transport/hessian/HessianRpcClientSurfaceTest.java)
fails the build on any method of that interface the stub inherits rather than overrides.

One caveat does remain, and it is a consequence of how RPC dispatch works: every signature on these interfaces is
a wire contract. Adding a parameter breaks callers where a JSON body would have absorbed a new optional field, so
the interfaces avoid `Optional` (not `Serializable` — the encoder refuses it) and declare `List`/`Map` rather than
`Set` (a set is re-read as a list, which fails at the client's cast rather than at the value). Overloads are
carried by argument-count mangling on the wire (`commit__7`), which the client enables explicitly — with it off
two methods of one name collide and one is dispatched onto the other.

## Container image

[`deploy/Dockerfile`](../deploy/Dockerfile) is a two-stage build of the **server distribution**:

- the build stage runs `mvn -pl repository-dist -am package`, so only parent → core → server → dist are
  built; the RCP/Tycho bundles and the sample apps in the same reactor are skipped;
- the runtime stage copies `repository-dist/target/vellum-server` — the same `bin/` + `lib/` tree the release
  tarball unpacks to — onto a minimal `temurin-17-jre` and runs it as **non-root** (uid 10001) through
  `bin/vellum-server`, which `exec`s the JVM so it is PID 1 and receives SIGTERM for the drain;
- dependencies resolve from the **pinned** versions in `pom.xml` (EMF, Hessian, servlet and the logging
  binding are `provided` — a deployer adds them);
- jars are **timestamp-normalised** by `<project.build.outputTimestamp>` in the root pom, which is the
  property Maven actually reads. Override it per build with
  `--build-arg SOURCE_DATE_EPOCH=<epoch-seconds>`; CI passes the commit time. Setting `SOURCE_DATE_EPOCH`
  as an environment variable alone does nothing — an earlier version of this file claimed it did.

The image exposes **8080** (client-facing repository) and **8081** (operator admin), the
`VellumConfigKeys` defaults. Both serve plaintext HTTP until `VELLUM_REPOSITORY_TLS_KEYSTORE` /
`VELLUM_ADMIN_TLS_KEYSTORE` name a PKCS#12 keystore. Never publish the admin port. With no configuration at
all the server starts as a single non-durable in-memory node, which is what makes the CI smoke test possible.

```sh
docker build -f deploy/Dockerfile -t vellum:dev .
docker run --rm -p 8080:8080 -p 8081:8081 vellum:dev
curl -fsS http://localhost:8080/healthz     # {"status":"alive"}
```

> **Why this is now tested.** The image build in `ci.yml`'s `java` job (then `supply-chain.yml`) used to be gated on
> `if: startsWith(github.ref, 'refs/tags/')`, so it ran only on a release tag. The Dockerfile went stale
> through the reactor split and stayed broken for months — the one step that would have caught it was the one
> step that never ran on an ordinary commit, and it would have failed at the moment it mattered most. The
> build and a `/healthz` smoke test now run on **every** CI run; only publishing and signing are release-gated.
> `ContainerBuildTest` fails the ordinary test suite if that gate returns, if the Dockerfile stops building
> `repository-dist`, or if `.dockerignore` grows a rule that would exclude the launcher scripts.

Pin base images by **digest** in production. Sign and attest:

```sh
cosign sign --key <key> ghcr.io/example/vellum@sha256:...          # signed image
syft ghcr.io/example/vellum@sha256:... -o spdx-json > sbom.json     # SBOM
cosign attest --predicate sbom.json --type spdxjson ghcr.io/example/vellum@sha256:...
```

Verify at admission (e.g. a Kyverno/cosign policy) so only signed, attested images run.

## Helm chart

[`deploy/helm/vellum`](../deploy/helm/vellum) deploys a fleet:

- `replicaCount` nodes coordinating via the shared datastore (commit coordinator + lock store);
- config from `VELLUM_*` env and **secrets from a referenced Secret**, never inlined in `values.yaml`
  (PROD-06);
- liveness/readiness probes wired to `/healthz` and `/readyz`, a `preStop` drain hold, and a
  `terminationGracePeriodSeconds` that exceeds it (PROD-04);
- the TLS keystore mounted from a Secret — `ReloadableSslContext` (PROD-12) rotates it without a restart.

```sh
helm install vellum deploy/helm/vellum \
  --set image.tag=@sha256:... \
  --set config.VELLUM_DB_URL=jdbc:postgresql://vellum-db:5432/vellum
```

## Reproducible build & pinned dependencies

- Every dependency in `pom.xml` is version-pinned; the surefire/compiler plugin versions are pinned too.
- Build offline (`mvn -o`) against a warmed local repository for hermeticity.
- `SOURCE_DATE_EPOCH` normalizes timestamps; combined with pinned inputs the jar is reproducible.
- The image is built from pinned base digests, signed, and shipped with an SBOM and attestation.

## Cross-references

| Concern | Doc |
|---|---|
| Config & secrets | [config-reference.md](config-reference.md) |
| HTTP provider seam (JDK / Jetty) | [design/transport-package-structure.md](design/transport-package-structure.md) |
| Schema migrations | [schema-migrations.md](schema-migrations.md) |
| Health / drain (probes) | [health-and-drain.md](health-and-drain.md) |
| Logging / tracing / metrics | [logging.md](logging.md) · [tracing.md](tracing.md) · [slos-and-alerting.md](slos-and-alerting.md) |
| Backup / restore / DR | [backup-restore-dr.md](backup-restore-dr.md) |
| Resilience / TLS rotation | [resilience.md](resilience.md) |
