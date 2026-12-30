package com.humanfactor.emf.repository.clientkit.emf.workspace;

import com.humanfactor.emf.repository.api.CheckoutResult;
import com.humanfactor.emf.repository.api.RepositoryEndpoint;
import com.humanfactor.emf.repository.api.UpdateSpan;
import com.humanfactor.emf.repository.client.ChangeRecorder;
import com.humanfactor.emf.repository.client.SyncResults.UpdateResult;
import com.humanfactor.emf.repository.client.progress.ProgressSink;
import com.humanfactor.emf.repository.client.workspace.ServerConnection;
import com.humanfactor.emf.repository.clientkit.emf.BesideTheModel;
import com.humanfactor.emf.repository.clientkit.emf.EmfModelMapper;
import com.humanfactor.emf.repository.clientkit.emf.workspace.UpgradeNotCarriedException.Reason;
import com.humanfactor.emf.repository.drift.ProjectDigest;
import com.humanfactor.emf.repository.merge.HeadlessMergePolicy;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.model.StateDifference;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.operation.Canonization;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.transport.VersionSummary;
import com.humanfactor.emf.repository.version.VersionId;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.xmi.XMIResource;

/**
 * Brings a kept copy's uncommitted edits across an upgrade of the project's model (design note
 * {@code clients-across-a-model-upgrade.md}, §4).
 *
 * <p>The edits are operations in the old model, and nothing can translate operations for an upgrade that computes values.
 * So states are upgraded instead: the last version before the upgrade as it was, and with the user's edits. Their
 * difference is what the edits mean in the new model, and writing it into a checkout of the upgraded version, with the
 * recorder on, makes it pending there. The first of the two upgraded states must be what the server's upgrade made, or
 * nothing about the second can be trusted.
 */
final class AcrossAnUpgrade {

    private static final EmfModelMapper MAPPER = new EmfModelMapper();

    private AcrossAnUpgrade() {
    }

    static CarriedAcross carry(ServerConnection conn, String projectId, EPackage oldMetamodel, EPackage metamodel,
                               KeptCopy kept, UnaryOperator<Project> upgrade, HeadlessMergePolicy policy,
                               String resourceName, String clientId, Clock clock,
                               Function<XMIResource, ChangeRecorder> recording, String declaredMetamodelId,
                               ProgressSink progress, UnaryOperator<EmfWorkspaceProject> ruled) {
        Objects.requireNonNull(upgrade, "upgrade");
        Objects.requireNonNull(policy, "policy");
        if (kept.version() == null || !kept.projectId().equals(projectId)) {
            throw new IllegalArgumentException("not a copy of the shared project " + projectId + ": " + kept);
        }
        String differs = EmfWorkspaceProject.historyDiffers(conn, projectId, kept);
        if (differs != null) {
            throw new UpgradeNotCarriedException(Reason.DIFFERENT_HISTORY, differs);
        }
        Upgrade theirs = upgradeSince(conn.history(projectId), kept.version(),
                declaredMetamodelId != null ? declaredMetamodelId : metamodel.getNsURI());

        Project mine;
        InMemoryProject myFiles;
        Set<ModelElementId> edited = new LinkedHashSet<>();
        // The workspace's own rules, as for any handle: this one's update merges the user's edits too.
        EmfWorkspaceProject old = ruled.apply(openOld(upTo(conn, theirs.before()), projectId, oldMetamodel, kept,
                resourceName, clientId, clock));
        try {
            if (old.dirty()) {
                UpdateResult updated = old.update(policy);
                if (updated.status() == UpdateResult.Status.CONFLICT) {
                    throw new UpgradeNotCarriedException(Reason.CONFLICT, "the copy's uncommitted edits conflict with"
                            + " changes committed to " + projectId + " before it was upgraded");
                }
            }
            for (AbstractOperation op : Canonization.canonize(old.space().pendingOperations())) {
                collectElements(op, edited);
            }
            mine = old.model();
            myFiles = copyOf(old.fileNodes());
        } finally {
            old.close();
        }

        Project before = conn.checkoutVersion(projectId, theirs.before()).project().copy();
        InMemoryProject filesBefore = EmfWorkspaceProject.takeFiles(before);
        Project beforeUpgraded = upgraded(asRead(before, oldMetamodel), upgrade, metamodel);
        CheckoutResult upgradedVersion = conn.checkoutVersion(projectId, theirs.made());
        Project made = upgradedVersion.project().copy();
        EmfWorkspaceProject.takeFiles(made);
        made = asRead(made, metamodel);
        if (!ProjectDigest.of(beforeUpgraded).equals(ProjectDigest.of(made))) {
            throw new UpgradeNotCarriedException(Reason.UPGRADES_DIFFER, "this client's upgrade of " + projectId + " at "
                    + theirs.before() + " is not what the server's made of it at " + theirs.made() + "; they differ in "
                    + sample(StateDifference.between(made, beforeUpgraded)));
        }
        Project mineUpgraded = upgraded(mine, upgrade, metamodel);

        EmfWorkspaceProject handle = EmfWorkspaceProject.build(conn, projectId, upgradedVersion.project().copy(),
                theirs.made(), metamodel, resourceName, clientId, clock, recording, declaredMetamodelId,
                ProgressSink.guarded(progress), ProgressSink.UNKNOWN);
        boolean carried = false;
        try {
            Set<ModelElementId> changed = StateDifference.apply(beforeUpgraded, mineUpgraded, handle.space().project());
            changed.addAll(carryFiles(filesBefore, myFiles, handle));
            requireReplays(made, handle, metamodel);
            edited.removeAll(changed);
            carried = true;
            return new CarriedAcross(handle, edited);
        } finally {
            if (!carried) {
                handle.close();
            }
        }
    }

    /** The version an upgrade made, and the one it was made from. */
    private record Upgrade(VersionId before, VersionId made) {
    }

    /** The one upgrade between {@code from} and the head, which must be to {@code metamodel}. */
    private static Upgrade upgradeSince(List<VersionSummary> history, VersionId from, String metamodel) {
        Upgrade found = null;
        VersionSummary previous = null;
        for (VersionSummary version : history) {
            if (previous != null && previous.metamodel() != null && version.metamodel() != null
                    && !previous.metamodel().equals(version.metamodel())) {
                if (found != null) {
                    throw new UpgradeNotCarriedException(Reason.NOT_THIS_UPGRADE, "the project was upgraded more than once"
                            + " since " + from + ", at " + found.made() + " and " + version.id());
                }
                if (!version.metamodel().equals(metamodel)) {
                    throw new UpgradeNotCarriedException(Reason.NOT_THIS_UPGRADE, "the project was upgraded to '"
                            + version.metamodel() + "' at " + version.id() + ", not to '" + metamodel + "'");
                }
                found = new Upgrade(previous.id(), version.id());
            }
            if (previous != null || version.id().equals(from)) {
                previous = version;
            }
        }
        if (found == null) {
            throw new UpgradeNotCarriedException(Reason.NOT_UPGRADED,
                    "the server records no upgrade of the project's model since " + from);
        }
        return found;
    }

    private static EmfWorkspaceProject openOld(ServerConnection conn, String projectId, EPackage oldMetamodel,
                                               KeptCopy kept, String resourceName, String clientId, Clock clock) {
        try {
            return EmfWorkspaceProject.fromCopy(conn, projectId, oldMetamodel, kept, resourceName, clientId, clock,
                    com.humanfactor.emf.repository.clientkit.emf.NotificationChangeRecorder::new, null,
                    ProgressSink.NONE, false);
        } catch (IOException failed) {
            throw new UncheckedIOException("Could not read the copy of " + projectId + " at " + kept.file(), failed);
        }
    }

    /**
     * {@code conn}, whose project ends at {@code last}: an update brings a workspace there and no further. The ordinary
     * update asks for the head, which is on the other side of the upgrade, and is refused.
     */
    private static ServerConnection upTo(ServerConnection conn, VersionId last) {
        RepositoryEndpoint whole = conn.endpoint();
        RepositoryEndpoint ending = (RepositoryEndpoint) Proxy.newProxyInstance(RepositoryEndpoint.class.getClassLoader(),
                new Class<?>[] {RepositoryEndpoint.class}, (proxy, method, args) -> {
                    if (method.getName().equals("headOf")) {
                        return last;
                    }
                    if (method.getName().equals("update")) {
                        VersionId base = (VersionId) args[2];
                        return new UpdateSpan(last, base.equals(last) ? List.of()
                                : whole.getChanges((String) args[0], base, last));
                    }
                    try {
                        return method.invoke(whole, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        return new ServerConnection() {
            @Override
            public String branch() {
                return conn.branch();
            }

            @Override
            public RepositoryEndpoint endpoint() {
                return ending;
            }

            @Override
            public CheckoutResult checkout(String projectId) {
                return conn.checkoutVersion(projectId, last);
            }

            @Override
            public VersionId share(String projectId, Project initial,
                                   com.humanfactor.emf.repository.change.LogMessage log) {
                throw new UnsupportedOperationException("a connection that ends at " + last + " only reads");
            }
        };
    }

    /** {@code project} as a client holding it under {@code metamodel} reads it, so that two states compare as states. */
    private static Project asRead(Project project, EPackage metamodel) {
        return MAPPER.toProject(MAPPER.toResource(project, metamodel, MAPPER.newResourceSet(metamodel),
                URI.createURI("state.xmi")));
    }

    private static Project upgraded(Project old, UnaryOperator<Project> upgrade, EPackage metamodel) {
        return asRead(BesideTheModel.keeping(old, upgrade), metamodel);
    }

    private static InMemoryProject copyOf(Project project) {
        InMemoryProject copy = new InMemoryProject();
        for (ModelElementId id : project.elementIds()) {
            copy.addElement(project.elementForReading(id).deepCopy());
        }
        return copy;
    }

    /** Records in {@code handle} what the user did to the File nodes, which no upgrade changes. */
    private static Set<ModelElementId> carryFiles(Project before, Project mine, EmfWorkspaceProject handle) {
        Set<ModelElementId> changed = StateDifference.between(before, mine);
        for (ModelElementId id : changed) {
            ModelElement now = handle.fileNodes().elementForReading(id);
            ModelElement want = mine.elementForReading(id);
            if (want == null) {
                if (now != null) {
                    record(new CreateDeleteOperation(now.deepCopy(), true), handle);
                }
            } else if (now == null) {
                record(new CreateDeleteOperation(want.deepCopy(), false), handle);
            } else {
                Set<String> features = new TreeSet<>(want.attributes().keySet());
                features.addAll(now.attributes().keySet());
                for (String feature : features) {
                    Object from = now.getAttribute(feature);
                    Object to = want.getAttribute(feature);
                    if (!Objects.equals(from, to)) {
                        record(new AttributeOperation(id, feature, from, to), handle);
                    }
                }
            }
        }
        return changed;
    }

    private static void record(AbstractOperation op, EmfWorkspaceProject handle) {
        op.apply(handle.space().project());
        handle.space().record(op);
    }

    /**
     * The server will hold what the pending operations make of the upgraded version, and the user sees the model: the two
     * must be the same before the user is given either.
     */
    private static void requireReplays(Project made, EmfWorkspaceProject handle, EPackage metamodel) {
        Project replayed = made.copy();
        for (AbstractOperation op : handle.space().pendingOperations()) {
            op.apply(replayed);
        }
        InMemoryProject files = EmfWorkspaceProject.takeFiles(replayed);
        Project shown = handle.model();
        if (!ProjectDigest.of(asRead(replayed, metamodel)).equals(ProjectDigest.of(shown))) {
            throw new IllegalStateException("the edits recorded for " + handle.projectId()
                    + " do not make the model shown; they differ in "
                    + sample(StateDifference.between(asRead(replayed, metamodel), shown)) + ", files " + files.elementIds());
        }
    }

    private static void collectElements(AbstractOperation op, Set<ModelElementId> into) {
        if (op instanceof CompositeOperation composite) {
            for (AbstractOperation sub : composite.subOperationsStar()) {
                collectElements(sub, into);
            }
        } else if (op instanceof CreateDeleteOperation change) {
            for (ModelElement element : change.elements()) {
                into.add(element.id());
            }
        } else {
            into.add(op.modelElementId());
        }
    }

    private static String sample(Set<ModelElementId> ids) {
        List<String> first = ids.stream().limit(5).map(ModelElementId::value).toList();
        return ids.size() + " element(s), such as " + first;
    }
}
