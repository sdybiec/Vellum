import { describe, expect, it } from "vitest";
import { create, EClass, EDataType, type EFactory, EPackage, MemoryURIHandler, ResourceSet, URI, type EObject } from "@emf-sapwood/core";
import { ecoreFormat } from "@emf-sapwood/xmi";
import { MemoryVellumServer, openTestWorkspace } from "@emf-vellum/testkit";
import { SapwoodBinding, projectOf } from "../src/index.js";
import { engine } from "./support.js";

/**
 * A data type the app's metamodel declares travels as its factory string, the text XMI stores, as the desktop's
 * `EmfEnums.toStorable` sends it, and comes back through the factory. Before, `wireValue` refused any such value.
 */

const ECORE = `<?xml version="1.0" encoding="UTF-8"?>
<ecore:EPackage xmi:version="2.0" xmlns:xmi="http://www.omg.org/XMI" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
    xmlns:ecore="http://www.eclipse.org/emf/2002/Ecore" name="coded" nsURI="http://example.org/coded" nsPrefix="coded">
  <eClassifiers xsi:type="ecore:EClass" name="Shelf">
    <eStructuralFeatures xsi:type="ecore:EAttribute" name="code" eType="#//Code"/>
    <eStructuralFeatures xsi:type="ecore:EAttribute" name="codes" upperBound="-1" eType="#//Code"/>
  </eClassifiers>
  <eClassifiers xsi:type="ecore:EDataType" name="Code" instanceClassName="org.example.Code"/>
</ecore:EPackage>`;

/** A code's value is an object, so only the factory can turn it into text and back. */
interface Code { prefix: string; number: number }

async function metamodel(): Promise<EPackage> {
  const store = new MemoryURIHandler();
  await store.write(URI.createURI("mem:/coded.ecore"), new TextEncoder().encode(ECORE));
  const set = new ResourceSet();
  set.uriConverter.handlers.push(store);
  set.resourceFormats.register("ecore", ecoreFormat);
  const resource = set.createResource("mem:/coded.ecore");
  await resource.load();
  await set.resolveAll();
  const pkg = resource.contents.get(0) as unknown as EPackage;
  const code = pkg.getEClassifier("Code") as EDataType;
  (pkg.eGet("eFactoryInstance") as EFactory).setConversion(code, {
    createFromString: (literal: string): Code => {
      const [prefix, number] = literal.split("-");
      return { prefix, number: Number(number) };
    },
    convertToString: (value: unknown) => `${(value as Code).prefix}-${(value as Code).number}`,
  });
  return pkg;
}

function resourceOf(pkg: EPackage) {
  const set = new ResourceSet();
  set.packageRegistry.register(pkg);
  return set.createResource("mem:/shelf.xmi", { useUUIDs: true });
}

const feature = (o: EObject, name: string) => o.eClass().getEStructuralFeature(name)!;

describe("custom data types", () => {
  it("travel as their factory string and come back through the factory", async () => {
    const pkg = await metamodel();
    const resource = resourceOf(pkg);
    const shelf = create(pkg.getEClassifier("Shelf") as EClass);
    resource.contents.add(shelf);
    resource.setID(shelf, "shelf");
    shelf.eSet(feature(shelf, "code"), { prefix: "A", number: 12 } satisfies Code);
    (shelf.eGet(feature(shelf, "codes")) as { add(v: unknown): void }).add({ prefix: "B", number: 3 } satisfies Code);
    const project = projectOf(resource) as { elements: { attributes: Record<string, unknown>; multiAttributes: Record<string, unknown[]> }[] };
    expect(project.elements[0].attributes.code).toEqual({ k: "s", v: "A-12" });
    expect(project.elements[0].multiAttributes.codes).toEqual([{ k: "s", v: "B-3" }]);

    const backend = new MemoryVellumServer({ engine: engine(), conformance: "record" });
    const ws = await openTestWorkspace({ projectId: "shelf", server: backend, engine: engine(), initial: project as never });
    const binding = await SapwoodBinding.open(resourceOf(pkg), pkg, ws.facade);
    const opened = binding.resource.getEObject("shelf")!;
    expect(opened.eGet(feature(opened, "code"))).toEqual({ prefix: "A", number: 12 });
    expect((opened.eGet(feature(opened, "codes")) as { toArray(): unknown[] }).toArray()).toEqual([{ prefix: "B", number: 3 }]);

    opened.eSet(feature(opened, "code"), { prefix: "C", number: 7 } satisfies Code);
    expect(await binding.sync("recoded")).toEqual({ update: "UP_TO_DATE", commit: "COMMITTED" });
    expect(JSON.stringify(backend.state("shelf"))).toContain('"C-7"');
  });
});
