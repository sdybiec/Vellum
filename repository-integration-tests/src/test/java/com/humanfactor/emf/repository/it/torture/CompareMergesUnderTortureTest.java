package com.humanfactor.emf.repository.it.torture;

import com.humanfactor.emf.repository.it.versionmerge.MergeComparison;
import com.humanfactor.emf.repository.it.versionmerge.VersionMerge;
import com.humanfactor.emf.repository.merge.MergeChoice;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.version.VersionId;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link VersionMerge} beside today's merge, in the torture harness's scenarios. */
class CompareMergesUnderTortureTest {

    private static final int SEEDS = Integer.getInteger("vellum.compare.torture.seeds", 20);

    /** The generator's features. Its two-way reference is left as two plain ones: a neutral edit writes one end. */
    private static final VersionMerge.Facts LIBRARY = new VersionMerge.Facts() {
        @Override public VersionMerge.Kind kind(String type, String feature) {
            return switch (feature) {
                case EditGenerator.CONTAINMENT_FEATURE -> VersionMerge.Kind.CONTAINS;
                case "author", "editor", EditGenerator.BIDI_OPPOSITE -> VersionMerge.Kind.SINGLE;
                default -> VersionMerge.Kind.MANY;
            };
        }

        @Override public String primary(String type, String feature) {
            throw new IllegalArgumentException(feature);
        }
    };

    @AfterEach void stopWatching() {
        ClientActor.mergeWatch.remove();
    }

    @Test void everyMergeOfTheScenarios() throws Exception {
        MergeComparison comparison = new MergeComparison(LIBRARY);
        for (long seed = 0; seed < SEEDS; seed++) {
            String at = "seed " + seed;
            ClientActor.mergeWatch.set((space, backend, update) -> {
                VersionId base = space.baseVersion();
                VersionId head = backend.checkout(TortureHarness.PROJECT_ID).version();
                List<AbstractOperation> mine = List.copyOf(space.pendingOperations());
                Project before = MergeComparison.copyOf(space.project());
                int[] asked = {0};
                update.accept(decision -> {
                    asked[0]++;
                    return MergeChoice.ACCEPT_LOCAL;
                });
                comparison.add(new MergeComparison.Merge(at, backend.checkoutVersion(TortureHarness.PROJECT_ID, base).project(),
                        before, backend.checkoutVersion(TortureHarness.PROJECT_ID, head).project(), mine,
                        backend.endpoint().getChanges(TortureHarness.PROJECT_ID, base, head), true, space.project(), asked[0]));
            });
            TortureHarness.run(ScenarioSpec.defaults().withAdversarial(seed % 2 == 1).withSeed(seed));
        }
        System.out.println("COMPARE torture, " + SEEDS + " scenarios\n" + comparison.report());
        assertEquals(List.of(), comparison.broken());
        assertTrue(comparison.count("merges", 0) > SEEDS, "the scenarios must merge");
    }
}
