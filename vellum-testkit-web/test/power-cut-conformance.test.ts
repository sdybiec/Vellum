import { describe, expect, it } from "vitest";
import { MemoryPendingLogStore, MemoryWorkspaceStore } from "@emf-vellum/client";
import { powerCutContract } from "../src/contract.js";
import { POWER_CUT_CONTRACT, PowerCutDisk, callBoundaryMachine } from "../src/index.js";

/**
 * The power-cut contract against the stores this project ships: the OPFS pending log over a disk that tears writes,
 * and the in-memory pair with the power cut between their calls. These are the runs a custom store's author copies.
 */
powerCutContract("OpfsPendingLogStore on a disk that tears writes", async () => new PowerCutDisk());

powerCutContract("the in-memory stores, cut between calls", async () => {
  const store = new MemoryWorkspaceStore();
  const pendingLog = new MemoryPendingLogStore();
  return callBoundaryMachine({ open: async () => ({ store, pendingLog }) });
});

describe("the power-cut contract's own shape", () => {
  it("covers each way the durable parts move together", () => {
    expect(POWER_CUT_CONTRACT.map((check) => check.name)).toEqual([
      "an edit is recorded or it is not",
      "a merging update is not started or it is finished",
      "a revert is not started or it is finished",
      "a commit is not started or it is finished",
      "a second update, beside the first one's journal entry, is not started or it is finished",
      "a reopen that is cut short reopens as the same workspace",
    ]);
  });
});
