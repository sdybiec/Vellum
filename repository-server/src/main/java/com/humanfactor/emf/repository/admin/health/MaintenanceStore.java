package com.humanfactor.emf.repository.admin.health;

import com.humanfactor.emf.repository.api.admin.ProjectMaintenance;

import java.util.List;
import java.util.Optional;

/** Where {@link MaintenanceMode} keeps which projects are closed: shared by every node of a fleet, or in one JVM. */
public interface MaintenanceStore {

    /** Records {@code entry} unless its project is closed already; returns whether it was recorded. */
    boolean enter(ProjectMaintenance entry);

    /** Opens the project; returns whether it was closed. */
    boolean exit(String projectId);

    /** The project's entry, when it is closed. */
    Optional<ProjectMaintenance> find(String projectId);

    /** Every closed project, by project id. */
    List<ProjectMaintenance> list();
}
