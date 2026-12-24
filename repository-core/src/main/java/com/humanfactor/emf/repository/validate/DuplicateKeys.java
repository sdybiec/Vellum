package com.humanfactor.emf.repository.validate;

import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Two elements of one owner's list with equal {@code eKeys}: the rule EMF's {@code EObjectValidator} calls
 * {@code validate_EveryKeyUnique} (design note {@code docs/design/ekeys-support.md}).
 *
 * <h2>What is compared</h2>
 * Every key attribute, in order, as the project stores it; an attribute that is not set is one value, equal to itself,
 * so two elements with no key at all are duplicates, as they are in EMF. An attribute whose default EMF would supply is
 * the one place this under-reports: unset and explicitly set to the default are equal there and differ here, because the
 * schema says that a default exists and not what it is.
 *
 * <h2>Why a refusal asks a second question</h2>
 * Other rules refuse a commit for whatever is wrong with the state it leaves. This one arrives at a project by a server
 * upgrade, when the project may already hold duplicates, and refusing on their account would stop work that has nothing
 * to do with them. So where violations are refused, only a duplicate the commit <b>introduces</b> is
 * ({@link #refusing}, decided 2026-12-24). The rest are recorded.
 *
 * <p>"Introduced" is about pairs: two elements have equal keys in one owner's list now, and before the change they were
 * not both in that list with equal keys. A count would not do: a change that mends one duplicate and makes another
 * leaves the count alone.
 */
public final class DuplicateKeys {

    /** The violation code, so a client can tell this finding from the others. */
    public static final String CODE = "duplicate-key";

    private static final int NAMED = 5;
    private static final int LONGEST = 40;

    private DuplicateKeys() {
    }

    /** Reports each key that more than one element of {@code owner}'s list {@code feature} carries. */
    static void check(Project project, ModelElement owner, String feature, List<String> eKeys, List<Violation> out) {
        for (Map.Entry<List<Object>, List<ModelElementId>> held : byKey(project, owner, feature, eKeys).entrySet()) {
            if (held.getValue().size() > 1) {
                out.add(violation(owner, feature, eKeys, held.getKey(), held.getValue()));
            }
        }
    }

    /**
     * What of {@code found} a server that refuses violations refuses a change for: everything, except duplicate keys
     * that were there before it.
     *
     * <p>Answers {@code found} itself, and never asks for {@code base}, unless it holds a duplicate key and
     * {@code validator} can say which attributes are keys.
     *
     * @param found      the violations {@code validator} reported for {@code resulting}
     * @param resulting  the state the change produces
     * @param operations the change
     * @param base       the state before it; asked for only when a duplicate involves an element the change names
     */
    public static List<Violation> refusing(List<Violation> found, ModelValidator validator, Project resulting,
                                           List<AbstractOperation> operations, Supplier<Project> base) {
        boolean any = false;
        for (Violation violation : found) {
            any |= CODE.equals(violation.code());
        }
        if (!any || !(validator instanceof ConformanceSchemaSource source) || source.conformanceSchema() == null) {
            return found;
        }
        Set<ModelElementId> named = new HashSet<>();
        collectNamed(operations, named);
        Project before = null;
        List<Violation> refused = new ArrayList<>();
        Set<String> judged = new HashSet<>();
        for (Violation violation : found) {
            if (!CODE.equals(violation.code())) {
                refused.add(violation);
                continue;
            }
            if (!judged.add(violation.elementId() + "\n" + violation.feature())) {
                continue; // one list, several duplicated keys: all of them were judged at the first
            }
            ModelElement owner = resulting.elementForReading(ModelElementId.fromString(violation.elementId()));
            String feature = violation.feature();
            List<String> eKeys = owner == null ? List.of() : source.conformanceSchema().eKeysOf(owner.type(), feature);
            if (eKeys.isEmpty()) {
                refused.add(violation); // not a list this schema keys, so nothing here can say it is an old one
                continue;
            }
            for (Map.Entry<List<Object>, List<ModelElementId>> held
                    : byKey(resulting, owner, feature, eKeys).entrySet()) {
                List<ModelElementId> elements = held.getValue();
                if (elements.size() < 2 || !named.contains(owner.id()) && !namesAny(named, elements)) {
                    continue; // unique, or a duplicate this change names no part of
                }
                if (before == null) {
                    before = base.get();
                }
                if (!allSharedAKey(before, owner.id(), feature, eKeys, elements)) {
                    refused.add(violation(owner, feature, eKeys, held.getKey(), elements));
                }
            }
        }
        return refused;
    }

    /** Whether every one of {@code elements} was in the owner's list at {@code before}, all with one and the same key. */
    private static boolean allSharedAKey(Project before, ModelElementId ownerId, String feature, List<String> eKeys,
                                         List<ModelElementId> elements) {
        ModelElement owner = before.contains(ownerId) ? before.elementForReading(ownerId) : null;
        if (owner == null) {
            return false;
        }
        for (List<ModelElementId> together : byKey(before, owner, feature, eKeys).values()) {
            if (together.contains(elements.get(0))) {
                return new HashSet<>(together).containsAll(elements);
            }
        }
        return false;
    }

    /**
     * The elements of {@code owner}'s list {@code feature} by the values of {@code eKeys}, each once, both in list order.
     * A target that is absent has no key and is left out. The merge asks this too, so the two cannot disagree about when
     * keys are equal.
     */
    public static Map<List<Object>, List<ModelElementId>> byKey(Project project, ModelElement owner, String feature,
                                                                List<String> eKeys) {
        Map<List<Object>, List<ModelElementId>> byKey = new LinkedHashMap<>();
        Set<ModelElementId> seen = new HashSet<>();
        for (ModelElementId target : owner.allReferences().getOrDefault(feature, List.of())) {
            ModelElement element = seen.add(target) && project.contains(target)
                    ? project.elementForReading(target) : null;
            if (element != null) {
                byKey.computeIfAbsent(keyOf(element, eKeys), k -> new ArrayList<>(2)).add(target);
            }
        }
        return byKey;
    }

    private static List<Object> keyOf(ModelElement element, List<String> attributes) {
        List<Object> key = new ArrayList<>(attributes.size());
        for (String attribute : attributes) {
            List<Object> many = element.allMultiAttributes().get(attribute);
            key.add(many == null || many.isEmpty() ? element.getAttribute(attribute) : new ArrayList<>(many));
        }
        return key;
    }

    private static boolean namesAny(Set<ModelElementId> named, List<ModelElementId> elements) {
        for (ModelElementId element : elements) {
            if (named.contains(element)) {
                return true;
            }
        }
        return false;
    }

    private static void collectNamed(List<AbstractOperation> operations, Set<ModelElementId> into) {
        for (AbstractOperation op : operations) {
            if (op instanceof CompositeOperation composite) {
                collectNamed(composite.subOperations(), into);
            } else if (op instanceof CreateDeleteOperation cd) {
                for (ModelElement element : cd.elements()) {
                    into.add(element.id());
                }
            } else {
                into.addAll(op.involvedModelElements());
            }
        }
    }

    private static Violation violation(ModelElement owner, String feature, List<String> eKeys, List<Object> key,
                                       List<ModelElementId> elements) {
        StringBuilder message = new StringBuilder("holds ");
        for (int i = 0; i < Math.min(elements.size(), NAMED); i++) {
            message.append(i == 0 ? "" : ", ").append('\'').append(elements.get(i).value()).append('\'');
        }
        if (elements.size() > NAMED) {
            message.append(" and ").append(elements.size() - NAMED).append(" more");
        }
        message.append(" with the same key (");
        for (int i = 0; i < key.size(); i++) {
            message.append(i == 0 ? "" : ", ").append(eKeys.get(i)).append(described(key.get(i)));
        }
        return Violation.feature(CODE, owner.id().value(), feature, message.append(')').toString());
    }

    /**
     * A key's value in a message, for the kinds that print the same on the server and in a browser. Any other kind is
     * left to its attribute's name: a floating-point number prints differently in the two, and messages are compared
     * between them.
     */
    private static String described(Object value) {
        if (value == null) {
            return " not set";
        }
        if (value instanceof String text) {
            return " '" + (text.length() > LONGEST ? text.substring(0, LONGEST) + "…" : text) + "'";
        }
        if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte
                || value instanceof Boolean) {
            return " " + value;
        }
        return "";
    }
}
