package com.humanfactor.emf.repository.model;

import com.humanfactor.emf.repository.model.settings.Settings;

/**
 * The element ids Vellum fixes itself, so that every client finds the element without a search. Unlike a random id,
 * two actors can each create an element under one of these, and a merge has to know that they mean the same element.
 */
public final class ReservedIds {

    /** What the id of every fixed element of the project's structure starts with: the root is {@code structure:root}. */
    public static final String STRUCTURE_PREFIX = "structure:";

    private ReservedIds() {
    }

    /** Whether {@code id} is one Vellum fixes: a structure element's, or the settings root's. */
    public static boolean isReserved(ModelElementId id) {
        return id != null && (id.value().startsWith(STRUCTURE_PREFIX) || id.equals(Settings.SETTINGS_ROOT));
    }
}
