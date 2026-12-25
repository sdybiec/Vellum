package com.humanfactor.emf.repository.migration;

import java.util.Map;

/**
 * Supplies model upgrades to a packaged server. Put the jar in its {@code lib} directory, with the implementing class named
 * in {@code META-INF/services/com.humanfactor.emf.repository.migration.MigrationProvider}, and the server registers what it
 * returns when it starts. A program that embeds the server can register them on the node's {@code admin()} instead.
 */
public interface MigrationProvider {

    /** The upgrades, by the name an operator will call each. */
    Map<String, MigrationStrategy> migrations();
}
