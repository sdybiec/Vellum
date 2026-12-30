package com.humanfactor.emf.repository.it.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.SingleReferenceOperation;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.VersioningEngine;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.version.VersionId;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The invariant the id index rests on, guarded against a future change rather than today's (D-215).
 *
 * <h2>Why this class exists at all</h2>
 *
 * <p>{@code VersioningEngine.elementIdsAt} answers §14.1's structural validation from an index it advances by the
 * ids each change package creates and deletes, instead of resolving the whole project. That is exact because of
 * <b>a fact about the code</b>:
 *
 * <blockquote>{@code CreateDeleteOperation} is the only operation that adds or removes an element, and its
 * {@code apply} does not cascade — it adds or removes exactly the ids it lists. So the ids a package changes are
 * a pure function of the package, independent of the state it is applied to.</blockquote>
 *
 * <p>{@code TheIdIndexAgreesWithAResolveTest} compares the index against a full resolve after every commit of a
 * long run, which is a strong check and <b>not this one</b>: it only exercises the operations that test happens
 * to use. A new operation type that mutated the id set, or a cascade added to delete, would leave that test
 * green and the index quietly wrong — and the index feeds a trust boundary, so "quietly wrong" means §14.1
 * deciding on ids the state does not have. These guards fail at the moment such a change is written.
 *
 * <p>Asked for directly by this project's author, which is worth recording: the first version of this work shipped
 * the invariant as a sentence in a javadoc and three tests that could not have detected its violation.
 */
class TheIdIndexsInvariantIsGuardedTest {

    private static final LogMessage LOG = new LogMessage("alice", Instant.ofEpochSecond(1_700), "ids");

    private static final Path OPERATIONS = Path.of("..").toAbsolutePath().normalize()
            .resolve("repository-core/src/main/java/com/humanfactor/emf/repository/operation");

    /**
     * Every operation type there is, so a new one cannot appear unnoticed.
     *
     * <p>A roll-call rather than a scan for badness: whoever adds an operation has to add it here, and the
     * failure message is where they find out that an operation which changes the id set breaks the index. The
     * same shape as {@code DiagnosticsModelTest.and_every_metric_has_a_row_at_all} — the point is that the next
     * one added cannot be invisible.
     */
    private static final Set<String> KNOWN_OPERATIONS = new TreeSet<>(List.of(
            "AbstractOperation",
            "AttributeOperation",
            "Canonization",
            "CompositeOperation",
            "CreateDeleteOperation",
            "FeatureMapMoveOperation",
            "FeatureMapOperation",
            "FeatureOperation",
            "FeatureTouch",
            "IntroducedEdges",
            "MAttributeMoveOperation",
            "MReferenceMoveOperation",
            "MapOperation",
            "MultiAttributeOperation",
            "MultiReferenceOperation",
            "ReferenceOperation",
            "ReparentOperation",
            "SingleReferenceOperation",
            "StateChanges")); // not an operation: it derives a list of them, creations and deletions included

    @Test
    void noOperationTypeHasAppearedOrVanishedWithoutThisTestBeingTold() throws IOException {
        assertEquals(KNOWN_OPERATIONS, operationSources(),
            "the set of operation types has changed. If one was added: does its `apply` add or remove an "
                + "element? If it does, VersioningEngine's id index is now wrong on every commit that carries "
                + "it, because the index is advanced from CreateDeleteOperation alone — see elementIdsAt. "
                + "Decide that, then update the list in this test");
    }

    /**
     * Only {@code CreateDeleteOperation} touches the id set, checked against the sources rather than believed.
     *
     * <p>{@code Project.addElement} and {@code removeElement} are the only two ways an id enters or leaves a
     * project, so this is the invariant stated as a grep the build runs. It is deliberately a source scan and
     * not a reflective one: the claim is about what the code <em>can</em> do, and a reflective check would only
     * see what some fixture made it do.
     */
    @Test
    void onlyCreateDeleteTouchesTheIdSet() throws IOException {
        List<String> offenders = new ArrayList<>();
        for (String name : operationSources()) {
            if (name.equals("CreateDeleteOperation")) {
                continue;
            }
            String source = Files.readString(OPERATIONS.resolve(name + ".java"));
            if (source.contains(".addElement(") || source.contains(".removeElement(")) {
                offenders.add(name);
            }
        }
        assertEquals(List.of(), offenders,
            "these operations add or remove elements: " + offenders + ". VersioningEngine's id index advances "
                + "from CreateDeleteOperation alone, so §14.1's validation will now be handed ids that are not "
                + "the state's. Either teach applyIdDelta about them or stop the index being used for "
                + "validation — see elementIdsAt");
    }

    /**
     * A delete removes exactly the ids it names, even when other elements point at them.
     *
     * <p>The cascade half of the invariant. If {@code CreateDeleteOperation.apply} ever started scrubbing a
     * subtree, or removing inbound edges' owners, the id delta would stop being a function of the package and
     * the index would under-delete — leaving ids in §14.1's set for elements that no longer exist.
     */
    @Test
    void aDeleteDoesNotCascade() {
        InMemoryProject project = new InMemoryProject();
        project.addElement(ModelElement.create(id("owner"), "Library"));
        project.addElement(ModelElement.create(id("child"), "Book"));
        project.addElement(ModelElement.create(id("grandchild"), "Chapter"));
        project.element(id("owner")).references("books").add(id("child"));
        project.element(id("child")).references("chapters").add(id("grandchild"));

        new CreateDeleteOperation(List.of(ModelElement.create(id("child"), "Book")), true).apply(project);

        Set<ModelElementId> left = new HashSet<>();
        for (ModelElementId each : project.elementIds()) {
            left.add(each);
        }
        assertEquals(Set.of(id("owner"), id("grandchild")), left,
            "deleting an element took something else with it, or left it behind. The id index predicts a "
                + "package's effect on the id set from the package alone, which only holds while a delete "
                + "removes exactly what it lists");
    }

    /**
     * An entry that is not at this commit's base is dropped, not advanced.
     *
     * <h2>Why this test is shaped the way it is, which is the finding</h2>
     *
     * <p>Removing the staleness check from {@code advanceIdIndex} — so an entry describing some other version
     * is advanced as if it described this one — left <b>all 1,264 tests green</b>. The first version of this
     * test drove a commit through {@code RepositoryService} and could not reproduce it either, and the reason is
     * worth writing down rather than working around: <b>that branch is unreachable through
     * {@code RepositoryService}</b>, because {@code commit} calls {@code elementIdsAt} for §14.1 before
     * appending, which re-indexes at this commit's base and so guarantees the entry matches by the time
     * {@code append} runs.
     *
     * <p>So the check defends the <em>engine's</em> contract, not the service's path, and that is what this
     * exercises: {@code VersioningEngine.commit} called directly, as any other caller may, with the index warmed
     * at a different version. Keeping a guard whose condition one caller happens to establish is right — the
     * engine is public API and the next caller need not establish it — but a guard with no reachable test was
     * indistinguishable from dead code until this said which it was.
     */
    @Test
    void anEntryAtAnotherVersionIsDroppedRatherThanAdvanced() {
        VersioningEngine engine = new VersioningEngine(new InMemoryPersistenceProvider(), 1_000_000);
        RepositoryService service = new RepositoryService(engine);
        InMemoryProject seed = new InMemoryProject();
        seed.addElement(ModelElement.create(id("root"), "Library"));
        VersionId first = service.share("lib", seed, LOG).id();
        VersionId second = service.commit("lib", "trunk", first, created("a"), LOG).id();

        // The index now at `second`, deliberately not at the base the next commit will use.
        engine.elementIdsAt("lib", second);
        engine.createBranch("lib", first, "side");

        // Straight through the engine, so nothing re-indexes at `first` on the way in.
        ChangePackage onSide = created("b");
        VersionId sideHead = engine.commit("lib", "side", onSide, LOG,
                engine.prepareSnapshotResolving("lib", "side", first, onSide)).id();

        long before = engine.elementIdIndexMisses();
        Set<ModelElementId> ids = engine.elementIdsAt("lib", sideHead);
        assertTrue(engine.elementIdIndexMisses() > before,
            "reading the side branch's head did not miss, so the entry that described trunk was advanced and "
                + "handed over as if it described this version");
        assertEquals(Set.of(id("root"), id("b")), ids,
            "the ids at the side branch's head are not the side branch's: a stale entry was advanced instead "
                + "of dropped, and §14.1 would validate against another version's state");
    }


    private static ChangePackage created(String name) {
        return new ChangePackage(List.of(new CreateDeleteOperation(
                List.of(ModelElement.create(id(name), "Book")), false)), LOG);
    }

    private static Set<String> operationSources() throws IOException {
        try (Stream<Path> files = Files.list(OPERATIONS)) {
            return files.map(f -> f.getFileName().toString())
                    .filter(n -> n.endsWith(".java"))
                    .map(n -> n.substring(0, n.length() - ".java".length()))
                    .collect(java.util.stream.Collectors.toCollection(TreeSet::new));
        }
    }

    private static ModelElementId id(String value) {
        return ModelElementId.fromString(value);
    }
}
