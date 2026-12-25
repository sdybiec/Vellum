package com.humanfactor.emf.repository.migration;

import com.humanfactor.emf.repository.model.Project;

/**
 * Metamodel-migration strategy (spec §13.4): upgrades a project state to a newer
 * metamodel version. The default flow re-baselines the migrated state.
 *
 * <p>The production binding is <b>Cambium</b>: {@code migrate} wraps Cambium's
 * {@code UpgradingResourceSet} (transparent on-load upgrade) or {@code BatchUpgradeCli}
 * (bulk). This SPI keeps the engine EMF-independent; the Cambium binding implements it.
 */
public interface MigrationStrategy {

    /** Returns the migrated (upgraded) project state. Must not mutate the input. */
    Project migrate(Project state);

    /**
     * The id of the metamodel the migrated state is under (ADR 0008), which the project records once the migration
     * succeeds; for an EMF model, conventionally the root package's {@code nsURI}. Empty leaves the recorded id as
     * it was — right for a strategy that reshapes data without changing the metamodel.
     */
    default java.util.Optional<String> targetMetamodelId() {
        return java.util.Optional.empty();
    }

    /**
     * The id of the metamodel this upgrades from. It is what lets an operator run the upgrade on every project that needs
     * it without naming them. Empty means they must be named.
     */
    default java.util.Optional<String> sourceMetamodelId() {
        return java.util.Optional.empty();
    }

    /**
     * The {@code .ecore} bytes of the target metamodel, stored with the new id so clients lacking the metamodel can
     * fetch it. Empty clears the stored file. Read only when {@link #targetMetamodelId()} is present.
     */
    default java.util.Optional<byte[]> targetMetamodelContent() {
        return java.util.Optional.empty();
    }
}
