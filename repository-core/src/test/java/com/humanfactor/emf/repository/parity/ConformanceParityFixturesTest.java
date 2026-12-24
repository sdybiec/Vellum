package com.humanfactor.emf.repository.parity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.transport.Json;
import com.humanfactor.emf.repository.transport.WireCodec;
import com.humanfactor.emf.repository.validate.ConformanceSchema;
import com.humanfactor.emf.repository.validate.ConformanceSchemaCodec;
import com.humanfactor.emf.repository.validate.SchemaModelValidator;
import com.humanfactor.emf.repository.validate.Violation;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * <b>The conformance parity corpus</b> — goldens that let the browser's validator be checked against the server's
 * instead of trusted (§14.1, ADR 0019 slice 6).
 *
 * <h2>What these are for, and what the design already guarantees without them</h2>
 * Slice 6 does not put a second validator in the browser: it moves the rules into one transpilable class, has the
 * EMF side project an {@code .ecore} into data, and runs that one class over that one projection on both sides. So
 * there is no second implementation to diverge — <em>in the source</em>.
 *
 * <p>What remains is the transpile. J2CL is a compiler, and the merge gate next door exists because this
 * repository has already measured a place where it does not reproduce the JVM: {@code Double.toString} defers to
 * JavaScript's number-to-string algorithm, so {@code 1.0} came out as {@code 1}. A validator whose messages embed
 * values and whose type checks are {@code instanceof} over a closed set of boxed types is exactly the shape that
 * could meet the same class of divergence. These fixtures are how that is found by a gate rather than by a user.
 *
 * <h2>The corpus is chosen to exercise what could diverge</h2>
 * Not "a few violations" — the cases are the ones where the two runtimes' primitives differ: every scalar kind
 * (because each is a separate {@code instanceof}), a wrong type for each (because the message names both the
 * expected kind and the value's), enum literals, bounds, a dangling reference and a subtype check. A corpus of
 * only unknown-type violations would be passed by a validator that had lost every type check.
 *
 * <p>Written as JSON next to the merge and digest corpora, replayed by
 * {@code vellum-engine-mergecore/parity/run-parity-conformance.mjs} through the transpiled
 * {@code MergeCoreBundle.validateJson}. Regenerate with
 * {@code mvn test -pl repository-core -Dtest=ConformanceParityFixturesTest -Dvellum.parity.write=true}.
 */
class ConformanceParityFixturesTest {

    private record Case(String name, String description, Supplier<Project> project,
                        Supplier<ConformanceSchema> schema) {
    }

    @Test
    void theCorpusIsWrittenAndStaysFresh() throws IOException {
        boolean write = Boolean.getBoolean("vellum.parity.write");
        Path dir = repoRoot().resolve("vellum-client-web").resolve("parity").resolve("conformance");
        if (write) {
            Files.createDirectories(dir);
        }
        List<Case> cases = cases();
        int withViolations = 0;
        for (Case c : cases) {
            String json = Json.write(fixture(c));
            Path file = dir.resolve(c.name() + ".json");
            if (write) {
                Files.writeString(file, json + "\n");
            } else {
                assertTrue(Files.exists(file),
                        "missing golden fixture " + file + " — regenerate with -Dvellum.parity.write=true");
                assertEquals(json, Files.readString(file).strip(),
                        "golden fixture " + c.name() + " is stale — regenerate with -Dvellum.parity.write=true");
            }
            if (!violationsOf(c).isEmpty()) {
                withViolations++;
            }
        }
        // Polarity, for the reason the digest corpus states it: a corpus of only violating cases is passed by a
        // validator that reports everything, and one of only clean cases by a validator that reports nothing.
        assertTrue(withViolations >= 6,
                "only " + withViolations + " violating case(s); a corpus this thin cannot distinguish a working "
                        + "validator from one that lost its type checks");
        assertTrue(cases.size() - withViolations >= 1,
                "no clean case: a validator that reports a violation for everything would pass this corpus");
    }

    /**
     * The verdicts are reproducible from the fixtures alone — which is what makes them goldens rather than
     * snapshots.
     *
     * <p>Decoding the schema and the project back out of their JSON and re-validating has to give the same
     * answer, or the corpus records something the encoding cannot carry and the browser would be replaying a
     * question the server never asked.
     */
    @Test
    void everyFixtureSurvivesItsOwnEncoding() {
        for (Case c : cases()) {
            ConformanceSchema reread = ConformanceSchemaCodec.decode(
                    ConformanceSchemaCodec.encode(c.schema().get()));
            Project reprojected = WireCodec.decodeProject(
                    Json.parse(Json.write(WireCodec.encodeProject(c.project().get()))));
            List<Violation> direct = violationsOf(c);
            List<Violation> roundTripped = new SchemaModelValidator(reread).validate(reprojected);
            assertEquals(render(direct), render(roundTripped),
                    "fixture " + c.name() + " does not survive its own encoding, so the browser would be "
                            + "replaying a different question than the one the server answered");
        }
    }

    @Test
    void theSchemaCodecRoundTripsEveryFieldTheRulesConsult() {
        ConformanceSchema original = everyScalarSchema();
        ConformanceSchema reread = ConformanceSchemaCodec.decode(ConformanceSchemaCodec.encode(original));

        assertEquals(original.metamodelId(), reread.metamodelId());
        assertEquals(original.classNames(), reread.classNames());
        assertEquals(original.ambiguousNames(), reread.ambiguousNames());
        ConformanceSchema.SchemaClass before = original.classNamed("Thing");
        ConformanceSchema.SchemaClass after = reread.classNamed("Thing");
        assertEquals(before.isAbstract(), after.isAbstract());
        assertEquals(before.conformsTo(), after.conformsTo());
        assertEquals(before.declaredFeatureNames(), after.declaredFeatureNames());
        assertEquals(before.checkedFeatures(), after.checkedFeatures(),
                "a field the rules consult that does not survive the wire is a rule the browser does not run");
        // And the one asymmetry worth pinning by hand: a null reference type must stay null rather than becoming
        // the empty string, because null means "do not check the target's type" and "" means a class called "".
        ConformanceSchema withUnknownTarget = new ConformanceSchema("mm", java.util.Map.of("A",
                new ConformanceSchema.SchemaClass("A", false, Set.of("A"), Set.of("r"),
                        List.of(new ConformanceSchema.Feature("r", ConformanceSchema.FeatureKind.REFERENCE,
                                0, -1, true, "Other", ConformanceSchema.ValueKind.UNCHECKED, List.of(),
                                false, false, null)))), Set.of());
        ConformanceSchema.Feature reference = ConformanceSchemaCodec
                .decode(ConformanceSchemaCodec.encode(withUnknownTarget))
                .classNamed("A").checkedFeatures().get(0);
        assertEquals(null, reference.referenceType(),
                "null is 'the artifact did not carry the target class, so skip the check'; an empty string would "
                        + "be a class named \"\" and the check would fail for everything");
    }

    @Test
    void theEncodingPutsEverySetInAFixedOrderSoAGoldenDoesNotGoStaleAtRandom() {
        // Found by a mutation run: `theCorpusIsWrittenAndStaysFresh` failed with the only difference being the
        // ORDER of the `df` array. `Set.copyOf` returns a set whose iteration order is salted per JVM, so
        // encoding one in its own order writes a different document on every run -- which makes the committed
        // corpus stale at random, a schema uncacheable by its bytes, and two schemas undiffable. Nothing reads
        // the order back (both ends do set membership), so the fix is to sort and the claim is this test.
        Map<String, Object> encoded = ConformanceSchemaCodec.encodeToMap(everyScalarSchema());

        @SuppressWarnings("unchecked")
        Map<String, Object> thing = (Map<String, Object>) ((List<Object>) encoded.get("c")).get(0);
        @SuppressWarnings("unchecked")
        List<String> declared = (List<String>) thing.get("df");
        @SuppressWarnings("unchecked")
        List<String> conformsTo = (List<String>) thing.get("ct");

        assertEquals(ascending(declared), declared, "declared feature names arrive sorted");
        assertEquals(ascending(conformsTo), conformsTo, "and so does the supertype closure");
        assertEquals(12, declared.size(), "and the sort loses nothing: " + declared);
        // The class list too, since `classNames()` comes off a Map.copyOf with the same salted order.
        List<String> classNames = new ArrayList<>();
        for (Object entry : (List<?>) encoded.get("c")) {
            classNames.add(String.valueOf(((Map<?, ?>) entry).get("n")));
        }
        assertEquals(ascending(classNames), classNames);
    }

    private static List<String> ascending(List<String> values) {
        List<String> copy = new ArrayList<>(values);
        java.util.Collections.sort(copy);
        return copy;
    }

    @Test
    void anUnknownEnumNameDecodesToTheCautiousReadingRatherThanThrowing() {
        // A newer server and an older browser ship together, so this should not happen -- but if it does, the
        // browser must keep checking the features it understands rather than stop validating entirely.
        String tampered = ConformanceSchemaCodec.encode(everyScalarSchema())
                .replace("\"vk\":\"INT\"", "\"vk\":\"QUATERNION\"");
        ConformanceSchema decoded = ConformanceSchemaCodec.decode(tampered);

        ConformanceSchema.Feature unknown = decoded.classNamed("Thing").checkedFeatures().stream()
                .filter(f -> "anInt".equals(f.name())).findFirst().orElseThrow();
        assertEquals(ConformanceSchema.ValueKind.UNCHECKED, unknown.valueKind(),
                "an unrecognised kind must not be guessed: guessing makes a client report a type mismatch the "
                        + "server does not");
        // And the rest of the schema still validates -- the whole point of not throwing.
        InMemoryProject p = new InMemoryProject();
        ModelElement thing = ModelElement.create(ModelElementId.fromString("t"), "Thing");
        thing.setAttribute("anInt", "not an int");   // now unchecked
        thing.setAttribute("aString", 7);            // still checked
        p.addElement(thing);
        List<Violation> found = new SchemaModelValidator(decoded).validate(p);
        assertEquals(1, found.size(), found.toString());
        assertEquals("aString", found.get(0).feature());
    }

    // ---- the corpus ----------------------------------------------------------------------------------------

    private static List<Case> cases() {
        return List.of(
                new Case("clean-every-scalar",
                        "every native scalar kind holding a value of its own type: the control that fails a "
                                + "validator which reports a mismatch for everything",
                        ConformanceParityFixturesTest::everyScalarCorrect, ConformanceParityFixturesTest::everyScalarSchema),
                new Case("mismatch-every-scalar",
                        "every native scalar kind holding a String instead: one type-mismatch per kind, and the "
                                + "message names both the expected kind and the value's, which is where the "
                                + "transpile's class metadata would show through",
                        ConformanceParityFixturesTest::everyScalarWrong, ConformanceParityFixturesTest::everyScalarSchema),
                new Case("numeric-boundaries",
                        "Long.MAX_VALUE, a double that JavaScript renders differently from Java, and BigInteger "
                                + "/ BigDecimal -- the kinds the merge gate already measured a divergence in",
                        ConformanceParityFixturesTest::numericEdges, ConformanceParityFixturesTest::everyScalarSchema),
                new Case("enum-and-literals",
                        "an enum value that is not a literal, and one that is not a String at all",
                        ConformanceParityFixturesTest::enumCases, ConformanceParityFixturesTest::enumSchema),
                new Case("bounds",
                        "a many-valued feature under its lower bound and over its upper bound",
                        ConformanceParityFixturesTest::boundsCases, ConformanceParityFixturesTest::boundsSchema),
                new Case("unknown-abstract-and-undeclared",
                        "an element of no declared type, one of an abstract type, and one carrying a feature its "
                                + "class does not declare",
                        ConformanceParityFixturesTest::typeCases, ConformanceParityFixturesTest::typeSchema),
                new Case("references",
                        "a dangling reference, a reference to the wrong class, and a reference to a subtype -- "
                                + "which is legal, and is the case a conformsTo set that lost its supertypes "
                                + "would break",
                        ConformanceParityFixturesTest::referenceCases, ConformanceParityFixturesTest::referenceSchema),
                new Case("required-under-reports",
                        "the two deliberate under-reports: a required feature whose type has a default, and a "
                                + "required unsettable one. Both must report NOTHING",
                        ConformanceParityFixturesTest::underReportCases, ConformanceParityFixturesTest::underReportSchema),
                new Case("structural-clean",
                        "whole pairs, a unique list and a unique feature-map member each holding a value once, a "
                                + "bag member holding one twice, and one container per element: the control for the "
                                + "structural rules, which fails a validator that reports them on everything",
                        ConformanceParityFixturesTest::structuralClean, ConformanceParityFixturesTest::structuralSchema),
                new Case("structural-violations",
                        "a half pair, a unique list naming a target twice, a unique feature-map member holding a "
                                + "value twice, a feature-map entry, a map key and a map value naming absent "
                                + "elements, and an element in two containers -- the rules that came with "
                                + "containment, opposites and uniqueness in the schema",
                        ConformanceParityFixturesTest::structuralViolations,
                        ConformanceParityFixturesTest::structuralSchema),
                new Case("duplicate-keys",
                        "lists keyed by eKeys: a composite key held twice, one half of it shared (allowed), two unset "
                                + "keys, the same key under another owner (allowed), and a floating-point key, whose "
                                + "value the message must leave out because the two runtimes print it differently",
                        ConformanceParityFixturesTest::duplicateKeys, ConformanceParityFixturesTest::keyedSchema));
    }

    private static Object fixture(Case c) {
        List<Object> expected = new ArrayList<>();
        for (Violation violation : violationsOf(c)) {
            expected.add(Json.obj("code", violation.code(), "element", violation.elementId(),
                    "feature", violation.feature(), "message", violation.message()));
        }
        return Json.obj(
                "name", c.name(),
                "description", c.description(),
                "project", WireCodec.encodeProject(c.project().get()),
                "schema", ConformanceSchemaCodec.encodeToMap(c.schema().get()),
                "expected", Json.obj("violations", expected));
    }

    private static List<Violation> violationsOf(Case c) {
        return new SchemaModelValidator(c.schema().get()).validate(c.project().get());
    }

    /** Violations as comparable text, so a mismatch names the case rather than printing two object graphs. */
    private static List<String> render(List<Violation> violations) {
        List<String> out = new ArrayList<>();
        for (Violation violation : violations) {
            out.add(violation.toString());
        }
        return out;
    }

    // ---- schemas -------------------------------------------------------------------------------------------

    private static ConformanceSchema everyScalarSchema() {
        List<ConformanceSchema.Feature> features = new ArrayList<>();
        features.add(scalar("aString", ConformanceSchema.ValueKind.STRING, "EString"));
        features.add(scalar("aBoolean", ConformanceSchema.ValueKind.BOOLEAN, "EBoolean"));
        features.add(scalar("aByte", ConformanceSchema.ValueKind.BYTE, "EByte"));
        features.add(scalar("aShort", ConformanceSchema.ValueKind.SHORT, "EShort"));
        features.add(scalar("anInt", ConformanceSchema.ValueKind.INT, "EInt"));
        features.add(scalar("aLong", ConformanceSchema.ValueKind.LONG, "ELong"));
        features.add(scalar("aFloat", ConformanceSchema.ValueKind.FLOAT, "EFloat"));
        features.add(scalar("aDouble", ConformanceSchema.ValueKind.DOUBLE, "EDouble"));
        features.add(scalar("aChar", ConformanceSchema.ValueKind.CHAR, "EChar"));
        features.add(scalar("aBigInteger", ConformanceSchema.ValueKind.BIG_INTEGER, "EBigInteger"));
        features.add(scalar("aBigDecimal", ConformanceSchema.ValueKind.BIG_DECIMAL, "EBigDecimal"));
        features.add(scalar("aCustom", ConformanceSchema.ValueKind.FACTORY_STRING, "Isbn"));
        return one("Thing", false, features);
    }

    private static ConformanceSchema enumSchema() {
        return one("Thing", false, List.of(new ConformanceSchema.Feature("category",
                ConformanceSchema.FeatureKind.ATTRIBUTE, 0, 1, false, "BookCategory",
                ConformanceSchema.ValueKind.ENUM, List.of("Mystery", "ScienceFiction", "Biography"),
                false, false, null)));
    }

    private static ConformanceSchema boundsSchema() {
        return one("Thing", false, List.of(
                new ConformanceSchema.Feature("atLeastTwo", ConformanceSchema.FeatureKind.ATTRIBUTE,
                        2, -1, true, "EString", ConformanceSchema.ValueKind.STRING, List.of(), false, false, null),
                new ConformanceSchema.Feature("atMostTwo", ConformanceSchema.FeatureKind.ATTRIBUTE,
                        0, 2, true, "EString", ConformanceSchema.ValueKind.STRING, List.of(), false, false, null)));
    }

    private static ConformanceSchema typeSchema() {
        java.util.Map<String, ConformanceSchema.SchemaClass> classes = new java.util.LinkedHashMap<>();
        classes.put("Thing", new ConformanceSchema.SchemaClass("Thing", false, Set.of("Thing"), Set.of("name"),
                List.of(scalar("name", ConformanceSchema.ValueKind.STRING, "EString"))));
        classes.put("Shape", new ConformanceSchema.SchemaClass("Shape", true, Set.of("Shape"), Set.of(), List.of()));
        return new ConformanceSchema("mm:parity", classes, Set.of());
    }

    private static ConformanceSchema referenceSchema() {
        java.util.Map<String, ConformanceSchema.SchemaClass> classes = new java.util.LinkedHashMap<>();
        classes.put("Writer", new ConformanceSchema.SchemaClass("Writer", false, Set.of("Writer"), Set.of(),
                List.of()));
        classes.put("Novelist", new ConformanceSchema.SchemaClass("Novelist", false,
                // Its own name plus the supertype's: the set that replaces isSuperTypeOf.
                new LinkedHashSet<>(List.of("Novelist", "Writer")), Set.of(), List.of()));
        classes.put("Publisher", new ConformanceSchema.SchemaClass("Publisher", false, Set.of("Publisher"),
                Set.of(), List.of()));
        classes.put("Book", new ConformanceSchema.SchemaClass("Book", false, Set.of("Book"), Set.of("author"),
                List.of(new ConformanceSchema.Feature("author", ConformanceSchema.FeatureKind.REFERENCE,
                        0, -1, true, "Writer", ConformanceSchema.ValueKind.UNCHECKED, List.of(), false, false,
                        "Writer"))));
        return new ConformanceSchema("mm:parity", classes, Set.of());
    }

    private static ConformanceSchema underReportSchema() {
        return one("Thing", false, List.of(
                // Required, but its type has a default: EMF would not report it either.
                new ConformanceSchema.Feature("defaulted", ConformanceSchema.FeatureKind.ATTRIBUTE,
                        1, 1, false, "EInt", ConformanceSchema.ValueKind.INT, List.of(), true, false, null),
                // Required and unsettable: the neutral model cannot tell "unset" from "set to null".
                new ConformanceSchema.Feature("unsettable", ConformanceSchema.FeatureKind.ATTRIBUTE,
                        1, 1, false, "EString", ConformanceSchema.ValueKind.STRING, List.of(), false, true, null),
                // Required with neither excuse: this one IS reported, so the fixture is not vacuous.
                new ConformanceSchema.Feature("plainlyRequired", ConformanceSchema.FeatureKind.ATTRIBUTE,
                        1, 1, false, "EString", ConformanceSchema.ValueKind.STRING, List.of(), false, false, null)));
    }

    /** A Person with a single-with-single pair, a unique list, containment, a feature map and a map. */
    private static ConformanceSchema structuralSchema() {
        return one("Person", false, List.of(
                structuralReference("left", 1, false, "right", false),
                structuralReference("right", 1, false, "left", false),
                structuralReference("refs", -1, false, null, true),
                structuralReference("parts", -1, true, null, false),
                new ConformanceSchema.Feature("mixed", ConformanceSchema.FeatureKind.FEATURE_MAP_GROUP, 0, -1, true,
                        "EFeatureMapEntry", ConformanceSchema.ValueKind.UNCHECKED, List.of(), false, false, null,
                        false, null, false, Set.of("cite")),
                new ConformanceSchema.Feature("links", ConformanceSchema.FeatureKind.MAP_GROUP, 0, -1, true,
                        "Link", ConformanceSchema.ValueKind.UNCHECKED, List.of(), false, false, null),
                // The feature map's members: declared, so an entry under them is not an undeclared feature.
                new ConformanceSchema.Feature("cite", ConformanceSchema.FeatureKind.REFERENCE, 0, -1, true,
                        "Person", ConformanceSchema.ValueKind.UNCHECKED, List.of(), false, false, "Person"),
                new ConformanceSchema.Feature("note", ConformanceSchema.FeatureKind.REFERENCE, 0, -1, true,
                        "Person", ConformanceSchema.ValueKind.UNCHECKED, List.of(), false, false, "Person")));
    }

    private static ConformanceSchema.Feature structuralReference(String name, int upper, boolean containment,
                                                                 String opposite, boolean unique) {
        return new ConformanceSchema.Feature(name, ConformanceSchema.FeatureKind.REFERENCE, 0, upper, upper != 1,
                "Person", ConformanceSchema.ValueKind.UNCHECKED, List.of(), false, false, "Person",
                containment, opposite, unique, Set.of());
    }

    private static ConformanceSchema.Feature scalar(String name, ConformanceSchema.ValueKind kind, String type) {
        return new ConformanceSchema.Feature(name, ConformanceSchema.FeatureKind.ATTRIBUTE, 0, 1, false,
                type, kind, List.of(), false, false, null);
    }

    private static ConformanceSchema one(String name, boolean isAbstract,
                                         List<ConformanceSchema.Feature> features) {
        Set<String> declared = new LinkedHashSet<>();
        for (ConformanceSchema.Feature feature : features) {
            declared.add(feature.name());
        }
        return new ConformanceSchema("mm:parity", java.util.Map.of(name,
                new ConformanceSchema.SchemaClass(name, isAbstract, Set.of(name), declared, features)), Set.of());
    }

    // ---- projects ------------------------------------------------------------------------------------------

    private static Project everyScalarCorrect() {
        InMemoryProject p = new InMemoryProject();
        ModelElement t = ModelElement.create(ModelElementId.fromString("t"), "Thing");
        t.setAttribute("aString", "text");
        t.setAttribute("aBoolean", Boolean.TRUE);
        t.setAttribute("aByte", (byte) 7);
        t.setAttribute("aShort", (short) 9);
        t.setAttribute("anInt", 11);
        t.setAttribute("aLong", 13L);
        t.setAttribute("aFloat", 1.5f);
        t.setAttribute("aDouble", 2.5d);
        t.setAttribute("aChar", 'x');
        t.setAttribute("aBigInteger", BigInteger.valueOf(17));
        t.setAttribute("aBigDecimal", new BigDecimal("19.21"));
        t.setAttribute("aCustom", "978-0-00-000000-0");
        p.addElement(t);
        return p;
    }

    private static Project everyScalarWrong() {
        InMemoryProject p = new InMemoryProject();
        ModelElement t = ModelElement.create(ModelElementId.fromString("t"), "Thing");
        // A String where each non-String kind belongs, and an Integer where the String belongs, so no kind is
        // left able to pass by accident.
        t.setAttribute("aString", 1);
        t.setAttribute("aBoolean", "true");
        t.setAttribute("aByte", "7");
        t.setAttribute("aShort", "9");
        t.setAttribute("anInt", "11");
        t.setAttribute("aLong", "13");
        t.setAttribute("aFloat", "1.5");
        t.setAttribute("aDouble", "2.5");
        t.setAttribute("aChar", "x");
        t.setAttribute("aBigInteger", "17");
        t.setAttribute("aBigDecimal", "19.21");
        t.setAttribute("aCustom", 5);
        p.addElement(t);
        return p;
    }

    private static Project numericEdges() {
        InMemoryProject p = new InMemoryProject();
        ModelElement t = ModelElement.create(ModelElementId.fromString("t"), "Thing");
        t.setAttribute("aLong", Long.MAX_VALUE);
        t.setAttribute("aDouble", 1.0e21d);     // Java prints 1.0E21, JavaScript 1e+21
        t.setAttribute("aFloat", 1.0f);         // Java prints 1.0, JavaScript 1
        t.setAttribute("aBigInteger", new BigInteger("123456789012345678901234567890"));
        t.setAttribute("aBigDecimal", new BigDecimal("0.1000000000000000055511151231257827"));
        t.setAttribute("anInt", Integer.MIN_VALUE);
        p.addElement(t);
        return p;
    }

    private static Project enumCases() {
        InMemoryProject p = new InMemoryProject();
        ModelElement ok = ModelElement.create(ModelElementId.fromString("ok"), "Thing");
        ok.setAttribute("category", "Mystery");
        ModelElement ghost = ModelElement.create(ModelElementId.fromString("ghost"), "Thing");
        ghost.setAttribute("category", "Westerns");
        ModelElement notAString = ModelElement.create(ModelElementId.fromString("num"), "Thing");
        notAString.setAttribute("category", 3);
        p.addElement(ok);
        p.addElement(ghost);
        p.addElement(notAString);
        return p;
    }

    private static Project boundsCases() {
        InMemoryProject p = new InMemoryProject();
        ModelElement few = ModelElement.create(ModelElementId.fromString("few"), "Thing");
        few.attributeValues("atLeastTwo").add("only one");
        ModelElement many = ModelElement.create(ModelElementId.fromString("many"), "Thing");
        many.attributeValues("atMostTwo").add("a");
        many.attributeValues("atMostTwo").add("b");
        many.attributeValues("atMostTwo").add("c");
        p.addElement(few);
        p.addElement(many);
        return p;
    }

    private static Project typeCases() {
        InMemoryProject p = new InMemoryProject();
        p.addElement(ModelElement.create(ModelElementId.fromString("ghost"), "Periodical"));
        p.addElement(ModelElement.create(ModelElementId.fromString("abs"), "Shape"));
        ModelElement extra = ModelElement.create(ModelElementId.fromString("extra"), "Thing");
        extra.setAttribute("nosuch", "value");
        p.addElement(extra);
        return p;
    }

    private static Project referenceCases() {
        InMemoryProject p = new InMemoryProject();
        p.addElement(ModelElement.create(ModelElementId.fromString("w"), "Writer"));
        p.addElement(ModelElement.create(ModelElementId.fromString("n"), "Novelist"));
        p.addElement(ModelElement.create(ModelElementId.fromString("pub"), "Publisher"));
        ModelElement book = ModelElement.create(ModelElementId.fromString("b"), "Book");
        book.references("author").add(ModelElementId.fromString("w"));     // exact type: fine
        book.references("author").add(ModelElementId.fromString("n"));     // subtype: also fine
        book.references("author").add(ModelElementId.fromString("pub"));   // wrong class
        book.references("author").add(ModelElementId.fromString("gone"));  // not in the project
        p.addElement(book);
        return p;
    }

    private static InMemoryProject people(int n) {
        InMemoryProject p = new InMemoryProject();
        for (int i = 0; i < n; i++) {
            p.addElement(ModelElement.create(ModelElementId.fromString("p" + i), "Person"));
        }
        return p;
    }

    private static ModelElementId pid(String id) {
        return ModelElementId.fromString(id);
    }

    private static ConformanceSchema keyedSchema() {
        return one("Person", false, List.of(
                scalar("first", ConformanceSchema.ValueKind.STRING, "EString"),
                scalar("rank", ConformanceSchema.ValueKind.INT, "EInt"),
                scalar("score", ConformanceSchema.ValueKind.DOUBLE, "EDouble"),
                keyedList("staff", List.of("rank", "first")), keyedList("scored", List.of("score"))));
    }

    private static ConformanceSchema.Feature keyedList(String name, List<String> keys) {
        return new ConformanceSchema.Feature(name, ConformanceSchema.FeatureKind.REFERENCE, 0, -1, true,
                "Person", ConformanceSchema.ValueKind.UNCHECKED, List.of(), false, false, "Person",
                false, null, true, Set.of(), keys);
    }

    private static Project duplicateKeys() {
        InMemoryProject p = people(8);
        for (int i : List.of(1, 2, 3)) {
            p.element(pid("p" + i)).setAttribute("first", i == 3 ? "Bob" : "Ada");
            p.element(pid("p" + i)).setAttribute("rank", 7);
        }
        p.element(pid("p0")).references("staff").addAll(
                List.of(pid("p1"), pid("p2"), pid("p3"), pid("p4"), pid("p5")));
        p.element(pid("p1")).references("staff").add(pid("p2"));
        p.element(pid("p6")).setAttribute("score", 1.0d);
        p.element(pid("p7")).setAttribute("score", 1.0d);
        p.element(pid("p0")).references("scored").addAll(List.of(pid("p6"), pid("p7")));
        return p;
    }

    private static Project structuralClean() {
        InMemoryProject p = people(4);
        p.element(pid("p0")).references("left").add(pid("p1"));
        p.element(pid("p1")).references("right").add(pid("p0"));
        p.element(pid("p0")).references("refs").addAll(List.of(pid("p1"), pid("p2")));
        p.element(pid("p0")).references("parts").add(pid("p3"));
        p.element(pid("p0")).featureMap("mixed").add(com.humanfactor.emf.repository.model.FeatureMapEntry.ref("cite", pid("p1")));
        p.element(pid("p0")).featureMap("mixed").add(com.humanfactor.emf.repository.model.FeatureMapEntry.ref("note", pid("p2")));
        p.element(pid("p0")).featureMap("mixed").add(com.humanfactor.emf.repository.model.FeatureMapEntry.ref("note", pid("p2")));
        p.element(pid("p0")).mapValues("links").put("k", com.humanfactor.emf.repository.model.MapValue.ref(pid("p1")));
        return p;
    }

    private static Project structuralViolations() {
        InMemoryProject p = people(4);
        p.element(pid("p0")).references("left").add(pid("p1"));                  // p1.right is empty: half pair
        p.element(pid("p0")).references("refs").addAll(List.of(pid("p2"), pid("p2")));   // unique, twice
        p.element(pid("p0")).references("parts").add(pid("p3"));
        p.element(pid("p1")).references("parts").add(pid("p3"));                 // a second container
        p.element(pid("p2")).featureMap("mixed").add(com.humanfactor.emf.repository.model.FeatureMapEntry.ref("cite", pid("p1")));
        p.element(pid("p2")).featureMap("mixed").add(com.humanfactor.emf.repository.model.FeatureMapEntry.ref("cite", pid("p1")));  // unique member, twice
        p.element(pid("p2")).featureMap("mixed").add(com.humanfactor.emf.repository.model.FeatureMapEntry.ref("note", pid("gone")));
        p.element(pid("p2")).mapValues("links").put("k", com.humanfactor.emf.repository.model.MapValue.ref(pid("gone")));
        p.element(pid("p2")).mapValues("links").put(pid("gone2"), com.humanfactor.emf.repository.model.MapValue.datatype("v"));
        return p;
    }

    private static Project underReportCases() {
        InMemoryProject p = new InMemoryProject();
        // Nothing set at all: of the three required features, only the third is reported.
        p.addElement(ModelElement.create(ModelElementId.fromString("bare"), "Thing"));
        return p;
    }

    private static Path repoRoot() {
        Path here = Path.of("").toAbsolutePath();
        for (Path candidate = here; candidate != null; candidate = candidate.getParent()) {
            if (Files.exists(candidate.resolve("vellum-client-web"))) {
                return candidate;
            }
        }
        throw new IllegalStateException("repository root not found from " + here);
    }

    @Test
    void theUnderReportsAreReallyUnderReports() {
        // Asserted here as well as encoded in the fixture, because this is the pair most likely to be "fixed"
        // by someone who reads the schema and not the reason: reporting them would refuse legal writes.
        List<Violation> found = new SchemaModelValidator(underReportSchema()).validate(underReportCases());
        assertEquals(1, found.size(), "only the plainly-required feature is reported: " + found);
        assertEquals("plainlyRequired", found.get(0).feature());
        assertFalse(render(found).toString().contains("defaulted"));
        assertFalse(render(found).toString().contains("unsettable"));
    }
}
