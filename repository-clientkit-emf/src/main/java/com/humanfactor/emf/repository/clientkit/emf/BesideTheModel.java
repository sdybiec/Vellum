package com.humanfactor.emf.repository.clientkit.emf;

import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.model.settings.Settings;

import java.util.function.UnaryOperator;

/**
 * Runs an upgrade of a project's model over the model alone. A project also holds elements its metamodel does not define:
 * the {@code File} nodes of a whole-project handle ({@link EmfProjectWithFiles}) and the reserved settings. An upgrader
 * knows neither, and a project with an attachment could not be upgraded at all, because no {@code EClass} is named
 * {@code File}. They are set aside, and put back as they were.
 *
 * <p>Settings are kept word for word, so a rule that names a feature the upgrade renamed no longer applies to anything:
 * whoever runs the upgrade has to change the rule too.
 */
public final class BesideTheModel {

    private BesideTheModel() {
    }

    /** Whether {@code id} names an element that is in the project beside its model. */
    public static boolean contains(ModelElementId id) {
        return EmfProjectWithFiles.isFileId(id) || Settings.isSettingsId(id);
    }

    /** {@code upgrade} applied to the model in {@code project}, with what is beside it added back. Changes neither. */
    public static Project keeping(Project project, UnaryOperator<Project> upgrade) {
        InMemoryProject model = new InMemoryProject();
        InMemoryProject beside = new InMemoryProject();
        for (ModelElementId id : project.elementIds()) {
            (contains(id) ? beside : model).addElement(project.elementForReading(id).deepCopy());
        }
        Project upgraded = upgrade.apply(model);
        InMemoryProject whole = new InMemoryProject();
        for (ModelElementId id : upgraded.elementIds()) {
            whole.addElement(upgraded.elementForReading(id).deepCopy());
        }
        for (ModelElementId id : beside.elementIds()) {
            whole.addElement(beside.elementForReading(id));
        }
        return whole;
    }
}
