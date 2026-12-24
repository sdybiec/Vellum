package com.humanfactor.emf.repository.validate;

import com.humanfactor.emf.repository.transport.Json;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Moves a {@link ConformanceSchema} over the wire as JSON, so the server can hand a browser the <b>same
 * projection</b> its own validator enforces (§14.1, ADR 0019 slice 6).
 *
 * <h2>Why the schema travels and the {@code .ecore} does not</h2>
 * A project's {@code .ecore} has been fetchable since ADR 0008 and the browser still could not use it: parsing
 * Ecore means EMF, and EMF does not transpile. Serving the projection instead moves the one step that needs EMF
 * to the side that has it. The browser then runs the same interpreter over the same data as the server, which is
 * the whole reason this is a projection rather than a second validator.
 *
 * <p>This encoding is <b>internal</b>. It is not a published schema language and carries no version negotiation,
 * because both ends ship together: the server writes it and the transpiled engine reads it, from one source tree.
 * An unknown enum name therefore decodes to the <em>cautious</em> value rather than throwing — a browser that
 * refused to validate because one feature's kind was new would stop checking the ninety-nine it understood.
 *
 * <p>Keys are short because a metamodel of a few hundred classes is sent whole, and the long spellings tripled
 * the payload for no reader's benefit. They are listed here rather than inferred: {@code mm} metamodel id,
 * {@code c} classes, {@code a} ambiguous names, {@code n} name, {@code ab} abstract, {@code ct} conformsTo,
 * {@code df} declared feature names, {@code f} checked features, {@code k} kind, {@code lo}/{@code up} bounds,
 * {@code m} many, {@code t} type name, {@code vk} value kind, {@code el} enum literals, {@code hd} has default,
 * {@code un} unsettable, {@code rt} reference type.
 *
 * <p>The encoding is <b>ordered</b>: anything coming off a set is written sorted, because a set has no order of
 * its own and {@code Set.copyOf}'s iteration order is salted per JVM. Encoding one as it iterates writes a
 * different document on every run — which is how this was found, as a committed parity golden going stale with
 * no change to its content. See {@link #sorted}.
 */
public final class ConformanceSchemaCodec {

    private ConformanceSchemaCodec() {
    }

    /** The schema as a JSON string — what a server writes and a browser reads. */
    public static String encode(ConformanceSchema schema) {
        return Json.write(encodeToMap(schema));
    }

    /** The schema as a JSON tree, for a caller that is composing a larger response. */
    public static Map<String, Object> encodeToMap(ConformanceSchema schema) {
        List<Object> classes = new ArrayList<>();
        for (String name : sorted(schema.classNames())) {
            ConformanceSchema.SchemaClass declared = schema.classNamed(name);
            if (declared != null) {
                classes.add(encodeClass(declared));
            }
        }
        return Json.obj(
                "mm", schema.metamodelId(),
                "c", classes,
                "a", sorted(schema.ambiguousNames()));
    }

    private static Map<String, Object> encodeClass(ConformanceSchema.SchemaClass declared) {
        List<Object> features = new ArrayList<>();
        for (ConformanceSchema.Feature feature : declared.checkedFeatures()) {
            features.add(encodeFeature(feature));
        }
        return Json.obj(
                "n", declared.name(),
                "ab", declared.isAbstract(),
                "ct", sorted(declared.conformsTo()),
                "df", sorted(declared.declaredFeatureNames()),
                "f", features);
    }

    /**
     * A set's members in a fixed order — which the sets themselves do not have.
     *
     * <p>{@code Set.copyOf} returns an immutable set whose iteration order is salted per JVM, so encoding one in
     * its own order produces a different document on every run. Three things depend on it not doing that: the
     * committed parity corpus (a golden that reshuffles is stale at random, which is how this was found), a
     * client that caches a schema by its bytes, and anyone diffing two schemas to see what a metamodel upload
     * changed. Nothing reads the order back — {@code conformsTo} and {@code declaredFeatureNames} are set
     * membership tests at both ends — so sorting costs only the sort.
     *
     * <p>The lists are left alone: {@code checkedFeatures} and {@code enumLiterals} carry the metamodel's own
     * order, which is stable and worth preserving (an enum literal's position is part of what it means).
     */
    private static List<String> sorted(Set<String> names) {
        List<String> ordered = new ArrayList<>(names);
        Collections.sort(ordered);
        return ordered;
    }

    private static Map<String, Object> encodeFeature(ConformanceSchema.Feature feature) {
        // Bounds are written as longs because that is what Json reads a number back as; the decode narrows.
        Map<String, Object> encoded = Json.obj(
                "n", feature.name(),
                "k", feature.kind().name(),
                "lo", (long) feature.lowerBound(),
                "up", (long) feature.upperBound(),
                "m", feature.many(),
                "t", feature.typeName(),
                "vk", feature.valueKind().name(),
                "el", new ArrayList<>(feature.enumLiterals()),
                "hd", feature.hasDefaultValue(),
                "un", feature.unsettable(),
                "rt", feature.referenceType());
        // The structural facts are written only when known, so a schema without them encodes exactly as it did
        // before they existed, and an older reader, which ignores keys it does not know, reads the rest unchanged.
        if (feature.containment()) {
            encoded.put("cn", true);
        }
        if (feature.opposite() != null) {
            encoded.put("op", feature.opposite());
        }
        if (feature.unique()) {
            encoded.put("uq", true);
        }
        if (!feature.uniqueMembers().isEmpty()) {
            encoded.put("um", new ArrayList<>(new java.util.TreeSet<>(feature.uniqueMembers())));
        }
        if (!feature.eKeys().isEmpty()) {
            encoded.put("ek", new ArrayList<>(feature.eKeys())); // in order: a composite key is a list, not a set
        }
        return encoded;
    }

    /** Parses a schema from the JSON {@link #encode} wrote. */
    public static ConformanceSchema decode(String json) {
        return decodeFromMap(Json.parseObject(json));
    }

    /** As {@link #decode}, from an already-parsed tree. */
    public static ConformanceSchema decodeFromMap(Map<String, Object> tree) {
        if (tree == null) {
            return new ConformanceSchema("", Map.of(), Set.of());
        }
        Map<String, ConformanceSchema.SchemaClass> classes = new LinkedHashMap<>();
        Object raw = tree.get("c");
        if (raw instanceof List<?> list) {
            for (Object entry : list) {
                if (entry instanceof Map<?, ?> m) {
                    ConformanceSchema.SchemaClass declared = decodeClass(m);
                    classes.put(declared.name(), declared);
                }
            }
        }
        return new ConformanceSchema(text(tree.get("mm")), classes, strings(tree.get("a")));
    }

    private static ConformanceSchema.SchemaClass decodeClass(Map<?, ?> m) {
        List<ConformanceSchema.Feature> features = new ArrayList<>();
        Object raw = m.get("f");
        if (raw instanceof List<?> list) {
            for (Object entry : list) {
                if (entry instanceof Map<?, ?> f) {
                    features.add(decodeFeature(f));
                }
            }
        }
        return new ConformanceSchema.SchemaClass(text(m.get("n")), Boolean.TRUE.equals(m.get("ab")),
                strings(m.get("ct")), strings(m.get("df")), features);
    }

    private static ConformanceSchema.Feature decodeFeature(Map<?, ?> f) {
        return new ConformanceSchema.Feature(
                text(f.get("n")),
                kind(f.get("k")),
                (int) number(f.get("lo")),
                (int) number(f.get("up")),
                Boolean.TRUE.equals(f.get("m")),
                text(f.get("t")),
                valueKind(f.get("vk")),
                new ArrayList<>(strings(f.get("el"))),
                Boolean.TRUE.equals(f.get("hd")),
                Boolean.TRUE.equals(f.get("un")),
                f.get("rt") == null ? null : text(f.get("rt")),
                Boolean.TRUE.equals(f.get("cn")),
                f.get("op") == null ? null : text(f.get("op")),
                Boolean.TRUE.equals(f.get("uq")),
                strings(f.get("um")),
                new ArrayList<>(strings(f.get("ek"))));
    }

    /**
     * A feature kind, defaulting to {@link ConformanceSchema.FeatureKind#ATTRIBUTE} for a name this build does
     * not know.
     *
     * <p>Attribute rather than a throw, and rather than "skip the feature": an unrecognised kind still has
     * bounds, and a multiplicity check is the part of the rules that holds for every kind. Dropping the feature
     * would make an older browser silently stop checking it.
     */
    private static ConformanceSchema.FeatureKind kind(Object raw) {
        String name = text(raw);
        for (ConformanceSchema.FeatureKind candidate : ConformanceSchema.FeatureKind.values()) {
            if (candidate.name().equals(name)) {
                return candidate;
            }
        }
        return ConformanceSchema.FeatureKind.ATTRIBUTE;
    }

    /**
     * A value kind, defaulting to {@link ConformanceSchema.ValueKind#UNCHECKED}.
     *
     * <p>Unchecked is the cautious reading: a kind this build cannot test is one whose values it must not judge,
     * and guessing would make a client report a type mismatch the server does not.
     */
    private static ConformanceSchema.ValueKind valueKind(Object raw) {
        String name = text(raw);
        for (ConformanceSchema.ValueKind candidate : ConformanceSchema.ValueKind.values()) {
            if (candidate.name().equals(name)) {
                return candidate;
            }
        }
        return ConformanceSchema.ValueKind.UNCHECKED;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static long number(Object value) {
        return value instanceof Number n ? n.longValue() : 0L;
    }

    private static Set<String> strings(Object value) {
        Set<String> out = new LinkedHashSet<>();
        if (value instanceof List<?> list) {
            for (Object entry : list) {
                if (entry != null) {
                    out.add(String.valueOf(entry));
                }
            }
        }
        return out;
    }
}
