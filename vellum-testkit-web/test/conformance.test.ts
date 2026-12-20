import { endpointContract, workspaceContract } from "../src/contract.js";
import { MemoryVellumServer } from "../src/memory-server.js";
import { openTestWorkspace } from "../src/index.js";
import { asSubject, CONTRACT_PROJECT } from "./support.js";

/**
 * The testkit's own workspace, run against the contract it publishes. This is the check that keeps the two honest:
 * the contract is what `@emf-vellum/testkit` tells app authors the workspace does, and this is the only thing standing
 * between that promise and the code.
 */
workspaceContract("openTestWorkspace", async () => asSubject(await openTestWorkspace({ initial: CONTRACT_PROJECT() })));

/**
 * The sync seam beneath the facade, bound to the in-memory server.
 *
 * The live counterpart runs in the e2e tier against `RepositoryEndpoint` over a real server
 * (`npm run test:endpoint-contract`), driving the same `ENDPOINT_CONTRACT` list. Two bindings, one list — a check
 * only one of them runs cannot detect the two disagreeing, which is precisely how the browser came to ship branch
 * verbs that worked against every fake and against no real server.
 *
 * A fresh server per check, and a second client of it under another identity — the contract's contention checks need
 * someone else to hold the lock, and one handle cannot be someone else. `admit` is unused here: the fake has no
 * access control to grant, where the live binding must give its second user WRITE on every project it shares.
 */
let contractProject = 0;
const loosely = (o: object) => o as unknown as Record<string, (...args: never[]) => unknown>;
endpointContract("MemoryVellumServer", async () => {
  const server = new MemoryVellumServer();
  return {
    endpoint: loosely(server),
    contender: loosely(server.asClient("someone-else")),
    freshProjectId: () => `endpoint-contract-${contractProject++}`,
  };
});
