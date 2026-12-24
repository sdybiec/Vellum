package com.humanfactor.emf.repository.validate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import com.humanfactor.emf.repository.operation.ReparentOperation;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * <b>Two elements of one list with the same {@code eKeys}</b> (design note {@code ekeys-support.md}, step 1), asked of a
 * whole project, incrementally of a change, and, where violations are refused, of what the change introduced.
 *
 * <p>The incremental cases that matter are the ones whose operation never names the list: a rename, which names the
 * element, and a move, which is recorded against the child. {@code repository-emf} compares the rule with EMF's own.
 */
class DuplicateKeysTest {

    private static final LogMessage LOG = new LogMessage("test", Instant.EPOCH, "change");

    // ---- the rule -------------------------------------------------------------------------------------------------

    @Test
    void twoElementsOfOneListWithTheSameWholeKeyAreReportedOnTheList() {
        InMemoryProject p = depts(person("a", "Ada", "L"), person("b", "Ada", "L"), person("c", "Ada", "K"));
        List<Violation> found = validator().validate(p);
        assertEquals(List.of("[duplicate-key] d1.staff: holds 'a', 'b' with the same key (first 'Ada', last 'L')"),
                found.stream().map(Violation::toString).toList());
    }

    @Test
    void aKeyIsLocalToItsOwner() {
        InMemoryProject p = depts(person("a", "Ada", "L"));
        p.addElement(person("b", "Ada", "L"));
        p.element(id("d2")).references("staff").add(id("b"));
        assertEquals(List.of(), validator().validate(p));
    }

    @Test
    void anUnsetKeyIsAValueLikeAnyOther() {
        assertEquals(List.of(DuplicateKeys.CODE), codes(validator().validate(
                depts(person("a", null, null), person("b", null, null)))), "both wholly unset, as in EMF");
        assertEquals(List.of(), validator().validate(depts(person("a", null, "L"), person("b", null, null))));
    }

    @Test
    void aSchemaWithoutKeysReportsNothing() {
        assertEquals(List.of(), new SchemaModelValidator(schema(List.of())).validate(
                depts(person("a", "Ada", "L"), person("b", "Ada", "L"))));
    }

    // ---- incrementally ----------------------------------------------------------------------------------------------

    @Test
    void aRenameIsJudgedOnTheListItNeverNames() {
        assertIncremental(depts(person("a", "Ada", "L"), person("b", "Bob", "L")), rename("b", "Bob", "Ada"));
    }

    @Test
    void aRenameInsideACompositeIsToo() {
        assertIncremental(depts(person("a", "Ada", "L"), person("b", "Bob", "L")),
                new CompositeOperation(List.of(rename("b", "Bob", "Ada")), id("b")));
    }

    @Test
    void aMoveIsJudgedOnTheListItLandsIn() {
        InMemoryProject p = depts(person("a", "Ada", "L"));
        p.addElement(person("b", "Ada", "L"));
        p.element(id("d2")).references("staff").add(id("b"));
        assertIncremental(p, new ReparentOperation(id("b"), id("d2"), "staff", 0, id("d1"), "staff", 1));
    }

    @Test
    void anAddIsJudgedOnItsOwnList() {
        assertIncremental(depts(person("a", "Ada", "L")), hire("b", "Ada", "L", 1));
    }

    @Test
    void anEditOfAnAttributeThatIsNoKeyIsNotChargedTheScan() {
        InMemoryProject p = depts(person("a", "Ada", "L"), person("b", "Ada", "L"));
        AbstractOperation note = new AttributeOperation(id("a"), "note", null, "x");
        note.apply(p);
        assertEquals(List.of(), validator().validate(p, change(note)), "judged on a conformant base, which this is not");
    }

    // ---- what a refusing project refuses --------------------------------------------------------------------------------

    @Test
    void anOldDuplicateIsNotRefused() {
        Project base = depts(person("a", "Ada", "L"), person("b", "Ada", "L"), person("c", "Cy", "K"));
        assertRefused(0, base, new AttributeOperation(id("c"), "note", null, "x"));
        assertRefused(0, base, new AttributeOperation(id("a"), "note", null, "x"));
        assertRefused(0, base, rename("c", "Cy", "Di"));
    }

    @Test
    void aNewOneIsRefusedBesideAnOldOne() {
        Project base = depts(person("a", "Ada", "L"), person("b", "Ada", "L"),
                person("c", "Cy", "K"), person("d", "Di", "K"));
        List<Violation> refused = assertRefused(1, base, rename("d", "Di", "Cy"));
        assertTrue(refused.get(0).message().contains("'c', 'd'"), refused::toString);
    }

    @Test
    void mendingOneDuplicateDoesNotPayForAnother() {
        Project base = depts(person("a", "Ada", "L"), person("b", "Ada", "L"), person("c", "Cy", "L"));
        assertRefused(1, base, rename("b", "Ada", "Cy")); // one duplicate before, one after, and not the same one
    }

    @Test
    void aThirdElementJoiningAnOldDuplicateIsRefused() {
        assertRefused(1, depts(person("a", "Ada", "L"), person("b", "Ada", "L")), hire("c", "Ada", "L", 2));
    }

    @Test
    void aDuplicateThatMovedToAnotherKeyTogetherIsNotNew() {
        // Equal before, equal after, and in the list both times: the pair is an old one, whatever its key is now.
        assertRefused(0, depts(person("a", "Ada", "L"), person("b", "Ada", "L")),
                rename("a", "Ada", "Eve"), rename("b", "Ada", "Eve"));
    }

    @Test
    void twoWhoSharedAKeyInDifferentListsAreNewWhenTheyMeet() {
        InMemoryProject p = depts(person("a", "Ada", "L"));
        p.addElement(person("b", "Ada", "L"));
        p.element(id("d2")).references("staff").add(id("b"));
        assertRefused(1, p, new ReparentOperation(id("b"), id("d2"), "staff", 0, id("d1"), "staff", 1));
    }

    @Test
    void otherViolationsAreRefusedAsTheyWere() {
        InMemoryProject p = depts(person("a", "Ada", "L"), person("b", "Ada", "L"));
        p.element(id("d2")).references("staff").add(id("gone")); // there before, and still refused for
        assertRefused(1, p, new AttributeOperation(id("a"), "note", null, "x"));
    }

    @Test
    void theStateBeforeIsAskedForOnlyWhenADuplicateInvolvesTheChange() {
        InMemoryProject p = depts(person("a", "Ada", "L"), person("b", "Ada", "L"), person("c", "Cy", "K"));
        List<AbstractOperation> elsewhere = List.of(new AttributeOperation(id("c"), "note", null, "x"));
        List<Violation> found = validator().validate(p);
        assertEquals(List.of(), DuplicateKeys.refusing(found, validator(), p, elsewhere, () -> {
            throw new AssertionError("resolved the base for a change that names no part of the duplicate");
        }));
        List<Violation> none = List.of();
        assertSame(none, DuplicateKeys.refusing(none, validator(), p, elsewhere, () -> {
            throw new AssertionError("resolved the base with nothing to judge");
        }));
        assertSame(found, DuplicateKeys.refusing(found, project -> found, p, elsewhere, () -> p),
                "a validator that cannot say what the keys are is taken at its word");
    }

    // ---- the schema ------------------------------------------------------------------------------------------------------

    @Test
    void theCodecKeepsTheKeysInOrderAndWritesNothingForASchemaWithoutThem() {
        ConformanceSchema.Feature back = ConformanceSchemaCodec.decode(ConformanceSchemaCodec.encode(
                schema(List.of("last", "first", "a", "z", "m")))).classNamed("Dept").checkedFeatures().get(0);
        assertEquals(List.of("last", "first", "a", "z", "m"), back.eKeys());
        assertFalse(ConformanceSchemaCodec.encode(schema(List.of())).contains("\"ek\""));
    }

    @Test
    void onlyASchemaWithKeysAsksForANewProof() {
        String without = new SchemaModelValidator(schema(List.of())).provenance();
        assertEquals(SchemaModelValidator.class.getName() + "/test", without, "a stored proof that still holds");
        assertFalse(without.equals(validator().provenance()), "a proof made before keys were checked still vouches");
    }

    // ---- harness ---------------------------------------------------------------------------------------------------------

    private static void assertIncremental(InMemoryProject p, AbstractOperation op) {
        assertEquals(List.of(), validator().validate(p), "the base must conform");
        op.apply(p);
        List<Violation> found = validator().validate(p, change(op));
        assertEquals(List.of(DuplicateKeys.CODE), codes(found));
        assertEquals(validator().validate(p), found, "incrementally, what a full pass finds");
    }

    private static List<Violation> assertRefused(int count, Project base, AbstractOperation... ops) {
        Project resulting = base.copy();
        for (AbstractOperation op : ops) {
            op.apply(resulting);
        }
        List<Violation> refused = DuplicateKeys.refusing(validator().validate(resulting), validator(), resulting,
                List.of(ops), () -> base);
        assertEquals(count, refused.size(), refused::toString);
        return refused;
    }

    private static AbstractOperation rename(String who, String from, String to) {
        return new AttributeOperation(id(who), "first", from, to);
    }

    private static AbstractOperation hire(String who, String first, String last, int at) {
        return new CompositeOperation(List.of(new CreateDeleteOperation(person(who, first, last), false),
                new MultiReferenceOperation(id("d1"), "staff", true, at, List.of(id(who)))), id(who));
    }

    /** Two departments, the first employing {@code staff}. */
    private static InMemoryProject depts(ModelElement... staff) {
        InMemoryProject p = new InMemoryProject();
        p.addElement(ModelElement.create(id("d1"), "Dept"));
        p.addElement(ModelElement.create(id("d2"), "Dept"));
        for (ModelElement person : staff) {
            p.addElement(person);
            p.element(id("d1")).references("staff").add(person.id());
        }
        return p;
    }

    private static ModelElement person(String who, String first, String last) {
        ModelElement e = ModelElement.create(id(who), "Person");
        if (first != null) {
            e.setAttribute("first", first);
        }
        if (last != null) {
            e.setAttribute("last", last);
        }
        return e;
    }

    private static SchemaModelValidator validator() {
        return new SchemaModelValidator(schema(List.of("first", "last")));
    }

    private static ConformanceSchema schema(List<String> keys) {
        ConformanceSchema.Feature staff = new ConformanceSchema.Feature("staff", ConformanceSchema.FeatureKind.REFERENCE,
                0, -1, true, "Person", ConformanceSchema.ValueKind.UNCHECKED, List.of(), false, false, "Person",
                true, null, true, Set.of(), keys);
        return new ConformanceSchema.Builder("test")
                .add(new ConformanceSchema.SchemaClass("Dept", false, Set.of("Dept"), Set.of("staff"), List.of(staff)))
                .add(new ConformanceSchema.SchemaClass("Person", false, Set.of("Person"),
                        Set.of("first", "last", "note"), List.of()))
                .build();
    }

    private static ChangePackage change(AbstractOperation... ops) {
        return new ChangePackage(List.of(ops), LOG);
    }

    private static List<String> codes(List<Violation> violations) {
        return violations.stream().map(Violation::code).toList();
    }

    private static ModelElementId id(String s) {
        return ModelElementId.fromString(s);
    }
}
