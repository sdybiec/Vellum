package com.humanfactor.emf.repository.it.conformance;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.humanfactor.emf.repository.admin.health.MaintenanceMode;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.clientkit.history.HistoryEntry;
import com.humanfactor.emf.repository.clientkit.history.HistoryGateway;
import com.humanfactor.emf.repository.clientkit.testkit.HistoryGatewayContract;
import com.humanfactor.emf.repository.migration.AttributeRenameMigration;
import com.humanfactor.emf.repository.migration.MigrationService;
import com.humanfactor.emf.repository.migration.MigrationStrategy;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The Hessian transport satisfies the same {@link HistoryGatewayContract} as the fake and the JSON gateway,
 * seeded identically: a share (root), one commit, one tag.
 *
 * <p>This one earns its place twice over. The contract checks the M7 topology a binding maps out of a
 * {@code VersionSummary} — {@code previous}, {@code headOf}, tags — and the Hessian route only began returning
 * summaries at all because writing this exposed that it had been returning whole {@code Version} objects, change
 * packages and snapshots included, to answer a listing.
 */
class HessianHistoryGatewayConformanceTest extends HistoryGatewayContract {

    private static final ModelElementId X = ModelElementId.fromString("x");
    private static final LogMessage LOG =
            new LogMessage(HessianConformanceHarness.USER, Instant.ofEpochSecond(1_700), "edit");

    private HessianConformanceHarness harness;
    private HistoryGateway gateway;

    @BeforeEach
    void start() {
        harness = new HessianConformanceHarness();
        InMemoryProject project = new InMemoryProject();
        project.addElement(ModelElement.create(X, "Thing"));
        VersionId root = harness.client().projects().share("P", project, LOG, null, null, null).id();

        List<AbstractOperation> edit = List.of(new AttributeOperation(X, "name", null, "n1"));
        VersionId head = harness.client().sync()
                .commit("P", Branch.DEFAULT, root, new ChangePackage(edit, LOG), LOG, null).id();
        harness.client().projects().tag("P", head, "v1.0");

        gateway = HessianGateways.history(harness.client());
    }

    @AfterEach
    void stop() {
        if (harness != null) {
            harness.close();
        }
    }

    @Override
    protected HistoryGateway gateway() {
        return gateway;
    }

    @Override
    protected String projectId() {
        return "P";
    }

    @Override
    protected String headTag() {
        return "v1.0";
    }

    /**
     * Each row carries when its version was committed, from the version's log message, so a client can show a
     * history with times without fetching every change package (the field is the summary's last component).
     */
    @Test
    void eachVersionCarriesTheTimeItsLogMessageRecords() {
        List<HistoryEntry> history = gateway.history("P", Branch.DEFAULT);
        assertEquals(2, history.size(), "the share and the commit");
        for (HistoryEntry entry : history) {
            assertEquals(LOG.timestamp(), entry.time(), entry.id().value());
        }
    }

    /**
     * Each row carries the metamodel its version was stored under, over Hessian as over JSON: shared and committed
     * under A, migrated to B on the server, committed under B reads back as A, A, B, B, and a project that records
     * no metamodel reads back as unknown.
     */
    @Test
    void eachVersionCarriesTheMetamodelItWasStoredUnderAcrossAMigration() {
        String a = "http://example.org/library/1.0.0";
        String b = "http://example.org/library/2.0.0";
        InMemoryProject project = new InMemoryProject();
        project.addElement(ModelElement.create(X, "Thing"));
        VersionId root = harness.client().projects().share("M", project, LOG, a, null, null).id();
        harness.client().sync().commitDeclaring("M", Branch.DEFAULT, root,
                new ChangePackage(List.of(new AttributeOperation(X, "title", null, "t1")), LOG), LOG, null, null, a);
        MaintenanceMode maintenance = new MaintenanceMode();
        maintenance.enter("M");
        Version rebaseline = new MigrationService(harness.engine(), maintenance)
                .migrate("M", Branch.DEFAULT, renameTo(b), LOG);
        harness.client().sync().commitDeclaring("M", Branch.DEFAULT, rebaseline.id(),
                new ChangePackage(List.of(new AttributeOperation(X, "name", "t1", "t2")), LOG), LOG, null, null, b);

        assertEquals(List.of(a, a, b, b),
                gateway.history("M", Branch.DEFAULT).stream().map(HistoryEntry::metamodel).toList());
        assertEquals(Arrays.asList(null, null),
                gateway.history("P", Branch.DEFAULT).stream().map(HistoryEntry::metamodel).toList());
    }

    /**
     * Over Hessian as over JSON, each row names the user the server authenticated for the commit, not the author the
     * client wrote: this harness's client writes a log author that is not its login.
     */
    @Test
    void eachVersionNamesTheAuthenticatedCommitterNotTheClientsAuthor() {
        LogMessage claimed = new LogMessage("vellum-emf", Instant.ofEpochSecond(1_800), "engine commit");
        InMemoryProject project = new InMemoryProject();
        project.addElement(ModelElement.create(X, "Thing"));
        VersionId root = harness.client().projects().share("C", project, claimed, null, null, null).id();
        harness.client().sync().commit("C", Branch.DEFAULT, root,
                new ChangePackage(List.of(new AttributeOperation(X, "name", null, "n1")), claimed), claimed, null);

        List<HistoryEntry> history = gateway.history("C", Branch.DEFAULT);
        assertEquals(List.of(HessianConformanceHarness.USER, HessianConformanceHarness.USER),
                history.stream().map(HistoryEntry::committedBy).toList());
        assertEquals(List.of("vellum-emf", "vellum-emf"), history.stream().map(HistoryEntry::author).toList(),
                "the client's own author is still sent back, unchanged");
    }

    /** {@code title} renamed to {@code name}, migrating to {@code target}. */
    private static MigrationStrategy renameTo(String target) {
        AttributeRenameMigration rename = new AttributeRenameMigration("title", "name");
        return new MigrationStrategy() {
            @Override
            public Project migrate(Project state) {
                return rename.migrate(state);
            }

            @Override
            public Optional<String> targetMetamodelId() {
                return Optional.of(target);
            }
        };
    }
}
