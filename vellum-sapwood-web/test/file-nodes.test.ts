import { beforeAll, describe, expect, it } from "vitest";
import type { EPackage } from "@emf-sapwood/core";
import { attachmentsIn, createFileOps } from "@emf-vellum/client";
import { SapwoodBinding, differsFrom, isFileNode } from "../src/index.js";
import { emptyResource, find, librarian, metamodel, seedProject, server } from "./support.js";

/**
 * A project's File nodes (attachment blobs, `file:` ids) sit beside the domain model and are no class of its metamodel:
 * the binding must open, update and compare over them without writing them into the Sapwood resource, as the desktop's
 * EmfProjectWithFiles does.
 */

let pkg: EPackage;
beforeAll(async () => {
  pkg = await metamodel();
});

const HASH = "a".repeat(64);
type Project = Parameters<typeof differsFrom>[1];

describe("File nodes beside the model", () => {
  it("are left out of the model when it opens, updates and reopens", async () => {
    // The real server's default records what its metamodel does not know rather than refusing it, as it must for a
    // File node beside the model.
    const backend = server(seedProject(pkg), "record");
    const ana = await librarian(pkg, backend);
    const bob = await librarian(pkg, backend);

    // Ana names a blob beside the model and commits it with an edit of her own.
    await ana.ws.facade.edit(createFileOps("file:cover", null, HASH, HASH, 12, "image/png") as never);
    const i0 = find(ana.binding, "i0");
    i0.eSet(i0.eClass().getEStructuralFeature("title")!, "Dune");
    expect((await ana.binding.sync("a cover")).commit).toBe("COMMITTED");

    // Bob's update carries the File node; his model gets the title and no File.
    expect((await bob.binding.sync("nothing")).update).toBe("MERGED");
    const head = backend.state("library") as Project;
    expect(head.elements.some((e) => isFileNode(e.id))).toBe(true);
    expect(differsFrom(bob.binding.resource, head)).toBeNull();
    expect(bob.binding.resource.getEObject("file:cover")).toBeNull();
    // The engine carries the size as a long's decimal string; the client reads it back as the number it wrote.
    expect(attachmentsIn(await bob.ws.facade.project()).map((a) => [a.id, a.size])).toEqual([["file:cover", 12]]);

    // A fresh open writes back the whole project, File node included, into an empty resource.
    const carol = await SapwoodBinding.open(emptyResource(pkg), pkg, bob.ws.facade);
    expect(differsFrom(carol.resource, head)).toBeNull();
    expect(carol.resource.getEObject("file:cover")).toBeNull();
    expect(await carol.record()).toEqual([]);
  });
});
