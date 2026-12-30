package com.humanfactor.emf.repository.clientkit.emf.workspace;

import com.humanfactor.emf.repository.model.ModelElementId;

import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.xmi.XMIResource;

/**
 * One model of a project opened with {@link EmfWorkspace#withSeveralModels}: a {@code Model} node of the project's
 * folders, and the live resource its content is in. A snapshot: ask {@link EmfWorkspaceProject#models} again after the
 * folders change. The resource stays the same for as long as the project's folders list the model.
 *
 * @param node     the id of the model's node in the folders
 * @param path     its folders and name, separated by {@code /}
 * @param name     its name
 * @param rootId   the id of the element that contains the rest of the model
 * @param root     that element, or {@code null} when it was deleted and the node was not
 * @param resource the live resource with the model's elements, and no other model's
 */
public record EmfWorkspaceModel(ModelElementId node, String path, String name, ModelElementId rootId, EObject root,
                                XMIResource resource) {
}
