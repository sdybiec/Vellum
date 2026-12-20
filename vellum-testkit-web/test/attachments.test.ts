import { BlobUnavailableError } from "@emf-vellum/client";
import { describe, expect, it } from "vitest";
import { openTestWorkspace } from "../src/workspace.js";
import { project } from "../src/model.js";

/**
 * Attachments through the testkit — the scenarios an app developer needs to reach and cannot stage by hand, because
 * each of them turns on the **content and the reference travelling separately**:
 *
 * - the bytes survive a reload while the reference is still uncommitted (they exist nowhere else);
 * - a commit does not publish a reference the server cannot serve;
 * - a file another client attached is fetched, and a file whose content is gone reports itself rather than throwing
 *   something generic.
 *
 * All three run against the real `AttachmentService` and the real workspace host; only the engine and the network are
 * substituted, as everywhere else in the testkit.
 */

const bytes = (text: string) => new TextEncoder().encode(text);
const text = (b: Uint8Array) => new TextDecoder().decode(b);

async function open() {
  return openTestWorkspace({ initial: project({ folder: { name: "designs" } }) });
}

describe("attachments in a test workspace", () => {
  it("records a File node the project can see, with nothing uploaded", async () => {
    const ws = await open();

    const attached = await ws.files.attach("folder", "sketch.png", bytes("PNG-ish"), "image/png");

    expect((await ws.files.list("folder")).map((a) => a.name)).toEqual(["sketch.png"]);
    expect(ws.server.blobs.uploads).toBe(0);
    expect(await ws.files.isPendingUpload(attached)).toBe(true);
    expect(text(await ws.files.open(attached))).toBe("PNG-ish"); // readable offline, from the cache alone
  });

  it("keeps an uncommitted attachment's bytes across a reload", async () => {
    // The bytes are in the cache and *nowhere else* — not on the server, not derivable from the pending log. If the
    // cache were not part of the durable side, this reference would survive the reload pointing at nothing.
    const ws = await open();
    const attached = await ws.files.attach("folder", "notes.txt", bytes("written offline"));

    const reloaded = await ws.reopen();

    expect((await reloaded.files.list()).map((a) => a.name)).toEqual(["notes.txt"]);
    expect(text(await reloaded.files.open(attached))).toBe("written offline");
  });

  it("uploads the content before the commit that publishes the reference", async () => {
    const ws = await open();
    const attached = await ws.files.attach("folder", "report.pdf", bytes("%PDF-1.7"), "application/pdf");

    const { uploaded } = await ws.files.commitWithAttachments("add the report");

    expect(uploaded).toBe(1);
    // The assertion that matters: by the time the version exists, its bytes are already fetchable. A client that
    // committed first would pass every local check and hand the next checkout an unopenable file.
    expect(ws.server.blobs.has(attached.blobHash)).toBe(true);
    expect(ws.server.commits).toHaveLength(1);
  });

  it("lets one client open what another attached and pushed", async () => {
    const mine = await open();
    const attached = await mine.files.attach("folder", "shared.txt", bytes("from the other client"));
    await mine.files.commitWithAttachments("share it");

    const theirs = await openTestWorkspace({ server: mine.server, projectId: mine.projectId });
    await theirs.facade.update();

    const seen = (await theirs.files.list())[0]!;
    expect(seen.blobHash).toBe(attached.blobHash);
    expect(text(await theirs.files.open(seen))).toBe("from the other client"); // fetched, not cached locally
    expect(await theirs.files.isPendingUpload(seen)).toBe(false);
  });

  it("reports content the server cannot serve as its own error", async () => {
    const ws = await open();
    const attached = await ws.files.attach("folder", "lost.bin", bytes("gone"));
    await ws.files.commitWithAttachments("commit it");
    ws.server.blobs.forget(attached.blobHash); // as the server's GC would, or as a not-yet-pushed client looks

    const fresh = await openTestWorkspace({ server: ws.server, projectId: ws.projectId });
    await fresh.facade.update();

    await expect(fresh.files.open((await fresh.files.list())[0]!)).rejects.toBeInstanceOf(BlobUnavailableError);
  });

  it("deduplicates identical content across two attachments", async () => {
    const ws = await open();
    await ws.files.attach("folder", "a.txt", bytes("same"));
    await ws.files.attach("folder", "b.txt", bytes("same"));

    await ws.files.uploadPending();

    expect(await ws.files.list()).toHaveLength(2); // two references
    expect(ws.server.blobs.count).toBe(1); // one blob
  });
});
