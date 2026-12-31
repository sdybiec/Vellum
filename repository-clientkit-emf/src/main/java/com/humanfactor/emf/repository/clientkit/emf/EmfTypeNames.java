package com.humanfactor.emf.repository.clientkit.emf;

import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.TypeNames;

import org.eclipse.emf.common.notify.Adapter;
import org.eclipse.emf.common.notify.impl.AdapterImpl;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EClassifier;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.ResourceSet;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What the classes of a project's metamodels are called in the project ({@link TypeNames}): plainly in the metamodel
 * the project records and those its references reach, and qualified in every further one.
 *
 * <p>Held by the resource set the models are in, as its package registry is, so that everything that turns an object
 * into an element, or finds an element's class, uses the same names without each being told. A resource set without it
 * is one of a single metamodel, whose names are plain.
 *
 * <p>Whether a class is qualified follows from the recorded metamodel alone, never from which further ones this
 * application has. Two applications with different further metamodels therefore call a class the same.
 */
public final class EmfTypeNames {

    /** Every class by its simple name, as in a project of one metamodel. */
    static final EmfTypeNames PLAIN = new EmfTypeNames(Map.of(), Map.of());

    private final Map<String, EPackage> own;
    private final Map<String, EPackage> further;

    private EmfTypeNames(Map<String, EPackage> own, Map<String, EPackage> further) {
        this.own = own;
        this.further = further;
    }

    /** The names in a project that records {@code metamodel}, for an application that also has {@code further}. */
    public static EmfTypeNames of(EPackage metamodel, List<EPackage> further) {
        return of(List.of(metamodel), further);
    }

    /** {@link #of(EPackage, List)}, where the recorded metamodel is stored as several packages. */
    public static EmfTypeNames of(List<EPackage> metamodel, List<EPackage> further) {
        Map<String, EPackage> own = new LinkedHashMap<>();
        metamodel.forEach(each -> addTo(own, each));
        Map<String, EPackage> others = new LinkedHashMap<>();
        further.forEach(each -> addTo(others, each));
        others.keySet().removeAll(own.keySet());
        return others.isEmpty() ? PLAIN : new EmfTypeNames(own, others);
    }

    private static void addTo(Map<String, EPackage> packages, EPackage metamodel) {
        for (EPackage reached : EmfTypes.reachable(metamodel)) {
            addWithin(packages, reached);
        }
    }

    private static void addWithin(Map<String, EPackage> packages, EPackage pkg) {
        packages.putIfAbsent(pkg.getNsURI(), pkg);
        pkg.getESubpackages().forEach(sub -> addWithin(packages, sub));
    }

    /** The names used in {@code resourceSet}; plain for {@code null} and for one that was told of no further metamodel. */
    static EmfTypeNames in(ResourceSet resourceSet) {
        if (resourceSet != null) {
            for (Adapter each : resourceSet.eAdapters()) {
                if (each instanceof Held held) {
                    return held.names;
                }
            }
        }
        return PLAIN;
    }

    static EmfTypeNames in(Resource resource) {
        return in(resource == null ? null : resource.getResourceSet());
    }

    /** Makes {@code resourceSet} use these names, and know the further metamodels. */
    public void useIn(ResourceSet resourceSet) {
        resourceSet.eAdapters().removeIf(each -> each instanceof Held);
        further.forEach((nsUri, pkg) -> resourceSet.getPackageRegistry().put(nsUri, pkg));
        if (!further.isEmpty()) {
            resourceSet.eAdapters().add(new Held(this));
        }
    }

    /** The name an element of {@code eClass} has as its type. */
    public String nameOf(EClass eClass) {
        String nsUri = eClass.getEPackage() == null ? null : eClass.getEPackage().getNsURI();
        return nsUri != null && further.containsKey(nsUri) ? TypeNames.qualified(nsUri, eClass.getName()) : eClass.getName();
    }

    /** The further metamodels' packages, with those their references reach. */
    public List<EPackage> further() {
        return new ArrayList<>(further.values());
    }

    public boolean isFurther(EPackage pkg) {
        return further.containsKey(pkg.getNsURI());
    }

    /** The class a qualified name means, or {@code null} for a plain name and for one of an unknown metamodel. */
    EClass qualifiedClass(String type) {
        EPackage pkg = further.isEmpty() ? null : further.get(String.valueOf(TypeNames.metamodelOf(type)));
        EClassifier found = pkg == null ? null : pkg.getEClassifier(TypeNames.simple(type));
        return found instanceof EClass eClass ? eClass : null;
    }

    /**
     * A copy of {@code element} under the name this project gives its class. A plain type is {@code metamodel}'s own class
     * of that name, or the one its references reach when it has none; a qualified one is already this project's.
     *
     * @throws IllegalArgumentException when {@code metamodel} has no such class
     */
    public ModelElement named(ModelElement element, EPackage metamodel) {
        EClass eClass = qualifiedClass(element.type());
        if (eClass == null) {
            eClass = metamodel.getEClassifier(element.type()) instanceof EClass declared ? declared
                    : EmfTypes.resolve(null, metamodel, element.type());
        }
        if (eClass == null) {
            throw EmfTypes.unknown(element.type(), metamodel);
        }
        ModelElement named = ModelElement.create(element.id(), nameOf(eClass));
        element.attributes().forEach(named::setAttribute);
        element.allReferences().forEach((feature, targets) -> named.references(feature).addAll(targets));
        element.allMultiAttributes().forEach((feature, values) -> named.attributeValues(feature).addAll(values));
        element.allFeatureMaps().forEach((feature, entries) -> named.featureMap(feature).addAll(entries));
        element.allMaps().forEach((feature, entries) -> named.mapValues(feature).putAll(entries));
        return named;
    }

    private static final class Held extends AdapterImpl {

        private final EmfTypeNames names;

        Held(EmfTypeNames names) {
            this.names = names;
        }
    }
}
