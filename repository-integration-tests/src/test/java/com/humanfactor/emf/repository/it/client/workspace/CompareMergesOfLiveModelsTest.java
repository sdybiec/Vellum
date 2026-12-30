package com.humanfactor.emf.repository.it.client.workspace;

import com.humanfactor.emf.repository.it.versionmerge.MergeComparison;
import com.humanfactor.emf.repository.it.versionmerge.VersionMerge;
import com.humanfactor.emf.repository.merge.MergeChoice;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.version.VersionId;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link VersionMerge} beside today's merge, in the sessions of {@link ADeletedElementComesBackAsItWasTest}. */
class CompareMergesOfLiveModelsTest {

    private static final int SEEDS = Integer.getInteger("vellum.compare.seeds", 300);

    private static final VersionMerge.Facts SHELVES = new VersionMerge.Facts() {
        @Override public VersionMerge.Kind kind(String type, String feature) {
            return switch (feature) {
                case "books" -> VersionMerge.Kind.CONTAINS;
                case "citedBy" -> VersionMerge.Kind.OPPOSITE;
                default -> VersionMerge.Kind.MANY;
            };
        }

        @Override public String primary(String type, String feature) {
            return "cites";
        }
    };

    @Test void everyMergeOfTheRandomSessions() {
        MergeComparison comparison = new MergeComparison(SHELVES);
        for (int seed = 0; seed < SEEDS; seed++) {
            MergeChoice choice = seed % 2 == 0 ? MergeChoice.ACCEPT_INCOMING : MergeChoice.ACCEPT_LOCAL;
            ADeletedElementComesBackAsItWasTest.watched(seed, choice, (service, client, at, policy, update) -> {
                VersionId base = client.space().baseVersion();
                VersionId head = service.checkout("library").version();
                List<AbstractOperation> mine = List.copyOf(client.space().pendingOperations());
                if (mine.isEmpty() || base.equals(head)) {
                    update.accept(policy);
                    return;
                }
                Project before = MergeComparison.copyOf(client.space().project());
                int[] asked = {0};
                update.accept(decision -> {
                    asked[0]++;
                    return policy.decide(decision);
                });
                comparison.add(new MergeComparison.Merge(at, service.checkoutVersion("library", base).project(), before,
                        service.checkoutVersion("library", head).project(), mine, service.getChanges("library", base, head),
                        choice == MergeChoice.ACCEPT_LOCAL, client.space().project(), asked[0]));
            });
        }
        System.out.println("COMPARE live models, " + SEEDS + " sessions\n" + comparison.report());
        assertEquals(List.of(), comparison.broken());
        assertTrue(comparison.count("merges", 0) > SEEDS, "the sessions must merge");
    }
}
