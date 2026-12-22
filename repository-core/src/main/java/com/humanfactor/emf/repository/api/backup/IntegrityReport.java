package com.humanfactor.emf.repository.api.backup;

import java.util.List;

/**
 * The outcome of an integrity scan of a store or a backup archive: the {@link IntegrityProblem}s found,
 * {@link #ok()} iff none (PROD-05). Part of the client↔server contract — the operator client reconstructs it
 * from a verify response — so it lives in {@code api.backup} rather than nested in the server-side
 * {@code IntegrityVerifier} that produces it.
 */
public record IntegrityReport(List<IntegrityProblem> problems, List<String> notes) {

    /**
     * {@code notes} are operator-facing statements about what was scanned that are not problems — for a backup
     * archive, for instance, that it carries no ACL grants because it was written before archives carried them.
     * They never affect {@link #ok()}.
     */
    public IntegrityReport {
        problems = problems == null ? List.of() : List.copyOf(problems);
        notes = notes == null ? List.of() : List.copyOf(notes);
    }

    /** A report with no notes, as before they existed. */
    public IntegrityReport(List<IntegrityProblem> problems) {
        this(problems, List.of());
    }

    public boolean ok() {
        return problems.isEmpty();
    }
}
