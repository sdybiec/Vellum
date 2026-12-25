package com.humanfactor.emf.repository.it.example;

import com.humanfactor.emf.repository.admin.health.MaintenanceMode;
import com.humanfactor.emf.repository.cambium.CambiumMigrationStrategy;
import com.humanfactor.emf.repository.cambium.ModelUpgrader;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.clientkit.emf.EmfModelMapper;
import com.humanfactor.emf.repository.migration.AttributeRenameMigration;
import com.humanfactor.emf.repository.migration.MigrationService;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.server.VersioningEngine;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.emf.ecore.xmi.XMIResource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The tutorial's model-evolution story (spec §13.4): the Gutenberg library metamodel evolves from
 * <b>v2.2.0</b> to <b>v2.3.0</b> (a {@code Book}'s {@code title} attribute is renamed to {@code name}), and
 * the shared instance is migrated through <b>Cambium</b>. A {@link CambiumMigrationStrategy} owns the round
 * trip {@code Project ⇄ EMF-stream} and delegates the {@code stream → stream} metamodel upgrade to a
 * {@link ModelUpgrader}; here a reference upgrader performs the real EMF-level rename between the two
 * version-stamped metamodels, standing in for Cambium's {@code EModelEvolutionModelUpgrader} runtime. The
 * {@link MigrationService} then re-baselines the head under maintenance mode.
 *
 * <p>Migration re-baselines rather than rewriting history: the new head is written in the v2.3.0 form
 * (books have {@code name}), while the pre-migration versions still resolve under v2.2.0 (books have
 * {@code title}). The rest of the model — the feature-map book grouping and the external {@code Person}
 * patrons — passes through the upgrade untouched.
 */
class CambiumMigrationSyncTest {

    private static final String PROJECT = "gutenberg";
    private static final String CT_220 = "http://www.humanfactor.com/Library/2.2.0"; // version-stamped content types
    private static final String CT_230 = "http://www.humanfactor.com/Library/2.3.0";

    private final ModelElementId book = ModelElementId.fromString("b0");
    private final ModelElementId patron = ModelElementId.fromString("p0");
    private final LogMessage log = new LogMessage("release-eng", Instant.ofEpochSecond(1_700), "migrate to v2.3.0");

    private EmfModelMapper mapper;
    private EPackage v220;
    private EPackage v230;
    private CambiumMigrationStrategy strategy;

    @BeforeEach
    void loadBothMetamodelVersions() throws Exception {
        mapper = new EmfModelMapper();
        v220 = GutenbergLibrary.metamodel(mapper, mapper.newResourceSet());   // Book { title, ... }
        v230 = mapper.loadMetamodel(mapper.newResourceSet(), ecore("library230.ecore")).get(0); // Book { name, ... }
        strategy = new CambiumMigrationStrategy(mapper, v220, v230, CT_220, CT_230, renameUpgrader());
    }

    @Test
    void theStrategyMigratesAV220InstanceToV230() {
        Project migrated = strategy.migrate(libraryV220());

        assertEquals("Grimms' Fairy Tales", migrated.element(book).getAttribute("name")); // renamed feature carries the value
        assertNull(migrated.element(book).getAttribute("title"));                          // old feature is gone
        assertEquals("Sasha", migrated.element(patron).getAttribute("firstName"));         // external Person patron survived
    }

    /**
     * A project holds elements its metamodel does not define: attachments' File nodes and its settings. The upgrade used to
     * fail on the first one ("no EClass 'File'"), so a project with an attachment could not be upgraded at all.
     */
    @Test
    void attachmentsAndSettingsComeThroughAsTheyWere() {
        Project state = libraryV220();
        ModelElement file = ModelElement.create(ModelElementId.fromString("file:scan"), "File");
        file.setAttribute("name", "scan.pdf");
        file.setAttribute("blobHash", "sha256:1234");
        state.addElement(file);
        ModelElement settings = ModelElement.create(
                com.humanfactor.emf.repository.model.settings.Settings.SETTINGS_ROOT, "ProjectSettings");
        state.addElement(settings);

        Project migrated = strategy.migrate(state);

        assertEquals(file, migrated.element(file.id()));
        assertEquals(settings, migrated.element(settings.id()));
        assertEquals("Grimms' Fairy Tales", migrated.element(book).getAttribute("name"));
        assertTrue(state.contains(file.id()), "the state migrated from is not changed");
    }

    @Test
    void migrationReBaselinesTheHeadAndKeepsHistoryUnderTheOldSchema() {
        VersioningEngine engine = new VersioningEngine(new InMemoryPersistenceProvider());
        MaintenanceMode maintenance = new MaintenanceMode();
        MigrationService migrations = new MigrationService(engine, maintenance);

        engine.share(PROJECT, libraryV220(), log);
        engine.commit(PROJECT, new ChangePackage(
                List.of(new AttributeOperation(book, "title", "Grimms' Fairy Tales", "Grimms' Fairy Tales (v2.2.0)")), log), log);

        // Evolution runs under maintenance mode (a bulk migration is not a normal commit).
        assertThrows(IllegalStateException.class, () -> migrations.migrate(PROJECT, Branch.DEFAULT, strategy, log));
        maintenance.enter(PROJECT);
        Version migrated = migrations.migrate(PROJECT, Branch.DEFAULT, strategy, log);

        // The new head is in v2.3.0 form: the book has `name`, not `title`; the patron is intact.
        Project head = engine.resolve(PROJECT, migrated.id());
        assertEquals("Grimms' Fairy Tales (v2.2.0)", head.element(book).getAttribute("name"));
        assertNull(head.element(book).getAttribute("title"));
        assertEquals("Sasha", head.element(patron).getAttribute("firstName"));

        // Older history is retained read-only under the old schema: that version still has `title`.
        Version preMigration = engine.history(PROJECT, Branch.DEFAULT).get(1);
        assertEquals("Grimms' Fairy Tales (v2.2.0)",
                engine.resolve(PROJECT, preMigration.id()).element(book).getAttribute("title"));
    }

    // ---- Cambium upgrader (reference implementation) ---------------------------

    /**
     * A reference {@link ModelUpgrader}: loads the v2.2.0 XMI under the source metamodel, renames
     * {@code title → name} at the EMF level, and re-serializes under the v2.3.0 metamodel — the exact
     * shape Cambium's evolution runtime fills in production.
     */
    private ModelUpgrader renameUpgrader() {
        return (source, sourceCt, targetCt) -> {
            ResourceSet in = mapper.newResourceSet(v220);
            XMIResource loaded = mapper.loadXmi(in, URI.createURI(sourceCt), new String(source, StandardCharsets.UTF_8));
            Project renamed = new AttributeRenameMigration("title", "name").migrate(mapper.toProject(loaded));
            ResourceSet out = mapper.newResourceSet(v230);
            XMIResource upgraded = mapper.toResource(renamed, v230, out, URI.createURI(targetCt));
            return mapper.toXmi(upgraded).getBytes(StandardCharsets.UTF_8);
        };
    }

    // ---- a small v2.2.0 Gutenberg instance -------------------------------------

    private Project libraryV220() {
        InMemoryProject project = new InMemoryProject();
        ModelElement lib = ModelElement.create(ModelElementId.fromString("library"), "Library");
        lib.setAttribute("name", "Demonstration Library");
        ModelElement grimm = ModelElement.create(ModelElementId.fromString("w0"), "Writer");
        grimm.setAttribute("firstName", "Jacob");
        grimm.setAttribute("lastName", "Grimm");
        ModelElement tale = ModelElement.create(book, "Book");
        tale.setAttribute("title", "Grimms' Fairy Tales");
        tale.references("author").add(ModelElementId.fromString("w0"));
        ModelElement sasha = ModelElement.create(patron, "Person");
        sasha.setAttribute("firstName", "Sasha");
        sasha.setAttribute("lastName", "Titus");

        lib.references("writers").add(ModelElementId.fromString("w0"));
        lib.references("borrowedBooks").add(book);
        lib.references("patrons").add(patron);
        project.addElement(lib);
        project.addElement(grimm);
        project.addElement(tale);
        project.addElement(sasha);
        return project;
    }

    private URI ecore(String name) throws Exception {
        return URI.createFileURI(Path.of(
                CambiumMigrationSyncTest.class.getResource("/models/" + name).toURI()).toAbsolutePath().toString());
    }
}
