package com.humanfactor.emf.repository.admin.health;

import com.humanfactor.emf.repository.api.admin.ProjectMaintenance;
import com.humanfactor.emf.repository.server.persistence.VellumSchema;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The fleet-shared {@link MaintenanceStore}: one row per closed project in {@code project_maintenance}. A project closed on
 * one node is closed on all of them, and stays closed over a restart, which is what a half-finished upgrade needs.
 */
public final class JdbcMaintenanceStore implements MaintenanceStore {

    private static final String COLUMNS = "project, reason, entered_by, entered_at";

    private final DataSource dataSource;

    public JdbcMaintenanceStore(DataSource dataSource) {
        this.dataSource = dataSource;
        VellumSchema.ensure(dataSource, "project_maintenance");
    }

    @Override
    public boolean enter(ProjectMaintenance entry) {
        if (find(entry.projectId()).isPresent()) {
            return false;
        }
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO project_maintenance (" + COLUMNS + ") VALUES (?, ?, ?, ?)")) {
            ps.setString(1, entry.projectId());
            ps.setString(2, entry.reason());
            ps.setString(3, entry.enteredBy());
            ps.setLong(4, entry.enteredAt());
            ps.executeUpdate();
            return true;
        } catch (SQLException e) {
            // Two nodes closing one project: the primary key lets one in, and the other finds it closed.
            if (find(entry.projectId()).isPresent()) {
                return false;
            }
            throw new IllegalStateException("closing " + entry.projectId() + " for maintenance failed", e);
        }
    }

    @Override
    public boolean exit(String projectId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("DELETE FROM project_maintenance WHERE project = ?")) {
            ps.setString(1, projectId);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IllegalStateException("opening " + projectId + " after maintenance failed", e);
        }
    }

    @Override
    public Optional<ProjectMaintenance> find(String projectId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT " + COLUMNS + " FROM project_maintenance WHERE project = ?")) {
            ps.setString(1, projectId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(entry(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("reading the maintenance of " + projectId + " failed", e);
        }
    }

    @Override
    public List<ProjectMaintenance> list() {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT " + COLUMNS + " FROM project_maintenance ORDER BY project");
             ResultSet rs = ps.executeQuery()) {
            List<ProjectMaintenance> entries = new ArrayList<>();
            while (rs.next()) {
                entries.add(entry(rs));
            }
            return entries;
        } catch (SQLException e) {
            throw new IllegalStateException("listing the projects in maintenance failed", e);
        }
    }

    private static ProjectMaintenance entry(ResultSet rs) throws SQLException {
        return new ProjectMaintenance(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4));
    }
}
