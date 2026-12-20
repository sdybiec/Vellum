/**
 * Types for the parts of `model-oracle.mjs` that TypeScript consumers import: the structural rules the browser soaks
 * judge a model by, which `@emf-vellum/testkit`'s `structuralProblems` is held to. Only what is imported is declared.
 */

/** The first structural rule `project` breaks, as a sentence, or null. */
export function wellFormed(
  project: unknown,
  rules?: { singleValuedFeatures?: Set<string>; uniqueFeatureMapMembers?: Set<string> },
): string | null;
