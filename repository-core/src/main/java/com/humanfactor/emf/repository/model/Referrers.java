package com.humanfactor.emf.repository.model;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which elements hold an edge to a given set — {@link Project#referrersOf}'s answer for a project with no index, found
 * by walking every element. An edge is any of the four structures an element can name another through: a reference
 * list (single references included), a feature-map entry, a keyed-map value, and a keyed-map key.
 */
public final class Referrers {

    private Referrers() {
    }

    /** The ids of {@code project}'s elements holding an edge to any of {@code targets}, by a walk of every element. */
    public static Set<ModelElementId> byWalking(Project project, Set<ModelElementId> targets) {
        Set<ModelElementId> referrers = new LinkedHashSet<>();
        if (targets.isEmpty()) {
            return referrers;
        }
        for (ModelElementId id : project.elementIds()) {
            if (names(project.elementForReading(id), targets)) {
                referrers.add(id);
            }
        }
        return referrers;
    }

    /** Whether {@code element} holds any of {@code contents} through a reference that {@code containment} says contains. */
    static boolean contains(ModelElement element, Set<ModelElementId> contents, ContainmentFacts containment) {
        for (Map.Entry<String, List<ModelElementId>> refs : element.allReferences().entrySet()) {
            if (containment.containsThrough(element.type(), refs.getKey())) {
                for (ModelElementId ref : refs.getValue()) {
                    if (contents.contains(ref)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Whether {@code element} holds an edge to any of {@code targets}. */
    public static boolean names(ModelElement element, Set<ModelElementId> targets) {
        for (List<ModelElementId> refs : element.allReferences().values()) {
            for (ModelElementId ref : refs) {
                if (targets.contains(ref)) {
                    return true;
                }
            }
        }
        for (List<FeatureMapEntry> entries : element.allFeatureMaps().values()) {
            for (FeatureMapEntry entry : entries) {
                if (entry.isReference() && targets.contains(entry.value().reference())) {
                    return true;
                }
            }
        }
        for (Map<Object, MapValue> map : element.allMaps().values()) {
            for (Map.Entry<Object, MapValue> e : map.entrySet()) {
                if (e.getKey() instanceof ModelElementId key && targets.contains(key)) {
                    return true;
                }
                MapValue value = e.getValue();
                if (value != null && value.isReference() && targets.contains(value.reference())) {
                    return true;
                }
            }
        }
        return false;
    }
}
