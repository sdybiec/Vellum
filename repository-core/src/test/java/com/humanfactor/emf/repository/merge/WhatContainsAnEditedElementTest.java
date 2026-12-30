package com.humanfactor.emf.repository.merge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.KeyFacts;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.operation.ReparentOperation;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

/**
 * When a merge of versions reads the containers of what was edited, though nobody touched them. The small models of
 * {@link EveryMergeOfASmallModelTest} are too shallow for these.
 */
class WhatContainsAnEditedElementTest {

    private static final KeyFacts TITLES_DIFFER = new KeyFacts() {
        @Override
        public List<String> eKeysOf(String type, String feature) {
            return feature.equals("books") ? List.of("title") : List.of();
        }

        @Override
        public Set<String> keyAttributes() {
            return Set.of("title");
        }
    };

    private final InMemoryProject base = new InMemoryProject();

    /** b is in a and c in b. I move x into c and they move a into x: the loop closes through b, which neither names. */
    @Test
    void twoMovesThatCloseALoopThroughAnUntouchedContainerAreAsked() {
        nest("top", "a", "x");
        nest("a", "b");
        nest("b", "c");
        for (MergeChoice choice : MergeChoice.values()) {
            Project workspace = base.copy();
            List<Decision> asked = merge(workspace, KeyFacts.NONE, choice,
                    new ReparentOperation(id("x"), id("top"), "books", 1, id("c"), "books", 0),
                    new ReparentOperation(id("a"), id("top"), "books", 0, id("x"), "books", 0));
            assertEquals(1, asked.size());
            boolean mine = choice == MergeChoice.ACCEPT_LOCAL;
            assertEquals(mine, books(workspace, "c").contains(id("x")));
            assertEquals(!mine, books(workspace, "x").contains(id("a")));
            assertEquals(List.of(id(mine ? "a" : "x")), books(workspace, "top"));
        }
    }

    /** Two books of one shelf get the same title. Only the shelf knows that they may not, and neither edit names it. */
    @Test
    void twoEditsThatMakeEqualKeysInAnUntouchedListAreAsked() {
        nest("top", "a", "x");
        List<Decision> asked = merge(base.copy(), TITLES_DIFFER, MergeChoice.ACCEPT_LOCAL,
                new AttributeOperation(id("a"), "title", null, "same"), new AttributeOperation(id("x"), "title", null, "same"));
        assertEquals(1, asked.size());
    }

    /** On a large model the shelf is most of what there is to read. */
    @Test
    void anEditThatMovesNothingDoesNotReadWhatContainsIt() {
        nest("top", "a", "x");
        Set<Object> read = new HashSet<>();
        Project copy = base.copy();
        Project workspace = (Project) Proxy.newProxyInstance(Project.class.getClassLoader(), new Class<?>[] {Project.class},
                (proxy, method, args) -> {
            if (method.getName().startsWith("element") && args != null) {
                read.add(args[0]);
            }
            try {
                return method.invoke(copy, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
        merge(workspace, KeyFacts.NONE, MergeChoice.ACCEPT_LOCAL, new AttributeOperation(id("a"), "title", null, "mine"),
                new AttributeOperation(id("x"), "title", null, "theirs"));
        assertTrue(read.contains(id("a")) && read.contains(id("x")));
        assertFalse(read.contains(id("top")));
    }

    private static List<Decision> merge(Project workspace, KeyFacts keys, MergeChoice choice, AbstractOperation mine,
                                        AbstractOperation theirs) {
        mine.apply(workspace);
        List<Decision> asked = new ArrayList<>();
        assertTrue(new Merger().withKeys(keys).withStructure(EveryMergeOfASmallModelTest.FACTS).merge(workspace,
                new ArrayList<>(List.of(mine)), List.of(theirs), decision -> {
            asked.add(decision);
            return choice;
        }).isMerged());
        return asked;
    }

    private static List<ModelElementId> books(Project project, String shelf) {
        return project.element(id(shelf)).allReferences().getOrDefault("books", List.of());
    }

    private void nest(String holder, String... contents) {
        for (String each : contents) {
            add(each);
            add(holder);
            base.element(id(holder)).references("books").add(id(each));
        }
    }

    private void add(String name) {
        if (!base.contains(id(name))) {
            base.addElement(ModelElement.create(id(name), "Any"));
        }
    }

    private static ModelElementId id(String id) {
        return EveryMergeOfASmallModelTest.id(id);
    }
}
