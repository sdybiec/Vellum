package com.humanfactor.emf.repository.api;

/**
 * An update was refused because the project's metamodel was upgraded after the version the client is based on (design
 * note {@code clients-across-a-model-upgrade.md}).
 *
 * <p>An upgrade writes the project's new state as a version with no operations, so there are no changes that lead from
 * the client's version to the head, and the ones before and after the upgrade name different features. Sending them
 * would leave the replica showing old data at the head's version number, which is what happened before this type existed.
 *
 * <h2>What to do</h2>
 * Check the project out again. Nothing changed on the client: its replica, base version and pending edits are as they
 * were, so edits can still be read, but not committed to this project. Updating again is refused again, and waiting does
 * not help.
 *
 * <p>Not a {@link CommitRejectedException}: a stale base is cured by the update this refuses, and metamodel skew says the
 * application is the wrong version, while an application of the right version with an old copy is refused here too.
 *
 * <p>{@link #metamodelId()} is the metamodel the project has now, so a client can say whether its application knows it. The
 * message names both metamodels, for people: its wording may change.
 */
public final class ModelUpgradedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** Null when the server did not say. */
    private final String metamodelId;

    public ModelUpgradedException(String message) {
        this(message, null);
    }

    /** @param metamodelId the metamodel the project has now, or null when it is not known */
    public ModelUpgradedException(String message, String metamodelId) {
        super(message);
        this.metamodelId = metamodelId;
    }

    /**
     * The id of the metamodel the project was upgraded to, or null when the server is older than 1.9.0 and did not send it;
     * {@link MetamodelEndpoint#metamodelOf} answers then.
     */
    public String metamodelId() {
        return metamodelId;
    }

    /** The refusal for a client based on {@code base}, stored under {@code from}, of a project now under {@code to}. */
    public static ModelUpgradedException of(String projectId, String base, String from, String to) {
        return new ModelUpgradedException("cannot update " + projectId + " from " + base + ": the project was upgraded from"
                + " metamodel '" + from + "' to '" + to + "' since then. Updating again will not help -- check the project"
                + " out again.", to);
    }
}
