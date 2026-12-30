package com.humanfactor.emf.repository.version;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.transport.VersionSummary;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** {@link MergeBase}: where two branches last met, merges counted. Versions are written {@code id previous mergedFrom}. */
class MergeBaseTest {

    @Test void theForkWhenTheyNeverMerged() {
        MergeBase versions = versions("0", "1 0", "2 1", "3 1", "4 3");
        assertEquals(met("1"), base(versions, "4", "2"));
        assertTrue(versions.isOnChainOf(id("1"), id("4")));
    }

    @Test void theVersionMergedInEitherDirection() {
        // trunk 1 - 2 - 5(merges 4), draft 1 - 3 - 4 - 6
        MergeBase versions = versions("0", "1 0", "2 1", "3 1", "4 3", "5 2 4", "6 4");
        assertEquals(met("4"), base(versions, "6", "5"), "trunk again");
        assertEquals(met("4"), base(versions, "5", "6"), "and draft into trunk");
        assertTrue(versions.isOnChainOf(id("4"), id("6")));
        assertFalse(versions.isOnChainOf(id("4"), id("5")));
    }

    @Test void theirHeadWhenItIsHeldAlready() {
        MergeBase versions = versions("0", "1 0", "2 1", "3 2 1");
        assertEquals(met("1"), base(versions, "3", "1"));
    }

    @Test void aMergeNotCommittedYetCounts() {
        MergeBase versions = versions("0", "1 0", "2 1", "3 1", "4 3");
        assertEquals(met("3"), versions.of(List.of(id("2"), id("3")), id("4")));
    }

    /** Each merged the other: neither meeting holds the other, and the one on their chain is taken. */
    @Test void ofTwoMeetingsTheOneOnTheirChain() {
        MergeBase versions = versions("0", "1 0", "2 0", "3 1 2", "4 2 1");
        assertEquals(met("2"), base(versions, "3", "4"));
        assertEquals(met("1"), base(versions, "4", "3"));
    }

    @Test void throughAThirdBranch() {
        // draft 2 merged into other (4), other merged into trunk (5)
        MergeBase versions = versions("0", "2 0", "4 0 2", "5 0 4", "6 2");
        assertEquals(met("2"), base(versions, "5", "6"));
    }

    @Test void aMergeFromABranchNotAddedIsMissed() {
        assertTrue(versions("0", "5 0 4").isMissingVersions());
        assertFalse(versions("0", "4 0", "5 0 4").isMissingVersions());
    }

    @Test void nothingSharedIsNoBase() {
        assertEquals(Optional.empty(), base(versions("0", "1"), "0", "1"));
    }

    private static Optional<VersionId> base(MergeBase versions, String ours, String theirs) {
        return versions.of(List.of(id(ours)), id(theirs));
    }

    private static Optional<VersionId> met(String id) {
        return Optional.of(id(id));
    }

    private static MergeBase versions(String... rows) {
        List<VersionSummary> history = new ArrayList<>();
        for (String row : rows) {
            String[] ids = row.split(" ");
            history.add(new VersionSummary(id(ids[0]), "any", null, null, 0, false, null,
                    ids.length > 1 ? id(ids[1]) : null, ids.length > 2 ? id(ids[2]) : null, List.of()));
        }
        return new MergeBase().with(history);
    }

    private static VersionId id(String id) {
        return VersionId.of(id);
    }
}
