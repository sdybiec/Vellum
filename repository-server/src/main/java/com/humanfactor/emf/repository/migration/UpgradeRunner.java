package com.humanfactor.emf.repository.migration;

import com.humanfactor.emf.repository.admin.audit.AuditLog;
import com.humanfactor.emf.repository.admin.health.MaintenanceMode;
import com.humanfactor.emf.repository.admin.job.CampaignRunner;
import com.humanfactor.emf.repository.admin.job.JobStore;
import com.humanfactor.emf.repository.api.admin.AuditEvent;
import com.humanfactor.emf.repository.api.admin.Job;
import com.humanfactor.emf.repository.api.admin.JobStatus;
import com.humanfactor.emf.repository.api.admin.ProjectMaintenance;
import com.humanfactor.emf.repository.api.admin.UpgradePreview;
import com.humanfactor.emf.repository.api.backup.IntegrityReport;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.persistence.PersistenceProvider;
import com.humanfactor.emf.repository.server.persistence.StoreBackup;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

/**
 * Runs a model upgrade over projects the way an operator should: close them all to changes, back the store up and read the
 * backup back, upgrade each project whole, and open each again. In the background, as a {@link Job}: an upgrade of a large
 * store outlasts any request.
 *
 * <p>A project the upgrade fails on before writing to it is opened again as it was. One left with some branches across and
 * some not stays closed, because clients would find two models in it. So does every project of a run whose node died. In both
 * cases running the same upgrade again carries on from there and opens them.
 */
public final class UpgradeRunner {

    /** What a closed project's entry says closed it, so a later run of the same upgrade knows it may open it. */
    private static final String CLOSED_BY = "upgrade ";

    private final RepositoryService repository;
    private final MaintenanceMode maintenance;
    private final ProjectUpgrader upgrader;
    private final CampaignRunner campaigns;
    private final JobStore jobs;
    private final AuditLog audit;
    private final StoreBackup backup;
    private final PersistenceProvider store;
    private final Path backupDir;
    private final Executor executor;

    /** @param backupDir where backups go; null when the node was given no such directory */
    public UpgradeRunner(RepositoryService repository, MaintenanceMode maintenance, ProjectUpgrader upgrader,
                         CampaignRunner campaigns, JobStore jobs, AuditLog audit, StoreBackup backup,
                         PersistenceProvider store, Path backupDir) {
        this(repository, maintenance, upgrader, campaigns, jobs, audit, backup, store, backupDir,
                // One at a time on a node: two would compete for the same projects and the same disk.
                Executors.newSingleThreadExecutor(run -> {
                    Thread thread = new Thread(run, "vellum-upgrade");
                    thread.setDaemon(true);
                    return thread;
                }));
    }

    UpgradeRunner(RepositoryService repository, MaintenanceMode maintenance, ProjectUpgrader upgrader,
                  CampaignRunner campaigns, JobStore jobs, AuditLog audit, StoreBackup backup,
                  PersistenceProvider store, Path backupDir, Executor executor) {
        this.repository = repository;
        this.maintenance = maintenance;
        this.upgrader = upgrader;
        this.campaigns = campaigns;
        this.jobs = jobs;
        this.audit = audit;
        this.backup = backup;
        this.store = store;
        this.backupDir = backupDir;
        this.executor = executor;
    }

    /** What the upgrade would do. Writes nothing and closes nothing. {@code projects} null means all that need it. */
    public List<UpgradePreview> preview(MigrationStrategy strategy, List<String> projects) {
        return selected(strategy, projects).stream().map(p -> upgrader.preview(p, strategy)).toList();
    }

    /**
     * Starts the upgrade, and returns its job at once.
     *
     * @param projects   those to upgrade; null means every project under the metamodel the strategy upgrades from
     * @param withBackup whether to back the whole store up first. Only an operator with a backup of their own should say no
     * @param operator   who asked
     * @throws IllegalArgumentException when there is nothing to upgrade, a project does not exist, or a backup is wanted
     *                                  and this node has nowhere to put one
     */
    public Job start(String name, MigrationStrategy strategy, List<String> projects, boolean withBackup, String operator) {
        List<String> items = selected(strategy, projects);
        if (items.isEmpty()) {
            throw new IllegalArgumentException("no project needs the migration " + name);
        }
        if (withBackup && backupDir == null) {
            throw new IllegalArgumentException("there is nowhere to put the backup: set vellum.backup.dir, or say that the "
                    + "upgrade should run without one");
        }
        String jobId = "upgrade-" + java.util.UUID.randomUUID();
        jobs.create(Job.pending(jobId, "upgrade:" + name, items.size() == 1 ? items.get(0) : "<" + items.size() + " projects>",
                items.size()));
        executor.execute(() -> run(jobId, name, strategy, items, withBackup, operator));
        return jobs.find(jobId);
    }

    private void run(String jobId, String name, MigrationStrategy strategy, List<String> items, boolean withBackup,
                     String operator) {
        List<String> closed = new ArrayList<>();
        try {
            for (String project : items) {
                if (close(project, name, operator)) {
                    closed.add(project);
                }
            }
            if (withBackup) {
                Path file = backUp(jobId);
                record(operator, "upgrade-backup", jobId, "file=" + file.getFileName() + " verified");
            }
            campaigns.run(jobId, items, project -> {
                LogMessage log = new LogMessage(operator, Instant.now(), "upgrade " + name);
                String versions = upgrader.upgrade(project, strategy, log, operator).entrySet().stream()
                        .map(e -> e.getKey() + "=" + e.getValue().id().value()).collect(Collectors.joining(" "));
                record(operator, "upgrade", project, "migration=" + name + (versions.isEmpty() ? " nothing left" : " " + versions));
            });
        } catch (Exception | LinkageError e) {
            jobs.finish(jobId, JobStatus.FAILED, "stopped: " + message(e));
            record(operator, "upgrade-failed", jobId, "migration=" + name + " " + message(e));
        } finally {
            for (String project : closed) {
                open(project, strategy, operator);
            }
        }
    }

    /** Closes the project; returns whether opening it again is this run's business. An operator's own closure is not. */
    private boolean close(String project, String name, String operator) {
        if (repository.enterMaintenance(project, CLOSED_BY + name + " by " + operator, "its model is being upgraded")) {
            return true;
        }
        return maintenance.find(project).map(ProjectMaintenance::enteredBy)
                .filter(by -> by.startsWith(CLOSED_BY + name + " ")).isPresent(); // an earlier run of this upgrade
    }

    private void open(String project, MigrationStrategy strategy, String operator) {
        try {
            if (upgrader.halfDone(project, strategy)) {
                record(operator, "maintenance-kept", project, "some of its branches are upgraded and some are not; run the "
                        + "upgrade again to finish it");
            } else {
                repository.exitMaintenance(project);
            }
        } catch (RuntimeException e) {
            // Closed is the safe way to be wrong. The entry is there for an operator to see and lift.
            record(operator, "maintenance-kept", project, message(e));
        }
    }

    /** Writes the store to a new file in the backup directory and reads it back. Leaves no file it did not verify. */
    private Path backUp(String jobId) throws IOException {
        Files.createDirectories(backupDir);
        Path file = backupDir.resolve("before-" + jobId + ".vellum-backup");
        Path partial = backupDir.resolve(file.getFileName() + ".partial");
        try {
            List<String> skipped;
            try (OutputStream out = Files.newOutputStream(partial)) {
                skipped = backup.backup(store, out);
            }
            if (!skipped.isEmpty()) {
                throw new IOException("the backup left out " + skipped);
            }
            IntegrityReport report;
            try (InputStream in = Files.newInputStream(partial)) {
                report = backup.verify(in);
            }
            if (!report.ok()) {
                throw new IOException("the backup does not read back: " + report.problems());
            }
            return Files.move(partial, file, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(partial);
        }
    }

    private List<String> selected(MigrationStrategy strategy, List<String> projects) {
        if (projects == null) {
            return upgrader.projectsToUpgrade(strategy);
        }
        for (String project : projects) {
            if (!store.hasProject(project)) {
                throw new IllegalArgumentException("no such project: " + project);
            }
        }
        return projects.stream().distinct().toList();
    }

    private void record(String operator, String action, String target, String detail) {
        audit.record(new AuditEvent(operator, System.currentTimeMillis(), action, target, detail));
    }

    private static String message(Throwable t) {
        return t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
    }
}
