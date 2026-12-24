package com.humanfactor.emf.repository.validate;

import java.util.List;
import java.util.Objects;

/**
 * The answer to "<b>would this commit be accepted?</b>" — asked before pushing, answered without writing
 * anything (§14.1, ADR 0019 slice 6).
 *
 * <h2>Why a client needs to be able to ask</h2>
 * Under the {@code REJECT} posture a non-conformant commit is refused with no state change, which is correct and,
 * for an offline-first writer, brutal: a session's worth of work is pushed and bounced, and the client learns
 * only then that some edit twenty minutes ago put a string where an {@code EInt} belongs. A dry run turns that
 * into a question the client can ask at any point, as often as it likes, and pay for.
 *
 * <h2>Three readings, not one, because "no violations" is not one fact</h2>
 * A single boolean would conflate states a client has to tell apart:
 *
 * <ul>
 *   <li><b>Not governed.</b> No validator covers the project, so nothing was checked. An empty violation list
 *       here means <em>nobody looked</em> — the same lower-bound trap as an asynchronous audit's backlog
 *       (slice 5), and the reason {@link #governed()} is a separate field rather than inferred from an empty
 *       list.</li>
 *   <li><b>Governed and flagged.</b> The project has a validator and this writer's posture is {@code FLAG}, so
 *       the commit would be accepted <em>and recorded as non-conformant</em>. A client that treats
 *       "would be accepted" as "is fine" ships the violation and leaves a finding behind for someone else.</li>
 *   <li><b>Governed and enforced.</b> The posture is {@code REJECT}: violations mean refusal.</li>
 * </ul>
 *
 * <p>So the verdict reports the posture's consequence ({@link #enforced()}) separately from the findings, and
 * {@link #wouldBeAccepted()} and {@link #wouldBeFlagged()} are the two questions a client actually has.
 *
 * <h2>What it is not</h2>
 * <b>Not a promise.</b> It is a statement about one hypothetical state — the base the client named with the
 * change it currently holds — and three things can make it stale before the commit arrives: the head moves (the
 * commit is then refused for a stale base, not for conformance), the project's metamodel artifact is replaced,
 * or the writer's posture changes. A clean dry run followed by a refused commit is therefore not a contradiction,
 * and a client must still handle the refusal.
 *
 * <p><b>It proves nothing.</b> A clean dry run never advances the conformance watermark (slice 4): the state it
 * validated was never appended, so there is no version to vouch for, and recording one would be a claim about
 * history that does not exist.
 *
 * @param governed whether any validator covers the project at all — {@code false} means nothing was checked
 * @param enforced whether this writer's posture would <em>refuse</em> on a violation rather than record it
 * @param violations what the project's schema says is wrong with the resulting state; empty when it says nothing. When
 *     {@code enforced}, only what the commit would be refused for: duplicate keys that were there before the change are
 *     left out, as the commit does not refuse them ({@link DuplicateKeys})
 */
public record ConformanceDryRun(boolean governed, boolean enforced, List<Violation> violations) {

    /** The reading for a project nothing governs: no validator, so no violations and no claim either. */
    public static final ConformanceDryRun UNGOVERNED = new ConformanceDryRun(false, false, List.of());

    public ConformanceDryRun {
        violations = List.copyOf(Objects.requireNonNull(violations, "violations"));
    }

    /**
     * Whether the server would accept this commit <em>as far as conformance is concerned</em>.
     *
     * <p>True for an ungoverned project, for a clean governed one, and for a violating one whose writer is only
     * flagged — which is why {@link #wouldBeFlagged()} exists beside it. It says nothing about the stale-base
     * check, the lock, the quotas or the metamodel-skew check, each of which can refuse a commit this would
     * accept.
     */
    public boolean wouldBeAccepted() {
        return !enforced || violations.isEmpty();
    }

    /**
     * Whether the commit would land <b>and</b> be recorded as non-conformant — accepted, with a finding naming
     * this writer. The state a client should usually treat as a failure of its own even though the server does
     * not.
     */
    public boolean wouldBeFlagged() {
        return governed && !enforced && !violations.isEmpty();
    }
}
