package com.humanfactor.emf.repository.model;

import java.util.List;
import java.util.Set;

/**
 * Which lists tell their elements apart by a key: Ecore's {@code EReference.getEKeys()}, as data.
 *
 * <p>A live EMF model answers from its own metamodel ({@link Project#keyFacts}); a plain one is told, by the project's
 * conformance schema. The merge reads it, because two users' edits can each be legal and together leave two elements of
 * one list with the same key (design note {@code docs/design/ekeys-support.md}, step 2).
 */
public interface KeyFacts {

    /** No keys known, which is not the same as none declared: what a plain project says of itself. */
    KeyFacts NONE = new KeyFacts() {
        @Override
        public List<String> eKeysOf(String type, String feature) {
            return List.of();
        }

        @Override
        public Set<String> keyAttributes() {
            return Set.of();
        }
    };

    /** The attributes, in order, that tell apart the elements of {@code feature} on class {@code type}; empty if none. */
    List<String> eKeysOf(String type, String feature);

    /** Every attribute some list is keyed by, by name. Empty exactly when no list has keys, so it is asked first. */
    Set<String> keyAttributes();
}
