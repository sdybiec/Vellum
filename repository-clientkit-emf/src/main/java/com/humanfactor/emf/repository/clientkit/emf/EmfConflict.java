package com.humanfactor.emf.repository.clientkit.emf;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.xmi.XMIResource;

import com.humanfactor.emf.repository.merge.Decision;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.FeatureTouch;

/**
 * One element of a live EMF model that the local edits and the server's newer versions both changed, in EMF terms:
 * the element, whether the other side deleted it, and, for each feature both sides wrote, the value here and the
 * value at the server head.
 *
 * <p>An element whose {@code features} is empty was changed by both sides in different features, or as a whole on
 * one side (a deletion, a move) and in a feature on the other, or conflicts by one of the application's own rules
 * ({@code EmfWorkspace.reserving}), which can pair edits to different elements. A value the other side holds is converted as the model
 * mapper converts it: an attribute to its EMF value (the feature's default when unset), a reference to the objects
 * this model holds under the same ids, leaving out any it does not hold, because the other side created them. Map
 * and feature-map features report {@code null} as the other side's value, since there is no EMF form of one without
 * its owner.
 *
 *
 * <p>The merge decides some conflicts together: one {@link Decision} can hold local edits to several elements, for
 * instance when one incoming change (a deletion, a move, one end of a reference) conflicts with edits to each of
 * them, and taking its incoming side rejects all those edits. {@code linked} names the other elements decided
 * together with this one: those sharing a decision with it, and theirs in turn, as {@link
 * com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspaceProject#resolveKeepingTheirs} would carry a
 * choice across them. A resolution keeps theirs for all of a linked set or for none of it.
 *
 * @param element       the element, as this model holds it
 * @param deletedByThem whether the server head no longer holds the element; keeping mine brings it back
 * @param features      the features both sides wrote, in the order the local edits first wrote them
 * @param linked        the other elements decided together with this one, as this model holds them; empty when it
 *                      is decided alone
 */
public record EmfConflict(EObject element, boolean deletedByThem, List<Feature> features, Set<EObject> linked) {

    public EmfConflict {
        Objects.requireNonNull(element, "element");
        features = List.copyOf(features);
        linked = Collections.unmodifiableSet(new LinkedHashSet<>(linked));
    }

    /** A conflict decided alone. */
    public EmfConflict(EObject element, boolean deletedByThem, List<Feature> features) {
        this(element, deletedByThem, features, Set.of());
    }

    /**
     * A feature of {@link EmfConflict#element()} both sides wrote.
     *
     * @param feature the feature
     * @param mine    its value in this model: the object {@code eGet} returns, or an unmodifiable copy of a list
     * @param theirs  its value at the server head, as described on {@link EmfConflict}
     */
    public record Feature(EStructuralFeature feature, Object mine, Object theirs) {
    }

    /**
     * The conflicts of a {@link com.humanfactor.emf.repository.client.ConflictPreview}'s decisions, against the live
     * model in {@code resource}, one per element the local operations of a decision write; an element several
     * decisions name appears once, linked to the elements it shares a decision with. Reads the model, so it belongs
     * on the model's thread.
     */
    public static List<EmfConflict> of(List<Decision> decisions, Project theirs, XMIResource resource) {
        return of(decisions, theirs, (String id) -> {
            EObject eo = resource.getEObject(id);
            return eo != null && eo.eResource() == resource ? eo : null;
        });
    }

    /** {@link #of(List, Project, XMIResource)} for a project of several models: {@code held} finds an object by id. */
    public static List<EmfConflict> of(List<Decision> decisions, Project theirs, Function<String, EObject> held) {
        Map<String, Set<String>> localFeatures = new LinkedHashMap<>();
        Set<FeatureTouch> incoming = new LinkedHashSet<>();
        Map<String, String> parent = new HashMap<>();
        for (Decision decision : decisions) {
            String first = null;
            for (AbstractOperation op : decision.localOperations()) {
                for (FeatureTouch touch : op.involvedFeatures()) {
                    String element = touch.element().value();
                    if (first == null) {
                        first = root(parent, element);
                    } else {
                        parent.put(root(parent, element), first);
                    }
                    Set<String> features = localFeatures.computeIfAbsent(touch.element().value(),
                            k -> new LinkedHashSet<>());
                    if (!touch.isWholeElement()) {
                        features.add(touch.feature());
                    }
                }
            }
            for (AbstractOperation op : decision.incomingOperations()) {
                incoming.addAll(op.involvedFeatures());
            }
        }
        List<EmfConflict> out = new ArrayList<>();
        for (Map.Entry<String, Set<String>> entry : localFeatures.entrySet()) {
            EObject eo = held.apply(entry.getKey());
            if (eo == null) {
                continue; // deleted here: nothing of it to show or keep
            }
            ModelElementId id = ModelElementId.fromString(entry.getKey());
            ModelElement theirElement = theirs.contains(id) ? theirs.element(id) : null;
            List<Feature> features = new ArrayList<>();
            if (theirElement != null) {
                boolean wholeThere = incoming.contains(FeatureTouch.wholeElement(id));
                for (String name : entry.getValue()) {
                    EStructuralFeature feature = eo.eClass().getEStructuralFeature(name);
                    if (feature != null && (wholeThere || incoming.contains(FeatureTouch.of(id, name)))) {
                        features.add(new Feature(feature, mine(eo, feature), theirs(feature, theirElement, held)));
                    }
                }
            }
            out.add(new EmfConflict(eo, theirElement == null, features, linked(parent, entry.getKey(), localFeatures,
                    held)));
        }
        return out;
    }

    /** The representative of {@code element}'s set of elements decided together. */
    private static String root(Map<String, String> parent, String element) {
        String at = element;
        for (String up = parent.get(at); up != null && !up.equals(at); up = parent.get(at)) {
            at = up;
        }
        parent.put(element, at);
        return at;
    }

    /** The elements this model holds that share {@code element}'s set, other than {@code element}. */
    private static Set<EObject> linked(Map<String, String> parent, String element, Map<String, Set<String>> elements,
            Function<String, EObject> held) {
        String set = root(parent, element);
        Set<EObject> linked = new LinkedHashSet<>();
        for (String other : elements.keySet()) {
            if (!other.equals(element) && root(parent, other).equals(set)) {
                EObject eo = held.apply(other);
                if (eo != null) {
                    linked.add(eo);
                }
            }
        }
        return linked;
    }


    private static Object mine(EObject eo, EStructuralFeature feature) {
        Object value = eo.eGet(feature);
        return value instanceof List<?> list ? Collections.unmodifiableList(new ArrayList<>(list)) : value;
    }

    private static Object theirs(EStructuralFeature feature, ModelElement element, Function<String, EObject> held) {
        String name = feature.getName();
        if (EmfMaps.isMapFeature(feature) || EmfFeatureMaps.isFeatureMapFeature(feature)
                || EmfFeatureMaps.isFeatureMapMember(feature)) {
            return null;
        }
        if (feature instanceof EAttribute) {
            if (feature.isMany()) {
                List<Object> values = new ArrayList<>();
                for (Object value : element.attributeValues(name)) {
                    values.add(EmfEnums.toEmf(feature, value));
                }
                return Collections.unmodifiableList(values);
            }
            Object value = element.getAttribute(name);
            return value == null ? feature.getDefaultValue() : EmfEnums.toEmf(feature, value);
        }
        if (feature instanceof EReference) {
            List<EObject> targets = new ArrayList<>();
            for (ModelElementId target : element.references(name)) {
                EObject eo = held.apply(target.value());
                if (eo != null) {
                    targets.add(eo);
                }
            }
            return feature.isMany() ? Collections.unmodifiableList(targets) : (targets.isEmpty() ? null : targets.get(0));
        }
        return null;
    }
}
