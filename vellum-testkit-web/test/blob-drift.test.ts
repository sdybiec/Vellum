import { describe, expect, it } from "vitest";
import { sha256Hex } from "@emf-vellum/client";
import { BLOB_CONTRACT, type ContractCheck } from "../src/contract.js";
import { MemoryBlobStore } from "../src/blobs.js";

/**
 * **The self-test for the blob contract.** Same discipline as its two siblings: a store correct about everything
 * except one thing, and an assertion naming which check fails and what it says.
 *
 * The faults here are the ones a content-addressed store actually fails in — and every one of them returns a
 * plausible hash and a successful-looking upload, which is why the checks read bytes back rather than trusting a
 * receipt. An attachment that uploads "successfully" and cannot be opened later is invisible from the committing
 * client: the project looks right and the file opens from the local cache, and only someone else's checkout finds
 * the reference dangling.
 */

/** Runs one named blob check against a transport, and returns the error it threw (or null). */
async function runCheck(name: string, blobs: MemoryBlobStore): Promise<Error | null> {
  const check = BLOB_CONTRACT.find((c) => c.name === name);
  if (!check) throw new Error(`no blob contract check named "${name}"`);
  try {
    await check.run({ blobs: blobs as unknown as Record<string, (...a: never[]) => unknown> } as never);
    return null;
  } catch (err) {
    return err as Error;
  }
}

describe("the blob contract fails a store that deserves to fail it", () => {
  it("catches a store that files bytes under a hash the client did not compute", async () => {
    // The failure the offline attachment path cannot survive. `AttachmentService` records a File node's blobHash
    // from its own digest before uploading, so a server addressing the same bytes differently leaves a reference
    // pointing at nothing — and the upload reports success. Here the store salts its digest, which is what any
    // divergence in algorithm, encoding or case would look like from outside.
    class SaltedAddressing extends MemoryBlobStore {
      override async putBlob(bytes: Uint8Array): Promise<string> {
        const salted = new Uint8Array(bytes.length + 1);
        salted.set(bytes);
        salted[bytes.length] = 1;
        const hash = await sha256Hex(salted);
        await super.putBlob(bytes); // the content is stored; only the address it is announced under is wrong
        return hash;
      }
    }

    const failure = await runCheck("the hash the server files content under is the one the client computed",
      new SaltedAddressing());

    expect(failure, "a store that invents its own addresses must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/must equal the client's own lowercase-hex SHA-256/);
  });

  it("catches a store that returns one hash for everything", async () => {
    // Deduplication taken too far: every upload answers with the same address, so the first attachment in a project
    // is the only one anybody can ever open. It passes the deduplication check perfectly — identical bytes do get
    // identical hashes — which is why that check has an anti-vacuity pair.
    class OneHashForEverything extends MemoryBlobStore {
      private first: string | null = null;
      override async putBlob(bytes: Uint8Array): Promise<string> {
        const real = await super.putBlob(bytes);
        this.first ??= real;
        return this.first;
      }
    }

    const failure = await runCheck("different content gets different hashes", new OneHashForEverything());

    expect(failure, "a constant hash must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/distinct content must not share a hash/);
  });

  it("catches an absent blob reported as an error rather than as null", async () => {
    // The seam's contract for "no such blob" is null; the HTTP binding reaches it by mapping the server's 404. A
    // binding that let the transport error through would make `AttachmentService` crash where it should raise
    // BlobUnavailableError — the one state an app must handle and cannot reproduce locally.
    class ThrowsForAbsent extends MemoryBlobStore {
      override async getBlob(hash: string): Promise<Uint8Array | null> {
        const found = await super.getBlob(hash);
        if (found === null) throw new Error(`HTTP 404 for ${hash}`);
        return found;
      }
    }

    const failure = await runCheck("an absent hash reads as null, not as an error", new ThrowsForAbsent());

    expect(failure, "throwing for an absent blob must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/HTTP 404/);
  });

  it("catches a store that corrupts high bytes on the way through", async () => {
    // What a text-mode body or a UTF-8 round trip does: ASCII survives, everything above 0x7f does not. No check
    // written with string fixtures would notice, which is why one sends all 256 values.
    class SevenBitClean extends MemoryBlobStore {
      override async getBlob(hash: string): Promise<Uint8Array | null> {
        const found = await super.getBlob(hash);
        return found === null ? null : found.map((b) => (b > 0x7f ? 0x3f : b));
      }
    }

    const failure = await runCheck("every byte value survives the round trip", new SevenBitClean());

    expect(failure, "byte corruption must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/all 256 byte values: byte 128 is 63, expected 128/);
  });

  it("catches a store that truncates a large blob", async () => {
    // Correct at eleven bytes, wrong at a quarter megabyte — the shape a buffering or chunking bug takes, and one
    // no small fixture reaches.
    class TruncatesLarge extends MemoryBlobStore {
      override async getBlob(hash: string): Promise<Uint8Array | null> {
        const found = await super.getBlob(hash);
        return found === null ? null : found.slice(0, Math.min(found.length, 64 * 1024));
      }
    }

    const failure = await runCheck("a blob larger than one buffer survives the round trip", new TruncatesLarge());

    expect(failure, "a truncated blob must not pass").not.toBeNull();
    expect(failure!.message).toMatch(/a 256 KiB blob: length/);
  });

  it("the unmodified store passes every check it was just shown to be able to fail", async () => {
    expect(BLOB_CONTRACT.length, "the blob contract has been shortened").toBeGreaterThanOrEqual(8);
    for (const check of BLOB_CONTRACT satisfies ContractCheck[]) {
      expect(await runCheck(check.name, new MemoryBlobStore()), `a correct store should pass "${check.name}"`)
        .toBeNull();
    }
  });
});
