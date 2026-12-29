package com.humanfactor.emf.repository.server.persistence;

import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionHeader;
import com.humanfactor.emf.repository.version.VersionId;

import java.util.List;

/**
 * Storage seam for the versioning engine (spec §12). Persists project histories as an
 * append-only set of {@link Version}s plus their {@link Branch} heads.
 *
 * <p>The primary implementation is {@link InMemoryPersistenceProvider} (change-package
 * log + snapshots kept in memory). A file-per-partition or database-backed provider is
 * an extension point (spec §12, §14.4) implementing this same interface.
 */
public interface PersistenceProvider {

    boolean hasProject(String projectId);

    /**
     * A token that names this project and no other that ever has its id; null if there is no such project.
     *
     * <p>An id can be used again once its project is deleted. Whoever remembers anything under a project's id compares this before using it. The empty string means that the store cannot tell, as for
     * a project stored before it could. A store that several nodes share has to implement this.
     */
    default String incarnationOf(String projectId) {
        return "";
    }

    /** The ids of all stored projects. */
    List<String> projectIds();

    /** Creates a new project history rooted at {@code root} on the default branch. */
    void createProject(String projectId, Version root);

    /** Appends a version and links it to its predecessor's {@code next} list. */
    void append(String projectId, Version version);

    /**
     * Removes a version from a project (production-readiness PROD-09: retention execution / orphan GC). Used
     * only by the retention executor, which first proves the version is safe to drop — never required to
     * {@code resolve} any branch head. Implementations also unlink it from its predecessor's {@code next}
     * list. Removing an absent version is a no-op.
     */
    void remove(String projectId, VersionId id);

    /**
     * Removes an entire project — all its versions and branches, and its registration — so its ids no longer
     * appear in {@link #projectIds()}. Used by the project-delete operation (an ADMINISTER action). Deleting an
     * absent project is a no-op.
     */
    void deleteProject(String projectId);

    /** The version for an id. */
    Version version(String projectId, VersionId id);

    /**
     * The same version without its snapshot, for a caller that wants many of them.
     *
     * <p>{@code history} walks a branch's whole ancestry, and every version it returned carried whatever state
     * that version had stored — which on a large library is a 285 MB blob decoded into 855,734 elements, once
     * per snapshot-bearing version, all held in one list. A history row is made of a log message and a set of
     * operations; the project is the part no listing reads.
     *
     * <p>The default is {@link #version}, which is correct for any provider whose versions are small or whose
     * codec cannot skip, and wrong only in cost. A provider that can do better overrides it.
     */
    default Version versionMetadata(String projectId, VersionId id) {
        return version(projectId, id);
    }

    /**
     * A version's identity and lineage, without its change package or snapshot (D-207).
     *
     * <p>Separate from {@link #version} for {@link #branchOf}'s reason, generalised: a version that carries a
     * snapshot carries the whole project, and a caller that wants the branch, the id and the history chain
     * should not pay for that. {@code VersioningEngine.append} is such a caller, and before this existed its
     * decoded snapshot measured 652 MB on a 2,663-album import that it then never read.
     *
     * <p>The default asks for the whole version, which is what every caller did before this existed and what
     * an in-memory provider should keep doing — it has nothing to decode and no blob to fetch, so a second
     * path would be a second thing to keep correct for no gain. A byte-backed provider overrides it.
     */
    default VersionHeader headerOf(String projectId, VersionId id) {
        return VersionHeader.of(version(projectId, id));
    }

    /**
     * The branch a version was committed on.
     *
     * <p>Now a question {@link #headerOf} already answers, and expressed in terms of it so that a provider has
     * one narrow read to override rather than two. Kept as its own method because callers ask for it by name
     * and because an override that reads only two strings out of a blob header is still cheaper than one that
     * reads six — {@code BinaryVersionCodec.branchOf} stops after the second field.
     */
    default String branchOf(String projectId, VersionId id) {
        return headerOf(projectId, id).branch();
    }

    /**
     * Whether this version's stored form carries a whole-project snapshot — <b>without decoding it</b> (ADR
     * 0017 phase 8).
     *
     * <p>The question {@code VersioningEngine.resolve}'s walk asks of every version between its target and the
     * nearest snapshot. It was asked by decoding, which is sound and was the one place the lazy snapshot of
     * phase 6 could not reach: the walk's <em>last</em> step is the version that carries the snapshot, so
     * asking it by decoding materialises the whole project — and then throws it away and reads it lazily. The
     * expensive thing happened before the cheap path ran.
     *
     * <p><b>The default decodes, which is what every caller did before this existed.</b> That is deliberate and
     * is the difference between this and a capability that answers "no" cheaply: a provider that has not
     * overridden it still gives the <em>right</em> answer, only slowly, so a wrapper or a new implementation
     * that forgets this method is slow rather than wrong. The shape to avoid is the catalog defaults, which
     * returned empty and let a durable node serve nothing while every test passed.
     *
     * <p>A delegating provider should override it to forward, rather than inherit a default that calls its own
     * {@link #version} — inheriting it is correct but re-fetches the blob it was trying not to fetch.
     */
    default boolean carriesSnapshot(String projectId, VersionId id) {
        return version(projectId, id).hasSnapshot();
    }

    /**
     * The state digest stored on a version, or null where none is, without decoding the version (Sonoteca
     * D-1027).
     *
     * <p>Only a snapshot carries a digest, and the blob writes it after the snapshot, so reading it out of the
     * blob decodes the whole project the version holds. The root version always holds one, and every kept copy's
     * lineage names the root's digest: at 628,146 elements that was 1.4 s a question, asked twice a resume.
     *
     * <p>The default decodes, for {@link #carriesSnapshot}'s reason: a provider that does not override it is slow,
     * not wrong. A delegating provider should forward it.
     */
    default String stateDigestOf(String projectId, VersionId id) {
        return version(projectId, id).stateDigest();
    }

    /** All versions of a project (unordered). */
    List<Version> versions(String projectId);

    /** Number of versions stored for a project. Not the next version's number: see {@link #nextVersionNumber}. */
    int versionCount(String projectId);

    /**
     * The number the next version stored under this id gets; for an id with no project, the one its first version gets.
     *
     * <p>A number is never given twice under one id, also when its version was {@linkplain #remove removed} or its project
     * {@linkplain #deleteProject deleted}. A client says which version it is on and nothing else, so if a new project
     * started at v0 again, a client that still has a deleted one open could update from it and commit to it. A store that
     * keeps this default does so only as long as nothing is removed or deleted.
     */
    default int nextVersionNumber(String projectId) {
        return hasProject(projectId) ? versionCount(projectId) : 0;
    }

    /**
     * Makes {@link #nextVersionNumber} answer {@code next}. For a history written with the numbers it had elsewhere, which
     * need not be as many as its versions. The caller sees to it that the number and those after it are unused.
     */
    default void numberFrom(String projectId, int next) {
    }

    /** The version of a project that has no predecessor; null if that was removed, or there is no such project. */
    default VersionId firstVersion(String projectId) {
        if (!hasProject(projectId)) {
            return null;
        }
        Branch any = branches(projectId).get(0);
        VersionId at = any.head();
        try {
            for (VersionId before = headerOf(projectId, at).previous(); before != null;
                    before = headerOf(projectId, at).previous()) {
                at = before;
            }
            return at;
        } catch (IllegalArgumentException removed) {
            return null;
        }
    }

    /** The branches of a project. */
    List<Branch> branches(String projectId);

    /** A branch by name, or {@code null} if absent. */
    Branch branch(String projectId, String name);

    /** Registers a new branch. */
    void addBranch(String projectId, Branch branch);

    /** Advances a branch's head (persisted through the provider). */
    void setBranchHead(String projectId, String branchName, VersionId head);

    /**
     * Records the project's metamodel identifier (ADR 0008) — the canonical id of the schema its model conforms to
     * (EMF: an {@code EPackage} nsURI) — set at share time so checkout/open can resolve the mapper without prompting.
     * {@code null} clears it. Default: a no-op, for providers that do not persist project metadata.
     */
    default void setMetamodel(String projectId, String metamodelId) {
    }

    /** The project's recorded metamodel identifier (ADR 0008), or empty when none was recorded (legacy projects). */
    default java.util.Optional<String> metamodel(String projectId) {
        return java.util.Optional.empty();
    }

    /**
     * Records the metamodel id (ADR 0008) a version's state was stored under — the project's recorded metamodel
     * when the version was written, or for a migration's re-baseline the metamodel it migrated to — so a history
     * can say which metamodel each version needs after a migration has moved the project to another one.
     * {@code null} clears it. Default: a no-op, for providers that do not persist project metadata, whose
     * versions then read as unknown — which is what {@code VersionSummary} says a missing one means.
     *
     * <p>Kept beside the version and not inside its blob: a new body field is a codec format bump, which must
     * reach every reader of a fleet before any writer (see {@code docs/design/version-format-migration.md}),
     * while a nullable column is the additive change {@code docs/schema-migrations.md} allows in one release.
     */
    default void setVersionMetamodel(String projectId, VersionId id, String metamodelId) {
    }

    /**
     * Every recorded version metamodel of the project, {@code version id → metamodel id}. A version with none
     * recorded is absent from the map rather than mapped to null. Default: empty.
     */
    default java.util.Map<String, String> versionMetamodels(String projectId) {
        return java.util.Map.of();
    }

    /**
     * The metamodel recorded for one version, or empty when none is: {@link #versionMetamodels} for a caller that asks
     * on every update and must not read a row per version to do it. Default: looks it up in that map.
     */
    default java.util.Optional<String> versionMetamodel(String projectId, VersionId id) {
        return java.util.Optional.ofNullable(versionMetamodels(projectId).get(id.value()));
    }

    /**
     * Records {@code metamodelId} for every version of the project that has none recorded, leaving every
     * recorded one as it is, and returns how many it recorded. A migration calls it with the metamodel it is
     * migrating <em>from</em>, just before it re-baselines, so versions written before per-version metamodels
     * existed are not left unknown by the one event that makes them differ from the head. Default: records
     * nothing.
     */
    default int recordUnrecordedVersionMetamodels(String projectId, String metamodelId) {
        return 0;
    }

    /**
     * Records the <b>authenticated principal</b> that committed a version — the username of the session the
     * server resolved, never the {@code author} the client wrote into the version's log message. <b>First
     * record wins</b>: a version that already has one keeps it, so an idempotent retry (which returns the version
     * already committed) or a replay cannot re-attribute it. A {@code null} username records nothing. Default: a
     * no-op, for providers that do not persist project metadata, whose versions then read as unknown — which is
     * what {@code VersionSummary#committedBy} says a missing one means.
     *
     * <p>Beside the version and not in its blob, for the reason {@link #setVersionMetamodel} gives: a body field is a
     * codec format bump every reader of a fleet must have first, a nullable column is additive.
     */
    default void recordVersionCommitter(String projectId, VersionId id, String username) {
    }

    /**
     * Every recorded committer of the project, {@code version id → username}. A version with none recorded — one
     * written before the record existed, by an older node of a mixed fleet, or with no authenticated session at
     * all (an in-process embedding) — is absent from the map rather than mapped to null. Default: empty.
     */
    default java.util.Map<String, String> versionCommitters(String projectId) {
        return java.util.Map.of();
    }

    /**
     * The recorded committer of one version, or {@code null} when none is recorded — the one-row form of
     * {@link #versionCommitters}, for a caller that wants the committer of a head and not of a whole history (the
     * operator's project listing). Default: a lookup in {@link #versionCommitters}, correct for every provider and
     * dear only for one that reads the whole map from a database, which overrides it.
     */
    default String versionCommitter(String projectId, VersionId id) {
        return versionCommitters(projectId).get(id.value());
    }

    /**
     * Records the project's metamodel-neutral <b>content-type</b> (ADR 0014) — the schema identity in
     * {@code scheme:identifier;params} form (EMF: {@code emf:<nsURI>}), the generalization of the metamodel id. Set at
     * share time so a checkout can decide, before materializing the snapshot, whether it can already interpret the
     * project; stored <b>opaquely</b> (never parsed server-side). {@code null} clears it. Default: a no-op.
     */
    default void setContentType(String projectId, String contentType) {
    }

    /**
     * Records which feature names hold <b>containment</b> for this project, comma-separated — the policy the
     * server's soft-conflict checks (spec §8.5) need in order to look at anything.
     *
     * <h2>Why the client publishes this and the server does not derive it</h2>
     * The authoritative answer is {@code EReference.isContainment()}, and the server cannot ask: a project's
     * metamodel is stored as opaque {@code .ecore} bytes (ADR 0008, Option B(i)) precisely so that only
     * {@code repository-clientkit-emf} depends on EMF. The client already derives the policy to build its own
     * {@code ContainmentPolicy}, so it publishes the same set at share time and the server stores it — still
     * without parsing a metamodel.
     *
     * <p>Before this, the containment constraints ran only against a set an operator typed into
     * {@code vellum.soft-conflicts.containment-features}, so a node that enabled the sweep and declared nothing
     * ran checks that walked no edges and reported clean. <b>The same syntax is used deliberately</b>: a
     * published value and a configured one are interchangeable, which is what lets the configured set stay a
     * fallback for projects shared before this existed.
     *
     * <p>Stored opaquely, like the metamodel id and the content-type — the server splits it on commas where it
     * builds the policy and never interprets it otherwise. {@code null} clears it. Default: a no-op.
     */
    default void setContainment(String projectId, String containmentFeatures) {
    }

    /** The project's published containment features, or empty when none were published (legacy projects). */
    default java.util.Optional<String> containment(String projectId) {
        return java.util.Optional.empty();
    }

    /**
     * Records which of this project's containment features <b>fragment</b> — start a new partition rather than
     * continuing their owner's — comma-separated, in the same syntax as {@link #setContainment}.
     *
     * <h2>The other half of a declaration the server already half-had</h2>
     * {@link #setContainment} exists because the server cannot ask a metamodel which references are containment:
     * the metamodel is opaque bytes by design, so the client derives the set and publishes it. Partitioning needs
     * one more fact from the same place — which of those features cut — and it needs it for the same reason and
     * on the same terms. `TesseraPartitioningStrategy` already derives it client-side from Ecore annotations.
     *
     * <p>With both, the server can build a {@code ContainmentFragmentingStrategy} without knowing what a
     * metamodel is, which is what lets an assignment be computed where a snapshot is stored.
     *
     * <p>Stored opaquely, split on commas where the policy is built and never interpreted otherwise. {@code null}
     * clears it. Default: a no-op, so a provider that does not store declarations simply never offers one and the
     * snapshot is written with no partitioning rather than a wrong one.
     */
    default void setFragmenting(String projectId, String fragmentingFeatures) {
    }

    /** The project's published fragmenting features, or empty when none were published. */
    default java.util.Optional<String> fragmenting(String projectId) {
        return java.util.Optional.empty();
    }

    /**
     * Both halves of a project's declaration, as one value — so that a reader cannot hold a containment set from
     * after a publish beside a fragmenting set from before it.
     *
     * @param containmentFeatures the features holding parent→child edges, comma-separated, never blank
     * @param fragmentingFeatures which of those features cut, comma-separated, never blank
     */
    record Declaration(String containmentFeatures, String fragmentingFeatures) {
    }

    /**
     * Publishes <b>both</b> halves of the declaration, as one change — the write side of partition-scoped reads
     * and the only way to publish the fragmenting half.
     *
     * <h2>Why this exists rather than two calls</h2>
     *
     * {@link #setContainment} and {@link #setFragmenting} are separate writes, and a declaration is not: a
     * reader between them observes a pair that was never published. The consequence is not a wrong answer but a
     * <b>permanent silent one</b> — {@code assignmentFor} stamps a new snapshot with a fingerprint of whatever
     * pair it read, so a torn commit stores membership under a fingerprint no reader can ever match, and every
     * scoped read of that version declines for the life of the version with nothing to distinguish it from a
     * project that declared no cut.
     *
     * <p>So the tear is removed rather than tested. A store that can write both columns at once overrides this
     * and does; the default below is two calls, for a provider that has no way to be atomic, and is honest about
     * being the unsafe shape rather than pretending otherwise.
     *
     * <p>Either half may be {@code null} to clear it, and clearing either clears the declaration as far as
     * {@link #declaration} is concerned — one half cannot name a cut.
     */
    default void setDeclaration(String projectId, String containmentFeatures, String fragmentingFeatures) {
        setContainment(projectId, containmentFeatures);
        setFragmenting(projectId, fragmentingFeatures);
    }

    /**
     * This project's declaration, or empty unless it has published <b>both</b> halves — read as one value for
     * {@link #setDeclaration}'s reason, from the other side.
     *
     * <p>Both halves or none, because one half cannot name a cut: containment alone says what holds a partition
     * together and nothing about where one ends.
     *
     * <p>The default composes the two accessors and is therefore the torn shape; a store that can read both
     * columns in one statement overrides it. An atomic write alone does not make a reader safe — two reads still
     * straddle the commit.
     */
    default java.util.Optional<Declaration> declaration(String projectId) {
        String containmentFeatures = containment(projectId).filter(v -> !v.isBlank()).orElse(null);
        String fragmentingFeatures = fragmenting(projectId).filter(v -> !v.isBlank()).orElse(null);
        return containmentFeatures == null || fragmentingFeatures == null
                ? java.util.Optional.empty()
                : java.util.Optional.of(new Declaration(containmentFeatures, fragmentingFeatures));
    }

    /**
     * This project's current declaration as a fingerprint, or empty unless it has published <b>both</b> halves —
     * the value a reader passes to {@code SnapshotIndex.partitioningUnder} to decide whether a stored
     * partitioning still means anything.
     *
     * <p>Derived here rather than by each caller, and through {@code CurrentPartitioning.fingerprintOf} rather
     * than spelled, for the reason that method gives: a second spelling would match no stored fingerprint, so
     * every snapshot would read as stale and every partition-scoped read would silently fall back to a
     * whole-project one with nothing failing.
     *
     * <p>Over {@link #declaration} and not over the two accessors, so that the fingerprint a reader compares is
     * assembled from one observation of the project.
     */
    default java.util.Optional<String> declarationFingerprint(String projectId) {
        return declaration(projectId).map(d -> com.humanfactor.emf.repository.server.codec.CurrentPartitioning
                .fingerprintOf(d.containmentFeatures(), d.fragmentingFeatures()));
    }

    /** The project's recorded content-type (ADR 0014), or empty when none was recorded (legacy / EMF-only projects). */
    default java.util.Optional<String> contentType(String projectId) {
        return java.util.Optional.empty();
    }

    /**
     * Records the project's metamodel <b>content</b> (Option B(i); metamodel distribution) — the {@code .ecore} bytes
     * of the schema the model conforms to — stored <b>opaquely</b>: the server never parses or executes it, preserving
     * the metamodel-agnostic invariant (ADR 0004/0008). A client that lacks the metamodel can fetch it (see
     * {@link #metamodelContent}) and dynamically register it on checkout. {@code null} clears it. Default: a no-op.
     */
    default void setMetamodelContent(String projectId, byte[] ecore) {
    }

    /** The project's recorded metamodel content (Option B(i)) as opaque {@code .ecore} bytes, or empty when none. */
    default java.util.Optional<byte[]> metamodelContent(String projectId) {
        return java.util.Optional.empty();
    }

    /**
     * Records that a version's state has been <b>proven conformant</b>, with the proof of what established it
     * (ADR 0019 slice 4) — one per project, replacing any previous.
     *
     * <p>This is the marker the incremental-validation contract rests on: the server may validate only a
     * change's affected closure exactly when it can vouch for the base the change applied to. Held in heap it
     * was lost on restart and invisible to every other node, so the <em>first</em> commit to every project after
     * every bounce, and most commits on a second node, paid a full validation of the whole model.
     *
     * <p><b>A provider that does not implement this is not wrong, only slower</b>, and that is why this is a
     * no-op default rather than an abstract method: an unstored watermark reads back empty, which falls to full
     * validation, which is always correct. The failure mode of the pair is in one direction only.
     *
     * <p>Called inside the per-project commit critical section, so writes to one project are serialized. A
     * write that fails must not fail the commit — see {@code RepositoryService.auditConformance}.
     */
    default void setConformanceWatermark(String projectId, String versionId, String proof) {
    }

    /**
     * The project's conformance watermark as {@code [versionId, proof]}, or empty when none is recorded (or when
     * this provider does not store one). Both halves are opaque strings here: the server compares them and never
     * parses them, so the storage layer needs no notion of what a proof means.
     */
    default java.util.Optional<String[]> conformanceWatermark(String projectId) {
        return java.util.Optional.empty();
    }

    /**
     * Discards a project's conformance watermark, so the next governed commit validates fully and re-establishes
     * it. The operator lever for the one staleness a stored proof cannot detect — a validator upgraded in place
     * whose provenance did not change (see {@code ConformanceWatermark}).
     */
    default void clearConformanceWatermark(String projectId) {
    }

    /**
     * Puts a metamodel into the <b>server-wide catalog</b> (Option B(ii); metamodel distribution) — keyed by namespace
     * URI, <b>content-addressed</b> so identical {@code .ecore} bytes are stored once no matter how many projects share
     * the metamodel. Stored opaquely (never parsed server-side), preserving the metamodel-agnostic invariant. Returns
     * the content hash. Default: a no-op returning the empty string.
     */
    default String putCatalogMetamodel(String nsUri, byte[] ecore) {
        return "";
    }

    /** The catalog metamodel for {@code nsUri} (Option B(ii)) as opaque {@code .ecore} bytes, or empty when absent. */
    default java.util.Optional<byte[]> catalogMetamodel(String nsUri) {
        return java.util.Optional.empty();
    }

    /** The content hash recorded for {@code nsUri} in the catalog (Option B(ii)), or empty when absent. */
    default java.util.Optional<String> catalogMetamodelHash(String nsUri) {
        return java.util.Optional.empty();
    }

    /** The namespace URIs present in the server-wide catalog (Option B(ii)). */
    default java.util.Set<String> catalogNsUris() {
        return java.util.Set.of();
    }

    /**
     * Garbage-collects the server-wide catalog (Option B(ii)): drops catalog entries whose nsURI is <b>not</b> in
     * {@code referencedNsUris}, then reclaims any content-addressed blob no surviving entry still points to (a blob may
     * be shared by several nsURIs, so it is freed only when the last reference is gone). Returns the number of blobs
     * reclaimed. Default: a no-op returning 0.
     */
    default int retainCatalogMetamodels(java.util.Set<String> referencedNsUris) {
        return 0;
    }
}
