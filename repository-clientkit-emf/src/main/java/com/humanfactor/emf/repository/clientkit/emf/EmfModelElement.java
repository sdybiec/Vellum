package com.humanfactor.emf.repository.clientkit.emf;

import com.humanfactor.emf.repository.model.FeatureMapEntry;
import com.humanfactor.emf.repository.model.MapValue;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;

import org.eclipse.emf.common.util.EList;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.util.FeatureMap;

import java.util.AbstractList;
import java.util.AbstractMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A write-through {@link ModelElement} over an {@link EObject} (spec §4.1). Attribute and
 * reference edits modify the EMF model in place; {@link #references(String)} returns a
 * live {@code List<ModelElementId>} view that translates ids ⇄ {@code EObject}s.
 */
public final class EmfModelElement implements ModelElement {

    private final EObject eo;
    private final EmfProject project;

    EmfModelElement(EObject eo, EmfProject project) {
        this.eo = eo;
        this.project = project;
    }

    @Override
    public ModelElementId id() {
        return project.idOf(eo);
    }

    @Override
    public String type() {
        return project.typeNames().nameOf(eo.eClass());
    }

    @Override
    public Object getAttribute(String feature) {
        EStructuralFeature f = eo.eClass().getEStructuralFeature(feature);
        return f instanceof EAttribute && !f.isMany() && eo.eIsSet(f) ? EmfEnums.toStorable(f, eo.eGet(f)) : null;
    }

    @Override
    public void setAttribute(String feature, Object value) {
        EStructuralFeature f = eo.eClass().getEStructuralFeature(feature);
        if (!(f instanceof EAttribute) || f.isMany() || f.isTransient() || !f.isChangeable()) {
            return;
        }
        if (value == null) {
            eo.eUnset(f);
        } else {
            eo.eSet(f, EmfEnums.toEmf(f, value));
        }
    }

    @Override
    public List<ModelElementId> references(String feature) {
        EStructuralFeature f = eo.eClass().getEStructuralFeature(feature);
        if (!(f instanceof EReference reference) || EmfMaps.isMapFeature(reference)
                || EmfFeatureMaps.isFeatureMapMember(reference)) {
            return new java.util.ArrayList<>(); // unknown reference (or a map / feature-map-member) → no-op view
        }
        return reference.isMany()
                ? new ManyReferenceList(eo, reference, project)
                : new SingleReferenceList(eo, reference, project);
    }

    @Override
    public Map<Object, MapValue> mapValues(String feature) {
        EStructuralFeature f = eo.eClass().getEStructuralFeature(feature);
        if (!EmfMaps.isMapFeature(f)) {
            return new LinkedHashMap<>(); // unknown / non-map feature → no-op view
        }
        return new LiveMapView(eo, (EReference) f, project);
    }

    @Override
    public List<FeatureMapEntry> featureMap(String feature) {
        EStructuralFeature f = eo.eClass().getEStructuralFeature(feature);
        if (!EmfFeatureMaps.isFeatureMapFeature(f)) {
            return new java.util.ArrayList<>(); // unknown / non-feature-map feature → no-op view
        }
        return new LiveFeatureMapView(eo, (EAttribute) f, project);
    }

    @Override
    public List<Object> attributeValues(String feature) {
        EStructuralFeature f = eo.eClass().getEStructuralFeature(feature);
        if (!(f instanceof EAttribute a) || !a.isMany()
                || EmfFeatureMaps.isFeatureMapFeature(a) || EmfFeatureMaps.isFeatureMapMember(a)) {
            return new java.util.ArrayList<>(); // unknown / single / feature-map attribute → no-op view
        }
        return new ManyAttributeList(eo, a);
    }

    @Override
    public Map<String, Object> attributes() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (EAttribute a : eo.eClass().getEAllAttributes()) {
            if (EmfFeatureMaps.isFeatureMapFeature(a) || EmfFeatureMaps.isFeatureMapMember(a)) {
                continue; // a feature-map group is exposed through allFeatureMaps; a member is a view
            }
            if (a.isTransient()) {
                continue; // not stored, as EmfModelMapper leaves it out
            }
            if (eo.eIsSet(a) && !a.isMany()) {
                out.put(a.getName(), EmfEnums.toStorable(a, eo.eGet(a)));
            }
        }
        return out;
    }

    @Override
    public Map<String, List<ModelElementId>> allReferences() {
        Map<String, List<ModelElementId>> out = new LinkedHashMap<>();
        for (EReference r : eo.eClass().getEAllReferences()) {
            if (EmfMaps.isMapFeature(r) || EmfFeatureMaps.isFeatureMapMember(r)) {
                continue; // map features go through allMaps; feature-map member views through the group feature
            }
            List<ModelElementId> targets = references(r.getName());
            if (!targets.isEmpty()) {
                out.put(r.getName(), new java.util.ArrayList<>(targets));
            }
        }
        return out;
    }

    @Override
    public Map<String, Map<Object, MapValue>> allMaps() {
        Map<String, Map<Object, MapValue>> out = new LinkedHashMap<>();
        for (EReference r : eo.eClass().getEAllReferences()) {
            if (EmfMaps.isMapFeature(r)) {
                Map<Object, MapValue> view = mapValues(r.getName());
                if (!view.isEmpty()) {
                    out.put(r.getName(), view);
                }
            }
        }
        return out;
    }

    @Override
    public Map<String, List<FeatureMapEntry>> allFeatureMaps() {
        Map<String, List<FeatureMapEntry>> out = new LinkedHashMap<>();
        for (EAttribute a : eo.eClass().getEAllAttributes()) {
            if (EmfFeatureMaps.isFeatureMapFeature(a)) {
                List<FeatureMapEntry> view = featureMap(a.getName());
                if (!view.isEmpty()) {
                    out.put(a.getName(), new java.util.ArrayList<>(view));
                }
            }
        }
        return out;
    }

    @Override
    public Map<String, List<Object>> allMultiAttributes() {
        Map<String, List<Object>> out = new LinkedHashMap<>();
        for (EAttribute a : eo.eClass().getEAllAttributes()) {
            if (a.isMany() && !EmfFeatureMaps.isFeatureMapFeature(a) && !EmfFeatureMaps.isFeatureMapMember(a)) {
                List<Object> view = attributeValues(a.getName());
                if (!view.isEmpty()) {
                    out.put(a.getName(), new java.util.ArrayList<>(view));
                }
            }
        }
        return out;
    }

    /** A deep copy is a detached, serializable in-memory snapshot (never aliases EMF). */
    @Override
    public ModelElement deepCopy() {
        return EmfModelMapper.toModelElement(eo, project::idOf, project.typeNames());
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof ModelElement && deepCopy().equals(o);
    }

    @Override
    public int hashCode() {
        return deepCopy().hashCode();
    }

    @Override
    public String toString() {
        return "EmfModelElement(" + id() + ", type=" + type() + ")";
    }

    // ---- live reference-list views --------------------------------------------

    /** A live {@code List<ModelElementId>} over a many-valued EReference's {@code EList}. */
    private static final class ManyReferenceList extends AbstractList<ModelElementId>
            implements com.humanfactor.emf.repository.model.ReorderableList {
        private final EObject owner;
        private final EList<EObject> list;
        private final EmfProject project;
        private final boolean unique;
        /** Whether a write here can adopt or orphan an element, so it must {@link EmfProject#settle} what it moved. */
        private final boolean parents;

        ManyReferenceList(EObject eo, EReference reference, EmfProject project) {
            this.owner = eo;
            this.list = EmfProject.eList(eo, reference);
            this.project = project;
            this.unique = reference.isUnique();
            this.parents = reference.isContainment();
        }

        @Override
        public ModelElementId get(int index) {
            return project.idOf(list.get(index));
        }

        @Override
        public int size() {
            return list.size();
        }

        /**
         * Inserts {@code id}, and on a unique reference does nothing when the list already holds it.
         *
         * <p><b>Why an add can arrive for a target that is already there.</b> When a containment reference has an
         * {@code eOpposite} — the container reference on the child, the ordinary EMF way to say "the child knows its
         * owner" — writing either end writes both: EMF's inverse handling makes {@code child.setOwner(owner)} and
         * {@code owner.getChildren().add(child)} one operation, and a recorder watching the model sees both the
         * single-reference set and the many-reference add. Replaying the pair then applies the add to a list the set has
         * already filled, and an {@code EList} over a unique {@code EReference} answers that with
         * {@code IllegalArgumentException: The 'no duplicates' constraint is violated}. The update fails, and a
         * perfectly ordinary model becomes unsyncable. Sonoteca hit this the day it gave a containment an
         * {@code eOpposite}.
         *
         * <p><b>The check belongs here and not in the operation.</b> {@code MultiReferenceOperation.unique()} looks like
         * the place for it and is not: that flag is merge metadata, and the algebra tests deliberately build
         * {@code [X, X]} on a reference through it, because the inverse of an index-based add has to restore a repeated
         * value. The constraint that actually throws is the one this class writes through —
         * {@code EReference.isUnique()} on the real {@code EList} — so this is the only layer that can tell a duplicate
         * that would be rejected from a repeat that is legitimate. {@code InMemoryProject} keeps its bag semantics
         * untouched.
         *
         * <p>Skipping reaches the state the operation describes: on a unique list an add of a present target has nothing
         * to do. It also makes apply idempotent here, which recovery and the merge's re-record need anyway, both
         * replaying operations onto states that may already carry part of them.
         */
        @Override
        public void add(int index, ModelElementId id) {
            EObject target = project.resolve(id);
            if (target == null) {
                return;
            }
            if (unique && list.contains(target)) {
                // Already here, put here by EMF writing the other end of a bidirectional pair: the recorder writes a
                // many-end insert as the single end's set and then the add, and replaying the set appends this element
                // to the end of the list. Skipping the add, as this did, left it there; the neutral model, which writes
                // each end alone, puts it where the add says — so a live replica, a reopened one included, held the
                // list in a different order from head (design ledger, 2026-12-09). The add's position is the one the
                // user chose, so the element moves there: the list then has the size and the order the neutral one has.
                int from = list.indexOf(target);
                int to = Math.min(Math.max(index, 0), list.size() - 1);
                if (from != to) {
                    list.move(to, from);
                    modCount++;
                }
                return;
            }
            if (parents && EmfProject.nests(owner, target)) {
                return; // a live model cannot hold a containment cycle: see EmfProject#nests
            }
            list.add(index, target);
            modCount++;
            if (parents) {
                project.settle(target);
            }
        }

        /** {@code EList.move}: one change that writes neither end's opposite. See ReorderableList. */
        @Override
        public void reorder(int to, int from) {
            list.move(to, from);
            modCount++;
        }

        @Override
        public ModelElementId remove(int index) {
            EObject removed = list.remove(index);
            modCount++;
            ModelElementId id = project.idOf(removed);
            if (parents) {
                project.settle(removed);
            }
            return id;
        }

        @Override
        public ModelElementId set(int index, ModelElementId id) {
            EObject target = project.resolve(id);
            if (parents && EmfProject.nests(owner, target)) {
                return project.idOf(list.get(index)); // see EmfProject#nests
            }
            EObject old = list.set(index, target);
            ModelElementId oldId = project.idOf(old);
            if (parents) {
                project.settle(old);
                project.settle(target);
            }
            return oldId;
        }
    }

    /**
     * A live {@code Map<Object, MapValue>} over a map-valued feature's {@link org.eclipse.emf.common.util.EMap}.
     * Reads snapshot the current entries; {@code put}/{@code remove} write through to the EMap.
     */
    private static final class LiveMapView extends AbstractMap<Object, MapValue> {
        private final EObject eo;
        private final EReference mapFeature;
        private final EmfProject project;

        LiveMapView(EObject eo, EReference mapFeature, EmfProject project) {
            this.eo = eo;
            this.mapFeature = mapFeature;
            this.project = project;
        }

        @Override
        public Set<Entry<Object, MapValue>> entrySet() {
            return EmfMaps.read(eo, mapFeature, project::idOf).entrySet();
        }

        @Override
        public MapValue put(Object key, MapValue value) {
            MapValue previous = get(key);
            EmfMaps.put(eo, mapFeature, key, value, project::resolve);
            settle(project, previous);
            settle(project, value);
            return previous;
        }

        @Override
        public MapValue remove(Object key) {
            MapValue previous = get(key);
            EmfMaps.removeKey(eo, mapFeature, key, project::resolve);
            settle(project, previous);
            return previous;
        }
    }

    /** Settles the element {@code value} names, if it names one; a map or feature-map write may have moved it. */
    private static void settle(EmfProject project, MapValue value) {
        if (value != null && value.isReference()) {
            project.settle(project.resolve(value.reference()));
        }
    }

    /**
     * A live, write-through {@code List<FeatureMapEntry>} over a feature-map feature's {@code FeatureMap}.
     * {@code get}/{@code size} read the current entries; {@code add}/{@code remove} write through to the EMap's
     * ordered storage, so a {@link com.humanfactor.emf.repository.operation.FeatureMapOperation} applied to a
     * live element edits the EMF model in place.
     */
    private static final class LiveFeatureMapView extends AbstractList<FeatureMapEntry> {
        private final EObject eo;
        private final EAttribute fmFeature;
        private final EmfProject project;

        LiveFeatureMapView(EObject eo, EAttribute fmFeature, EmfProject project) {
            this.eo = eo;
            this.fmFeature = fmFeature;
            this.project = project;
        }

        private FeatureMap featureMap() {
            return (FeatureMap) eo.eGet(fmFeature);
        }

        @Override
        public FeatureMapEntry get(int index) {
            return EmfFeatureMaps.entryOf(featureMap().get(index), project::idOf);
        }

        @Override
        public int size() {
            return featureMap().size();
        }

        @Override
        public void add(int index, FeatureMapEntry entry) {
            int before = size();
            EmfFeatureMaps.add(eo, fmFeature, index, entry, project::resolve);
            if (size() != before) {
                modCount++;
            }
            settle(project, entry.value());
        }

        @Override
        public FeatureMapEntry remove(int index) {
            FeatureMapEntry previous = get(index);
            EmfFeatureMaps.removeAt(eo, fmFeature, index);
            modCount++;
            settle(project, previous.value());
            return previous;
        }
    }

    /**
     * A live {@code List<Object>} over a many-valued {@link EAttribute}'s {@code EList}, translating each
     * datatype value storable ⇄ EMF ({@link EmfEnums}) — so a
     * {@link com.humanfactor.emf.repository.operation.MultiAttributeOperation} applied to a live element edits
     * the EMF model in place.
     */
    private static final class ManyAttributeList extends AbstractList<Object> {
        private final EAttribute attribute;
        private final EList<Object> list;

        @SuppressWarnings("unchecked")
        ManyAttributeList(EObject eo, EAttribute attribute) {
            this.attribute = attribute;
            this.list = (EList<Object>) eo.eGet(attribute);
        }

        @Override
        public Object get(int index) {
            return EmfEnums.toStorable(attribute, list.get(index));
        }

        @Override
        public int size() {
            return list.size();
        }

        @Override
        public void add(int index, Object element) {
            list.add(index, EmfEnums.toEmf(attribute, element));
            modCount++;
        }

        @Override
        public Object remove(int index) {
            return EmfEnums.toStorable(attribute, list.remove(index));
        }

        @Override
        public Object set(int index, Object element) {
            return EmfEnums.toStorable(attribute, list.set(index, EmfEnums.toEmf(attribute, element)));
        }
    }

    /** A live {@code List<ModelElementId>} of size 0/1 over a single-valued EReference. */
    private static final class SingleReferenceList extends AbstractList<ModelElementId> {
        private final EObject eo;
        private final EReference reference;
        private final EmfProject project;

        SingleReferenceList(EObject eo, EReference reference, EmfProject project) {
            this.eo = eo;
            this.reference = reference;
            this.project = project;
        }

        private EObject current() {
            return (EObject) eo.eGet(reference);
        }

        @Override
        public ModelElementId get(int index) {
            EObject value = current();
            if (index != 0 || value == null) {
                throw new IndexOutOfBoundsException(index);
            }
            return project.idOf(value);
        }

        @Override
        public int size() {
            return current() == null ? 0 : 1;
        }

        @Override
        public void add(int index, ModelElementId id) {
            EObject target = project.resolve(id);
            if (target != null && !nestsItself(target)) {
                EObject old = current();
                eo.eSet(reference, target);
                modCount++;
                settle(old, target);
            }
        }

        @Override
        public ModelElementId remove(int index) {
            EObject old = current();
            eo.eUnset(reference);
            modCount++;
            ModelElementId oldId = old == null ? null : project.idOf(old);
            settle(old, null);
            return oldId;
        }

        @Override
        public ModelElementId set(int index, ModelElementId id) {
            EObject old = current();
            EObject target = project.resolve(id);
            if (nestsItself(target)) {
                return old == null ? null : project.idOf(old); // see EmfProject#nests
            }
            eo.eSet(reference, target);
            ModelElementId oldId = old == null ? null : project.idOf(old);
            settle(old, target);
            return oldId;
        }

        /**
         * Whether writing {@code target} here would put something inside itself: on a containment, the target would
         * contain this element; on a container reference (a containment's {@code eOpposite}), this element would
         * contain its new container. See {@link EmfProject#nests}.
         */
        private boolean nestsItself(EObject target) {
            return reference.isContainment() ? EmfProject.nests(eo, target)
                    : reference.isContainer() && EmfProject.nests(target, eo);
        }

        /**
         * A containment write moves the old and new values; a write to a container reference (a containment's
         * {@code eOpposite}, held by the child) moves this element and nothing else.
         */
        private void settle(EObject old, EObject target) {
            if (reference.isContainment()) {
                project.settle(old);
                project.settle(target);
            } else if (reference.isContainer()) {
                project.settle(eo);
            }
        }
    }
}
