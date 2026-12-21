import { describe, expect, it } from "vitest";
import { create, Decimal, EClass, EPackage, MemoryURIHandler, ResourceSet, URI, type EObject } from "@emf-sapwood/core";
import { ecoreFormat } from "@emf-sapwood/xmi";
import { MemoryVellumServer, openTestWorkspace } from "@emf-vellum/testkit";
import { SapwoodBinding, projectOf } from "../src/index.js";
import { engine } from "./support.js";

/**
 * Ecore's scalar types travel as the desktop sends them (`EmfEnums.isNativeScalar`, then `WireCodec.encodeValue`): a
 * long and a big integer as decimal strings, a double and a float as the decimal string of the double's IEEE bits, a
 * short, a byte and a char as themselves, a big decimal as its canonical text. Ecore's `EDate` is not a scalar there,
 * so it travels as its factory string, as a data type of the app's own does. Before, `wireValue` refused all of them,
 * so a model with a timestamp (`ELong`) could not be recorded at all.
 */

const ECORE = `<?xml version="1.0" encoding="UTF-8"?>
<ecore:EPackage xmi:version="2.0" xmlns:xmi="http://www.omg.org/XMI" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
    xmlns:ecore="http://www.eclipse.org/emf/2002/Ecore" name="timed" nsURI="http://example.org/timed" nsPrefix="timed">
  <eClassifiers xsi:type="ecore:EClass" name="Crossing">
    <eStructuralFeatures xsi:type="ecore:EAttribute" name="time" eType="ecore:EDataType http://www.eclipse.org/emf/2002/Ecore#//ELong"/>
    <eStructuralFeatures xsi:type="ecore:EAttribute" name="boxedTime" eType="ecore:EDataType http://www.eclipse.org/emf/2002/Ecore#//ELongObject"/>
    <eStructuralFeatures xsi:type="ecore:EAttribute" name="laps" upperBound="-1" eType="ecore:EDataType http://www.eclipse.org/emf/2002/Ecore#//ELong"/>
    <eStructuralFeatures xsi:type="ecore:EAttribute" name="distance" eType="ecore:EDataType http://www.eclipse.org/emf/2002/Ecore#//EDouble"/>
    <eStructuralFeatures xsi:type="ecore:EAttribute" name="ratio" eType="ecore:EDataType http://www.eclipse.org/emf/2002/Ecore#//EFloat"/>
    <eStructuralFeatures xsi:type="ecore:EAttribute" name="lane" eType="ecore:EDataType http://www.eclipse.org/emf/2002/Ecore#//EShort"/>
    <eStructuralFeatures xsi:type="ecore:EAttribute" name="seat" eType="ecore:EDataType http://www.eclipse.org/emf/2002/Ecore#//EByte"/>
    <eStructuralFeatures xsi:type="ecore:EAttribute" name="flag" eType="ecore:EDataType http://www.eclipse.org/emf/2002/Ecore#//EChar"/>
    <eStructuralFeatures xsi:type="ecore:EAttribute" name="count" eType="ecore:EDataType http://www.eclipse.org/emf/2002/Ecore#//EBigInteger"/>
    <eStructuralFeatures xsi:type="ecore:EAttribute" name="fee" eType="ecore:EDataType http://www.eclipse.org/emf/2002/Ecore#//EBigDecimal"/>
    <eStructuralFeatures xsi:type="ecore:EAttribute" name="created" eType="ecore:EDataType http://www.eclipse.org/emf/2002/Ecore#//EDate"/>
  </eClassifiers>
</ecore:EPackage>`;

async function metamodel(): Promise<EPackage> {
  const store = new MemoryURIHandler();
  await store.write(URI.createURI("mem:/timed.ecore"), new TextEncoder().encode(ECORE));
  const set = new ResourceSet();
  set.uriConverter.handlers.push(store);
  set.resourceFormats.register("ecore", ecoreFormat);
  const resource = set.createResource("mem:/timed.ecore");
  await resource.load();
  await set.resolveAll();
  return resource.contents.get(0) as unknown as EPackage;
}

function resourceOf(pkg: EPackage) {
  const set = new ResourceSet();
  set.packageRegistry.register(pkg);
  return set.createResource("mem:/crossing.xmi", { useUUIDs: true });
}

const feature = (o: EObject, name: string) => o.eClass().getEStructuralFeature(name)!;

/** Past 2^53, where a JSON number would round: only a decimal string carries it exactly. */
const BIG_TIME = 9_007_199_254_740_993n;
const CREATED = new Date(Date.UTC(2026, 11, 21, 9, 15, 30, 250));

describe("Ecore's scalar types and EDate", () => {
  it("travel in the desktop's wire kinds and come back as Sapwood's values", async () => {
    const pkg = await metamodel();
    const resource = resourceOf(pkg);
    const crossing = create(pkg.getEClassifier("Crossing") as EClass);
    resource.contents.add(crossing);
    resource.setID(crossing, "crossing");
    crossing.eSet(feature(crossing, "time"), BIG_TIME);
    crossing.eSet(feature(crossing, "boxedTime"), -5n);
    (crossing.eGet(feature(crossing, "laps")) as { add(v: unknown): void }).add(61_250n);
    crossing.eSet(feature(crossing, "distance"), 1.5);
    crossing.eSet(feature(crossing, "ratio"), 0.1);
    crossing.eSet(feature(crossing, "lane"), 6);
    crossing.eSet(feature(crossing, "seat"), -3);
    crossing.eSet(feature(crossing, "flag"), "X");
    crossing.eSet(feature(crossing, "count"), 123_456_789_012_345_678_901n);
    crossing.eSet(feature(crossing, "fee"), Decimal.parse("90.50"));
    crossing.eSet(feature(crossing, "created"), CREATED);

    const project = projectOf(resource) as { elements: { attributes: Record<string, { k: string; v: unknown }>; multiAttributes: Record<string, unknown[]> }[] };
    const wire = project.elements[0].attributes;
    // Each expected value is what Java's WireCodec.encodeValue writes for the same value.
    expect(wire.time).toEqual({ k: "l", v: "9007199254740993" });
    expect(wire.boxedTime).toEqual({ k: "l", v: "-5" });
    expect(project.elements[0].multiAttributes.laps).toEqual([{ k: "l", v: "61250" }]);
    expect(wire.distance).toEqual({ k: "d", v: "4609434218613702656" }); // Double.doubleToLongBits(1.5)
    expect(wire.ratio).toEqual({ k: "f", v: "4591870180174331904" }); // Double.doubleToLongBits((double) 0.1f)
    expect(wire.lane).toEqual({ k: "sh", v: 6 });
    expect(wire.seat).toEqual({ k: "by", v: -3 });
    expect(wire.flag).toEqual({ k: "c", v: "X" });
    expect(wire.count).toEqual({ k: "bi", v: "123456789012345678901" });
    expect(wire.fee).toEqual({ k: "bd", v: "90.50" });
    expect(wire.created.k).toBe("s"); // EDate's factory string, as EmfEnums.toStorable sends it
    expect(wire.created.v).toMatch(/^2026-12-21T09:15:30\.250[+-]\d{4}$/);

    const backend = new MemoryVellumServer({ engine: engine(), conformance: "record" });
    const ws = await openTestWorkspace({ projectId: "timed", server: backend, engine: engine(), initial: project as never });
    const binding = await SapwoodBinding.open(resourceOf(pkg), pkg, ws.facade);
    const opened = binding.resource.getEObject("crossing")!;
    const read = (name: string) => opened.eGet(feature(opened, name));
    expect(read("time")).toBe(BIG_TIME);
    expect(read("boxedTime")).toBe(-5n);
    expect((read("laps") as { toArray(): unknown[] }).toArray()).toEqual([61_250n]);
    expect(read("distance")).toBe(1.5);
    expect(read("ratio")).toBe(Math.fround(0.1));
    expect(read("lane")).toBe(6);
    expect(read("seat")).toBe(-3);
    expect(read("flag")).toBe("X");
    expect(read("count")).toBe(123_456_789_012_345_678_901n);
    expect(String(read("fee"))).toBe("90.50");
    expect((read("created") as Date).getTime()).toBe(CREATED.getTime());

    // An edit to each records, syncs, and reaches the server in the same kinds.
    opened.eSet(feature(opened, "time"), BIG_TIME + 2n);
    opened.eSet(feature(opened, "distance"), -0.25);
    opened.eSet(feature(opened, "created"), new Date(CREATED.getTime() + 1_000));
    expect(await binding.sync("retimed")).toEqual({ update: "UP_TO_DATE", commit: "COMMITTED" });
    const stored = JSON.stringify(backend.state("timed"));
    expect(stored).toContain('"9007199254740995"');
    expect(stored).toContain(`"${(() => { const d = new DataView(new ArrayBuffer(8)); d.setFloat64(0, -0.25); return d.getBigInt64(0).toString(); })()}"`);
    expect(stored).toMatch(/2026-12-21T09:15:31\.250/);
  });

  it("leave a value that is already there unchanged on write-back", async () => {
    const pkg = await metamodel();
    const resource = resourceOf(pkg);
    const crossing = create(pkg.getEClassifier("Crossing") as EClass);
    resource.contents.add(crossing);
    resource.setID(crossing, "crossing");
    crossing.eSet(feature(crossing, "fee"), Decimal.parse("1.10"));
    crossing.eSet(feature(crossing, "created"), CREATED);
    const backend = new MemoryVellumServer({ engine: engine(), conformance: "record" });
    const ws = await openTestWorkspace({ projectId: "timed", server: backend, engine: engine(), initial: projectOf(resource) as never });
    const binding = await SapwoodBinding.open(resourceOf(pkg), pkg, ws.facade);
    // Reloading the same project changes nothing: a date or a decimal read back as a new object is the same value.
    expect((await binding.reload()).changedFeatures).toBe(0);
    expect(await binding.sync("nothing")).toEqual({ update: "UP_TO_DATE", commit: null });
  });
});
