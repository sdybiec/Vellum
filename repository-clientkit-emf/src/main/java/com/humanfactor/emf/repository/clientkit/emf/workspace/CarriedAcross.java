package com.humanfactor.emf.repository.clientkit.emf.workspace;

import com.humanfactor.emf.repository.model.ModelElementId;

import java.util.Objects;
import java.util.Set;

/**
 * What {@link EmfWorkspace#carryAcrossUpgrade} opened.
 *
 * @param project       the project at the version the upgrade made, with the user's edits pending in the new model.
 *                      {@code update} brings in what was committed since, with the usual conflicts
 * @param withoutEffect the elements the user had edited in the old model where the edit makes no difference in the new
 *                      one, most likely because the new model dropped what was edited: worth telling the user. An element
 *                      with one edit that was carried and one that was not is not among them, because the two models'
 *                      features cannot be matched up
 */
public record CarriedAcross(EmfWorkspaceProject project, Set<ModelElementId> withoutEffect) {

    public CarriedAcross {
        Objects.requireNonNull(project, "project");
        withoutEffect = Set.copyOf(withoutEffect);
    }
}
