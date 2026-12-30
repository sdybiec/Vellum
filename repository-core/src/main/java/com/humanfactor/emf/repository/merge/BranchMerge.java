package com.humanfactor.emf.repository.merge;

import com.humanfactor.emf.repository.model.OverlayProject;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.Canonization;
import java.util.ArrayList;
import java.util.List;

/**
 * Merges what another branch did into this one, without writing either: the result is the operations to add to this
 * branch's working copy (design note {@code branching-and-tagging.md}, §3).
 *
 * <p>An update puts my pending edits on top of the server's changes, so there the operations a merge carries over are
 * mine. Here they are the other branch's, put on top of everything this one did since the two last met. The
 * {@link Merger} therefore sees the sides the other way round, and this class turns them back: to its caller, and to
 * the policy, <b>local is this branch and incoming is the other one</b>, as in an update.
 */
public final class BranchMerge {

    private BranchMerge() {
    }

    /**
     * What to add to this branch's working copy, as {@link MergeResult#mergedPending()}, or the decisions a policy
     * declined to make.
     *
     * @param merger the merger, told which references contain and which lists have keys, because {@code theirState} is a
     *               plain project that cannot say so
     * @param theirState the other branch as it is; not written
     * @param theirs what the other branch did since the two last met, in order, ending at {@code theirState}
     * @param ours   what this one did since, uncommitted edits last, starting from the same version
     */
    public static MergeResult merge(Merger merger, Project theirState, List<AbstractOperation> theirs,
                                    List<AbstractOperation> ours, HeadlessMergePolicy policy) {
        MergeResult result = merger.merge(new OverlayProject(theirState), Canonization.canonize(theirs),
                Canonization.canonize(ours), ours, new TurnedRound(policy), null, null);
        List<Decision> decisions = new ArrayList<>();
        for (Decision decision : result.decisions()) {
            decisions.add(turned(decision));
        }
        return result.isAborted() ? MergeResult.aborted(decisions)
                : MergeResult.merged(decisions, result.mergedPending());
    }

    private static Decision turned(Decision decision) {
        return new Decision(decision.incomingOperations(), decision.localOperations(), decision.incomingCommitTime(),
                decision.localCommitTime());
    }

    /** Asks the caller's policy with the sides as the caller knows them. */
    private static final class TurnedRound implements HeadlessMergePolicy {

        private final HeadlessMergePolicy policy;

        TurnedRound(HeadlessMergePolicy policy) {
            this.policy = policy;
        }

        @Override
        public MergeChoice decide(Decision decision) {
            return policy.decide(turned(decision)) == MergeChoice.ACCEPT_LOCAL
                    ? MergeChoice.ACCEPT_INCOMING : MergeChoice.ACCEPT_LOCAL;
        }

        @Override
        public MergeResolution resolve(Decision decision) {
            MergeResolution resolution = policy.resolve(turned(decision));
            if (resolution.isSynthesized()) {
                // Its operations start from the incoming value, which here is this branch's: so it has to be asked with
                // the merger's own sides. A join gives the same value either way round.
                return policy.resolve(decision);
            }
            return MergeResolution.of(resolution.choice() == MergeChoice.ACCEPT_LOCAL
                    ? MergeChoice.ACCEPT_INCOMING : MergeChoice.ACCEPT_LOCAL);
        }

        @Override
        public boolean asksAPerson() {
            return policy.asksAPerson();
        }
    }
}
