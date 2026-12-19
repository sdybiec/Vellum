import { EAttribute, EReference, create, type EList, type EObject, type EStructuralFeature, type Resource } from "@emf-sapwood/core";

/**
 * A reflective view of a Sapwood resource: every object, its editable text attributes, a button per containment to add
 * a child, and a delete for everything but the roots. It knows nothing about any one metamodel; it reads the classes
 * the project's `.ecore` declares, as EMF's reflective editor does on the desktop.
 *
 * Every edit goes straight to the Sapwood model (`eSet`, a list `add`, `EcoreUtil.remove`'s equivalent). Nothing here
 * talks to Vellum: the binding records the model's notifications, which is the whole of ADR 0022's idea. `changed` is
 * called after each edit so the app can say there is something to sync.
 */
export function renderModel(container: HTMLElement, resource: Resource, changed: () => void): void {
  container.replaceChildren();
  const list = document.createElement("ul");
  list.className = "model";
  for (const root of resource.contents) list.append(objectItem(resource, root, true, () => {
    changed();
    renderModel(container, resource, changed);
  }));
  container.append(list);
}

function objectItem(resource: Resource, object: EObject, root: boolean, changed: () => void): HTMLLIElement {
  const id = resource.getID(object) ?? "(no id)";
  const item = document.createElement("li");
  item.className = "object";
  item.dataset.id = id;

  const heading = document.createElement("div");
  heading.className = "heading";
  heading.textContent = `${object.eClass().name} · ${id}`;
  if (!root) {
    const remove = button(`Delete ${id}`, "✕", () => {
      removeFromContainer(object);
      changed();
    });
    heading.append(remove);
  }
  item.append(heading);

  for (const feature of object.eClass().eAllStructuralFeatures) {
    if (editableText(feature)) item.append(textField(object, id, feature as EAttribute, changed));
  }

  for (const containment of object.eClass().eAllContainments) {
    const type = containment.eReferenceType;
    if (!type || type.abstract || type.instanceClassName === "java.util.Map$Entry" || !containment.changeable) continue;
    const children = containment.many
      ? [...(object.eGet(containment) as EList<EObject>)]
      : [object.eGet(containment) as EObject | null].filter((c): c is EObject => c !== null);
    const group = document.createElement("div");
    group.className = "containment";
    const label = document.createElement("span");
    label.className = "feature";
    label.textContent = containment.name;
    group.append(label);
    if (containment.many || children.length === 0) {
      group.append(button(`Add ${containment.name} to ${id}`, `+ ${type.name}`, () => {
        const child = create(type);
        if (containment.many) (object.eGet(containment) as EList<EObject>).add(child);
        else object.eSet(containment, child);
        changed();
      }));
    }
    if (children.length > 0) {
      const sub = document.createElement("ul");
      for (const child of children) sub.append(objectItem(resource, child, false, changed));
      group.append(sub);
    }
    item.append(group);
  }
  return item;
}

/** A single-valued text attribute the metamodel lets anyone change and that the model stores. */
function editableText(feature: EStructuralFeature): boolean {
  return feature instanceof EAttribute && !feature.many && feature.changeable && !feature.derived && !feature.transient
    && feature.eAttributeType?.instanceClassName === "java.lang.String";
}

function textField(object: EObject, id: string, feature: EAttribute, changed: () => void): HTMLLabelElement {
  const label = document.createElement("label");
  label.className = "field";
  const name = document.createElement("span");
  name.className = "feature";
  name.textContent = feature.name;
  const input = document.createElement("input");
  input.value = (object.eGet(feature) as string | null) ?? "";
  input.setAttribute("aria-label", `${id} ${feature.name}`);
  // One operation per edit, not per keystroke: the value goes to the model when the field is left.
  input.addEventListener("change", () => {
    object.eSet(feature, input.value);
    changed();
  });
  label.append(name, input);
  return label;
}

function button(label: string, text: string, onClick: () => void): HTMLButtonElement {
  const b = document.createElement("button");
  b.type = "button";
  b.textContent = text;
  b.setAttribute("aria-label", label);
  b.addEventListener("click", onClick);
  return b;
}

/** Takes `object` out of its container, as EcoreUtil.remove does: the binding records it as a delete. */
function removeFromContainer(object: EObject): void {
  const feature = object.eContainingFeature() as EReference | null;
  const container = object.eContainer();
  if (!feature || !container) return;
  if (feature.many) (container.eGet(feature) as EList<EObject>).remove(object);
  else container.eSet(feature, null);
}
