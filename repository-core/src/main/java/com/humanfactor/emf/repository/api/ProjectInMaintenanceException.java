package com.humanfactor.emf.repository.api;

/**
 * Refuses a change to a project an operator has closed for maintenance, for a model upgrade say. Reading it goes on
 * working. Nothing is wrong with the change or with the client's copy, which is left as it was: the same request
 * succeeds once the project is open again, unless the maintenance changed the project, which the next update then says.
 *
 * <p>Not a {@link CommitRejectedException}: updating and retrying at once, which those call for, only repeats the refusal
 * until the caller gives up. On the wire it is a 503 with {@code X-Vellum-Unavailable: maintenance}, so a client older than
 * this type stops at once, too, and shows the message.
 *
 * <p>{@link #reason()} is what the operator wrote, for a client with words of its own for the rest. The message contains it, but
 * its wording may change.
 */
public final class ProjectInMaintenanceException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** Null when there is none, or the server did not say. */
    private final String reason;

    public ProjectInMaintenanceException(String message) {
        this(message, null);
    }

    /** @param reason what the operator wrote when closing the project; null or blank when nothing is known */
    public ProjectInMaintenanceException(String message, String reason) {
        super(message);
        this.reason = reason == null || reason.isBlank() ? null : reason;
    }

    /**
     * Why the project is closed, as the operator wrote it, or null when no reason was given. Also null when the server is
     * older than 1.10.0 and did not send it.
     */
    public String reason() {
        return reason;
    }

    /** The refusal for {@code projectId}, closed for {@code reason} (may be empty). */
    public static ProjectInMaintenanceException of(String projectId, String reason) {
        return new ProjectInMaintenanceException("project " + projectId + " is closed for maintenance"
                + (reason == null || reason.isBlank() ? "" : " (" + reason + ")")
                + ". Nothing was changed; your edits are kept, try again later.", reason);
    }
}
