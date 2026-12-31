package com.humanfactor.emf.repository.clientkit.emf;

import com.humanfactor.emf.repository.model.StructureFacts;

import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.util.FeatureMapUtil;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/** What a live model's references are, read from its classes. */
final class EmfStructure implements StructureFacts {

    private final Function<String, EClass> resolver;
    private final EmfTypeNames names;
    private final Map<String, Optional<EClass>> resolved = new HashMap<>();

    /**
     * @param resolver the class a type names, or null when there is none; throws when there is more than one
     * @param names    what the project calls a class, so that two references of one name in two metamodels differ
     */
    EmfStructure(Function<String, EClass> resolver, EmfTypeNames names) {
        this.resolver = resolver;
        this.names = names;
    }

    private EClass classOf(String type) {
        if (type == null) {
            return null;
        }
        return resolved.computeIfAbsent(type, t -> {
            try {
                return Optional.ofNullable(resolver.apply(t));
            } catch (IllegalArgumentException ambiguous) {
                return Optional.empty();
            }
        }).orElse(null);
    }

    private EReference reference(String type, String feature) {
        EClass eClass = classOf(type);
        return eClass != null && eClass.getEStructuralFeature(feature) instanceof EReference reference ? reference : null;
    }

    @Override
    public Role role(String type, String feature) {
        EReference reference = reference(type, feature);
        if (reference == null || reference.isContainer() || EmfMaps.isMapFeature(reference)) {
            return Role.UNSUPPORTED;
        }
        if (reference.isContainment()) {
            return reference.isMany() ? Role.CONTAINS_MANY : Role.CONTAINS_ONE;
        }
        EReference opposite = reference.getEOpposite();
        if (opposite == null) {
            return reference.isMany() ? Role.MANY : Role.ONE;
        }
        return StructureFacts.ofPair(reference.isMany(), opposite.isMany(), nameOf(reference), nameOf(opposite));
    }

    private String nameOf(EReference reference) {
        return names.nameOf(reference.getEContainingClass()) + "." + reference.getName();
    }

    @Override
    public String opposite(String type, String feature) {
        EReference reference = reference(type, feature);
        return reference == null || reference.getEOpposite() == null || reference.isContainment() ? null
                : reference.getEOpposite().getName();
    }

    @Override
    public boolean followsAlone(String type, String feature) {
        EReference reference = reference(type, feature);
        return reference != null && !reference.isMany();
    }

    @Override
    public boolean containsInMap(String type, String feature) {
        EClass eClass = classOf(type);
        EStructuralFeature f = eClass == null ? null : eClass.getEStructuralFeature(feature);
        if (f instanceof EReference map && EmfMaps.isMapFeature(map)) {
            return EmfMaps.hasContainmentKey(map) || EmfMaps.hasContainmentValue(map);
        }
        if (f instanceof EAttribute group && FeatureMapUtil.isFeatureMap(group)) {
            for (EStructuralFeature member : eClass.getEAllStructuralFeatures()) {
                if (EmfFeatureMaps.isContainmentMember(member)) {
                    return true; // whether or not it is of this group: rare enough not to tell them apart
                }
            }
            return false;
        }
        return true;
    }
}
