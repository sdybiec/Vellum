package com.humanfactor.emf.repository.client.workspace;

import com.humanfactor.emf.repository.client.BranchChanges;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.model.OverlayProject;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.StateChanges;
import com.humanfactor.emf.repository.transport.VersionSummary;
import com.humanfactor.emf.repository.version.MergeBase;
import com.humanfactor.emf.repository.version.VersionId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Fetches what merging another branch into a working copy needs ({@link BranchChanges}). */
public final class BranchFetch {

    private BranchFetch() {
    }

    /**
     * Fetches what merging {@code other} into {@code space} needs, changing nothing; empty when {@code space} already
     * holds everything on that branch.
     *
     * <p>When the two have not merged before, what each did is its commits since the fork. When they have, the version
     * they met in is on one branch's chain only, and what the other did since is worked out from two states instead
     * ({@link StateChanges}): its commits also hold the earlier merge, whose changes are not news to anybody.
     *
     * @param connection a connection on {@code space}'s own branch
     * @param shape      what the metamodel says about references, for the changes worked out from states
     * @throws IllegalArgumentException when {@code other} is the branch {@code space} is on
     * @throws IllegalStateException    when the two are of different versions of the metamodel, or a merge of a third
     *                                  branch waits to be committed
     */
    public static Optional<BranchChanges> changes(ServerConnection connection, ProjectSpace space, String other,
                                                StateChanges.Shape shape) {
        String projectId = space.projectId();
        if (other.equals(connection.branch())) {
            throw new IllegalArgumentException(projectId + " is on " + other + " already");
        }
        VersionId based = space.baseVersion();
        List<AbstractOperation> pending = List.copyOf(space.pendingOperations());
        List<VersionSummary> theirHistory = connection.history(projectId, other);
        List<VersionSummary> ourHistory = connection.history(projectId, connection.branch());
        VersionSummary theirHead = theirHistory.get(theirHistory.size() - 1);
        MergeBase versions = new MergeBase().with(ourHistory).with(theirHistory);
        if (versions.isMissingVersions()) {
            for (String branch : connection.branches(projectId)) {
                versions.with(connection.history(projectId, branch));
            }
        }
        List<VersionId> held = new ArrayList<>(List.of(based));
        if (space.mergedFrom() != null) {
            held.add(space.mergedFrom());
        }
        VersionId head = theirHead.id();
        VersionId base = versions.of(held, head).orElseThrow(() -> new IllegalStateException(
                other + " and " + connection.branch() + " of " + projectId + " share no version"));
        if (base.equals(head)) {
            return Optional.empty();
        }
        if (space.mergedFrom() != null && !versions.holds(head, space.mergedFrom())) {
            throw new IllegalStateException("a merge of " + space.mergedFrom() + " into " + projectId
                    + " waits to be committed, and a version records one merge; commit it before merging " + other);
        }
        for (VersionSummary version : ourHistory) {
            if (version.id().equals(based) && version.metamodel() != null && theirHead.metamodel() != null
                    && !version.metamodel().equals(theirHead.metamodel())) {
                throw new IllegalStateException(other + " of " + projectId + " is of the metamodel '" + theirHead.metamodel()
                        + "' and " + connection.branch() + " of '" + version.metamodel() + "'; upgrade one first");
            }
        }

        Project state = connection.checkoutVersion(projectId, head).project();
        Project met = null;
        List<AbstractOperation> theirs;
        if (versions.isOnChainOf(base, head)) {
            theirs = connection.endpoint().getChanges(projectId, base, head);
        } else {
            met = connection.checkoutVersion(projectId, base).project();
            theirs = StateChanges.between(met, state, shape);
        }
        List<AbstractOperation> ours;
        if (versions.isOnChainOf(base, based)) {
            ours = new ArrayList<>(base.equals(based) ? List.of()
                    : connection.endpoint().getChanges(projectId, base, based));
            ours.addAll(pending);
        } else {
            if (met == null) {
                met = connection.checkoutVersion(projectId, base).project();
            }
            OverlayProject mine = new OverlayProject(connection.checkoutVersion(projectId, based).project());
            for (AbstractOperation op : pending) {
                op.apply(mine);
            }
            ours = StateChanges.between(met, mine, shape);
        }
        return Optional.of(new BranchChanges(base, head, state, theirs, ours, based, pending));
    }
}
