package com.humanfactor.emf.repository.clientkit.emf.workspace;

import com.humanfactor.emf.repository.client.ChangeRecorder;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.client.workspace.directory.DirectoryFacade;
import com.humanfactor.emf.repository.client.workspace.directory.Structure;
import com.humanfactor.emf.repository.clientkit.emf.EmfProjectWithFiles;
import com.humanfactor.emf.repository.operation.FeatureTouch;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AbstractOperation;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.xmi.XMIResource;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * Keeps one live resource for each model a project's folders list, as the folders change under local edits and syncs.
 * Resources go by the model's root, so renaming or moving a model leaves its resource, editors and undo alone.
 */
final class LiveModels {

    private record Live(XMIResource resource, ChangeRecorder recorder) {
    }

    private final EmfProjectWithFiles project;
    private final XMIResource first;
    private final InMemoryProject tree;
    private final Function<XMIResource, ChangeRecorder> recording;
    private final SeveralRecorders recorders = new SeveralRecorders();
    private final ChangeRecorder firstRecorder;
    private final Map<ModelElementId, Live> live = new LinkedHashMap<>();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private RecorderManagedController managed;
    private boolean arranging;
    private long arrangedAt; // the tree's structural version when the resources last matched it

    LiveModels(EmfProjectWithFiles project, XMIResource first, Function<XMIResource, ChangeRecorder> recording) {
        this.project = project;
        this.first = first;
        this.tree = project.files();
        this.recording = recording;
        arrange(); // before any recorder, so that opening records nothing
        this.firstRecorder = recording.apply(first);
        recorders.add(firstRecorder);
    }

    ChangeRecorder recorder() {
        return recorders;
    }

    void follow(ProjectSpace space, RecorderManagedController managed) {
        this.managed = managed;
        managed.onWindowClosing(() -> space.runOnModelThread(this::arrange));
        space.addChangeListener(() -> {
            // A sync's own changes are arranged once, when its window closes.
            if (!managed.isInWindow() && !arranging && touchesTheTree(space.lastPending())) {
                arrange();
            }
        });
    }

    private boolean touchesTheTree(AbstractOperation recorded) {
        if (tree.structuralVersion() != arrangedAt) {
            return true;
        }
        if (recorded != null) {
            for (FeatureTouch touch : recorded.involvedFeatures()) {
                if (tree.contains(touch.element())) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Makes the resources match the folders. Moves elements between resources and changes nothing in the project. */
    void arrange() {
        if (arranging) {
            return;
        }
        arranging = true;
        arrangedAt = tree.structuralVersion();
        boolean changed = false;
        try {
            Map<ModelElementId, XMIResource> homes = new LinkedHashMap<>();
            List<ModelElementId> added = new ArrayList<>();
            for (ModelElementId root : listedRoots().keySet()) {
                Live known = live.get(root);
                if (known == null) {
                    XMIResource resource = (XMIResource) first.getResourceSet().createResource(uriFor(root));
                    project.addModel(resource);
                    known = new Live(resource, null);
                    live.put(root, known);
                    added.add(root);
                }
                homes.put(root, known.resource());
            }
            List<EObject> moving = project.arrange(homes);
            List<ChangeRecorder> affected = recordersOver(moving, homes);
            affected.forEach(ChangeRecorder::suspend);
            try {
                moving.forEach(project::bringHome);
            } finally {
                affected.forEach(ChangeRecorder::resume);
            }
            for (ModelElementId root : added) {
                XMIResource resource = live.get(root).resource();
                ChangeRecorder recorder = recording.apply(resource); // after its content is in, as at a checkout
                live.put(root, new Live(resource, recorder));
                recorders.add(recorder);
            }
            List<ModelElementId> gone = new ArrayList<>(live.keySet());
            gone.removeAll(homes.keySet());
            for (ModelElementId root : gone) {
                Live old = live.remove(root);
                recorders.remove(old.recorder());
                project.removeModel(old.resource());
                first.getResourceSet().getResources().remove(old.resource());
            }
            changed = !added.isEmpty() || !gone.isEmpty();
        } finally {
            arranging = false;
        }
        if (changed) {
            listeners.forEach(Runnable::run);
        }
    }

    /** The recorders over every resource an element leaves or enters; the others keep their undo history. */
    private List<ChangeRecorder> recordersOver(List<EObject> moving, Map<ModelElementId, XMIResource> homes) {
        List<ChangeRecorder> over = new ArrayList<>();
        if (moving.isEmpty() || firstRecorder == null) {
            return over;
        }
        java.util.Set<Resource> touched = new java.util.HashSet<>();
        for (EObject root : moving) {
            touched.add(root.eResource());
            touched.add(homes.getOrDefault(project.idOf(root), first));
        }
        if (touched.contains(first)) {
            over.add(firstRecorder);
        }
        for (Live each : live.values()) {
            if (each.recorder() != null && touched.contains(each.resource())) {
                over.add(each.recorder());
            }
        }
        return over;
    }

    /** Each model's root and the node that lists it: the lowest id of several, which every client picks alike. */
    private Map<ModelElementId, ModelElementId> listedRoots() {
        List<ModelElementId> nodes = new ArrayList<>();
        for (ModelElementId id : tree.elementIds()) {
            if ("Model".equals(tree.elementForReading(id).type())) {
                nodes.add(id);
            }
        }
        nodes.sort(Comparator.comparing(ModelElementId::value));
        Map<ModelElementId, ModelElementId> roots = new LinkedHashMap<>();
        for (ModelElementId node : nodes) {
            List<ModelElementId> root = tree.elementForReading(node).allReferences().get(Structure.ROOT);
            if (root != null && !root.isEmpty()) {
                roots.putIfAbsent(root.get(0), node);
            }
        }
        return roots;
    }

    List<EmfWorkspaceModel> list(DirectoryFacade directory) {
        List<EmfWorkspaceModel> models = new ArrayList<>();
        listedRoots().forEach((root, node) -> {
            ModelElement element = tree.elementForReading(node);
            Object name = element.getAttribute(Structure.NAME);
            Live held = live.get(root);
            if (held != null) {
                models.add(new EmfWorkspaceModel(node, directory.pathOf(node), name == null ? "" : name.toString(),
                        root, project.eObject(root), held.resource()));
            }
        });
        models.sort(Comparator.comparing(EmfWorkspaceModel::path));
        return models;
    }

    void onChanged(Runnable listener) {
        listeners.add(listener);
    }

    private URI uriFor(ModelElementId root) {
        return first.getURI().trimFileExtension().appendSegment(URI.encodeSegment(root.value(), false) + ".xmi");
    }
}
