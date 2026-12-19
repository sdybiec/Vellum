import { describe, expect, it } from "vitest";
import { EClass } from "@emf-sapwood/core";
import { emptyResource, loadMetamodel } from "../src/metamodel";
import { ECORE } from "./support";

describe("loadMetamodel", () => {
  it("reads a project's .ecore bytes into a Sapwood package with its classes resolved", async () => {
    const pkg = await loadMetamodel(ECORE);
    expect(pkg.nsURI).toBe("http://example.org/plain-clients");
    const item = pkg.getEClassifier("Item");
    expect(item).toBeInstanceOf(EClass);
    // The type proxies an .ecore holds to Ecore's own types resolve: a title is a string, not an unresolved proxy.
    const title = (item as EClass).getEStructuralFeature("title");
    expect((title as { eAttributeType?: { instanceClassName?: string } }).eAttributeType?.instanceClassName).toBe("java.lang.String");
  });

  it("refuses bytes that hold no package", async () => {
    await expect(loadMetamodel(new TextEncoder().encode("<?xml version=\"1.0\"?><nothing/>"))).rejects.toThrow();
  });

  it("makes an empty resource with UUIDs, as a binding needs to fill one", async () => {
    const resource = emptyResource(await loadMetamodel(ECORE));
    expect(resource.contents.size).toBe(0);
  });
});
