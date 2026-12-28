package com.humanfactor.emf.repository.clientkit.emf.follow;

import com.humanfactor.emf.repository.api.CheckoutResult;
import com.humanfactor.emf.repository.api.ModelUpgradedException;
import com.humanfactor.emf.repository.api.UpdateSpan;
import com.humanfactor.emf.repository.clientkit.emf.EmfModelMapper;
import com.humanfactor.emf.repository.clientkit.emf.EmfProject;
import com.humanfactor.emf.repository.clientkit.emf.EmfProjectWithFiles;
import com.humanfactor.emf.repository.clientkit.emf.workspace.EmfWorkspaceProject;
import com.humanfactor.emf.repository.drift.HistoryChain;
import com.humanfactor.emf.repository.drift.ProjectDigest;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.security.AccessDeniedException;
import com.humanfactor.emf.repository.security.AuthenticationException;
import com.humanfactor.emf.repository.transport.WireCodec;
import com.humanfactor.emf.repository.transport.http.client.RepositoryHttpClient;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Predicate;

import org.eclipse.emf.common.util.TreeIterator;
import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.emf.ecore.xmi.XMIResource;
import org.eclipse.emf.ecore.xmi.XMLResource;

/**
 * A read-only EMF model of a project, in this process's memory, that follows the branch by itself. For an application
 * that reads one project from many threads and has to show what is in it now, such as a web server.
 *
 * <pre>{@code
 * RepositoryHttpClient client = new RepositoryHttpClient(uri, HttpClient.newHttpClient());
 * try (EmfFollower library = EmfFollower.of(client, "library", LibraryPackage.eINSTANCE)
 *         .signingInAs("reader", password).keptIn(Path.of("/var/cache/library")).open()) {
 *     int books = library.read(model -> ((Library) model.resource().getContents().get(0)).getBooks().size());
 * }
 * }</pre>
 *
 * <h2>How it follows</h2>
 * One checkout, or the copy in its folder, and from then on the operations of each commit, applied to the one EMF model
 * it holds ({@link EmfProject}). A version event says when to ask; a question now and then ({@link Builder#askingEvery})
 * covers an event that was lost. It records nothing, so it never has anything to merge.
 *
 * <h2>When it loads the model again</h2>
 * Applying changes to the wrong model goes unnoticed, so before it applies any it checks that they lead from what it
 * holds: the project's first state and its history chain are the server's. If not, because the server was restored from a
 * backup or the project was replaced by another of the same name, it checks the project out again. So it does if a change
 * cannot be applied, if the state it reaches has another digest than the server's, and for a version without operations,
 * which is how a migration is stored.
 *
 * <p>One case is not seen at once: a migration that kept the metamodel's id, followed by another commit before the
 * follower asked. The next version for which the server has stored a digest shows it.
 *
 * <h2>When it cannot follow</h2>
 * It keeps its last model, says why in {@link #problem()}, and tries again: soon at first, then every minute, and only
 * every 15 minutes once it was refused, so that a changed password does not lock the account. It stops for good
 * when the project is gone ({@link ProjectNotFoundException}).
 *
 * <h2>Threads</h2>
 * Any number may {@link #read}. A reader sees one version throughout, and an update waits for it, so readers should be
 * short, must not keep elements after they return, and must not change the model.
 */
public final class EmfFollower implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(EmfFollower.class.getName());

    /** The first version of every project, with the digest of the state it was created with. */
    private static final VersionId ROOT = VersionId.of("v0");
    private static final Duration FIRST_RETRY = Duration.ofSeconds(1);
    private static final Duration LAST_RETRY = Duration.ofMinutes(1);
    private static final Duration AFTER_A_REFUSAL = Duration.ofMinutes(15);
    private static final Duration KEEP_EVERY = Duration.ofMinutes(5);

    /** What one read sees. Not to be used after the reader has returned. */
    public interface Model {

        XMIResource resource();

        VersionId version();

        /** The element with this id, or null. */
        default EObject element(String id) {
            return resource().getEObject(id);
        }

        /** The element's id, the same in every version and every client. */
        default String id(EObject element) {
            return resource().getID(element);
        }
    }

    /** Computes something from the model. */
    @FunctionalInterface
    public interface Reader<T, E extends Exception> {
        T read(Model model) throws E;
    }

    /**
     * What an update changed: the elements created, changed, moved or deleted, with everything inside those created or
     * deleted, and their classes.
     *
     * @param previous   the version before
     * @param version    the version readers see now
     * @param reloaded   whether the whole model was loaded again, so that anything may have changed; the sets are empty
     *                   then, and the version can be an older one or the same
     * @param elementIds the ids of the elements
     * @param types      the classes of the elements, without their supertypes
     */
    public record Change(VersionId previous, VersionId version, boolean reloaded, Set<String> elementIds,
                         Set<EClass> types) {
        public Change {
            elementIds = Set.copyOf(elementIds);
            types = Set.copyOf(types);
        }
    }

    /** Hears what happens to a follower, one call at a time, once readers can see it. May read the follower. */
    public interface Listener {

        default void changed(EmfFollower follower, Change change) {
        }

        /**
         * The project is gone. The follower keeps its last model and asks no more. Not called for a user who may
         * no longer read it either: the server says only that.
         */
        default void deleted(EmfFollower follower) {
        }
    }

    /** What a follower is opened with. */
    public static final class Builder {
        private final RepositoryHttpClient client;
        private final String projectId;
        private final EPackage metamodel;
        private String branch = Branch.DEFAULT;
        private String username;
        private String password;
        private Path folder;
        private Duration askingEvery = Duration.ofSeconds(30);
        private Duration delay = Duration.ZERO;
        private Predicate<String> accepting;
        private Listener listener = new Listener() {
        };

        private Builder(RepositoryHttpClient client, String projectId, EPackage metamodel) {
            this.client = Objects.requireNonNull(client, "client");
            this.projectId = Objects.requireNonNull(projectId, "projectId");
            this.metamodel = Objects.requireNonNull(metamodel, "metamodel");
        }

        public Builder branch(String name) {
            branch = Objects.requireNonNull(name, "name");
            return this;
        }

        /**
         * Signs the client in when it has no session, and again when its session has ended. The credentials are kept in
         * memory. Without this the client has to be signed in already, and to stay so.
         */
        public Builder signingInAs(String user, String withPassword) {
            username = Objects.requireNonNull(user, "user");
            password = Objects.requireNonNull(withPassword, "withPassword");
            return this;
        }

        /**
         * Keeps the model in {@code directory}, which only this follower may use. The next one opened with it starts from
         * there, also while the server cannot be reached. The model is written as it is, so the folder needs the same
         * protection as the project.
         */
        public Builder keptIn(Path directory) {
            folder = directory;
            return this;
        }

        /** How often to ask the server for a new version without having heard of one. 30 seconds by default. */
        public Builder askingEvery(Duration interval) {
            askingEvery = positive(interval);
            return this;
        }

        /** How long to wait for more commits after hearing of one. Not at all by default. */
        public Builder waitingForMore(Duration time) {
            delay = Objects.requireNonNull(time, "time");
            return this;
        }

        /**
         * Which metamodels to load a model of, given the id the server has recorded for the project, or null if it has
         * none. By default any the given package can hold.
         */
        public Builder accepting(Predicate<String> metamodelIds) {
            accepting = metamodelIds;
            return this;
        }

        public Builder telling(Listener hears) {
            listener = Objects.requireNonNull(hears, "hears");
            return this;
        }

        /**
         * Loads the model, brings it up to date, and starts to follow. Without the server this succeeds only from a
         * folder that has a model.
         *
         * @throws FollowerFolderException       when the folder cannot be used
         * @throws ProjectNotFoundException      when the server has no such project
         * @throws MetamodelNotAcceptedException when the project has another metamodel
         */
        public EmfFollower open() {
            EmfFollower follower = new EmfFollower(this);
            follower.start();
            return follower;
        }

        private static Duration positive(Duration interval) {
            if (interval.isNegative() || interval.isZero()) {
                throw new IllegalArgumentException("not a time to wait: " + interval);
            }
            return interval;
        }
    }

    /** The model at one version. Replaced as a whole when the model is loaded again. */
    private static final class Held {
        final XMIResource resource;
        final InMemoryProject files;
        final EmfProjectWithFiles project;
        /** The digest of the project's first state, which tells it from another of the same name; null if unknown. */
        final String root;
        final String metamodelId;
        /** Whether this model's digest can be compared: not if the metamodel has no place for part of the project. */
        final boolean comparable;
        VersionId version;
        String chain;
        VersionId verified;

        Held(XMIResource resource, InMemoryProject files, EPackage metamodel, String root, String metamodelId,
             boolean comparable, VersionId version, String chain) {
            this.resource = resource;
            this.files = files;
            this.project = new EmfProjectWithFiles(new EmfProject(resource, metamodel), files);
            this.root = root;
            this.metamodelId = metamodelId;
            this.comparable = comparable;
            this.version = version;
            this.chain = chain;
        }
    }

    private final RepositoryHttpClient client;
    private final String projectId;
    private final EPackage metamodel;
    private final String branch;
    private final String username;
    private final String password;
    private final Duration askingEvery;
    private final Duration delay;
    private final Predicate<String> accepting;
    private final Listener listener;
    private final FollowerFolder folder;

    /** Held for a whole update, so that there is one at a time. Taken before {@link #lock}. */
    private final ReentrantLock updating = new ReentrantLock();
    /** Fair, or busy readers would keep updates out. */
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock(true);
    /** Null when an update failed halfway and the model could not be loaded again. Written under both locks. */
    private Held held;
    /** The metamodel of the model readers saw last, also while there is none. Null before there was one. */
    private String shown;

    private volatile VersionId version;
    private volatile Instant lastCurrent;
    private volatile RuntimeException problem;
    private volatile boolean closed;
    private volatile boolean gone;

    private VersionId keptVersion;
    private Held keptHeld;
    private long keptAt = System.nanoTime();

    private final Object signal = new Object();
    private boolean heard;
    private boolean recovered;
    private AutoCloseable subscription;
    private final Thread thread;

    /** A follower of {@code projectId}, whose model is of {@code metamodel}. */
    public static Builder of(RepositoryHttpClient client, String projectId, EPackage metamodel) {
        return new Builder(client, projectId, metamodel);
    }

    private EmfFollower(Builder with) {
        client = with.client;
        projectId = with.projectId;
        metamodel = with.metamodel;
        branch = with.branch;
        username = with.username;
        password = with.password;
        askingEvery = with.askingEvery;
        delay = with.delay;
        accepting = with.accepting;
        listener = with.listener;
        thread = new Thread(this::follow, "vellum-follower-" + projectId);
        thread.setDaemon(true);
        folder = with.folder == null ? null : FollowerFolder.open(with.folder);
    }

    private void start() {
        boolean opened = false;
        if (username != null) {
            client.withAutoReauthentication(username, password);
        }
        updating.lock();
        try {
            held = fromFolder();
            if (held != null) {
                version = held.version;
            }
            try {
                try {
                    current();
                } catch (ModelUpgradedException sinceTheCopy) {
                    load();
                }
            } catch (RuntimeException failed) {
                if (held == null || isRefusal(failed)) {
                    throw failed;
                }
                problem = failed;
            }
            shown = held.metamodelId;
            keep();
            opened = true;
        } finally {
            updating.unlock();
            if (!opened && folder != null) {
                folder.close();
            }
        }
        thread.start();
    }

    // --- reading ------------------------------------------------------------------------------------------------

    /**
     * Runs {@code reader} on the model, which does not change until it returns.
     *
     * @throws IllegalStateException when an update failed halfway and the model could not be loaded again yet
     */
    public <T, E extends Exception> T read(Reader<T, E> reader) throws E {
        lock.readLock().lock();
        try {
            Held now = held;
            if (now == null) {
                throw new IllegalStateException("there is no usable model of " + projectId + " at the moment", problem);
            }
            return reader.read(new Model() {
                @Override
                public XMIResource resource() {
                    return now.resource;
                }

                @Override
                public VersionId version() {
                    return now.version;
                }
            });
        } finally {
            lock.readLock().unlock();
        }
    }

    public String projectId() {
        return projectId;
    }

    /** The version readers see. */
    public VersionId version() {
        return version;
    }

    /** When this was last known to be the newest version, or null if that is not known since it was opened. */
    public Instant lastCurrent() {
        return lastCurrent;
    }

    /** Why the last attempt to follow failed, or null if it succeeded. */
    public RuntimeException problem() {
        return problem;
    }

    /**
     * Asks the server now and applies what is new. Not needed normally.
     *
     * @throws IllegalStateException when called from a reader, or after {@link #close}
     */
    public void refresh() {
        notFromAReader();
        boolean failedBefore = problem != null;
        update();
        if (failedBefore) {
            synchronized (signal) {
                recovered = true;
                signal.notifyAll();
            }
        }
    }

    /**
     * Stops following and frees the folder. The model can still be read. Waits for an update that another thread asked for
     * with {@link #refresh}.
     */
    @Override
    public void close() {
        notFromAReader();
        synchronized (signal) {
            if (closed) {
                return;
            }
            closed = true;
            signal.notifyAll();
        }
        unsubscribe();
        if (Thread.currentThread() != thread) {
            thread.interrupt();
        }
        updating.lock();
        try {
            if (folder != null) {
                if (!gone) {
                    keep();
                }
                folder.close();
            }
        } finally {
            updating.unlock();
        }
    }

    @Override
    public String toString() {
        return "EmfFollower[" + projectId + "@" + version + "]";
    }

    private void notFromAReader() {
        if (lock.getReadHoldCount() > 0) {
            throw new IllegalStateException("not from a reader: this would wait for that reader to return");
        }
    }

    // --- following ----------------------------------------------------------------------------------------------

    private void follow() {
        Duration retry = FIRST_RETRY;
        while (!closed && !gone) {
            Duration pause;
            boolean refused = false;
            try {
                update();
                retry = FIRST_RETRY;
                if (subscribe()) {
                    continue; // for what was committed before the subscription began
                }
                pause = askingEvery;
            } catch (RuntimeException failed) {
                refused = isRefusal(failed);
                pause = refused ? AFTER_A_REFUSAL : jitter(retry);
                retry = retry.multipliedBy(2).compareTo(LAST_RETRY) < 0 ? retry.multipliedBy(2) : LAST_RETRY;
            }
            keepNowAndThen();
            if (!await(pause, !refused)) {
                return;
            }
        }
        unsubscribe();
    }

    /* followers that lost the same server should not all come back at the same moment */
    private static Duration jitter(Duration time) {
        long millis = time.toMillis();
        return Duration.ofMillis(millis / 2 + ThreadLocalRandom.current().nextLong(millis / 2 + 1));
    }

    /** Waits, but not once there is news, if {@code listening}. Returns false when there is nothing left to do. */
    private boolean await(Duration time, boolean listening) {
        long end = System.nanoTime() + time.toNanos();
        try {
            synchronized (signal) {
                while (!closed && !recovered && !(heard && listening)) {
                    long left = TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime());
                    if (left <= 0) {
                        break;
                    }
                    signal.wait(left);
                }
                if (heard && listening && !delay.isZero()) {
                    long until = System.nanoTime() + delay.toNanos();
                    for (long left = delay.toMillis(); left > 0 && !closed;
                         left = TimeUnit.NANOSECONDS.toMillis(until - System.nanoTime())) {
                        signal.wait(left);
                    }
                }
                heard = false;
                recovered = false;
                return !closed;
            }
        } catch (InterruptedException closing) {
            return false;
        }
    }

    private void hear() {
        synchronized (signal) {
            heard = true;
            signal.notifyAll();
        }
    }

    /** Listens for version events unless it does already. Returns whether it has just begun to. */
    private boolean subscribe() {
        synchronized (signal) {
            if (subscription != null || closed || gone) {
                return false;
            }
        }
        AutoCloseable begun;
        try {
            begun = client.subscribeVersionEvents(projectId, event -> {
                if (projectId.equals(event.projectId()) && branch.equals(event.branch())) {
                    hear();
                }
            }, new RepositoryHttpClient.SubscriptionListener() {
                @Override
                public void reconnected() {
                    hear();
                }

                @Override
                public void ended() {
                    subscriptionEnded();
                }
            });
        } catch (RuntimeException notNow) {
            return false; // asking every so often does without; tried again the next time
        }
        synchronized (signal) {
            subscription = begun;
        }
        if (closed) {
            unsubscribe();
        }
        return true;
    }

    private void subscriptionEnded() {
        synchronized (signal) {
            subscription = null;
        }
        hear();
    }

    private void unsubscribe() {
        AutoCloseable ending;
        synchronized (signal) {
            ending = subscription;
            subscription = null;
        }
        if (ending != null) {
            try {
                ending.close();
            } catch (Exception ignored) {
                // it only stops listening
            }
        }
    }

    /** One attempt to be current, with what came of it recorded and told. */
    private void update() {
        updating.lock();
        try {
            if (closed) {
                throw new IllegalStateException("the follower of " + projectId + " is closed");
            }
            if (gone) {
                throw problem;
            }
            Change change;
            try {
                change = current();
            } catch (RuntimeException failed) {
                if (!closed) {
                    problem = failed;
                }
                if (failed instanceof ProjectNotFoundException) {
                    gone = true;
                    tell(() -> listener.deleted(this));
                }
                throw failed;
            }
            if (change != null) {
                tell(() -> listener.changed(this, change));
            }
        } finally {
            updating.unlock();
        }
    }

    private void tell(Runnable what) {
        try {
            what.run();
        } catch (RuntimeException listenersOwn) {
            LOG.log(System.Logger.Level.WARNING, "A listener of " + this + " failed", listenersOwn);
        }
    }

    /** Makes the model current. Returns what changed, or null if nothing did. */
    private Change current() {
        if (username != null && client.sessionId() == null) {
            client.login(username, password); // the client signs in again only where it was signed in before
        }
        Instant asked = Instant.now();
        Change change = bringUpToDate();
        lastCurrent = asked;
        problem = null;
        return change;
    }

    private Change bringUpToDate() {
        Held now = held;
        if (now == null) {
            return load();
        }
        UpdateSpan span;
        try {
            span = client.update(projectId, branch, now.version);
        } catch (IllegalArgumentException noSuchVersion) {
            return load(); // or no such project, which loading finds out
        }
        String root = client.storedDigest(projectId, ROOT);
        if (now.root != null && root != null && !now.root.equals(root)) {
            return load();
        }
        boolean moved = !span.head().equals(now.version);
        if (moved && span.operations().isEmpty()) {
            return load();
        }
        String chain = now.chain == null ? null : HistoryChain.fold(now.chain, span.operations());
        if (chain != null && span.headChain() != null && !chain.equals(span.headChain())) {
            return load();
        }
        Change change = null;
        if (moved) {
            // An upgrade of a project whose metamodel was not recorded before is not refused by the server.
            if (!Objects.equals(now.metamodelId, client.metamodelOf(projectId))) {
                return load();
            }
            change = apply(now, span, chain);
        }
        if (change != null && change.reloaded()) {
            return change;
        }
        if (now.comparable && span.headDigest() != null && !span.head().equals(now.verified)) {
            // Only updates write, and this is one, so it needs no lock to read.
            if (!span.headDigest().equals(ProjectDigest.of(now.project))) {
                return load();
            }
            now.verified = span.head();
        }
        return change;
    }

    private Change apply(Held now, UpdateSpan span, String chain) {
        Touched touched = new Touched(now.resource);
        VersionId previous = now.version;
        lock.writeLock().lock();
        try {
            try {
                for (AbstractOperation operation : span.operations()) {
                    apply(operation, now.project, touched);
                }
                now.version = span.head();
                now.chain = chain;
                version = now.version;
                return new Change(previous, now.version, false, touched.ids, touched.types);
            } catch (RuntimeException | Error halfway) {
                // Nobody may see this. Readers wait for the one attempt to load it again.
                held = null;
                LOG.log(System.Logger.Level.WARNING, "A change to " + projectId + " after " + previous.value()
                        + " could not be applied; loading the model again", halfway);
                return load();
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    private static void apply(AbstractOperation operation, Project project, Touched touched) {
        if (!operation.subOperations().isEmpty() && !(operation instanceof CreateDeleteOperation)) {
            for (AbstractOperation part : operation.subOperations()) {
                apply(part, project, touched);
            }
            return;
        }
        // Before for what the operation removes, and after for what it adds.
        touched.by(operation);
        operation.apply(project);
        touched.by(operation);
    }

    /** Collects what operations touch. */
    private static final class Touched {
        final Set<String> ids = new HashSet<>();
        final Set<EClass> types = new HashSet<>();
        private final XMIResource resource;

        Touched(XMIResource resource) {
            this.resource = resource;
        }

        void by(AbstractOperation operation) {
            boolean whole = operation instanceof CreateDeleteOperation;
            for (ModelElementId id : operation.involvedModelElements()) {
                if (id == null || EmfProjectWithFiles.isFileId(id)) {
                    continue;
                }
                EObject element = resource.getEObject(id.value());
                if (element == null) {
                    continue;
                }
                add(element);
                if (whole) {
                    for (TreeIterator<EObject> inside = element.eAllContents(); inside.hasNext();) {
                        add(inside.next());
                    }
                }
            }
        }

        private void add(EObject element) {
            String id = resource.getID(element);
            if (id != null) {
                ids.add(id);
                types.add(element.eClass());
            }
        }
    }

    /** Checks the project out and replaces the model with it. */
    private Change load() {
        CheckoutResult checkout;
        String root;
        String chain;
        try {
            String expected = client.metamodelOf(projectId);
            if (expected == null && !client.listProjects().contains(projectId)) {
                throw new ProjectNotFoundException(projectId, null); // it has no metamodel either
            }
            requireAccepted(expected); // before a download that may be large
            checkout = client.checkout(projectId, branch);
            root = client.storedDigest(projectId, ROOT);
            chain = client.historyChain(projectId, checkout.version());
        } catch (IllegalArgumentException refused) {
            if (client.listProjects().contains(projectId)) {
                throw refused;
            }
            throw new ProjectNotFoundException(projectId, refused);
        }
        String metamodelId = client.metamodelOf(projectId); // and after, in case it was upgraded meanwhile
        requireAccepted(metamodelId);
        Project whole = checkout.project();
        String digest = ProjectDigest.of(whole);
        InMemoryProject files = takeFiles(whole);
        EmfModelMapper mapper = new EmfModelMapper();
        XMIResource resource = mapper.toResource(whole, metamodel, mapper.newResourceSet(metamodel), resourceUri());
        Held loaded = new Held(resource, files, metamodel, root, metamodelId, true, checkout.version(), chain);
        if (!digest.equals(ProjectDigest.of(loaded.project))) {
            loaded = new Held(resource, files, metamodel, root, metamodelId, false, checkout.version(), chain);
        }
        loaded.verified = checkout.version();
        VersionId previous = version;
        lock.writeLock().lock();
        try {
            held = loaded;
            shown = loaded.metamodelId;
            version = loaded.version;
        } finally {
            lock.writeLock().unlock();
        }
        return new Change(previous, loaded.version, true, Set.of(), Set.of());
    }

    private void requireAccepted(String metamodelId) {
        // The copy in the folder may be of an older metamodel, but readers have not seen that one yet.
        boolean another = shown != null && !shown.equals(metamodelId);
        if (another || accepting != null && !accepting.test(metamodelId)) {
            throw new MetamodelNotAcceptedException(projectId, metamodelId);
        }
    }

    private static boolean isRefusal(RuntimeException failed) {
        return failed instanceof AuthenticationException || failed instanceof AccessDeniedException
                || failed instanceof ProjectNotFoundException || failed instanceof MetamodelNotAcceptedException
                || failed instanceof ModelUpgradedException;
    }

    private static InMemoryProject takeFiles(Project project) {
        InMemoryProject files = new InMemoryProject();
        List<ModelElementId> ids = new ArrayList<>();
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

    private URI resourceUri() {
        return URI.createURI(URI.encodeSegment(projectId, false) + ".xmi");
    }

    // --- the folder ---------------------------------------------------------------------------------------------

    private static final String PROJECT = "project";
    private static final String SERVER = "server";
    private static final String BRANCH = "branch";
    private static final String VERSION = "version";
    private static final String CHAIN = "chain";
    private static final String FIRST = "root";
    private static final String METAMODEL = "metamodel";
    private static final String PACKAGE = "package";
    private static final String COMPARABLE = "comparable";

    /** The model in the folder, or null if there is none for this project, server and metamodel. */
    private Held fromFolder() {
        FollowerFolder.Kept kept = folder == null ? null : folder.read();
        if (kept == null) {
            return null;
        }
        Properties record = kept.record();
        String metamodelId = record.getProperty(METAMODEL);
        if (!projectId.equals(record.getProperty(PROJECT)) || !branch.equals(record.getProperty(BRANCH))
                || !client.baseUri().toString().equals(record.getProperty(SERVER))
                || !String.valueOf(metamodel.getNsURI()).equals(record.getProperty(PACKAGE))
                || record.getProperty(VERSION) == null || record.getProperty(CHAIN) == null
                || record.getProperty(FIRST) == null || accepting != null && !accepting.test(metamodelId)) {
            return null;
        }
        try {
            ResourceSet resourceSet = new EmfModelMapper().newResourceSet(metamodel);
            XMIResource resource = (XMIResource) resourceSet.createResource(resourceUri());
            try (InputStream in = Files.newInputStream(kept.model())) {
                resource.load(in, EmfWorkspaceProject.KEPT_COPY_LOAD_OPTIONS);
            }
            InMemoryProject files = new InMemoryProject();
            try (InputStream in = Files.newInputStream(kept.files())) {
                Project read = WireCodec.readProjectStream(in);
                for (ModelElementId id : read.elementIds()) {
                    files.addElement(read.elementForReading(id).deepCopy());
                }
            }
            Held loaded = new Held(resource, files, metamodel, record.getProperty(FIRST), metamodelId,
                    Boolean.parseBoolean(record.getProperty(COMPARABLE)), VersionId.of(record.getProperty(VERSION)),
                    record.getProperty(CHAIN));
            keptHeld = loaded;
            keptVersion = loaded.version;
            return loaded;
        } catch (IOException | RuntimeException unreadable) {
            LOG.log(System.Logger.Level.WARNING, "The kept model of " + projectId + " cannot be read", unreadable);
            return null;
        }
    }

    private void keepNowAndThen() {
        if (folder != null && System.nanoTime() - keptAt > KEEP_EVERY.toNanos()) {
            updating.lock();
            try {
                if (!closed) {
                    keep();
                }
            } finally {
                updating.unlock();
            }
        }
    }

    /** Writes the model to the folder if it is not there. Without its history nobody could trust it later. */
    private void keep() {
        Held now = held;
        keptAt = System.nanoTime();
        if (folder == null || now == null || now.chain == null || now.root == null
                || now == keptHeld && now.version.equals(keptVersion)) {
            return;
        }
        Properties record = new Properties();
        record.setProperty(PROJECT, projectId);
        record.setProperty(SERVER, client.baseUri().toString());
        record.setProperty(BRANCH, branch);
        record.setProperty(VERSION, now.version.value());
        record.setProperty(CHAIN, now.chain);
        record.setProperty(FIRST, now.root);
        record.setProperty(PACKAGE, String.valueOf(metamodel.getNsURI()));
        record.setProperty(COMPARABLE, String.valueOf(now.comparable));
        if (now.metamodelId != null) {
            record.setProperty(METAMODEL, now.metamodelId);
        }
        try {
            folder.write(record, out -> now.resource.save(out, Map.of(XMLResource.OPTION_ENCODING, "UTF-8")),
                    out -> WireCodec.writeProjectStream(now.files, out));
            keptHeld = now;
            keptVersion = now.version;
        } catch (IOException | RuntimeException failed) {
            // The copy before is still whole, so the next start only has more to catch up with.
            LOG.log(System.Logger.Level.WARNING, "The model of " + projectId + " could not be kept", failed);
        }
    }
}
