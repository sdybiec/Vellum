package com.humanfactor.emf.repository.clientkit.emf.follow;

/**
 * The server answered, and has no such project: it never had one, or it was deleted. Only a user who could still have
 * read the project is told so; to anybody else a deleted project is one they may not read.
 */
public final class ProjectNotFoundException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public ProjectNotFoundException(String projectId, Throwable cause) {
        super("the server has no project " + projectId, cause);
    }
}
