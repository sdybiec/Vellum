package com.humanfactor.emf.repository.cambium;

import com.humanfactor.emf.repository.clientkit.emf.BesideTheModel;
import com.humanfactor.emf.repository.clientkit.emf.EmfModelMapper;
import com.humanfactor.emf.repository.migration.MigrationStrategy;
import com.humanfactor.emf.repository.model.Project;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.emf.ecore.xmi.XMIResource;

import java.nio.charset.StandardCharsets;

/**
 * A {@link MigrationStrategy} that migrates a project through <b>Cambium</b> (spec §13.4).
 *
 * <p>The repository core is metamodel-agnostic, so this adapter owns the round trip to EMF:
 * it materializes the head state as an EMF {@link XMIResource} under the <em>source</em>
 * metamodel, hands the serialized stream to a {@link ModelUpgrader} (Cambium's
 * {@code UpgradingResourceSet}/{@code EModelEvolutionModelUpgrader}) for the actual
 * metamodel-evolution replay, then reads the upgraded stream back into a metamodel-agnostic
 * {@link Project} under the <em>target</em> metamodel. {@link MigrationService} then
 * re-baselines that migrated state, so history stays intact and the new snapshot is written
 * in the upgraded form.
 *
 * <p>Boundary of ownership: this adapter owns {@code Project ⇄ EMF-stream}; the injected
 * {@link ModelUpgrader} owns {@code stream → stream}. Neither the versioning engine nor the
 * operation algebra depends on EMF or Cambium.
 */
public final class CambiumMigrationStrategy implements MigrationStrategy {

    private final EmfModelMapper mapper;
    private final EPackage sourceMetamodel;
    private final EPackage targetMetamodel;
    private final String sourceContentType;
    private final String targetContentType;
    private final ModelUpgrader upgrader;

    public CambiumMigrationStrategy(EmfModelMapper mapper,
                                    EPackage sourceMetamodel,
                                    EPackage targetMetamodel,
                                    String sourceContentType,
                                    String targetContentType,
                                    ModelUpgrader upgrader) {
        this.mapper = mapper;
        this.sourceMetamodel = sourceMetamodel;
        this.targetMetamodel = targetMetamodel;
        this.sourceContentType = sourceContentType;
        this.targetContentType = targetContentType;
        this.upgrader = upgrader;
    }

    /**
     * Migrates the model, and keeps what the project holds beside it — attachments' {@code File} nodes and the project's
     * settings, which neither metamodel defines — as it was ({@link BesideTheModel}).
     */
    @Override
    public Project migrate(Project state) {
        return BesideTheModel.keeping(state, this::migrateModel);
    }

    private Project migrateModel(Project state) {
        // Project -> EMF (source metamodel) -> XMI bytes
        ResourceSet sourceSet = mapper.newResourceSet(sourceMetamodel);
        XMIResource sourceResource =
                mapper.toResource(state, sourceMetamodel, sourceSet, URI.createURI(sourceContentType));
        byte[] sourceXmi = mapper.toXmi(sourceResource).getBytes(StandardCharsets.UTF_8);

        // stream -> stream: Cambium replays the recorded metamodel-evolution steps
        byte[] upgradedXmi = upgrader.upgrade(sourceXmi, sourceContentType, targetContentType);

        // XMI bytes -> EMF (target metamodel) -> Project
        ResourceSet targetSet = mapper.newResourceSet(targetMetamodel);
        XMIResource targetResource = mapper.loadXmi(
                targetSet, URI.createURI(targetContentType), new String(upgradedXmi, StandardCharsets.UTF_8));
        return mapper.toProject(targetResource);
    }

    /** The source metamodel's {@code nsURI}. */
    @Override
    public java.util.Optional<String> sourceMetamodelId() {
        return java.util.Optional.ofNullable(sourceMetamodel.getNsURI());
    }

    /** The target metamodel's {@code nsURI}: the id an EMF client declares for it. */
    @Override
    public java.util.Optional<String> targetMetamodelId() {
        return java.util.Optional.ofNullable(targetMetamodel.getNsURI());
    }
}
