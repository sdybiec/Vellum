package com.humanfactor.emf.repository.version;

import com.humanfactor.emf.repository.transport.VersionSummary;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Where two branches last met: the version a merge of one into the other starts from (spec §6).
 *
 * <p>A merge commit names the version it merged as a second parent, and that counts here. After {@code trunk} has merged
 * {@code draft}, both hold everything {@code draft} had then, so the next merge between them, in either direction, brings
 * in only what is newer. The fork point would bring the first merge's changes in again, as conflicts with themselves.
 */
public final class MergeBase {

    /** The versions known, whichever branch each was made on. */
    private final Map<VersionId, VersionSummary> versions = new LinkedHashMap<>();

    /** Adds a branch's history, as {@code history} lists it. */
    public MergeBase with(List<VersionSummary> history) {
        for (VersionSummary version : history) {
            versions.put(version.id(), version);
        }
        return this;
    }

    /**
     * Whether a version merged from a branch not added yet has to be looked up before {@link #of} can be asked: such a
     * version's own ancestors are in that branch's history.
     */
    public boolean isMissingVersions() {
        for (VersionSummary version : versions.values()) {
            if (version.mergedFrom() != null && !versions.containsKey(version.mergedFrom())) {
                return true;
            }
        }
        return false;
    }

    /**
     * The newest version both hold all of, or empty when they share none.
     *
     * <p>Two branches that have each merged the other can have met in two versions, neither of which holds the other. One
     * on {@code theirs}' own chain is then chosen, because what they did since is a run of their commits; what was
     * settled in the other version may be asked about again.
     *
     * @param ours   the versions one side holds: what it is based on, and a version merged but not committed yet
     * @param theirs the other side's
     */
    public Optional<VersionId> of(List<VersionId> ours, VersionId theirs) {
        Set<VersionId> held = new LinkedHashSet<>();
        for (VersionId version : ours) {
            held.addAll(ancestors(version));
        }
        List<VersionId> shared = new ArrayList<>();
        for (VersionId version : ancestors(theirs)) {
            if (held.contains(version)) {
                shared.add(version);
            }
        }
        List<VersionId> newest = new ArrayList<>(shared);
        for (VersionId version : shared) {
            if (newest.contains(version)) {
                Set<VersionId> older = ancestors(version);
                older.remove(version);
                newest.removeAll(older);
            }
        }
        if (newest.isEmpty()) {
            return Optional.empty();
        }
        for (VersionId version : chain(theirs)) {
            if (newest.contains(version)) {
                return Optional.of(version);
            }
        }
        return Optional.of(newest.get(0));
    }

    /** Whether {@code head} was made from {@code version}, by commits or merges, or is it. */
    public boolean holds(VersionId head, VersionId version) {
        return ancestors(head).contains(version);
    }

    /** Whether {@code version} is {@code head}, or on the run of commits that leads to it. */
    public boolean isOnChainOf(VersionId version, VersionId head) {
        return chain(head).contains(version);
    }

    /** {@code head} and what it was committed on, newest first. */
    private List<VersionId> chain(VersionId head) {
        List<VersionId> chain = new ArrayList<>();
        for (VersionSummary at = versions.get(head); at != null; at = versions.get(at.previous())) {
            chain.add(at.id());
        }
        return chain;
    }

    /** {@code version} and everything it was made from, by commit or by merge, nearest first. */
    private Set<VersionId> ancestors(VersionId version) {
        Set<VersionId> found = new LinkedHashSet<>();
        Deque<VersionId> toDo = new ArrayDeque<>();
        toDo.add(version);
        while (!toDo.isEmpty()) {
            VersionId at = toDo.remove();
            VersionSummary known = versions.get(at);
            if (known == null || !found.add(at)) {
                continue;
            }
            if (known.previous() != null) {
                toDo.add(known.previous());
            }
            if (known.mergedFrom() != null) {
                toDo.add(known.mergedFrom());
            }
        }
        return found;
    }
}
