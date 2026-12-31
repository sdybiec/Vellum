package com.humanfactor.emf.repository.model;

/**
 * The two forms of {@link ModelElement#type()}. A project's own metamodel, the one it records, names its classes
 * plainly: {@code Book}. A class of any further metamodel is qualified by that metamodel's id:
 * {@code http://example.org/film#Book}. So a project with one metamodel is as it always was, and a second
 * {@code Book} never changes what the stored ones are.
 *
 * <p>A type name is otherwise opaque to the neutral model, and another binding may use {@code #} in names of its own.
 * Ask {@link #metamodelOf} only where further metamodels are known, and compare the answer with them.
 */
public final class TypeNames {

    private static final char SEPARATOR = '#';

    private TypeNames() {
    }

    /** The name of {@code className} of the further metamodel {@code metamodelId}. */
    public static String qualified(String metamodelId, String className) {
        return metamodelId + SEPARATOR + className;
    }

    /** The metamodel a qualified name is of, or {@code null} for a plain name and for none. */
    public static String metamodelOf(String type) {
        int at = type == null ? -1 : type.lastIndexOf(SEPARATOR); // an id may hold one, a class name may not
        return at <= 0 ? null : type.substring(0, at);
    }

    /** The class's own name, for a reader; {@code null} for none. */
    public static String simple(String type) {
        return metamodelOf(type) == null ? type : type.substring(type.lastIndexOf(SEPARATOR) + 1);
    }
}
