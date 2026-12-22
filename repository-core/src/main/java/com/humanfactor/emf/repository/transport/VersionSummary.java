package com.humanfactor.emf.repository.transport;

import com.humanfactor.emf.repository.version.VersionId;
import java.time.Instant;
import java.util.List;

/**
 * A lightweight history row returned over the wire (spec §6.3): enough to render a history
 * view without shipping the full change package of every version. The client fetches the
 * actual operations on demand via {@code getChanges}. Carries the topology ({@code previous},
 * {@code mergedFrom}) and any named {@code tags} on the version so a history view can draw
 * parent/merge edges and tag lanes without extra round-trips.
 *
 * <p>{@code stateDigest} is the version's state checksum where one exists — option B of
 * {@code docs/design/detecting-model-drift.md} digests where snapshots already land, so a row carries one exactly
 * when {@code hasSnapshot} is true and the blob was written since digests existed. <b>Null is not a mismatch</b>:
 * it means this row cannot answer, and a client that wants an answer for such a version asks the server to
 * compute one rather than reading the blank as agreement.
 *
 * <p>{@code time} is when the version was committed, from its log message, or null for a server that sent none
 * (one older than the field). It is the last component so the constructor without it keeps compiling.
 *
 * <p>{@code metamodel} is the id of the metamodel (ADR 0008) this version's state was stored under: the project's
 * recorded metamodel when the version was written, and for a migration's re-baseline the metamodel it migrated
 * to. It is what lets a client open a version from before a migration under the metamodel it was written in and
 * upgrade it, rather than reading old state as if it were current. <b>Null means unknown, not "the project's
 * current metamodel"</b>: the server recorded none, because the version was written by a server older than the
 * field (and no later migration of the project recorded the one it migrated from), by an older node of a mixed
 * fleet, or in a project that records no metamodel at all, or because the server itself is older than the field.
 * A client that falls back to the current metamodel for a null row is guessing, and should say so.
 */
public record VersionSummary(VersionId id, String branch, String author, String message,
                             int operations, boolean hasSnapshot, String stateDigest,
                             VersionId previous, VersionId mergedFrom, List<String> tags,
                             Instant time, String metamodel) {

    public VersionSummary {
        tags = tags == null ? List.of() : List.copyOf(tags);
    }

    /** A row without a commit time, as servers before the field sent. */
    public VersionSummary(VersionId id, String branch, String author, String message, int operations,
                          boolean hasSnapshot, String stateDigest, VersionId previous, VersionId mergedFrom,
                          List<String> tags) {
        this(id, branch, author, message, operations, hasSnapshot, stateDigest, previous, mergedFrom, tags, null,
                null);
    }

    /** A row without a metamodel, as servers before the field (1.2.x) sent. */
    public VersionSummary(VersionId id, String branch, String author, String message, int operations,
                          boolean hasSnapshot, String stateDigest, VersionId previous, VersionId mergedFrom,
                          List<String> tags, Instant time) {
        this(id, branch, author, message, operations, hasSnapshot, stateDigest, previous, mergedFrom, tags, time,
                null);
    }

    /** The root version has no parent. */
    public boolean isRoot() {
        return previous == null;
    }

    /** A cross-branch merge has a second parent. */
    public boolean isMerge() {
        return mergedFrom != null;
    }

    /** Whether this row can be compared against a local digest at all. */
    public boolean hasStateDigest() {
        return stateDigest != null;
    }

    /** Whether this version carries at least one named tag. */
    public boolean isTagged() {
        return !tags.isEmpty();
    }
}
