package com.humanfactor.emf.repository.model;

import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Which metamodels a project's own content says it uses, beside the one the project records: those its {@code Model}
 * nodes name, and those its qualified type names are of ({@link TypeNames}).
 *
 * <p>These are candidates. A node may name the recorded metamodel, or one the project has moved on from, and another
 * binding's type names may hold a {@code #} that means something else. Look a name up before relying on it, except for
 * those of {@link #further}, which takes the two together.
 */
public final class MetamodelsInUse {

    /** The type of a model's node in the project's structure. */
    public static final String MODEL_NODE = "Model";
    /** The attribute of a model's node that names its Ecore metamodel. */
    public static final String NAMED_BY = "metamodelNsUri";
    private static final String MODEL_ROOT = "root";

    private MetamodelsInUse() {
    }

    /** The metamodel {@code element} names as a model's node, or {@code null} when it is none or names none. */
    public static String namedBy(ModelElement element) {
        return MODEL_NODE.equals(element.type()) && element.getAttribute(NAMED_BY) instanceof String named ? named : null;
    }

    /** Every metamodel {@code project} mentions, in the names' own order. */
    public static Set<String> mentionedIn(Project project) {
        Set<String> mentioned = new TreeSet<>();
        for (ModelElementId id : project.elementIds()) {
            mention(project.elementForReading(id), mentioned);
        }
        return mentioned;
    }

    /** Every metamodel {@code operations} mention in what they create, or in renaming a model's metamodel. */
    public static Set<String> mentionedIn(List<AbstractOperation> operations) {
        Set<String> mentioned = new TreeSet<>();
        addMentioned(operations, mentioned);
        return mentioned;
    }

    private static void addMentioned(List<AbstractOperation> operations, Set<String> mentioned) {
        for (AbstractOperation op : operations) {
            if (op instanceof CompositeOperation composite) {
                addMentioned(composite.subOperations(), mentioned);
            } else if (op instanceof CreateDeleteOperation cd && !cd.isDelete()) {
                for (ModelElement element : cd.elements()) {
                    mention(element, mentioned);
                }
            } else if (op instanceof AttributeOperation set && NAMED_BY.equals(set.featureName())
                    && set.newValue() instanceof String named) {
                mentioned.add(named);
            }
        }
    }

    private static void mention(ModelElement element, Set<String> mentioned) {
        String named = namedBy(element);
        if (named != null) {
            mentioned.add(named);
        }
        String qualifiedBy = TypeNames.metamodelOf(element.type());
        if (qualifiedBy != null) {
            mentioned.add(qualifiedBy);
        }
    }

    /**
     * The metamodels {@code project} has elements of beside the one it records: a qualified type's, when a model's node
     * names that metamodel, or when the type is of the root of a model whose node names one. Empty for a project of one
     * metamodel, and for one whose types merely contain a {@code #}.
     */
    public static Set<String> further(Project project) {
        Set<String> named = new TreeSet<>();
        Set<String> further = new TreeSet<>();
        for (ModelElementId id : project.elementIds()) {
            ModelElement element = project.elementForReading(id);
            if (namedBy(element) == null) {
                continue;
            }
            named.add(namedBy(element));
            for (ModelElementId root : element.allReferences().getOrDefault(MODEL_ROOT, List.of())) {
                ModelElement of = project.elementForReading(root);
                String qualifiedBy = of == null ? null : TypeNames.metamodelOf(of.type());
                if (qualifiedBy != null) {
                    further.add(qualifiedBy);
                }
            }
        }
        if (!named.isEmpty()) {
            for (ModelElementId id : project.elementIds()) {
                String qualifiedBy = TypeNames.metamodelOf(project.elementForReading(id).type());
                if (qualifiedBy != null && named.contains(qualifiedBy)) {
                    further.add(qualifiedBy);
                }
            }
        }
        return further;
    }
}
