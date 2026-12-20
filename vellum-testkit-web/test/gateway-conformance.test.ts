import { RepositoryGateway, AclGateway, HistoryGateway, MetamodelGateway, VellumTransport } from "@emf-vellum/client";
import { gatewayContract } from "../src/contract.js";
import { MemoryVellumServer } from "../src/memory-server.js";
import { vellumServerFetch } from "../src/http.js";
import { CONTRACT_PROJECT } from "./support.js";

/**
 * The **in-memory double** bound to the gateway contract — the production `RepositoryGateway` / `AclGateway` /
 * `HistoryGateway` running over `vellumServerFetch` instead of a network.
 *
 * The live counterpart runs in the e2e tier against a real server (`npm run test:gateway-contract`). Both drive the
 * same `GATEWAY_CONTRACT`, and since the client is identical in both, what the pair actually pins is this double
 * against the server it claims to stand in for. Before it existed the double answered `branches` with a hardcoded
 * `["trunk"]`, ignored the branch a head lookup named, reported every project's content-type and metamodel as null,
 * and had no ACL, tag or delete route at all — so an app's tests could be green against a server that never was.
 */
let n = 0;

gatewayContract("vellumServerFetch", async () => {
  // `testkit` is the identity `MemoryVellumServer` shares under, and so the ADMIN a fresh share creates.
  const server = new MemoryVellumServer();
  const transport = new VellumTransport({ baseUrl: "http://testkit", fetch: vellumServerFetch(server).fetch });
  return {
    projects: new RepositoryGateway(transport) as unknown as Record<string, (...a: never[]) => unknown>,
    acl: new AclGateway(transport) as unknown as Record<string, (...a: never[]) => unknown>,
    versions: new HistoryGateway(transport) as unknown as Record<string, (...a: never[]) => unknown>,
    schemas: new MetamodelGateway(transport) as unknown as Record<string, (...a: never[]) => unknown>,
    self: "testkit",
    otherUser: "someone-else",
    // Unique per call, because the catalog is server-wide: unlike a project, it is shared between checks, and two
    // checks reusing one nsURI would see each other's content.
    freshNsUri: () => `http://example.org/schema-${n++}`,
    async share(options) {
      const projectId = `gateway-contract-${n++}`;
      const { version } = await server.share(projectId, CONTRACT_PROJECT(), log("init"), options ?? {});
      return { projectId, version };
    },
    async branch(projectId, name, from) {
      await server.createBranch(projectId, name, from);
    },
    async commit(projectId, base, message) {
      const receipt = await server.commit(
        projectId,
        "trunk",
        base,
        { operations: [edit(message)], logMessage: log(message) },
        log(message),
      );
      return receipt.version;
    },
  };
});

const log = (message: string) => ({ author: "testkit", timestamp: null, message });
const edit = (to: string) => ({
  op: "attribute",
  element: "book",
  feature: "title",
  oldValue: { k: "s", v: "orig" },
  newValue: { k: "s", v: to },
});
