package com.humanfactor.emf.repository.emf;

import com.humanfactor.emf.repository.clientkit.emf.EmfMetamodels;
import com.humanfactor.emf.repository.validate.ModelValidator;
import com.humanfactor.emf.repository.validation.ConformanceValidatorFactory;

import org.eclipse.emf.ecore.EPackage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Builds a {@link ModelValidator} from a project's stored {@code .ecore} bytes — the
 * {@link ConformanceValidatorFactory} that makes server-side metamodel conformance <b>reachable</b> for an Ecore
 * project (ADR 0019 slice 2; ADR 0008 Option B; {@code docs/design/scoping-an-ecore-conformance-validator.md}).
 *
 * <p>Until this existed, {@code RepositoryService.conformanceValidator} could never answer for an Ecore project:
 * the factory field defaults to {@link ConformanceValidatorFactory#NONE}, so the posture ADR 0019 chooses per
 * writer was never even asked for. Install it on the assembler that owns both halves:
 *
 * <pre>{@code
 * service.withConformanceFactory(new EcoreConformance());
 * }</pre>
 *
 * <h2>Why it lives in {@code repository-emf}</h2>
 *
 * <p>Because that is the one module that may see both sides. {@code repository-server} has no EMF dependency and
 * must not acquire one — the whole of ADR 0008 Option B rests on the server holding metamodels as
 * <em>opaque</em> bytes, and {@code ModuleBoundaryTest} enforces it. The client kit cannot host it either: the
 * same test forbids anything under {@code ..clientkit..} from depending on {@code ...repository.server..}, which
 * is where this interface lives. {@code repository-emf} already depends on both, by design, which is what it is
 * for.
 *
 * <h2>It must never throw, and that is not a style preference</h2>
 *
 * <p>{@code RepositoryService} calls {@code create} inside {@code commit.validate}, <b>before</b> it asks the
 * {@code ConformancePolicy} for a posture. An exception here therefore comes out of {@code commit} — failing the
 * write for every writer, including one the policy would have declined to govern at all. So every parse failure
 * becomes {@link Optional#empty()}.
 *
 * <p>Which creates the hazard the scoping note's §8 names: <b>an empty answer is indistinguishable from an
 * ungoverned project.</b> A factory that silently failed to parse would look exactly like the state before it
 * existed, and a deployment would believe it had governance it did not have. Two things address that, because
 * neither alone is enough:
 *
 * <ul>
 *   <li>a failure is <b>logged at WARN</b> with the metamodel id and the parse error — a deployment that
 *       installed this on purpose can see that it did not take;</li>
 *   <li>{@link #validatorFor} is the same work and <b>throws</b>, so an assembler can parse the artifact at
 *       share time and fail loudly, rather than discovering at the first commit that nothing is enforced.</li>
 * </ul>
 *
 * <p>Note also that {@code RepositoryService} caches the answer per metamodel id, so an empty result is not
 * retried — a parse failure is permanent for the life of the process, which is one more reason it is logged.
 *
 * <h2>What it validates against</h2>
 *
 * <p>Only the packages in the uploaded artifact, never {@code EPackage.Registry}. A multi-package metamodel
 * travels as one blob ({@code EmfMetamodels.toEcoreBundle}), which is what the client's share-time upload
 * publishes; a single {@code .ecore} whose cross-metamodel reference is a relative {@code href} will have that
 * target unresolved, and {@link EcoreModelValidator} treats a reference whose class the artifact does not carry
 * as unverifiable rather than as a violation.
 */
public final class EcoreConformance implements ConformanceValidatorFactory {

    private static final Logger LOG = LoggerFactory.getLogger(EcoreConformance.class);

    @Override
    public Optional<ModelValidator> create(String metamodelId, byte[] artifact) {
        return create(metamodelId, artifact, Map.of());
    }

    /** A further metamodel that cannot be read is logged and left out: its elements are then of an unknown type. */
    @Override
    public Optional<ModelValidator> create(String metamodelId, byte[] artifact, Map<String, byte[]> further) {
        List<EPackage> others = new ArrayList<>();
        further.forEach((id, ecore) -> {
            try {
                others.addAll(EmfMetamodels.fromEcore(ecore));
            } catch (RuntimeException notEcore) {
                LOG.warn("the catalogue's metamodel '{}' is not a readable .ecore, so a project under '{}' cannot have "
                        + "its elements checked", id, metamodelId, notEcore);
            }
        });
        try {
            return Optional.of(validatorFor(metamodelId, artifact, others));
        } catch (RuntimeException notEcore) {
            // Not ours, or ours and broken — and from here those are the same answer. See the class comment:
            // this is logged because the alternative is a deployment that believes it is governed and is not.
            LOG.warn("no Ecore conformance validator for metamodel id '{}': {} ({} bytes). The project is "
                            + "validated by the structural checks only, exactly as an ungoverned one is.",
                    metamodelId, notEcore.getMessage(), artifact == null ? 0 : artifact.length, notEcore);
            return Optional.empty();
        }
    }

    /**
     * The same validator, built or <b>thrown</b> — for a caller that would rather fail at assembly or share time
     * than run ungoverned. {@link #create} is this method with the exception turned into an empty answer.
     *
     * @throws IllegalArgumentException when {@code artifact} is not a readable {@code .ecore} carrying at least
     *     one {@code EPackage}
     */
    public EcoreModelValidator validatorFor(String metamodelId, byte[] artifact) {
        return validatorFor(metamodelId, artifact, List.of());
    }

    private static EcoreModelValidator validatorFor(String metamodelId, byte[] artifact, List<EPackage> further) {
        if (artifact == null || artifact.length == 0) {
            throw new IllegalArgumentException("no metamodel artifact stored for '" + metamodelId + "'");
        }
        List<EPackage> packages = EmfMetamodels.fromEcore(artifact);
        EcoreModelValidator validator = new EcoreModelValidator(metamodelId, packages, further);
        if (validator.knownTypes().isEmpty()) {
            // An .ecore that parsed and declares no class at all cannot govern anything, and a validator that
            // reports every element unknown-type would refuse every commit. That is a bad artifact, not a bad
            // model, so it is refused here rather than enforced.
            throw new IllegalArgumentException("the .ecore for '" + metamodelId + "' declares no EClass");
        }
        return validator;
    }
}
