package com.humanfactor.emf.repository.migration;

import com.humanfactor.emf.repository.api.admin.UpgradePreview;
import com.humanfactor.emf.repository.api.admin.UpgradePreview.BranchPreview;
import com.humanfactor.emf.repository.api.admin.UpgradePreview.State;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.drift.ProjectDigest;
import com.humanfactor.emf.repository.model.MetamodelsInUse;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.server.VersioningEngine;
import com.humanfactor.emf.repository.server.persistence.PersistenceProvider;
import com.humanfactor.emf.repository.validate.ModelValidator;
import com.humanfactor.emf.repository.validate.Violation;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiFunction;

/**
 * Upgrades a whole project to another metamodel: every branch, checked before anything is written, and resumable.
 *
 * <p>A branch counts as upgraded when its head was stored under the target metamodel, so a run that stopped half-way is
 * finished by running it again, and running it twice changes nothing. The project's own metamodel id moves last, once every
 * branch is across. Each branch is appended to as {@link MigrationService} does it, and refuses to if a commit moved the
 * branch meanwhile; closing the project to commits first is the caller's part.
 */
public final class ProjectUpgrader {

    private final VersioningEngine engine;
    private final BiFunction<String, byte[], Optional<ModelValidator>> validators;

    /**
     * @param validators builds a validator from a metamodel id and its {@code .ecore} bytes, or answers empty when this node
     *                   has nothing that understands them
     */
    public ProjectUpgrader(VersioningEngine engine, BiFunction<String, byte[], Optional<ModelValidator>> validators) {
        this.engine = engine;
        this.validators = validators;
    }

    /**
     * The projects {@code strategy} has something to do in: those with a branch whose head is under its source metamodel.
     *
     * @throws IllegalArgumentException when the strategy does not name its source
     */
    public List<String> projectsToUpgrade(MigrationStrategy strategy) {
        String source = strategy.sourceMetamodelId().orElseThrow(() -> new IllegalArgumentException(
                "this migration does not say which metamodel it upgrades from, so the projects have to be named"));
        requireTarget(strategy);
        return engine.projects().stream().sorted()
                .filter(p -> branches(p).stream().anyMatch(b -> source.equals(metamodelAt(p, b.head()))))
                .toList();
    }

    /** What {@link #upgrade} would do to the project. Writes nothing. Runs the strategy twice on each branch. */
    public UpgradePreview preview(String projectId, MigrationStrategy strategy) {
        String target = requireTarget(strategy);
        Optional<ModelValidator> validator =
                strategy.targetMetamodelContent().flatMap(ecore -> validators.apply(target, ecore));
        List<BranchPreview> previews = new ArrayList<>();
        for (Branch branch : branches(projectId)) {
            previews.add(preview(projectId, branch, strategy, target, validator));
        }
        return new UpgradePreview(projectId, previews);
    }

    private BranchPreview preview(String projectId, Branch branch, MigrationStrategy strategy, String target,
                                  Optional<ModelValidator> validator) {
        VersionId head = branch.head();
        String wrong = wrongSource(projectId, head, strategy, target);
        if (wrong != null) {
            return BranchPreview.without(branch.name(), head.value(), State.FAILS, wrong);
        }
        if (target.equals(metamodelAt(projectId, head))) {
            return BranchPreview.without(branch.name(), head.value(), State.UPGRADED, "");
        }
        try {
            Project before = engine.resolve(projectId, head);
            refuseSeveralMetamodels(before);
            Project after = strategy.migrate(before);
            boolean repeatable = ProjectDigest.of(after)
                    .equals(ProjectDigest.of(strategy.migrate(engine.resolve(projectId, head))));
            Map<String, Integer> had = values(before);
            Map<String, Integer> has = values(after);
            return new BranchPreview(branch.name(), head.value(), State.READY, "", size(before),
                    size(after), without(had, has), without(has, had), repeatable,
                    validator.map(v -> v.validate(after).stream().limit(BranchPreview.MAX_VIOLATIONS)
                            .map(Violation::toString).toList()).orElse(null));
        } catch (RuntimeException | LinkageError e) {
            return BranchPreview.without(branch.name(), head.value(), State.FAILS, String.valueOf(e));
        }
    }

    /**
     * Upgrades every branch of the project that is not across yet, and then records the target as the project's metamodel.
     * The strategy is run on all of them before the first is written, so one it fails on leaves the project as it was.
     *
     * @param committedBy the operator, recorded as each new version's committer; null records none
     * @return the versions written, by branch; empty when there was nothing left to do
     * @throws IllegalArgumentException when the project is not under the metamodel the strategy upgrades from, or has
     *                                  models of several metamodels
     * @throws IllegalStateException    when a commit landed on a branch meanwhile; that branch and those after it were not
     *                                  written, see {@link #halfDone}
     */
    public Map<String, Version> upgrade(String projectId, MigrationStrategy strategy, LogMessage log, String committedBy) {
        String target = requireTarget(strategy);
        Map<String, VersionId> todo = new TreeMap<>();
        for (Branch branch : branches(projectId)) {
            VersionId head = branch.head(); // read once: a store may hand out a live Branch
            String wrong = wrongSource(projectId, head, strategy, target);
            if (wrong != null) {
                throw new IllegalArgumentException("branch " + branch.name() + " of " + projectId + ": " + wrong);
            }
            if (!target.equals(metamodelAt(projectId, head))) {
                todo.put(branch.name(), head);
            }
        }
        // Computed, and thrown away, before anything is written. Keeping them would hold every branch in memory at once.
        for (VersionId head : todo.values()) {
            Project before = engine.resolve(projectId, head);
            refuseSeveralMetamodels(before);
            strategy.migrate(before);
        }
        Map<String, Version> written = new TreeMap<>();
        todo.forEach((branch, head) -> {
            Version version = engine.reBaseline(projectId, branch, head,
                    strategy.migrate(engine.resolve(projectId, head)), log, target);
            engine.recordCommitter(projectId, version.id(), committedBy);
            written.put(branch, version);
        });
        PersistenceProvider store = engine.provider();
        if (!target.equals(store.metamodel(projectId).orElse(null))) {
            store.setMetamodelContent(projectId, strategy.targetMetamodelContent().orElse(null));
            store.setMetamodel(projectId, target); // last: it is what says the project is across
        }
        return written;
    }

    /** Whether an upgrade by {@code strategy} stopped with some of the project across and some not. */
    public boolean halfDone(String projectId, MigrationStrategy strategy) {
        String target = requireTarget(strategy);
        return !target.equals(engine.provider().metamodel(projectId).orElse(null))
                && branches(projectId).stream().anyMatch(b -> target.equals(metamodelAt(projectId, b.head())));
    }

    /**
     * A strategy converts a project from one metamodel to its successor. It would take the elements of another one for
     * its own, so a project that has some is not upgraded.
     */
    static void refuseSeveralMetamodels(Project project) {
        Set<String> further = MetamodelsInUse.further(project);
        if (!further.isEmpty()) {
            throw new IllegalArgumentException("the project also has models of " + String.join(", ", further)
                    + ", and a project with models of several metamodels cannot be upgraded yet");
        }
    }

    private static String requireTarget(MigrationStrategy strategy) {
        String target = strategy.targetMetamodelId().orElseThrow(() -> new IllegalArgumentException(
                "this migration does not say which metamodel it upgrades to, so a project cannot be told to be across; "
                        + "run it with migrate, one branch at a time"));
        if (strategy.sourceMetamodelId().filter(target::equals).isPresent()) {
            throw new IllegalArgumentException("this migration upgrades from and to the same metamodel id, " + target
                    + ", so a project cannot be told to be across; run it with migrate, one branch at a time");
        }
        return target;
    }

    /** Why the version is not one {@code strategy} takes, or null when it is. */
    private String wrongSource(String projectId, VersionId head, MigrationStrategy strategy, String target) {
        String under = metamodelAt(projectId, head);
        String source = strategy.sourceMetamodelId().orElse(null);
        return source == null || source.equals(under) || target.equals(under) ? null
                : "it is under metamodel " + under + ", and this migration upgrades from " + source;
    }

    /** The metamodel a version was stored under: its own, or the project's for one stored before each kept its own. */
    private String metamodelAt(String projectId, VersionId version) {
        return engine.provider().versionMetamodel(projectId, version)
                .or(() -> engine.provider().metamodel(projectId)).orElse(null);
    }

    private List<Branch> branches(String projectId) {
        return engine.branches(projectId).stream().sorted(Comparator.comparing(Branch::name)).toList();
    }

    private static int size(Project project) {
        int size = 0;
        for (ModelElementId ignored : project.elementIds()) {
            size++;
        }
        return size;
    }

    /** How many elements have a value for each {@code Type.feature}. */
    private static Map<String, Integer> values(Project project) {
        Map<String, Integer> counts = new TreeMap<>();
        for (ModelElementId id : project.elementIds()) {
            ModelElement element = project.element(id);
            element.attributes().forEach((f, v) -> count(counts, element, f, v != null));
            element.allMultiAttributes().forEach((f, v) -> count(counts, element, f, !v.isEmpty()));
            element.allReferences().forEach((f, v) -> count(counts, element, f, !v.isEmpty()));
            element.allMaps().forEach((f, v) -> count(counts, element, f, !v.isEmpty()));
            element.allFeatureMaps().forEach((f, v) -> count(counts, element, f, !v.isEmpty()));
        }
        return counts;
    }

    private static void count(Map<String, Integer> counts, ModelElement element, String feature, boolean set) {
        if (set) {
            counts.merge(element.type() + "." + feature, 1, Integer::sum);
        }
    }

    private static Map<String, Integer> without(Map<String, Integer> counts, Map<String, Integer> others) {
        Map<String, Integer> rest = new TreeMap<>(counts);
        rest.keySet().removeAll(others.keySet());
        return rest;
    }
}
