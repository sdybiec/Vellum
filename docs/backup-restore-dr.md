# Backup, restore & disaster recovery

Vellum's durable state is an **append-only** set of versions plus per-branch head pointers, which makes
backup and recovery unusually simple: there is nothing to reconcile, only a log to copy and a chain to
verify (production-readiness PROD-05). This note is the operator runbook — what to back up, how to restore,
and the drilled key-DR path — with the RPO/RTO targets.

## What is backed up

| Layer | Tool | Captured? |
|---|---|---|
| Durable history — versions + branch heads + per-project metamodel id + per-version metamodel and committer | [`server/persistence/StoreBackup`](../repository-server/src/main/java/com/humanfactor/emf/repository/server/persistence/StoreBackup.java) | **yes** — the data |
| Project ACL grants — `(project, user) → role` | the same archive, when the backup tool is given the ACL store (`StoreBackup.withAclStore`; the shipped server does) | **yes** — see [Access control](#access-control-in-the-archive) |
| User accounts and password verifiers (local auth, ADR 0003) | — | **no, by decision** — see [Access control](#access-control-in-the-archive) |
| Tenant keys — shipped keyring | `vellum.keyring.master` (out of band) + salts, carried in the archive | **yes** — see [Key DR for the shipped keyring](#key-dr-for-the-shipped-keyring) |
| Tenant keys — escrow-armed keyring | key **escrow** ([`crypto/EscrowVault`](../repository-core/src/main/java/com/humanfactor/emf/repository/crypto/EscrowVault.java)) | **yes** — see [Key DR](#key-disaster-recovery) |
| Coordination tables — locks, commit tokens, cumulative quota counters | — | **no** (rebuilt / reset on restore) |

The coordination tables are **operational state**, not history: a restored node rebuilds them or starts
fresh. The tradeoff to accept and document:

- **idempotency-token dedup resets** — a client retry that spans the disaster could, in the worst case,
  re-apply a commit. In practice the optimistic base check catches it (the retried base is now stale).
- **cumulative quota usage resets** — post-restore usage counts from zero until the next window.

## The archive respects encryption at rest

`StoreBackup` serializes every version through the **same `VersionCodec` the store uses**. With an
[`EncryptingVersionCodec`](../repository-server/src/main/java/com/humanfactor/emf/repository/server/codec/EncryptingVersionCodec.java)
the archive is **ciphertext**, sealed under the tenant keys — exactly like the live store. Two consequences:

1. A backup file is not a plaintext leak; losing a backup tape does not expose model content. **That was
   false in the shipped server until recently** — `ServerLauncher` handed the operator's backup tool a plain
   codec, so `backupStore` on an encrypted node re-encoded the already-decrypted versions and wrote a full
   plaintext export. The class was right; the argument at the composition root was wrong.
2. **Restoring needs the tenant keys.** Data and keys are recovered *together* — which is the point of the
   drill below, and the same property that makes crypto-shred tenant deletion irreversible (destroy the
   keys and even the backups are inert).

## Backup

```java
StoreBackup backup = new StoreBackup(storeCodec);   // the SAME codec the store uses
try (OutputStream out = Files.newOutputStream(archivePath)) {
    backup.backup(store, out);                       // one portable archive of every project
}
```

The store is append-only, so a single pass is a consistent snapshot absent concurrent commits. Take the
backup on a **drained** node ([health-and-drain.md](health-and-drain.md)) for a clean cut, or accept that a
project committed mid-pass reflects its state when it was read.

**RPO (recovery point objective).** Set by backup cadence. Because the log is append-only, incremental
shipping is natural (append versions since the last archived sequence); with continuous archiving the RPO
approaches the last durably-committed version. A nightly full archive gives a 24h RPO; hourly, 1h.

## Restore

```java
// The STORE's codec, and the store's salts. A plain codec here re-encodes versions the provider already
// decrypted on read, so the archive comes out as PLAINTEXT -- which is what the launcher did until recently.
StoreBackup backup = new StoreBackup(storeCodec).withKeySalts(keySalts);
try (InputStream in = Files.newInputStream(archivePath)) {
    backup.restore(in, freshStore);                  // rebuild every project into an empty provider
}
```

Restore rebuilds each project (create at the root, append the rest **in sequence order** so every parent
link resolves) and restores every branch head. Forward `next()` child links are rebuilt from the
authoritative `previous()` pointers.

**RTO (recovery time objective).** Dominated by archive read + decode; linear in total versions, no replay
of external systems. For a fleet, restore is single-writer per store, then bring nodes up against it.

**Runbook**

1. Provision a fresh store (run schema migrations — [schema-migrations.md](schema-migrations.md)).
2. Bring the **master secret** (`vellum.keyring.master`) to the recovery node. On the shipped keyring the
   salts travel inside the archive, so this is the only key input you supply — see
   [Key DR for the shipped keyring](#key-dr-for-the-shipped-keyring). On an escrow-armed keyring, recover the
   keyring from escrow *before* restore or the decode fails ([Key DR](#key-disaster-recovery)).
3. `StoreBackup.restore` the latest archive into the fresh store.
4. `StoreBackup.verify` the archive (or `IntegrityVerifier.verify` the restored store) — see
   [Verify](#integrity-verification).
5. **Check the ACLs came back.** An archive from a node whose backup carried its ACL restores every archived
   project's grants with the history, and the restore result says how many. An archive from before archives
   carried grants — or from a node with no ACL store — restores with the target's ACLs left exactly as they
   were, and the restore result says that instead: then re-establish the grants by hand, and until you do the
   restored data is readable by nobody. Either way the user accounts are not in the archive; see
   [Access control](#access-control-in-the-archive).
6. Point a drained node at the store, run readiness probes, then admit traffic.

## Key disaster recovery

> **Read this first: there are two keyrings, and the drilled one is not the one the server runs.**
> `ServerLauncher` builds a
> [`DerivedTenantKeyring`](../repository-server/src/main/java/com/humanfactor/emf/repository/server/crypto/DerivedTenantKeyring.java)
> whenever `vellum.keyring.master` is set. It has **no escrow**, because there is no wrapped key copy to
> escrow — a derived key is reconstructed, not stored. Its recovery inputs are the **master secret** (yours, held
> outside the database) and the **per-tenant salt** in `tenant_key_salts`. The escrow section below applies to a
> deployment that supplies its own `InMemoryTenantKeyring` or a KMS-backed keyring; for the shipped server, use
> [Key DR for the shipped keyring](#key-dr-for-the-shipped-keyring).

### Key DR for the shipped keyring

Two inputs, and you must protect them differently:

| Input | Where it lives | How to protect it |
|---|---|---|
| `vellum.keyring.master` | Your secrets manager — never in the database, never in an archive | Whatever you use for a root secret: escrow it, split it, back it up out of band. **Lose it and every encrypted tenant is unrecoverable.** |
| Per-tenant salt | `tenant_key_salts`, in the shared database | Carried inside the `StoreBackup` archive (format 3). Nothing extra to do. |

A `StoreBackup` archive holds ciphertext **plus the salts**, so recovery is: stand up a node on an empty
database with the same `vellum.keyring.master`, restore the archive; the grants come back with it. Drilled end to end by
[`ShippedKeyringDisasterRecoveryTest`](../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/launch/ShippedKeyringDisasterRecoveryTest.java).

> **The archive is inert without the master secret** — a salt derives nothing on its own — so carrying the salts
> does not make the archive self-opening. It does mean **a crypto-shred does not reach archives taken before
> it**: that archive still holds the tenant's salt, so a master-secret holder can still restore and read it.
> **Expiring old DR archives after a tenant deletion is your obligation, not the archive format's.** The
> alternative — omitting the salts — is what shipped before, and it made every encrypted archive unrestorable by
> anyone, including you. The PROD-09 *retention* archive is the opposite by design: it carries no key material
> and stays shreddable.

> **A crypto-shredded tenant's projects are omitted from new archives**, and the omission is named in the
> `store-backup` audit record. Their bytes are under a key nobody can derive. Before this, one deleted tenant
> made `backupStore` throw and ended backups for the whole store, permanently.

> **ACLs are in the archive; user accounts are not.** See [Access control](#access-control-in-the-archive).

## Access control in the archive

A shipped node's backup carries each archived project's ACL grants — `username → role` — in a trailer section
after the history, and `verify` checks them: every grant names a project the archive holds, a non-blank user,
and a role this build knows. `restore` writes them into the recovery node's ACL store; a grant replaces the
target's grant for the same project and user and leaves the target's other grants alone. The restore result
(`RestoreReport`, the JSON `aclCarried` / `aclGrantsRestored` / `notes`, the `restore` console command's output)
says how many came back.

**Older archives still verify and restore.** An archive written before archives carried grants — every 1.2.x
archive, and any archive from a node whose backup tool has no ACL store — has no ACL section. It verifies, with
a note saying it carries none, and restores with the target's ACLs left exactly as they were, which the restore
result states. Re-grant by hand in that case; until you do, the recovered data is readable by nobody.

**Going the other way**, a 1.2.x node restores a newer archive and stops reading at the end of the last project,
so it restores the history and drops the grants (and the per-version metamodel and committer records), which is
what it did for every archive. A grant on a project id the store holds no history for is not archived: the ACL
store has no "every project" query, and an archive restores projects.

**User accounts and password verifiers are not archived, by decision.** A grant names a username, not an
account. Local accounts (ADR 0003) live in the credential store, a separate secret with its own recovery path —
your identity provider, or that table's database-level backup, which ADR 0003 already counts as carrying
verifiers. Putting them into an archive that operators routinely copy off the box would spread that sensitive
surface to every backup tape. A restored grant for a user the recovery node cannot authenticate is inert until
the account exists, exactly like a grant made before the account.

### Key DR with an escrow-armed keyring

Losing the operational keyring must **not** mean losing the data. An escrow-armed
[`TenantKeyring`](../repository-core/src/main/java/com/humanfactor/emf/repository/crypto/TenantKeyring.java) is armed with
**escrow**: every data key it mints is wrapped under the escrow *public* key and parked in an
[`EscrowVault`](../repository-core/src/main/java/com/humanfactor/emf/repository/crypto/EscrowVault.java). The vault never
holds a usable key — only ciphertext openable by the offline escrow *private* key.

```java
// Recover the keyring from escrow with the custodian's private key, THEN restore the archive.
InMemoryTenantKeyring recovered =
        new EscrowRecoveryAgent(escrowPrivateKey).recover(vault, "acme");   // all generations
StoreBackup backup = new StoreBackup(new EncryptingVersionCodec(recovered, tenantOf));
backup.restore(archiveIn, freshStore);                                       // now decodable
```

The [`KeyDisasterRecoveryDrillTest`](../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/example/KeyDisasterRecoveryDrillTest.java)
drills this end to end: an encrypted store is backed up to a ciphertext archive; with the keyring lost the
archive **cannot** be restored (`CipherException`) and `verify` reports the missing key; after escrow
recovery the archive verifies clean and restores into a fresh store that reads the history again. **Restore
a tenant's data *and* its keys — proven, for this keyring.** It is a correct drill against
`InMemoryTenantKeyring` + escrow, and for a long time it was cited as proof for a server that deploys neither;
see the box at the top of this section.

> **Guardrail (crypto-shred interplay).** For deletion to be real, a shredded tenant key must be gone from
> escrow too — otherwise the tenant is recoverable and not deleted. Tenant-delete (`PROD-10`) destroys the
> escrow deposits alongside the operational key.

## Integrity verification

Two non-destructive checks, sharing one rule set (exactly one root, every `previous()`/`mergedFrom()` link
resolves, unique sequences, branch heads exist):

- **A backup archive** — `StoreBackup.verify(in)` decodes every version (proving the bytes are well-formed
  and, for an encrypting codec, that the **keys are present**) and checks each chain. A missing key or
  corrupt block is reported as a problem, not thrown — one bad project never hides the rest.
- **A live store** — `IntegrityVerifier(store).verify()` scans every project's chain and branch heads. Run
  it after a restore, and on a schedule, to catch silent corruption.

```java
IntegrityVerifier.Report report = new StoreBackup(codec).verify(archiveIn);
if (!report.ok()) { report.problems().forEach(p -> log.error("integrity: {} — {}", p.projectId(), p.detail())); }
```

## Recovery objectives per SPOF

The [CFIA](resilience.md#component-failure-impact-analysis-cfia) names the single points of failure; each one
needs a *number*, not just a countermeasure. The targets below are per-SPOF **RTO** (time to restore the
service) and **RPO** (tolerable data loss), and each is the thing its named [game-day](chaos-and-replicas.md#game-day-catalog)
**measures** — a target, not a guarantee, until a drill has met it.

| SPOF | Recovery action | RTO target | RPO target | Validated by |
| --- | --- | --- | --- | --- |
| Shared JDBC datastore — **primary loss** | Promote the streaming replica | **≤ 5 min** | **≈ 0** (last durably-committed version) | GD-DS-FAILOVER |
| Shared JDBC datastore — **plane loss** | Restore the latest archive into a fresh store | **≤ 60 min** | **≤ 1 h** (continuous archiving; nightly full ⇒ 24 h) | GD-RESTORE / GD-PAIR-NOFAILOVER |
| HSM / key service | HA HSM failover; ride on cached data keys | **≤ 5 min** (and < key-cache TTL) | **0** — keys escrowed, every generation | GD-HSM-OUT |
| Key custodian | Assemble the M-of-N quorum, run the ceremony | **≤ 4 h** | **0** (escrow) | GD-KEY-CEREMONY / GD-PAIR-HSM-CUSTODY |
| Server node | LB drain + retry on a replica | **≤ 30 s** | **0** — stateless, state lives in the store | GD-NODE-KILL |
| Load balancer / ingress | Health-checked LB / DNS failover | **≤ 60 s** | **0** | GD-LB-FAILOVER |
| Commit coordinator (per-project) | Lock timeout + watchdog breaks the abandoned lock | **≤ 30 s** (that project) | **0** — a failed commit never moved the head | GD-COORD-WEDGE |
| `JdbcSessionStore` | Graceful re-auth | **≤ 5 min** | **n/a** — sessions are operational state, rebuilt by re-login | GD-SESS-FLUSH |
| Blob store | Restore / re-attach the replicated backend | **≤ 60 min** | **≤ blob backup cadence** | GD-BLOB-OUT |
| External IdP | Existing sessions ride it out; restore IdP for new logins | **0** existing · **≤ 5 min** new logins | **0** — no history involved | GD-IDP-OUT / GD-PAIR-IDP-SESS |

Two patterns fall out of the append-only design. **Control-plane** recoveries — node, load balancer,
coordinator, session, IdP — are seconds-to-minutes at **RPO 0**, because those components carry no history to
lose. The **data-plane** SPOFs — the datastore and blobs — are the only ones with a real RPO, and even there
the append-only log keeps it small: incremental/continuous archiving lets the datastore RPO approach the last
committed version, and the keys carry **RPO 0** because escrow captures every generation. The datastore's two
rows are exactly the [pairwise](resilience.md#pairwise-pass--where-two-failures-compound) case: the ≤ 5 min
number holds *only while the replica is healthy* — lose the failover path too (GD-PAIR-NOFAILOVER) and the
objective falls back to the ≤ 60 min restore.

## Test the runbook, not just the code

A restore path that has never been rehearsed is a guess. Treat `KeyDisasterRecoveryDrillTest` as the CI
proof of the *mechanism*, and schedule a periodic **operational** drill: restore last night's archive into a
scratch store, recover keys from escrow, run `IntegrityVerifier`, check out a known project, and record the
measured RTO against the target in the table above.
