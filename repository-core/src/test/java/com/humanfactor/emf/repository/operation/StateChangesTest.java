package com.humanfactor.emf.repository.operation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.model.FeatureMapEntry;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.MapValue;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.model.StateDifference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** {@link StateChanges}: the operations between any two states lead from one to the other, and say no more than they must. */
class StateChangesTest {

    private static final StateChanges.Shape SHAPE = new StateChanges.Shape() {
        @Override
        public boolean containsThrough(String type, String feature) {
            return feature.equals("children") || feature.equals("parts");
        }

        @Override
        public boolean holdsOne(String type, String feature) {
            return feature.equals("boss");
        }
    };

    @Test void anyTwoStatesAreJoined() {
        for (int seed = 0; seed < 4000; seed++) {
            Random random = new Random(seed);
            Project from = state(random);
            Project to = state(random);
            InMemoryProject work = copy(from);
            for (AbstractOperation op : StateChanges.between(from, to, SHAPE)) {
                op.apply(work);
            }
            assertEquals(Set.of(), StateDifference.between(work, to), "seed " + seed);
        }
    }

    @Test void equalStatesDifferByNothing() {
        Project state = state(new Random(7));
        assertTrue(StateChanges.between(state, copy(state), SHAPE).isEmpty());
    }

    @Test void neitherStateIsWritten() {
        Project from = state(new Random(1));
        Project to = state(new Random(2));
        InMemoryProject fromBefore = copy(from);
        InMemoryProject toBefore = copy(to);
        StateChanges.between(from, to, SHAPE);
        assertEquals(Set.of(), StateDifference.between(from, fromBefore));
        assertEquals(Set.of(), StateDifference.between(to, toBefore));
    }

    /** Two users may both add to a list, so an addition must not be said as the whole list replaced. */
    @Test void anAdditionToAListIsOneAddition() {
        InMemoryProject from = people("a", "b", "c");
        InMemoryProject to = copy(from);
        element(from, "a").references("friends").add(id("b"));
        element(to, "a").references("friends").addAll(List.of(id("c"), id("b")));
        List<AbstractOperation> ops = StateChanges.between(from, to, SHAPE);
        assertEquals(1, ops.size());
        MultiReferenceOperation add = assertInstanceOf(MultiReferenceOperation.class, ops.get(0));
        assertTrue(add.isAdd());
        assertEquals(0, add.index());
    }

    /** One target replaced by another is one replacement, which another user's replacement can contradict. */
    @Test void aSingleReferenceIsReplaced() {
        InMemoryProject from = people("a", "b", "c");
        InMemoryProject to = copy(from);
        element(from, "a").references("boss").add(id("b"));
        element(to, "a").references("boss").add(id("c"));
        List<AbstractOperation> ops = StateChanges.between(from, to, SHAPE);
        assertEquals(1, ops.size());
        assertInstanceOf(SingleReferenceOperation.class, ops.get(0));
    }

    /** A child in another parent has moved. Said as removed and added, it would be deleted for whoever edited it. */
    @Test void aChildInAnotherParentHasMoved() {
        InMemoryProject from = people("a", "b", "c");
        InMemoryProject to = copy(from);
        element(from, "a").references("children").add(id("c"));
        element(to, "b").references("children").add(id("c"));
        List<AbstractOperation> ops = StateChanges.between(from, to, SHAPE);
        assertEquals(1, ops.size());
        assertInstanceOf(ReparentOperation.class, ops.get(0));
    }

    // ---- harness ---------------------------------------------------------------------------------------------------------

    private static InMemoryProject people(String... names) {
        InMemoryProject project = new InMemoryProject();
        for (String name : names) {
            project.addElement(ModelElement.create(id(name), "Person"));
        }
        return project;
    }

    /** A project of some of ten elements, in a random tree, with every kind of feature filled at random. */
    private static InMemoryProject state(Random random) {
        InMemoryProject project = new InMemoryProject();
        List<ModelElementId> ids = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            if (random.nextInt(4) > 0) {
                ids.add(id("e" + i));
            }
        }
        Collections.shuffle(ids, random);
        for (ModelElementId id : ids) {
            project.addElement(ModelElement.create(id, random.nextInt(12) == 0 ? "Other" : "Person"));
        }
        for (int i = 0; i < ids.size(); i++) {
            ModelElement element = project.element(ids.get(i));
            if (i > 0 && random.nextInt(5) > 0) {
                List<ModelElementId> children = project.element(ids.get(random.nextInt(i)))
                        .references(random.nextBoolean() ? "children" : "parts");
                children.add(random.nextInt(children.size() + 1), ids.get(i));
            }
            if (random.nextBoolean()) {
                element.setAttribute("name", "n" + random.nextInt(3));
            }
            for (int n = random.nextInt(4); n > 0; n--) {
                element.attributeValues("tags").add("t" + random.nextInt(3));
            }
            for (ModelElementId friend : ids) {
                if (random.nextInt(4) == 0) {
                    element.references("friends").add(random.nextInt(element.references("friends").size() + 1), friend);
                }
            }
            if (random.nextBoolean()) {
                element.references("boss").add(ids.get(random.nextInt(ids.size())));
            }
            for (int n = random.nextInt(4); n > 0; n--) {
                element.featureMap("mixed").add(random.nextBoolean()
                        ? FeatureMapEntry.datatype("text", "x" + random.nextInt(3))
                        : FeatureMapEntry.ref("link", ids.get(random.nextInt(ids.size()))));
            }
            for (int n = random.nextInt(4); n > 0; n--) {
                element.mapValues("index").put("k" + random.nextInt(4), MapValue.datatype("v" + random.nextInt(2)));
            }
        }
        return project;
    }

    private static InMemoryProject copy(Project project) {
        InMemoryProject copy = new InMemoryProject();
        for (ModelElementId id : project.elementIds()) {
            copy.addElement(project.element(id).deepCopy());
        }
        return copy;
    }

    private static ModelElement element(Project project, String id) {
        return project.element(id(id));
    }

    private static ModelElementId id(String id) {
        return ModelElementId.fromString(id);
    }
}
