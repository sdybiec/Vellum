package com.humanfactor.emf.repository.integrity;

import com.humanfactor.emf.repository.model.FileNodes;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Per-folder name uniqueness for the reserved structure overlay (offline-client spec §6.4). Two structure nodes
 * (folders/models) sharing a {@code name} under the same {@code container} are a soft conflict —
 * the merge-time surface for concurrent same-name creates on different ids (offline-client spec §6.5). Uniqueness
 * is per-folder, never global (global uniqueness is hostile to merges).
 */
public final class SiblingUniquenessConstraint implements IntegrityConstraint {

    private static final String NAME = "name";
    private static final String CONTAINER = "container";

    @Override public String name() { return "sibling-name-unique"; }

    @Override public List<IntegrityViolation> check(Project project) {
        Map<String, List<ModelElementId>> byFolderAndName = new LinkedHashMap<>();
        for (ModelElementId id : project.elementIds()) {
            ModelElement element = project.element(id);
            if (!isStructureNode(element)) continue;
            List<ModelElementId> container = element.allReferences().get(CONTAINER);
            if (FileNodes.TYPE.equals(element.type()) && (container == null || container.isEmpty())) {
                continue; // a whole-project client's File nodes are in no folder, and may share a name
            }
            String parent = container == null || container.isEmpty() ? "" : container.get(0).value();
            Object name = element.getAttribute(NAME);
            // NUL separator, written as the escape: a raw one makes this file binary to grep and every
        // text tool then skips it silently.
        String key = parent + "\u0000" + (name == null ? "" : name);
            byFolderAndName.computeIfAbsent(key, k -> new ArrayList<>()).add(id);
        }
        List<IntegrityViolation> violations = new ArrayList<>();
        for (List<ModelElementId> siblings : byFolderAndName.values()) {
            if (siblings.size() > 1) {
                violations.add(new IntegrityViolation(name(),
                        "duplicate sibling name among " + siblings.size() + " structure nodes", siblings));
            }
        }
        return violations;
    }

    private static boolean isStructureNode(ModelElement element) {
        String type = element.type();
        return "Folder".equals(type) || "Model".equals(type) || "ProjectStructure".equals(type)
                || FileNodes.TYPE.equals(type);
    }
}
