package com.humanfactor.emf.repository.api;

/**
 * Refuses a change to a project an operator has closed for maintenance, for a model upgrade say. Reading it goes on
 * working. Nothing is wrong with the change or with the client's copy, which is left as it was: the same request
 * succeeds once the project is open again, unless the maintenance changed the project, which the next update then says.
 *
 * <p>Not a {@link CommitRejectedException}: updating and retrying at once, which those call for, only repeats the refusal
 * until the caller gives up. On the wire it is a 503 with {@code X-Vellum-Unavailable: maintenance}, so a client older than
 * this type stops at once, too, and shows the message.
 */
public final class ProjectInMaintenanceException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public ProjectInMaintenanceException(String message) {
        super(message);
    }

    /** The refusal for {@code projectId}, closed for {@code reason} (may be empty). */
    public static ProjectInMaintenanceException of(String projectId, String reason) {
        return new ProjectInMaintenanceException("project " + projectId + " is closed for maintenance"
                + (reason == null || reason.isBlank() ? "" : " (" + reason + ")")
                + ". Nothing was changed; your edits are kept, try again later.");
    }
}
