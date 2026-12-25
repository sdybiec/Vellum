# Operate Vellum

These are the guides for running a Vellum server: deploying it, keeping it to a service level, protecting its data,
diagnosing it and administering it. They are the operator documents from the repository's `docs/` directory,
served here as they are written there.

Links marked **source** open the source repository on GitHub, which needs access to it: the specification, the
design notes behind each feature, and the code.

## Run it to a service level

Read these in order the first time.

1. [Deploy](../../../docs/deployment.md) and the [configuration reference](../../../docs/config-reference.md):
   package, deploy and configure a node, and every setting with the environment variable that sets it.
2. [Health, readiness and drain](../../../docs/health-and-drain.md) and
   [SLOs and alerting](../../../docs/slos-and-alerting.md): the probes, the drain lifecycle, and the metrics and
   alerts to run it to a service level.
3. [Capacity and load-shedding](../../../docs/capacity.md): load-shedding, autoscaling, and the one hard scaling
   limit, the per-project commit ceiling.
4. [Resilience](../../../docs/resilience.md), [backup, restore and disaster recovery](../../../docs/backup-restore-dr.md)
   and [retention](../../../docs/retention.md): riding out dependency failures, recovering state, bounding growth.

5. [Upgrade a model](../../../docs/upgrading-a-model.md): move projects to a new version of their metamodel, with a dry
   run, a backup and the projects closed while it runs.

## When something is slow or failing

1. [Diagnosing performance](../../../docs/diagnosing-performance.md) routes from what you observe, through the
   signal that tells causes apart, to the subsystem and its fix. Start here for any performance or scaling problem.
2. It points to the runbook for each subsystem: the [snapshot cache](../../../docs/snapshot-cache.md),
   [capacity](../../../docs/capacity.md), [tracing](../../../docs/tracing.md) and
   [SLOs and alerting](../../../docs/slos-and-alerting.md).
3. [Server internals](../../../docs/server-internals.md) is the model behind the router, for a symptom that does
   not fit one of its rows.

## Go deeper

- [Where the cache goes](../../../docs/published/where-the-cache-goes.html): what the snapshot cache holds, where its
  memory goes, and what that means for sizing.
- [The failure impact matrix](../../../docs/published/vellum-failure-impact-matrix.html): what each component's
  failure does to commit, checkout, authentication, realtime and administration, and how far it reaches.

## Administer

[The admin API, CLI and UI](../../../docs/admin-control.md),
[authentication and access control](../../../docs/authentication-and-access-control.md), the
[user](../../../docs/user-lifecycle.md) and [tenant](../../../docs/tenant-lifecycle.md) lifecycles,
[campaigns](../../../docs/campaigns.md) for long-running admin jobs, and [governance](../../../docs/governance.md):
audit retention, data residency and legal hold.
