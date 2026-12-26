# Design note — Administrator / operator UI

**Status:** steps 1–2 of the recommendation are **built** — the admin HTTP endpoint
(`transport/http/server/AdminHttpServer`) and a thin server-rendered operator console (`src/main/resources/admin-ui.html`,
served at `GET /`), plus the follow-on **admin OpenAPI spec** (`deploy/api/admin-openapi.yaml`, drift-guarded)
and typed **`transport/http/client/AdminHttpClient`**; covered by `transport/{AdminHttpTransportTest,AdminHttpClientTest,
AdminOpenApiSpecTest}`, a **multi-node picker** (node-scoped drain targets a selected node; opt-in allowlisted
CORS lets one console reach the fleet), and **real-time push** (`AdminEventBus` → operator-gated SSE at
`GET /admin/events` → the console re-pulls on each hint, with a live indicator + reconnect), over either the
per-node `InMemoryAdminEventBus` or the **fleet-wide `JdbcAdminEventBus`** (DB-tail: any node's command
reaches every node's consoles). **The full staged path — including all follow-ons — is built.** ·
**Scope:** how to give operators a UI over the control features
already shipped — node drain, campaign jobs, tenant lifecycle, governance holds — as a *thin layer* over
`AdminControlApi`, and the one piece of transport infrastructure that layer needs first · **Related:**
production-readiness `PROD-18` (admin control API + CLI, done), `PROD-04` (health/drain), `PROD-08`
(metrics/Grafana), `PROD-10`/`PROD-16` (tenant lifecycle, governance). **Grounded in**
`admin/{AdminControlApi,AdminCli}.java`, `admin/{NodeHealth,JobStore,TenantLifecycle}.java`,
`governance/{LegalHoldRegistry,WormAuditLog}.java`, `transport/http/RepositoryHttpServer.java`,
`docs/admin-control.md`, `deploy/observability/*`.

## The control surface already exists — the UI is a rendering layer

`AdminControlApi` (`admin/AdminControlApi.java`) is the operator-tier, audited control surface: it gates every
call on the server-operator role (distinct from project ACLs) and records an `AuditEvent`, tying together
node drain (`NodeHealth`, PROD-04), campaign jobs (`JobStore`, PROD-11), and tenant lifecycle + legal hold
(`TenantLifecycle`, PROD-10/16). `AdminCli` already drives it from a terminal. As `docs/admin-control.md`
states outright:

> A control UI is a thin client over `AdminControlApi` — it adds no capability the API lacks, only
> presentation … the UI is a rendering exercise, not a second implementation of the control logic.

That principle is the load-bearing decision of this note. Everything below follows from it:

- **All control logic stays server-side, behind the operator gate + audit.** The UI never re-implements a
  guardrail; it renders one. Every privileged path is already tested at the API level, and stays that way.
- **The UI's real scope is the *write* actions**, not observability. Reads (metrics, latency, saturation) are
  already served by Grafana over the PROD-08 exposition (`deploy/observability/*`) — the UI should link to
  them, not rebuild them.

## The prerequisite: an admin HTTP transport

`AdminControlApi` is **in-process only**. `RepositoryHttpServer` exposes the *repository* routes
(share/checkout/commit) — not the admin control surface. A CLI/TUI can call the API in-process (which is why
the CLI shipped first), but **any web UI needs an admin HTTP endpoint first**. That binding is the genuine
new infrastructure; the UI on top is comparatively easy.

Shape it exactly like the repository transport so it inherits the same discipline:

- routes mapping the API's methods — `GET /admin/node`, `POST /admin/node/drain`, `GET /admin/jobs`,
  `POST /admin/jobs/{id}/cancel`, `GET /admin/tenants/{t}`, `POST /admin/tenants/{t}/{suspend|resume|delete}`,
  `POST /admin/tenants/{t}/hold|release`;
- the **operator session + role gate** reused verbatim (an operator login, `X-Session-Id`, the operator
  username set) — the UI carries no privilege of its own;
- domain-exception → HTTP-status mapping like `RepositoryHttpServer.statusFor`, so `AccessDeniedException` → 403,
  legal-hold refusal / bad confirmation → 409/400, an unwired subsystem → 501;
- the same correlation-id / trace / audit wiring, so an operator action is traceable end to end and the audit
  trail already records who did it.

This endpoint is small and mechanical precisely because the API behind it is complete. It is the one thing to
build before a web UI; a TUI needs none of it.

## UI options

| Option | What it is | Cost | Needs admin HTTP? | Fits when |
|---|---|---|---|---|
| **TUI over `AdminCli`** | A richer terminal UI (menus, live job/tenant tables) wrapping the existing CLI | very low | no | ops-team-only, terminal-comfortable; a cheap interim |
| **Server-rendered + htmx** | The admin server renders HTML; forms POST to admin routes; htmx for live fragments | low–medium | yes | a web UI without an SPA build/maintenance burden |
| **Thin SPA** (React/Svelte) over an admin JSON API | static assets + JSON calls to the admin endpoint | medium | yes | richer interactions, several operators, room to grow |
| **Grafana-centric** | Grafana for all reads (already built) + its button/webhook panels (or a small plugin) for the few writes | low | partial | lean hard on existing tooling; minimize custom surface |
| **Backstage / portal plugin** | a plugin in an existing internal developer portal | medium | yes | you already run Backstage and want Vellum alongside other services |
| **Eclipse RCP thick client** | a desktop app (EMF heritage) | high | no (in-proc or RPC) | rarely worth it for ops; listed only for the EMF lineage |

## Considerations that shape the choice

- **Read vs. write split.** Observability is *done* in Grafana; the UI's job is the write actions Grafana
  can't do — drain, cancel a campaign, suspend/delete a tenant, place/release a hold. Scope the UI to
  control; link out for dashboards. This alone keeps the custom surface small.
- **Destructive-action UX / blast radius.** Crypto-shred delete is **irreversible** and drain affects
  availability. The API already enforces the guardrails — confirmation must equal the tenant id, deletion is
  refused under legal hold, and `retentionCandidates` is a dry-run — so the UI's job is to surface them
  *loudly*: type-to-confirm, show legal-hold state **before** offering delete, preview retention before
  executing. Consider **step-up auth (MFA)** for the destructive subset.
- **Fleet vs. node scope.** Jobs, tenants, and governance are **fleet-wide** (the shared store); **drain is
  per-node**. The UI needs a node picker (or a fleet view) so an operator drains the *right* node while
  seeing campaigns/tenants once. Point the admin endpoint of a specific node for drain; any node for the
  shared-store operations.
- **Auth tier & network isolation.** Wire the UI's login to an operator IdP (OIDC/SSO) for humans rather than
  the raw username set — but keep the API's role check as the authority. An admin UI is a high-value target:
  **internal-only** (VPN/bastion/mesh), short session TTLs, strict CSP, and never render a secret.
- **Audit is non-negotiable and already free.** Every `AdminControlApi` call records the operator's identity.
  The UI must go *through* the API (never around it) and should itself **display the audit trail** — and,
  via `WormAuditLog`, offer the tamper-evident WORM view so an operator can confirm the record is intact.
- **Don't let the UI accrete logic.** The moment a check lives only in the UI, it can be bypassed and it
  isn't tested. Keep every guardrail in the API; the UI renders state and posts intents.

## Recommendation — a staged, thin path

1. ✅ **Admin HTTP endpoint** over `AdminControlApi` — the genuine missing layer; **built** as
   `transport/http/server/AdminHttpServer` (reuses the operator session/role gate, audit, and correlation/trace scope;
   error-status mapping mirrors the repository transport). Keep it on a separate internal port, TLS in prod.
2. ✅ **Server-rendered control UI** — **built** as `src/main/resources/admin-ui.html`, a self-contained page
   (inline CSS + vanilla JS, no external deps, strict CSP) served by `AdminHttpServer` at `GET /`. Scoped to
   the write actions, with hard confirmation UX for the destructive ones (type-to-confirm delete, drain/cancel
   prompts) and a **multi-node picker** — node-scoped drain targets a selected node while fleet reads stay on
   the serving node (opt-in allowlisted CORS lets one console reach the fleet). Renders `nodeReadiness` /
   `listJobs` / `tenantStatus` and posts the commands. **Real-time push** is wired too — an `AdminEventBus`
   fed by each command, streamed over operator-gated SSE (`GET /admin/events`), with the console re-pulling on
   each hint and showing a live/reconnect indicator. Project maintenance and model upgrades followed on 2026-12-26, with
   `run-operator-console.mjs`, the first test that drives the page in a browser.
3. **Grafana** stays the observability pane; the UI links to the PROD-08 dashboards rather than duplicating
   them.
4. Optionally a **TUI over `AdminCli`** as a near-zero-cost interim while (1)+(2) are built — it needs no new
   transport and exercises the same API.

This keeps the custom surface minimal, leans on what's already shipped (CLI, API, Grafana, audit/governance),
and puts the one real piece of new infrastructure — the admin transport — exactly where the thin-client
principle says it belongs: below the UI, not inside it.

## What this deliberately defers

- A full SPA design system and multi-tenant *self-service* admin (this note is operator-facing, not
  tenant-facing) — both out of scope for an operator console. (Real-time push is built via SSE, over either a
  per-node or a fleet-wide DB-tail bus — see above.)
- The admin transport's finer points — pagination for large job/tenant lists and optimistic-concurrency on
  tenant edits — remain follow-ons. (The OpenAPI spec for the admin routes and a typed `AdminHttpClient` are
  now built — `deploy/api/admin-openapi.yaml` + `transport/http/AdminHttpClient`.)
