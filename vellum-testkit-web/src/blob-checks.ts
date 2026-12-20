import { sha256Hex } from "@emf-vellum/client";
import { assertEqual, assertTrue, type ContractCheck } from "./contract-checks.js";

/**
 * The behavioural contract for the **blob transport** — the seam attachments travel over: `POST /blobs` and
 * `GET /blobs/{hash}` (spec §14.6), as `BlobTransport` presents them.
 *
 * <p>Two implementations, one list, like `ENDPOINT_CONTRACT`: the testkit's `MemoryBlobStore` and the production
 * `transportBlobs` over `fetch`. This is the browser counterpart of the desktop kit's `BlobTransportContract`, and
 * it deliberately asserts the same five things that one does — a round trip, deduplication, distinct hashes, null
 * for an absent hash, and an empty blob — so the two clients are held to one story about the same server.
 *
 * <p><b>What the browser adds.</b> Three checks with no Java counterpart, each for a reason specific to this side:
 *
 * <ul>
 *   <li><b>The hash is the client's own.</b> `AttachmentService` records a `File` node's `blobHash` from
 *       `sha256Hex` computed locally — that is what makes an attachment referenceable offline — and then uploads.
 *       If the server filed the bytes under any other name the reference would dangle, so the equality of the two
 *       is the invariant the whole offline attachment path rests on. Java asserts the same thing against
 *       `BlobService.sha256`; here it is the browser's Web Crypto digest that has to agree.</li>
 *   <li><b>Binary safety.</b> Attachments are arbitrary bytes, and both a text-mode body and a UTF-8 round trip
 *       corrupt them silently. NUL is the byte that has caught this repository before, so the check sends every
 *       value 0–255 and compares byte for byte.</li>
 *   <li><b>Size.</b> A blob big enough to cross a buffer or chunk boundary, because a transport that works at
 *       eleven bytes and truncates at a quarter megabyte is the shape a streaming bug takes.</li>
 * </ul>
 *
 * <p><b>Why this could not exist until now.</b> The live binding needs a server that serves `/blobs`, and the
 * standalone server wired no blob store at all until `vellum.blob.dir` was added — so the browser's whole
 * attachment feature had no server to be held against. A fake-only binding would have proved nothing about the
 * pairing, which is the entire point of a contract bound twice.
 */

/** The verbs a conformant blob transport must provide. */
export const REQUIRED_BLOB_MEMBERS = ["putBlob", "getBlob"] as const;

/** A hash no content produces — 64 hex zeroes, the same absent-hash probe the Java contract uses. */
const ABSENT = "0".repeat(64);

/** What a blob check needs: the transport under test. */
export interface BlobSubject {
  /** The `BlobTransport` implementation. Typed loosely so a binding need not import the production interface. */
  blobs: Record<string, (...args: never[]) => unknown>;
}

const put = (s: BlobSubject, bytes: Uint8Array): Promise<string> =>
  Promise.resolve((s.blobs.putBlob as unknown as (b: Uint8Array) => Promise<string>)(bytes));

const get = (s: BlobSubject, hash: string): Promise<Uint8Array | null> =>
  Promise.resolve((s.blobs.getBlob as unknown as (h: string) => Promise<Uint8Array | null>)(hash));

const utf8 = (text: string) => new TextEncoder().encode(text);

/** Compares two byte sequences exactly, reporting where they first differ rather than dumping both. */
function assertBytes(actual: Uint8Array | null, expected: Uint8Array, message: string): void {
  assertTrue(actual !== null, `${message}: got null rather than bytes`);
  const bytes = actual as Uint8Array;
  assertEqual(bytes.length, expected.length, `${message}: length`);
  for (let i = 0; i < expected.length; i++) {
    assertTrue(
      bytes[i] === expected[i],
      `${message}: byte ${i} is ${String(bytes[i])}, expected ${String(expected[i])}`,
    );
  }
}

export const BLOB_CONTRACT: ContractCheck[] = [
  {
    name: "implements the blob transport's two verbs",
    async run(subject) {
      const s = subject as unknown as BlobSubject;
      const missing = REQUIRED_BLOB_MEMBERS.filter((m) => typeof s.blobs[m] !== "function");
      assertTrue(missing.length === 0, `this blob transport does not implement ${missing.join(", ")}`);
    },
  },
  {
    name: "putBlob returns the content address and getBlob round-trips the bytes",
    async run(subject) {
      const s = subject as unknown as BlobSubject;
      const bytes = utf8("hello, blob");
      const hash = await put(s, bytes);
      assertTrue(typeof hash === "string" && hash.length > 0, "putBlob must return a hash");
      assertBytes(await get(s, hash), bytes, "the bytes getBlob returned");
    },
  },
  {
    name: "the hash the server files content under is the one the client computed",
    // The invariant the offline attachment path rests on. `AttachmentService` records a File node's blobHash from
    // its own `sha256Hex` — that is what lets a reference be recorded with no network — and then uploads. If the
    // server addressed the same bytes differently the reference would dangle, and it would do so silently, far from
    // its cause. Asserted at the upload for exactly that reason.
    async run(subject) {
      const s = subject as unknown as BlobSubject;
      const bytes = utf8("addressed by content");
      assertEqual(await put(s, bytes), await sha256Hex(bytes),
        "putBlob's hash must equal the client's own lowercase-hex SHA-256 of the same bytes");
    },
  },
  {
    name: "identical content deduplicates to one hash",
    async run(subject) {
      const s = subject as unknown as BlobSubject;
      const first = await put(s, utf8("same bytes"));
      const second = await put(s, utf8("same bytes"));
      assertEqual(second, first, "content addressing: identical bytes must produce identical hashes");
      assertBytes(await get(s, first), utf8("same bytes"), "the deduplicated content");
    },
  },
  {
    name: "different content gets different hashes",
    // The anti-vacuity pair to deduplication: a transport that returned one constant hash would pass that check
    // perfectly, and would file every attachment in a project over the top of the last one.
    async run(subject) {
      const s = subject as unknown as BlobSubject;
      const alpha = await put(s, utf8("alpha"));
      const beta = await put(s, utf8("beta"));
      assertTrue(alpha !== beta, `distinct content must not share a hash (both were ${alpha})`);
      assertBytes(await get(s, alpha), utf8("alpha"), "the first blob is still itself");
      assertBytes(await get(s, beta), utf8("beta"), "the second blob is still itself");
    },
  },
  {
    name: "an absent hash reads as null, not as an error",
    // The seam's contract for "no such blob" is null. The HTTP binding gets there by mapping the server's 404; a
    // binding that let the transport error through would fail here, and `AttachmentService` would report a crash
    // where it should report BlobUnavailableError — the one state an app must handle and cannot produce locally.
    async run(subject) {
      const s = subject as unknown as BlobSubject;
      assertEqual(await get(s, ABSENT), null, "getBlob for content nobody uploaded");
    },
  },
  {
    name: "empty content is a valid blob",
    async run(subject) {
      const s = subject as unknown as BlobSubject;
      const empty = new Uint8Array(0);
      const hash = await put(s, empty);
      assertEqual(hash, await sha256Hex(empty), "the empty blob's content address");
      assertEqual(hash, "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
        "and that address is the well-known SHA-256 of no bytes — an independent check that both sides compute "
          + "the same digest rather than merely agreeing with each other");
      assertBytes(await get(s, hash), empty, "the empty blob reads back as zero bytes");
    },
  },
  {
    name: "every byte value survives the round trip",
    // Attachments are arbitrary bytes. A text-mode body, a UTF-8 decode, or a NUL-terminating read each corrupt
    // them silently and none of it shows on ASCII test content — and a raw NUL has caught this repository before.
    async run(subject) {
      const s = subject as unknown as BlobSubject;
      const all = new Uint8Array(256);
      for (let i = 0; i < 256; i++) all[i] = i;
      assertBytes(await get(s, await put(s, all)), all, "all 256 byte values");
    },
  },
  {
    name: "a blob larger than one buffer survives the round trip",
    // Small enough to stay fast, large enough to cross the chunk boundaries a streaming upload or download works
    // in. A transport correct at eleven bytes and truncating at a quarter megabyte is what a buffering bug is.
    async run(subject) {
      const s = subject as unknown as BlobSubject;
      const big = new Uint8Array(256 * 1024);
      for (let i = 0; i < big.length; i++) big[i] = (i * 31) & 0xff; // varied, so a repeated-block bug shows
      assertBytes(await get(s, await put(s, big)), big, "a 256 KiB blob");
    },
  },
];
