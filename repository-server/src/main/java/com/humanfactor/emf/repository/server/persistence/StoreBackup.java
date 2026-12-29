package com.humanfactor.emf.repository.server.persistence;

import com.humanfactor.emf.repository.server.codec.EncryptingVersionCodec;
import com.humanfactor.emf.repository.server.crypto.ShreddedTenantException;
import com.humanfactor.emf.repository.server.crypto.TenantKeySalts;
import com.humanfactor.emf.repository.server.codec.IntegrityVerifier;
import com.humanfactor.emf.repository.server.codec.VersionCodec;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;
import com.humanfactor.emf.repository.api.backup.IntegrityReport;
import com.humanfactor.emf.repository.api.backup.IntegrityProblem;
import com.humanfactor.emf.repository.api.backup.RestoreReport;
import com.humanfactor.emf.repository.security.AclStore;
import com.humanfactor.emf.repository.security.Role;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Point-in-time backup and restore of a {@link PersistenceProvider} (production-readiness PROD-05). Writes
 * every project's version history and branch heads to a portable archive stream, and reconstructs them into
 * a fresh provider — the disaster-recovery path for the durable store.
 *
 * <p><b>The archive respects the storage codec.</b> Each version is serialized through the same
 * {@link VersionCodec} the store uses, so if that codec is an {@link EncryptingVersionCodec} the archive
 * holds <i>ciphertext</i> — the backup is encrypted at rest under the tenant keys, exactly like the live
 * store. <b>That promise was false in the shipped server until recently, and not because of anything here:</b>
 * {@code ServerLauncher} built the operator's backup tool with a hardcoded plain codec, so on an encrypted node
 * {@code backupStore} re-encoded the already-decrypted versions in the clear and wrote a full plaintext export.
 * A class can be correct, documented, and handed the wrong argument at the composition root.
 *
 * <p>Restoring an encrypted archive needs the tenant keys, which is why {@link #withKeySalts} exists: for the
 * shipped {@code DerivedTenantKeyring} the recovery inputs are the operator's master secret and the per-tenant
 * salt, and the salt lives in a table this class did not archive. See that method for what carrying it buys and
 * what it costs.
 *
 * <p><b>What is and isn't captured.</b> The archive captures the append-only durable history (versions +
 * branch heads), each project's metamodel id (ADR 0008), and — when {@link #withKeySalts} is set — the tenant
 * key salts. It does <i>not</i> capture the fleet-coordination tables (locks, commit tokens, cumulative quota
 * counters): those are operational state a restored node rebuilds or starts fresh on. A restore therefore
 * resets idempotency-token dedup and cumulative quota usage — an accepted RPO caveat documented in the runbook.
 *
 * <p><b>Project ACLs travel with the history when {@link #withAclStore} is set</b> — which the shipped server does. Until
 * they did, a restored store held every project's history and no grants, so the recovered data was readable by
 * nobody until an operator re-granted by hand, and an embedder (Regatta Workbench) kept a separate {@code .access}
 * file beside every archive to do it. That bore on PROD-05's RTO, not its RPO. Grants are archived per archived
 * project, from {@link AclStore#grantsFor}; a grant on a project id the store has no history for is not in the
 * archive, because the ACL store has no "every project" query and an archive restores projects, not ids.
 *
 * <p><b>Users and password verifiers are not archived, by decision.</b> A grant names a username; it does not
 * carry an account. Local accounts (ADR 0003) live in the credential store and are a separate secret with their own
 * recovery path (the identity provider, or the {@code credentials} table's own database backup); putting password
 * verifiers into an archive operators copy off the box would widen ADR 0003's "new sensitive-data surface at rest"
 * to every backup tape. A grant restored for a user the target cannot authenticate is inert until that user exists,
 * which is the same as a grant made before the account.
 *
 * <p><b>Crypto-shredded projects are omitted, and the omission is reported.</b> Reading a project means
 * decrypting it, so before this a single shredded tenant made {@code backup} throw and ended backups for the
 * whole store permanently. Those versions are ciphertext under a key nobody can derive; there is nothing to
 * preserve. {@link #backup} returns the project ids it skipped so the caller can audit them.
 *
 * <p><b>Format compatibility.</b> Archive format 2 appends a nullable metamodel id after each project's branch
 * records; format-1 archives (which predate the id) still restore, with the id left unset — the workbench then
 * falls back to prompting, exactly as it did before the id was persisted. *
 * <p><b>The metamodel each version was stored under</b> travels in a trailer after the last project, not in a new
 * format: a {@code 'M'} byte, then per project with any recorded, its id and its {@code version → metamodel} pairs.
 * An archive with none recorded has no trailer and is byte for byte what it was before. A build older than the
 * trailer restores the archive and stops reading before it, so its versions read as unknown — the direction a
 * history row's {@code metamodel} is allowed to degrade in — rather than refusing an archive it could otherwise
 * restore whole.
 *
 * <p><b>The trailer has up to three sections, in this order, each optional:</b> {@code 'M'} (the metamodel each
 * version was stored under), {@code 'C'} (who committed each version, the authenticated principal), and {@code
 * 'A'} (the project ACL grants). A 1.2.x build stops reading after the last project and so restores any of these
 * archives with the trailer's facts absent — versions read as unknown, ACLs as the target has them — which is the
 * behaviour that build already had for every archive. {@code 'A'} is written whenever an ACL store is wired, even
 * with no grants, so a restore can tell "carried none" from "did not carry them".
 */
public final class StoreBackup {

    private static final byte MAGIC_0 = 'V';
    private static final byte MAGIC_1 = 'B';
    // Format 2 (ADR 0008) appends a nullable per-project metamodel id after the branch records. Format 1 archives
    // (no id) still restore — readHeader accepts both, and the id-bearing reads are guarded on the format version.
    // Format 3 (PROD-05) prefixes the projects with the tenant key salts, so an encrypted archive carries what
    // is needed to derive its own keys back. Written only when a salt store is supplied; without one the
    // archive is a format-2 archive exactly as before.
    private static final byte FORMAT_VERSION = 3;
    private static final byte FORMAT_WITH_METAMODEL = 2;
    private static final byte FORMAT_WITH_SALTS = 3;

    private final VersionCodec codec;
    private TenantKeySalts salts;
    private AclStore acl;

    /** Builds a backup tool that serializes versions through {@code codec} — pass the store's own codec. */
    public StoreBackup(VersionCodec codec) {
        this.codec = codec;
    }

    /**
     * Carries the tenant key salts in the archive (production-readiness PROD-05), so a restore derives the keys
     * the archive was sealed with instead of minting fresh ones. <b>Required for any store encrypted at rest;
     * without it such an archive cannot be restored at all.</b>
     *
     * <h2>What was wrong</h2>
     * A {@code DerivedTenantKeyring} key is {@code HKDF(master secret, per-tenant salt)}. The master is
     * operator-held and lives outside the database; the salt is a row in {@code tenant_key_salts}, which this
     * class did not archive. Restoring into a fresh database therefore produced ciphertext with no salts — and
     * because {@code saltFor} mints one on first use, the first read <b>silently created a different key</b> and
     * left a live-looking tenant sitting over history nothing could ever open. Not a loud failure: a healthy
     * tenant with permanently unreadable data.
     *
     * <h2>What it costs, stated rather than buried</h2>
     * The archive stays inert to whoever merely holds it — a salt derives nothing without the master secret,
     * which is not in the archive and must never be put there. But <b>a crypto-shred does not reach DR archives
     * taken before it</b>: that archive still carries the tenant's salt, so the master-secret holder can still
     * open it. That is true of backups in general rather than special to this design, and it is an expiry
     * obligation on the operator — {@code docs/backup-restore-dr.md} says so, and
     * {@code ShippedKeyringDisasterRecoveryTest} pins both directions so nobody "fixes" it by dropping the salts
     * and silently breaking restore again.
     *
     * <p>The PROD-09 retention archive ({@code FileArchiveSink}) deliberately carries no key material and stays
     * shreddable. The two archives answer different questions, and are allowed to differ as long as the
     * difference is a decision.
     */
    public StoreBackup withKeySalts(TenantKeySalts salts) {
        this.salts = salts;
        return this;
    }

    /**
     * Carries the project ACL grants in the archive, read from and restored into {@code acl} — pass the same
     * {@link AclStore} the authorization strategy enforces. Without it the archive carries no ACL section and a
     * restore leaves the target's grants untouched, exactly as before backups carried them.
     */
    public StoreBackup withAclStore(AclStore acl) {
        this.acl = acl;
        return this;
    }

    /**
     * Writes a point-in-time archive of every project in {@code store} to {@code out} (not closed here).
     * The store is append-only, so a single pass is a consistent snapshot absent concurrent commits; take
     * the backup on a quiesced node, or accept that projects committed mid-pass reflect their state when
     * read.
     */
    public List<String> backup(PersistenceProvider store, OutputStream out) {
        DataOutputStream d = new DataOutputStream(new BufferedOutputStream(out));
        List<String> skipped = new ArrayList<>();
        try {
            d.writeByte(MAGIC_0);
            d.writeByte(MAGIC_1);
            // An archive with no salt store is still a format-2 archive: writing a format-3 header with an empty
            // salt section would tell a later restore "this archive carries its keys" when it does not.
            d.writeByte(salts == null ? FORMAT_WITH_METAMODEL : FORMAT_VERSION);
            if (salts != null) {
                writeSalts(d);
            }

            List<String> ids = readable(store, skipped);
            d.writeInt(ids.size());
            for (String projectId : ids) {
                d.writeUTF(projectId);

                List<Version> versions = new ArrayList<>(store.versions(projectId));
                // Sequence order guarantees a parent (strictly lower sequence) is written before its child,
                // so restore can append in-order and every previous() link already resolves.
                versions.sort(Comparator.comparingInt(Version::sequence));
                d.writeInt(versions.size());
                for (Version v : versions) {
                    byte[] bytes = codec.encode(projectId, v);
                    d.writeInt(bytes.length);
                    d.write(bytes);
                }

                List<Branch> branches = store.branches(projectId);
                d.writeInt(branches.size());
                for (Branch b : branches) {
                    d.writeUTF(b.name());
                    d.writeUTF(b.head().value());
                }

                // Format 2: the project's metamodel id (ADR 0008), nullable — a present flag then the id.
                writeNullableUtf(d, store.metamodel(projectId).orElse(null));
            }
            writeVersionMetamodels(d, store, ids);
            writeVersionCommitters(d, store, ids);
            if (acl != null) {
                writeAcl(d, ids);
            }
            d.flush();
        } catch (IOException e) {
            throw new UncheckedIOException("backup failed", e);
        }
        return skipped;
    }

    /**
     * The projects this archive can contain, with the crypto-shredded ones removed into {@code skipped}.
     *
     * <p><b>Without this, one deleted tenant ended backups for the whole store, permanently.</b> Reading a
     * project means decrypting it, so a shredded tenant's project threw {@code ShreddedTenantException} out of
     * {@code backup} and took the entire archive with it — an operator who crypto-shredded a single tenant could
     * never take another backup, and would find that out at the worst possible moment. The versions being
     * skipped are ciphertext under a key nobody can derive: there is nothing left to preserve, and it is not a
     * backup's job to carry rubble. What matters is that the omission is <em>reported</em> rather than silent,
     * which is why this returns the list and {@code AdminControlApi} audits it.
     */
    private List<String> readable(PersistenceProvider store, List<String> skipped) {
        List<String> ids = new ArrayList<>();
        for (String projectId : store.projectIds()) {
            try {
                store.versions(projectId); // the decrypting read — the only honest probe for "can I archive it"
                ids.add(projectId);
            } catch (ShreddedTenantException shredded) {
                skipped.add(projectId);
            }
        }
        return ids;
    }

    /**
     * Restores an archive produced by {@link #backup} into {@code into} (expected empty). Decodes each
     * version through the codec — so an {@link EncryptingVersionCodec} needs the tenant keys present, or the
     * decode fails — then rebuilds each project's tree (createProject at the root, append the rest in
     * sequence order) and restores every branch head.
     */
    public List<String> restore(InputStream in, PersistenceProvider into) {
        return recover(in, into).shreddedTenants();
    }

    /**
     * {@link #restore}, reporting what it did: the shredded tenants it kept deleted, and whether the archive
     * carried ACL grants and how many it wrote into the {@link #withAclStore ACL store}. A grant replaces the target's
     * grant for the same {@code (project, user)} and leaves the target's other grants alone. An archive with no ACL
     * section — written before archives carried them, or by a node without an ACL store — leaves the target's
     * grants exactly as they were, and the report's notes say so; so does an archive that carries grants restored by
     * a tool with no ACL store to put them in.
     */
    public RestoreReport recover(InputStream in, PersistenceProvider into) {
        DataInputStream d = new DataInputStream(new BufferedInputStream(in));
        List<String> shreddedTenants;
        Trailer trailer;
        try {
            byte format = readHeader(d);
            // The salts go in FIRST, before any version is decoded — the decode is what needs the keys.
            shreddedTenants = restoreSalts(d, format);
            int projectCount = d.readInt();
            for (int i = 0; i < projectCount; i++) {
                String projectId = d.readUTF();
                List<Version> versions = readVersions(d, projectId);
                if (versions.isEmpty()) {
                    throw new PersistenceException("archive project has no versions: " + projectId);
                }
                // Written in sequence order → element 0 is the root (no predecessor).
                into.createProject(projectId, versions.get(0));
                for (int v = 1; v < versions.size(); v++) {
                    into.append(projectId, versions.get(v));
                }
                into.numberFrom(projectId, versions.get(versions.size() - 1).sequence() + 1);
                int branchCount = d.readInt();
                for (int b = 0; b < branchCount; b++) {
                    String name = d.readUTF();
                    VersionId head = VersionId.of(d.readUTF());
                    if (into.branch(projectId, name) == null) {
                        into.addBranch(projectId, new Branch(name, head));
                    } else {
                        into.setBranchHead(projectId, name, head);
                    }
                }
                // Format 2: restore the project's metamodel id (ADR 0008). Absent in format-1 archives → left unset.
                if (format >= FORMAT_WITH_METAMODEL) {
                    String metamodel = readNullableUtf(d);
                    if (metamodel != null) {
                        into.setMetamodel(projectId, metamodel);
                    }
                }
            }
            trailer = readTrailer(d);
            for (Map.Entry<String, Map<String, String>> project : trailer.metamodels.entrySet()) {
                for (Map.Entry<String, String> version : project.getValue().entrySet()) {
                    into.setVersionMetamodel(project.getKey(), VersionId.of(version.getKey()), version.getValue());
                }
            }
            for (Map.Entry<String, Map<String, String>> project : trailer.committers.entrySet()) {
                for (Map.Entry<String, String> version : project.getValue().entrySet()) {
                    into.recordVersionCommitter(project.getKey(), VersionId.of(version.getKey()), version.getValue());
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("restore failed", e);
        }
        List<String> notes = new ArrayList<>();
        int restored = 0;
        if (trailer.acl == null) {
            notes.add("the archive carries no ACL grants (written before archives carried them, or by a node with "
                    + "no ACL store); the target's ACLs were left as they were — re-grant access by hand");
        } else if (acl == null) {
            notes.add("the archive carries " + countGrants(trailer.acl) + " ACL grant(s) and this restore has no ACL "
                    + "store to put them in; the target's ACLs were left as they were");
        } else {
            // Every role parsed before any is written, so an archive this build cannot read the ACL of changes no
            // grant rather than some of them. verify() reports the same thing as a problem, without throwing.
            List<IntegrityProblem> bad = checkAcl(trailer.acl, trailer.acl.keySet());
            if (!bad.isEmpty()) {
                throw new PersistenceException("the archive's ACL section cannot be restored: " + bad.get(0).detail()
                        + " (project " + bad.get(0).projectId() + "); the history was restored, no grant was written");
            }
            for (Map.Entry<String, Map<String, String>> project : trailer.acl.entrySet()) {
                for (Map.Entry<String, String> grant : project.getValue().entrySet()) {
                    acl.put(project.getKey(), grant.getKey(), Role.valueOf(grant.getValue()));
                    restored++;
                }
            }
        }
        return new RestoreReport(shreddedTenants, trailer.acl != null, restored, notes);
    }

    /**
     * Verifies an archive is intact and restorable <i>without</i> mutating any store: decodes every version
     * (proving the bytes are well-formed and, for an encrypting codec, that the tenant keys are present) and
     * checks each project's chain — exactly one root, and every {@code previous()}/{@code mergedFrom()} link
     * resolves within the project — and, when the archive carries ACL grants, that every grant names a project
     * the archive holds, a non-blank user and a role this build knows. The report's notes say whether the
     * archive carries ACL grants at all. Returns the problems found (empty ⇒ the archive is sound). A decode
     * failure (e.g. a missing key) surfaces as a problem, not an exception, so one bad project doesn't hide
     * the rest.
     */
    public IntegrityReport verify(InputStream in) {
        List<IntegrityProblem> problems = new ArrayList<>();
        Set<String> archived = new HashSet<>();
        Trailer trailer;
        DataInputStream d = new DataInputStream(new BufferedInputStream(in));
        try {
            byte format = readHeader(d);
            // Verify does not mutate anything, so the salts are read past rather than applied — the codec it
            // decodes with is the caller's, exactly as before.
            skipSalts(d, format);
            int projectCount = d.readInt();
            for (int i = 0; i < projectCount; i++) {
                String projectId = d.readUTF();
                int versionCount = d.readInt();
                List<Version> decoded = new ArrayList<>();
                for (int v = 0; v < versionCount; v++) {
                    int len = d.readInt();
                    byte[] bytes = new byte[len];
                    d.readFully(bytes);
                    try {
                        decoded.add(codec.decode(projectId, bytes));
                    } catch (RuntimeException e) {
                        problems.add(new IntegrityProblem(projectId,
                                "version " + v + " failed to decode: " + e.getClass().getSimpleName()
                                        + " (missing tenant key?)"));
                    }
                }
                // Skip branch records for this project.
                int branchCount = d.readInt();
                for (int b = 0; b < branchCount; b++) {
                    d.readUTF();
                    d.readUTF();
                }
                // Format 2: skip the trailing metamodel id (structural only — nothing to verify about it).
                if (format >= FORMAT_WITH_METAMODEL) {
                    readNullableUtf(d);
                }
                problems.addAll(IntegrityVerifier.checkChain(projectId, decoded));
                archived.add(projectId);
            }
            trailer = readTrailer(d); // the metamodel and committer sections are structural; a malformed one throws
        } catch (IOException e) {
            throw new UncheckedIOException("archive verification failed", e);
        }
        List<String> notes = new ArrayList<>();
        if (trailer.acl == null) {
            notes.add("the archive carries no ACL grants (written before archives carried them, or by a node with "
                    + "no ACL store); a restore leaves the target's ACLs as they are");
        } else {
            problems.addAll(checkAcl(trailer.acl, archived));
            notes.add("the archive carries " + countGrants(trailer.acl) + " ACL grant(s) across "
                    + trailer.acl.size() + " project(s)");
        }
        return new IntegrityReport(List.copyOf(problems), notes);
    }

    // ---- the tenant key salts (format 3, PROD-05) --------------------------------------------------------

    /** Writes every salt row, tombstones included, so a restore reproduces the store's key material exactly. */
    private void writeSalts(DataOutputStream d) throws IOException {
        List<TenantKeySalts.SaltRecord> records = salts.exportAll();
        d.writeInt(records.size());
        for (TenantKeySalts.SaltRecord r : records) {
            d.writeUTF(r.tenant());
            byte[] salt = r.salt() == null ? new byte[0] : r.salt();
            d.writeInt(salt.length);
            d.write(salt);
            d.writeBoolean(r.shreddedAt() != null);
            d.writeLong(r.shreddedAt() == null ? 0L : r.shreddedAt());
        }
    }

    /**
     * Restores the archive's salts before any version is decoded, and <b>refuses an archive whose keys would
     * otherwise be dropped on the floor</b>: a format-3 archive carrying salts, restored by a tool with no salt
     * store, would produce exactly the silently-unreadable store this section exists to prevent.
     */
    private List<String> restoreSalts(DataInputStream d, byte format) throws IOException {
        if (format < FORMAT_WITH_SALTS) {
            return List.of();
        }
        List<TenantKeySalts.SaltRecord> records = readSalts(d);
        if (records.isEmpty()) {
            return List.of();
        }
        if (salts == null) {
            throw new PersistenceException("this archive carries " + records.size() + " tenant key salt(s) and "
                    + "no salt store was supplied to restore them into. Restoring it as-is would leave every "
                    + "encrypted version unreadable and let the store mint fresh salts over them — call "
                    + "StoreBackup.withKeySalts(...) with the target store's salts");
        }
        salts.importAll(records);
        // The tenants whose salt is a tombstone. The caller reconciles the lifecycle against them: a recovery
        // node boots BEFORE the restore, so it has already provisioned every configured tenant ACTIVE, and
        // without this a crypto-shredded tenant comes back live over history its key can no longer open --
        // the resurrection the tombstone exists to prevent, reached through restore ordering instead of boot.
        return records.stream().filter(TenantKeySalts.SaltRecord::shredded)
                .map(TenantKeySalts.SaltRecord::tenant).toList();
    }

    /** Reads past the salt section — {@link #verify} inspects an archive without writing anything. */
    private static void skipSalts(DataInputStream d, byte format) throws IOException {
        if (format >= FORMAT_WITH_SALTS) {
            readSalts(d);
        }
    }

    private static List<TenantKeySalts.SaltRecord> readSalts(DataInputStream d) throws IOException {
        int count = d.readInt();
        List<TenantKeySalts.SaltRecord> records = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            String tenant = d.readUTF();
            byte[] salt = new byte[d.readInt()];
            d.readFully(salt);
            boolean shredded = d.readBoolean();
            long shreddedAt = d.readLong();
            records.add(new TenantKeySalts.SaltRecord(tenant, salt.length == 0 ? null : salt,
                    shredded ? shreddedAt : null));
        }
        return records;
    }

    // ---- the trailer: version metamodels, version committers, project ACLs ------------------------------

    private static final int VERSION_METAMODELS = 'M';
    private static final int VERSION_COMMITTERS = 'C';
    private static final int PROJECT_ACL = 'A';

    /** What the trailer held. {@code acl} is null when the archive has no ACL section (not merely an empty one). */
    private static final class Trailer {
        Map<String, Map<String, String>> metamodels = Map.of();
        Map<String, Map<String, String>> committers = Map.of();
        Map<String, Map<String, String>> acl;
    }

    /** Writes the metamodel section, or nothing when no archived project has a version metamodel recorded. */
    private static void writeVersionMetamodels(DataOutputStream d, PersistenceProvider store, List<String> ids)
            throws IOException {
        Map<String, Map<String, String>> recorded = new LinkedHashMap<>();
        for (String projectId : ids) {
            Map<String, String> metamodels = store.versionMetamodels(projectId);
            if (!metamodels.isEmpty()) {
                recorded.put(projectId, metamodels);
            }
        }
        if (!recorded.isEmpty()) {
            writeSection(d, VERSION_METAMODELS, recorded);
        }
    }

    /** Writes the committer section, or nothing when no archived project has a committer recorded. */
    private static void writeVersionCommitters(DataOutputStream d, PersistenceProvider store, List<String> ids)
            throws IOException {
        Map<String, Map<String, String>> recorded = new LinkedHashMap<>();
        for (String projectId : ids) {
            Map<String, String> committers = store.versionCommitters(projectId);
            if (!committers.isEmpty()) {
                recorded.put(projectId, committers);
            }
        }
        if (!recorded.isEmpty()) {
            writeSection(d, VERSION_COMMITTERS, recorded);
        }
    }

    /**
     * Writes the ACL section: per archived project with any grant, {@code username → role name}. Always written when
     * an ACL store is wired, even empty, so a restore can say "the archive carried no grants" rather than "the archive
     * predates grants".
     */
    private void writeAcl(DataOutputStream d, List<String> ids) throws IOException {
        Map<String, Map<String, String>> grants = new LinkedHashMap<>();
        for (String projectId : ids) {
            Map<String, String> byUser = new LinkedHashMap<>();
            acl.grantsFor(projectId).forEach((user, role) -> byUser.put(user, role.name()));
            if (!byUser.isEmpty()) {
                grants.put(projectId, byUser);
            }
        }
        writeSection(d, PROJECT_ACL, grants);
    }

    /** One section: its marker, a project count, then per project its id and its {@code key → value} pairs. */
    private static void writeSection(DataOutputStream d, int marker, Map<String, Map<String, String>> byProject)
            throws IOException {
        d.writeByte(marker);
        d.writeInt(byProject.size());
        for (Map.Entry<String, Map<String, String>> project : byProject.entrySet()) {
            d.writeUTF(project.getKey());
            d.writeInt(project.getValue().size());
            for (Map.Entry<String, String> pair : project.getValue().entrySet()) {
                d.writeUTF(pair.getKey());
                d.writeUTF(pair.getValue());
            }
        }
    }

    private static Map<String, Map<String, String>> readSection(DataInputStream d) throws IOException {
        Map<String, Map<String, String>> byProject = new LinkedHashMap<>();
        int projects = d.readInt();
        for (int p = 0; p < projects; p++) {
            String projectId = d.readUTF();
            int count = d.readInt();
            Map<String, String> pairs = new LinkedHashMap<>();
            for (int v = 0; v < count; v++) {
                pairs.put(d.readUTF(), d.readUTF());
            }
            byProject.put(projectId, pairs);
        }
        return byProject;
    }

    /**
     * Reads the trailer's sections, in the order they are written, each optional. Anything else after the last
     * project — an unknown marker, or a known one out of order — is refused rather than skipped, because a section
     * this build cannot read is a fact about the store it would silently drop.
     */
    private static Trailer readTrailer(DataInputStream d) throws IOException {
        Trailer trailer = new Trailer();
        int marker = d.read();
        if (marker == VERSION_METAMODELS) {
            trailer.metamodels = readSection(d);
            marker = d.read();
        }
        if (marker == VERSION_COMMITTERS) {
            trailer.committers = readSection(d);
            marker = d.read();
        }
        if (marker == PROJECT_ACL) {
            trailer.acl = readSection(d);
            marker = d.read();
        }
        if (marker != -1) {
            throw new PersistenceException("unexpected data after the last project of the archive (0x"
                    + Integer.toHexString(marker) + ")");
        }
        return trailer;
    }

    /** The ACL section's problems: grants for projects the archive does not hold, blank users, unknown roles. */
    private static List<IntegrityProblem> checkAcl(Map<String, Map<String, String>> grants, Set<String> archived) {
        List<IntegrityProblem> problems = new ArrayList<>();
        for (Map.Entry<String, Map<String, String>> project : grants.entrySet()) {
            String projectId = project.getKey();
            if (!archived.contains(projectId)) {
                problems.add(new IntegrityProblem(projectId,
                        "ACL grants for a project the archive does not hold (" + project.getValue().size() + ")"));
            }
            for (Map.Entry<String, String> grant : project.getValue().entrySet()) {
                if (grant.getKey().isBlank()) {
                    problems.add(new IntegrityProblem(projectId, "ACL grant with a blank username"));
                }
                try {
                    Role.valueOf(grant.getValue());
                } catch (IllegalArgumentException unknown) {
                    problems.add(new IntegrityProblem(projectId,
                            "ACL grant for " + grant.getKey() + " has an unknown role: " + grant.getValue()));
                }
            }
        }
        return problems;
    }

    private static int countGrants(Map<String, Map<String, String>> grants) {
        return grants.values().stream().mapToInt(Map::size).sum();
    }

    /** Reads and validates the archive header, returning the format version (1..3) so later reads can guard on it. */
    private static byte readHeader(DataInputStream d) throws IOException {
        byte m0 = d.readByte();
        byte m1 = d.readByte();
        byte ver = d.readByte();
        if (m0 != MAGIC_0 || m1 != MAGIC_1) {
            throw new PersistenceException("not a Vellum store archive (bad magic)");
        }
        if (ver < 1 || ver > FORMAT_VERSION) {
            throw new PersistenceException("unsupported archive format version: " + ver);
        }
        return ver;
    }

    /** Writes a nullable string as a present flag followed by the value (when present) — {@code writeUTF} can't take null. */
    private static void writeNullableUtf(DataOutputStream d, String value) throws IOException {
        d.writeBoolean(value != null);
        if (value != null) {
            d.writeUTF(value);
        }
    }

    /** Reads a nullable string written by {@link #writeNullableUtf}; {@code null} when the present flag is false. */
    private static String readNullableUtf(DataInputStream d) throws IOException {
        return d.readBoolean() ? d.readUTF() : null;
    }

    private List<Version> readVersions(DataInputStream d, String projectId) throws IOException {
        int versionCount = d.readInt();
        List<Version> versions = new ArrayList<>(versionCount);
        for (int v = 0; v < versionCount; v++) {
            int len = d.readInt();
            byte[] bytes = new byte[len];
            d.readFully(bytes);
            versions.add(codec.decode(projectId, bytes));
        }
        return versions;
    }
}
