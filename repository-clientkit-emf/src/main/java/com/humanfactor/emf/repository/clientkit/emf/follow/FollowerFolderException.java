package com.humanfactor.emf.repository.clientkit.emf.follow;

/** The folder of {@link EmfFollower.Builder#keptIn} cannot be used: it cannot be written, or another follower has it. */
public final class FollowerFolderException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public FollowerFolderException(String message, Throwable cause) {
        super(message, cause);
    }
}
