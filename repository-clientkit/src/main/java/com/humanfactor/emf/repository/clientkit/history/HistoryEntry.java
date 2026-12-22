package com.humanfactor.emf.repository.clientkit.history;

import com.humanfactor.emf.repository.version.VersionId;
import java.time.Instant;
import java.util.List;

/**
 * One version in the history graph (drill-down {@code vellum-rcp-history-browser.md}). Enriches the wire
 * {@code VersionSummary} (id, branch, author, message, operations, hasSnapshot) with the <em>topology</em> the
 * drill-down flags as the additive server extension M7 needs — {@code previous}, {@code mergedFrom}, and
 * {@code tags} — so the client can draw parent/merge edges and tag lanes without extra round-trips.
 *
 * @param id         the version id
 * @param branch     the branch this version is on
 * @param author     the author the client wrote into the commit's log message — the client's claim, not the
 *                   server's; see {@code committedBy}
 * @param message    the log message
 * @param operations number of operations in the change package
 * @param hasSnapshot whether the server holds a materialized snapshot at this version
 * @param previous   the parent version, or {@code null} for the root (topology extension)
 * @param mergedFrom the other parent when this version is a cross-branch merge, else {@code null} (topology extension)
 * @param tags       named tags on this version (topology extension)
 * @param time       when the version was committed, or {@code null} if the server sent none
 * @param metamodel  the id of the metamodel this version was stored under, or {@code null} when unknown — see
 *                   {@code VersionSummary} for what a null means and why it is not the project's current one
 * @param committedBy the username the server authenticated for the commit, or {@code null} when unknown (a version
 *                   from before the server recorded it, or a server older than the field) — see
 *                   {@code VersionSummary}
 */
public record HistoryEntry(VersionId id, String branch, String author, String message,
                           int operations, boolean hasSnapshot,
                           VersionId previous, VersionId mergedFrom, List<String> tags,
                           Instant time, String metamodel, String committedBy) {

    public HistoryEntry {
        tags = tags == null ? List.of() : List.copyOf(tags);
    }

    /** An entry without a commit time, as before the field. */
    public HistoryEntry(VersionId id, String branch, String author, String message, int operations,
                        boolean hasSnapshot, VersionId previous, VersionId mergedFrom, List<String> tags) {
        this(id, branch, author, message, operations, hasSnapshot, previous, mergedFrom, tags, null, null, null);
    }

    /** An entry without a metamodel, as before the field. */
    public HistoryEntry(VersionId id, String branch, String author, String message, int operations,
                        boolean hasSnapshot, VersionId previous, VersionId mergedFrom, List<String> tags,
                        Instant time) {
        this(id, branch, author, message, operations, hasSnapshot, previous, mergedFrom, tags, time, null, null);
    }

    /** An entry without a committer, as before the field. */
    public HistoryEntry(VersionId id, String branch, String author, String message, int operations,
                        boolean hasSnapshot, VersionId previous, VersionId mergedFrom, List<String> tags,
                        Instant time, String metamodel) {
        this(id, branch, author, message, operations, hasSnapshot, previous, mergedFrom, tags, time, metamodel,
                null);
    }

    /**
     * Who to show as having committed this version: the server-recorded {@link #committedBy} when there is one,
     * else the client-written {@link #author}, which for such a row is only what the client said.
     */
    public String committer() {
        return committedBy != null ? committedBy : author;
    }

    /** The root version has no parent. */
    public boolean isRoot() {
        return previous == null;
    }

    /** A cross-branch merge has a second parent. */
    public boolean isMerge() {
        return mergedFrom != null;
    }

    public boolean isTagged() {
        return !tags.isEmpty();
    }
}
