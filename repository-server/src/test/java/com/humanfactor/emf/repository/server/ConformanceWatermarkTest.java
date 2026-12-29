package com.humanfactor.emf.repository.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.server.persistence.JdbcPersistenceProvider;
import com.humanfactor.emf.repository.server.persistence.PersistenceProvider;
import com.humanfactor.emf.repository.validate.ModelValidator;
import com.humanfactor.emf.repository.validate.Violation;
import com.humanfactor.emf.repository.validation.ConformancePolicy;
import com.humanfactor.emf.repository.validation.ConformanceRegistry;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * <b>The conformance watermark survives the process that made it — and only where it still means something.</b>
 *
 * <h2>What the watermark is for</h2>
 *
 * <p>The incremental-validation contract of ADR 0013 lets the server check only a change's affected closure
 * exactly when it can vouch for the base that change applied to. The marker that vouches was a
 * {@code ConcurrentHashMap} field, so it died with the process and was invisible to every other node: the
 * <em>first</em> commit to every project after every bounce validated the whole model, and on a second node most
 * commits did. The incremental path ADR 0013 built was the lucky case, not the common one.
 *
 * <h2>Why most of these tests are about <em>not</em> trusting it</h2>
 *
 * <p>Held in a field, "version X is conformant" was implicitly qualified by the process that held it — by the
 * artifact the validator was built from and the validator that ran. Written to a table it keeps none of those
 * qualifications and gains a reader: another node, or the same node after an upgrade. So the record carries a
 * proof of what established it, and the incremental path is taken only when the proof the server would compute
 * <em>now</em> matches. Each test below is one way that proof can stop matching, and the artifact hash is the one
 * that is easy to miss: {@code uploadMetamodel} replaces a project's schema <b>without changing its id</b>.
 *
 * <p>The failure mode if a proof were wrong is silent, which is why it is tested this way round: an incremental
 * pass that trusts a bad base returns an empty list, not an error.
 */
class ConformanceWatermarkTest {

    private static final ModelElementId X = ModelElementId.fromString("x");
    private static final LogMessage LOG = new LogMessage("t", Instant.ofEpochSecond(1), "commit");
    private static final String P = "p";
    private static int dbSeq;

    /** Records which overload the server asked for, so "did it validate incrementally?" is a number. */
    private static final class Recording implements ModelValidator {

        final AtomicInteger full = new AtomicInteger();
        final AtomicInteger incremental = new AtomicInteger();
        private final String provenance;

        Recording() {
            this("recording");
        }

        Recording(String provenance) {
            this.provenance = provenance;
        }

        @Override
        public List<Violation> validate(Project project) {
            full.incrementAndGet();
            return objections(project);
        }

        @Override
        public List<Violation> validate(Project resulting, ChangePackage change) {
            incremental.incrementAndGet();
            return objections(resulting);
        }

        @Override
        public String provenance() {
            return provenance;
        }

        private static List<Violation> objections(Project project) {
            ModelElement x = project.element(X);
            return x != null && "bad".equals(x.getAttribute("name"))
                    ? List.of(Violation.feature("test", X.value(), "name", "name must not be 'bad'"))
                    : List.of();
        }
    }

    private static Project seed() {
        InMemoryProject p = new InMemoryProject();
        ModelElement x = ModelElement.create(X, "Thing");
        x.setAttribute("name", "orig");
        p.addElement(x);
        return p;
    }

    private static ChangePackage setName(String from, String to) {
        AbstractOperation op = new AttributeOperation(X, "name", from, to);
        return new ChangePackage(List.of(op), LOG);
    }

    private static ConformanceRegistry governs(ModelValidator validator) {
        return id -> P.equals(id) ? Optional.of(validator) : Optional.empty();
    }

    /** A service over {@code provider} — a second one is a restart, or another node. */
    private static RepositoryService node(PersistenceProvider provider, ModelValidator validator) {
        return new RepositoryService(provider)
                .withConformance(governs(validator))
                .withConformancePolicy(ConformancePolicy.REJECT_EVERY_WRITER);
    }

    /**
     * A provider that behaves like {@code inner} except for the watermark methods named in {@code quirks} —
     * {@code null} to answer the interface's own default, or a thrower.
     *
     * <p>A dynamic proxy because {@code InMemoryPersistenceProvider} is {@code final} and
     * {@code PersistenceProvider} has thirteen abstract methods: delegating them by hand to vary three would be
     * thirty lines of forwarding per case.
     */
    private static PersistenceProvider withQuirks(PersistenceProvider inner,
                                                  java.util.Map<String, java.util.function.Supplier<Object>> quirks) {
        return (PersistenceProvider) java.lang.reflect.Proxy.newProxyInstance(
                ConformanceWatermarkTest.class.getClassLoader(),
                new Class<?>[] {PersistenceProvider.class},
                (proxy, method, args) -> {
                    java.util.function.Supplier<Object> quirk = quirks.get(method.getName());
                    if (quirk != null) {
                        return quirk.get();
                    }
                    try {
                        return method.invoke(inner, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static JdbcDataSource freshDatabase() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:watermark" + (++dbSeq) + ";DB_CLOSE_DELAY=-1");
        return ds;
    }

    /** Shares, then commits once so the project has a proven base to carry across the restart. */
    private static VersionId shareAndProve(RepositoryService service, Recording validator) {
        Version v0 = service.share(P, seed(), LOG, "mm:1");
        service.uploadMetamodel(P, "schema-A".getBytes(StandardCharsets.UTF_8));
        Version v1 = service.commit(P, Branch.DEFAULT, v0.id(), setName("orig", "first"), LOG, "owner");
        assertEquals(1, validator.full.get(), "the first governed commit has no proven base, so it is full");
        return v1.id();
    }

    // ---- the claim ------------------------------------------------------------------------------------------

    @Test
    void aProofOfADeletedProjectSaysNothingOfTheNextOneOfItsId() {
        PersistenceProvider store = new InMemoryPersistenceProvider();
        Recording here = new Recording();
        Recording elsewhere = new Recording();
        RepositoryService node = node(store, here);
        VersionId proven = shareAndProve(node, here);

        RepositoryService other = node(store, elsewhere); // deletes it and shares another, which reaches the same version id
        other.deleteProject(P);
        store.numberFrom(P, 0); // as when a node from before schema V21 deleted it
        assertEquals(proven, shareAndProve(other, elsewhere));
        other.forgetConformanceWatermark(P); // so that only what the first node remembers could vouch for the base

        node.commit(P, Branch.DEFAULT, proven, setName("first", "second"), LOG, "owner");

        assertEquals(0, here.incremental.get(), "nothing has proven this project's base");
    }

    @Test
    void aProvenBaseSurvivesARestart() {
        PersistenceProvider store = new InMemoryPersistenceProvider();
        Recording before = new Recording();
        VersionId proven = shareAndProve(node(store, before), before);

        // A new service over the same store: a restarted node, or a second one in a fleet.
        Recording after = new Recording();
        node(store, after).commit(P, Branch.DEFAULT, proven, setName("first", "second"), LOG, "owner");

        assertEquals(0, after.full.get(),
                "the restarted node re-validated the whole model. That is the cost this slice removes: it was "
                        + "paid by every project's first commit after every bounce, and by most commits on a "
                        + "second node");
        assertEquals(1, after.incremental.get(), "and it should have validated the change's closure instead");
    }

    @Test
    void andSoItDoesThroughTheDurableProvider() {
        JdbcDataSource ds = freshDatabase();
        Recording before = new Recording();
        VersionId proven = shareAndProve(node(new JdbcPersistenceProvider(ds), before), before);

        Recording after = new Recording();
        node(new JdbcPersistenceProvider(ds), after)
                .commit(P, Branch.DEFAULT, proven, setName("first", "second"), LOG, "owner");

        assertEquals(0, after.full.get(), "the JDBC provider is the one a deployment actually runs");
        assertEquals(1, after.incremental.get());
    }

    @Test
    void andTheRecordIsTwoColumnsOfTheProjectRowRatherThanATableOfItsOwn() {
        JdbcDataSource ds = freshDatabase();
        PersistenceProvider store = new JdbcPersistenceProvider(ds);
        Recording validator = new Recording();
        VersionId proven = shareAndProve(node(store, validator), validator);

        Optional<String[]> stored = store.conformanceWatermark(P);

        assertTrue(stored.isPresent(), "nothing was written");
        assertEquals(proven.value(), stored.get()[0], "the version proven conformant");
        assertTrue(stored.get()[1].startsWith("mm:1|"),
                "the proof leads with the metamodel id: " + stored.get()[1]);
        assertTrue(stored.get()[1].endsWith("|recording"),
                "and ends with the validator's provenance: " + stored.get()[1]);
    }

    // ---- the ways a stored proof stops meaning anything ---------------------------------------------------

    @Test
    void aChangedArtifactInvalidatesIt_evenThoughTheMetamodelIdDidNotChange() {
        PersistenceProvider store = new InMemoryPersistenceProvider();
        Recording before = new Recording();
        RepositoryService first = node(store, before);
        VersionId proven = shareAndProve(first, before);

        // A corrected schema is normally the SAME metamodel, so the id cannot see this. Only the content can.
        first.uploadMetamodel(P, "schema-B".getBytes(StandardCharsets.UTF_8));

        Recording after = new Recording();
        node(store, after).commit(P, Branch.DEFAULT, proven, setName("first", "second"), LOG, "owner");

        assertEquals(1, after.full.get(),
                "a state proven against the old bytes is not proven against the new ones, and re-validating is "
                        + "how the invariant is re-established rather than asserted");
        assertEquals(0, after.incremental.get());
    }

    @Test
    void aDifferentValidatorInvalidatesIt() {
        PersistenceProvider store = new InMemoryPersistenceProvider();
        Recording before = new Recording("validator-one");
        VersionId proven = shareAndProve(node(store, before), before);

        Recording after = new Recording("validator-two");
        node(store, after).commit(P, Branch.DEFAULT, proven, setName("first", "second"), LOG, "owner");

        assertEquals(1, after.full.get(),
                "a project governed by a registry entry on one node and a factory-built validator on another is "
                        + "governed by different code, and only one of them proved anything");
    }

    @Test
    void aDifferentBaseIsNotCoveredByIt() {
        PersistenceProvider store = new InMemoryPersistenceProvider();
        Recording validator = new Recording();
        RepositoryService service = node(store, validator);
        Version v0 = service.share(P, seed(), LOG, "mm:1");
        service.uploadMetamodel(P, "schema-A".getBytes(StandardCharsets.UTF_8));
        Version v1 = service.commit(P, Branch.DEFAULT, v0.id(), setName("orig", "first"), LOG, "owner");
        validator.full.set(0);
        validator.incremental.set(0);

        // A branch off the ORIGINAL root: the watermark names v1, not v0.
        service.createBranch(P, v0.id(), "side");
        Version side = service.commit(P, "side", v0.id(), setName("orig", "sideways"), LOG, "owner");

        assertEquals(1, validator.full.get(),
                "the watermark is one version per project, so a commit based on anything else validates fully -- "
                        + "always correct, and the limitation this slice does not remove");

        // And the cost of that limitation, which is the half worth pinning: the side branch's own clean
        // validation REPLACES the record, so the trunk's proven base is gone and the next commit on the trunk
        // pays a full validation too. Writers alternating between branches therefore thrash it and each pay in
        // full. Unchanged from the in-heap map, which was also one entry per project -- so this is a property
        // slice 4 made durable rather than one it introduced, and it is what a per-branch watermark would fix.
        assertEquals(side.id().value(), store.conformanceWatermark(P).orElseThrow()[0],
                "the record is per project, so the newest clean validation owns it whatever branch it was on");
        service.commit(P, Branch.DEFAULT, v1.id(), setName("first", "second"), LOG, "owner");
        assertEquals(2, validator.full.get(), "and so the trunk, whose base WAS proven, has to prove it again");
    }

    @Test
    void forgettingItMakesTheNextCommitValidateFully() {
        PersistenceProvider store = new InMemoryPersistenceProvider();
        Recording before = new Recording();
        RepositoryService service = node(store, before);
        VersionId proven = shareAndProve(service, before);

        // The operator lever for the one staleness a stored proof cannot detect: a validator upgraded in place
        // whose provenance did not change, where the new release's stricter check would find more.
        service.forgetConformanceWatermark(P);
        before.full.set(0);
        service.commit(P, Branch.DEFAULT, proven, setName("first", "second"), LOG, "owner");

        assertEquals(1, before.full.get());
        assertTrue(store.conformanceWatermark(P).isPresent(), "and the next clean commit re-establishes it");
    }

    @Test
    void aNonConformantFlaggedCommitLeavesNoWatermarkBehind() {
        PersistenceProvider store = new InMemoryPersistenceProvider();
        Recording validator = new Recording();
        RepositoryService service = new RepositoryService(store)
                .withConformance(governs(validator))
                .withConformancePolicy(ConformancePolicy.FLAG_EVERY_WRITER);
        Version v0 = service.share(P, seed(), LOG, "mm:1");
        service.uploadMetamodel(P, "schema-A".getBytes(StandardCharsets.UTF_8));

        service.commit(P, Branch.DEFAULT, v0.id(), setName("orig", "bad"), LOG, "owner");

        assertTrue(store.conformanceWatermark(P).isEmpty(),
                "the incremental contract promises the same violations a full pass would return GIVEN a "
                        + "conformant base. A durable marker on a version just reported non-conformant would "
                        + "make every later incremental validation on that line unsound, on every node, "
                        + "permanently");
    }

    // ---- the watermark is an optimisation, so nothing about it may fail a commit --------------------------

    @Test
    void aProviderThatStoresNoWatermarkStillWorks() {
        // Every PersistenceProvider method here is a `default`, so a provider written before this slice -- or an
        // embedder's own -- reads back empty. That must mean "validate fully", not "break".
        Recording validator = new Recording();
        PersistenceProvider forgetful = withQuirks(new InMemoryPersistenceProvider(), java.util.Map.of(
                "setConformanceWatermark", () -> null,
                "conformanceWatermark", Optional::empty));
        RepositoryService service = node(forgetful, validator);
        Version v0 = service.share(P, seed(), LOG, "mm:1");
        service.uploadMetamodel(P, "schema-A".getBytes(StandardCharsets.UTF_8));
        Version v1 = service.commit(P, Branch.DEFAULT, v0.id(), setName("orig", "first"), LOG, "owner");

        // The in-heap cache still carries it within one node's lifetime, which is the old behaviour exactly.
        Version v2 = service.commit(P, Branch.DEFAULT, v1.id(), setName("first", "second"), LOG, "owner");

        assertEquals(1, validator.full.get(), "the first commit is full, as always");
        assertEquals(1, validator.incremental.get(), "and the cache carries the second");
        assertEquals(v2.id(), service.headOf(P, Branch.DEFAULT), "and both commits landed");
    }

    @Test
    void aWriteThatFailsDoesNotFailTheCommit() {
        Recording validator = new Recording();
        PersistenceProvider hostile = withQuirks(new InMemoryPersistenceProvider(), java.util.Map.of(
                "setConformanceWatermark", () -> {
                    throw new IllegalStateException("the disk is on fire");
                }));
        RepositoryService service = node(hostile, validator);
        Version v0 = service.share(P, seed(), LOG, "mm:1");
        service.uploadMetamodel(P, "schema-A".getBytes(StandardCharsets.UTF_8));

        Version v1 = service.commit(P, Branch.DEFAULT, v0.id(), setName("orig", "first"), LOG, "owner");

        assertEquals(v1.id(), service.headOf(P, Branch.DEFAULT),
                "the version was already appended when the marker was written. Failing the commit to report "
                        + "that an optimisation could not be recorded trades a correct write for a lost one");
    }

    @Test
    void aReadThatFailsFallsBackToFullValidation() {
        Recording validator = new Recording();
        PersistenceProvider hostile = withQuirks(new InMemoryPersistenceProvider(), java.util.Map.of(
                "conformanceWatermark", () -> {
                    throw new IllegalStateException("the disk is still on fire");
                }));
        RepositoryService service = node(hostile, validator);
        Version v0 = service.share(P, seed(), LOG, "mm:1");
        service.uploadMetamodel(P, "schema-A".getBytes(StandardCharsets.UTF_8));

        Version v1 = service.commit(P, Branch.DEFAULT, v0.id(), setName("orig", "first"), LOG, "owner");

        assertEquals(1, validator.full.get(), "unreadable means unproven, which is always correct");
        assertEquals(v1.id(), service.headOf(P, Branch.DEFAULT), "and the commit still lands");
    }

    // ---- the bug found en route ---------------------------------------------------------------------------

    /**
     * Re-uploading a project's {@code .ecore} must change what the server enforces.
     *
     * <p>Nothing to do with the watermark directly, and found while reasoning about its proof. The validator
     * built from a stored artifact is cached <b>by metamodel id</b>, and a corrected schema is normally the same
     * metamodel — so {@code uploadMetamodel} replaced the bytes and left the old validator enforcing for the
     * life of the process, with nothing to say so. The same staleness the watermark's artifact hash is about,
     * one layer up.
     */
    @Test
    void reUploadingAnArtifactChangesWhatIsEnforced() {
        AtomicInteger built = new AtomicInteger();
        RepositoryService service = new RepositoryService(new InMemoryPersistenceProvider())
                .withConformanceFactory((metamodelId, artifact) -> {
                    built.incrementAndGet();
                    String schema = new String(artifact, StandardCharsets.UTF_8);
                    // "forbid:bad" objects to name == "bad"; anything else objects to nothing.
                    return Optional.of(project -> {
                        ModelElement x = project.element(X);
                        return schema.startsWith("forbid:") && x != null
                                && schema.substring("forbid:".length()).equals(x.getAttribute("name"))
                                ? List.of(Violation.feature("test", X.value(), "name", "forbidden"))
                                : List.of();
                    });
                })
                .withConformancePolicy(ConformancePolicy.REJECT_EVERY_WRITER);

        Version v0 = service.share(P, seed(), LOG, "mm:1");
        service.uploadMetamodel(P, "forbid:nothing".getBytes(StandardCharsets.UTF_8));
        Version v1 = service.commit(P, Branch.DEFAULT, v0.id(), setName("orig", "bad"), LOG, "owner");
        assertEquals(1, built.get(), "the first governed commit builds the validator");

        // Now forbid what the previous schema allowed, under the SAME metamodel id.
        service.uploadMetamodel(P, "forbid:worse".getBytes(StandardCharsets.UTF_8));

        assertTrue(org.junit.jupiter.api.Assertions.assertThrows(
                com.humanfactor.emf.repository.api.ValidationException.class,
                () -> service.commit(P, Branch.DEFAULT, v1.id(), setName("bad", "worse"), LOG, "owner"))
                .getMessage().contains("metamodel"));
        assertEquals(2, built.get(), "the new bytes must be parsed, not served from a cache keyed on the id");
        assertEquals(v1.id(), service.headOf(P, Branch.DEFAULT), "and the refusal left no version behind");
    }
}
