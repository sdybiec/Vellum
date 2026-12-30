export { VellumClient } from "./client.js";
export type { VellumClientOptions, Readiness } from "./client.js";
export { VellumTransport } from "./transport.js";
export type { FetchLike, TransportOptions, RequestOptions } from "./transport.js";
export { RepositoryGateway, AclGateway, HistoryGateway } from "./gateways.js";
export { MetamodelGateway } from "./metamodels.js";
export {
  ConformanceGateway,
  ConformanceValidator,
  conformanceValidatorFor,
  type ConformanceEngine,
  type ConformanceSchema,
} from "./conformance.js";
export { RepositoryEndpoint, DEFAULT_STREAM_THRESHOLD } from "./endpoint.js";
export type {
  CommitReceipt,
  CommitOptions,
  CheckoutResult,
  ShareOptions,
  WireChangePackage,
  WireLogMessage,
  WireOperations,
  WireLockToken,
} from "./endpoint.js";
export { Realtime, toWebSocketUrl } from "./realtime.js";
export type { EventSourceFactory, WebSocketFactory, RealtimeOptions } from "./realtime.js";
export { VersionEventStream } from "./realtime/events.js";
export type { VersionEvent, VersionEventStreamOptions, StreamNotice } from "./realtime/events.js";
export { PresenceSession } from "./realtime/presence.js";
export type { Peer, PresenceSessionOptions } from "./realtime/presence.js";
export { AutoUpdater, workspaceClientTarget, startAutoUpdate } from "./realtime/auto-update.js";
export type { AutoUpdateTarget, AutoUpdaterOptions, RunningAutoUpdate } from "./realtime/auto-update.js";
export { backoffDelay, defaultScheduler } from "./realtime/reconnect.js";
export type { Scheduler, BackoffOptions, ConnectionStatus } from "./realtime/reconnect.js";
export { PROTOCOL_VERSION } from "./version.js";
export { ConnectivityMonitor, readinessProbe, bindNavigatorConnectivity } from "./net/connectivity.js";
export type { Connectivity, ConnectivityListener, ConnectivityEnvironment } from "./net/connectivity.js";
export {
  MemorySessionStore,
  WebStorageSessionStore,
  DEFAULT_SESSION_KEY,
  rememberSession,
  restoreSession,
} from "./auth/session.js";
export type { SessionStore, StoredSession, StorageLike } from "./auth/session.js";
export { DEFAULT_BRANCH, isValidBranchName, mergeBase, branchSlot, lastMeeting, versionGraph, isMissingVersions } from "./branches.js";
export type { BranchInfo, VersionGraph, VersionLink } from "./branches.js";
export { BranchWorkspaces } from "./workspace/branch-workspaces.js";
export type { BranchWorkspacesDeps, OpenBranch } from "./workspace/branch-workspaces.js";
export { AttachmentService, BlobUnavailableError } from "./files/attachments.js";
export { SAFE_POINTS, OperationAbandonedError, abandonIfAborted, describeSafePoint } from "./progress/safe-points.js";
export type { SafePointName } from "./progress/safe-points.js";
export { MemoryBlobCache, IndexedDbBlobCache } from "./files/blob-cache.js";
export type { BlobCache } from "./files/blob-cache.js";
export { transportBlobs } from "./files/blob-transport.js";
export type { BlobTransport } from "./files/blob-transport.js";
export { sha256Hex, hex, isBlobHash } from "./files/hash.js";
export type { SubtleLike } from "./files/hash.js";
export {
  FILE_TYPE,
  BLOB_HASH,
  SIZE,
  CONTENT_TYPE,
  NAME,
  CONTAINER,
  isFileElement,
  toAttachment,
  attachmentsIn,
  attachmentById,
  referencedHashes,
  createFileOps,
  replaceFileOps,
  moveFileOps,
  removeFileOps,
} from "./files/file-nodes.js";
export type { Attachment } from "./files/file-nodes.js";
export { DiagnosticsRecorder, recordingFetch, recordingRpc } from "./diag/recorder.js";
export type { TraceEntry, TraceSource, DiagnosticsRecorderOptions } from "./diag/recorder.js";
export { WorkspaceAdmin, workspaceAdmin } from "./admin/workspace-admin.js";
export type { WorkspaceAdminDeps, WorkspaceResetOptions } from "./admin/workspace-admin.js";
export { MemoryPendingLogStore, encodeHeader, decodeHeader } from "./pending/store.js";
export type { PendingLogStore, PendingLogHeader } from "./pending/store.js";
export { OpfsPendingLogStore, opfsSyncAccessSupported } from "./pending/opfs.js";
export { encodeRecord, decodeAll } from "./pending/records.js";
export { MemoryWorkspaceStore } from "./workspace/store.js";
export type { WorkspaceStore } from "./workspace/store.js";
export { IndexedDbWorkspaceStore, indexedDbSupported } from "./workspace/indexeddb.js";
export { WorkspaceRegistry } from "./workspace/registry.js";
export type { WorkspaceEntry, RegistryStore } from "./workspace/registry.js";
export { SettingsStore } from "./workspace/settings.js";
export type { SettingsBackingStore } from "./workspace/settings.js";
export { ConflictPolicyStore, MERGE_POLICIES, DEFAULT_MERGE_POLICY } from "./workspace/conflict-policy.js";
export type { MergePolicy, PolicyListener } from "./workspace/conflict-policy.js";
export { WorkspaceDirectory } from "./workspace/directory.js";
export type { DirNode, DirTree } from "./workspace/directory.js";
export { WorkspaceClient } from "./runtime/client.js";
export { WorkspaceFacade, workspaceFacade, forgetAllWorkspaces, workspaceUsage, resetWorkspaces } from "./runtime/facade.js";
export type { WorkspaceRpc, WorkspaceContext, StorageReport, SyncOutcome, WorkspaceConflict } from "./runtime/facade.js";
export { serveEngine } from "./runtime/host.js";
export type { EngineHost, HostOptions } from "./runtime/host.js";
export { endpointFromWorker, loopback } from "./runtime/protocol.js";
export type { MessageEndpoint, WorkerLike, RpcRequest, RpcResponse } from "./runtime/protocol.js";
export { withWorkspaceWriteLock, workspaceWriteLockName } from "./runtime/locks.js";
export type { LockManagerLike } from "./runtime/locks.js";
export {
  createMergeCoreEngine,
  createWorkspaceSessionEngine,
  openWorkspaceSession,
  mergeCoreEngineUnderTest,
  mergeWith,
  resolveMergeCoreBundle,
  MERGE_CORE_NAMESPACE,
  MERGE_CORE_MUTATING_METHODS,
  WORKSPACE_SESSION_MUTATING_METHODS,
} from "./runtime/engine.js";
export type { MergeCoreBundle, WorkspaceSession, GoogRuntime } from "./runtime/engine.js";
export { startMergeCoreWorker, startWorkspaceSessionWorker, startWorkspaceHostWorker } from "./runtime/worker.js";
export type {
  MergeCoreWorkerOptions,
  WorkspaceSessionWorkerOptions,
  WorkspaceHostWorkerOptions,
} from "./runtime/worker.js";
export { WorkspaceHost, createWorkspaceHostEngine, WORKSPACE_HOST_MUTATING_METHODS } from "./runtime/workspace-host.js";
export type {
  WorkspaceHostDeps,
  SyncEndpoint,
  ChangePackageBody,
  WireLog,
  UpdateOutcome,
  UpdateOptions,
  ElementChanges,
  PreviewOutcome,
  CommitOutcome,
  WorkspaceCommitOptions,
  CommitRebaseOutcome,
  WorkspaceUsage,
  CommitStatus,
  MergeBranchOutcome,
  BranchMergeOptions,
  PendingMergeOutcome,
} from "./runtime/workspace-host.js";
export {
  bootMergeCoreWorker,
  runMergeCoreWorker,
  defaultWorkerEnv,
  connectMergeCoreWorker,
} from "./runtime/mergecore-worker.js";
export type { MergeCoreWorkerConfig, MergeCoreWorkerEnv, WorkerScope } from "./runtime/mergecore-worker.js";
export { runMergeParity, assertParity, jsonEqual } from "./parity/runner.js";
export type {
  MergeFixture,
  MergeRequest,
  MergeOutput,
  MergeEngineUnderTest,
  ParityResult,
} from "./parity/runner.js";
export {
  READ_CACHE_NAME,
  READ_CACHE_PREFIX,
  READ_CACHE_CLEAR_MESSAGE,
  DEFAULT_READ_CACHE_MAX_ENTRIES,
  trimReadCache,
  readCacheUsage,
  READ_ENDPOINT_PATTERNS,
  isCacheableReadRequest,
  readCacheRespond,
  purgeSupersededCaches,
  installReadCache,
  serviceWorkerSupported,
  registerReadCache,
  clearReadCache,
} from "./sw/read-cache.js";
export type {
  RequestLike,
  ResponseLike,
  CacheLike,
  CacheStorageLike,
  ReadCacheFetch,
  ReadCacheDeps,
  ReadCacheOptions,
  FetchEventLike,
  ExtendableEventLike,
  ServiceWorkerScopeLike,
  ServiceWorkerContainerLike,
  NavigatorLike,
} from "./sw/read-cache.js";
export type { RemoteRole, Grants, ProjectDetails, VersionSummary, StreamTicket } from "./types.js";
export {
  VellumError,
  AuthError,
  ForbiddenError,
  NotFoundError,
  ConflictError,
  QuotaError,
  ResidencyError,
  UnavailableError,
  type UnavailableKind,
  ValidationError,
  LockUnavailableError,
  LeaseExpiredError,
  PayloadTooLargeError,
  NetworkError,
  WorkspaceBusyError,
  SyncNotConvergedError,
  WIRE_ERROR_NAMES,
  toWireError,
  fromWireError,
} from "./errors.js";
export type { ConflictReason, WireError } from "./errors.js";
export { SyncRetry, SyncBudget } from "./runtime/sync-retry.js";
export type { Sleeper, SyncRetryOptions } from "./runtime/sync-retry.js";
