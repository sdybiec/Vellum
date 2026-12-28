package com.humanfactor.emf.repository.server.tag;

import com.humanfactor.emf.repository.version.VersionId;
import java.util.Map;

/**
 * Stores named version tags per project (spec §6.3 history view / drill-down {@code vellum-rcp-history-browser.md}):
 * a human label — {@code "v1.0"}, {@code "release"} — bound to a {@link VersionId}. A tag name is unique within a
 * project; re-tagging an existing name moves it to the new version (like {@code git tag -f}).
 *
 * <p>{@link JdbcTagStore} is the durable, fleet-shared implementation and is what {@code ServerLauncher} wires
 * whenever a datasource is configured; {@link InMemoryTagStore} is the default for an embedded node with no
 * database, where node-local and in-heap is the whole deployment.
 *
 * <p>This javadoc said, for a long time, that "a deployment swaps in a durable implementation" — while no
 * durable implementation existed, the schema had no table for one to write to, and nothing in the launcher
 * called {@code withTagStore}. A seam is not a durability story on its own. Tags are the third store to have
 * been an in-heap map behind a promise like that, after the fleet lock/token pair and the tenant lifecycle's
 * status; {@code DurableStoreCoverageTest} now asks the question of every store instead of waiting for someone
 * to notice.
 */
public interface TagStore {

    /** Binds {@code name} to {@code version} in {@code projectId}, moving the tag if the name already exists. */
    void tag(String projectId, String name, VersionId version);

    /** Removes the tag {@code name} from {@code projectId}; returns {@code true} if a tag was removed. */
    boolean removeTag(String projectId, String name);

    /** The tags of {@code projectId} as an immutable {@code name → version} map (empty if none). */
    Map<String, VersionId> tags(String projectId);

    /** Removes every tag of {@code projectId}, because the project they name versions of is gone. */
    default void removeAll(String projectId) {
        for (String name : tags(projectId).keySet()) {
            removeTag(projectId, name);
        }
    }
}
