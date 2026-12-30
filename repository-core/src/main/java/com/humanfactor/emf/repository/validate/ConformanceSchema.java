package com.humanfactor.emf.repository.validate;

import com.humanfactor.emf.repository.model.ContainmentFacts;
import com.humanfactor.emf.repository.model.KeyFacts;
import com.humanfactor.emf.repository.model.StructureFacts;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * A metamodel as <b>data</b> — everything {@link SchemaModelValidator} needs to judge a model, and nothing that
 * ties it to EMF or to a JVM (§14.1, ADR 0019 slice 6).
 *
 * <h2>Why this exists at all</h2>
 * The browser kit could fetch a project's {@code .ecore} and had nothing to validate against it, because the
 * interpreter was {@code EcoreModelValidator} and that needs EMF, which does not transpile. The obvious fix — write
 * a second validator in TypeScript — is the wrong one, and badly: two implementations of the same schema rules
 * disagree, and a client-side validator that disagrees with the server is worse than none. It either blocks a legal
 * write (the worse failure: the Ecore validator's own rule is to under-report rather than refuse something valid)
 * or passes one the server refuses, which is the "it worked in the browser" bug with a model behind it.
 *
 * <p>So there is one interpreter and two schema readers. The rules live in {@link SchemaModelValidator}, in plain
 * Java that transpiles; the EMF side projects an {@code .ecore} into this; and the server's own validator is that
 * same interpreter over that same projection. There is nothing for the two to disagree about, because there is only
 * one of them.
 *
 * <h2>What a projection has to carry, and the one place it is subtle</h2>
 * Most of it is mechanical: names, abstractness, bounds, which features exist. Two parts are not.
 *
 * <p><b>Subtyping becomes a set.</b> {@code expected.isSuperTypeOf(actual)} is a graph walk over EMF objects. Here
 * each class carries {@link SchemaClass#conformsTo()} — its own name plus every supertype's — so the same question
 * is a set membership. The closure is computed once, by the projector, where the graph still exists.
 *
 * <p><b>A value's type becomes a {@link ValueKind}.</b> The Ecore validator tests
 * {@code expectedClass.isInstance(value)}, and a {@code java.lang.Class} is exactly what a transpiled runtime does
 * not have. This works only because {@code WireCodec} tags every attribute value with its kind on the wire
 * ({@code "k": "i"} for an int, {@code "l"} for a long, and so on) and reconstructs the real type on decode — so a
 * browser's decoded attribute is an {@code Integer} where the server's is an {@code Integer}, and an
 * {@code instanceof} against a closed set of kinds answers identically on both. Had the wire carried bare JSON
 * numbers, this whole design would be unsound and the schema would have to stop at multiplicities.
 *
 * <h2>Deliberately not a serialization format</h2>
 * This is a projection, not a published schema language: it exists to be computed from an {@code .ecore} and read
 * by one validator. {@link ConformanceSchemaCodec} moves it over the wire, and the fields are what the rules
 * consult — no more, so that a rule and its input cannot drift apart.
 */
public final class ConformanceSchema implements ContainmentFacts, KeyFacts, StructureFacts {

    /** What kind of thing a feature holds, which decides which of a {@code ModelElement}'s four stores it is in. */
    public enum FeatureKind {
        /** A datatype-valued feature: single in {@code attributes()}, many in {@code allMultiAttributes()}. */
        ATTRIBUTE,
        /** An element-valued feature: targets in {@code allReferences()}. */
        REFERENCE,
        /** A feature-map group, whose entries live in {@code allFeatureMaps()}; only the count is checkable. */
        FEATURE_MAP_GROUP,
        /** An {@code EMap}-valued feature, whose cells live in {@code allMaps()}; only the count is checkable. */
        MAP_GROUP
    }

    /**
     * The type of an attribute's values, as far as the neutral model can check it.
     *
     * <p>The eleven scalar kinds are exactly {@code EmfEnums}'s native scalars — the types the wire carries
     * losslessly and {@code WireCodec} reconstructs exactly. {@link #ENUM} values travel as the literal's name;
     * {@link #FACTORY_STRING} is a custom datatype, which travels as its EMF factory string and so can only be
     * checked for being a string at all; {@link #UNCHECKED} is a dynamic datatype with no Java class behind it, or
     * an attribute whose type is not a datatype — a malformed metamodel rather than a model fault.
     */
    public enum ValueKind {
        STRING("String"), BOOLEAN("Boolean"), BYTE("Byte"), SHORT("Short"), INT("Integer"), LONG("Long"),
        FLOAT("Float"), DOUBLE("Double"), CHAR("Character"), BIG_INTEGER("BigInteger"),
        BIG_DECIMAL("BigDecimal"), ENUM("enum literal"), FACTORY_STRING("factory string"), UNCHECKED("?");

        private final String expectedName;

        ValueKind(String expectedName) {
            this.expectedName = expectedName;
        }

        /** How this kind is named in a violation message — the boxed simple name for a scalar. */
        public String expectedName() {
            return expectedName;
        }
    }

    /**
     * One feature of one class, as the rules need it.
     *
     * @param name the feature name a {@code ModelElement} stores values under
     * @param kind which of the element's four stores holds it
     * @param lowerBound EMF's {@code getLowerBound()}
     * @param upperBound EMF's {@code getUpperBound()}; negative means unbounded
     * @param many EMF's {@code isMany()} — kept rather than derived, because EMF's rule ({@code upperBound != 1})
     *     is EMF's to state and a re-derivation here would be a second definition of it
     * @param typeName the declared type's name, for messages ({@code "EInt"}, {@code "BookCategory"})
     * @param valueKind what an attribute's values must be; {@link ValueKind#UNCHECKED} for a reference
     * @param enumLiterals the permitted literal names when {@code valueKind} is {@link ValueKind#ENUM}, else empty
     * @param hasDefaultValue whether EMF would supply a value when none is set — the first of the two deliberate
     *     under-reports: EMF itself does not report a missing required value whose type has a default
     * @param unsettable whether EMF can tell "unset" from "set to null"; the neutral model cannot, so an unsettable
     *     required feature is not reported either
     * @param referenceType the target class's simple name for a reference, or null when the artifact did not carry
     *     it (a cross-metamodel href that did not travel) — in which case the target's type is not checked
     * @param containment whether a reference owns its targets ({@code EReference.isContainment()}); {@code false}
     *     for anything else, and for a schema projected before this field existed
     * @param opposite the name of a reference's {@code eOpposite} on the target's class, for a cross-reference pair;
     *     {@code null} when it has none, for a containment or container end, and for an older schema
     * @param unique whether a many-valued reference holds each target at most once ({@code isUnique()});
     *     {@code false} — unchecked — for an older schema
     * @param uniqueMembers for a {@link FeatureKind#FEATURE_MAP_GROUP}, the members that hold each value at most once:
     *     every reference member and every attribute member declared unique; empty otherwise, and for an older schema
     * @param eKeys the attributes of the target class, in order, whose values together tell apart the elements of one
     *     owner's list ({@code EReference.getEKeys()}); empty — unchecked — when there are none, when one of them is not
     *     stored and so cannot be compared, and for an older schema
     *
     * <h2>The last five are structural, and absent means unknown</h2>
     * The first four were added on 2026-12-10 (design note {@code metamodel-aware-merging.md}, step 1) so commit validation can
     * check a model's structure as well as its values. Each one's default says "not known", never "known to be
     * false": a schema projected before them, or decoded from bytes that do not carry them, checks exactly what it
     * checked before. The eleven-argument constructor is that default. {@code eKeys} followed on 2026-12-24
     * ({@code ekeys-support.md}), with Ecore's meaning and nothing else: not an {@code isID()} attribute, and not a
     * project's own key setting, which is unique across the project.
     */
    public record Feature(String name, FeatureKind kind, int lowerBound, int upperBound, boolean many,
                          String typeName, ValueKind valueKind, List<String> enumLiterals,
                          boolean hasDefaultValue, boolean unsettable, String referenceType,
                          boolean containment, String opposite, boolean unique, Set<String> uniqueMembers,
                          List<String> eKeys) {

        public Feature {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(valueKind, "valueKind");
            enumLiterals = List.copyOf(enumLiterals == null ? List.of() : enumLiterals);
            uniqueMembers = Set.copyOf(uniqueMembers == null ? Set.of() : uniqueMembers);
            eKeys = List.copyOf(eKeys == null ? List.of() : eKeys);
        }

        /** A feature with no keys: what every schema carried before 2026-12-24. */
        public Feature(String name, FeatureKind kind, int lowerBound, int upperBound, boolean many,
                       String typeName, ValueKind valueKind, List<String> enumLiterals,
                       boolean hasDefaultValue, boolean unsettable, String referenceType,
                       boolean containment, String opposite, boolean unique, Set<String> uniqueMembers) {
            this(name, kind, lowerBound, upperBound, many, typeName, valueKind, enumLiterals, hasDefaultValue,
                    unsettable, referenceType, containment, opposite, unique, uniqueMembers, List.of());
        }

        /** A feature with no structural facts: what every schema carried before 2026-12-10. */
        public Feature(String name, FeatureKind kind, int lowerBound, int upperBound, boolean many,
                       String typeName, ValueKind valueKind, List<String> enumLiterals,
                       boolean hasDefaultValue, boolean unsettable, String referenceType) {
            this(name, kind, lowerBound, upperBound, many, typeName, valueKind, enumLiterals, hasDefaultValue,
                    unsettable, referenceType, false, null, false, Set.of());
        }
    }

    /**
     * One class of the metamodel.
     *
     * @param name the simple name, which is all a {@code ModelElement} carries
     * @param isAbstract whether instantiating it is a violation
     * @param conformsTo this class's own name plus every supertype's — so a reference's type check is a set
     *     membership rather than a walk over a graph the browser does not have
     * @param declaredFeatureNames every feature name the class answers to, <b>including</b> transient features and
     *     feature-map members. This is the set {@code undeclared-feature} is judged against, and it is wider than
     *     {@link #checkedFeatures()} on purpose: a transient feature is not persisted and so is never validated,
     *     but an element carrying a value under its name has not named something that does not exist
     * @param checkedFeatures the features the rules actually walk — persisted, and not a member of a feature-map
     *     group (the group carries those)
     */
    public record SchemaClass(String name, boolean isAbstract, Set<String> conformsTo,
                              Set<String> declaredFeatureNames, List<Feature> checkedFeatures) {

        public SchemaClass {
            Objects.requireNonNull(name, "name");
            conformsTo = Set.copyOf(conformsTo == null ? Set.of() : conformsTo);
            declaredFeatureNames = Set.copyOf(declaredFeatureNames == null ? Set.of() : declaredFeatureNames);
            checkedFeatures = List.copyOf(checkedFeatures == null ? List.of() : checkedFeatures);
        }
    }

    private final String metamodelId;
    private final Map<String, SchemaClass> classes;
    private final Set<String> ambiguous;
    private final Set<String> keyAttributes;

    /**
     * @param metamodelId the project's metamodel id, which appears in messages so a reader knows which schema
     *     refused
     * @param classes by simple name
     * @param ambiguous simple names more than one package declares — a violation rather than a guess, because a
     *     {@code ModelElement} carries only the simple name and which class was meant cannot be recovered
     */
    public ConformanceSchema(String metamodelId, Map<String, SchemaClass> classes, Set<String> ambiguous) {
        this.metamodelId = metamodelId == null ? "" : metamodelId;
        this.classes = Map.copyOf(classes == null ? Map.of() : classes);
        this.ambiguous = Set.copyOf(ambiguous == null ? Set.of() : ambiguous);
        Set<String> keyedBy = new HashSet<>();
        for (SchemaClass declared : this.classes.values()) {
            for (Feature feature : declared.checkedFeatures()) {
                keyedBy.addAll(feature.eKeys());
            }
        }
        this.keyAttributes = Set.copyOf(keyedBy);
    }

    public String metamodelId() {
        return metamodelId;
    }

    /** The class of this simple name, or null when the metamodel declares none. */
    public SchemaClass classNamed(String simpleName) {
        return classes.get(simpleName);
    }

    /**
     * Whether {@code feature} of class {@code type} contains its targets, inherited features included: the fact a
     * merge on a plain project reads to refuse a move that would close a containment loop
     * ({@code Merger#withContainment}), and the server to refuse a commit that would. False for a class or feature
     * the schema does not declare, and for a map-valued feature, whose entries are cells on their owner, not elements.
     */
    @Override
    public boolean containsThrough(String type, String feature) {
        Feature f = feature(type, feature);
        return f != null && f.containment() && f.kind() == FeatureKind.REFERENCE;
    }

    /** Whether {@code feature} of class {@code type} is declared to hold any number of values; false when unknown. */
    public boolean holdsMany(String type, String feature) {
        Feature f = feature(type, feature);
        return f != null && f.many();
    }

    private Feature feature(String type, String feature) {
        SchemaClass declared = classes.get(type);
        if (declared != null) {
            for (Feature f : declared.checkedFeatures()) {
                if (f.name().equals(feature)) {
                    return f;
                }
            }
        }
        return null;
    }

    private Feature reference(String type, String feature) {
        SchemaClass declared = classes.get(type);
        for (Feature f : declared == null ? List.<Feature>of() : declared.checkedFeatures()) {
            if (f.name().equals(feature)) {
                return f;
            }
        }
        return null;
    }

    @Override
    public Role role(String type, String feature) {
        Feature f = ambiguous.contains(type) ? null : reference(type, feature);
        if (f == null || f.kind() != FeatureKind.REFERENCE) {
            return Role.UNSUPPORTED;
        }
        if (f.containment()) {
            return f.many() ? Role.CONTAINS_MANY : Role.CONTAINS_ONE;
        }
        if (f.opposite() == null) {
            return f.many() ? Role.MANY : Role.ONE;
        }
        Feature other = f.referenceType() == null ? null : reference(f.referenceType(), f.opposite());
        return other == null || other.referenceType() == null ? Role.UNSUPPORTED
                : StructureFacts.ofPair(f.many(), other.many(), other.referenceType() + "." + feature,
                        f.referenceType() + "." + f.opposite());
    }

    @Override
    public String opposite(String type, String feature) {
        Feature f = reference(type, feature);
        return f == null ? null : f.opposite();
    }

    @Override
    public boolean followsAlone(String type, String feature) {
        Feature f = reference(type, feature);
        return f != null && !f.many();
    }

    /** This schema records whether a map or feature map contains nothing it holds only for some, so it says yes. */
    @Override
    public boolean containsInMap(String type, String feature) {
        return true;
    }

    @Override
    public Set<String> keyAttributes() {
        return keyAttributes;
    }

    /** The keys of {@code feature} on class {@code type}; empty when it has none, or when this schema does not know. */
    @Override
    public List<String> eKeysOf(String type, String feature) {
        SchemaClass declared = classes.get(type);
        for (Feature candidate : declared == null ? List.<Feature>of() : declared.checkedFeatures()) {
            if (candidate.name().equals(feature)) {
                return candidate.eKeys();
            }
        }
        return List.of();
    }

    /** Whether more than one package declares this simple name. */
    public boolean isAmbiguous(String simpleName) {
        return ambiguous.contains(simpleName);
    }

    /** Every class name this schema accepts, for a caller that wants to report the set. */
    public Set<String> classNames() {
        return new LinkedHashSet<>(classes.keySet());
    }

    /** The simple names declared more than once. */
    public Set<String> ambiguousNames() {
        return new LinkedHashSet<>(ambiguous);
    }

    /** Whether this schema declares nothing — the reading for an artifact that carried no classes. */
    public boolean isEmpty() {
        return classes.isEmpty();
    }

    /** A builder, because a projector adds classes one at a time as it walks a package tree. */
    public static final class Builder {

        private final String metamodelId;
        private final Map<String, SchemaClass> classes = new LinkedHashMap<>();
        private final Set<String> ambiguous = new LinkedHashSet<>();

        public Builder(String metamodelId) {
            this.metamodelId = metamodelId;
        }

        /**
         * Adds a class, recording a clash rather than letting the later one win.
         *
         * <p>First-one-wins would make which class is enforced depend on package iteration order, which is the
         * kind of difference that shows up as one node refusing a commit another accepted.
         */
        public Builder add(SchemaClass schemaClass) {
            SchemaClass previous = classes.putIfAbsent(schemaClass.name(), schemaClass);
            if (previous != null && !previous.equals(schemaClass)) {
                ambiguous.add(schemaClass.name());
            }
            return this;
        }

        public ConformanceSchema build() {
            return new ConformanceSchema(metamodelId, classes, ambiguous);
        }
    }
}
