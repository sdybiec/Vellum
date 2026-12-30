package com.humanfactor.emf.repository.model;

import com.humanfactor.emf.repository.model.settings.Settings;

/**
 * The element ids Vellum fixes itself, so that every client finds the element without a search. Unlike a random id,
 * two actors can each create an element under one of these, and a merge has to know that they mean the same element.
 */
public final class ReservedIds {

    /**
     * What the id of every element of the project's structure starts with: the root is {@code structure:root}. A folder
     * or a model node has a random id after it, which no two actors share; nodes made before 1.11 lack the prefix.
     */
    public static final String STRUCTURE_PREFIX = "structure:";

    private ReservedIds() {
    }

    /** Whether {@code id} is one of Vellum's own elements: a structure element's, or the settings root's. */
    public static boolean isReserved(ModelElementId id) {
        return id != null && (id.value().startsWith(STRUCTURE_PREFIX) || id.equals(Settings.SETTINGS_ROOT));
    }
}
