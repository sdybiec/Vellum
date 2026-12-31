package com.humanfactor.emf.repository.validation;

import com.humanfactor.emf.repository.validate.ModelValidator;

import java.util.Map;
import java.util.Optional;

/**
 * Reconstructs a {@link ModelValidator} from a project's <b>stored metamodel artifact</b> — the bytes a client
 * uploaded at share time (ADR 0008 Option B; {@code RepositoryService.uploadMetamodel}) — so the server can enforce
 * conformance on a governed project <em>self-provisioned from the shipped schema</em>, rather than needing a validator
 * registered per project at assembly time (the {@link ConformanceRegistry} of ADR 0013 step 4).
 *
 * <p>The server stays metamodel-agnostic: it holds this factory and hands it the metamodel id and the opaque artifact
 * bytes it persisted; the factory — supplied by a module that understands a metamodel family (e.g. one that parses
 * {@code rubric-json} into a {@code RubricValidator}) — decides whether it can build a validator. Returning
 * {@link Optional#empty()} means "not mine / can't build one" (a different format, or unparseable), so the project is
 * validated by the structural checks only, exactly as an ungoverned project is. Factories may be composed (try each in
 * turn) to cover several metamodel families.
 */
@FunctionalInterface
public interface ConformanceValidatorFactory {

    /**
     * A validator for the metamodel identified by {@code metamodelId} whose definition is {@code artifact}, or empty
     * when this factory does not handle those bytes.
     */
    Optional<ModelValidator> create(String metamodelId, byte[] artifact);

    /**
     * {@link #create(String, byte[])} for a project that also has models of the {@code further} metamodels, whose classes
     * it names qualified ({@link com.humanfactor.emf.repository.model.TypeNames}). The default knows nothing of them, so
     * its validator reports their elements as being of an unknown type.
     *
     * @param further the server catalogue's definition of each, by metamodel id; never empty
     */
    default Optional<ModelValidator> create(String metamodelId, byte[] artifact, Map<String, byte[]> further) {
        return create(metamodelId, artifact);
    }

    /** Builds nothing — the default, leaving conformance to an explicit {@link ConformanceRegistry} (if any). */
    ConformanceValidatorFactory NONE = (metamodelId, artifact) -> Optional.empty();
}
