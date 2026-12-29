package com.humanfactor.emf.repository.server.persistence;

import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.InMemoryModelElement;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.server.VersioningEngine;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;

import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The orders in which a node can learn that a project id stands for another project, none of which may bring the old one back. */
class ProjectIncarnationsTest {

    private static final String P = "p";
    private static final VersionId V0 = VersionId.of("v0");
    private static final ModelElementId X = ModelElementId.fromString("x");

    @Test
    void aLateAnswerDoesNotReplaceANewerOne() {
        ProjectIncarnations incarnations = new ProjectIncarnations();
        incarnations.check(P, () -> "new", () -> { });
        AtomicInteger forgotten = new AtomicInteger();
        Iterator<String> answers = List.of("old", "new").iterator(); // asked before the deletion, compared after it

        incarnations.check(P, answers::next, forgotten::incrementAndGet);

        assertEquals("new", incarnations.known(P));
        assertEquals(0, forgotten.get());
    }

    @Test
    void aProjectThatIsGoneIsForgotten() {
        ProjectIncarnations incarnations = new ProjectIncarnations();
        incarnations.check(P, () -> "one", () -> { });
        AtomicInteger forgotten = new AtomicInteger();

        incarnations.check(P, () -> null, forgotten::incrementAndGet);

        assertNull(incarnations.known(P));
        assertEquals(1, forgotten.get());
    }

    @Test
    void aReadThatEndsAfterTheIdChangedHandsIsNotCached() {
        for (boolean lazily : new boolean[] {false, true}) {
            InMemoryPersistenceProvider store = new InMemoryPersistenceProvider();
            share(store, "old");
            AtomicReference<Runnable> meanwhile = new AtomicReference<>();
            CachingPersistenceProvider caching = new CachingPersistenceProvider(
                    interrupted(store, meanwhile), new BoundedSnapshotCache(1_000_000));
            caching.incarnationOf(P);
            meanwhile.set(() -> { // after the store was read and before the version is cached
                store.deleteProject(P);
                store.numberFrom(P, 0); // as when a node from before schema V21 deleted it
                share(store, "new");
                caching.incarnationOf(P);
            });

            assertEquals("old", lazily ? lazyTitle(caching) : title(caching.version(P, V0)));

            assertEquals("new", lazily ? lazyTitle(caching) : title(caching.version(P, V0)));
        }
    }

    @Test
    void everyProjectHasItsOwn() {
        InMemoryPersistenceProvider store = new InMemoryPersistenceProvider();
        assertNull(store.incarnationOf(P));
        share(store, "one");
        String first = store.incarnationOf(P);
        assertEquals(first, store.incarnationOf(P));
        store.deleteProject(P);
        share(store, "two");
        assertNotEquals(first, store.incarnationOf(P));
    }

    private static void share(PersistenceProvider store, String title) {
        InMemoryProject project = new InMemoryProject();
        InMemoryModelElement x = new InMemoryModelElement(X, "Thing");
        x.setAttribute("title", title);
        project.addElement(x);
        new VersioningEngine(store).share(P, project, new LogMessage("t", Instant.ofEpochSecond(1), "m"));
    }

    private static Object title(Version version) {
        return version.snapshot().state().element(X).getAttribute("title");
    }

    private static Object lazyTitle(CachingPersistenceProvider caching) {
        return caching.lazySnapshotAt(P, V0).orElseThrow().state().element(X).getAttribute("title");
    }

    /** {@code store}, with lazy reads, which runs {@code meanwhile} once when a version has been read from it. */
    private static PersistenceProvider interrupted(InMemoryPersistenceProvider store, AtomicReference<Runnable> meanwhile) {
        return (PersistenceProvider) Proxy.newProxyInstance(ProjectIncarnationsTest.class.getClassLoader(),
                new Class<?>[] {PersistenceProvider.class, LazySnapshotReads.class}, (proxy, method, args) -> {
                    Object result;
                    try {
                        result = method.getName().equals("lazySnapshotAt")
                                ? java.util.Optional.of(store.version(P, V0).snapshot()) : method.invoke(store, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                    if (method.getName().equals("version") || method.getName().equals("lazySnapshotAt")) {
                        Runnable once = meanwhile.getAndSet(null);
                        if (once != null) {
                            once.run();
                        }
                    }
                    return result;
                });
    }
}
