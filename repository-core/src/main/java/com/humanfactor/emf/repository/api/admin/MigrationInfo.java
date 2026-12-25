package com.humanfactor.emf.repository.api.admin;

/**
 * A model upgrade a node can run.
 *
 * @param name            what an operator calls it
 * @param sourceMetamodel the metamodel id it upgrades from, or null when it does not say, and then the projects to run it on
 *                        have to be named
 * @param targetMetamodel the metamodel id it upgrades to, or null when it does not say, and then only {@code migrate},
 *                        one branch at a time, can run it
 */
public record MigrationInfo(String name, String sourceMetamodel, String targetMetamodel) {
}
