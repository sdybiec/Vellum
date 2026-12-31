package com.humanfactor.emf.repository.emf;

import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.client.workspace.directory.Structure;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.validate.ConformanceSchema;
import com.humanfactor.emf.repository.validate.ConformanceSchemaSource;
import com.humanfactor.emf.repository.validate.SchemaModelValidator;
import com.humanfactor.emf.repository.validate.Violation;

import org.eclipse.emf.ecore.EPackage;

import java.util.List;
import java.util.Set;

/**
 * Checks a neutral {@link Project} against an <b>Ecore</b> metamodel, per element, without materialising the
 * project — the Ecore counterpart of {@code RubricValidator}, and the piece that makes server-side conformance
 * reachable for the one metamodel family Vellum's EMF clients actually use
 * ([ADR 0019] slice 2; {@code docs/design/scoping-an-ecore-conformance-validator.md} §4 "Shape B").
 *
 * <h2>Why this is not EMF's {@code Diagnostician}</h2>
 *
 * <p>{@code EmfValidationConstraint} already runs the real {@code Diagnostician}, and it is strictly more
 * thorough than this: it sees {@code EValidator}s, generated constraints and OCL. It gets there by mapping the
 * whole {@code Project} into an EMF {@code ResourceSet} — <b>the entire model as {@code EObject}s</b> — which is
 * the restart {@code OutOfMemoryError} (ADR 0017 phase 11) with a commit on top of it. That is the right shape
 * for a scheduled sweep and the wrong shape for a commit path, so the two coexist deliberately: the
 * {@code Diagnostician} on a schedule, this on the commit.
 *
 * <p>So this reads the metamodel <em>as data</em> and interprets it, element by element. What it therefore
 * <b>cannot</b> check is named here rather than discovered later:
 *
 * <ul>
 *   <li><b>Anything an {@code EValidator} or OCL constraint says.</b> Those are written against
 *       {@code EObject}s and there are none here.</li>
 *   <li><b>Whole-state invariants</b> — keyed uniqueness, sibling uniqueness, containment acyclicity, "exactly
 *       one container". Each is a property of the state rather than of an element. Vellum's
 *       {@code IntegrityConstraint}s cover these on a sweep.</li>
 *   <li><b>Any datatype constraint beyond the value's Java class.</b> A reflectively-loaded {@code .ecore} has
 *       no generated factory, so a custom datatype's {@code createFromString} would accept every string — a
 *       check that cannot fail is worse than an absent one, because it reads as coverage.</li>
 * </ul>
 *
 * <h2>The promotion constraint, which decides the whole implementation</h2>
 *
 * <p>A lazily-resolved {@code Project} (ADR 0017) has two readers: {@code element(id)} <b>promotes</b> — it
 * decodes and keeps the result in the overlay — while {@link Project#elementForReading} does not, and
 * {@link Project#contains} never decodes at all. A validator written in the obvious idiom therefore
 * materialises exactly what it walks, which on the commit path is the thing ADR 0017 exists to prevent. <b>This
 * class never calls {@code element(id)}</b>; existence is answered by {@code contains}, and every read is
 * {@code elementForReading}. {@code EcoreValidatorLeavesALazyProjectLazyTest} asserts that with
 * {@code residentElements()} rather than arguing it.
 *
 * <h2>It validates against the uploaded artifact, not against what the JVM happens to have registered</h2>
 *
 * <p>The classes are indexed once, from the {@link EPackage}s this validator was built with — the ones
 * {@link EcoreConformance} parsed out of the project's stored {@code .ecore}. Nothing consults
 * {@code EPackage.Registry}. That is the point of ADR 0008 Option B: a governed project is enforced against the
 * schema that travelled with it, so a server with a newer generated metamodel on its classpath cannot silently
 * judge an older project by it.
 *
 * <p>Elements are keyed by {@code EClass} <em>simple name</em> (that is all a {@code ModelElement} carries), so a
 * name two packages in the artifact both declare is <b>ambiguous</b> and reported as such. {@code EmfTypes}
 * throws on that case when rebuilding EMF, which is right there and wrong here: a validator that throws inside
 * a commit reports no violations at all and, under the {@code FLAG} posture, looks exactly like a conformant
 * model (ADR 0019 §2.6). Nothing in this class throws.
 *
 * <h2>Agreeing with the mapper about what a value looks like</h2>
 *
 * <p>The neutral model carries scalars and strings, so {@code EmfModelMapper} stores an enum as its literal
 * <em>name</em> and a custom datatype as its EMF <em>factory string</em> ({@code EmfEnums}), and it skips a
 * feature-map member in favour of the group feature that holds it ({@code EmfFeatureMaps}). A validator that
 * expected the EMF instance would report a type mismatch on every enum in the model, and one that read a group
 * member would call every feature-map child's value missing.
 *
 * <p>So the three predicates that decide this — {@code EmfEnums.isNativeScalar},
 * {@code EmfFeatureMaps.isFeatureMapFeature}/{@code isFeatureMapMember}, {@code EmfMaps.isMapFeature} — are
 * <b>called, not re-derived</b>. They were package-private to the mapper's own package and are now shared,
 * because they are the one definition of what the mapper wrote and a second copy here is the shape ADR 0018 is
 * about: a rule in two places, agreeing until one of them is edited.
 * {@code EcoreConformanceAgreesWithTheMapperTest} then pins the layer above — that the checks built on those
 * predicates accept what the real mapper really produces — by round-tripping a model through it and requiring
 * zero violations.
 *
 * <h2>Two places where it deliberately reports less than EMF would</h2>
 *
 * <p>Both arise because the neutral form is lossy in a way no validator can see past, and in both the choice is
 * to <b>under-report rather than over-report</b>: this validator's output can refuse a commit, and refusing a
 * legal write is a worse failure than missing an illegal one.
 *
 * <ul>
 *   <li><b>A required feature whose type has a default.</b> EMF reports a required single-valued feature as
 *       violated when {@code eGet(f, false)} is null, and a primitive never is — so a {@code lowerBound="1"}
 *       {@code EInt} is never reported by EMF either. {@code toModelElement} only stores a feature it finds
 *       {@code eIsSet}, so absence here means "unset", which for a defaulted type is legal. Hence: reported only
 *       when the feature has no default value.</li>
 *   <li><b>An unsettable feature.</b> {@code ModelElement.setAttribute(f, null)} <em>removes</em> the key, so
 *       "unset" and "explicitly set to null" are the same state in the neutral model. For an unsettable feature
 *       EMF distinguishes them ({@code !eIsSet} is the violation, a deliberate null is not), and nothing here
 *       can. Required unsettable features are therefore not reported.</li>
 * </ul>
 *
 * <h2>Reserved project structure</h2>
 *
 * <p>A project shared through the client kit may carry Vellum's own structure nodes — a {@code ProjectStructure}
 * root with {@code Folder}/{@code Model} children (spec §6.1) — which the <em>domain</em> metamodel does not
 * declare. Reported naively that is one {@code unknown-type} per node on every commit. {@code domainOnly} strips
 * them by walking the {@code container} chain rather than by matching type names, precisely so that a domain
 * class called {@code Model} is safe; it strips them into a fresh {@code InMemoryProject}, which is a full copy
 * and therefore not available here. So the same container-chain test is applied in place, and only when the
 * project actually holds a structure root — a project without one pays a single {@code contains} call.
 */
public final class EcoreModelValidator implements ConformanceSchemaSource {

    private final String metamodelId;
    private final ConformanceSchema schema;
    private final SchemaModelValidator rules;

    EcoreModelValidator(String metamodelId, List<EPackage> packages) {
        this(metamodelId, packages, List.of());
    }

    /** @param further the project's other metamodels, whose classes it names qualified */
    EcoreModelValidator(String metamodelId, List<EPackage> packages, List<EPackage> further) {
        this.metamodelId = metamodelId;
        this.schema = EcoreSchemas.of(metamodelId, packages, further);
        this.rules = new SchemaModelValidator(schema, Structure.STRUCTURE_ROOT, Structure.CONTAINER);
    }

    /** The metamodel id this validator was reconstructed for — what a diagnostic names. */
    public String metamodelId() {
        return metamodelId;
    }

    /** The {@code EClass} simple names this validator will accept, for a caller that wants to report the set. */
    public Set<String> knownTypes() {
        return schema.classNames();
    }

    /**
     * The projection this validator enforces — the same object a browser is served (ADR 0019 slice 6).
     *
     * <p>Exposed because it is the whole point of the projection being data: the server hands the identical
     * schema to a client that wants to check an edit before pushing it, and a client validating against something
     * else would be the divergence this design exists to prevent.
     */
    public ConformanceSchema schema() {
        return schema;
    }

    @Override
    public ConformanceSchema conformanceSchema() {
        return schema;
    }

    @Override
    public List<Violation> validate(Project project) {
        return rules.validate(project);
    }

    @Override
    public List<Violation> validate(Project resulting, ChangePackage change) {
        return rules.validate(resulting, change);
    }

    @Override
    public String provenance() {
        // Names THIS class rather than the delegate's, because what proved a state is "the Ecore projection of
        // artifact X interpreted by the shared rules" -- and the artifact's own hash is folded in separately by
        // RepositoryService.conformanceProof. Were this the delegate's name, a registry-installed
        // SchemaModelValidator over a hand-built schema would be indistinguishable from this one.
        return getClass().getName() + "/" + metamodelId + SchemaModelValidator.rulesOf(rules.schema());
    }
}
