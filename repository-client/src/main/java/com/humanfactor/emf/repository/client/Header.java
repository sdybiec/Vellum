package com.humanfactor.emf.repository.client;

import com.humanfactor.emf.repository.version.VersionId;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Small text sidecar recording a {@link ProjectSpace}'s identity, base version, and the durable
 * idempotency token for the current pending batch (spec §14.2, §14.3), stored alongside the durable
 * pending log. Format: three lines — {@code projectId}, {@code baseVersion} (empty = none yet), and
 * {@code commitToken} (empty = none) — and a fourth only while a merge of another branch waits to be committed: the
 * version it merged. A legacy two-line header reads back with no token.
 */
@com.humanfactor.emf.repository.GwtIncompatible // filesystem impl — stripped from the browser transpile
final class Header {

    final String projectId;
    final VersionId baseVersion;
    final String commitToken; // null = no in-flight commit token

    final VersionId mergedFrom; // null = no merge waits to be committed

    private Header(String projectId, VersionId baseVersion, String commitToken, VersionId mergedFrom) {
        this.projectId = projectId;
        this.baseVersion = baseVersion;
        this.commitToken = commitToken;
        this.mergedFrom = mergedFrom;
    }

    static void write(Path file, String projectId, VersionId baseVersion, String commitToken, VersionId mergedFrom)
            throws IOException {
        String base = baseVersion == null ? "" : baseVersion.value();
        String token = commitToken == null ? "" : commitToken;
        Files.write(file, mergedFrom == null ? List.of(projectId, base, token)
                : List.of(projectId, base, token, mergedFrom.value()), StandardCharsets.UTF_8);
    }

    static Header read(Path file) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        String projectId = lines.isEmpty() ? "" : lines.get(0);
        String base = lines.size() > 1 ? lines.get(1) : "";
        String token = lines.size() > 2 ? lines.get(2) : "";
        String merged = lines.size() > 3 ? lines.get(3) : "";
        VersionId baseVersion = base.isEmpty() ? null : VersionId.of(base);
        return new Header(projectId, baseVersion, token.isEmpty() ? null : token,
                merged.isEmpty() ? null : VersionId.of(merged));
    }
}
