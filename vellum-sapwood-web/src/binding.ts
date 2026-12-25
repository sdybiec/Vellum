import type { EPackage, Resource } from "@emf-sapwood/core";
import { VellumRecorder } from "./recorder.js";
import { writeBack, writeBackChanges, type Changes, type WriteBackReport } from "./writeback.js";

/**
 * The part of a Vellum workspace a binding drives: `WorkspaceFacade` from `@emf-vellum/client` (and a testkit workspace's
 * `facade`) has exactly these. Kept structural so the package does not pin a client version.
 */
export interface BindableWorkspace {
  project(): Promise<unknown>;
  edit(operations: unknown[]): Promise<unknown>;
  hasPending(): Promise<boolean>;
  update(policy: string, options: { withChanges: true }): Promise<{ status: string; changes?: unknown; reloaded?: boolean }>;
  commit(message: string, options: { withChanges: true }): Promise<{ status: string; changes?: unknown }>;
}

/**
 * The project's metamodel was upgraded, and the workspace, which had no uncommitted edits, now holds the upgraded
 * project. The binding was opened with the old metamodel, so its resource cannot follow and keeps what it held. Nothing
 * was lost: load the new metamodel and open a new binding over an empty resource.
 */
export class MetamodelUpgradedError extends Error {
  override readonly name = "MetamodelUpgradedError";
  constructor() {
    super("the project was upgraded to another metamodel: load it, and open a new SapwoodBinding over an empty resource");
  }
}

/** What {@link SapwoodBinding.sync} did. */
export interface SyncResult {
  /** The update's status (`UP_TO_DATE`, `MERGED`, or a status that stopped it, such as `CONFLICT`). */
  update: string;
  /** The commit's status, or null when the update stopped or there was nothing to send. */
  commit: string | null;
}

/**
 * A Sapwood resource kept in step with a Vellum workspace (ADR 0022). The app edits the resource through Sapwood's
 * own API; the binding records those edits as Vellum operations, hands them to the workspace, and brings the
 * resource up to date with what the workspace merges in — touching only the elements an update or commit names.
 *
 * <p>Open it once over an empty resource and keep it for the workspace's life:
 *
 * <pre>
 *   const binding = await SapwoodBinding.open(resource, pkg, workspace.facade);
 *   // ... the app edits `resource` through Sapwood ...
 *   await binding.sync("an edit");      // record, update, commit
 * </pre>
 *
 * <p>What it does not do: answer a conflict that needs a person (the update's status says so, and the resource is
 * left as the workspace holds it); bundle itself for a browser (the app's bundler does that, see README.md).
 */
export class SapwoodBinding {
  /** Set once the workspace holds a project this binding's metamodel does not describe: nothing goes either way. */
  private upgraded = false;

  private constructor(
    readonly resource: Resource,
    readonly pkg: EPackage,
    readonly workspace: BindableWorkspace,
    readonly recorder: VellumRecorder,
  ) {}

  /** Fills `resource`, which should be empty, from what `workspace` holds, and starts recording edits to it. */
  static async open(resource: Resource, pkg: EPackage, workspace: BindableWorkspace): Promise<SapwoodBinding> {
    const recorder = VellumRecorder.on(resource);
    const binding = new SapwoodBinding(resource, pkg, workspace, recorder);
    await binding.reload();
    return binding;
  }

  /**
   * Hands the edits made through Sapwood since the last call to the workspace, as one batch. Returns the
   * operations; an empty array when there was nothing to record. Throws if the recorder met a change it has no rule
   * for, rather than send an incomplete batch.
   */
  async record(): Promise<unknown[]> {
    if (this.upgraded) throw new MetamodelUpgradedError();
    if (this.recorder.unhandled.length > 0) {
      const what = this.recorder.unhandled.splice(0);
      throw new Error(`the recorder met changes it cannot record, so nothing was sent: ${what.join("; ")}`);
    }
    const operations = this.recorder.take();
    if (operations.length > 0) await this.workspace.edit(operations);
    return operations;
  }

  /**
   * Records, then takes what others committed, and brings the resource up to date with only what changed. Throws
   * {@link MetamodelUpgradedError} if the workspace reloaded across a model upgrade, and from then on.
   */
  async update(policy = "PreferLocal"): Promise<string> {
    await this.record();
    const out = await this.workspace.update(policy, { withChanges: true });
    if (out.reloaded) {
      this.upgraded = true;
      throw new MetamodelUpgradedError();
    }
    this.apply(out.changes);
    return out.status;
  }

  /**
   * Records, then commits. A commit can change what the workspace holds (it removes references to elements its batch
   * deletes), so the resource follows that too. Throws as the workspace's commit does, for example on a stale base;
   * {@link sync} updates first.
   */
  async commit(message: string): Promise<string> {
    await this.record();
    const out = await this.workspace.commit(message, { withChanges: true });
    this.apply(out.changes);
    return out.status;
  }

  /** Records, updates, and commits what is pending if the update merged cleanly. */
  async sync(message: string, policy = "PreferLocal"): Promise<SyncResult> {
    const update = await this.update(policy);
    if (update !== "UP_TO_DATE" && update !== "MERGED") return { update, commit: null };
    if (!(await this.workspace.hasPending())) return { update, commit: null };
    return { update, commit: await this.commit(message) };
  }

  /** Rebuilds the resource from the whole project: after a workspace reopens, or to recover from doubt. */
  async reload(): Promise<WriteBackReport> {
    if (this.upgraded) throw new MetamodelUpgradedError();
    const project = (await this.workspace.project()) as Parameters<typeof writeBack>[2];
    return this.recorder.suspended(() => writeBack(this.resource, this.pkg, project));
  }

  /** Stops recording. The resource keeps its contents. */
  dispose(): void {
    this.resource.eAdapters().remove(this.recorder);
  }

  private apply(changes: unknown): void {
    if (!changes) return;
    this.recorder.suspended(() => writeBackChanges(this.resource, this.pkg, changes as Changes));
  }
}
