package com.humanfactor.emf.repository.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.api.LockToken;
import com.humanfactor.emf.repository.api.RepositoryEndpoint;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.client.SyncResults.CommitResult;
import com.humanfactor.emf.repository.validate.ConformanceSchema;
import com.humanfactor.emf.repository.validate.ModelValidator;
import com.humanfactor.emf.repository.validate.SchemaModelValidator;
import com.humanfactor.emf.repository.validate.Violation;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The opt-in pre-commit conformance gate (ADR 0013 step 3): when a {@link ModelValidator} is installed, a commit whose
 * workspace has violations is rejected <b>locally</b> ({@code INVALID}) with the violations attached, the server is
 * never contacted, and the pending operations are kept for a retry. A conformant workspace commits normally, and with
 * no validator the gate is absent.
 */
class SynchronizationControllerGateTest {

    private static final ModelElementId X = ModelElementId.fromString("x");
    private static final LogMessage LOG = new LogMessage("t", Instant.ofEpochSecond(1), "edit");

    /** A validator that objects when x.name == "bad" — a stand-in for any schema check over the workspace. */
    private static final ModelValidator REJECTS_BAD = project -> {
        ModelElement x = project.element(X);
        if (x != null && "bad".equals(x.getAttribute("name"))) {
            return List.of(Violation.feature("test", X.value(), "name", "name must not be 'bad'"));
        }
        return List.of();
    };

    private static ProjectSpace spaceAtV1() {
        InMemoryProject project = new InMemoryProject();
        project.addElement(ModelElement.create(X, "Thing"));
        return new ProjectSpace("P", project, VersionId.of("v1"));
    }

    private static void edit(ProjectSpace space, String name) {
        AbstractOperation op = new AttributeOperation(X, "name", space.project().element(X).getAttribute("name"), name);
        op.apply(space.project());
        space.record(op);
    }

    @Test
    void aNonConformantCommitIsRejectedLocallyAndNeverReachesTheServer() {
        RecordingEndpoint endpoint = new RecordingEndpoint();
        ProjectSpace space = spaceAtV1();
        SynchronizationController controller =
                new SynchronizationController(endpoint, space).withPreCommitValidator(REJECTS_BAD);
        edit(space, "bad");

        CommitResult result = controller.commit(LOG);

        assertTrue(result.isInvalid(), "the gate rejected the commit");
        assertEquals(1, result.violations().size());
        assertEquals("test", result.violations().get(0).code());
        assertEquals(0, endpoint.commits, "nothing reached the server");
        assertTrue(space.hasPendingOperations(), "pending is kept so the author can fix and retry");
        assertEquals(VersionId.of("v1"), space.baseVersion(), "the base did not advance");
    }

    @Test
    void aConformantCommitPassesTheGateAndReachesTheServer() {
        RecordingEndpoint endpoint = new RecordingEndpoint();
        ProjectSpace space = spaceAtV1();
        SynchronizationController controller =
                new SynchronizationController(endpoint, space).withPreCommitValidator(REJECTS_BAD);
        edit(space, "ok");

        CommitResult result = controller.commit(LOG);

        assertTrue(result.isCommitted());
        assertEquals(1, endpoint.commits, "the conformant change was sent");
        assertFalse(space.hasPendingOperations(), "pending cleared on a successful commit");
        assertEquals(VersionId.of("v2"), space.baseVersion());
    }

    @Test
    void aDuplicateKeyFromBeforeTheEditsDoesNotKeepThemBackAndANewOneDoes() {
        RecordingEndpoint endpoint = new RecordingEndpoint();
        InMemoryProject project = new InMemoryProject();
        ModelElement owner = ModelElement.create(ModelElementId.fromString("d"), "Dept");
        project.addElement(owner);
        for (String who : List.of("a", "b", "x")) {
            ModelElement e = ModelElement.create(ModelElementId.fromString(who), "Thing");
            e.setAttribute("name", who.equals("x") ? "X" : "same");
            project.addElement(e);
            project.element(owner.id()).references("staff").add(e.id());
        }
        ConformanceSchema.Feature staff = new ConformanceSchema.Feature("staff", ConformanceSchema.FeatureKind.REFERENCE,
                0, -1, true, "Thing", ConformanceSchema.ValueKind.UNCHECKED, List.of(), false, false, "Thing",
                true, null, true, Set.of(), List.of("name"));
        ConformanceSchema schema = new ConformanceSchema.Builder("keys")
                .add(new ConformanceSchema.SchemaClass("Dept", false, Set.of("Dept"), Set.of("staff"), List.of(staff)))
                .add(new ConformanceSchema.SchemaClass("Thing", false, Set.of("Thing"),
                        Set.of("name", "note"), List.of()))
                .build();
        ProjectSpace space = new ProjectSpace("P", project, VersionId.of("v1"));
        SynchronizationController controller = new SynchronizationController(endpoint, space)
                .withPreCommitValidator(new SchemaModelValidator(schema));

        edit(space, "Y");
        assertTrue(controller.commit(LOG).isCommitted(), "a and b were duplicates before this edit of x");

        // An edit of one of the two themselves, so the answer has to come from the state before it.
        AbstractOperation note = new AttributeOperation(ModelElementId.fromString("a"), "note", null, "n");
        note.apply(space.project());
        space.record(note);
        assertTrue(controller.commit(LOG).isCommitted(), "a and b were duplicates before this edit of a");

        edit(space, "Z");
        edit(space, "same");
        CommitResult refused = controller.commit(LOG);
        assertTrue(refused.isInvalid(), "x now shares the key of a and b");
        assertEquals(1, refused.violations().size());
    }

    @Test
    void withNoValidatorTheGateIsAbsent() {
        RecordingEndpoint endpoint = new RecordingEndpoint();
        ProjectSpace space = spaceAtV1();
        SynchronizationController controller = new SynchronizationController(endpoint, space); // no gate
        edit(space, "bad"); // would fail the validator, but none is installed

        CommitResult result = controller.commit(LOG);

        assertTrue(result.isCommitted());
        assertEquals(1, endpoint.commits);
    }

    /** A minimal endpoint that counts commits and returns a fresh version. */
    private static final class RecordingEndpoint implements RepositoryEndpoint {
        int commits;

        @Override
        public Version commit(String projectId, String branch, VersionId expectedBase,
                              ChangePackage changePackage, LogMessage log, String owner) {
            commits++;
            return new Version(VersionId.of("v2"), branch, 2, expectedBase, null, changePackage, null);
        }

        @Override
        public VersionId headOf(String projectId, String branch) {
            return VersionId.of("v1");
        }

        @Override
        public List<AbstractOperation> getChanges(String projectId, VersionId from, VersionId to) {
            return List.of();
        }

        @Override
        public LockToken acquireLock(String projectId, String owner) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void releaseLock(String projectId, LockToken token) {
            // no-op
        }
    }
}
