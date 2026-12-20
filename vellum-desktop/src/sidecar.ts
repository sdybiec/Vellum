import { SidecarError, ServerExitedError } from "./errors.js";
import { freeLoopbackPort } from "./port.js";
import { NodeProcessLauncher } from "./process.js";
import type { LaunchSpec, ProcessLauncher, ServerProcess } from "./process.js";
import { httpReadyProbe } from "./health.js";
import type { ReadyProbeOptions } from "./health.js";

/** Development credentials the local node authenticates (seeds `VELLUM_USERS`). */
export interface Credentials {
  readonly username: string;
  readonly password: string;
}

export interface SidecarConfig {
  /** The standalone server launcher — the dist's `bin/vellum-server` (or `java`, with `args` supplying the classpath). */
  readonly command: string;
  readonly args?: readonly string[];
  readonly cwd?: string;
  /** The loopback repository port. Omit to allocate a free one at start. */
  readonly port?: number;
  /** The account the local node accepts. On a single-user desktop this is a generated dev credential, not a secret. */
  readonly credentials: Credentials;
  /**
   * Browser Origins allowed cross-origin (`VELLUM_ALLOWED_ORIGINS`). A packaged shell that loads a bundled `file://`
   * UI needs none; a dev shell pointing at a Vite `http://localhost:5173` origin passes it here.
   */
  readonly allowedOrigins?: readonly string[];
  /** Extra environment passed through to the server process (any `VELLUM_*` config). */
  readonly env?: Readonly<Record<string, string>>;
  /**
   * The PID whose death should terminate this sidecar — the shell's own main process (`process.pid`). Passed as
   * `VELLUM_PARENT_PID` so the Java node runs its parent-death watchdog and self-exits if the shell dies *without* a
   * clean {@link LocalVellumServer.stop} (a hard crash / SIGKILL of the Electron main), instead of orphaning a server
   * that keeps the loopback port and file locks. Omit for a manually run server (no watchdog).
   */
  readonly parentPid?: number;
  /** Readiness-probe tuning. */
  readonly readyProbe?: ReadyProbeOptions;
}

/** The live coordinates of a started sidecar. */
export interface RunningServer {
  readonly baseUrl: string;
  readonly port: number;
}

/** The ambient seams the supervisor drives — all injectable so the lifecycle is unit-testable. */
export interface SidecarDeps {
  freePort(): Promise<number>;
  readonly launcher: ProcessLauncher;
  probe(baseUrl: string, options: ReadyProbeOptions): Promise<void>;
}

/** Production seams: a real free-port scan, `child_process` launch, and an HTTP readiness probe over global `fetch`. */
export function defaultSidecarDeps(): SidecarDeps {
  return {
    freePort: freeLoopbackPort,
    launcher: new NodeProcessLauncher(),
    probe: (baseUrl, options) =>
      httpReadyProbe(
        baseUrl,
        { fetch: globalThis.fetch, sleep: (ms) => new Promise((resolve) => setTimeout(resolve, ms)) },
        options,
      ),
  };
}

type State = "idle" | "starting" | "running" | "stopped" | "failed";

/**
 * Supervises a bundled Vellum server as a loopback sidecar (ADR 0015 phase 5, Option D). This is the TypeScript
 * counterpart of the RCP `LocalServerController` (kit) — same "spawn a local server, wait for it to become healthy,
 * hand its address to the client, tear it down on exit" shape, but living in the desktop shell's main process
 * (Electron/Tauri) rather than the JVM.
 *
 * The server is the *real* Java node, so there is zero engine port: `@emf-vellum/client` talks the same JSON/HTTP
 * contract to `http://127.0.0.1:<port>` that it talks to any remote Vellum server.
 */
export class LocalVellumServer {
  private state: State = "idle";
  private proc: ServerProcess | null = null;
  private running: RunningServer | null = null;
  private exited = false;
  private exitCode: number | null = null;

  constructor(
    private readonly config: SidecarConfig,
    private readonly deps: SidecarDeps = defaultSidecarDeps(),
  ) {}

  status(): State {
    return this.state;
  }

  /** Launch the server and resolve once it answers HTTP. Rejects if it exits, or never becomes ready, first. */
  async start(): Promise<RunningServer> {
    if (this.state !== "idle") {
      throw new SidecarError(`start() is only valid from the idle state (was ${this.state})`);
    }
    this.state = "starting";
    const port = this.config.port ?? (await this.deps.freePort());
    const baseUrl = `http://127.0.0.1:${port}`;

    const spec: LaunchSpec = {
      command: this.config.command,
      args: [...(this.config.args ?? [])],
      env: this.buildEnv(port),
      ...(this.config.cwd !== undefined ? { cwd: this.config.cwd } : {}),
    };
    const proc = this.deps.launcher.launch(spec);
    this.proc = proc;

    // A crash before readiness rejects the race; a crash after "running" flips us to stopped.
    let rejectOnExit: (() => void) | null = null;
    const earlyExit = new Promise<never>((_resolve, reject) => {
      rejectOnExit = () => reject(new ServerExitedError(this.exitCode));
    });
    proc.onExit((code) => {
      this.exited = true;
      this.exitCode = code;
      if (this.state === "starting") {
        rejectOnExit?.();
      } else if (this.state === "running") {
        this.state = "stopped";
      }
    });

    try {
      await Promise.race([this.deps.probe(baseUrl, this.config.readyProbe ?? {}), earlyExit]);
    } catch (error) {
      this.state = "failed";
      if (!this.exited) {
        proc.kill();
      }
      throw error;
    }

    this.state = "running";
    this.running = { baseUrl, port };
    return this.running;
  }

  /** Terminate the sidecar and resolve once it has exited. Idempotent — a no-op if never started or already gone. */
  async stop(): Promise<void> {
    const proc = this.proc;
    if (proc === null || this.exited) {
      this.state = "stopped";
      return;
    }
    const exited = new Promise<void>((resolve) => proc.onExit(() => resolve()));
    proc.kill();
    await exited;
    this.state = "stopped";
  }

  private buildEnv(port: number): Record<string, string> {
    const env: Record<string, string> = {
      VELLUM_REPOSITORY_PORT: String(port),
      VELLUM_USERS: `${this.config.credentials.username}:${this.config.credentials.password}`,
      ...(this.config.env ?? {}),
    };
    if (this.config.allowedOrigins !== undefined && this.config.allowedOrigins.length > 0) {
      env.VELLUM_ALLOWED_ORIGINS = this.config.allowedOrigins.join(",");
    }
    if (this.config.parentPid !== undefined) {
      env.VELLUM_PARENT_PID = String(this.config.parentPid);
    }
    return env;
  }
}
