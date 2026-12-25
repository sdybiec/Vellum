package com.humanfactor.emf.repository.api.admin;

import java.util.Objects;

/**
 * A project closed to changes for maintenance: who closed it, why, and since when.
 *
 * @param projectId the project
 * @param reason    what its users are told, or an empty string
 * @param enteredBy the operator who closed it, or the operation that did
 * @param enteredAt when, in epoch milliseconds
 */
public record ProjectMaintenance(String projectId, String reason, String enteredBy, long enteredAt) {

    public ProjectMaintenance {
        Objects.requireNonNull(projectId, "projectId");
        reason = reason == null ? "" : reason;
        enteredBy = enteredBy == null ? "" : enteredBy;
    }
}
