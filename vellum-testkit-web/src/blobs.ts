import { sha256Hex, type BlobTransport } from "@emf-vellum/client";

/**
 * The server's blob store, in memory — content-addressed and deduplicating, like the real one behind
 * `POST /blobs` and `GET /blobs/{hash}` (spec §14.6).
 *
 * It exists so an attachment test can assert on the thing that actually goes wrong with attachments: **a reference
 * published without its content**. That failure is invisible from the committing client — the project looks right,
 * the file opens from the local cache — and only shows up when someone else checks out and cannot open the file. The
 * two properties here make it visible in a test: {@link uploads} counts what really went up, and a `getBlob` for
 * content nobody uploaded answers null rather than helpfully producing bytes.
 */
export class MemoryBlobStore implements BlobTransport {
  private readonly content = new Map<string, Uint8Array>();
  /** How many uploads were attempted — including the ones deduplication made redundant. */
  uploads = 0;

  async putBlob(bytes: Uint8Array): Promise<string> {
    this.uploads += 1;
    const hash = await sha256Hex(bytes);
    this.content.set(hash, new Uint8Array(bytes)); // a copy: the caller's buffer is not the store's
    return hash;
  }

  async getBlob(hash: string): Promise<Uint8Array | null> {
    const found = this.content.get(hash);
    return found ? new Uint8Array(found) : null;
  }

  /** Whether the server holds this content — the assertion for "did the upload happen before the commit?". */
  has(hash: string): boolean {
    return this.content.has(hash);
  }

  /** Every hash the server holds, in upload order. */
  hashes(): string[] {
    return [...this.content.keys()];
  }

  /** How many distinct blobs are stored — smaller than {@link uploads} when identical content was sent twice. */
  get count(): number {
    return this.content.size;
  }

  /**
   * Seeds content as some other client's upload would, and returns its hash — the setup for "another client attached
   * a file and pushed", which is the only way a test reaches the fetch-and-cache path in `AttachmentService.open`.
   */
  async seed(bytes: Uint8Array): Promise<string> {
    const hash = await sha256Hex(bytes);
    this.content.set(hash, new Uint8Array(bytes));
    return hash;
  }

  /**
   * Drops content the way the server's garbage collector eventually would. Use it to model the one state an app must
   * handle and cannot produce locally: a `File` node whose bytes are gone, which `open` reports as
   * `BlobUnavailableError`.
   */
  forget(hash: string): void {
    this.content.delete(hash);
  }
}
