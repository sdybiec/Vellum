package com.humanfactor.emf.repository.server.persistence;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>The Vellum database schema — every table, in one place</b> (production-readiness PROD-02).
 *
 * <p>Two things read this class, and they must never disagree:
 *
 * <ul>
 *   <li>{@link SchemaMigrator} runs {@link #MIGRATIONS} as an ordered, tracked sequence, so a deployment can
 *       migrate ahead of a rollout or out of band;</li>
 *   <li>each {@code Jdbc*} store calls {@link #ensure} for the table it owns, so constructing a store against
 *       a bare datasource still works — which the SDK's public API allows and a great many tests do.</li>
 * </ul>
 *
 * <h2>What was wrong, and why it was invisible</h2>
 * Both entry points existed before this. They just did not share a definition: fourteen stores each carried
 * their own {@code CREATE TABLE IF NOT EXISTS}, and {@link #MIGRATIONS} described <b>eight fewer tables than
 * the server writes to</b> — {@code acl}, {@code admin_events}, {@code audit_log}, {@code credentials},
 * {@code jobs}, {@code login_throttle}, {@code presence_updates}, {@code project_snapshot_interval} — plus a
 * {@code projects.content_type} column no migration ever added.
 *
 * <p>Nothing surfaced it, because on every ordinary boot the stores create their own tables and the migrator's
 * incomplete definition is never the thing that has to be right. The one configuration where it <em>is</em>
 * the thing that has to be right is exactly the one PROD-02 exists for: {@code vellum.db.migrate=verify}, for
 * "deployments that migrate out of band". A schema built only from {@code MIGRATIONS} was missing a third of
 * itself, and {@link SchemaMigrator#verify()} passed anyway — it compares a ledger version number and never
 * looks at a table. So the check that was supposed to catch a wrong schema could not see the schema.
 *
 * <p>The fix is one definition with two callers, not a deletion. Deleting the stores' DDL would break every
 * caller who constructs a store directly, so instead {@link #ensure} runs <em>these</em> statements and the
 * per-store copies are gone. Two guards keep it that way: {@code SchemaSourceOfTruthTest} fails the build if a
 * {@code CREATE TABLE} appears in any production file but this one, and
 * {@code WiredProductionControlsTest#aMigratedSchemaNeedsNothingFurtherFromTheStores} boots a node against a
 * migrator-built schema and fails if any store creates a table the migrator did not — naming it.
 *
 * <h2>Adding a table or column</h2>
 * Add its statements to {@link #TABLE_DDL} (the current shape, CREATE first then additive ALTERs), add a new
 * numbered {@link Migration} that applies them, and list the table in {@link #TABLES}. Never edit an applied
 * migration: {@code V1} below is the historical baseline and its text is fixed, which is why {@code projects}
 * reaches its present shape through {@code V3} and {@code V5} rather than by rewriting {@code V1}.
 */
public final class VellumSchema {

    private VellumSchema() {
    }

    /**
     * The type of {@code versions.data}, which is the ONE column whose storage class has to differ by dialect.
     *
     * <h2>Why a placeholder and not a type</h2>
     *
     * A snapshot blob is the largest single value this schema stores — 215 MB for a 44,400-file music library —
     * and the two backends want opposite spellings for storing one well. <b>PostgreSQL already does the right
     * thing with {@code BYTEA}</b>: it TOASTs a large value out of line, so the row stays small and nothing
     * accumulates. <b>H2 does not:</b> {@code BYTEA} maps to {@code BINARY VARYING}, which H2 keeps inline in the
     * MVStore row, so one 215 MB value is held by the {@code ValueVarbinary}, the {@code DefaultRow}, the
     * transaction map's {@code VersionedValue} and the page cache at once. Measured on this project's own INSERT:
     * <b>a BYTEA column retains ~8–9× one row, where a BLOB column retains almost nothing</b> (48 MB rows,
     * 8 inserts: 418 MB against 54 MB), allocates 5.05× against 1.05×, and leaves a {@code .mv.db} 2.50× the
     * data against 1.01×. That retention is what exhausted a 2.1 GB heap on a Windows first import.
     *
     * <h2>Why this is not D-216 coming back</h2>
     *
     * D-216 handed a stream to this column and D-219 reverted it, because <b>a VARBINARY column given a stream
     * makes H2 spool to LOB storage and then read the whole LOB back</b> to build the inline value — the worst of
     * both, 9.24× allocation and a file 3.97× the data, both reproduced here before this change was written.
     * D-219's fix (an exactly-sized buffer and {@code setBytes}) was right <em>for a VARBINARY column</em> and is
     * still right for PostgreSQL. What neither D-216 nor D-219 tried is changing the column, which is the thing
     * that decides whether a stream spools or is simply stored.
     *
     * <p>{@code SchemaDialectPortabilityTest} forbids a literal {@code BLOB} in this file precisely because
     * PostgreSQL has no such type. That rule stands: this is a placeholder, resolved against a live connection,
     * and the only place a {@code BLOB} is ever named is {@link #snapshotBytes}.
     */
    static final String SNAPSHOT_BYTES = "${snapshot.bytes}";

    private static final String QUOTA_COLS =
            "(subject VARCHAR PRIMARY KEY, committed_commits BIGINT, committed_ops BIGINT, "
                    + "reserved_commits BIGINT, reserved_ops BIGINT)";

    /** Names of the keyed-quota tables (one per scope), all sharing the same shape. */
    private static final List<String> QUOTA_TABLES = List.of(
            "identity_quota", "tenant_quota", "project_quota", "branch_quota",
            "role_quota", "op_type_quota", "metamodel_type_quota");

    /** The tables the V1 baseline created, in its order. Its statements are frozen; see the class javadoc. */
    private static final List<String> V1_TABLES = List.of(
            "projects", "versions", "branches", "commit_latch", "locks", "commit_tokens", "sessions",
            "windowed_quota");

    /** The tables V5 added, having been created only by their stores until then. */
    private static final List<String> V5_TABLES = List.of(
            "acl", "admin_events", "audit_log", "credentials", "jobs", "login_throttle",
            "presence_updates", "project_snapshot_interval");

    /**
     * Every statement that brings one table to its <b>current</b> shape: the {@code CREATE} first, then any
     * additive {@code ALTER}s. All idempotent, so running the list against an already-current table is a no-op
     * and {@link #ensure} is safe to call on every store construction.
     */
    private static final Map<String, List<String>> TABLE_DDL = tableDdl();

    private static Map<String, List<String>> tableDdl() {
        Map<String, List<String>> ddl = new LinkedHashMap<>();
        ddl.put("projects", List.of(
                "CREATE TABLE IF NOT EXISTS projects (id VARCHAR PRIMARY KEY)",
                "ALTER TABLE projects ADD COLUMN IF NOT EXISTS metamodel VARCHAR",   // ADR 0008
                "ALTER TABLE projects ADD COLUMN IF NOT EXISTS content_type VARCHAR",  // ADR 0014
                "ALTER TABLE projects ADD COLUMN IF NOT EXISTS containment VARCHAR",  // published policy, §8.5
                // The other half of that declaration: which containment features FRAGMENT. Additive and
                // nullable, so a project shared before this has no partitioning rather than a wrong one.
                "ALTER TABLE projects ADD COLUMN IF NOT EXISTS fragmenting VARCHAR",
                // The conformance watermark (ADR 0019 slice 4): the version proven conformant, and an opaque
                // token saying what proved it. Two columns rather than one so neither half can be read without
                // the other; both null means "no watermark", which falls to full validation.
                "ALTER TABLE projects ADD COLUMN IF NOT EXISTS conformant_version VARCHAR",
                "ALTER TABLE projects ADD COLUMN IF NOT EXISTS conformant_proof VARCHAR",
                // V20: tells this project from any other that has had, or will have, its id.
                "ALTER TABLE projects ADD COLUMN IF NOT EXISTS incarnation VARCHAR"));
        // The header columns (D-207) are a denormalised copy of six fields that are also inside `data`, and
        // `data` stays authoritative. They exist because the commit path needs three of them and the blob can
        // be hundreds of megabytes: reading it to learn a branch name is what exhausted a heap twice. A row
        // written before the columns existed has them null, which JdbcPersistenceProvider.headerOf treats as
        // "ask the blob" rather than as "no branch" — so there is no migration window in which an old row reads
        // wrong. The first fallback fills the row's columns from its decode (Sonoteca D-1034), which is the
        // backfill, done by the provider because only its codec can decode an encrypted blob.
        // HeaderColumnsAgreeWithTheBlobTest is what keeps the copy honest.
        ddl.put("versions", List.of(
                "CREATE TABLE IF NOT EXISTS versions (project VARCHAR, id VARCHAR, data " + SNAPSHOT_BYTES
                        + ", PRIMARY KEY (project, id))",
                "ALTER TABLE versions ADD COLUMN IF NOT EXISTS seq BIGINT",
                "ALTER TABLE versions ADD COLUMN IF NOT EXISTS branch VARCHAR",
                "ALTER TABLE versions ADD COLUMN IF NOT EXISTS prev VARCHAR",
                "ALTER TABLE versions ADD COLUMN IF NOT EXISTS merged_from VARCHAR",
                "ALTER TABLE versions ADD COLUMN IF NOT EXISTS history_chain VARCHAR",
                // V11, ADR 0017 phase 8. Unlike the five above, `false` is a real value here, so NULL is the
                // "written before this column" sentinel and `branch` cannot stand in for it — a row written
                // between D-207 and phase 8 has a branch and no has_snapshot.
                "ALTER TABLE versions ADD COLUMN IF NOT EXISTS has_snapshot BOOLEAN",
                // V16, Sonoteca D-1027: the snapshot's digest, which the blob writes after the whole project.
                // NULL is "ask the blob", as above; has_snapshot = false is what says a version has none.
                "ALTER TABLE versions ADD COLUMN IF NOT EXISTS state_digest VARCHAR",
                // V17: the metamodel id the version was stored under. Unlike the columns above it is not a copy
                // of anything in the blob, so NULL cannot mean "ask the blob": it means unknown.
                "ALTER TABLE versions ADD COLUMN IF NOT EXISTS metamodel VARCHAR",
                // V18: the authenticated principal that committed the version. Not in the blob either (the blob's
                // log message carries the author the CLIENT wrote), so NULL means unknown.
                "ALTER TABLE versions ADD COLUMN IF NOT EXISTS committed_by VARCHAR"));
        ddl.put("branches", List.of(
                "CREATE TABLE IF NOT EXISTS branches (project VARCHAR, name VARCHAR, head VARCHAR, "
                        + "PRIMARY KEY (project, name))"));
        ddl.put("commit_latch", List.of(
                "CREATE TABLE IF NOT EXISTS commit_latch (project VARCHAR PRIMARY KEY)"));
        ddl.put("locks", List.of(
                "CREATE TABLE IF NOT EXISTS locks (project VARCHAR PRIMARY KEY, owner VARCHAR, "
                        + "expires_at BIGINT, token_id BIGINT)"));
        ddl.put("commit_tokens", List.of(
                "CREATE TABLE IF NOT EXISTS commit_tokens (project VARCHAR, token VARCHAR, "
                        + "version_data BYTEA, PRIMARY KEY (project, token))",
                // V10. version_data stays declared because V1 created it and an applied migration is
                // never edited; nothing writes it any more. The id is what idempotency needs, and the
                // blob was a whole serialized project per token.
                "ALTER TABLE commit_tokens ADD COLUMN IF NOT EXISTS version_id VARCHAR",
                "ALTER TABLE commit_tokens ADD COLUMN IF NOT EXISTS created_at BIGINT"));
        ddl.put("sessions", List.of(
                "CREATE TABLE IF NOT EXISTS sessions (id VARCHAR PRIMARY KEY, username VARCHAR, "
                        + "issued_at BIGINT, expires_at BIGINT)"));
        ddl.put("windowed_quota", List.of(
                "CREATE TABLE IF NOT EXISTS windowed_quota (subject VARCHAR PRIMARY KEY, window_start BIGINT, "
                        + "committed_commits BIGINT, committed_ops BIGINT, reserved_commits BIGINT, "
                        + "reserved_ops BIGINT)"));
        for (String table : QUOTA_TABLES) {
            ddl.put(table, List.of("CREATE TABLE IF NOT EXISTS " + table + " " + QUOTA_COLS));
        }
        ddl.put("tenant_key_salts", List.of(
                "CREATE TABLE IF NOT EXISTS tenant_key_salts ("
                        + "tenant VARCHAR PRIMARY KEY, salt BYTEA, shredded_at BIGINT)"));
        // Option B(ii)'s server-wide metamodel catalog, in two tables for the reason the in-memory provider uses
        // two maps: the bytes are content-addressed and immutable, the nsURI -> hash pointer is not. Splitting
        // them is what lets a republish of identical bytes dedupe, and what makes "which metamodel does this
        // namespace mean" a single row that can be reasoned about on its own.
        ddl.put("catalog_blobs", List.of(
                "CREATE TABLE IF NOT EXISTS catalog_blobs (hash VARCHAR PRIMARY KEY, ecore BYTEA)"));
        ddl.put("catalog_ns_uris", List.of(
                "CREATE TABLE IF NOT EXISTS catalog_ns_uris (ns_uri VARCHAR PRIMARY KEY, hash VARCHAR)"));
        ddl.put("tenant_status", List.of(
                "CREATE TABLE IF NOT EXISTS tenant_status ("
                        + "tenant VARCHAR PRIMARY KEY, status VARCHAR, updated_at BIGINT)"));
        ddl.put("project_maintenance", List.of(
                "CREATE TABLE IF NOT EXISTS project_maintenance ("
                        + "project VARCHAR PRIMARY KEY, reason VARCHAR, entered_by VARCHAR, entered_at BIGINT)"));
        // How far an id's version numbers are ahead of the count of its versions. The row outlives the project: that is
        // what it is for. No row means not ahead.
        ddl.put("version_numbers", List.of(
                "CREATE TABLE IF NOT EXISTS version_numbers (project VARCHAR PRIMARY KEY, ahead INTEGER)"));
        // A tag is (project, name) → version, and the name is unique within the project because re-tagging a
        // name MOVES it. That uniqueness is the primary key rather than something the store enforces in Java,
        // so two nodes racing to tag the same name cannot both succeed.
        ddl.put("tags", List.of(
                "CREATE TABLE IF NOT EXISTS tags (project VARCHAR, name VARCHAR, version VARCHAR, "
                        + "PRIMARY KEY (project, name))"));
        // Escrowed data keys: one row per (tenant, generation), holding the key WRAPPED under the escrow key.
        // The column is ciphertext and useless without the recovery key, which is why this table can live in the
        // ordinary operational database rather than needing the separate lower-trust store the seam permits.
        // Unlike tenant_key_salts there is NO tombstone column: a shred deletes the rows outright, because the
        // point of destroying an escrow copy is that no recovery path remains, and a tombstone is a record that
        // there was one — the salt keeps its row for the opposite reason, to refuse re-issuing a fresh salt.
        ddl.put("escrow_vault", List.of(
                "CREATE TABLE IF NOT EXISTS escrow_vault ("
                        + "tenant VARCHAR, generation INT, wrapped_key BYTEA, PRIMARY KEY (tenant, generation))"));
        ddl.put("acl", List.of(
                "CREATE TABLE IF NOT EXISTS acl (project_id VARCHAR, username VARCHAR, role VARCHAR, "
                        + "PRIMARY KEY (project_id, username))"));
        ddl.put("admin_events", List.of(
                "CREATE TABLE IF NOT EXISTS admin_events (seq BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                        + "kind VARCHAR, action VARCHAR, target VARCHAR, created_at BIGINT)"));
        ddl.put("audit_log", List.of(
                "CREATE TABLE IF NOT EXISTS audit_log (seq BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                        + "actor VARCHAR, ts BIGINT, action VARCHAR, target VARCHAR, detail VARCHAR, "
                        + "trace_id VARCHAR)",
                // For a trail created before the trace_id column existed; a no-op on a fresh table.
                "ALTER TABLE audit_log ADD COLUMN IF NOT EXISTS trace_id VARCHAR"));
        ddl.put("credentials", List.of(
                "CREATE TABLE IF NOT EXISTS credentials (username VARCHAR PRIMARY KEY, verifier VARCHAR, "
                        + "enabled BOOLEAN)"));
        ddl.put("jobs", List.of(
                "CREATE TABLE IF NOT EXISTS jobs (id VARCHAR PRIMARY KEY, type VARCHAR, target VARCHAR, "
                        + "status VARCHAR, total INT, completed INT, cancel_requested BOOLEAN, detail VARCHAR, "
                        + "owner VARCHAR, lease_expiry BIGINT)"));
        ddl.put("login_throttle", List.of(
                "CREATE TABLE IF NOT EXISTS login_throttle (subject VARCHAR PRIMARY KEY, failures INT, "
                        + "locked_until BIGINT)"));
        ddl.put("presence_updates", List.of(
                "CREATE TABLE IF NOT EXISTS presence_updates (seq BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                        + "origin VARCHAR, project VARCHAR, kind VARCHAR, username VARCHAR, "
                        + "structure_node VARCHAR, since_millis BIGINT, created_at BIGINT)"));
        ddl.put("project_snapshot_interval", List.of(
                "CREATE TABLE IF NOT EXISTS project_snapshot_interval "
                        + "(project VARCHAR PRIMARY KEY, interval_n INT)"));
        return Map.copyOf(ddl);
    }

    /** Every table a fully-migrated schema contains. */
    public static final List<String> TABLES = List.copyOf(TABLE_DDL.keySet());

    public static final List<Migration> MIGRATIONS = List.of(
            baselineV1(),
            // V2: the additive column the history/audit projection (PROD-09) tails by; nullable, so this is a
            // zero-downtime add — old nodes ignore it, new nodes can populate and index it.
            Migration.sql(2, "add nullable versions.seq for the history projection",
                    "ALTER TABLE versions ADD COLUMN IF NOT EXISTS seq BIGINT"),
            Migration.sql(3, "add nullable projects.metamodel for the per-project metamodel id (ADR 0008)",
                    "ALTER TABLE projects ADD COLUMN IF NOT EXISTS metamodel VARCHAR"),
            // V4: the per-tenant key salt a data key is derived from (PROD-10). Additive, so a rolling upgrade
            // is unaffected: an older node ignores the table, a newer one uses it only when encryption at rest
            // is enabled. `shredded_at` non-null is the crypto-shred tombstone -- the row survives the shred on
            // purpose, so a destroyed tenant can never be handed a fresh salt and quietly become readable again.
            Migration.sql(4, "add tenant_key_salts for derived, shreddable tenant data keys",
                    TABLE_DDL.get("tenant_key_salts").toArray(new String[0])),
            // V5: the eight tables the migrator never described, and the projects.content_type column no
            // migration ever added (ADR 0014). Until now these existed only because each store created its own
            // on construction, so a schema built by migration alone -- the vellum.db.migrate=verify path -- was
            // missing them. Every statement is idempotent, so this applies cleanly to a database that already
            // has them from a store, which is every existing deployment.
            Migration.sql(5, "add the store-created tables the migrator never described",
                    v5Statements()),
            // V6: the tenant lifecycle's ACTIVE/SUSPENDED status (PROD-10), which until now was a
            // `ConcurrentHashMap` field on the lifecycle -- so a suspension lapsed on restart and was invisible
            // to every other node in a fleet. The crypto-shred was always durable, because the salt tombstone in
            // V4 is; this is the quiet half of the same lifecycle catching up. Additive, so a rolling upgrade is
            // unaffected: an older node keeps its in-heap map, a newer one reads and writes the table.
            Migration.sql(6, "add tenant_status so a suspension is durable and fleet-wide",
                    TABLE_DDL.get("tenant_status").toArray(new String[0])),
            // V7: the metamodel catalog (Option B(ii)). It had no tables because JdbcPersistenceProvider never
            // implemented it -- the four catalog methods are `default`s on PersistenceProvider that return
            // empty, so a durable node accepted a publish, answered "" instead of a hash, and served nothing
            // back. Silent on the deployment shape that matters, and every catalog test ran on the in-memory
            // provider, which is the one substrate where it worked. Additive: an older node ignores the tables.
            Migration.sql(7, "add the metamodel catalog tables the durable provider never had",
                    catalogStatements()),
            // V8: tags. Same story as V6 one more time — a `ConcurrentHashMap` on RepositoryService, so a tag
            // an author created through `vellum tag` or the HTTP route lived until that node bounced and was
            // never visible to any other node. Two javadocs said a deployment "swaps in a durable
            // implementation", and none existed to swap in; there was no table here for one to write to, and
            // StoreBackup could not carry tags because they are not in PersistenceProvider at all. Additive, so
            // a rolling upgrade is unaffected: an older node keeps its in-heap map, a newer one uses the table.
            Migration.sql(8, "add tags so a named version survives a restart and is fleet-wide",
                    TABLE_DDL.get("tags").toArray(new String[0])),
            // V9: the escrow vault. Unlike V6/V8 this is not a store the shipped launcher was quietly running
            // in heap — the shipped node runs DerivedTenantKeyring, which has no wrapped copy to escrow, so
            // ServerLauncher passes a null vault deliberately and that stays true. The table is for the
            // deployment the escrow API exists for: a random per-tenant keyring armed with a depositor, where
            // InMemoryEscrowVault was the only vault and the recovery copies died with the process while the
            // seam's javadoc offered a durable one. Additive and unused by a default node.
            Migration.sql(9, "add escrow_vault so an escrowed key survives the process that wrapped it",
                    TABLE_DDL.get("escrow_vault").toArray(new String[0])),
            // V10: commit_tokens.version_id, the column that replaced a serialized Version per token.
            // Additive and nullable on purpose, so a rolling upgrade is safe in both directions: an
            // older node keeps writing version_data and ignores this, a newer one writes only this.
            // The one behaviour that changes across the boundary is that a newer node reading a row an
            // older node wrote finds version_id null and reports "no token" -- so a retry of a commit
            // made just before the upgrade commits twice instead of being deduplicated. Named rather
            // than papered over: deserializing a blob this version no longer writes, to save one
            // duplicate commit in a window measured in seconds, is the worse trade.
            Migration.sql(10, "add commit_tokens.version_id so a token stores an id, not a project",
                    "ALTER TABLE commit_tokens ADD COLUMN IF NOT EXISTS version_id VARCHAR"),
            // V11: versions.has_snapshot, so that finding the nearest snapshot does not decode the project it
            // is looking for (ADR 0017 phase 8). Additive and nullable, and the null means "ask the blob", so
            // a rolling upgrade is safe in both directions and there is no backfill: an older node ignores the
            // column, a newer one writes it on every insert and falls back to decoding for a row that has it
            // null. The one thing that changes across the boundary is speed, never the answer -- which is why
            // the fallback is a decode rather than a false.
            Migration.sql(11, "add versions.has_snapshot so the resolve's walk need not decode to ask",
                    "ALTER TABLE versions ADD COLUMN IF NOT EXISTS has_snapshot BOOLEAN"),
            // V12: the four header columns D-207 added to TABLE_DDL and never gave a migration. This is the
            // defect this class's javadoc is about, one level down from the one it describes: there the
            // migrator was missing eight *tables*, here it was missing four *columns* of a table it does
            // create. Nothing caught it, because both guards compare tables -- and it surfaced only when a
            // falsification mutant for V11 stayed green and the column-level comparison written to catch that
            // named these four as well.
            //
            // What it would have cost: on the vellum.db.migrate=verify path, `versions` has `data` and `seq`
            // and nothing else, so `insertVersion`'s INSERT names columns that are not there and no commit
            // succeeds at all. Loud, immediate, and only on the deployment shape PROD-02 exists for -- which
            // is precisely why no test saw it.
            //
            // Additive and idempotent, so this is a no-op against every database that already got these from
            // a store, which is every database any build has ever written.
            Migration.sql(12, "add the versions header columns D-207 never migrated",
                    "ALTER TABLE versions ADD COLUMN IF NOT EXISTS branch VARCHAR",
                    "ALTER TABLE versions ADD COLUMN IF NOT EXISTS prev VARCHAR",
                    "ALTER TABLE versions ADD COLUMN IF NOT EXISTS merged_from VARCHAR",
                    "ALTER TABLE versions ADD COLUMN IF NOT EXISTS history_chain VARCHAR"),
            // V13: versions.data stops being an inline value on H2. See VellumSchema.SNAPSHOT_BYTES for what
            // this costs today and why the fix is the column rather than the binding.
            //
            // The ONE migration in this list that is deliberately dialect-conditional, which is why it is not a
            // Migration.sql: PostgreSQL already TOASTs a large BYTEA out of line and has no BLOB type at all, so
            // there is nothing to change there and naming the type would break it. H2 is altered in place.
            //
            // Safe in both directions, measured rather than assumed: the ALTER converts existing rows (an 8 MB
            // row written as BYTEA reads back byte-identical afterwards), it is idempotent, and a row written as
            // a stream into the altered column still reads through the unchanged `rs.getBytes` path -- so an
            // older node reading a database a newer node wrote gets the same bytes it always did. Nothing is
            // rewritten and no backfill runs: the type changes, the stored values do not.
            new Migration() {
                @Override
                public int version() {
                    return 13;
                }

                @Override
                public String description() {
                    return "store versions.data out of row on H2, so a large snapshot is not held inline";
                }

                @Override
                public void apply(Connection connection) throws SQLException {
                    if (!"BLOB".equals(snapshotBytes(connection))) {
                        return; // PostgreSQL: BYTEA is already out of line, and there is no BLOB to move to
                    }
                    try (Statement s = connection.createStatement()) {
                        s.execute("ALTER TABLE versions ALTER COLUMN data " + snapshotBytes(connection));
                    }
                }
            },
            // V14: the conformance watermark (ADR 0019 slice 4). Until now the "this version is proven
            // conformant" marker was a ConcurrentHashMap on RepositoryService, so every project's FIRST commit
            // after every bounce validated the whole model, and on a second node most commits did -- the
            // incremental path ADR 0013 built was the lucky case rather than the common one.
            //
            // Two columns, because the version alone would be a claim nobody can check. The proof names what
            // established it (the metamodel id, a hash of the stored artifact, and the validator's provenance),
            // and the server takes the incremental path only when the proof it would compute now matches the
            // one stored. A changed artifact therefore invalidates the marker by itself, which matters because
            // uploadMetamodel replaces a project's .ecore WITHOUT changing its id.
            //
            // Additive and nullable, so a rolling upgrade is safe in both directions and there is no backfill:
            // an older node ignores both columns, a newer one writes them after a clean validation, and a null
            // reads as "no watermark" -- which falls to full validation, which is always correct. The only
            // thing that changes across the boundary is how often a full validation runs, never its answer.
            Migration.sql(14, "add the projects conformance watermark so a proven base survives a restart",
                    "ALTER TABLE projects ADD COLUMN IF NOT EXISTS conformant_version VARCHAR",
                    "ALTER TABLE projects ADD COLUMN IF NOT EXISTS conformant_proof VARCHAR"),
            // V15: the fragmenting half of a project's published containment declaration, which is what lets a
            // snapshot be partitioned where it is stored (FORMAT_5; docs/design/addressable-partition-membership.md).
            //
            // `containment` has been here since the soft-conflict policy needed it, published by the client
            // because the server cannot ask a metamodel which references are containment. Partitioning needs one
            // more fact from the same place and on the same terms -- which of those features CUT -- and a policy
            // can be built from the pair without the server knowing what a metamodel is.
            //
            // Additive and nullable, so a rolling upgrade is safe both ways and nothing is backfilled: a project
            // that has not published one stores a snapshot with no partitioning, which is the correct state for
            // it rather than a degraded one. Back-filling would be worse than leaving it null, because a
            // declaration published later is not what an existing snapshot was partitioned under.
            Migration.sql(15, "add projects.fragmenting, the half of the containment declaration that cuts",
                    "ALTER TABLE projects ADD COLUMN IF NOT EXISTS fragmenting VARCHAR"),
            // V16: versions.state_digest, so a lineage or an update can ask for a snapshot's digest without
            // decoding the project it is the digest of (Sonoteca D-1027). Additive and nullable with V11's
            // reading of null, "ask the blob", so no window in which an old row answers wrong: an older node
            // ignores the column, and a newer one writes it on every insert. An old row's column is filled by
            // the first question that falls back to its blob (Sonoteca D-1034); before that, nothing filled it.
            Migration.sql(16, "add versions.state_digest so the digest is read without decoding the snapshot",
                    "ALTER TABLE versions ADD COLUMN IF NOT EXISTS state_digest VARCHAR"),
            // V17: versions.metamodel, the metamodel id each version was stored under, so a history row can say
            // which metamodel a version from before a migration needs. Additive and nullable: an older node
            // ignores the column and writes rows without it, which read as unknown, and nothing is backfilled
            // here, because the server cannot tell from a row which metamodel it was written under. The one
            // backfill there is happens at a migration, which knows the metamodel it is migrating from.
            Migration.sql(17, "add versions.metamodel, the metamodel id each version was stored under",
                    "ALTER TABLE versions ADD COLUMN IF NOT EXISTS metamodel VARCHAR"),
            // V18: versions.committed_by, the username of the authenticated session that committed the version,
            // so a history can say who committed whatever author the client wrote into the log message. Additive
            // and nullable: an older node ignores the column and its rows read as unknown, and nothing is
            // backfilled, because nothing the server kept says which session wrote an old row.
            Migration.sql(18, "add versions.committed_by, the authenticated principal that committed each version",
                    "ALTER TABLE versions ADD COLUMN IF NOT EXISTS committed_by VARCHAR"),
            // V19: which projects are closed for maintenance. A row, so that every node refuses changes to a project
            // one of them closed, and a restart in the middle of an upgrade does not open it. A node older than this
            // does not look: finish rolling a fleet forward before relying on it.
            Migration.sql(19, "add project_maintenance, the projects closed to changes",
                    TABLE_DDL.get("project_maintenance").toArray(new String[0])),
            // V20: projects.incarnation, a random token written when a project is created, so that a node notices when an id
            // it remembers has been deleted and shared again by another node. Additive and nullable, and nothing is
            // backfilled: a project without one differs from any that comes after it, which has one. A node older than
            // this neither writes it nor looks: finish rolling a fleet forward before an id is used again.
            Migration.sql(20, "add projects.incarnation, which tells a project from a later one of the same id",
                    "ALTER TABLE projects ADD COLUMN IF NOT EXISTS incarnation VARCHAR"),
            // V21: which version numbers an id has used up, so that a project shared under a deleted one's id does not
            // start at v0 again and a client with the deleted one open is refused. A project deleted before this left no
            // record. A node older than this counts versions instead and would give a number out twice: finish rolling a
            // fleet forward before an id is used again.
            Migration.sql(21, "add version_numbers, so that no version number is given twice under one project id",
                    TABLE_DDL.get("version_numbers").toArray(new String[0])),
            // V22: when a commit token was recorded, so that old ones can go. Nullable and not backfilled here: the first
            // sweep dates what has no time, which also covers what an older node writes later.
            Migration.sql(22, "add commit_tokens.created_at, so that old tokens can be forgotten",
                    "ALTER TABLE commit_tokens ADD COLUMN IF NOT EXISTS created_at BIGINT"));

    private static Migration baselineV1() {
        List<String> stmts = new ArrayList<>();
        for (String table : V1_TABLES) {
            stmts.add(TABLE_DDL.get(table).get(0)); // the CREATE only; later columns arrive by later versions
        }
        for (String table : QUOTA_TABLES) {
            stmts.add(TABLE_DDL.get(table).get(0));
        }
        return Migration.sql(1, "baseline schema", stmts.toArray(new String[0]));
    }

    private static String[] catalogStatements() {
        List<String> stmts = new ArrayList<>();
        stmts.addAll(TABLE_DDL.get("catalog_blobs"));
        stmts.addAll(TABLE_DDL.get("catalog_ns_uris"));
        return stmts.toArray(new String[0]);
    }

    private static String[] v5Statements() {
        List<String> stmts = new ArrayList<>();
        for (String table : V5_TABLES) {
            stmts.addAll(TABLE_DDL.get(table));
        }
        stmts.add("ALTER TABLE projects ADD COLUMN IF NOT EXISTS content_type VARCHAR");
        stmts.add("ALTER TABLE projects ADD COLUMN IF NOT EXISTS containment VARCHAR");
        // NOT the conformance watermark columns: those are V14's, and a historical migration's statements are
        // fixed. V5 is what it was when it was written.
        return stmts.toArray(new String[0]);
    }

    /**
     * Creates {@code tables} if they are absent, bringing each to its current shape — the entry point a
     * {@code Jdbc*} store calls for the table it owns, so a store constructed against a bare datasource works
     * without a migration having been run. Idempotent, and it issues the <em>same</em> statements
     * {@link #MIGRATIONS} does, which is the whole point: a store and the migrator cannot describe a table
     * differently because there is only one description.
     *
     * @throws IllegalArgumentException for a table this schema does not define — a store naming a table the
     *         migrator has never heard of is the defect this class exists to prevent, so it fails loudly
     *         rather than falling back to creating something undocumented.
     */
    /**
     * {@code BLOB} on H2, {@code BYTEA} everywhere else. See {@link #SNAPSHOT_BYTES} for the measurements.
     *
     * <p>Keyed on the product name rather than on a configured dialect because this class has no dialect concept
     * and inventing one for a single column would be the larger change. Anything not H2 gets {@code BYTEA}, which
     * is the portable spelling and the one PostgreSQL stores well — so an unrecognised backend keeps today's
     * behaviour rather than being handed a type it may not have.
     */
    static String snapshotBytes(Connection connection) throws SQLException {
        String product = connection.getMetaData().getDatabaseProductName();
        return product != null && product.toUpperCase(java.util.Locale.ROOT).contains("H2") ? "BLOB" : "BYTEA";
    }

    /** One statement with {@link #SNAPSHOT_BYTES} resolved; returns it unchanged when there is nothing to resolve. */
    static String resolve(String sql, Connection connection) throws SQLException {
        return sql.contains(SNAPSHOT_BYTES) ? sql.replace(SNAPSHOT_BYTES, snapshotBytes(connection)) : sql;
    }

    public static void ensure(DataSource dataSource, String... tables) {
        List<String> statements = new ArrayList<>();
        for (String table : tables) {
            List<String> ddl = TABLE_DDL.get(table);
            if (ddl == null) {
                throw new IllegalArgumentException("no schema definition for table '" + table
                        + "'; add it to VellumSchema.TABLE_DDL and a numbered migration");
            }
            statements.addAll(ddl);
        }
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            for (String sql : statements) {
                s.execute(resolve(sql, c));
            }
        } catch (SQLException e) {
            throw new SchemaMigrationException("creating " + String.join(", ", tables) + " failed", e);
        }
    }
}
