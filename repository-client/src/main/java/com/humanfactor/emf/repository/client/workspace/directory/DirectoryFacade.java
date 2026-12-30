package com.humanfactor.emf.repository.client.workspace.directory;

import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.integrity.IntegrityViolation;
import com.humanfactor.emf.repository.integrity.SiblingUniquenessConstraint;
import com.humanfactor.emf.repository.model.FileNodes;
import com.humanfactor.emf.repository.model.InMemoryModelElement;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.model.ReservedIds;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.SingleReferenceOperation;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Client-side surface over the reserved structure metamodel (spec §6): browse / resolve / create /
 * rename / move / delete / search. Structure nodes are ordinary {@link ModelElement}s — a
 * {@code Folder}/{@code Model} with a {@code name} attribute and a single-valued {@code container}
 * reference — so every edit is an ordinary versioned operation, offline-recordable and mergeable.
 * EMF-free: no {@code org.eclipse.emf} dependency.
 */
public final class DirectoryFacade {

    private static final String FOLDER = "Folder";
    private static final String MODEL = "Model";
    private static final String PROJECT_STRUCTURE = "ProjectStructure";

    private final ProjectSpace projectSpace;

    // The reserved-structure node ids, cached so browse operations don't rescan the whole project on every call —
    // the project also holds the domain graph (tens of thousands of elements). The cache is keyed on the project's
    // structuralVersion (which changes exactly when an element is added or removed), so it stays valid across pure
    // attribute/reference edits (rename, move) — whose live values every read re-fetches anyway — and is rebuilt on
    // the next browse after any add/remove, no matter the path: a local structure edit, a replayed server update, or
    // a merge. Rebuilt lazily.
    private List<ModelElementId> structureNodesCache;
    private long structureNodesVersion;

    public DirectoryFacade(ProjectSpace projectSpace) { this.projectSpace = projectSpace; }

    // ---------------- addressing (spec §6.2) ----------------

    public ModelElementId resolve(String path) {
        ModelElementId node = rootId();
        for (String segment : segments(path)) {
            node = childNamed(node, segment).orElseThrow(
                    () -> new IllegalArgumentException("no such path: " + path));
        }
        return node;
    }

    public String pathOf(ModelElementId id) {
        Deque<String> parts = new ArrayDeque<>();
        for (ModelElementId cur = id; cur != null && !cur.equals(Structure.STRUCTURE_ROOT); cur = containerOf(cur)) {
            parts.addFirst(nameOf(cur));
        }
        return String.join("/", parts);
    }

    // ---------------- create (spec §6.3) ----------------

    public ModelElementId createFolder(String parentPath, String name) {
        ModelElementId parent = resolve(parentPath);
        requireFree(parent, name, parentPath);
        ModelElementId id = newNodeId();       // final id, offline (offline-client spec §6.5)
        InMemoryModelElement folder = new InMemoryModelElement(id, FOLDER);
        folder.setAttribute(Structure.NAME, name);
        applyRecord(new CreateDeleteOperation(folder, false));
        applyRecord(new SingleReferenceOperation(id, Structure.CONTAINER, null, parent));
        return id;
    }

    public ModelElementId createModel(String folderPath, String name, ModelElementId domainRoot) {
        return createModel(folderPath, name, domainRoot, null);
    }

    /** {@link #createModel(String, String, ModelElementId)}, recording the metamodel the model uses, by its nsURI. */
    public ModelElementId createModel(String folderPath, String name, ModelElementId domainRoot,
                                      String metamodelNsUri) {
        return createModel(newNodeId(), folderPath, name, domainRoot, metamodelNsUri);
    }

    /**
     * Lists a model the project already holds, whose root nothing in the structure names, under {@code name} in the
     * top folder. For a project that began as one model without folders.
     *
     * <p>The node's id follows from {@code domainRoot}, so two users who each do this before syncing list the model
     * once. Had they given it different names, the merge asks about the name.
     *
     * @throws IllegalStateException if the model is listed already
     */
    public ModelElementId listExistingModel(String name, ModelElementId domainRoot, String metamodelNsUri) {
        for (ModelElementId node : structureNodes()) {
            if (kindOf(node) == NodeKind.MODEL && el(node).references(Structure.ROOT).contains(domainRoot)) {
                throw new IllegalStateException("the model is listed already: " + pathOf(node));
            }
        }
        return createModel(ModelElementId.fromString(ReservedIds.STRUCTURE_PREFIX + "model:" + domainRoot.value()),
                "", name, domainRoot, metamodelNsUri);
    }

    private ModelElementId createModel(ModelElementId id, String folderPath, String name, ModelElementId domainRoot,
                                       String metamodelNsUri) {
        ModelElementId folder = resolve(folderPath);
        requireFree(folder, name, folderPath);
        InMemoryModelElement model = new InMemoryModelElement(id, MODEL);
        model.setAttribute(Structure.NAME, name);
        if (metamodelNsUri != null) {
            model.setAttribute(Structure.METAMODEL_NS_URI, metamodelNsUri);
            model.setAttribute(Structure.CONTENT_TYPE, "emf:" + metamodelNsUri);
        }
        applyRecord(new CreateDeleteOperation(model, false));
        applyRecord(new SingleReferenceOperation(id, Structure.CONTAINER, null, folder));
        if (domainRoot != null) {
            applyRecord(new SingleReferenceOperation(id, Structure.ROOT, null, domainRoot));
        }
        return id;
    }

    /**
     * Attaches a file under {@code folderPath} (offline-client spec §9.5; drill-down {@code vellum-rcp-file-attachments.md}). The
     * bytes live in the content-addressed blob store; the {@code File} node holds only the reference
     * ({@code blobHash}), so it versions, checks out, and merges like any structure element. Returns the new id.
     */
    public ModelElementId createFile(String folderPath, String name, String blobHash, long size, String contentType) {
        ModelElementId folder = resolve(folderPath);
        requireFree(folder, name, folderPath);
        ModelElementId id = newNodeId();
        InMemoryModelElement file = new InMemoryModelElement(id, FileNodes.TYPE);
        file.setAttribute(Structure.NAME, name);
        file.setAttribute(FileNodes.BLOB_HASH, blobHash);
        file.setAttribute(FileNodes.SIZE, size);
        file.setAttribute(FileNodes.CONTENT_TYPE, contentType);
        applyRecord(new CreateDeleteOperation(file, false));
        applyRecord(new SingleReferenceOperation(id, Structure.CONTAINER, null, folder));
        return id;
    }

    /** Repoints a File node at new bytes (a Replace): a set-attribute change on {@code blobHash}. */
    public void setBlobHash(ModelElementId fileId, String newBlobHash) {
        Object old = el(fileId).getAttribute(FileNodes.BLOB_HASH);
        applyRecord(new AttributeOperation(fileId, FileNodes.BLOB_HASH, old, newBlobHash));
    }

    // ---------------- rename / move (spec §6.3, §6.5) ----------------

    public void rename(ModelElementId id, String newName) { rename(id, newName, OnConflict.FAIL); }

    public void rename(ModelElementId id, String newName, OnConflict onConflict) {
        ModelElementId folder = containerOf(id);
        Optional<ModelElementId> clash = folder == null ? Optional.empty()
                : childNamed(folder, newName).filter(c -> !c.equals(id));
        if (clash.isEmpty()) { renameRaw(id, newName); return; }
        Resolution r = decide(id, clash.get(), onConflict, null);
        if (r == null) {
            throw new DirectoryCollisionException(join(pathOf(folder), newName), clash.get(),
                    AutoRename.autoName(newName, id));
        }
        switch (r.kind()) {
            case SKIP -> { }
            case RENAME -> renameRaw(id, r.newName() != null ? r.newName() : AutoRename.autoName(newName, id));
            case REPLACE -> { requireSameKind(id, clash.get()); renameRaw(clash.get(), AutoRename.autoName(newName, clash.get())); renameRaw(id, newName); }
            case MERGE -> throw new IllegalArgumentException("merge resolves folder moves, not renames");
        }
    }

    public void move(ModelElementId id, String destFolderPath) { move(id, destFolderPath, OnConflict.FAIL, null); }

    public void move(ModelElementId id, String destFolderPath, OnConflict onConflict, DirectoryConflictResolver resolver) {
        ModelElementId dest = resolve(destFolderPath);
        requireNoCycle(id, dest);
        String name = nameOf(id);
        Optional<ModelElementId> clash = childNamed(dest, name).filter(c -> !c.equals(id));
        if (clash.isEmpty()) { doMove(id, dest); return; }
        Resolution r = decide(id, clash.get(), onConflict, resolver);
        if (r == null) {
            throw new DirectoryCollisionException(join(destFolderPath, name), clash.get(),
                    AutoRename.autoName(name, id));
        }
        switch (r.kind()) {
            case SKIP -> { }
            case RENAME -> { renameRaw(id, r.newName() != null ? r.newName() : AutoRename.autoName(name, id)); doMove(id, dest); }
            case REPLACE -> { requireSameKind(id, clash.get()); renameRaw(clash.get(), AutoRename.autoName(name, clash.get())); doMove(id, dest); }
            case MERGE -> { requireBothFolders(id, clash.get()); mergeFolders(id, clash.get(), resolver); }
        }
    }

    // ---------------- equal names after a merge (offline-client spec §6.5) ----------------

    /**
     * The nodes that share a name with another node of the same folder, one list for each name. Two users can each
     * give a name to a different node before syncing; the merge keeps both, because neither changed the other's.
     * Until {@link #settleNames} renames one, {@link #resolve} finds the one with the lower id, on every client.
     */
    public List<List<DirNode>> clashes() {
        List<List<DirNode>> out = new ArrayList<>();
        for (IntegrityViolation clash : new SiblingUniquenessConstraint().check(project())) {
            List<DirNode> nodes = new ArrayList<>();
            for (ModelElementId id : inIdOrder(clash.elements())) nodes.add(dirNode(id));
            out.add(nodes);
        }
        return out;
    }

    /**
     * Renames nodes until no two in a folder share a name, and returns the renamed ones under their new names. One
     * node of each clash keeps the name: one this client has not named, placed or created since its last commit, if
     * there is such a node, so what others already see stays as it is; otherwise the one with the lower id. The
     * others get {@link AutoRename}'s suffix, which follows from their ids, so two users who settle one clash agree.
     */
    public List<DirNode> settleNames() {
        Set<ModelElementId> mine = new HashSet<>();
        collectNamedOrPlaced(projectSpace.pendingOperations(), mine);
        List<DirNode> renamed = new ArrayList<>();
        for (List<DirNode> clash : clashes()) {
            DirNode keeps = clash.stream().filter(n -> !mine.contains(n.id())).findFirst().orElse(clash.get(0));
            for (DirNode node : clash) {
                if (node != keeps) {
                    renameRaw(node.id(), AutoRename.autoName(node.name(), node.id()));
                    renamed.add(dirNode(node.id()));
                }
            }
        }
        return renamed;
    }

    private static void collectNamedOrPlaced(List<AbstractOperation> operations, Set<ModelElementId> into) {
        for (AbstractOperation op : operations) {
            if (op instanceof CompositeOperation composite) {
                collectNamedOrPlaced(composite.subOperations(), into);
            } else if (op instanceof CreateDeleteOperation cd && !cd.isDelete()) {
                cd.elements().forEach(element -> into.add(element.id()));
            } else if (op instanceof AttributeOperation a && Structure.NAME.equals(a.featureName())
                    || op instanceof SingleReferenceOperation r && Structure.CONTAINER.equals(r.featureName())) {
                into.add(op.modelElementId());
            }
        }
    }

    private static List<ModelElementId> inIdOrder(Iterable<ModelElementId> ids) {
        List<ModelElementId> ordered = new ArrayList<>();
        ids.forEach(ordered::add);
        ordered.sort(Comparator.comparing(ModelElementId::value));
        return ordered;
    }

    // ---------------- delete (spec §6.3) ----------------

    public void delete(ModelElementId id, FolderDeletePolicy policy) {
        if (kindOf(id) == NodeKind.FOLDER) {
            List<ModelElementId> children = childrenOf(id);
            if (!children.isEmpty()) {
                if (policy != FolderDeletePolicy.CASCADE) {
                    throw new IllegalStateException("folder not empty: " + pathOf(id));
                }
                for (ModelElementId child : List.copyOf(children)) delete(child, FolderDeletePolicy.CASCADE);
            }
        }
        applyRecord(new CreateDeleteOperation(project().element(id), true));
    }

    // ---------------- browse / search (spec §6.1, §6.4) ----------------

    public DirNode tree(String path) { return dirNode(resolve(path)); }

    public List<DirNode> list(String path) {
        List<DirNode> out = new ArrayList<>();
        for (ModelElementId child : childrenOf(resolve(path))) out.add(dirNode(child));
        return out;
    }

    public List<SearchResult> search(SearchQuery query) {
        ModelElementId scope = query.scopePath() == null || query.scopePath().isBlank()
                ? Structure.STRUCTURE_ROOT : resolve(query.scopePath());
        String text = query.text() == null ? "" : query.text().toLowerCase();
        List<SearchResult> hits = new ArrayList<>();
        for (ModelElementId id : structureNodes()) {
            if (id.equals(Structure.STRUCTURE_ROOT)) continue;
            if (query.kind() != null && kindOf(id) != query.kind()) continue;
            if (!text.isEmpty() && !nameOf(id).toLowerCase().contains(text)) continue;
            if (!isUnder(id, scope)) continue;
            hits.add(new SearchResult(id, pathOf(id), kindOf(id)));
        }
        return hits;
    }

    // ---------------- internals ----------------

    private Project project() { return projectSpace.project(); }

    /** A new id that says it is a tree node's, so that a client keeping models apart needs no type to tell. */
    private static ModelElementId newNodeId() {
        return ModelElementId.fromString(ReservedIds.STRUCTURE_PREFIX + ModelElementId.create().value());
    }

    private ModelElementId rootId() {
        if (!project().contains(Structure.STRUCTURE_ROOT)) {
            InMemoryModelElement root = new InMemoryModelElement(Structure.STRUCTURE_ROOT, PROJECT_STRUCTURE);
            root.setAttribute(Structure.NAME, "");
            applyRecord(new CreateDeleteOperation(root, false));
        }
        return Structure.STRUCTURE_ROOT;
    }

    private Resolution decide(ModelElementId moving, ModelElementId clash, OnConflict onConflict, DirectoryConflictResolver resolver) {
        if (resolver != null) return resolver.resolve(new Collision(dirNode(clash), dirNode(moving)));
        return switch (onConflict == null ? OnConflict.FAIL : onConflict) {
            case FAIL -> null;
            case SKIP -> Resolution.skip();
            case RENAME -> Resolution.rename(null); // caller suffixes the right base (target vs current name)
            case REPLACE -> Resolution.replace();
            case MERGE -> Resolution.merge();
        };
    }

    private void mergeFolders(ModelElementId src, ModelElementId dst, DirectoryConflictResolver resolver) {
        for (ModelElementId child : List.copyOf(childrenOf(src))) {
            move(child, pathOf(dst), OnConflict.RENAME, resolver);
        }
        delete(src, FolderDeletePolicy.REQUIRE_EMPTY);
    }

    private void doMove(ModelElementId id, ModelElementId dest) {
        applyRecord(new SingleReferenceOperation(id, Structure.CONTAINER, containerOf(id), dest));
    }

    private void renameRaw(ModelElementId id, String newName) {
        applyRecord(new AttributeOperation(id, Structure.NAME, nameOf(id), newName));
    }

    private void requireFree(ModelElementId parent, String name, String path) {
        Optional<ModelElementId> existing = childNamed(parent, name);
        if (existing.isPresent()) {
            throw new DirectoryCollisionException(join(path, name), existing.get(),
                    AutoRename.autoName(name, ModelElementId.create()));
        }
    }

    private void requireNoCycle(ModelElementId moving, ModelElementId dest) {
        for (ModelElementId cur = dest; cur != null; cur = containerOf(cur)) {
            if (cur.equals(moving)) {
                throw new IllegalArgumentException("cannot move '" + nameOf(moving) + "' into its own subtree");
            }
        }
    }

    private void requireSameKind(ModelElementId a, ModelElementId b) {
        if (kindOf(a) != kindOf(b)) {
            throw new IllegalArgumentException("type-mismatch: cannot replace a " + kindOf(b) + " with a " + kindOf(a));
        }
    }

    private void requireBothFolders(ModelElementId a, ModelElementId b) {
        if (kindOf(a) != NodeKind.FOLDER || kindOf(b) != NodeKind.FOLDER) {
            throw new IllegalArgumentException("merge applies to two folders only");
        }
    }

    private void applyRecord(AbstractOperation op) {
        op.apply(project());
        projectSpace.record(op);
        // No explicit cache invalidation: a create/delete bumps the project's structuralVersion (which
        // structureNodes() checks); a rename/move changes no id, so the cached id set stays valid.
    }

    private ModelElement el(ModelElementId id) { return project().element(id); }

    private String nameOf(ModelElementId id) {
        Object name = el(id).getAttribute(Structure.NAME);
        return name == null ? "" : name.toString();
    }

    private ModelElementId containerOf(ModelElementId id) {
        List<ModelElementId> ref = el(id).references(Structure.CONTAINER);
        return ref.isEmpty() ? null : ref.get(0);
    }

    private NodeKind kindOf(ModelElementId id) {
        String type = el(id).type();
        if (FileNodes.TYPE.equals(type)) {
            return NodeKind.FILE;
        }
        return MODEL.equals(type) ? NodeKind.MODEL : NodeKind.FOLDER;
    }

    private boolean isStructureNode(ModelElementId id) {
        String type = el(id).type();
        return FOLDER.equals(type) || MODEL.equals(type) || FileNodes.TYPE.equals(type)
                || PROJECT_STRUCTURE.equals(type);
    }

    private List<ModelElementId> structureNodes() {
        long version = project().structuralVersion();
        List<ModelElementId> cached = structureNodesCache;
        if (cached != null && version == structureNodesVersion) return cached;
        List<ModelElementId> nodes = new ArrayList<>();
        for (ModelElementId id : project().elementIds()) if (isStructureNode(id)) nodes.add(id);
        // Kept unmodifiable so the shared cached list can never be corrupted by a caller (browse paths only read it).
        structureNodesCache = List.copyOf(nodes);
        structureNodesVersion = version;
        return structureNodesCache;
    }

    private List<ModelElementId> childrenOf(ModelElementId folderId) {
        List<ModelElementId> children = new ArrayList<>();
        for (ModelElementId id : structureNodes()) {
            if (!id.equals(folderId) && folderId.equals(containerOf(id))) children.add(id);
        }
        return children;
    }

    private Optional<ModelElementId> childNamed(ModelElementId folderId, String name) {
        return childrenOf(folderId).stream().filter(c -> nameOf(c).equals(name))
                .min(Comparator.comparing(ModelElementId::value)); // not the first: element order differs by client
    }

    private boolean isUnder(ModelElementId id, ModelElementId scope) {
        if (scope.equals(Structure.STRUCTURE_ROOT)) return true;
        for (ModelElementId cur = containerOf(id); cur != null; cur = containerOf(cur)) {
            if (cur.equals(scope)) return true;
        }
        return false;
    }

    private DirNode dirNode(ModelElementId id) {
        return new DirNode(id, nameOf(id), kindOf(id), pathOf(id));
    }

    private static List<String> segments(String path) {
        List<String> out = new ArrayList<>();
        if (path == null) return out;
        for (String s : path.split("/")) if (!s.isBlank()) out.add(s);
        return out;
    }

    private static String join(String path, String name) {
        return path == null || path.isBlank() ? name : path + "/" + name;
    }
}
