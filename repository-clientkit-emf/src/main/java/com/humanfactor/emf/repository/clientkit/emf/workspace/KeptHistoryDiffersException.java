package com.humanfactor.emf.repository.clientkit.emf.workspace;

/**
 * A handle {@linkplain EmfWorkspace#resume resumed} from a kept copy while the server could not be reached, or
 * {@linkplain EmfWorkspace#openKept opened from the copy alone}, then found, when the server first answered, that the server's history at the copy's version is not the one the copy
 * was kept from, or that the server cannot say which it is.
 *
 * <p>Nothing was sent and nothing was changed: the handle's model, with any uncommitted edits, is as it was, and
 * it can still be {@linkplain EmfWorkspaceProject#keepWithPending kept}. It cannot be synchronized, because its
 * edits are expressed against a version this server does not hold. Every later sync verb on the handle asks again
 * and fails the same way while the server says the same.
 */
public final class KeptHistoryDiffersException extends RuntimeException {

    private static final long serialVersionUID = 3482815901772659340L;

    KeptHistoryDiffersException(String projectId, String because) {
        super("'" + projectId + "' was opened from a kept copy without asking the server, and " + because
                + ": nothing was sent, and the copy and its uncommitted edits are unchanged");
    }
}
