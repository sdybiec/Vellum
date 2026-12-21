package com.humanfactor.emf.repository.it.conformance;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.clientkit.history.HistoryEntry;
import com.humanfactor.emf.repository.clientkit.history.HistoryGateway;
import com.humanfactor.emf.repository.clientkit.testkit.HistoryGatewayContract;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;
import java.time.Instant;
import java.util.List;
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
}
