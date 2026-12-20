/**
 * `@emf-vellum/testkit` — test doubles and a conformance contract for apps built on `@emf-vellum/client`.
 *
 * The centrepiece is {@link openTestWorkspace}: a **real** `WorkspaceFacade`, over the real `WorkspaceHost`, the real
 * stores and the real worker RPC protocol, with only the two things a unit test cannot have substituted — the
 * J2CL engine bundle and the network. So there is no second implementation of the workspace verbs to drift out of
 * step with the first, and the behaviours that are hard to fake convincingly by hand (durable pending edits across a
 * reload, a stale-base 409, an idempotency key de-duplicating a lost acknowledgement) are the real ones.
 *
 * The conformance contract lives at `@emf-vellum/testkit/contract`, which is a separate entry point because it imports
 * vitest.
 */
export { openTestWorkspace } from "./workspace.js";
export type { TestWorkspace, TestWorkspaceOptions, TestWorkspaceStorage } from "./workspace.js";
export { MemoryVellumServer } from "./memory-server.js";
export { MemoryBlobStore } from "./blobs.js";
export type { MemoryVersion, MemoryServerOptions } from "./memory-server.js";
export { MemoryMergeCoreBundle, MemoryWorkspaceSession } from "./memory-engine.js";
export { describeViolation } from "./engine.js";
export type { EngineBundle, EngineViolation } from "./engine.js";
export { conformanceProblems, expectWellFormed, structuralProblems } from "./well-formed.js";
export type { WellFormedRules } from "./well-formed.js";
export { mockFetch, vellumServerFetch } from "./http.js";
export type { Route } from "./http.js";
export type { CapturedRequest, MockReply, MockFetch } from "./http.js";
export {
  project,
  edit,
  attribute,
  applyAll,
  applyOperation,
  copy,
  isAttributeOperation,
  isCreateDeleteOperation,
  isSingleRefOperation,
  opKey,
} from "./model.js";
export type {
  TestProject,
  TestElement,
  AttributeOperation,
  CreateDeleteOperation,
  SingleRefOperation,
  WireValue,
} from "./model.js";

// The endpoint contract's checks, framework-free, for a runner that is not vitest (the e2e tier).
export { ENDPOINT_CONTRACT, REQUIRED_ENDPOINT_MEMBERS, REQUIRED_CONTENDER_MEMBERS } from "./endpoint-checks.js";
export { GATEWAY_CONTRACT, REQUIRED_GATEWAY_MEMBERS } from "./gateway-checks.js";
export { BLOB_CONTRACT, REQUIRED_BLOB_MEMBERS } from "./blob-checks.js";
export { REALTIME_CONTRACT, REQUIRED_REALTIME_MEMBERS } from "./realtime-checks.js";
// A convergence run for an app's own edits: seeded users, real workspaces, every version checked.
export { expectConvergence, planConvergence, runConvergence, shrinkConvergence } from "./convergence.js";
export type { ConvergenceEditContext, ConvergenceOptions, ConvergenceRun, ConvergenceStep } from "./convergence.js";
// The power-cut contract for custom stores: the checks, the disk model, and the adapter for stores with no fault hooks.
export { POWER_CUT_CONTRACT } from "./power-cut-checks.js";
export type { PowerCutCheck, PowerCutSubject } from "./power-cut-checks.js";
export { PowerCut, PowerCutDisk, callBoundaryMachine } from "./power-cut.js";
export type {
  DiskSurvival,
  PowerCutDirectory,
  PowerCutDiskStores,
  PowerCutFile,
  PowerCutMachine,
  PowerCutStores,
} from "./power-cut.js";
export type { RealtimeSubject, EventsHandle, PresenceHandle, SeenEvent, SeenPeer } from "./realtime-checks.js";
export type { BlobSubject } from "./blob-checks.js";
export type { GatewaySubject } from "./gateway-checks.js";
export type { EndpointSubject } from "./endpoint-checks.js";
export { MemoryRealtimeServer } from "./realtime.js";
export type { MemoryVersionEvent, MemoryPeer } from "./realtime.js";
