package com.humanfactor.emf.repository.web.mergecore;

import com.humanfactor.emf.repository.conflict.FineGrainedConflictStrategy;
import com.humanfactor.emf.repository.conflict.Severity;
import com.humanfactor.emf.repository.merge.AbortOnHardConflictPolicy;
import com.humanfactor.emf.repository.merge.HeadlessMergePolicy;
import com.humanfactor.emf.repository.merge.MergeResult;
import com.humanfactor.emf.repository.merge.Merger;
import com.humanfactor.emf.repository.merge.PreferIncomingPolicy;
import com.humanfactor.emf.repository.merge.PreferLocalPolicy;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.transport.Json;
import com.humanfactor.emf.repository.transport.WireCodec;
import com.humanfactor.emf.repository.version.VersionId;

import java.util.ArrayList;
import java.util.List;

import jsinterop.annotations.JsType;

/**
 * The JavaScript entrypoint of the transpiled merge core (ADR 0015 phase 2.6). It exists so the KIE J2CL `build`
 * goal has a `@JsType` surface to compile the real merge closure from; the copied `repository-core` merge/conflict/
 * operation/model/change/version/transport classes are transpiled alongside it into the bundle.
 *
 * <p>The methods touch the real, server-validated types so the engine's core is genuinely exercised across the
 * JsInterop boundary — the same code the desktop and CLI run, now in JavaScript.
 */
@JsType(namespace = "vellum")
public final class MergeCoreBundle {

  private MergeCoreBundle() {
  }

  /**
   * The <b>state digest</b> of a project, computed in the browser by the same code the server runs.
   *
   * <p>This is the entry point §4 of {@code docs/design/the-browser-digest.md} was waiting on. Until
   * {@link com.humanfactor.emf.repository.drift.Sha256} existed, {@code ProjectDigest} could not be in the
   * browser closure at all — it used {@code java.security.MessageDigest}, which J2CL does not emulate — so a
   * digest whose entire purpose is to be compared across this boundary could only be computed on one side of it.
   *
   * <p>Exposed as a primitive over the wire JSON rather than folded into {@link #mergeJson}, because the two are
   * answering different questions and a caller needs the digest without a merge: after a checkout, and after an
   * update, which are the two points the drift feature verifies at.
   *
   * @param projectJson a project in WireCodec JSON
   * @return {@code sha256:} followed by 64 lowercase hex characters — byte-identical to what the JVM returns
   */
  public static String digestJson(String projectJson) {
    return com.humanfactor.emf.repository.drift.ProjectDigest.of(
        WireCodec.decodeProject(Json.parse(projectJson)));
  }

  /**
   * The canonical text the digest is taken over — the input, exposed so a mismatch is debuggable.
   *
   * <p>A digest that differs and cannot be explained is worse than no digest, because the first thing anyone
   * needs is <em>which</em> part of the model the two sides disagree about. The JVM exposes the same thing for
   * the same reason.
   */
  public static String canonicalFormJson(String projectJson) {
    return com.humanfactor.emf.repository.drift.ProjectDigest.canonicalForm(
        WireCodec.decodeProject(Json.parse(projectJson)));
  }

  /**
   * <b>Metamodel conformance, in the browser</b> (§14.1, ADR 0019 slice 6): validates a project in
   * {@code WireCodec} JSON against a {@link com.humanfactor.emf.repository.validate.ConformanceSchema} in the
   * codec's JSON, and returns the violations.
   *
   * <p>This is the entry point §5 of ADR 0019 was waiting on. The browser kit could fetch a project's
   * {@code .ecore} and had nothing to interpret it, because the interpreter needed EMF and EMF does not
   * transpile. The fix was not a second validator in TypeScript — two implementations of one set of schema rules
   * diverge, and a client-side validator that disagrees with the server either blocks a legal write or passes one
   * the server refuses. It was to separate the rules from the schema <em>reader</em>: the EMF side projects an
   * {@code .ecore} into data, {@code SchemaModelValidator} interprets that data, and this exposes the identical
   * interpreter to JavaScript. The server runs the same class over the same projection.
   *
   * <p>Sound only because {@code WireCodec} carries each attribute value's <em>kind</em> on the wire and
   * reconstructs the real boxed type on decode, so a value that is an {@code Integer} here is an {@code Integer}
   * there. Had the wire carried bare JSON numbers, the type checks would answer differently in the two runtimes
   * and this could only have checked multiplicities.
   *
   * @param projectJson the project to check, in WireCodec JSON
   * @param schemaJson  the metamodel as data, as {@code ConformanceSchemaCodec} writes it
   * @return {@code {"violations":[{code, element, feature, message}, …]}} as a JSON string
   */
  public static String validateJson(String projectJson, String schemaJson) {
    Project project = WireCodec.decodeProject(Json.parse(projectJson));
    com.humanfactor.emf.repository.validate.ConformanceSchema schema =
        com.humanfactor.emf.repository.validate.ConformanceSchemaCodec.decode(schemaJson);
    // No structure root: a browser workspace holds the domain project the engine opened, not a client kit's
    // structured checkout. Passing one that is not there would make every element look reserved.
    com.humanfactor.emf.repository.validate.SchemaModelValidator rules =
        new com.humanfactor.emf.repository.validate.SchemaModelValidator(schema);
    return Json.write(Json.obj("violations", encodeViolations(rules.validate(project))));
  }

  /** The stronger of two conflict severities — a pure merge-core primitive, callable from JS. */
  public static String maxSeverity(String a, String b) {
    Severity max = Severity.max(Severity.valueOf(a), Severity.valueOf(b));
    return max.name();
  }

  /**
   * The <b>parity-gate</b> entry (ADR 0015 phase 2.8): replays one golden merge fixture through the transpiled
   * {@link Merger} and returns the result as a JSON string. It mirrors the Java generator
   * ({@code MergeParityFixturesTest.buildFixture}) step for step — decode the base project + local + incoming ops from
   * their {@code WireCodec} JSON, apply the local ops so the workspace is at base+local, run the merge under the named
   * policy, and encode {@code {status, decisionCount, mergedProject, mergedPending}}. Because this is the *same* merge
   * and {@code WireCodec} the goldens were generated with, the JS runner's field-by-field comparison must match exactly.
   *
   * @param baseJson     the base project, in WireCodec JSON (a JSON string)
   * @param localJson    the local operations, in WireCodec JSON
   * @param incomingJson the incoming operations, in WireCodec JSON
   * @param policy       {@code PreferLocal} / {@code PreferIncoming} / {@code AbortOnHardConflict}
   * @return the merged result as a JSON string, in the fixtures' {@code expected} shape
   */
  public static String mergeJson(String baseJson, String localJson, String incomingJson, String policy) {
    Project workspace = WireCodec.decodeProject(Json.parse(baseJson));
    List<AbstractOperation> local = WireCodec.decodeOps(Json.parse(localJson));
    List<AbstractOperation> incoming = WireCodec.decodeOps(Json.parse(incomingJson));
    for (AbstractOperation op : local) {
      op.apply(workspace); // the merger expects the workspace already at base + local
    }
    MergeResult result = new Merger().merge(workspace, local, incoming, policyFor(policy));
    return Json.write(Json.obj(
        "status", result.status().name(),
        "decisionCount", result.decisions().size(),
        "mergedProject", WireCodec.encodeProject(workspace),
        "mergedPending", WireCodec.encodeOps(result.mergedPending()),
        // The state digest travels with the result because the generator puts it in `expected`, and the gate's
        // text stage compares this string against that object verbatim. Leaving it out would have made every
        // fixture diverge in text the moment the goldens gained the field — which is exactly what happened, and
        // is the text stage doing its job on its own author.
        "mergedDigest", com.humanfactor.emf.repository.drift.ProjectDigest.of(workspace)));
  }

  /**
   * Opens a stateful {@link WorkspaceSession} over the transpiled offline-sync engine (ADR 0015 phase 2.7) — the
   * broadened verb surface beyond the one-shot {@link #mergeJson}. The worker holds the returned session and drives the
   * local edit → reconcile loop through its methods (`recordAll` / `applyIncoming` / `project` / `pending` / …), with
   * the server transport supplied by the host around it.
   *
   * @param baseJson    the committed base project, in WireCodec JSON
   * @param projectId   the project identifier the workspace is opened for
   * @param baseVersion the base version id the workspace starts at (non-empty)
   */
  public static WorkspaceSession openSession(String baseJson, String projectId, String baseVersion) {
    Project base = WireCodec.decodeProject(Json.parse(baseJson));
    return new WorkspaceSession(new ProjectSpace(projectId, base, VersionId.of(baseVersion)));
  }

  /**
   * <b>What a governed server would say to a commit</b>: applies {@code opsJson} to {@code baseJson} and judges the
   * result against the schema, with the same two rule sets the server runs — {@code SchemaModelValidator} over the
   * state the commit would produce, {@code UnstoredFeatureWrites} over the operations themselves, and {@code
   * ContainmentLoops} over the moves among them. For a test
   * server that should refuse what production refuses (the testkit's {@code MemoryVellumServer}), and for an app
   * that wants to know before it sends.
   *
   * <p>The sets are returned apart because the server treats them apart: a write to a feature the class does not
   * store, and a move that leaves an element inside itself, are refused on every governed project, while a state
   * violation is refused or only recorded by the project's conformance policy. {@code refusable} is the part of
   * {@code violations} a refusing policy refuses: all of it but the duplicate keys that were there before the change.
   *
   * <p>Not reproduced: the server's structural trust boundary on ids ({@code CommitValidator}, which lives in the
   * server module and is not transpiled). On a governed project the state rules report a dangling reference in the
   * result all the same.
   *
   * @return {@code {"project": <the resulting project>, "violations": [...], "refusable": [...],
   *     "unstoredWrites": [...], "containmentLoops": [...]}}, each
   *     violation {@code {code, element, feature, message}}
   */
  public static String judgeCommitJson(String baseJson, String opsJson, String schemaJson) {
    Project resulting = WireCodec.decodeProject(Json.parse(baseJson));
    java.util.Map<com.humanfactor.emf.repository.model.ModelElementId, String> types = new java.util.HashMap<>();
    for (com.humanfactor.emf.repository.model.ModelElementId id : resulting.elementIds()) {
      types.put(id, resulting.elementForReading(id).type()); // as of the base: what the operations are judged on
    }
    List<AbstractOperation> ops = WireCodec.decodeOps(Json.parse(opsJson));
    for (AbstractOperation op : ops) {
      op.apply(resulting);
    }
    com.humanfactor.emf.repository.validate.ConformanceSchema schema =
        com.humanfactor.emf.repository.validate.ConformanceSchemaCodec.decode(schemaJson);
    com.humanfactor.emf.repository.validate.SchemaModelValidator rules =
        new com.humanfactor.emf.repository.validate.SchemaModelValidator(schema);
    java.util.List<com.humanfactor.emf.repository.validate.Violation> violations = rules.validate(resulting);
    return Json.write(Json.obj(
        "project", WireCodec.encodeProject(resulting),
        "violations", encodeViolations(violations),
        "refusable", encodeViolations(com.humanfactor.emf.repository.validate.DuplicateKeys.refusing(
            violations, rules, resulting, ops, () -> WireCodec.decodeProject(Json.parse(baseJson)))),
        "unstoredWrites", encodeViolations(
            com.humanfactor.emf.repository.validate.UnstoredFeatureWrites.in(schema, ops, types::get)),
        "containmentLoops", encodeViolations(
            com.humanfactor.emf.repository.validate.ContainmentLoops.closedBy(resulting, ops, schema))));
  }

  private static java.util.List<Object> encodeViolations(
      java.util.List<com.humanfactor.emf.repository.validate.Violation> violations) {
    java.util.List<Object> encoded = new java.util.ArrayList<>();
    for (com.humanfactor.emf.repository.validate.Violation violation : violations) {
      encoded.add(Json.obj("code", violation.code(), "element", violation.elementId(),
          "feature", violation.feature(), "message", violation.message()));
    }
    return encoded;
  }

  /**
   * Applies a sequence of operations to a base project and returns the result (ADR 0015 phase 2.9 — the torture
   * harness's oracle surface). It decodes the base project and the {@code WireCodec}-JSON op list, applies each op in
   * order through the real transpiled {@link AbstractOperation#apply}, and re-encodes the mutated project. Used by the
   * the engine-soak tier oracle to materialize a head from genesis+ops and to check the reverse-cancellation law without threading a
   * whole {@link WorkspaceSession}.
   *
   * @param baseJson the base project, in WireCodec JSON
   * @param opsJson  the operations to apply, in WireCodec JSON
   * @return the mutated project, in WireCodec JSON
   */
  public static String applyOps(String baseJson, String opsJson) {
    Project workspace = WireCodec.decodeProject(Json.parse(baseJson));
    for (AbstractOperation op : WireCodec.decodeOps(Json.parse(opsJson))) {
      op.apply(workspace);
    }
    return Json.write(WireCodec.encodeProject(workspace));
  }

  /**
   * Reverses a sequence of operations — each op replaced by its {@link AbstractOperation#reverse inverse}, in the same
   * list order (the caller applies them back-to-front). Exposes the merge core's operation-inversion algebra to JS so
   * the engine-soak tier oracle can assert reverse-cancellation ({@code apply(head, reverse(ops)) == base}) and the involution
   * axiom ({@code reverse(reverse(ops)) == ops}) against the same code the server runs.
   *
   * @param opsJson the operations to invert, in WireCodec JSON
   * @return the inverted operations, in WireCodec JSON, in input order
   */
  public static String reverseOps(String opsJson) {
    List<AbstractOperation> ops = WireCodec.decodeOps(Json.parse(opsJson));
    List<AbstractOperation> reversed = new ArrayList<>();
    for (AbstractOperation op : ops) {
      reversed.add(op.reverse());
    }
    return Json.write(WireCodec.encodeOps(reversed));
  }

  /**
   * The fine-grained conflict severity of two operations, by name — the merge core's real
   * {@link FineGrainedConflictStrategy#conflicts detector}, callable from JS. The engine-soak tier oracle uses it to assert
   * detector self-agreement (symmetry: {@code conflictSeverity(a, b) == conflictSeverity(b, a)}) over committed op pairs.
   *
   * @param aJson one operation, in WireCodec JSON
   * @param bJson the other operation, in WireCodec JSON
   * @return the conflict {@link Severity} name
   */
  public static String conflictSeverity(String aJson, String bJson) {
    AbstractOperation a = WireCodec.decodeOp(Json.parse(aJson));
    AbstractOperation b = WireCodec.decodeOp(Json.parse(bJson));
    return new FineGrainedConflictStrategy().conflicts(a, b).name();
  }

  /** Resolves a headless merge policy by name; shared with {@link WorkspaceSession}. */
  static HeadlessMergePolicy policyFor(String name) {
    switch (name) {
      case "PreferLocal":
        return new PreferLocalPolicy();
      case "PreferIncoming":
        return new PreferIncomingPolicy();
      case "AbortOnHardConflict":
        return new AbortOnHardConflictPolicy();
      default:
        throw new IllegalArgumentException("unknown policy " + name);
    }
  }
}
