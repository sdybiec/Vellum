# Vellum documentation

Vellum is an operation-based, offline-capable version-control repository for EMF models.
This is the map of the documentation: an **ordered on-ramp** first, then the **full index** grouped by topic.

New here? Don't read the docs top to bottom — pick the reading path for what you're doing and follow it.

Prefer one document? The illustrated [Overview and User Guide](guide/README.md) covers concepts, the Workbench,
the Java and browser SDKs and operations in a single Word file.

## Reading paths

### I'm new to Vellum — build the mental model

1. **[Specification §1–§3](Vellum-Specification.md)** — what Vellum is, the domain (projects, versions,
   branches, change packages), and the [architecture overview](diagrams/architecture-overview.svg). Stop at §3;
   the rest is reference.
2. **[server-internals.md](server-internals.md)** — how a request flows through the layered seams, the **cost
   model** (what each operation costs in the tunables), and the **memory model** (the three heap pools). This
   is the single doc that ties the spec, the metrics, and the benchmarks together.
3. **[Specification §6–§7](Vellum-Specification.md)** — the read path (checkout/resolve = snapshot +
   replay) and the write path (the per-project commit critical section) in detail.
4. **Run a benchmark** — pick one from [§14.9](Vellum-Specification.md#149-performance--concurrency-benchmarks)
   (e.g. `SnapshotPolicyCurve` or `EndToEnd`) with `-Dvellum.bench=true` to see the cost model move. The
   [benchmark index](diagrams/benchmark-index.svg) shows what each one exercises.

### I operate Vellum — run it to a service level

1. **[deployment.md](deployment.md)** + **[config-reference.md](config-reference.md)** — package, deploy, and
   configure a node; every tunable and which env var sets it.
2. **[health-and-drain.md](health-and-drain.md)** + **[slos-and-alerting.md](slos-and-alerting.md)** — the
   probes, the drain lifecycle, and the metrics/alerts to run it to an SLO.
3. **[capacity.md](capacity.md)** — load-shedding, autoscaling, and the one hard scaling limit (the per-project
   commit ceiling).
4. **[resilience.md](resilience.md)**, **[backup-restore-dr.md](backup-restore-dr.md)**,
   **[retention.md](retention.md)** — riding out dependency blips, recovering state, bounding growth.

### Something is slow or falling over — diagnose it

1. **[diagnosing-performance.md](diagnosing-performance.md)** — the **symptom → signal → fix router**. Start
   from what you observe, read the discriminating signal, land on the subsystem. This is the front door for
   any performance or scaling problem.
2. From the router, the per-subsystem runbook it points you to:
   **[snapshot-cache.md](snapshot-cache.md)** (checkout/resolve latency, cache hit ratio),
   **[capacity.md](capacity.md)** (commit throughput, OOM), **[tracing.md](tracing.md)** /
   **[slos-and-alerting.md](slos-and-alerting.md)** (where the signals live).
3. **[server-internals.md](server-internals.md)** — the model behind the router when the symptom doesn't fit a
   row cleanly.
4. **Confirm offline** — reproduce with the [§14.9 benchmark](Vellum-Specification.md#149-performance--concurrency-benchmarks)
   the router names before changing production config.

### I'm contributing to Vellum

1. **[design/README.md](design/README.md)** — the design notes: why the server, transport, and admin packages
   are shaped the way they are, and the tier-A/B/C client model.
2. **[design/production-readiness.md](design/production-readiness.md)** +
   **[design/production-readiness-checklist.md](design/production-readiness-checklist.md)** — the PROD-NN
   backlog each operator doc traces back to.
3. **[Specification](Vellum-Specification.md)** as reference, and **[diagrams/README.md](diagrams/README.md)**
   for every rendered figure with its source.
4. **Working on the browser tier?** The offline-first SPA client is a separate track — start at
   **[ADR 0015](adr/0015-vellum-in-the-browser-offline-first-spas.md)** (the decision + the phase map), then the
   **[`vellum-client-web`](../vellum-client-web)** package (the `repository-core` merge engine transpiled to JS and
   driven in a Web Worker); its real-browser + live-server exercises are in
   **[`vellum-client-web/e2e`](../vellum-client-web/e2e)**.

## Full index

### Start here

| Doc | What it covers |
|---|---|
| [Vellum-Specification.md](Vellum-Specification.md) | The complete specification — domain, protocol, persistence, metrics (§13.3.1), benchmarks (§14.9) |
| [server-internals.md](server-internals.md) | Request lifecycles, the cost model, the memory model, the SPI seam catalog |
| [diagnosing-performance.md](diagnosing-performance.md) | Symptom → signal → fix router for performance & scaling problems |

### Performance, capacity & observability

| Doc | What it covers |
|---|---|
| [snapshot-cache.md](snapshot-cache.md) | The snapshot cache (the store↔engine middle tier): sizing, metrics, per-tenant opt-out |
| [capacity.md](capacity.md) | Load-shedding, autoscaling, the per-project commit ceiling |
| [tracing.md](tracing.md) | The tracing seam, spans on the hot paths, W3C trace propagation |
| [slos-and-alerting.md](slos-and-alerting.md) | The metrics, SLOs, alerts, and security-event shipping |
| [logging.md](logging.md) | Structured logging and the correlation id threaded from the edge |

### Deploy & configure

| Doc | What it covers |
|---|---|
| [deployment.md](deployment.md) | OpenAPI spec, deploy artifacts, reproducible packaging |
| [config-reference.md](config-reference.md) | Every config key, its default, and its env var (generated from the schema) |
| [health-and-drain.md](health-and-drain.md) | Liveness/readiness probes and the two-phase node drain |
| [schema-migrations.md](schema-migrations.md) | Ordered, versioned shared-store schema migrations |

### Run it reliably

| Doc | What it covers |
|---|---|
| [resilience.md](resilience.md) | Retry, circuit breakers, TLS rotation, pool tuning |
| [backup-restore-dr.md](backup-restore-dr.md) | Backup, restore, and disaster recovery of the append-only state |
| [retention.md](retention.md) | History retention and orphan garbage collection |
| [chaos-and-replicas.md](chaos-and-replicas.md) | Deterministic fault injection and read replicas |

### Multi-tenant, admin & compliance

| Doc | What it covers |
|---|---|
| [admin-control.md](admin-control.md) | The audited admin control surface — API, CLI, UI |
| [user-lifecycle.md](user-lifecycle.md) | Runbook: provision, disable/enable, and deprovision users & passwords (per provider) |
| [campaigns.md](campaigns.md) | Fleet-wide administrative job orchestration |
| [upgrading-a-model.md](upgrading-a-model.md) | Moving projects to a new metamodel version: dry run, backup, closing projects |
| [tenant-lifecycle.md](tenant-lifecycle.md) | Provision, suspend/resume, and deprovision tenants |
| [governance.md](governance.md) | Audit WORM/retention, data residency, legal hold |
| [supply-chain.md](supply-chain.md) | Release bill-of-materials, signatures, provenance |
| [authentication-and-access-control.md](authentication-and-access-control.md) | Who a caller is and what they may touch — the auth providers, sessions, the permission model, and model-level ACLs |

### Design & reference

| Doc | What it covers |
|---|---|
| [design/README.md](design/README.md) | All design notes — package structure, client tiers, conflict detection, pub/sub, CQRS projection, migration story |
| [published/README.md](published/README.md) | Standalone HTML documents authored for an audience — the technical whitepaper, its executive summary, and the failure-impact matrix. HTML is the source of record here (no Markdown behind them) |
| [adr/README.md](adr/README.md) | Architecture Decision Records — crossroads decisions and why one road was taken |
| [diagrams/README.md](diagrams/README.md) | Every rendered diagram with its source `.mmd` and the spec section it appears in |
| [adr/0015](adr/0015-vellum-in-the-browser-offline-first-spas.md) · [`vellum-client-web`](../vellum-client-web) | The offline-first **browser tier**: the J2CL-transpiled merge engine in a Web Worker, the framework adapters, the desktop host, and the example SPA |
| [merge-cases.md](merge-cases.md) | **What happens when two people edit the same model**: each of the merge fixtures in words — what you did, what they did, the policy, the outcome. Generated from the fixtures and held to them by a test |
| [vellum-web-sdk-reference.md](vellum-web-sdk-reference.md) | API reference for the browser tier — the `@emf-vellum/client` façade, its verbs, and the React/Vue/Svelte adapters |
| [vellum-rcp-sdk-reference.md](vellum-rcp-sdk-reference.md) | API reference for the **Eclipse/SWT tier** (ADR 0020) — the four artifacts, the two moves (off the display thread and back onto it), the superseding-versus-bounded read decision, and which layers apply to a host that is not RCP |
| [vellum-large-models-guide.md](vellum-large-models-guide.md) | Opening, keeping and moving **large EMF models** — resume from `KeptCopies` instead of checking out, the binary checkout and history-import routes and their trade-offs, what each phase costs at 628,146 elements, the benchmark that measures your own, and the hot-path rules contributors learned from it |
| [vellum-generated-editor-guide.md](vellum-generated-editor-guide.md) | Making a metamodel's **generated EMF editor** Vellum-aware: the genmodel switch, generating with the Vellum editor templates headless or in the IDE, retagging old hand edits, and the contract to check it against |
| [vellum-web-cookbook.md](vellum-web-cookbook.md) | Task-shaped offline-first recipes for SPA developers — connect, edit offline, resolve a conflict, manage local state; every block executed and drift-guarded |
| [multi-user-demo.md](multi-user-demo.md) | Walkthrough: two clients against one server, seeing each other's edits, conflicts, and presence |
