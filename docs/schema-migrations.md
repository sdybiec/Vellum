# Database schema migrations

Vellum's shared-store schema evolves through **ordered, versioned migrations** (production-readiness PROD-02),
not ad-hoc `CREATE TABLE IF NOT EXISTS`. The migrations are the single source of truth in
`server/persistence/VellumSchema.MIGRATIONS`, run by `server/persistence/SchemaMigrator`.

## How it works

- Each change is a `Migration` with an integer `version`, a description, and idempotent SQL.
- `SchemaMigrator.migrate()` applies every migration newer than the recorded version, in order, and records
  each in a `schema_migrations` ledger. It is **idempotent** (a second run applies nothing).
- `verify()` fails fast unless the schema is exactly at the latest known version.
- A store recorded at a version **newer** than the running build is **refused** — an older node must not run
  against a schema a newer node migrated. This is what keeps a rolling fleet upgrade safe.
- Concurrent migration is safe: the DDL is idempotent and the ledger row is primary-keyed, so if two booting
  nodes race, one records the version and the other treats the duplicate as already-applied.

## Boot sequence

`ServerLauncher` runs migrations at boot on the fleet path, before any `Jdbc*` store touches a table, and
`vellum.db.migrate` selects how:

```
vellum.db.migrate = migrate    # default — apply every pending migration (idempotent, safe when nodes race)
vellum.db.migrate = verify     # refuse to boot unless the schema is exactly current (migrated out of band)
vellum.db.migrate = off        # the deployment manages the schema entirely
```

The key exists because this page previously described the boot sequence as a code sample and **nothing in the
shipped server ran it**: the `Jdbc*` stores each issued their own `CREATE TABLE IF NOT EXISTS`, `migrate()` had
no caller anywhere, and the `schema_migrations` ledger was never written.

## One definition, two callers

Every `CREATE TABLE` in the production tree lives in `VellumSchema`. Two things run those statements:
`SchemaMigrator` applies them as ordered, tracked migrations, and each `Jdbc*` store calls
`VellumSchema.ensure(dataSource, "<its table>")` on construction, so building a store against a bare
datasource still works — which the public API allows and a great many tests do. They cannot describe a table
differently, because there is only one description. `ensure` **refuses** a table the schema does not declare,
rather than creating something no migration describes.

Deleting the stores' DDL outright would have been the tidier-sounding change and a breaking one; this is the
same guarantee without the break. Two tests hold it: `SchemaSourceOfTruthTest` fails the build if a
`CREATE TABLE` appears in any production file but `VellumSchema`, and
`WiredProductionControlsTest#aMigratedSchemaNeedsNothingFurtherFromTheStores` migrates an empty database,
boots a node against it, and names any table a store creates that the migrator did not.

### What the split was hiding

Until the definitions were joined, `MIGRATIONS` described **eight fewer tables than the server writes to** —
`acl`, `admin_events`, `audit_log`, `credentials`, `jobs`, `login_throttle`, `presence_updates`,
`project_snapshot_interval` — plus a `projects.content_type` column no migration ever added. On an ordinary
boot that is invisible, because each store creates its own tables and the migrator's incompleteness is never
the thing that has to be right.

It is not invisible on `vellum.db.migrate=verify`, the one configuration this whole mechanism exists for. A
schema built out of band from `MIGRATIONS` alone was missing a third of itself — and `verify()` passed, because
it compares the ledger's version number and never looks at a table. The check that was supposed to catch a
wrong schema could not see the schema. `V5` adds the missing tables and the missing column, and the two tests
above are what make the completeness a property of the build rather than of this paragraph.

## Zero-downtime additive changes

During a rolling upgrade both old and new nodes run against the same store, so migrations must be
**backward-compatible**: only *additive*, nullable changes between adjacent releases.

- **Add a nullable column** (or a new table, or an index) — old nodes ignore it; new nodes populate it. `V2`
  is the worked example: `ALTER TABLE versions ADD COLUMN IF NOT EXISTS seq BIGINT`, the column the
  history/audit projection (PROD-09) will tail by. Nothing writes it yet, so adding it is a no-op for running
  nodes.
- **Two columns that must be read together**, and a null that means *take the slower correct path*. `V14` is
  that worked example: `projects.conformant_version` and `projects.conformant_proof`, the conformance watermark
  (ADR 0019 slice 4). Either alone is a claim nobody can check, so the provider returns the pair or nothing, and
  nothing is what an older node's rows read as — which falls to validating the whole model, which is always
  correct. The thing to copy is the *direction* of the degradation: across a rolling upgrade the only property
  that changes is how often a full validation runs, never its answer.
- **Never** drop or rename a column/table, or narrow a type, in the same release that still-running old nodes
  depend on. A destructive change is a **two-release** dance: release N adds the new shape and dual-writes;
  release N+1 (once no old nodes remain) removes the old shape in a later migration.
- Backfills of a new column run as a separate, resumable job (see PROD-11 admin job orchestration), not inside
  the migration transaction.
- `V6` (`tenant_status`, PROD-10) is the other worked example, and it shows the additive rule is about
  *behaviour* and not only about SQL. The table is new, so an older node simply ignores it and keeps its
  in-heap status map — meaning that during the rollout a suspension is honoured by upgraded nodes and not by
  the rest, which is the pre-existing behaviour rather than a regression the migration introduces. The
  containment guarantee holds once the fleet is upgraded, not partway through it.

- `V20` (`projects.incarnation`) is the same kind. It lets a node notice that a project's id was deleted and shared
  again by another node, and nodes older than it do not look. A project that was there before has no token, which
  counts as different from any token, so nothing is backfilled. Don't use a deleted project's id again until the
  whole fleet is upgraded.

- `V21` (`version_numbers`) keeps how far a project id's version numbers are ahead of the count of its versions, so that
  no number is given twice under one id: not after a project was deleted, and not after retention removed versions. The row stays
  when the project is deleted. Projects deleted before V21 left none, so the first project shared under such an id still starts
  at `v0`. A node older than V21 counts versions instead. It could give a new project the numbers of a deleted one, and it gives
  a project shared under a deleted one's id numbers that are too low. Upgrade the whole fleet before you use a deleted
  project's id again or run retention.

- `V22` (`commit_tokens.created_at`) says when a commit token was recorded, so that it can be forgotten after
  `vellum.commit.token-retention` (30 days). A token from before V22, or from an older node, counts from the first hourly sweep
  that sees it. Set the key to `0s` before the upgrade if workspaces are offline for longer than that.

## Adding a migration

Append to `VellumSchema.MIGRATIONS` with the next version number and idempotent SQL; add a golden expectation
to `SchemaMigratorTest` if it changes the table set. Do not edit or reorder a shipped migration — history is
append-only, exactly like the version store it manages.
