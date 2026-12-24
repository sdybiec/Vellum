package com.humanfactor.emf.repository.merge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.drift.ProjectDigest;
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
import com.humanfactor.emf.repository.validate.ConformanceSchema;
import com.humanfactor.emf.repository.validate.SchemaModelValidator;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * <b>Two users' edits that together leave two people of one department with the same key</b> (design note
 * {@code ekeys-support.md}, step 2). Each side's edits are legal alone, and in most of these no operation names what the
 * other side's does, so only the merged state shows the duplicate. The merge has to stop and ask, before anything is
 * applied; and it has to stay out of duplicates that either side already had.
 */
class AMergeAsksAboutADuplicateKeyItWouldMakeTest {

    // ---- what it asks about --------------------------------------------------------------------------------------------

    @Test
    void bothHireTheSamePerson() {
        assertAsks(hire("x", "Ada", "L"), hire("y", "Ada", "L"));
    }

    @Test
    void oneHiresWhomTheOtherRenames() {
        assertAsks(hire("x", "Eve", "K"), set("bob", "first", "Bob", "Eve"));
        assertAsks(set("bob", "first", "Bob", "Eve"), hire("x", "Eve", "K"));
    }

    @Test
    void bothRenameSomeoneToTheSameName() {
        assertAsks(set("bob", "first", "Bob", "Eve"), set("cy", "first", "Cy", "Eve"));
    }

    @Test
    void eachGivesOneHalfOfTheSameKey() {
        // Mine makes dan (Dan, K) into (Bob, M); theirs makes Bob's last name M. Neither names the other's attribute.
        assertAsks(List.of(set("dan", "first", "Dan", "Bob"), set("dan", "last", "K", "M")),
                List.of(set("bob", "last", "K", "M")));
    }

    @Test
    void oneMovesInWhomTheOtherHires() {
        assertAsks(new ReparentOperation(id("far"), id("d2"), "staff", 0, id("d1"), "staff", 4), hire("x", "Fay", "K"));
        assertAsks(hire("x", "Fay", "K"), new ReparentOperation(id("far"), id("d2"), "staff", 0, id("d1"), "staff", 4));
    }

    @Test
    void theDecisionHoldsExactlyTheEditsBehindIt() {
        AbstractOperation mine = hire("x", "Eve", "K");
        AbstractOperation unrelated = set("cy", "note", null, "mine");
        AbstractOperation theirs = set("bob", "first", "Bob", "Eve");
        MergeResult asked = merge(base(), List.of(unrelated, set("cy", "first", "Cy", "Cyd"), mine),
                List.of(set("far", "first", "Fay", "Fae"), theirs, set("dan", "note", null, "t")),
                new AbortOnHardConflictPolicy());
        assertEquals(1, asked.decisions().size());
        assertEquals(List.of(mine), asked.decisions().get(0).localOperations());
        assertEquals(List.of(theirs), asked.decisions().get(0).incomingOperations());
    }

    // ---- what it leaves alone ------------------------------------------------------------------------------------------

    @Test
    void theSameKeyInTwoDepartments() {
        assertMerges(hire("x", "Ada", "Z"), hireInto("d2", "y", "Ada", "Z"));
    }

    @Test
    void halfAKeyInCommon() {
        assertMerges(hire("x", "Eve", "K"), hire("y", "Eve", "M"));
    }

    @Test
    void twoBlankRows() {
        assertMerges(hire("x", null, null), hire("y", null, null));
    }

    @Test
    void aDuplicateOneSideMadeAlone() {
        assertMerges(List.of(hire("x", "Eve", "K"), hire("z", "Eve", "K")), List.of(hire("y", "Gus", "K")));
        assertMerges(List.of(hire("y", "Gus", "K")), List.of(hire("x", "Eve", "K"), hire("z", "Eve", "K")));
    }

    @Test
    void aDuplicateFromBeforeEither() {
        InMemoryProject base = base();
        base.addElement(person("bob2", "Bob", "K"));
        base.element(id("d1")).references("staff").add(id("bob2"));
        MergeResult merged = merge(base, List.of(hire("x", "Eve", "K")), List.of(hire("y", "Gus", "K")),
                new AbortOnHardConflictPolicy());
        assertFalse(merged.isAborted(), "both sides already saw the two Bobs");
    }

    @Test
    void aDuplicateBothSidesMadeTheSameWay() {
        assertMerges(set("bob", "first", "Bob", "Cy"), set("bob", "first", "Bob", "Cy")); // each already sees two Cys
    }

    @Test
    void aNameTheOtherSideGaveUp() {
        assertMerges(hire("x", "Bob", "K"), set("bob", "first", "Bob", "Rob"));
    }

    @Test
    void withoutTheSchemaAMergeOfAPlainProjectDoesNotKnow() {
        List<AbstractOperation> mine = List.of(set("bob", "first", "Bob", "Eve"));
        InMemoryProject workspace = base();
        mine.forEach(op -> op.apply(workspace));
        assertFalse(new Merger().merge(workspace, mine, List.of(set("cy", "first", "Cy", "Eve")),
                new AbortOnHardConflictPolicy()).isAborted());
    }

    /**
     * Random edits by two sides, against an oracle that shares none of the check's reasoning: keep everything of mine, and
     * look for two people of one department who share a key in the result and did not in my copy or in head. The merge
     * asks exactly when there is such a pair, or when it would have asked anyway.
     */
    @Test
    void onRandomEditsItAsksExactlyWhenTheMergeMakesADuplicate() {
        int made = 0;
        int quiet = 0;
        for (long seed = 0; seed < 4000; seed++) {
            java.util.Random random = new java.util.Random(seed);
            InMemoryProject mineState = base();
            List<AbstractOperation> mine = randomEdits(random, mineState, "m");
            InMemoryProject head = base();
            List<AbstractOperation> theirs = randomEdits(random, head, "t");

            Project kept = mineState.copy();
            new Merger().merge(kept, mine, theirs, new PreferLocalPolicy());
            Set<String> pairs = sharing(kept);
            pairs.removeAll(sharing(mineState));
            pairs.removeAll(sharing(head));

            boolean anyway = new Merger().merge(mineState.copy(), mine, theirs, new AbortOnHardConflictPolicy())
                    .isAborted();
            MergeResult asked = merger().merge(mineState.copy(), mine, theirs, new AbortOnHardConflictPolicy());
            assertEquals(anyway || !pairs.isEmpty(), asked.isAborted(),
                    "seed " + seed + ": " + pairs + " from " + mine + " and " + theirs);
            made += pairs.isEmpty() || anyway ? 0 : 1;
            quiet += asked.isAborted() ? 0 : 1;
        }
        assertTrue(made > 200 && quiet > 200, made + " asked for a key alone, " + quiet + " merged");
    }

    private static List<AbstractOperation> randomEdits(java.util.Random random, InMemoryProject state, String side) {
        List<String> firsts = List.of("Bob", "Cy", "Dan", "Fay", "Eve");
        List<AbstractOperation> ops = new ArrayList<>();
        for (int i = 1 + random.nextInt(3); i > 0; i--) {
            String dept = random.nextInt(4) == 0 ? "d2" : "d1";
            List<ModelElementId> staff = state.element(id(dept)).references("staff");
            String first = firsts.get(random.nextInt(firsts.size()));
            String last = random.nextInt(3) == 0 ? "M" : "K";
            AbstractOperation op;
            if (staff.isEmpty() || random.nextInt(3) == 0) {
                boolean blank = random.nextInt(4) == 0;
                op = hireInto(dept, side + i, blank ? null : first, blank ? null : last);
            } else {
                ModelElementId who = staff.get(random.nextInt(staff.size()));
                ModelElement person = state.element(who);
                op = switch (random.nextInt(4)) {
                    case 0 -> new ReparentOperation(who, id(dept), "staff", staff.indexOf(who),
                            id(dept.equals("d1") ? "d2" : "d1"), "staff", 0);
                    case 1 -> new AttributeOperation(who, "last", person.getAttribute("last"), last);
                    default -> new AttributeOperation(who, "first", person.getAttribute("first"), first);
                };
            }
            op.apply(state);
            ops.add(op);
        }
        return ops;
    }

    /** Every two people of one department with one key, at least half of it set. */
    private static Set<String> sharing(Project p) {
        Set<String> pairs = new java.util.TreeSet<>();
        for (String dept : List.of("d1", "d2")) {
            List<ModelElementId> staff = p.elementForReading(id(dept)).allReferences().getOrDefault("staff", List.of());
            for (ModelElementId a : staff) {
                for (ModelElementId b : staff) {
                    ModelElement x = p.elementForReading(a);
                    ModelElement y = p.elementForReading(b);
                    if (a.value().compareTo(b.value()) < 0
                            && java.util.Objects.equals(x.getAttribute("first"), y.getAttribute("first"))
                            && java.util.Objects.equals(x.getAttribute("last"), y.getAttribute("last"))
                            && (x.getAttribute("first") != null || x.getAttribute("last") != null)) {
                        pairs.add(dept + ":" + a.value() + "," + b.value());
                    }
                }
            }
        }
        return pairs;
    }

    // ---- what each answer does --------------------------------------------------------------------------------------------

    @Test
    void takingTheirsLeavesNoDuplicateAndNothingOfMineToCommit() {
        List<AbstractOperation> mine = List.of(hire("x", "Eve", "K"), set("cy", "note", null, "kept"));
        InMemoryProject workspace = base();
        mine.forEach(op -> op.apply(workspace));
        MergeResult merged = merger().merge(workspace, mine, List.of(set("bob", "first", "Bob", "Eve")),
                new PreferIncomingPolicy());
        assertFalse(merged.isAborted());
        assertEquals(1, merged.mergedPending().size(), "the note, and not the hire");
        assertFalse(workspace.contains(id("x")));
        assertEquals("kept", workspace.element(id("cy")).getAttribute("note"));
        assertEquals(List.of(), new SchemaModelValidator(SCHEMA).validate(workspace));
    }

    @Test
    void keepingMineKeepsBothAndTheValidatorSaysSo() {
        // Mine wins the decision, and the decision is about my edit: it does not delete the other user's.
        List<AbstractOperation> mine = List.of(hire("x", "Eve", "K"));
        InMemoryProject workspace = base();
        mine.forEach(op -> op.apply(workspace));
        merger().merge(workspace, mine, List.of(set("bob", "first", "Bob", "Eve")), new PreferLocalPolicy());
        assertEquals("Eve", workspace.element(id("bob")).getAttribute("first"));
        assertEquals(1, new SchemaModelValidator(SCHEMA).validate(workspace).size());
    }

    // ---- harness ---------------------------------------------------------------------------------------------------------

    private static void assertAsks(AbstractOperation mine, AbstractOperation theirs) {
        assertAsks(List.of(mine), List.of(theirs));
    }

    private static void assertAsks(List<AbstractOperation> mine, List<AbstractOperation> theirs) {
        InMemoryProject workspace = base();
        mine.forEach(op -> op.apply(workspace));
        assertEquals(List.of(), new SchemaModelValidator(SCHEMA).validate(workspace), "my edits must be legal alone");
        String before = ProjectDigest.of(workspace);
        MergeResult asked = merger().merge(workspace, mine, theirs, new AbortOnHardConflictPolicy());
        assertTrue(asked.isAborted(), "two people of one department share a key and nobody was asked");
        assertEquals(1, asked.decisions().size());
        assertEquals(before, ProjectDigest.of(workspace), "asking changed the working copy");
    }

    private static void assertMerges(AbstractOperation mine, AbstractOperation theirs) {
        assertMerges(List.of(mine), List.of(theirs));
    }

    private static void assertMerges(List<AbstractOperation> mine, List<AbstractOperation> theirs) {
        MergeResult merged = merge(base(), mine, theirs, new AbortOnHardConflictPolicy());
        assertFalse(merged.isAborted(), () -> "asked about " + merged.decisions());
    }

    private static MergeResult merge(Project workspace, List<AbstractOperation> mine, List<AbstractOperation> theirs,
                                     HeadlessMergePolicy policy) {
        mine.forEach(op -> op.apply(workspace));
        return merger().merge(workspace, new ArrayList<>(mine), theirs, policy);
    }

    private static Merger merger() {
        return new Merger().withKeys(SCHEMA);
    }

    /** d1 employs bob, cy and dan, all K; d2 employs Fay K, whose id is {@code far}. */
    private static InMemoryProject base() {
        InMemoryProject p = new InMemoryProject();
        p.addElement(ModelElement.create(id("d1"), "Dept"));
        p.addElement(ModelElement.create(id("d2"), "Dept"));
        for (ModelElement e : List.of(person("bob", "Bob", "K"), person("cy", "Cy", "K"), person("dan", "Dan", "K"))) {
            p.addElement(e);
            p.element(id("d1")).references("staff").add(e.id());
        }
        p.addElement(person("far", "Fay", "K"));
        p.element(id("d2")).references("staff").add(id("far"));
        return p;
    }

    private static AbstractOperation hire(String who, String first, String last) {
        return hireInto("d1", who, first, last);
    }

    private static AbstractOperation hireInto(String dept, String who, String first, String last) {
        return new CompositeOperation(List.of(new CreateDeleteOperation(person(who, first, last), false),
                new MultiReferenceOperation(id(dept), "staff", true, 1, List.of(id(who)))), id(who));
    }

    private static AbstractOperation set(String who, String feature, String from, String to) {
        return new AttributeOperation(id(who), feature, from, to);
    }

    private static ModelElement person(String who, String first, String last) {
        ModelElement e = ModelElement.create(id(who), "Person");
        if (first != null) {
            e.setAttribute("first", first);
            e.setAttribute("last", last);
        }
        return e;
    }

    private static final ConformanceSchema SCHEMA = new ConformanceSchema.Builder("staff")
            .add(new ConformanceSchema.SchemaClass("Dept", false, Set.of("Dept"), Set.of("staff"), List.of(
                    new ConformanceSchema.Feature("staff", ConformanceSchema.FeatureKind.REFERENCE, 0, -1, true, "Person",
                            ConformanceSchema.ValueKind.UNCHECKED, List.of(), false, false, "Person", true, null, true,
                            Set.of(), List.of("first", "last")))))
            .add(new ConformanceSchema.SchemaClass("Person", false, Set.of("Person"), Set.of("first", "last", "note"),
                    List.of()))
            .build();

    private static ModelElementId id(String s) {
        return ModelElementId.fromString(s);
    }
}
