package com.humanfactor.emf.repository.validate;

import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.model.settings.Settings;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.model.FeatureMapEntry;
import com.humanfactor.emf.repository.operation.FeatureOperation;
import com.humanfactor.emf.repository.operation.IntroducedEdges;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import com.humanfactor.emf.repository.operation.ReferenceOperation;
import com.humanfactor.emf.repository.operation.ReparentOperation;
import com.humanfactor.emf.repository.operation.SingleReferenceOperation;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * <b>The</b> metamodel-conformance interpreter: one set of rules over a {@link ConformanceSchema}, run by the
 * server and by the browser (§14.1, ADR 0019 slice 6).
 *
 * <h2>Why the rules live here and not in the EMF module</h2>
 * They used to live in {@code EcoreModelValidator}, interleaved with EMF lookups. The browser could fetch a
 * project's {@code .ecore} and had nothing to validate against it, and the only ways to change that were to write
 * a second validator for the browser or to separate the rules from the schema reader. A second validator is the
 * worse option by a distance: two implementations of the same rules diverge, and a client-side validator that
 * disagrees with the server either blocks a legal write or passes one the server refuses. So the rules moved here,
 * {@code EcoreModelValidator} became a projector plus a call to this, and there is now nothing to diverge.
 *
 * <h2>It reads a project and never writes to one</h2>
 * Existence is {@code contains}; every read is {@code elementForReading}; and features are read through the
 * {@code all*()} views rather than the per-feature accessors, which are get-or-create — asking
 * {@code element.references(f)} whether a feature holds anything leaves an empty entry behind under that name,
 * which is a write, and which this validator's own ancestor did to every element it checked. See
 * {@link #featuresPresentOn}.
 *
 * <h2>Two deliberate under-reports</h2>
 * A required single-valued attribute that is not set is reported only when the schema says its type has <b>no
 * default</b> and the feature is <b>not unsettable</b> — because EMF itself tests {@code eGet(f, false) == null}
 * and a primitive never is, and because the neutral model removes a key rather than storing null, so "unset" and
 * "set to null" are one state. Both make this under-report. That is the right direction: refusing a legal write is
 * the worse failure, and the one a governed server cannot be allowed to make.
 *
 * <h2>Incremental validation</h2>
 * {@link #validate(Project, ChangePackage)} checks the change's affected closure — the elements it names, plus the
 * elements that <em>reference</em> them, since a deletion or a retype can only break someone else's reference. Its
 * contract is the violations a full pass would return <b>given a conformant base</b>; nothing here establishes
 * that, and the conformance watermark (slice 4) is what does.
 */
public final class SchemaModelValidator implements ConformanceSchemaSource {

    private final ConformanceSchema schema;
    private final ModelElementId structureRoot;
    private final String containerFeature;
    private final Set<String> keyAttributes = new HashSet<>(); // by name: every attribute some reference is keyed by

    /** A validator that expects no reserved structure — the shape for a project the host did not shape. */
    public SchemaModelValidator(ConformanceSchema schema) {
        this(schema, null, null);
    }

    /**
     * @param schema the metamodel as data
     * @param structureRoot the id of the host's reserved project-structure root, or null when the project carries
     *     none. Its descendants (by container chain) belong to the host rather than to the domain metamodel, and
     *     are skipped — reported naively they are one {@code unknown-type} per node on every commit.
     * @param containerFeature the reference feature holding parent links, or null for the default
     *     {@code "container"}. Passed in rather than hard-coded because the constant belongs to the client kit,
     *     which is above this package and cannot be imported from it
     */
    public SchemaModelValidator(ConformanceSchema schema, ModelElementId structureRoot, String containerFeature) {
        this.schema = Objects.requireNonNull(schema, "schema");
        this.structureRoot = structureRoot;
        this.containerFeature = containerFeature == null ? "container" : containerFeature;
        for (String name : schema.classNames()) {
            ConformanceSchema.SchemaClass declared = schema.classNamed(name);
            if (declared != null) {
                for (ConformanceSchema.Feature feature : declared.checkedFeatures()) {
                    keyAttributes.addAll(feature.eKeys());
                }
            }
        }
    }

    /** The schema this validator enforces — what a caller reports when it wants to say which schema refused. */
    public ConformanceSchema schema() {
        return schema;
    }

    @Override
    public ConformanceSchema conformanceSchema() {
        return schema;
    }

    @Override
    public String provenance() {
        // The schema is part of what proved a state, so a validator built from a different one is a different
        // validator. The id alone is not enough -- see RepositoryService.conformanceProof, which also folds in a
        // hash of the artifact, because an id can stay the same while the content changes.
        return getClass().getName() + "/" + schema.metamodelId() + rulesOf(schema);
    }

    /**
     * What {@link #provenance} adds for a schema that is judged by a rule older releases did not have. A stored proof
     * outlives the release that made it, so without this a head proven before {@code eKeys} were checked would go on
     * vouching for duplicates nobody had looked for. Empty for a schema with no keys, whose old proofs still hold: a new
     * rule that cannot fire is no reason to validate every project again.
     */
    public static String rulesOf(ConformanceSchema schema) {
        return schema.declaresKeys() ? "/eKeys" : "";
    }

    @Override
    public List<Violation> validate(Project project) {
        List<Violation> out = new ArrayList<>();
        Set<ModelElementId> reserved = reservedStructure(project);
        for (ModelElementId id : project.elementIds()) {
            if (reserved.contains(id) || Settings.isSettingsId(id)) {
                continue;
            }
            ModelElement element = project.elementForReading(id);
            if (element != null) {
                validateElement(project, element, out);
            }
        }
        singleContainer(project, null, reserved, out);
        return out;
    }

    /**
     * Incremental validation (ADR 0013): the elements {@code change} could have made non-conformant, <b>given a
     * conformant base</b>. Every check here is local to the element it is reported on except a reference check,
     * which depends on its target's existence and class — so the closure is:
     *
     * <ul>
     *   <li>every element the change <b>touched</b> (a feature edit, a create, a delete), since its own values
     *       may now break a local rule; plus</li>
     *   <li>when the change created or deleted anything, every element that <b>references</b> one of those ids,
     *       since only an existence or class change at the target can turn a valid reference into a dangling or
     *       mistyped one; plus</li>
     *   <li>when the change set an attribute some reference uses as a key, every element holding the changed one in such
     *       a list, since the duplicate is the list's and the change never named it.</li>
     * </ul>
     *
     * <p>So an attribute-only change costs work proportional to the change, and a <b>structural</b> one, or one that
     * sets a key, costs a scan of the whole state. That scan is the cost this design does not remove, only make non-promoting: it
     * reads through {@link Project#elementForReading}, so it spends time and garbage and no residency.
     */
    @Override
    public List<Violation> validate(Project resulting, ChangePackage change) {
        if (change == null) {
            return validate(resulting);
        }
        Set<ModelElementId> touched = new LinkedHashSet<>();
        Set<ModelElementId> structural = new LinkedHashSet<>();
        Set<ModelElementId> reowned = new LinkedHashSet<>();
        collectAffected(change.operations(), touched, structural);
        collectReowned(resulting, change.operations(), reowned);

        Set<ModelElementId> affected = new LinkedHashSet<>();
        for (ModelElementId id : touched) {
            if (resulting.contains(id)) {
                affected.add(id); // a deleted element is gone; its referrers carry the check instead
            }
        }
        Set<ModelElementId> rekeyed = new HashSet<>();
        if (!keyAttributes.isEmpty()) {
            collectRekeyed(change.operations(), rekeyed);
        }
        if (!structural.isEmpty() || !rekeyed.isEmpty()) {
            for (ModelElementId id : resulting.elementIds()) {
                ModelElement e = resulting.elementForReading(id);
                if (e != null && (!structural.isEmpty() && referencesAny(e, structural)
                        || !rekeyed.isEmpty() && holdsByKey(e, rekeyed))) {
                    affected.add(id);
                }
            }
        }

        List<Violation> out = new ArrayList<>();
        for (ModelElementId id : affected) {
            if (isReserved(resulting, id)) {
                continue;
            }
            ModelElement element = resulting.elementForReading(id);
            if (element != null) {
                validateElement(resulting, element, out);
            }
        }
        if (!reowned.isEmpty()) {
            singleContainer(resulting, reowned, reservedStructure(resulting), out);
        }
        return out;
    }

    private static void collectAffected(List<AbstractOperation> operations, Set<ModelElementId> touched,
                                        Set<ModelElementId> structural) {
        if (operations == null) {
            return;
        }
        for (AbstractOperation op : operations) {
            if (op instanceof CompositeOperation composite) {
                collectAffected(composite.subOperations(), touched, structural);
            } else if (op instanceof FeatureOperation feature) {
                touched.add(feature.modelElementId());
                if (op instanceof ReferenceOperation) {
                    // Every element a reference edit names, old value included: the partner a set takes a target from
                    // is where a half pair shows when the package did not release it, and the package never touched
                    // that element (design ledger, 2026-12-09: head held p4.left = p3 after p3.right was rewritten).
                    touched.addAll(op.involvedModelElements());
                } else if (op instanceof ReparentOperation) {
                    // A move is recorded against the child, and what it can break is the list it lands in.
                    touched.addAll(op.involvedModelElements());
                }
            } else if (op instanceof CreateDeleteOperation cd) {
                for (ModelElement e : cd.elements()) {
                    touched.add(e.id());
                    structural.add(e.id());
                }
            }
        }
    }

    /** The elements whose value {@code operations} change for an attribute that is a key of some reference. */
    private void collectRekeyed(List<AbstractOperation> operations, Set<ModelElementId> into) {
        for (AbstractOperation op : operations == null ? List.<AbstractOperation>of() : operations) {
            if (op instanceof CompositeOperation composite) {
                collectRekeyed(composite.subOperations(), into);
            } else if (op instanceof FeatureOperation feature && !(op instanceof ReferenceOperation)
                    && keyAttributes.contains(feature.featureName())) {
                into.add(feature.modelElementId());
            }
        }
    }

    /** Whether a list of {@code owner} that declares keys holds one of {@code elements}. */
    private boolean holdsByKey(ModelElement owner, Set<ModelElementId> elements) {
        ConformanceSchema.SchemaClass declared = schema.classNamed(owner.type());
        if (declared != null) {
            for (ConformanceSchema.Feature feature : declared.checkedFeatures()) {
                if (!feature.eKeys().isEmpty()) {
                    for (ModelElementId held : owner.allReferences().getOrDefault(feature.name(), List.of())) {
                        if (elements.contains(held)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    /**
     * Whether this element points at any of {@code targets}, through any of the four edge-bearing structures — read
     * through the view, never get-or-create. References alone missed a map key, a map value and a feature-map entry
     * naming a deleted element, so those referrers were never re-checked.
     */
    private static boolean referencesAny(ModelElement element, Set<ModelElementId> targets) {
        for (IntroducedEdges.Edge edge : IntroducedEdges.of(element)) {
            if (targets.contains(edge.target())) {
                return true;
            }
        }
        return false;
    }

    /**
     * The children a change could have given a second container: the targets of every edit to a feature that is
     * containment on its owner's class, and every reparented child. Empty when the change edits no containment, so
     * the scan {@link #singleContainer} needs is paid only by a change that could need it.
     */
    private void collectReowned(Project resulting, List<AbstractOperation> operations, Set<ModelElementId> into) {
        if (operations == null) {
            return;
        }
        for (AbstractOperation op : operations) {
            if (op instanceof CompositeOperation composite) {
                collectReowned(resulting, composite.subOperations(), into);
            } else if (op instanceof ReparentOperation reparent) {
                into.add(reparent.child());
            } else if (op instanceof ReferenceOperation ref && isContainment(resulting, ref)) {
                if (op instanceof MultiReferenceOperation m && m.isAdd()) {
                    into.addAll(m.values());
                } else if (op instanceof SingleReferenceOperation sr && sr.newValue() != null) {
                    into.add(sr.newValue());
                }
            }
        }
    }

    private boolean isContainment(Project project, ReferenceOperation op) {
        ModelElement owner = project.elementForReading(op.modelElementId());
        ConformanceSchema.SchemaClass declared = owner == null ? null : schema.classNamed(owner.type());
        if (declared == null) {
            return false;
        }
        for (ConformanceSchema.Feature feature : declared.checkedFeatures()) {
            if (feature.name().equals(op.featureName())) {
                return feature.containment();
            }
        }
        return false;
    }

    /**
     * An element is contained at most once: one pass over every element's containment references, counting the
     * edges to each child — to every child, or to {@code children} only. A scan, because "who else contains this"
     * has no other answer on a project without an index; {@link #validate(Project, ChangePackage)} asks it only
     * when the change edited containment. Feature-map containment members are not counted: the schema does not
     * record which members are containment.
     */
    private void singleContainer(Project project, Set<ModelElementId> children, Set<ModelElementId> reserved,
                                 List<Violation> out) {
        Map<ModelElementId, List<String>> owners = new HashMap<>();
        for (ModelElementId id : project.elementIds()) {
            if (reserved.contains(id) || Settings.isSettingsId(id)) {
                continue;
            }
            ModelElement element = project.elementForReading(id);
            ConformanceSchema.SchemaClass declared = element == null ? null : schema.classNamed(element.type());
            if (declared == null || schema.isAmbiguous(element.type())) {
                continue;
            }
            for (ConformanceSchema.Feature feature : declared.checkedFeatures()) {
                if (!feature.containment()) {
                    continue;
                }
                for (ModelElementId child : element.allReferences().getOrDefault(feature.name(), List.of())) {
                    if (children == null || children.contains(child)) {
                        owners.computeIfAbsent(child, c -> new ArrayList<>()).add(id.value() + "." + feature.name());
                    }
                }
            }
        }
        for (Map.Entry<ModelElementId, List<String>> e : owners.entrySet()) {
            if (e.getValue().size() > 1) {
                out.add(Violation.element("multiple-containers", e.getKey().value(),
                        "is contained " + e.getValue().size() + " times: " + String.join(", ", e.getValue())));
            }
        }
    }

    // ---- reserved structure ---------------------------------------------------------------------------------

    /**
     * The reserved-structure ids, or an empty set when this project carries none — which is one
     * {@link Project#contains} call in the common case. When it does carry them, this is the container-chain walk
     * the client-side mapper's {@code domainOnly} uses, read non-promotingly and without building a copy.
     *
     * <p>By container chain and not by type name, so a domain class that happens to be called {@code Model} is
     * safe.
     */
    private Set<ModelElementId> reservedStructure(Project project) {
        if (structureRoot == null || !project.contains(structureRoot)) {
            return Set.of();
        }
        Set<ModelElementId> reserved = new LinkedHashSet<>();
        reserved.add(structureRoot);
        for (ModelElementId id : project.elementIds()) {
            if (reachesStructureRoot(project, id)) {
                reserved.add(id);
            }
        }
        return reserved;
    }

    /**
     * Whether one id is reserved — the per-element form, for the incremental path's small closure. The settings
     * subtree is reserved by its {@code settings:} namespace rather than a container walk: it is no domain
     * metamodel's to describe, and the server checks it at commit against its own invariants
     * ({@code SettingsInvariants}; docs/design/reserved-settings-model.md).
     */
    private boolean isReserved(Project project, ModelElementId id) {
        return Settings.isSettingsId(id)
                || structureRoot != null && project.contains(structureRoot) && reachesStructureRoot(project, id);
    }

    private boolean reachesStructureRoot(Project project, ModelElementId id) {
        Set<ModelElementId> chain = new LinkedHashSet<>();
        for (ModelElementId cur = id; cur != null && chain.add(cur); ) {
            if (cur.equals(structureRoot)) {
                return true;
            }
            ModelElement element = project.elementForReading(cur);
            if (element == null) {
                return false;
            }
            List<ModelElementId> container = element.allReferences().getOrDefault(containerFeature, List.of());
            cur = container.isEmpty() ? null : container.get(0);
        }
        return false;
    }

    // ---- per-element checks --------------------------------------------------------------------------------

    private void validateElement(Project project, ModelElement element, List<Violation> out) {
        String elementId = element.id().value();
        String type = element.type();
        if (schema.isAmbiguous(type)) {
            out.add(Violation.element("ambiguous-type", elementId,
                    "the type name '" + type + "' is declared by more than one package of metamodel '"
                            + schema.metamodelId() + "', and a Vellum element carries only the simple name, so "
                            + "which class was meant cannot be recovered"));
            return;
        }
        ConformanceSchema.SchemaClass declared = schema.classNamed(type);
        if (declared == null) {
            out.add(Violation.element("unknown-type", elementId,
                    "no EClass '" + type + "' in metamodel '" + schema.metamodelId() + "'"));
            return;
        }
        if (declared.isAbstract()) {
            out.add(Violation.element("abstract-type", elementId,
                    "'" + type + "' is abstract and cannot be instantiated"));
        }
        for (String feature : featuresPresentOn(element)) {
            if (!declared.declaredFeatureNames().contains(feature)) {
                out.add(Violation.feature("undeclared-feature", elementId, feature,
                        "'" + type + "' declares no feature '" + feature + "'"));
            }
        }
        for (ConformanceSchema.Feature feature : declared.checkedFeatures()) {
            switch (feature.kind()) {
                case FEATURE_MAP_GROUP -> {
                    List<FeatureMapEntry> entries = element.allFeatureMaps().getOrDefault(feature.name(), List.of());
                    checkMultiplicity(elementId, feature, entries.size(), out);
                    checkFeatureMapEntries(project, elementId, feature, entries, out);
                }
                case MAP_GROUP -> {
                    checkMultiplicity(elementId, feature,
                            element.allMaps().getOrDefault(feature.name(), Map.of()).size(), out);
                    checkMapEdges(project, element, elementId, feature.name(), out);
                }
                case ATTRIBUTE -> checkAttribute(element, elementId, feature, out);
                case REFERENCE -> {
                    checkReference(project, element, elementId, feature, out);
                    if (!feature.eKeys().isEmpty()) {
                        DuplicateKeys.check(project, element, feature, out);
                    }
                }
                default -> { }
            }
        }
    }

    /**
     * Every feature name this element actually carries a value under, across all four stores.
     *
     * <p>A name mapped to an <b>empty</b> collection carries nothing and is skipped. That is not tidying:
     * {@code ModelElement}'s per-feature accessors are get-or-create, so any reader that asks about a feature
     * leaves an empty entry behind under that name — including, before it was fixed, this validator's own
     * container-chain walk, which made every domain element report an undeclared {@code container} feature. A
     * digest cannot see that, because the wire format skips an empty collection on purpose; a census of feature
     * keys can, which is what the guards against this use.
     */
    private static Set<String> featuresPresentOn(ModelElement element) {
        Set<String> present = new LinkedHashSet<>(element.attributes().keySet());
        addNonEmpty(element.allMultiAttributes(), present);
        addNonEmpty(element.allReferences(), present);
        addNonEmpty(element.allMaps(), present);
        addNonEmpty(element.allFeatureMaps(), present);
        return present;
    }

    /** Adds the names whose value is a non-empty collection or map; both shapes occur among the four views. */
    private static void addNonEmpty(Map<String, ?> values, Set<String> into) {
        for (Map.Entry<String, ?> entry : values.entrySet()) {
            Object held = entry.getValue();
            boolean empty = held instanceof Collection<?> c ? c.isEmpty()
                    : held instanceof Map<?, ?> m && m.isEmpty();
            if (!empty) {
                into.add(entry.getKey());
            }
        }
    }

    private void checkAttribute(ModelElement element, String elementId, ConformanceSchema.Feature feature,
                                List<Violation> out) {
        String name = feature.name();
        List<Object> values = feature.many()
                ? new ArrayList<>(element.allMultiAttributes().getOrDefault(name, List.of()))
                : singleValue(element.getAttribute(name));
        if (values.isEmpty() && !feature.many() && feature.lowerBound() >= 1) {
            // Only when EMF would report it too, and only when the neutral form can tell: see the class comment.
            if (!feature.hasDefaultValue() && !feature.unsettable()) {
                out.add(Violation.feature("multiplicity", elementId, name,
                        "required attribute is not set, and '" + feature.typeName()
                                + "' has no default value"));
            }
            return;
        }
        checkMultiplicity(elementId, feature, values.size(), out);
        for (Object value : values) {
            checkValue(elementId, feature, value, out);
        }
    }

    private void checkValue(String elementId, ConformanceSchema.Feature feature, Object value,
                            List<Violation> out) {
        if (value == null) {
            return; // unrepresentable as "set to null" in the neutral model -- see the class comment
        }
        String name = feature.name();
        switch (feature.valueKind()) {
            case UNCHECKED -> { } // a dynamic datatype with no class, or a non-datatype type: nothing to compare
            case ENUM -> {
                if (!(value instanceof String literal)) {
                    out.add(Violation.feature("type-mismatch", elementId, name,
                            "an enum value travels as its literal name, so a " + kindOf(value)
                                    + " cannot be a '" + feature.typeName() + "'"));
                } else if (!feature.enumLiterals().contains(literal)) {
                    out.add(Violation.feature("enum-membership", elementId, name,
                            "'" + literal + "' is not a literal of '" + feature.typeName() + "' "
                                    + feature.enumLiterals()));
                }
            }
            case FACTORY_STRING -> {
                if (!(value instanceof String)) {
                    out.add(Violation.feature("type-mismatch", elementId, name,
                            "a '" + feature.typeName() + "' value travels as its factory string, got "
                                    + kindOf(value)));
                }
            }
            default -> {
                if (!matches(feature.valueKind(), value)) {
                    out.add(Violation.feature("type-mismatch", elementId, name,
                            "expected " + feature.valueKind().expectedName() + " for '" + feature.typeName()
                                    + "', got " + kindOf(value)));
                }
            }
        }
    }

    /**
     * Whether {@code value} is of {@code kind} — the one check that would have needed a {@code java.lang.Class}.
     *
     * <p>An {@code instanceof} per kind rather than {@code expectedClass.isInstance(value)}, because a transpiled
     * runtime has no {@code Class} objects to compare. It answers identically on both sides only because
     * {@code WireCodec} tags each value's kind on the wire and reconstructs the real boxed type on decode; see
     * {@link ConformanceSchema}.
     */
    private static boolean matches(ConformanceSchema.ValueKind kind, Object value) {
        return switch (kind) {
            case STRING -> value instanceof String;
            case BOOLEAN -> value instanceof Boolean;
            case BYTE -> value instanceof Byte;
            case SHORT -> value instanceof Short;
            case INT -> value instanceof Integer;
            case LONG -> value instanceof Long;
            case FLOAT -> value instanceof Float;
            case DOUBLE -> value instanceof Double;
            case CHAR -> value instanceof Character;
            case BIG_INTEGER -> value instanceof BigInteger;
            case BIG_DECIMAL -> value instanceof BigDecimal;
            default -> true;
        };
    }

    /**
     * How a value is named in a message.
     *
     * <p>A closed mapping rather than {@code value.getClass().getSimpleName()}, for the same reason
     * {@link #matches} is: class metadata is exactly what a transpiled runtime does not carry, and a message that
     * read {@code "got Object"} in the browser and {@code "got String"} on the server would make the two
     * validators look like two validators. The set is closed because {@code WireCodec} can produce no other
     * attribute value.
     */
    private static String kindOf(Object value) {
        if (value instanceof String) return "String";
        if (value instanceof Boolean) return "Boolean";
        if (value instanceof Byte) return "Byte";
        if (value instanceof Short) return "Short";
        if (value instanceof Integer) return "Integer";
        if (value instanceof Long) return "Long";
        if (value instanceof Float) return "Float";
        if (value instanceof Double) return "Double";
        if (value instanceof Character) return "Character";
        if (value instanceof BigInteger) return "BigInteger";
        if (value instanceof BigDecimal) return "BigDecimal";
        return "value of an unexpected type";
    }

    private void checkReference(Project project, ModelElement element, String elementId,
                                ConformanceSchema.Feature feature, List<Violation> out) {
        String name = feature.name();
        List<ModelElementId> targets = element.allReferences().getOrDefault(name, List.of());
        checkMultiplicity(elementId, feature, targets.size(), out);
        if (feature.unique() && new HashSet<>(targets).size() < targets.size()) {
            Set<ModelElementId> seen = new HashSet<>();
            for (ModelElementId target : targets) {
                if (!seen.add(target)) {
                    out.add(Violation.feature("duplicate-reference", elementId, name,
                            "names '" + target.value() + "' twice, and '" + name + "' holds each target at most once"));
                    break;
                }
            }
        }
        for (ModelElementId target : targets) {
            if (!project.contains(target)) {
                out.add(Violation.feature("dangling-reference", elementId, name,
                        "references '" + target.value() + "', which is not in the project"));
                continue;
            }
            if (feature.opposite() != null) {
                ModelElement partner = project.elementForReading(target);
                if (partner != null && !partner.allReferences().getOrDefault(feature.opposite(), List.of())
                        .contains(element.id())) {
                    out.add(Violation.feature("half-pair", elementId, name,
                            "references '" + target.value() + "', but '" + target.value() + "." + feature.opposite()
                                    + "' does not name '" + elementId + "' back"));
                }
            }
            if (feature.referenceType() == null || schema.classNamed(feature.referenceType()) == null) {
                // The schema does not carry the target's class (a cross-metamodel href that did not travel), so
                // there is nothing to compare against. Skipped rather than guessed: a check against an unknown
                // expected type would pass for everything.
                continue;
            }
            ModelElement targetElement = project.elementForReading(target);
            if (targetElement == null) {
                continue; // contains() said yes; a race or a tombstone, not a conformance fault
            }
            ConformanceSchema.SchemaClass actual = schema.classNamed(targetElement.type());
            if (actual == null) {
                continue; // the target's own unknown-type violation is reported on the target
            }
            if (!actual.conformsTo().contains(feature.referenceType())) {
                out.add(Violation.feature("type-mismatch", elementId, name,
                        "references '" + target.value() + "' of type '" + actual.name() + "', but '" + name
                                + "' accepts '" + feature.referenceType() + "'"));
            }
        }
    }

    /** A feature map's entries: none names an absent element, and no unique member holds one value twice. */
    private static void checkFeatureMapEntries(Project project, String elementId, ConformanceSchema.Feature feature,
                                               List<FeatureMapEntry> entries, List<Violation> out) {
        Set<FeatureMapEntry> seen = new HashSet<>();
        for (FeatureMapEntry entry : entries) {
            if (entry.isReference() && !project.contains(entry.value().reference())) {
                out.add(Violation.feature("dangling-reference", elementId, feature.name(),
                        "a feature-map entry (" + entry.feature() + ") references '"
                                + entry.value().reference().value() + "', which is not in the project"));
            }
            if (feature.uniqueMembers().contains(entry.feature()) && !seen.add(entry)) {
                out.add(Violation.feature("duplicate-feature-map-entry", elementId, feature.name(),
                        "holds the " + entry.feature() + " entry " + describe(entry) + " twice, and '"
                                + entry.feature() + "' holds each value at most once"));
            }
        }
    }

    private static String describe(FeatureMapEntry entry) {
        return entry.isReference() ? "'" + entry.value().reference().value() + "'"
                : String.valueOf(entry.value().datatype());
    }

    /** A map's keys and values name only elements that are present. */
    private static void checkMapEdges(Project project, ModelElement element, String elementId, String feature,
                                      List<Violation> out) {
        for (IntroducedEdges.Edge edge : IntroducedEdges.of(element)) {
            if (edge.feature().equals(feature) && edge.via().startsWith("map") && !project.contains(edge.target())) {
                out.add(Violation.feature("dangling-reference", elementId, feature,
                        "a " + edge.via() + " references '" + edge.target().value() + "', which is not in the project"));
            }
        }
    }

    private static void checkMultiplicity(String elementId, ConformanceSchema.Feature feature, int count,
                                          List<Violation> out) {
        if (count < feature.lowerBound()) {
            out.add(Violation.feature("multiplicity", elementId, feature.name(),
                    count + " value(s) for a feature whose lower bound is " + feature.lowerBound()));
        }
        if (feature.upperBound() >= 0 && count > feature.upperBound()) {
            out.add(Violation.feature("multiplicity", elementId, feature.name(),
                    count + " value(s) for a feature whose upper bound is " + feature.upperBound()));
        }
    }

    private static List<Object> singleValue(Object value) {
        List<Object> one = new ArrayList<>(1);
        if (value != null) {
            one.add(value);
        }
        return one;
    }
}
