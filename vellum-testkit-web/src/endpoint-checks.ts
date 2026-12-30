import { DEFAULT_STREAM_THRESHOLD } from "@emf-vellum/client";
import { assertEqual, assertThrows, assertTrue, type ContractCheck } from "./contract-checks.js";

/**
 * The behavioural contract every implementation of the browser sync seam must satisfy — the `SyncEndpoint` that
 * `WorkspaceHost` drives, whether that is the production `RepositoryEndpoint` over `fetch` or a test double.
 *
 * <p><b>Why this exists.</b> `WORKSPACE_CONTRACT` pins the workspace facade; nothing pinned the layer beneath it,
 * and that is where the implementations diverged. `SyncEndpoint` declares `history?()` as optional so a reduced
 * transport may omit it — every fake in the suite implemented it, the shipped `RepositoryEndpoint` did not, and
 * so no browser branch verb worked against a real server while the whole unit suite passed. A capability nobody
 * exercises on both sides is a capability only one side has.
 *
 * <p><b>What is in scope.</b> The verb surface and its state transitions: what `share` establishes, what `commit`
 * advances, what a stale commit is refused with, what `history` and `branches` report about the graph, and the three
 * things a commit has to survive besides being first — an idempotency key, a second encoding, and someone else's
 * `sync` lock. What is **not** in scope is the merge algebra — settled against the Java goldens by the parity gates —
 * or the wire format, which is `WireCodec`'s business and identical by construction on both sides.
 *
 * <p><b>Why the surface is wider than `SyncEndpoint`.</b> `SyncEndpoint` is the slice `WorkspaceHost` drives.
 * `RepositoryEndpoint` presents more than that to a server — the NDJSON `commitStream` and the `sync` lock pair — and
 * a verb the client ships but no contract exercises is a verb with one implementation, which is the exact shape
 * `history` had. So the required set below is the client's seam, not the host's slice, and the in-memory server was
 * widened to meet it rather than the contract narrowed to what it already had.
 *
 * <p>The checks are plain async functions rather than a test framework's cases, for the same reason
 * `contract-checks.ts` is: the fake binding runs under vitest, and the live binding runs under the e2e tier's
 * plain Node runner. One list, two runners, no second copy of the assertions.
 *
 * <p><b>What keeps this list honest.</b> `test/endpoint-drift.test.ts` runs each check against a server built to
 * fail it — a missing verb, an untyped refusal, a base checked before the idempotency token, a streamed commit that
 * drops its payload, a streamed checkout that loses its last element or repeats its first, a by-version stream that
 * answers at the head, a span keyed on the project, a merge exempt from the base check, a lock that refuses its own
 * holder, a commit that reaches around one, an idempotent share, a bad request reported as a conflict, an
 * unreachable span answered empty — and asserts *which* check fails and what it says. Without that, a green run
 * here cannot tell "every implementation is correct" from "every assertion has been weakened".
 */

/** The endpoint verbs a conformant implementation must provide. Optional on the type; required to conform. */
export const REQUIRED_ENDPOINT_MEMBERS = [
  "share",
  "checkout",
  "checkoutVersion",
  "headOf",
  "getChanges",
  "commit",
  "commitStream",
  "checkoutStream",
  "checkoutVersionStream",
  "branches",
  "createBranch",
  "history",
  "acquireLock",
  "releaseLock",
] as const;

/** What the contract needs from {@link EndpointSubject.contender} — the verbs contention is expressed in. */
export const REQUIRED_CONTENDER_MEMBERS = ["commit", "acquireLock", "releaseLock"] as const;

/** A version and its first parent, as `history` reports it. */
interface VersionLinkish {
  id: string;
  previous?: string;
}

/** What an endpoint check needs: a fresh, empty project id and the endpoint to exercise it through. */
export interface EndpointSubject {
  /** The implementation under test. Typed loosely so a fake need not import the production interface. */
  endpoint: Record<string, (...args: never[]) => unknown>;
  /** A project id that does **not** exist yet — every check shares from scratch, so none inherits another's state. */
  freshProjectId(): string;
  /** The branch to work on; defaults to the seam's default branch. */
  branch?: string;
  /**
   * A **second client of the same server, under a different identity** — someone else, for the checks about what
   * happens when someone else got there first. Required, not optional: a lock is exclusive *to an owner*, so a
   * binding with only one identity cannot reach the refusal at all, and a contract that let it skip would report
   * green for the half of the seam that only exists under contention.
   */
  contender: Record<string, (...args: never[]) => unknown>;
  /**
   * Called once per freshly shared project, before any check touches it — the binding's chance to give
   * {@link contender} write access. Optional because it is *binding setup*, not a seam capability: the in-memory
   * server has no access control to arrange, while the live server needs a `WRITER` grant on every new project.
   */
  admit?(projectId: string): Promise<void>;
}

const BASE = {
  elements: [
    {
      id: "book",
      type: "Book",
      attributes: { title: { k: "s", v: "orig" }, pages: { k: "i", v: 100 } },
      references: {},
      maps: {},
      featureMaps: {},
      multiAttributes: {},
    },
  ],
};

/**
 * A project of `count` distinguishable elements, each padded to `padding` characters — the fixture the streaming
 * checkout is read back through.
 *
 * <p>Both dimensions are load-bearing. **Many** elements, because a one-element project cannot tell a stream reader
 * that reassembles the whole body from one that keeps only the first line. **Distinguishable** elements, because a
 * reader that yields the same element `n` times would otherwise pass on the count. And **padded**, because the bug a
 * hand-rolled NDJSON reader actually has is at a chunk boundary — a line split across two reads, or a multi-byte
 * sequence split across two decodes — and a body small enough to arrive in one chunk never reaches it. A quarter of a
 * megabyte crosses every chunk size a server or a socket picks.
 */
const wideProject = (count: number, padding: number) => ({
  elements: Array.from({ length: count }, (_, i) => ({
    id: `e-${i}`,
    type: "Book",
    attributes: {
      title: { k: "s", v: `element ${i} ${"x".repeat(padding)}` },
      pages: { k: "i", v: i },
    },
    references: {},
    maps: {},
    featureMaps: {},
    multiAttributes: {},
  })),
});

/**
 * Asserts that a streamed checkout is the buffered one — the whole claim of the streaming read path.
 *
 * <p>Reports the first element that differs rather than dumping two projects, because at this fixture size the
 * difference between "element 37 is missing" and a 256 KiB diff is the difference between a usable failure and one
 * nobody reads. `branch` is compared only when both sides carry it: the live seam reports it, the in-memory fake does
 * not model branches on a checkout result, and demanding it would fail the fake for something it never claimed.
 */
function assertSameCheckout(streamed: CheckoutLike, buffered: CheckoutLike, message: string): void {
  assertEqual(streamed.version, buffered.version, `${message}: the version the checkout is anchored at`);
  if (streamed.branch !== undefined && buffered.branch !== undefined) {
    assertEqual(streamed.branch, buffered.branch, `${message}: the branch the checkout is on`);
  }
  const got = elementsOf(streamed.project, `${message}: the streamed project`);
  const want = elementsOf(buffered.project, `${message}: the buffered project`);
  assertEqual(got.length, want.length, `${message}: the number of elements`);
  for (let i = 0; i < want.length; i++) {
    const a = JSON.stringify(got[i]);
    const b = JSON.stringify(want[i]);
    assertTrue(a === b, `${message}: element ${i} differs — streamed ${trim(a)}, buffered ${trim(b)}`);
  }
}

/** A checkout result as the contract reads it — `branch` optional, because only the live seam reports one. */
interface CheckoutLike {
  project: unknown;
  version: string;
  branch?: string;
}

function elementsOf(project: unknown, message: string): unknown[] {
  const elements = (project as { elements?: unknown } | null)?.elements;
  assertTrue(Array.isArray(elements), `${message} must be {elements: [...]}, got ${trim(JSON.stringify(project))}`);
  return elements as unknown[];
}

const trim = (text: string) => (text.length > 160 ? `${text.slice(0, 160)}…` : text);

const log = (message: string) => ({ author: "contract", timestamp: null, message });

/**
 * One attribute edit on the seeded book, shaped as the engine's `changePackageJson` emits it — `{ operations,
 * logMessage }`, not a bare operation array. The distinction is not cosmetic: an implementation that reads
 * `changePackage.operations` accepts a bare array as a commit of *nothing*, so the wrong shape here commits
 * successfully and only shows up as an empty span two checks later. Written the other way round first, and that
 * is exactly how it behaved.
 */
const retitle = (from: string, to: string, message: string) => ({
  operations: [
    { op: "attribute", element: "book", feature: "title", oldValue: { k: "s", v: from }, newValue: { k: "s", v: to } },
  ],
  logMessage: log(message),
});

/**
 * A chain of `count` retitles — `orig → step-0 → step-1 → …` — as one change package. Sequential rather than
 * repeated so the package is *valid*: each operation's `oldValue` is what its predecessor wrote, which is what the
 * server validates a change package against its base for.
 */
const retitleChain = (count: number, message: string) => {
  const operations: unknown[] = [];
  let from = "orig";
  for (let i = 0; i < count; i++) {
    const to = `step-${i}`;
    operations.push({
      op: "attribute", element: "book", feature: "title",
      oldValue: { k: "s", v: from }, newValue: { k: "s", v: to },
    });
    from = to;
  }
  return { operations, logMessage: log(message) };
};

/** The operation array alone, for the streaming path — which takes operations rather than a change package. */
const opsOf = (pkg: ReturnType<typeof retitle>) => pkg.operations;

/** Calls a verb by name, so a check reads the same whichever implementation is bound. */
const call = <T>(s: EndpointSubject, verb: string, ...args: unknown[]): Promise<T> =>
  Promise.resolve((s.endpoint[verb] as unknown as (...a: unknown[]) => T)(...args));

/** The same, on the second client — "someone else" doing it. */
const other = <T>(s: EndpointSubject, verb: string, ...args: unknown[]): Promise<T> =>
  Promise.resolve((s.contender[verb] as unknown as (...a: unknown[]) => T)(...args));

const branchOf = (s: EndpointSubject) => s.branch ?? "trunk";

/**
 * Asserts the *kind* of a rejection, not its wording. Both bindings raise the `@emf-vellum/client` error classes — the
 * live one by mapping the HTTP status, the fake by throwing them directly — and those set `name` from the class, so
 * the class name is the one thing about a failure that crosses the wire unchanged. Asserting on the message instead
 * would pin the server's prose; asserting only that *something* threw would accept a network error as a conflict.
 *
 * <p>That last case is not theoretical. Injecting "the endpoint no longer offers `commitStream`" into the live
 * binding made the streamed stale-base check throw a `TypeError` from the missing verb — which `assertThrows` alone
 * would have reported as the refusal it was looking for. The kind is what turned a false pass into a named failure.
 */
function assertKind(err: unknown, kind: string, message: string): void {
  const name = err instanceof Error ? err.name : typeof err;
  assertTrue(name === kind, `${message}: expected a ${kind}, got ${name} (${String(err)})`);
}

/**
 * Asserts a refusal's kind *and* its status, for the rejections whose whole point is which one they are.
 *
 * The distinction that earns this: a 409 says "the world moved, reconcile and try again" and a client is right to
 * retry it; a 400 says "this request can never succeed" and retrying is a loop. `commitWithRebase` acts on exactly
 * that difference, so a server that reported an unresolvable branch name as a conflict would put a client into one.
 */
function assertRefusal(err: unknown, kind: string, status: number, message: string): void {
  assertKind(err, kind, message);
  const actual = (err as { status?: unknown }).status;
  assertTrue(actual === status, `${message}: expected HTTP ${status}, got ${String(actual)} (${String(err)})`);
}

/** Shares a fresh project, admits the contender to it, and returns `{ projectId, version }`. */
async function seed(s: EndpointSubject): Promise<{ projectId: string; version: string }> {
  const projectId = s.freshProjectId();
  const shared = await call<{ version: string }>(s, "share", projectId, BASE, log("init"));
  if (s.admit) await s.admit(projectId);
  return { projectId, version: shared.version };
}

/** Shares a fresh project and forks `name` at its first version — the setup every cross-branch check starts from. */
async function seedFork(
  s: EndpointSubject,
  name: string,
): Promise<{ projectId: string; version: string; fork: string }> {
  const { projectId, version } = await seed(s);
  await call(s, "createBranch", projectId, name, version);
  return { projectId, version, fork: name };
}

/** A key unique to one check run, so two checks (or two runs against one live server) never share an outcome. */
let keys = 0;
const freshKey = (label: string) => `contract-${label}-${Date.now()}-${keys++}`;

export const ENDPOINT_CONTRACT: ContractCheck[] = [
  {
    name: "implements every verb the contract exercises",
    // First, and deliberately blunt: the defect this contract was written for was a missing method, not a wrong
    // answer. Naming the gap beats letting a later check fail on `endpoint.history is not a function`.
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const missing = REQUIRED_ENDPOINT_MEMBERS.filter((m) => typeof s.endpoint[m] !== "function");
      assertTrue(
        missing.length === 0,
        `this endpoint does not implement ${missing.join(", ")}. Optional on the SyncEndpoint type means a reduced `
          + "transport may omit it, not that a conformant one may — a fake that has it and a real client that does "
          + "not is exactly how the browser shipped unusable branch verbs.",
      );
      const absent = REQUIRED_CONTENDER_MEMBERS.filter((m) => typeof s.contender?.[m] !== "function");
      assertTrue(
        absent.length === 0,
        `this binding's second client does not implement ${absent.join(", ")}, so the contention checks below would `
          + "pass by never reaching a contended state.",
      );
    },
  },
  {
    name: "share establishes a head that headOf agrees with",
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version } = await seed(s);
      assertTrue(typeof version === "string" && version.length > 0, "share must return a version id");
      assertEqual(await call(s, "headOf", projectId, branchOf(s)), version, "headOf must report the shared version");
    },
  },
  {
    name: "checkout returns the shared state at the current head",
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version } = await seed(s);
      const out = await call<{ project: unknown; version: string }>(s, "checkout", projectId, branchOf(s));
      assertEqual(out.version, version, "checkout must be at the head share established");
      assertTrue(out.project != null, "checkout must return a project");
    },
  },
  {
    name: "commit advances the head to the version it returns",
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version } = await seed(s);
      const pkg = retitle("orig", "committed", "retitle");
      const receipt = await call<{ version: string }>(
        s, "commit", projectId, branchOf(s), version, pkg, pkg.logMessage,
      );
      assertTrue(receipt.version !== version, "a commit must mint a new version");
      assertEqual(await call(s, "headOf", projectId, branchOf(s)), receipt.version,
        "the head must be the version the receipt named");
    },
  },
  {
    name: "a commit on a stale base is refused",
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version } = await seed(s);
      await call(s, "commit", projectId, branchOf(s), version, retitle("orig", "first", "first"), log("first"));
      // `version` is now one behind; committing against it must not silently succeed or overwrite.
      const err = await assertThrows(
        () => call(s, "commit", projectId, branchOf(s), version, retitle("orig", "second", "stale"), log("stale")),
        "committing on a stale base must be refused",
      );
      assertKind(err, "ConflictError", "a stale base is the conflict the whole rebase loop keys on");
    },
  },
  {
    name: "getChanges spans the operations between two versions",
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version } = await seed(s);
      const pkg = retitle("orig", "spanned", "retitle");
      const receipt = await call<{ version: string }>(
        s, "commit", projectId, branchOf(s), version, pkg, pkg.logMessage,
      );
      const span = await call<unknown[]>(s, "getChanges", projectId, version, receipt.version);
      assertTrue(Array.isArray(span) && span.length > 0, "the span between two versions must carry the commit's ops");
    },
  },
  {
    name: "checkoutVersion reaches a superseded version",
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version } = await seed(s);
      await call(s, "commit", projectId, branchOf(s), version, retitle("orig", "newer", "newer"), log("newer"));
      const old = await call<{ version: string }>(s, "checkoutVersion", projectId, version);
      assertEqual(old.version, version, "checkoutVersion must return the version asked for, not the head");
    },
  },
  {
    name: "branches reports the default branch and where its head points",
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version } = await seed(s);
      const branches = await call<Array<{ name: string; head?: string }>>(s, "branches", projectId);
      const here = branches.find((b) => b.name === branchOf(s));
      assertTrue(here !== undefined, `branches must list ${branchOf(s)}`);
      assertEqual(here?.head, version, "the listed head must be the version share established");
    },
  },
  {
    name: "createBranch forks at the version given and leaves the source branch alone",
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version } = await seed(s);
      const created = await call<{ name: string; head: string }>(s, "createBranch", projectId, "contract-fork", version);
      assertEqual(created.name, "contract-fork", "createBranch must report the branch it made");
      assertEqual(await call(s, "headOf", projectId, "contract-fork"), version, "the fork must start at the fork point");
      assertEqual(await call(s, "headOf", projectId, branchOf(s)), version, "forking must not move the source branch");
    },
  },
  {
    name: "history is a rooted first-parent chain, oldest first",
    // The verb whose absence started this. Beyond being present it must report a chain a fork point can be
    // computed from: exactly one root, every `previous` resolving inside the chain, and the last row the head.
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version } = await seed(s);
      const pkg = retitle("orig", "second", "second");
      const receipt = await call<{ version: string }>(
        s, "commit", projectId, branchOf(s), version, pkg, pkg.logMessage,
      );
      const chain = await call<VersionLinkish[]>(s, "history", projectId, branchOf(s));

      assertTrue(chain.length >= 2, "a shared-then-committed project has at least two versions");
      assertEqual(chain[chain.length - 1]?.id, receipt.version, "history must be oldest-first, ending at the head");
      assertEqual(chain.filter((v) => v.previous == null).length, 1, "exactly one version may have no parent");
      const ids = new Set(chain.map((v) => v.id));
      const dangling = chain.filter((v) => v.previous != null && !ids.has(v.previous));
      assertEqual(dangling.map((v) => v.id), [], "every previous must resolve within the chain");
    },
  },
  {
    name: "checkout at head and checkoutVersion at that id materialize the same state",
    // Two routes reconstruct a project — one from a branch pointer, one from a version id. They resolve the same
    // version here, so any difference in what they return is a difference in reconstruction, not in the model.
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version } = await seed(s);
      const pkg = retitle("orig", "same either way", "retitle");
      const receipt = await call<{ version: string }>(
        s, "commit", projectId, branchOf(s), version, pkg, pkg.logMessage,
      );
      const atHead = await call<{ project: unknown; version: string }>(s, "checkout", projectId, branchOf(s));
      const atVersion = await call<{ project: unknown; version: string }>(
        s, "checkoutVersion", projectId, receipt.version,
      );
      assertEqual(atHead.version, atVersion.version, "the two routes must be at the same version");
      assertEqual(atHead.project, atVersion.project, "the two routes must reconstruct the same state");
    },
  },

  // --- exactly-once (spec §14.3) --------------------------------------------------------------------------------
  {
    name: "a repeated idempotency key returns the first receipt and does not advance the head",
    // The lost-acknowledgement case: the commit landed, the response did not arrive, the client retries. Without
    // this, a retry appends a second copy — and for a non-idempotent operation no later merge can undo that.
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version } = await seed(s);
      const key = freshKey("once");
      const pkg = retitle("orig", "once", "once");
      const first = await call<{ version: string }>(
        s, "commit", projectId, branchOf(s), version, pkg, pkg.logMessage, { idempotencyKey: key },
      );
      const retry = await call<{ version: string }>(
        s, "commit", projectId, branchOf(s), version, pkg, pkg.logMessage, { idempotencyKey: key },
      );
      assertEqual(retry.version, first.version, "a retry under the same key must return the original version");
      assertEqual(await call(s, "headOf", projectId, branchOf(s)), first.version,
        "a de-duplicated retry must not append a second version");
    },
  },
  {
    name: "the replay is the key's doing: the same base under a different key is refused as stale",
    // The anti-vacuity half of the check above. An implementation that simply ignored `expectedBase` would pass the
    // retry check for the wrong reason; this one fails it, because the only difference here is the key.
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version } = await seed(s);
      const pkg = retitle("orig", "once", "once");
      await call(s, "commit", projectId, branchOf(s), version, pkg, pkg.logMessage, { idempotencyKey: freshKey("a") });
      const err = await assertThrows(
        () => call(s, "commit", projectId, branchOf(s), version, pkg, pkg.logMessage,
          { idempotencyKey: freshKey("b") }),
        "a second key on an already-superseded base is a new commit on a stale base, and must be refused",
      );
      assertKind(err, "ConflictError", "a fresh key does not excuse a stale base");
    },
  },
  {
    name: "an idempotency key still replays after the head has moved past its base",
    // The ordering this pins is load-bearing and easy to get backwards: the token is honoured *before* the base is
    // checked. A retry after a lost acknowledgement necessarily carries a base the server has itself moved past —
    // its own commit moved it — so a base-first implementation rejects precisely the commit that already succeeded,
    // and the client, told "stale", reconciles and re-applies work the server is already holding.
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version } = await seed(s);
      const key = freshKey("replay");
      const mine = retitle("orig", "mine", "mine");
      const first = await call<{ version: string }>(
        s, "commit", projectId, branchOf(s), version, mine, mine.logMessage, { idempotencyKey: key },
      );
      const next = retitle("mine", "theirs", "theirs");
      const moved = await call<{ version: string }>(
        s, "commit", projectId, branchOf(s), first.version, next, next.logMessage,
      );

      const retry = await call<{ version: string }>(
        s, "commit", projectId, branchOf(s), version, mine, mine.logMessage, { idempotencyKey: key },
      );

      assertEqual(retry.version, first.version, "the retry must replay the original receipt, not be refused as stale");
      assertEqual(await call(s, "headOf", projectId, branchOf(s)), moved.version,
        "replaying must leave the head where the later commit put it");
    },
  },

  // --- the streaming encoding (spec §3.2) -----------------------------------------------------------------------
  {
    name: "a streamed commit advances the head and carries its operations",
    // `commitStream` is the encoding a large change package takes so the server can parse it incrementally. The
    // point of the check is that the encoding is all that differs: the head moves and the span is not empty, which
    // is the pair a silently-dropped body would fail while still returning a plausible receipt.
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version } = await seed(s);
      const pkg = retitle("orig", "streamed", "streamed");
      const receipt = await call<{ version: string }>(
        s, "commitStream", projectId, branchOf(s), version, opsOf(pkg), pkg.logMessage,
      );
      assertTrue(receipt.version !== version, "a streamed commit must mint a new version");
      assertEqual(await call(s, "headOf", projectId, branchOf(s)), receipt.version,
        "a streamed commit must advance the head like any other");
      const span = await call<unknown[]>(s, "getChanges", projectId, version, receipt.version);
      assertTrue(Array.isArray(span) && span.length > 0, "the streamed operations must be in the span it produced");
    },
  },
  {
    name: "a streamed commit on a stale base is refused",
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version } = await seed(s);
      await call(s, "commit", projectId, branchOf(s), version, retitle("orig", "first", "first"), log("first"));
      const stale = retitle("orig", "second", "stale");
      const err = await assertThrows(
        () => call(s, "commitStream", projectId, branchOf(s), version, opsOf(stale), stale.logMessage),
        "streaming must not be a way around the optimistic base check",
      );
      assertKind(err, "ConflictError", "a streamed stale-base commit is the same conflict as a buffered one");
    },
  },
  {
    name: "a change package past the streaming threshold commits, with every operation arriving",
    // `commit` auto-routes to the NDJSON path at `DEFAULT_STREAM_THRESHOLD` operations. The contract cannot see
    // *which* path a call took — the receipt is identical — and should not: what a caller depends on is that a
    // change package of any size commits and arrives whole. This is the only check that crosses the threshold, so
    // it is the only one that would notice the auto-routed path being misconfigured, and the failure it guards
    // against appears *only* above a size no small test reaches.
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version } = await seed(s);
      const big = retitleChain(DEFAULT_STREAM_THRESHOLD + 16, "a large change package");

      const receipt = await call<{ version: string }>(
        s, "commit", projectId, branchOf(s), version, big, big.logMessage,
      );

      assertEqual(await call(s, "headOf", projectId, branchOf(s)), receipt.version,
        "a large commit must advance the head like any other");
      const span = await call<unknown[]>(s, "getChanges", projectId, version, receipt.version);
      assertEqual(span.length, big.operations.length,
        "every operation must survive the encoding the client chose for a package this size");
    },
  },
  {
    name: "one idempotency key covers both encodings",
    // The retry of a large commit may take the other path — a client that streams by size can buffer its retry, or
    // the reverse, if the change package was rebased in between. If the key only de-duplicated within an encoding,
    // that retry would double-apply, and it would do so only above the streaming threshold: a bug that never
    // appears in a small test.
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version } = await seed(s);
      const key = freshKey("either-way");
      const pkg = retitle("orig", "either way", "either way");
      const buffered = await call<{ version: string }>(
        s, "commit", projectId, branchOf(s), version, pkg, pkg.logMessage, { idempotencyKey: key },
      );
      const streamed = await call<{ version: string }>(
        s, "commitStream", projectId, branchOf(s), version, opsOf(pkg), pkg.logMessage, { idempotencyKey: key },
      );
      assertEqual(streamed.version, buffered.version, "the streamed retry must replay the buffered commit's receipt");
      assertEqual(await call(s, "headOf", projectId, branchOf(s)), buffered.version,
        "switching encodings must not append a second version");
    },
  },
  {
    name: "a streamed checkout is the buffered checkout, element for element",
    // The reading half of §3.2, and the one that closed the asymmetry: for a long time a browser could *write* a
    // project too large to buffer — `commit` auto-routes past `DEFAULT_STREAM_THRESHOLD` operations — and had no way
    // to read one back, so a project could be created that its own client could not open. The claim is exact rather
    // than approximate: the server builds the buffered project by encoding each element of `project.elementIds()` in
    // turn, and the stream writes those same encodings one per line, so the two must be equal and not merely similar.
    //
    // The fixture is deliberately large. Reassembling NDJSON means buffering a partial line across reads, and every
    // way of getting that wrong — dropping the tail, mis-splitting a boundary, decoding a multi-byte sequence twice —
    // is invisible in a body that arrives in one chunk. See `wideProject` for why each of its dimensions is there.
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const projectId = s.freshProjectId();
      const wide = wideProject(64, 4096);
      await call(s, "share", projectId, wide, log("a project worth streaming"));
      if (s.admit) await s.admit(projectId);

      const streamed = await call<CheckoutLike>(s, "checkoutStream", projectId, branchOf(s));
      const buffered = await call<CheckoutLike>(s, "checkout", projectId, branchOf(s));

      assertEqual(elementsOf(buffered.project, "the fixture").length, wide.elements.length,
        "the fixture must arrive whole before the streamed read can be compared against it — a checkout that "
          + "returned one element would make the comparison below pass for the wrong reason");
      assertSameCheckout(streamed, buffered, "a streamed checkout at head");
    },
  },
  {
    name: "a streamed checkout of a past version reaches that version, not the head",
    // The by-version half, and the check that keeps `checkoutVersion-stream` from being served by whatever answers
    // `checkout-stream`. Committing first is what gives it teeth: with head and the requested version equal, a route
    // that ignored its `version` parameter entirely would pass.
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const projectId = s.freshProjectId();
      const wide = wideProject(24, 1024);
      const shared = await call<{ version: string }>(s, "share", projectId, wide, log("v1"));
      if (s.admit) await s.admit(projectId);
      const edit = {
        operations: [{
          op: "attribute", element: "e-0", feature: "pages",
          oldValue: { k: "i", v: 0 }, newValue: { k: "i", v: 999 },
        }],
        logMessage: log("v2"),
      };
      const moved = await call<{ version: string }>(
        s, "commit", projectId, branchOf(s), shared.version, edit, edit.logMessage,
      );

      const streamed = await call<CheckoutLike>(s, "checkoutVersionStream", projectId, shared.version);
      const buffered = await call<CheckoutLike>(s, "checkoutVersion", projectId, shared.version);

      assertTrue(moved.version !== shared.version, "the fixture must actually have moved the head");
      assertEqual(streamed.version, shared.version,
        "a streamed checkout of a superseded version must answer at that version, not at the head");
      assertSameCheckout(streamed, buffered, "a streamed checkout at a past version");
    },
  },

  // --- branches and merge commits (spec §6) ---------------------------------------------------------------------
  {
    name: "createBranch with no fork point forks from the current head",
    // The other half of `createBranch`, and a different code path on both sides: `from` omitted means "wherever the
    // default branch is now", which is only distinguishable from "wherever it started" once the branch has moved.
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version } = await seed(s);
      const pkg = retitle("orig", "moved on", "moved on");
      const moved = await call<{ version: string }>(
        s, "commit", projectId, branchOf(s), version, pkg, pkg.logMessage,
      );

      const created = await call<{ name: string; head: string }>(s, "createBranch", projectId, "contract-at-head");

      assertEqual(created.head, moved.version, "an omitted fork point means the head, not the version share made");
      assertEqual(await call(s, "headOf", projectId, "contract-at-head"), moved.version, "the new branch's head");
    },
  },
  {
    name: "branches diverge: each keeps its own head and its own first-parent chain",
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version, fork } = await seedFork(s, "contract-diverge");
      const mine = retitle("orig", "on trunk", "trunk");
      const theirs = retitle("orig", "on the fork", "fork");
      const onTrunk = await call<{ version: string }>(
        s, "commit", projectId, branchOf(s), version, mine, mine.logMessage,
      );
      const onFork = await call<{ version: string }>(
        s, "commit", projectId, fork, version, theirs, theirs.logMessage,
      );

      assertTrue(onTrunk.version !== onFork.version, "two branches must not share a version for different commits");
      assertEqual(await call(s, "headOf", projectId, branchOf(s)), onTrunk.version, "the source branch's head");
      assertEqual(await call(s, "headOf", projectId, fork), onFork.version, "the fork's head");

      const trunkChain = (await call<VersionLinkish[]>(s, "history", projectId, branchOf(s))).map((v) => v.id);
      const forkChain = (await call<VersionLinkish[]>(s, "history", projectId, fork)).map((v) => v.id);
      assertEqual(trunkChain, [version, onTrunk.version], "the source branch's chain is the fork point then its own");
      assertEqual(forkChain, [version, onFork.version], "the fork's chain is the fork point then its own");
    },
  },
  {
    name: "a span from the fork point carries only that branch's commits",
    // What a merge reads. `mergeBase` finds the fork point on both chains and then asks for each side's span; if a
    // span leaked the other branch's operations, a merge would apply the far side's edits twice.
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version, fork } = await seedFork(s, "contract-span");
      const mine = retitle("orig", "on trunk", "trunk");
      const theirs = retitle("orig", "on the fork", "fork");
      const onTrunk = await call<{ version: string }>(
        s, "commit", projectId, branchOf(s), version, mine, mine.logMessage,
      );
      const onFork = await call<{ version: string }>(
        s, "commit", projectId, fork, version, theirs, theirs.logMessage,
      );

      const trunkSpan = await call<unknown[]>(s, "getChanges", projectId, version, onTrunk.version);
      const forkSpan = await call<unknown[]>(s, "getChanges", projectId, version, onFork.version);
      assertTrue(trunkSpan.length > 0 && forkSpan.length > 0, "each side of a fork must have a non-empty span");
      assertTrue(
        JSON.stringify(trunkSpan) !== JSON.stringify(forkSpan),
        "the two sides of a fork must not report the same operations — a span keyed on the project rather than the "
          + "chain would, and every merge would then be a no-op that looked like agreement",
      );
    },
  },
  {
    name: "a merge commit lands on its target branch and moves only that branch",
    // The cross-branch merge edge. It rides the ordinary commit route with a `mergedFrom`, which is why a later
    // check can hold it to the same stale-base refusal as any other commit.
    //
    // That the second parent is recorded is the next check.
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version, fork } = await seedFork(s, "contract-merge-src");
      const theirs = retitle("orig", "on the fork", "fork");
      const onFork = await call<{ version: string }>(
        s, "commit", projectId, fork, version, theirs, theirs.logMessage,
      );
      const merge = retitle("orig", "merged", "merge the fork in");

      const merged = await call<{ version: string }>(
        s, "commit", projectId, branchOf(s), version, merge, merge.logMessage, { mergedFrom: onFork.version },
      );

      assertTrue(merged.version !== version, "a merge commit must mint a version");
      assertEqual(await call(s, "headOf", projectId, branchOf(s)), merged.version, "the merged-into branch's head");
      assertEqual(await call(s, "headOf", projectId, fork), onFork.version, "merging must not move the merged-from branch");
    },
  },
  {
    name: "a merge commit's second parent is in its branch's history",
    // The next merge between the two branches starts from it. Without it that merge would bring the same changes in
    // again, and ask about conflicts already decided.
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version, fork } = await seedFork(s, "contract-merge-parent");
      const theirs = retitle("orig", "on the fork", "fork");
      const onFork = await call<{ version: string }>(
        s, "commit", projectId, fork, version, theirs, theirs.logMessage,
      );
      const merge = retitle("orig", "merged", "merge the fork in");
      const merged = await call<{ version: string }>(
        s, "commit", projectId, branchOf(s), version, merge, merge.logMessage, { mergedFrom: onFork.version },
      );
      const rows = await call<Array<{ id: string; mergedFrom?: string }>>(s, "history", projectId, branchOf(s));
      assertEqual(rows.find((r) => r.id === merged.version)?.mergedFrom, onFork.version, "the merge commit's second parent");
      assertEqual(rows.find((r) => r.id === version)?.mergedFrom, undefined, "an ordinary version's second parent");
    },
  },
  {
    name: "a merge commit on a stale base is refused like any other commit",
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version, fork } = await seedFork(s, "contract-merge-stale");
      const theirs = retitle("orig", "on the fork", "fork");
      const onFork = await call<{ version: string }>(
        s, "commit", projectId, fork, version, theirs, theirs.logMessage,
      );
      await call(s, "commit", projectId, branchOf(s), version, retitle("orig", "moved on", "moved"), log("moved"));

      const merge = retitle("orig", "merged", "merge the fork in");
      const err = await assertThrows(
        () => call(s, "commit", projectId, branchOf(s), version, merge, merge.logMessage,
          { mergedFrom: onFork.version }),
        "a merge commit must not be exempt from the base check",
      );
      assertKind(err, "ConflictError", "a stale merge is a conflict, not a special case");
    },
  },

  // --- the sync lock (spec §7.3) --------------------------------------------------------------------------------
  {
    name: "the sync lock is exclusive, and releasing it hands it on",
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId } = await seed(s);
      const mine = await call<unknown>(s, "acquireLock", projectId);
      assertTrue(mine != null, "acquiring a free lock must return a token");

      const err = await assertThrows(
        () => other(s, "acquireLock", projectId),
        "a lock held by one client must not be handed to another",
      );
      assertKind(err, "LockUnavailableError", "the whole point of a typed lock error is that a caller can back off");

      await call(s, "releaseLock", projectId, mine);
      const theirs = await other<unknown>(s, "acquireLock", projectId);
      assertTrue(theirs != null, "a released lock must be acquirable by the client that was refused");
      await other(s, "releaseLock", projectId, theirs);
    },
  },
  {
    name: "re-acquiring a lock you already hold is a renewal, not a refusal",
    // A client that reacquires around a long sync must not deadlock against itself. The server's lease store keys
    // the refusal on the *owner*, not on the lock being held at all; a check that only proved exclusivity would
    // pass just as well against an implementation that refused everyone, including the holder.
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId } = await seed(s);
      const first = await call<unknown>(s, "acquireLock", projectId);
      const again = await call<unknown>(s, "acquireLock", projectId);
      assertTrue(again != null, "the holder must be able to renew its own lease");
      await call(s, "releaseLock", projectId, again);
      // Released — so someone else may now take it, which is what proves the renewal did not leak a second lease.
      const theirs = await other<unknown>(s, "acquireLock", projectId);
      assertTrue(theirs != null, `releasing a renewed lease must free it (the first token was ${String(first)})`);
      await other(s, "releaseLock", projectId, theirs);
    },
  },
  {
    name: "a commit is refused while someone else holds the sync lock, and accepted once released",
    // Note the kind: a lock-blocked commit is a ConflictError (409), not the LockUnavailableError (423) that a
    // contended `acquireLock` raises. That is the server's mapping and it is the right one — the caller never asked
    // for a lock, so what it needs to hear is "retry after reconciling", the same thing a stale base tells it.
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version } = await seed(s);
      const held = await other<unknown>(s, "acquireLock", projectId);
      const pkg = retitle("orig", "under the lock", "blocked");

      const err = await assertThrows(
        () => call(s, "commit", projectId, branchOf(s), version, pkg, pkg.logMessage),
        "a commit must not slip past another client's sync lock",
      );
      assertKind(err, "ConflictError", "a lock-blocked commit reaches the client as a conflict to retry");
      assertEqual(await call(s, "headOf", projectId, branchOf(s)), version, "the refused commit must not have landed");

      await other(s, "releaseLock", projectId, held);
      const receipt = await call<{ version: string }>(
        s, "commit", projectId, branchOf(s), version, pkg, pkg.logMessage,
      );
      assertEqual(await call(s, "headOf", projectId, branchOf(s)), receipt.version,
        "once the lock is released the very same commit must be accepted");
    },
  },

  // --- how a refusal is typed ------------------------------------------------------------------------------------
  //
  // Every status below was read off a live server before the check was written, not assumed — two of the guesses
  // were wrong. What is deliberately *not* here: 401 and 403 need an identity the in-memory server has no notion
  // of (and an unknown project is 403 rather than 404 on the live server, so as not to leak a project's existence
  // to a caller who may not read it); 402, 429 and 503 need server configuration a contract binding cannot arrange;
  // 413 needs a body over the server's limit, which is slow and configuration-dependent to produce. Naming them
  // here is the point — an error class nobody exercises is one nobody has checked either implementation raises.
  //
  // Two more client-side behaviours are out of scope for the same structural reason the error taxonomy's gaps are:
  // this contract binds two *different classes*, so anything `RepositoryEndpoint` does before or after the wire is
  // not shared with the in-memory server and cannot be a shared check. `createBranch` refusing an unusable name
  // locally, and `branches()` falling back to a bare name list from a server predating `heads`, are both of that
  // kind; both are unit-tested in `vellum-client-web`.
  {
    name: "sharing a project id that already exists is refused as a conflict",
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId } = await seed(s);
      const err = await assertThrows(
        () => call(s, "share", projectId, BASE, log("again")),
        "share must not silently overwrite or fork an existing project",
      );
      assertRefusal(err, "ConflictError", 409, "a taken project id is a conflict — the caller may pick another and retry");
    },
  },
  {
    name: "creating a branch whose name is taken is refused as a conflict",
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version, fork } = await seedFork(s, "contract-taken");
      const err = await assertThrows(
        () => call(s, "createBranch", projectId, fork, version),
        "a second branch of the same name must not silently move the first",
      );
      assertRefusal(err, "ConflictError", 409, "a taken branch name is a conflict");
    },
  },
  {
    name: "naming a branch that does not exist is refused, and not as a conflict",
    // The pair to the check above, and the reason `assertRefusal` pins the status. Both are refusals; only one is
    // worth retrying. A server that answered 409 here would have `commitWithRebase` reconcile and retry forever
    // against a branch name that is never going to resolve.
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId } = await seed(s);
      const err = await assertThrows(
        () => call(s, "headOf", projectId, "no-such-branch"),
        "a branch that does not exist must not report a head",
      );
      assertRefusal(err, "VellumError", 400, "an unresolvable branch name is a bad request, not a conflict");
    },
  },
  {
    name: "asking for a version that does not exist is refused, and not as a conflict",
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId } = await seed(s);
      const err = await assertThrows(
        () => call(s, "checkoutVersion", projectId, "v-does-not-exist"),
        "a version that does not exist must not materialize a state",
      );
      assertRefusal(err, "VellumError", 400, "an unresolvable version is a bad request, not a conflict");
    },
  },
  {
    name: "a span between unrelated versions is refused rather than answered empty",
    // The most dangerous empty value in the seam. `getChanges` legitimately returns `[]` for a span of no
    // commits — `from === to` — so a server that answered `[]` for a `from` that is not an ancestor of `to` would
    // be indistinguishable from "nothing changed". A merge reading that concludes the branches agree and commits
    // the agreement. Both halves are asserted here, because only the pair rules that out.
    async run(subject) {
      const s = subject as unknown as EndpointSubject;
      const { projectId, version, fork } = await seedFork(s, "contract-unrelated");
      const theirs = retitle("orig", "on the fork", "fork");
      const onFork = await call<{ version: string }>(
        s, "commit", projectId, fork, version, theirs, theirs.logMessage,
      );

      assertEqual(await call(s, "getChanges", projectId, version, version), [],
        "a span of no commits is legitimately empty — which is exactly why the next one must not be");
      const err = await assertThrows(
        () => call(s, "getChanges", projectId, onFork.version, version),
        "a from that is not an ancestor of to must be reported, not answered with an empty span",
      );
      assertRefusal(err, "VellumError", 400, "an unreachable span is a bad request");
    },
  },
];
