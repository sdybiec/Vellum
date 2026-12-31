package com.humanfactor.emf.repository.clientkit.emf;

import com.humanfactor.emf.repository.model.KeyFacts;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EClassifier;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.resource.ResourceSet;

/**
 * Ecore's {@code eKeys} as the neutral model can use them. The one derivation: a live model's merge reads it here, and
 * the conformance schema the server and the browser use is projected with it, so they cannot differ on what a key is.
 */
public final class EmfKeys {

    private EmfKeys() {
    }

    /**
     * {@code reference}'s keys, in order, or none when it is no list, when it is a map, or when any key cannot be
     * compared: one the mapper does not store (transient, or carried by a feature map), one that did not travel with the
     * metamodel, or an array, which EMF compares by identity. Half a key would match elements that differ in the other
     * half.
     */
    public static List<String> of(EReference reference) {
        if (!reference.isMany() || EmfMaps.isMapFeature(reference)) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (EAttribute key : reference.getEKeys()) {
            Class<?> held = key.eIsProxy() || key.getEAttributeType() == null
                    ? null : key.getEAttributeType().getInstanceClass();
            if (key.eIsProxy() || key.getName() == null || key.isTransient() || EmfFeatureMaps.isFeatureMapFeature(key)
                    || EmfFeatureMaps.isFeatureMapMember(key) || held != null && held.isArray()) {
                return List.of();
            }
            names.add(key.getName());
        }
        return names;
    }

    /**
     * The keys declared by {@code metamodels}, the packages they reach, and those {@code resources} has registered: where
     * a model's types are looked up. A type name two packages declare is left out, as no element can be of it.
     *
     * @param names what the project calls a class
     * @param asked which of the lists that have keys to include
     */
    static KeyFacts of(Collection<EPackage> metamodels, ResourceSet resources, EmfTypeNames names,
                       Predicate<EReference> asked) {
        Set<EPackage> packages = new LinkedHashSet<>();
        for (EPackage metamodel : metamodels) {
            packages.addAll(EmfTypes.reachable(metamodel));
        }
        if (resources != null) {
            for (Object registered : resources.getPackageRegistry().values()) {
                if (registered instanceof EPackage pkg) {
                    packages.add(pkg);
                }
            }
        }
        Map<String, Map<String, List<String>>> byType = new HashMap<>();
        Map<String, String> declaredIn = new HashMap<>();
        Set<String> clashes = new HashSet<>();
        for (EPackage pkg : packages) {
            for (EClassifier classifier : pkg.getEClassifiers()) {
                if (classifier instanceof EClass type && type.getName() != null) {
                    String before = declaredIn.putIfAbsent(names.nameOf(type), String.valueOf(pkg.getNsURI()));
                    if (before != null && !before.equals(String.valueOf(pkg.getNsURI()))) {
                        clashes.add(names.nameOf(type));
                        continue;
                    }
                    for (EReference reference : type.getEAllReferences()) {
                        List<String> keys = of(reference);
                        if (!keys.isEmpty() && !reference.isTransient() && asked.test(reference)) {
                            byType.computeIfAbsent(names.nameOf(type), t -> new HashMap<>()).put(reference.getName(), keys);
                        }
                    }
                }
            }
        }
        byType.keySet().removeAll(clashes);
        if (byType.isEmpty()) {
            return KeyFacts.NONE;
        }
        Set<String> attributes = new HashSet<>();
        byType.values().forEach(lists -> lists.values().forEach(attributes::addAll));
        return new KeyFacts() {
            @Override
            public List<String> eKeysOf(String type, String feature) {
                return byType.getOrDefault(type, Map.of()).getOrDefault(feature, List.of());
            }

            @Override
            public Set<String> keyAttributes() {
                return attributes;
            }
        };
    }
}
