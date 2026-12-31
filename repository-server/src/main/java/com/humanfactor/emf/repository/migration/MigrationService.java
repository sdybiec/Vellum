package com.humanfactor.emf.repository.migration;

import com.humanfactor.emf.repository.admin.health.MaintenanceMode;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.server.VersioningEngine;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;

/**
 * Runs metamodel migration under maintenance mode (spec §13.4): resolves the branch head,
 * applies the {@link MigrationStrategy}, and re-baselines — writing a fresh snapshot in
 * the migrated form while older history is retained read-only.
 *
 * <p>When the strategy names the metamodel it migrates to, the project then records that id, so clients
 * declaring the new metamodel can commit and clients still declaring the old one are refused as metamodel skew.
 * The stored metamodel file is replaced by the strategy's, or cleared when it supplies none: the old file
 * describes a metamodel the project is no longer under.
 *
 * <p>Each side of the cut keeps the metamodel it was stored under: the re-baseline is recorded under the target, and
 * every version before it that had none recorded is recorded under the metamodel being migrated from, so a history
 * row can tell a client which metamodel an older version needs ({@code VersionSummary#metamodel}).
 *
 * <p>Maintenance mode stops commits only when the repository service was given it. A commit that lands between reading the head and re-baselining
 * makes the migration fail with nothing written, rather than being dropped; run it again.
 */
public final class MigrationService {

    private final VersioningEngine engine;
    private final MaintenanceMode maintenance;

    public MigrationService(VersioningEngine engine, MaintenanceMode maintenance) {
        this.engine = engine;
        this.maintenance = maintenance;
    }

    public Version migrate(String projectId, String branchName, MigrationStrategy strategy, LogMessage log) {
        return migrate(projectId, branchName, strategy, log, null);
    }

    /**
     * As {@link #migrate(String, String, MigrationStrategy, LogMessage)}, recording {@code committedBy} — the
     * authenticated operator who ran it — as the re-baseline's committer. {@code null} records none.
     */
    public Version migrate(String projectId, String branchName, MigrationStrategy strategy, LogMessage log,
                           String committedBy) {
        if (!maintenance.isInMaintenance(projectId)) {
            throw new IllegalStateException("migration requires the project to be in maintenance mode");
        }
        // The head is read once: a store may hand out a live Branch whose head() moves with later commits.
        VersionId from = engine.requireBranch(projectId, branchName).head();
        Project head = engine.resolve(projectId, from);
        ProjectUpgrader.refuseSeveralMetamodels(head);
        Project migrated = strategy.migrate(head);
        Version version = engine.reBaseline(projectId, branchName, from, migrated, log,
                strategy.targetMetamodelId().orElse(null));
        strategy.targetMetamodelId().ifPresent(id -> {
            engine.provider().setMetamodel(projectId, id);
            engine.provider().setMetamodelContent(projectId, strategy.targetMetamodelContent().orElse(null));
        });
        engine.recordCommitter(projectId, version.id(), committedBy);
        return version;
    }
}
