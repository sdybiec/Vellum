package com.humanfactor.emf.repository.clientkit.emf.follow;

/**
 * The project is stored under a metamodel that {@link EmfFollower.Builder#accepting} refuses. A follower that already
 * holds a model keeps it.
 */
public final class MetamodelNotAcceptedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final String metamodelId;

    public MetamodelNotAcceptedException(String projectId, String metamodelId) {
        super("project " + projectId + " is stored under metamodel '" + metamodelId + "', which this follower does not accept");
        this.metamodelId = metamodelId;
    }

    /** The id the server has recorded for the project, or null if it recorded none. */
    public String metamodelId() {
        return metamodelId;
    }
}
