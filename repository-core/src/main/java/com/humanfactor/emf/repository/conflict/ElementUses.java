package com.humanfactor.emf.repository.conflict;

import com.humanfactor.emf.repository.model.MapValue;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.FeatureMapMoveOperation;
import com.humanfactor.emf.repository.operation.FeatureMapOperation;
import com.humanfactor.emf.repository.operation.FeatureOperation;
import com.humanfactor.emf.repository.operation.MReferenceMoveOperation;
import com.humanfactor.emf.repository.operation.MapOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import com.humanfactor.emf.repository.operation.ReparentOperation;
import com.humanfactor.emf.repository.operation.SingleReferenceOperation;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Which elements an edit <b>names</b>, and which of them it <b>uses</b>, so that the other side's delete of one is a
 * conflict (spec §8.4). Both detectors read it here, so that they cannot differ.
 *
 * <p>An edit uses every element it names, with two exceptions, because there a delete takes nothing away from it:
 * <ul>
 *   <li>the element that a reference is only <b>taken out of</b>, whether by a remove, a clear or a move elsewhere. If
 *       that element is deleted, the reference is gone as well;</li>
 *   <li>an element that the same edit deletes. Both sides want it gone.</li>
 * </ul>
 * What is taken out still counts as used. An edit that takes a child out of its container and leaves it at the top of the
 * model looks the same as one that drops a reference, and there a delete of the child would take away what the edit kept.
 */
final class ElementUses {

    private ElementUses() {
    }

    /** What the primitives of one edit use, together. */
    static Set<ModelElementId> of(List<AbstractOperation> primitives) {
        Set<ModelElementId> deletedHere = new HashSet<>();
        for (AbstractOperation op : primitives) {
            if (op instanceof CreateDeleteOperation cd) {
                for (ModelElement element : cd.elements()) {
                    if (cd.isDelete()) {
                        deletedHere.add(element.id());
                    } else {
                        deletedHere.remove(element.id()); // deleted and put back, as a paste does
                    }
                }
            }
        }
        Set<ModelElementId> used = new HashSet<>();
        for (AbstractOperation op : primitives) {
            if (op instanceof FeatureOperation feature && !deletedHere.contains(feature.modelElementId())) {
                Set<ModelElementId> named = named(op);
                if (op instanceof ReparentOperation move) {
                    if (!move.oldParent().equals(move.newParent())) {
                        named.remove(move.oldParent());
                    }
                } else if (onlyTakesAReferenceOut(op)) {
                    named.remove(feature.modelElementId());
                }
                used.addAll(named);
            }
        }
        used.removeAll(deletedHere);
        return used;
    }

    private static boolean onlyTakesAReferenceOut(AbstractOperation op) {
        if (op instanceof MReferenceMoveOperation || op instanceof FeatureMapMoveOperation) {
            return false;
        }
        if (op instanceof MultiReferenceOperation many) {
            return !many.isAdd();
        }
        if (op instanceof SingleReferenceOperation single) {
            return single.newValue() == null;
        }
        if (op instanceof MapOperation map) {
            return map.newValue() == null && (map.key() instanceof ModelElementId
                    || map.oldValue() != null && map.oldValue().isReference());
        }
        return op instanceof FeatureMapOperation entry && !entry.isAdd() && entry.entry().isReference();
    }

    /**
     * Every element a primitive names: the one whose feature it writes, and those it holds as a value.
     *
     * <p>A move names three. Its {@code modelElementId()} is the child, which is what two moves are paired by, and the
     * elements it writes are the two parents.
     */
    static Set<ModelElementId> named(AbstractOperation op) {
        Set<ModelElementId> ids = new HashSet<>();
        if (op instanceof FeatureOperation feature) {
            ids.add(feature.modelElementId());
        }
        if (op instanceof ReparentOperation r) {
            ids.add(r.oldParent());
            ids.add(r.newParent());
        } else if (op instanceof MReferenceMoveOperation mv) {
            ids.add(mv.value());
        } else if (op instanceof MultiReferenceOperation m) {
            ids.addAll(m.values());
        } else if (op instanceof SingleReferenceOperation s) {
            if (s.oldValue() != null) {
                ids.add(s.oldValue());
            }
            if (s.newValue() != null) {
                ids.add(s.newValue());
            }
        } else if (op instanceof MapOperation mp) {
            addReferenced(ids, mp.oldValue());
            addReferenced(ids, mp.newValue());
            if (mp.key() instanceof ModelElementId keyId) {
                ids.add(keyId); // an EObject key names the element it is keyed by
            }
        } else if (op instanceof FeatureMapOperation fm) {
            addReferenced(ids, fm.entry().value()); // a reference-valued entry names its element
        }
        return ids;
    }

    private static void addReferenced(Set<ModelElementId> ids, MapValue cell) {
        if (cell != null && cell.isReference()) {
            ids.add(cell.reference());
        }
    }

    /** Every element the primitives of one edit delete: the whole subtree of a delete, not only its head. */
    static Set<ModelElementId> deletedBy(List<AbstractOperation> primitives) {
        Set<ModelElementId> ids = new HashSet<>();
        for (AbstractOperation op : primitives) {
            if (op instanceof CreateDeleteOperation cd && cd.isDelete()) {
                for (ModelElement element : cd.elements()) {
                    ids.add(element.id());
                }
            }
        }
        return ids;
    }
}
