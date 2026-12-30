package com.humanfactor.emf.repository.model;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Writes what an {@link OverlayProject} changed into the project it overlays, so that afterwards the base reads as the
 * overlay did (design note {@code metamodel-aware-merging.md}, §4.2).
 *
 * <p>The order is one a live EMF model can hold, and it keeps every object's identity: an element the overlay created
 * is added bare first, so anything may point at it; then each touched element's features are brought to the
 * overlay's values in three passes over all of them — values a list lacks are inserted, values it has too many of are
 * removed, and what is left is reordered by moves, never by a remove and an add — so a child moving between two
 * parents is added to the new one, which EMF does by moving it, before the old one is asked to let it go; then the
 * removed elements are removed. A live model writes the far end of a paired reference itself as it goes, which can
 * disturb an element already brought up to date; the passes repeat over whatever still differs, a few times at most,
 * because a well-formed target is a fixpoint of those writes.
 *
 * <p>The property this class owes, and the only one: applied to any base, the elements the overlay touched, and every
 * element they named before or after, read afterwards exactly as the overlay reads them. {@link #apply} checks it and
 * throws if it does not hold, naming the element — a defect in this class or in the base's writes, never a state to
 * carry on from.
 */
public final class OverlayDiff {

    /** How many passes a live model's echoes may take to settle; one more than any observed. */
    private static final int MAX_ROUNDS = 4;

    private OverlayDiff() {
    }

    /** Writes the overlay's changes into its base. */
    public static void apply(OverlayProject overlay) {
        if (overlay.isUntouched()) {
            return;
        }
        Project live = overlay.base();
        keepWhatAnAddWillDisturb(overlay, live);
        Set<ModelElementId> written = overlay.writtenIds();
        Set<ModelElementId> removed = overlay.removedIds();
        Set<ModelElementId> checked = neighbourhood(overlay, written, removed);

        for (ModelElementId id : written) {
            if (!live.contains(id)) {
                live.addElement(ModelElement.create(id, overlay.elementForReading(id).type()));
            }
        }
        List<ModelElementId> differing = new ArrayList<>(written);
        for (int round = 0; round < MAX_ROUNDS && !differing.isEmpty(); round++) {
            sync(overlay, live, differing);
            differing = differing(overlay, live, checked, removed);
        }
        for (ModelElementId id : removed) {
            if (live.contains(id)) {
                live.removeElement(id);
            }
        }
        List<ModelElementId> left = differing(overlay, live, checked, Set.of());
        for (ModelElementId id : removed) {
            if (live.contains(id)) {
                left.add(id);
            }
        }
        if (!left.isEmpty()) {
            ModelElementId first = left.get(0);
            throw new IllegalStateException("the merged result did not land: " + left.size()
                    + " element(s) differ, first " + first.value() + " — reads " + contentOf(live.elementForReading(first))
                    + ", should read " + contentOf(overlay.elementForReading(first)) + "; all: " + left);
        }
    }

    /**
     * Copies into the overlay what each element it adds to {@code live} names. Adding it writes the far ends of its
     * paired references, at the end of their lists, and the overlay reads an element it has not touched straight from
     * {@code live}: read afterwards, such a far end would only be compared with itself.
     */
    private static void keepWhatAnAddWillDisturb(OverlayProject overlay, Project live) {
        Set<ModelElementId> named = new LinkedHashSet<>();
        for (ModelElementId id : overlay.writtenIds()) {
            if (!live.contains(id)) {
                namedBy(overlay.elementForReading(id), named);
            }
        }
        for (ModelElementId id : named) {
            overlay.element(id);
        }
    }

    /** An element as its neutral content, so a live one prints what it holds rather than only its id; "absent" for none. */
    private static String contentOf(ModelElement element) {
        return element == null ? "absent" : String.valueOf(element.deepCopy());
    }

    /** The touched elements, and every element they or a removed element named, before or after: what a write reaches. */
    private static Set<ModelElementId> neighbourhood(OverlayProject overlay, Set<ModelElementId> written,
                                                     Set<ModelElementId> removed) {
        Set<ModelElementId> out = new LinkedHashSet<>(written);
        Project live = overlay.base();
        for (ModelElementId id : written) {
            namedBy(overlay.elementForReading(id), out);
            namedBy(live.elementForReading(id), out);
        }
        for (ModelElementId id : removed) {
            namedBy(live.elementForReading(id), out);
        }
        out.removeAll(removed);
        return out;
    }

    private static void namedBy(ModelElement element, Set<ModelElementId> into) {
        if (element == null) {
            return;
        }
        for (List<ModelElementId> refs : element.allReferences().values()) {
            into.addAll(refs);
        }
        for (List<FeatureMapEntry> entries : element.allFeatureMaps().values()) {
            for (FeatureMapEntry entry : entries) {
                if (entry.isReference()) {
                    into.add(entry.value().reference());
                }
            }
        }
        for (Map<Object, MapValue> map : element.allMaps().values()) {
            for (Map.Entry<Object, MapValue> e : map.entrySet()) {
                if (e.getKey() instanceof ModelElementId key) {
                    into.add(key);
                }
                if (e.getValue() != null && e.getValue().isReference()) {
                    into.add(e.getValue().reference());
                }
            }
        }
    }

    private static List<ModelElementId> differing(OverlayProject overlay, Project live, Set<ModelElementId> checked,
                                                  Set<ModelElementId> skip) {
        List<ModelElementId> out = new ArrayList<>();
        for (ModelElementId id : checked) {
            if (skip.contains(id)) {
                continue;
            }
            ModelElement want = overlay.elementForReading(id);
            ModelElement have = live.elementForReading(id);
            if (want == null ? have != null : have == null || !sameContent(want, have)) {
                out.add(id);
            }
        }
        return out;
    }

    /** Equal as elements, and with every keyed map's entries in the same order, which element equality ignores. */
    public static boolean sameContent(ModelElement want, ModelElement have) {
        ModelElement a = want.deepCopy();
        ModelElement b = have.deepCopy();
        if (!a.equals(b)) {
            return false;
        }
        for (Map.Entry<String, Map<Object, MapValue>> map : a.allMaps().entrySet()) {
            Map<Object, MapValue> other = b.allMaps().getOrDefault(map.getKey(), Map.of());
            if (!new ArrayList<>(map.getValue().keySet()).equals(new ArrayList<>(other.keySet()))) {
                return false;
            }
        }
        return true;
    }

    /** The three passes, each over every element before the next begins. */
    private static void sync(OverlayProject overlay, Project live, List<ModelElementId> ids) {
        for (ModelElementId id : ids) {
            ModelElement want = overlay.elementForReading(id);
            ModelElement have = live.element(id);
            if (want == null || have == null) {
                continue;
            }
            ModelElement now = have.deepCopy(); // what to compare against: the neutral content, never the live view's
            attributes(want, have, now);
            for (String f : keys(want.allReferences(), now.allReferences())) {
                insertMissing(have.references(f), want.allReferences().getOrDefault(f, List.of()));
            }
            for (String f : keys(want.allFeatureMaps(), now.allFeatureMaps())) {
                insertMissing(have.featureMap(f), want.allFeatureMaps().getOrDefault(f, List.of()));
            }
            for (String f : keys(want.allMaps(), now.allMaps())) {
                putMissing(have.mapValues(f), want.allMaps().getOrDefault(f, Map.of()));
            }
        }
        for (ModelElementId id : ids) {
            ModelElement want = overlay.elementForReading(id);
            ModelElement have = live.element(id);
            if (want == null || have == null) {
                continue;
            }
            ModelElement now = have.deepCopy(); // what to compare against: the neutral content, never the live view's
            for (String f : keys(want.allReferences(), now.allReferences())) {
                removeSurplus(have.references(f), want.allReferences().getOrDefault(f, List.of()));
            }
            for (String f : keys(want.allFeatureMaps(), now.allFeatureMaps())) {
                removeSurplus(have.featureMap(f), want.allFeatureMaps().getOrDefault(f, List.of()));
            }
            for (String f : keys(want.allMaps(), now.allMaps())) {
                removeKeys(have.mapValues(f), want.allMaps().getOrDefault(f, Map.of()));
            }
        }
        for (ModelElementId id : ids) {
            ModelElement want = overlay.elementForReading(id);
            ModelElement have = live.element(id);
            if (want == null || have == null) {
                continue;
            }
            ModelElement now = have.deepCopy(); // what to compare against: the neutral content, never the live view's
            for (String f : keys(want.allReferences(), now.allReferences())) {
                reorder(have.references(f), want.allReferences().getOrDefault(f, List.of()));
            }
            for (String f : keys(want.allFeatureMaps(), now.allFeatureMaps())) {
                reorder(have.featureMap(f), want.allFeatureMaps().getOrDefault(f, List.of()));
            }
            for (String f : keys(want.allMaps(), now.allMaps())) {
                reorderKeys(have.mapValues(f), want.allMaps().getOrDefault(f, Map.of()));
            }
        }
    }

    /**
     * Brings {@code have}'s attributes to {@code want}'s, comparing against {@code now}, its neutral content. Never
     * against the live view's own maps: a live element's {@code attributes()} includes derived features the neutral
     * model does not carry, and "missing from the target" then reads as "set it to null". The Extended Library's
     * {@code Writer.name} is one, and its setter splits a name into first and last, so writing null to it erased both
     * (`ExtendedLibraryGoldenPathsTourTest`, the first ordinary run on the overlay).
     */
    private static void attributes(ModelElement want, ModelElement have, ModelElement now) {
        Map<String, Object> wanted = want.attributes();
        Map<String, Object> had = now.attributes();
        for (String f : keys(wanted, had)) {
            Object value = wanted.get(f);
            if (!same(value, had.get(f))) {
                have.setAttribute(f, value);
            }
        }
        Map<String, List<Object>> wantedMany = want.allMultiAttributes();
        Map<String, List<Object>> hadMany = now.allMultiAttributes();
        for (String f : keys(wantedMany, hadMany)) {
            List<Object> target = wantedMany.getOrDefault(f, List.of());
            if (!target.equals(hadMany.getOrDefault(f, List.of()))) {
                List<Object> values = have.attributeValues(f);
                values.clear();
                values.addAll(target);
            }
        }
    }

    /**
     * The features to bring into line: every one the live element's neutral content holds, and every one the target
     * holds a value for. A target feature whose list or map is <b>empty</b> and which the neutral content does not hold
     * is skipped. Such an entry is only a lookup the merge made — the neutral model creates a list when asked for one —
     * and on a live model the same name can be a <em>derived</em> feature: the Extended Library's {@code Library.books}
     * is a view of {@code stock}, so emptying it removed every book from the library
     * (`ExtendedLibraryGoldenPathsTourTest`, the first ordinary run on the overlay).
     */
    private static Set<String> keys(Map<String, ?> want, Map<String, ?> now) {
        Set<String> out = new LinkedHashSet<>();
        for (Map.Entry<String, ?> e : want.entrySet()) {
            if (!isEmptyValue(e.getValue()) || now.containsKey(e.getKey())) {
                out.add(e.getKey());
            }
        }
        out.addAll(now.keySet());
        return out;
    }

    private static boolean isEmptyValue(Object value) {
        return value instanceof java.util.Collection<?> c ? c.isEmpty()
                : value instanceof Map<?, ?> m && m.isEmpty();
    }

    private static <T> Map<T, Integer> counts(List<T> values) {
        Map<T, Integer> out = new HashMap<>();
        for (T v : values) {
            out.merge(v, 1, Integer::sum);
        }
        return out;
    }

    private static <T> void insertMissing(List<T> have, List<T> want) {
        Map<T, Integer> had = counts(have);
        for (int i = 0; i < want.size(); i++) {
            T v = want.get(i);
            int n = had.getOrDefault(v, 0);
            if (n > 0) {
                had.put(v, n - 1);
            } else {
                have.add(Math.min(i, have.size()), v);
            }
        }
    }

    private static <T> void removeSurplus(List<T> have, List<T> want) {
        Map<T, Integer> wanted = counts(want);
        Map<T, Integer> had = counts(have);
        for (int i = have.size() - 1; i >= 0; i--) {
            T v = have.get(i);
            int surplus = had.getOrDefault(v, 0) - wanted.getOrDefault(v, 0);
            if (surplus > 0) {
                have.remove(i);
                had.put(v, had.get(v) - 1);
            }
        }
    }

    /** Moves values into the wanted order; a list that can move one value in one change is asked to. */
    private static <T> void reorder(List<T> have, List<T> want) {
        if (have.size() != want.size()) {
            return; // not the same values yet; the next round brings them
        }
        for (int i = 0; i < want.size(); i++) {
            if (same(have.get(i), want.get(i))) {
                continue;
            }
            int from = -1;
            for (int j = i + 1; j < have.size(); j++) {
                if (same(have.get(j), want.get(i))) {
                    from = j;
                    break;
                }
            }
            if (from < 0) {
                return;
            }
            if (have instanceof ReorderableList movable) {
                movable.reorder(i, from);
            } else {
                T v = have.remove(from);
                have.add(i, v);
            }
        }
    }

    /**
     * {@code java.util.Objects.equals}, except that it never asks a value whether it equals null. The browser engine is this code
     * transpiled by J2CL, where a boxed {@code long} is a Closure {@code goog.math.Long} whose {@code equals(null)}
     * throws instead of returning false; an element created with a long value, compared with the nothing it had
     * before, is the case that reached it ({@code create-with-long-attributes} in the merge-parity corpus).
     */
    static boolean same(Object a, Object b) {
        return a == b || (a != null && b != null && a.equals(b));
    }

    private static void putMissing(Map<Object, MapValue> have, Map<Object, MapValue> want) {
        for (Map.Entry<Object, MapValue> e : new LinkedHashMap<>(want).entrySet()) {
            if (!same(have.get(e.getKey()), e.getValue()) || !have.containsKey(e.getKey())) {
                have.put(e.getKey(), e.getValue());
            }
        }
    }

    /**
     * Puts a map's entries in the wanted order. A keyed map is ordered — an EMF {@code EMap} is a list, and the neutral
     * map keeps insertion order — and a replica's digest reads that order, while {@code Map.equals} does not. A map
     * view has no move, so each entry, in the wanted order, is taken out and put back at the end; only when the order
     * differs, since an entry is not an element and has no identity an editor holds.
     */
    private static void reorderKeys(Map<Object, MapValue> have, Map<Object, MapValue> want) {
        List<Object> order = new ArrayList<>(want.keySet());
        if (new ArrayList<>(have.keySet()).equals(order)) {
            return;
        }
        for (Object key : order) {
            MapValue value = have.remove(key);
            have.put(key, value);
        }
    }

    private static void removeKeys(Map<Object, MapValue> have, Map<Object, MapValue> want) {
        for (Object key : new ArrayList<>(have.keySet())) {
            if (!want.containsKey(key)) {
                have.remove(key);
            }
        }
    }
}
