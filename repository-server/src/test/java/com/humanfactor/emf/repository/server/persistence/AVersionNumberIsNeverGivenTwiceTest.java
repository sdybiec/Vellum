package com.humanfactor.emf.repository.server.persistence;

import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.codec.BinaryVersionCodec;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** {@link PersistenceProvider#nextVersionNumber}, on the store in memory and on the one in a database. */
class AVersionNumberIsNeverGivenTwiceTest {

    private static final String P = "plans";
    private static final ModelElementId X = ModelElementId.fromString("x");
    private static final LogMessage LOG = new LogMessage("alice", Instant.EPOCH, "edit");
    private static int databases;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aProjectNumbersFromZero(boolean database) {
        PersistenceProvider store = store(database);
        assertEquals(0, store.nextVersionNumber(P));
        assertNull(store.firstVersion(P));
        RepositoryService service = new RepositoryService(store);
        assertEquals("v0", share(service).value());
        assertEquals("v2", commits(service, 2).value());
        assertEquals("v0", store.firstVersion(P).value());
        service.deleteProject("no such project");
        assertEquals("v0", service.share("no such project", project(), LOG).id().value());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aProjectUnderADeletedOnesIdGoesOnFromIt(boolean database) {
        PersistenceProvider store = store(database);
        RepositoryService service = new RepositoryService(store);
        share(service);
        commits(service, 2);
        service.deleteProject(P);

        assertEquals("v3", share(service).value());
        assertEquals("v4", commits(service, 1).value());
        assertEquals("v3", store.firstVersion(P).value());
        service.deleteProject(P);
        assertEquals("v5", share(service).value(), "and a third from the second");
        assertEquals("v0", service.share("another", project(), LOG).id().value(), "no other id is affected");
        assertEquals(1, store.versionCount(P));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void removingAVersionDoesNotGiveOutANumberThatIsInUse(boolean database) {
        PersistenceProvider store = store(database);
        RepositoryService service = new RepositoryService(store);
        share(service);
        commits(service, 6);
        store.remove(P, VersionId.of("v0")); // as retention does, which keeps what the head needs
        store.remove(P, VersionId.of("v1"));
        store.remove(P, VersionId.of("v1")); // gone already

        assertEquals("v7", commits(service, 1).value());
        assertEquals(6, store.versionCount(P));
        assertNull(store.firstVersion(P));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anImportedHistoryKeepsItsNumbersAndGoesOnAfterTheDeletedProjects(boolean database) {
        PersistenceProvider store = store(database);
        RepositoryService service = new RepositoryService(store);
        share(service);
        commits(service, 1);
        byte[] saved = service.exportHistory(P);
        commits(service, 2);
        service.deleteProject(P);

        service.importHistory(P, saved);
        assertEquals("v1", service.headOf(P, Branch.DEFAULT).value());
        assertEquals("v4", commits(service, 1).value(), "v2 and v3 were other versions");

        RepositoryService elsewhere = new RepositoryService(store(database));
        elsewhere.importHistory(P, service.exportHistory(P)); // v0, v1 and v4
        assertEquals("v5", commits(elsewhere, 1).value());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRestoredBackupGoesOnFromItsLastNumber(boolean database) {
        PersistenceProvider store = store(database);
        RepositoryService service = new RepositoryService(store);
        share(service);
        commits(service, 1);
        service.deleteProject(P);
        share(service);
        commits(service, 1); // v2 and v3
        ByteArrayOutputStream backup = new ByteArrayOutputStream();
        new StoreBackup(new BinaryVersionCodec()).backup(store, backup);

        PersistenceProvider restored = store(database);
        new StoreBackup(new BinaryVersionCodec()).restore(new ByteArrayInputStream(backup.toByteArray()), restored);
        assertEquals("v4", commits(new RepositoryService(restored), 1).value());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void whoAsksForVZeroLearnsHowTheHistoryBegan(boolean database) {
        RepositoryService service = new RepositoryService(store(database));
        share(service);
        String digest = service.storedDigest(P, VersionId.of("v0"));
        service.deleteProject(P);
        share(service);
        assertEquals(digest, service.storedDigest(P, VersionId.of("v0")));
        assertEquals(digest, service.storedDigest(P, VersionId.of("v1")));
    }

    private static PersistenceProvider store(boolean database) {
        if (!database) {
            return new InMemoryPersistenceProvider();
        }
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:numbers" + databases++ + ";DB_CLOSE_DELAY=-1");
        return new JdbcPersistenceProvider(ds);
    }

    private static InMemoryProject project() {
        InMemoryProject project = new InMemoryProject();
        project.addElement(ModelElement.create(X, "Plan"));
        return project;
    }

    private static VersionId share(RepositoryService service) {
        return service.share(P, project(), LOG).id();
    }

    private static VersionId commits(RepositoryService service, int count) {
        VersionId head = service.headOf(P, Branch.DEFAULT);
        for (int i = 0; i < count; i++) {
            Object before = service.checkout(P).project().element(X).getAttribute("title");
            head = service.commit(P, Branch.DEFAULT, head, new ChangePackage(
                    List.of(new AttributeOperation(X, "title", before, "from " + head)), LOG), LOG).id();
        }
        return head;
    }
}
