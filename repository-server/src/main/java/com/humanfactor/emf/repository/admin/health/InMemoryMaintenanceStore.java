package com.humanfactor.emf.repository.admin.health;

import com.humanfactor.emf.repository.api.admin.ProjectMaintenance;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentSkipListMap;

/** The single-JVM {@link MaintenanceStore}, for a node without a database. */
public final class InMemoryMaintenanceStore implements MaintenanceStore {

    private final ConcurrentSkipListMap<String, ProjectMaintenance> closed = new ConcurrentSkipListMap<>();

    @Override
    public boolean enter(ProjectMaintenance entry) {
        return closed.putIfAbsent(entry.projectId(), entry) == null;
    }

    @Override
    public boolean exit(String projectId) {
        return closed.remove(projectId) != null;
    }

    @Override
    public Optional<ProjectMaintenance> find(String projectId) {
        return Optional.ofNullable(closed.get(projectId));
    }

    @Override
    public List<ProjectMaintenance> list() {
        return List.copyOf(closed.values());
    }
}
