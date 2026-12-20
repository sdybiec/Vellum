import "./styles.css";
import { VellumClient, connectMergeCoreWorker, workspaceFacade, type WorkspaceFacade } from "@emf-vellum/client";
import { SapwoodBinding } from "@emf-vellum/sapwood";
import { ENGINE_BUNDLE_URLS } from "@emf-vellum/engine";
import { emptyResource, loadMetamodel } from "./metamodel";
import { renderModel } from "./view";

/**
 * The Sapwood example (ADR 0022 phase 5): a browser app that edits a Vellum project as a live Ecore model.
 *
 * Log in, pick a project, and the app fetches that project's own `.ecore` from the server, reads it with Sapwood, opens
 * the offline engine (a Web Worker, as in the other examples), and fills a Sapwood resource from the workspace through
 * a {@link SapwoodBinding}. From then on the page edits the Sapwood model and nothing else; Sync records what changed,
 * takes what others committed, and commits. Plain DOM, no framework: the subject is the model, not a UI library.
 */
const root = document.getElementById("root")!;

function defaultServer(): string {
  const handoff = new URLSearchParams(window.location.search).get("vellumBase");
  if (handoff) return handoff;
  return window.location.protocol.startsWith("http") ? window.location.origin : "http://localhost:8080";
}

function el<K extends keyof HTMLElementTagNameMap>(tag: K, className = "", ...children: (Node | string)[]): HTMLElementTagNameMap[K] {
  const node = document.createElement(tag);
  if (className) node.className = className;
  node.append(...children);
  return node;
}

function input(value = "", type = "text", autocomplete = ""): HTMLInputElement {
  const node = document.createElement("input");
  node.type = type;
  node.value = value;
  if (autocomplete) node.autocomplete = autocomplete as AutoFill;
  return node;
}

function submit(text: string): HTMLButtonElement {
  const node = el("button", "", text);
  node.type = "submit";
  return node;
}

function button(text: string): HTMLButtonElement {
  const node = el("button", "", text);
  node.type = "button";
  return node;
}

function labelled(text: string, field: HTMLInputElement): HTMLLabelElement {
  return el("label", "", text, field);
}

function showLogin(error?: string): void {
  const server = input(defaultServer());
  const user = input("", "text", "username");
  const password = input("", "password", "current-password");
  const form = el("form", "login",
    el("h1", "", "Vellum · Sapwood"),
    labelled("Server", server), labelled("Username", user), labelled("Password", password),
    submit("Connect"));
  if (error) {
    const alert = el("p", "error", error);
    alert.setAttribute("role", "alert");
    form.append(alert);
  }
  form.addEventListener("submit", async (event) => {
    event.preventDefault();
    const client = VellumClient.open(server.value);
    try {
      await client.login(user.value, password.value);
      await showProjects(client);
    } catch (err) {
      showLogin(`Could not connect: ${(err as Error).message}`);
    }
  });
  root.replaceChildren(form);
}

async function showProjects(client: VellumClient): Promise<void> {
  const ids = await client.projects.listProjects();
  const list = el("ul", "projects");
  for (const id of ids) {
    const open = button(id);
    open.addEventListener("click", () => void openProject(client, id));
    list.append(el("li", "", open));
  }
  root.replaceChildren(el("h1", "", "Projects"), ids.length ? list : el("p", "", "No projects on this server."));
}

/** The offline engine for `projectId`, in a Web Worker, checked out and ready. */
async function openWorkspace(client: VellumClient, projectId: string): Promise<{ facade: WorkspaceFacade; worker: Worker }> {
  const worker = new Worker(new URL("./engine.worker.ts", import.meta.url));
  const rpc = await connectMergeCoreWorker(worker, {
    bundleScripts: [...ENGINE_BUNDLE_URLS],
    projectId,
    baseUrl: client.baseUrl(),
    sessionId: client.session(),
    branch: "trunk",
  });
  const facade = workspaceFacade(rpc);
  await facade.checkout();
  return { facade, worker };
}

async function openProject(client: VellumClient, projectId: string): Promise<void> {
  const status = el("p", "status", "Opening…");
  status.setAttribute("role", "status");
  root.replaceChildren(el("h1", "", projectId), status);

  const ecore = await client.metamodels.contentOf(projectId);
  if (!ecore) {
    status.textContent = "This project has no metamodel on the server, so there is nothing for Sapwood to read. " +
      "Share it with its .ecore (the workbench does), or open it in one of the plain-model examples.";
    return;
  }
  const pkg = await loadMetamodel(ecore);
  const { facade } = await openWorkspace(client, projectId);
  const binding = await SapwoodBinding.open(emptyResource(pkg), pkg, facade as never);

  const model = el("section", "editor");
  const message = input("Edited in the Sapwood example");
  const sync = button("Sync");
  let dirty = false;
  const say = (text: string) => { status.textContent = text; };
  const refresh = () => renderModel(model, binding.resource, () => {
    dirty = true;
    say("Edited · not synced");
  });

  sync.addEventListener("click", async () => {
    sync.disabled = true;
    say("Syncing…");
    try {
      const result = await binding.sync(message.value);
      dirty = false;
      say(`Synced · update ${result.update}${result.commit ? ` · commit ${result.commit}` : ""}`);
    } catch (err) {
      say(`Sync failed: ${(err as Error).message}${dirty ? " · edits kept" : ""}`);
    } finally {
      sync.disabled = false;
      refresh();
    }
  });

  root.replaceChildren(
    el("h1", "", projectId),
    el("p", "about", `${pkg.name} · ${pkg.nsURI}`),
    el("div", "toolbar", labelled("Commit message", message), sync),
    status,
    model,
  );
  say("Ready");
  refresh();
}

showLogin();
