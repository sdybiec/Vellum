package com.humanfactor.emf.repository.server;

import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.server.persistence.PersistenceException;
import com.humanfactor.emf.repository.server.persistence.StoreBackup;
import com.humanfactor.emf.repository.server.codec.BinaryVersionCodec;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.api.backup.IntegrityProblem;
import com.humanfactor.emf.repository.api.backup.IntegrityReport;
import com.humanfactor.emf.repository.api.backup.RestoreReport;
import com.humanfactor.emf.repository.security.InMemoryAclStore;
import com.humanfactor.emf.repository.security.Role;

import org.junit.jupiter.api.Test;

import com.humanfactor.emf.repository.server.codec.VersionCodec;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Backup → restore round trip for {@link StoreBackup} (production-readiness PROD-05): a store with real
 * history and branches is archived and rebuilt into a fresh provider, and the restored store resolves to the
 * same models — the disaster-recovery path for the durable store.
 */
class StoreBackupTest {

    private final ModelElementId book = ModelElementId.fromString("book");
    private final LogMessage log = new LogMessage("alice", Instant.EPOCH, "seed");

    private InMemoryProject bookProject() {
        InMemoryProject p = new InMemoryProject();
        p.addElement(ModelElement.create(book, "Book"));
        return p;
    }

    private ChangePackage retitle(String title) {
        return new ChangePackage(List.of(new AttributeOperation(book, "title", null, title)), log);
    }

    @Test
    void backupThenRestoreReproducesHistoryBranchesAndModels() {
        InMemoryPersistenceProvider source = new InMemoryPersistenceProvider();
        RepositoryService svc = new RepositoryService(source);
        Version v0 = svc.share("lib", bookProject(), log);
        Version v1 = svc.commit("lib", Branch.DEFAULT, v0.id(), retitle("EMF"), log);
        svc.createBranch("lib", v1.id(), "feature");
        svc.share("other", bookProject(), log); // a second project, to prove multi-project backup

        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        StoreBackup backup = new StoreBackup(new BinaryVersionCodec());
        backup.backup(source, archive);

        InMemoryPersistenceProvider restored = new InMemoryPersistenceProvider();
        backup.restore(new ByteArrayInputStream(archive.toByteArray()), restored);

        RepositoryService restoredSvc = new RepositoryService(restored);
        // Same head, same materialized model, same history depth, same branches — on the fresh store.
        assertEquals(v1.id(), restoredSvc.headOf("lib", Branch.DEFAULT));
        assertEquals("EMF", restoredSvc.checkout("lib", Branch.DEFAULT).project().element(book).getAttribute("title"));
        assertEquals(2, restoredSvc.getHistory("lib", Branch.DEFAULT).size());
        assertTrue(restored.branches("lib").stream().anyMatch(b -> b.name().equals("feature")));
        assertEquals(v1.id(), restored.branch("lib", "feature").head());
        assertTrue(restored.hasProject("other"));
    }

    @Test
    void backupCarriesTheProjectMetamodelIdAcrossRestore() {
        // ADR 0008: the metamodel id recorded at share time must survive backup/restore, so a restored project
        // still opens with no prompt. A project with no id restores with none (the legacy fallback path).
        InMemoryPersistenceProvider source = new InMemoryPersistenceProvider();
        RepositoryService svc = new RepositoryService(source);
        svc.share("lib", bookProject(), log);
        source.setMetamodel("lib", "http://example.org/library");
        svc.share("plain", bookProject(), log); // no metamodel id recorded

        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        StoreBackup backup = new StoreBackup(new BinaryVersionCodec());
        backup.backup(source, archive);

        InMemoryPersistenceProvider restored = new InMemoryPersistenceProvider();
        backup.restore(new ByteArrayInputStream(archive.toByteArray()), restored);

        assertEquals("http://example.org/library", restored.metamodel("lib").orElse(null));
        assertTrue(restored.metamodel("plain").isEmpty());
    }

    @Test
    void restoresaLegacyFormatOneArchiveThatPredatesTheMetamodelId() {
        // A genuine format-1 archive (no trailing metamodel field) must still restore: history and branches come
        // back, and the project simply carries no metamodel id — the legacy prompt fallback. verify() accepts it too.
        InMemoryPersistenceProvider source = new InMemoryPersistenceProvider();
        RepositoryService svc = new RepositoryService(source);
        Version v0 = svc.share("lib", bookProject(), log);
        Version v1 = svc.commit("lib", Branch.DEFAULT, v0.id(), retitle("EMF"), log);
        svc.createBranch("lib", v1.id(), "feature");

        byte[] legacy = formatOneArchive(source, new BinaryVersionCodec());
        StoreBackup backup = new StoreBackup(new BinaryVersionCodec());

        assertTrue(backup.verify(new ByteArrayInputStream(legacy)).ok());

        InMemoryPersistenceProvider restored = new InMemoryPersistenceProvider();
        backup.restore(new ByteArrayInputStream(legacy), restored);

        RepositoryService restoredSvc = new RepositoryService(restored);
        assertEquals(v1.id(), restoredSvc.headOf("lib", Branch.DEFAULT));
        assertEquals("EMF", restoredSvc.checkout("lib", Branch.DEFAULT).project().element(book).getAttribute("title"));
        assertEquals(2, restoredSvc.getHistory("lib", Branch.DEFAULT).size());
        assertEquals(v1.id(), restored.branch("lib", "feature").head());
        assertTrue(restored.metamodel("lib").isEmpty()); // no id in a format-1 archive
    }

    /**
     * Hand-writes a format-<b>1</b> archive of {@code store} — the layout {@link StoreBackup} produced before
     * ADR&nbsp;0008 added the trailing metamodel id (version byte {@code 1}, and no per-project metamodel field). The
     * production writer no longer emits format 1, so building the fixture by hand is the only way to exercise the
     * reader's backward-compatibility path against a real legacy stream.
     */
    private static byte[] formatOneArchive(InMemoryPersistenceProvider store, VersionCodec codec) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(bytes);
        try {
            d.writeByte('V');
            d.writeByte('B');
            d.writeByte(1); // FORMAT_VERSION 1 — predates the metamodel id
            List<String> ids = store.projectIds();
            d.writeInt(ids.size());
            for (String projectId : ids) {
                d.writeUTF(projectId);
                List<Version> versions = new ArrayList<>(store.versions(projectId));
                versions.sort(Comparator.comparingInt(Version::sequence));
                d.writeInt(versions.size());
                for (Version v : versions) {
                    byte[] enc = codec.encode(projectId, v);
                    d.writeInt(enc.length);
                    d.write(enc);
                }
                List<Branch> branches = store.branches(projectId);
                d.writeInt(branches.size());
                for (Branch b : branches) {
                    d.writeUTF(b.name());
                    d.writeUTF(b.head().value());
                }
                // No metamodel field — that trailing record is exactly what format 2 added.
            }
            d.flush();
        } catch (IOException e) {
            throw new UncheckedIOException("failed to build the format-1 fixture", e);
        }
        return bytes.toByteArray();
    }

    @Test
    void restoreRebuildsForwardChildLinks() {
        // append() must relink each parent's next() list on restore, so getChanges (which walks forward)
        // works on the restored store exactly as on the original.
        InMemoryPersistenceProvider source = new InMemoryPersistenceProvider();
        RepositoryService svc = new RepositoryService(source);
        Version v0 = svc.share("lib", bookProject(), log);
        Version v1 = svc.commit("lib", Branch.DEFAULT, v0.id(), retitle("EMF"), log);

        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        StoreBackup backup = new StoreBackup(new BinaryVersionCodec());
        backup.backup(source, archive);
        InMemoryPersistenceProvider restored = new InMemoryPersistenceProvider();
        backup.restore(new ByteArrayInputStream(archive.toByteArray()), restored);

        Version restoredRoot = restored.version("lib", v0.id());
        assertEquals(List.of(v1.id()), restoredRoot.next());
    }

    @Test
    void verifyPassesForaSoundArchive() {
        InMemoryPersistenceProvider source = new InMemoryPersistenceProvider();
        RepositoryService svc = new RepositoryService(source);
        Version v0 = svc.share("lib", bookProject(), log);
        svc.commit("lib", Branch.DEFAULT, v0.id(), retitle("EMF"), log);

        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        StoreBackup backup = new StoreBackup(new BinaryVersionCodec());
        backup.backup(source, archive);

        assertTrue(backup.verify(new ByteArrayInputStream(archive.toByteArray())).ok());
    }

    // ---- project ACLs in the archive ----------------------------------------------------------------------

    private InMemoryPersistenceProvider twoProjects() {
        InMemoryPersistenceProvider source = new InMemoryPersistenceProvider();
        RepositoryService svc = new RepositoryService(source);
        Version v0 = svc.share("lib", bookProject(), log);
        svc.commit("lib", Branch.DEFAULT, v0.id(), retitle("EMF"), log);
        svc.share("notes", bookProject(), log);
        return source;
    }

    private static InMemoryAclStore grants() {
        InMemoryAclStore acl = new InMemoryAclStore();
        acl.put("lib", "alice", Role.ADMIN);
        acl.put("lib", "bob", Role.WRITER);
        acl.put("notes", "carol", Role.READER);
        acl.put("ghost", "dave", Role.READER); // a project with no history: not archived (see the class javadoc)
        return acl;
    }

    @Test
    void aBackupWithAclsRestoresThemIntoAnEmptyServer() {
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        new StoreBackup(new BinaryVersionCodec()).withAclStore(grants()).backup(twoProjects(), archive);

        InMemoryAclStore target = new InMemoryAclStore();
        InMemoryPersistenceProvider restored = new InMemoryPersistenceProvider();
        RestoreReport report = new StoreBackup(new BinaryVersionCodec()).withAclStore(target)
                .recover(new ByteArrayInputStream(archive.toByteArray()), restored);

        assertTrue(report.archiveCarriedAcl());
        assertEquals(3, report.aclGrantsRestored());
        assertEquals(List.of(), report.notes());
        assertEquals(Map.of("alice", Role.ADMIN, "bob", Role.WRITER), target.grantsFor("lib"));
        assertEquals(Map.of("carol", Role.READER), target.grantsFor("notes"));
        assertEquals(Map.of(), target.grantsFor("ghost"));
        assertEquals(2, new RepositoryService(restored).getHistory("lib", Branch.DEFAULT).size(),
                "and the history came back with them");
    }

    @Test
    void verifyChecksTheAclSectionAndSaysWhatItCarries() {
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        new StoreBackup(new BinaryVersionCodec()).withAclStore(grants()).backup(twoProjects(), archive);
        StoreBackup verifier = new StoreBackup(new BinaryVersionCodec());

        IntegrityReport sound = verifier.verify(new ByteArrayInputStream(archive.toByteArray()));
        assertTrue(sound.ok(), sound.toString());
        assertEquals(List.of("the archive carries 3 ACL grant(s) across 2 project(s)"), sound.notes());

        // A role this build does not know: the bytes of "WRITER" become "WRITEX", same length, so the stream
        // still parses and only the ACL check can see it.
        byte[] tampered = replaceOnce(archive.toByteArray(), "WRITER", "WRITEX");
        IntegrityReport bad = verifier.verify(new ByteArrayInputStream(tampered));
        assertEquals(List.of(new IntegrityProblem("lib", "ACL grant for bob has an unknown role: WRITEX")),
                bad.problems());

        // ...and a restore refuses it before writing any grant.
        InMemoryAclStore target = new InMemoryAclStore();
        assertThrows(PersistenceException.class, () -> new StoreBackup(new BinaryVersionCodec()).withAclStore(target)
                .recover(new ByteArrayInputStream(tampered), new InMemoryPersistenceProvider()));
        assertEquals(Map.of(), target.grantsFor("lib"));

        // A grant for a project the archive does not hold.
        // The first "notes" is the project record itself; the ACL section is last, so rename only its copy.
        byte[] orphan = replaceLast(archive.toByteArray(), "notes", "nopes");
        IntegrityReport orphaned = verifier.verify(new ByteArrayInputStream(orphan));
        assertEquals(List.of(new IntegrityProblem("nopes", "ACL grants for a project the archive does not hold (1)")),
                orphaned.problems());
    }

    @Test
    void anArchiveWithoutAclsStillVerifiesAndRestoresAndLeavesTheTargetsAclsAsTheyWere() {
        // Every archive written before backups carried ACLs: format 1 (hand-built) and format 2 with no ACL
        // section (what a tool with no ACL store writes, byte for byte what 1.2.0 wrote).
        ByteArrayOutputStream formatTwo = new ByteArrayOutputStream();
        new StoreBackup(new BinaryVersionCodec()).backup(twoProjects(), formatTwo);
        for (byte[] old : List.of(formatOneArchive(twoProjects(), new BinaryVersionCodec()), formatTwo.toByteArray())) {
            IntegrityReport verified = new StoreBackup(new BinaryVersionCodec())
                    .verify(new ByteArrayInputStream(old));
            assertTrue(verified.ok(), verified.toString());
            assertTrue(verified.notes().get(0).startsWith("the archive carries no ACL grants"), verified.toString());

            InMemoryAclStore target = new InMemoryAclStore();
            target.put("lib", "erin", Role.READER); // the target's own grant, e.g. seeded at bootstrap
            InMemoryPersistenceProvider restored = new InMemoryPersistenceProvider();
            RestoreReport report = new StoreBackup(new BinaryVersionCodec()).withAclStore(target)
                    .recover(new ByteArrayInputStream(old), restored);

            assertTrue(restored.hasProject("lib") && restored.hasProject("notes"));
            assertTrue(!report.archiveCarriedAcl());
            assertEquals(0, report.aclGrantsRestored());
            assertTrue(report.notes().get(0).contains("the target's ACLs were left as they were"), report.toString());
            assertEquals(Map.of("erin", Role.READER), target.grantsFor("lib"));
        }
    }

    @Test
    void aGrantInTheArchiveReplacesTheTargetsGrantForThatUserAndLeavesTheOthers() {
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        new StoreBackup(new BinaryVersionCodec()).withAclStore(grants()).backup(twoProjects(), archive);
        InMemoryAclStore target = new InMemoryAclStore();
        target.put("lib", "bob", Role.READER);
        target.put("lib", "erin", Role.READER);
        new StoreBackup(new BinaryVersionCodec()).withAclStore(target)
                .recover(new ByteArrayInputStream(archive.toByteArray()), new InMemoryPersistenceProvider());
        assertEquals(Map.of("alice", Role.ADMIN, "bob", Role.WRITER, "erin", Role.READER), target.grantsFor("lib"));
    }

    @Test
    void anArchiveWithAclsRestoredByAToolWithNoAclStoreSaysTheGrantsWereNotApplied() {
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        new StoreBackup(new BinaryVersionCodec()).withAclStore(grants()).backup(twoProjects(), archive);
        RestoreReport report = new StoreBackup(new BinaryVersionCodec())
                .recover(new ByteArrayInputStream(archive.toByteArray()), new InMemoryPersistenceProvider());
        assertTrue(report.archiveCarriedAcl());
        assertEquals(0, report.aclGrantsRestored());
        assertTrue(report.notes().get(0).contains("no ACL store to put them in"), report.toString());
    }

    private static byte[] replaceOnce(byte[] bytes, String from, String to) {
        return splice(bytes, indexOf(bytes, from, false), to);
    }

    private static byte[] replaceLast(byte[] bytes, String from, String to) {
        return splice(bytes, indexOf(bytes, from, true), to);
    }

    private static byte[] splice(byte[] bytes, int at, String to) {
        byte[] out = bytes.clone();
        byte[] replacement = to.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        System.arraycopy(replacement, 0, out, at, replacement.length);
        return out;
    }

    private static int indexOf(byte[] bytes, String needle, boolean last) {
        byte[] n = needle.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        int found = -1;
        outer:
        for (int i = 0; i + n.length <= bytes.length; i++) {
            for (int j = 0; j < n.length; j++) {
                if (bytes[i + j] != n[j]) {
                    continue outer;
                }
            }
            found = i;
            if (!last) {
                break;
            }
        }
        if (found < 0) {
            throw new AssertionError("no " + needle + " in the archive");
        }
        return found;
    }

    @Test
    void aCorruptArchiveIsRejected() {
        StoreBackup backup = new StoreBackup(new BinaryVersionCodec());
        byte[] garbage = {'X', 'Y', 0, 0};
        assertThrows(PersistenceException.class,
                () -> backup.restore(new ByteArrayInputStream(garbage), new InMemoryPersistenceProvider()));
    }
}
