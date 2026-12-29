package com.humanfactor.emf.repository.chaos;

import com.humanfactor.emf.repository.server.persistence.PersistenceException;
import com.humanfactor.emf.repository.server.persistence.PersistenceProvider;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionHeader;
import com.humanfactor.emf.repository.version.VersionId;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A {@link PersistenceProvider} decorator that injects faults on demand (production-readiness PROD-15,
 * chaos / fault-injection). It arms a number of failures on the read or write path and throws a
 * {@link PersistenceException} for each — simulating a flaky or failed datastore — so tests (or a staging
 * chaos run) can verify Vellum degrades correctly: a commit that fails leaves no partial state, a read
 * failure is surfaced not corrupting, and the PROD-12 retry/breaker recover a transient blip.
 *
 * <p>Injection is deterministic (a countdown), not random, so chaos assertions are reproducible.
 *
 * <p><b>It does not forward {@code LazySnapshotReads}, so a chaos run resolves differently from production.</b>
 * {@code VersioningEngine.baseStateOf} probes the outermost provider for that capability, and a decorator that
 * does not implement it removes it from everything underneath — so with this in front of a
 * {@code JdbcPersistenceProvider}, every resolve materialises the whole project rather than reading through the
 * stored bytes. That is harmless for what this class is for (whether a failed read corrupts state does not depend
 * on how the state was obtained) and worth knowing before reading a chaos run's heap or latency as production's.
 * {@code WhichPathAResolveTakesTest} holds the decision for every provider in the tree, this one included.
 */
public final class FaultInjectingPersistenceProvider implements PersistenceProvider {

    private final PersistenceProvider delegate;
    private final AtomicInteger failWrites = new AtomicInteger();
    private final AtomicInteger failReads = new AtomicInteger();

    public FaultInjectingPersistenceProvider(PersistenceProvider delegate) {
        this.delegate = delegate;
    }

    /** Arms {@code n} write-path failures (createProject / append / branch mutations / remove). */
    public FaultInjectingPersistenceProvider failNextWrites(int n) {
        failWrites.set(n);
        return this;
    }

    /** Arms {@code n} read-path failures (version / versions / branches / …). */
    public FaultInjectingPersistenceProvider failNextReads(int n) {
        failReads.set(n);
        return this;
    }

    private void maybeFail(AtomicInteger counter, String op) {
        if (counter.get() > 0 && counter.getAndDecrement() > 0) {
            throw new PersistenceException("injected fault on " + op);
        }
    }

    // ---- writes ----------------------------------------------------------------

    @Override
    public void createProject(String projectId, Version root) {
        maybeFail(failWrites, "createProject");
        delegate.createProject(projectId, root);
    }

    @Override
    public void setMetamodel(String projectId, String metamodelId) {
        delegate.setMetamodel(projectId, metamodelId);
    }

    @Override
    public java.util.Optional<String> metamodel(String projectId) {
        return delegate.metamodel(projectId);
    }

    @Override
    public void setVersionMetamodel(String projectId, VersionId id, String metamodelId) {
        delegate.setVersionMetamodel(projectId, id, metamodelId);
    }

    @Override
    public java.util.Optional<String> versionMetamodel(String projectId, VersionId id) {
        return delegate.versionMetamodel(projectId, id);
    }

    @Override
    public java.util.Map<String, String> versionMetamodels(String projectId) {
        return delegate.versionMetamodels(projectId);
    }

    @Override
    public int recordUnrecordedVersionMetamodels(String projectId, String metamodelId) {
        return delegate.recordUnrecordedVersionMetamodels(projectId, metamodelId);
    }

    @Override
    public void recordVersionCommitter(String projectId, VersionId id, String username) {
        delegate.recordVersionCommitter(projectId, id, username);
    }

    @Override
    public java.util.Map<String, String> versionCommitters(String projectId) {
        return delegate.versionCommitters(projectId);
    }

    @Override
    public String versionCommitter(String projectId, VersionId id) {
        return delegate.versionCommitter(projectId, id);
    }

    @Override
    public void setContentType(String projectId, String contentType) {
        delegate.setContentType(projectId, contentType);
    }

    @Override
    public java.util.Optional<String> contentType(String projectId) {
        return delegate.contentType(projectId);
    }

    @Override
    public void append(String projectId, Version version) {
        maybeFail(failWrites, "append");
        delegate.append(projectId, version);
    }

    @Override
    public void remove(String projectId, VersionId id) {
        maybeFail(failWrites, "remove");
        delegate.remove(projectId, id);
    }

    @Override
    public void deleteProject(String projectId) {
        maybeFail(failWrites, "deleteProject");
        delegate.deleteProject(projectId);
    }

    @Override
    public void addBranch(String projectId, Branch branch) {
        maybeFail(failWrites, "addBranch");
        delegate.addBranch(projectId, branch);
    }

    @Override
    public void setBranchHead(String projectId, String branchName, VersionId head) {
        maybeFail(failWrites, "setBranchHead");
        delegate.setBranchHead(projectId, branchName, head);
    }

    // ---- reads -----------------------------------------------------------------

    @Override
    public String incarnationOf(String projectId) {
        maybeFail(failReads, "incarnationOf");
        return delegate.incarnationOf(projectId);
    }

    @Override
    public boolean hasProject(String projectId) {
        maybeFail(failReads, "hasProject");
        return delegate.hasProject(projectId);
    }

    @Override
    public List<String> projectIds() {
        maybeFail(failReads, "projectIds");
        return delegate.projectIds();
    }

    @Override
    public Version version(String projectId, VersionId id) {
        maybeFail(failReads, "version");
        return delegate.version(projectId, id);
    }

    /**
     * And the header read, which is the one the commit path now takes (D-207).
     *
     * <p>Counted as a read like any other. Without this the inherited default would route through
     * {@code version} above — so it would still fault, but by decoding a whole project to do it, and a harness
     * that injects a different read from the one production performs is measuring the wrong path. The commit
     * base read is the single most interesting read to be able to fail, because failing it is what the
     * node-death and power-cut harnesses are for.
     */
    @Override
    public VersionHeader headerOf(String projectId, VersionId id) {
        maybeFail(failReads, "headerOf");
        return delegate.headerOf(projectId, id);
    }

    /** Forwarded, for {@link #headerOf}'s reason: the default would decode through this wrapper's own read. */
    @Override
    public String stateDigestOf(String projectId, VersionId id) {
        maybeFail(failReads, "stateDigestOf");
        return delegate.stateDigestOf(projectId, id);
    }

    /**
     * And the snapshot-presence read, which is the one every resolve now takes once per step (ADR 0017 phase 8).
     *
     * <p>Here for {@link #headerOf}'s reason, and the reason is sharper: the inherited default routes through
     * {@code version} above, so a harness without this override would fail the walk by decoding the project the
     * walk exists to avoid decoding — and would count one read where production makes two different ones. The
     * read worth being able to fail is the cheap one, because a resolve now depends on it.
     */
    @Override
    public boolean carriesSnapshot(String projectId, VersionId id) {
        maybeFail(failReads, "carriesSnapshot");
        return delegate.carriesSnapshot(projectId, id);
    }

    @Override
    public List<Version> versions(String projectId) {
        maybeFail(failReads, "versions");
        return delegate.versions(projectId);
    }

    @Override
    public int versionCount(String projectId) {
        maybeFail(failReads, "versionCount");
        return delegate.versionCount(projectId);
    }

    @Override
    public int nextVersionNumber(String projectId) {
        maybeFail(failReads, "nextVersionNumber");
        return delegate.nextVersionNumber(projectId);
    }

    @Override
    public void numberFrom(String projectId, int next) {
        maybeFail(failWrites, "numberFrom");
        delegate.numberFrom(projectId, next);
    }

    @Override
    public VersionId firstVersion(String projectId) {
        maybeFail(failReads, "firstVersion");
        return delegate.firstVersion(projectId);
    }

    @Override
    public List<Branch> branches(String projectId) {
        maybeFail(failReads, "branches");
        return delegate.branches(projectId);
    }

    @Override
    public Branch branch(String projectId, String name) {
        maybeFail(failReads, "branch");
        return delegate.branch(projectId, name);
    }

    // ---- the metamodel catalog, delegated ------------------------------------------------------------------
    //
    // A decorator that does not override a method inherits the interface's default, and PersistenceProvider's
    // catalog defaults return empty rather than throwing. So wrapping a working provider in this one silently
    // disabled the catalog — the decorator hazard, in the file whose whole job is to sit in front of a real
    // provider. Delegated explicitly, and CatalogStorageParityTest fails if a sixth catalog method appears
    // and is not.

    @Override
    public String putCatalogMetamodel(String nsUri, byte[] ecore) {
        return delegate.putCatalogMetamodel(nsUri, ecore);
    }

    @Override
    public java.util.Optional<byte[]> catalogMetamodel(String nsUri) {
        return delegate.catalogMetamodel(nsUri);
    }

    @Override
    public java.util.Optional<String> catalogMetamodelHash(String nsUri) {
        return delegate.catalogMetamodelHash(nsUri);
    }

    @Override
    public java.util.Set<String> catalogNsUris() {
        return delegate.catalogNsUris();
    }

    @Override
    public int retainCatalogMetamodels(java.util.Set<String> referencedNsUris) {
        return delegate.retainCatalogMetamodels(referencedNsUris);
    }
}
