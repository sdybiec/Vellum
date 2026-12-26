import { sha256Hex } from "@emf-vellum/client";
import { assertEqual, assertThrows, assertTrue, type ContractCheck } from "./contract-checks.js";

/**
 * The behavioural contract for the browser's **project-administration** surface — `RepositoryGateway`,
 * `AclGateway` and `HistoryGateway`: the catalog, per-project metadata, role grants, version history and tags.
 *
 * <p><b>A different axis from `ENDPOINT_CONTRACT`, deliberately.</b> That contract holds two *implementations* of
 * the sync seam to one list. There is only one browser implementation of these gateways, so this one holds one
 * client to two *servers*: the in-memory `vellumServerFetch` double, and a live Vellum server over real HTTP. What
 * it pins is therefore the **double**, against the thing it doubles.
 *
 * <p>That is the gap it was written for. `gateways.test.ts` exercises the same three classes against `mockFetch` —
 * canned replies, written by hand, never compared to a server — and the double they shared was demonstrably
 * fictional: it answered `branches` with a hardcoded `["trunk"]` whatever the project had, `contentType` and
 * `metamodel` with `null` whatever `share` recorded, ignored the `branch` a head lookup asked for, and had no route
 * at all for ACL, tags or delete. Every one of those is a way for an app's tests to be green against a server that
 * does not exist. A double nobody compares to the real thing is a fixture with a network API.
 *
 * <p><b>Where the shapes come from.</b> Every status and every ordering below was read off a running server before
 * the check was written, not inferred from the client. That is not ceremony: doing it turned up that
 * `HistoryGateway.history`'s own doc comment claimed newest-first ordering when the server returns oldest-first, so
 * a caller reading `[0]` as "latest" would have rendered the root commit.
 */

/** The gateway verbs a conformant binding must provide, per gateway. */
export const REQUIRED_GATEWAY_MEMBERS = {
  projects: ["listProjects", "headOf", "branches", "contentTypeOf", "metamodelOf", "details", "deleteProject"],
  acl: ["grants", "grant", "revoke"],
  versions: ["history", "tags", "tag", "removeTag"],
  schemas: ["contentOf", "upload", "catalog", "catalogEntry", "publish"],
} as const;

/** A version row as `HistoryGateway.history` reports it. Structural, so a binding need not import the client type. */
interface Row {
  id: string;
  branch: string;
  operations: number;
  hasSnapshot: boolean;
  tags: string[];
  author?: string;
  message?: string;
  previous?: string;
  mergedFrom?: string;
  metamodel?: string;
}

type Verbs = Record<string, (...args: never[]) => unknown>;

/** What a gateway check needs: the three gateways, and the means to put a project in front of them. */
export interface GatewaySubject {
  /** `RepositoryGateway`. */
  projects: Verbs;
  /** `AclGateway`. */
  acl: Verbs;
  /** `HistoryGateway`. Named for what it holds, since `history` is also one of its verbs. */
  versions: Verbs;
  /** `MetamodelGateway` — the schema surface (ADR 0008): a project's `.ecore` content and the server-wide catalog. */
  schemas: Verbs;
  /**
   * A name no catalog entry uses yet — the catalog is *server-wide*, so unlike every project in this contract it is
   * shared between checks and between runs. A binding against a live server that reused one nsURI would have its
   * checks pass or fail depending on what an earlier run left behind.
   */
  freshNsUri(): string;
  /**
   * Shares a fresh, empty project — through whatever seam the binding has — and returns its id and first version.
   * The gateways are read-mostly and cannot create a project, so a check cannot arrange its own subject without this.
   */
  share(options?: { metamodel?: string; contentType?: string }): Promise<{ projectId: string; version: string }>;
  /** Commits one more version onto the default branch, with `message`, and returns the new version id. */
  commit(projectId: string, base: string, message: string): Promise<string>;
  /**
   * Forks `name` at `from`. Needed because the two checks that read a *branch* are otherwise vacuous on a project
   * that has only one: a gateway answering `["trunk"]` from a literal, or a head lookup ignoring the branch it was
   * asked for, both pass perfectly against a project with a single branch — and both are exactly what the in-memory
   * double used to do.
   */
  branch(projectId: string, name: string, from: string): Promise<void>;
  /** The username the binding is authenticated as — the ADMIN a fresh share creates. */
  self: string;
  /** Another username the server knows, for the grant and revoke checks. Never the same as {@link self}. */
  otherUser: string;
}

const call = <T>(verbs: Verbs, verb: string, ...args: unknown[]): Promise<T> =>
  Promise.resolve((verbs[verb] as unknown as (...a: unknown[]) => T)(...args));

/**
 * Compares a `user → role` map irrespective of key order.
 *
 * `assertEqual` compares JSON text, which pins an ordering neither side promises: the live server returns its grants
 * sorted, the in-memory double returns them in insertion order, and the two are the same map. The first live run
 * failed on exactly that, and the check was wrong, not the server.
 */
function assertGrants(actual: unknown, expected: Record<string, string>, message: string): void {
  const sorted = (o: unknown) =>
    JSON.stringify(Object.fromEntries(Object.entries(o as Record<string, string>).sort(([a], [b]) => (a < b ? -1 : 1))));
  assertTrue(sorted(actual) === sorted(expected), `${message}: expected ${sorted(expected)}, got ${sorted(actual)}`);
}

/** Asserts a refusal's kind and status. See the endpoint contract's note: the status is the retry advice. */
function assertRefusal(err: unknown, kind: string, status: number, message: string): void {
  const name = err instanceof Error ? err.name : typeof err;
  assertTrue(name === kind, `${message}: expected a ${kind}, got ${name} (${String(err)})`);
  const actual = (err as { status?: unknown }).status;
  assertTrue(actual === status, `${message}: expected HTTP ${status}, got ${String(actual)} (${String(err)})`);
}

/** UTF-8 bytes of `text` — a readable stand-in for a real `.ecore` where the exact content does not matter. */
const bytesOf = (text: string) => new TextEncoder().encode(text);

/** All 256 byte values, for the checks where the exact content is the whole point. */
function everyByteValue(): Uint8Array {
  const all = new Uint8Array(256);
  for (let i = 0; i < 256; i++) all[i] = i;
  return all;
}

/** Compares byte sequences exactly, reporting the first divergence rather than dumping both. */
function assertBytes(actual: Uint8Array | null | undefined, expected: Uint8Array, message: string): void {
  assertTrue(actual !== null && actual !== undefined, `${message}: got ${String(actual)} rather than bytes`);
  const bytes = actual as Uint8Array;
  assertEqual(bytes.length, expected.length, `${message}: length`);
  for (let i = 0; i < expected.length; i++) {
    assertTrue(bytes[i] === expected[i],
      `${message}: byte ${i} is ${String(bytes[i])}, expected ${String(expected[i])}`);
  }
}

export const GATEWAY_CONTRACT: ContractCheck[] = [
  {
    name: "implements every gateway verb the contract exercises",
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const missing: string[] = [];
      for (const [gateway, verbs] of Object.entries(REQUIRED_GATEWAY_MEMBERS)) {
        const held = s[gateway as keyof typeof REQUIRED_GATEWAY_MEMBERS];
        for (const verb of verbs) if (typeof held?.[verb] !== "function") missing.push(`${gateway}.${verb}`);
      }
      assertTrue(missing.length === 0, `this binding does not implement ${missing.join(", ")}`);
    },
  },

  // --- RepositoryGateway: the catalog and per-project metadata ---------------------------------------------------
  {
    name: "a shared project appears in the catalog",
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const { projectId } = await s.share();
      const catalog = await call<string[]>(s.projects, "listProjects");
      assertTrue(catalog.includes(projectId), `the catalog must list ${projectId}; it listed ${catalog.join(", ")}`);
      assertTrue(!catalog.includes(`${projectId}-never-shared`), "the catalog must not list a project nobody shared");
    },
  },
  {
    name: "headOf reports the shared version, and follows a commit",
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const { projectId, version } = await s.share();
      assertEqual(await call(s.projects, "headOf", projectId), version, "the head of a freshly shared project");
      const next = await s.commit(projectId, version, "second");
      assertEqual(await call(s.projects, "headOf", projectId), next, "the head after a commit");

      // And it resolves the branch it was *given*, which a single-branch project cannot show: the fork stays at the
      // version it was made from while the default branch has moved on.
      await s.branch(projectId, "parked", version);
      assertEqual(await call(s.projects, "headOf", projectId, "parked"), version, "the head of a named branch");
      assertEqual(await call(s.projects, "headOf", projectId), next, "the default branch is still where it was");
    },
  },
  {
    name: "branches lists every branch the project has, not just the default one",
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const { projectId, version } = await s.share();
      assertEqual(await call(s.projects, "branches", projectId), ["trunk"],
        "a freshly shared project has exactly the default branch");

      await s.branch(projectId, "release", version);

      const branches = await call<string[]>(s.projects, "branches", projectId);
      assertEqual([...branches].sort(), ["release", "trunk"], "both branches, once a second one exists");
    },
  },
  {
    name: "contentType and metamodel are null unless share recorded them",
    // The double answered `null` unconditionally, so a test asserting "no metamodel" passed against a project that
    // had one. Both halves are here because only the pair distinguishes "reads the recorded value" from "returns
    // null" — and the second passes the first half perfectly.
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const plain = await s.share();
      assertEqual(await call(s.projects, "contentTypeOf", plain.projectId), null, "an unrecorded content-type");
      assertEqual(await call(s.projects, "metamodelOf", plain.projectId), null, "an unrecorded metamodel");

      const recorded = await s.share({ metamodel: "http://example/m", contentType: "application/x-rubric" });
      assertEqual(await call(s.projects, "contentTypeOf", recorded.projectId), "application/x-rubric",
        "share must record the content-type it was given (ADR 0014)");
      assertEqual(await call(s.projects, "metamodelOf", recorded.projectId), "http://example/m",
        "share must record the metamodel it was given (ADR 0008)");
    },
  },
  {
    name: "details composes exactly what the individual reads report",
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const { projectId } = await s.share({ metamodel: "http://example/d" });
      const details = await call<Record<string, unknown>>(s.projects, "details", projectId);
      assertEqual(details.projectId, projectId, "details names its project");
      assertEqual(details.head, await call(s.projects, "headOf", projectId), "details.head");
      assertEqual(details.branches, await call(s.projects, "branches", projectId), "details.branches");
      assertEqual(details.contentType, await call(s.projects, "contentTypeOf", projectId), "details.contentType");
      assertEqual(details.metamodel, await call(s.projects, "metamodelOf", projectId), "details.metamodel");
    },
  },
  {
    name: "deleting a project requires the project id as confirmation, and removes it",
    // The confirmation is the whole safety property: a mis-click must not destroy a project. A server that accepted
    // any confirmation would pass a check that only asserted the delete worked, which is why the refusal is asserted
    // first *and* the project is checked to still be there afterwards.
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const { projectId } = await s.share();
      const err = await assertThrows(
        () => call(s.projects, "deleteProject", projectId, "not-the-id"),
        "a wrong confirmation must not delete a project",
      );
      assertRefusal(err, "VellumError", 400, "a mistyped confirmation is a bad request");
      assertTrue((await call<string[]>(s.projects, "listProjects")).includes(projectId),
        "the refused delete must have left the project alone");

      await call(s.projects, "deleteProject", projectId, projectId);
      assertTrue(!(await call<string[]>(s.projects, "listProjects")).includes(projectId),
        "a confirmed delete must remove the project from the catalog");
    },
  },

  // --- AclGateway: role grants and the last-admin invariant ------------------------------------------------------
  {
    name: "sharing a project makes the sharer its ADMIN",
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const { projectId } = await s.share();
      assertGrants(await call(s.acl, "grants", projectId), { [s.self]: "ADMIN" },
        "a freshly shared project's grants are exactly its sharer, as ADMIN");
    },
  },
  {
    name: "granting adds a role, and re-granting changes it rather than adding a second",
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const { projectId } = await s.share();
      await call(s.acl, "grant", projectId, s.otherUser, "READER");
      assertGrants(await call(s.acl, "grants", projectId), { [s.self]: "ADMIN", [s.otherUser]: "READER" },
        "the grants after a READER grant");
      await call(s.acl, "grant", projectId, s.otherUser, "WRITER");
      assertGrants(await call(s.acl, "grants", projectId), { [s.self]: "ADMIN", [s.otherUser]: "WRITER" },
        "a second grant to the same user must replace the role, not accumulate one");
    },
  },
  {
    name: "revoking removes a grant",
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const { projectId } = await s.share();
      await call(s.acl, "grant", projectId, s.otherUser, "WRITER");
      await call(s.acl, "revoke", projectId, s.otherUser);
      assertGrants(await call(s.acl, "grants", projectId), { [s.self]: "ADMIN" }, "the grants after a revoke");
    },
  },
  {
    name: "the last ADMIN can be neither revoked nor demoted",
    // The invariant that keeps a project administrable. Both halves matter and they are separate code paths on the
    // server: revoking the only admin and demoting the only admin are different requests reaching different guards.
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const { projectId } = await s.share();

      const revoked = await assertThrows(
        () => call(s.acl, "revoke", projectId, s.self),
        "revoking the only ADMIN must be refused",
      );
      assertRefusal(revoked, "ConflictError", 409, "losing the last ADMIN is a conflict");

      const demoted = await assertThrows(
        () => call(s.acl, "grant", projectId, s.self, "READER"),
        "demoting the only ADMIN must be refused",
      );
      assertRefusal(demoted, "ConflictError", 409, "demoting the last ADMIN is a conflict");

      assertGrants(await call(s.acl, "grants", projectId), { [s.self]: "ADMIN" },
        "both refusals must have left the grants untouched");
    },
  },
  {
    name: "an ADMIN that is not the last one can be revoked",
    // The anti-vacuity pair to the check above: an implementation that refused *every* revoke of an ADMIN, or every
    // revoke at all, would pass that one and fail this.
    //
    // It revokes the *second* admin rather than the caller, and that is not squeamishness. Revoking yourself as one
    // of two admins is legal, and then you can no longer read the ACL to confirm it — the first version of this
    // check did exactly that and failed with a 403 on its own assertion. The invariant under test is "an admin who
    // is not the last may be removed", which this reaches without the caller giving up the access it needs.
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const { projectId } = await s.share();
      await call(s.acl, "grant", projectId, s.otherUser, "ADMIN");
      assertGrants(await call(s.acl, "grants", projectId), { [s.self]: "ADMIN", [s.otherUser]: "ADMIN" },
        "two admins before the revoke");

      await call(s.acl, "revoke", projectId, s.otherUser);

      assertGrants(await call(s.acl, "grants", projectId), { [s.self]: "ADMIN" },
        "revoking one of two admins must succeed, leaving the other");
    },
  },

  // --- HistoryGateway: version rows and tags ---------------------------------------------------------------------
  {
    name: "history is oldest-first and ends at the head",
    // Read off a live server, against `HistoryGateway.history`'s own doc comment, which said newest-first. Pinned
    // here because the difference is invisible until a caller takes `[0]` as the latest version and renders the
    // project's first commit as its current state.
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const { projectId, version } = await s.share();
      const second = await s.commit(projectId, version, "second");

      const rows = await call<Row[]>(s.versions, "history", projectId);

      assertEqual(rows.map((r) => r.id), [version, second], "history must run oldest-first, ending at the head");
      assertEqual(rows[0]?.previous, undefined, "the root row has no previous");
      assertEqual(rows[1]?.previous, version, "each later row names its first parent");
    },
  },
  {
    name: "a history row carries the author, message and operation count of its commit",
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const { projectId, version } = await s.share();
      await s.commit(projectId, version, "a distinctive message");

      const rows = await call<Row[]>(s.versions, "history", projectId);
      const latest = rows[rows.length - 1]!;
      assertEqual(latest.message, "a distinctive message", "the row's message");
      assertEqual(latest.branch, "trunk", "the row's branch");
      assertTrue(latest.operations > 0, "a commit's row must report the operations it carried");
      assertTrue(typeof latest.author === "string" && latest.author.length > 0, "the row's author");
    },
  },
  {
    name: "a history row carries the metamodel its version was stored under, and none where share recorded none",
    // After a model upgrade this is the only thing that says which metamodel reads an old version, so a client that
    // drops it reads old state as if it were current.
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const { projectId, version } = await s.share({ metamodel: "http://example/m" });
      await s.commit(projectId, version, "second");
      const rows = await call<Row[]>(s.versions, "history", projectId);
      assertEqual(rows.map((r) => r.metamodel), ["http://example/m", "http://example/m"],
        "each row's metamodel, the shared version's and a commit's");

      const plain = await s.share();
      const unrecorded = await call<Row[]>(s.versions, "history", plain.projectId);
      assertEqual(unrecorded.map((r) => r.metamodel), [undefined], "a project with no metamodel has none on its rows");
    },
  },
  {
    name: "a fresh project has no tags",
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const { projectId } = await s.share();
      assertEqual(await call(s.versions, "tags", projectId), {}, "a project nobody tagged has no tags");
    },
  },
  {
    name: "tagging a version records name to version, and shows on that version's row",
    // The tag surface has two readers that must agree: the `name → version` map, and the `tags` array on each
    // history row. They are separate server-side projections of one fact, so a check that read only one would let
    // them drift — and a release marker that shows in one view and not the other is exactly the confusing result.
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const { projectId, version } = await s.share();
      await s.commit(projectId, version, "second");

      await call(s.versions, "tag", projectId, version, "rel-1");

      assertEqual(await call(s.versions, "tags", projectId), { "rel-1": version }, "the name to version map");
      const rows = await call<Row[]>(s.versions, "history", projectId);
      assertEqual(rows.find((r) => r.id === version)?.tags, ["rel-1"], "the tagged version's row carries the name");
      assertEqual(rows.find((r) => r.id !== version)?.tags, [], "an untagged version's row carries no name");
    },
  },
  {
    name: "re-tagging an existing name moves it",
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const { projectId, version } = await s.share();
      const second = await s.commit(projectId, version, "second");

      await call(s.versions, "tag", projectId, version, "latest");
      await call(s.versions, "tag", projectId, second, "latest");

      assertEqual(await call(s.versions, "tags", projectId), { latest: second },
        "a repeated tag name moves rather than duplicating or being refused");
    },
  },
  {
    name: "removeTag reports whether the tag existed",
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const { projectId, version } = await s.share();
      await call(s.versions, "tag", projectId, version, "rel-1");

      assertEqual(await call(s.versions, "removeTag", projectId, "rel-1"), true, "removing a tag that existed");
      assertEqual(await call(s.versions, "removeTag", projectId, "rel-1"), false, "removing it a second time");
      assertEqual(await call(s.versions, "removeTag", projectId, "never-existed"), false, "removing an unknown tag");
      assertEqual(await call(s.versions, "tags", projectId), {}, "the tag is gone from the map");
    },
  },

  // --- MetamodelGateway: the schema surface (ADR 0008) -----------------------------------------------------------
  {
    name: "a project with no metamodel uploaded answers null for its content",
    // The state a check must not confuse with a failure. A project can be shared without a schema, and can even
    // *name* one it never uploaded — `metamodelOf` non-null beside `contentOf` null is legitimate, which is why the
    // two are separate routes and this check asserts them together.
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const { projectId } = await s.share({ metamodel: "rubric:book" });
      assertEqual(await call(s.projects, "metamodelOf", projectId), "rubric:book",
        "share recorded a metamodel id, so the id route must report it");
      assertEqual(await call(s.schemas, "contentOf", projectId), null,
        "recording an id does not upload content: the content route must answer null, not the id and not an error");
    },
  },
  {
    name: "an uploaded metamodel reads back byte for byte",
    // The bytes matter, not a string. An .ecore can be UTF-16, carry a BOM, or hold any byte at all, and the wire is
    // JSON — so the base64 encoding is the only thing between the file and silent corruption. Client and double
    // encode independently (see `http.ts`), so agreement here is agreement between two implementations.
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const { projectId } = await s.share();
      const ecore = everyByteValue();

      await call(s.schemas, "upload", projectId, ecore);

      assertBytes(await call(s.schemas, "contentOf", projectId), ecore, "the uploaded metamodel");
    },
  },
  {
    name: "re-uploading a metamodel replaces it rather than appending",
    // A schema is edited and re-uploaded during development, and the failure a naive store has is to keep the first
    // one or concatenate. Different lengths, so a store that answered either would fail on the length alone.
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const { projectId } = await s.share();
      await call(s.schemas, "upload", projectId, bytesOf("first schema, longer than the second"));

      const second = bytesOf("second");
      await call(s.schemas, "upload", projectId, second);

      assertBytes(await call(s.schemas, "contentOf", projectId), second, "the replaced metamodel");
    },
  },
  {
    name: "an empty metamodel is content, not the absence of content",
    // Zero bytes and "never uploaded" are different states and must not collapse: the wire distinguishes them as ""
    // and null, and a binding that treated an empty string as absent would report a project as unschema'd forever.
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const { projectId } = await s.share();
      await call(s.schemas, "upload", projectId, new Uint8Array(0));

      const content = await call<Uint8Array | null>(s.schemas, "contentOf", projectId);
      assertTrue(content !== null, "an uploaded empty metamodel must not read back as null");
      assertEqual(content!.length, 0, "an uploaded empty metamodel reads back as zero bytes");
    },
  },
  {
    name: "publishing to the catalog lists the nsURI and returns the content's own SHA-256",
    // The catalog is content-addressed, and the hash is the plain SHA-256 of the bytes — verified here against the
    // browser's own `sha256Hex` rather than taken on trust. That is what makes this an agreement between two
    // independent digests (Web Crypto in the browser, the server's in Java) instead of a restatement: a server
    // returning any other token, and a double returning an invented one, both fail.
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const nsUri = s.freshNsUri();
      const ecore = bytesOf(`<ecore:EPackage nsURI="${nsUri}"/>`);

      const hash = await call<string>(s.schemas, "publish", nsUri, ecore);

      assertEqual(hash, await sha256Hex(ecore),
        "the catalog hash must be the lowercase-hex SHA-256 of the content the client sent");
      const listed = await call<string[]>(s.schemas, "catalog");
      assertTrue(listed.includes(nsUri), `the catalog must list ${nsUri}; it listed ${listed.join(", ") || "nothing"}`);
    },
  },
  {
    name: "a catalog entry reads back the content and the hash it was published under",
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const nsUri = s.freshNsUri();
      const ecore = everyByteValue();
      const published = await call<string>(s.schemas, "publish", nsUri, ecore);

      const entry = await call<{ content: Uint8Array; hash: string } | null>(s.schemas, "catalogEntry", nsUri);

      assertTrue(entry !== null, `the catalog must hold ${nsUri} straight after publishing it`);
      assertBytes(entry!.content, ecore, "the catalog entry's content");
      assertEqual(entry!.hash, published, "reading an entry must report the hash publishing it returned");
    },
  },
  {
    name: "an nsURI the catalog does not hold reads as null, not as an error",
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      assertEqual(await call(s.schemas, "catalogEntry", s.freshNsUri()), null,
        "an unpublished nsURI is an absence the caller handles, not a failure it catches");
    },
  },
  {
    name: "re-publishing an nsURI replaces its content, and the hash follows",
    // The catalog is keyed by nsURI and addressed by content, so a schema revision has to move both. A store that
    // kept the first content would report the new hash beside the old bytes — the shape that makes a cache serve a
    // stale schema forever.
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const nsUri = s.freshNsUri();
      const first = bytesOf("version one of the schema");
      const second = bytesOf("version two");
      const firstHash = await call<string>(s.schemas, "publish", nsUri, first);

      const secondHash = await call<string>(s.schemas, "publish", nsUri, second);

      assertTrue(firstHash !== secondHash, `distinct content must not share a hash (both were ${firstHash})`);
      const entry = await call<{ content: Uint8Array; hash: string } | null>(s.schemas, "catalogEntry", nsUri);
      assertTrue(entry !== null, "the entry must still exist after being replaced");
      assertBytes(entry!.content, second, "the re-published content");
      assertEqual(entry!.hash, secondHash, "the hash must follow the content it addresses");
    },
  },
  {
    name: "the catalog is server-wide: two nsURIs coexist and neither shadows the other",
    // The anti-vacuity pair to publishing. A catalog that stored one entry, or keyed everything the same way, passes
    // every check above on its own — and would make a metamodel picker show one schema whatever was published.
    async run(subject) {
      const s = subject as unknown as GatewaySubject;
      const [alpha, beta] = [s.freshNsUri(), s.freshNsUri()];
      await call(s.schemas, "publish", alpha, bytesOf("alpha schema"));
      await call(s.schemas, "publish", beta, bytesOf("beta schema"));

      const listed = await call<string[]>(s.schemas, "catalog");
      assertTrue(listed.includes(alpha) && listed.includes(beta),
        `the catalog must list both ${alpha} and ${beta}; it listed ${listed.join(", ")}`);
      assertBytes((await call<{ content: Uint8Array } | null>(s.schemas, "catalogEntry", alpha))?.content ?? null,
        bytesOf("alpha schema"), "the first entry is still itself");
      assertBytes((await call<{ content: Uint8Array } | null>(s.schemas, "catalogEntry", beta))?.content ?? null,
        bytesOf("beta schema"), "the second entry is still itself");
    },
  },
];
