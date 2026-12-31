/**
 * Shared real-browser + live-server scaffolding for the ADR 0015 phase-2 browser exercises. It factors out what every
 * live-browser harness needs — building the browser assets (the J2CL bundle is a Maven prerequisite; the worker + the
 * page entry modules are esbuilt here to classic IIFE), launching the *real* Vellum server on a loopback port, and
 * serving the assets while reverse-proxying the API from a single origin (so the browser is same-origin, no CORS) — and
 * hands a driver a ready `{ browser, origin, serverUrl, bundleNames }`. Both the single-actor `run-live-loop.mjs` and the
 * multi-actor the browser-storage tier `run-browser-storage.mjs` build on it, so the "stand up Chromium over real OPFS/IndexedDB against a live server"
 * logic lives in one place.
 */
import { chromium } from "playwright";
import { build } from "esbuild";
import http from "node:http";
import net from "node:net";
import { spawn, execSync } from "node:child_process";
import { readFileSync, readdirSync, existsSync } from "node:fs";
import { dirname, join, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { OVERRIDE, dependencyDistStaleness, describe, engineBundleStaleness, lenient, serverDistStaleness }
  from "../../vellum-engine-mergecore/parity/freshness.mjs";

const HERE = dirname(fileURLToPath(import.meta.url));
const CLIENT = resolve(HERE, "..");
const REPO = resolve(CLIENT, "..");
const SERVER_DIST = join(REPO, "repository-dist/target/vellum-server");
const BUNDLE_DIR = join(REPO, "vellum-engine-mergecore/target/vellum-engine-mergecore-1.12.0");

export const SKIP = 2;

/**
 * The prebuilt artifacts these harnesses run against, and the sources each is built from.
 *
 * <p><b>None of the three rules is implemented here any more</b>, and the two that moved went for the same
 * reason. The engine bundle's left first: it belongs beside the loader every consumer of the transpiled engine
 * calls ({@link ../../vellum-engine-mergecore/parity/freshness.mjs}), because while it was here the engine-soak
 * tier and the five parity harnesses were unguarded — engine-soak ran green against a stale bundle while
 * browser-storage and multi-process refused to start. The server dist's rule followed, and the reason is one
 * level sharper: a rule only this file can reach is a rule no test can reach. This module imports
 * `playwright`, declared in this directory's own `package.json` and not the parent's, so `vellum-client-web`'s
 * vitest tier could not import it to check anything — one of the three surfaces was untestable by
 * construction. Sharing the module rather than the logic keeps one implementation: a second copy is a thing to
 * keep in step, not a proof.
 *
 * <p>Exported for one reason: `CLAUDE.md` tells a reader to call it as a pre-flight, because the three freshness
 * surfaces refuse a tier in under a second and a screen of red reads exactly like a defect. That line was
 * written naming this function while it was still module-private, so the documented command failed with
 * `h.staleArtifacts is not a function` the first time anyone ran it. Exporting it is the smaller of the two
 * fixes and the only one that leaves the document honest: the alternative was to document a different command
 * and leave the natural diagnostic unreachable.
 *
 * <p>Pass the package directories a tier reads, or `[]` for the two Maven surfaces alone. Returns an array of
 * {what, source, hint} and an empty array when everything is fresh.
 */
export function staleArtifacts(reads) {
  const stale = [];

  // The third surface: the `file:`-linked package dists. Only the tiers that name an app they do not build
  // themselves pay for this — `reads` is a list of package directories, and what is checked is what each one
  // *links* (see `dependencyDistStaleness`). The harnesses that run `tsc` in `vellum-client-web` during
  // `buildAssets` pass nothing, because they rebuild the only dist they read.
  for (const s of dependencyDistStaleness(reads.map((d) => relative(REPO, resolve(REPO, d))))) stale.push(s);

  const dist = serverDistStaleness();
  if (dist) stale.push(dist);

  const engine = engineBundleStaleness();
  if (engine) stale.push(engine);
  return stale;
}

/**
 * Exits with the SKIP code if a build prerequisite is missing, printing how to produce it — and exits 1 if one is
 * present but older than the sources it was built from.
 *
 * Missing and stale are different problems and get different exits on purpose. A missing artifact means this tree
 * cannot run the exercise, which is a fine reason for a *person* to stop here. A stale one means it *will* run,
 * against something that is not the code under test, and report a result that looks real: a browser calling a
 * route the running server was built before gets `no route: POST …`, which reads as a client bug. That cost a
 * real debugging detour, so it is a hard failure naming the artifact, the source file that outdates it, and the
 * command that fixes it.
 *
 * <p><b>Neither code is a pass, and this javadoc used to imply otherwise</b> — it called the SKIP exit "not a
 * failure" with no qualification, where the convention it defines is stated properly by the harnesses that
 * follow it: *"A human running this by hand reads the SKIP: line and does not look at the code; CI reads only
 * the code, and a skip there means the workflow's build steps did not produce what they claim to — which must
 * not read as a pass."* `run-ci-tiers.mjs` agrees by construction (`code === 0 ? "PASS" : "FAIL"`), and so does
 * `browser-e2e.yml`'s own comment. The distinction between 2 and 1 is for the reader of the log; both are red.
 *
 * `VELLUM_SKIP_FRESHNESS=1` downgrades it to a warning, for the case where you are deliberately testing an old
 * server against a new client.
 *
 * `reads` names package directories whose `file:`-linked dists this tier consumes without building — the five
 * `run-spa-*` tiers pass the example SPA, whose `vite build` they run but whose `@emf-vellum/client` and
 * `@emf-vellum/react` dists they cannot produce. Default empty, so a harness that builds what it reads is unaffected.
 */
export function requirePrereqs({ reads = [] } = {}) {
  const need = (path, hint) => {
    if (!existsSync(path)) {
      console.log(`SKIP: missing ${path}\n      build it: ${hint}`);
      process.exit(SKIP);
    }
  };
  need(join(SERVER_DIST, "lib"), "mvn -pl repository-dist -am package");
  need(BUNDLE_DIR, "mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore package");
  try {
    execSync("java -version", { stdio: "ignore" });
  } catch {
    console.log("SKIP: no `java` on PATH");
    process.exit(SKIP);
  }

  const stale = staleArtifacts(reads);
  if (stale.length > 0) {
    const relaxed = lenient();
    for (const s of stale) console.log(describe(s, relaxed ? "WARN" : "STALE"));
    if (!relaxed) {
      console.log(`\n(set ${OVERRIDE}=1 to run anyway — results will not reflect your working tree)`);
      process.exit(1);
    }
  }
}

export const freePort = () =>
  new Promise((res, rej) => {
    const s = net.createServer();
    s.listen(0, "127.0.0.1", () => {
      const p = s.address().port;
      s.close(() => res(p));
    });
    s.on("error", rej);
  });
/**
 * `n` free loopback ports, all different. Two calls to `freePort` can return the same port, because each closes its
 * socket before the next opens one and the OS may hand the number out again; holding every socket open until all `n`
 * are known makes them distinct. A CI run lost a tier to exactly that: the server refused to start with "repository
 * and admin ports must differ".
 */
export const freePorts = async (n) => {
  const sockets = [];
  try {
    for (let i = 0; i < n; i++) {
      const s = net.createServer();
      sockets.push(s);
      await new Promise((res, rej) => {
        s.on("error", rej);
        s.listen(0, "127.0.0.1", res);
      });
    }
    return sockets.map((s) => s.address().port);
  } finally {
    await Promise.all(sockets.map((s) => new Promise((res) => (s.listening ? s.close(() => res()) : res()))));
  }
};
export const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/**
 * The pre-installed Chromium this environment provides, since `playwright install` is unavailable here.
 *
 * <p>Prefer Playwright's `chromium_headless_shell` — recent Chromium builds removed the old `--headless` mode,
 * and the shell is the build those tiers were written against. The full `chromium` build is the fallback, and
 * `chromium.executablePath()` is the last resort: it names the build the *installed* Playwright expects, which
 * is only on disk if the two were provisioned together.
 *
 * <h2>Why this searches instead of naming a path</h2>
 *
 * It named one: <code>&lt;root&gt;/chromium_headless_shell-*&#47;chrome-linux/headless_shell</code>. A container
 * image bump moved it to <code>chrome-headless-shell-linux64/chrome-headless-shell</code>, and because the old
 * path merely failed `existsSync`, this fell through to `chromium.executablePath()` — which pointed at
 * `chromium-1234`, the build the e2e package's Playwright 1.62.1 wants, while the image shipped 1243. **All
 * fifteen browser tiers died in four to seven seconds with `executable doesn't exist`**, which reads like a
 * Playwright installation problem and is a layout rename.
 *
 * <p>So the layout is discovered rather than asserted: each candidate directory is searched for a known
 * executable name, a few levels down. A future rename of the *directory* breaks this again; a rename of the
 * path inside it does not, and that is the one that moved.
 *
 * <p>Exported because a tier may need to launch its own browser rather than go through {@link runHarness} — the
 * realtime contract does, and has the server serve its page directly (`VELLUM_UI_DIR`) so nothing is proxied.
 */
export function resolveHeadlessShell() {
  const root = process.env.PLAYWRIGHT_BROWSERS_PATH;
  if (root && existsSync(root)) {
    // Shell first, then the full build; within each, whatever the image calls the binary.
    for (const [prefix, names] of [
      ["chromium_headless_shell", ["chrome-headless-shell", "headless_shell"]],
      ["chromium", ["chrome", "chrome-linux"]],
    ]) {
      for (const dir of readdirSync(root).filter((d) => d.startsWith(prefix)).sort().reverse()) {
        const found = findExecutable(join(root, dir), names, 3);
        if (found) return found;
      }
    }
  }
  return chromium.executablePath();
}

/** The first file under `dir` (depth-limited) whose basename is one of `names`, preferring earlier names. */
function findExecutable(dir, names, depth) {
  if (depth < 0 || !existsSync(dir)) return null;
  let entries;
  try {
    entries = readdirSync(dir, { withFileTypes: true });
  } catch {
    return null;
  }
  for (const name of names) {
    const hit = entries.find((e) => e.name === name && e.isFile());
    if (hit) return join(dir, name);
  }
  for (const entry of entries.filter((e) => e.isDirectory())) {
    const found = findExecutable(join(dir, entry.name), names, depth - 1);
    if (found) return found;
  }
  return null;
}

function rank(f) {
  return f.includes("bootstrap") ? 0 : f.includes("-jre-") ? 1 : 2;
}

/**
 * Builds the browser assets and returns the served-file map + the goog bundle script names. `pages` is a list of
 * `{ path, entry }` — each esbuilt (IIFE, browser) and served at `path`; the first page is also served at `/` inside a
 * minimal HTML shell. The worker is always built and served at `/worker.bundle.js`.
 */
export async function buildAssets({ pages }) {
  console.log("building client dist + browser bundles…");
  execSync("npx tsc -p tsconfig.json", { cwd: CLIENT, stdio: "inherit" });
  const bundleOne = async (entry) =>
    (await build({ entryPoints: [entry], bundle: true, format: "iife", platform: "browser", write: false })).outputFiles[0].text;

  const bundleNames = ["/bootstrap.bundle.js", "/jre.bundle.js", "/app.bundle.js"];
  const files = new Map();
  readdirSync(BUNDLE_DIR)
    .filter((f) => f.endsWith(".bundle.js"))
    .sort((a, b) => rank(a) - rank(b))
    .forEach((f, i) => files.set(bundleNames[i], readFileSync(join(BUNDLE_DIR, f))));
  files.set("/worker.bundle.js", Buffer.from(await bundleOne(join(CLIENT, "src/runtime/mergecore.worker.ts"))));
  for (const p of pages) files.set(p.path, Buffer.from(await bundleOne(p.entry)));
  files.set("/", Buffer.from(`<!doctype html><meta charset=utf-8><title>vellum harness</title><script src="${pages[0].path}"></script>`));
  return { files, bundleNames };
}

/**
 * Launches the real Vellum server on a free loopback port; returns its url + a killer + a log-tail accessor.
 * `extraEnv` merges additional `VELLUM_*` env (e.g. `VELLUM_UI_DIR` to have the server serve a built SPA at `/`).
 *
 * `main` names a Java source file to run on the dist's class path in place of the packaged launcher, for a tier that
 * needs a server embedded in a little code of its own. `ask(line, answer)` writes a line to that program's stdin and
 * resolves to the first output matching `answer`.
 */
export async function startServer(extraEnv = {}, ports = null, main = null) {
  // Both ports in one call, so they cannot coincide (see freePorts). A caller that has claimed a port of its own
  // before the server starts passes all of them from one freePorts call, for the same reason.
  const [serverPort, adminPort] = ports ?? (await freePorts(2));
  const serverUrl = `http://127.0.0.1:${serverPort}`;
  // The admin port is claimed too, and returned. It used to take its default (8081) because nothing here
  // named it — fine while no tier called it, and a collision waiting for the first one that did. The CORS
  // tier reaches it, because `vellum.allowed-origins` governs BOTH ports and only one of them was ever asked.
  const adminUrl = `http://127.0.0.1:${adminPort}`;
  const server = spawn(
    "java",
    ["-cp", join(SERVER_DIST, "lib", "*"), main ?? "com.humanfactor.emf.repository.launch.ServerLauncher"],
    { env: { ...process.env, VELLUM_REPOSITORY_PORT: String(serverPort), VELLUM_ADMIN_PORT: String(adminPort), VELLUM_USERS: "e2e:e2epass", ...extraEnv }, stdio: [main ? "pipe" : "ignore", "pipe", "pipe"] },
  );
  let log = "";
  server.stdout.on("data", (d) => (log += d));
  server.stderr.on("data", (d) => (log += d));
  for (let i = 0; ; i++) {
    try {
      await fetch(serverUrl + "/projects");
      break;
    } catch {
      if (i >= 60) {
        server.kill("SIGKILL");
        throw new Error("server never came up:\n" + log.slice(-1500));
      }
      await sleep(500);
    }
  }
  const ask = async (line, answer) => {
    const from = log.length;
    server.stdin.write(line + "\n");
    for (let i = 0; i < 300; i++) {
      const found = answer.exec(log.slice(from));
      if (found) return found;
      await sleep(100);
    }
    throw new Error(`the server never answered '${line}':\n` + log.slice(-1500));
  };
  return { serverUrl, adminUrl, ask, kill: () => server.kill("SIGKILL"), logTail: () => log.slice(-1500) };
}

/**
 * Serves `files` and reverse-proxies everything else to `serverUrl` from a single origin; returns the origin + close.
 *
 * `port` pre-assigns the listening port. A caller needs that when the *server* has to be told this origin ahead of
 * time — the presence upgrade is Origin-checked, so the proxy's origin must be in `VELLUM_ALLOWED_ORIGINS`, which is
 * read at server start. See {@link runHarness}.
 */
export async function startProxy({ files, serverUrl, port }) {
  const proxy = http.createServer((req, res) => {
    const path = req.url.split("?")[0];
    if (req.method === "GET" && files.has(path)) {
      res.setHeader("content-type", path.endsWith(".js") ? "text/javascript" : "text/html");
      res.end(files.get(path));
      return;
    }
    const up = http.request(serverUrl + req.url, { method: req.method, headers: { ...req.headers, host: serverUrl.replace(/^https?:\/\//, "") } }, (ur) => {
      res.writeHead(ur.statusCode ?? 502, ur.headers);
      ur.pipe(res);
    });
    up.on("error", () => {
      res.statusCode = 502;
      res.end("proxy error");
    });
    req.pipe(up);
  });
  // WebSocket upgrades. `http.createServer` fires "upgrade" instead of "request" for these, so a proxy that only
  // wires the request handler silently drops every socket — the page's `new WebSocket(...)` just never opens, which
  // looks from the browser exactly like a server with presence turned off. The presence exercise never hit this
  // because it has the server serve the SPA directly (VELLUM_UI_DIR) and so has no proxy in the path at all; the
  // realtime contract tier does, and every presence check failed on it.
  proxy.on("upgrade", (req, socket, head) => {
    // `host` is rewritten to the upstream so the server routes the request; `Origin` is deliberately NOT — it stays
    // the browser's real origin (this proxy), which is what the server's anti-CSWSH check is entitled to see. That
    // makes the upgrade genuinely cross-origin, so it is admitted only by a real `VELLUM_ALLOWED_ORIGINS` entry
    // (runHarness supplies one). Rewriting `Origin` to fake same-origin would get the socket open while quietly
    // making the harness unable to observe that check at all.
    const upstream = http.request(serverUrl + req.url, {
      method: req.method,
      headers: { ...req.headers, host: serverUrl.replace(/^https?:\/\//, "") },
    });
    upstream.on("upgrade", (upstreamRes, upstreamSocket, upstreamHead) => {
      const statusLine = `HTTP/1.1 ${upstreamRes.statusCode} ${upstreamRes.statusMessage}\r\n`;
      const headers = Object.entries(upstreamRes.headers)
        .map(([k, v]) => `${k}: ${Array.isArray(v) ? v.join(", ") : v}\r\n`).join("");
      socket.write(statusLine + headers + "\r\n");
      // Bytes the upstream sent alongside its handshake belong to the *client*, so they are written out — not
      // `unshift`ed, which would push them into this socket's own read buffer and corrupt the first frame. Node's
      // WebSocket client tolerated the mistake because the head was empty; Chromium's did not.
      if (upstreamHead?.length) socket.write(upstreamHead);
      upstreamSocket.pipe(socket);
      socket.pipe(upstreamSocket);
      upstreamSocket.on("error", () => socket.destroy());
      socket.on("error", () => upstreamSocket.destroy());
    });
    upstream.on("response", (res) => {
      // The server refused the handshake (401/403 on a spent or unauthorized ticket). Relay it rather than hanging:
      // the client distinguishes those two, and a dropped socket would erase the distinction.
      socket.write(`HTTP/1.1 ${res.statusCode} ${res.statusMessage}\r\n\r\n`);
      socket.destroy();
    });
    upstream.on("error", () => socket.destroy());
    if (head?.length) upstream.write(head);
    upstream.end();
  });

  const proxyPort = port ?? (await freePort());
  await new Promise((r) => proxy.listen(proxyPort, "127.0.0.1", r));
  return { origin: `http://127.0.0.1:${proxyPort}`, close: () => proxy.close() };
}

/**
 * The whole lifecycle: check prereqs, build assets, launch the server, serve a single origin, launch Chromium, run
 * `drive({ browser, origin, serverUrl, adminUrl, bundleNames })`, and tear everything down. Returns the driver's
 * result. `adminUrl` is the node's operator port, on its own free port and its own origin — reached by the CORS
 * tier, which is the only one that needs a second origin the proxy does not front.
 *
 * `serverEnv` merges into the launched server's environment — a harness that needs a second user (`VELLUM_USERS`) or
 * the realtime opt-ins says so here rather than standing up its own server. `serverMain` and the driver's `ask` are
 * `startServer`'s `main` and `ask`.
 */
export async function runHarness({ pages, drive, serverEnv = {}, serverMain = null }) {
  requirePrereqs();
  const { files, bundleNames } = await buildAssets({ pages });
  // The proxy's port is claimed *before* the server starts, because the server must be told to accept upgrades from
  // this origin and reads that allowlist once, at startup. See the note on VELLUM_ALLOWED_ORIGINS below.
  // All three ports from one freePorts call: a proxy port picked alone is closed again before the server picks its
  // two, and the server can be handed the same number and bind it first, leaving the proxy EADDRINUSE (which a CI run
  // hit in run-live-loop.mjs).
  const [proxyPort, serverPort, adminPort] = await freePorts(3);
  const proxyOrigin = `http://127.0.0.1:${proxyPort}`;
  const server = await startServer({
    // The page is served by the proxy and the API is upstream, so from the server's point of view every browser here
    // is *cross-origin*. That is invisible for XHR (the proxy makes it same-origin for the browser) but decisive for
    // the presence WebSocket: `PresenceWebSocketServlet` refuses an upgrade whose `Origin` is neither same-origin nor
    // allow-listed — anti-CSWSH — so without this a browser's presence socket 403s on the handshake and the client
    // loops connecting → reconnecting. A Node client sends no `Origin` at all and is unaffected, which is exactly why
    // this looked for a long time like a proxy defect that "works from Node and not from Chromium". It is not: a
    // Chromium socket straight at the server, bypassing the proxy entirely, is refused the same way.
    VELLUM_ALLOWED_ORIGINS: proxyOrigin,
    ...serverEnv,
  }, [serverPort, adminPort], serverMain);
  const proxy = await startProxy({ files, serverUrl: server.serverUrl, port: proxyPort });
  console.log(`origin ${proxy.origin}  → server ${server.serverUrl}\nserver ready`);
  const shell = resolveHeadlessShell();
  const launch = () => chromium.launch({ executablePath: shell, args: ["--no-sandbox"] });
  const browser = await launch();
  // Additional independent browser PROCESSES (the multi-process tier): each is its own Chromium with its own storage + event loop, so
  // actors in different browsers share nothing but the live server. Tracked here for teardown.
  const extraBrowsers = [];
  const launchBrowser = async () => {
    const b = await launch();
    extraBrowsers.push(b);
    return b;
  };
  try {
    return await drive({ browser, launchBrowser, origin: proxy.origin, serverUrl: server.serverUrl, adminUrl: server.adminUrl, ask: server.ask, bundleNames });
  } catch (e) {
    console.error("harness error:", e.message, "\nserver tail:\n" + server.logTail());
    throw e;
  } finally {
    for (const b of extraBrowsers) await b.close().catch(() => {});
    await browser.close();
    proxy.close();
    server.kill();
  }
}
