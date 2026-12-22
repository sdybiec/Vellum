package com.humanfactor.emf.repository.transport;

import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the {@link VersionSummary} rows a history listing is made of, from the stored versions and the
 * project's tags.
 *
 * <p>One definition, because there are now two transports that answer "what is this project's history" and a
 * summary row is a contract rather than each transport's private rendering. The interesting part is not the
 * field copying but what a summary <em>omits</em>: a {@link Version} holds its whole {@link ChangePackage} and
 * any materialised {@code Snapshot}, so a listing built by shipping versions ships every operation in the
 * project's history to answer a question about ids and authors. The JSON route never did that because it
 * rendered fields by hand; a binary transport returning the domain object gets it wrong silently, and only a
 * payload measurement — or this type — would say so.
 */
public final class VersionSummaries {

    private VersionSummaries() {
    }

    /**
     * Summarises {@code history}, attaching each version's tag names from {@code tags} (a project's
     * {@code name → version} map, which this inverts).
     */
    public static List<VersionSummary> from(List<Version> history, Map<String, VersionId> tags) {
        return from(history, tags, Map.of());
    }

    /**
     * As {@link #from(List, Map)}, also attaching the metamodel each version was stored under from
     * {@code metamodels} ({@code version id → metamodel id}, as the server recorded them). A version the map does
     * not name gets a null metamodel, which {@link VersionSummary} defines as unknown.
     */
    public static List<VersionSummary> from(List<Version> history, Map<String, VersionId> tags,
                                            Map<String, String> metamodels) {
        return from(history, tags, metamodels, Map.of());
    }

    /**
     * As {@link #from(List, Map, Map)}, also attaching who committed each version from {@code committers}
     * ({@code version id → authenticated username}, as the server recorded them). A version the map does not name
     * gets a null {@code committedBy}, which {@link VersionSummary} defines as unknown — never the log's author.
     */
    public static List<VersionSummary> from(List<Version> history, Map<String, VersionId> tags,
                                            Map<String, String> metamodels, Map<String, String> committers) {
        Map<String, List<String>> tagsByVersion = new LinkedHashMap<>();
        for (Map.Entry<String, VersionId> tag : tags.entrySet()) {
            tagsByVersion.computeIfAbsent(tag.getValue().value(), v -> new ArrayList<>()).add(tag.getKey());
        }
        List<VersionSummary> rows = new ArrayList<>(history.size());
        for (Version v : history) {
            ChangePackage cp = v.changePackage();
            LogMessage log = cp == null ? null : cp.logMessage();
            rows.add(new VersionSummary(
                    v.id(), v.branch(),
                    log == null ? null : log.author(),
                    log == null ? null : log.message(),
                    cp == null ? 0 : cp.size(),
                    v.hasSnapshot(), v.stateDigest(),
                    v.previous(), v.mergedFrom(),
                    tagsByVersion.getOrDefault(v.id().value(), List.of()),
                    log == null ? null : log.timestamp(),
                    metamodels.get(v.id().value()),
                    committers.get(v.id().value())));
        }
        return rows;
    }
}
