package com.humanfactor.emf.repository.clientkit.emf;

import com.humanfactor.emf.repository.model.TypeNames;

import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EClassifier;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.resource.ResourceSet;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Resolves an {@link EClass} by simple name across more than one metamodel (spec §6.1). The
 * {@link Project} graph keys each element only by its {@code EClass} <em>name</em>, so rebuilding EMF
 * from it needs to find that class — and a cross-metamodel type like the library's external
 * {@code Person} lives in a <em>different</em> {@link EPackage}, reachable only through the reference
 * that targets it ({@code Library.patrons}). This looks in the preferred package first, then every
 * package reachable from it by following reference target types, then the resource set's registry, so an
 * external type reconstructs by name without the caller having to pre-register it.
 */
final class EmfTypes {

    private EmfTypes() {
    }

    /**
     * The {@link EClass} named {@code name} across the preferred package, the packages reachable from it, and the
     * resource set's registry; {@code null} when no package declares it.
     *
     * @throws IllegalArgumentException when more than one package declares that name — see the class comment.
     *     Preferring one of them would be picking an answer the neutral model does not contain.
     */
    static EClass resolve(ResourceSet resourceSet, EPackage preferred, String name) {
        EmfTypeNames names = EmfTypeNames.in(resourceSet);
        EClass qualified = names.qualifiedClass(name);
        if (qualified != null) {
            return qualified;
        }
        Map<String, EClass> candidates = new LinkedHashMap<>();
        consider(preferred, name, candidates);
        for (EPackage pkg : reachable(preferred)) {
            consider(pkg, name, candidates);
        }
        if (resourceSet != null) {
            for (Object pkg : resourceSet.getPackageRegistry().values()) {
                if (pkg instanceof EPackage ePackage && !names.isFurther(ePackage)) { // a plain name is never of those
                    consider(ePackage, name, candidates);
                }
            }
        }
        if (candidates.size() > 1) {
            throw new IllegalArgumentException("the type name '" + name + "' is declared by "
                    + candidates.size() + " metamodels reachable here — " + candidates.keySet()
                    + " — and the project names both by the simple name, so which one was meant cannot be "
                    + "recovered. Rebuilding would silently produce an element of the wrong class. Map these "
                    + "models under one metamodel, or rename the collision away.");
        }
        return candidates.isEmpty() ? null : candidates.values().iterator().next();
    }

    /** What to say of a type {@link #resolve} did not find. */
    static IllegalArgumentException unknown(String type, EPackage preferred) {
        String further = TypeNames.metamodelOf(type);
        return new IllegalArgumentException(further == null
                ? "no EClass '" + type + "' reachable from " + preferred.getNsURI()
                : "the project has a '" + TypeNames.simple(type) + "' of the metamodel " + further
                        + ", which this application did not open it with");
    }

    /** Records {@code pkg}'s class of that name, keyed by nsURI so one metamodel reached twice counts once. */
    private static void consider(EPackage pkg, String name, Map<String, EClass> candidates) {
        EClass found = classIn(pkg, name);
        if (found != null) {
            candidates.putIfAbsent(pkg.getNsURI(), found);
        }
    }

    /** Every package reachable from {@code root} by following reference target types, transitively. */
    static Set<EPackage> reachable(EPackage root) {
        Set<EPackage> seen = new LinkedHashSet<>();
        Deque<EPackage> queue = new ArrayDeque<>();
        if (root != null) {
            seen.add(root);
            queue.add(root);
        }
        while (!queue.isEmpty()) {
            for (EClassifier classifier : queue.poll().getEClassifiers()) {
                if (classifier instanceof EClass eClass) {
                    for (EReference reference : eClass.getEAllReferences()) {
                        EClass target = reference.getEReferenceType();
                        EPackage pkg = target == null ? null : target.getEPackage();
                        if (pkg != null && seen.add(pkg)) {
                            queue.add(pkg);
                        }
                    }
                }
            }
        }
        return seen;
    }

    private static EClass classIn(EPackage pkg, String name) {
        return pkg != null && pkg.getEClassifier(name) instanceof EClass eClass ? eClass : null;
    }
}
