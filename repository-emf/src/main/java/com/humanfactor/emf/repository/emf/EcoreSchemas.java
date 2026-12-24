package com.humanfactor.emf.repository.emf;

import com.humanfactor.emf.repository.clientkit.emf.EmfEnums;
import com.humanfactor.emf.repository.clientkit.emf.EmfFeatureMaps;
import com.humanfactor.emf.repository.clientkit.emf.EmfMaps;
import com.humanfactor.emf.repository.validate.ConformanceSchema;

import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EClassifier;
import org.eclipse.emf.ecore.EDataType;
import org.eclipse.emf.ecore.EEnum;
import org.eclipse.emf.ecore.EEnumLiteral;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EStructuralFeature;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Projects an Ecore metamodel into a {@link ConformanceSchema} — the <b>only</b> place EMF is read for
 * conformance purposes (§14.1, ADR 0019 slice 6).
 *
 * <h2>Why a projection rather than a second validator</h2>
 * The browser could fetch a project's {@code .ecore} and had nothing to interpret it, because the interpreter
 * needed EMF and EMF does not transpile. Writing a TypeScript validator beside the Java one would put two
 * implementations of the same schema rules in the product, and a client-side validator that disagrees with the
 * server either blocks a legal write or passes one the server refuses. So the rules were separated from the
 * schema reader instead: {@code SchemaModelValidator} holds the rules in transpilable Java, this holds the EMF
 * reading, and both runtimes run the same interpreter over the same data. There is nothing to diverge.
 *
 * <h2>The projection is where every EMF-shaped question is answered once</h2>
 * Three things the rules cannot ask a transpiled runtime, resolved here while the {@code EPackage}s still exist:
 *
 * <ul>
 *   <li><b>Subtyping.</b> {@code expected.isSuperTypeOf(actual)} becomes a set: each class carries its own name
 *       plus every supertype's, so the rule is a membership test.</li>
 *   <li><b>A value's expected Java type.</b> {@code instanceClass.isInstance(value)} becomes a
 *       {@link ConformanceSchema.ValueKind}, because a {@code java.lang.Class} is exactly what a transpiled
 *       runtime has none of.</li>
 *   <li><b>Which store a feature's values are in.</b> The mapper's own predicates
 *       ({@code EmfFeatureMaps.isFeatureMapFeature}, {@code EmfMaps.isMapFeature}, {@code EmfEnums.isNativeScalar})
 *       are <em>called</em> rather than re-derived, for the reason they were made shared in slice 2: they are the
 *       one definition of what the mapper wrote, and a second copy is a rule in two places agreeing until one is
 *       edited.</li>
 * </ul>
 *
 * <h2>What it preserves exactly, because the server's behaviour must not change</h2>
 * Two deliberate under-reports ride along as flags rather than being re-decided by the rules:
 * {@code hasDefaultValue} ({@code getDefaultValue() != null} — EMF does not report a missing required value whose
 * type has a default, because it tests {@code eGet(f, false) == null} and a primitive never is) and
 * {@code unsettable} (the neutral model removes a key rather than storing null, so "unset" and "set to null" are
 * one state). Both make conformance under-report, which is the right direction: refusing a legal write is the
 * worse failure.
 *
 * <p>And {@code declaredFeatureNames} is deliberately <b>wider</b> than the checked features: it includes
 * transient features and feature-map members, because EMF's {@code getEStructuralFeature(name)} finds those and
 * the {@code undeclared-feature} rule is judged against what the class answers to, not against what is
 * validated.
 */
public final class EcoreSchemas {

    /** Boxed forms of the primitives an {@code EDataType}'s instance class can be. */
    private static final Map<String, ConformanceSchema.ValueKind> SCALARS = scalars();

    private EcoreSchemas() {
    }

    /** Projects {@code packages} (and their sub-packages) into a schema keyed by {@code EClass} simple name. */
    public static ConformanceSchema of(String metamodelId, List<EPackage> packages) {
        ConformanceSchema.Builder schema = new ConformanceSchema.Builder(metamodelId);
        // Two passes are not needed for subtyping -- eAllSuperTypes is resolvable per class -- but a clash has
        // to be detected across packages, which the builder does by name. Declaring nsURIs are tracked here so
        // that the same class seen twice through one package tree is not mistaken for two.
        Map<String, String> declaringNsUri = new LinkedHashMap<>();
        Set<String> clashes = new LinkedHashSet<>();
        Map<String, ConformanceSchema.SchemaClass> byName = new LinkedHashMap<>();
        for (EPackage pkg : packages) {
            project(pkg, byName, declaringNsUri, clashes);
        }
        for (ConformanceSchema.SchemaClass declared : byName.values()) {
            schema.add(declared);
        }
        return new ConformanceSchema(metamodelId, byName, clashes);
    }

    private static void project(EPackage pkg, Map<String, ConformanceSchema.SchemaClass> byName,
                                Map<String, String> declaringNsUri, Set<String> clashes) {
        for (EClassifier classifier : pkg.getEClassifiers()) {
            if (classifier instanceof EClass eClass && eClass.getName() != null) {
                String name = eClass.getName();
                String previous = declaringNsUri.get(name);
                if (previous == null) {
                    byName.put(name, classOf(eClass));
                    declaringNsUri.put(name, String.valueOf(pkg.getNsURI()));
                } else if (!previous.equals(String.valueOf(pkg.getNsURI()))) {
                    // Two packages of one artifact, one simple name: which class an element meant cannot be
                    // recovered, so it is a violation rather than a guess.
                    clashes.add(name);
                }
            }
        }
        for (EPackage sub : pkg.getESubpackages()) {
            project(sub, byName, declaringNsUri, clashes);
        }
    }

    private static ConformanceSchema.SchemaClass classOf(EClass eClass) {
        Set<String> conformsTo = new LinkedHashSet<>();
        conformsTo.add(eClass.getName());
        for (EClass superType : eClass.getEAllSuperTypes()) {
            if (superType.getName() != null) {
                conformsTo.add(superType.getName());
            }
        }
        Set<String> declaredNames = new LinkedHashSet<>();
        List<ConformanceSchema.Feature> checked = new ArrayList<>();
        for (EStructuralFeature feature : eClass.getEAllStructuralFeatures()) {
            if (feature.getName() == null) {
                continue;
            }
            declaredNames.add(feature.getName()); // wider than `checked` on purpose -- see the class comment
            if (feature.isTransient() || EmfFeatureMaps.isFeatureMapMember(feature)) {
                continue; // not persisted by the mapper: a computed view, or a member the group carries
            }
            ConformanceSchema.Feature projected = featureOf(eClass, feature);
            if (projected != null) {
                checked.add(projected);
            }
        }
        return new ConformanceSchema.SchemaClass(
                eClass.getName(), eClass.isAbstract(), conformsTo, declaredNames, checked);
    }

    private static ConformanceSchema.Feature featureOf(EClass eClass, EStructuralFeature feature) {
        String name = feature.getName();
        int lower = feature.getLowerBound();
        int upper = feature.getUpperBound();
        boolean many = feature.isMany();
        if (feature instanceof EAttribute attribute) {
            if (EmfFeatureMaps.isFeatureMapFeature(attribute)) {
                // The group's storage holds entries, not datatype values, so only the count is checkable.
                return new ConformanceSchema.Feature(name, ConformanceSchema.FeatureKind.FEATURE_MAP_GROUP,
                        lower, upper, many, typeName(attribute), ConformanceSchema.ValueKind.UNCHECKED,
                        List.of(), attribute.getDefaultValue() != null, attribute.isUnsettable(), null,
                        false, null, false, uniqueMembersOf(eClass, attribute));
            }
            ConformanceSchema.ValueKind kind = valueKindOf(attribute);
            List<String> literals = literalsOf(attribute);
            return new ConformanceSchema.Feature(name, ConformanceSchema.FeatureKind.ATTRIBUTE,
                    lower, upper, many, typeName(attribute), kind, literals,
                    attribute.getDefaultValue() != null, attribute.isUnsettable(), null);
        }
        if (feature instanceof EReference reference) {
            if (EmfMaps.isMapFeature(reference)) {
                // Map cells live on the owner rather than as reference targets; the count is still checkable.
                return new ConformanceSchema.Feature(name, ConformanceSchema.FeatureKind.MAP_GROUP,
                        lower, upper, many, typeName(reference), ConformanceSchema.ValueKind.UNCHECKED,
                        List.of(), false, reference.isUnsettable(), null);
            }
            EClass target = reference.getEReferenceType();
            // Null when the artifact did not carry the target's class -- a cross-metamodel href that did not
            // travel. Recorded as absent so the rules skip the type check rather than compare against a proxy,
            // which would pass for everything.
            String targetName = target == null || target.eIsProxy() ? null : target.getName();
            // The structural facts commit validation checks (design note metamodel-aware-merging.md, step 1). An
            // opposite is recorded for a cross-reference pair only: a containment's opposite is its container end,
            // which the neutral model does not store.
            EReference opposite = reference.getEOpposite();
            String oppositeName = opposite == null || reference.isContainment() || reference.isContainer()
                    ? null : opposite.getName();
            return new ConformanceSchema.Feature(name, ConformanceSchema.FeatureKind.REFERENCE,
                    lower, upper, many, typeName(reference), ConformanceSchema.ValueKind.UNCHECKED,
                    List.of(), false, reference.isUnsettable(), targetName,
                    reference.isContainment(), oppositeName, many && reference.isUnique(), Set.of(),
                    many ? eKeysOf(reference) : List.of());
        }
        return null;
    }

    /** The literal names of an enum-typed attribute, in declaration order; empty for anything else. */
    /**
     * The members of {@code group} on {@code eClass} that hold each value at most once — every reference member, and
     * every attribute member declared unique, as EMF's own feature maps enforce.
     */
    private static Set<String> uniqueMembersOf(EClass eClass, EAttribute group) {
        Set<String> members = new java.util.TreeSet<>();
        for (EStructuralFeature member : eClass.getEAllStructuralFeatures()) {
            if (member.getName() != null && EmfFeatureMaps.isFeatureMapMember(member)
                    && org.eclipse.emf.ecore.util.ExtendedMetaData.INSTANCE.getGroup(member) == group
                    && (member instanceof EReference || member.isUnique())) {
                members.add(member.getName());
            }
        }
        return members;
    }

    /**
     * The reference's {@code eKeys}, in order, or none when any of them cannot be compared: one the mapper does not store
     * (transient, or carried by a feature map), one that did not travel with the artifact, or an array, which EMF
     * compares by identity. Half a key would report elements that differ in the other half.
     */
    private static List<String> eKeysOf(EReference reference) {
        List<String> names = new ArrayList<>();
        for (EAttribute key : reference.getEKeys()) {
            Class<?> held = key.eIsProxy() || key.getEAttributeType() == null
                    ? null : key.getEAttributeType().getInstanceClass();
            if (key.eIsProxy() || key.getName() == null || key.isTransient() || EmfFeatureMaps.isFeatureMapFeature(key)
                    || EmfFeatureMaps.isFeatureMapMember(key) || held != null && held.isArray()) {
                return List.of();
            }
            names.add(key.getName());
        }
        return names;
    }

    private static List<String> literalsOf(EAttribute attribute) {
        if (!(attribute.getEType() instanceof EEnum eEnum)) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (EEnumLiteral literal : eEnum.getELiterals()) {
            names.add(literal.getName());
        }
        return names;
    }

    /**
     * What an attribute's values must be.
     *
     * <p>The order of the branches is the mapper's: an enum travels as its literal name; a native scalar travels
     * as itself; anything else travels as its EMF factory string. {@code UNCHECKED} covers the two cases the
     * Ecore validator already declined to judge — an attribute whose type is not a datatype (a malformed
     * metamodel, not a model fault) and a dynamic datatype with no Java class to compare a value against.
     */
    private static ConformanceSchema.ValueKind valueKindOf(EAttribute attribute) {
        if (!(attribute.getEType() instanceof EDataType dataType)) {
            return ConformanceSchema.ValueKind.UNCHECKED;
        }
        if (dataType instanceof EEnum) {
            return ConformanceSchema.ValueKind.ENUM;
        }
        Class<?> instanceClass = dataType.getInstanceClass();
        if (instanceClass == null) {
            return ConformanceSchema.ValueKind.UNCHECKED;
        }
        if (EmfEnums.isNativeScalar(dataType)) {
            ConformanceSchema.ValueKind kind = SCALARS.get(instanceClass.getName());
            // A native scalar whose class is not in the table would be a new entry in EmfEnums that this table
            // has not learned about; UNCHECKED is the safe reading, since over-reporting is the worse failure.
            return kind == null ? ConformanceSchema.ValueKind.UNCHECKED : kind;
        }
        return ConformanceSchema.ValueKind.FACTORY_STRING;
    }

    private static String typeName(EStructuralFeature feature) {
        return feature.getEType() == null ? "?" : feature.getEType().getName();
    }

    /** Instance-class name → kind, for both the primitive and the boxed spelling of each scalar. */
    private static Map<String, ConformanceSchema.ValueKind> scalars() {
        Map<String, ConformanceSchema.ValueKind> table = new LinkedHashMap<>();
        table.put(String.class.getName(), ConformanceSchema.ValueKind.STRING);
        table.put(Boolean.class.getName(), ConformanceSchema.ValueKind.BOOLEAN);
        table.put(boolean.class.getName(), ConformanceSchema.ValueKind.BOOLEAN);
        table.put(Byte.class.getName(), ConformanceSchema.ValueKind.BYTE);
        table.put(byte.class.getName(), ConformanceSchema.ValueKind.BYTE);
        table.put(Short.class.getName(), ConformanceSchema.ValueKind.SHORT);
        table.put(short.class.getName(), ConformanceSchema.ValueKind.SHORT);
        table.put(Integer.class.getName(), ConformanceSchema.ValueKind.INT);
        table.put(int.class.getName(), ConformanceSchema.ValueKind.INT);
        table.put(Long.class.getName(), ConformanceSchema.ValueKind.LONG);
        table.put(long.class.getName(), ConformanceSchema.ValueKind.LONG);
        table.put(Float.class.getName(), ConformanceSchema.ValueKind.FLOAT);
        table.put(float.class.getName(), ConformanceSchema.ValueKind.FLOAT);
        table.put(Double.class.getName(), ConformanceSchema.ValueKind.DOUBLE);
        table.put(double.class.getName(), ConformanceSchema.ValueKind.DOUBLE);
        table.put(Character.class.getName(), ConformanceSchema.ValueKind.CHAR);
        table.put(char.class.getName(), ConformanceSchema.ValueKind.CHAR);
        table.put(BigInteger.class.getName(), ConformanceSchema.ValueKind.BIG_INTEGER);
        table.put(BigDecimal.class.getName(), ConformanceSchema.ValueKind.BIG_DECIMAL);
        return Map.copyOf(table);
    }
}
