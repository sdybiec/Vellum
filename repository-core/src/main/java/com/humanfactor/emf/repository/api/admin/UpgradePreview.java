package com.humanfactor.emf.repository.api.admin;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * What a model upgrade would do to one project, found by running it on every branch and writing nothing.
 *
 * @param projectId the project
 * @param branches  its branches, by name
 */
public record UpgradePreview(String projectId, List<BranchPreview> branches) {

    public UpgradePreview {
        branches = List.copyOf(branches);
    }

    /** Whether the upgrade would go through on every branch. */
    public boolean ok() {
        return branches.stream().noneMatch(b -> b.state() == State.FAILS);
    }

    /** What an upgrade would find a branch to be. */
    public enum State {
        /** It would be upgraded. */
        READY,
        /** It is under the target metamodel already, and would be left alone. */
        UPGRADED,
        /** The upgrade throws on it; {@link BranchPreview#problem()} says what. Nothing of the project would be written. */
        FAILS
    }

    /**
     * One branch.
     *
     * @param branch         its name
     * @param head           the version that would be upgraded
     * @param state          what would happen
     * @param problem        why it fails, or an empty string
     * @param elementsBefore how many elements the head holds
     * @param elementsAfter  how many it would hold
     * @param valuesGone     for each {@code Type.feature} that holds values now and none afterwards, how many elements have
     *                       one: a renamed feature shows here and in {@code valuesNew}, a dropped one only here
     * @param valuesNew      the same for each that would hold values and holds none now
     * @param repeatable     whether running it twice gives the same state. When it does not, because it makes new ids each
     *                       time say, clients cannot carry their uncommitted edits across
     * @param violations     what the target metamodel would refuse in the result, at most {@link #MAX_VIOLATIONS}. Null when
     *                       the node cannot check, for want of the target's metamodel file or a validator for it
     */
    public record BranchPreview(String branch, String head, State state, String problem, int elementsBefore,
                                int elementsAfter, Map<String, Integer> valuesGone, Map<String, Integer> valuesNew,
                                boolean repeatable, List<String> violations) {

        public static final int MAX_VIOLATIONS = 20;

        public BranchPreview {
            problem = problem == null ? "" : problem;
            valuesGone = java.util.Collections.unmodifiableMap(new TreeMap<>(valuesGone));
            valuesNew = java.util.Collections.unmodifiableMap(new TreeMap<>(valuesNew));
            violations = violations == null ? null : List.copyOf(violations);
        }

        /** A branch the upgrade would leave alone or fail on, which has nothing further to report. */
        public static BranchPreview without(String branch, String head, State state, String problem) {
            return new BranchPreview(branch, head, state, problem, 0, 0, Map.of(), Map.of(), true, null);
        }
    }
}
