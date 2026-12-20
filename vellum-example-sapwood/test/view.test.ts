import { beforeEach, describe, expect, it } from "vitest";
import type { EList, EObject } from "@emf-sapwood/core";
import { renderModel } from "../src/view";
import { library } from "./support";

let container: HTMLElement;
let changes: number;
beforeEach(() => {
  document.body.innerHTML = "";
  container = document.createElement("div");
  document.body.append(container);
  changes = 0;
});

const field = (label: string) => container.querySelector<HTMLInputElement>(`input[aria-label="${label}"]`);
const button = (label: string) => container.querySelector<HTMLButtonElement>(`button[aria-label="${label}"]`);

describe("renderModel", () => {
  it("shows every object with its stored text attributes, and no derived or multi-valued ones", async () => {
    const { resource } = await library();
    renderModel(container, resource, () => changes++);
    expect(field("i0 title")?.value).toBe("zero");
    expect(field("i1 title")?.value).toBe("one");
    expect(field("lib name")).not.toBeNull();
    // count is derived and transient, tags is many-valued: neither is offered as a text field.
    expect(container.querySelector('input[aria-label="lib count"]')).toBeNull();
    expect(container.querySelector('input[aria-label="i0 tags"]')).toBeNull();
  });

  it("writes a field's value to the model when the field is left, once", async () => {
    const { resource, cls } = await library();
    renderModel(container, resource, () => changes++);
    const input = field("i0 title")!;
    input.value = "Dune";
    input.dispatchEvent(new Event("input"));
    expect(changes).toBe(0); // typing alone records nothing
    input.dispatchEvent(new Event("change"));
    expect(resource.getEObject("i0")!.eGet(cls("Item").getEStructuralFeature("title")!)).toBe("Dune");
    expect(changes).toBe(1);
  });

  it("adds a child through a containment, and deletes an object from its container", async () => {
    const { resource, cls } = await library();
    renderModel(container, resource, () => changes++);
    const items = () => resource.getEObject("lib")!.eGet(cls("Library").getEStructuralFeature("items")!) as EList<EObject>;
    button("Add items to lib")!.click();
    expect(items().size).toBe(3);
    button("Delete i0")!.click();
    expect(items().size).toBe(2);
    expect(resource.getEObject("i0")).toBeFalsy();
    expect(changes).toBe(2);
    // The roots cannot be deleted from the view: a project's root goes with the project.
    expect(button("Delete lib")).toBeNull();
  });

  it("offers no add for a map-entry containment", async () => {
    const { resource } = await library();
    renderModel(container, resource, () => changes++);
    expect(button("Add notes to i0")).toBeNull();
    expect(button("Add children to i0")).not.toBeNull();
  });
});
