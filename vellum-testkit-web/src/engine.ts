import type { MergeCoreBundle } from "@emf-vellum/client";

/**
 * The transpiled merge engine as the testkit uses it: `@emf-vellum/client`'s {@link MergeCoreBundle}, plus the two entry
 * points a test server needs and a browser app does not — applying operations to a state, and judging a commit the
 * way a governed server would. `loadEngineBundle` from `@emf-vellum/testkit/engine` returns one.
 */
export interface EngineBundle extends MergeCoreBundle {
  /** Applies a WireCodec operation list to a WireCodec project and returns the result, through the real operations. */
  applyOps(baseJson: string, opsJson: string): string;
  /**
   * What a governed server would say to a commit: `{ project, violations, refusable, unstoredWrites, containmentLoops }`
   * — the state the commit would produce, the metamodel violations in it, those a refusing policy refuses (duplicate
   * keys from before the change are not among them), the writes to features the class does not store, and the moves
   * that leave an element inside itself.
   */
  judgeCommitJson(baseJson: string, opsJson: string, schemaJson: string): string;
}

/** One finding of the server's own validator, as the engine reports it. */
export interface EngineViolation {
  code: string;
  element: string | null;
  feature: string | null;
  message: string;
}

/** `[code] element.feature: message`, the way the server lists a violation in a refusal. */
export function describeViolation(v: EngineViolation): string {
  return `[${v.code}] ${v.element ?? "?"}${v.feature ? "." + v.feature : ""}: ${v.message}`;
}
