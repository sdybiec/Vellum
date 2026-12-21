package com.humanfactor.emf.repository.server.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.server.VersioningEngine;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;
import java.time.Instant;
import java.util.List;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

/**
 * The case issue #70 reported, end to end: a value over 64 KB is shared, changed and read back through the store
 * and the snapshot cache.
 *
 * <p>Before the fix the share was accepted and stored, and the first read failed with "weigh version for the
 * cache", because weighing re-encodes the version and the encode could not write the string. Each read here goes
 * through a fresh cache over the same database, so the value comes back from stored bytes and not from an object
 * a previous step left in memory.
 */
class ALongValueIsCheckedOutAfterItIsCommittedTest {

    private static final ModelElementId LOGO = ModelElementId.fromString("logo");
    private static final LogMessage LOG = new LogMessage("tester", Instant.EPOCH, "long value");
    private static int dbSeq;

    @Test
    void through_the_store_and_the_cache() {
        DataSource db = freshDatabase();
        String shared = "iVBORw0KGgoAAAANSUhEUgAA".repeat(7_300); // 175,200 bytes, the size of the logo that found this
        String changed = "中".repeat(40_000);                       // 120,000 bytes

        VersioningEngine engine = engineOver(db);
        VersionId first = engine.share("regatta", projectWith(shared), LOG).id();
        VersionId second = engine.commit("regatta", Branch.DEFAULT, new ChangePackage(
                List.of(new AttributeOperation(LOGO, "data", shared, changed)), LOG), LOG).id();

        assertEquals(shared, dataAt(engineOver(db), first), "the shared value, read back");
        assertEquals(changed, dataAt(engineOver(db), second), "the committed value, read back");
        VersioningEngine warm = engineOver(db);
        dataAt(warm, second);
        assertEquals(changed, dataAt(warm, second), "and again from the cache once it is resident");
    }

    private static Object dataAt(VersioningEngine engine, VersionId version) {
        Project state = engine.resolve("regatta", version);
        return state.element(LOGO).getAttribute("data");
    }

    private static VersioningEngine engineOver(DataSource db) {
        JdbcPersistenceProvider jdbc = new JdbcPersistenceProvider(db);
        BoundedSnapshotCache cache = new BoundedSnapshotCache(64L * 1024 * 1024);
        return new VersioningEngine(new CachingPersistenceProvider(jdbc, cache), 25);
    }

    private static InMemoryProject projectWith(String value) {
        InMemoryProject project = new InMemoryProject();
        ModelElement logo = ModelElement.create(LOGO, "Image");
        logo.setAttribute("data", value);
        project.addElement(logo);
        return project;
    }

    private static DataSource freshDatabase() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:longvalue-" + (++dbSeq) + ";DB_CLOSE_DELAY=-1");
        return ds;
    }
}
