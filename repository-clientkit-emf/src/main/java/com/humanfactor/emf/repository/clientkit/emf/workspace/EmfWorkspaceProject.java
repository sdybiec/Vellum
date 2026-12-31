package com.humanfactor.emf.repository.clientkit.emf.workspace;

import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.client.workspace.directory.FolderDeletePolicy;
import com.humanfactor.emf.repository.client.workspace.directory.DirectoryFacade;
import com.humanfactor.emf.repository.client.workspace.directory.DirectoryCollisionException;
import com.humanfactor.emf.repository.client.workspace.directory.DirNode;
import com.humanfactor.emf.repository.client.workspace.directory.AutoRename;
import com.humanfactor.emf.repository.api.CheckoutResult;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.client.ConflictPreview;
import com.humanfactor.emf.repository.client.PendingLog;
import com.humanfactor.emf.repository.client.PendingLogHeader;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.client.SynchronizationController;
import com.humanfactor.emf.repository.client.SyncResults.CommitResult;
import com.humanfactor.emf.repository.client.SyncResults.SyncResult;
import com.humanfactor.emf.repository.client.SyncResults.UpdateResult;
import com.humanfactor.emf.repository.api.LockUnavailableException;
import com.humanfactor.emf.repository.client.workspace.SyncNotConvergedException;
import com.humanfactor.emf.repository.client.workspace.SyncRetry;
import com.humanfactor.emf.repository.client.workspace.WorkspaceProject;
import com.humanfactor.emf.repository.client.progress.Cancellation;
import com.humanfactor.emf.repository.client.progress.ProgressSink;
import com.humanfactor.emf.repository.progress.WorkCounter;
import com.humanfactor.emf.repository.client.workspace.ServerConnection;
import com.humanfactor.emf.repository.client.health.TransportFailures;
import com.humanfactor.emf.repository.clientkit.emf.EmfConflict;
import com.humanfactor.emf.repository.clientkit.emf.EmfProject;
import com.humanfactor.emf.repository.clientkit.emf.EmfModelMapper;
import com.humanfactor.emf.repository.client.ChangeRecorder;
import com.humanfactor.emf.repository.clientkit.emf.NotificationChangeRecorder;
import com.humanfactor.emf.repository.merge.AbortOnHardConflictPolicy;
import com.humanfactor.emf.repository.merge.Decision;
import com.humanfactor.emf.repository.merge.HeadlessMergePolicy;
import com.humanfactor.emf.repository.merge.MergeChoice;
import com.humanfactor.emf.repository.merge.MergeResult;
import com.humanfactor.emf.repository.clientkit.emf.EmfProjectWithFiles;
import com.humanfactor.emf.repository.clientkit.emf.EmfTypeNames;
import com.humanfactor.emf.repository.clientkit.files.FileNodeStore;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.transport.WireCodec;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.FeatureTouch;
import com.humanfactor.emf.repository.protocol.CommitToken;
import com.humanfactor.emf.repository.version.VersionId;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.emf.ecore.xmi.XMIResource;

import org.eclipse.emf.ecore.xmi.XMLResource;

import com.humanfactor.emf.repository.client.BranchChanges;
import com.humanfactor.emf.repository.client.AlwaysConflictDetection;
import com.humanfactor.emf.repository.client.workspace.BranchFetch;
import com.humanfactor.emf.repository.operation.StateChanges;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The EMF-flavored project handle (golden-paths design note §Option 2): the same task-shaped verbs as the neutral
 * {@code WorkspaceProject}, one binding down — {@link #edit(Consumer)} hands the developer a live EMF
 * {@link XMIResource} / {@link EObject} graph, and every incoming-applying verb ({@link #update()},
 * {@link #resolve(HeadlessMergePolicy)}, {@link #sync(String)}, and the rebase step of {@link #push(String)})
 * manages the notification-recorder lifecycle for you, so the suspend-around-apply footgun cannot fire.
 *
 * <pre>{@code
 * EmfWorkspaceProject p = EmfWorkspace.of(conn).checkout("library", extlibPackage);
 * p.edit(res -> ((Book) res.getEObject("b0")).setTitle("…"));   // ordinary EMF; recorded automatically
 * p.push("retitle");                                            // commit-with-rebase, recorder managed
 * p.update();                                                   // recorder suspended around the apply
 * }</pre>
 *
 * <p>This promotes the sample's hand-rolled {@code Librarian} — the checkout → write-through {@code EmfProject} →
 * {@code NotificationChangeRecorder} → {@code SynchronizationController} wiring, plus the suspend dance — to a
 * first-class type. The neutral/EMF split is layered, not collapsed: this sits above {@code repository-client}'s
 * neutral handle and the EMF mapper, mirroring {@code vellum-sdk} / {@code vellum-sdk-emf}.
 */
public final class EmfWorkspaceProject implements AutoCloseable {

    /** The safe default: abort the merge on a hard conflict rather than silently choosing a side. */
    public static final HeadlessMergePolicy DEFAULT_MERGE_POLICY = new AbortOnHardConflictPolicy();


    private final String projectId;
    private final XMIResource resource;
    private final EPackage metamodel;
    private final EmfModelMapper mapper;
    private final RecorderManagedController managed;
    private final ProjectSpace space;
    private final String clientId;
    private final Clock clock;
    /** The server this handle syncs with, asked for the history chain a {@link #keep} records. */
    private final com.humanfactor.emf.repository.api.RepositoryEndpoint server;
    /**
     * The digest the server stored with the project's first version, once asked for: it never changes, so a
     * {@link #keepWithPending} made while the server cannot be reached still records the copy's history.
     */
    private String rootDigest;
    /**
     * The history a copy {@linkplain #resume resumed} while the server could not be reached says it was kept from,
     * until the server has confirmed it; null once confirmed, and for every other handle. While it is set, every
     * sync verb asks the server first ({@link #confirmKeptHistory}), because the copy's version alone does not
     * say it is this server's version (see {@link #historyDiffers}).
     */
    private String unconfirmedLineage;
    /** The File nodes beside the model ({@link EmfProjectWithFiles}); a kept copy keeps them in a file of its own. */
    private final InMemoryProject files;
    /** How {@link #share(String)} publishes a local project; the endpoint above serves everything else. */
    private ServerConnection connection;
    private EmfProjectWithFiles live;
    private LiveModels models; // null ⇒ one model, in one resource
    private String declaredMetamodelId;
    private EmfTypeNames names; // what the project calls the classes of its models' metamodels

    private EmfWorkspaceProject(String projectId, XMIResource resource, EPackage metamodel, EmfModelMapper mapper,
                                RecorderManagedController managed, ProjectSpace space, String clientId, Clock clock,
                                com.humanfactor.emf.repository.api.RepositoryEndpoint server,
                                InMemoryProject files) {
        this.server = server;
        this.files = files;
        this.projectId = projectId;
        this.resource = resource;
        this.metamodel = metamodel;
        this.mapper = mapper;
        this.managed = managed;
        this.space = space;
        this.clientId = clientId;
        this.clock = clock;
    }

    // --- construction (promoted from the sample's Librarian) --------------------------------------------------

    /**
     * Check out a project's head and wire the whole EMF spine over it: a write-through {@link EmfProject} on a live
     * {@link XMIResource}, a {@link NotificationChangeRecorder} whose lifecycle is managed, and a
     * {@link SynchronizationController}. Edits made through {@link #edit(Consumer)} thereafter are recorded
     * automatically.
     */
    static EmfWorkspaceProject checkout(ServerConnection conn, String projectId, EPackage metamodel,
                                        String resourceName, String clientId, Clock clock,
                                        Function<XMIResource, ChangeRecorder> recording,
                                        String declaredMetamodelId) {
        return checkout(conn, projectId, metamodel, resourceName, clientId, clock, recording,
                declaredMetamodelId, ProgressSink.NONE);
    }

    /**
     * {@link #checkout}, reporting both phases of the wait to {@code progress} (S-09, T-14.45).
     *
     * <p>Two tasks, because the wait is two costs with a handover between them and one bar across both would
     * stall where the first ends. S-09's split on a 40,000-track project: the decode inside Vellum is 53–72% of
     * the samples and the EMF materialisation 26–45%.
     *
     * <p>{@code done()} from a {@code finally} on each, as {@code ProgressSink} requires — a checkout that
     * throws half-way must not leave a bar running.
     */
    static EmfWorkspaceProject checkout(ServerConnection conn, String projectId, EPackage metamodel,
                                        String resourceName, String clientId, Clock clock,
                                        Function<XMIResource, ChangeRecorder> recording,
                                        String declaredMetamodelId, ProgressSink progress) {
        ProgressSink sink = ProgressSink.guarded(progress);
        // The element count the decode reads out of the blob, kept for the second phase. Project exposes
        // elementIds() and no size(), so the alternative was walking a quarter of a million ids to produce a
        // number phase one had already been told -- a pre-walk whose only output is a denominator. UNKNOWN
        // stands until the decode states it, which over HTTP it never does.
        int[] elements = {ProgressSink.UNKNOWN};
        WorkCounter decoding = ProgressSink.counting("Reading the project", sink);
        CheckoutResult co;
        try {
            co = conn.checkout(projectId, new WorkCounter() {
                @Override
                public void expecting(int units) {
                    elements[0] = units;
                    decoding.expecting(units);
                }

                @Override
                public void worked(int units) {
                    decoding.worked(units);
                }
            });
        } finally {
            sink.done();
        }
        return build(conn, projectId, co.project(), co.version(), metamodel, resourceName, clientId, clock,
                recording, declaredMetamodelId, sink, elements[0]);
    }

    /** Publish a seed project, then wire the EMF spine over it at the shared root version. */
    static EmfWorkspaceProject share(ServerConnection conn, String projectId, Project seed, EPackage metamodel,
                                     String message, String resourceName, String clientId, Clock clock,
                                     Function<XMIResource, ChangeRecorder> recording,
                                     String declaredMetamodelId) {
        return share(conn, projectId, seed, metamodel, message, resourceName, clientId, clock, recording,
                declaredMetamodelId, ProgressSink.NONE, Cancellation.NONE);
    }

    /**
     * {@link #share}, reporting both phases of the wait to {@code progress} — the publish-side counterpart of
     * {@link #checkout}'s two tasks.
     *
     * <h2>Two costs again, and the same handover</h2>
     *
     * A share pays the encode of the whole project graph and then the EMF materialisation over the same graph.
     * The second phase was <b>already instrumented</b> — {@code build} begins "Building the model" against an
     * element total — and this method used to hand it {@code ProgressSink.NONE} and
     * {@code ProgressSink.UNKNOWN}, so a publish of a quarter-million-element project reported nothing while the
     * identical work on the checkout path reported twice. Wiring the sink through was most of the gap; the
     * encode is the new half.
     *
     * <h2>How phase two gets a real total out of a phase one that states none</h2>
     *
     * {@code WireCodec.encodeProject} refuses a pre-walk for a denominator, so phase one is honestly
     * indeterminate. But the counter is told {@code worked(1)} per element, so <b>tallying what it is told
     * yields the element count by the time the share returns</b> — and that is the total phase two needs. The
     * checkout path reaches the same place from the other direction, taking the number the decode states in
     * {@code expecting}. Neither walks the ids to produce it.
     *
     * <p>{@code done()} from a {@code finally}, as {@code ProgressSink} requires: a share that throws half-way
     * must not leave a bar running.
     */
    static EmfWorkspaceProject share(ServerConnection conn, String projectId, Project seed, EPackage metamodel,
                                     String message, String resourceName, String clientId, Clock clock,
                                     Function<XMIResource, ChangeRecorder> recording,
                                     String declaredMetamodelId, ProgressSink progress, Cancellation stop) {
        ProgressSink sink = ProgressSink.guarded(progress);
        WorkCounter encoding = ProgressSink.counting("Publishing the project", sink);
        int[] encoded = {0};
        VersionId root;
        try {
            // The declared id, if any, is recorded with the project, so the commits this handle declares it with
            // are checked against what the project was shared under (ServerConnection's six-argument share).
            root = conn.share(projectId, seed, new LogMessage(clientId, clock.instant(), message),
                    declaredMetamodelId, new WorkCounter() {
                        @Override
                        public void expecting(int units) {
                            encoding.expecting(units);
                        }

                        @Override
                        public void worked(int units) {
                            encoded[0] += units;
                            encoding.worked(units);
                        }
                    }, stop);
        } finally {
            sink.done();
        }
        // Zero means the binding reported nothing -- the in-process one, which cannot see the encode -- and
        // UNKNOWN is then the honest total for phase two rather than a bar that is instantly complete.
        return build(conn, projectId, seed, root, metamodel, resourceName, clientId, clock, recording,
                declaredMetamodelId, sink, encoded[0] == 0 ? ProgressSink.UNKNOWN : encoded[0]);
    }

    /**
     * A local project: {@code seed} as an EMF model the server does not hold, with no version and nothing pending.
     * It edits, keeps and resumes without the server; {@link #share(String)} publishes it, and until then the verbs
     * that need a server version (commit, push, update, sync, conflicts) refuse it.
     */
    static EmfWorkspaceProject local(ServerConnection conn, String projectId, Project seed, EPackage metamodel,
                                     String resourceName, String clientId, Clock clock,
                                     Function<XMIResource, ChangeRecorder> recording, String declaredMetamodelId) {
        return build(conn, projectId, seed, null, metamodel, resourceName, clientId, clock, recording,
                declaredMetamodelId, ProgressSink.NONE, ProgressSink.UNKNOWN);
    }

    static EmfWorkspaceProject build(ServerConnection conn, String projectId, Project base, VersionId version,
                                             EPackage metamodel, String resourceName, String clientId, Clock clock,
                                             Function<XMIResource, ChangeRecorder> recording,
                                             String declaredMetamodelId, ProgressSink progress,
                                             int elementTotal) {
        EmfModelMapper mapper = new EmfModelMapper();
        ResourceSet resourceSet = resourceSetFor(mapper, metamodel, recording);
        boolean several = recording instanceof RecordingEachModel;
        // Populate the write-through resource from the checkout BEFORE the recorder is installed, so the initial
        // load is not mistaken for local edits.
        //
        // The second of the two phases a checkout waits on, and the one that is EMF's rather than Vellum's:
        // S-09 attributed 26-45% of the samples here (EMF core lists, resolve, this metamodel's factory, XMI).
        // The denominator is the project's own element count, which is in hand -- `base` is decoded by now --
        // so this bar has a real total rather than UNKNOWN. Its own task, because the decode's is finished.
        progress.begin("Building the model", elementTotal);
        // The File nodes go beside the model, not into it: no metamodel defines them (EmfProjectWithFiles).
        InMemoryProject files = several ? EmfProjectWithFiles.takeBeside(base, metamodel, resourceSet) : takeFiles(base);
        XMIResource resource;
        try {
            resource = mapper.toResource(base, metamodel, resourceSet, URI.createURI(resourceName));
        } finally {
            progress.done();
        }
        return wire(conn, projectId, resource, mapper, version, metamodel, clientId, clock, recording,
                declaredMetamodelId, files);
    }

    /** Moves {@code project}'s File nodes into a store of their own, and returns it. */
    static InMemoryProject takeFiles(Project project) {
        InMemoryProject files = new InMemoryProject();
        List<ModelElementId> ids = new java.util.ArrayList<>();
        for (ModelElementId id : project.elementIds()) {
            if (EmfProjectWithFiles.isFileId(id)) {
                ids.add(id);
            }
        }
        for (ModelElementId id : ids) {
            files.addElement(project.elementForReading(id).deepCopy());
            project.removeElement(id);
        }
        return files;
    }

    /**
     * The spine over a resource that already holds the project at {@code version}: the write-through
     * {@link EmfProject}, the recorder and the controller. A checkout reaches it with the resource it has just
     * materialised and {@link #resume} with the one it has just read back from a kept copy; the recorder is built
     * and installed here in both, after the resource is populated, so neither load is mistaken for local edits.
     */
    private static EmfWorkspaceProject wire(ServerConnection conn, String projectId, XMIResource resource,
                                            EmfModelMapper mapper, VersionId version, EPackage metamodel,
                                            String clientId, Clock clock,
                                            Function<XMIResource, ChangeRecorder> recording,
                                            String declaredMetamodelId, InMemoryProject files) {
        EmfProjectWithFiles project = recording instanceof RecordingEachModel
                ? EmfProjectWithFiles.ofSeveralModels(resource, metamodel, files)
                : new EmfProjectWithFiles(new EmfProject(resource, metamodel), files);
        ProjectSpace space = new ProjectSpace(projectId, project, version);
        // Built here, where the resource is populated and the recorder is not yet installed — the ordering the
        // comment above protects. EmfWorkspace.recordedBy is what varies this; the default is the flat one.
        LiveModels models = recording instanceof RecordingEachModel
                ? new LiveModels(project, resource, recording) : null;
        ChangeRecorder recorder = models == null ? recording.apply(resource) : models.recorder();
        // The opposite overlay on the merge, from the metamodel this workspace was built with: two actors
        // forcing one single-valued opposite endpoint to different owners is a contradiction neither operation
        // names. On the merger only — see SynchronizationController.withMergeOpposites for why that is sound
        // against this controller's gate and refused against any other.
        SynchronizationController controller = new SynchronizationController(conn.endpoint(), space, conn.branch(),
                new AlwaysConflictDetection(), "local")
                .withMergeOpposites(mapper.singleValuedReferenceFeatures(everyMetamodel(metamodel, recording)))
                // Null unless EmfWorkspace.declaring was used, and null is contractually "declares nothing".
                .withDeclaredMetamodel(declaredMetamodelId);
        RecorderManagedController managed = new RecorderManagedController(recorder, controller); // installs the recorder
        EmfWorkspaceProject handle = new EmfWorkspaceProject(projectId, resource, metamodel, mapper, managed, space,
                clientId, clock, conn.endpoint(), files);
        handle.connection = conn;
        handle.live = project;
        handle.models = models;
        handle.names = namesFor(metamodel, recording);
        if (models != null) {
            models.follow(space, managed);
        }
        handle.declaredMetamodelId = declaredMetamodelId;
        // Asked now, while the server has just answered, so that a keepWithPending made after it stops answering
        // still records the copy's history (see rootDigest). Best effort: lineageAt asks again if this fails.
        handle.rememberHistory();
        return handle;
    }

    // --- keeping a copy, and resuming from it -----------------------------------------------------------

    /**
     * Saves this handle's model to {@code file}, so that a later session can {@link #resume} from it rather than
     * check the whole project out again.
     *
     * <h2>What it is for</h2>
     * A desktop client re-opens the same project at every launch, and nearly always nothing else changed it in
     * between. A checkout pays for the whole project every time: the server's decode and the EMF materialisation,
     * linear in elements (S-09: 14.9 s for 628,146 elements at 0.2.3). Reading this file back costs the EMF load
     * alone, and {@link #resume} then asks the server only for what was committed since {@link #baseVersion()}.
     *
     * <h2>Only a clean handle keeps</h2>
     * The copy stands for the project <em>at {@link #baseVersion()}</em>, and a handle with pending operations is
     * not that: its model holds edits the server has not seen, and a resume would start from them as though they
     * were committed. So a dirty handle is refused rather than saved; commit or push first.
     *
     * <p>XMI and not EMF's binary format, because the element ids are the resource's own ids and only XMI carries
     * them: a copy read back without them would index nothing. Written to a sibling file and moved over the old
     * one, so a session that dies while saving leaves the previous copy whole rather than half of a new one.
     *
     * @return what {@link #resume} needs: the project, the version the copy holds, and where it is
     * @throws IllegalStateException when this handle has uncommitted operations
     */
    public KeptCopy keep(Path file) {
        Objects.requireNonNull(file, "file");
        if (!isShared()) {
            return keepLocal(file);
        }
        if (dirty()) {
            throw new IllegalStateException("A copy is kept only of a handle with nothing uncommitted: "
                    + projectId + " has pending operations at " + baseVersion().value()
                    + ", and a copy of it would stand for a version that does not hold them. Commit or push first.");
        }
        Path whole = file.toAbsolutePath();
        try {
            Written written = writePartial(whole);
            Path filesKept = keepFiles(whole, written.digest());
            Files.move(written.partial(), whole, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            // After the move, never before: until then the copy in place may be one kept with pending operations,
            // and its batch is what makes it safe to resume. Once this clean copy is in place no batch matches it.
            deletePendingBeside(whole, null);
            deleteBeside(whole, FILES_INFIX, filesKept);
        } catch (IOException failed) {
            throw new UncheckedIOException("Could not keep a copy of " + projectId + " at " + whole, failed);
        }
        return new KeptCopy(projectId, baseVersion(), whole, lineageAt(baseVersion()), branch());
    }

    /**
     * Saves this handle's model to {@code file} with whatever it has not committed, so that a later session can
     * {@link #resume} from it with those operations still pending: what an offline client's Save is, where
     * {@link #keep} is a clean close.
     *
     * <h2>What is written</h2>
     * The model as it stands, uncommitted operations and all, to {@code file}; and beside it, in a directory named
     * after the SHA-256 digest of that file, the pending batch with the base version it is expressed against and
     * any commit token in flight ({@link PendingLog}). The copy and the batch are one thing: the model already
     * holds the batch's effects, so a resume installs the batch without applying it
     * ({@link ProjectSpace#restorePending}), and the next commit sends it.
     *
     * <h2>Why the directory is named after the copy</h2>
     * Two files cannot be replaced in one step, and a copy paired with the wrong batch is the one failure here that
     * is silent: a model holding operations no batch names would be resumed as committed, and those edits would
     * never reach the server. So the batch is written first, under the name of the copy it belongs to, and the copy
     * is moved into place after it. A session that dies at any point leaves either the previous copy with its own
     * batch, or this one with this one; a resume pairs a copy only with the batch named after it, and treats a copy
     * with none as clean, which every copy {@link #keep} writes is.
     *
     * <h2>Without the server</h2>
     * The batch is the offline client's only copy of its work, so this does not need the server: the history it
     * records is the one this handle already knows, and the project's first digest is remembered from the last
     * time the server was asked. A handle that has never reached the server records none, and a resume then checks
     * the project out instead of trusting the copy (the batch stays on disk).
     *
     * <p>A handle with nothing uncommitted keeps exactly as {@link #keep} does.
     *
     * @return what {@link #resume} needs: the project, the base version the batch is expressed against, and where
     *         the copy is
     */
    public KeptCopy keepWithPending(Path file) {
        Objects.requireNonNull(file, "file");
        if (!isShared()) {
            return keepLocal(file);
        }
        if (!dirty()) {
            return keep(file);
        }
        Path whole = file.toAbsolutePath();
        VersionId base = baseVersion();
        try {
            Written written = writePartial(whole);
            Path batch = pendingBeside(whole, written.digest());
            deleteTree(batch);
            PendingLog log = PendingLog.inDirectory(batch);
            try {
                CommitToken token = space.commitToken();
                log.rebase(List.copyOf(space.pendingOperations()), projectId, base,
                        token == null ? null : token.value(), space.mergedFrom());
            } finally {
                log.close();
            }
            Path filesKept = keepFiles(whole, written.digest());
            Files.move(written.partial(), whole, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            deletePendingBeside(whole, batch);
            deleteBeside(whole, FILES_INFIX, filesKept);
        } catch (IOException failed) {
            throw new UncheckedIOException("Could not keep a copy of " + projectId + " at " + whole, failed);
        }
        return new KeptCopy(projectId, base, whole, lineageAt(base), branch());
    }

    /**
     * {@link #keep} of a local project ({@link EmfWorkspace#createLocal}): the copy is the whole project, so it is
     * written with no version, no history and no batch, and the operations recorded since the last keep are dropped,
     * because there is no base they could be sent against: {@link #share(String)} publishes the model as it stands.
     */
    private KeptCopy keepLocal(Path file) {
        Path whole = file.toAbsolutePath();
        try {
            Written written = writePartial(whole);
            Path filesKept = keepFiles(whole, written.digest());
            Files.move(written.partial(), whole, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            deletePendingBeside(whole, null);
            deleteBeside(whole, FILES_INFIX, filesKept);
        } catch (IOException failed) {
            throw new UncheckedIOException("Could not keep a copy of " + projectId + " at " + whole, failed);
        }
        space.clearPending();
        return new KeptCopy(projectId, null, whole, null);
    }

    /** The model, written next to {@code whole} for a move over it, and the SHA-256 digest of what was written. */
    private record Written(Path partial, String digest) {
    }

    private Written writePartial(Path whole) throws IOException {
        Path partial = whole.resolveSibling(whole.getFileName() + ".part");
        if (whole.getParent() != null) {
            Files.createDirectories(whole.getParent());
        }
        MessageDigest sha = sha256();
        try (OutputStream out = new DigestOutputStream(Files.newOutputStream(partial), sha)) {
            if (models == null) {
                resource.save(out, Map.of(XMLResource.OPTION_ENCODING, "UTF-8"));
            } else {
                // The whole project in one file, tree included: one XMI file per model would name the others' elements
                // by their files, and would need all of them switched to together.
                WireCodec.writeProjectStream(space.project(), out);
            }
        }
        return new Written(partial, HexFormat.of().formatHex(sha.digest()));
    }

    /** The name the uncommitted operations kept with the copy at {@code whole} have when its digest is {@code digest}. */
    /** The infix of the file beside a kept copy that holds its File nodes, named like the pending batch. */
    static final String FILES_INFIX = ".files-";

    static Path filesBeside(Path whole, String digest) {
        return whole.resolveSibling(whole.getFileName() + FILES_INFIX + digest);
    }

    /**
     * Writes the File nodes beside the copy whose model has {@code digest}, so they pair with that model alone, as
     * its pending batch does. Written before the copy is moved into place, like the batch; null when there are none.
     */
    private Path keepFiles(Path whole, String digest) throws IOException {
        if (models != null || !files.elementIds().iterator().hasNext()) {
            return null;
        }
        Path target = filesBeside(whole, digest);
        Path partial = target.resolveSibling(target.getFileName() + ".part");
        try (OutputStream out = Files.newOutputStream(partial)) {
            WireCodec.writeProjectStream(files, out);
        }
        Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return target;
    }

    /** The File nodes kept beside the copy whose model has {@code digest}, or none. */
    private static InMemoryProject keptFiles(Path whole, String digest) throws IOException {
        InMemoryProject files = new InMemoryProject();
        Path kept = filesBeside(whole, digest);
        if (Files.isRegularFile(kept)) {
            Project read;
            try (InputStream in = Files.newInputStream(kept)) {
                read = WireCodec.readProjectStream(in);
            }
            for (ModelElementId id : read.elementIds()) {
                files.addElement(read.elementForReading(id).deepCopy());
            }
        }
        return files;
    }

    /** Deletes every file beside {@code whole} named with {@code infix}, except {@code keep}. */
    private static void deleteBeside(Path whole, String infix, Path keep) throws IOException {
        Path folder = whole.getParent();
        if (folder == null || !Files.isDirectory(folder)) {
            return;
        }
        String prefix = whole.getFileName() + infix;
        try (Stream<Path> siblings = Files.list(folder)) {
            for (Path sibling : (Iterable<Path>) siblings::iterator) {
                if (sibling.getFileName().toString().startsWith(prefix) && !sibling.equals(keep)) {
                    deleteTree(sibling);
                }
            }
        }
    }

    static Path pendingBeside(Path whole, String digest) {
        return whole.resolveSibling(whole.getFileName() + ".pending-" + digest);
    }

    /** Deletes every batch kept beside {@code whole}, except {@code keep}. */
    private static void deletePendingBeside(Path whole, Path keep) throws IOException {
        Path folder = whole.getParent();
        if (folder == null || !Files.isDirectory(folder)) {
            return;
        }
        String prefix = whole.getFileName() + ".pending-";
        try (Stream<Path> siblings = Files.list(folder)) {
            for (Path sibling : (Iterable<Path>) siblings::iterator) {
                if (sibling.getFileName().toString().startsWith(prefix) && !sibling.equals(keep)) {
                    deleteTree(sibling);
                }
            }
        }
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> all = Files.walk(dir)) {
            for (Path path : (Iterable<Path>) all.sorted(java.util.Comparator.reverseOrder())::iterator) {
                Files.delete(path);
            }
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException absent) {
            throw new IllegalStateException("every Java runtime has SHA-256", absent);
        }
    }

    /** The SHA-256 digest of {@code file}, as {@link #writePartial} names it. */
    private static String digestOf(Path file) throws IOException {
        MessageDigest sha = sha256();
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
                sha.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(sha.digest());
    }

    /**
     * The first version of every project: {@code VersioningEngine.createProject} names it {@code v0} and stores
     * the digest of the state it was created with.
     */
    private static final VersionId ROOT = VersionId.of("v0");

    /**
     * What names the history this handle's {@code version} belongs to, or null when the server cannot say.
     *
     * <p>Version ids are a counter, so a second server, or this one restored from a backup and committed to since,
     * can hold a {@code v13} that is not this copy's {@code v13}. Two stored values tell them apart, and both are
     * reads, never a resolve:
     * <ul>
     *   <li>the digest stored with the project's first version, which is the state it was created with — the
     *       history chain cannot say that, because it folds the operations committed and starts from the same
     *       constant for every project;</li>
     *   <li>the history chain at {@code version}, which folds every operation committed since.</li>
     * </ul>
     * Two histories that agree on both started from the same state and applied the same operations, so a copy of
     * one is a copy of the other.
     */
    private String lineageAt(VersionId version) {
        String chain = space.chainAt(version);
        if (rootDigest == null) {
            try {
                rootDigest = server.storedDigest(projectId, ROOT);
            } catch (RuntimeException cannotSay) {
                // Asked again next time; until then the history is recorded only if this handle already knows it.
            }
        }
        if (rootDigest != null && chain != null) {
            return rootDigest + "|" + chain;
        }
        return lineageOn(server, projectId, version, chain);
    }

    /**
     * {@link #lineageOn} with no chain known, except that a server that could not be reached throws, so that a
     * caller can tell "this server cannot say" from "no server answered".
     */
    private static String lineageOrUnreachable(com.humanfactor.emf.repository.api.RepositoryEndpoint server,
                                               String projectId, VersionId version) {
        try {
            String root = server.storedDigest(projectId, ROOT);
            String chain = server.historyChain(projectId, version);
            return root == null || chain == null ? null : root + "|" + chain;
        } catch (RuntimeException failed) {
            if (TransportFailures.isUnreachable(failed)) {
                throw failed;
            }
            return null;
        }
    }

    /** {@link #lineageAt}, asked of {@code server}, using {@code knownChain} for the chain when there is one. */
    private static String lineageOn(com.humanfactor.emf.repository.api.RepositoryEndpoint server,
                                    String projectId, VersionId version, String knownChain) {
        try {
            String root = server.storedDigest(projectId, ROOT);
            String chain = knownChain != null ? knownChain : server.historyChain(projectId, version);
            return root == null || chain == null ? null : root + "|" + chain;
        } catch (RuntimeException cannotSay) {
            return null;
        }
    }

    /**
     * How a kept copy is read back.
     *
     * <p>A copy's references are written as element ids, and EMF by default resolves each one as it is parsed. A
     * reference to an element further down the file is not registered yet, so the lookup falls back to a walk of
     * everything read so far, which makes the load quadratic: measured, a 32 MB copy of 125,061 elements took
     * 220 s that way and 0.9–1.3 s with resolution deferred to the end of the parse, against a 2.9 s checkout
     * of the same project.
     */
    public static final Map<String, Object> KEPT_COPY_LOAD_OPTIONS = Map.of(
            XMLResource.OPTION_DEFER_IDREF_RESOLUTION, Boolean.TRUE);

    /**
     * Opens {@code projectId} from a {@link KeptCopy} and catches it up, or checks it out whole when the copy
     * cannot be used, saying why.
     *
     * <p>The copy is read into a fresh resource, the spine is wired over it at the copy's version exactly as a
     * checkout wires one, and then {@link #update()} brings in what was committed since: the same verb, with the
     * recorder suspended around the apply, that an open handle uses for somebody else's changes. So nothing the
     * server holds is fetched whole, and nothing read from the file is recorded as a local edit.
     *
     * <p>A full checkout instead, with the reason, when the copy is for another project, cannot be read, or holds
     * a version this server cannot continue from — and the decision is made here rather than by the caller,
     * because a caller that cannot tell a good copy from a bad one would have to distrust every one.
     */
    static Resumed resume(ServerConnection conn, String projectId, EPackage metamodel, KeptCopy kept,
                          String resourceName, String clientId, Clock clock,
                          Function<XMIResource, ChangeRecorder> recording, String declaredMetamodelId,
                          ProgressSink progress) {
        Objects.requireNonNull(kept, "kept");
        ProgressSink sink = ProgressSink.guarded(progress);
        if (kept.version() == null) {
            return new Resumed(resumeLocal(conn, projectId, metamodel, kept, resourceName, clientId, clock, recording,
                    declaredMetamodelId, sink), Optional.empty());
        }
        String because;
        boolean offline = false;
        if (!kept.projectId().equals(projectId)) {
            because = "the copy was kept for " + kept.projectId() + ", not " + projectId;
        } else if (!kept.branch().equals(conn.branch())) {
            because = "the copy was kept on " + kept.branch() + ", not " + conn.branch();
        } else {
            // Asked before the copy is read: one call, against a read that is most of a resume.
            try {
                because = historyDiffers(conn, projectId, kept);
            } catch (RuntimeException unreachable) {
                if (!TransportFailures.isUnreachable(unreachable) || kept.lineage() == null) {
                    throw unreachable;
                }
                // Offline: open from the copy, and ask at the first sync instead (confirmKeptHistory).
                offline = true;
                because = null;
            }
        }
        if (because == null) {
            try {
                return new Resumed(fromCopy(conn, projectId, metamodel, kept, resourceName, clientId, clock, recording,
                        declaredMetamodelId, sink, offline), Optional.empty());
            } catch (IOException | RuntimeException unusable) {
                because = "the copy kept at " + kept.file() + " could not be used: " + unusable;
            }
        }
        return new Resumed(checkout(conn, projectId, metamodel, resourceName, clientId, clock, recording,
                declaredMetamodelId, progress), Optional.of(because));
    }

    /**
     * Opens a copy without asking the server anything ({@link EmfWorkspace#openKept}): {@link #resume}'s offline
     * path, chosen by the caller, and with no checkout to fall back to.
     */
    static EmfWorkspaceProject openKept(ServerConnection conn, String projectId, EPackage metamodel, KeptCopy kept,
                                        String resourceName, String clientId, Clock clock,
                                        Function<XMIResource, ChangeRecorder> recording, String declaredMetamodelId,
                                        ProgressSink progress) {
        Objects.requireNonNull(kept, "kept");
        ProgressSink sink = ProgressSink.guarded(progress);
        if (kept.version() == null) {
            return resumeLocal(conn, projectId, metamodel, kept, resourceName, clientId, clock, recording,
                    declaredMetamodelId, sink);
        }
        if (!kept.projectId().equals(projectId)) {
            throw new IllegalArgumentException("The copy was kept for " + kept.projectId() + ", not " + projectId);
        }
        if (!kept.branch().equals(conn.branch())) {
            throw new IllegalArgumentException("The copy of " + projectId + " was kept on " + kept.branch() + ", not "
                    + conn.branch());
        }
        if (kept.lineage() == null) {
            throw new IllegalArgumentException("The copy of " + projectId + " carries no record of its history, so "
                    + "no server could confirm it");
        }
        try {
            return fromCopy(conn, projectId, metamodel, kept, resourceName, clientId, clock, recording,
                    declaredMetamodelId, sink, true);
        } catch (IOException failed) {
            throw new UncheckedIOException("Could not read the copy of " + projectId + " at " + kept.file(), failed);
        }
    }

    /**
     * A handle over a kept copy that records its history, with the operations kept with it pending. When there are
     * none it catches up, unless {@code offline}, where the handle's history is left to be confirmed by its first
     * sync ({@link #confirmKeptHistory}).
     */
    static EmfWorkspaceProject fromCopy(ServerConnection conn, String projectId, EPackage metamodel,
                                                KeptCopy kept, String resourceName, String clientId, Clock clock,
                                                Function<XMIResource, ChangeRecorder> recording,
                                                String declaredMetamodelId, ProgressSink sink, boolean offline)
            throws IOException {
        EmfWorkspaceProject handle = null;
        boolean opened = false;
        try {
            EmfModelMapper mapper = new EmfModelMapper();
            ResourceSet resourceSet = resourceSetFor(mapper, metamodel, recording);
            sink.begin("Reading the copy kept from the last session", ProgressSink.UNKNOWN);
            Copy copy;
            try {
                copy = readCopy(kept, mapper, resourceSet, metamodel, resourceName, recording);
            } finally {
                sink.done();
            }
            XMIResource resource = copy.resource();
            String digest = copy.digest();
            handle = wire(conn, projectId, resource, mapper, kept.version(), metamodel, clientId, clock,
                    recording, declaredMetamodelId, copy.beside());
            // Seeded with the copy's own chain, so an update that verifies history folds from what this copy
            // is rather than from what the server says the version is.
            handle.space.recordHistoryChain(kept.version(),
                    kept.lineage().substring(kept.lineage().indexOf('|') + 1));
            handle.rootDigest = kept.lineage().substring(0, kept.lineage().indexOf('|'));
            if (offline) {
                handle.unconfirmedLineage = kept.lineage();
            }
            Path batch = pendingBeside(kept.file().toAbsolutePath(), digest);
            if (Files.isDirectory(batch)) {
                // Not caught up: the batch is the user's uncommitted work, and an update that met a conflict
                // here would have to be resolved before the user had seen the model. The handle stays at the
                // version the batch is expressed against, and update() or push() brings in the rest.
                handle.restorePending(batch, kept);
            } else if (!offline) {
                // Offline, the handle stays at the copy's version until the server answers.
                handle.update();
            }
            opened = true;
            return handle;
        } finally {
            if (!opened && handle != null) {
                handle.close();
            }
        }
    }

    /**
     * Opens a local project's copy ({@link #keepLocal}) without the server: there is nothing to catch up with, and
     * nothing to check out instead, so a copy that cannot be read fails rather than falls back.
     *
     * @throws IllegalArgumentException when the copy was kept for another project
     * @throws UncheckedIOException     when the copy cannot be read
     */
    private static EmfWorkspaceProject resumeLocal(ServerConnection conn, String projectId, EPackage metamodel,
                                                   KeptCopy kept, String resourceName, String clientId, Clock clock,
                                                   Function<XMIResource, ChangeRecorder> recording,
                                                   String declaredMetamodelId, ProgressSink sink) {
        if (!kept.projectId().equals(projectId)) {
            throw new IllegalArgumentException("The copy was kept for " + kept.projectId() + ", not " + projectId);
        }
        EmfModelMapper mapper = new EmfModelMapper();
        ResourceSet resourceSet = resourceSetFor(mapper, metamodel, recording);
        sink.begin("Reading the copy kept from the last session", ProgressSink.UNKNOWN);
        try {
            Copy copy = readCopy(kept, mapper, resourceSet, metamodel, resourceName, recording);
            return wire(conn, projectId, copy.resource(), mapper, null, metamodel, clientId, clock, recording,
                    declaredMetamodelId, copy.beside());
        } catch (IOException failed) {
            throw new UncheckedIOException("Could not read the copy of " + projectId + " at " + kept.file(), failed);
        } finally {
            sink.done();
        }
    }

    /**
     * Installs the batch {@link #keepWithPending} kept with the copy this handle was just built over: pending again,
     * with its commit token, and not applied, because the copy already holds it.
     */
    private void restorePending(Path batch, KeptCopy kept) {
        PendingLog log = PendingLog.inDirectory(batch);
        List<AbstractOperation> operations;
        PendingLogHeader header;
        try {
            header = log.readHeader();
            operations = log.readAll();
        } finally {
            log.close();
        }
        if (!projectId.equals(header.projectId()) || !kept.version().equals(header.baseVersion())) {
            throw new IllegalStateException("the operations kept with the copy are for " + header.projectId()
                    + " at " + header.baseVersion() + ", not " + projectId + " at " + kept.version());
        }
        space.restorePending(operations,
                header.commitToken() == null ? null : new CommitToken(header.commitToken()), header.mergedFrom());
    }

    /**
     * Why the server's history at the kept version is not the copy's, or null when it is.
     *
     * <p>Version ids are a counter, so the version alone cannot say the copy and the server mean the same model:
     * a second server, or this one restored from a backup and committed to since, can hold the copy's version
     * number with other contents. Resuming from such a copy would apply the changes since to the wrong base, and
     * the first commit from it would send that to everybody. So a copy is used only when the server names the
     * same history at its version ({@link #lineageAt}), and "cannot tell" is a checkout, never a guess.
     */
    static String historyDiffers(ServerConnection conn, String projectId, KeptCopy kept) {
        String version = kept.version().value();
        if (kept.lineage() == null) {
            return "the copy carries no record of its history, so it cannot be told from another history's "
                    + version;
        }
        String theirs = lineageOrUnreachable(conn.endpoint(), projectId, kept.version());
        if (theirs == null) {
            return "the server could not say which history its " + version + " belongs to";
        }
        if (!theirs.equals(kept.lineage())) {
            return "the server's history at " + version + " is not the one the copy was kept from";
        }
        return null;
    }

    // --- identity & state -------------------------------------------------------

    /** The project id this handle is bound to. */
    public String projectId() {
        return projectId;
    }

    /** The live, write-through EMF resource — ordinary EMF, edited through {@link #edit(Consumer)}. */
    public XMIResource resource() {
        return resource;
    }

    /** The EMF object with the given resource id, or {@code null} if absent (a typed {@code resource().getEObject}). */
    public EObject eObject(String id) {
        return models == null ? resource.getEObject(id) : live.eObject(ModelElementId.fromString(id));
    }

    /** A neutral {@link Project} snapshot of the current resource state (spec §5.3). */
    public Project model() {
        if (models == null) {
            return mapper.toProject(resource);
        }
        InMemoryProject all = new InMemoryProject();
        for (ModelElementId id : live.elementIds()) {
            if (live.isInAModel(id)) {
                all.addElement(EmfModelMapper.toModelElement(live.eObject(id), live::idOf, names));
            }
        }
        return all;
    }

    /** The File nodes beside the model, live. */
    InMemoryProject fileNodes() {
        return files;
    }

    /** The version this working copy is based on. */
    public VersionId baseVersion() {
        return space.baseVersion();
    }

    /** {@code true} when the working copy has uncommitted local operations. */
    public boolean dirty() {
        return space.hasSomethingToCommit();
    }

    /**
     * Whether the server holds this project: false for a local project ({@link EmfWorkspace#createLocal}) until
     * {@link #share(String)}, true for every handle a checkout, a share or a resume of a shared copy made.
     */
    public boolean isShared() {
        return baseVersion() != null;
    }

    /**
     * Publishes a local project ({@link EmfWorkspace#createLocal}) to the server as its first version: the model as
     * it stands, with its File nodes, declaring the metamodel this workspace declares, if any. The model's objects
     * stay the same, so editors showing it go on; the handle is then shared at the new version, with nothing
     * pending, and push, update and sync work as on any checked-out project. Any attachment content the File nodes
     * name must be on the server first, as for a push.
     *
     * @return the project's first version
     * @throws IllegalStateException when the project is shared already
     */
    public VersionId share(String message) {
        if (isShared()) {
            throw new IllegalStateException(projectId + " is shared already, at " + baseVersion().value());
        }
        VersionId root = connection.share(projectId, space.project(), new LogMessage(clientId, clock.instant(), message),
                declaredMetamodelId, com.humanfactor.emf.repository.progress.WorkCounter.NONE,
                com.humanfactor.emf.repository.client.progress.Cancellation.NONE);
        space.clearPending();
        space.setBaseVersion(root);
        rememberHistory();
        return root;
    }

    /** Refuses {@code verb} on a local project, which has no server version to work against. */
    private void requireShared(String verb) {
        if (!isShared()) {
            throw new IllegalStateException("Cannot " + verb + " " + projectId
                    + ": it is a local project the server does not hold yet. Share it first.");
        }
    }

    /** The underlying {@link ProjectSpace} — the SPI seam. */
    public ProjectSpace space() {
        return space;
    }

    /**
     * The File nodes of this project, as a {@link FileNodeStore} for a {@code BlobService}: attachment content
     * uploaded as blobs, each named by a {@code File} node so the server keeps it. Flat: the only folder is the root,
     * {@code ""}. The nodes live beside the model, not in it ({@link EmfProjectWithFiles}); each change is a pending
     * operation, committed, kept and reverted with the model's edits.
     */
    public FileNodeStore files() {
        return new EmfFileNodes(space, files);
    }

    /** The recorder-managed controller — the SPI seam for the raw sync engine with the lifecycle handled. */
    public RecorderManagedController sync() {
        return managed;
    }

    // --- editing ----------------------------------------------------------------

    /**
     * Edit the live EMF graph. The {@code editor} receives the write-through {@link XMIResource}; ordinary EMF
     * mutations ({@code eSet}, containment {@code EList} edits, {@code EcoreUtil.create}) fire notifications that the
     * managed recorder translates into Vellum operations on the pending log — no explicit recording call. Returns
     * this handle for chaining.
     */
    public EmfWorkspaceProject edit(Consumer<XMIResource> editor) {
        editor.accept(resource);
        return this;
    }

    // --- several models ---------------------------------------------------------

    private String idOf(EObject eo) {
        if (models == null) {
            return resource.getID(eo);
        }
        ModelElementId id = live.idOf(eo);
        return id == null ? null : id.value();
    }

    private LiveModels severalModels() {
        if (models == null) {
            throw new IllegalStateException(projectId + " was opened as one model. Open it with "
                    + "EmfWorkspace.withSeveralModels() to work with its folders and models.");
        }
        return models;
    }

    /**
     * The models the project's folders list, by path, each with its own live resource. Empty for a project without
     * folders: its content is in {@link #resource()}, until {@link DirectoryFacade#listExistingModel} lists it.
     *
     * @throws IllegalStateException when the project was not opened {@linkplain EmfWorkspace#withSeveralModels as
     *                               several models}
     */
    public List<EmfWorkspaceModel> models() {
        return severalModels().list(new DirectoryFacade(space));
    }

    /**
     * The project's folders. A change made through them is a pending operation like any edit, and the resources of
     * {@link #models} follow it. Deleting a {@code Model} node here leaves its content in the project, listed nowhere;
     * {@link #deleteModel} deletes both.
     *
     * @throws IllegalStateException as {@link #models}
     */
    public DirectoryFacade directory() {
        severalModels();
        return new DirectoryFacade(space);
    }

    /**
     * Calls {@code listener} when a model gets a resource or loses it: added or deleted here, or by another user and
     * seen by an update. During an update the listener is called before the verb returns, so it must not edit.
     */
    public void onModelsChanged(Runnable listener) {
        severalModels().onChanged(listener);
    }

    /**
     * Adds a model to the project: {@code content}, listed in {@code folderPath} under {@code name}. One pending
     * operation, so another user gets the content and its node together.
     *
     * @param content the model's elements, with ids the project does not have yet. They may refer to elements of the
     *                project's other models by id
     * @param root    the element of {@code content} that contains the rest
     * @throws com.humanfactor.emf.repository.client.workspace.directory.DirectoryCollisionException when the folder has
     *         something of that name; nothing has changed
     */
    public EmfWorkspaceModel createModel(String folderPath, String name, Project content, ModelElementId root) {
        return createModel(folderPath, name, content, root, metamodel);
    }

    /**
     * {@link #createModel(String, String, Project, ModelElementId)} for a model of {@code of}: the metamodel this handle
     * was opened with, or one of those given to {@link EmfWorkspace#withSeveralModels(EPackage...)}.
     *
     * @param content the model's elements. A plain type means {@code of}'s own class, as a mapper names it for a model on
     *                its own. For content with a class of the same name from another metamodel, have the mapper use the
     *                project's names, by {@link EmfTypeNames#useIn} on the content's resource set
     * @param of      recorded on the model's node, which is how other users learn that the project uses it
     * @throws IllegalArgumentException when this handle was not opened with {@code of}
     */
    public EmfWorkspaceModel createModel(String folderPath, String name, Project content, ModelElementId root,
                                         EPackage of) {
        severalModels();
        if (!of.getNsURI().equals(metamodel.getNsURI())
                && names.further().stream().noneMatch(each -> each.getNsURI().equals(of.getNsURI()))) {
            throw new IllegalArgumentException("this workspace was not opened with the metamodel " + of.getNsURI()
                    + "; give it to EmfWorkspace.withSeveralModels");
        }
        if (!content.contains(root)) {
            throw new IllegalArgumentException("the content does not hold its root " + root.value());
        }
        DirectoryFacade directory = new DirectoryFacade(space);
        for (DirNode there : directory.list(folderPath)) {
            if (there.name().equals(name)) {
                throw new DirectoryCollisionException(there.path(), there.id(),
                        AutoRename.autoName(name, ModelElementId.create()));
            }
        }
        List<ModelElement> elements = new ArrayList<>();
        elements.add(names.named(content.elementForReading(root), of));
        for (ModelElementId id : content.elementIds()) {
            if (live.contains(id)) {
                throw new IllegalArgumentException("the project already has an element with the id " + id.value());
            }
            if (!id.equals(root)) {
                elements.add(names.named(content.elementForReading(id), of));
            }
        }
        space.beginComposite();
        try {
            applyAndRecord(new CreateDeleteOperation(elements, false));
            directory.createModel(folderPath, name, root, of.getNsURI());
        } finally {
            space.endComposite();
        }
        return models().stream().filter(model -> model.rootId().equals(root)).findFirst().orElseThrow();
    }

    /**
     * Deletes a model: its content and its node in the folders, as one pending operation. References to it from other
     * models are not changed; release them first.
     */
    public void deleteModel(EmfWorkspaceModel model) {
        severalModels();
        EObject root = live.eObject(model.rootId());
        space.beginComposite();
        try {
            if (root != null) {
                List<ModelElement> elements = new ArrayList<>();
                elements.add(EmfModelMapper.toModelElement(root, live::idOf, names));
                root.eAllContents().forEachRemaining(eo -> {
                    if (live.idOf(eo) != null) { // null for a map entry, which is part of its owner
                        elements.add(EmfModelMapper.toModelElement(eo, live::idOf, names));
                    }
                });
                applyAndRecord(new CreateDeleteOperation(elements, true));
            }
            new DirectoryFacade(space).delete(model.node(), FolderDeletePolicy.REQUIRE_EMPTY);
        } finally {
            space.endComposite();
        }
    }

    /** Model work, so no recorder records what applying {@code op} notifies. */
    private void applyAndRecord(AbstractOperation op) {
        space.runOnModelThread(() -> op.apply(space.project()));
        space.record(op);
    }

    /** What a kept copy holds: the resource its models start in, what goes beside them, and the file's digest. */
    private record Copy(XMIResource resource, InMemoryProject beside, String digest) {
    }

    private static Copy readCopy(KeptCopy kept, EmfModelMapper mapper, ResourceSet resourceSet, EPackage metamodel,
                                 String resourceName, Function<XMIResource, ChangeRecorder> recording)
            throws IOException {
        String digest = digestOf(kept.file());
        URI uri = URI.createURI(resourceName);
        if (recording instanceof RecordingEachModel && !startsAsXml(kept.file())) {
            Project whole;
            try (InputStream in = Files.newInputStream(kept.file())) {
                whole = WireCodec.readProjectStream(in);
            }
            InMemoryProject beside = EmfProjectWithFiles.takeBeside(whole, metamodel, resourceSet);
            return new Copy(mapper.toResource(whole, metamodel, resourceSet, uri), beside, digest);
        }
        // Also for several models: a copy an earlier session kept of the project as one.
        XMIResource resource = (XMIResource) resourceSet.createResource(uri);
        try (InputStream in = Files.newInputStream(kept.file())) {
            resource.load(in, KEPT_COPY_LOAD_OPTIONS);
        }
        return new Copy(resource, keptFiles(kept.file().toAbsolutePath(), digest), digest);
    }

    private static boolean startsAsXml(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return in.read() == '<';
        }
    }

    private static EPackage[] everyMetamodel(EPackage metamodel, Function<XMIResource, ChangeRecorder> recording) {
        List<EPackage> all = new ArrayList<>(List.of(metamodel));
        all.addAll(namesFor(metamodel, recording).further());
        return all.toArray(new EPackage[0]);
    }

    private static ResourceSet resourceSetFor(EmfModelMapper mapper, EPackage metamodel,
                                              Function<XMIResource, ChangeRecorder> recording) {
        ResourceSet resourceSet = mapper.newResourceSet(metamodel);
        namesFor(metamodel, recording).useIn(resourceSet);
        return resourceSet;
    }

    private static EmfTypeNames namesFor(EPackage metamodel, Function<XMIResource, ChangeRecorder> recording) {
        return EmfTypeNames.of(metamodel, recording instanceof RecordingEachModel several ? several.further() : List.of());
    }

    /**
     * A workspace's recording, saying that each model has a resource of its own and a recorder of its own over it.
     *
     * @param further the metamodels the models may be of beside the one the project records
     */
    record RecordingEachModel(Function<XMIResource, ChangeRecorder> each, List<EPackage> further)
            implements Function<XMIResource, ChangeRecorder> {
        @Override
        public ChangeRecorder apply(XMIResource resource) {
            return each.apply(resource);
        }
    }

    // --- sync verbs -------------------------------------------------------------

    /** One optimistic commit against the current base — the raw, single-attempt result (recorder stays live). */
    public CommitResult commit(String message) {
        return remembering(() -> managed.commit(log(message)));
    }

    /**
     * Commit the local pending onto the server head, rebasing under {@code policy} as many rounds as the head keeps
     * moving, and return the committed {@link VersionId}. The rebase step {@link #update(HeadlessMergePolicy)
     * updates} with the recorder suspended, so the applied incoming span never echoes back as local edits. A hard
     * conflict the policy declines to resolve throws {@link EmfPushConflictException}.
     */
    public VersionId push(String message, HeadlessMergePolicy policy) {
        return push(message, policy, WorkspaceProject.DEFAULT_RETRY);
    }

    /**
     * {@link #push(String, HeadlessMergePolicy)} under an explicit waiting policy.
     *
     * <h2>Why this handle has its own loop rather than delegating</h2>
     * The neutral {@link WorkspaceProject#push} does the same thing, but this one has to {@code update} through
     * {@code managed} so the recorder is suspended around the incoming apply — otherwise the span merged in
     * echoes back as fresh local edits. The <em>loop body</em> therefore differs; the waiting <em>policy</em> is
     * shared, which is the part that was wrong here.
     *
     * <p>It was wrong in exactly the way the neutral handle's was, and outlived the fix there: a fixed
     * {@code MAX_PUSH_ATTEMPTS} of immediate retries with no delay. Measured with 100 clients on one project, a
     * retry loop that does not wait left <b>98 of them landing nothing</b>. Two copies of a loop are two chances
     * to have this defect and one place to fix it, which is how the second copy survived.
     */
    public VersionId push(String message, HeadlessMergePolicy policy, SyncRetry retry) {
        return remembering(() -> pushing(message, policy, retry));
    }

    private VersionId pushing(String message, HeadlessMergePolicy policy, SyncRetry retry) {
        SyncRetry.Budget budget = retry.begin();
        while (budget.mayAttempt()) {
            budget.attempted();
            CommitResult r = managed.commit(log(message));
            switch (r.status()) {
                case COMMITTED -> { return r.newVersion(); }
                case NOTHING_TO_COMMIT -> { return baseVersion(); }
                case INVALID -> throw new IllegalStateException(
                        "commit of '" + projectId + "' was invalid: " + r.violations());
                case REJECTED -> {
                    UpdateResult u = managed.update(policy); // recorder suspended around the apply
                    if (u.status() == UpdateResult.Status.CONFLICT) {
                        throw new EmfPushConflictException(projectId);
                    }
                    if (!budget.pause()) {
                        break; // interrupted — let the interrupt stand rather than spinning through it
                    }
                }
            }
        }
        // Reported through the controller, which is where a ClientHealth is attached. This handle owns its own
        // push loop — it must, because it updates through the managed controller so the recorder is suspended
        // around the incoming apply — and owning a loop means owning the duty to report its exhaustion. The
        // duplicated-loop defect this class already carried is the same shape: two copies of a loop are two
        // chances to miss something one place remembers.
        managed.controller().recordRetriesExhausted();
        throw new SyncNotConvergedException("push", projectId, budget.attempts(), budget.elapsed());
    }

    /** {@link #push(String, HeadlessMergePolicy)} under the {@link #DEFAULT_MERGE_POLICY}. */
    public VersionId push(String message) {
        return push(message, DEFAULT_MERGE_POLICY);
    }

    /** Pull the server head into the live resource, merging under {@code policy}, recorder suspended around the apply. */
    public UpdateResult update(HeadlessMergePolicy policy) {
        return remembering(() -> managed.update(policy));
    }

    /** {@link #update(HeadlessMergePolicy)} under the {@link #DEFAULT_MERGE_POLICY}. */
    public UpdateResult update() {
        return update(DEFAULT_MERGE_POLICY);
    }

    /** Resolve the divergence against head under {@code policy}, recorder suspended around the apply. */
    public MergeResult resolve(HeadlessMergePolicy policy) {
        return remembering(() -> managed.resolve(policy));
    }

    /**
     * The elements an {@link #update()} would conflict over against the current server head, with the values both
     * sides gave the features they both wrote ({@link EmfConflict}); empty when an update would merge without asking.
     * Nothing is applied: the model, the pending edits and the base stay as they are, so this can be shown to a person
     * before anything changes, and {@link #resolveKeepingTheirs(Set)} then applies their choices. Asks the server.
     */
    public List<EmfConflict> conflicts() {
        requireShared("list the conflicts of");
        return conflicts(managed.previewConflicts());
    }

    private List<EmfConflict> conflicts(ConflictPreview preview) {
        if (!preview.hasConflicts()) {
            return List.of();
        }
        return space.onModelThread(() -> {
            Set<String> mine = new HashSet<>();
            collectCreated(space.pendingOperations(), mine);
            List<EmfConflict> conflicts = new ArrayList<>();
            for (EmfConflict c : models == null
                    ? EmfConflict.of(preview.decisions(), preview.theirs(), resource)
                    : EmfConflict.of(preview.decisions(), preview.theirs(), this::eObject)) {
                // Head lacks an element they deleted, and one I have just added. Only the pending edits tell the two
                // apart, and not only the edits in conflict: I may have added it in an earlier one.
                conflicts.add(c.deletedByThem() && mine.contains(idOf(c.element()))
                        ? new EmfConflict(c.element(), false, c.features(), c.linked()) : c);
            }
            return List.copyOf(conflicts);
        });
    }

    private static void collectCreated(List<AbstractOperation> operations, Set<String> into) {
        for (AbstractOperation op : operations) {
            if (op instanceof CompositeOperation composite) {
                collectCreated(composite.subOperations(), into);
            } else if (op instanceof CreateDeleteOperation cd && !cd.isDelete()) {
                cd.elements().forEach(element -> into.add(element.id().value()));
            }
        }
    }

    /**
     * Merges the server head in, keeping the server's side of each conflict whose local edits write one of
     * {@code theirs}, and the local side of every other: an element named here loses the local edits that conflict,
     * an element not named keeps them, on top of the server's changes. Edits that conflict with nothing are kept
     * either way. The merge groups conflicts that touch one another into one decision, and a decision is taken as a
     * whole, so naming any element of a group takes the server's side for the whole group ({@link EmfConflict#linked()}
     * names the others). An element the server deleted stays deleted either way: keeping the local side keeps the
     * local edits that still have somewhere to land. The merged edits stay pending, for the next push.
     */
    public MergeResult resolveKeepingTheirs(Set<EObject> theirs) {
        requireShared("resolve the conflicts of");
        return resolve(keepingTheirs(theirs));
    }

    private HeadlessMergePolicy keepingTheirs(Set<EObject> theirs) {
        Set<String> ids = new HashSet<>();
        for (EObject eo : theirs) {
            String id = idOf(eo);
            if (id != null) {
                ids.add(id);
            }
        }
        return decision -> takesTheirs(decision, ids) ? MergeChoice.ACCEPT_INCOMING : MergeChoice.ACCEPT_LOCAL;
    }

    // --- branches ----------------------------------------------------------------------------------------

    /** The branch this handle is on, for as long as it is open ({@link EmfWorkspace#onBranch}). */
    public String branch() {
        return managed.controller().branch();
    }

    /** The version of another branch the uncommitted edits merge, or null when no merge waits to be committed. */
    public VersionId mergedFrom() {
        return space.mergedFrom();
    }

    /**
     * What {@link #mergeBranch} of {@code other} would ask about, as {@link #conflicts()} lists what an update would:
     * {@code theirs} is the other branch's value. Nothing is applied. Asks the server.
     */
    public List<EmfConflict> conflictsWith(String other) {
        return aboutBranch(other, List.of(), changes -> conflicts(managed.controller().previewBranchMerge(changes)));
    }

    /**
     * Merges what branch {@code other} did since it and this one last met into the live model, and commits nothing: the
     * changes are pending afterwards, with any edits that already were, for the user to look at and change, and the next
     * commit, push or sync records them as a merge. {@link #revert} discards them with everything else pending.
     *
     * <p>{@code policy} decides each conflict, where local is this branch and incoming the other. When it declines one,
     * nothing has changed. A merge that brings nothing, because its changes are here already or were all declined, still
     * makes the handle {@linkplain #dirty dirty}: committing it is what tells the next merge to start after it.
     *
     * <p>Another merge of the same branch may follow before the commit, and brings in what is newer. One of a third
     * branch is refused until this one is committed, because a version records one merge.
     *
     * @return what was brought in and decided, or empty when this branch already has everything {@code other} does
     * @throws IllegalArgumentException when {@code other} is this handle's own branch
     * @throws IllegalStateException    when a merge of a third branch waits, when a commit was sent and not confirmed, or
     *                                  when the two branches are of different versions of the metamodel
     */
    public Optional<MergeResult> mergeBranch(String other, HeadlessMergePolicy policy) {
        return aboutBranch(other, Optional.empty(),
                changes -> Optional.of(managed.suspended(() -> managed.controller().mergeBranch(changes, policy))));
    }

    /**
     * {@link #mergeBranch(String, HeadlessMergePolicy)} with a person's answers to {@link #conflictsWith}: the other
     * branch's side of each conflict about one of {@code theirs}, and this one's of every other, as
     * {@link #resolveKeepingTheirs} takes them for an update.
     */
    public Optional<MergeResult> mergeBranchKeepingTheirs(String other, Set<EObject> theirs) {
        return mergeBranch(other, keepingTheirs(theirs));
    }

    private <T> T aboutBranch(String other, T upToDate, Function<BranchChanges, T> work) {
        return remembering(() -> BranchFetch.changes(connection, space, other, new StateChanges.Shape() {
            @Override
            public boolean containsThrough(String type, String feature) {
                return live.containsThrough(type, feature);
            }

            @Override
            public boolean holdsOne(String type, String feature) {
                return live.holdsOne(type, feature);
            }
        }).map(work).orElse(upToDate));
    }

    /** Whether a decision's local operations write one of {@code ids}. */
    private static boolean takesTheirs(Decision decision, Set<String> ids) {
        for (AbstractOperation op : decision.localOperations()) {
            for (FeatureTouch touch : op.involvedFeatures()) {
                if (ids.contains(touch.element().value())) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Locked update-then-commit as one server-serialized step (abort on conflict), recorder suspended around the apply. */
    public SyncResult sync(String message) {
        return remembering(() -> managed.sync(log(message)));
    }

    /**
     * {@link #sync(String)}, waiting while the project is locked by another client.
     *
     * <p>The sync lock never blocks — a contender is refused at once, with no queue and no fairness behind it — so
     * without this a client simply loses to whoever asks next. Only lock unavailability is retried; a
     * {@code CONFLICT} is returned untouched, because the merge policy declining a merge is not something another
     * attempt changes.
     *
     * @throws SyncNotConvergedException if the project stayed locked for the whole deadline; the local work is
     *         untouched and the next call carries it
     */
    public SyncResult syncWhenFree(String message, SyncRetry retry) {
        return remembering(() -> syncingWhenFree(message, retry));
    }

    private SyncResult syncingWhenFree(String message, SyncRetry retry) {
        SyncRetry.Budget budget = retry.begin();
        while (budget.mayAttempt()) {
            budget.attempted();
            try {
                return managed.sync(log(message));
            } catch (LockUnavailableException heldByAnother) {
                if (!budget.pause()) {
                    break; // interrupted — let the interrupt stand
                }
            }
        }
        managed.controller().recordRetriesExhausted();
        throw new SyncNotConvergedException("sync", projectId, budget.attempts(), budget.elapsed());
    }

    /** {@link #syncWhenFree(String, SyncRetry)} under {@link WorkspaceProject#DEFAULT_RETRY}. */
    public SyncResult syncWhenFree(String message) {
        return syncWhenFree(message, WorkspaceProject.DEFAULT_RETRY);
    }

    /**
     * Locked update-then-commit under a merge {@code policy}, recorder suspended around the apply. The merge runs
     * inside the server lock, so a non-aborting policy (e.g. {@code PreferLocalPolicy}) integrates a stale writer's
     * divergence and commits it atomically ({@code MERGED}) where {@link #sync(String)} would conflict. An
     * interactive policy is rejected (it would hold the lock across user prompts).
     */
    public SyncResult sync(String message, HeadlessMergePolicy policy) {
        return remembering(() -> managed.sync(log(message), policy));
    }

    /**
     * Runs a verb that may move the base, then remembers what the server says the history is at the new one, while
     * it is answering: the record a {@link #keepWithPending} made after it stops answering needs. Neither a commit
     * nor an update records it on this handle otherwise. Best effort, and only when the base moved to a version this
     * handle has no record for: one call to the server after a verb that has just made several.
     */
    private <T> T remembering(java.util.function.Supplier<T> verb) {
        // Every verb that talks to the server about this project's history passes here, so a local project is
        // refused here once rather than in each of them.
        requireShared("commit, push, update, resolve or sync");
        confirmKeptHistory();
        T result = verb.get();
        rememberHistory();
        return result;
    }

    /**
     * Whether this handle was {@linkplain EmfWorkspace#resume resumed} from a kept copy while the server could not
     * be reached, and the server has not yet confirmed that the copy's history is its own.
     *
     * <p>Such a handle is at the copy's version, with any uncommitted edits the copy was kept with, and can be
     * edited and {@linkplain #keepWithPending kept} as any other. Its first sync verb ({@link #commit},
     * {@link #push}, {@link #update}, {@link #resolve}, {@link #sync}) asks the server first, and throws
     * {@link KeptHistoryDiffersException}, sending nothing, if the server's history at that version is not the
     * copy's or the server cannot say. Calls made on {@link #sync()}'s controller directly are not checked.
     */
    public boolean historyUnconfirmed() {
        return unconfirmedLineage != null;
    }

    /**
     * Confirms the history of a copy resumed offline before anything is sent or applied: the check
     * {@link #resume} could not make. A server that still cannot be reached throws, as the verb itself would.
     */
    private void confirmKeptHistory() {
        if (unconfirmedLineage == null) {
            return;
        }
        VersionId version = baseVersion();
        String theirs = lineageOrUnreachable(server, projectId, version);
        if (theirs == null) {
            throw new KeptHistoryDiffersException(projectId,
                    "the server could not say which history its " + version.value() + " belongs to");
        }
        if (!theirs.equals(unconfirmedLineage)) {
            throw new KeptHistoryDiffersException(projectId,
                    "the server's history at " + version.value() + " is not the one the copy was kept from");
        }
        unconfirmedLineage = null;
    }

    private void rememberHistory() {
        VersionId base = baseVersion();
        if (base == null) {
            return; // a local project: the server has no history of it to remember
        }
        try {
            if (rootDigest == null) {
                rootDigest = server.storedDigest(projectId, ROOT);
            }
            if (base != null && space.chainAt(base) == null) {
                String chain = server.historyChain(projectId, base);
                if (chain != null) {
                    space.recordHistoryChain(base, chain);
                }
            }
        } catch (RuntimeException cannotSay) {
            // lineageAt asks again when the copy is kept.
        }
    }

    /**
     * Discard every pending local edit and return the live resource to its base version, recorder suspended.
     *
     * <p>Here because this facade names every other verb that touches the model, and the only route to this one was
     * {@link #space()}{@code .revert()} — which on this handle is the unbracketed form. Reverting applies the
     * reverses of the pending log onto the write-through resource with a {@code NotificationChangeRecorder}
     * listening, so each undo is recorded as a fresh local edit on its way through: every observer of the space is
     * told the user just made changes during the verb that discards them, and each lands in the durable pending log
     * before the clear. Discards uncommitted work; there is no undo.
     */
    public void revert() {
        managed.revert();
    }

    private LogMessage log(String message) {
        return new LogMessage(clientId, clock.instant(), message);
    }

    /** Releases the underlying project space (its durable pending-log handle, when durability is enabled). */
    @Override
    public void close() {
        space.close();
    }
}
