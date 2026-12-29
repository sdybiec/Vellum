package com.humanfactor.emf.repository.server.persistence;

import com.humanfactor.emf.repository.api.AlreadyExistsException;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reference {@link PersistenceProvider}: keeps each project's version tree and branch
 * heads in memory (the change-package-log-plus-snapshots model of spec §12, held in
 * RAM). File- and database-backed providers implement the same interface.
 */
public final class InMemoryPersistenceProvider implements PersistenceProvider {

    private static final class Store {
        final String incarnation = java.util.UUID.randomUUID().toString();
        final Map<VersionId, Version> versions = new LinkedHashMap<>();
        final Map<String, Branch> branches = new LinkedHashMap<>();
        // version id → the metamodel id it was stored under. Synchronized, unlike its two neighbours, because a
        // history listing reads it outside the engine's lock while a commit may be recording into it.
        final Map<String, String> versionMetamodels = Collections.synchronizedMap(new LinkedHashMap<>());
        // version id → the authenticated principal that committed it; synchronized for the same reason.
        final Map<String, String> versionCommitters = Collections.synchronizedMap(new LinkedHashMap<>());
    }

    // Synchronized (but still insertion-ordered) so the project registry is safe when VersioningEngine's per-project
    // locks let commits/reads on different projects run in parallel: those threads all look a project up here via
    // store(), racing a concurrent share/delete that mutates this map. Single get/put/remove/containsKey calls are
    // atomic; the only compound accesses are createProject's check-then-put (serialized per id by the engine's
    // per-project write lock) and projectIds()'s iteration (which synchronizes on the map explicitly).
    private final Map<String, Store> projects = Collections.synchronizedMap(new LinkedHashMap<>());
    // The per-project scalars, synchronized for the same reason and by the same device as the registry above:
    // they are read and written from threads the engine's per-project locks do not serialize against each other.
    // ADR 0019 slice 5 made that concrete rather than theoretical -- a conformance examination running on an
    // executor reads a project's metamodel id, its artifact and its watermark while another project's commit
    // thread may be writing its own entries, and a LinkedHashMap being resized under a concurrent get is how a
    // reader ends up in a loop that never returns. Every access here is a single get/put/remove by key, so
    // per-call atomicity is the whole requirement; nothing iterates these, so insertion order still costs
    // nothing and is kept.
    private final Map<String, String> metamodels =
            Collections.synchronizedMap(new LinkedHashMap<>()); // projectId → metamodel id (ADR 0008)
    private final Map<String, String> contentTypes =
            Collections.synchronizedMap(new LinkedHashMap<>()); // projectId → content-type (ADR 0014)
    // The two halves of a declaration, and the lock that makes them one. Each map is individually synchronized
    // like its neighbours, which is not enough here: `declaration` and `setDeclaration` span both, so they take
    // `declarationLock` and so does every writer of either half. (`fragmenting` was a ConcurrentHashMap, alone
    // among these fields and against the comment above them; nothing needed it to be.)
    private final Map<String, String> fragmenting =
            Collections.synchronizedMap(new LinkedHashMap<>()); // projectId → the features that cut
    private final Map<String, String> containment =
            Collections.synchronizedMap(new LinkedHashMap<>()); // projectId → published policy (§8.5)
    private final Object declarationLock = new Object();
    private final Map<String, byte[]> metamodelContents =
            Collections.synchronizedMap(new LinkedHashMap<>()); // projectId → .ecore bytes (B(i))
    // projectId → [versionId, proof]: the state proven conformant and what proved it (ADR 0019 slice 4).
    private final Map<String, String[]> conformanceWatermarks =
            Collections.synchronizedMap(new LinkedHashMap<>());
    private final Map<String, byte[]> catalogBlobs = new LinkedHashMap<>(); // content hash → .ecore bytes (B(ii))
    private final Map<String, String> catalogByNsUri = new LinkedHashMap<>(); // nsURI → content hash (B(ii))

    // projectId → how far its version numbers are ahead of the count of its versions; kept when the project is deleted.
    private final Map<String, Integer> numbersAhead = Collections.synchronizedMap(new LinkedHashMap<>());

    private Store store(String projectId) {
        Store s = projects.get(projectId);
        if (s == null) {
            throw new IllegalArgumentException("no such project: " + projectId);
        }
        return s;
    }

    @Override
    public boolean hasProject(String projectId) {
        return projects.containsKey(projectId);
    }

    @Override
    public List<String> projectIds() {
        synchronized (projects) { // a synchronizedMap's iteration must hold the map's own monitor
            return new ArrayList<>(projects.keySet());
        }
    }

    @Override
    public String incarnationOf(String projectId) {
        Store s = projects.get(projectId);
        return s == null ? null : s.incarnation;
    }

    @Override
    public void createProject(String projectId, Version root) {
        if (projects.containsKey(projectId)) {
            throw AlreadyExistsException.project(projectId);
        }
        Store s = new Store();
        s.versions.put(root.id(), root);
        s.branches.put(root.branch(), new Branch(root.branch(), root.id()));
        projects.put(projectId, s);
    }

    @Override
    public void append(String projectId, Version version) {
        Store s = store(projectId);
        s.versions.put(version.id(), version);
        if (version.previous() != null) {
            Version parent = s.versions.get(version.previous());
            if (parent != null) {
                parent.addNext(version.id());
            }
        }
    }

    @Override
    public void deleteProject(String projectId) {
        Store gone = projects.remove(projectId);
        if (gone != null) {
            numbersAhead.merge(projectId, gone.versions.size(), Integer::sum);
        }
        metamodels.remove(projectId);
        contentTypes.remove(projectId);
        containment.remove(projectId);
        fragmenting.remove(projectId);
        metamodelContents.remove(projectId);
        conformanceWatermarks.remove(projectId);
    }

    @Override
    public void setMetamodel(String projectId, String metamodelId) {
        if (metamodelId == null) {
            metamodels.remove(projectId);
        } else {
            metamodels.put(projectId, metamodelId);
        }
    }

    @Override
    public java.util.Optional<String> metamodel(String projectId) {
        return java.util.Optional.ofNullable(metamodels.get(projectId));
    }

    @Override
    public void setVersionMetamodel(String projectId, VersionId id, String metamodelId) {
        Store s = store(projectId);
        if (!s.versions.containsKey(id)) {
            throw new IllegalArgumentException("no such version: " + id + " in " + projectId);
        }
        if (metamodelId == null) {
            s.versionMetamodels.remove(id.value());
        s.versionCommitters.remove(id.value());
        } else {
            s.versionMetamodels.put(id.value(), metamodelId);
        }
    }

    @Override
    public java.util.Optional<String> versionMetamodel(String projectId, VersionId id) {
        return java.util.Optional.ofNullable(store(projectId).versionMetamodels.get(id.value()));
    }

    @Override
    public Map<String, String> versionMetamodels(String projectId) {
        Map<String, String> recorded = store(projectId).versionMetamodels;
        synchronized (recorded) { // a synchronizedMap's copy iterates, so it must hold the map's own monitor
            return Map.copyOf(recorded);
        }
    }

    @Override
    public void recordVersionCommitter(String projectId, VersionId id, String username) {
        Store s = store(projectId);
        if (!s.versions.containsKey(id)) {
            throw new IllegalArgumentException("no such version: " + id + " in " + projectId);
        }
        if (username != null) {
            s.versionCommitters.putIfAbsent(id.value(), username); // first record wins
        }
    }

    @Override
    public Map<String, String> versionCommitters(String projectId) {
        Map<String, String> recorded = store(projectId).versionCommitters;
        synchronized (recorded) {
            return Map.copyOf(recorded);
        }
    }

    @Override
    public int recordUnrecordedVersionMetamodels(String projectId, String metamodelId) {
        if (metamodelId == null) {
            return 0; // nothing to record, and a null would read back as a recorded "unknown"
        }
        Store s = store(projectId);
        int recorded = 0;
        synchronized (s.versionMetamodels) {
            for (VersionId id : s.versions.keySet()) {
                if (s.versionMetamodels.putIfAbsent(id.value(), metamodelId) == null) {
                    recorded++;
                }
            }
        }
        return recorded;
    }

    @Override
    public void setContentType(String projectId, String contentType) {
        if (contentType == null) {
            contentTypes.remove(projectId);
        } else {
            contentTypes.put(projectId, contentType);
        }
    }

    @Override
    public java.util.Optional<String> contentType(String projectId) {
        return java.util.Optional.ofNullable(contentTypes.get(projectId));
    }

    @Override
    public void setContainment(String projectId, String containmentFeatures) {
        // Containment only. This used to clear `fragmenting` as well, in the null branch and mis-indented,
        // which no JDBC store does — a store-parity divergence nothing tested because nothing clears a
        // declaration. Clearing one half is enough to retract it: `declaration` needs both.
        synchronized (declarationLock) {
            if (containmentFeatures == null) {
                containment.remove(projectId);
            } else {
                containment.put(projectId, containmentFeatures);
            }
        }
    }

    @Override
    public void setFragmenting(String projectId, String fragmentingFeatures) {
        synchronized (declarationLock) {
            if (fragmentingFeatures == null) {
                fragmenting.remove(projectId);
            } else {
                fragmenting.put(projectId, fragmentingFeatures);
            }
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>Under one lock, which is this store's version of the JDBC store's single {@code UPDATE}: per-map
     * atomicity is not enough when the invariant spans two maps.
     */
    @Override
    public void setDeclaration(String projectId, String containmentFeatures, String fragmentingFeatures) {
        synchronized (declarationLock) {
            if (containmentFeatures == null) {
                containment.remove(projectId);
            } else {
                containment.put(projectId, containmentFeatures);
            }
            if (fragmentingFeatures == null) {
                fragmenting.remove(projectId);
            } else {
                fragmenting.put(projectId, fragmentingFeatures);
            }
        }
    }

    /** {@inheritDoc} <p>The same lock, so a reader never sees one half of a publish. */
    @Override
    public java.util.Optional<Declaration> declaration(String projectId) {
        synchronized (declarationLock) {
            String containmentFeatures = blankToNull(containment.get(projectId));
            String fragmentingFeatures = blankToNull(fragmenting.get(projectId));
            return containmentFeatures == null || fragmentingFeatures == null
                    ? java.util.Optional.empty()
                    : java.util.Optional.of(new Declaration(containmentFeatures, fragmentingFeatures));
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    @Override
    public java.util.Optional<String> fragmenting(String projectId) {
        return java.util.Optional.ofNullable(fragmenting.get(projectId));
    }

    @Override
    public java.util.Optional<String> containment(String projectId) {
        return java.util.Optional.ofNullable(containment.get(projectId));
    }

    @Override
    public void setMetamodelContent(String projectId, byte[] ecore) {
        if (ecore == null) {
            metamodelContents.remove(projectId);
        } else {
            metamodelContents.put(projectId, ecore.clone()); // defensive copy — the server never interprets these bytes
        }
    }

    @Override
    public java.util.Optional<byte[]> metamodelContent(String projectId) {
        return java.util.Optional.ofNullable(metamodelContents.get(projectId)).map(byte[]::clone);
    }

    @Override
    public void setConformanceWatermark(String projectId, String versionId, String proof) {
        conformanceWatermarks.put(projectId, new String[] {versionId, proof});
    }

    @Override
    public java.util.Optional<String[]> conformanceWatermark(String projectId) {
        return java.util.Optional.ofNullable(conformanceWatermarks.get(projectId)).map(String[]::clone);
    }

    @Override
    public void clearConformanceWatermark(String projectId) {
        conformanceWatermarks.remove(projectId);
    }

    @Override
    public String putCatalogMetamodel(String nsUri, byte[] ecore) {
        String hash = CatalogAddress.of(ecore);
        catalogBlobs.putIfAbsent(hash, ecore.clone()); // content-addressed: identical bytes are stored exactly once
        catalogByNsUri.put(nsUri, hash);
        return hash;
    }

    @Override
    public java.util.Optional<byte[]> catalogMetamodel(String nsUri) {
        String hash = catalogByNsUri.get(nsUri);
        return hash == null ? java.util.Optional.empty()
                : java.util.Optional.ofNullable(catalogBlobs.get(hash)).map(byte[]::clone);
    }

    @Override
    public java.util.Optional<String> catalogMetamodelHash(String nsUri) {
        return java.util.Optional.ofNullable(catalogByNsUri.get(nsUri));
    }

    @Override
    public Set<String> catalogNsUris() {
        return new LinkedHashSet<>(catalogByNsUri.keySet());
    }

    @Override
    public int retainCatalogMetamodels(Set<String> referencedNsUris) {
        catalogByNsUri.keySet().retainAll(referencedNsUris); // drop entries for nsURIs no project references
        Set<String> liveHashes = new LinkedHashSet<>(catalogByNsUri.values());
        int before = catalogBlobs.size();
        catalogBlobs.keySet().retainAll(liveHashes); // reclaim blobs no surviving nsURI still points to
        return before - catalogBlobs.size();
    }

    @Override
    public void remove(String projectId, VersionId id) {
        Store s = store(projectId);
        Version removed = s.versions.remove(id);
        if (removed != null) {
            numbersAhead.merge(projectId, 1, Integer::sum);
        }
        s.versionMetamodels.remove(id.value());
        if (removed != null && removed.previous() != null) {
            Version parent = s.versions.get(removed.previous());
            if (parent != null) {
                parent.next().remove(id); // unlink from the predecessor's forward list
            }
        }
    }

    @Override
    public Version version(String projectId, VersionId id) {
        Version v = store(projectId).versions.get(id);
        if (v == null) {
            throw new IllegalArgumentException("no such version: " + id + " in " + projectId);
        }
        return v;
    }

    @Override
    public List<Version> versions(String projectId) {
        return new ArrayList<>(store(projectId).versions.values());
    }

    @Override
    public int versionCount(String projectId) {
        return store(projectId).versions.size();
    }

    @Override
    public int nextVersionNumber(String projectId) {
        Store s = projects.get(projectId);
        return (s == null ? 0 : s.versions.size()) + numbersAhead.getOrDefault(projectId, 0);
    }

    @Override
    public void numberFrom(String projectId, int next) {
        numbersAhead.merge(projectId, next - nextVersionNumber(projectId), Integer::sum);
    }

    @Override
    public List<Branch> branches(String projectId) {
        return new ArrayList<>(store(projectId).branches.values());
    }

    @Override
    public Branch branch(String projectId, String name) {
        return store(projectId).branches.get(name);
    }

    @Override
    public void addBranch(String projectId, Branch branch) {
        store(projectId).branches.put(branch.name(), branch);
    }

    @Override
    public void setBranchHead(String projectId, String branchName, VersionId head) {
        Branch branch = store(projectId).branches.get(branchName);
        if (branch != null) {
            branch.setHead(head);
        }
    }
}
