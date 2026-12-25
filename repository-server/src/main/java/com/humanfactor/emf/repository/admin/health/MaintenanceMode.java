package com.humanfactor.emf.repository.admin.health;

import com.humanfactor.emf.repository.api.admin.ProjectMaintenance;

import java.util.List;
import java.util.Optional;

/**
 * Tracks which projects are closed to changes for maintenance (spec §13.3, §13.4). Destructive or migration operations
 * require the project to be in maintenance mode.
 *
 * <p>This holds the state; the repository service given it ({@code RepositoryService.withMaintenance}) is what refuses
 * changes. Close a project through {@code RepositoryService.enterMaintenance}, which also waits for a commit that is
 * already being written. Entering it here records the same thing and waits for nothing.
 */
public final class MaintenanceMode {

    private final MaintenanceStore store;

    /** Kept in this JVM. */
    public MaintenanceMode() {
        this(new InMemoryMaintenanceStore());
    }

    /** Kept in {@code store}, which a fleet shares. */
    public MaintenanceMode(MaintenanceStore store) {
        this.store = store;
    }

    public void enter(String projectId) {
        enter(projectId, "", "");
    }

    /** Closes the project; returns whether this call did, and false when it was closed already. */
    public boolean enter(String projectId, String enteredBy, String reason) {
        return store.enter(new ProjectMaintenance(projectId, reason, enteredBy, System.currentTimeMillis()));
    }

    /** Opens the project; returns whether it was closed. */
    public boolean exit(String projectId) {
        return store.exit(projectId);
    }

    public boolean isInMaintenance(String projectId) {
        return find(projectId).isPresent();
    }

    /** Who closed the project and why, when it is closed. */
    public Optional<ProjectMaintenance> find(String projectId) {
        return store.find(projectId);
    }

    /** Every closed project. */
    public List<ProjectMaintenance> list() {
        return store.list();
    }
}
