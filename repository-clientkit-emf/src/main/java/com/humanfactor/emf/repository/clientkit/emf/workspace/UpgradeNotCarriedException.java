package com.humanfactor.emf.repository.clientkit.emf.workspace;

import java.util.Objects;

/**
 * {@link EmfWorkspace#carryAcrossUpgrade} could not bring a copy's uncommitted edits to the upgraded project. The copy and
 * the project are as they were, so the edits can still be opened with {@link EmfWorkspace#openKept} under the old model.
 */
public final class UpgradeNotCarriedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** Why the edits could not be carried. */
    public enum Reason {
        /** The server's history is not the one the copy was kept from, or it cannot say. */
        DIFFERENT_HISTORY,
        /** The project was not upgraded since the copy's version. An ordinary {@code resume} is what the copy needs. */
        NOT_UPGRADED,
        /** The project was upgraded more than once since, or to another metamodel than the one asked for. */
        NOT_THIS_UPGRADE,
        /**
         * The edits conflict with changes other users committed before the upgrade, and the merge policy decided neither
         * way. A policy that decides, such as {@code PreferLocalPolicy}, carries them.
         */
        CONFLICT,
        /**
         * This client's upgrade does not make of the version before the upgrade what the server's made of it, so what it
         * makes of the edits cannot be trusted either. Two versions of the upgrade, or one that gives an element it
         * creates a different id each time.
         */
        UPGRADES_DIFFER
    }

    private final Reason reason;

    UpgradeNotCarriedException(Reason reason, String message) {
        super(message);
        this.reason = Objects.requireNonNull(reason, "reason");
    }

    public Reason reason() {
        return reason;
    }
}
