import type { DesktopHost } from "./host.js";

/**
 * The minimal slice of Electron's main-process API this adapter uses, declared locally so `@emf-vellum/desktop` stays
 * dependency-free and typechecks without `electron` installed. At runtime you pass the real `electron` module in
 * (see the README's `main.ts` example); it is structurally compatible with this shape.
 */
export interface ElectronApi {
  readonly app: {
    whenReady(): Promise<unknown>;
    on(event: "before-quit", handler: () => void): void;
    quit(): void;
  };
  readonly BrowserWindow: new (options: {
    width?: number;
    height?: number;
    webPreferences?: unknown;
  }) => { loadURL(url: string): Promise<void> };
}

/** Adapt Electron's main-process API to the neutral {@link DesktopHost} the app runner drives. */
export function electronHost(electron: ElectronApi): DesktopHost {
  const quitHandlers: Array<() => void | Promise<void>> = [];
  electron.app.on("before-quit", () => {
    for (const handler of quitHandlers) {
      void handler();
    }
  });

  return {
    async whenReady(): Promise<void> {
      await electron.app.whenReady();
    },
    async openWindow(url: string): Promise<void> {
      const window = new electron.BrowserWindow({ width: 1200, height: 800 });
      await window.loadURL(url);
    },
    onQuit(handler: () => void | Promise<void>): void {
      quitHandlers.push(handler);
    },
  };
}
