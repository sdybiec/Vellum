package com.humanfactor.emf.repository.web.mergecore;

import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.merge.BranchMerge;
import com.humanfactor.emf.repository.merge.DanglingEdges;
import com.humanfactor.emf.repository.merge.Decision;
import com.humanfactor.emf.repository.merge.HeadlessMergePolicy;
import com.humanfactor.emf.repository.merge.MergeChoice;
import com.humanfactor.emf.repository.merge.MergeResult;
import com.humanfactor.emf.repository.merge.Merger;
import com.humanfactor.emf.repository.merge.RecordedOperations;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.Canonization;
import com.humanfactor.emf.repository.operation.FeatureTouch;
import com.humanfactor.emf.repository.operation.StateChanges;
import com.humanfactor.emf.repository.transport.Json;
import com.humanfactor.emf.repository.transport.WireCodec;
import com.humanfactor.emf.repository.version.VersionId;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import jsinterop.annotations.JsType;

/**
 * A stateful browser handle onto the transpiled offline-sync engine (ADR 0015 phase 2.7) — the broadened verb surface
 * over the one-shot {@link MergeCoreBundle#mergeJson}. It wraps the real {@link ProjectSpace} (the crash-recoverable
 * local workspace: base state + pending operation log + base version) and the real {@link Merger}, exposing the local
 * edit → reconcile loop the desktop and CLI run, now driven from JavaScript in the Web Worker.
 *
 * <p>The server transport stays in the host: the worker fetches the incoming operations (over `RepositoryEndpoint`),
 * hands them to {@link #applyIncoming}, and the synchronous engine reconciles them against the local pending edits —
 * the "async I/O hoisted around the synchronous engine" the runtime is built for. The reconcile is the <em>same</em>
 * 4-arg {@link Merger#merge(Project, List, List, com.humanfactor.emf.repository.merge.HeadlessMergePolicy)} the
 * merge-parity fixtures were generated with, so a session that records the fixture's local edits and applies its
 * incoming span reproduces the golden result exactly.
 */
@JsType(namespace = "vellum")
public final class WorkspaceSession {

  private final ProjectSpace projectSpace;
  /** Not final: {@link #useSchema} replaces it with one that knows the project's containment. */
  private Merger merger = new Merger();
  /** The project's schema, once {@link #useSchema} was told it. */
  private com.humanfactor.emf.repository.validate.ConformanceSchema schema = null;

  // The unresolved-conflict inbox (spec §9): when a reconcile ABORTs on a hard conflict, the incoming span, the head it
  // rebases onto, and the conflict decisions are remembered here so {@link #conflicts} can surface them and
  // {@link #resolve} can re-merge the *same* span under a resolving policy. Cleared once a reconcile MERGEs.
  private List<AbstractOperation> pendingIncoming = null;
  private String pendingHead = null;
  private List<Decision> lastDecisions = new ArrayList<>();
  /** Whether a reconcile's reply carries the whole merged project; see {@link #omitProjectFromReplies}. */
  private boolean projectInReplies = true;

  WorkspaceSession(ProjectSpace projectSpace) {
    this.projectSpace = projectSpace;
  }

  /**
   * Records local edits: decodes the WireCodec-JSON operation array, applies each to the workspace, and logs it to the
   * pending list — mirroring the desktop's "edit the model, then record the operation" flow (`ProjectSpace.record` logs
   * but does not apply, so applying is the caller's step). After this the workspace is at {@code base + local} and the
   * pending list is the local edits, exactly the state {@link #applyIncoming} reconciles.
   */
  public void recordAll(String opsJson) {
    List<AbstractOperation> ops = WireCodec.decodeOps(Json.parse(opsJson));
    for (AbstractOperation op : ops) {
      // Applied and logged as the model holds it: an app's hand-written old value or index is corrected first, so the
      // pending edits undo exactly and the base derived by undoing them is the server's (RecordedOperations).
      AbstractOperation recorded = RecordedOperations.correctedAndApplied(op, projectSpace.project());
      if (recorded != null) {
        projectSpace.record(recorded);
      }
    }
  }

  /**
   * Reconciles a server-fetched incoming span against the local pending edits under the named policy (the update /
   * resolve step of the sync loop, spec §7.2 / §9), and returns the result in the merge-parity JSON shape
   * ({@code status, decisionCount, mergedProject, mergedPending}). On {@code MERGED} the session is rebased onto the new
   * head: pending is replaced with the merged operations (the workspace is already at the merged state, so they are
   * logged, not re-applied) and the base version advances. On {@code ABORTED} nothing is touched.
   *
   * @param incomingJson the incoming operations, in WireCodec JSON
   * @param policy       {@code PreferLocal} / {@code PreferIncoming} / {@code AbortOnHardConflict}
   * @param headVersion  the server head version the merge rebases onto (used only on {@code MERGED})
   */
  public String applyIncoming(String incomingJson, String policy, String headVersion) {
    List<AbstractOperation> incoming = WireCodec.decodeOps(Json.parse(incomingJson));
    return reconcile(incoming, policy, headVersion);
  }

  /**
   * The conflict inbox from the last reconcile that ABORTed (spec §9.1), in JSON: an array of decisions, each a cluster
   * of mutually-conflicting {@code local} vs {@code incoming} operations (WireCodec-encoded). Empty when the last
   * reconcile merged cleanly or none has run. A UI presents these and the user picks a side; {@link #resolve} applies
   * the choice as a policy.
   */
  public String conflicts() {
    return Json.write(encodeDecisions(lastDecisions));
  }

  /**
   * Dry-run reconcile (spec §7.2, {@code WorkspaceSdk.previewUpdate} → {@code MergePreview}): merges the incoming span
   * against the local pending edits under {@code policy} on a <b>copy</b> of the workspace, so the live session is left
   * completely untouched (no rebase, no inbox change) — a caller can show "what would happen" before committing to an
   * {@link #applyIncoming}. Returns the would-be merge result plus the conflict clusters:
   * {@code {status, decisionCount, conflicts, mergedProject, mergedPending}}.
   */
  public String previewIncoming(String incomingJson, String policy) {
    Project preview = projectSpace.project().copy(); // never the live workspace — preview must not mutate the session
    List<AbstractOperation> local = projectSpace.pendingOperations();
    List<AbstractOperation> incoming = WireCodec.decodeOps(Json.parse(incomingJson));
    MergeResult result = merger.merge(preview, local, incoming, MergeCoreBundle.policyFor(policy));
    return Json.write(Json.obj(
        "status", result.status().name(),
        "decisionCount", result.decisions().size(),
        "conflicts", encodeDecisions(result.decisions()),
        "mergedProject", WireCodec.encodeProject(preview),
        "mergedPending", WireCodec.encodeOps(result.mergedPending())));
  }

  /** Encodes a list of merge decisions as an array of {@code { local, incoming }} clusters (WireCodec op arrays). */
  private static List<Object> encodeDecisions(List<Decision> decisions) {
    List<Object> out = new ArrayList<>();
    for (Decision d : decisions) {
      out.add(Json.obj(
          "local", WireCodec.encodeOps(d.localOperations()),
          "incoming", WireCodec.encodeOps(d.incomingOperations())));
    }
    return out;
  }

  /**
   * Resolves the pending conflicts (spec §9.2) by re-merging the <em>same</em> incoming span (remembered from the
   * aborted reconcile) against the current local edits under {@code policy} — {@code PreferLocal} keeps the local side,
   * {@code PreferIncoming} the server side. On a clean merge the workspace rebases onto the remembered head exactly as
   * {@link #applyIncoming} does, and the inbox clears. A no-op (returns {@code UP_TO_DATE}) when there is nothing to
   * resolve. Returns the reconcile result in the same merge JSON shape.
   */
  public String resolve(String policy) {
    if (pendingIncoming == null) {
      return reply("UP_TO_DATE", 0, projectSpace.pendingOperations());
    }
    return reconcile(pendingIncoming, policy, pendingHead);
  }

  /**
   * Resolves the pending conflicts element by element, as the desktop's {@code
   * EmfWorkspaceProject.resolveKeepingTheirs} does: re-merges the remembered incoming span, keeping the server's side
   * of each decision whose local operations write one of the element IDs in {@code idsJson} (a JSON array of
   * strings), and the local side of every other. A decision is taken as a whole, so naming any element of a cluster
   * {@link #conflicts} reports takes the server's side for the whole cluster. A no-op (returns {@code UP_TO_DATE})
   * when there is nothing to resolve. Returns the reconcile result in the same merge JSON shape as {@link #resolve}.
   */
  public String resolveKeepingTheirs(String idsJson) {
    if (pendingIncoming == null) {
      return reply("UP_TO_DATE", 0, projectSpace.pendingOperations());
    }
    return reconcile(pendingIncoming, keeping(idsJson), pendingHead);
  }

  /**
   * Merges another branch into the workspace and commits nothing: what it brings in is applied and logged as pending
   * edits, as {@code SynchronizationController.mergeBranch} does on the desktop, through the same {@link BranchMerge}.
   * In {@code policy} and in the conflicts, local is this branch and incoming the other.
   *
   * @param requestJson {@code {state, theirs, ours, met}}: the other branch's project; the operations each side committed
   *     since the two last met, or null where that version is not on its chain; and the project at that version, for
   *     working those out ({@link StateChanges})
   * @param keepingTheirsJson ids of elements whose conflicts take the other branch's side, the rest keeping this one's,
   *     as a JSON array; or null to decide by {@code policy}
   * @param dryRun whether to change nothing and only report
   * @return {@code {status, decisionCount, conflicts, mergedPending}}, the last being what was brought in
   */
  public String mergeBranch(String requestJson, String policy, String keepingTheirsJson, boolean dryRun) {
    Map<?, ?> request = (Map<?, ?>) Json.parse(requestJson);
    Project state = WireCodec.decodeProject(request.get("state"));
    Project met = request.get("met") == null ? null : WireCodec.decodeProject(request.get("met"));
    List<AbstractOperation> theirs = request.get("theirs") == null
        ? StateChanges.between(met, state, shape()) : WireCodec.decodeOps(request.get("theirs"));
    List<AbstractOperation> ours;
    if (request.get("ours") == null) {
      ours = StateChanges.between(met, projectSpace.project(), shape());
    } else {
      ours = new ArrayList<>(WireCodec.decodeOps(request.get("ours")));
      ours.addAll(projectSpace.pendingOperations());
    }
    HeadlessMergePolicy deciding = keepingTheirsJson == null
        ? MergeCoreBundle.policyFor(policy) : keeping(keepingTheirsJson);
    MergeResult result = BranchMerge.merge(merger, state, theirs, ours, deciding);
    if (result.isMerged() && !dryRun) {
      for (AbstractOperation op : result.mergedPending()) {
        op.apply(projectSpace.project());
        projectSpace.record(op);
      }
      pendingIncoming = null; // an inbox filled before this was about other pending edits
      pendingHead = null;
      lastDecisions = new ArrayList<>();
    }
    return Json.write(Json.obj(
        "status", result.status().name(),
        "decisionCount", result.decisions().size(),
        "conflicts", encodeDecisions(result.isAborted() ? result.decisions() : List.of()),
        "mergedPending", WireCodec.encodeOps(result.mergedPending())));
  }

  /**
   * What the schema says of references. Without one a move between two parents reads as a removal and an addition, and a
   * reference that held one target before and after counts as holding one.
   */
  private StateChanges.Shape shape() {
    return new StateChanges.Shape() {
      @Override
      public boolean containsThrough(String type, String feature) {
        return schema != null && schema.containsThrough(type, feature);
      }

      @Override
      public boolean holdsOne(String type, String feature) {
        return schema == null || !schema.holdsMany(type, feature);
      }
    };
  }

  private static HeadlessMergePolicy keeping(String theirsJson) {
    Set<String> ids = new HashSet<>();
    for (Object each : (List<?>) Json.parse(theirsJson)) {
      ids.add(String.valueOf(each));
    }
    return decision -> takesTheirs(decision, ids) ? MergeChoice.ACCEPT_INCOMING : MergeChoice.ACCEPT_LOCAL;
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

  /**
   * The shared reconcile step (spec §7.2/§9): merge the incoming span against local under the policy, and either rebase
   * onto {@code headVersion} (on MERGED, clearing the inbox) or remember the span + head + decisions as the conflict
   * inbox (on ABORTED). Returns the merge result JSON ({@code status, decisionCount, mergedProject, mergedPending}).
   */
  private String reconcile(List<AbstractOperation> incoming, String policy, String headVersion) {
    return reconcile(incoming, MergeCoreBundle.policyFor(policy), headVersion);
  }

  private String reconcile(List<AbstractOperation> incoming, HeadlessMergePolicy policy, String headVersion) {
    Project workspace = projectSpace.project();
    List<AbstractOperation> local = projectSpace.pendingOperations();
    MergeResult result = merger.merge(workspace, local, incoming, policy);
    String out = reply(result.status().name(), result.decisions().size(), result.mergedPending());
    if (result.isMerged()) {
      projectSpace.clearPending();
      for (AbstractOperation op : result.mergedPending()) {
        projectSpace.record(op); // log only — the workspace already holds the merged state
      }
      projectSpace.setBaseVersion(VersionId.of(headVersion));
      pendingIncoming = null; // inbox cleared — the decisions were auto-resolved, not left pending
      pendingHead = null;
      lastDecisions = new ArrayList<>();
    } else {
      pendingIncoming = incoming; // remember for resolve()
      pendingHead = headVersion;
      lastDecisions = result.decisions(); // the unresolved conflict inbox
    }
    return out;
  }

  /**
   * Leaves {@code mergedProject} out of every later {@link #applyIncoming} and {@link #resolve} reply. Encoding the
   * whole project was nearly all of a browser update's cost (design ledger, 2026-12-10), and the host returns it to its
   * caller only when asked, reading {@link #project} then. Without this call the replies keep the field, which is what
   * the parity gates compare against the goldens.
   */
  public void omitProjectFromReplies() {
    projectInReplies = false;
  }

  /**
   * Tells this session's merges what each reference is and which lists have keys, from the project's conformance schema
   * as {@code ConformanceSchemaCodec} writes it — the JSON {@code GET /projects/{id}/conformanceSchema} returns. A merge then
   * compares versions, as the desktop's merge on a live EMF model does, and decides between moves that would close a containment loop: two users
   * each moving one item under the other is legal on each side, and the merge is what composes the loop. Without the
   * schema a plain project knows no containment and the loop reaches the server. A merge that would leave two elements
   * of one list with the same {@code eKeys} becomes a conflict to decide, where it used to land. An empty or null argument leaves the
   * session as it was, for a project shared without a metamodel.
   */
  public void useSchema(String schemaJson) {
    if (schemaJson == null || schemaJson.isEmpty() || "null".equals(schemaJson)) {
      return;
    }
    schema = com.humanfactor.emf.repository.validate.ConformanceSchemaCodec.decode(schemaJson);
    merger = new Merger().withContainment(schema).withKeys(schema).withStructure(schema);
  }

  /** A reconcile reply: status, decision count, the pending batch and, unless omitted, the whole merged project. */
  private String reply(String status, int decisionCount, List<AbstractOperation> pending) {
    Map<String, Object> out = Json.obj("status", status, "decisionCount", decisionCount);
    if (projectInReplies) {
      out.put("mergedProject", WireCodec.encodeProject(projectSpace.project()));
    }
    out.put("mergedPending", WireCodec.encodeOps(pending));
    return Json.write(out);
  }

  /** The current workspace project, in WireCodec JSON. */
  public String project() {
    return Json.write(WireCodec.encodeProject(projectSpace.project()));
  }

  /**
   * The named elements of the current workspace project, in WireCodec JSON: {@code {"elements": [...], "absent":
   * [...]}}, each id either encoded or listed as absent. What a host hands an app after an update so the app can bring
   * its own live model up to date by the elements that changed instead of reading the whole project (ADR 0022 §11f:
   * at 100,000 elements the whole read was 6.4 s against a 12.6 ms merge).
   */
  public String elementsJson(String idsJson) {
    Project project = projectSpace.project();
    List<Object> encoded = new ArrayList<>();
    List<Object> absent = new ArrayList<>();
    for (Object raw : (List<?>) Json.parse(idsJson)) {
      String id = (String) raw;
      ModelElementId key = ModelElementId.fromString(id);
      if (project.contains(key)) {
        encoded.add(WireCodec.encodeElement(project.element(key)));
      } else {
        absent.add(id);
      }
    }
    Map<String, Object> out = Json.obj("elements", encoded, "absent", absent);
    return Json.write(out);
  }

  /** The current pending (uncommitted local) operations, in WireCodec JSON. */
  public String pending() {
    return Json.write(WireCodec.encodeOps(projectSpace.pendingOperations()));
  }

  /**
   * The committed base-version state, in WireCodec JSON — the workspace with its pending edits unwound (newest-first),
   * on a copy so the live workspace is untouched. This is what the host persists as the {@code WorkspaceStore}
   * snapshot: reopening from it and replaying the pending log reproduces the current working state, matching the
   * engine's {@code ProjectSpace.recover(baseState, pendingLog)} contract.
   */
  public String baseProject() {
    Project base = projectSpace.project().copy();
    List<AbstractOperation> pending = projectSpace.pendingOperations();
    for (int i = pending.size() - 1; i >= 0; i--) {
      pending.get(i).reverse().apply(base);
    }
    return Json.write(WireCodec.encodeProject(base));
  }

  /**
   * Removes every reference left naming an element the pending edits delete, and every one that an element they create
   * brought to an element the project does not hold, as recorded edits, and returns them in
   * WireCodec JSON ({@code []} when there were none) — what the host calls before it commits.
   *
   * <p>An app writes its own operations, and a delete written without first removing the references to the element
   * reached the server whole: the commit check stops a package that <em>adds</em> an edge to a missing element, not one
   * that leaves an edge behind by deleting its target. A merge repaired it on the way, since the merge scrubs what it
   * orphans, so the same app code left head sound or not by accident of whether someone else had committed first
   * (design ledger, 2026-12-11). The desktop has done this at commit since 2026-12-09, with the same helper.
   *
   * <p>Each removal is applied to the workspace and logged like any edit, so the caller must also append the returned
   * operations to its durable log: they are part of the batch the commit carries, and the base a reopen rebuilds after
   * the commit is the batch applied. Only edges to what <em>this batch</em> deleted, or of what it created: an element
   * deleted and created again inside it is present and left alone, and any other edge is not this commit's to resolve.
   * Calling it again finds nothing, so a commit retried after a refusal does not scrub twice.
   */
  public String scrubDeleted() {
    List<AbstractOperation> scrubs = DanglingEdges.scrubForCommit(projectSpace.project(), projectSpace.pendingOperations());
    for (AbstractOperation scrub : scrubs) {
      projectSpace.record(scrub);
    }
    return Json.write(WireCodec.encodeOps(scrubs));
  }

  /**
   * The change package to send at commit, in the <em>exact</em> {@code WireCodec} envelope the server decodes
   * ({@code {operations, logMessage}}, spec §5.3/§7.1): the pending edits <b>canonized</b> for the wire (inverse-adjacent
   * pairs collapsed, sequential sets merged — as {@code SynchronizationController.commit} does) plus a {@link LogMessage}.
   * Built with the real {@link Canonization} and {@link WireCodec}, so it is byte-identical to the desktop/CLI commit
   * body — the parity the transpile exists to guarantee. The client timestamp is left {@code null} (the server records
   * the authoritative version time); the browser engine has no wall clock, and the emulated {@code Instant} does not
   * format ISO-8601.
   *
   * @param author  the commit author identity
   * @param message the commit log message
   */
  public String changePackageJson(String author, String message) {
    ChangePackage cp = new ChangePackage(
        Canonization.canonize(projectSpace.pendingOperations()), new LogMessage(author, null, message));
    return Json.write(WireCodec.encodeChangePackage(cp));
  }

  /**
   * Confirms a successful server commit (spec §7.1): drops the pending edits (now durable on the server) and advances
   * the base version to the committed one. After this the workspace and its base coincide.
   */
  public void markCommitted(String newVersion) {
    projectSpace.clearPending();
    projectSpace.setBaseVersion(VersionId.of(newVersion));
  }

  /**
   * Moves the base by {@code opsJson} to {@code newVersion}, with no pending edits in the way: what a reopen does to
   * rebuild a base from a checkpoint and the journal of the syncs since (the host's {@code snapshot-journal}). Each
   * entry holds exactly the operations the sync applied to the base — the incoming span of an update, the committed
   * batch of a commit — so applying them in order reproduces it without encoding the whole project at every sync.
   *
   * @throws IllegalStateException with pending edits: the journal is replayed before the pending log, and an entry
   *     applied under pending edits would land in the workspace and not in the base
   */
  public void advanceBase(String opsJson, String newVersion) {
    if (!projectSpace.pendingOperations().isEmpty()) {
      throw new IllegalStateException("advanceBase with pending edits: replay the journal before the pending log");
    }
    for (AbstractOperation op : WireCodec.decodeOps(Json.parse(opsJson))) {
      op.apply(projectSpace.project());
    }
    projectSpace.setBaseVersion(VersionId.of(newVersion));
  }

  /** The base version the workspace is currently anchored at. */
  public String baseVersion() {
    return projectSpace.baseVersion().value();
  }

  /** Whether the workspace has uncommitted local edits. */
  public boolean hasPending() {
    return projectSpace.hasPendingOperations();
  }

  /** Discards uncommitted edits, restoring the workspace to its base version (spec §5.3), and clears the conflict inbox. */
  public void revert() {
    projectSpace.revert();
    pendingIncoming = null;
    pendingHead = null;
    lastDecisions = new ArrayList<>();
  }
}
