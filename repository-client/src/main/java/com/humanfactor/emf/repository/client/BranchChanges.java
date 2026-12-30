package com.humanfactor.emf.repository.client;

import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.version.VersionId;
import java.util.List;
import java.util.Objects;

/**
 * What another branch and a working copy each did since the two last met: the input of
 * {@link SynchronizationController#mergeBranch}, fetched by {@code workspace.BranchFetch}.
 *
 * @param base    the version both hold all of ({@code MergeBase})
 * @param head    the other branch's version to merge, its head when it was fetched
 * @param state   the project at {@code head}
 * @param theirs  the operations that lead from {@code base} to {@code head}
 * @param ours    the operations that lead from {@code base} to the working copy, its uncommitted ones included
 * @param based   the version the working copy was based on
 * @param pending the operations it had not committed
 */
public record BranchChanges(VersionId base, VersionId head, Project state, List<AbstractOperation> theirs,
                            List<AbstractOperation> ours, VersionId based, List<AbstractOperation> pending) {

    public BranchChanges {
        Objects.requireNonNull(base, "base");
        Objects.requireNonNull(head, "head");
        Objects.requireNonNull(state, "state");
        theirs = List.copyOf(theirs);
        ours = List.copyOf(ours);
        pending = List.copyOf(pending);
    }

    /** Whether {@code space} is as it was when this was fetched. */
    boolean isFor(ProjectSpace space) {
        return space.baseVersion().equals(based) && space.pendingOperations().equals(pending);
    }
}
