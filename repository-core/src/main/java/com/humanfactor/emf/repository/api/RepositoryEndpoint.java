package com.humanfactor.emf.repository.api;

import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.protocol.CommitToken;
import com.humanfactor.emf.repository.validate.ConformanceDryRun;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;

import java.util.List;

/**
 * The server operations a synchronizing client needs (spec §7): the subset of the repository
 * service that {@link com.humanfactor.emf.repository.client.SynchronizationController} drives —
 * optimistic commit, head lookup, change fetch, and {@code sync} locking.
 *
 * <p>Extracting this as an interface makes the client sync protocol transport-agnostic: the
 * controller runs unchanged over the in-process {@link RepositoryService} or over a remote
 * binding (the JSON/HTTPS {@code RepositoryHttpClient}), which speaks the same contract to a
 * server across the network. Over an authenticated transport the {@code owner} argument to
 * {@link #commit} / {@link #acquireLock} is superseded by the caller's authenticated identity
 * (the lock is owned by the session principal), so a client-chosen owner string is advisory.
 */
public interface RepositoryEndpoint {

    /**
     * The digest of a version's materialised state, computed on demand — <b>option C</b> of
     * {@code docs/design/detecting-model-drift.md}.
     *
     * <p>On demand rather than stored, because that is what makes C free for everyone who does not ask: no schema
     * change, no format commitment, and no cost on the commit path. Where a version already carries a stored
     * digest (option B, at a snapshot) an implementation may return that instead of recomputing; the two are the
     * same value by construction, and a server that recomputed it anyway would be paying twice to learn the same
     * thing.
     *
     * <p><b>The default throws rather than returning null or empty, and that is the whole point.</b> "This
     * endpoint cannot compute a digest" and "this version's state digests to nothing" are different facts, and an
     * {@code Optional} conflates them into one empty value — after which a client with drift detection switched on
     * quietly verifies nothing and reports success. A check that does not run must not look like a check that
     * found nothing wrong. An endpoint that cannot answer says so, loudly, at the moment somebody relies on it.
     *
     * @throws UnsupportedOperationException if this endpoint cannot materialise state
     */
    default String stateDigest(String projectId, VersionId version) {
        throw new UnsupportedOperationException(getClass().getSimpleName()
                + " cannot compute a state digest, so drift detection cannot be verified against it. Either "
                + "switch drift detection off for this endpoint or use one that can materialise state.");
    }

    /**
     * The digest <b>already stored</b> for a version, or null where none is — never computed on demand.
     *
     * <p>The distinction {@link #stateDigest} cannot draw. That method answers every time, computing from a full
     * resolve when option B stored nothing, so "is there a cheap answer here?" and "give me an answer whatever it
     * costs" arrive as the same call — and the expensive one is what a client gets by default on any version that
     * is not a snapshot. This is the question a cost-sensitive caller actually wants to ask.
     *
     * <p><b>Null is an answer, not a failure.</b> "No digest is stored for this version" is ordinary under option
     * B, where digests land only where snapshots do. That is why this returns null and the default below throws:
     * a server that cannot materialise state at all is a different fact, and the moment those two arrive the same
     * way, "could not check" starts reading as "checked, and fine".
     *
     * @throws UnsupportedOperationException if this endpoint has no notion of stored digests
     */
    default String storedDigest(String projectId, VersionId version) {
        throw new UnsupportedOperationException(getClass().getSimpleName()
                + " cannot say whether a digest is stored for a version. Use stateDigest, which computes one, or "
                + "an endpoint backed by a repository.");
    }

    /**
     * A version's history chain (option D), or null where none was recorded.
     *
     * <p>What a client needs this for is a <b>starting point</b>. A chain is only meaningful folded forward from
     * a known value, so a client that has just checked out asks once for the chain at its base version and folds
     * every span it applies onto it thereafter. It is not a per-update call: the head's chain travels on
     * {@link UpdateSpan#headChain()}, free, for the comparison itself.
     *
     * <p>Null means <b>this version predates chains</b>, not that its history is suspect — a version written
     * before FORMAT_4 has none and cannot grow one honestly. A comparison that reaches a null stops rather than
     * reporting a mismatch.
     *
     * @throws UnsupportedOperationException if this endpoint has no notion of a history chain
     */
    default String historyChain(String projectId, VersionId version) {
        throw new UnsupportedOperationException(getClass().getSimpleName()
                + " cannot report a history chain, so history-chain verification has no starting point. Use an "
                + "endpoint backed by a repository.");
    }

    /**
     * The exact text a version's state digests to — the thing to look at when two digests disagree and the
     * element-level report cannot say why.
     *
     * <p><b>This exists because the failure report told operators to do something the product had no way to do.</b>
     * When {@link com.humanfactor.emf.repository.drift.DriftReport#detail()} finds no element-level difference, it
     * says to compare {@code ProjectDigest.canonicalForm} on both sides — and until this method there was no route
     * to the server's side of that comparison. That is the original EMFStore complaint ("a checksum failed and
     * nothing will tell me where") reproduced one layer in: the cheap explanation had already failed, and the
     * expensive one was named but not reachable.
     *
     * <p>It also separates two failures the digest alone conflates. If the server's canonical form matches what
     * the client computes from {@link #checkoutVersion}, the two replicas agree and the divergence is in the
     * client's own state; if they differ, the checkout path itself altered something in transit. A client can
     * canonicalise its own checkout without this method — what it cannot do is learn what the <em>server</em>
     * canonicalised, which is the half that distinguishes those cases.
     *
     * <p><b>This is a diagnostic, not a hot path.</b> The canonical form is the whole model as text — 8.9 MB for a
     * 30,000-element project — so it resolves state and serialises it on every call, with nothing cached. Callers
     * are operators and support engineers looking at one version, not clients on a sync loop; {@link #stateDigest}
     * is the 71-byte answer for everything that is merely checking.
     *
     * @throws UnsupportedOperationException if this endpoint cannot materialise state
     */
    default String canonicalForm(String projectId, VersionId version) {
        throw new UnsupportedOperationException(getClass().getSimpleName()
                + " cannot materialise state, so it cannot produce a canonical form to compare. Use an endpoint "
                + "that can check out a version.");
    }

    /**
     * A version's state, materialised — the {@code checkout} a repair needs.
     *
     * <p>Present on this interface only so {@link com.humanfactor.emf.repository.drift.DriftAction#REPAIR} can
     * rebuild a corrupt base without the sync layer acquiring a second server handle. Every production endpoint
     * already has this method; the default exists for the in-test doubles that implement the sync surface and
     * nothing else, and it throws for the same reason {@link #stateDigest} does — a repair that silently did not
     * happen is worse than one that was never offered.
     *
     * @throws UnsupportedOperationException if this endpoint cannot check out a version
     */
    default CheckoutResult checkoutVersion(String projectId, VersionId version) {
        throw new UnsupportedOperationException(getClass().getSimpleName()
                + " cannot check out a version, so drift cannot be repaired against it. Use a LOG or REFUSE "
                + "policy, or an endpoint that can materialise state.");
    }

    /** Optimistic commit carrying the caller's lock-owner identity (spec §7.1, §14.8). */
    Version commit(String projectId, String branch, VersionId expectedBase,
                   ChangePackage changePackage, LogMessage log, String owner);

    /**
     * Optimistic commit with a client idempotency token (spec §14.3): a retry carrying the same token
     * returns the already-committed version instead of appending a duplicate. The default ignores the
     * token (endpoints without a {@code CommitTokenStore} simply commit); {@link RepositoryService}
     * overrides it to de-duplicate. A {@code null} token behaves like the plain commit.
     */
    default Version commit(String projectId, String branch, VersionId expectedBase,
                           ChangePackage changePackage, LogMessage log, String owner, CommitToken token) {
        return commit(projectId, branch, expectedBase, changePackage, log, owner);
    }

    /**
     * A commit that <b>declares the metamodel the client was generated from</b>, so the server can refuse a
     * build of the wrong vintage (spec §14.1's trust boundary).
     *
     * <h2>What this checks, and what it deliberately does not</h2>
     *
     * <p>The structural trust boundary already refuses a package whose operations do not fit the base state:
     * bounds, create-before-use, and no introduced edge to an id that will not exist. What it cannot see is
     * whether the client's <em>model</em> is the project's model — a build generated from an older {@code .ecore}
     * emits structurally perfect operations about features the project's metamodel does not have. That is a
     * string comparison against the id {@code uploadMetamodel} recorded, and it is all this is: no resolve, no
     * walk, no validator. Enforcing the metamodel's <em>content</em> is a different and much more expensive
     * thing, scoped in {@code docs/design/scoping-an-ecore-conformance-validator.md} and deliberately not built.
     *
     * <p><b>A null declaration is not a refusal.</b> Every client written before this method is undeclared, and a
     * server that refused them would refuse everything. So null means "this client does not say", which is
     * exactly today's behaviour, and the check applies only to a client that chose to declare. A project with no
     * recorded metamodel id is likewise unchecked — there is nothing to disagree with.
     *
     * <h2>Why the default throws rather than ignoring</h2>
     *
     * <p>Because a dropped declaration is worse than an absent one: the client believes it is protected and is
     * not. That is precisely how the idempotency token was lost over Hessian — a {@code default} that quietly
     * resolved locally and sent nothing — so this default declines the call it cannot honour instead of
     * answering it. An endpoint that can check overrides this; an endpoint that cannot says so.
     *
     * @param declaredMetamodelId the metamodel id this client was generated from, or null to declare nothing
     * @throws UnsupportedOperationException if this endpoint cannot check a declaration and one was made
     * @throws CommitRejectedException with {@link CommitRejectedException.Reason#METAMODEL_SKEW} when the
     *     declaration is not the project's recorded metamodel id
     */
    default Version commitDeclaring(String projectId, String branch, VersionId expectedBase,
                                    ChangePackage changePackage, LogMessage log, String owner, CommitToken token,
                                    String declaredMetamodelId) {
        if (declaredMetamodelId == null) {
            return commit(projectId, branch, expectedBase, changePackage, log, owner, token);
        }
        throw new UnsupportedOperationException(getClass().getSimpleName()
                + " cannot check a declared metamodel id, so declaring one to it would protect nothing. Commit "
                + "without a declaration, or use an endpoint that checks it.");
    }

    /**
     * {@link #commitDeclaring}, of a merge of another branch: the new version also records {@code mergedFrom} as its
     * second parent (spec §6). The change package may be empty, when the merge brought nothing that was not here.
     *
     * <p>The default refuses a merge rather than committing it as an ordinary version, because the branches would then
     * never be known to have met, and the next merge would bring the same changes in again.
     *
     * @param mergedFrom the version of the other branch that was merged, or null for an ordinary commit
     * @throws UnsupportedOperationException if this endpoint cannot record a merge and one was given
     */
    default Version commitMergeDeclaring(String projectId, String branch, VersionId expectedBase, VersionId mergedFrom,
                                         ChangePackage changePackage, LogMessage log, String owner, CommitToken token,
                                         String declaredMetamodelId) {
        if (mergedFrom == null) {
            return commitDeclaring(projectId, branch, expectedBase, changePackage, log, owner, token,
                    declaredMetamodelId);
        }
        throw new UnsupportedOperationException(getClass().getSimpleName() + " cannot commit a merge of another branch");
    }

    /**
     * <b>Would this commit be accepted?</b> — metamodel conformance checked against the state the change would
     * produce, with nothing written (§14.1, ADR 0019 slice 6).
     *
     * <h2>Why this exists</h2>
     * {@code REJECT} refuses a non-conformant commit with no state change. For a client that edits online and
     * commits every few seconds that is a fine contract; for an offline-first one it means a session's work is
     * pushed and bounced, and the client learns only then that an edit from twenty minutes ago is the problem.
     * This is the same validation the commit path runs, asked ahead of time, so a client can find out while it
     * can still do something about it.
     *
     * <h2>It costs what a governed commit costs</h2>
     * It resolves the base and applies the change to validate the result — the same work, minus the append. So
     * it is a <em>pre-flight</em>, not a keystroke-time check: a client calls it before pushing a session, not
     * on every edit. The browser kit's own validator (slice 6's other half) is what answers at edit time,
     * without a round trip.
     *
     * <h2>It is an answer, not a promise</h2>
     * The verdict is about one hypothetical state. The head can move, the project's metamodel artifact can be
     * replaced and the writer's posture can change between the question and the commit, so a clean dry run
     * followed by a refusal is not a contradiction. {@link ConformanceDryRun} says which readings are which, and
     * why "no violations" needs {@code governed} beside it to mean anything.
     *
     * <p>The default throws rather than answering {@code UNGOVERNED}, for the reason
     * {@link #commitDeclaring} does: a client that believes it has pre-flighted its commit and has not is worse
     * off than one that knows it cannot.
     *
     * @throws UnsupportedOperationException if this endpoint cannot validate a hypothetical state
     */
    default ConformanceDryRun dryRunConformance(String projectId, String branch, VersionId expectedBase,
                                                ChangePackage changePackage, String owner) {
        throw new UnsupportedOperationException(getClass().getSimpleName()
                + " cannot validate a hypothetical state, so a clean answer from it would mean nothing. Commit "
                + "and handle the refusal, or use an endpoint that can.");
    }

    /** The current head version of a branch (spec §7.2). */
    VersionId headOf(String projectId, String branch);

    /** The operations between two versions, oldest first (spec §7.2). */
    List<AbstractOperation> getChanges(String projectId, VersionId from, VersionId to);

    /**
     * Everything an update needs, in one call: the branch head and the span from {@code base} to it (spec §7.2).
     *
     * <h2>Why this exists, which is a story about a signature rather than a protocol</h2>
     * An update was two round trips — {@code headOf} then {@code getChanges} — and not because it wanted two
     * answers. {@link #getChanges} takes an explicit {@code to} because its other callers are <em>history</em>
     * queries: the history browser's per-version change sets, "every commit that touched E", the change-package
     * inspector. For them an arbitrary closed interval is the whole point. An update has no such freedom — its
     * interval is always {@code base → head} — so it was spending a call to fetch the argument for the next one.
     *
     * <p>On a high-latency link that was the dominant cost and the one thing compression could not touch:
     * {@code HighLatencyTransportBenchmarkTest} measures wall-clock as round-trips × RTT, and an update was paying
     * double for a value it only needed as a parameter.
     *
     * <h2>The default is the old composition, deliberately</h2>
     * Every existing implementation keeps working unchanged and with identical semantics, because the default
     * <em>is</em> what the client used to do. A transport that can answer in one exchange overrides it and the
     * caller sees only a faster update; one that cannot — a stub, a test double, a binding nobody has revisited —
     * costs exactly what it did before. That is what makes this additive rather than a protocol break.
     *
     * <h2>The race it closes, and the one it does not</h2>
     * The two-call form is <b>safe but stale</b>: head can advance between the calls, and the client then applies
     * the older closed interval and catches up next time. That is benign precisely because {@code to} is explicit —
     * an implicit "everything up to now" would have the client applying a span whose endpoint it could not name.
     * A single call removes the staleness for any implementation that reads head once, which is what the ones here
     * do. It does not make the answer a snapshot of a frozen server: head may advance the instant after it is read,
     * and a caller who needs that ruled out wants the {@code sync} lock, not this.
     */
    /**
     * <p>The span this default builds carries <b>no head digest</b>. It is composed from {@code headOf} and
     * {@code getChanges}, neither of which knows whether a digest is stored, and the only way to find out from
     * here would be the round trip — possibly an expensive one — that the field exists to save. An implementation
     * holding the head version already has the answer for free and should supply it; one that does not should say
     * null rather than buy it. A client reads null as "verify later if you want to", which is true either way.
     */
    default UpdateSpan update(String projectId, String branch, VersionId base) {
        VersionId head = headOf(projectId, branch);
        return head.equals(base)
                ? new UpdateSpan(head, List.of())
                : new UpdateSpan(head, getChanges(projectId, base, head));
    }

    /** Acquires the project's {@code sync} lock for {@code owner} (spec §7.3). */
    LockToken acquireLock(String projectId, String owner);

    /**
     * Extends a lock lease this caller still holds, so a long critical section does not lose the project.
     *
     * <p>Returns {@code null} when this endpoint cannot renew — the default, and truthful for a transport or a
     * server that predates renewal: the caller's lease then runs exactly as it was granted, which is the previous
     * behaviour rather than a silent failure. A caller must therefore read {@code null} as "no renewal here" and
     * carry on, not as "the lease was lost".
     *
     * @throws LockUnavailableException if the lease has already been lost to another client
     */
    default LockToken renewLock(String projectId, LockToken held) {
        return null;
    }

    /** Releases a previously acquired {@code sync} lock (spec §7.3). */
    void releaseLock(String projectId, LockToken token);
}
